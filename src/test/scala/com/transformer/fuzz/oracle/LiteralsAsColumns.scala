package com.transformer.fuzz.oracle

import com.transformer.core.{Catalog, DataType, ExecutedQuery, ExecutionOptions}
import com.transformer.fuzz.RowOracle
import com.transformer.sql.exec.{CteResolver, PhysicalPlanner}
import com.transformer.sql.plan._

/** A literal as a column (plans/testing/27, W2): the bound plan with each
  * literal replaced by `CASE WHEN TRUE THEN lit END`, which has the
  * literal's value and type on every row and which no kernel takes for a
  * constant (`Expr.constant`), so each comparison, IN list, LIKE pattern,
  * CAST and argument that met a constant meets a column of its value: every
  * fast path the perf rounds wrote for a constant (`VecOps.compareScalar`
  * and `compareWidenedScalar`, a folded CAST, the IN kernel's hoisted set,
  * LIKE's `Segments` and `answerByInstance`) against the general path it
  * stands for. The two must answer alike.
  *
  * The rewritten plan is run as it is, never printed: SQL would bind `CASE
  * WHEN TRUE THEN 1.5 END` as a DOUBLE where the plan holds a DECIMAL beside
  * a DECIMAL. A cross join's condition, the literal TRUE, is kept, since it
  * says the join has none, and so is the seed of a `RAND(seed)`, which is
  * read once. A query that reads RAND() or the clock is not checked
  * ([[Eet.nondeterministic]]).
  *
  * The two must answer as [[RelEngine.answer]]s: as multisets, or both
  * failing on their data, but where a WHERE or ON condition that can fail is
  * there to move (decision 1 of plans/testing/15).
  */
object LiteralsAsColumns {

  /** `e` with each literal a column of its value. */
  def expr(e: Expr): Expr = e match {
    case l: LitExpr => column(l)
    case c: ColRefExpr => c
    case CastExpr(c, t) => CastExpr(expr(c), t)
    case DecimalCastExpr(c, t) => DecimalCastExpr(expr(c), t)
    case UnaryOpExpr(op, c, t) => UnaryOpExpr(op, expr(c), t)
    case BinOpExpr(op, l, r, t) => BinOpExpr(op, expr(l), expr(r), t)
    case f @ FuncExpr(n, args, _) if FunctionCatalog.readsRandom(n, args.size) => f
    case FuncExpr(n, args, t) => FuncExpr(n, args.map(expr), t)
    case CaseExpr(branches, elseExpr, t) =>
      CaseExpr(branches.map { case (w, v) => (expr(w), expr(v)) }, elseExpr.map(expr), t)
    case SwitchCaseExpr(operand, branches, elseExpr, t) =>
      SwitchCaseExpr(expr(operand), branches.map(b => b.copy(when = expr(b.when), value = expr(b.value))),
        elseExpr.map(expr), t)
    case BetweenExpr(c, low, high) => BetweenExpr(expr(c), expr(low), expr(high))
    case IsNullExpr(c, negated) => IsNullExpr(expr(c), negated)
    case InListExpr(c, items, negated) => InListExpr(expr(c), items.map(expr), negated)
    case l: LikeExpr => l.copy(child = expr(l.child), pattern = expr(l.pattern))
  }

  /** `CASE WHEN TRUE THEN l END`: `l` on every row, as a column. */
  def column(l: LitExpr): Expr = CaseExpr(Seq((True, l)), None, l.dataType)

  private val True = LitExpr(true, DataType.BooleanType)

  private def agg(a: AggExpr): AggExpr = a match {
    case c: AggExprCountStar => c
    case AggExprCount(c, distinct) => AggExprCount(expr(c), distinct)
    case AggExprSum(c) => AggExprSum(expr(c))
    case AggExprAvg(c) => AggExprAvg(expr(c))
    case AggExprMin(c) => AggExprMin(expr(c))
    case AggExprMax(c) => AggExprMax(expr(c))
    case AggExprCountIf(c) => AggExprCountIf(expr(c))
    case AggExprStddev(c, sample) => AggExprStddev(expr(c), sample)
    case AggExprVariance(c, sample) => AggExprVariance(expr(c), sample)
    case AggExprCovar(x, y, sample) => AggExprCovar(expr(x), expr(y), sample)
    case AggExprCorr(x, y) => AggExprCorr(expr(x), expr(y))
    case AggExprDistinct(inner) => AggExprDistinct(agg(inner))
  }

  /** `p` with each literal of each of its expressions a column. */
  def plan(p: LogicalPlan): LogicalPlan = {
    val children = p.children.map(plan)
    p.withChildren(children) match {
      case LogicalProject(c, ps) => LogicalProject(c, ps.map { case (e, n) => (expr(e), n) })
      case LogicalFilter(c, pred) => LogicalFilter(c, expr(pred))
      case LogicalAggregate(c, keys, aggs) =>
        LogicalAggregate(c, keys.map { case (e, n) => (expr(e), n) }, aggs.map { case (a, n) => (agg(a), n) })
      case j @ LogicalJoin(_, _, cond, _) if cond == True => j
      case j: LogicalJoin => j.copy(condition = expr(j.condition))
      case LogicalSort(c, keys) => LogicalSort(c, keys.map(k => k.copy(expr = expr(k.expr))))
      case LogicalWindow(c, windows) =>
        LogicalWindow(c, windows.map { w =>
          val spec = w.spec.copy(partitionKeys = w.spec.partitionKeys.map(expr),
            orderKeys = w.spec.orderKeys.map(k => k.copy(expr = expr(k.expr))))
          val fn = w.fn match {
            case WindowFnLag(v, offset, default) => WindowFnLag(expr(v), offset, default.map(expr))
            case WindowFnLead(v, offset, default) => WindowFnLead(expr(v), offset, default.map(expr))
            case WindowFnAgg(a) => WindowFnAgg(agg(a))
            case other => other
          }
          w.copy(spec = spec, fn = fn)
        })
      case other => other
    }
  }

  /** `built`, each of its plans rewritten; its CTEs keep their views, which
    * the scans of them read. */
  def rewrite(built: BuiltQuery): BuiltQuery =
    BuiltQuery(plan(built.main), built.ctes.map(c => c.copy(body = plan(c.body))))

  /** `built` run under `opts` as `SqlEngine.execute` runs a query's plan. */
  def execute(built: BuiltQuery, opts: ExecutionOptions): ExecutedQuery = {
    val physical = PhysicalPlanner.plan(LogicalOptimizer.optimize(CteResolver.resolve(built, opts)), opts)
    PhysicalPlanner.preMaterialize(physical)
    new ExecutedQuery(physical.outputSchema, (0 until physical.numPartitions).map(p => physical.execute(p)))
  }

  /** How many literals `built`'s plans hold where [[plan]] makes columns of
    * them: what a guard counts. */
  def literals(built: BuiltQuery): Int = {
    val rewritten = rewrite(built)
    (rewritten.main +: rewritten.ctes.map(_.body)).iterator.flatMap(Eet.planExprs).map(columns).sum
  }

  private def columns(e: Expr): Int = e match {
    case CaseExpr(Seq((True, _: LitExpr)), None, _) => 1
    case other => com.transformer.fuzz.Shrinker.childrenOf(other).iterator.map(columns).sum
  }

  sealed trait Verdict
  /** The two answered alike; `literals` literals were columns. */
  final case class Checked(literals: Int) extends Verdict
  /** The query binds no plan to check: refused, nondeterministic, or with no
    * literal to make a column of. */
  final case class Skipped(why: String) extends Verdict

  /** `sql`, over `catalog`, against its plan with each literal a column of
    * its value; an [[AssertionError]] says how they differ. */
  def check(sql: String, catalog: Catalog): Verdict = {
    val built =
      try LogicalBuilder.build(sql, catalog)
      catch { case e: IllegalArgumentException => return Skipped(s"refused: ${RelEngine.rejectReason(e)}") }
    if (Eet.nondeterministic(sql, built)) return Skipped("nondeterministic")
    val n = literals(built)
    if (n == 0) return Skipped("no literal")
    val written =
      try RelEngine.answer(catalog, sql, ExecutionOptions.Default)
      catch { case e: IllegalArgumentException => return Skipped(s"refused: ${RelEngine.rejectReason(e)}") }
    val asColumns = RelEngine.answerOf(execute(rewrite(built), ExecutionOptions.Default))
    def fail(why: String): Nothing = throw new AssertionError(s"[literals as columns] $why\n  sql = $sql")
    (written, asColumns) match {
      case (Right(a), Right(b)) =>
        RowOracle.multisetEquals(a.schema, a.rows, b.rows).foreach(d => fail(s"the literals as columns answer otherwise\n$d"))
      case (Left(_), Left(_)) => ()
      case _ if Eet.movableFailure(built) => ()
      case (Left(f), Right(_)) => fail(s"the literals as columns answer where the query fails on its data ($f)")
      case (Right(_), Left(f)) => fail(s"the literals as columns fail on the data ($f) where the query answers")
    }
    Checked(n)
  }
}

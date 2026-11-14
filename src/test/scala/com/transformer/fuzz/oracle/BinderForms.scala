package com.transformer.fuzz.oracle

import com.transformer.core.{Catalog, DataType, ExecutionOptions, Schema}
import com.transformer.fuzz.{Rng, RowOracle, Shrinker}
import com.transformer.sql.plan._

/** The two expressions the binder makes only for an operand that reads
  * RAND(), [[SwitchCaseExpr]] and [[BetweenExpr]], over deterministic
  * operands in a plan of the generators' (plans/testing/27, W4, finding 3):
  * an expression `e` of a type `=` and `<=` compare becomes `CASE e WHEN e
  * THEN e ELSE e END` as a `SwitchCaseExpr` (its operand read once; `e = e`
  * holds for every value, NaN too, and a NULL `e` takes the ELSE), and a
  * condition `p` becomes `CASE WHEN e BETWEEN e AND e THEN p ELSE p END`
  * with a `BetweenExpr` over a column `e` that `p` reads, both `p` on every
  * row. No query binds either over such an operand, so the optimizer's walks
  * of them (`ColumnProjectionPushdown`, `JoinSideAnalysis`, `PlanValidator`)
  * and their own paths in real operators met no corpus.
  *
  * The plan so made must answer as the query does, run as it is
  * ([[LiteralsAsColumns.execute]]); and printed ([[PlanSql]]) it must bind
  * back to the query's own plan, each form read as the searched CASE and the
  * comparisons the binder makes of its text ([[PlanRoundTrip.normalize]]
  * reads the forms so).
  */
object BinderForms {

  sealed trait Verdict
  /** The forms answered as the query, and printed as its plan. */
  final case class Checked(switches: Int, betweens: Int) extends Verdict
  final case class Skipped(why: String) extends Verdict

  /** `built` with up to `max` of its expressions in a form, drawn by `rng`:
    * the plan, how many of each form it holds, and the positions they stand
    * in. An expression a form may not hold is left: a constant (the binder
    * reads one where it stands), the binder's cast to a DECIMAL or a BINARY
    * (printed as its operand, which the binder casts again), a form already,
    * a NULL-typed one. */
  def rewrite(built: BuiltQuery, rng: Rng, max: Int = 3): (BuiltQuery, Int, Int, Seq[String]) = {
    var switches, betweens = 0
    var left = max
    val at = Seq.newBuilder[String]
    def form(e: Expr, position: String, scope: Schema, readable: Int): Expr =
      if (left == 0 || !eligible(e) || !rng.bool(0.3)) e
      else if (e.dataType == DataType.BooleanType) {
        // A column the condition reads itself, so the form reads nothing it
        // did not: an aggregate's slot read first by the form would take
        // another slot in the plan its text binds to.
        val ordered = columnsOf(e).filter(c => c.index < readable && comparable(c.dataType)).distinct
        if (ordered.isEmpty) e
        else {
          val c = rng.oneOf(ordered)
          left -= 1
          betweens += 1
          at += position
          CaseExpr(Seq((BetweenExpr(c, c, c), e)), Some(e), e.dataType)
        }
      } else if (comparable(e.dataType)) {
        left -= 1
        switches += 1
        at += position
        SwitchCaseExpr(e, Seq(SwitchBranch(e.dataType, e, e)), Some(e), e.dataType)
      } else e
    val out = Eet.mapUnfrozen(built, form)
    (out, switches, betweens, at.result())
  }

  private def columnsOf(e: Expr): Vector[ColRefExpr] = e match {
    case c: ColRefExpr => Vector(c)
    case other => Shrinker.childrenOf(other).iterator.flatMap(columnsOf).toVector
  }

  /** The most nodes an expression a form writes four times may hold:
    * twice a deep one, JSqlParser backtracks to its time limit, as EET's
    * forms that write theirs twice found. */
  private val SmallExpression = 12

  private def eligible(e: Expr): Boolean = reads(e) && Shrinker.size(e) <= SmallExpression && (e match {
    case CastExpr(_, _: DataType.DecimalType | DataType.BinaryType) => false
    case _: SwitchCaseExpr | _: BetweenExpr => false
    case _ => e.dataType != DataType.NullType
  })

  /** The types a SwitchCaseExpr compares and a BETWEEN orders. */
  private def comparable(t: DataType): Boolean = t match {
    case DataType.NullType | DataType.BooleanType | DataType.BinaryType => false
    case _ => true
  }

  private def reads(e: Expr): Boolean = e match {
    case _: ColRefExpr => true
    case other => Shrinker.childrenOf(other).exists(reads)
  }

  /** `sql` against its plan with forms drawn by `rng`; an [[AssertionError]]
    * says how they differ. */
  def check(sql: String, catalog: Catalog, rng: Rng): Verdict = {
    val built =
      try LogicalBuilder.build(sql, catalog)
      catch { case e: IllegalArgumentException => return Skipped(s"refused: ${RelEngine.rejectReason(e)}") }
    if (Eet.nondeterministic(sql, built)) return Skipped("nondeterministic")
    val (formed, switches, betweens, _) = rewrite(built, rng)
    if (switches + betweens == 0) return Skipped("no form")
    def fail(why: String): Nothing = throw new AssertionError(s"[binder forms] $why\n  sql = $sql")
    val written =
      try RelEngine.answer(catalog, sql, ExecutionOptions.Default)
      catch { case e: IllegalArgumentException => return Skipped(s"refused: ${RelEngine.rejectReason(e)}") }
    val asForms = RelEngine.answerOf(LiteralsAsColumns.execute(formed, ExecutionOptions.Default))
    (written, asForms) match {
      case (Right(a), Right(b)) =>
        RowOracle.multisetEquals(a.schema, a.rows, b.rows).foreach(d => fail(s"the forms answer otherwise\n$d"))
      case (Left(_), Left(_)) => ()
      case _ if Eet.movableFailure(built) => ()
      case (Left(f), Right(_)) => fail(s"the forms answer where the query fails on its data ($f)")
      case (Right(_), Left(f)) => fail(s"the forms fail on the data ($f) where the query answers")
    }
    val printed =
      try PlanSql.print(formed, catalog)
      catch { case _: PlanSql.UnprintablePlanException => return Checked(switches, betweens) }
    val rebound =
      try LogicalBuilder.build(printed, catalog)
      catch {
        // Text nested past the parser's limit, or that it backtracks over to
        // its time limit, which the forms' repeats can make: no round trip.
        case _: com.transformer.sql.parse.NestingLimitException => return Checked(switches, betweens)
        case e: IllegalArgumentException if Eet.unparsed(e) => return Checked(switches, betweens)
        case e: Exception => fail(s"the forms print as SQL that does not bind: $e\n  printed:\n$printed")
      }
    val (was, is) = (PlanRoundTrip.normalize(PlanRoundTrip.inlined(formed)), PlanRoundTrip.normalize(PlanRoundTrip.inlined(rebound)))
    if (was != is) fail(s"the forms print as SQL that binds to another plan\n  printed:\n$printed\n  plan:    $was\n  rebound: $is")
    Checked(switches, betweens)
  }
}

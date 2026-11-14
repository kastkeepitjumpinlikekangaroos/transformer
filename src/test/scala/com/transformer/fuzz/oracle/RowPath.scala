package com.transformer.fuzz.oracle

import com.transformer.core.{Catalog, ExecutionOptions}
import com.transformer.fuzz.RowOracle
import com.transformer.sql.plan._

/** The row evaluator held to the vector one through SQL, with no hook in the
  * engine (plans/testing/27, W3): over a table whose column `k` is a unique
  * key, `SELECT k, e FROM t` evaluates `e` a batch at a time (`ProjectExec`,
  * `Expr.evalVec`), and `SELECT k, LAG(e, 0) OVER (ORDER BY k) FROM t` a row
  * at a time (`WindowExec` reads a LAG's value with `Expr.eval` at the row it
  * names, here its own). The two must fail on their data alike, and where
  * they answer, give each `k` the same value: equal as `RowOracle.scalarEquals`
  * has it, a NaN one value and `-0.0` not `0.0`. The row path is every parity
  * test's reference and the one production uses for a window's arguments,
  * LAG, LEAD and a conditional's fallback; no corpus ran through it before.
  */
object RowPath {

  /** The two queries' verdict on `e`, SQL over `table`'s columns, `key` its
    * unique key. */
  def check(catalog: Catalog, table: String, key: String, e: String): RelEngine.Verdict = {
    val vector = s"SELECT $key AS k, $e AS v FROM $table"
    val row = s"SELECT $key AS k, LAG($e, 0) OVER (ORDER BY $key) AS v FROM $table"
    val byVector =
      try RelEngine.answer(catalog, vector, ExecutionOptions.Default)
      catch { case x: IllegalArgumentException => return RelEngine.Rejected(RelEngine.rejectReason(x)) }
    val byRow = RelEngine.answer(catalog, row, ExecutionOptions.Default)
    (byVector, byRow) match {
      case (Left(_), Left(_)) => RelEngine.Held
      case (Right(v), Right(r)) =>
        val dt = v.schema.fields(1).dataType
        val rowValues = r.rows.map(x => x(0) -> x(1)).toMap
        v.rows.foreach { x =>
          val got = rowValues.getOrElse(x(0), throw new AssertionError(s"[row path] no row for k = ${x(0)}\n  $row"))
          if (!RowOracle.scalarEquals(x(1), got, dt)) throw new AssertionError(
            s"[row path] at k = ${x(0)} the vector path gives ${RowOracle.describe(x(1))} and the row path " +
              s"${RowOracle.describe(got)}\n  vector: $vector\n  row:    $row")
        }
        if (v.rows.size != r.rows.size) throw new AssertionError(
          s"[row path] ${v.rows.size} rows by the vector path, ${r.rows.size} by the row path\n  $row")
        RelEngine.Held
      case (Left(failure), Right(_)) => throw new AssertionError(
        s"[row path] the vector path fails on its data ($failure) where the row path answers\n  vector: $vector\n  row:    $row")
      case (Right(_), Left(failure)) => throw new AssertionError(
        s"[row path] the row path fails on its data ($failure) where the vector path answers\n  vector: $vector\n  row:    $row")
    }
  }

  /** The plan of a query with each expression of its SELECT list that is
    * neither a column nor a literal read through a window's LAG at offset 0,
    * a row at a time, where the plan read it a batch at a time: the slt
    * `row-path` mode's plan. The window has no ORDER BY: a LAG at offset 0
    * reads its own row whatever the order. None when the plan has nothing to
    * rewrite. */
  def rewrite(built: BuiltQuery): Option[BuiltQuery] = {
    var changed = false
    def plan(p: LogicalPlan): LogicalPlan = p.withChildren(p.children.map(plan)) match {
      case LogicalProject(child, ps) if ps.exists(x => evaluated(x._1)) =>
        changed = true
        val width = child.outputSchema.length
        val lagged = ps.zipWithIndex.collect { case ((e, _), i) if evaluated(e) =>
          i -> WindowDef(WindowSpec(Nil, Nil, WindowFrame.defaultFor(hasOrderBy = false)), WindowFnLag(e, 0, None),
            s"row_path_$i")
        }
        val at = lagged.map(_._1).zipWithIndex.map { case (i, j) => i -> (width + j) }.toMap
        val window = LogicalWindow(child, lagged.map(_._2))
        LogicalProject(window, ps.zipWithIndex.map { case ((e, n), i) =>
          (at.get(i).fold(e)(j => ColRefExpr(j, s"row_path_$i", e.dataType)), n)
        })
      case other => other
    }
    val main = plan(built.main)
    val ctes = built.ctes.map(c => c.copy(body = plan(c.body)))
    if (changed) Some(BuiltQuery(main, ctes)) else None
  }

  private def evaluated(e: Expr): Boolean = e match {
    case _: ColRefExpr | _: LitExpr => false
    case _ => true
  }
}

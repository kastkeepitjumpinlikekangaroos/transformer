package com.transformer.fuzz.oracle

import com.transformer.core._
import com.transformer.core.metrics.OperatorMetrics
import com.transformer.fuzz.RowOracle
import com.transformer.sql.exec.SqlEngine

import scala.util.control.NonFatal

/** A pushed predicate answers as the unpushed one: the same query over a
  * parquet view, whose scan may skip the row groups its statistics rule out,
  * and over the view's rows held in memory, which nothing can skip, return
  * the same rows in the same order, or fail alike. Radar (PVLDB 2024) names
  * the oracle: the same rows, read with and without their metadata, must
  * answer alike.
  *
  * The query is SQL text, bound as a user's is, so a literal reaches the scan
  * as the binder made it. A row group the statistics wrongly rule out loses
  * its rows from the parquet answer only; nothing else differs between the
  * two, since a view held in memory is read by the same plan but for the
  * scan's pushed filter.
  */
object PushdownDifferential {

  /** What one query did over the parquet view: whether the binder refused
    * it (both views alike), whether a filter was pushed to the scan, and how
    * many row groups the statistics let it skip. */
  final case class Outcome(rejected: Boolean, pushed: Boolean, skipped: Long)

  /** `sql`, reading `t`, over `parquet` and over `held`, its rows in memory.
    * Fails, naming `context`, when they answer apart. */
  def check(sql: String, parquet: CatalogView, held: CatalogView, context: => String): Outcome = {
    val p = run(sql, parquet, metrics = true)
    val h = run(sql, held, metrics = false)
    (p, h) match {
      case (Left(a), Left(b)) =>
        if (a != b) fail(s"$sql fails over the parquet view with\n  $a\nand over its rows in memory with\n  $b", context)
        Outcome(rejected = true, pushed = false, skipped = 0L)
      case (Left(a), Right(_)) => fail(s"$sql fails over the parquet view, but not over its rows in memory: $a", context)
      case (Right(_), Left(b)) => fail(s"$sql fails over the rows in memory, but not over the parquet view: $b", context)
      case (Right(got), Right(want)) =>
        firstDifference(want.rows, got.rows).foreach { d =>
          fail(s"$sql returns ${got.rows.length} rows over the parquet view, ${want.rows.length} over its rows in " +
            s"memory, skipping ${got.skipped} row groups\n$d", context)
        }
        Outcome(rejected = false, pushed = got.pushed, skipped = got.skipped)
    }
  }

  /** A query's rows, in order, and what its scans did. */
  final case class Answer(rows: Vector[Vector[Any]], pushed: Boolean, skipped: Long)

  /** `sql` over `view`, registered as `t`: its rows, read partition by
    * partition, or the message it failed with. */
  def run(sql: String, view: CatalogView, metrics: Boolean): Either[String, Answer] = {
    val catalog = new Catalog
    catalog.register("t", view)
    try {
      val q = SqlEngine.execute(sql, catalog, ExecutionOptions(metricsEnabled = metrics))
      val held = MaterializedView.fromQuery(q)
      val rows = Vector.newBuilder[Vector[Any]]
      (0 until held.numPartitions).foreach { p =>
        held.readPartition(p).foreach { b =>
          var r = 0
          while (r < b.numRows) {
            rows += Vector.tabulate(b.columns.length)(c => b.column(c).getBoxed(r))
            r += 1
          }
        }
      }
      val tree = q.metricsSnapshot.map(_.operatorTree)
      Right(Answer(rows.result(), tree.exists(sum(_, "predicatePushedDownCount") > 0), tree.fold(0L)(sum(_, "rowGroupsSkipped"))))
    } catch {
      case e: Throwable if NonFatal(e) => Left(s"${e.getClass.getSimpleName}: ${e.getMessage}")
    }
  }

  /** Counter `name` summed over every operator of `m`. */
  def sum(m: OperatorMetrics, name: String): Long = m.counter(name) + m.children.iterator.map(sum(_, name)).sum

  private def firstDifference(want: Vector[Vector[Any]], got: Vector[Vector[Any]]): Option[String] = {
    def show(row: Vector[Any]): String = row.map(RowOracle.show).mkString("(", ", ", ")")
    def same(a: Vector[Any], b: Vector[Any]): Boolean = a.length == b.length && a.indices.forall(i => RowOracle.identical(a(i), b(i)))
    val i = want.indices.find(i => i >= got.length || !same(want(i), got(i))).getOrElse(want.length)
    if (i < want.length) Some(s"  first difference at row $i: wanted ${show(want(i))}, got ${got.lift(i).fold("nothing")(show)}")
    else if (got.length > want.length) Some(s"  extra row $i: ${show(got(i))}")
    else None
  }

  private def fail(msg: String, context: String): Nothing =
    throw new AssertionError(s"[parquet-pushdown] $msg\n$context")
}

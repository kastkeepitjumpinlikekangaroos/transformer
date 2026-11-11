package com.transformer.read.parquet

import com.transformer.core._
import com.transformer.core.metrics.OperatorMetrics
import com.transformer.sql.exec.SqlEngine
import org.junit.Assert._
import org.junit.Test

import java.nio.file.Files

/** Each shape README's Parquet section lists as pushed, written as a query
  * writes it and bound by the binder, skips the row groups its statistics
  * rule out, counted by the scan's metrics, and answers as the same query
  * over the rows held in memory (plans/testing/22, W4).
  *
  * The file has three row groups: 1 to 4 (dates in January, strings `a1` to
  * `a4`, flags TRUE), 5 to 8 (February, `b1` to `b4`, FALSE), and two rows
  * of NULLs; each column holds the group's numbers as its own type. So a
  * shape that rules out the groups on the other side of its bound skips two,
  * the NULL group always among them, and the counts are the expected column
  * of the table the test prints. The same table, run over the translator of
  * an earlier commit, shows what a change gave up or gained: decision 1 gave
  * up `>` on a float column; the binder's casts and a `NOT` pruned nothing
  * before (findings 3 and 4).
  */
class ParquetPushdownShapesTest {

  private def row(n: Int): Seq[Any] = Seq(n, n.toLong, n.toFloat, n.toDouble,
    java.time.LocalDate.of(2020, if (n <= 4) 1 else 2, n), s"${if (n <= 4) "a" else "b"}$n", n <= 4)

  private val groups: Seq[Seq[Seq[Any]]] =
    Seq((1 to 4).map(row), (5 to 8).map(row), Seq.fill(2)(Seq.fill(7)(null)))

  /** The rows `sql` returns over `view`, and the row groups its scan skipped. */
  private def run(sql: String, view: CatalogView): (Vector[Vector[Any]], Long) = {
    val catalog = new Catalog
    catalog.register("t", view)
    val q = SqlEngine.execute(sql, catalog, ExecutionOptions(metricsEnabled = true))
    val held = MaterializedView.fromQuery(q)
    val rows = (0 until held.numPartitions).iterator.flatMap(held.readPartition).flatMap { b =>
      (0 until b.numRows).map(r => Vector.tabulate(b.columns.length)(c => b.column(c).getBoxed(r)))
    }.toVector
    def skips(m: OperatorMetrics): Long = m.counter("rowGroupsSkipped") + m.children.iterator.map(skips).sum
    (rows, q.metricsSnapshot.fold(0L)(m => skips(m.operatorTree)))
  }

  /** Each documented shape and the row groups it skips. */
  private val shapes: Seq[(String, Int)] = Seq(
    // A comparison with a literal, either way round, on each type it pushes on.
    "i = 2" -> 2, "i <> 2" -> 0, "i < 3" -> 2, "i <= 4" -> 2, "i > 6" -> 2, "i >= 5" -> 2, "6 < i" -> 2,
    "i < -1" -> 3, "big = 2" -> 2, "big >= 5" -> 2, "big < 3" -> 2, "'5' <= big" -> 2,
    "f < '3.5'" -> 2, "f <= 4" -> 2, "f = '6.0'" -> 2, "f < 3.5" -> 2,
    "d < 3.5" -> 2, "d <= 4" -> 2, "d = 6.0" -> 2, "d = 6" -> 2,
    "dt < '2020-01-03'" -> 2, "dt >= DATE '2020-02-01'" -> 2, "s = 'b6'" -> 2, "s < 'b'" -> 2, "s >= 'b'" -> 2,
    "b = TRUE" -> 2, "b <> TRUE" -> 1,
    // A float column's `>`, `>=` and `<>` stay in the residual filter
    // (decision 1), as does any comparison with zero.
    "f > '6.0'" -> 0, "d >= 5.0" -> 0, "d <> 6.0" -> 0, "d > 0" -> 0,
    // A column the binder widened to compare it with a wider constant.
    "i > 4.5" -> 2, "i < 3000000000" -> 0, "i BETWEEN 2 AND 3000000000" -> 1,
    // IS NULL, IN, NOT IN, BETWEEN, LIKE.
    "i IS NULL" -> 2, "i IS NOT NULL" -> 1, "s IS NULL" -> 2, "i IN (1, 3)" -> 2, "big IN (1, 3)" -> 2,
    "i NOT IN (1, 3)" -> 0, "i BETWEEN 2 AND 3" -> 2, "s LIKE 'b%'" -> 2, "s LIKE 'a_'" -> 2,
    // NOT, AND, OR.
    "NOT (i < 5)" -> 2, "NOT (i >= 5) AND s LIKE 'a%'" -> 2, "i < 3 OR i > 7" -> 1, "i < 3 AND s LIKE 'a%'" -> 2,
    "NOT (s LIKE 'a%')" -> 0, "i NOT BETWEEN 1 AND 4" -> 2)

  @Test def everyDocumentedShapeSkipsWhatItsStatisticsRuleOut(): Unit = {
    val dir = Files.createTempDirectory("pq-shapes-")
    val path = dir.resolve("shapes.parquet")
    ExternalParquet.writeRowGroups(path, ExternalParquet.schema(
      """message m {
        |  optional int32 i; optional int64 big; optional float f; optional double d; optional int32 dt (DATE);
        |  optional binary s (STRING); optional boolean b;
        |}""".stripMargin),
      groups.map(g => (g.map(_.map {
        case d: java.time.LocalDate => d.toEpochDay.toInt
        case v => v
      }), ExternalParquet.Layout())))
    val view = ParquetReader.fromPath(path.toString, ColumnarBatch.DefaultCapacity, 1L)
    val held = MaterializedView.materializeInParallel(view)
    val results = shapes.map { case (where, want) =>
      val sql = s"SELECT * FROM t WHERE $where"
      val (got, skipped) = run(sql, view)
      (where, want, skipped, run(sql, held)._1 == got)
    }
    println("[pushdown-shapes] shape | row groups skipped | expected | answers as the rows in memory do")
    results.foreach { case (where, want, skipped, same) => println(f"  $where%-36s $skipped%2d  $want%2d  $same") }
    results.foreach { case (where, want, skipped, same) =>
      assertTrue(s"$where answers apart from the rows in memory", same)
      assertEquals(s"$where: row groups skipped", want.toLong, skipped)
    }
  }
}

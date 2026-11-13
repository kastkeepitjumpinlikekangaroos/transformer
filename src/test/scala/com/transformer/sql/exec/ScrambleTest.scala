package com.transformer.sql.exec

import com.transformer.core._
import org.junit.Assert._
import org.junit.Test

import scala.collection.mutable

/** `--config=scramble` ([[Scramble]], plans/testing/27, W1): a scrambled copy
  * holds its batch's rows and anything else where they leave room, and the
  * plan walk hands every operator the planner builds its input so copied, so
  * an operator that reads under a NULL bit or past a batch's rows answers
  * otherwise than its tests say. Runs with `-Dtransformer.scramble=true` and
  * the sharding gates at their smallest, so the planner builds every
  * operator it has, as `VerifyTest` does. */
class ScrambleTest {

  private def schemaOf(fields: (String, DataType)*): Schema = Schema(fields.map { case (n, t) => Field(n, t) }.toVector)

  private def batch(schema: Schema, rows: Seq[Any]*): ColumnarBatch = {
    val b = new ColumnarBatch(schema, math.max(1, rows.size))
    rows.zipWithIndex.foreach { case (row, r) =>
      row.indices.foreach(c => if (row(c) == null) b.column(c).setNull(r) else b.column(c).setBoxed(r, row(c)))
    }
    b.setNumRows(rows.size)
    b
  }

  private def cells(b: ColumnarBatch): Seq[Seq[Any]] =
    (0 until b.numRows).map(r => b.columns.toSeq.map(v => if (v.isNull(r)) null else v.getBoxed(r) match {
      case a: Array[Byte] => a.toSeq
      case x => x
    }))

  @Test def theSuiteRunsThisTargetScrambled(): Unit =
    assertTrue("the target's jvm_flags set -Dtransformer.scramble=true", Scramble.enabled)

  /** A copy holds the batch's rows, each NULL still NULL; under each NULL
    * bit and in the slots past the rows, values at their types' edges; a
    * capacity of the rows and [[Scramble.Tail]]; and with stale bits, every
    * slot past the rows NULL. The batch it copies is left as it was. */
  @Test def aCopyHoldsTheRowsAndScramblesTheRest(): Unit = {
    val s = schemaOf("i" -> DataType.IntType, "l" -> DataType.LongType, "f" -> DataType.FloatType,
      "d" -> DataType.DoubleType, "b" -> DataType.BooleanType, "s" -> DataType.StringType,
      "y" -> DataType.BinaryType, "m" -> DataType.DecimalType(9, 2), "dt" -> DataType.DateType,
      "ts" -> DataType.TimestampType, "n" -> DataType.NullType)
    val day = java.time.LocalDate.parse("2024-01-02")
    val at = java.time.Instant.parse("2024-01-02T03:04:05Z")
    val in = batch(s,
      Seq(1, 2L, 1.5f, 2.5, false, "x", Array[Byte](1), new java.math.BigDecimal("1.25"), day, at, null),
      Seq(null, null, null, null, null, null, null, null, null, null, null),
      Seq(3, 4L, -0.0f, Double.NaN, true, "", Array.empty[Byte], new java.math.BigDecimal("-2.00"), day, at, null))
    val before = cells(in)
    Seq(false, true).foreach { stale =>
      val out = Scramble.copy(in, staleBits = stale)
      assertEquals(before.map(_.toString), cells(out).map(_.toString))
      assertEquals(3 + Scramble.Tail, out.capacity)
      assertEquals(before.map(_.toString), cells(in).map(_.toString))
      val i = out.column(0).asInstanceOf[IntVector]
      assertTrue("a NULL row's slot holds an edge", Seq(Int.MinValue, Int.MaxValue, 0x5A5A5A5A, -1).contains(i.values(1)))
      assertTrue(i.values.length == 3 + Scramble.Tail)
      (3 until 3 + Scramble.Tail).foreach { r =>
        assertEquals(s"slot $r past the rows NULL", stale, i.nulls.get(r))
        assertNotNull("a STRING's slot past the rows holds text", out.column(5).asInstanceOf[StringVector].values(r))
      }
      val d = out.column(3).asInstanceOf[DoubleVector]
      assertFalse("a DOUBLE's NULL slot holds no zero", d.values(1) == 0.0)
      assertEquals(stale, (3 until 3 + Scramble.Tail).forall(d.nulls.get))
      assertEquals("no row of the copy is NULL but row 1", Seq(false, true, false), (0 until 3).map(out.column(0).isNull))
    }
    val none = batch(schemaOf("i" -> DataType.IntType), Seq(1), Seq(2))
    assertTrue("no NULL row and no stale bit: an empty bitset",
      Scramble.copy(none, staleBits = false).column(0).asInstanceOf[IntVector].nulls.isEmpty)
    assertFalse("a stale bit: a bitset that is not empty",
      Scramble.copy(none, staleBits = true).column(0).asInstanceOf[IntVector].nulls.isEmpty)
  }

  // ---- The plan walk ----------------------------------------------------

  private val catalog: Catalog = {
    val c = new Catalog
    val t = schemaOf("a" -> DataType.IntType, "k" -> DataType.IntType, "d" -> DataType.DecimalType(6, 2),
      "s" -> DataType.StringType, "x" -> DataType.DoubleType)
    c.register("t", new MaterializedView(t, IndexedSeq(
      IndexedSeq(batch(t, Seq(1, 1, new java.math.BigDecimal("1.50"), "x", null), Seq(2, 2, null, "y", 2.5))),
      IndexedSeq(batch(t, Seq(3, 1, new java.math.BigDecimal("2.25"), null, -1.0),
        Seq(4, null, new java.math.BigDecimal("0.5"), "z", null), Seq(null, 3, null, "x", 0.0))))))
    val u = schemaOf("k" -> DataType.IntType, "name" -> DataType.StringType)
    c.register("u", new MaterializedView(u, IndexedSeq(IndexedSeq(batch(u, Seq(1, "one"), Seq(2, "two"), Seq(5, "five"),
      Seq(null, "none"))))))
    c
  }

  /** A query that makes the planner build each of its operators, and its
    * answer, sorted, as the engine gives it unscrambled. */
  private val queries: Seq[(String, Seq[String])] = Seq(
    "SELECT COUNT(*) AS n, COUNT(x) AS nx, SUM(x) AS sx, MIN(a) AS mi FROM t" -> Seq("[5, 3, 1.5, 1]"),
    "SELECT a + 1 AS y, d * 2 AS dd FROM t WHERE a > 1" -> Seq("[3, null]", "[4, 4.50]", "[5, 1.00]"),
    "SELECT a FROM t WHERE x IS NULL" -> Seq("[1]", "[4]"),
    "SELECT a FROM t ORDER BY a LIMIT 3" -> Seq("[1]", "[2]", "[null]"),
    "WITH x AS (SELECT a FROM t LIMIT 3) SELECT COUNT(*) AS n FROM x" -> Seq("[3]"),
    "SELECT a FROM t ORDER BY a NULLS FIRST OFFSET 4" -> Seq("[4]"),
    "SELECT a, s FROM t ORDER BY d DESC NULLS LAST, a LIMIT 2" -> Seq("[1, x]", "[3, null]"),
    "SELECT k, SUM(a) AS sa FROM t GROUP BY k" -> Seq("[1, 4]", "[2, 2]", "[3, null]", "[null, 4]"),
    "SELECT SUM(a) AS sa, SUM(k) AS sk FROM t" -> Seq("[10, 7]"),
    "SELECT k, SUM(d) AS sd, COUNT(*) AS n, COUNT(s) AS ns FROM t GROUP BY k" ->
      Seq("[1, 3.75, 2, 1]", "[2, null, 1, 1]", "[3, null, 1, 1]", "[null, 0.50, 1, 1]"),
    "SELECT t.a, u.name FROM t JOIN u ON t.k = u.k" -> Seq("[1, one]", "[2, two]", "[3, one]"),
    "SELECT t.a, u.name FROM t LEFT JOIN u ON t.k = u.k" ->
      Seq("[1, one]", "[2, two]", "[3, one]", "[4, null]", "[null, null]"),
    "SELECT t.a, u.name FROM t JOIN u ON t.k < u.k" ->
      Seq("[1, five]", "[1, two]", "[2, five]", "[3, five]", "[3, two]", "[null, five]"),
    "SELECT DISTINCT k FROM t" -> Seq("[1]", "[2]", "[3]", "[null]"),
    "SELECT a AS v FROM t UNION ALL SELECT k FROM u" ->
      Seq("[1]", "[1]", "[2]", "[2]", "[3]", "[4]", "[5]", "[null]", "[null]"),
    "SELECT a, ROW_NUMBER() OVER (PARTITION BY k ORDER BY a) AS rn, SUM(x) OVER (PARTITION BY k) AS sx FROM t" ->
      Seq("[1, 1, -1.0]", "[2, 1, 2.5]", "[3, 2, -1.0]", "[4, 1, null]", "[null, 1, 0.0]"))

  /** Every operator class the planner builds reads scrambled batches, and
    * every query answers as it does unscrambled. */
  @Test def everyOperatorReadsScrambledBatchesAndAnswersAlike(): Unit = {
    val before = Scramble.readers()
    val wrong = queries.flatMap { case (sql, expected) =>
      val q = SqlEngine.execute(sql, catalog, ExecutionOptions.Default)
      val rows = mutable.ArrayBuffer.empty[String]
      q.batches.foreach(b => cells(b).foreach(r => rows += r.mkString("[", ", ", "]")))
      if (rows.toSeq.sorted == expected) None else Some(s"$sql\n    gives ${rows.toSeq.sorted.mkString(" ")}")
    }
    assertTrue(s"answers unlike the engine's unscrambled:\n  ${wrong.mkString("\n  ")}", wrong.isEmpty)
    val read = Scramble.readers().map { case (k, v) => k -> (v - before.getOrElse(k, 0L)) }.filter(_._2 > 0)
    val operators = Seq("FilterExec", "ProjectExec", "LocalLimitExec", "GlobalLimitExec", "OffsetExec",
      "HashAggregateExec", "HashJoinExec", "TopNExec", "SortExec", "DistinctExec", "ExchangeExec", "WindowExec",
      "UnionExec", Scramble.Consumer)
    val missing = operators.filterNot(read.contains)
    assertTrue(s"no scrambled batch reached ${missing.mkString(", ")}; read: $read", missing.isEmpty)
  }
}

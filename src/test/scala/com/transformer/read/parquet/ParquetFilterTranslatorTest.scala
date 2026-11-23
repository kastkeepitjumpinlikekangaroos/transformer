package com.transformer.read.parquet

import com.transformer.core._
import com.transformer.sql.plan._
import com.transformer.write.parquet.{ParquetWriter => TParquetWriter}
import org.junit.Assert._
import org.junit.Test

import java.nio.file.Files

/** Two layers of coverage for the predicate translator:
  *
  *   1. Translator-level: each new shape (`IS NULL`, `IS NOT NULL`, `IN`,
  *      `NOT IN`, `BETWEEN`) translates to Some(FilterPredicate); the
  *      documented bailouts return None. Cheap, fully synthetic.
  *
  *   2. Correctness gate: for every new shape, materialize a parquet
  *      fixture with the column statistics needed to actually exercise
  *      row-group skipping, run the same predicate two ways — brute-force
  *      (no `withPushdownFilter`, applied in-memory) vs pushed
  *      (`withPushdownFilter(pred)`, then the same in-memory filter) — and
  *      assert the row sets are identical. Over-pruning is the silent
  *      failure mode the plan calls out, so this gate is non-negotiable
  *      for each new shape.
  *
  * The push-fired sanity check (raw-row count from the pushed reader is
  * strictly less than the unfiltered count) proves stats-level skipping
  * actually fired — without it a buggy translator that returns Some(predicate)
  * but matches every row group would still pass the correctness gate.
  */
class ParquetFilterTranslatorTest {

  private def col(name: String, dt: DataType, idx: Int = 0): ColRefExpr =
    ColRefExpr(idx, name, dt)
  private def lit(v: Any, dt: DataType): LitExpr = LitExpr(v, dt)
  private def and(l: Expr, r: Expr): BinOpExpr = BinOpExpr("AND", l, r, DataType.BooleanType)

  private def makeBatch(schema: Schema, rows: Seq[Seq[Any]]): ColumnarBatch = {
    val b = new ColumnarBatch(schema, rows.length max 1)
    rows.zipWithIndex.foreach { case (row, i) =>
      row.zipWithIndex.foreach { case (v, c) =>
        if (v == null) b.column(c).setNull(i) else b.column(c).setBoxed(i, v)
      }
    }
    b.setNumRows(rows.length)
    b
  }

  private def collectRows(view: CatalogView): Seq[Map[String, Any]] = {
    val buf = scala.collection.mutable.ArrayBuffer.empty[Map[String, Any]]
    (0 until view.numPartitions).foreach { p =>
      val it = view.readPartition(p)
      while (it.hasNext) {
        val b = it.next()
        var r = 0
        while (r < b.numRows) {
          val m = view.schema.fieldNames.zipWithIndex.map { case (n, i) =>
            n -> (if (b.column(i).isNull(r)) null else b.column(i).getBoxed(r))
          }.toMap
          buf += m
          r += 1
        }
      }
    }
    buf.toSeq
  }

  private def rawRowCount(view: CatalogView): Long = {
    var n = 0L
    (0 until view.numPartitions).foreach { p =>
      val it = view.readPartition(p)
      while (it.hasNext) { n += it.next().numRows; () }
    }
    n
  }

  // ─────────────────────────────────────────────────────────────────────
  // Translator-level: shape coverage.
  // ─────────────────────────────────────────────────────────────────────

  /** The rule a float comparison is pushed by. A file's statistics may leave
    * NaN out of a column's maximum, which the engine orders above every
    * number, so `>`, `>=` and `<>` on a FLOAT or DOUBLE column, each judged by
    * the maximum, are not pushed (decision 1 of plans/testing/22); `<`, `<=`
    * and `=` are. No comparison with a zero or NaN literal is pushed: a file
    * orders -0.0 below 0.0, which the engine calls equal, so `x = 0.0` could
    * drop a row group of -0.0s (plans/robustness/21). The swapped form is the
    * comparison it reads as: `1.5 > x` is `x < 1.5`. */
  @Test def aFloatComparisonPushesOnlyWhereNoBoundCanLeaveOutARowItHoldsFor(): Unit = {
    for (t <- Seq(DataType.DoubleType, DataType.FloatType); op <- Seq("=", "<>", "!=", "<", "<=", ">", ">=")) {
      def box(d: Double): Any = if (t == DataType.FloatType) java.lang.Float.valueOf(d.toFloat) else java.lang.Double.valueOf(d)
      def push(e: Expr) = ParquetFilterTranslator.translate(e)
      for (v <- Seq[Any](box(0.0), box(-0.0), box(Double.NaN)))
        assertEquals(s"$t $op $v", None, push(BinOpExpr(op, col("x", t), lit(v, t), DataType.BooleanType)))
      val pushed = Set("=", "<", "<=")
      for (v <- Seq(1.5, -1.5, Double.PositiveInfinity, Double.NegativeInfinity)) {
        assertEquals(s"$t $op $v", pushed(op), push(BinOpExpr(op, col("x", t), lit(box(v), t), DataType.BooleanType)).isDefined)
        val swapped = Map(">" -> "<", ">=" -> "<=", "<" -> ">", "<=" -> ">=").getOrElse(op, op)
        assertEquals(s"$v $op $t", pushed(swapped), push(BinOpExpr(op, lit(box(v), t), col("x", t), DataType.BooleanType)).isDefined)
      }
    }
  }

  /** A `NOT` is taken inward by the engine, each step an equivalence in
    * SQL's three-valued logic, to the comparison it negates, and no
    * translated predicate holds parquet-mr's `not`: its statistics filter
    * throws on one, which the scan took for "keep the group", so a `NOT`
    * pruned nothing and the order of a conjunction's sides decided what was
    * pruned (plans/testing/22, finding 3). A `LIKE` is pushed as the range of
    * strings that start with its prefix, which holds on more rows than the
    * `LIKE`, so its negation is not pushed. */
  @Test def aNotIsTakenInwardToWhatItNegates(): Unit = {
    val x = col("x", DataType.IntType)
    val f = col("f", DataType.DoubleType)
    val s = col("s", DataType.StringType)
    def cmp(op: String, c: ColRefExpr, v: Any): Expr = BinOpExpr(op, c, lit(v, c.dataType), DataType.BooleanType)
    def not(e: Expr): Expr = UnaryOpExpr("NOT", e, DataType.BooleanType)
    def or(l: Expr, r: Expr): Expr = BinOpExpr("OR", l, r, DataType.BooleanType)
    def in(c: ColRefExpr, negated: Boolean, vs: Any*): Expr = InListExpr(c, vs.map(lit(_, c.dataType)), negated)
    def like(p: String, negated: Boolean): Expr = LikeExpr(s, lit(p, DataType.StringType), negated, LikeSyntax.Default)
    def pushed(e: Expr): Option[String] = ParquetFilterTranslator.translate(e).map(_.toString)
    val computed = BinOpExpr(">", BinOpExpr("+", x, lit(1, DataType.IntType), DataType.IntType), lit(5, DataType.IntType),
      DataType.BooleanType)
    for ((negation, same) <- Seq[(Expr, Expr)](
        not(cmp("<", x, 5)) -> cmp(">=", x, 5), not(cmp("<=", x, 5)) -> cmp(">", x, 5),
        not(cmp(">", x, 5)) -> cmp("<=", x, 5), not(cmp(">=", x, 5)) -> cmp("<", x, 5),
        not(cmp("=", x, 5)) -> cmp("<>", x, 5), not(cmp("<>", x, 5)) -> cmp("=", x, 5),
        not(BinOpExpr(">", lit(5, DataType.IntType), x, DataType.BooleanType)) -> cmp(">=", x, 5),
        not(not(cmp("<", x, 5))) -> cmp("<", x, 5),
        not(IsNullExpr(x, negated = false)) -> IsNullExpr(x, negated = true),
        not(IsNullExpr(x, negated = true)) -> IsNullExpr(x, negated = false),
        not(in(x, negated = false, 1, 2)) -> and(cmp("<>", x, 1), cmp("<>", x, 2)),
        in(x, negated = true, 1, 2) -> and(cmp("<>", x, 1), cmp("<>", x, 2)),
        not(in(x, negated = true, 1, 2)) -> or(cmp("=", x, 1), cmp("=", x, 2)),
        not(and(cmp("<", x, 5), cmp(">", x, 9))) -> or(cmp(">=", x, 5), cmp("<=", x, 9)),
        not(or(cmp("<", x, 5), cmp(">", x, 9))) -> and(cmp(">=", x, 5), cmp("<=", x, 9)),
        // A conjunction keeps the side that translates; a disjunction needs both.
        not(or(cmp("<", x, 5), computed)) -> cmp(">=", x, 5),
        not(like("ab%", negated = true)) -> like("ab%", negated = false),
        // The float rule holds after the negation: `NOT (f > 1.5)` is `f <= 1.5`.
        not(cmp(">", f, 1.5)) -> cmp("<=", f, 1.5))) {
      assertTrue(s"$same", pushed(same).isDefined)
      assertEquals(s"$negation", pushed(same), pushed(negation))
    }
    for (e <- Seq(not(and(cmp("<", x, 5), computed)), not(like("ab%", negated = false)), like("ab%", negated = true),
        not(cmp("<", f, 1.5)), not(cmp("=", f, 1.5)), not(in(f, negated = false, 1.5))))
      assertEquals(s"$e", None, pushed(e))
    // parquet-mr's statistics filter throws on a `not`: none is made.
    for (e <- Seq(not(cmp("<", x, 5)), in(x, negated = true, 1, 2), not(or(cmp("<", x, 5), like("a%", negated = false)))))
      assertFalse(s"$e: ${pushed(e)}", pushed(e).exists(_.contains("not(")))
  }

  /** A constant the binder made is pushed as the literal it is: a CAST of a
    * literal, which the binder makes of a literal beside a column of a wider
    * type (`big = 5` binds as `big = CAST(5 AS BIGINT)`, `d > 5` as `d >
    * CAST(5 AS DOUBLE)`), worked out once by `Expr.constant`; and a minus over
    * one, as `-5` binds. Before, the translator matched a bare literal only,
    * and none of these pushed (plans/testing/22, finding 4). A negation the
    * engine refuses, of the least INT, is no constant. */
  @Test def aConstantTheBinderMadeIsPushedAsItsValue(): Unit = {
    val big = col("big", DataType.LongType)
    val d = col("d", DataType.DoubleType)
    val x = col("x", DataType.IntType)
    def pushed(e: Expr): Option[String] = ParquetFilterTranslator.translate(e).map(_.toString)
    def cmp(op: String, l: Expr, r: Expr): Expr = BinOpExpr(op, l, r, DataType.BooleanType)
    def cast(e: Expr, t: DataType): Expr = CastExpr(e, t)
    def neg(e: Expr): Expr = UnaryOpExpr("-", e, e.dataType)
    for ((bound, same) <- Seq[(Expr, Expr)](
        cmp("=", big, cast(lit(5, DataType.IntType), DataType.LongType)) -> cmp("=", big, lit(5L, DataType.LongType)),
        cmp("<", d, cast(lit(5, DataType.IntType), DataType.DoubleType)) -> cmp("<", d, lit(5.0, DataType.DoubleType)),
        cmp(">", cast(lit(5, DataType.IntType), DataType.LongType), big) -> cmp("<", big, lit(5L, DataType.LongType)),
        cmp("<", x, neg(lit(5, DataType.IntType))) -> cmp("<", x, lit(-5, DataType.IntType)),
        cmp("<", d, neg(lit(1.5, DataType.DoubleType))) -> cmp("<", d, lit(-1.5, DataType.DoubleType)),
        cmp("=", x, cast(lit("7", DataType.StringType), DataType.IntType)) -> cmp("=", x, lit(7, DataType.IntType)),
        InListExpr(big, Seq(cast(lit(1, DataType.IntType), DataType.LongType), lit(3L, DataType.LongType)), negated = false) ->
          InListExpr(big, Seq(lit(1L, DataType.LongType), lit(3L, DataType.LongType)), negated = false))) {
      assertTrue(s"$same", pushed(same).isDefined)
      assertEquals(s"$bound", pushed(same), pushed(bound))
    }
    // -(-2147483648) overflows, which the engine refuses: no constant.
    assertEquals(None, pushed(cmp("<", x, neg(lit(Int.MinValue, DataType.IntType)))))
    // A constant of another type than the column is read as is never pushed.
    assertEquals(None, pushed(cmp("<", x, lit(5L, DataType.LongType))))
  }

  /** A column the binder widened to meet a wider constant is pushed as a
    * comparison of the column with a value of its own type that holds for
    * exactly the same values, where the widening changes no value and keeps
    * their order: an INT read as a BIGINT or a DOUBLE, a FLOAT as a DOUBLE.
    * A BIGINT read as a DOUBLE is not exact past 2^53, and is not pushed; nor
    * is a bound an INT cannot hold, which holds for every value or none. */
  @Test def aColumnTheBinderWidenedExactlyIsPushedInItsOwnType(): Unit = {
    val x = col("x", DataType.IntType)
    val f = col("f", DataType.FloatType)
    val big = col("big", DataType.LongType)
    def pushed(e: Expr): Option[String] = ParquetFilterTranslator.translate(e).map(_.toString)
    def cmp(op: String, l: Expr, r: Expr): Expr = BinOpExpr(op, l, r, DataType.BooleanType)
    def wide(c: ColRefExpr, t: DataType): Expr = CastExpr(c, t)
    def long(v: Long): Expr = lit(v, DataType.LongType)
    def double(v: Double): Expr = lit(v, DataType.DoubleType)
    for ((bound, same) <- Seq[(Expr, Expr)](
        cmp("<", wide(x, DataType.LongType), long(5)) -> cmp("<", x, lit(5, DataType.IntType)),
        cmp(">=", wide(x, DataType.LongType), long(-2147483648L)) -> cmp(">=", x, lit(Int.MinValue, DataType.IntType)),
        // An INT against a fraction: `x > 2.5` is `x > 2`, `x >= 2.5` is `x >= 3`.
        cmp(">", wide(x, DataType.DoubleType), double(2.5)) -> cmp(">", x, lit(2, DataType.IntType)),
        cmp(">=", wide(x, DataType.DoubleType), double(2.5)) -> cmp(">=", x, lit(3, DataType.IntType)),
        cmp("<", wide(x, DataType.DoubleType), double(2.5)) -> cmp("<", x, lit(3, DataType.IntType)),
        cmp("<=", wide(x, DataType.DoubleType), double(2.5)) -> cmp("<=", x, lit(2, DataType.IntType)),
        cmp("=", wide(x, DataType.DoubleType), double(4.0)) -> cmp("=", x, lit(4, DataType.IntType)),
        cmp("<", wide(x, DataType.DoubleType), double(-2.5)) -> cmp("<", x, lit(-2, DataType.IntType)),
        // A FLOAT against a double no float holds: the least float above it
        // for `<`, the greatest below for `<=`.
        cmp("<", wide(f, DataType.DoubleType), double(0.1)) -> cmp("<", f, lit(0.1f, DataType.FloatType)),
        cmp("<=", wide(f, DataType.DoubleType), double(0.1)) ->
          cmp("<=", f, lit(Math.nextDown(0.1f), DataType.FloatType)),
        cmp("=", wide(f, DataType.DoubleType), double(0.5)) -> cmp("=", f, lit(0.5f, DataType.FloatType)),
        cmp("<", wide(f, DataType.DoubleType), double(1e300)) -> cmp("<", f, lit(Float.PositiveInfinity, DataType.FloatType)),
        cmp("<", wide(f, DataType.DoubleType), double(1e-50)) -> cmp("<", f, lit(Float.MinPositiveValue, DataType.FloatType)),
        // The swapped form and NOT.
        cmp("<", double(2.5), wide(x, DataType.DoubleType)) -> cmp(">", x, lit(2, DataType.IntType)),
        UnaryOpExpr("NOT", cmp(">", wide(x, DataType.DoubleType), double(2.5)), DataType.BooleanType) ->
          cmp("<=", x, lit(2, DataType.IntType)))) {
      assertTrue(s"$same", pushed(same).isDefined)
      assertEquals(s"$bound", pushed(same), pushed(bound))
    }
    for (e <- Seq(
        cmp("<", wide(x, DataType.LongType), long(3000000000L)),   // every INT: not pushed
        cmp(">", wide(x, DataType.LongType), long(3000000000L)),   // no INT
        cmp("=", wide(x, DataType.DoubleType), double(2.5)),       // no INT
        cmp("<>", wide(x, DataType.DoubleType), double(2.5)),      // every INT
        cmp("<", wide(x, DataType.DoubleType), double(Double.NaN)),
        cmp("<", wide(x, DataType.DoubleType), double(Double.PositiveInfinity)),
        cmp("=", wide(f, DataType.DoubleType), double(0.1)),       // no FLOAT is 0.1
        cmp(">", wide(f, DataType.DoubleType), double(0.5)),       // the float rule
        cmp("<", wide(big, DataType.DoubleType), double(1e18)),    // not exact past 2^53
        cmp("<", CastExpr(x, DataType.FloatType), lit(1.5f, DataType.FloatType))))  // past 2^24, not exact
      assertEquals(s"$e", None, pushed(e))
  }

  @Test def translatesIsNullOnIntColumn(): Unit = {
    val out = ParquetFilterTranslator.translate(
      IsNullExpr(col("x", DataType.IntType), negated = false))
    assertTrue("IS NULL on int should translate", out.isDefined)
  }

  @Test def translatesIsNotNullOnLongColumn(): Unit = {
    val out = ParquetFilterTranslator.translate(
      IsNullExpr(col("ts", DataType.LongType), negated = true))
    assertTrue("IS NOT NULL on long should translate", out.isDefined)
  }

  @Test def translatesIsNullOnAllSupportedTypes(): Unit = {
    val types = Seq[DataType](
      DataType.IntType, DataType.LongType, DataType.FloatType, DataType.DoubleType,
      DataType.BooleanType, DataType.StringType, DataType.BinaryType,
      DataType.DateType, DataType.TimestampType)
    types.foreach { t =>
      val isNullOut = ParquetFilterTranslator.translate(IsNullExpr(col("c", t), negated = false))
      val isNotNullOut = ParquetFilterTranslator.translate(IsNullExpr(col("c", t), negated = true))
      assertTrue(s"IS NULL on $t should translate", isNullOut.isDefined)
      assertTrue(s"IS NOT NULL on $t should translate", isNotNullOut.isDefined)
    }
  }

  @Test def doesNotTranslateIsNullOnDecimal(): Unit = {
    val out = ParquetFilterTranslator.translate(
      IsNullExpr(col("price", DataType.DecimalType(18, 4)), negated = false))
    assertTrue("IS NULL on decimal should remain residual", out.isEmpty)
  }

  @Test def doesNotTranslateIsNullOnComputedExpression(): Unit = {
    // `(a + 1) IS NULL` — child isn't a bare ColRef, must not push.
    val computed = BinOpExpr("+", col("a", DataType.IntType), lit(1, DataType.IntType), DataType.IntType)
    val out = ParquetFilterTranslator.translate(IsNullExpr(computed, negated = false))
    assertTrue(out.isEmpty)
  }

  @Test def translatesInListOnInts(): Unit = {
    val out = ParquetFilterTranslator.translate(
      InListExpr(col("x", DataType.IntType),
        Seq(lit(1, DataType.IntType), lit(5, DataType.IntType), lit(9, DataType.IntType)),
        negated = false))
    assertTrue("IN over int literals should translate", out.isDefined)
  }

  @Test def translatesInListOnStrings(): Unit = {
    val out = ParquetFilterTranslator.translate(
      InListExpr(col("c", DataType.StringType),
        Seq(lit("a", DataType.StringType), lit("b", DataType.StringType)),
        negated = false))
    assertTrue("IN over string literals should translate", out.isDefined)
  }

  @Test def translatesNotInList(): Unit = {
    val out = ParquetFilterTranslator.translate(
      InListExpr(col("x", DataType.IntType),
        Seq(lit(1, DataType.IntType), lit(2, DataType.IntType)),
        negated = true))
    assertTrue("NOT IN over literals should translate", out.isDefined)
  }

  @Test def doesNotTranslateInListWithNullLiteral(): Unit = {
    // SQL three-valued logic: `x IN (1, NULL, 3)` is NULL (not false) for x ∉ {1,3}.
    // Pushing as OR of equalities would over-prune.
    val out = ParquetFilterTranslator.translate(
      InListExpr(col("x", DataType.IntType),
        Seq(lit(1, DataType.IntType), lit(null, DataType.IntType), lit(3, DataType.IntType)),
        negated = false))
    assertTrue("IN with NULL literal must bail", out.isEmpty)
  }

  @Test def doesNotTranslateNotInListWithNullLiteral(): Unit = {
    val out = ParquetFilterTranslator.translate(
      InListExpr(col("x", DataType.IntType),
        Seq(lit(1, DataType.IntType), lit(null, DataType.IntType)),
        negated = true))
    assertTrue("NOT IN with NULL literal must bail", out.isEmpty)
  }

  @Test def doesNotTranslateInListWithNonLiteral(): Unit = {
    val items = Seq[Expr](
      lit(1, DataType.IntType),
      col("y", DataType.IntType))  // non-literal item
    val out = ParquetFilterTranslator.translate(
      InListExpr(col("x", DataType.IntType), items, negated = false))
    assertTrue("IN with a non-literal item must bail", out.isEmpty)
  }

  @Test def doesNotTranslateEmptyInList(): Unit = {
    val out = ParquetFilterTranslator.translate(
      InListExpr(col("x", DataType.IntType), Seq.empty, negated = false))
    assertTrue(out.isEmpty)
  }

  @Test def translatesBetweenAsAndOfRangePredicates(): Unit = {
    // BETWEEN is lowered to `c >= lo AND c <= hi` by LogicalBuilder, so it
    // hits the AND-then-compareToLiteral path. Lock that in here so a future
    // refactor that breaks the lowering doesn't silently drop pushdown for
    // BETWEEN queries.
    val between = and(
      BinOpExpr(">=", col("x", DataType.IntType), lit(10, DataType.IntType), DataType.BooleanType),
      BinOpExpr("<=", col("x", DataType.IntType), lit(20, DataType.IntType), DataType.BooleanType))
    assertTrue("BETWEEN-shaped AND of >= / <= should translate", ParquetFilterTranslator.translate(between).isDefined)
  }

  @Test def translatesMixedAndOfOldAndNewShapes(): Unit = {
    // The polymarket stg_orderbook query shape: a chain of IS NOT NULL
    // followed by range comparisons. Every conjunct should land.
    val pred = and(
      and(
        IsNullExpr(col("c", DataType.LongType), negated = true),  // IS NOT NULL
        BinOpExpr(">", col("c", DataType.LongType), lit(100L, DataType.LongType), DataType.BooleanType)),
      InListExpr(col("s", DataType.StringType),
        Seq(lit("a", DataType.StringType), lit("b", DataType.StringType)),
        negated = false))
    assertTrue(ParquetFilterTranslator.translate(pred).isDefined)
  }

  // ─────────────────────────────────────────────────────────────────────
  // Correctness gate: brute-force vs pushed must produce identical row sets.
  //
  // Fixture layout (three files → three row groups, scoped to make the
  // statistics filter actually fire):
  //   - low.parquet:        n in [0..99], no nulls in c
  //   - high_nulls.parquet: n in [200..299], c is all null
  //   - mixed.parquet:      n in [400..499], every fifth row's c is null
  //
  // Stats facts that the translator relies on:
  //   - low has numNulls = 0   → `c IS NULL` drops it.
  //   - high_nulls has numNulls = numRows → `c IS NOT NULL` drops it.
  //   - mixed straddles both → keeps in both predicates.
  //   - n ranges are disjoint → `n IN (...)` skips groups whose stats
  //     don't cover any of the literals.
  // ─────────────────────────────────────────────────────────────────────

  private val fixtureSchema = Schema(
    Field("n", DataType.IntType),
    Field("c", DataType.StringType))

  private def buildFixture(): java.nio.file.Path = {
    val dir = Files.createTempDirectory("pq-pushdown-translator-")
    TParquetWriter.writeAll(dir.resolve("low.parquet"), fixtureSchema,
      Iterator(makeBatch(fixtureSchema, (0 until 100).map(i => Seq[Any](i, s"v$i")))))
    TParquetWriter.writeAll(dir.resolve("high_nulls.parquet"), fixtureSchema,
      Iterator(makeBatch(fixtureSchema, (200 until 300).map(i => Seq[Any](i, null)))))
    TParquetWriter.writeAll(dir.resolve("mixed.parquet"), fixtureSchema,
      Iterator(makeBatch(fixtureSchema, (400 until 500).map(i =>
        Seq[Any](i, if (i % 5 == 0) null else s"v$i")))))
    dir
  }

  /** Filter rows in-memory by exhaustively evaluating `pred` against each row.
    * Bypasses the SQL planner entirely so we have a "ground truth" the
    * pushdown variant can be compared against.
    */
  private def applyInMemory(rows: Seq[Map[String, Any]], pred: Map[String, Any] => Boolean): Seq[Map[String, Any]] =
    rows.filter(pred)

  /** Brute-force vs pushed identity check. `pred` is the transformer Expr we
    * push; `inMemoryFilter` is the equivalent predicate in Scala. Asserts:
    *   - pushed reader returned `Some` (the translator actually accepted the shape);
    *   - pushed reader's raw row count is STRICTLY less than the full count
    *     (otherwise pushdown didn't fire and the test isn't proving anything);
    *   - row sets after applying the in-memory filter are identical.
    */
  private def assertPushdownAgreesWithBruteForce(
      dir: java.nio.file.Path,
      pred: Expr,
      inMemoryFilter: Map[String, Any] => Boolean,
      expectStrictSkip: Boolean = true): Unit = {
    val reader = ParquetReader.fromPath(dir.toString)
    val bruteRows = applyInMemory(collectRows(reader), inMemoryFilter).toSet
    val pushed = reader.withPushdownFilter(pred).getOrElse(
      fail(s"expected predicate to translate: $pred").asInstanceOf[CatalogView])
    val pushedRowsRaw = collectRows(pushed)
    val pushedRows = applyInMemory(pushedRowsRaw, inMemoryFilter).toSet
    if (expectStrictSkip) {
      assertTrue(
        s"pushdown didn't fire: pushed raw count ${pushedRowsRaw.size} == unfiltered ${rawRowCount(reader)}",
        pushedRowsRaw.size.toLong < rawRowCount(reader))
    }
    assertEquals("brute-force and pushed row sets must match", bruteRows, pushedRows)
  }

  // ─────────────────────────────────────────────────────────────────────
  // Temporal literals. CURRENT_DATE and `{d '...'}` bind to a LocalDate,
  // CURRENT_TIMESTAMP to an Instant; the translator cast both to Number.
  // ─────────────────────────────────────────────────────────────────────

  @Test def translatesDateLiteralAsEpochDays(): Unit = {
    val day = java.time.LocalDate.of(2026, 1, 1)
    def lessThan(v: Any) = ParquetFilterTranslator.translate(
      BinOpExpr("<", col("d", DataType.DateType), lit(v, DataType.DateType), DataType.BooleanType))
    val asDate = lessThan(day)
    assertTrue(asDate.isDefined)
    assertEquals(lessThan(day.toEpochDay.toInt).toString, asDate.toString)
  }

  @Test def doesNotTranslateTimestampComparisons(): Unit = {
    // A parquet TIMESTAMP's statistics are in the unit its file stores, which
    // varies by file (and INT96 is no INT64), so a skip decided in
    // microseconds could be wrong; the residual filter decides. That holds
    // for a count of microseconds as much as for an Instant.
    val now = java.time.Instant.parse("2026-01-01T00:00:00Z")
    for (v <- Seq[Any](now, java.lang.Long.valueOf(1767225600000000L))) {
      assertEquals(None, ParquetFilterTranslator.translate(
        BinOpExpr(">", col("ts", DataType.TimestampType), lit(v, DataType.TimestampType), DataType.BooleanType)))
      assertEquals(None, ParquetFilterTranslator.translate(
        InListExpr(col("ts", DataType.TimestampType), Seq(lit(v, DataType.TimestampType)), negated = false)))
    }
  }

  @Test def translatesAStringRangeOnlyWhereBothOrdersAgree(): Unit = {
    // Statistics order strings by code point, the engine by UTF-16 code unit;
    // they agree on every comparison against a literal below the surrogates
    // (`parquet_external_format_test` has the query that lost a row).
    def range(op: String, v: String) = ParquetFilterTranslator.translate(
      BinOpExpr(op, col("s", DataType.StringType), lit(v, DataType.StringType), DataType.BooleanType))
    for (op <- Seq("<", "<=", ">", ">=")) {
      assertTrue(op, range(op, "abc \u00e9\u65e5\ud7ff").isDefined)
      assertEquals(op, None, range(op, "\ufffd"))
      assertEquals(op, None, range(op, "a\ue000"))
      assertEquals(op, None, range(op, "\ud83d\ude00"))
    }
    assertTrue(range("=", "\ud83d\ude00").isDefined)
    assertTrue(range("<>", "\ufffd").isDefined)
    assertTrue(ParquetFilterTranslator.translate(InListExpr(col("s", DataType.StringType),
      Seq(lit("\ufffd", DataType.StringType), lit("\ud83d\ude00", DataType.StringType)), negated = false)).isDefined)
  }

  /** U+D7FF is the last character below the surrogates and U+D800 the first
    * that is not: a range against a literal that holds U+D800 is not pushed.
    * A STRING holds no lone surrogate, but the translator judges the literal
    * it is given. */
  @Test def aStringRangeStopsPushingAtTheFirstSurrogate(): Unit = {
    def lessThan(v: String) = ParquetFilterTranslator.translate(
      BinOpExpr("<", col("s", DataType.StringType), lit(v, DataType.StringType), DataType.BooleanType))
    assertTrue(lessThan("a" + 0xD7FF.toChar).isDefined)
    assertEquals(None, lessThan("a" + 0xD800.toChar))
  }

  @Test def dateLiteralPushdownMatchesBruteForce(): Unit = {
    val schema = Schema(Field("d", DataType.DateType))
    val dir = Files.createTempDirectory("pq-pushdown-dates-")
    // Three files, three disjoint months, so a date bound skips whole files.
    for ((name, month) <- Seq("jan" -> 1, "mar" -> 3, "may" -> 5))
      TParquetWriter.writeAll(dir.resolve(s"$name.parquet"), schema,
        Iterator(makeBatch(schema, (1 to 28).map(day => Seq[Any](java.time.LocalDate.of(2026, month, day))))))
    val cutoff = java.time.LocalDate.of(2026, 2, 1)
    val pred = BinOpExpr("<", col("d", DataType.DateType), lit(cutoff, DataType.DateType), DataType.BooleanType)
    assertPushdownAgreesWithBruteForce(dir, pred, row => row("d").asInstanceOf[java.time.LocalDate].isBefore(cutoff))
  }

  @Test def isNullPushdownMatchesBruteForce(): Unit = {
    val dir = buildFixture()
    // c IS NULL: drops the low.parquet group (numNulls=0), keeps the other two.
    val pred = IsNullExpr(col("c", DataType.StringType, idx = 1), negated = false)
    assertPushdownAgreesWithBruteForce(dir, pred, row => row("c") == null)
  }

  @Test def isNotNullPushdownMatchesBruteForce(): Unit = {
    val dir = buildFixture()
    // c IS NOT NULL: drops high_nulls (all-null group), keeps the other two.
    val pred = IsNullExpr(col("c", DataType.StringType, idx = 1), negated = true)
    assertPushdownAgreesWithBruteForce(dir, pred, row => row("c") != null)
  }

  @Test def inListPushdownMatchesBruteForce(): Unit = {
    val dir = buildFixture()
    // n IN (5, 50, 95): all three literals fall in [0..99]. Stats for low's
    // [0..99] keep it; the other two groups' stats prove non-match → skip.
    val pred = InListExpr(col("n", DataType.IntType, idx = 0),
      Seq(lit(5, DataType.IntType), lit(50, DataType.IntType), lit(95, DataType.IntType)),
      negated = false)
    val want = Set(5, 50, 95)
    assertPushdownAgreesWithBruteForce(dir, pred, row => want.contains(row("n").asInstanceOf[Int]))
  }

  @Test def notInListPushdownMatchesBruteForce(): Unit = {
    val dir = buildFixture()
    // n NOT IN (200, 210, 220): stats prove the high_nulls [200..299] group
    // MAY contain matches (so it must be kept); the low [0..99] and mixed
    // [400..499] groups' min/max prove no value equals 200/210/220 → the
    // NOT-of-OR-of-eq predicate is satisfied for every row in those groups.
    //
    // parquet-mr's StatisticsFilter is conservative on NOT — it'll typically
    // keep all groups for a wrapped NOT. So we don't require a strict skip
    // here, just correctness.
    val pred = InListExpr(col("n", DataType.IntType, idx = 0),
      Seq(lit(200, DataType.IntType), lit(210, DataType.IntType), lit(220, DataType.IntType)),
      negated = true)
    val excl = Set(200, 210, 220)
    assertPushdownAgreesWithBruteForce(dir, pred,
      row => !excl.contains(row("n").asInstanceOf[Int]),
      expectStrictSkip = false)
  }

  @Test def betweenPushdownMatchesBruteForce(): Unit = {
    val dir = buildFixture()
    // n BETWEEN 50 AND 250: drops mixed [400..499] entirely; low and
    // high_nulls survive stats and get row-level checked.
    val pred = and(
      BinOpExpr(">=", col("n", DataType.IntType, idx = 0), lit(50, DataType.IntType), DataType.BooleanType),
      BinOpExpr("<=", col("n", DataType.IntType, idx = 0), lit(250, DataType.IntType), DataType.BooleanType))
    assertPushdownAgreesWithBruteForce(dir, pred, row => {
      val n = row("n").asInstanceOf[Int]
      n >= 50 && n <= 250
    })
  }

  @Test def isNotNullCombinedWithRangePushdownMatchesBruteForce(): Unit = {
    val dir = buildFixture()
    // Mimics the polymarket stg_orderbook shape: `c IS NOT NULL AND n > N`.
    // Both conjuncts push; stats drop high_nulls (numNulls = numRows) on
    // the first conjunct and low (max=99 < 150) on the second.
    val pred = and(
      IsNullExpr(col("c", DataType.StringType, idx = 1), negated = true),
      BinOpExpr(">", col("n", DataType.IntType, idx = 0), lit(150, DataType.IntType), DataType.BooleanType))
    assertPushdownAgreesWithBruteForce(dir, pred,
      row => row("c") != null && row("n").asInstanceOf[Int] > 150)
  }

  @Test def inListOutsideAllGroupsDropsEverything(): Unit = {
    // Sanity: IN over values that no row group can contain skips every group.
    val dir = buildFixture()
    val pred = InListExpr(col("n", DataType.IntType, idx = 0),
      Seq(lit(9999, DataType.IntType), lit(8888, DataType.IntType)),
      negated = false)
    val reader = ParquetReader.fromPath(dir.toString)
    val pushed = reader.withPushdownFilter(pred).getOrElse(
      fail("expected IN to translate").asInstanceOf[CatalogView])
    // Every row group's stats prove it can't satisfy n IN (9999, 8888) → all
    // three groups skip and the iterator produces no rows.
    assertEquals(0L, rawRowCount(pushed))
  }

  /** The translator's edges no other test meets (plans/testing/33, W2): NOT
    * over a comparison written either way round pushes the inverse; the
    * negation of the least INT or BIGINT is no constant here, and pushes
    * nothing; a FLOAT column read as a DOUBLE against a constant no float
    * equals pushes `<` and `<=` with the bound moved to keep every row, and
    * no `=`; a LIKE pattern ending in its escape pushes nothing. */
  @Test def theTranslatorsEdgesNoOtherTestMeets(): Unit = {
    def pushed(e: Expr): Option[String] = ParquetFilterTranslator.translate(e).map(_.toString)
    def cmp(op: String, l: Expr, r: Expr): Expr = BinOpExpr(op, l, r, DataType.BooleanType)
    def not(e: Expr): Expr = UnaryOpExpr("NOT", e, DataType.BooleanType)
    val i = col("i", DataType.IntType)
    val five = lit(5, DataType.IntType)
    assertEquals(pushed(cmp(">=", i, five)), pushed(not(cmp("<", i, five))))
    assertEquals(pushed(cmp("<=", i, five)), pushed(not(cmp("<", five, i))))
    val l = col("l", DataType.LongType)
    assertEquals(None, pushed(cmp("=", i, UnaryOpExpr("-", lit(Int.MinValue, DataType.IntType), DataType.IntType))))
    assertEquals(None, pushed(cmp("=", l, UnaryOpExpr("-", lit(Long.MinValue, DataType.LongType), DataType.LongType))))
    assertTrue(pushed(cmp("=", l, UnaryOpExpr("-", lit(7L, DataType.LongType), DataType.LongType))).isDefined)
    val f = CastExpr(col("f", DataType.FloatType), DataType.DoubleType)
    val third = lit(1.0 / 3, DataType.DoubleType)
    for (op <- Seq("<", "<=", ">", ">="))
      assertTrue(op, pushed(cmp(op, f, third)).isDefined || op == ">" || op == ">=")
    assertEquals(None, pushed(cmp("=", f, third)))
    assertTrue(pushed(cmp("=", f, lit(0.5, DataType.DoubleType))).isDefined)
    val s = col("s", DataType.StringType)
    assertEquals(None, pushed(LikeExpr(s, lit("ab\\", DataType.StringType), negated = false, LikeSyntax.Default)))
  }
}

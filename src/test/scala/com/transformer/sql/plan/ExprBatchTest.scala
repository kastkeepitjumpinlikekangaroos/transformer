package com.transformer.sql.plan

import com.transformer.core._
import org.junit.Assert._
import org.junit.Test

import java.util

/** Parity tests for [[Expr.evalVec]] overrides.
  *
  * Each test builds a [[ColumnarBatch]] with controlled values and NULL
  * placements, evaluates an [[Expr]] both row-by-row via [[Expr.eval]] and
  * batch-at-a-time via [[Expr.evalVec]], and asserts the two paths produce
  * the same value (or both NULL) at every row.
  *
  * Why this exists: the codebase used to have no such test. `evalVec`
  * overrides were validated only indirectly through [[com.transformer.sql.exec.SqlEngine]]
  * end-to-end cases — which made every new override a correctness gamble.
  * This suite is the gate: any subtype that overrides `evalVec` MUST add a
  * parity case here before merging.
  *
  * Conventions:
  *   - N=64 rows so loops are large enough to exercise pattern dispatch but
  *     small enough to inspect on failure.
  *   - NULL placements: none, every-other, all.
  *   - Result comparison normalizes to the declared `dataType` so cross-numeric
  *     boxings compare equal — e.g. an `Integer` from `eval` against a value
  *     declared `LongType`, or the `LocalDate` / epoch-day forms of a Date.
  *     FloatType arithmetic narrows to Float in BOTH paths now (`Ops.arith`
  *     narrows per node to match FloatVector's narrow-on-store), so those
  *     already agree before normalization.
  */
class ExprBatchTest {

  private val N = 64

  // ---------------------------------------------------------------------------
  // Column builders. Each `nullAt: Int => Boolean` predicate decides nullness
  // per row independently from the value generator.
  // ---------------------------------------------------------------------------

  private def intCol(values: Int => Int, nullAt: Int => Boolean = _ => false): IntVector = {
    val arr = new Array[Int](N)
    val nulls = new util.BitSet(N)
    var i = 0
    while (i < N) { if (nullAt(i)) nulls.set(i) else arr(i) = values(i); i += 1 }
    new IntVector(arr, nulls, N)
  }

  private def longCol(values: Int => Long, nullAt: Int => Boolean = _ => false): LongVector = {
    val arr = new Array[Long](N)
    val nulls = new util.BitSet(N)
    var i = 0
    while (i < N) { if (nullAt(i)) nulls.set(i) else arr(i) = values(i); i += 1 }
    new LongVector(arr, nulls, N)
  }

  private def floatCol(values: Int => Float, nullAt: Int => Boolean = _ => false): FloatVector = {
    val arr = new Array[Float](N)
    val nulls = new util.BitSet(N)
    var i = 0
    while (i < N) { if (nullAt(i)) nulls.set(i) else arr(i) = values(i); i += 1 }
    new FloatVector(arr, nulls, N)
  }

  private def doubleCol(values: Int => Double, nullAt: Int => Boolean = _ => false): DoubleVector = {
    val arr = new Array[Double](N)
    val nulls = new util.BitSet(N)
    var i = 0
    while (i < N) { if (nullAt(i)) nulls.set(i) else arr(i) = values(i); i += 1 }
    new DoubleVector(arr, nulls, N)
  }

  private def boolCol(values: Int => Boolean, nullAt: Int => Boolean = _ => false): BooleanVector = {
    val arr = new Array[Boolean](N)
    val nulls = new util.BitSet(N)
    var i = 0
    while (i < N) { if (nullAt(i)) nulls.set(i) else arr(i) = values(i); i += 1 }
    new BooleanVector(arr, nulls, N)
  }

  private def stringCol(values: Int => String, nullAt: Int => Boolean = _ => false): StringVector = {
    val arr = new Array[String](N)
    var i = 0
    while (i < N) { arr(i) = if (nullAt(i)) null else values(i); i += 1 }
    new StringVector(arr, N)
  }

  private def decCol(dt: DataType.DecimalType, values: Int => String, nullAt: Int => Boolean = _ => false): DecimalVector = {
    val arr = new Array[java.math.BigDecimal](N)
    var i = 0
    while (i < N) { if (!nullAt(i)) arr(i) = new java.math.BigDecimal(values(i)); i += 1 }
    new DecimalVector(arr, dt.precision, dt.scale, N)
  }

  private def binCol(values: Int => Array[Byte], nullAt: Int => Boolean = _ => false): BinaryVector = {
    val arr = new Array[Array[Byte]](N)
    var i = 0
    while (i < N) { if (!nullAt(i)) arr(i) = values(i); i += 1 }
    new BinaryVector(arr, N)
  }

  /** Build a batch from a list of (fieldName, column) pairs in order. */
  private def batch(cols: (String, ColumnVector)*): ColumnarBatch = {
    val schema = Schema(cols.iterator.map { case (n, c) => Field(n, c.dataType) }.toVector)
    ColumnarBatch.fromColumns(schema, cols.iterator.map(_._2).toArray, N)
  }

  // ---------------------------------------------------------------------------
  // Null mask predicates.
  // ---------------------------------------------------------------------------

  private val EveryOther: Int => Boolean = _ % 2 == 0
  private val AllNulls: Int => Boolean = _ => true

  // ---------------------------------------------------------------------------
  // Floating-point values on which a naive IEEE implementation and the
  // `java.lang.Double.compare` total order disagree, plus enough ordinary
  // values around them for the comparisons to have something to order. Eight
  // entries so a 64-row batch can carry every ordered pair.
  // ---------------------------------------------------------------------------

  private val SpecialDoubles: Seq[Double] = Seq(
    Double.NaN, 0.0, -0.0, 1.0, -1.0,
    Double.PositiveInfinity, Double.NegativeInfinity, 3.5)

  private val SpecialFloats: Seq[Float] = Seq(
    Float.NaN, 0.0f, -0.0f, 1.0f, -1.0f,
    Float.PositiveInfinity, Float.NegativeInfinity, 3.5f)

  // ---------------------------------------------------------------------------
  // Parity assertion.
  //
  // `eval` returns the operand's declared boxed shape (e.g. java.lang.Long for
  // LongType, java.lang.Float for arithmetic on FloatType — `Ops.arith` narrows
  // per node to match FloatVector). `evalVec` returns a vector typed by
  // `expr.dataType`, whose `getBoxed` returns the type matching that schema.
  // Normalize both to `expr.dataType` before comparing so the parity check
  // reflects the value a downstream batch would actually see.
  // ---------------------------------------------------------------------------

  private def assertParity(expr: Expr, b: ColumnarBatch): Unit = {
    val vec = expr.evalVec(b)
    assertEquals(s"evalVec.dataType for $expr", expr.dataType, vec.dataType)
    val n = b.numRows
    var i = 0
    while (i < n) {
      val byEval: Any = expr.eval(b, i)
      val byVec: Any = if (vec.isNull(i)) null else vec.getBoxed(i)
      val normEval = normalize(byEval, expr.dataType)
      val normVec = normalize(byVec, expr.dataType)
      val ok = (normEval == null && normVec == null) ||
        (normEval != null && normVec != null && normEval == normVec)
      if (!ok) {
        fail(
          s"parity mismatch at row $i for $expr (dt=${expr.dataType}): " +
            s"eval=$byEval (norm=$normEval, ${classOf(byEval)}) vs " +
            s"vec=$byVec (norm=$normVec, ${classOf(byVec)})"
        )
      }
      i += 1
    }
  }

  private def classOf(v: Any): String = if (v == null) "null" else v.getClass.getName

  /** A simple CASE and a BETWEEN whose operand is read once (the binder's
    * forms for one that reads RAND()) read a WHEN and a bound on a NULL
    * operand's row as their searched forms do: one that fails there fails the
    * row on both paths. The row path skipped them on such a row and answered
    * the ELSE or NULL where the vector path, evaluating the searched form,
    * failed (`fuzz:expr_parity_fuzz_campaign`, seed 20261113272232, a NULL
    * BIGINT operand beside a WHEN of `CAST('' AS BIGINT)`; plans/testing/27,
    * W4's forms). */
  @Test def aFormReadOnceReadsItsWhenAndBoundOnANullOperandsRowAsItsSearchedFormDoes(): Unit = {
    val b = batch("x" -> longCol(i => i.toLong, _ => true), "y" -> longCol(i => (i % 3).toLong))
    val operand = ColRefExpr(0, "x", DataType.LongType)
    val failing = CastExpr(LitExpr("", DataType.StringType), DataType.LongType)
    val switch = SwitchCaseExpr(operand, Seq(SwitchBranch(DataType.LongType, failing, LitExpr(1, DataType.IntType)),
      SwitchBranch(DataType.LongType, LitExpr(0L, DataType.LongType), LitExpr(2, DataType.IntType))),
      Some(LitExpr(3, DataType.IntType)), DataType.IntType)
    val between = BetweenExpr(operand, failing, LitExpr(5L, DataType.LongType))
    Seq[Expr](switch, between).foreach { e =>
      val byVec = scala.util.Try(e.evalVec(b))
      val byRow = scala.util.Try((0 until N).map(e.eval(b, _)))
      assertTrue(s"$e: the vector path fails, $byVec", byVec.isFailure)
      assertTrue(s"$e: the row path fails as the vector path does, $byRow", byRow.isFailure)
    }
    // Where the WHEN and the bounds read, the two answer alike, a NULL
    // operand taking the ELSE and a BETWEEN of it NULL.
    val y = ColRefExpr(1, "y", DataType.LongType)
    assertParity(SwitchCaseExpr(operand, Seq(SwitchBranch(DataType.LongType, y, LitExpr(1, DataType.IntType))),
      Some(LitExpr(3, DataType.IntType)), DataType.IntType), b)
    assertParity(BetweenExpr(operand, y, LitExpr(5L, DataType.LongType)), b)
    assertParity(BetweenExpr(y, LitExpr(1L, DataType.LongType), operand), b)
  }

  private def normalize(v: Any, dt: DataType): Any = {
    if (v == null) return null
    dt match {
      case DataType.IntType => v.asInstanceOf[Number].intValue
      case DataType.LongType => v.asInstanceOf[Number].longValue
      case DataType.FloatType => v.asInstanceOf[Number].floatValue
      case DataType.DoubleType => v.asInstanceOf[Number].doubleValue
      case DataType.BooleanType =>
        v match {
          case b: Boolean => b
          case b: java.lang.Boolean => b.booleanValue
          case _ => v
        }
      case DataType.DateType =>
        v match {
          case d: java.time.LocalDate => d.toEpochDay.toInt
          case n: Number => n.intValue
          case _ => v
        }
      case DataType.TimestampType =>
        v match {
          case i: java.time.Instant => i.getEpochSecond * 1000000L + i.getNano / 1000L
          case n: Number => n.longValue
          case _ => v
        }
      case _ => v
    }
  }

  // ===========================================================================
  // LitExpr
  // ===========================================================================

  @Test def litExprIntPrimitive(): Unit = {
    val b = batch("x" -> intCol(_ => 0))
    assertParity(LitExpr(42, DataType.IntType), b)
  }

  @Test def litExprLongPrimitive(): Unit = {
    val b = batch("x" -> intCol(_ => 0))
    assertParity(LitExpr(Long.MaxValue, DataType.LongType), b)
  }

  @Test def litExprFloatPrimitive(): Unit = {
    val b = batch("x" -> intCol(_ => 0))
    assertParity(LitExpr(3.14f, DataType.FloatType), b)
  }

  @Test def litExprDoublePrimitive(): Unit = {
    val b = batch("x" -> intCol(_ => 0))
    assertParity(LitExpr(2.71828, DataType.DoubleType), b)
  }

  @Test def litExprBoolPrimitive(): Unit = {
    val b = batch("x" -> intCol(_ => 0))
    assertParity(LitExpr(true, DataType.BooleanType), b)
    assertParity(LitExpr(false, DataType.BooleanType), b)
  }

  @Test def litExprString(): Unit = {
    val b = batch("x" -> intCol(_ => 0))
    assertParity(LitExpr("hello", DataType.StringType), b)
    assertParity(LitExpr("", DataType.StringType), b)
  }

  @Test def litExprNullOfEachType(): Unit = {
    val b = batch("x" -> intCol(_ => 0))
    Seq(DataType.IntType, DataType.LongType, DataType.FloatType, DataType.DoubleType,
        DataType.BooleanType, DataType.StringType, DataType.DateType).foreach { dt =>
      assertParity(LitExpr(null, dt), b)
    }
  }

  // ===========================================================================
  // ColRefExpr — each column type, with/without nulls
  // ===========================================================================

  @Test def colRefIntNoNulls(): Unit = {
    val b = batch("x" -> intCol(i => i * 2))
    assertParity(ColRefExpr(0, "x", DataType.IntType), b)
  }

  @Test def colRefIntMixedNulls(): Unit = {
    val b = batch("x" -> intCol(i => i * 2, EveryOther))
    assertParity(ColRefExpr(0, "x", DataType.IntType), b)
  }

  @Test def colRefLongMixedNulls(): Unit = {
    val b = batch("x" -> longCol(i => i.toLong * 100L, EveryOther))
    assertParity(ColRefExpr(0, "x", DataType.LongType), b)
  }

  @Test def colRefFloatMixedNulls(): Unit = {
    val b = batch("x" -> floatCol(i => i * 1.5f, EveryOther))
    assertParity(ColRefExpr(0, "x", DataType.FloatType), b)
  }

  @Test def colRefDoubleMixedNulls(): Unit = {
    val b = batch("x" -> doubleCol(i => i * 1.5, EveryOther))
    assertParity(ColRefExpr(0, "x", DataType.DoubleType), b)
  }

  @Test def colRefBoolMixedNulls(): Unit = {
    val b = batch("x" -> boolCol(i => i % 3 == 0, EveryOther))
    assertParity(ColRefExpr(0, "x", DataType.BooleanType), b)
  }

  @Test def colRefStringMixedNulls(): Unit = {
    val b = batch("x" -> stringCol(i => s"row$i", EveryOther))
    assertParity(ColRefExpr(0, "x", DataType.StringType), b)
  }

  @Test def colRefAllNulls(): Unit = {
    val b = batch("x" -> intCol(_ => 0, AllNulls))
    assertParity(ColRefExpr(0, "x", DataType.IntType), b)
  }

  // ===========================================================================
  // CastExpr — representative pairs from each numeric/string axis
  // ===========================================================================

  @Test def castIntToLong(): Unit = {
    val b = batch("x" -> intCol(i => i, EveryOther))
    assertParity(CastExpr(ColRefExpr(0, "x", DataType.IntType), DataType.LongType), b)
  }

  @Test def castIntToDouble(): Unit = {
    val b = batch("x" -> intCol(i => i))
    assertParity(CastExpr(ColRefExpr(0, "x", DataType.IntType), DataType.DoubleType), b)
  }

  @Test def castLongToInt(): Unit = {
    val b = batch("x" -> longCol(i => i.toLong, EveryOther))
    assertParity(CastExpr(ColRefExpr(0, "x", DataType.LongType), DataType.IntType), b)
  }

  @Test def castDoubleToFloat(): Unit = {
    val b = batch("x" -> doubleCol(i => i * 0.5, EveryOther))
    assertParity(CastExpr(ColRefExpr(0, "x", DataType.DoubleType), DataType.FloatType), b)
  }

  @Test def castDoubleToLong(): Unit = {
    val b = batch("x" -> doubleCol(i => i * 1.7))
    assertParity(CastExpr(ColRefExpr(0, "x", DataType.DoubleType), DataType.LongType), b)
  }

  @Test def castIntToString(): Unit = {
    val b = batch("x" -> intCol(i => i, EveryOther))
    assertParity(CastExpr(ColRefExpr(0, "x", DataType.IntType), DataType.StringType), b)
  }

  @Test def castBoolToInt(): Unit = {
    val b = batch("x" -> boolCol(i => i % 2 == 0))
    assertParity(CastExpr(ColRefExpr(0, "x", DataType.BooleanType), DataType.IntType), b)
  }

  /** CAST to DATE and TIMESTAMP from text with every seventh row NULL, and
    * between the two types. `normalize` maps a date to its epoch day, so the
    * strict check that follows matters: an epoch-day Int from `eval` passed
    * parity here while comparing unequal to a date column's LocalDate on the
    * row path. */
  @Test def castToDateAndTimestampBoxLikeTheVector(): Unit = {
    val b = batch(
      "day" -> stringCol(i => f"2026-01-${i % 28 + 1}%02d", _ % 7 == 0),
      "at" -> stringCol(i => f"2026-01-${i % 28 + 1}%02d 05:30:${i % 60}%02d", _ % 7 == 0))
    val ts = CastExpr(ColRefExpr(1, "at", DataType.StringType), DataType.TimestampType)
    val date = CastExpr(ColRefExpr(0, "day", DataType.StringType), DataType.DateType)
    for (cast <- Seq(ts, date, CastExpr(ts, DataType.DateType), CastExpr(date, DataType.TimestampType))) {
      assertParity(cast, b)
      val vec = cast.evalVec(b)
      (0 until b.numRows).filterNot(vec.isNull).foreach(i => assertEquals(s"$cast at row $i", vec.getBoxed(i), cast.eval(b, i)))
    }
  }

  /** A decimal cast to another DECIMAL is a value of it on both paths:
    * rounded half up to its scale, every row at that scale, and an error past
    * its integer digits. It kept the value as it was, which the parquet
    * writer refused under a narrower type (plans/robustness/09). An integer
    * cast to a DECIMAL is read exactly, at the target's scale, whatever its
    * digits, as a comparison reads one. */
  @Test def castBetweenDecimalsFitsTheTarget(): Unit = {
    val from = DataType.DecimalType(18, 4)
    val values = Seq("1.2345", "-1.2355", "0.0050", "12.5", "99.9949")
    val b = batch("x" -> decCol(from, i => values(i % values.length), _ % 7 == 0))
    val narrower = CastExpr(ColRefExpr(0, "x", from), DataType.DecimalType(4, 2))
    assertParity(narrower, b)
    val vec = narrower.evalVec(b)
    val expected = Seq("1.23", "-1.24", "0.01", "12.50", "99.99")
    (0 until b.numRows).filterNot(vec.isNull).foreach { i =>
      assertEquals(s"row $i", new java.math.BigDecimal(expected(i % values.length)), vec.getBoxed(i))
      assertEquals(s"row $i", vec.getBoxed(i), narrower.eval(b, i))
    }
    val tooNarrow = CastExpr(ColRefExpr(0, "x", from), DataType.DecimalType(3, 2))
    for (overflow <- Seq(() => tooNarrow.evalVec(b), () => tooNarrow.eval(b, 3))) {
      val e = try { overflow(); null } catch { case e: ArithmeticException => e }
      assertNotNull(e)
      assertEquals("Decimal overflow: 12.5 does not fit decimal(3,2)", e.getMessage)
    }
    val ints = batch("i" -> intCol(i => i * 1000, EveryOther))
    val read = CastExpr(ColRefExpr(0, "i", DataType.IntType), DataType.DecimalType(3, 2))
    assertParity(read, ints)
    assertEquals(new java.math.BigDecimal("5000.00"), read.eval(ints, 5))
  }

  @Test def castSameTypeIdentity(): Unit = {
    val b = batch("x" -> intCol(i => i, EveryOther))
    assertParity(CastExpr(ColRefExpr(0, "x", DataType.IntType), DataType.IntType), b)
  }

  /** `e` over `b` on both paths, which must each fail with an exception of
    * `cls` and the message `msg`: the vector path over the whole batch, the
    * row path at `row`. */
  private def assertFailsBothWays(e: Expr, b: ColumnarBatch, row: Int, cls: Class[_ <: Throwable], msg: String): Unit =
    for ((path, attempt) <- Seq[(String, () => Any)]("evalVec" -> (() => e.evalVec(b)), "eval" -> (() => e.eval(b, row)))) {
      val thrown = try { attempt(); null } catch { case t: Throwable => t }
      assertNotNull(s"$path of $e did not fail", thrown)
      assertEquals(s"$path of $e", cls, thrown.getClass)
      assertEquals(s"$path of $e", msg, thrown.getMessage)
    }

  /** A query's CAST to DECIMAL(p,s) fits every value to the type on both
    * paths: a number rounded half up to the scale (a FLOAT or DOUBLE as the
    * decimal it prints as), and an error past the precision; an integer too,
    * which the binder's own cast reads at any width. */
  @Test def writtenDecimalCastFitsEveryNumber(): Unit = {
    val t = DataType.DecimalType(5, 2)
    val decs = Seq("1.2345", "-1.2355", "0.0050", "-0.0050", "999.994")
    val fromDecimal = DecimalCastExpr(ColRefExpr(0, "x", DataType.DecimalType(18, 4)), t)
    val db = batch("x" -> decCol(DataType.DecimalType(18, 4), i => decs(i % decs.length), _ % 7 == 0))
    assertParity(fromDecimal, db)
    val expected = Seq("1.23", "-1.24", "0.01", "-0.01", "999.99")
    (0 until N).filterNot(_ % 7 == 0).foreach { i =>
      assertEquals(s"row $i", new java.math.BigDecimal(expected(i % decs.length)), fromDecimal.eval(db, i))
    }
    val doubles = Seq(2.675, -2.675, 0.1, 1e-300)
    val fromDouble = DecimalCastExpr(ColRefExpr(0, "d", DataType.DoubleType), t)
    val dbl = batch("d" -> doubleCol(i => doubles(i % 4), _ % 7 == 0))
    assertParity(fromDouble, dbl)
    // Rows 1 to 4 hold -2.675, 0.1, 1e-300 and 2.675.
    assertEquals(Seq("-2.68", "0.10", "0.00", "2.68").map(new java.math.BigDecimal(_)), (1 to 4).map(fromDouble.eval(dbl, _)))
    val floats = batch("f" -> floatCol(i => if (i % 2 == 0) 0.1f else 33.335f))
    assertEquals(new java.math.BigDecimal("33.34"), DecimalCastExpr(ColRefExpr(0, "f", DataType.FloatType), t).eval(floats, 1))
    assertParity(DecimalCastExpr(ColRefExpr(0, "f", DataType.FloatType), t), floats)
    val ints = batch("i" -> intCol(i => i * 10 - 300, EveryOther))
    val fromInt = DecimalCastExpr(ColRefExpr(0, "i", DataType.IntType), t)
    assertParity(fromInt, ints)
    assertEquals(new java.math.BigDecimal("-290.00"), fromInt.eval(ints, 1))
    val longs = batch("l" -> longCol(i => 1000L + i, EveryOther))
    assertFailsBothWays(DecimalCastExpr(ColRefExpr(0, "l", DataType.LongType), t), longs, 1,
      Predef.classOf[ArithmeticException], "Decimal overflow: 1001 does not fit decimal(5,2)")
    val past = batch("d" -> doubleCol(_ => 999.995))
    assertFailsBothWays(fromDouble, past, 0, Predef.classOf[ArithmeticException], "Decimal overflow: 999.995 does not fit decimal(5,2)")
  }

  /** NaN and the infinities have no decimal; text is read by CSV's decimal
    * grammar, then fitted, and is an error naming it when it is no number or
    * too long for the type; a BOOLEAN is 1 or 0; NULL stays NULL. */
  @Test def writtenDecimalCastOfOtherValues(): Unit = {
    val t = DataType.DecimalType(5, 1)
    for ((v, i) <- SpecialDoubles.zipWithIndex if v.isNaN || v.isInfinite) {
      val b = batch("d" -> doubleCol(_ => v))
      assertFailsBothWays(DecimalCastExpr(ColRefExpr(0, "d", DataType.DoubleType), t), b, i,
        Predef.classOf[IllegalArgumentException], s"Cannot cast $v to decimal(5,1)")
    }
    val texts = Seq("-1.5e2", "007.25", ".05", "+3")
    val fromText = DecimalCastExpr(ColRefExpr(0, "s", DataType.StringType), t)
    val sb = batch("s" -> stringCol(i => texts(i % texts.length), _ % 5 == 0))
    assertParity(fromText, sb)
    // Rows 1 to 4 hold "007.25", ".05", "+3" and "-1.5e2".
    assertEquals(Seq("7.3", "0.1", "3.0", "-150.0").map(new java.math.BigDecimal(_)), (1 to 4).map(fromText.eval(sb, _)))
    for (bad <- Seq("1e9", "x", " 1", "NaN", "1d", "")) {
      assertFailsBothWays(fromText, batch("s" -> stringCol(_ => bad)), 0, Predef.classOf[IllegalArgumentException],
        s"Cannot cast '$bad' to decimal(5,1)")
    }
    val bools = batch("b" -> boolCol(i => i % 3 == 0, _ % 5 == 0))
    val fromBool = DecimalCastExpr(ColRefExpr(0, "b", DataType.BooleanType), t)
    assertParity(fromBool, bools)
    assertEquals(new java.math.BigDecimal("1.0"), fromBool.eval(bools, 3))
    assertEquals(new java.math.BigDecimal("0.0"), fromBool.eval(bools, 1))
    assertFailsBothWays(DecimalCastExpr(ColRefExpr(0, "b", DataType.BooleanType), DataType.DecimalType(1, 1)),
      batch("b" -> boolCol(_ => true)), 0, Predef.classOf[ArithmeticException], "Decimal overflow: 1 does not fit decimal(1,1)")
    val nulls = batch("i" -> intCol(i => i, AllNulls))
    assertParity(DecimalCastExpr(ColRefExpr(0, "i", DataType.IntType), t), nulls)
    assertNull(DecimalCastExpr(LitExpr(null, DataType.NullType), t).eval(nulls, 0))
  }

  // ===========================================================================
  // UnaryOpExpr: +, -, NOT
  // ===========================================================================

  @Test def unaryPlusLong(): Unit = {
    val b = batch("x" -> longCol(i => i.toLong * 10L, EveryOther))
    assertParity(UnaryOpExpr("+", ColRefExpr(0, "x", DataType.LongType), DataType.LongType), b)
  }

  @Test def unaryNegateInt(): Unit = {
    val b = batch("x" -> intCol(i => i - 32, EveryOther))
    assertParity(UnaryOpExpr("-", ColRefExpr(0, "x", DataType.IntType), DataType.IntType), b)
  }

  @Test def unaryNegateLong(): Unit = {
    val b = batch("x" -> longCol(i => i.toLong * 1000L - 12345L))
    assertParity(UnaryOpExpr("-", ColRefExpr(0, "x", DataType.LongType), DataType.LongType), b)
  }

  @Test def unaryNegateFloat(): Unit = {
    val b = batch("x" -> floatCol(i => i.toFloat - 8f, EveryOther))
    assertParity(UnaryOpExpr("-", ColRefExpr(0, "x", DataType.FloatType), DataType.FloatType), b)
  }

  @Test def unaryNegateDouble(): Unit = {
    val b = batch("x" -> doubleCol(i => math.sin(i.toDouble), EveryOther))
    assertParity(UnaryOpExpr("-", ColRefExpr(0, "x", DataType.DoubleType), DataType.DoubleType), b)
  }

  @Test def unaryNotBoolWithNulls(): Unit = {
    val b = batch("x" -> boolCol(i => i % 3 == 0, EveryOther))
    assertParity(UnaryOpExpr("NOT", ColRefExpr(0, "x", DataType.BooleanType), DataType.BooleanType), b)
  }

  @Test def unaryNotAllNulls(): Unit = {
    val b = batch("x" -> boolCol(_ => true, AllNulls))
    assertParity(UnaryOpExpr("NOT", ColRefExpr(0, "x", DataType.BooleanType), DataType.BooleanType), b)
  }

  // ===========================================================================
  // BinOpExpr: AND/OR three-valued logic
  // ===========================================================================

  /** Build a 64-row batch covering every (left, right) ∈ {T,F,NULL}² truth
    * combination. The 9 combinations repeat through the batch. */
  private def threeValuedBatch(): ColumnarBatch = {
    val ls = new Array[Boolean](N)
    val rs = new Array[Boolean](N)
    val ln = new util.BitSet(N)
    val rn = new util.BitSet(N)
    var i = 0
    while (i < N) {
      // 0=T, 1=F, 2=NULL
      val li = i % 3
      val ri = (i / 3) % 3
      li match {
        case 0 => ls(i) = true
        case 1 => ls(i) = false
        case 2 => ln.set(i)
      }
      ri match {
        case 0 => rs(i) = true
        case 1 => rs(i) = false
        case 2 => rn.set(i)
      }
      i += 1
    }
    val lCol = new BooleanVector(ls, ln, N)
    val rCol = new BooleanVector(rs, rn, N)
    batch("l" -> lCol, "r" -> rCol)
  }

  @Test def binOpAndThreeValued(): Unit = {
    val b = threeValuedBatch()
    assertParity(
      BinOpExpr("AND",
        ColRefExpr(0, "l", DataType.BooleanType),
        ColRefExpr(1, "r", DataType.BooleanType),
        DataType.BooleanType),
      b)
  }

  @Test def binOpOrThreeValued(): Unit = {
    val b = threeValuedBatch()
    assertParity(
      BinOpExpr("OR",
        ColRefExpr(0, "l", DataType.BooleanType),
        ColRefExpr(1, "r", DataType.BooleanType),
        DataType.BooleanType),
      b)
  }

  // ===========================================================================
  // BinOpExpr: arithmetic (+, -, *, /, %) — both sides null, one side null,
  // neither side null. Includes divide-by-zero (returns NULL).
  // ===========================================================================

  @Test def binOpAddLong(): Unit = {
    val b = batch(
      "l" -> longCol(i => i.toLong * 7L, i => i % 4 == 0),
      "r" -> longCol(i => i.toLong * 11L, i => i % 5 == 0)
    )
    assertParity(
      BinOpExpr("+",
        ColRefExpr(0, "l", DataType.LongType),
        ColRefExpr(1, "r", DataType.LongType),
        DataType.LongType),
      b)
  }

  @Test def binOpSubInt(): Unit = {
    val b = batch(
      "l" -> intCol(i => i * 3, i => i % 6 == 0),
      "r" -> intCol(i => i - 5)
    )
    assertParity(
      BinOpExpr("-",
        ColRefExpr(0, "l", DataType.IntType),
        ColRefExpr(1, "r", DataType.IntType),
        DataType.IntType),
      b)
  }

  @Test def binOpMulFloat(): Unit = {
    val b = batch(
      "l" -> floatCol(i => i * 0.25f, EveryOther),
      "r" -> floatCol(i => (i + 1) * 0.5f)
    )
    assertParity(
      BinOpExpr("*",
        ColRefExpr(0, "l", DataType.FloatType),
        ColRefExpr(1, "r", DataType.FloatType),
        DataType.FloatType),
      b)
  }

  @Test def binOpDivLongWithZeros(): Unit = {
    // Force some divisors to zero — both paths must produce NULL.
    val b = batch(
      "l" -> longCol(i => (i.toLong + 1L) * 100L),
      "r" -> longCol(i => if (i % 7 == 0) 0L else i.toLong + 1L)
    )
    assertParity(
      BinOpExpr("/",
        ColRefExpr(0, "l", DataType.LongType),
        ColRefExpr(1, "r", DataType.LongType),
        DataType.LongType),
      b)
  }

  @Test def binOpModIntWithZeros(): Unit = {
    val b = batch(
      "l" -> intCol(i => i * 13),
      "r" -> intCol(i => if (i % 9 == 0) 0 else i + 1)
    )
    assertParity(
      BinOpExpr("%",
        ColRefExpr(0, "l", DataType.IntType),
        ColRefExpr(1, "r", DataType.IntType),
        DataType.IntType),
      b)
  }

  @Test def binOpDivDouble(): Unit = {
    val b = batch(
      "l" -> doubleCol(i => i * 1.0, EveryOther),
      "r" -> doubleCol(i => (i + 1) * 0.5)
    )
    assertParity(
      BinOpExpr("/",
        ColRefExpr(0, "l", DataType.DoubleType),
        ColRefExpr(1, "r", DataType.DoubleType),
        DataType.DoubleType),
      b)
  }

  @Test def binOpAddBothSidesAllNull(): Unit = {
    val b = batch(
      "l" -> longCol(_ => 0L, AllNulls),
      "r" -> longCol(_ => 0L, AllNulls)
    )
    assertParity(
      BinOpExpr("+",
        ColRefExpr(0, "l", DataType.LongType),
        ColRefExpr(1, "r", DataType.LongType),
        DataType.LongType),
      b)
  }

  /** Regression (found by `com.transformer.fuzz.ExprParityFuzzTest`): a
    * FloatType arithmetic result feeding another FloatType node. `eval` must
    * narrow the intermediate `(a * b)` to Float at THAT node — matching
    * `evalVec`, which narrows on every `FloatVector` store. Keeping the
    * intermediate in double precision (the old `Ops.arith` behaviour) diverged
    * by ~1 ULP once it fed the outer `+`. Row 1 here (`0.1 * 1234.5 + 3.14159`)
    * is a value triple that exposed the gap. Covers both narrowing sites:
    * `Ops.arith` and `Funcs.apply`'s ABS. */
  @Test def binOpNestedFloatArithNarrowsPerNode(): Unit = {
    val av = Array(2.5f, 0.1f, 3.14159f, 1234.5f, 0.25f, 42.0f)
    val bv = Array(3.14159f, 1234.5f, 0.1f, 42.0f, 100.0f, 2.5f)
    val cv = Array(0.1f, 3.14159f, 42.0f, 0.25f, 2.5f, 1234.5f)
    val b = batch(
      "a" -> floatCol(i => av(i % av.length), EveryOther),
      "b" -> floatCol(i => bv(i % bv.length)),
      "c" -> floatCol(i => cv(i % cv.length), i => i % 5 == 0)
    )
    val a = ColRefExpr(0, "a", DataType.FloatType)
    val bb = ColRefExpr(1, "b", DataType.FloatType)
    val c = ColRefExpr(2, "c", DataType.FloatType)
    val mul = BinOpExpr("*", a, bb, DataType.FloatType)
    assertParity(BinOpExpr("+", mul, c, DataType.FloatType), b)
    // ABS over the float intermediate is the other narrowing site.
    assertParity(
      BinOpExpr("-", FuncExpr("ABS", Seq(mul), DataType.FloatType), c, DataType.FloatType), b)
  }

  // ===========================================================================
  // BinOpExpr: comparison (=, !=, <, <=, >, >=) — numeric + string
  // ===========================================================================

  @Test def binOpEqLong(): Unit = {
    val b = batch(
      "l" -> longCol(i => (i % 4).toLong, EveryOther),
      "r" -> longCol(i => (i % 4).toLong)
    )
    Seq("=", "==", "<>", "!=", "<", "<=", ">", ">=").foreach { op =>
      assertParity(
        BinOpExpr(op,
          ColRefExpr(0, "l", DataType.LongType),
          ColRefExpr(1, "r", DataType.LongType),
          DataType.BooleanType),
        b)
    }
  }

  @Test def binOpCompareDouble(): Unit = {
    val b = batch(
      "l" -> doubleCol(i => i * 0.1, EveryOther),
      "r" -> doubleCol(i => (i + 1) * 0.1, i => i % 5 == 0)
    )
    Seq("=", "<>", "<", "<=", ">", ">=").foreach { op =>
      assertParity(
        BinOpExpr(op,
          ColRefExpr(0, "l", DataType.DoubleType),
          ColRefExpr(1, "r", DataType.DoubleType),
          DataType.BooleanType),
        b)
    }
  }

  @Test def binOpCompareString(): Unit = {
    val b = batch(
      "l" -> stringCol(i => f"a$i%03d", EveryOther),
      "r" -> stringCol(i => f"a${i % 4}%03d")
    )
    Seq("=", "<>", "<", "<=", ">", ">=").foreach { op =>
      assertParity(
        BinOpExpr(op,
          ColRefExpr(0, "l", DataType.StringType),
          ColRefExpr(1, "r", DataType.StringType),
          DataType.BooleanType),
        b)
    }
  }

  /** Ordering over a `Double` column carrying `NaN`, `-0.0` and the infinities.
    *
    * Both paths order by `java.lang.Double.compare`'s total order (`NaN` above
    * every other value and equal to itself, `-0.0 < 0.0`), not by IEEE
    * primitive comparison, which is not a total order and cannot be: `Ops.cmp`
    * backs the sort comparators, so the row path is fixed and the vector path
    * follows it. `l`/`r` walk the pool at different strides so all 8x8 operand
    * pairs appear across the 64 rows.
    */
  @Test def binOpOrderingDoubleNanAndSignedZero(): Unit = {
    val b = batch(
      "l" -> doubleCol(i => SpecialDoubles(i % 8)),
      "r" -> doubleCol(i => SpecialDoubles(i / 8))
    )
    Seq("=", "<>", "<", "<=", ">", ">=").foreach { op =>
      assertParity(
        BinOpExpr(op,
          ColRefExpr(0, "l", DataType.DoubleType),
          ColRefExpr(1, "r", DataType.DoubleType),
          DataType.BooleanType),
        b)
    }
  }

  /** `Float` counterpart of [[binOpOrderingDoubleNanAndSignedZero]]. Both paths
    * widen to `double` before comparing — `Ops.cmp` via `Number.doubleValue`,
    * `VecOps.numericCompare` via its `readDouble` accessor — so `Float` has no
    * comparison branch of its own and rides the same total order. */
  @Test def binOpOrderingFloatNanAndSignedZero(): Unit = {
    val b = batch(
      "l" -> floatCol(i => SpecialFloats(i % 8)),
      "r" -> floatCol(i => SpecialFloats(i / 8))
    )
    Seq("=", "<>", "<", "<=", ">", ">=").foreach { op =>
      assertParity(
        BinOpExpr(op,
          ColRefExpr(0, "l", DataType.FloatType),
          ColRefExpr(1, "r", DataType.FloatType),
          DataType.BooleanType),
        b)
    }
  }

  /** The literal-operand shape (`x > NaN`, `x >= 0.0`), which a WHERE clause
    * reaches far more often than a column-to-column comparison. NULLs on the
    * column side too, so the three-valued path runs alongside. */
  @Test def binOpOrderingDoubleAgainstSpecialLiterals(): Unit = {
    val b = batch("x" -> doubleCol(i => SpecialDoubles(i % 8), EveryOther))
    for {
      lit <- SpecialDoubles
      op <- Seq("<", "<=", ">", ">=")
    } assertParity(
      BinOpExpr(op,
        ColRefExpr(0, "x", DataType.DoubleType),
        LitExpr(lit, DataType.DoubleType),
        DataType.BooleanType),
      b)
  }

  /** Cross-numeric comparison (Int vs Long). The optimizer doesn't always
    * normalize this through a CAST, so VecOps.compare falls back to its
    * generic accessor path — verify it still matches `eval`. */
  @Test def binOpCompareCrossNumeric(): Unit = {
    val b = batch(
      "l" -> intCol(i => i, EveryOther),
      "r" -> longCol(i => i.toLong - 1L)
    )
    assertParity(
      BinOpExpr(">",
        ColRefExpr(0, "l", DataType.IntType),
        ColRefExpr(1, "r", DataType.LongType),
        DataType.BooleanType),
      b)
  }

  // ---------------------------------------------------------------------------
  // Decimal and binary comparisons
  //
  // Both paths reach `Ops`: `VecOps.compare` sends any pair that is not two of
  // INT / BIGINT / FLOAT / DOUBLE to the generic loop over `Ops.eq` / `Ops.cmp`.
  // These pin the answers as well as the parity, since a row path and a vector
  // path can agree on a wrong one: both went through `doubleValue` for a
  // decimal, and compared identity-hash text for a byte array.
  // ---------------------------------------------------------------------------

  /** Decimals one apart past double's mantissa, and one value at four scales. */
  private val SpecialDecimals: Seq[String] = Seq(
    "10000000000000000001", "10000000000000000002", "1.0", "1.00", "1", "1.000", "-2.5", "0.10")

  private val Ops6: Seq[String] = Seq("=", "<>", "<", "<=", ">", ">=")

  private def expectedCompare(op: String, c: Int): Boolean = op match {
    case "=" => c == 0
    case "<>" => c != 0
    case "<" => c < 0
    case "<=" => c <= 0
    case ">" => c > 0
    case ">=" => c >= 0
  }

  /** `op` over every row of `b`, on both paths, against `truth` per row. */
  private def assertCompares(op: String, l: Expr, r: Expr, b: ColumnarBatch, truth: Int => Any): Unit = {
    val e = BinOpExpr(op, l, r, DataType.BooleanType)
    assertParity(e, b)
    val vec = e.evalVec(b)
    var i = 0
    while (i < N) {
      val got = if (vec.isNull(i)) null else vec.getBoxed(i)
      assertEquals(s"$op at row $i", truth(i), got)
      i += 1
    }
  }

  @Test def binOpCompareDecimalByValue(): Unit = {
    val dt = DataType.DecimalType(38, 3)
    val b = batch(
      "a" -> decCol(dt, i => SpecialDecimals(i % 8), i => i % 13 == 0),
      "b" -> decCol(dt, i => SpecialDecimals((i / 8) % 8)))
    val a = ColRefExpr(0, "a", dt)
    val c = ColRefExpr(1, "b", dt)
    for (op <- Ops6)
      assertCompares(op, a, c, b, i =>
        if (i % 13 == 0) null
        else expectedCompare(op, new java.math.BigDecimal(SpecialDecimals(i % 8))
          .compareTo(new java.math.BigDecimal(SpecialDecimals((i / 8) % 8)))))
  }

  @Test def binOpCompareDecimalAgainstOtherNumbers(): Unit = {
    // No CAST between them, as a generated tree can have: `Ops` promotes the
    // other side to a decimal, an integer exactly and a double as the decimal
    // it prints as. NaN orders above every decimal and equals none.
    val dt = DataType.DecimalType(38, 3)
    val longs = Seq(1L, -3L, 10000000000000000L, 0L)
    val doubles = Seq(1.0, 0.1, Double.NaN, Double.NegativeInfinity, Double.PositiveInfinity, -2.5, 1e19, -0.0)
    val b = batch(
      "a" -> decCol(dt, i => SpecialDecimals(i % 8)),
      "l" -> longCol(i => longs(i % 4)),
      "d" -> doubleCol(i => doubles((i / 8) % 8)))
    val a = ColRefExpr(0, "a", dt)
    def decOf(i: Int) = new java.math.BigDecimal(SpecialDecimals(i % 8))
    for (op <- Ops6) {
      assertCompares(op, a, ColRefExpr(1, "l", DataType.LongType), b, i =>
        expectedCompare(op, decOf(i).compareTo(java.math.BigDecimal.valueOf(longs(i % 4)))))
      assertCompares(op, a, ColRefExpr(2, "d", DataType.DoubleType), b, i => {
        val d = doubles((i / 8) % 8)
        val c =
          if (d.isNaN || d == Double.PositiveInfinity) -1
          else if (d == Double.NegativeInfinity) 1
          else decOf(i).compareTo(java.math.BigDecimal.valueOf(d))
        if (d.isNaN && op == "<>") true
        else if (d.isNaN && op != "<" && op != "<=") false
        else expectedCompare(op, c)
      })
    }
  }

  @Test def binOpCompareBinaryByUnsignedContent(): Unit = {
    val values: Seq[Array[Byte]] = Seq(
      Array[Byte](), Array[Byte](0), Array[Byte](0x7f), Array[Byte](0x7f, 0),
      Array[Byte](0x80.toByte), Array[Byte](0xff.toByte), Array[Byte](1, 1), Array[Byte](1, 1))
    val b = batch(
      "a" -> binCol(i => values(i % 8).clone(), i => i % 11 == 0),
      "b" -> binCol(i => values((i / 8) % 8).clone()))
    val a = ColRefExpr(0, "a", DataType.BinaryType)
    val c = ColRefExpr(1, "b", DataType.BinaryType)
    for (op <- Ops6)
      assertCompares(op, a, c, b, i =>
        if (i % 11 == 0) null
        else expectedCompare(op, java.util.Arrays.compareUnsigned(values(i % 8), values((i / 8) % 8))))
  }

  @Test def inListDecimalLiteralsCompareByValue(): Unit = {
    // An all-literal list over a numeric column hoists its items into a set of
    // doubles, where 10000000000000000002 is 10000000000000000001. A decimal
    // takes the path that asks `Ops.eq`, on either side of the IN.
    val dt = DataType.DecimalType(38, 3)
    val b = batch(
      "a" -> decCol(dt, i => SpecialDecimals(i % 8), i => i % 13 == 0),
      "l" -> longCol(i => i % 3 - 1))
    val a = ColRefExpr(0, "a", dt)
    val lists = Seq(Seq("10000000000000000002"), Seq("1.0000", "-2.5"), Seq("0.1", "10000000000000000001"))
    for (items <- lists; negated <- Seq(false, true)) {
      val e = InListExpr(a, items.map(s => LitExpr(new java.math.BigDecimal(s), dt)), negated)
      assertParity(e, b)
      val vec = e.evalVec(b)
      var i = 0
      while (i < N) {
        val expected: Any =
          if (i % 13 == 0) null
          else items.exists(s => new java.math.BigDecimal(s).compareTo(new java.math.BigDecimal(SpecialDecimals(i % 8))) == 0) != negated
        assertEquals(s"$items at row $i", expected, if (vec.isNull(i)) null else vec.getBoxed(i))
        i += 1
      }
    }
    // A BIGINT probe against decimal items, which only a generated tree builds.
    val e = InListExpr(ColRefExpr(1, "l", DataType.LongType),
      Seq(LitExpr(new java.math.BigDecimal("1.0000000000000000001"), dt), LitExpr(new java.math.BigDecimal("0.00"), dt)),
      negated = false)
    assertParity(e, b)
    var i = 0
    while (i < N) {
      assertEquals(s"BIGINT IN decimals at row $i", i % 3 - 1 == 0, e.evalVec(b).getBoxed(i))
      i += 1
    }
  }

  // ---------------------------------------------------------------------------
  // Decimal arithmetic
  //
  // Both paths call `Decimals.arith`, so they cannot disagree with each other;
  // these pin the values, scale included (`assertParity` compares decimals
  // with `equals`), since two paths sharing one function agree on a wrong
  // answer as readily as on a right one. The result type is the binder's
  // (`Decimals.resultType`), and holds every exact answer here but a quotient,
  // which rounds half up.
  // ---------------------------------------------------------------------------

  @Test def binOpArithDecimal(): Unit = {
    val lt = DataType.DecimalType(5, 2)
    val rt = DataType.DecimalType(10, 4)
    val ls = Seq("1.25", "-2.50", "0.00", "999.99", "0.01", "-0.07", "3", "100")
    val rs = Seq("0.0001", "3.0000", "0", "-7.5", "0.3333", "2", "-0.0050", "1")
    val b = batch(
      "a" -> decCol(lt, i => ls(i % 8), i => i % 13 == 0),
      "c" -> decCol(rt, i => rs((i / 8) % 8)))
    val expectedTypes = Map(
      "+" -> DataType.DecimalType(11, 4), "-" -> DataType.DecimalType(11, 4), "*" -> DataType.DecimalType(16, 6),
      "/" -> DataType.DecimalType(20, 13), "%" -> DataType.DecimalType(7, 4))
    for ((op, t) <- expectedTypes) {
      assertEquals(s"type of $op", t, Decimals.resultType(op, lt, rt))
      val e = BinOpExpr(op, ColRefExpr(0, "a", lt), ColRefExpr(1, "c", rt), t)
      assertParity(e, b)
      val vec = e.evalVec(b)
      var i = 0
      while (i < N) {
        val l = new java.math.BigDecimal(ls(i % 8))
        val r = new java.math.BigDecimal(rs((i / 8) % 8))
        // `setScale` with no rounding mode throws unless the type holds the
        // exact answer.
        val expected =
          if (i % 13 == 0) null
          else op match {
            case "+" => l.add(r).setScale(t.scale)
            case "-" => l.subtract(r).setScale(t.scale)
            case "*" => l.multiply(r).setScale(t.scale)
            case "/" => if (r.signum == 0) null else l.divide(r, t.scale, java.math.RoundingMode.HALF_UP)
            case "%" => if (r.signum == 0) null else l.remainder(r).setScale(t.scale)
          }
        assertEquals(s"$op at row $i", expected, if (vec.isNull(i)) null else vec.getBoxed(i))
        i += 1
      }
    }
  }

  /** Past 38 digits a result's scale gives way: DECIMAL(38,18) times itself
    * needs 77 digits and keeps its integer part and six fractional digits, so
    * a product rounds, half up and away from zero. */
  @Test def binOpArithDecimalRoundsWhereItsTypeGivesWay(): Unit = {
    val dt = DataType.DecimalType(38, 18)
    val t = Decimals.resultType("*", dt, dt)
    assertEquals(DataType.DecimalType(38, 6), t)
    val values = Seq("0.0000005", "-0.0000005", "0.000000499999999999", "1.000000000000000001")
    val rounded = Seq("0.000001", "-0.000001", "0.000000", "1.000000")
    val b = batch("a" -> decCol(dt, i => values(i % 4)), "one" -> decCol(dt, _ => "1.000000000000000000"))
    val e = BinOpExpr("*", ColRefExpr(0, "a", dt), ColRefExpr(1, "one", dt), t)
    assertParity(e, b)
    var i = 0
    while (i < N) {
      assertEquals(s"row $i", new java.math.BigDecimal(rounded(i % 4)), e.eval(b, i))
      i += 1
    }
  }

  /** An integer part too long for the result type is an error on both paths,
    * never a rounded or wrapped value. */
  @Test def binOpArithDecimalOverflowIsAnError(): Unit = {
    val dt = DataType.DecimalType(38, 0)
    val one = DataType.DecimalType(1, 0)
    val t = Decimals.resultType("+", dt, one)
    assertEquals(DataType.DecimalType(38, 0), t)
    val b = batch("a" -> decCol(dt, _ => "99999999999999999999999999999999999999"))
    val e = BinOpExpr("+", ColRefExpr(0, "a", dt), LitExpr(java.math.BigDecimal.ONE, one), t)
    for ((path, run) <- Seq[(String, () => Any)]("eval" -> (() => e.eval(b, 0)), "evalVec" -> (() => e.evalVec(b)))) {
      val error = try { run(); null } catch { case x: ArithmeticException => x }
      assertNotNull(s"$path overflowed silently", error)
      assertEquals(path, "Decimal overflow: 100000000000000000000000000000000000000 does not fit decimal(38,0)",
        error.getMessage)
    }
  }

  /** Arithmetic and negation on NULL alone, the type the binder gives
    * `NULL + NULL`: NULL on every row, on both paths. The vector path threw
    * `IllegalStateException: Arithmetic on null not supported` (and `Unary -
    * on null`) while the row path answered NULL. A DECIMAL's NULL is the
    * untyped one, so decimal arithmetic in a query reaches this. */
  @Test def arithOnNullAloneIsNull(): Unit = {
    val b = batch("x" -> intCol(i => i))
    val nul = LitExpr(null, DataType.NullType)
    for (op <- Seq("+", "-", "*", "/", "%")) {
      val e = BinOpExpr(op, nul, nul, DataType.NullType)
      assertParity(e, b)
      assertTrue(s"$op over NULLs", (0 until N).forall(e.evalVec(b).isNull))
    }
    val neg = UnaryOpExpr("-", nul, DataType.NullType)
    assertParity(neg, b)
    assertTrue("negated NULL", (0 until N).forall(neg.evalVec(b).isNull))
  }

  @Test def unaryMinusDecimal(): Unit = {
    val dt = DataType.DecimalType(38, 3)
    val b = batch("x" -> decCol(dt, i => SpecialDecimals(i % 8), i => i % 13 == 0))
    val e = UnaryOpExpr("-", ColRefExpr(0, "x", dt), dt)
    assertParity(e, b)
    val vec = e.evalVec(b)
    var i = 0
    while (i < N) {
      val expected = if (i % 13 == 0) null else new java.math.BigDecimal(SpecialDecimals(i % 8)).negate
      assertEquals(s"row $i", expected, if (vec.isNull(i)) null else vec.getBoxed(i))
      i += 1
    }
  }

  /** Two integers compare as longs on both paths. As doubles, 2^53 and 2^53 + 1
    * are one value, so `=` matched them, `<` did not order them, and an IN
    * list's hoisted set of doubles held one for the other. */
  @Test def binOpCompareIntegersPastDoublePrecision(): Unit = {
    val big = Seq(9007199254740992L, 9007199254740993L, 9007199254740994L, -9007199254740993L,
      Long.MaxValue, Long.MaxValue - 1, 0L, Long.MinValue)
    val b = batch(
      "a" -> longCol(i => big(i % 8), i => i % 13 == 0),
      "b" -> longCol(i => big((i / 8) % 8)),
      "i" -> intCol(i => if (i % 2 == 0) Int.MaxValue else 0))
    val a = ColRefExpr(0, "a", DataType.LongType)
    val c = ColRefExpr(1, "b", DataType.LongType)
    for (op <- Ops6) {
      assertCompares(op, a, c, b, i =>
        if (i % 13 == 0) null else expectedCompare(op, java.lang.Long.compare(big(i % 8), big((i / 8) % 8))))
      // An INT beside a BIGINT, which only a generated tree leaves uncast.
      assertCompares(op, ColRefExpr(2, "i", DataType.IntType), c, b, i =>
        expectedCompare(op, java.lang.Long.compare(if (i % 2 == 0) Int.MaxValue.toLong else 0L, big((i / 8) % 8))))
    }
    for (negated <- Seq(false, true)) {
      val e = InListExpr(a, Seq(LitExpr(9007199254740993L, DataType.LongType), LitExpr(Long.MaxValue, DataType.LongType)),
        negated)
      assertParity(e, b)
      val vec = e.evalVec(b)
      var i = 0
      while (i < N) {
        val expected: Any =
          if (i % 13 == 0) null else (big(i % 8) == 9007199254740993L || big(i % 8) == Long.MaxValue) != negated
        assertEquals(s"IN at row $i", expected, if (vec.isNull(i)) null else vec.getBoxed(i))
        i += 1
      }
    }
  }

  @Test def inListBinaryComparesContent(): Unit = {
    val b = batch("a" -> binCol(i => Array[Byte]((i % 4).toByte), i => i % 9 == 0))
    val a = ColRefExpr(0, "a", DataType.BinaryType)
    val e = InListExpr(a, Seq(LitExpr(Array[Byte](1), DataType.BinaryType), LitExpr(Array[Byte](3), DataType.BinaryType)),
      negated = false)
    assertParity(e, b)
    var i = 0
    while (i < N) {
      val expected: Any = if (i % 9 == 0) null else i % 4 == 1 || i % 4 == 3
      assertEquals(s"row $i", expected, { val v = e.evalVec(b); if (v.isNull(i)) null else v.getBoxed(i) })
      i += 1
    }
  }

  // ===========================================================================
  // BinOpExpr: || string concatenation
  // ===========================================================================

  @Test def binOpConcatStringsWithNulls(): Unit = {
    val b = batch(
      "l" -> stringCol(i => s"left$i", i => i % 3 == 0),
      "r" -> stringCol(i => s"right$i", i => i % 5 == 0)
    )
    assertParity(
      BinOpExpr("||",
        ColRefExpr(0, "l", DataType.StringType),
        ColRefExpr(1, "r", DataType.StringType),
        DataType.StringType),
      b)
  }

  // ===========================================================================
  // IsNullExpr — all-null / no-null / mixed-null input, both IS NULL / IS NOT
  // NULL polarities.
  // ===========================================================================

  @Test def isNullMixedInput(): Unit = {
    val b = batch("x" -> intCol(i => i, EveryOther))
    assertParity(IsNullExpr(ColRefExpr(0, "x", DataType.IntType), negated = false), b)
    assertParity(IsNullExpr(ColRefExpr(0, "x", DataType.IntType), negated = true), b)
  }

  @Test def isNullNoNullInput(): Unit = {
    val b = batch("x" -> longCol(i => i.toLong))
    assertParity(IsNullExpr(ColRefExpr(0, "x", DataType.LongType), negated = false), b)
    assertParity(IsNullExpr(ColRefExpr(0, "x", DataType.LongType), negated = true), b)
  }

  @Test def isNullAllNullInput(): Unit = {
    val b = batch("x" -> stringCol(i => s"v$i", AllNulls))
    assertParity(IsNullExpr(ColRefExpr(0, "x", DataType.StringType), negated = false), b)
    assertParity(IsNullExpr(ColRefExpr(0, "x", DataType.StringType), negated = true), b)
  }

  @Test def isNullOverComputedExpr(): Unit = {
    // Wrap a binary op so the input to IsNullExpr is a computed column with
    // NULL holes from divide-by-zero rather than a raw column.
    val b = batch(
      "l" -> longCol(i => i.toLong),
      "r" -> longCol(i => if (i % 4 == 0) 0L else i.toLong)
    )
    val divExpr = BinOpExpr("/",
      ColRefExpr(0, "l", DataType.LongType),
      ColRefExpr(1, "r", DataType.LongType),
      DataType.LongType)
    assertParity(IsNullExpr(divExpr, negated = false), b)
    assertParity(IsNullExpr(divExpr, negated = true), b)
  }

  // ===========================================================================
  // Nested expressions — verify overrides compose. A common shape:
  //   (a + b) > 0 AND NOT(c IS NULL)
  // exercises BinOp arithmetic + comparison + AND + UnaryOp NOT + IsNull.
  // ===========================================================================

  @Test def nestedAndChain(): Unit = {
    val b = batch(
      "a" -> longCol(i => i.toLong - 32L, i => i % 7 == 0),
      "b" -> longCol(i => i.toLong * 2L, i => i % 11 == 0),
      "c" -> stringCol(i => s"s$i", EveryOther)
    )
    val sum = BinOpExpr("+",
      ColRefExpr(0, "a", DataType.LongType),
      ColRefExpr(1, "b", DataType.LongType),
      DataType.LongType)
    val gt = BinOpExpr(">",
      sum, LitExpr(0L, DataType.LongType), DataType.BooleanType)
    val notNull = UnaryOpExpr("NOT",
      IsNullExpr(ColRefExpr(2, "c", DataType.StringType), negated = false),
      DataType.BooleanType)
    val and = BinOpExpr("AND", gt, notNull, DataType.BooleanType)
    assertParity(and, b)
  }

  // ===========================================================================
  // FuncExpr
  // ===========================================================================

  @Test def funcCoalesceTwoLong(): Unit = {
    val b = batch(
      "a" -> longCol(i => i.toLong, i => i % 3 == 0),
      "b" -> longCol(i => i.toLong * 10L, i => i % 5 == 0)
    )
    assertParity(
      FuncExpr("COALESCE",
        Seq(ColRefExpr(0, "a", DataType.LongType), ColRefExpr(1, "b", DataType.LongType)),
        DataType.LongType),
      b)
  }

  @Test def funcCoalesceWithLiteralFallback(): Unit = {
    val b = batch("a" -> longCol(i => i.toLong, EveryOther))
    assertParity(
      FuncExpr("COALESCE",
        Seq(ColRefExpr(0, "a", DataType.LongType), LitExpr(-1L, DataType.LongType)),
        DataType.LongType),
      b)
  }

  @Test def funcCoalesceAllNull(): Unit = {
    val b = batch(
      "a" -> longCol(_ => 0L, AllNulls),
      "b" -> longCol(_ => 0L, AllNulls)
    )
    assertParity(
      FuncExpr("COALESCE",
        Seq(ColRefExpr(0, "a", DataType.LongType), ColRefExpr(1, "b", DataType.LongType)),
        DataType.LongType),
      b)
  }

  @Test def funcCoalesceString(): Unit = {
    val b = batch(
      "a" -> stringCol(i => s"a$i", i => i % 4 == 0),
      "b" -> stringCol(i => s"b$i", i => i % 6 == 0)
    )
    assertParity(
      FuncExpr("COALESCE",
        Seq(ColRefExpr(0, "a", DataType.StringType), ColRefExpr(1, "b", DataType.StringType)),
        DataType.StringType),
      b)
  }

  @Test def funcLength(): Unit = {
    val b = batch("s" -> stringCol(i => "x" * (i % 7), EveryOther))
    assertParity(
      FuncExpr("LENGTH", Seq(ColRefExpr(0, "s", DataType.StringType)), DataType.IntType),
      b)
  }

  @Test def funcUpperLower(): Unit = {
    val b = batch("s" -> stringCol(i => s"MixedCase$i", EveryOther))
    assertParity(
      FuncExpr("UPPER", Seq(ColRefExpr(0, "s", DataType.StringType)), DataType.StringType),
      b)
    assertParity(
      FuncExpr("LOWER", Seq(ColRefExpr(0, "s", DataType.StringType)), DataType.StringType),
      b)
  }

  @Test def funcTrim(): Unit = {
    val b = batch("s" -> stringCol(i => s"   pad$i   ", EveryOther))
    assertParity(
      FuncExpr("TRIM", Seq(ColRefExpr(0, "s", DataType.StringType)), DataType.StringType),
      b)
  }

  @Test def funcConcatNullPropagating(): Unit = {
    val b = batch(
      "a" -> stringCol(i => s"a$i", i => i % 3 == 0),
      "b" -> stringCol(i => s"b$i", i => i % 5 == 0)
    )
    assertParity(
      FuncExpr("CONCAT",
        Seq(ColRefExpr(0, "a", DataType.StringType), ColRefExpr(1, "b", DataType.StringType)),
        DataType.StringType),
      b)
  }

  @Test def funcConcatThreeArgs(): Unit = {
    val b = batch(
      "a" -> stringCol(i => s"a$i"),
      "b" -> stringCol(i => "-"),
      "c" -> stringCol(i => s"c$i", EveryOther)
    )
    assertParity(
      FuncExpr("CONCAT",
        Seq(
          ColRefExpr(0, "a", DataType.StringType),
          ColRefExpr(1, "b", DataType.StringType),
          ColRefExpr(2, "c", DataType.StringType)),
        DataType.StringType),
      b)
  }

  @Test def funcSubstringTwoArg(): Unit = {
    val b = batch("s" -> stringCol(i => s"prefix-$i-suffix", EveryOther))
    assertParity(
      FuncExpr("SUBSTRING",
        Seq(ColRefExpr(0, "s", DataType.StringType), LitExpr(3, DataType.IntType)),
        DataType.StringType),
      b)
  }

  @Test def funcSubstringThreeArg(): Unit = {
    val b = batch("s" -> stringCol(i => s"abcdefghij$i", EveryOther))
    assertParity(
      FuncExpr("SUBSTRING",
        Seq(
          ColRefExpr(0, "s", DataType.StringType),
          LitExpr(2, DataType.IntType),
          LitExpr(4, DataType.IntType)),
        DataType.StringType),
      b)
  }

  @Test def funcAbsInt(): Unit = {
    val b = batch("x" -> intCol(i => i - 32, EveryOther))
    assertParity(
      FuncExpr("ABS", Seq(ColRefExpr(0, "x", DataType.IntType)), DataType.IntType),
      b)
  }

  @Test def funcAbsDouble(): Unit = {
    val b = batch("x" -> doubleCol(i => (i - 32).toDouble * 0.5, EveryOther))
    assertParity(
      FuncExpr("ABS", Seq(ColRefExpr(0, "x", DataType.DoubleType)), DataType.DoubleType),
      b)
  }

  /** ABS of a decimal is the decimal without its sign, at its own scale, on
    * both paths. Both computed in DOUBLE, and the vector path returned a
    * DoubleVector under the DECIMAL type: the parity fuzzer's first finding over
    * a decimal column. */
  /** ABS of a value that is not a number is a binder's mistake, refused
    * naming the value: the match on the argument had no case for one, so it
    * threw a bare MatchError. */
  @Test def funcAbsOfANonNumberNamesIt(): Unit = {
    val e = assertThrows(scala.Predef.classOf[IllegalStateException],
      () => Funcs("ABS", Seq("seven"), DataType.IntType, Seq(DataType.StringType)))
    assertEquals("ABS of seven, a java.lang.String, not a number", e.getMessage)
  }

  @Test def funcAbsDecimal(): Unit = {
    val dt = DataType.DecimalType(38, 3)
    val b = batch("x" -> decCol(dt, i => SpecialDecimals(i % 8), i => i % 13 == 0))
    val e = FuncExpr("ABS", Seq(ColRefExpr(0, "x", dt)), dt)
    assertParity(e, b)
    val vec = e.evalVec(b)
    var i = 0
    while (i < N) {
      val expected = if (i % 13 == 0) null else new java.math.BigDecimal(SpecialDecimals(i % 8)).abs
      assertEquals(s"evalVec at row $i", expected, if (vec.isNull(i)) null else vec.getBoxed(i))
      assertEquals(s"eval at row $i", expected, e.eval(b, i))
      i += 1
    }
  }

  @Test def funcFloorCeil(): Unit = {
    val b = batch("x" -> doubleCol(i => (i - 16) * 0.37, EveryOther))
    assertParity(
      FuncExpr("FLOOR", Seq(ColRefExpr(0, "x", DataType.DoubleType)), DataType.DoubleType),
      b)
    assertParity(
      FuncExpr("CEIL", Seq(ColRefExpr(0, "x", DataType.DoubleType)), DataType.DoubleType),
      b)
    assertParity(
      FuncExpr("CEILING", Seq(ColRefExpr(0, "x", DataType.DoubleType)), DataType.DoubleType),
      b)
  }

  @Test def funcRoundOneArg(): Unit = {
    val b = batch("x" -> doubleCol(i => i * 0.12345, EveryOther))
    assertParity(
      FuncExpr("ROUND", Seq(ColRefExpr(0, "x", DataType.DoubleType)), DataType.DoubleType),
      b)
  }

  @Test def funcRoundTwoArg(): Unit = {
    val b = batch("x" -> doubleCol(i => i * 0.12345))
    assertParity(
      FuncExpr("ROUND",
        Seq(ColRefExpr(0, "x", DataType.DoubleType), LitExpr(2, DataType.IntType)),
        DataType.DoubleType),
      b)
  }

  @Test def funcTruncWithNullScalePropagates(): Unit = {
    // TRUNC eval returns NULL when scale arg is NULL — verify vector matches.
    val b = batch(
      "x" -> doubleCol(i => i * 1.5),
      "scale" -> intCol(_ => 1, EveryOther)
    )
    assertParity(
      FuncExpr("TRUNC",
        Seq(ColRefExpr(0, "x", DataType.DoubleType), ColRefExpr(1, "scale", DataType.IntType)),
        DataType.DoubleType),
      b)
  }

  /** A NULL scale is NULL on both paths, a column's on its NULL rows and a
    * NULL literal's on every row. Both threw a NullPointerException. */
  @Test def funcRoundWithNullScalePropagates(): Unit = {
    val b = batch("x" -> doubleCol(i => i * 1.2345), "scale" -> intCol(i => i % 4 - 1, EveryOther))
    val x = ColRefExpr(0, "x", DataType.DoubleType)
    val byColumn = FuncExpr("ROUND", Seq(x, ColRefExpr(1, "scale", DataType.IntType)), DataType.DoubleType)
    assertParity(byColumn, b)
    assertNull(byColumn.eval(b, 0))
    assertTrue(byColumn.evalVec(b).isNull(0))
    val byLiteral = FuncExpr("ROUND", Seq(x, LitExpr(null, DataType.NullType)), DataType.DoubleType)
    assertParity(byLiteral, b)
    assertNull(byLiteral.eval(b, 1))
  }

  /** A NULL position or length is NULL on both paths; each threw a
    * NullPointerException. */
  @Test def funcSubstringWithNullPositionOrLengthPropagates(): Unit = {
    val b = batch(
      "s" -> stringCol(i => s"abcdef$i"),
      "pos" -> intCol(i => i % 5 - 1, EveryOther),
      "len" -> longCol(i => (i % 4).toLong, i => i % 3 == 0))
    val s = ColRefExpr(0, "s", DataType.StringType)
    val pos = ColRefExpr(1, "pos", DataType.IntType)
    val len = ColRefExpr(2, "len", DataType.LongType)
    assertParity(FuncExpr("SUBSTRING", Seq(s, pos), DataType.StringType), b)
    assertParity(FuncExpr("SUBSTRING", Seq(s, pos, len), DataType.StringType), b)
    assertParity(FuncExpr("SUBSTRING", Seq(s, LitExpr(null, DataType.NullType)), DataType.StringType), b)
  }

  /** A position or a length past an INT is read as the BIGINT it is, on both
    * paths, against a reference computed in BigInt. Each was cut to an INT:
    * 3000000000 wrapped to a negative position, which answered the whole
    * string, and 4294967297 to a length of 1. A negative length is an error
    * on both paths (plans/robustness/23), so the lengths are 0 or more. */
  @Test def funcSubstringReadsAPositionOrLengthAsABigint(): Unit = {
    val positions = Seq(3000000000L, Long.MaxValue, Long.MinValue, -1L, 0L, 1L, 2L, 4294967297L)
    val lengths = Seq(3000000000L, Long.MaxValue, 0L, 1L, 2L, 3L, 4L, 4294967297L)
    val b = batch(
      "s" -> stringCol(_ => "abc"),
      "pos" -> longCol(i => positions(i % 8)),
      "len" -> longCol(i => lengths((i / 8) % 8)))
    val e = FuncExpr("SUBSTRING",
      Seq(ColRefExpr(0, "s", DataType.StringType), ColRefExpr(1, "pos", DataType.LongType),
        ColRefExpr(2, "len", DataType.LongType)),
      DataType.StringType)
    assertParity(e, b)
    def reference(pos: Long, len: Long): String = {
      val start = (BigInt(pos) - 1).max(0)
      val end = (start + BigInt(len)).min(3)
      if (start >= 3 || end <= start) "" else "abc".substring(start.toInt, end.toInt)
    }
    val vec = e.evalVec(b)
    var i = 0
    while (i < N) {
      assertEquals(s"row $i", reference(positions(i % 8), lengths((i / 8) % 8)), vec.getBoxed(i))
      i += 1
    }
    val negative = batch(
      "s" -> stringCol(_ => "abc"),
      "pos" -> longCol(_ => 1L),
      "len" -> longCol(i => if (i == 5) Long.MinValue else 1L))
    val onVec = try { e.evalVec(negative); null } catch { case x: IllegalArgumentException => x.getMessage }
    val onRow = try { e.eval(negative, 5); null } catch { case x: IllegalArgumentException => x.getMessage }
    assertEquals("SUBSTRING's length -9223372036854775808 is negative", onVec)
    assertEquals(onVec, onRow)
  }

  /** ROUND and TRUNC at the edges of a double, pinned on both paths. ROUND
    * multiplied its value out into a long, which clamps past 2^63
    * (`ROUND(1e10, 10)` was 922337203.6854776, an infinity 9.2e18), and read
    * NaN as 0; a scale past a double's range made ROUND 0 and TRUNC NaN, and
    * one too negative made both NaN. The ordinary rows are as they were. */
  @Test def funcRoundAndTruncAtTheEdges(): Unit = {
    // (x, scale, ROUND, TRUNC)
    val cases: Seq[(Double, Long, Double, Double)] = Seq(
      (1.0e10, 10L, 1.0e10, 1.0e10),
      (123456789012.0, 8L, 123456789012.0, 123456789012.0),
      (1.0e300, 10L, 1.0e300, 1.0e300),
      (5.0, 400L, 5.0, 5.0),
      (1.5, 400L, 1.5, 1.5),
      (2.567, Long.MaxValue, 2.567, 2.567),
      (5.0, -400L, 0.0, 0.0),
      (-5.0, -400L, 0.0, 0.0),
      (2.567, Long.MinValue, 0.0, 0.0),
      (Double.PositiveInfinity, 0L, Double.PositiveInfinity, Double.PositiveInfinity),
      (Double.NegativeInfinity, 2L, Double.NegativeInfinity, Double.NegativeInfinity),
      (Double.NaN, 2L, Double.NaN, Double.NaN),
      // Half away from zero for ROUND, toward zero for TRUNC, each of the
      // decimal a double prints as: 1.005 rounds to 1.01, though the binary
      // fraction nearest it is 1.00499999999999989...
      (2.5, 0L, 3.0, 2.0),
      (-2.5, 0L, -3.0, -2.0),
      (2.567, 2L, 2.57, 2.56),
      (-2.567, 2L, -2.57, -2.56),
      (1.005, 2L, 1.01, 1.0),
      (-1.005, 2L, -1.01, -1.0),
      (0.49999999999999994, 0L, 0.0, 0.0),
      (-0.4, 0L, 0.0, 0.0),
      (1234.5, -2L, 1200.0, 1200.0),
      (1250.0, -2L, 1300.0, 1200.0))
    val b = batch(
      "x" -> doubleCol(i => cases(i % cases.size)._1),
      "scale" -> longCol(i => cases(i % cases.size)._2))
    val args = Seq(ColRefExpr(0, "x", DataType.DoubleType), ColRefExpr(1, "scale", DataType.LongType))
    for ((name, expected) <- Seq[(String, ((Double, Long, Double, Double)) => Double)](
        "ROUND" -> (_._3), "TRUNC" -> (_._4))) {
      val e = FuncExpr(name, args, DataType.DoubleType)
      val vec = e.evalVec(b)
      var i = 0
      while (i < N) {
        val c = cases(i % cases.size)
        // Double.compare, so NaN is NaN and -0.0 is not 0.0.
        def check(path: String, actual: Any): Unit = assertEquals(
          s"$path $name(${c._1}, ${c._2}) = $actual", 0,
          java.lang.Double.compare(expected(c), actual.asInstanceOf[Double]))
        check("eval", e.eval(b, i))
        check("evalVec", vec.getBoxed(i))
        i += 1
      }
    }
  }

  @Test def funcIfBranch(): Unit = {
    val b = batch(
      "cond" -> boolCol(i => i % 3 == 0, i => i % 7 == 0),
      "a" -> longCol(i => i.toLong),
      "b" -> longCol(i => -i.toLong, i => i % 5 == 0)
    )
    assertParity(
      FuncExpr("IF",
        Seq(
          ColRefExpr(0, "cond", DataType.BooleanType),
          ColRefExpr(1, "a", DataType.LongType),
          ColRefExpr(2, "b", DataType.LongType)),
        DataType.LongType),
      b)
  }

  @Test def funcNullIf(): Unit = {
    val b = batch(
      "a" -> longCol(i => (i % 4).toLong, EveryOther),
      "b" -> longCol(i => (i % 4).toLong, i => i % 6 == 0)
    )
    assertParity(
      FuncExpr("NULLIF",
        Seq(ColRefExpr(0, "a", DataType.LongType), ColRefExpr(1, "b", DataType.LongType)),
        DataType.LongType),
      b)
  }

  /** Unknown function falls through to the default boxed loop. Verify the
    * fallback path still produces the same answer. SQRT isn't in
    * [[Funcs.applyVec]]'s switch — so this exercises the default. */
  @Test def funcUnknownFallsThroughToDefault(): Unit = {
    val b = batch("x" -> doubleCol(i => i.toDouble + 1.0, EveryOther))
    assertParity(
      FuncExpr("SQRT", Seq(ColRefExpr(0, "x", DataType.DoubleType)), DataType.DoubleType),
      b)
  }

  // ===========================================================================
  // CaseExpr
  // ===========================================================================

  @Test def caseSimpleTwoBranchWithElse(): Unit = {
    val b = batch("x" -> intCol(i => i - 32, EveryOther))
    val x = ColRefExpr(0, "x", DataType.IntType)
    val expr = CaseExpr(
      Seq(
        BinOpExpr("<", x, LitExpr(0, DataType.IntType), DataType.BooleanType) ->
          LitExpr("neg", DataType.StringType),
        BinOpExpr("=", x, LitExpr(0, DataType.IntType), DataType.BooleanType) ->
          LitExpr("zero", DataType.StringType)
      ),
      Some(LitExpr("pos", DataType.StringType)),
      DataType.StringType)
    assertParity(expr, b)
  }

  @Test def caseWithoutElseDefaultsNull(): Unit = {
    val b = batch("x" -> intCol(i => i % 5, EveryOther))
    val x = ColRefExpr(0, "x", DataType.IntType)
    val expr = CaseExpr(
      Seq(
        BinOpExpr("=", x, LitExpr(0, DataType.IntType), DataType.BooleanType) ->
          LitExpr("zero", DataType.StringType),
        BinOpExpr("=", x, LitExpr(1, DataType.IntType), DataType.BooleanType) ->
          LitExpr("one", DataType.StringType)
      ),
      None,
      DataType.StringType)
    assertParity(expr, b)
  }

  @Test def caseAllRowsTakenShortCircuits(): Unit = {
    // The first branch matches every row → no later branches contribute. The
    // override's `remaining > 0` short-circuit should kick in but parity must
    // hold.
    val b = batch("x" -> intCol(i => i))
    val expr = CaseExpr(
      Seq(
        LitExpr(true, DataType.BooleanType) -> LitExpr(1L, DataType.LongType),
        LitExpr(true, DataType.BooleanType) -> LitExpr(2L, DataType.LongType)
      ),
      Some(LitExpr(3L, DataType.LongType)),
      DataType.LongType)
    assertParity(expr, b)
  }

  @Test def caseWithNullValueInBranch(): Unit = {
    val b = batch("x" -> intCol(i => i % 3))
    val x = ColRefExpr(0, "x", DataType.IntType)
    val expr = CaseExpr(
      Seq(
        BinOpExpr("=", x, LitExpr(0, DataType.IntType), DataType.BooleanType) ->
          LitExpr(null, DataType.LongType),
        BinOpExpr("=", x, LitExpr(1, DataType.IntType), DataType.BooleanType) ->
          LitExpr(10L, DataType.LongType)
      ),
      Some(LitExpr(99L, DataType.LongType)),
      DataType.LongType)
    assertParity(expr, b)
  }

  @Test def caseColumnExprValues(): Unit = {
    val b = batch(
      "x" -> intCol(i => i),
      "a" -> longCol(i => i.toLong * 10L, EveryOther),
      "c" -> longCol(i => i.toLong * -1L, i => i % 3 == 0)
    )
    val x = ColRefExpr(0, "x", DataType.IntType)
    val expr = CaseExpr(
      Seq(
        BinOpExpr(">", x, LitExpr(40, DataType.IntType), DataType.BooleanType) ->
          ColRefExpr(1, "a", DataType.LongType)
      ),
      Some(ColRefExpr(2, "c", DataType.LongType)),
      DataType.LongType)
    assertParity(expr, b)
  }

  // ===========================================================================
  // InListExpr
  // ===========================================================================

  @Test def inListIntLiterals(): Unit = {
    val b = batch("x" -> intCol(i => i % 7, EveryOther))
    val items = Seq(1, 3, 5).map(v => LitExpr(v, DataType.IntType))
    assertParity(
      InListExpr(ColRefExpr(0, "x", DataType.IntType), items, negated = false), b)
    assertParity(
      InListExpr(ColRefExpr(0, "x", DataType.IntType), items, negated = true), b)
  }

  @Test def inListWithNullItemThreeValued(): Unit = {
    // SQL: NULL in items + non-matching value → NULL (not false).
    val b = batch("x" -> intCol(i => i % 5))
    val items = Seq(
      LitExpr(1, DataType.IntType),
      LitExpr(null, DataType.IntType),
      LitExpr(3, DataType.IntType))
    assertParity(
      InListExpr(ColRefExpr(0, "x", DataType.IntType), items, negated = false), b)
    assertParity(
      InListExpr(ColRefExpr(0, "x", DataType.IntType), items, negated = true), b)
  }

  @Test def inListStringLiterals(): Unit = {
    val b = batch("s" -> stringCol(i => Seq("apple", "banana", "cherry")(i % 3), EveryOther))
    val items = Seq("apple", "cherry").map(LitExpr(_, DataType.StringType))
    assertParity(
      InListExpr(ColRefExpr(0, "s", DataType.StringType), items, negated = false), b)
  }

  @Test def inListCrossNumericLiterals(): Unit = {
    // x is Int, items are Longs. Ops.eq cross-numeric via doubleValue should
    // make this work; the typed numeric HashSet path normalizes to Double.
    val b = batch("x" -> intCol(i => i % 4))
    val items = Seq(1L, 3L).map(v => LitExpr(v, DataType.LongType))
    assertParity(
      InListExpr(ColRefExpr(0, "x", DataType.IntType), items, negated = false), b)
  }

  @Test def inListWithColumnItemsGeneralPath(): Unit = {
    // Non-literal items force the general per-row scan path.
    val b = batch(
      "x" -> intCol(i => i % 3, i => i % 9 == 0),
      "y" -> intCol(i => (i + 1) % 4)
    )
    val items = Seq(
      ColRefExpr(1, "y", DataType.IntType),
      LitExpr(2, DataType.IntType))
    assertParity(
      InListExpr(ColRefExpr(0, "x", DataType.IntType), items, negated = false), b)
  }

  /** `IN` over a `Double` column carrying `NaN` and `-0.0`, against an
    * all-literal list — the hoisted `HashSet` fast path.
    *
    * Membership follows `Ops.eq`, i.e. primitive `==`: `NaN` matches nothing
    * (not even itself) and `-0.0` matches `0.0`. That is the opposite of what
    * `java.lang.Double.equals` gives on both counts, so the set has to
    * canonicalize signed zero and the `NaN` probe has to bypass it. */
  @Test def inListDoubleNanAndSignedZeroLiterals(): Unit = {
    val b = batch("x" -> doubleCol(i => SpecialDoubles(i % 8), i => i % 16 == 0))
    val itemSets = Seq(
      Seq(Double.NaN),
      Seq(0.0),
      Seq(-0.0),
      Seq(Double.NaN, 1.0),
      Seq(0.0, -0.0, Double.NaN),
      Seq(Double.PositiveInfinity, Double.NegativeInfinity))
    for {
      values <- itemSets
      negated <- Seq(false, true)
    } assertParity(
      InListExpr(
        ColRefExpr(0, "x", DataType.DoubleType),
        values.map(v => LitExpr(v, DataType.DoubleType)),
        negated),
      b)
  }

  /** `Float` counterpart of [[inListDoubleNanAndSignedZeroLiterals]]. Both
    * paths key on `Number.doubleValue`, so `Float` shares the same set. */
  @Test def inListFloatNanAndSignedZeroLiterals(): Unit = {
    val b = batch("x" -> floatCol(i => SpecialFloats(i % 8), i => i % 16 == 0))
    val itemSets = Seq(
      Seq(Float.NaN),
      Seq(0.0f),
      Seq(-0.0f),
      Seq(Float.NaN, -0.0f))
    for {
      values <- itemSets
      negated <- Seq(false, true)
    } assertParity(
      InListExpr(
        ColRefExpr(0, "x", DataType.FloatType),
        values.map(v => LitExpr(v, DataType.FloatType)),
        negated),
      b)
  }

  /** The `NaN`-probe short-circuit must not skip three-valued logic. A `NaN`
    * matches no item, but a NULL item still makes the result NULL rather than
    * FALSE — so "not found" has to fall through to the NULL-item branch, not
    * short-circuit past it to a boolean. */
  @Test def inListNanProbeWithNullItemStaysThreeValued(): Unit = {
    val b = batch("x" -> doubleCol(i => SpecialDoubles(i % 8)))
    val itemSets = Seq(
      Seq[Any](null, 1.0),
      Seq[Any](null, Double.NaN),
      Seq[Any](null, 0.0, Double.NaN))
    for {
      values <- itemSets
      negated <- Seq(false, true)
    } assertParity(
      InListExpr(
        ColRefExpr(0, "x", DataType.DoubleType),
        values.map(v => LitExpr(v, DataType.DoubleType)),
        negated),
      b)
  }

  /** The same `NaN` / `-0.0` list through the general (non-literal-item) path,
    * which scans with `Ops.eq` per row. It agrees with `eval` by construction;
    * the case pins that the fast path above did not diverge FROM it. */
  @Test def inListNanGeneralPath(): Unit = {
    val b = batch(
      "x" -> doubleCol(i => SpecialDoubles(i % 8), i => i % 16 == 0),
      "y" -> doubleCol(i => SpecialDoubles(i / 8))
    )
    val items = Seq(
      ColRefExpr(1, "y", DataType.DoubleType),
      LitExpr(Double.NaN, DataType.DoubleType),
      LitExpr(-0.0, DataType.DoubleType))
    Seq(false, true).foreach { negated =>
      assertParity(
        InListExpr(ColRefExpr(0, "x", DataType.DoubleType), items, negated), b)
    }
  }

  // ===========================================================================
  // LikeExpr
  // ===========================================================================

  @Test def likeLiteralPercentSuffix(): Unit = {
    val b = batch("s" -> stringCol(i => if (i % 2 == 0) s"foo$i" else s"bar$i", EveryOther))
    assertParity(
      LikeExpr(ColRefExpr(0, "s", DataType.StringType), LitExpr("foo%", DataType.StringType), negated = false),
      b)
    assertParity(
      LikeExpr(ColRefExpr(0, "s", DataType.StringType), LitExpr("foo%", DataType.StringType), negated = true),
      b)
  }

  @Test def likeLiteralUnderscoreSingleChar(): Unit = {
    val b = batch("s" -> stringCol(i => s"a${('a' + (i % 5)).toChar}c"))
    assertParity(
      LikeExpr(ColRefExpr(0, "s", DataType.StringType), LitExpr("a_c", DataType.StringType), negated = false),
      b)
  }

  @Test def likeLiteralPercentMiddle(): Unit = {
    val b = batch("s" -> stringCol(i => s"start-$i-end", EveryOther))
    assertParity(
      LikeExpr(ColRefExpr(0, "s", DataType.StringType), LitExpr("start%end", DataType.StringType), negated = false),
      b)
  }

  @Test def likeNullPatternAlwaysNull(): Unit = {
    val b = batch("s" -> stringCol(i => s"v$i", EveryOther))
    assertParity(
      LikeExpr(ColRefExpr(0, "s", DataType.StringType), LitExpr(null, DataType.StringType), negated = false),
      b)
  }

  @Test def ilikeMatchesRegardlessOfCaseOnBothPaths(): Unit = {
    val ilike = LikeSyntax(caseInsensitive = true)
    val s = ColRefExpr(0, "s", DataType.StringType)
    val b = batch("s" -> stringCol(i => Seq(s"FOO$i", s"foo$i", s"bar$i", s"Föö$i")(i % 4), EveryOther))
    assertParity(LikeExpr(s, LitExpr("Foo%", DataType.StringType), negated = false, ilike), b)
    assertParity(LikeExpr(s, LitExpr("Foo%", DataType.StringType), negated = true, ilike), b)
    assertParity(LikeExpr(s, LitExpr("FÖÖ%", DataType.StringType), negated = false, ilike), b)
    val withPattern = batch(
      "s" -> stringCol(i => s"Item$i", EveryOther),
      "p" -> stringCol(i => if (i % 2 == 0) "ITEM%" else "%NO%", i => i % 6 == 0))
    assertParity(
      LikeExpr(s, ColRefExpr(1, "p", DataType.StringType), negated = false, ilike), withPattern)
    // A different predicate from LIKE, which stays case-sensitive.
    val one = batch("s" -> stringCol(_ => "FOO0"))
    assertEquals(true, LikeExpr(s, LitExpr("foo%", DataType.StringType), negated = false, ilike).eval(one, 0))
    assertEquals(false, LikeExpr(s, LitExpr("foo%", DataType.StringType), negated = false).eval(one, 0))
  }

  @Test def likeCustomEscapeOnBothPaths(): Unit = {
    val bang = LikeSyntax(escape = Some('!'))
    val s = ColRefExpr(0, "s", DataType.StringType)
    val b = batch("s" -> stringCol(i => Seq("a_b", "axb", "a!b", "50%", "509")(i % 5), EveryOther))
    assertParity(LikeExpr(s, LitExpr("a!_b", DataType.StringType), negated = false, bang), b)
    assertParity(LikeExpr(s, LitExpr("50!%", DataType.StringType), negated = false, bang), b)
    assertParity(LikeExpr(s, LitExpr("a!!b", DataType.StringType), negated = false, bang), b)
    val withPattern = batch(
      "s" -> stringCol(i => Seq("a_b", "axb")(i % 2), EveryOther),
      "p" -> stringCol(_ => "a!_b", i => i % 7 == 0))
    assertParity(LikeExpr(s, ColRefExpr(1, "p", DataType.StringType), negated = false, bang), withPattern)
    val one = batch("s" -> stringCol(_ => "axb"))
    assertEquals(false, LikeExpr(s, LitExpr("a!_b", DataType.StringType), negated = false, bang).eval(one, 0))
    assertEquals(true, LikeExpr(s, LitExpr("a!_b", DataType.StringType), negated = false, LikeSyntax(escape = None))
      .eval(batch("s" -> stringCol(_ => "a!xb")), 0))
  }

  @Test def likeColumnPattern(): Unit = {
    val b = batch(
      "s" -> stringCol(i => s"item$i", EveryOther),
      "p" -> stringCol(i => if (i % 2 == 0) "item%" else "%no-match%", i => i % 6 == 0)
    )
    assertParity(
      LikeExpr(
        ColRefExpr(0, "s", DataType.StringType),
        ColRefExpr(1, "p", DataType.StringType),
        negated = false),
      b)
  }

  // ===========================================================================
  // A conditional evaluates an operand only on the rows that need it
  // (plans/robustness/17): a CAST that fails on a row the guard answers some
  // other way must not fail the batch, on either path.
  // ===========================================================================

  /** `s` holds an integer's text on even rows (NULL on every tenth from the
    * fourth) and text no INT reads on odd ones; `ok` is TRUE exactly where `s`
    * reads, NULL on every sixth such row. */
  private def guarded(): ColumnarBatch = batch(
    "s" -> stringCol(i => if (i % 2 == 0) (i * 3).toString else s"x$i", i => i % 10 == 4),
    "ok" -> boolCol(_ % 2 == 0, i => i % 12 == 0))
  private val GS = ColRefExpr(0, "s", DataType.StringType)
  private val GOk = ColRefExpr(1, "ok", DataType.BooleanType)
  private val GCast = CastExpr(GS, DataType.IntType)
  private def int(v: Int): LitExpr = LitExpr(v, DataType.IntType)
  private val NotOk = UnaryOpExpr("NOT", GOk, DataType.BooleanType)

  /** What the guarded CAST reads on row `i` where it reads: its integer, or NULL. */
  private def castOf(i: Int): Any = if (i % 10 == 4) null else i * 3
  /** `ok` on row `i`, and SQL's three-valued AND, OR and NOT over such values. */
  private def okAt(i: Int): Any = if (i % 12 == 0) null else i % 2 == 0
  private def and3(a: Any, b: => Any): Any =
    if (a == false) false else { val r = b; if (r == false) false else if (a == null || r == null) null else true }
  private def or3(a: Any, b: => Any): Any =
    if (a == true) true else { val r = b; if (r == true) true else if (a == null || r == null) null else false }
  private def not3(a: Any): Any = if (a == null) null else a != true
  private def positiveAt(i: Int): Any = castOf(i) match { case null => null; case v => v.asInstanceOf[Int] > 0 }

  private def assertGuarded(expr: Expr, expected: Int => Any): Unit = {
    val b = guarded()
    assertParity(expr, b)
    val vec = expr.evalVec(b)
    (0 until N).foreach { i =>
      val got = if (vec.isNull(i)) null else vec.getBoxed(i)
      assertEquals(s"row $i of $expr", expected(i), normalize(got, expr.dataType))
    }
  }

  @Test def caseEvaluatesAThenOnlyOnTheRowsItsWhenClaims(): Unit = {
    assertGuarded(CaseExpr(Seq(GOk -> GCast), Some(int(-1)), DataType.IntType),
      i => if (okAt(i) == true) castOf(i) else -1)
    // A later WHEN is evaluated only on the rows no earlier branch claimed.
    val gt = BinOpExpr(">", GCast, int(30), DataType.BooleanType)
    assertGuarded(CaseExpr(Seq(NotOk -> int(0), gt -> int(1)), Some(int(2)), DataType.IntType),
      i => if (not3(okAt(i)) == true) 0 else if (castOf(i) != null && i * 3 > 30) 1 else 2)
    // ELSE only on the rows no branch claimed.
    assertGuarded(CaseExpr(Seq(NotOk -> int(0)), Some(GCast), DataType.IntType),
      i => if (not3(okAt(i)) == true) 0 else castOf(i))
  }

  @Test def ifEvaluatesEachValueOnlyOnTheRowsItAnswers(): Unit = {
    assertGuarded(FuncExpr("IF", Seq(GOk, GCast, int(-1)), DataType.IntType),
      i => if (okAt(i) == true) castOf(i) else -1)
    assertGuarded(FuncExpr("IF", Seq(NotOk, int(-1), GCast), DataType.IntType),
      i => if (not3(okAt(i)) == true) -1 else castOf(i))
  }

  @Test def coalesceEvaluatesAnArgumentOnlyWhereTheEarlierOnesAreNull(): Unit = {
    val nullWhereOk = FuncExpr("IF", Seq(GOk, LitExpr(null, DataType.IntType), int(7)), DataType.IntType)
    assertGuarded(FuncExpr("COALESCE", Seq(nullWhereOk, GCast), DataType.IntType),
      i => if (okAt(i) == true) castOf(i) else 7)
    // Every row filled by the first argument: the second is never read.
    assertGuarded(FuncExpr("COALESCE", Seq(int(1), GCast), DataType.IntType), _ => 1)
  }

  @Test def andAndOrEvaluateTheRightSideOnlyWhereTheLeftDoesNotDecide(): Unit = {
    val positive = BinOpExpr(">", GCast, int(0), DataType.BooleanType)
    assertGuarded(BinOpExpr("AND", GOk, positive, DataType.BooleanType), i => and3(okAt(i), positiveAt(i)))
    assertGuarded(BinOpExpr("OR", NotOk, positive, DataType.BooleanType), i => or3(not3(okAt(i)), positiveAt(i)))
    // A chain: each conjunct is needed only where the ones before it are not FALSE.
    val chain = BinOpExpr("AND", BinOpExpr("AND", GOk, LitExpr(true, DataType.BooleanType), DataType.BooleanType),
      positive, DataType.BooleanType)
    assertGuarded(chain, i => and3(okAt(i), positiveAt(i)))
  }

  @Test def inEvaluatesAnItemOnlyWhereNoEarlierItemMatched(): Unit = {
    // Rows `ok` does not make TRUE match the first item, so the CAST is never read there.
    val probe = FuncExpr("IF", Seq(GOk, int(-5), int(2)), DataType.IntType)
    assertGuarded(InListExpr(probe, Seq(int(2), GCast), negated = false),
      i => if (okAt(i) != true) true else if (castOf(i) == null) null else false)
  }

  @Test def anOperandStillFailsOnARowThatNeedsIt(): Unit = {
    val b = guarded()
    val e = CaseExpr(Seq(LitExpr(true, DataType.BooleanType) -> GCast), None, DataType.IntType)
    val byVec = assertThrows(scala.Predef.classOf[IllegalArgumentException], () => e.evalVec(b))
    assertEquals("Cannot cast 'x1' to int", byVec.getMessage)
    val byRow = assertThrows(scala.Predef.classOf[IllegalArgumentException], () => e.eval(b, 1))
    assertEquals("Cannot cast 'x1' to int", byRow.getMessage)
  }

  // ===========================================================================
  // INT and BIGINT arithmetic is exact on both paths (plans/robustness/18)
  // ===========================================================================

  private def overflowOnBothPaths(expr: Expr, b: ColumnarBatch, row: Int, message: String): Unit = {
    val byRow = assertThrows(scala.Predef.classOf[ArithmeticException], () => expr.eval(b, row))
    assertEquals(message, byRow.getMessage)
    val byVec = assertThrows(scala.Predef.classOf[ArithmeticException], () => expr.evalVec(b))
    assertEquals(message, byVec.getMessage)
  }

  @Test def integerArithmeticThatDoesNotFitIsAnErrorOnBothPaths(): Unit = {
    val ints = batch("a" -> intCol(i => if (i == 5) Int.MaxValue else if (i == 6) Int.MinValue else i - 30),
      "b" -> intCol(i => if (i == 6) -1 else 1 + i % 3))
    val a = ColRefExpr(0, "a", DataType.IntType)
    val b = ColRefExpr(1, "b", DataType.IntType)
    def op(o: String) = BinOpExpr(o, a, b, DataType.IntType)
    overflowOnBothPaths(op("+"), ints, 5, "Integer overflow: 2147483647 + 3 does not fit INT")
    val below = batch("a" -> intCol(i => if (i == 4) Int.MinValue else i), "b" -> intCol(_ => 1))
    overflowOnBothPaths(BinOpExpr("-", a, b, DataType.IntType), below, 4, "Integer overflow: -2147483648 - 1 does not fit INT")
    overflowOnBothPaths(op("*"), ints, 5, "Integer overflow: 2147483647 * 3 does not fit INT")
    overflowOnBothPaths(op("/"), ints, 6, "Integer overflow: -2147483648 / -1 does not fit INT")
    overflowOnBothPaths(UnaryOpExpr("-", a, DataType.IntType), ints, 6, "Integer overflow: -(-2147483648) does not fit INT")
    overflowOnBothPaths(FuncExpr("ABS", Seq(a), DataType.IntType), ints, 6, "Integer overflow: ABS(-2147483648) does not fit INT")
    // A remainder never overflows: MIN % -1 is 0.
    assertParity(op("%"), ints)

    val longs = batch("a" -> longCol(i => if (i == 5) Long.MaxValue else if (i == 6) Long.MinValue else i - 30L),
      "b" -> longCol(i => if (i == 6) -1L else 1L + i % 3))
    val la = ColRefExpr(0, "a", DataType.LongType)
    val lb = ColRefExpr(1, "b", DataType.LongType)
    overflowOnBothPaths(BinOpExpr("+", la, lb, DataType.LongType), longs, 5,
      "Integer overflow: 9223372036854775807 + 3 does not fit BIGINT")
    overflowOnBothPaths(BinOpExpr("*", la, lb, DataType.LongType), longs, 5,
      "Integer overflow: 9223372036854775807 * 3 does not fit BIGINT")
    overflowOnBothPaths(BinOpExpr("/", la, lb, DataType.LongType), longs, 6,
      "Integer overflow: -9223372036854775808 / -1 does not fit BIGINT")
    overflowOnBothPaths(UnaryOpExpr("-", la, DataType.LongType), longs, 6,
      "Integer overflow: -(-9223372036854775808) does not fit BIGINT")
    overflowOnBothPaths(FuncExpr("ABS", Seq(la), DataType.LongType), longs, 6,
      "Integer overflow: ABS(-9223372036854775808) does not fit BIGINT")
    // Where nothing overflows, the two paths agree, as before.
    val small = batch("a" -> intCol(i => i - 30), "b" -> intCol(i => i % 5 - 2))
    Seq("+", "-", "*", "/", "%").foreach { o =>
      assertParity(BinOpExpr(o, ColRefExpr(0, "a", DataType.IntType), ColRefExpr(1, "b", DataType.IntType), DataType.IntType), small)
    }
  }

  @Test def aCastToAnIntegerTruncatesAndFailsPastTheType(): Unit = {
    val ds = batch("d" -> doubleCol(i => Seq(2.7, -2.7, 2147483647.9, -2147483648.9, 0.0)(i % 5)))
    assertParity(CastExpr(ColRefExpr(0, "d", DataType.DoubleType), DataType.IntType), ds)
    assertEquals(Seq(2, -2, 2147483647, -2147483648, 0),
      (0 until 5).map(CastExpr(ColRefExpr(0, "d", DataType.DoubleType), DataType.IntType).eval(ds, _)))
    val bad = batch("d" -> doubleCol(i => Seq(Double.NaN, 2147483648.0, Double.NegativeInfinity, 1.0)(i % 4)))
    overflowOnBothPaths(CastExpr(ColRefExpr(0, "d", DataType.DoubleType), DataType.IntType), bad, 0,
      "Cannot cast NaN to INT: it has no integer value")
    assertEquals("Integer overflow: 2.147483648E9 does not fit INT",
      assertThrows(scala.Predef.classOf[ArithmeticException],
        () => CastExpr(ColRefExpr(0, "d", DataType.DoubleType), DataType.IntType).eval(bad, 1)).getMessage)
    val ls = batch("l" -> longCol(i => if (i == 3) 3000000000L else i.toLong))
    overflowOnBothPaths(CastExpr(ColRefExpr(0, "l", DataType.LongType), DataType.IntType), ls, 3,
      "Integer overflow: 3000000000 does not fit INT")
    val decs = batch("m" -> decCol(DataType.DecimalType(20, 2), i => if (i == 2) "9223372036854775808.50" else "-2.99"))
    overflowOnBothPaths(CastExpr(ColRefExpr(0, "m", DataType.DecimalType(20, 2)), DataType.LongType), decs, 2,
      "Integer overflow: 9223372036854775808.50 does not fit BIGINT")
    assertEquals(-2L, CastExpr(ColRefExpr(0, "m", DataType.DecimalType(20, 2)), DataType.LongType).eval(decs, 0))
  }

  // ===========================================================================
  // The vector path's fast kernels against the row path
  // ===========================================================================

  /** A case-sensitive pattern with no `_` is matched by `String` searches
    * (`LikeExpr.Segments`), not its regex: every pattern shape, overlapping
    * prefix and suffix, runs that repeat, escapes of `%` and `_` and an
    * escape that is `%`, characters past the BMP and line breaks, on both
    * paths. */
  @Test def likeLiteralSegmentsMatchAsTheirRegexDoes(): Unit = {
    val emoji = new String(Character.toChars(0x1F600))
    val texts = Seq("", "a", "aa", "aba", "abab", "ab", "ba", "a%b", "a_b", "50%", "x\ny", "line\nbreak",
      emoji, "x" + emoji + "y", emoji + emoji, "abcabc", "cab", "aXbXc", "aXc")
    val b = batch("s" -> stringCol(i => texts(i % texts.length), i => i % 23 == 22))
    val s = ColRefExpr(0, "s", DataType.StringType)
    val patterns = Seq("", "%", "%%", "a", "a%", "%a", "%a%", "a%a", "a%b%a", "ab%ab", "%b%", "a%%b", "%ab%ab%",
      "a\\%b", "50\\%", "a\\_b", "%\\%", emoji + "%", "%" + emoji, "%" + emoji + "%", "x%y", "%c", "aX%Xc",
      "a%b%b", "%b%b", "%a%a")
    for (p <- patterns; negated <- Seq(false, true)) {
      assertTrue(s"'$p' takes the segments path", LikeExpr.segments(p, LikeSyntax.Default).isDefined)
      assertParity(LikeExpr(s, LitExpr(p, DataType.StringType), negated), b)
    }
    val percentEscape = LikeSyntax(escape = Some('%'))
    for (p <- Seq("a%%b", "%%", "50%%"))
      assertParity(LikeExpr(s, LitExpr(p, DataType.StringType), negated = false, percentEscape), b)
    // A `_`, ILIKE and a trailing escape keep the regex.
    assertEquals(None, LikeExpr.segments("a_b", LikeSyntax.Default))
    assertEquals(None, LikeExpr.segments("a%", LikeSyntax(caseInsensitive = true)))
    assertEquals(None, LikeExpr.segments("ab\\", LikeSyntax.Default))
  }

  /** A comparison with a literal, or with the binder's cast of one, on either
    * side, reads the column against the constant (`VecOps.compareScalar`):
    * every operator over every type it takes, NaN and the zeros among the
    * floats, NULLs in the column. */
  @Test def comparisonWithAConstantOnEitherSide(): Unit = {
    val ops = Seq("=", "<>", "<", "<=", ">", ">=")
    val b = batch(
      "i" -> intCol(i => i - 32, EveryOther),
      "l" -> longCol(i => (i - 32).toLong * 1000000000000L, i => i % 7 == 0),
      "f" -> floatCol(i => SpecialFloats(i % 8), i => i % 9 == 0),
      "d" -> doubleCol(i => SpecialDoubles(i % 8), i => i % 10 == 0),
      "s" -> stringCol(i => Seq("BUY", "SELL", "", "buy", "BUYS")(i % 5), i => i % 11 == 0),
      "day" -> dateCol(i => (i - 32) * 400, i => i % 6 == 0))
    val i = ColRefExpr(0, "i", DataType.IntType)
    val l = ColRefExpr(1, "l", DataType.LongType)
    val f = ColRefExpr(2, "f", DataType.FloatType)
    val d = ColRefExpr(3, "d", DataType.DoubleType)
    val s = ColRefExpr(4, "s", DataType.StringType)
    val day = ColRefExpr(5, "day", DataType.DateType)
    val cases: Seq[(Expr, Expr)] = Seq(
      i -> LitExpr(3, DataType.IntType),
      CastExpr(i, DataType.LongType) -> LitExpr(-5L, DataType.LongType),
      l -> CastExpr(LitExpr(0, DataType.IntType), DataType.LongType),
      CastExpr(f, DataType.DoubleType) -> CastExpr(LitExpr(0, DataType.IntType), DataType.DoubleType),
      CastExpr(f, DataType.DoubleType) -> LitExpr(-0.0, DataType.DoubleType),
      CastExpr(f, DataType.DoubleType) -> LitExpr(Double.NaN, DataType.DoubleType),
      d -> LitExpr(1.0, DataType.DoubleType),
      d -> LitExpr(Double.NegativeInfinity, DataType.DoubleType),
      s -> LitExpr("BUY", DataType.StringType),
      s -> LitExpr("", DataType.StringType),
      day -> LitExpr(java.time.LocalDate.of(1970, 2, 1), DataType.DateType))
    for ((col, constant) <- cases; op <- ops) {
      assertParity(BinOpExpr(op, col, constant, DataType.BooleanType), b)
      assertParity(BinOpExpr(op, constant, col, DataType.BooleanType), b)
    }
    // A NULL literal compares to NULL on every row.
    assertParity(BinOpExpr("=", i, LitExpr(null, DataType.IntType), DataType.BooleanType), b)
  }

  private def dateCol(days: Int => Int, nullAt: Int => Boolean): DateVector = {
    val arr = new Array[Int](N)
    val nulls = new util.BitSet(N)
    var i = 0
    while (i < N) { if (nullAt(i)) nulls.set(i) else arr(i) = days(i); i += 1 }
    new DateVector(arr, nulls, N)
  }

  /** Each numeric cast the vector path converts in one loop gives what the
    * row path's `Casts.cast` gives, and a value a narrowing cannot hold fails
    * both paths with the same message. */
  @Test def numericCastKernelsAgreeWithTheRowPath(): Unit = {
    val b = batch(
      "i" -> intCol(i => (i - 32) * 70000000, EveryOther),
      "l" -> longCol(i => (i - 32).toLong * 100000, i => i % 5 == 0),
      "f" -> floatCol(i => Seq(0.0f, -0.0f, 1.5f, -2.25f, Float.PositiveInfinity, Float.NegativeInfinity, 3.5f,
        1e-30f)(i % 8) * (i + 1), i => i % 9 == 0),
      "d" -> doubleCol(i => (i - 32) * 1.25e3, i => i % 4 == 0))
    val i = ColRefExpr(0, "i", DataType.IntType)
    val l = ColRefExpr(1, "l", DataType.LongType)
    val f = ColRefExpr(2, "f", DataType.FloatType)
    val d = ColRefExpr(3, "d", DataType.DoubleType)
    for (t <- Seq(DataType.LongType, DataType.FloatType, DataType.DoubleType, DataType.DecimalType(20, 2)))
      assertParity(CastExpr(i, t), b)
    for (t <- Seq(DataType.IntType, DataType.FloatType, DataType.DoubleType, DataType.DecimalType(30, 3)))
      assertParity(CastExpr(l, t), b)
    assertParity(CastExpr(f, DataType.DoubleType), b)
    for (t <- Seq(DataType.FloatType, DataType.LongType)) assertParity(CastExpr(d, t), b)
    // Values a narrowing cannot hold: the vector path fails on the row the
    // row path fails on, in its words.
    val wide = batch(
      "l" -> longCol(i => if (i == 3) 3000000000L else i.toLong),
      "d" -> doubleCol(i => if (i == 4) 1e300 else if (i == 5) 1e-300 else i.toDouble),
      "n" -> doubleCol(i => if (i == 6) Double.NaN else if (i == 7) 1e19 else i.toDouble),
      "g" -> floatCol(i => if (i == 8) Float.PositiveInfinity else i.toFloat))
    def sameFailure(e: Expr, row: Int): Unit = {
      val byRow = assertThrows(scala.Predef.classOf[ArithmeticException], () => e.eval(wide, row))
      val byVec = assertThrows(scala.Predef.classOf[ArithmeticException], () => e.evalVec(wide))
      assertEquals(s"$e", byRow.getMessage, byVec.getMessage)
    }
    sameFailure(CastExpr(ColRefExpr(0, "l", DataType.LongType), DataType.IntType), 3)
    sameFailure(CastExpr(ColRefExpr(1, "d", DataType.DoubleType), DataType.FloatType), 4)
    val tiny = batch("d" -> doubleCol(i => if (i == 5) 1e-300 else i.toDouble))
    val underflow = CastExpr(ColRefExpr(0, "d", DataType.DoubleType), DataType.FloatType)
    assertEquals(
      assertThrows(scala.Predef.classOf[ArithmeticException], () => underflow.eval(tiny, 5)).getMessage,
      assertThrows(scala.Predef.classOf[ArithmeticException], () => underflow.evalVec(tiny)).getMessage)
    sameFailure(CastExpr(ColRefExpr(2, "n", DataType.DoubleType), DataType.LongType), 6)
    val big = batch("n" -> doubleCol(i => if (i == 7) 1e19 else i.toDouble))
    val pastLong = CastExpr(ColRefExpr(0, "n", DataType.DoubleType), DataType.LongType)
    assertEquals(
      assertThrows(scala.Predef.classOf[ArithmeticException], () => pastLong.eval(big, 7)).getMessage,
      assertThrows(scala.Predef.classOf[ArithmeticException], () => pastLong.evalVec(big)).getMessage)
    sameFailure(CastExpr(ColRefExpr(3, "g", DataType.FloatType), DataType.LongType), 8)
  }

  /** A cast of a literal is worked out once and spread over the batch; a
    * cast of one that fails still fails only where a row reads it, and not
    * at all on a batch with no rows. */
  @Test def aCastOfALiteralIsWorkedOutOnce(): Unit = {
    val b = batch("x" -> intCol(i => i))
    assertParity(CastExpr(LitExpr(7, DataType.IntType), DataType.DoubleType), b)
    assertParity(CastExpr(LitExpr(null, DataType.IntType), DataType.LongType), b)
    assertParity(CastExpr(CastExpr(LitExpr(3, DataType.IntType), DataType.LongType), DataType.DoubleType), b)
    val bad = CastExpr(LitExpr("abc", DataType.StringType), DataType.IntType)
    assertEquals(None, bad.folded)
    assertThrows(scala.Predef.classOf[IllegalArgumentException], () => bad.evalVec(b))
    val empty = ColumnarBatch.fromColumns(Schema(Vector(Field("x", DataType.IntType))),
      Array[ColumnVector](new IntVector(new Array[Int](1), new util.BitSet(1), 1)), 0)
    assertEquals(DataType.IntType, bad.evalVec(empty).dataType)
  }

  /** A row holding the very `String` the row before it held answers as that
    * row did, in a comparison with a constant and in LIKE, as a parquet
    * dictionary's runs make common: runs of one instance, NULLs between, and
    * equal strings that are other instances, on both paths. */
  @Test def aRunOfOneStringAnswersAsItsFirstRowDid(): Unit = {
    val words = Vector("BUY", "SELL", "BUYER", "")
    val other = new String("BUY".toCharArray)
    val b = batch("s" -> stringCol(i => if (i % 9 == 4) other else words((i / 5) % words.length), i => i % 7 == 6))
    val s = ColRefExpr(0, "s", DataType.StringType)
    for (op <- Seq("=", "<>", "<", ">="))
      assertParity(BinOpExpr(op, s, LitExpr("BUY", DataType.StringType), DataType.BooleanType), b)
    for (p <- Seq("BUY%", "%E%", "_UY")) assertParity(LikeExpr(s, LitExpr(p, DataType.StringType), negated = false), b)
  }

  /** `Ops.floatCompare` is one total order: numbers in their IEEE order, the
    * two zeros equal, and NaN, whatever its bits, equal to itself and above
    * every number, the infinities included. Held against ranks written out
    * here, since every other test compares two paths that both call it. */
  @Test def floatCompareIsOneTotalOrder(): Unit = {
    val otherNaN = java.lang.Double.longBitsToDouble(0x7ff0000000000001L)
    val ranked: Seq[(Double, Int)] = Seq(
      Double.NegativeInfinity -> 0, -Double.MaxValue -> 1, -1.5 -> 2, -Double.MinPositiveValue -> 3,
      -0.0 -> 4, 0.0 -> 4, Double.MinPositiveValue -> 5, 1.5 -> 6, Double.MaxValue -> 7,
      Double.PositiveInfinity -> 8, Double.NaN -> 9, otherNaN -> 9)
    for ((a, ra) <- ranked; (b, rb) <- ranked)
      assertEquals(s"floatCompare($a, $b)", Integer.signum(ra - rb), Ops.floatCompare(a, b))
  }

  /** A cast of an INT, BIGINT or FLOAT column to DOUBLE compared with a
    * constant reads the column in place (`VecOps.compareWidenedScalar`),
    * widening each value as the cast does: past 2^53 a BIGINT rounds to the
    * double its neighbours round to, and NaN, the zeros and NULLs compare as
    * the row path has them, the constant on either side. */
  @Test def aWidenedColumnComparesAsItsCastDoes(): Unit = {
    val b = batch(
      "i" -> intCol(i => i - 32, i => i % 9 == 0),
      "big" -> longCol(i => (1L << 53) + (i - 32), i => i % 7 == 0),
      "f" -> floatCol(i => SpecialFloats(i % 8), i => i % 10 == 0))
    val cols = Seq(ColRefExpr(0, "i", DataType.IntType), ColRefExpr(1, "big", DataType.LongType),
      ColRefExpr(2, "f", DataType.FloatType))
    val constants = Seq(-0.5, 0.0, -0.0, 3.0, 9.007199254740992e15, 9.007199254740994e15, Double.NaN,
      Double.PositiveInfinity)
    for (col <- cols; c <- constants; op <- Seq("=", "<>", "<", "<=", ">", ">=")) {
      val cast = CastExpr(col, DataType.DoubleType)
      assertEquals(Some(col), VecOps.widenedOperand(cast))
      val lit = LitExpr(c, DataType.DoubleType)
      assertParity(BinOpExpr(op, cast, lit, DataType.BooleanType), b)
      assertParity(BinOpExpr(op, lit, cast, DataType.BooleanType), b)
    }
  }

  /** A string compared with a constant, or matched by a literal LIKE, is
    * answered once for each of the last four distinct `String`s the batch
    * held (`VecOps.answerByInstance`): six values interleaved, two of them
    * the same text in distinct instances, so instances leave the four and
    * come back, answer as the row path does. */
  @Test def stringsInterleavedPastFourInstancesAnswerAsTheRowPathDoes(): Unit = {
    val pool = Vector("BUY", "SELL", "BUYER", "", new String("BUY".toCharArray), "XBUY")
    val b = batch("s" -> stringCol(i => pool((i * 7 + i / 5) % pool.length), i => i % 11 == 10))
    val s = ColRefExpr(0, "s", DataType.StringType)
    for (op <- Seq("=", "<>", "<", ">="))
      assertParity(BinOpExpr(op, s, LitExpr("BUY", DataType.StringType), DataType.BooleanType), b)
    for (p <- Seq("BUY%", "%UY%", "_UY"); negated <- Seq(false, true))
      assertParity(LikeExpr(s, LitExpr(p, DataType.StringType), negated), b)
  }

  /** A remainder by zero is NULL row by row, as it is a batch at a time, in
    * every numeric type, and a DECIMAL quotient or remainder by zero is NULL
    * too. (plans/testing/33, W2: the row-wise remainder by zero ran in no
    * test, the batch's in many.) */
  @Test def aRemainderByZeroIsNullRowByRow(): Unit = {
    def arith(op: String, t: DataType, l: Any, r: Any): Any =
      BinOpExpr(op, LitExpr(l, t), LitExpr(r, t), t).eval(null, 0)
    assertNull(arith("%", DataType.IntType, 7, 0))
    assertNull(arith("%", DataType.LongType, 7L, 0L))
    assertNull(arith("%", DataType.FloatType, 7f, 0f))
    assertNull(arith("%", DataType.DoubleType, 7.0, 0.0))
    val dec = DataType.DecimalType(5, 2)
    val (seven, zero) = (new java.math.BigDecimal("7.00"), new java.math.BigDecimal("0.00"))
    assertNull(arith("%", dec, seven, zero))
    assertNull(arith("/", dec, seven, zero))
  }

  /** A text kernel asks its function once for each of the last four
    * distinct instances a batch held, however they interleave: four values
    * cycling through a batch are asked four times (plans/testing/33, W5:
    * m030, which kept two slots and asked again, survived every answer). */
  @Test def aTextKernelAsksOnceForEachOfFourInstances(): Unit = {
    val values = Array("BUY", "SELL", "HOLD", "WAIT").map(s => new String(s))
    val a = Array.tabulate(40)(i => values(i % 4))
    var asked = 0
    val out = new Array[Boolean](40)
    VecOps.answerByInstance(a, 40, out, new java.util.BitSet(40), s => { asked += 1; s.startsWith("S") })
    assertEquals(4, asked)
    assertEquals((0 until 40).map(_ % 4 == 1), out.toSeq)
  }
}

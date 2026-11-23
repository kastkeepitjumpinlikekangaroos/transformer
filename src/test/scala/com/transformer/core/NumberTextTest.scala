package com.transformer.core

import org.junit.Assert._
import org.junit.Test

import java.math.{BigDecimal => JBigDecimal, RoundingMode}
import scala.jdk.CollectionConverters._

/** `NumberText`, the one grammar a CSV field and a CAST from text read a
  * number by: its fast path and the JDK's read the same doubles and floats,
  * and a DECIMAL's text is read as `BigDecimal` reads it, in time linear in its
  * length whatever its exponent. */
class NumberTextTest {

  private val HalfUp = RoundingMode.HALF_UP
  private val Exact = RoundingMode.UNNECESSARY

  /** `NumberText`'s fast path reads an exponent of four digits at most
    * (`1e0022` is `1e22`), and a longer one takes the JDK's path, which reads
    * the very same double and float; an exponent of ten digits or more is no
    * DOUBLE or FLOAT where it reads as an infinity or as a nonzero 0, and a
    * DECIMAL's is judged by the digits it puts before the point or after it
    * (plans/testing/21, W5: the cap's far side; plans/testing/24, W1). */
  @Test def anExponentPastTheFastPathsFourDigitsReadsAsTheJdkReadsIt(): Unit = {
    for (t <- Seq("1e0022", "1e00022", "1e+0022", "15e-0003", "15e-00003", "2.5E0010", "2.5E000000000010",
        "1e0000000001", "-7e-0000000001", "3e00000000000000000000")) {
      assertEquals(s"DOUBLE '$t'", java.lang.Double.doubleToRawLongBits(java.lang.Double.parseDouble(t)),
        java.lang.Double.doubleToRawLongBits(NumberText.double(t)))
      assertEquals(s"FLOAT '$t'", java.lang.Float.floatToRawIntBits(java.lang.Float.parseFloat(t)),
        java.lang.Float.floatToRawIntBits(NumberText.float(t)))
    }
    for (t <- Seq("1e9999999999", "1e2147483648", "-1e99999999999", "1e-9999999999", "1e-2147483649")) {
      assertThrows(s"DOUBLE '$t'", classOf[RuntimeException], () => { val _ = NumberText.double(t) })
      assertThrows(s"FLOAT '$t'", classOf[RuntimeException], () => { val _ = NumberText.float(t) })
    }
    // Past a DECIMAL's integer digits a number is no value of it; one below
    // a tenth of its scale's last digit rounds to 0, or is refused read exactly.
    val wide = DataType.DecimalType(38, 0)
    for (t <- Seq("1e9999999999", "1e2147483649", "1e2147483648", "-1e99999999999", "1e38"))
      assertThrows(s"DECIMAL '$t'", classOf[RuntimeException], () => { val _ = NumberText.decimal(t, wide, HalfUp) })
    for (t <- Seq("1e-9999999999", "1e-2147483649", "-1e-2147483648")) {
      assertEquals(s"DECIMAL '$t'", new java.math.BigDecimal("0"), NumberText.decimal(t, wide, HalfUp))
      assertThrows(s"DECIMAL '$t' read exactly", classOf[RuntimeException],
        () => { val _ = NumberText.decimal(t, wide, Exact) })
    }
    assertEquals(new java.math.BigDecimal("10000000000000000000000"), NumberText.decimal("1e0022", wide, Exact))
    assertEquals(new java.math.BigDecimal("10"), NumberText.decimal("1e0000000001", wide, Exact))
    // An exponent of more digits than a long holds is read to its end, its
    // value fixed past 10^15. (plans/testing/33, W2)
    assertThrows(classOf[RuntimeException], () => { val _ = NumberText.decimal("1e10000000000000000000", wide, HalfUp) })
    assertEquals(new java.math.BigDecimal("0"), NumberText.decimal("1e-10000000000000000000", wide, HalfUp))
    assertThrows(classOf[IllegalArgumentException], () => { val _ = NumberText.decimal("1", wide, java.math.RoundingMode.FLOOR) })
  }

  /** `NumberText` reads a decimal of few digits by one exact multiplication
    * or division (Clinger's fast path) and every other through the JDK: both
    * must give the very double `Double.parseDouble` gives, and the very float
    * `Float.parseFloat` gives, bit for bit, signed zeros included, and refuse
    * what they refused. Decimals drawn around the fast path's edges: 1 to 18
    * significant digits, leading and trailing zeros, a point anywhere, powers
    * of ten to 30 either way, either sign. */
  @Test def aDecimalReadsAsTheJdkReadsItOnEitherPath(): Unit = {
    val rnd = new scala.util.Random(20261108L)
    def digits(n: Int): String = Iterator.fill(n)(('0' + rnd.nextInt(10)).toChar).mkString
    val texts = Iterator.fill(200000) {
      val whole = digits(rnd.nextInt(10))
      val fraction = if (rnd.nextBoolean()) "." + digits(rnd.nextInt(10)) else ""
      val body = if (whole.isEmpty && fraction.length <= 1) "0" + fraction else whole + fraction
      val exponent = rnd.nextInt(4) match {
        case 0 => s"e${rnd.nextInt(61) - 30}"
        case 1 => s"E+${rnd.nextInt(12)}"
        case _ => ""
      }
      Seq("", "-", "+")(rnd.nextInt(3)) + body + exponent
    }.toVector ++ Seq("0", "-0", "-0.0", "0e5", "1e22", "1e23", "123456789012345", "1234567890123456", "9007199254740993",
      "0.1", "0.2", "0.30000000000000004", "1e-22", "-1e-23", "3.4028235e38", "1.4e-45", "16777217", "1.1754944e-38")
    texts.foreach { t =>
      // A number past the type, or a nonzero one it reads as 0, is refused.
      val nonzero = t.takeWhile(c => c != 'e' && c != 'E').exists(c => c >= '1' && c <= '9')
      val d = java.lang.Double.parseDouble(t)
      if (!d.isInfinite && !(d == 0.0 && nonzero))
        assertEquals(s"DOUBLE '$t'", java.lang.Double.doubleToRawLongBits(d), java.lang.Double.doubleToRawLongBits(NumberText.double(t)))
      else assertThrows(classOf[RuntimeException], () => NumberText.double(t))
      val f = java.lang.Float.parseFloat(t)
      if (!f.isInfinite && !(f == 0.0f && nonzero))
        assertEquals(s"FLOAT '$t'", java.lang.Float.floatToRawIntBits(f), java.lang.Float.floatToRawIntBits(NumberText.float(t)))
      else assertThrows(classOf[RuntimeException], () => NumberText.float(t))
    }
  }

  /** A DECIMAL's text reads as `new BigDecimal(text)` set to the type's scale
    * reads it: rounded half up, or, read exactly, refused where it would
    * round; and refused where it has more digits than the precision, a carry
    * included. Texts drawn with up to 25 digits either side of the point,
    * leading and trailing zeros, and exponents to 60 either way, read as
    * every precision and scale; and the edges of rounding written out. */
  @Test def aDecimalsTextReadsAsBigDecimalSetToTheScaleReadsIt(): Unit = {
    val rnd = new scala.util.Random(20261113L)
    def digits(n: Int): String = Iterator.fill(n)(('0' + rnd.nextInt(10)).toChar).mkString
    def drawn(): String = {
      val whole = (if (rnd.nextInt(4) == 0) "0" * rnd.nextInt(4) else "") + digits(rnd.nextInt(26))
      val fraction = if (rnd.nextBoolean()) "." + digits(rnd.nextInt(26)) + "0" * rnd.nextInt(3) else ""
      val body = if (whole.isEmpty && fraction.length <= 1) "0" + fraction else whole + fraction
      val exponent = rnd.nextInt(3) match {
        case 0 => Seq("e", "E")(rnd.nextInt(2)) + Seq("", "+", "-")(rnd.nextInt(3)) + "0" * rnd.nextInt(3) + rnd.nextInt(61)
        case _ => ""
      }
      Seq("", "-", "+")(rnd.nextInt(3)) + body + exponent
    }
    val edges = Seq("0", "-0", "0.000", "0e99", "0.005", "0.0049999", "-0.005", "-0.001", "9.995", "9.994999",
      "99.995", "1e-400", "-1e-400", "5e-3", "4.999e-3", "123.456", "1.5e3", ".5", "5.", "+.5e-1", "99999999999999999999999999999999999999",
      "99999999999999999999999999999999999999.5", "0.99999999999999999999999999999999999999", "1E+37", "1e37")
    for (text <- edges ++ Iterator.fill(20000)(drawn())) {
      val p = 1 + rnd.nextInt(38)
      val t = DataType.DecimalType(p, rnd.nextInt(p + 1))
      for (rounding <- Seq(HalfUp, Exact)) {
        val expected =
          try Some(new JBigDecimal(text).setScale(t.scale, rounding)).filter(_.precision <= t.precision)
          catch { case _: ArithmeticException => None }
        val got =
          try Some(NumberText.decimal(text, t, rounding)) catch { case NumberText.NotANumber => None }
        assertEquals(s"'$text' as $t, $rounding", expected, got)
      }
    }
    for (text <- Seq("", "+", "-", ".", "e5", "1e", "1e+", "1.2.3", "--1", "1-", " 1", "1 ", "1d", "0x10", "NaN",
        "Infinity", 0x0661.toChar.toString))
      assertThrows(s"'$text'", classOf[RuntimeException],
        () => { val _ = NumberText.decimal(text, DataType.DecimalType(38, 2), HalfUp) })
  }

  /** A DECIMAL's text is judged by its digits and exponent before any power
    * of ten is computed: `1e100000000` was read as a `BigDecimal` and its
    * scale set, which computes 10 to that power and did not return in 90
    * seconds, from a CAST and from a CSV field (plans/testing/24, finding 1).
    * An exponent of twelve digits, and a million digits either side of the
    * point, read at once. */
  @Test def aDecimalsTextIsReadInTimeLinearInItsLength(): Unit = {
    val t = DataType.DecimalType(10, 2)
    val million = 1000000
    val cases: Seq[(String, DataType.DecimalType, Option[String], Option[String])] = Seq(
      // text, type, read half up, read exactly
      ("1e100000000", t, None, None),
      ("1e-300000000", t, Some("0.00"), None),
      ("-1e999999999999", t, None, None),
      ("1e-999999999999", t, Some("0.00"), None),
      ("1" + "0" * million, DataType.DecimalType(38, 0), None, None),
      ("1." + "0" * million, t, Some("1.00"), Some("1.00")),
      ("0." + "0" * million + "1", t, Some("0.00"), None),
      ("9" * million + "e-999990", DataType.DecimalType(38, 2), Some("10000000000.00"), None),
      ("1" + "0" * million + "e-1000000", t, Some("1.00"), Some("1.00")))
    for ((text, dt, halfUp, exact) <- cases) {
      def read(rounding: RoundingMode): Option[String] =
        within(10)(try Some(NumberText.decimal(text, dt, rounding).toPlainString) catch { case NumberText.NotANumber => None })
      assertEquals(s"${text.take(20)}... as $dt", halfUp, read(HalfUp))
      assertEquals(s"${text.take(20)}... as $dt, exactly", exact, read(Exact))
    }
  }

  /** nigeltao/parse-number-fxx-test-data (src/test/data/numbers/README.md):
    * each line's text reads as the FLOAT and the DOUBLE its bits say, but
    * where those bits are an infinity, or a zero for text with a nonzero
    * digit, which the engine's grammar refuses as no value of the type
    * (plans/robustness/24). The vendored sample in every run; with
    * `NUMBER_CORPUS` naming the corpus's `data/` directory, every line of it
    * (docs/testing.md, the offline run). */
  @Test def everyLineOfTheFloatCorpusReadsAsItsBitsSay(): Unit = {
    val files = sys.env.get("NUMBER_CORPUS") match {
      case Some(dir) =>
        val s = java.nio.file.Files.list(java.nio.file.Paths.get(dir))
        try s.iterator().asScala.filter(_.toString.endsWith(".txt")).toVector.sortBy(_.toString) finally s.close()
      case None => Vector(java.nio.file.Paths.get("src/test/data/numbers/parse-number-fxx/sample.txt"))
    }
    val counts = scala.collection.mutable.Map.empty[String, Long].withDefaultValue(0L)
    val wrong = Vector.newBuilder[String]
    for (file <- files) {
      val lines = java.nio.file.Files.lines(file)
      try lines.forEach { line =>
        val f32 = java.lang.Long.parseLong(line.substring(5, 13), 16).toInt
        val f64 = java.lang.Long.parseUnsignedLong(line.substring(14, 30), 16)
        val text = line.substring(31)
        val nonzero = text.takeWhile(c => c != 'e' && c != 'E').exists(c => c >= '1' && c <= '9')
        def check(kind: String, bits: Long, infinite: Boolean, zero: Boolean, read: => Long): Unit = {
          val got = try Some(read) catch { case NumberText.NotANumber => None }
          val want = if (infinite || (zero && nonzero)) None else Some(bits)
          counts(s"$kind ${if (want.isEmpty) if (infinite) "refused past the range" else "refused as 0" else "read"}") += 1
          if (got != want) wrong += s"$kind '$text' (${file.getFileName}): ${got.map(_.toHexString)} where ${want.map(_.toHexString)}"
        }
        check("DOUBLE", f64, (f64 & 0x7fffffffffffffffL) == 0x7ff0000000000000L, (f64 & 0x7fffffffffffffffL) == 0L,
          java.lang.Double.doubleToRawLongBits(NumberText.double(text)))
        check("FLOAT", f32.toLong & 0xffffffffL, (f32 & 0x7fffffff) == 0x7f800000, (f32 & 0x7fffffff) == 0,
          java.lang.Float.floatToRawIntBits(NumberText.float(text)).toLong & 0xffffffffL)
      } finally lines.close()
    }
    println(s"[number] ${files.size} file(s): ${counts.toSeq.sorted.map { case (k, v) => s"$k $v" }.mkString(", ")}")
    val w = wrong.result()
    assertTrue(s"${w.size} wrong, the first: ${w.take(10).mkString("; ")}", w.isEmpty)
    if (sys.env.get("NUMBER_CORPUS").isEmpty) assertEquals(50488L, counts.collect { case (k, v) if k.startsWith("DOUBLE") => v }.sum)
  }

  /** `body`'s result, or a failure once it has run `seconds`: it runs on a
    * daemon thread, so one that does not return holds neither the test nor
    * the JVM. */
  private def within[A](seconds: Int)(body: => A): A = {
    val result = new java.util.concurrent.atomic.AtomicReference[Either[Throwable, A]]()
    val thread = new Thread(() => result.set(try Right(body) catch { case e: Throwable => Left(e) }), "number-text-read")
    thread.setDaemon(true)
    thread.start()
    thread.join(seconds * 1000L)
    if (thread.isAlive) throw new AssertionError(s"not read within $seconds s")
    result.get.fold(e => throw e, identity)
  }
}

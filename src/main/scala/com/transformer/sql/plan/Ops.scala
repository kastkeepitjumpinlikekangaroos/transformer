package com.transformer.sql.plan

import com.transformer.core._

import java.time.{Instant, LocalDate, LocalDateTime, OffsetDateTime, ZoneOffset}
import java.time.chrono.IsoChronology
import java.time.format.{DateTimeFormatter, DateTimeFormatterBuilder, DateTimeParseException, ResolverStyle}
import java.time.temporal.{ChronoField, ChronoUnit}
import java.util

/** Binary operator evaluation, plus NULL-safe equality and ordering helpers. */
object Ops {

  /** Evaluate `lv <op> rv`. Caller guarantees neither side is null. */
  def apply(op: String, lv: Any, rv: Any, lt: DataType, rt: DataType, out: DataType): Any = op match {
    case "+" => arith(lv, rv, out, Plus)
    case "-" => arith(lv, rv, out, Minus)
    case "*" => arith(lv, rv, out, Times)
    case "/" => arith(lv, rv, out, Div)
    case "%" => arith(lv, rv, out, Mod)
    case "="  | "==" => eq(lv, rv)
    case "<>" | "!=" => !eq(lv, rv)
    case "<"  => cmp(lv, rv) < 0
    case "<=" => cmp(lv, rv) <= 0
    case ">"  => cmp(lv, rv) > 0
    case ">=" => cmp(lv, rv) >= 0
    case "||" => lv.toString + rv.toString
    case other => throw new IllegalStateException(s"Unknown binary op '$other'")
  }

  // ---- Equality and the one total order ----
  //
  // Numbers compare by value, exactly where the types allow it. Two integers
  // compare as longs, and a decimal against any number as decimals: its scale
  // is how it is written, not part of the value, so 1.0 = 1.00. Every other
  // pair of numbers has a FLOAT or DOUBLE in it and compares as doubles through
  // [[floatCompare]], one order for `eq` and `cmp` alike: NaN equals NaN and
  // sorts above every other number, and -0.0 equals 0.0. A byte array compares
  // by content, ordered byte by byte as unsigned values, so a prefix sorts
  // first and 0x80 sorts above 0x7f. GROUP BY, DISTINCT, PARTITION BY and join
  // keys (`KeyCodec`) agree with `eq` on every one of these, so `ON a = b`
  // matches the same rows whichever join runs it.

  def eq(a: Any, b: Any): Boolean = (a, b) match {
    case (x: java.math.BigDecimal, y: java.lang.Number) => decimalAgainst(x, y) == 0
    case (x: java.lang.Number, y: java.math.BigDecimal) => decimalAgainst(y, x) == 0
    case (x: java.lang.Number, y: java.lang.Number) if isIntegral(x) && isIntegral(y) =>
      x.longValue == y.longValue
    case (x: java.lang.Number, y: java.lang.Number) =>
      floatCompare(x.doubleValue, y.doubleValue) == 0
    case (x: String, y: String) => x == y
    case (x: java.lang.Boolean, y: java.lang.Boolean) => x.booleanValue == y.booleanValue
    case (x: Array[Byte], y: Array[Byte]) => util.Arrays.equals(x, y)
    case (x, y) => x == y
  }

  def cmp(a: Any, b: Any): Int = (a, b) match {
    case (x: java.math.BigDecimal, y: java.lang.Number) => decimalAgainst(x, y)
    case (x: java.lang.Number, y: java.math.BigDecimal) => -decimalAgainst(y, x)
    case (x: java.lang.Number, y: java.lang.Number) if isIntegral(x) && isIntegral(y) =>
      java.lang.Long.compare(x.longValue, y.longValue)
    case (x: java.lang.Number, y: java.lang.Number) =>
      floatCompare(x.doubleValue, y.doubleValue)
    case (x: String, y: String) => stringCompare(x, y)
    case (x: java.lang.Boolean, y: java.lang.Boolean) => x.compareTo(y)
    case (x: Array[Byte], y: Array[Byte]) => binaryCompare(x, y)
    case (x: java.lang.Comparable[Any] @unchecked, y) => x.compareTo(y)
    case (x, y) => stringCompare(x.toString, y.toString)
  }

  /** The engine's order of two strings: by UTF-16 code unit, as
    * `String.compareTo` has it, so a character past U+FFFF, stored as a
    * surrogate pair below U+E000, sorts below U+E000 to U+FFFF (code points
    * would put it above them, which is how a parquet file's statistics order
    * strings: docs/gotchas.md). `cmp` and a sort's typed order (`KeyOrder`)
    * both order strings here. */
  def stringCompare(a: String, b: String): Int = a.compareTo(b)

  /** The engine's order of two byte arrays: byte by byte as unsigned values,
    * so a prefix sorts first and 0x80 sorts above 0x7f. */
  def binaryCompare(a: Array[Byte], b: Array[Byte]): Int = util.Arrays.compareUnsigned(a, b)

  /** The engine's order of two decimals: by value, whatever their scales,
    * so 1.0 ties 1.00. */
  def decimalCompare(a: java.math.BigDecimal, b: java.math.BigDecimal): Int = a.compareTo(b)

  /** The engine's one comparison of two floats, as Postgres and Spark have it:
    * NaN equals NaN and sorts above every other number, the infinities
    * included, and -0.0 equals 0.0. `=`, `<`, `ORDER BY`, `IN`, `RANK`'s peers
    * and every key all follow it, so no two operators disagree on two floats.
    * (IEEE `==` makes NaN unequal to itself and `java.lang.Double.compare`
    * puts -0.0 below 0.0, which is how the engine once had three float
    * equalities.)
    *
    * Each test is a value, the tests joined by `|` and `&`, which do not
    * short-circuit, so the JIT makes no branch on the operands: a chain of
    * `if`s mispredicted at half the rows of a filter over random data, 47% of
    * a two-FLOAT filter's CPU. */
  def floatCompare(a: Double, b: Double): Int = {
    val below = (a < b) | ((a == a) & (b != b))
    val above = (a > b) | ((a != a) & (b == b))
    (if (above) 1 else 0) - (if (below) 1 else 0)
  }

  /** The boxes of INT and BIGINT, whose values a long holds exactly; past
    * 2^53 a double does not, and 2^53 + 1 would equal 2^53. */
  private def isIntegral(n: java.lang.Number): Boolean =
    n.isInstanceOf[java.lang.Long] || n.isInstanceOf[java.lang.Integer]

  /** Order a decimal against any number, by value. The analyzer widens a
    * number that meets a decimal through a CAST, so this sees a mixed pair only
    * where an operand keeps its own type, as NULLIF's first does, or in a tree
    * built without the analyzer. The other side is read the way that CAST reads it
    * ([[Casts.toDecimal]]); NaN and the infinities have no decimal and take
    * their places in the total order instead. */
  private def decimalAgainst(x: java.math.BigDecimal, y: java.lang.Number): Int = y match {
    case d: java.math.BigDecimal => decimalCompare(x, d)
    case _: java.lang.Double | _: java.lang.Float =>
      val d = y.doubleValue
      if (java.lang.Double.isNaN(d) || d == Double.PositiveInfinity) -1
      else if (d == Double.NegativeInfinity) 1
      else decimalCompare(x, Casts.toDecimal(y))
    case _ => decimalCompare(x, Casts.toDecimal(y))
  }

  private sealed abstract class Arith(val symbol: String)
  private object Plus extends Arith("+")
  private object Minus extends Arith("-")
  private object Times extends Arith("*")
  private object Div extends Arith("/")
  private object Mod extends Arith("%")

  private def arith(lv: Any, rv: Any, out: DataType, op: Arith): Any = {
    out match {
      case d: DataType.DecimalType => Decimals.arith(op.symbol, lv, rv, d)
      case DataType.IntType =>
        val l = lv.asInstanceOf[Number].intValue
        val r = rv.asInstanceOf[Number].intValue
        op match {
          case Plus => Integers.add(l, r)
          case Minus => Integers.subtract(l, r)
          case Times => Integers.multiply(l, r)
          case Div => if (r == 0) null else Integers.divide(l, r)
          case Mod => if (r == 0) null else l % r
        }
      case DataType.LongType =>
        val l = lv.asInstanceOf[Number].longValue
        val r = rv.asInstanceOf[Number].longValue
        op match {
          case Plus => Integers.add(l, r)
          case Minus => Integers.subtract(l, r)
          case Times => Integers.multiply(l, r)
          case Div => if (r == 0L) null else Integers.divide(l, r)
          case Mod => if (r == 0L) null else l % r
        }
      case DataType.FloatType =>
        // Compute in double (like VecOps.floatArith) then narrow to Float at
        // THIS node. The row path must narrow per-node, not just at the final
        // store: a float-typed intermediate that stays in double precision would
        // diverge from evalVec, which narrows every result on its FloatVector
        // store. Narrowing here keeps eval and evalVec equal under composition.
        val l = lv.asInstanceOf[Number].doubleValue
        val r = rv.asInstanceOf[Number].doubleValue
        op match {
          case Plus => (l + r).toFloat
          case Minus => (l - r).toFloat
          case Times => (l * r).toFloat
          case Div => if (r == 0.0) null else (l / r).toFloat
          case Mod => if (r == 0.0) null else (l % r).toFloat
        }
      // Division and % by zero (either zero) are NULL, as for every number
      // type; IEEE's answer was an infinity or NaN.
      case DataType.DoubleType =>
        val l = lv.asInstanceOf[Number].doubleValue
        val r = rv.asInstanceOf[Number].doubleValue
        op match {
          case Plus => l + r
          case Minus => l - r
          case Times => l * r
          case Div => if (r == 0.0) null else l / r
          case Mod => if (r == 0.0) null else l % r
        }
      case other => throw new IllegalStateException(s"Arithmetic on $other not supported")
    }
  }
}

/** INT and BIGINT arithmetic, exact. A result its type cannot hold is an
  * error naming the operation and the type (`Integer overflow: 2147483647 + 1
  * does not fit INT`), as a DECIMAL's is ([[Decimals.fit]]), never a value
  * wrapped round. Both evaluation paths, `ABS`, `SUM` and every CAST to an
  * integer go through here. Division by zero is the caller's NULL; of the
  * divisions, only the smallest value divided by -1 overflows, and no
  * remainder does. */
object Integers {
  private def overflow(what: String, typeName: String): ArithmeticException =
    new ArithmeticException(s"Integer overflow: $what does not fit $typeName")

  def add(a: Int, b: Int): Int =
    try Math.addExact(a, b) catch { case _: ArithmeticException => throw overflow(s"$a + $b", "INT") }
  def subtract(a: Int, b: Int): Int =
    try Math.subtractExact(a, b) catch { case _: ArithmeticException => throw overflow(s"$a - $b", "INT") }
  def multiply(a: Int, b: Int): Int =
    try Math.multiplyExact(a, b) catch { case _: ArithmeticException => throw overflow(s"$a * $b", "INT") }
  def divide(a: Int, b: Int): Int =
    if (a == Int.MinValue && b == -1) throw overflow(s"$a / $b", "INT") else a / b
  def negate(a: Int): Int =
    if (a == Int.MinValue) throw overflow(s"-($a)", "INT") else -a
  def abs(a: Int): Int =
    if (a == Int.MinValue) throw overflow(s"ABS($a)", "INT") else math.abs(a)

  def add(a: Long, b: Long): Long =
    try Math.addExact(a, b) catch { case _: ArithmeticException => throw overflow(s"$a + $b", "BIGINT") }
  def subtract(a: Long, b: Long): Long =
    try Math.subtractExact(a, b) catch { case _: ArithmeticException => throw overflow(s"$a - $b", "BIGINT") }
  def multiply(a: Long, b: Long): Long =
    try Math.multiplyExact(a, b) catch { case _: ArithmeticException => throw overflow(s"$a * $b", "BIGINT") }
  def divide(a: Long, b: Long): Long =
    if (a == Long.MinValue && b == -1L) throw overflow(s"$a / $b", "BIGINT") else a / b
  def negate(a: Long): Long =
    if (a == Long.MinValue) throw overflow(s"-($a)", "BIGINT") else -a
  def abs(a: Long): Long =
    if (a == Long.MinValue) throw overflow(s"ABS($a)", "BIGINT") else math.abs(a)

  /** A SUM's exact value, which its BIGINT result must hold. */
  def sumFits(sum: java.math.BigInteger): Long =
    if (sum.bitLength < 64) sum.longValue
    else throw overflow(s"the SUM ${sum}", "BIGINT")

  /** `n` as an INT: a whole number its value, a fraction truncated toward
    * zero, as Spark casts. A value outside INT, and NaN or an infinity, which
    * have no integer, are errors. */
  def toInt(n: Number): Int = {
    val v = toLong(n, "INT")
    if (v < Int.MinValue || v > Int.MaxValue) throw overflow(shown(n), "INT")
    v.toInt
  }

  /** How an overflow message writes `n`: a decimal in plain digits, as
    * `2147483650` rather than `2.14748365E+9`. */
  private[plan] def shown(n: Number): String = n match {
    case d: java.math.BigDecimal => d.toPlainString
    case other => String.valueOf(other)
  }

  /** `n` as a BIGINT, by the rule of [[toInt]]. */
  def toLong(n: Number): Long = toLong(n, "BIGINT")

  private def toLong(n: Number, typeName: String): Long = n match {
    case i: java.lang.Integer => i.longValue
    case l: java.lang.Long => l.longValue
    case d: java.math.BigDecimal =>
      val whole = d.setScale(0, java.math.RoundingMode.DOWN).unscaledValue
      if (whole.bitLength >= 64) throw overflow(d.toPlainString, typeName)
      whole.longValue
    case _ =>
      val d = n.doubleValue
      if (d.isNaN || d.isInfinite) throw new ArithmeticException(s"Cannot cast $d to $typeName: it has no integer value")
      // Every double at or past 2^63 in magnitude, which is one, is out of range.
      if (d >= 9.223372036854775807E18 || d < -9.223372036854775808E18) throw overflow(String.valueOf(d), typeName)
      d.toLong
  }
}

/** Type-promoting casts at value level. Only invoked for non-null values. A
  * DATE comes back as a `LocalDate` and a TIMESTAMP as an `Instant`, the values
  * a `DateVector` and a `TimestampVector` box to, so the row path and the
  * vector path agree. */
object Casts {
  def cast(v: Any, from: DataType, to: DataType): Any = {
    if (v == null) return null
    if (from == to) return v
    to match {
      // A decimal's text is its digits, as CSV writes it: its `toString` was
      // scientific past six zeros after the point, so 0.000000100 was 1.00E-7.
      case DataType.StringType => v match {
        case d: java.math.BigDecimal => d.toPlainString
        case other => other.toString
      }
      case DataType.IntType =>
        v match {
          case s: String => parseNumber(s, to)(NumberText.int)
          case n: Number => Integers.toInt(n)
          case b: Boolean => if (b) 1 else 0
          case _ => v.toString.toInt
        }
      case DataType.LongType =>
        v match {
          case s: String => parseNumber(s, to)(NumberText.long)
          case n: Number => Integers.toLong(n)
          case b: Boolean => if (b) 1L else 0L
          case _ => v.toString.toLong
        }
      case DataType.FloatType =>
        v match {
          case s: String => parseNumber(s, to)(NumberText.float)
          case n: Number => toFloat(n)
          case b: Boolean => if (b) 1.0f else 0.0f
          case _ => v.toString.toFloat
        }
      case DataType.DoubleType =>
        v match {
          case s: String => parseNumber(s, to)(NumberText.double)
          case n: Number => n.doubleValue
          case b: Boolean => if (b) 1.0 else 0.0
          case _ => v.toString.toDouble
        }
      case DataType.BooleanType =>
        v match {
          case b: Boolean => b
          case s: String => parseBoolean(s)
          case n: Number => n.doubleValue != 0.0
          case _ => v.toString.equalsIgnoreCase("true")
        }
      case DataType.DateType =>
        v match {
          case d: LocalDate => d
          // A timestamp's date in UTC, like every time in the engine.
          case i: Instant => LocalDate.ofInstant(i, ZoneOffset.UTC)
          case s: String => storable(parseDate(s))
          case _ => throw new IllegalArgumentException(s"Cannot cast $v to date")
        }
      // A DATE reaches millions of years further than a TIMESTAMP, so a date's
      // midnight may be no TIMESTAMP.
      case DataType.TimestampType =>
        v match {
          case i: Instant => i
          case d: LocalDate => storable(d.atStartOfDay(ZoneOffset.UTC).toInstant)
          case s: String => storable(parseInstant(s))
          case _ => throw new IllegalArgumentException(s"Cannot cast $v to timestamp")
        }
      // A decimal cast to another DECIMAL becomes a value of it, rounded half
      // up to its scale and an error past its digits (`Decimals.fit`). The
      // analyzer casts one decimal to another to give values that become one
      // result a type that holds them, so that rounds only past 38 digits,
      // and to compare two as the type that holds both, which never rounds.
      // Any other number is read exactly, as the decimal it is, an integer at
      // the target's scale: the analyzer casts one to a DECIMAL to compare it
      // with one, where rounding it would change which rows match, or to a
      // DECIMAL every value of its type fits. Text, which the analyzer never
      // casts to a DECIMAL (a string beside one is refused), is read as a
      // CAST the query writes reads it. A CAST the query writes is
      // [[toWrittenDecimal]], which fits every value to its type.
      case t: DataType.DecimalType =>
        v match {
          case d: java.math.BigDecimal => Decimals.fit(d, t)
          case n @ (_: java.lang.Integer | _: java.lang.Long) => toDecimal(n.asInstanceOf[Number]).setScale(t.scale)
          case n: Number if isFinite(n) => toDecimal(n)
          case s: String => toWrittenDecimal(s, t)
          case _ => throw new IllegalArgumentException(s"Cannot cast $v to $t")
        }
      case other => throw new IllegalArgumentException(s"CAST to $other not implemented")
    }
  }

  /** A number as the decimal it is: an integer exactly, and a FLOAT or DOUBLE
    * as the decimal it prints as, the shortest one that reads back as it, so
    * 0.1 is 0.1 rather than the binary fraction nearest it. NaN and the
    * infinities have no decimal; callers rule them out first. */
  def toDecimal(n: Number): java.math.BigDecimal = n match {
    case d: java.math.BigDecimal => d
    case d: java.lang.Double => java.math.BigDecimal.valueOf(d.doubleValue)
    case f: java.lang.Float => new java.math.BigDecimal(java.lang.Float.toString(f.floatValue))
    case i: java.math.BigInteger => new java.math.BigDecimal(i)
    case _ => java.math.BigDecimal.valueOf(n.longValue)
  }

  /** `v` as a value of `t`, the DECIMAL a query's `CAST(x AS DECIMAL(p,s))`
    * names ([[DecimalCastExpr]]). Every number is fitted to the type
    * ([[Decimals.fit]]): rounded half up to its scale, and an error when its
    * integer part has more digits than the type holds. A FLOAT or DOUBLE is
    * read as the decimal it prints as, as everywhere a DECIMAL meets one, and
    * NaN and the infinities, which have no decimal, are errors. Text is read
    * by the grammar CSV reads a decimal by, fitted the same way as it is read
    * ([[NumberText.decimal]], judged by its digits and exponent before any
    * power of ten is computed, so `'1e100000000'` is refused at once), so
    * text that is no number, or one too long for the type, is an error naming
    * it, as text past an INT's range is. A BOOLEAN is 1 or 0, as it is for
    * every number type. */
  def toWrittenDecimal(v: Any, t: DataType.DecimalType): java.math.BigDecimal = v match {
    // A FLOAT or DOUBLE past the type is named as it prints (1.0E300), not by
    // every digit of its decimal.
    case n @ (_: java.lang.Double | _: java.lang.Float) if isFinite(n.asInstanceOf[Number]) =>
      try Decimals.fit(toDecimal(n.asInstanceOf[Number]), t)
      catch { case _: ArithmeticException => throw new ArithmeticException(s"Decimal overflow: $n does not fit $t") }
    case n: Number if isFinite(n) => Decimals.fit(toDecimal(n), t)
    case n: Number => throw new IllegalArgumentException(s"Cannot cast $n to $t")
    case s: String => parseNumber(s, t)(NumberText.decimal(_, t, java.math.RoundingMode.HALF_UP))
    case b: Boolean => Decimals.fit(if (b) java.math.BigDecimal.ONE else java.math.BigDecimal.ZERO, t)
    case other => throw new IllegalArgumentException(s"Cannot cast $other to $t")
  }

  /** `n` as a FLOAT, the nearest one, or an error when the FLOAT it would be
    * is no value it holds: a finite number past a FLOAT's largest, which would
    * be an infinity, or a nonzero one so small it would be 0, as text that
    * says either is no FLOAT ([[NumberText.float]]). NaN and the infinities
    * are their own FLOAT. */
  def toFloat(n: Number): Float = {
    val f = n.floatValue
    if (isFinite(n) && (f.isInfinite || (f == 0.0f && n.doubleValue != 0.0)))
      throw new ArithmeticException(
        if (f.isInfinite) s"Float overflow: ${Integers.shown(n)} does not fit FLOAT"
        else s"Float underflow: ${Integers.shown(n)} is too small for a FLOAT, which would read it as 0")
    f
  }

  private[plan] def isFinite(n: Number): Boolean = n match {
    case _: java.lang.Double | _: java.lang.Float => java.lang.Double.isFinite(n.doubleValue)
    case _ => true
  }

  /** A number in [[NumberText]]'s grammar, the one CSV reads, which the
    * type can hold. It was the JDK's, which read `'5d'` and `'0x1p3'`, digits
    * of any script, and `'1e400'` as an infinity. */
  private def parseNumber[T](s: String, to: DataType)(parse: String => T): T =
    try parse(s)
    catch { case NumberText.NotANumber => throw new IllegalArgumentException(s"Cannot cast '$s' to $to") }

  /** `d`, a date a DATE holds, or an error naming it: on the row path a cast's
    * date stays a `LocalDate`, which reaches further than the column it lands
    * in, so the row and the vector path answered differently past it. */
  private def storable(d: LocalDate): LocalDate = { val _ = DateVector.epochDay(d); d }

  /** `i`, an instant a TIMESTAMP holds, or an error naming it. */
  private def storable(i: Instant): Instant = { val _ = TimestampVector.epochMicros(i); i }

  /** `true` or `false` in any case, the text CSV inference reads as a
    * BOOLEAN. Any other text is an error rather than false. */
  private def parseBoolean(s: String): Boolean =
    if (s.equalsIgnoreCase("true")) true
    else if (s.equalsIgnoreCase("false")) false
    else throw new IllegalArgumentException(s"Cannot cast '$s' to boolean")

  /** The text a CAST to TIMESTAMP reads: an ISO date, then optionally a time
    * and then optionally `Z` or an offset. */
  private val TemporalText: DateTimeFormatter = new DateTimeFormatterBuilder()
    .append(DateTimeFormatter.ISO_LOCAL_DATE)
    .optionalStart()
    .appendLiteral('T')
    .append(DateTimeFormatter.ISO_LOCAL_TIME)
    .optionalStart().appendOffset("+HH:mm", "Z").optionalEnd()
    .optionalEnd()
    .toFormatter()
    .withChronology(IsoChronology.INSTANCE)
    .withResolverStyle(ResolverStyle.STRICT)

  /** A date alone is its midnight, and a time with no zone is UTC. The result
    * is truncated to the microseconds a `TimestampVector` holds. */
  private def parseInstant(s: String): Instant = {
    // SQL writes a space between the date and the time, ISO a T.
    val iso = if (s.length > 10 && s.charAt(10) == ' ') s.substring(0, 10) + "T" + s.substring(11) else s
    val parsed =
      try TemporalText.parse(iso)
      catch { case _: DateTimeParseException => throw new IllegalArgumentException(s"Cannot cast '$s' to timestamp") }
    val instant =
      if (parsed.isSupported(ChronoField.OFFSET_SECONDS)) OffsetDateTime.from(parsed).toInstant
      else if (parsed.isSupported(ChronoField.HOUR_OF_DAY)) LocalDateTime.from(parsed).toInstant(ZoneOffset.UTC)
      else LocalDate.from(parsed).atStartOfDay(ZoneOffset.UTC).toInstant
    instant.truncatedTo(ChronoUnit.MICROS)
  }

  /** An ISO date and nothing else. Which date a time of day falls on depends
    * on its zone, so a timestamp's text goes through TIMESTAMP, where that is
    * decided, rather than being cut short here. */
  private def parseDate(s: String): LocalDate =
    try LocalDate.parse(s)
    catch {
      case _: DateTimeParseException =>
        val advice =
          try { val _ = parseInstant(s); "; cast it to TIMESTAMP first, then to DATE for its date in UTC" }
          catch { case _: IllegalArgumentException => "" }
        throw new IllegalArgumentException(s"Cannot cast '$s' to date$advice")
    }
}

/** DECIMAL arithmetic: the type each operation's result is declared as, and
  * its value. The types are Spark's and SQL Server's. For a DECIMAL(p1,s1)
  * `l` and a DECIMAL(p2,s2) `r`:
  *
  *   - `l + r` and `l - r` keep the larger scale and add an integer digit to
  *     the wider integer part, for the carry;
  *   - `l * r` adds the scales, and takes p1 + p2 + 1 digits;
  *   - `l / r` takes the scale max(6, s1 + p2 + 1), and the integer digits of
  *     `l` plus the scale of `r` (dividing by 0.01 multiplies by 100);
  *   - `l % r` keeps the larger scale and the narrower integer part, since a
  *     remainder is smaller than both operands.
  *
  * Each type holds its result exactly, but for a quotient, which need not end
  * (1 / 3). Past [[MaxPrecision]] digits the scale gives way, down to 6
  * digits, and the integer part keeps its own, as many as it needs; that
  * is where a sum or a product can round too, or overflow. A value is rounded
  * half up to its type's scale, and one whose integer part is too long for
  * the type is an error, so every result fits the type it is declared as and
  * parquet can write it. */
object Decimals {

  /** The most digits a DECIMAL result is declared with. */
  val MaxPrecision: Int = 38

  /** The fewest fractional digits a result keeps when its type gives way to
    * [[MaxPrecision]]. */
  private val MinAdjustedScale: Int = 6

  /** The DECIMAL every value of an integer type fits: INT's ten digits and
    * BIGINT's nineteen. */
  def ofIntegral(t: DataType): DataType.DecimalType = t match {
    case DataType.IntType => DataType.DecimalType(10, 0)
    case DataType.LongType => DataType.DecimalType(19, 0)
    case other => throw new IllegalArgumentException(s"$other is not an integer type")
  }

  /** A number written in a query, as the decimal it prints as
    * ([[Casts.toDecimal]]), declared with just the digits it has: `2.5` is a
    * DECIMAL(2,1) and `100` a DECIMAL(3,0). */
  def literal(n: Number): LitExpr = {
    if (!Casts.isFinite(n)) throw new IllegalArgumentException(s"$n has no decimal value")
    val d = Casts.toDecimal(n)
    val v = if (d.scale < 0) d.setScale(0) else d
    val t = DataType.DecimalType(math.max(v.precision, v.scale), v.scale)
    if (t.precision > MaxPrecision) throw new IllegalArgumentException(
      s"${shownNumber(v.toPlainString)} has more digits than a DECIMAL holds ($MaxPrecision)")
    LitExpr(v, t)
  }

  /** A number as a message shows it: as written, or for one past 40
    * characters its start and its length, so a literal of ten thousand digits
    * does not make a message of ten thousand characters. */
  def shownNumber(text: String): String =
    if (text.length <= 40) text else s"${text.take(20)}... (${text.length} characters)"

  /** The type `l op r` is declared as, for an arithmetic `op`. */
  def resultType(op: String, l: DataType.DecimalType, r: DataType.DecimalType): DataType.DecimalType = {
    val (p1, s1, p2, s2) = (l.precision, l.scale, r.precision, r.scale)
    op match {
      case "+" | "-" =>
        val s = math.max(s1, s2)
        bounded(math.max(p1 - s1, p2 - s2) + s + 1, s)
      case "*" => bounded(p1 + p2 + 1, s1 + s2)
      case "/" =>
        val s = math.max(MinAdjustedScale, s1 + p2 + 1)
        bounded(p1 - s1 + s2 + s, s)
      case "%" =>
        val s = math.max(s1, s2)
        bounded(math.min(p1 - s1, p2 - s2) + s, s)
      case other => throw new IllegalArgumentException(s"Unknown arithmetic operator '$other'")
    }
  }

  /** The DECIMAL that holds every value of each of `types` as it is: the
    * longest of their integer parts and the largest of their scales (Spark's
    * `widerDecimalType`). It can have more than [[MaxPrecision]] digits, which
    * no result is declared with; two decimals a comparison meets are read as
    * it, so neither is rounded. */
  def wider(types: Seq[DataType.DecimalType]): DataType.DecimalType = {
    val s = types.map(_.scale).max
    DataType.DecimalType(types.map(t => t.precision - t.scale).max + s, s)
  }

  /** The type values of each of `types` are declared as when they become one
    * result, a CASE's or a UNION column's: [[wider]], given way past
    * [[MaxPrecision]] digits as an arithmetic result's is. Past it a value
    * with more fractional digits than the type keeps is rounded, and one
    * with more integer digits is an error, as [[fit]] has it. */
  def holding(types: Seq[DataType.DecimalType]): DataType.DecimalType = {
    val w = wider(types)
    bounded(w.precision, w.scale)
  }

  /** The type of `SUM` over a DECIMAL: every digit a DECIMAL holds, at the
    * input's scale (the input's own digits, should it have more). */
  def sumType(t: DataType.DecimalType): DataType.DecimalType =
    DataType.DecimalType(math.max(MaxPrecision, t.precision), t.scale)

  /** The type of `AVG` over a DECIMAL: four more fractional digits than the
    * input, given way like a quotient's past [[MaxPrecision]]. */
  def avgType(t: DataType.DecimalType): DataType.DecimalType = bounded(t.precision + 4, t.scale + 4)

  /** DECIMAL(p,s), or past [[MaxPrecision]] digits the type that keeps all
    * p - s integer digits and gives way on the scale, to no fewer than
    * min(s, 6) fractional digits. */
  private def bounded(p: Int, s: Int): DataType.DecimalType =
    if (p <= MaxPrecision) DataType.DecimalType(p, s)
    else DataType.DecimalType(MaxPrecision, math.max(MaxPrecision - (p - s), math.min(s, MinAdjustedScale)))

  /** `l op r` as a value of `t`, the type [[resultType]] gives the operation.
    * NULL for a division or a remainder by zero, as for integers. */
  def arith(op: String, lv: Any, rv: Any, t: DataType.DecimalType): java.math.BigDecimal = {
    val l = Casts.toDecimal(lv.asInstanceOf[Number])
    val r = Casts.toDecimal(rv.asInstanceOf[Number])
    op match {
      case "+" => fit(l.add(r), t)
      case "-" => fit(l.subtract(r), t)
      case "*" => fit(l.multiply(r), t)
      case "/" => if (r.signum == 0) null else fit(l.divide(r, t.scale, java.math.RoundingMode.HALF_UP), t)
      case "%" => if (r.signum == 0) null else fit(l.remainder(r), t)
      case other => throw new IllegalArgumentException(s"Unknown arithmetic operator '$other'")
    }
  }

  /** `v` as a value of `t`: rounded half up to its scale, and an error when
    * its integer part has more digits than `t` holds. */
  def fit(v: java.math.BigDecimal, t: DataType.DecimalType): java.math.BigDecimal = {
    val atScale = v.setScale(t.scale, java.math.RoundingMode.HALF_UP)
    if (atScale.precision > t.precision)
      throw new ArithmeticException(s"Decimal overflow: ${v.toPlainString} does not fit $t")
    atScale
  }
}

/** Column-at-a-time variants of [[Ops]]. Each helper allocates one output
  * vector and runs a single tight loop that reads from primitive arrays —
  * the JIT eliminates boxing once it has profiled the call site, and the
  * loops are shapes HotSpot autovectorizes on AVX. The price is more code
  * (one specialized loop per (op, output type) pair) but no codegen step.
  *
  * Generic fallbacks via `getBoxed` cover the cross-type combinations that
  * the analyzer doesn't normalize through an explicit CAST — slower than the
  * specialized paths but still vectorized at the per-Expr-node level (one
  * dispatch per batch, not per row).
  */
object VecOps {

  /** Vectorized arithmetic. The returned vector's [[ColumnVector.dataType]]
    * matches `outType` — required because downstream operators (writers, casts,
    * negate, ...) dispatch on the declared schema type and would crash if
    * given the wrong concrete vector. Float arithmetic is done in double
    * precision (matching [[Ops.apply]]) then narrowed at store time. */
  def arith(op: String, l: ColumnVector, r: ColumnVector, outType: DataType, n: Int): ColumnVector = {
    val cap = math.max(1, n)
    outType match {
      case DataType.LongType => longArith(op, l, r, n, cap)
      case DataType.IntType => intArith(op, l, r, n, cap)
      case DataType.DoubleType => doubleArith(op, l, r, n, cap)
      case DataType.FloatType => floatArith(op, l, r, n, cap)
      case d: DataType.DecimalType => decimalArith(op, l, r, d, n, cap)
      // Arithmetic on NULL alone (`NULL + NULL`, which a DECIMAL's untyped
      // NULL reaches) is NULL on every row, as `eval` answers it.
      case DataType.NullType => new NullVectorImpl(cap)
      case other => throw new IllegalStateException(s"Arithmetic on $other not supported")
    }
  }

  /** Vectorized comparison. Returns a BooleanVector.
    *
    * Two integers compare as longs and a pair with a float in it as doubles,
    * each operand read once into a primitive array ([[asLongs]],
    * [[asDoubles]]: a column of that type's own array, any other widened
    * into one), and two strings, dates or timestamps of one kind by their
    * own arrays; the loop then compares every row without asking whether it
    * is NULL, and a row either operand has NULL is NULL afterwards
    * ([[nullWhereEither]]), its value false. Any other pair goes through
    * [[Ops]] a row at a time ([[genericCompare]]). */
  def compare(op: String, l: ColumnVector, r: ColumnVector, lt: DataType, rt: DataType, n: Int): BooleanVector = {
    val cap = math.max(1, n)
    val values = new Array[Boolean](cap)
    val nulls = new util.BitSet(cap)
    val code = compareCode(op)
    if (DataType.isIntegral(lt) && DataType.isIntegral(rt)) {
      longsCompare(code, asLongs(l, n), asLongs(r, n), values, n)
      nullWhereEither(l, r, values, nulls, n)
    } else if (comparesAsDouble(lt) && comparesAsDouble(rt)) {
      doublesCompare(code, asDoubles(l, n), asDoubles(r, n), values, n)
      nullWhereEither(l, r, values, nulls, n)
    } else (l, r) match {
      case (a: StringVector, b: StringVector) => stringsCompare(code, a.values, b.values, values, nulls, n)
      case (a: DateVector, b: DateVector) =>
        intsCompare(code, a.values, b.values, values, n)
        nullWhereEither(l, r, values, nulls, n)
      case (a: TimestampVector, b: TimestampVector) =>
        longsCompare(code, a.values, b.values, values, n)
        nullWhereEither(l, r, values, nulls, n)
      case _ => genericCompare(op, l, r, values, nulls, n)
    }
    new BooleanVector(values, nulls, cap)
  }

  /** Whether [[compareScalar]] compares a column of type `vt` with the
    * constant `c` of type `ct`: two integers, a pair with a float in it, a
    * string with a string or a date with a date. */
  def comparesScalar(vt: DataType, ct: DataType, c: Any): Boolean =
    c != null && (
      (DataType.isIntegral(vt) && DataType.isIntegral(ct)) ||
      (comparesAsDouble(vt) && comparesAsDouble(ct)) ||
      (vt == DataType.StringType && ct == DataType.StringType) ||
      (vt == DataType.DateType && ct == DataType.DateType && storableDate(c)))

  /** Whether `c` is a date a DATE column holds ([[DateVector.epochDay]]); a
    * literal past that range compares through [[Ops]]. */
  private def storableDate(c: Any): Boolean = c match {
    case d: LocalDate => try { val _ = DateVector.epochDay(d); true } catch { case _: IllegalArgumentException => false }
    case _ => false
  }

  /** `v op c` for the constant `c` ([[comparesScalar]]), compared as
    * [[compare]] compares two columns, without making a column of `c`. */
  def compareScalar(op: String, v: ColumnVector, vt: DataType, c: Any, ct: DataType, n: Int): BooleanVector = {
    val cap = math.max(1, n)
    val values = new Array[Boolean](cap)
    val nulls = new util.BitSet(cap)
    val code = compareCode(op)
    if (DataType.isIntegral(vt) && DataType.isIntegral(ct)) {
      longsCompareScalar(code, asLongs(v, n), c.asInstanceOf[Number].longValue, values, n)
      nullWhere(v, values, nulls, n)
    } else if (comparesAsDouble(vt) && comparesAsDouble(ct)) {
      doublesCompareScalar(code, asDoubles(v, n), c.asInstanceOf[Number].doubleValue, values, n)
      nullWhere(v, values, nulls, n)
    } else if (vt == DataType.StringType) {
      stringsCompareScalar(code, v.asInstanceOf[StringVector].values, c.asInstanceOf[String], values, nulls, n)
    } else {
      val days = DateVector.epochDay(c.asInstanceOf[LocalDate])
      intsCompareScalar(code, v.asInstanceOf[DateVector].values, days, values, n)
      nullWhere(v, values, nulls, n)
    }
    new BooleanVector(values, nulls, cap)
  }

  /** The operand a comparison with a constant can read in place of `e`: a
    * cast of an INT, BIGINT or FLOAT column to DOUBLE, which the binder puts
    * on a column compared with a number of another type, is its own operand,
    * read by [[compareWidenedScalar]]. */
  def widenedOperand(e: Expr): Option[Expr] = e match {
    case CastExpr(inner, DataType.DoubleType)
        if inner.dataType == DataType.IntType || inner.dataType == DataType.LongType ||
          inner.dataType == DataType.FloatType => Some(inner)
    case _ => None
  }

  /** `CAST(v AS DOUBLE) op c`, `v` an INT, BIGINT or FLOAT column, as
    * [[compareScalar]] compares the cast: each value widened as it is read,
    * as the cast widens it, rather than into a column of its own, which cost
    * a scan of two FLOAT columns compared with numbers 128 KB a batch. */
  def compareWidenedScalar(op: String, v: ColumnVector, c: Double, n: Int): BooleanVector = {
    val cap = math.max(1, n)
    val values = new Array[Boolean](cap)
    val nulls = new util.BitSet(cap)
    val code = compareCode(op)
    v match {
      case fv: FloatVector => floatsCompareScalar(code, fv.values, c, values, n)
      case lv: LongVector =>
        val a = lv.values
        var i = 0
        while (i < n) { values(i) = holds(code, Ops.floatCompare(a(i).toDouble, c)); i += 1 }
      case iv: IntVector =>
        val a = iv.values
        var i = 0
        while (i < n) { values(i) = holds(code, Ops.floatCompare(a(i).toDouble, c)); i += 1 }
      case other => doublesCompareScalar(code, asDoubles(other, n), c, values, n)
    }
    nullWhere(v, values, nulls, n)
    new BooleanVector(values, nulls, cap)
  }

  /** The comparison `c op v` is as `v flipped(op) c`. */
  def flipped(op: String): String = op match {
    case "<" => ">"
    case "<=" => ">="
    case ">" => "<"
    case ">=" => "<="
    case other => other
  }

  // A comparison's operator, read once a batch.
  private final val CmpEq = 0
  private final val CmpNe = 1
  private final val CmpLt = 2
  private final val CmpLe = 3
  private final val CmpGt = 4
  private final val CmpGe = 5

  private def compareCode(op: String): Int = op match {
    case "=" | "==" => CmpEq
    case "<>" | "!=" => CmpNe
    case "<" => CmpLt
    case "<=" => CmpLe
    case ">" => CmpGt
    case ">=" => CmpGe
    case other => throw new IllegalStateException(s"Unknown compare op '$other'")
  }

  /** Whether `c`, a three-way comparison's result, satisfies `code`. */
  @inline private def holds(code: Int, c: Int): Boolean = code match {
    case CmpEq => c == 0
    case CmpNe => c != 0
    case CmpLt => c < 0
    case CmpLe => c <= 0
    case CmpGt => c > 0
    case _ => c >= 0
  }

  private def longsCompare(code: Int, a: Array[Long], b: Array[Long], out: Array[Boolean], n: Int): Unit = {
    var i = 0
    code match {
      case CmpEq => while (i < n) { out(i) = a(i) == b(i); i += 1 }
      case CmpNe => while (i < n) { out(i) = a(i) != b(i); i += 1 }
      case CmpLt => while (i < n) { out(i) = a(i) < b(i); i += 1 }
      case CmpLe => while (i < n) { out(i) = a(i) <= b(i); i += 1 }
      case CmpGt => while (i < n) { out(i) = a(i) > b(i); i += 1 }
      case _ => while (i < n) { out(i) = a(i) >= b(i); i += 1 }
    }
  }

  private def longsCompareScalar(code: Int, a: Array[Long], b: Long, out: Array[Boolean], n: Int): Unit = {
    var i = 0
    code match {
      case CmpEq => while (i < n) { out(i) = a(i) == b; i += 1 }
      case CmpNe => while (i < n) { out(i) = a(i) != b; i += 1 }
      case CmpLt => while (i < n) { out(i) = a(i) < b; i += 1 }
      case CmpLe => while (i < n) { out(i) = a(i) <= b; i += 1 }
      case CmpGt => while (i < n) { out(i) = a(i) > b; i += 1 }
      case _ => while (i < n) { out(i) = a(i) >= b; i += 1 }
    }
  }

  private def intsCompareScalar(code: Int, a: Array[Int], b: Int, out: Array[Boolean], n: Int): Unit = {
    var i = 0
    code match {
      case CmpEq => while (i < n) { out(i) = a(i) == b; i += 1 }
      case CmpNe => while (i < n) { out(i) = a(i) != b; i += 1 }
      case CmpLt => while (i < n) { out(i) = a(i) < b; i += 1 }
      case CmpLe => while (i < n) { out(i) = a(i) <= b; i += 1 }
      case CmpGt => while (i < n) { out(i) = a(i) > b; i += 1 }
      case _ => while (i < n) { out(i) = a(i) >= b; i += 1 }
    }
  }

  private def intsCompare(code: Int, a: Array[Int], b: Array[Int], out: Array[Boolean], n: Int): Unit = {
    var i = 0
    code match {
      case CmpEq => while (i < n) { out(i) = a(i) == b(i); i += 1 }
      case CmpNe => while (i < n) { out(i) = a(i) != b(i); i += 1 }
      case CmpLt => while (i < n) { out(i) = a(i) < b(i); i += 1 }
      case CmpLe => while (i < n) { out(i) = a(i) <= b(i); i += 1 }
      case CmpGt => while (i < n) { out(i) = a(i) > b(i); i += 1 }
      case _ => while (i < n) { out(i) = a(i) >= b(i); i += 1 }
    }
  }

  /** Comparison via double promotion, for a pair with a FLOAT or DOUBLE in
    * it — [[Ops.cmp]]'s cross-numeric semantics.
    *
    * Equality and ordering both go through [[Ops.floatCompare]], the order
    * `Ops.eq` and `Ops.cmp` use, so the same `Expr` answers the same on either
    * path: `NaN` equals itself and sorts above every other value, and `-0.0`
    * equals `0.0`. It is a total preorder, which a sort's order needs (IEEE
    * `<` is not), and it takes primitive `double`s, so this costs no boxing.
    * [[asDoubles]] widens a FLOAT, BIGINT or INT operand to `double` exactly
    * as `Number.doubleValue` does on the row side. */
  private def doublesCompare(code: Int, a: Array[Double], b: Array[Double], out: Array[Boolean], n: Int): Unit = {
    var i = 0
    code match {
      case CmpEq => while (i < n) { out(i) = Ops.floatCompare(a(i), b(i)) == 0; i += 1 }
      case CmpNe => while (i < n) { out(i) = Ops.floatCompare(a(i), b(i)) != 0; i += 1 }
      case CmpLt => while (i < n) { out(i) = Ops.floatCompare(a(i), b(i)) < 0; i += 1 }
      case CmpLe => while (i < n) { out(i) = Ops.floatCompare(a(i), b(i)) <= 0; i += 1 }
      case CmpGt => while (i < n) { out(i) = Ops.floatCompare(a(i), b(i)) > 0; i += 1 }
      case _ => while (i < n) { out(i) = Ops.floatCompare(a(i), b(i)) >= 0; i += 1 }
    }
  }

  private def doublesCompareScalar(code: Int, a: Array[Double], b: Double, out: Array[Boolean], n: Int): Unit = {
    var i = 0
    code match {
      case CmpEq => while (i < n) { out(i) = Ops.floatCompare(a(i), b) == 0; i += 1 }
      case CmpNe => while (i < n) { out(i) = Ops.floatCompare(a(i), b) != 0; i += 1 }
      case CmpLt => while (i < n) { out(i) = Ops.floatCompare(a(i), b) < 0; i += 1 }
      case CmpLe => while (i < n) { out(i) = Ops.floatCompare(a(i), b) <= 0; i += 1 }
      case CmpGt => while (i < n) { out(i) = Ops.floatCompare(a(i), b) > 0; i += 1 }
      case _ => while (i < n) { out(i) = Ops.floatCompare(a(i), b) >= 0; i += 1 }
    }
  }

  /** [[doublesCompareScalar]] of FLOATs, each widened as it is read. */
  private def floatsCompareScalar(code: Int, a: Array[Float], b: Double, out: Array[Boolean], n: Int): Unit = {
    var i = 0
    code match {
      case CmpEq => while (i < n) { out(i) = Ops.floatCompare(a(i).toDouble, b) == 0; i += 1 }
      case CmpNe => while (i < n) { out(i) = Ops.floatCompare(a(i).toDouble, b) != 0; i += 1 }
      case CmpLt => while (i < n) { out(i) = Ops.floatCompare(a(i).toDouble, b) < 0; i += 1 }
      case CmpLe => while (i < n) { out(i) = Ops.floatCompare(a(i).toDouble, b) <= 0; i += 1 }
      case CmpGt => while (i < n) { out(i) = Ops.floatCompare(a(i).toDouble, b) > 0; i += 1 }
      case _ => while (i < n) { out(i) = Ops.floatCompare(a(i).toDouble, b) >= 0; i += 1 }
    }
  }

  /** Strings in [[Ops.stringCompare]]'s order, equal as `String.equals` has
    * them; a NULL, held as `null`, makes its row NULL. */
  private def stringsCompare(
      code: Int, a: Array[String], b: Array[String], out: Array[Boolean], nulls: util.BitSet, n: Int): Unit = {
    var i = 0
    while (i < n) {
      val x = a(i)
      val y = b(i)
      if (x == null || y == null) nulls.set(i)
      else out(i) =
        if (code == CmpEq) x.equals(y)
        else if (code == CmpNe) !x.equals(y)
        else holds(code, Ops.stringCompare(x, y))
      i += 1
    }
  }

  /** A string column against a constant. A row holding the very `String`
    * the row before it held answers as that row did, with no comparison: a
    * parquet dictionary gives a column runs of one `String`. */
  private def stringsCompareScalar(
      code: Int, a: Array[String], b: String, out: Array[Boolean], nulls: util.BitSet, n: Int): Unit =
    answerByInstance(a, n, out, nulls, x =>
      if (code == CmpEq) x.equals(b)
      else if (code == CmpNe) !x.equals(b)
      else holds(code, Ops.stringCompare(x, b)))

  /** `f` of each of the first `n` strings of `a` into `out`, a null one
    * marked in `nulls` instead. `f` is asked once for each of the last four
    * distinct `String` instances the batch held, and their answers reused:
    * a parquet dictionary gives every row of a value its one `String`, so a
    * column of few values asks `f` once a value a batch, whether its rows run
    * or interleave, where a test of the row before alone asked again at
    * every other row of a column alternating BUY and SELL. The instances are
    * compared without a branch on which one matched, so a row costs four
    * reference compares, and a string seen for the first time no hashing:
    * a column of values that never repeat pays those compares a row more. */
  def answerByInstance(a: Array[String], n: Int, out: Array[Boolean], nulls: util.BitSet,
                       f: String => Boolean): Unit = {
    var s0: String = null; var s1: String = null; var s2: String = null; var s3: String = null
    var a0 = false; var a1 = false; var a2 = false; var a3 = false
    var next = 0
    var i = 0
    while (i < n) {
      val x = a(i)
      if (x == null) nulls.set(i)
      else {
        val k0 = x eq s0; val k1 = x eq s1; val k2 = x eq s2; val k3 = x eq s3
        if (k0 | k1 | k2 | k3) out(i) = (k0 & a0) | (k1 & a1) | (k2 & a2) | (k3 & a3)
        else {
          val r = f(x)
          next match {
            case 0 => s0 = x; a0 = r
            case 1 => s1 = x; a1 = r
            case 2 => s2 = x; a2 = r
            case _ => s3 = x; a3 = r
          }
          next = (next + 1) & 3
          out(i) = r
        }
      }
      i += 1
    }
  }

  private def nullBits(v: ColumnVector): util.BitSet = ColumnVector.nullBits(v)

  /** Mark NULL in `nulls` every row of the first `n` that `v` has NULL. */
  private def addNulls(v: ColumnVector, nulls: util.BitSet, n: Int): Unit = {
    val bits = nullBits(v)
    if (bits == null) {
      var i = 0
      while (i < n) { if (v.isNull(i)) nulls.set(i); i += 1 }
    } else if (!bits.isEmpty) {
      nulls.or(bits)
      if (nulls.length > n) nulls.clear(n, nulls.length)
    }
  }

  /** A comparison's row is NULL where `l` or `r` is, its value false. */
  private def nullWhereEither(l: ColumnVector, r: ColumnVector, values: Array[Boolean], nulls: util.BitSet, n: Int): Unit = {
    addNulls(l, nulls, n)
    addNulls(r, nulls, n)
    falseAtNulls(values, nulls, n)
  }

  /** A comparison's row is NULL where `v` is, its value false. */
  private def nullWhere(v: ColumnVector, values: Array[Boolean], nulls: util.BitSet, n: Int): Unit = {
    addNulls(v, nulls, n)
    falseAtNulls(values, nulls, n)
  }

  private def falseAtNulls(values: Array[Boolean], nulls: util.BitSet, n: Int): Unit = {
    var i = nulls.nextSetBit(0)
    while (i >= 0 && i < n) { values(i) = false; i = nulls.nextSetBit(i + 1) }
  }

  /** `v`'s first `n` values as longs: a BIGINT column's own array, an INT's
    * widened into a new one. A NULL row holds whatever its slot does. */
  private def asLongs(v: ColumnVector, n: Int): Array[Long] = v match {
    case lv: LongVector => lv.values
    case iv: IntVector => intsAsLongs(iv.values, n)
    case other =>
      val a = new Array[Long](math.max(1, n))
      var i = 0
      while (i < n) { if (!other.isNull(i)) a(i) = readLong(other, i); i += 1 }
      a
  }

  private def intsAsLongs(src: Array[Int], n: Int): Array[Long] = {
    val a = new Array[Long](math.max(1, n))
    var i = 0
    while (i < n) { a(i) = src(i).toLong; i += 1 }
    a
  }

  /** `v`'s first `n` values as doubles: a DOUBLE column's own array, a
    * FLOAT's, BIGINT's or INT's widened into a new one, as
    * `Number.doubleValue` widens them. A NULL row holds whatever its slot
    * does. */
  private def asDoubles(v: ColumnVector, n: Int): Array[Double] = v match {
    case dv: DoubleVector => dv.values
    case fv: FloatVector =>
      val a = new Array[Double](math.max(1, n)); val src = fv.values
      var i = 0
      while (i < n) { a(i) = src(i).toDouble; i += 1 }
      a
    case lv: LongVector =>
      val a = new Array[Double](math.max(1, n)); val src = lv.values
      var i = 0
      while (i < n) { a(i) = src(i).toDouble; i += 1 }
      a
    case iv: IntVector =>
      val a = new Array[Double](math.max(1, n)); val src = iv.values
      var i = 0
      while (i < n) { a(i) = src(i).toDouble; i += 1 }
      a
    case other =>
      val a = new Array[Double](math.max(1, n))
      var i = 0
      while (i < n) { if (!other.isNull(i)) a(i) = readDouble(other, i); i += 1 }
      a
  }

  /** Vectorized string concatenation (`||`). Coerces each non-null operand via
    * `toString` to match [[Ops.apply]]'s `||` behaviour. */
  def concat(l: ColumnVector, r: ColumnVector, n: Int): StringVector = {
    val cap = math.max(1, n)
    val values = new Array[String](cap)
    var i = 0
    while (i < n) {
      if (l.isNull(i) || r.isNull(i)) values(i) = null
      else values(i) = String.valueOf(l.getBoxed(i)) + String.valueOf(r.getBoxed(i))
      i += 1
    }
    new StringVector(values, cap)
  }

  /** Three-valued AND. `false AND null = false`; `true AND null = null`. */
  def and(l: ColumnVector, r: ColumnVector, n: Int): BooleanVector = {
    val cap = math.max(1, n)
    val values = new Array[Boolean](cap)
    val nulls = new util.BitSet(cap)
    val lv = l.asInstanceOf[BooleanVector]
    val rv = r.asInstanceOf[BooleanVector]
    var i = 0
    while (i < n) {
      val lNull = lv.isNull(i)
      val rNull = rv.isNull(i)
      val lf = !lNull && !lv.values(i)
      val rf = !rNull && !rv.values(i)
      if (lf || rf) values(i) = false
      else if (lNull || rNull) nulls.set(i)
      else values(i) = true
      i += 1
    }
    new BooleanVector(values, nulls, cap)
  }

  /** Fold an AND chain into a single result vector by mutating `acc` in place
    * with the three-valued AND of each `addend`. `acc` MUST be a freshly-
    * allocated [[BooleanVector]] (not an aliased column from the input batch
    * — the caller's responsibility), otherwise this method's writes would
    * corrupt the shared column.
    *
    * Used by [[com.transformer.sql.plan.BinOpExpr.evalVec]] to collapse
    * a left-deep tree of `AND` nodes into a single output allocation. The
    * 9-conjunct WHERE clauses common to ETL scans go from N intermediate
    * `BooleanVector` allocations per batch down to 1.
    */
  def andInto(acc: BooleanVector, addend: BooleanVector, n: Int): Unit = {
    val av = acc.values
    val an = acc.nulls
    val bv = addend.values
    val bn = addend.nulls
    var i = 0
    if (an.isEmpty && bn.isEmpty) {
      // `&`, not `&&`: no branch on the row's value.
      while (i < n) { av(i) = av(i) & bv(i); i += 1 }
      return
    }
    while (i < n) {
      val aNull = an.get(i)
      val bNull = bn.get(i)
      val aFalse = !aNull && !av(i)
      val bFalse = !bNull && !bv(i)
      if (aFalse || bFalse) {
        av(i) = false
        if (aNull) an.clear(i)
      } else if (aNull || bNull) {
        an.set(i)
        av(i) = false
      } else {
        av(i) = true
      }
      i += 1
    }
  }

  /** OR-fold counterpart of [[andInto]]. Mutates `acc` in place with the
    * three-valued OR of `addend`. Same aliasing contract.
    */
  def orInto(acc: BooleanVector, addend: BooleanVector, n: Int): Unit = {
    val av = acc.values
    val an = acc.nulls
    val bv = addend.values
    val bn = addend.nulls
    var i = 0
    if (an.isEmpty && bn.isEmpty) {
      while (i < n) { av(i) = av(i) | bv(i); i += 1 }
      return
    }
    while (i < n) {
      val aNull = an.get(i)
      val bNull = bn.get(i)
      val aTrue = !aNull && av(i)
      val bTrue = !bNull && bv(i)
      if (aTrue || bTrue) {
        av(i) = true
        if (aNull) an.clear(i)
      } else if (aNull || bNull) {
        an.set(i)
        av(i) = false
      } else {
        av(i) = false
      }
      i += 1
    }
  }

  /** Three-valued OR. `true OR null = true`; `false OR null = null`. */
  def or(l: ColumnVector, r: ColumnVector, n: Int): BooleanVector = {
    val cap = math.max(1, n)
    val values = new Array[Boolean](cap)
    val nulls = new util.BitSet(cap)
    val lv = l.asInstanceOf[BooleanVector]
    val rv = r.asInstanceOf[BooleanVector]
    var i = 0
    while (i < n) {
      val lNull = lv.isNull(i)
      val rNull = rv.isNull(i)
      val lt = !lNull && lv.values(i)
      val rt = !rNull && rv.values(i)
      if (lt || rt) values(i) = true
      else if (lNull || rNull) nulls.set(i)
      else values(i) = false
      i += 1
    }
    new BooleanVector(values, nulls, cap)
  }

  /** Vectorized unary negation. Output type matches operand type. */
  def negate(c: ColumnVector, outType: DataType, n: Int): ColumnVector = {
    val cap = math.max(1, n)
    outType match {
      case DataType.IntType =>
        val cv = c.asInstanceOf[IntVector]
        val values = new Array[Int](cap)
        val nulls = new util.BitSet(cap); nulls.or(cv.nulls)
        var i = 0
        while (i < n) { if (!cv.isNull(i)) values(i) = Integers.negate(cv.values(i)); i += 1 }
        new IntVector(values, nulls, cap)
      case DataType.LongType =>
        val cv = c.asInstanceOf[LongVector]
        val values = new Array[Long](cap)
        val nulls = new util.BitSet(cap); nulls.or(cv.nulls)
        var i = 0
        while (i < n) { if (!cv.isNull(i)) values(i) = Integers.negate(cv.values(i)); i += 1 }
        new LongVector(values, nulls, cap)
      case DataType.FloatType =>
        val cv = c.asInstanceOf[FloatVector]
        val values = new Array[Float](cap)
        val nulls = new util.BitSet(cap); nulls.or(cv.nulls)
        var i = 0
        while (i < n) { if (!cv.isNull(i)) values(i) = -cv.values(i); i += 1 }
        new FloatVector(values, nulls, cap)
      case DataType.DoubleType =>
        val cv = c.asInstanceOf[DoubleVector]
        val values = new Array[Double](cap)
        val nulls = new util.BitSet(cap); nulls.or(cv.nulls)
        var i = 0
        while (i < n) { if (!cv.isNull(i)) values(i) = -cv.values(i); i += 1 }
        new DoubleVector(values, nulls, cap)
      case d: DataType.DecimalType =>
        val values = new Array[java.math.BigDecimal](cap)
        var i = 0
        while (i < n) {
          if (!c.isNull(i)) values(i) = c.getBoxed(i).asInstanceOf[java.math.BigDecimal].negate
          i += 1
        }
        new DecimalVector(values, d.precision, d.scale, cap)
      case DataType.NullType => new NullVectorImpl(cap)
      case other => throw new IllegalStateException(s"Unary - on $other")
    }
  }

  /** Vectorized boolean negation. */
  def not(c: ColumnVector, n: Int): BooleanVector = {
    val cap = math.max(1, n)
    val cv = c.asInstanceOf[BooleanVector]
    val values = new Array[Boolean](cap)
    val nulls = new util.BitSet(cap); nulls.or(cv.nulls)
    var i = 0
    while (i < n) { if (!cv.isNull(i)) values(i) = !cv.values(i); i += 1 }
    new BooleanVector(values, nulls, cap)
  }

  /** Vectorized IS NULL / IS NOT NULL. Returns BooleanVector with no nulls.
    *
    * Fast path: for primitive columns whose null bitset is empty (no nulls in
    * the batch — the common case for cleaned-up input), the result is the
    * constant `!negated` for every row. A single `Arrays.fill` avoids the
    * per-row `isNull(i)` dispatch. Reference columns (String/Binary/Decimal)
    * store nulls inline in the values array, so we still scan per row for
    * those.
    */
  def isNull(c: ColumnVector, negated: Boolean, n: Int): BooleanVector = {
    val cap = math.max(1, n)
    val values = new Array[Boolean](cap)
    val nulls = new util.BitSet(cap)
    val emptyNullBitset: Boolean = c match {
      case v: IntVector       => v.nulls.isEmpty
      case v: LongVector      => v.nulls.isEmpty
      case v: FloatVector     => v.nulls.isEmpty
      case v: DoubleVector    => v.nulls.isEmpty
      case v: BooleanVector   => v.nulls.isEmpty
      case v: DateVector      => v.nulls.isEmpty
      case v: TimestampVector => v.nulls.isEmpty
      case _                  => false
    }
    if (emptyNullBitset) {
      // No nulls — result is !negated for every row.
      if (!negated) {
        // IS NULL with no nulls present → all false; the zeroed array is correct.
      } else {
        java.util.Arrays.fill(values, 0, n, true)
      }
    } else {
      var i = 0
      while (i < n) { values(i) = c.isNull(i) ^ negated; i += 1 }
    }
    new BooleanVector(values, nulls, cap)
  }

  /** Vectorized CAST. A number widened to a wider type (an INT to a BIGINT,
    * FLOAT or DOUBLE, a BIGINT to a FLOAT or DOUBLE, a FLOAT to a DOUBLE), or
    * narrowed to a narrower one, and an integer made a DECIMAL, is one loop
    * over the source's array, each value converted as [[Casts.cast]] converts
    * it; a value a narrowing cannot hold goes to [[Casts.cast]] itself, which
    * fails on it in its own words. Every other pair is [[Casts.cast]] a row at
    * a time. */
  def cast(c: ColumnVector, fromType: DataType, toType: DataType, n: Int): ColumnVector = {
    if (fromType == toType) return c
    val cap = math.max(1, n)
    (c, toType) match {
      case (v: IntVector, DataType.LongType) =>
        val out = new Array[Long](cap); val src = v.values
        var i = 0
        while (i < n) { out(i) = src(i).toLong; i += 1 }
        new LongVector(out, copiedNulls(v.nulls, cap, n), cap)
      case (v: IntVector, DataType.FloatType) =>
        val out = new Array[Float](cap); val src = v.values
        var i = 0
        while (i < n) { out(i) = src(i).toFloat; i += 1 }
        new FloatVector(out, copiedNulls(v.nulls, cap, n), cap)
      case (v: IntVector, DataType.DoubleType) =>
        val out = new Array[Double](cap); val src = v.values
        var i = 0
        while (i < n) { out(i) = src(i).toDouble; i += 1 }
        new DoubleVector(out, copiedNulls(v.nulls, cap, n), cap)
      case (v: LongVector, DataType.FloatType) =>
        val out = new Array[Float](cap); val src = v.values
        var i = 0
        while (i < n) { out(i) = src(i).toFloat; i += 1 }
        new FloatVector(out, copiedNulls(v.nulls, cap, n), cap)
      case (v: LongVector, DataType.DoubleType) =>
        val out = new Array[Double](cap); val src = v.values
        var i = 0
        while (i < n) { out(i) = src(i).toDouble; i += 1 }
        new DoubleVector(out, copiedNulls(v.nulls, cap, n), cap)
      case (v: FloatVector, DataType.DoubleType) =>
        val out = new Array[Double](cap); val src = v.values
        var i = 0
        while (i < n) { out(i) = src(i).toDouble; i += 1 }
        new DoubleVector(out, copiedNulls(v.nulls, cap, n), cap)
      case (v: LongVector, DataType.IntType) =>
        val out = new Array[Int](cap); val src = v.values; val nulls = v.nulls
        var i = 0
        while (i < n) {
          if (!nulls.get(i)) {
            val x = src(i)
            if (x < Int.MinValue || x > Int.MaxValue) Casts.cast(java.lang.Long.valueOf(x), fromType, toType)
            out(i) = x.toInt
          }
          i += 1
        }
        new IntVector(out, copiedNulls(nulls, cap, n), cap)
      case (v: DoubleVector, DataType.FloatType) =>
        val out = new Array[Float](cap); val src = v.values; val nulls = v.nulls
        var i = 0
        while (i < n) {
          if (!nulls.get(i)) {
            val d = src(i)
            val f = d.toFloat
            if (java.lang.Double.isFinite(d) && (f.isInfinite || (f == 0.0f && d != 0.0)))
              Casts.cast(java.lang.Double.valueOf(d), fromType, toType)
            out(i) = f
          }
          i += 1
        }
        new FloatVector(out, copiedNulls(nulls, cap, n), cap)
      case (v: DoubleVector, DataType.LongType) =>
        val out = new Array[Long](cap); val src = v.values; val nulls = v.nulls
        var i = 0
        while (i < n) {
          if (!nulls.get(i)) {
            val d = src(i)
            if (!fitsLong(d)) Casts.cast(java.lang.Double.valueOf(d), fromType, toType)
            out(i) = d.toLong
          }
          i += 1
        }
        new LongVector(out, copiedNulls(nulls, cap, n), cap)
      case (v: FloatVector, DataType.LongType) =>
        val out = new Array[Long](cap); val src = v.values; val nulls = v.nulls
        var i = 0
        while (i < n) {
          if (!nulls.get(i)) {
            val d = src(i).toDouble
            if (!fitsLong(d)) Casts.cast(java.lang.Float.valueOf(src(i)), fromType, toType)
            out(i) = d.toLong
          }
          i += 1
        }
        new LongVector(out, copiedNulls(nulls, cap, n), cap)
      case (v: IntVector, t: DataType.DecimalType) =>
        val out = new Array[java.math.BigDecimal](cap); val src = v.values; val nulls = v.nulls
        var i = 0
        while (i < n) {
          if (!nulls.get(i)) out(i) = java.math.BigDecimal.valueOf(src(i).toLong).setScale(t.scale)
          i += 1
        }
        new DecimalVector(out, t.precision, t.scale, cap)
      case (v: LongVector, t: DataType.DecimalType) =>
        val out = new Array[java.math.BigDecimal](cap); val src = v.values; val nulls = v.nulls
        var i = 0
        while (i < n) {
          if (!nulls.get(i)) out(i) = java.math.BigDecimal.valueOf(src(i)).setScale(t.scale)
          i += 1
        }
        new DecimalVector(out, t.precision, t.scale, cap)
      case _ =>
        val out = ColumnVector.allocate(toType, cap)
        var i = 0
        while (i < n) {
          if (c.isNull(i)) out.setNull(i)
          else {
            val v = Casts.cast(c.getBoxed(i), fromType, toType)
            if (v == null) out.setNull(i) else out.setBoxed(i, v)
          }
          i += 1
        }
        out
    }
  }

  /** Whether a double has a BIGINT value, as [[Integers.toLong]] judges it:
    * finite, and within a long's range (every double at or past 2^63 in
    * magnitude, which is one, is out of it). */
  private def fitsLong(d: Double): Boolean =
    !d.isNaN && !d.isInfinite && d < 9.223372036854775807E18 && d >= -9.223372036854775808E18

  /** A copy of `bits`' first `n` bits, for a vector of capacity `cap`. */
  private def copiedNulls(bits: util.BitSet, cap: Int, n: Int): util.BitSet = {
    val out = new util.BitSet(cap)
    if (!bits.isEmpty) {
      out.or(bits)
      if (out.length > n) out.clear(n, out.length)
    }
    out
  }

  // ---- helpers ----

  /** The types a pair of which [[Ops]] compares as primitives: two integers
    * (INT, BIGINT) as longs, which [[compare]] reads with [[asLongs]] (a
    * double cannot hold every long past 2^53), and any other pair of these,
    * which has a FLOAT or DOUBLE in it, as doubles, which it reads with
    * [[asDoubles]] and compares in [[doublesCompare]]. A decimal is a number
    * but not one of these: `Ops` compares it exactly, and as a double two
    * decimals past double's precision would compare equal. Any pair with a
    * decimal in it takes the generic path, which asks `Ops`. */
  private[plan] def comparesAsDouble(t: DataType): Boolean = t match {
    case DataType.IntType | DataType.LongType | DataType.FloatType | DataType.DoubleType => true
    case _ => false
  }

  private def readLong(v: ColumnVector, i: Int): Long = v match {
    case lv: LongVector => lv.values(i)
    case iv: IntVector => iv.values(i).toLong
    case other => other.getBoxed(i).asInstanceOf[Number].longValue
  }

  private def readInt(v: ColumnVector, i: Int): Int = v match {
    case iv: IntVector => iv.values(i)
    case lv: LongVector => lv.values(i).toInt
    case other => other.getBoxed(i).asInstanceOf[Number].intValue
  }

  private def readDouble(v: ColumnVector, i: Int): Double = v match {
    case dv: DoubleVector => dv.values(i)
    case fv: FloatVector => fv.values(i).toDouble
    case lv: LongVector => lv.values(i).toDouble
    case iv: IntVector => iv.values(i).toDouble
    case other => other.getBoxed(i).asInstanceOf[Number].doubleValue
  }

  // Arithmetic reads each operand once into a primitive array (a column of
  // the result's type its own array, any other converted as the row path
  // reads it), and works out every row neither operand has NULL; a row
  // either has NULL is NULL. With no NULL in either, the loop asks nothing
  // of a row. Division and % by zero are NULL, as on the row path.

  private def longArith(op: String, l: ColumnVector, r: ColumnVector, n: Int, cap: Int): LongVector = {
    val values = new Array[Long](cap)
    val nulls = new util.BitSet(cap)
    val a = asLongs(l, n)
    val b = asLongs(r, n)
    addNulls(l, nulls, n)
    addNulls(r, nulls, n)
    val none = nulls.isEmpty
    var i = 0
    op match {
      case "+" =>
        if (none) while (i < n) { values(i) = Integers.add(a(i), b(i)); i += 1 }
        else while (i < n) { if (!nulls.get(i)) values(i) = Integers.add(a(i), b(i)); i += 1 }
      case "-" =>
        if (none) while (i < n) { values(i) = Integers.subtract(a(i), b(i)); i += 1 }
        else while (i < n) { if (!nulls.get(i)) values(i) = Integers.subtract(a(i), b(i)); i += 1 }
      case "*" =>
        if (none) while (i < n) { values(i) = Integers.multiply(a(i), b(i)); i += 1 }
        else while (i < n) { if (!nulls.get(i)) values(i) = Integers.multiply(a(i), b(i)); i += 1 }
      case "/" =>
        while (i < n) {
          if (none || !nulls.get(i)) {
            val d = b(i)
            if (d == 0L) nulls.set(i) else values(i) = Integers.divide(a(i), d)
          }
          i += 1
        }
      case "%" =>
        while (i < n) {
          if (none || !nulls.get(i)) {
            val d = b(i)
            if (d == 0L) nulls.set(i) else values(i) = a(i) % d
          }
          i += 1
        }
      case other => throw new IllegalStateException(s"Unknown long arith op '$other'")
    }
    new LongVector(values, nulls, cap)
  }

  /** `v`'s first `n` values as ints: an INT column's own array, a BIGINT's
    * narrowed as `readInt` narrows one. */
  private def asInts(v: ColumnVector, n: Int): Array[Int] = v match {
    case iv: IntVector => iv.values
    case other =>
      val a = new Array[Int](math.max(1, n))
      var i = 0
      while (i < n) { if (!other.isNull(i)) a(i) = readInt(other, i); i += 1 }
      a
  }

  private def intArith(op: String, l: ColumnVector, r: ColumnVector, n: Int, cap: Int): IntVector = {
    val values = new Array[Int](cap)
    val nulls = new util.BitSet(cap)
    val a = asInts(l, n)
    val b = asInts(r, n)
    addNulls(l, nulls, n)
    addNulls(r, nulls, n)
    val none = nulls.isEmpty
    var i = 0
    op match {
      case "+" =>
        if (none) while (i < n) { values(i) = Integers.add(a(i), b(i)); i += 1 }
        else while (i < n) { if (!nulls.get(i)) values(i) = Integers.add(a(i), b(i)); i += 1 }
      case "-" =>
        if (none) while (i < n) { values(i) = Integers.subtract(a(i), b(i)); i += 1 }
        else while (i < n) { if (!nulls.get(i)) values(i) = Integers.subtract(a(i), b(i)); i += 1 }
      case "*" =>
        if (none) while (i < n) { values(i) = Integers.multiply(a(i), b(i)); i += 1 }
        else while (i < n) { if (!nulls.get(i)) values(i) = Integers.multiply(a(i), b(i)); i += 1 }
      case "/" =>
        while (i < n) {
          if (none || !nulls.get(i)) {
            val d = b(i)
            if (d == 0) nulls.set(i) else values(i) = Integers.divide(a(i), d)
          }
          i += 1
        }
      case "%" =>
        while (i < n) {
          if (none || !nulls.get(i)) {
            val d = b(i)
            if (d == 0) nulls.set(i) else values(i) = a(i) % d
          }
          i += 1
        }
      case other => throw new IllegalStateException(s"Unknown int arith op '$other'")
    }
    new IntVector(values, nulls, cap)
  }

  private def doubleArith(op: String, l: ColumnVector, r: ColumnVector, n: Int, cap: Int): DoubleVector = {
    val values = new Array[Double](cap)
    val nulls = new util.BitSet(cap)
    val a = asDoubles(l, n)
    val b = asDoubles(r, n)
    addNulls(l, nulls, n)
    addNulls(r, nulls, n)
    val none = nulls.isEmpty
    var i = 0
    op match {
      case "+" =>
        if (none) while (i < n) { values(i) = a(i) + b(i); i += 1 }
        else while (i < n) { if (!nulls.get(i)) values(i) = a(i) + b(i); i += 1 }
      case "-" =>
        if (none) while (i < n) { values(i) = a(i) - b(i); i += 1 }
        else while (i < n) { if (!nulls.get(i)) values(i) = a(i) - b(i); i += 1 }
      case "*" =>
        if (none) while (i < n) { values(i) = a(i) * b(i); i += 1 }
        else while (i < n) { if (!nulls.get(i)) values(i) = a(i) * b(i); i += 1 }
      case "/" =>
        while (i < n) {
          if (none || !nulls.get(i)) {
            val d = b(i)
            if (d == 0.0) nulls.set(i) else values(i) = a(i) / d
          }
          i += 1
        }
      case "%" =>
        while (i < n) {
          if (none || !nulls.get(i)) {
            val d = b(i)
            if (d == 0.0) nulls.set(i) else values(i) = a(i) % d
          }
          i += 1
        }
      case other => throw new IllegalStateException(s"Unknown double arith op '$other'")
    }
    new DoubleVector(values, nulls, cap)
  }

  /** Float arithmetic. Math is performed in double precision (matching
    * [[Ops.apply]]'s `DataType.FloatType | DataType.DoubleType` branch) and
    * narrowed to float at store time. */
  private def floatArith(op: String, l: ColumnVector, r: ColumnVector, n: Int, cap: Int): FloatVector = {
    val values = new Array[Float](cap)
    val nulls = new util.BitSet(cap)
    val a = asDoubles(l, n)
    val b = asDoubles(r, n)
    addNulls(l, nulls, n)
    addNulls(r, nulls, n)
    val none = nulls.isEmpty
    var i = 0
    op match {
      case "+" =>
        if (none) while (i < n) { values(i) = (a(i) + b(i)).toFloat; i += 1 }
        else while (i < n) { if (!nulls.get(i)) values(i) = (a(i) + b(i)).toFloat; i += 1 }
      case "-" =>
        if (none) while (i < n) { values(i) = (a(i) - b(i)).toFloat; i += 1 }
        else while (i < n) { if (!nulls.get(i)) values(i) = (a(i) - b(i)).toFloat; i += 1 }
      case "*" =>
        if (none) while (i < n) { values(i) = (a(i) * b(i)).toFloat; i += 1 }
        else while (i < n) { if (!nulls.get(i)) values(i) = (a(i) * b(i)).toFloat; i += 1 }
      case "/" =>
        while (i < n) {
          if (none || !nulls.get(i)) {
            val d = b(i)
            if (d == 0.0) nulls.set(i) else values(i) = (a(i) / d).toFloat
          }
          i += 1
        }
      case "%" =>
        while (i < n) {
          if (none || !nulls.get(i)) {
            val d = b(i)
            if (d == 0.0) nulls.set(i) else values(i) = (a(i) % d).toFloat
          }
          i += 1
        }
      case other => throw new IllegalStateException(s"Unknown float arith op '$other'")
    }
    new FloatVector(values, nulls, cap)
  }

  /** Decimal arithmetic, one row at a time through [[Decimals.arith]], the
    * function the row path calls, so the two paths cannot round differently. */
  private def decimalArith(
      op: String,
      l: ColumnVector,
      r: ColumnVector,
      t: DataType.DecimalType,
      n: Int,
      cap: Int): DecimalVector = {
    val values = new Array[java.math.BigDecimal](cap)
    var i = 0
    while (i < n) {
      if (!l.isNull(i) && !r.isNull(i)) values(i) = Decimals.arith(op, l.getBoxed(i), r.getBoxed(i), t)
      i += 1
    }
    new DecimalVector(values, t.precision, t.scale, cap)
  }

  /** Generic comparison — falls back through [[Ops.cmp]] / [[Ops.eq]] for
    * strings, booleans, dates, decimals, byte arrays, etc. Per-row but one
    * dispatch level shallower than the original `Expr.eval` tree (no BinOpExpr
    * wrapper). */
  private def genericCompare(
      op: String,
      l: ColumnVector,
      r: ColumnVector,
      values: Array[Boolean],
      nulls: util.BitSet,
      n: Int): Unit = {
    val isEq = op == "=" || op == "=="
    val isNe = op == "<>" || op == "!="
    var i = 0
    while (i < n) {
      if (l.isNull(i) || r.isNull(i)) nulls.set(i)
      else {
        val a = l.getBoxed(i)
        val b = r.getBoxed(i)
        values(i) =
          if (isEq) Ops.eq(a, b)
          else if (isNe) !Ops.eq(a, b)
          else {
            val c = Ops.cmp(a, b)
            op match {
              case "<" => c < 0
              case "<=" => c <= 0
              case ">" => c > 0
              case ">=" => c >= 0
              case other => throw new IllegalStateException(s"Unknown generic compare op '$other'")
            }
          }
      }
      i += 1
    }
  }
}

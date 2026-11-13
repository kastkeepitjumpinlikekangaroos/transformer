package com.transformer.core

/** The text of a number, read one way wherever text becomes one: a CSV field
  * (`CsvValues`) and a CAST from a string, which reads a string literal beside
  * a number too (`Casts`). The grammar is plain and ASCII:
  *
  *   - INT and BIGINT: an optional sign and ASCII digits (`007` is 7), within
  *     the type's range.
  *   - FLOAT and DOUBLE: a plain decimal number, optionally signed, with a
  *     point, digits either side of it, and an exponent (`1.5`, `.5`, `5.`,
  *     `-1e-5`), or `NaN`, `Infinity` and `-Infinity`, which is how the CSV
  *     writer prints those. A number the type cannot hold is none of its
  *     values: one past its largest finite value (`1e400`, or `1e40` for a
  *     FLOAT), which would read as an infinity, or a nonzero one so small it
  *     would read as 0 (`1e-400`).
  *   - DECIMAL: a plain decimal number, read exactly.
  *
  * Java's own grammar is not used: it reads `1d`, `0x1p3`, ` 1` (for a float)
  * and digits of any script as numbers. Each reader returns the value or
  * throws [[NotANumber]], which carries no stack; the caller names the text
  * and the type in an error of its own. */
object NumberText {

  /** Text that is no value of the type it was read as. */
  object NotANumber extends RuntimeException(null, null, false, false)

  private def isDigit(c: Char): Boolean = c >= '0' && c <= '9'

  /** An optional sign and one or more ASCII digits. */
  def isInteger(s: String): Boolean = {
    val start = if (s.nonEmpty && (s.charAt(0) == '+' || s.charAt(0) == '-')) 1 else 0
    start < s.length && (start until s.length).forall(i => isDigit(s.charAt(i)))
  }

  /** A plain decimal number: an optional sign, digits with an optional point
    * (at least one digit either side of it), and an optional exponent. */
  def isDecimal(s: String): Boolean = {
    var i = 0
    val n = s.length
    if (i < n && (s.charAt(i) == '+' || s.charAt(i) == '-')) i += 1
    var digits = 0
    while (i < n && isDigit(s.charAt(i))) { i += 1; digits += 1 }
    if (i < n && s.charAt(i) == '.') {
      i += 1
      while (i < n && isDigit(s.charAt(i))) { i += 1; digits += 1 }
    }
    if (digits == 0) return false
    if (i < n && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
      i += 1
      if (i < n && (s.charAt(i) == '+' || s.charAt(i) == '-')) i += 1
      val exponentStart = i
      while (i < n && isDigit(s.charAt(i))) i += 1
      if (i == exponentStart) return false
    }
    i == n
  }

  /** The words a FLOAT or DOUBLE also takes, for the values that are no
    * number. */
  def isSpecialFloat(s: String): Boolean = s == "NaN" || s == "Infinity" || s == "-Infinity"

  def int(s: String): Int = {
    if (!isInteger(s)) throw NotANumber
    try Integer.parseInt(s) catch { case _: NumberFormatException => throw NotANumber }
  }

  def long(s: String): Long = {
    if (!isInteger(s)) throw NotANumber
    try java.lang.Long.parseLong(s) catch { case _: NumberFormatException => throw NotANumber }
  }

  def double(s: String): Double = {
    val small = smallDecimal(s, MaxDoubleDigits, MaxDoubleExponent)
    if (small != NotSmall) {
      val w = (small >>> 8).toDouble
      val e = ((small >> 1) & 0x7f).toInt - 64
      val v = if (e >= 0) w * DoublePowers(e) else w / DoublePowers(-e)
      if ((small & 1) != 0) -v else v
    }
    else if (isSpecialFloat(s)) java.lang.Double.parseDouble(s)
    else if (!isDecimal(s)) throw NotANumber
    else {
      val d = java.lang.Double.parseDouble(s)
      if (d.isInfinite || (d == 0.0 && hasNonzeroDigit(s))) throw NotANumber
      d
    }
  }

  def float(s: String): Float = {
    val small = smallDecimal(s, MaxFloatDigits, MaxFloatExponent)
    if (small != NotSmall) {
      val w = (small >>> 8).toFloat
      val e = ((small >> 1) & 0x7f).toInt - 64
      val v = if (e >= 0) w * FloatPowers(e) else w / FloatPowers(-e)
      if ((small & 1) != 0) -v else v
    }
    else if (isSpecialFloat(s)) java.lang.Float.parseFloat(s)
    else if (!isDecimal(s)) throw NotANumber
    else {
      val f = java.lang.Float.parseFloat(s)
      if (f.isInfinite || (f == 0.0f && hasNonzeroDigit(s))) throw NotANumber
      f
    }
  }

  // Clinger's fast path: a decimal of at most `MaxDoubleDigits` significant
  // digits is an integer a double holds exactly, as is 10 to the power of at
  // most `MaxDoubleExponent`, so one multiplication or division of the two,
  // rounded once as IEEE rounds every operation, is the double nearest the
  // number, as `Double.parseDouble` reads it; likewise for a float. Any other
  // number takes the JDK's parse.
  private val MaxDoubleDigits = 15
  private val MaxDoubleExponent = 22
  private val MaxFloatDigits = 7
  private val MaxFloatExponent = 10
  private val DoublePowers: Array[Double] = Array.tabulate(MaxDoubleExponent + 1)(k => s"1e$k".toDouble)
  private val FloatPowers: Array[Float] = Array.tabulate(MaxFloatExponent + 1)(k => s"1e$k".toFloat)
  private final val NotSmall = -1L

  /** A plain decimal number with at most `maxDigits` significant digits and
    * a power of ten within `maxExponent` either way, packed as its digits (the
    * high bits), its power of ten plus 64 (bits 1-7) and its sign (bit 0); or
    * [[NotSmall]] for any other text, a number this does not read or text no
    * number at all, which the caller reads the long way. */
  private def smallDecimal(s: String, maxDigits: Int, maxExponent: Int): Long = {
    val n = s.length
    var i = 0
    var negative = false
    if (i < n && (s.charAt(i) == '+' || s.charAt(i) == '-')) { negative = s.charAt(i) == '-'; i += 1 }
    var w = 0L
    var significant = 0
    var digits = 0
    var scale = 0
    while (i < n && isDigit(s.charAt(i))) {
      val d = s.charAt(i) - '0'
      if (w != 0L || d != 0) {
        if (significant == maxDigits) return NotSmall
        w = w * 10 + d
        significant += 1
      }
      digits += 1
      i += 1
    }
    if (i < n && s.charAt(i) == '.') {
      i += 1
      while (i < n && isDigit(s.charAt(i))) {
        val d = s.charAt(i) - '0'
        if (w != 0L || d != 0) {
          if (significant == maxDigits) return NotSmall
          w = w * 10 + d
          significant += 1
        }
        digits += 1
        scale += 1
        i += 1
      }
    }
    if (digits == 0) return NotSmall
    var exponent = 0
    if (i < n && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
      i += 1
      var negativeExponent = false
      if (i < n && (s.charAt(i) == '+' || s.charAt(i) == '-')) { negativeExponent = s.charAt(i) == '-'; i += 1 }
      val start = i
      while (i < n && isDigit(s.charAt(i))) {
        if (i - start == 4) return NotSmall
        exponent = exponent * 10 + (s.charAt(i) - '0')
        i += 1
      }
      if (i == start) return NotSmall
      if (negativeExponent) exponent = -exponent
    }
    if (i != n) return NotSmall
    val e = exponent - scale
    if (e < -maxExponent || e > maxExponent) NotSmall
    else (w << 8) | ((e + 64).toLong << 1) | (if (negative) 1L else 0L)
  }

  /** A plain decimal number as a value of `t`, at its scale: rounded half up
    * when `rounding` is `HALF_UP`, as a CAST rounds, or, when it is
    * `UNNECESSARY`, refused unless it holds exactly at that scale, as a CSV
    * column reads one; and refused when it has more integer digits than `t`
    * holds (`1e9` for a DECIMAL(5,1)), or a rounding carries it past them.
    *
    * The value is judged by its digits and its exponent before any power of
    * ten is computed: the digits that decide it are at most the type's 38 and
    * one more, the one a half-up rounding reads, so text of any length or
    * exponent is read in time linear in its length. `1e100000000` is refused
    * at once and `1e-300000000` is 0 at the scale; reading the text as a
    * `BigDecimal` and setting its scale computed 10 to that power first,
    * which did not return. */
  def decimal(s: String, t: DataType.DecimalType, rounding: java.math.RoundingMode): java.math.BigDecimal = {
    require(rounding == java.math.RoundingMode.HALF_UP || rounding == java.math.RoundingMode.UNNECESSARY,
      s"a decimal's text is read rounding half up or not at all, not $rounding")
    val n = s.length
    var i = 0
    var negative = false
    if (i < n && (s.charAt(i) == '+' || s.charAt(i) == '-')) { negative = s.charAt(i) == '-'; i += 1 }
    val intStart = i
    while (i < n && isDigit(s.charAt(i))) i += 1
    val intEnd = i
    var fracStart = i
    var fracEnd = i
    if (i < n && s.charAt(i) == '.') {
      i += 1
      fracStart = i
      while (i < n && isDigit(s.charAt(i))) i += 1
      fracEnd = i
    }
    val intLen = intEnd - intStart
    val len = intLen + (fracEnd - fracStart)
    if (len == 0) throw NotANumber
    var exponent = 0L
    if (i < n && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
      i += 1
      var negativeExponent = false
      if (i < n && (s.charAt(i) == '+' || s.charAt(i) == '-')) { negativeExponent = s.charAt(i) == '-'; i += 1 }
      val start = i
      while (i < n && isDigit(s.charAt(i))) {
        // Past this the exponent alone decides the value, so its digits
        // after are read but not added.
        if (exponent < MaxDecimalExponent) exponent = exponent * 10 + (s.charAt(i) - '0')
        i += 1
      }
      if (i == start) throw NotANumber
      if (negativeExponent) exponent = -exponent
    }
    if (i != n) throw NotANumber

    // The k-th digit of the number, the point left out, and its power of ten.
    def digit(k: Long): Int =
      if (k >= len) 0
      else if (k < intLen) s.charAt(intStart + k.toInt) - '0'
      else s.charAt(fracStart + (k - intLen).toInt) - '0'
    def place(k: Long): Long = exponent + intLen - 1 - k
    var first = 0
    while (first < len && digit(first) == 0) first += 1
    if (first == len) return java.math.BigDecimal.valueOf(0L, t.scale)
    var last = len - 1
    while (digit(last) == 0) last -= 1
    val top = place(first)
    // More integer digits than the type holds.
    if (top >= t.precision - t.scale) throw NotANumber
    if (rounding == java.math.RoundingMode.UNNECESSARY && place(last) < -t.scale) throw NotANumber
    // Under a tenth of the scale's last digit, which rounds to 0.
    if (top < -t.scale - 1L) return java.math.BigDecimal.valueOf(0L, t.scale)
    // The digits from the first down to the scale's last place, at most the
    // type's precision, and the one after it, which rounds them.
    val count = (top + t.scale + 1).toInt
    val unscaled: java.math.BigInteger =
      if (count <= 18) {
        var v = 0L
        var k = 0
        while (k < count) { v = v * 10 + digit(first.toLong + k); k += 1 }
        java.math.BigInteger.valueOf(v)
      } else {
        val sb = new java.lang.StringBuilder(count)
        var k = 0
        while (k < count) { sb.append(('0' + digit(first.toLong + k)).toChar); k += 1 }
        new java.math.BigInteger(sb.toString)
      }
    val rounded = if (digit(first.toLong + count) >= 5) unscaled.add(java.math.BigInteger.ONE) else unscaled
    val v = new java.math.BigDecimal(if (negative) rounded.negate else rounded, t.scale)
    if (v.precision > t.precision) throw NotANumber
    v
  }

  /** An exponent past which a decimal number's value is decided by it alone:
    * its text cannot hold so many digits that they move its first one back
    * within a DECIMAL's range. */
  private final val MaxDecimalExponent = 1000000000000000L

  /** Whether a plain decimal number's digits, before its exponent, are other
    * than zeros. */
  private def hasNonzeroDigit(s: String): Boolean = {
    var i = 0
    while (i < s.length && s.charAt(i) != 'e' && s.charAt(i) != 'E') {
      val c = s.charAt(i)
      if (c >= '1' && c <= '9') return true
      i += 1
    }
    false
  }
}

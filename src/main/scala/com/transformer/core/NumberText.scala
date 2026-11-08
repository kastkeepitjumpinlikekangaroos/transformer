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

  def decimal(s: String): java.math.BigDecimal = {
    if (!isDecimal(s)) throw NotANumber
    // An exponent past an INT's range is no BigDecimal.
    try new java.math.BigDecimal(s) catch { case _: NumberFormatException => throw NotANumber }
  }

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

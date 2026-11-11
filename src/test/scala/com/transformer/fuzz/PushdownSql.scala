package com.transformer.fuzz

import com.transformer.core.DataType

import java.time.{Instant, LocalDate, ZoneOffset}
import java.time.format.DateTimeFormatter

/** Predicates over a parquet view's columns as SQL text, for the pushdown
  * properties (`oracle/PushdownDifferential`): each drawn from the values a
  * column holds and from its statistics' bounds, and spelled as a query
  * writes it, so the binder casts what it casts (`CAST(5 AS BIGINT)` beside a
  * BIGINT, a FLOAT column read as a DOUBLE beside `0.5`) and the scan is
  * offered the predicate a user's query offers it.
  *
  * A literal is the column's minimum or maximum, a value between two it
  * holds, one below or above every value, a value it holds, or one of its
  * type's edges (NaN, both zeros and the infinities of a float, the ends of an
  * integer's range), or NULL. A predicate is a comparison either way round,
  * IN and NOT IN, BETWEEN and NOT BETWEEN, IS NULL and IS NOT NULL, LIKE and
  * NOT LIKE with a literal prefix, NOT of any of them, and AND and OR of two;
  * each is drawn with its mirror, every AND and OR with its operands the other
  * way round, since whether parquet-mr judges a conjunction can turn on which
  * side it reads first.
  */
object PushdownSql {

  /** A column a predicate may read: its name, its engine type, values it
    * holds (engine values, NULL left out), and the bounds a file's
    * statistics may give it (each row group's minimum and maximum, with and
    * without a float's NaN). */
  final case class Column(name: String, dataType: DataType, held: Vector[Any], bounds: Vector[Any])

  /** A predicate as SQL text, its mirror, and the kinds of shape and literal
    * it holds, for the guards. */
  final case class Predicate(sql: String, mirror: String, kinds: Set[String])

  private sealed trait P
  private final case class Leaf(sql: String, kinds: Set[String]) extends P
  private final case class Not(p: P) extends P
  private final case class Both(conjunction: Boolean, l: P, r: P) extends P

  /** A predicate over `columns`, at most two levels of NOT, AND and OR
    * deep. */
  def draw(rng: Rng, columns: Vector[Column]): Predicate = {
    val p = drawP(rng, columns, 0)
    Predicate(render(p, mirrored = false), render(p, mirrored = true), kinds(p))
  }

  private def drawP(rng: Rng, columns: Vector[Column], depth: Int): P =
    if (depth < 2 && rng.bool(0.35)) rng.weighted(
      (1, () => Not(drawP(rng, columns, depth + 1))),
      (2, () => Both(conjunction = true, drawP(rng, columns, depth + 1), drawP(rng, columns, depth + 1))),
      (2, () => Both(conjunction = false, drawP(rng, columns, depth + 1), drawP(rng, columns, depth + 1))))()
    else leaf(rng, rng.oneOf(columns))

  private def render(p: P, mirrored: Boolean): String = p match {
    case Leaf(sql, _) => sql
    case Not(q) => s"NOT (${render(q, mirrored)})"
    case Both(conjunction, l, r) =>
      val (a, b) = if (mirrored) (r, l) else (l, r)
      s"(${render(a, mirrored)}) ${if (conjunction) "AND" else "OR"} (${render(b, mirrored)})"
  }

  private def kinds(p: P): Set[String] = p match {
    case Leaf(_, k) => k
    case Not(q) => kinds(q) + "not"
    case Both(conjunction, l, r) => kinds(l) ++ kinds(r) + (if (conjunction) "and" else "or")
  }

  /** `name` as a query writes it: double-quoted, a quote in it doubled, and
    * now and then in another case, which the binder reads alike. */
  def quoted(rng: Rng, name: String): String = {
    val written =
      if (rng.bool(0.2)) name.toUpperCase(java.util.Locale.ROOT)
      else if (rng.bool(0.2)) name.toLowerCase(java.util.Locale.ROOT)
      else name
    "\"" + written.replace("\"", "\"\"") + "\""
  }

  private def leaf(rng: Rng, c: Column): P = {
    val col = quoted(rng, c.name)
    val nullTest = Leaf(if (rng.bool()) s"$col IS NULL" else s"$col IS NOT NULL", Set("is null"))
    c.dataType match {
      case DataType.BinaryType | DataType.NullType => nullTest
      case DataType.BooleanType =>
        rng.weighted(
          (4, () => {
            val (v, k) = literal(rng, c)
            val op = rng.oneOf(Seq("=", "<>", "!="))
            Leaf(if (rng.bool()) s"$col $op ${spell(rng, v, c.dataType)}" else s"${spell(rng, v, c.dataType)} $op $col",
              Set("compare", k))
          }),
          (1, () => nullTest))()
      case dt =>
        def lit(): (String, String) = { val (v, k) = literal(rng, c); (spell(rng, v, dt), k) }
        val strings = dt == DataType.StringType
        rng.weighted(
          (8, () => {
            val (v, k) = lit()
            val op = rng.oneOf(Seq("=", "<>", "!=", "<", "<=", ">", ">="))
            Leaf(if (rng.bool(0.7)) s"$col $op $v" else s"$v $op $col", Set("compare", k))
          }),
          (2, () => {
            val items = Vector.fill(rng.between(1, 3))(lit())
            val not = rng.bool(0.4)
            Leaf(s"$col ${if (not) "NOT " else ""}IN (${items.map(_._1).mkString(", ")})",
              items.map(_._2).toSet + (if (not) "not in" else "in"))
          }),
          (2, () => {
            val (lo, k1) = lit()
            val (hi, k2) = lit()
            val not = rng.bool(0.3)
            Leaf(s"$col ${if (not) "NOT " else ""}BETWEEN $lo AND $hi", Set(if (not) "not between" else "between", k1, k2))
          }),
          (1, () => nullTest),
          (if (strings) 3 else 1, () => if (strings) like(rng, col, c) else nullTest))()
    }
  }

  /** `col LIKE` a pattern whose literal prefix is a held value's, or a
    * bound's, beginning: a few of its characters, then `%`, `_` or nothing;
    * now and then an escaped wildcard in the prefix, or a leading one. */
  private def like(rng: Rng, col: String, c: Column): P = {
    val source = (c.held ++ c.bounds).collect { case s: String => s }
    val text = if (source.isEmpty) "a" else rng.oneOf(source)
    val cut = text.offsetByCodePoints(0, rng.between(0, math.min(4, text.codePointCount(0, text.length))))
    val prefix = text.substring(0, cut).flatMap(ch => if (ch == '%' || ch == '_' || ch == '\\') s"\\$ch" else ch.toString)
    val pattern = rng.weighted((5, prefix + "%"), (2, prefix + "_%"), (1, prefix), (1, "%" + prefix), (1, prefix + "\\%%"))
    val not = rng.bool(0.25)
    Leaf(s"$col ${if (not) "NOT " else ""}LIKE '${pattern.replace("'", "''")}'", Set(if (not) "not like" else "like"))
  }

  // ---- literals ---------------------------------------------------------------

  /** An engine value of `c`'s type, or null, and where it came from. */
  def literal(rng: Rng, c: Column): (Any, String) = {
    val ordered = (c.held ++ c.bounds).filter(v => v != null && !isNaN(v)).sorted(Order)
    def pick(xs: Vector[Any]): Option[Any] = if (xs.isEmpty) None else Some(rng.oneOf(xs))
    val floats = c.dataType == DataType.FloatType || c.dataType == DataType.DoubleType
    val choice = rng.weighted((3, "held"), (2, "min"), (2, "max"), (2, "between"), (2, "below"), (2, "above"),
      (2, "edge"), (if (floats) 4 else 1, "special"), (1, "null"))
    val drawn: Option[Any] = choice match {
      case "held" => pick(c.held)
      case "min" => ordered.headOption
      case "max" => ordered.lastOption
      case "between" =>
        if (ordered.length < 2) None
        else {
          val i = rng.nextInt(ordered.length - 1)
          between(ordered(i), ordered(i + 1))
        }
      case "below" => ordered.headOption.flatMap(step(_, up = false))
      case "above" => ordered.lastOption.flatMap(step(_, up = true))
      case "edge" | "special" =>
        // A float's own edges, NaN, both zeros and the infinities, where the
        // file's order and the engine's part (`specials`); any type's ends.
        Some(rng.oneOf(if (choice == "special") specials(c.dataType) else edges(c.dataType)))
      case _ => Some(null)
    }
    drawn match {
      case Some(v) => (v, if (choice == "edge" || choice == "special") edgeKind(v) else s"literal $choice")
      case None => val v = rng.oneOf(edges(c.dataType)); (v, edgeKind(v))
    }
  }

  /** The values a float column's statistics and the engine order apart:
    * NaN, which the engine puts above every number and a file may leave out
    * of its bounds, the two zeros, which the engine calls equal and a file
    * orders apart, and the infinities. Any other type's edges. */
  private def specials(dt: DataType): Seq[Any] = dt match {
    case DataType.FloatType => Seq(Float.NaN, 0.0f, -0.0f, Float.PositiveInfinity, Float.NegativeInfinity)
    case DataType.DoubleType => Seq(Double.NaN, 0.0, -0.0, Double.PositiveInfinity, Double.NegativeInfinity)
    case other => edges(other)
  }

  /** Whether `v` is a float's NaN. */
  def isNaN(v: Any): Boolean = v match {
    case f: Float => f.isNaN
    case d: Double => d.isNaN
    case _ => false
  }

  private def edgeKind(v: Any): String = v match {
    case f: Float if f.isNaN => "literal NaN"
    case d: Double if d.isNaN => "literal NaN"
    case f: Float if f == 0.0f => if (1.0f / f < 0) "literal -0.0" else "literal 0.0"
    case d: Double if d == 0.0 => if (1.0 / d < 0) "literal -0.0" else "literal 0.0"
    case f: Float if f.isInfinite => "literal infinity"
    case d: Double if d.isInfinite => "literal infinity"
    case _ => "literal edge"
  }

  /** The order of the engine values of one type, a float's NaN above every
    * number (as `Float.compare` puts it, and the engine does), which is all a
    * literal's source needs of it. */
  val Order: Ordering[Any] = new Ordering[Any] {
    def compare(a: Any, b: Any): Int = (a, b) match {
      case (x: Int, y: Int) => Integer.compare(x, y)
      case (x: Long, y: Long) => java.lang.Long.compare(x, y)
      case (x: Float, y: Float) => java.lang.Float.compare(x, y)
      case (x: Double, y: Double) => java.lang.Double.compare(x, y)
      case (x: LocalDate, y: LocalDate) => x.compareTo(y)
      case (x: String, y: String) => x.compareTo(y)
      case (x: Instant, y: Instant) => x.compareTo(y)
      case (x: java.math.BigDecimal, y: java.math.BigDecimal) => x.compareTo(y)
      case (x: Boolean, y: Boolean) => java.lang.Boolean.compare(x, y)
      case _ => 0
    }
  }

  /** The longest prefix of `s` whose UTF-8 bytes are at most `n`: where a
    * writer cutting a string's bound to `n` bytes cuts it. */
  def prefixOfBytes(s: String, n: Int): String = {
    var bytes = 0
    var i = 0
    while (i < s.length && {
      val cp = s.codePointAt(i)
      val len = if (cp < 0x80) 1 else if (cp < 0x800) 2 else if (cp < 0x10000) 3 else 4
      bytes + len <= n && { bytes += len; true }
    }) i += Character.charCount(s.codePointAt(i))
    s.substring(0, i)
  }

  private def between(a: Any, b: Any): Option[Any] = (a, b) match {
    case (x: Int, y: Int) => Some((x.toLong + (y.toLong - x.toLong) / 2).toInt)
    case (x: Long, y: Long) => Some((BigInt(x) + (BigInt(y) - BigInt(x)) / 2).toLong)
    case (x: Float, y: Float) => val m = x / 2 + y / 2; if (m.isNaN) None else Some(m)
    case (x: Double, y: Double) => val m = x / 2 + y / 2; if (m.isNaN) None else Some(m)
    case (x: LocalDate, y: LocalDate) => Some(LocalDate.ofEpochDay(x.toEpochDay + (y.toEpochDay - x.toEpochDay) / 2))
    case (x: String, _: String) => Some(x + "\u0001")
    case (x: java.math.BigDecimal, y: java.math.BigDecimal) => Some(x.add(y).divide(java.math.BigDecimal.valueOf(2)))
    case _ => None
  }

  /** The value just past `v`, above or below it. */
  private def step(v: Any, up: Boolean): Option[Any] = v match {
    case x: Int => Some(if (up) x.toLong + 1 else x.toLong - 1).map(l => if (l.isValidInt) l.toInt else l)
    case x: Long => if ((up && x == Long.MaxValue) || (!up && x == Long.MinValue)) None else Some(if (up) x + 1 else x - 1)
    case x: Float => Some(if (up) Math.nextUp(x) else Math.nextDown(x))
    case x: Double => Some(if (up) Math.nextUp(x) else Math.nextDown(x))
    case x: LocalDate => Some(if (up) x.plusDays(1) else x.minusDays(1))
    case x: String => Some(if (up) x + "z" else if (x.isEmpty) x else x.substring(0, x.offsetByCodePoints(x.length, -1)))
    case x: java.math.BigDecimal => Some(if (up) x.add(java.math.BigDecimal.ONE) else x.subtract(java.math.BigDecimal.ONE))
    case _ => None
  }

  private def edges(dt: DataType): Seq[Any] = dt match {
    case DataType.IntType => Seq(Int.MinValue, -1, 0, 1, Int.MaxValue)
    case DataType.LongType => Seq(Long.MinValue, -1L, 0L, 1L, Long.MaxValue)
    case DataType.FloatType => Seq(Float.NaN, 0.0f, -0.0f, Float.PositiveInfinity, Float.NegativeInfinity, 1.5f, -1.5f)
    case DataType.DoubleType => Seq(Double.NaN, 0.0, -0.0, Double.PositiveInfinity, Double.NegativeInfinity, 1.5, -1.5)
    case DataType.DateType => Seq(LocalDate.of(1970, 1, 1), LocalDate.of(2000, 2, 29), LocalDate.of(1, 1, 1))
    case DataType.StringType => Seq("", "a", "é", "￿", "😀")
    case DataType.BooleanType => Seq(true, false)
    case DataType.TimestampType => Seq(Instant.EPOCH, Instant.parse("2024-03-15T12:34:56.789Z"))
    case _: DataType.DecimalType => Seq(java.math.BigDecimal.ZERO, java.math.BigDecimal.ONE, new java.math.BigDecimal("-1.5"))
    case _ => Seq(null)
  }

  // ---- spelling -----------------------------------------------------------------

  private val DateText: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")
  private val TimestampText: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSSSSS").withZone(ZoneOffset.UTC)

  /** `v`, a value of type `dt` (or null), as a query writes it: one of the
    * spellings the binder reads as that value, each of which it binds
    * differently (a literal of the type, a string it reads as the type, a
    * CAST, a literal of a wider type that widens the column, a negation). */
  def spell(rng: Rng, v: Any, dt: DataType): String = v match {
    case null => "NULL"
    case i: Int => rng.weighted((4, number(i.toLong)), (2, s"'$i'"), (1, s"CAST('$i' AS INT)"), (1, s"CAST($i AS BIGINT)"),
      (1, number(i.toLong) + ".0"), (1, (BigDecimal(i) + BigDecimal("0.5")).toString))
    case l: Long => rng.weighted((4, number(l)), (2, s"'$l'"), (1, s"CAST('$l' AS BIGINT)"))
    case f: Float =>
      val text = java.lang.Float.toString(f)
      if (f.isNaN || f.isInfinite) rng.weighted((2, s"'$text'"), (1, s"CAST('$text' AS FLOAT)"), (1, s"CAST('$text' AS DOUBLE)"))
      else rng.weighted((3, s"'$text'"), (1, s"CAST('$text' AS FLOAT)"), (2, decimalText(f.toDouble)),
        (1, if (f == f.toInt.toFloat && math.abs(f) < 1e6) number(f.toLong) else s"'$text'"))
    case d: Double =>
      val text = java.lang.Double.toString(d)
      if (d.isNaN || d.isInfinite) rng.weighted((2, s"'$text'"), (1, s"CAST('$text' AS DOUBLE)"))
      else rng.weighted((3, decimalText(d)), (2, s"'$text'"), (1, s"CAST('$text' AS DOUBLE)"),
        (1, if (d == d.toLong.toDouble && math.abs(d) < 1e9) number(d.toLong) else decimalText(d)))
    case d: LocalDate => if (rng.bool()) s"DATE '${DateText.format(d)}'" else s"'${DateText.format(d)}'"
    case s: String => "'" + s.replace("'", "''") + "'"
    case b: Boolean => if (b) "TRUE" else "FALSE"
    case t: Instant => s"TIMESTAMP '${TimestampText.format(t)}'"
    case d: java.math.BigDecimal => if (d.signum < 0) s"-${d.negate.toPlainString}" else d.toPlainString
    case other => throw new IllegalArgumentException(s"no SQL spelling of ${other.getClass.getName}")
  }

  /** A whole number as SQL writes it: a negative one as the negation of its
    * magnitude, which the binder reads as a minus over the literal. */
  private def number(l: Long): String = if (l < 0) s"-${BigInt(l).abs}" else l.toString

  /** A DOUBLE as a bare literal, which SQL reads as a DOUBLE: `1.5`,
    * `1.0E-5`, a negative one as the negation of its magnitude. */
  private def decimalText(d: Double): String = {
    val t = java.lang.Double.toString(math.abs(d))
    if (d < 0 || (d == 0.0 && 1.0 / d < 0)) s"-$t" else t
  }
}

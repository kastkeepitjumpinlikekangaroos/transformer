package com.transformer.sql.plan

import com.transformer.core.DataType
import com.transformer.sql.plan.Semantics._

import java.math.{BigInteger, RoundingMode, BigDecimal => JBigDecimal}

/** The operators' value table, `operators.txt` (plans/testing/29, W2): the
  * values of `=`, `<`, `+`, `-`, `*`, `/`, `%`, `||`, AND, OR, NOT, IS NULL,
  * IN, BETWEEN, LIKE and CASE over pairs of operand kinds the coercion tables
  * admit, over the cross product of the kinds' edge values
  * ([[Semantics.edges]], a STRING's cut to [[Strings]] here).
  *
  * The coercion tables hold the types these operators meet as, read off a
  * bound plan with no data; their values rested on `eval` agreeing with
  * `evalVec`, which share every kernel. Here each cell is the value of the
  * operator over two operands, written three ways where both are columns of
  * a type (two columns, a column and a literal of the other's value, a
  * literal and a column: the constant kernels beside the general ones), each
  * run three ways ([[Semantics.evaluate]]'s `eval` and `evalVec` on one row,
  * and `evalVec` on a column of every value of the kind,
  * [[Semantics.acrossABatch]]). Forms the binder types alike give one
  * answer; where it types a literal otherwise by what it is written beside,
  * the line gives each form's. And where a reference outside `Ops` is
  * cheap, each form is held to it ([[Op.ref]]): exact integer and decimal
  * arithmetic through `BigInteger` and `BigDecimal` under the result type
  * the bound expression declares, IEEE arithmetic for a FLOAT or a DOUBLE,
  * comparison through a total order written here, three-valued logic from
  * its truth tables, LIKE by a matcher written here. A cell whose paths,
  * forms or reference disagree is a [[Generated.diverged]] line, which fails
  * the tables' test; the cells no reference reaches (a BIGINT or a FLOAT
  * beside a DOUBLE, a DOUBLE beside a DECIMAL, a decimal literal beside a
  * DOUBLE) are for the reader of the file. The table is cut by kind pair,
  * not by sampling values, so its diff stays readable.
  */
object OperatorTable {

  val File = "operators.txt"

  private val I = Column(DataType.IntType)
  private val L = Column(DataType.LongType)
  private val F = Column(DataType.FloatType)
  private val D = Column(DataType.DoubleType)
  private val D5 = Column(DataType.DecimalType(5, 2))
  private val D38 = Column(DataType.DecimalType(38, 10))
  private val B = Column(DataType.BooleanType)
  private val S = Column(DataType.StringType)
  private val Dt = Column(DataType.DateType)
  private val Ts = Column(DataType.TimestampType)
  private val Bin = Column(DataType.BinaryType)

  /** Text whose order, case, length or emptiness an operator's answer turns
    * on: the empty string, a space before and after, two cases, a prefix,
    * a sharp s and a character past U+FFFF (two UTF-16 units, one code
    * point), and the LIKE wildcards as text. Built from code points, so no
    * source file holds them. */
  val Strings: Seq[String] = Seq("", " a", "a ", "a", "A", "ab", "b", Character.toString(0xDF),
    Character.toString(0x20000), "%_")

  /** The patterns LIKE is run over: every wildcard alone and beside text,
    * the empty pattern, and a pattern of the text itself. */
  val Patterns: Seq[String] = Seq("%", "_", "", "a", "a%", "%a", "_b", "%b%", "a_", "__", "%%", " %", "A%",
    "_" + Character.toString(0x20000) + "%", "%_")

  /** A kind's edge values here: [[Strings]] for a STRING. */
  def edgesOf(kind: Kind): Seq[Operand] = kind match {
    case S => (null +: Strings).map(v => Operand(S, v, showValue(v, DataType.StringType)))
    // A literal's value is what its text says, for the references; the
    // query reads its text.
    case TextLiteral => Strings.map(t => Operand(TextLiteral, t, quote(t)))
    case IntegerLiteral | DecimalLiteral => edges(kind).map(o => o.copy(value = new Written(o.shown)))
    case other => edges(other)
  }

  /** One operator: its heading, its SQL over the SQL of its operands, the
    * kinds of operands it runs over, and its reference. */
  final case class Op(heading: String, sql: Seq[String] => String, kinds: Seq[Seq[Kind]], ref: Ref,
      operands: (Kind, Int) => Seq[Operand] = (k, _) => edgesOf(k))

  /** How a cell's reference is worked out: from the operands' values (NULL
    * as null) and the result type the bound plan declares; None where the
    * cell has no reference. */
  type Ref = (Seq[Any], Seq[Kind], DataType) => Option[Expected]

  /** A number as a query writes it: its exact value, and as a DOUBLE what
    * its text reads as (`-0.0` a negative zero, which no `BigDecimal` is). */
  final class Written(val text: String) extends java.lang.Number {
    val exact: JBigDecimal = new JBigDecimal(text)
    def doubleValue: Double = java.lang.Double.parseDouble(text)
    def floatValue: Float = java.lang.Float.parseFloat(text)
    def longValue: Long = exact.longValue
    def intValue: Int = exact.intValue
    override def toString: String = text
  }

  sealed trait Expected
  final case class Is(v: Any) extends Expected
  /** A failure on the value, whose message starts so. */
  final case class Fails(start: String) extends Expected

  private val Same: Seq[Seq[Kind]] = Seq(I, L, F, D, D5, D38, B, S, Dt, Ts, Bin).map(k => Seq(k, k))
  private val Numeric: Seq[Kind] = Seq(I, L, F, D, D5, D38)

  private val Compared: Seq[Seq[Kind]] = Same ++ Seq(Seq(I, L), Seq(I, D), Seq(L, D), Seq(F, D), Seq(I, D5),
    Seq(L, D38), Seq(D5, D38), Seq(D, D5), Seq(F, D38), Seq(I, IntegerLiteral), Seq(IntegerLiteral, I),
    Seq(L, IntegerLiteral), Seq(D, DecimalLiteral), Seq(D5, DecimalLiteral), Seq(D38, IntegerLiteral),
    Seq(S, TextLiteral), Seq(I, NullLiteral))

  private val Arithmetic: Seq[Seq[Kind]] = Numeric.map(k => Seq(k, k)) ++ Seq(Seq(I, L), Seq(I, D), Seq(F, D),
    Seq(I, D5), Seq(L, D38), Seq(D5, D38), Seq(I, IntegerLiteral), Seq(IntegerLiteral, I), Seq(D5, DecimalLiteral),
    Seq(D, DecimalLiteral), Seq(L, NullLiteral))

  val Ops: Seq[Op] = Seq(
    Op("x = y", o => s"${o(0)} = ${o(1)}", Compared, compared(_ == 0)),
    Op("x < y", o => s"${o(0)} < ${o(1)}", Compared, compared(_ < 0)),
    Op("x + y", o => s"${o(0)} + ${o(1)}", Arithmetic, arithmetic("+")),
    Op("x - y", o => s"${o(0)} - ${o(1)}", Arithmetic, arithmetic("-")),
    Op("x * y", o => s"${o(0)} * ${o(1)}", Arithmetic, arithmetic("*")),
    Op("x / y", o => s"${o(0)} / ${o(1)}", Arithmetic, arithmetic("/")),
    Op("x % y", o => s"${o(0)} % ${o(1)}", Arithmetic, arithmetic("%")),
    Op("x || y", o => s"${o(0)} || ${o(1)}", Seq(Seq(S, S), Seq(S, NullLiteral)), (vs, _, _) =>
      Some(Is(if (vs.contains(null)) null else vs(0).toString + vs(1)))),
    Op("x AND y", o => s"${o(0)} AND ${o(1)}", Seq(Seq(B, B)), (vs, _, _) => Some(Is(and(vs(0), vs(1))))),
    Op("x OR y", o => s"${o(0)} OR ${o(1)}", Seq(Seq(B, B)), (vs, _, _) => Some(Is(or(vs(0), vs(1))))),
    Op("NOT x", o => s"NOT ${o(0)}", Seq(Seq(B)), (vs, _, _) => Some(Is(not(vs(0))))),
    Op("x IS NULL", o => s"${o(0)} IS NULL", (Same.map(_.take(1)) ++ Seq(NullLiteral, TextLiteral, IntegerLiteral,
      DecimalLiteral).map(Seq(_))), (vs, _, _) => Some(Is(vs(0) == null))),
    Op("x IN (y)", o => s"${o(0)} IN (${o(1)})", Same ++ Seq(Seq(I, IntegerLiteral), Seq(S, TextLiteral)),
      compared(_ == 0)),
    Op("x BTW y AND x", o => s"${o(0)} BETWEEN ${o(1)} AND ${o(0)}", Seq(I, L, D, D5, S).map(k => Seq(k, k)),
      (vs, _, _) => for (lo <- compare(vs(1), vs(0)); hi <- compare(vs(0), vs(0))) yield Is(and(holds(lo, _ <= 0), holds(hi, _ <= 0)))),
    Op("x BTW x AND y", o => s"${o(0)} BETWEEN ${o(0)} AND ${o(1)}", Seq(I, L, D, D5, S).map(k => Seq(k, k)),
      (vs, _, _) => for (lo <- compare(vs(0), vs(0)); hi <- compare(vs(0), vs(1))) yield Is(and(holds(lo, _ <= 0), holds(hi, _ <= 0)))),
    Op("x LIKE y", o => s"${o(0)} LIKE ${o(1)}", Seq(Seq(S, S)), (vs, _, _) =>
      Some(Is(if (vs.contains(null)) null else like(vs(0).toString, vs(1).toString))),
      operands = (k, i) => if (i == 1) (null +: Patterns).map(v => Operand(S, v, showValue(v, DataType.StringType)))
        else edgesOf(k)),
    Op("CASE WHEN x THEN 1 ELSE 2", o => s"CASE WHEN ${o(0)} THEN 1 ELSE 2 END", Seq(Seq(B)), (vs, _, _) =>
      Some(Is(if (vs(0) == true) 1 else 2))),
    Op("CASE x WHEN y THEN 1 ELSE 0", o => s"CASE ${o(0)} WHEN ${o(1)} THEN 1 ELSE 0 END", Seq(Seq(I, I), Seq(D, D),
      Seq(S, S)), (vs, _, _) => compare(vs(0), vs(1)).map(c => Is(if (c.contains(0)) 1 else 0))))

  /** A comparison's truth: `test` of an order, NULL where there is none. */
  private def holds(c: Option[Int], test: Int => Boolean): Any = c.map(x => test(x): Any).orNull

  // ---------------------------------------------------------------------------
  // The references
  // ---------------------------------------------------------------------------

  private def and(a: Any, b: Any): Any =
    if (a == false || b == false) false else if (a == null || b == null) null else true
  private def or(a: Any, b: Any): Any =
    if (a == true || b == true) true else if (a == null || b == null) null else false
  private def not(a: Any): Any = if (a == null) null else !a.asInstanceOf[Boolean]

  /** A comparison's reference: `test` of the order of the two values,
    * NULL where one is NULL. */
  private def compared(test: Int => Boolean): Ref = (vs, kinds, _) =>
    if (Unordered(kinds.toSet)) None else compare(vs(0), vs(1)).map(c => Is(holds(c, test)))

  /** The pairs of kinds no order written here reaches: a BIGINT beside a
    * DOUBLE, a DOUBLE or FLOAT beside a DECIMAL (finding T1 of
    * plans/testing/16, held for the user: the float is read as a decimal and
    * NaN fails, even beside a NULL), a decimal literal beside a DOUBLE. */
  private val Unordered: Set[Set[Kind]] = Set(Set(L, D), Set(D, D5), Set(F, D38), Set(D, DecimalLiteral))

  /** The order of two values as the docs give it, for the pairs whose order
    * is cheap to write: Some(None) where one is NULL, None where this has no
    * reference for the pair (a BIGINT or a FLOAT beside a DOUBLE, a DOUBLE
    * beside a DECIMAL). Integers and decimals by exact value; a FLOAT or
    * DOUBLE beside one of its own or a FLOAT or an INT, which a DOUBLE holds
    * exactly, as doubles, NaN above every other value and equal to itself,
    * `-0.0` equal to `0.0`; text by UTF-16 code unit; FALSE before TRUE;
    * dates and instants in time; bytes as unsigned bytes, a prefix first. */
  def compare(a: Any, b: Any): Option[Option[Int]] = (a, b) match {
    case (null, _) | (_, null) => Some(None)
    case (x: Number, y: Number) if exact(x) && exact(y) => Some(Some(Integer.signum(decimal(x).compareTo(decimal(y)))))
    case (x: Number, y: Number) if doubleExact(x) && doubleExact(y) =>
      val (p, q) = (x.doubleValue, y.doubleValue)
      Some(Some(if (p.isNaN && q.isNaN) 0 else if (p.isNaN) 1 else if (q.isNaN) -1 else java.lang.Double.compare(p + 0.0, q + 0.0)))
    case (_: Number, _: Number) => None
    case (x: String, y: String) => Some(Some(Integer.signum(x.compareTo(y))))
    case (x: java.lang.Boolean, y: java.lang.Boolean) => Some(Some(java.lang.Boolean.compare(x, y)))
    case (x: java.time.LocalDate, y: java.time.LocalDate) => Some(Some(Integer.signum(x.compareTo(y))))
    case (x: java.time.Instant, y: java.time.Instant) => Some(Some(Integer.signum(x.compareTo(y))))
    case (x: Array[Byte], y: Array[Byte]) => Some(Some(Integer.signum(java.util.Arrays.compareUnsigned(x, y))))
    case _ => None
  }

  private def exact(n: Number): Boolean = n match {
    case _: java.lang.Integer | _: java.lang.Long | _: JBigDecimal | _: BigInteger | _: Written => true
    case _ => false
  }

  /** A number a DOUBLE holds exactly: an INT, a FLOAT or a DOUBLE. */
  private def doubleExact(n: Number): Boolean = n match {
    case _: java.lang.Integer | _: java.lang.Float | _: java.lang.Double => true
    case _ => false
  }

  private def decimal(n: Number): JBigDecimal = n match {
    case d: JBigDecimal => d
    case w: Written => w.exact
    case b: BigInteger => new JBigDecimal(b)
    case other => JBigDecimal.valueOf(other.longValue)
  }

  /** Arithmetic's reference under the result type the plan declares: an
    * INT or BIGINT exactly, an overflow a failure, a quotient truncated
    * toward zero, a remainder of the dividend's sign; a DECIMAL exactly at
    * its scale, half up, past its integer digits a failure; a FLOAT or
    * DOUBLE in IEEE arithmetic. Division and `%` by zero are NULL for
    * every type (plans/robustness and the third audit's decision 1). */
  private def arithmetic(op: String): Ref = (vs, _, t) => {
    val (a, b) = (vs(0), vs(1))
    if (a == null || b == null) Some(Is(null))
    else (a, b, t) match {
      case (x: Number, y: Number, DataType.IntType | DataType.LongType) if exact(x) && exact(y) =>
        val (p, q) = (decimal(x).toBigIntegerExact, decimal(y).toBigIntegerExact)
        if ((op == "/" || op == "%") && q.signum == 0) Some(Is(null))
        else {
          val r = op match {
            case "+" => p.add(q)
            case "-" => p.subtract(q)
            case "*" => p.multiply(q)
            case "/" => p.divide(q)
            case _ => p.remainder(q)
          }
          val (lo, hi) = if (t == DataType.IntType) (Int.MinValue.toLong, Int.MaxValue.toLong) else (Long.MinValue, Long.MaxValue)
          if (r.compareTo(BigInteger.valueOf(lo)) < 0 || r.compareTo(BigInteger.valueOf(hi)) > 0) Some(Fails("Integer overflow"))
          else Some(Is(if (t == DataType.IntType) r.intValue else r.longValue))
        }
      case (x: Number, y: Number, d: DataType.DecimalType) if exact(x) && exact(y) =>
        val (p, q) = (decimal(x), decimal(y))
        if ((op == "/" || op == "%") && q.signum == 0) Some(Is(null))
        else {
          val r = op match {
            case "+" => p.add(q)
            case "-" => p.subtract(q)
            case "*" => p.multiply(q)
            case "/" => p.divide(q, d.scale, RoundingMode.HALF_UP)
            case _ => p.remainder(q)
          }
          val fitted = r.setScale(d.scale, RoundingMode.HALF_UP)
          if (fitted.precision - fitted.scale > d.precision - d.scale && fitted.signum != 0) Some(Fails("Decimal overflow"))
          else Some(Is(fitted))
        }
      case (x: Number, y: Number, DataType.FloatType) if !exact(x) || !exact(y) =>
        val (p, q) = (x.floatValue, y.floatValue)
        if ((op == "/" || op == "%") && q == 0.0f) Some(Is(null))
        else Some(Is(op match {
          case "+" => p + q
          case "-" => p - q
          case "*" => p * q
          case "/" => p / q
          case _ => p % q
        }))
      case (x: Number, y: Number, DataType.DoubleType) =>
        val (p, q) = (x.doubleValue, y.doubleValue)
        if ((op == "/" || op == "%") && q == 0.0) Some(Is(null))
        else Some(Is(op match {
          case "+" => p + q
          case "-" => p - q
          case "*" => p * q
          case "/" => p / q
          case _ => p % q
        }))
      case _ => None
    }
  }

  /** `text LIKE pattern` by its definition: `%` any run of characters, `_`
    * one character (a code point), every other character itself. */
  def like(text: String, pattern: String): Boolean = {
    val t = text.codePoints.toArray
    val p = pattern.codePoints.toArray
    // matches(i)(j): t from i matches p from j.
    val memo = scala.collection.mutable.HashMap.empty[(Int, Int), Boolean]
    def go(i: Int, j: Int): Boolean = memo.getOrElseUpdate((i, j),
      if (j == p.length) i == t.length
      else if (p(j) == '%') go(i, j + 1) || (i < t.length && go(i + 1, j))
      else i < t.length && (p(j) == '_' || p(j) == t(i)) && go(i + 1, j + 1))
    go(0, 0)
  }

  // ---------------------------------------------------------------------------
  // The table
  // ---------------------------------------------------------------------------

  /** The literal of `o`'s value as a query writes one of its type, or None
    * where none writes it (a BINARY). */
  private def literalOf(o: Operand): Option[String] = o.kind match {
    case Column(t) =>
      try Some(PlanSql.expression(LitExpr(o.value, t), _ => "x"))
      catch { case _: PlanSql.UnprintablePlanException => None }
    case _ => Some(o.shown)
  }

  private val Widths = Seq(30, 16, 16, 34, 34)

  /** One form's answer: the form, its outcome, and the type the bound
    * expression declares, where it bound. */
  private final case class Answer(form: String, outcome: Outcome, resultType: Option[DataType], sql: String)

  /** One cell: its operands, and each form's answer. */
  private final case class Cell(operands: Seq[Operand], answers: Seq[Answer])

  /** Every cell of `op` over the kinds `kinds`, each form evaluated. A
    * cell is named by the positions of its operands' values among their
    * kinds', so a NaN, which is no NaN's equal, still finds its cell. */
  private def cells(op: Op, kinds: Seq[Kind]): Seq[Cell] = {
    val names = Seq("x", "y").take(kinds.length)
    val values = kinds.indices.map(i => op.operands(kinds(i), i))
    val positions: IndexedSeq[Seq[Int]] =
      values.foldLeft(Seq(Seq.empty[Int]))((acc, vs) => for (a <- acc; v <- vs.indices) yield a :+ v).toIndexedSeq
    def operandsAt(k: Int): Seq[Operand] = positions(k).zipWithIndex.map { case (v, i) => values(i)(v) }
    val columnAt = kinds.indices.filter(i => kinds(i).isInstanceOf[Column])
    // A form: which operands are columns; the rest are written as literals.
    val forms: Seq[(String, Set[Int])] =
      if (columnAt.isEmpty) Seq("literals" -> Set.empty[Int])
      else if (columnAt.length == kinds.length && kinds.length == 2)
        Seq("columns" -> Set(0, 1), "column, literal" -> Set(0), "literal, column" -> Set(1))
      else if (columnAt.length == kinds.length && kinds.length == 1) Seq("column" -> Set(0), "literal" -> Set.empty[Int])
      else Seq("as written" -> columnAt.toSet)
    val byForm: Seq[Map[Int, Answer]] = forms.map { case (form, cols) =>
      val types = cols.toSeq.sorted.map(i => names(i) -> (kinds(i) match { case Column(t) => t; case _ => DataType.IntType }))
      // Group the cells by the operands written as literals: one bind each,
      // evaluated over a batch of every value of the columns.
      val groups = positions.indices.groupBy(k => kinds.indices.filterNot(cols).map(i => positions(k)(i)))
      groups.toSeq.flatMap { case (_, ks) =>
        val first = operandsAt(ks.head)
        val written = kinds.indices.map(i => if (cols(i)) Some(names(i)) else literalOf(first(i)))
        if (written.exists(_.isEmpty)) Seq.empty
        else {
          val sql = s"SELECT ${op.sql(written.map(_.get))} AS v FROM t"
          val columns = if (types.isEmpty) Seq("x" -> DataType.IntType) else types
          val batchRows = ks.map { k =>
            val g = operandsAt(k)
            if (types.isEmpty) Seq(null) else cols.toSeq.sorted.map(i => g(i).value)
          }
          bindExpr(sql, columns) match {
            case Left(e) => ks.map(_ -> Answer(form, BindError(e), None, sql))
            case Right(e) =>
              val outcomes = acrossABatch(e, columns, batchRows, batchRows.map(evaluate(e, columns, _)))
              ks.zip(outcomes.map(o => Answer(form, o, Some(e.dataType), sql)))
          }
        }
      }.toMap
    }
    positions.indices.map(k => Cell(operandsAt(k), byForm.flatMap(_.get(k))))
  }

  /** What [[generate]] counted: the answers a reference held, and the lines
    * of the cells none did, which a person reads. */
  final case class Counts(referenced: Int, unreferenced: Int, unreferencedLines: Vector[String])

  @volatile private var lastCounts: Counts = Counts(0, 0, Vector.empty)

  /** The counts of the last [[generate]]. */
  def counts: Counts = lastCounts

  def generate(): Generated = {
    val lines = Vector.newBuilder[String]
    val raised = Vector.newBuilder[Raised]
    val diverged = Vector.newBuilder[String]
    val unreferencedLines = Vector.newBuilder[String]
    var referenced, unreferenced = 0
    for (op <- Ops; kinds <- op.kinds; cell <- cells(op, kinds)) {
      val shownOperands = cell.operands.map(_.shown)
      val fields = Seq(op.heading) ++ kinds.map(_.label).padTo(2, "") ++ shownOperands.padTo(2, "")
      // One answer where every form gives it; each form's otherwise, as the
      // binder types a literal by what it is written beside.
      val text =
        if (cell.answers.isEmpty) "no form writes it"
        else if (cell.answers.map(a => show(a.outcome)).distinct.length == 1) show(cell.answers.head.outcome)
        else cell.answers.map(a => s"${a.form}: ${show(a.outcome)}").mkString("; ")
      val l = (fields.zipAll(Widths, "", 0).map { case (f, w) => f.padTo(w, ' ') + " " }.mkString + "-> " + text)
      lines += l
      cell.answers.foreach { a =>
        raised ++= Semantics.raised(a.sql, Seq(a.outcome))
        if (a.outcome.isInstanceOf[Diverged]) diverged += s"$l: the paths disagree in the form ${a.form}"
      }
      // Over two operands of one type the forms are one answer: a literal
      // of that type beside a column of it binds as the column would. Of two
      // types, a literal may be read as the type it is written beside (a
      // DECIMAL constant beside a FLOAT compares as a DOUBLE, a column as a
      // DECIMAL), so each form's answer is shown and none required of it.
      // The literal of a DECIMAL is the decimal its digits say, so the forms'
      // declared types may differ, and their values may not.
      if (kinds.distinct.length == 1 && cell.answers.exists(a => !agrees(cell.answers.head.outcome, a.outcome)))
        diverged += s"$l: the forms of one type answer apart"
      var held = false
      cell.answers.foreach { a =>
        for (t <- a.resultType if !a.outcome.isInstanceOf[Diverged]; e <- op.ref(cell.operands.map(_.value), kinds, t)) {
          held = true
          val ok = (e, a.outcome) match {
            case (Is(w), Value(_, v)) => showValue(w, t) == showValue(v, t)
            case (Fails(start), RunError(err)) => message(err).startsWith(start)
            case _ => false
          }
          if (!ok) diverged += s"$l: in the form ${a.form} the reference gives ${showExpected(e, t)}"
        }
      }
      if (held) referenced += 1
      else if (cell.answers.exists(_.resultType.isDefined)) { unreferenced += 1; unreferencedLines += l }
    }
    lastCounts = Counts(referenced, unreferenced, unreferencedLines.result())
    Generated(header(File, About) ++ lines.result(), raised.result(), diverged.result())
  }

  /** Whether two forms' outcomes are one answer: equal values, or both
    * failing alike. A decimal's type follows its literal's written digits,
    * so two forms may keep a quotient or a product to two scales: they are
    * one answer within a unit of the fewer digits' last place. */
  private def agrees(a: Outcome, b: Outcome): Boolean = (a, b) match {
    case (Value(_, x: JBigDecimal), Value(_, y: JBigDecimal)) =>
      val scale = math.min(x.scale, y.scale)
      x.subtract(y).abs.compareTo(JBigDecimal.ONE.movePointLeft(scale)) <= 0
    case (Value(s, x), Value(t, y)) => showValue(x, s) == showValue(y, t)
    case (RunError(_), RunError(_)) | (BindError(_), BindError(_)) => true
    case _ => false
  }

  private def showExpected(e: Expected, t: DataType): String = e match {
    case Is(v) => s"${DataType.sqlName(t)} ${showValue(v, t)}"
    case Fails(m) => s"a failure, $m"
  }

  private val About = Seq(
    "The operators' value table: = < + - * / % || AND OR NOT, IS NULL, IN, BETWEEN, LIKE and CASE, each over pairs of",
    "operand kinds the coercion tables admit (comparisons.txt, arithmetic.txt), over the cross product of their edge",
    "values (casts.txt's, a STRING's cut to ten texts and LIKE's patterns to fifteen). A line is an operator, its",
    "operands' kinds and values, and the cell: the result's type and value as an slt exact column prints it, or the",
    "error. Where both operands are columns of a type, the operator is written three ways (two columns, a column and",
    "a literal of the other's value, a literal and a column), each run on the row path and the vector path, on one",
    "row and over every value of the kind at once; the cell is their one answer, or each form's where the binder",
    "types a literal otherwise beside the other operand. Where a reference outside the engine's kernels is cheap the test",
    "holds the cell to it: exact integer and decimal arithmetic, IEEE arithmetic, a total order written in the test,",
    "three-valued logic, a LIKE matcher; the rest (a BIGINT or FLOAT beside a DOUBLE, a DOUBLE or FLOAT beside a",
    "DECIMAL, a text literal) is read by a person (plans/testing/29, W2).")
}

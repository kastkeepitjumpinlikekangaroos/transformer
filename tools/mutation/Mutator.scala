package com.transformer.tools.mutation

import scala.collection.mutable

/** One mutant of a source: the text from `start` to `end` (offsets, the end
  * exclusive) becomes `replacement`. `line` and `column` count from 1 and
  * place the start. `operator` names the row of [[Mutator.Operators]]. */
final case class Site(
    operator: String,
    start: Int,
    end: Int,
    original: String,
    replacement: String,
    line: Int,
    column: Int) {

  def applyTo(src: String): String = src.substring(0, start) + replacement + src.substring(end)

  /** The site in one line: where it is, the operator and the change. */
  def describe: String = s"$line:$column $operator ${Site.shown(original)} -> ${Site.shown(replacement)}"
}

object Site {
  /** A site's text on one line, its whitespace runs as one space. */
  def shown(text: String): String = text.trim.replaceAll("\\s+", " ")
}

/** Lists every site of each mutation operator in a Scala source, from the
  * tokens of [[Lexer]], so that nothing inside a string, a character literal or
  * a comment ever changes. Nothing inside `[...]` changes either (in Scala that
  * is always a type), nor an annotation's arguments, nor an import.
  *
  * | operator   | mutation |
  * |------------|----------|
  * | relational | `<` and `<=`, `>` and `>=`, `==` and `!=` swapped |
  * | logical    | `&&` and `||` swapped; a prefix `!` dropped |
  * | arithmetic | binary `+` and `-`, `*` and `/` swapped (not a `+` beside a string literal); `+ 1` to `+ 0`, `- 1` to `- 0`, likewise after `+=` and `-=` |
  * | constant   | `0` and `1` swapped (`L` kept), `true` and `false` swapped |
  * | extremum   | `math.max` and `math.min` swapped, `Math`'s too |
  * | checked    | `Math.addExact(a, b)` to `(a + b)`, and each other `*Exact` to its plain operation |
  * | statement  | a call that is a statement of its own line deleted |
  * | refusal    | a `throw` that is the body of an `if` with no `else` to `()` |
  * | shift      | `<<` to `>>`, `>>` to `>>>`, `>>>` to `>>`; a shift's amount, a number or a name, one more |
  * | bitwise    | `&` and `|` swapped, `^` to `|`; a mask, a number beside one of them, its highest bit cleared |
  * | index      | a lone name in parentheses after a name (`a(i)`), and a loop's bound (a `while` header's `<` or `>`, an `until` or `to`), `+ 1` and `- 1` |
  * | argument   | two adjacent arguments of one kind (names, or literals of one kind) swapped, in a call on one line |
  * | copy       | an `arraycopy`'s offsets and length, a `copyOfRange`'s bounds and a `copyOf`'s length, `+ 1` and `- 1` |
  *
  * An operator is binary only with an operand on each side, the left one on
  * its own line: a `-` that starts a line starts a new statement in Scala 2.
  */
object Mutator {
  val Operators: Vector[String] =
    Vector("relational", "logical", "arithmetic", "constant", "extremum", "checked", "statement", "refusal", "shift",
      "bitwise", "index", "argument", "copy")

  private val Relational = Map("<" -> "<=", "<=" -> "<", ">" -> ">=", ">=" -> ">", "==" -> "!=", "!=" -> "==")
  private val Logical = Map("&&" -> "||", "||" -> "&&")
  private val Arithmetic = Map("+" -> "-", "-" -> "+", "*" -> "/", "/" -> "*")
  private val Constants = Map(
    "0" -> "1", "1" -> "0", "0L" -> "1L", "1L" -> "0L", "0l" -> "1l", "1l" -> "0l",
    "true" -> "false", "false" -> "true")
  private val Ones = Set("1", "1L", "1l")
  private val Shifts = Map("<<" -> ">>", ">>" -> ">>>", ">>>" -> ">>")
  private val Bitwise = Map("&" -> "|", "|" -> "&", "^" -> "|")
  /** The arguments each copy method takes a number at: its position, from 0. */
  private val Copies = Map("arraycopy" -> Seq(1, 3, 4), "copyOfRange" -> Seq(1, 2), "copyOf" -> Seq(1))

  /** Each checked method of `java.lang.Math`, with its arity, to its plain
    * operation's text over its arguments' text. */
  private val Checked: Map[String, (Int, Seq[String] => String)] = Map(
    "addExact" -> ((2, a => s"(${a(0)} + ${a(1)})")),
    "subtractExact" -> ((2, a => s"(${a(0)} - ${a(1)})")),
    "multiplyExact" -> ((2, a => s"(${a(0)} * ${a(1)})")),
    "divideExact" -> ((2, a => s"(${a(0)} / ${a(1)})")),
    "negateExact" -> ((1, a => s"(-(${a(0)}))")),
    "incrementExact" -> ((1, a => s"(${a(0)} + 1)")),
    "decrementExact" -> ((1, a => s"(${a(0)} - 1)")),
    "toIntExact" -> ((1, a => s"(${a(0)}).toInt")),
    "absExact" -> ((1, a => s"math.abs(${a(0)})")))

  /** Reserved words that can be an operand, or start one. */
  private val ValueWords = Set("this", "super", "null", "true", "false")
  private val OperandStartWords = ValueWords ++ Set("new", "if", "try")
  private val HeaderWords = Set("if", "while", "for")

  /** Words after which a line goes on to the next: a statement on that next
    * line is the body of what they open, not a statement of the block. */
  private val OpeningWords =
    Set("if", "else", "while", "for", "do", "try", "finally", "yield", "return", "throw", "new", "with",
      "extends", "match", "catch", "case", "val", "var", "def", "lazy", "implicit")

  def sites(src: String): Vector[Site] = new Sites(src).all()

  private final class Sites(src: String) {
    private val code: Vector[Token] = Lexer.tokens(src).filter(_.kind != Token.Comment)
    private val n = code.length
    private val firstOnLine: Map[Int, Int] = code.indices.groupBy(code(_).line).map { case (l, is) => l -> is.min }
    private val lastOnLine: Map[Int, Int] = code.indices.groupBy(code(_).line).map { case (l, is) => l -> is.max }
    private val matching: Array[Int] = matchDelimiters()
    private val skipped: Array[Boolean] = skippedTokens()

    private def tok(i: Int): Option[Token] = if (i >= 0 && i < n) Some(code(i)) else None
    private def isDelim(i: Int, text: String): Boolean = tok(i).exists(_.is(Token.Delimiter, text))
    private def isIdent(i: Int, text: String): Boolean = tok(i).exists(_.is(Token.Ident, text))
    private def isWord(t: Token): Boolean = t.kind == Token.Ident && Token.ReservedWords(t.text)

    private def column(offset: Int): Int = offset - src.lastIndexOf('\n', offset - 1)
    private def indent(line: Int): Int = {
      val first = firstOnLine(line)
      column(code(first).start)
    }
    private def site(operator: String, from: Int, to: Int, replacement: String): Site = {
      val start = code(from).start
      val end = code(to).end
      Site(operator, start, end, src.substring(start, end), replacement, code(from).line, column(start))
    }

    def all(): Vector[Site] = {
      val out = Vector.newBuilder[Site]
      var i = 0
      while (i < n) {
        if (!skipped(i)) out ++= at(i)
        i += 1
      }
      out.result().sortBy(s => (s.start, Operators.indexOf(s.operator)))
    }

    /** Every site that starts at token `i`. */
    private def at(i: Int): Seq[Site] = {
      val t = code(i)
      val found = mutable.ArrayBuffer.empty[Site]
      t.kind match {
        case Token.Operator =>
          if (Relational.contains(t.text) && binary(i)) found += site("relational", i, i, Relational(t.text))
          if (Logical.contains(t.text) && binary(i)) found += site("logical", i, i, Logical(t.text))
          if (t.text == "!" && prefix(i)) found += site("logical", i, i, "")
          if (Arithmetic.contains(t.text) && binary(i) && !besideString(i))
            found += site("arithmetic", i, i, Arithmetic(t.text))
          if (Shifts.contains(t.text) && binary(i)) {
            found += site("shift", i, i, Shifts(t.text))
            found ++= shiftAmount(i)
          }
          if (Bitwise.contains(t.text) && binary(i) && !inPattern(i)) {
            found += site("bitwise", i, i, Bitwise(t.text))
            found ++= mask(i - 1) ++ mask(i + 1)
          }
        case Token.IntLit if Constants.contains(t.text) =>
          if (Ones(t.text) && offByOne(i)) found += site("arithmetic", i, i, Constants(t.text))
          else found += site("constant", i, i, Constants(t.text))
        case Token.Ident =>
          if (t.text == "true" || t.text == "false") found += site("constant", i, i, Constants(t.text))
          if ((t.text == "max" || t.text == "min") && isDelim(i - 1, ".") && isDelim(i + 1, "(") &&
            (isIdent(i - 2, "math") || isIdent(i - 2, "Math")))
            found += site("extremum", i, i, if (t.text == "max") "min" else "max")
          if (t.text == "Math" && !isDelim(i - 1, ".") && isDelim(i + 1, ".")) found ++= checked(i)
          if (t.text == "throw") found ++= refusal(i)
          if (firstOnLine(t.line) == i) found ++= statement(i)
          if ((t.text == "until" || t.text == "to") && operandBefore(i)) found ++= bound(i + 1)
          if (Copies.contains(t.text) && isDelim(i - 1, ".") && isDelim(i + 1, "(")) found ++= copy(i)
        case Token.Delimiter if t.text == "(" =>
          found ++= index(i) ++ argument(i)
          if (isIdent(i - 1, "while")) found ++= loopBound(i)
        case Token.Backquoted =>
          if (firstOnLine(t.line) == i) found ++= statement(i)
        case _ =>
      }
      found.toSeq
    }

    /** Whether token `j` ends an operand. The `)` of an `if`, `while` or
      * `for` header ends none: what follows it is a body. */
    private def endsOperand(j: Int): Boolean = tok(j).exists { t =>
      t.kind match {
        case Token.Ident => !Token.ReservedWords(t.text) || ValueWords(t.text)
        case Token.Backquoted | Token.IntLit | Token.FloatLit | Token.StringLit | Token.CharLit => true
        case Token.Delimiter =>
          t.text == "]" || t.text == ")" && !HeaderWords.exists(w => isIdent(matching(j) - 1, w))
        case _ => false
      }
    }

    private def startsOperand(t: Token): Boolean = t.kind match {
      case Token.Ident => !Token.ReservedWords(t.text) || OperandStartWords(t.text)
      case Token.Backquoted | Token.IntLit | Token.FloatLit | Token.StringLit | Token.CharLit => true
      case Token.Delimiter => t.text == "(" || t.text == "{"
      case Token.Operator => t.text == "!" || t.text == "-" || t.text == "+" || t.text == "~"
      case _ => false
    }

    /** An operand on each side, the left one on the operator's own line. */
    private def binary(i: Int): Boolean = operandBefore(i) && tok(i + 1).exists(startsOperand)

    /** A prefix operator: what comes before it ends no operand on its line. */
    private def prefix(i: Int): Boolean = !operandBefore(i) && tok(i + 1).exists(startsOperand)

    private def operandBefore(i: Int): Boolean = endsOperand(i - 1) && code(i - 1).line == code(i).line

    private def besideString(i: Int): Boolean =
      tok(i - 1).exists(_.kind == Token.StringLit) || tok(i + 1).exists(_.kind == Token.StringLit)

    /** A `1` that a binary `+` or `-` adds or takes away, or a `+=` or `-=`. */
    private def offByOne(i: Int): Boolean = tok(i - 1).exists { p =>
      (p.is(Token.Operator, "+") || p.is(Token.Operator, "-")) && binary(i - 1) && !besideString(i - 1) ||
      (p.is(Token.Operator, "+=") || p.is(Token.Operator, "-=")) && endsOperand(i - 2)
    }

    /** Whether the token at `i` is in a `case` line's pattern, before its
      * `=>`, where `|` joins alternatives. */
    private def inPattern(i: Int): Boolean = {
      val line = code(i).line
      isIdent(firstOnLine(line), "case") && (i + 1 to lastOnLine(line)).exists(isOperator(_, "=>"))
    }

    private def isOperator(i: Int, text: String): Boolean = tok(i).exists(_.is(Token.Operator, text))

    /** A shift's amount, the token after the shift at `i`: a number one
      * more, or a name with one added. */
    private def shiftAmount(i: Int): Seq[Site] = {
      val j = i + 1
      val continues = tok(j + 1).exists(t => t.is(Token.Delimiter, ".") || t.is(Token.Delimiter, "(") ||
        t.is(Token.Delimiter, "["))
      tok(j).toSeq.flatMap { t =>
        if (continues) Nil
        else if (t.kind == Token.IntLit) number(t.text).map(v => site("shift", j, j, literal(t.text, v + 1))).toSeq
        else if (t.kind == Token.Ident && !Token.ReservedWords(t.text)) Seq(site("shift", j, j, s"(${t.text} + 1)"))
        else Nil
      }
    }

    /** A mask beside a bitwise operator: a number other than 0 and 1 (the
      * constant operator's) with its highest set bit cleared. */
    private def mask(j: Int): Seq[Site] = tok(j).toSeq.flatMap { t =>
      if (t.kind != Token.IntLit || skipped(j)) Nil
      else number(t.text).filter(v => v > 1).map(v => site("bitwise", j, j, literal(t.text, v & ~java.lang.Long.highestOneBit(v)))).toSeq
    }

    /** An integer literal's value, decimal or hexadecimal, its `L` aside. */
    private def number(text: String): Option[Long] = {
      val digits = text.stripSuffix("L").stripSuffix("l").replace("_", "")
      if (digits.startsWith("0x") || digits.startsWith("0X")) Some(java.lang.Long.parseUnsignedLong(digits.drop(2), 16))
      else digits.toLongOption
    }

    /** `v` written as `like` is: in its radix, with its `L`. */
    private def literal(like: String, v: Long): String = {
      val suffix = if (like.endsWith("L") || like.endsWith("l")) like.takeRight(1) else ""
      val hex = like.startsWith("0x") || like.startsWith("0X")
      (if (hex) like.take(2) + java.lang.Long.toHexString(v).toUpperCase(java.util.Locale.ROOT) else v.toString) + suffix
    }

    /** A call's opening parenthesis at `open` right after a name that is
      * no reserved word nor a definition's (`def f(`). */
    private def callAt(open: Int): Boolean = tok(open - 1).exists { c =>
      (c.kind == Token.Ident && !Token.ReservedWords(c.text) || c.kind == Token.Backquoted) &&
        c.end == code(open).start && !isIdent(open - 2, "def") && !isIdent(open - 2, "case")
    }

    /** `a(i)`: a lone name in a call's parentheses after a name that starts
      * lower-case (not a constructor or a companion's `apply`), one more and
      * one less. */
    private def index(open: Int): Seq[Site] = {
      val j = open + 1
      val lone = matching(open) == open + 2 && tok(j).exists(t => t.kind == Token.Ident && !Token.ReservedWords(t.text))
      if (!lone || !callAt(open) || code(open - 1).text.headOption.exists(_.isUpper) || skipped(j)) Nil
      else Seq(site("index", j, j, s"${code(j).text} + 1"), site("index", j, j, s"${code(j).text} - 1"))
    }

    /** A simple bound from `j`: a dotted path of names, `n` or `a.length`,
      * as its first and last token, or None. */
    private def path(j: Int): Option[(Int, Int)] =
      if (!tok(j).exists(t => t.kind == Token.Ident && !Token.ReservedWords(t.text))) None
      else {
        var last = j
        while (isDelim(last + 1, ".") && tok(last + 2).exists(t => t.kind == Token.Ident && !Token.ReservedWords(t.text))) last += 2
        if (tok(last + 1).exists(t => t.is(Token.Delimiter, "(") || t.is(Token.Delimiter, "["))) None else Some((j, last))
      }

    /** A bound at `j`, one more and one less. */
    private def bound(j: Int): Seq[Site] = path(j).toSeq.flatMap { case (a, b) =>
      val text = src.substring(code(a).start, code(b).end)
      Seq(site("index", a, b, s"$text + 1"), site("index", a, b, s"$text - 1"))
    }

    /** A `while` header's comparisons whose right side is a simple bound:
      * `while (i < n)`, `while (i < a.length && ...)`. */
    private def loopBound(open: Int): Seq[Site] = {
      val close = matching(open)
      (open + 1 until close).flatMap { k =>
        val t = code(k)
        val relational = t.kind == Token.Operator && Set("<", "<=", ">", ">=")(t.text) && binary(k)
        if (!relational) Nil
        else path(k + 1).toSeq.flatMap { case (a, b) =>
          val ends = b + 1 == close || tok(b + 1).exists(n => n.is(Token.Operator, "&&") || n.is(Token.Operator, "||"))
          if (ends) bound(a) else Nil
        }
      }
    }

    /** Two adjacent arguments of a call on one line swapped, each a literal
      * or a dotted path of names, both of one kind (names, or literals of one
      * kind), their texts unequal. */
    private def argument(open: Int): Seq[Site] = {
      val close = matching(open)
      if (!callAt(open) || code(open).line != code(close).line) Nil
      else {
        val args = arguments(open, close)
        def kind(a: (Int, Int)): Option[String] = {
          val (from, to) = a
          if (from == to && Set[Token.Kind](Token.IntLit, Token.FloatLit, Token.StringLit, Token.CharLit)(code(from).kind))
            Some(code(from).kind.toString)
          else path(from).filter(_._2 == to).map(_ => "name")
        }
        args.indices.dropRight(1).flatMap { k =>
          val (a, b) = (args(k), args(k + 1))
          val (ta, tb) = (src.substring(code(a._1).start, code(a._2).end), src.substring(code(b._1).start, code(b._2).end))
          if (kind(a).isEmpty || kind(a) != kind(b) || ta == tb) Nil
          else Seq(site("argument", a._1, b._2, tb + src.substring(code(a._2).end, code(b._1).start) + ta))
        }
      }
    }

    /** `System.arraycopy`'s offsets and length, `Arrays.copyOfRange`'s
      * bounds, `Arrays.copyOf`'s length, each one more and one less, with
      * `i` at the method's name. */
    private def copy(i: Int): Seq[Site] = {
      val args = arguments(i + 1, matching(i + 1))
      Copies(code(i).text).filter(_ < args.size).flatMap { k =>
        val (from, to) = args(k)
        val text = src.substring(code(from).start, code(to).end)
        val operand = if (from == to) text else s"($text)"
        Seq(site("copy", from, to, s"$operand + 1"), site("copy", from, to, s"$operand - 1"))
      }
    }

    /** `Math.<name>Exact(args)`, with `i` at `Math`. */
    private def checked(i: Int): Seq[Site] = {
      val name = tok(i + 2).filter(_.kind == Token.Ident).map(_.text).getOrElse("")
      if (!Checked.contains(name) || !isDelim(i + 3, "(")) Nil
      else {
        val close = matching(i + 3)
        val args = arguments(i + 3, close)
        val (arity, plain) = Checked(name)
        if (args.length != arity) Nil
        else {
          val texts = args.map { case (a, b) => src.substring(code(a).start, code(b).end) }
          Seq(site("checked", i, close, plain(texts)))
        }
      }
    }

    /** The arguments between the parenthesis at `open` and its match at
      * `close`, each as its first and last token. */
    private def arguments(open: Int, close: Int): Vector[(Int, Int)] = {
      val out = Vector.newBuilder[(Int, Int)]
      var from = open + 1
      var i = open + 1
      while (i < close) {
        if (isDelim(i, ",")) { out += ((from, i - 1)); from = i + 1; i += 1 }
        else if (opens(i)) i = matching(i) + 1
        else i += 1
      }
      if (close > open + 1) out += ((from, close - 1))
      out.result()
    }

    private def opens(i: Int): Boolean = isDelim(i, "(") || isDelim(i, "[") || isDelim(i, "{")

    /** The last token of a simple expression from `i`: an optional `new`, a
      * dotted path, type arguments and argument lists, or -1 if there is none. */
    private def simpleExpressionEnd(from: Int): Int = {
      var i = if (isIdent(from, "new")) from + 1 else from
      if (!tok(i).exists(t => (t.kind == Token.Ident && !isWord(t)) || t.kind == Token.Backquoted) &&
        !isIdent(i, "this") && !isIdent(i, "super"))
        return -1
      var last = i
      i += 1
      var going = true
      while (going && i < n) {
        if (isDelim(i, ".") && tok(i + 1).exists(t => (t.kind == Token.Ident && !isWord(t)) || t.kind == Token.Backquoted)) {
          last = i + 1
          i += 2
        } else if ((isDelim(i, "(") || isDelim(i, "[") || isDelim(i, "{")) && code(i).line == code(last).line) {
          last = matching(i)
          i = last + 1
        } else going = false
      }
      last
    }

    /** `throw <expression>` as the body of an `if (...)` with no `else`, with
      * `i` at `throw`. */
    private def refusal(i: Int): Seq[Site] = {
      val headerEnd = i - 1
      val isIfBody = isDelim(headerEnd, ")") && isIdent(matching(headerEnd) - 1, "if")
      val end = simpleExpressionEnd(i + 1)
      if (!isIfBody || end < 0) Nil
      else {
        val after = tok(end + 1)
        val continues = after.exists(t =>
          t.is(Token.Ident, "else") || t.is(Token.Delimiter, ".") || t.kind == Token.Operator)
        if (continues) Nil else Seq(site("refusal", i, end, "()"))
      }
    }

    /** A call that is a statement of its own line, with `i` its first token:
      * a dotted path and at least one argument list, all on the line, and not
      * a value made by a bare constructor or `apply` (`Some(x)`). The line
      * before ends a statement of the same block or opens the block; the line
      * after does not continue this one. The last statement of a block is one
      * only where the block's value goes nowhere ([[unitBlock]]): elsewhere it
      * is the block's value, and deleting it would not compile. */
    private def statement(i: Int): Seq[Site] = {
      val line = code(i).line
      val t = code(i)
      if (isWord(t) && !isIdent(i, "this") && !isIdent(i, "super")) return Nil
      val end = simpleExpressionEnd(i)
      val hasArguments = end > i && (i to end).exists(j => isDelim(j, "(") || isDelim(j, "{"))
      if (end < 0 || !hasArguments || lastOnLine(line) != end || code(end).line != line) return Nil
      if (opens(i + 1) && t.text.headOption.exists(_.isUpper)) return Nil
      val after = tok(end + 1)
      if (after.exists(_.is(Token.Delimiter, "."))) return Nil
      val first = tok(i - 1).exists { p =>
        val opensBlock = (p.is(Token.Delimiter, "{") || p.is(Token.Operator, "=>")) && indent(p.line) < indent(line)
        val sibling = indent(statementLine(i - 1)) == indent(line) && endsStatement(p)
        opensBlock || sibling
      }
      val last = after.forall(a => a.is(Token.Delimiter, "}") || a.is(Token.Ident, "case"))
      if (first && (!last || unitBlock(end + 1))) Seq(site("statement", i, end, "")) else Nil
    }

    /** Whether the block that the `}` at `close` ends is a statement, so the
      * value of its last statement goes nowhere: the body of a `while` or a
      * `for`, of an `if` with no `else`, of a `finally`, of a `foreach`, or of
      * a method declared `: Unit`. */
    private def unitBlock(close: Int): Boolean = isDelim(close, "}") && {
      val b = matching(close) - 1
      tok(b).exists { p =>
        if (p.is(Token.Delimiter, ")")) {
          val header = matching(b) - 1
          isIdent(header, "while") || isIdent(header, "for") || isIdent(header, "if") && !isIdent(close + 1, "else")
        } else if (p.is(Token.Operator, "=")) isIdent(b - 1, "Unit") && tok(b - 2).exists(_.is(Token.Operator, ":"))
        else p.is(Token.Ident, "finally") || p.is(Token.Ident, "foreach")
      }
    }

    /** Whether a statement can end at `p`: no operator, comma, dot or opening
      * delimiter, and no word that goes on to the next line. */
    private def endsStatement(p: Token): Boolean = p.kind match {
      case Token.Operator => false
      case Token.Delimiter => p.text == ")" || p.text == "]" || p.text == "}" || p.text == ";"
      case Token.Ident => !OpeningWords(p.text)
      case _ => true
    }

    /** The line the statement that ends at token `j` starts on: a closing
      * delimiter's statement starts on its opening one's line. */
    private def statementLine(j: Int): Int = {
      var k = j
      while (k >= 0 && (isDelim(k, ")") || isDelim(k, "]") || isDelim(k, "}"))) k = matching(k)
      code(firstOnLine(code(k).line)).line
    }

    private def matchDelimiters(): Array[Int] = {
      val m = Array.fill(n)(-1)
      val stack = mutable.Stack.empty[Int]
      val pairs = Map(")" -> "(", "]" -> "[", "}" -> "{")
      var i = 0
      while (i < n) {
        val t = code(i)
        if (t.kind == Token.Delimiter && (t.text == "(" || t.text == "[" || t.text == "{")) stack.push(i)
        else if (t.kind == Token.Delimiter && pairs.contains(t.text)) {
          if (stack.isEmpty || code(stack.top).text != pairs(t.text))
            throw new IllegalArgumentException(s"line ${t.line}: an unmatched '${t.text}'")
          val open = stack.pop()
          m(open) = i
          m(i) = open
        }
        i += 1
      }
      if (stack.nonEmpty) throw new IllegalArgumentException(s"line ${code(stack.top).line}: an unclosed '${code(stack.top).text}'")
      m
    }

    /** Tokens no operator mutates: inside `[...]`, an annotation's arguments,
      * an import or package clause. */
    private def skippedTokens(): Array[Boolean] = {
      val s = Array.fill(n)(false)
      var i = 0
      while (i < n) {
        val t = code(i)
        if (t.is(Token.Delimiter, "[")) {
          (i to matching(i)).foreach(s(_) = true)
        } else if (t.is(Token.Operator, "@") && tok(i + 1).exists(_.kind == Token.Ident)) {
          var j = i + 1
          while (isDelim(j + 1, ".") && tok(j + 2).exists(_.kind == Token.Ident)) j += 2
          if (isDelim(j + 1, "(") && code(j + 1).line == t.line) (i to matching(j + 1)).foreach(s(_) = true)
        } else if ((t.is(Token.Ident, "import") || t.is(Token.Ident, "package")) && firstOnLine(t.line) == i) {
          (i to lastOnLine(t.line)).foreach(s(_) = true)
        }
        i += 1
      }
      s
    }
  }
}

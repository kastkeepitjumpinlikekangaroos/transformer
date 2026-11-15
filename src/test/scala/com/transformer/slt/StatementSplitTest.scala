package com.transformer.slt

import com.transformer.cli.SqlScript
import com.transformer.fuzz.{Props, Rng}
import net.sf.jsqlparser.parser.{CCJSqlParserConstants, CCJSqlParserUtil}
import org.junit.Assert._
import org.junit.Test

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

/** `transformer query` cuts a script into statements where the parser would
  * (plans/testing/32, W3; finding 5). `SqlScript.split` reads quotes, both
  * kinds of comment and `;` itself, ahead of JSqlParser, so a statement it
  * cuts wrongly reaches the engine as two, or two as one:
  *
  *   - every query of the slt corpora, 14,000 and more of every dialect the
  *     corpora hold, splits to itself;
  *   - two of them joined by a `;` (and white space or a comment) split to
  *     the two;
  *   - a query with a block comment, a line comment, a string or a quoted
  *     name holding `;`, `--`, a block comment's opening or a quote drawn
  *     into it splits where JSqlParser, reading the whole text, puts its
  *     statements: as many, each the statement JSqlParser reads there.
  *
  * The last two are drawn ([[Props]]), and scale with `-Dfuzz.seeds=N` /
  * `FUZZ_SEEDS=N`. */
class StatementSplitTest {
  import StatementSplitTest._

  /** Every query splits where JSqlParser's lexer finds a `;` outside its
    * quotes and comments with a token after it: most to themselves,
    * CockroachDB's `SET ...; SELECT ...` to its two. A query the lexer
    * cannot read (a quote left open) splits to itself. */
  @Test def everyQueryOfTheCorporaSplitsAsTheLexerReadsIt(): Unit = {
    var several = 0
    var unread = 0
    val wrong = queries.flatMap { case (where, sql) =>
      val s = SqlScript.split(sql)
      val pieces = s.all
      val shown = s"$where: ${pieces.map(p => (if (p.dot) "dot " else "") + quoteText(p.text)).mkString(" | ")}" +
        (if (s.open) " (open)" else "")
      lexerStatements(sql) match {
        case Some(statements) =>
          if (statements.size > 1) several += 1
          if (!s.open && pieces.forall(!_.dot) && pieces.map(p => withoutLeadingComments(p.text)) == statements) None
          else Some(s"$shown, where the lexer reads ${statements.map(quoteText).mkString(" | ")}")
        case None =>
          unread += 1
          if (pieces.size == 1 && !pieces.head.dot && pieces.head.text == expectedText(sql)) None else Some(shown)
      }
    }
    println(s"[split] ${queries.size} queries of ${scripts.size} scripts; $several of several statements, $unread the " +
      "lexer cannot read")
    assertTrue(s"${wrong.size} queries do not split as the lexer reads them:\n${wrong.take(20).mkString("\n")}",
      wrong.isEmpty)
  }

  @Test def fuzzTwoQueriesSplitToTheTwo(): Unit =
    Props.forAll[(String, String, String)]("split-two", rng => {
      val a = rng.oneOf(singles)
      val b = rng.oneOf(singles)
      // After a line comment a `;` would be the comment's: the separator starts a line.
      val seps = if (endsInLineComment(a)) Separators.filter(_.startsWith("\n")) else Separators
      (a, rng.oneOf(seps), b)
    }, _ => Iterator.empty, count = Props.seedCountOr(DefaultSeeds)) { case (a, sep, b) =>
      val text = a + sep + b
      // A comment between the two is the second's, ahead of its first word.
      val pieces = SqlScript.split(text).all.map(p => withoutLeadingComments(p.text))
      // Each is a statement the lexer reads alone, the one it is here.
      assertEquals(s"[split-two] ${quoteText(text)}", lexerStatements(a).get ++ lexerStatements(b).get, pieces)
    }

  @Test def fuzzWhatHidesASemicolonSplitsAsTheLexerReads(): Unit = {
    var read = 0
    var cases = 0
    Props.forAll[String]("split-hidden", drawHidden, _ => Iterator.empty, count = Props.seedCountOr(DefaultSeeds)) { text =>
      cases += 1
      lexerStatements(text).foreach { statements =>
        read += 1
        val pieces = SqlScript.split(text).all.map(p => withoutLeadingComments(p.text))
        assertEquals(s"[split-hidden] ${quoteText(text)}", statements, pieces)
      }
    }
    // Most drawn texts are read, so the comparison is made.
    assertTrue(s"only $read of $cases drawn texts are read by the lexer", read * 10 >= cases * 9)
  }
}

object StatementSplitTest {

  val DefaultSeeds = 2000

  /** Where the scripts are: the runfiles tree under Bazel. */
  private val Root: Path = Paths.get("src/test/slt")

  private lazy val ledger: Ledger = Ledger.load(Ledger.DefaultPath)

  /** Every script under [[Root]], by its path, parsed as its dialect reads it. */
  lazy val scripts: Vector[(String, Vector[Script.Record])] = {
    val walk = Files.walk(Root)
    val files =
      try walk.iterator.asScala.filter(_.toString.endsWith(".test")).toVector.sortBy(_.toString)
      finally walk.close()
    files.map { p =>
      val name = Root.relativize(p).toString.replace('\\', '/')
      val include: String => String = n => new String(Files.readAllBytes(p.getParent.resolve(n)), StandardCharsets.UTF_8)
      name -> Script.parse(name, new String(Files.readAllBytes(p), StandardCharsets.UTF_8), ledger,
        Dialect.forPath(name).format, include)
    }
  }

  /** Every query of every script, with where it is. */
  lazy val queries: Vector[(String, String)] = scripts.flatMap { case (name, records) =>
    records.collect { case q: Script.Query => s"$name:${q.line}" -> q.sql }
  }

  /** What a query is as a piece: its text without the white space around it
    * and a last `;`. */
  def expectedText(sql: String): String = {
    val t = sql.trim
    if (t.endsWith(";") && !endsInLineComment(t.dropRight(1))) t.dropRight(1).trim else t
  }

  /** Whether `sql`'s last line may hold a `--` comment outside quotes, so a
    * `;` after it would be the comment's. A `--` in a block comment or in a
    * quote opened on an earlier line counts too, which only puts the `;` on a
    * line of its own. */
  def endsInLineComment(sql: String): Boolean =
    topLevel(sql.linesIterator.toVector.lastOption.getOrElse("")).contains("--")

  /** `line`'s characters outside quotes, the quoted ones left out. */
  private def topLevel(line: String): String = {
    val sb = new StringBuilder
    var quote: Char = 0
    line.foreach { c =>
      if (quote != 0) { if (c == quote) quote = 0 }
      else if (c == '\'' || c == '"' || c == '`') quote = c
      else sb.append(c)
    }
    sb.toString
  }

  /** `text` from its first word: white space and comments ahead of it gone. */
  def withoutLeadingComments(text: String): String = {
    var t = text.trim
    var more = true
    while (more) {
      more = false
      if (t.startsWith("--")) { t = t.dropWhile(_ != '\n').trim; more = true }
      else if (t.startsWith("/*") && t.indexOf("*/") > 0) { t = t.substring(t.indexOf("*/") + 2).trim; more = true }
    }
    t
  }

  /** What may come between two statements. */
  val Separators: Vector[String] =
    Vector(";", "; ", " ;", ";\n", "\n;\n", ";\n\n", "; -- a comment\n", "\n; /* a; comment */ ", ";\t", "\n;")

  /** Text that holds `;`, `--`, a block comment's opening or a quote, for a
    * comment, a string or a quoted name to hide. */
  private val Hidden: Vector[String] =
    Vector(";", "--", "/*", "; --", "a;b", "'", "\"", "`", "-- ;", "/* ;", "*", "-", "/", ";;", "\\", "x--y;z/*w")

  /** A query with one of: a block comment, a line comment, a string or a
    * quoted name holding what would end or open something outside them,
    * drawn into it at a boundary between its words. */
  def drawHidden(rng: Rng): String = {
    val sql = rng.oneOf(queries)._2.trim.stripSuffix(";")
    val hidden = rng.oneOf(Hidden) + (if (rng.bool()) rng.oneOf(Hidden) else "")
    rng.between(0, 3) match {
      case 0 => at(rng, sql, s" /*${hidden.replace("*/", "* /")}*/ ")
      case 1 => at(rng, sql, s" --${hidden.replace("\n", " ")}\n")
      case _ =>
        // A select item ahead of the query's own: a string named by a quoted name.
        val item = s"'${hidden.replace("'", "''")}' AS \"${hidden.replace("\"", "\"\"")}\", "
        val m = """(?is)^(\s*SELECT\s+(?:DISTINCT\s+|ALL\s+)?)(.*)$""".r
        sql match {
          case m(head, rest) => head + item + rest
          case _ => at(rng, sql, s" /*${hidden.replace("*/", "* /")}*/ ")
        }
    }
  }

  /** `sql` with `insert` in place of a white space character outside quotes
    * and comments, or at its end. */
  private def at(rng: Rng, sql: String, insert: String): String = {
    val spaces = topLevelSpaces(sql)
    if (spaces.isEmpty) sql + insert
    else {
      val i = rng.oneOf(spaces)
      sql.substring(0, i) + insert + sql.substring(i + 1)
    }
  }

  /** The positions of white space in `sql` outside quotes and comments. */
  private def topLevelSpaces(sql: String): Vector[Int] = {
    val out = Vector.newBuilder[Int]
    var i = 0
    val n = sql.length
    while (i < n) {
      val c = sql.charAt(i)
      if (c == '\'' || c == '"' || c == '`') {
        i += 1
        var closed = false
        while (i < n && !closed) {
          if (sql.charAt(i) == c && i + 1 < n && sql.charAt(i + 1) == c) i += 2
          else if (sql.charAt(i) == c) { closed = true; i += 1 }
          else i += 1
        }
      } else if (sql.startsWith("--", i)) {
        while (i < n && sql.charAt(i) != '\n') i += 1
      } else if (sql.startsWith("/*", i)) {
        val close = sql.indexOf("*/", i + 2)
        i = if (close < 0) n else close + 2
      } else {
        if (c == ' ' || c == '\t' || c == '\n') out += i
        i += 1
      }
    }
    out.result()
  }

  /** The queries the lexer reads as one statement, which `q1; q2` joins. */
  lazy val singles: Vector[String] = queries.map(_._2).filter(q => lexerStatements(q).exists(_.size == 1))

  /** `text` cut where JSqlParser's lexer finds a `;` outside its quotes and
    * comments, each piece that holds a token from its first word, as the
    * engine's parser reads statements (`SqlParser`'s refusal of text after
    * one); None when the lexer cannot read `text`. */
  def lexerStatements(text: String): Option[Vector[String]] =
    try {
      val parser = CCJSqlParserUtil.newParser(text)
      val cuts = Vector.newBuilder[Int]
      val tokensBetween = Vector.newBuilder[Int]
      var since = 0
      var t = parser.getNextToken()
      while (t.kind != CCJSqlParserConstants.EOF) {
        if (t.kind == CCJSqlParserConstants.ST_SEMICOLON) {
          // The token's place, counted from 1 in UTF-16 units.
          val at = t.absoluteBegin - 1
          if (text.charAt(at) != ';') throw new IllegalStateException(s"a ';' token at $at")
          cuts += at
          tokensBetween += since
          since = 0
        } else since += 1
        t = parser.getNextToken()
      }
      tokensBetween += since
      val at = cuts.result()
      val bounds = (-1 +: at) :+ text.length
      val pieces = bounds.indices.dropRight(1).map(k => text.substring(bounds(k) + 1, bounds(k + 1))).toVector
      Some(pieces.zip(tokensBetween.result()).collect { case (p, n) if n > 0 => withoutLeadingComments(p) })
    } catch { case e: IllegalStateException => throw e; case NonFatal(_) => None }

  def quoteText(s: String): String = "'" + s.replace("\n", "\\n").replace("\t", "\\t") + "'"
}

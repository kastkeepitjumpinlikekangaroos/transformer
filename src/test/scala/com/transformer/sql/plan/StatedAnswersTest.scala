package com.transformer.sql.plan

import com.transformer.core.Catalog
import com.transformer.read.csv.CsvValues
import com.transformer.sql.exec.SqlEngine
import org.junit.Assert._
import org.junit.Test

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import scala.util.control.NonFatal

/** README's "SQL features" states an answer one way, on one line: the
  * expression in backticks, the word "gives", the answer in backticks, as
  * `` `ROUND(1.005, 2)` gives `1.01` `` (plans/testing/32, W6; decision 2
  * (a)). Each such pair is run here, the expression as a query's one column
  * (a `SELECT` or a `WITH` as it is written), over no table, and its one
  * value must print as the answer, as `transformer query --format csv`
  * prints it: a number's digits, `true` or `false`, a string as it is, and
  * `NULL` for NULL. A stated answer the engine gives otherwise is a defect of
  * the doc or of the engine.
  *
  * The convention is held both ways: a code span the word "gives" follows is
  * a pair whose answer is a code span on the same line, so an answer written
  * across a line break, or in words, does not go unchecked. */
class StatedAnswersTest {
  import StatedAnswersTest._

  @Test def everyStatedAnswerIsTheEnginesAnswer(): Unit = {
    val wrong = pairs.flatMap { p =>
      answer(p.expression) match {
        case Right(a) if a == p.answer => None
        case Right(a) => Some(s"line ${p.line}: `${p.expression}` gives `$a`, where README says `${p.answer}`")
        case Left(e) => Some(s"line ${p.line}: `${p.expression}` fails: $e")
      }
    }
    println(s"[stated answers] ${pairs.size} pairs in README's SQL features")
    assertTrue(s"${wrong.size} stated answers the engine does not give:\n${wrong.mkString("\n")}", wrong.isEmpty)
    // The pairs written when the convention came in (plans/testing/32): a
    // reflow that loses them fails here rather than checking fewer.
    assertTrue(s"only ${pairs.size} pairs", pairs.size >= MinPairs)
  }

  @Test def everyGivesAfterACodeSpanIsAPairOnOneLine(): Unit = {
    val loose = sqlFeatures.flatMap { case (n, line) =>
      val spans = codeSpans(line)
      val ends = spans.map(_._2)
      val paired = pairsOf(n, line).map(_.expression).toSet
      spans.filter { case (_, end, text) =>
        val rest = line.substring(end)
        GivesNext.findPrefixOf(rest).isDefined && !paired(text)
      }.map { case (_, _, text) => s"line $n: `$text` gives an answer that is no code span on its line" } ++
        // A span ending a line, and "gives" starting the next.
        (if (ends.lastOption.exists(e => line.substring(e).trim.isEmpty)) {
          val next = sqlFeatures.find(_._1 == n + 1).map(_._2.trim).getOrElse("")
          if (next.startsWith("gives ")) Vector(s"line $n: `${spans.last._3}` gives its answer on the next line")
          else Vector.empty
        } else Vector.empty)
    }
    assertTrue(loose.mkString("\n"), loose.isEmpty)
  }
}

object StatedAnswersTest {

  /** The pairs README held when the convention came in, 2026-11-15. */
  val MinPairs = 33

  final case class Pair(line: Int, expression: String, answer: String)

  /** README's "SQL features" section, line by line with its line numbers,
    * fenced blocks left out. */
  lazy val sqlFeatures: Vector[(Int, String)] = {
    val lines = new String(Files.readAllBytes(Paths.get("README.md")), StandardCharsets.UTF_8).split("\n", -1).toVector
    val start = lines.indexOf("## SQL features")
    require(start >= 0, "README has no '## SQL features'")
    val end = lines.indexWhere(_.startsWith("## "), start + 1)
    var fenced = false
    lines.zipWithIndex.slice(start + 1, end).flatMap { case (l, i) =>
      if (l.startsWith("```")) { fenced = !fenced; None }
      else if (fenced) None
      else Some((i + 1, l))
    }
  }

  lazy val pairs: Vector[Pair] = sqlFeatures.flatMap { case (n, l) => pairsOf(n, l) }

  /** " gives " and the backtick that opens the answer. */
  private val GivesNext = """\s+gives\b""".r

  /** The pairs on line `n`, `line`: a code span, " gives ", a code span. */
  def pairsOf(n: Int, line: String): Vector[Pair] = {
    val spans = codeSpans(line)
    spans.indices.dropRight(1).flatMap { i =>
      val (_, end, text) = spans(i)
      val (start, _, answer) = spans(i + 1)
      if (line.substring(end, start) == " gives ") Some(Pair(n, text, answer)) else None
    }.toVector
  }

  /** The code spans of `line`, each its start, its end and its text: a run of
    * backticks, then text up to a run of as many, a space at either end of a
    * longer run's text dropped, as Markdown reads them. */
  def codeSpans(line: String): Vector[(Int, Int, String)] = {
    val out = Vector.newBuilder[(Int, Int, String)]
    var i = 0
    while (i < line.length) {
      if (line.charAt(i) == '`') {
        var j = i
        while (j < line.length && line.charAt(j) == '`') j += 1
        val ticks = j - i
        var k = j
        var close = -1
        while (k < line.length && close < 0) {
          if (line.charAt(k) == '`') {
            var e = k
            while (e < line.length && line.charAt(e) == '`') e += 1
            if (e - k == ticks) close = k else k = e
          } else k += 1
        }
        if (close < 0) i = j
        else {
          val text = line.substring(j, close)
          out += ((i, close + ticks, if (ticks > 1) text.trim else text))
          i = close + ticks
        }
      } else i += 1
    }
    out.result()
  }

  /** What `expression` gives, as `transformer query --format csv` prints a
    * value, `NULL` for NULL; or why it gave none. */
  def answer(expression: String): Either[String, String] = {
    val sql = if (expression.matches("""(?is)\s*(SELECT|WITH)\b.*""")) expression else s"SELECT $expression"
    try {
      SqlEngine.init()
      val q = SqlEngine.execute(sql, new Catalog)
      try {
        val rows = q.batches.toVector.flatMap(b => (0 until b.numRows).map(r =>
          (0 until b.schema.length).map(c => if (b.column(c).isNull(r)) "NULL" else CsvValues.format(b.column(c), r))))
        rows match {
          case Vector(Seq(v)) => Right(v)
          case other => Left(s"${other.size} rows of ${other.headOption.fold(0)(_.size)} columns, not one value")
        }
      } finally q.close()
    } catch { case NonFatal(e) => Left(Option(e.getMessage).getOrElse(e.toString)) }
  }
}

package com.transformer.sql.plan

import com.transformer.core.DataType
import com.transformer.sql.plan.Semantics._

import java.math.{BigDecimal => JBigDecimal}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import java.util.Locale
import scala.util.control.NonFatal

/** Apache Calcite's operator checks as data (plans/testing/34, W4): a second
  * source, outside the engine, for the function sweep's cells.
  *
  * `calcite.txt` holds the checks of Calcite's `SqlOperatorTest`
  * (`testkit/src/main/java/org/apache/calcite/test/SqlOperatorTest.java` at the
  * commit its header names, Apache License 2.0) that a method on Calcite's
  * standard fixture writes with literal arguments: `checkScalar`,
  * `checkScalarExact`, `checkScalarApprox`, `checkString`, `checkBoolean` and
  * `checkNull`, each an expression, the type Calcite gives it and its value.
  * They were extracted once, offline, from the Java source read as text (a
  * script that never compiled or ran it), and kept where the expression
  * parses under the engine's grammar. A line is
  *
  * {{{
  *   <expression> TAB <Calcite's type> TAB <Calcite's value> TAB -> <the engine's answer> TAB <verdict> TAB <where>
  * }}}
  *
  * The engine's answer is `SELECT <expression> AS v` bound and run on both
  * evaluation paths, as the sweep shows a cell, a lowercase `like` written
  * upper-case (`Dialect.upperLikes`), which JSqlParser does not read under a
  * Turkish default locale; the verdict compares it with
  * Calcite's ([[verdict]]): `same`, the value and the type Calcite's; `same
  * value`, the value Calcite's in another type (a number with a point is a
  * DOUBLE here, Calcite's DECIMAL); `refused`, the engine does not bind it (a
  * function or a type it has not, mostly); `fails`, it fails on the value
  * where Calcite answers; and `differs`, another value, each a record held
  * for the user rather than settled by changing the engine. `where` cites the
  * check's line and test method. The table is regenerated from its own
  * expressions and Calcite's answers, so a change in the engine's answer
  * shows as a line of `semantics_tables_test`'s diff.
  */
object CalciteChecks {

  val File = "calcite.txt"

  /** One check: Calcite's expression, type and value, and where it is. */
  final case class Check(expression: String, calciteType: String, calciteValue: String, where: String)

  /** The checks a file's lines hold: every line but the header's. */
  def checks(lines: Seq[String]): Vector[Check] = lines.iterator.filterNot(l => l.startsWith("#") || l.isEmpty).map { l =>
    l.split("\t", -1) match {
      case Array(e, t, v, _, _, w) => Check(e, t, v, w)
      case _ => throw new IllegalArgumentException(s"$File: a line of other than six fields: $l")
    }
  }.toVector

  /** The engine's type for Calcite's type name, if it has one. */
  def engineType(calcite: String): Option[DataType] = {
    val t = calcite.replace(" NOT NULL", "").trim.toUpperCase(Locale.ROOT)
    val Decimal = """DECIMAL\((\d+), ?(\d+)\)""".r
    t match {
      case "INTEGER" => Some(DataType.IntType)
      case "BIGINT" => Some(DataType.LongType)
      case "DOUBLE" | "FLOAT" => Some(DataType.DoubleType)
      case "REAL" => Some(DataType.FloatType)
      case "BOOLEAN" => Some(DataType.BooleanType)
      case "DATE" => Some(DataType.DateType)
      case Decimal(p, s) => Some(DataType.DecimalType(p.toInt, s.toInt))
      case v if v.startsWith("VARCHAR") || v.startsWith("CHAR") => Some(DataType.StringType)
      case v if v.startsWith("TIMESTAMP(") && !v.contains("LOCAL") && !v.contains("ZONE") => Some(DataType.TimestampType)
      case _ => None
    }
  }

  private def number(s: String): Option[JBigDecimal] =
    try Some(new JBigDecimal(s.trim)) catch { case _: NumberFormatException => None }

  /** NaN and the infinities, as Calcite and Java write them. */
  private def special(s: String): Option[Double] = s.trim match {
    case "NaN" => Some(Double.NaN)
    case "Infinity" => Some(Double.PositiveInfinity)
    case "-Infinity" => Some(Double.NegativeInfinity)
    case _ => None
  }

  /** Whether the engine's value `v`, of type `t`, is Calcite's written value
    * `want` of Calcite's type `ct`: NULL as NULL; a boolean as TRUE or FALSE;
    * a number by value, a float within the `~d` Calcite allows or as the
    * double its text reads as; text exactly, or with a CHAR's padding
    * dropped; a date and a timestamp by their text. */
  def sameValue(want: String, ct: String, t: DataType, v: Any): Boolean = (want, v) match {
    case ("NULL", null) => true
    case (_, null) | ("NULL", _) => false
    case (w, b: java.lang.Boolean) => w.equalsIgnoreCase(b.toString)
    case (w, n: java.lang.Number) =>
      val (text, tolerance) = w.indexOf('~') match {
        case -1 => (w, None)
        case k => (w.substring(0, k), number(w.substring(k + 1)))
      }
      (number(text), n) match {
        case (None, d @ (_: java.lang.Double | _: java.lang.Float)) =>
          special(text).exists(x => (x.isNaN && d.doubleValue.isNaN) || x == d.doubleValue)
        case (Some(x), d @ (_: java.lang.Double | _: java.lang.Float)) =>
          val got = d.doubleValue
          tolerance match {
            case Some(eps) => math.abs(got - x.doubleValue) <= eps.doubleValue
            case None => got == x.doubleValue || (!got.isNaN && !got.isInfinite && new JBigDecimal(got).compareTo(x) == 0)
          }
        case (Some(x), other) =>
          val got = other match {
            case b: JBigDecimal => b
            case o => new JBigDecimal(o.toString)
          }
          tolerance match {
            case Some(eps) => got.subtract(x).abs.compareTo(eps) <= 0
            case None => got.compareTo(x) == 0
          }
        case _ => false
      }
    case (w, s: String) => s == w || (ct.toUpperCase(Locale.ROOT).startsWith("CHAR") && s == w.reverse.dropWhile(_ == ' ').reverse)
    case (w, d: java.time.LocalDate) => d.toString == w
    case (w, i: java.time.Instant) =>
      val l = java.time.LocalDateTime.ofInstant(i, java.time.ZoneOffset.UTC)
      val shown = l.toString.replace('T', ' ')
      shown == w || (if (l.getSecond == 0 && l.getNano == 0) shown + ":00" == w else false)
    case _ => false
  }

  /** The verdict of the engine's outcome `o` on a check. */
  def verdict(c: Check, o: Outcome): String = o match {
    case _: BindError => "refused"
    case _: RunError => "fails"
    case _: Diverged => "paths disagree"
    case Value(t, v) =>
      if (!sameValue(c.calciteValue, c.calciteType, t, v)) "differs"
      else if (c.calciteType == "(any)" || engineType(c.calciteType).contains(t)) "same"
      else "same value"
  }

  /** The engine's outcome on `expression`, as the sweep shows a cell. */
  def outcome(expression: String): (String, Outcome) = {
    // A lowercase LIKE upper-cased, which JSqlParser reads under any default
    // locale (Dialect.upperLikes): the table is one under every configuration.
    val sql = com.transformer.slt.Dialect.upperLikes(s"SELECT $expression AS v")
    val o = bindExpr(sql, Nil) match {
      case Left(e) => BindError(e)
      case Right(e) => evaluate(e, Nil, Nil)
    }
    (sql, o)
  }

  def generate(): Generated = generateFrom(checks(SemanticsTables.read(SemanticsTables.Dir, File)))

  /** The table for `cs`: the header, then a line a check. */
  def generateFrom(cs: Seq[Check]): Generated = {
    val raised = Vector.newBuilder[Raised]
    val diverged = Vector.newBuilder[String]
    val lines = cs.map { c =>
      val (sql, o) = outcome(c.expression)
      raised ++= Semantics.raised(sql, Seq(o))
      o match {
        case d: Diverged => diverged += s"${c.expression}: ${show(d)}"
        case _ => ()
      }
      Seq(c.expression, c.calciteType, c.calciteValue, s"-> ${show(o)}", verdict(c, o), c.where).mkString("\t")
    }
    val counts = lines.map(_.split("\t", -1)(4)).groupBy(identity).view.mapValues(_.size).toMap
    Generated((header(cs.size, counts) ++ lines).toVector, raised.result(), diverged.result())
  }

  /** The commit the checks were taken at. */
  val Commit = "c01f6b5519d4a906cf41bbe7843f5929662cf5fd"

  private def header(n: Int, counts: Map[String, Int]): Seq[String] = {
    val tally = Seq("same", "same value", "refused", "fails", "differs", "paths disagree")
      .filter(counts.contains).map(v => s"$v ${counts(v)}").mkString(", ")
    Seq(
      s"# $File: generated by //src/test/scala/com/transformer/sql/plan:semantics_tables_test, which fails on any",
      "# difference. Regenerate with",
      "#   bazel run //src/test/scala/com/transformer/sql/plan:semantics_tables -- --update",
      "# in the commit that changes a rule, and review the diff.",
      "#",
      "# Apache Calcite's operator checks (https://github.com/apache/calcite), as data: the checks of",
      s"# testkit/src/main/java/org/apache/calcite/test/SqlOperatorTest.java at tag calcite-1.42.0, commit $Commit,",
      "# that a test method on Calcite's standard fixture writes with literal arguments (checkScalar, checkScalarExact,",
      "# checkScalarApprox, checkString, checkBoolean, checkNull), each the expression, the type Calcite gives it and its",
      "# value (a float's `~d` the difference Calcite allows; checkNull's type `(any)`), extracted once from the source",
      "# read as text and kept where the expression parses under the engine's grammar and reads neither RAND nor the",
      "# clock. Licensed to the Apache Software",
      "# Foundation under the Apache License, Version 2.0; Calcite's LICENSE and NOTICE at that commit are in",
      "# src/test/semantics/calcite/. Then the engine's answer to SELECT <expression>, on the row path and the vector",
      "# path, and the verdict: same (Calcite's value and type), same value (its value, in the engine's type), refused,",
      "# fails (on the value, where Calcite answers), differs (another value, held for the user). The last field cites",
      "# the check's line and method.",
      s"# $n checks: $tally.",
      "")
  }

  /** An expression whose answer is no value of Calcite's to compare: RAND's
    * numbers, each engine's own, and the clock's. */
  private val Unstable = """(?i)\brand\s*\(|\bcurrent_(date|time|timestamp)\b|\blocaltime|\bnow\s*\(""".r

  /** Writes the table from a file of extracted checks (method, line, kind,
    * expression, type, value; tab-separated), keeping each whose expression
    * parses: how the file was made, once. */
  def main(args: Array[String]): Unit = {
    val from = Paths.get(args(0))
    val dir = Option(System.getenv("BUILD_WORKSPACE_DIRECTORY")).map(Paths.get(_).resolve(SemanticsTables.Dir))
      .getOrElse(SemanticsTables.Dir)
    val raw = new String(Files.readAllBytes(from), StandardCharsets.UTF_8).split("\n").toVector.filter(_.nonEmpty)
    var unparsed = 0
    var unstable = 0
    val cs = raw.flatMap { l =>
      val Array(method, line, _, e, t, v) = l.split("\t", -1)
      val parses =
        try { com.transformer.sql.parse.SqlParser.parse(s"SELECT $e AS v"); true }
        catch { case NonFatal(_) => false }
      if (!parses) { unparsed += 1; None }
      else if (Unstable.findFirstIn(e).isDefined) { unstable += 1; None }
      else Some(Check(e, t, v, s"SqlOperatorTest.java:$line $method"))
    }.distinctBy(c => (c.expression, c.calciteType, c.calciteValue))
    val g = generateFrom(cs)
    SemanticsTables.write(dir, File, g.lines)
    println(s"${raw.size} checks read, $unparsed whose expression does not parse and $unstable that read RAND or the " +
      s"clock left out, ${cs.size} written")
  }
}

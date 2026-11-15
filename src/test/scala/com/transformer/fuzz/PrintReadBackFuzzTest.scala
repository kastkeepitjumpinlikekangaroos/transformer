package com.transformer.fuzz

import com.transformer.cli.{OutputFormat, ResultPrinter}
import com.transformer.core._
import com.transformer.read.csv.{CsvOptions, CsvReader, CsvValues}
import org.jline.utils.WCWidth
import org.junit.Assert._
import org.junit.Test

import java.io.{ByteArrayOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import scala.collection.mutable

/** What `transformer query` prints, read back (plans/testing/32, W2;
  * finding 4). A `DataGen` table, some of its strings and column names
  * swapped for awkward text (quotes, delimiters, line breaks, a carriage
  * return alone, tabs, control characters, line and paragraph separators,
  * direction controls, wide and astral characters, a byte-order mark), is
  * printed in every format as the CLI prints it, from its batches over one to
  * three partitions:
  *
  *   - CSV and TSV, read back by the engine's own CSV reader with every
  *     column a STRING (the formats carry no types), give the column names,
  *     then each value's text as the CSV writer writes it, a NULL as NULL;
  *   - JSON and JSON Lines, read back by the engine's own JSON parser, give
  *     for each row an object of the column names in order, each value the
  *     table's: an integer and a decimal the number of its digits, a FLOAT or
  *     DOUBLE the number of its bits (NaN and the infinities as their
  *     names), a boolean itself, a string itself, any other value its text;
  *   - a table (every row, and at a drawn terminal width) and Markdown line
  *     up by display width, each row one line of as many cells as columns,
  *     and line mode a line a value; none of the three holds a control
  *     character, a line or paragraph separator or a direction control as it
  *     is (decision 1 (a)), each of which breaks a line or reorders the text
  *     around it on a terminal.
  *
  * Budgets are small and scale with `-Dfuzz.seeds=N` / `FUZZ_SEEDS=N` against
  * `print_read_back_fuzz_campaign`. */
class PrintReadBackFuzzTest {
  import PrintReadBackFuzzTest._

  @Test def fuzzPrintReadBack(): Unit =
    Props.forAll[PrintCase]("print-read-back", draw, shrink, count = Props.seedCountOr(DefaultSeeds))(check)

  /** Over the default block, each type has a value printed in every format,
    * and each kind of awkward text is in a value and in a name. */
  @Test def theDefaultBlockReachesEveryTypeAndEveryAwkwardText(): Unit = {
    val types = mutable.Map.empty[String, Int].withDefaultValue(0)
    val texts = mutable.Map.empty[String, Int].withDefaultValue(0)
    val names = mutable.Map.empty[String, Int].withDefaultValue(0)
    (0 until DefaultSeeds).foreach { s =>
      val c = draw(new Rng(Props.baseSeed + s))
      c.dataset.schema.fields.zipWithIndex.foreach { case (f, i) =>
        val cells = c.dataset.rows.map(_(i)).filter(_ != null)
        if (cells.nonEmpty) types(DataType.sqlName(f.dataType).takeWhile(_ != '(')) += 1
        cells.foreach { case s: String => Awkward.foreach { case (k, a) => if (s.contains(a)) texts(k) += 1 }; case _ => () }
        Awkward.foreach { case (k, a) => if (f.name.contains(a)) names(k) += 1 }
      }
    }
    val wanted = DataGen.ColumnTypes.map(t => DataType.sqlName(t).takeWhile(_ != '(')).distinct
    val short = wanted.filter(types(_) < MinCases) ++ Awkward.map(_._1).filter(texts(_) < MinCases).map("a value holding " + _) ++
      Awkward.map(_._1).filter(names(_) < 1).map("a name holding " + _)
    assertTrue(s"reached fewer than $MinCases times in the default block: ${short.mkString(", ")}\n" +
      s"types $types\ntexts $texts\nnames $names", short.isEmpty)
  }
}

object PrintReadBackFuzzTest {

  val DefaultSeeds = 300

  /** The fewest cases of the default block a type or an awkward text is in. */
  val MinCases = 10

  /** A table and how it is laid out: partitions, a batch's rows, and the
    * width of a terminal a table fits. */
  final case class PrintCase(dataset: DataGen.Dataset, partitions: Int, batchRows: Int, width: Int)

  private def cp(codePoints: Int*): String = TextPool.text(codePoints: _*)

  /** Awkward text, by kind: what a CSV or JSON writer must quote or escape,
    * and what a terminal shows otherwise than a printable character. */
  val Awkward: Seq[(String, String)] = Seq(
    "a quote" -> "\"", "a comma" -> ",", "a tab" -> "\t", "a line break" -> "\n", "a carriage return" -> "\r",
    "a vertical bar" -> "|", "a backslash" -> "\\", "BEL" -> cp(7), "NUL" -> cp(0), "NEL" -> cp(0x85),
    "U+2028" -> cp(0x2028), "U+2029" -> cp(0x2029), "U+202E" -> cp(0x202e), "U+202A" -> cp(0x202a),
    "U+2066" -> cp(0x2066), "U+200F" -> cp(0x200f), "U+061C" -> cp(0x61c), "a byte-order mark" -> cp(0xfeff),
    "a no-break space" -> cp(0xa0), "a wide character" -> cp(0x6f22), "an astral character" -> cp(0x1d11e),
    "a combining mark" -> cp(0x301), "a space at the end" -> "a ")

  /** Characters a table, Markdown and line mode show as an escape. */
  def escapedThere(c: Int): Boolean = Character.isISOControl(c) || c == 0x2028 || c == 0x2029 || c == 0x61c ||
    c == 0x200e || c == 0x200f || (c >= 0x202a && c <= 0x202e) || (c >= 0x2066 && c <= 0x2069)

  private def awkward(rng: Rng): String = {
    val n = rng.between(1, 3)
    (0 until n).map(_ => rng.weighted((3, rng.oneOf(Awkward)._2), (1, rng.oneOf(Seq("a", "b c", "", "x,y\"z", "1")))))
      .mkString
  }

  def draw(rng: Rng): PrintCase = {
    val base = DataGen.generate(rng.split())
    val more = rng.split()
    // Distinct names, regardless of case: each its own c<i>, some with awkward text.
    val fields = base.schema.fields.zipWithIndex.map { case (f, i) =>
      val name = s"c$i" + (if (more.bool(0.3)) awkward(more) else "")
      f.copy(name = if (more.bool(0.1)) " " + name else name)
    }
    val rows = base.rows.map { row =>
      row.indices.map { c =>
        row(c) match {
          case s: String if more.bool(0.4) => if (more.bool()) awkward(more) else s + awkward(more)
          case v => v
        }
      }.toArray
    }
    PrintCase(DataGen.Dataset(Schema(fields), rows), more.between(1, 3), more.oneOf(Seq(1, 2, 7, 64)), more.between(8, 120))
  }

  def shrink(c: PrintCase): Iterator[PrintCase] = Shrinker.dataset(c.dataset).map(d => c.copy(dataset = d))

  /** Every format's text of `c`'s table, checked. */
  def check(c: PrintCase): Unit = {
    val schema = c.dataset.schema
    val view = c.dataset.evenPartitions(c.partitions, c.batchRows)
    def printed(format: OutputFormat, width: Option[Int] = None): String = {
      val bytes = new ByteArrayOutputStream()
      val out = new PrintStream(bytes, true, UTF_8)
      val batches = (0 until view.numPartitions).iterator.flatMap(view.readPartition)
      ResultPrinter.print(out, schema, batches, format, 0, width)
      out.flush()
      bytes.toString(UTF_8)
    }
    def fail(format: OutputFormat, why: String, text: String): Nothing =
      throw new AssertionError(s"[print-read-back] ${format.name}: $why\n--- printed:\n$text")
    val rows = c.dataset.rows
    val n = schema.length

    Seq(OutputFormat.Csv -> ',', OutputFormat.Tsv -> '\t').foreach { case (format, delimiter) =>
      val text = printed(format)
      val got = readCsv(text, delimiter, n)
      val want = schema.fieldNames.toVector +: rows.map(r => (0 until n).map(i => cellText(schema.fields(i).dataType, r(i))).toVector).toVector
      if (got != want) fail(format, s"read back as\n${got.mkString("\n")}\nnot\n${want.mkString("\n")}", text)
    }

    Seq(OutputFormat.Json, OutputFormat.JsonLines).foreach { format =>
      val text = printed(format)
      val objects =
        try {
          if (format == OutputFormat.Json) Json.parse(text).asArray("the result")
          else text.split("\n", -1).toVector.dropRight(1).map(Json.parse)
        } catch { case e: IllegalArgumentException => fail(format, s"does not parse: ${e.getMessage}", text) }
      if (format == OutputFormat.JsonLines && !text.isEmpty && !text.endsWith("\n")) fail(format, "no line break at the end", text)
      if (objects.size != rows.size) fail(format, s"${objects.size} objects for ${rows.size} rows", text)
      objects.zip(rows).zipWithIndex.foreach { case ((o, row), r) =>
        val fields = o match { case obj: JsonObject => obj.fields; case other => fail(format, s"row $r is $other", text) }
        if (fields.keys.toVector != schema.fieldNames.toVector) fail(format, s"row $r has keys ${fields.keys}", text)
        (0 until n).foreach { i =>
          val v = fields(schema.fields(i).name)
          if (!jsonHolds(schema.fields(i).dataType, row(i), v)) fail(format, s"row $r column $i is $v, not ${RowOracle.show(row(i))}", text)
        }
      }
    }

    // A table of every row, and fitted to a terminal's width.
    Seq(None, Some(c.width)).foreach { width =>
      val text = printed(OutputFormat.Table, width)
      val lines = text.split("\n", -1).toVector.dropRight(1)
      val box = lines.dropRight(1)
      lineUp(OutputFormat.Table, box, text)
      val counted = if (rows.size == 1) "1 row" else s"${rows.size} rows"
      if (!lines.last.startsWith(counted)) fail(OutputFormat.Table, s"its last line is not '$counted'", text)
      // The top rule, the names and types, a rule, a line a row, the bottom rule.
      val expected = 3 + (if (rows.isEmpty) 0 else rows.size + 1) + 1
      if (box.size != expected) fail(OutputFormat.Table, s"${box.size} lines of box for ${rows.size} rows", text)
      val bars = box(1).count(_ == 0x2502.toChar)
      box.zipWithIndex.foreach { case (l, k) =>
        if ((k == 1 || k == 2 || (k >= 4 && k < box.size - 1)) && l.count(_ == 0x2502.toChar) != bars)
          fail(OutputFormat.Table, s"line ${k + 1} holds ${l.count(_ == 0x2502.toChar)} bars, not $bars", text)
      }
      if (width.isEmpty && bars != n + 1) fail(OutputFormat.Table, s"$bars bars for $n columns", text)
    }

    val md = printed(OutputFormat.Markdown)
    val mdLines = md.split("\n", -1).toVector.dropRight(1)
    lineUp(OutputFormat.Markdown, mdLines, md)
    if (mdLines.size != rows.size + 2) fail(OutputFormat.Markdown, s"${mdLines.size} lines for ${rows.size} rows", md)
    mdLines.zipWithIndex.foreach { case (l, k) =>
      val bars = l.indices.count(j => l.charAt(j) == '|' && (j == 0 || l.charAt(j - 1) != '\\'))
      if (bars != n + 1) fail(OutputFormat.Markdown, s"line ${k + 1} holds $bars cell bars, not ${n + 1}", md)
    }

    val line = printed(OutputFormat.Line)
    val lineLines = line.split("\n", -1).toVector.dropRight(1)
    val wantLines = if (rows.isEmpty) 0 else rows.size * n + rows.size - 1
    if (lineLines.size != wantLines) fail(OutputFormat.Line, s"${lineLines.size} lines for ${rows.size} rows of $n", line)
    raw(OutputFormat.Line, lineLines, line)
  }

  /** `lines` all of one display width, and none holding a character a table
    * shows as an escape. */
  private def lineUp(format: OutputFormat, lines: Vector[String], text: String): Unit = {
    raw(format, lines, text)
    val widths = lines.map(displayWidth).distinct
    if (widths.size > 1) throw new AssertionError(
      s"[print-read-back] ${format.name}: lines of display widths ${widths.mkString(", ")}\n--- printed:\n$text")
  }

  private def raw(format: OutputFormat, lines: Vector[String], text: String): Unit =
    lines.zipWithIndex.foreach { case (l, k) =>
      l.codePoints.toArray.find(escapedThere).foreach { c =>
        throw new AssertionError(f"[print-read-back] ${format.name}: line ${k + 1} holds U+$c%04X as it is\n--- printed:\n$text")
      }
    }

  /** How many terminal columns `s` takes, by the table the printer and JLine use. */
  def displayWidth(s: String): Int = s.codePoints.map(c => math.max(0, WCWidth.wcwidth(c))).sum

  /** `v`, of type `dt`, as the CSV writer writes it, or null for NULL. */
  def cellText(dt: DataType, v: Any): String =
    if (v == null) null
    else {
      val vec = ColumnVector.allocate(dt, 1)
      vec.setBoxed(0, v)
      CsvValues.format(vec, 0)
    }

  /** Whether JSON value `j` holds `v`, of type `dt`. */
  def jsonHolds(dt: DataType, v: Any, j: JsonValue): Boolean = (v, j) match {
    case (null, JsonNull) => true
    case (null, _) => false
    case (x: Int, JsonNumber(t)) => t == x.toString
    case (x: Long, JsonNumber(t)) => t == x.toString
    case (x: java.math.BigDecimal, JsonNumber(t)) => new java.math.BigDecimal(t) == x
    case (x: Float, JsonNumber(t)) => java.lang.Float.isFinite(x) &&
      java.lang.Float.floatToIntBits(java.lang.Float.parseFloat(t)) == java.lang.Float.floatToIntBits(x)
    case (x: Float, JsonString(t)) => !java.lang.Float.isFinite(x) && t == java.lang.Float.toString(x)
    case (x: Double, JsonNumber(t)) => java.lang.Double.isFinite(x) &&
      java.lang.Double.doubleToLongBits(java.lang.Double.parseDouble(t)) == java.lang.Double.doubleToLongBits(x)
    case (x: Double, JsonString(t)) => !java.lang.Double.isFinite(x) && t == java.lang.Double.toString(x)
    case (x: Boolean, JsonBool(b)) => x == b
    case (x: String, JsonString(t)) => dt == DataType.StringType && t == x
    case (_, JsonString(t)) => t == cellText(dt, v)
    case _ => false
  }

  /** `text`, CSV with `delimiter`, read by the engine's reader with `n`
    * STRING columns and no header: each row's fields, a NULL as null. */
  def readCsv(text: String, delimiter: Char, n: Int): Vector[Vector[String]] = {
    val dir = Files.createTempDirectory("print-read-back-")
    val file = dir.resolve("printed.csv")
    try {
      Files.write(file, text.getBytes(UTF_8))
      val reader = new CsvReader(IndexedSeq(file), CsvOptions(inferSchema = false, header = false, delimiter = delimiter,
        columns = Some((0 until n).map(i => Field(s"f$i", DataType.StringType)))))
      (0 until reader.numPartitions).iterator.flatMap(reader.readPartition).flatMap { b =>
        (0 until b.numRows).map(r => (0 until n).map(c => if (b.column(c).isNull(r)) null else b.column(c).getBoxed(r).toString).toVector)
      }.toVector
    } finally {
      Files.deleteIfExists(file)
      Files.deleteIfExists(dir)
    }
  }
}

package com.transformer.read.csv

import org.junit.Assert._
import org.junit.Test

import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}

/** [[CsvByteParser]] against [[CsvRowParser]], and [[CsvSplit]] against
  * reading a file whole.
  *
  * The byte parser reads a UTF-8 file's bytes where the text parser reads its
  * decoded characters; both must give the same rows, fields, NULLs, blank
  * flags and line numbers, and fail on the same text in the same words. A
  * file cut into ranges must give, range after range, exactly the rows of the
  * file read whole, each on its line: a cut that starts a range inside a
  * quoted field, between a carriage return and its line feed, or at a quote
  * an unquoted field holds would read rows that are not there.
  */
class CsvByteParserTest {

  private val Default = CsvOptions()
  private val Semicolon = CsvOptions(delimiter = ';', quote = '\'', escape = '\'')
  private val Backslash = CsvOptions(escape = '\\')
  private val NullWord = CsvOptions(nullValue = "NA")

  /** Texts with every turn the parsers take: quoted delimiters and line
    * breaks, doubled quotes, escapes, text after a closing quote, a quote in
    * an unquoted field, blank lines, each line ending, a byte-order mark (one
    * before a quoted field, which a split that scanned the mark as text read
    * as a quote inside an unquoted field), characters past ASCII, no final
    * line break. */
  private val Texts: Seq[String] = Seq(
    "a,b\n1,2\n",
    "a,b\r\n1,2\r\n3,4",
    "a,b\r1,2\r3,4\r",
    "a,b\n\"x,y\",2\n\"line\nbreak\",3\n",
    "a,b\n\"x\"\"y\",2\n\"\"\"\",3\n\"\",4\n",
    "a,b\n5\"6,in\n7\"8\"9,\"q\"tail\n",
    "a\n\n\nx\n\n",
    "a,b\n\n1,2\n\n\n3,4\n",
    "\uFEFFa,b\n1,2\n",
    "\uFEFF\"q,\nr\",x\n1,\"2\n\"\n",
    "a,b\n\u00e9t\u00e9,\u65e5\u672c\n\"\ud83d\ude00\",x\n",
    "a,b\n\"cr\rinside\",1\n\"crlf\r\ninside\",2\r\n",
    "a,b\n,\n,,\n",
    "a,b\nNA,\"NA\"\nNA,NA\n",
    "a,b\n\"a\\\"b\",1\n\"c\\\\d\",2\n\"e\\\nf\",3\n",
    "a;b\n'x;y';'it''s'\n'line\nbreak';z\n",
    "x\n\"",
    "a,b\n1,2\n\"open,3\n")

  private def write(text: String): Path = {
    val f = Files.createTempFile("csv-bytes-", ".csv")
    Files.write(f, text.getBytes(StandardCharsets.UTF_8))
    f
  }

  private type Record = (Seq[String], Boolean, Long)

  /** Every record `rows` reads, or the message it fails with. */
  private def records(rows: CsvRows): Either[String, Vector[Record]] = {
    val out = Vector.newBuilder[Record]
    try {
      var r = rows.readRow()
      while (r.isDefined) {
        out += ((r.get.toSeq, rows.blank, rows.line))
        r = rows.readRow()
      }
      Right(out.result())
    } catch { case e: IllegalArgumentException => Left(e.getMessage) }
    finally rows.close()
  }

  private def byText(text: String, options: CsvOptions, source: String): Either[String, Vector[Record]] =
    records(new CsvRowParser(new StringReader(text), options, source))

  private def whole(file: Path, options: CsvOptions, buffer: Int = CsvByteParser.BufferBytes)
      : Either[String, Vector[Record]] =
    try records(new CsvByteParser(file, 0L, Files.size(file), atFileStart = true, options, file.toString, buffer))
    catch { case e: IllegalArgumentException => Left(e.getMessage) }

  /** The file's ranges at `target` bytes, each read on its own, in order. */
  private def cut(file: Path, options: CsvOptions, target: Long): Either[String, Vector[Record]] = {
    val ranges = CsvSplit.ranges(file, Files.size(file), options, target)
    val out = Vector.newBuilder[Record]
    ranges.foreach { r =>
      records(new CsvByteParser(file, r.from, r.until, r.first, options, file.toString)) match {
        case Right(rs) => out ++= rs
        case Left(msg) => return Left(msg)
      }
    }
    Right(out.result())
  }

  @Test def theByteParserReadsWhatTheTextParserReads(): Unit =
    for (text <- Texts; options <- Seq(Default, Semicolon, Backslash, NullWord)) {
      val file = write(text)
      assertEquals(s"${show(text)} with $options", byText(text, options, file.toString), whole(file, options))
    }

  @Test def everyCutOfAFileReadsItsRowsOnceOnTheirLines(): Unit =
    for (text <- Texts; options <- Seq(Default, Semicolon, Backslash, NullWord)) {
      val file = write(text)
      val want = whole(file, options)
      val size = Files.size(file).toInt
      for (target <- 1 to size + 1)
        assertEquals(s"${show(text)} with $options cut every $target bytes", want, cut(file, options, target.toLong))
    }

  /** Texts drawn at random from the pieces the parsers turn on, read whole
    * against the text parser and cut at random sizes against the whole. */
  @Test def randomTextsReadAlikeWholeAndCut(): Unit = {
    val rnd = new scala.util.Random(20261108L)
    val pieces = Seq("a", "bc", ",", ",", "\"", "\"\"", "\n", "\r\n", "\r", "\\", "x\"y", "\u00e9", "\ud83d\ude00", " ",
      "\"q,\nr\"", "\"s\"\"t\"", "NA")
    for (_ <- 0 until 400) {
      val text = (if (rnd.nextInt(8) == 0) "\uFEFF" else "") +
        Iterator.fill(rnd.nextInt(60))(pieces(rnd.nextInt(pieces.length))).mkString
      val file = write(text)
      for (options <- Seq(Default, Backslash, NullWord)) {
        val want = byText(text, options, file.toString)
        assertEquals(s"${show(text)} with $options", want, whole(file, options))
        for (_ <- 0 until 4) {
          val target = 1 + rnd.nextInt(math.max(1, text.length))
          assertEquals(s"${show(text)} with $options cut every $target bytes", want, cut(file, options, target.toLong))
        }
      }
    }
  }

  /** Long texts cut into chunks past the scan's first block, so the scans
    * from each state meet and merge block after block: long quoted fields
    * holding line breaks and doubled quotes, which a chunk can start inside,
    * between rows of short ones. A scan that merged before it found a row
    * once took the first row of the scan its leader merged into later. */
  @Test def longTextsCutAcrossTheScansBlocksReadAlike(): Unit = {
    val rnd = new scala.util.Random(35L)
    for (_ <- 0 until 40) {
      val rows = Iterator.fill(20 + rnd.nextInt(200)) {
        Iterator.fill(1 + rnd.nextInt(4)) {
          rnd.nextInt(6) match {
            case 0 => "\"" + Iterator.fill(rnd.nextInt(3000))(Seq("x", "\n", "\"\"", ",", "\r\n")(rnd.nextInt(5))).mkString + "\""
            case 1 => "\"" + "y" * rnd.nextInt(9000) + "\""
            case 2 => "z\"q"
            case _ => "w" * rnd.nextInt(40)
          }
        }.mkString(",")
      }.mkString(Seq("\n", "\r\n", "\r")(rnd.nextInt(3)))
      val file = write(rows)
      val want = whole(file, Default)
      assertEquals(byText(rows, Default, file.toString), want)
      for (_ <- 0 until 3) {
        val target = 4097L + rnd.nextInt(60000)
        assertEquals(s"a text of ${rows.length} characters cut every $target bytes", want, cut(file, Default, target))
      }
    }
  }

  /** A header is the first row that is not blank, and the blank lines before
    * it go with it, so the ranges it would end past join the first: a later
    * range read them, and the header, as rows (`csv_fuzz_campaign`, seeds
    * 500106 and 520352, a one-column file whose quoted header followed two
    * blank lines). */
  @Test def theHeaderAndTheBlankLinesBeforeItStayInTheFirstRange(): Unit = {
    val schema = Some(Seq(com.transformer.core.Field("c0", com.transformer.core.DataType.StringType)))
    for (text <- Seq("\n\n\"\"\r", "\n\n\"\"\"\"\r", "\r\n\r\n\"h\"\r\nx\r\n\r\ny\r\n", "\n\n\nh\n1\n2\n")) {
      val file = write(text)
      val whole = CsvOptions(inferSchema = false, columns = schema)
      def rows(o: CsvOptions): Vector[Any] = {
        val r = new CsvReader(IndexedSeq(file), o)
        (0 until r.numPartitions).flatMap(p => r.readPartition(p).flatMap(b => (0 until b.numRows).map(b.column(0).getBoxed))).toVector
      }
      val want = rows(whole)
      for (bytes <- 1 to text.length) assertEquals(s"${show(text)} in ranges of $bytes bytes", want, rows(whole.copy(partitionBytes = bytes.toLong)))
    }
  }

  @Test def bytesThatAreNoUtf8FailAsTheTextParserFails(): Unit = {
    val file = Files.createTempFile("csv-bytes-", ".csv")
    Files.write(file, "a,b\n1,2\n".getBytes(StandardCharsets.UTF_8) ++ Array[Byte](0xff.toByte, ','.toByte, '3'.toByte))
    val msg = whole(file, Default).swap.getOrElse(fail("read without failing"))
    assertEquals(s"CSV file '$file' is not valid UTF-8", msg)
  }

  @Test def aGzippedFileIsRefusedAndNeverCut(): Unit = {
    val file = Files.createTempFile("csv-bytes-", ".csv")
    Files.write(file, Array[Byte](0x1f, 0x8b.toByte) ++ Array.fill[Byte](300)('a'.toByte))
    assertEquals(1, CsvSplit.ranges(file, Files.size(file), Default, 16L).length)
    assertEquals(s"CSV file '$file' is compressed with gzip, and CSV is read as text: decompress it first",
      whole(file, Default).swap.getOrElse(fail("read without failing")))
  }

  /** A byte-order mark is skipped, and a gzipped file refused, whatever the
    * parser's buffer: the parser reads the file's first three bytes before it
    * looks for either, growing a buffer smaller than that to hold them. With
    * a buffer of one or two bytes it looked at what one buffer held, so it
    * read the mark as the first field's text and a gzipped file as text
    * (plans/testing/21, found by the small buffers its W2 draws). */
  @Test def aByteOrderMarkAndGzipAreKnownWhateverTheBuffer(): Unit = {
    val marked = write("\uFEFFa,b\n1,2\n")
    val gzipped = Files.createTempFile("csv-bytes-", ".csv")
    Files.write(gzipped, Array[Byte](0x1f, 0x8b.toByte) ++ Array.fill[Byte](30)('a'.toByte))
    val refusal = s"CSV file '$gzipped' is compressed with gzip, and CSV is read as text: decompress it first"
    for (buffer <- Seq(1, 2, 3, 4, 7, CsvByteParser.BufferBytes)) {
      assertEquals(s"a marked file read with a buffer of $buffer", Right(Vector((Seq("a", "b"), false, 1L),
        (Seq("1", "2"), false, 2L))), whole(marked, Default, buffer))
      assertEquals(s"a gzipped file read with a buffer of $buffer", Left(refusal), whole(gzipped, Default, buffer))
    }
  }

  /** Every size is 1 or more, and a smaller one is refused as it is given: a
    * parser's buffer or a scan's block of 0 would read nothing forever, a
    * range of 0 bytes would divide by it, a batch of 0 rows would never fill
    * and a sample of none would call every file empty. */
  @Test def aSizeBelowOneIsRefused(): Unit = {
    val file = write("a,b\n1,2\n")
    def refused(make: => Any): String =
      assertThrows(classOf[IllegalArgumentException], () => { val _ = make }).getMessage
    assertEquals("requirement failed: a CSV parser's buffer holds 1 byte or more, not 0",
      refused(new CsvByteParser(file, 0L, Files.size(file), atFileStart = true, Default, file.toString, bufferBytes = 0)))
    assertEquals("requirement failed: a CSV scan reads 1 byte or more at a time, not -1",
      refused(CsvSplit.ranges(file, Files.size(file), Default, 4L, blockBytes = -1)))
    assertEquals("requirement failed: a CSV range is 1 byte or more, not 0",
      refused(CsvSplit.ranges(file, Files.size(file), Default, 0L)))
    assertEquals("requirement failed: a CSV range is 1 byte or more, not 0", refused(CsvOptions(partitionBytes = 0L)))
    assertEquals("requirement failed: a CSV batch holds 1 row or more, not 0", refused(CsvOptions(batchSize = 0)))
    assertEquals("requirement failed: CSV inference samples 1 row or more, not 0",
      refused(CsvOptions(inferenceSampleRows = 0)))
  }

  private def show(s: String): String =
    s.flatMap {
      case '\n' => "\\n"
      case '\r' => "\\r"
      case c => c.toString
    }
}

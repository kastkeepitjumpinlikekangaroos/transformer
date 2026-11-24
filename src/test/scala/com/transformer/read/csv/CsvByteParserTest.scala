package com.transformer.read.csv

import org.junit.Assert._
import org.junit.Test

import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.collection.mutable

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
  *
  * Each differential reads at small sizes beside the defaults
  * (plans/testing/21, W2): the parser's buffer at 1, 2, 3, 7 and 64 bytes, so
  * every token straddles a refill, and the scan's block at the same sizes, so
  * a chunk is scanned a block at a time at the block's cap. Each counts what
  * its parsers reached at each buffer (a row read again after a refill, the
  * kept bytes moved, the buffer grown) and how many cuts were scanned in
  * blocks at each cap, and fails when a size stops reaching its far side.
  */
class CsvByteParserTest {
  import CsvByteParserTest._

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

  /** The records of `[from, until)` of `file` read with a buffer of `buffer`
    * bytes, what the parser reached noted in `reach`. */
  private def parse(file: Path, from: Long, until: Long, first: Boolean, options: CsvOptions, buffer: Int,
      reach: Reach): Either[String, Vector[Record]] = {
    val parser = new CsvByteParser(file, from, until, first, options, file.toString, buffer)
    try records(parser) finally reach.note(buffer, parser)
  }

  private def whole(file: Path, options: CsvOptions, buffer: Int = CsvByteParser.BufferBytes,
      reach: Reach = new Reach): Either[String, Vector[Record]] =
    try parse(file, 0L, Files.size(file), first = true, options, buffer, reach)
    catch { case e: IllegalArgumentException => Left(e.getMessage) }

  /** The file's ranges at `target` bytes, scanned `block` bytes at a time,
    * each read on its own with a buffer of `buffer` bytes, in order. */
  private def cut(file: Path, options: CsvOptions, target: Long, buffer: Int, block: Int,
      reach: Reach): Either[String, Vector[Record]] = {
    val size = Files.size(file)
    val ranges = CsvSplit.ranges(file, size, options, target, block)
    reach.noteCut(block, size, target)
    val out = Vector.newBuilder[Record]
    ranges.foreach { r =>
      parse(file, r.from, r.until, r.first, options, buffer, reach) match {
        case Right(rs) => out ++= rs
        case Left(msg) => return Left(msg)
      }
    }
    Right(out.result())
  }

  /** Each text under each option set read whole at every buffer, a byte to
    * the default: each must read as the text parser reads it. */
  @Test def theByteParserReadsWhatTheTextParserReads(): Unit = {
    val reach = new Reach
    for (text <- Texts; options <- Seq(Default, Semicolon, Backslash, NullWord); buffer <- Buffers) {
      val file = write(text)
      assertEquals(s"${show(text)} with $options and a buffer of $buffer", byText(text, options, file.toString),
        whole(file, options, buffer, reach))
    }
    // The texts are shorter than 64 bytes. Measured on 2026-11-12, of the 72
    // reads at each buffer of 1, 2, 3 and 7 bytes: 60 to 64 read a row again
    // after a refill, 45 to 60 moved kept bytes, 39 to 72 grew.
    reach.check("the texts read whole", SmallBuffers.filter(_ < 64), refills = 50, compactions = 40, growths = 30)
  }

  /** Each text under each option set cut every 1 to its length + 1 bytes,
    * each cut read with a buffer and scanned with a block drawn from the
    * sizes, against the text read whole at the default sizes. */
  @Test def everyCutOfAFileReadsItsRowsOnceOnTheirLines(): Unit = {
    val rnd = new scala.util.Random(21L)
    val reach = new Reach
    for (text <- Texts; options <- Seq(Default, Semicolon, Backslash, NullWord)) {
      val file = write(text)
      val want = whole(file, options)
      val size = Files.size(file).toInt
      for (target <- 1 to size + 1) {
        val (buffer, block) = (Buffers(rnd.nextInt(Buffers.length)), Blocks(rnd.nextInt(Blocks.length)))
        assertEquals(s"${show(text)} with $options cut every $target bytes, a buffer of $buffer and a block of $block",
          want, cut(file, options, target.toLong, buffer, block, reach))
      }
    }
    // Measured on 2026-11-12, at each buffer of 1, 2, 3 and 7 bytes: 243 to
    // 424 reads refilled, 89 to 179 moved kept bytes, 218 to 461 grew; at
    // each block of 1 to 7 bytes, 128 to 206 cuts scanned in blocks at its cap.
    reach.check("the cuts", SmallBuffers.filter(_ < 64), refills = 200, compactions = 60, growths = 150)
    reach.checkBlocks("the cuts", SmallBlocks.filter(_ < 64), scannedInBlocks = 100)
  }

  /** Texts drawn at random from the pieces the parsers turn on, read whole
    * against the text parser and cut at random sizes against the whole. */
  @Test def randomTextsReadAlikeWholeAndCut(): Unit = {
    val rnd = new scala.util.Random(20261108L)
    // The sizes are drawn from a generator of their own, so the texts are the
    // ones this test drew before it drew sizes.
    val sizes = new scala.util.Random(21L)
    val reach = new Reach
    val pieces = Seq("a", "bc", ",", ",", "\"", "\"\"", "\n", "\r\n", "\r", "\\", "x\"y", "\u00e9", "\ud83d\ude00", " ",
      "\"q,\nr\"", "\"s\"\"t\"", "NA")
    for (_ <- 0 until 400) {
      val text = (if (rnd.nextInt(8) == 0) "\uFEFF" else "") +
        Iterator.fill(rnd.nextInt(60))(pieces(rnd.nextInt(pieces.length))).mkString
      val file = write(text)
      for (options <- Seq(Default, Backslash, NullWord)) {
        val want = byText(text, options, file.toString)
        val buffer = Buffers(sizes.nextInt(Buffers.length))
        assertEquals(s"${show(text)} with $options and a buffer of $buffer", want, whole(file, options, buffer, reach))
        for (_ <- 0 until 4) {
          val target = 1 + rnd.nextInt(math.max(1, text.length))
          val (b, block) = (Buffers(sizes.nextInt(Buffers.length)), Blocks(sizes.nextInt(Blocks.length)))
          assertEquals(s"${show(text)} with $options cut every $target bytes, a buffer of $b and a block of $block",
            want, cut(file, options, target.toLong, b, block, reach))
        }
      }
    }
    // Measured on 2026-11-12: at each buffer of 1 to 7 bytes 1,848 to 2,138
    // reads refilled, 1,070 to 1,199 moved kept bytes and 1,762 to 2,144 grew,
    // and at 64 bytes 261, 258 and 10; at each block of 1 to 7 bytes 604 to
    // 756 cuts scanned in blocks at its cap, and at 64 bytes 100.
    reach.check("the random texts", SmallBuffers.filter(_ < 64), refills = 1000, compactions = 500, growths = 1000)
    reach.check("the random texts", Seq(64), refills = 150, compactions = 150, growths = 5)
    reach.checkBlocks("the random texts", SmallBlocks.filter(_ < 64), scannedInBlocks = 300)
    reach.checkBlocks("the random texts", Seq(64), scannedInBlocks = 50)
  }

  /** Long texts cut into chunks past the scan's first block, so the scans
    * from each state meet and merge block after block: long quoted fields
    * holding line breaks and doubled quotes, which a chunk can start inside,
    * between rows of short ones. A scan that merged before it found a row
    * once took the first row of the scan its leader merged into later. */
  @Test def longTextsCutAcrossTheScansBlocksReadAlike(): Unit = {
    val rnd = new scala.util.Random(35L)
    val sizes = new scala.util.Random(21L)
    val reach = new Reach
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
        val (buffer, block) = (LongBuffers(sizes.nextInt(LongBuffers.length)), LongBlocks(sizes.nextInt(LongBlocks.length)))
        assertEquals(s"a text of ${rows.length} characters cut every $target bytes, a buffer of $buffer and a block " +
          s"of $block", want, cut(file, Default, target, buffer, block, reach))
      }
    }
    // Measured on 2026-11-12: at each buffer of 1, 64 and 4,096 bytes, 381 to
    // 454 reads refilled, 356 to 407 moved kept bytes and 364 to 454 grew; at
    // blocks of 64 bytes and 4 KB, 41 and 38 cuts scanned in blocks at the
    // cap. At the default buffer none refilled: no range is past 1 MB.
    reach.check("the long texts", LongBuffers.filter(_ < (1 << 20)), refills = 200, compactions = 200,
      growths = 200)
    reach.checkBlocks("the long texts", LongBlocks.filter(_ < (1 << 20)), scannedInBlocks = 10)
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

  /** A row past `maxRowChars` characters is refused by both parsers in the
    * same words, naming the line of the quoted field open at its first
    * character past the limit, else the line the row starts on, whatever the
    * buffer and wherever the file is cut; a row within it reads
    * (plans/testing/24, decision 6). Each text under each option set read
    * with every limit from 1 to its length and past it. */
  @Test def aRowPastTheLimitIsRefusedAlikeByBothParsers(): Unit = {
    val rnd = new scala.util.Random(24L)
    val pieces = Seq("a", "bc", ",", "\"", "\"\"", "\n", "\r\n", "\r", "\\", "\u00e9", "\ud83d\ude00", "\"q,\nr\"", "NA")
    val random = Seq.fill(150)(Iterator.fill(rnd.nextInt(40))(pieces(rnd.nextInt(pieces.length))).mkString)
    var refused, quoted = 0
    for (text <- Texts ++ random; options <- Seq(Default, Backslash, NullWord)) {
      val file = write(text)
      for (limit <- 1 to text.length + 1) {
        val o = options.copy(maxRowChars = limit.toLong)
        val want = byText(text, o, file.toString)
        want.left.foreach { m => if (m.contains("the most a row may hold")) refused += 1; if (m.contains("quoted field")) quoted += 1 }
        val buffer = Buffers(rnd.nextInt(Buffers.length))
        assertEquals(s"${show(text)} with $o and a buffer of $buffer", want, whole(file, o, buffer))
        if (limit % 7 == 0) {
          val target = 1 + rnd.nextInt(math.max(1, text.length))
          assertEquals(s"${show(text)} with $o cut every $target bytes", want, cut(file, o, target.toLong, buffer,
            Blocks(rnd.nextInt(Blocks.length)), new Reach))
        }
      }
    }
    assertTrue(s"rows refused past the limit: $refused, in a quoted field $quoted", refused > 1000 && quoted > 100)
  }

  /** A quote left open is refused once its row passes the limit, naming the
    * line it opens on, where the parser read the rest of the file into one
    * row; a long row with no quote open names the line it starts on; a row
    * of the limit's very characters reads. */
  @Test def aQuoteLeftOpenIsRefusedNamingTheLineItOpensOn(): Unit = {
    val open = write("a,b\n1,2\n3,\"open\n" + "x,y\n" * 2000)
    val o = Default.copy(maxRowChars = 100)
    val quote = s"CSV file '$open': the quoted field that opens on line 3 runs past 100 characters, the most a row may " +
      "hold (option maxRowChars); is its closing quote missing?"
    for (buffer <- Seq(1, 7, CsvByteParser.BufferBytes)) assertEquals(Left(quote), whole(open, o, buffer).map(_.size))
    assertEquals(Left(quote), byText(Files.readString(open), o, open.toString).map(_.size))
    val long = write("a\n" + "x" * 150 + "\n")
    val row = s"CSV file '$long': the row that starts on line 2 holds more than 100 characters, the most a row may hold " +
      "(option maxRowChars)"
    assertEquals(Left(row), whole(long, o).map(_.size))
    val exact = write("a\n" + "x" * 99 + "\n")
    assertEquals(Right(2), whole(exact, o).map(_.size))
    assertEquals(Right(2), byText(Files.readString(exact), o, exact.toString).map(_.size))
  }

  /** A field's bytes are UTF-8 text exactly where the JDK's decoder, set to
    * report, decodes them, and are that text, whatever the buffer, a byte to
    * the default, so a sequence is cut across every refill: correct
    * sequences of one to four bytes, overlong forms, a surrogate's encoding,
    * a code point past U+10FFFF, a lone continuation byte, a sequence cut
    * short, bytes no UTF-8 holds, each quoted and not. */
  @Test def aFieldIsUtf8ExactlyWhereTheJdksDecoderSaysSo(): Unit = {
    val rnd = new scala.util.Random(2024L)
    def bytes(xs: Int*): Array[Byte] = xs.map(_.toByte).toArray
    val fragments: Seq[Array[Byte]] = Seq(bytes('a'), bytes('z', 'q'), bytes(0xc3, 0xa9), bytes(0xe6, 0x97, 0xa5),
      bytes(0xf0, 0x9f, 0x98, 0x80), bytes(0xf4, 0x8f, 0xbf, 0xbf), bytes(0xef, 0xbf, 0xbf), bytes(0xc2, 0x80),
      bytes(0xc0, 0x80), bytes(0xc1, 0xbf), bytes(0xe0, 0x80, 0x80), bytes(0xf0, 0x80, 0x80, 0x80),
      bytes(0xed, 0xa0, 0x80), bytes(0xed, 0xbf, 0xbf), bytes(0xf4, 0x90, 0x80, 0x80), bytes(0x80), bytes(0xbf),
      bytes(0xe6, 0x97), bytes(0xf0, 0x9f, 0x98), bytes(0xc3), bytes(0xfe), bytes(0xff), bytes(0xf8, 0x88, 0x80, 0x80, 0x80))
    val decoder = StandardCharsets.UTF_8.newDecoder()
      .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
      .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
    var text, notText = 0
    for (_ <- 0 until 600) {
      val field = Iterator.fill(1 + rnd.nextInt(5))(fragments(rnd.nextInt(fragments.length))).reduce(_ ++ _)
      val quoted = rnd.nextBoolean()
      val file = Files.createTempFile("csv-utf8-", ".csv")
      Files.write(file, "a,b\nx,".getBytes(StandardCharsets.UTF_8) ++ (if (quoted) bytes('"') ++ field ++ bytes('"') else field) ++
        bytes('\n'))
      val want: Either[String, Vector[Record]] =
        try {
          val s = decoder.decode(java.nio.ByteBuffer.wrap(field)).toString
          text += 1
          Right(Vector((Seq("a", "b"), false, 1L), (Seq("x", s), false, 2L)))
        } catch {
          case _: java.nio.charset.CharacterCodingException =>
            notText += 1
            Left(s"CSV file '$file' is not valid UTF-8")
        }
      for (buffer <- Seq(1, 2, 3, 5, CsvByteParser.BufferBytes))
        assertEquals(s"${field.map(b => "%02x".formatLocal(java.util.Locale.ROOT, b & 0xff)).mkString(" ")} " +
          s"(${if (quoted) "quoted" else "bare"}) at a buffer of $buffer", want, whole(file, Default, buffer))
    }
    assertTrue(s"text $text, not text $notText", text > 60 && notText > 300)
  }

  /** Markus Kuhn's UTF-8 decoder stress test (src/test/data/text/README.md),
    * each of its lines a quoted field: the byte parser reads a line as text
    * exactly where the JDK's decoder, set to report, decodes it, as that text,
    * at a buffer of a byte, a few and the default. */
  @Test def everyLineOfKuhnsStressTestIsTextExactlyWhereTheDecoderSaysSo(): Unit = {
    val all = Files.readAllBytes(java.nio.file.Paths.get("src/test/data/text/UTF-8-test.txt"))
    assertEquals(22781, all.length)
    val lines = {
      val out = Vector.newBuilder[Array[Byte]]
      var start = 0
      for (i <- all.indices if all(i) == '\n') { out += java.util.Arrays.copyOfRange(all, start, i); start = i + 1 }
      out.result()
    }
    val decoder = StandardCharsets.UTF_8.newDecoder()
      .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
      .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
    var text, notText = 0
    for ((line, n) <- lines.zipWithIndex) {
      val escaped = line.flatMap(b => if (b == '"') Array[Byte]('"', '"') else Array(b))
      val file = Files.createTempFile("csv-kuhn-", ".csv")
      Files.write(file, "v\n\"".getBytes(StandardCharsets.UTF_8) ++ escaped ++ "\"\n".getBytes(StandardCharsets.UTF_8))
      val want: Either[String, Vector[Record]] =
        try {
          val s = decoder.decode(java.nio.ByteBuffer.wrap(line)).toString
          text += 1
          Right(Vector((Seq("v"), false, 1L), (Seq(s), false, 2L)))
        } catch {
          case _: java.nio.charset.CharacterCodingException =>
            notText += 1
            Left(s"CSV file '$file' is not valid UTF-8")
        }
      for (buffer <- Seq(1, 3, CsvByteParser.BufferBytes))
        assertEquals(s"line ${n + 1} at a buffer of $buffer", want, whole(file, Default, buffer))
    }
    assertTrue(s"lines read $text, refused $notText", text > 100 && notText > 50)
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

  /** A file the buffer holds whole is read with no refill, no compaction and
    * no growth: each counter starts at 0, where the guards above only ask
    * that each passes a floor (plans/testing/33, W5: m089, each starting at
    * 1, survived). */
  @Test def aFileTheBufferHoldsIsReadWithNoRefill(): Unit = {
    val file = write("a,b\n1,2\n3,4\n")
    val parser = new CsvByteParser(file, 0L, Files.size(file), true, Default, file.toString, 1 << 20)
    assertEquals(Right(3), records(parser).map(_.size))
    assertEquals((0, 0, 0), (parser.refills, parser.compactions, parser.growths))
  }

  /** A file of exactly two ranges' bytes is cut in two: the count of ranges
    * is the bytes over the range, rounded up, with no empty range at the end
    * (plans/testing/33, W5: m113, one more, survived). */
  @Test def aFileOfTwoRangesBytesIsCutInTwo(): Unit = {
    val file = write("ab\ncd\nef\ngh\n")
    assertEquals(2, CsvSplit.ranges(file, Files.size(file), Default, 6L).size)
  }
}

object CsvByteParserTest {

  /** The buffers the differentials read with: one, two and three bytes (a
    * token of up to three bytes then straddles every refill), seven, 64, and
    * the default. */
  val SmallBuffers: Seq[Int] = Seq(1, 2, 3, 7, 64)
  val Buffers: Seq[Int] = SmallBuffers :+ CsvByteParser.BufferBytes

  /** The long texts' buffers: one byte, 64, 4 KB, which their rows of
    * thousands of characters outgrow, and 1 MB, the default but under
    * `--config=metamorphic`. */
  val LongBuffers: Seq[Int] = Seq(1, 64, 4096, 1 << 20)

  /** The long texts' blocks: 64 bytes, 4 KB and 1 MB, the default but under
    * `--config=metamorphic`; the short texts take a block of a byte. */
  val LongBlocks: Seq[Int] = Seq(64, 4096, 1 << 20)

  /** The blocks a cut's scan reads, beside the buffers. */
  val SmallBlocks: Seq[Int] = Seq(1, 2, 3, 7, 64)
  val Blocks: Seq[Int] = SmallBlocks :+ CsvSplit.BlockBytes

  /** What the parsers of one test reached at each buffer size, and what its
    * cuts' scans reached at each block: the guard each differential ends
    * with, by the repo's rule that a generator's reach is asserted. */
  final class Reach {
    // At each buffer: the reads, and how many of them read a row again after
    // a refill, moved the bytes they kept, and grew the buffer.
    private val reads = mutable.Map.empty[Int, Array[Int]]
    // At each block: the cuts, and how many scanned a chunk of more than one
    // block at the block's cap.
    private val cuts = mutable.Map.empty[Int, Array[Int]]

    def note(buffer: Int, p: CsvByteParser): Unit = {
      val c = reads.getOrElseUpdate(buffer, new Array[Int](4))
      c(0) += 1
      if (p.refills > 0) c(1) += 1
      if (p.compactions > 0) c(2) += 1
      if (p.growths > 0) c(3) += 1
    }

    /** A cut of a file of `size` bytes into ranges of `target`, scanned
      * `block` bytes at a time: a file of more than one chunk is scanned, and
      * a chunk longer than the block takes blocks at the cap. */
    def noteCut(block: Int, size: Long, target: Long): Unit = {
      val c = cuts.getOrElseUpdate(block, new Array[Int](2))
      c(0) += 1
      if (size > target && target > block) c(1) += 1
    }

    def report: String =
      reads.toSeq.sortBy(_._1).map { case (b, c) =>
        s"buffer $b: ${c(0)} reads, ${c(1)} refilled, ${c(2)} moved kept bytes, ${c(3)} grew"
      }.mkString("; ") + " | " + cuts.toSeq.sortBy(_._1).map { case (b, c) =>
        s"block $b: ${c(0)} cuts, ${c(1)} scanned in blocks at the cap"
      }.mkString("; ")

    /** Each of `buffers` read, refilled, moved kept bytes and grew in at
      * least as many reads as given. */
    def check(label: String, buffers: Seq[Int], refills: Int, compactions: Int, growths: Int): Unit = {
      println(s"[csv-byte-parser] $label: $report")
      buffers.foreach { b =>
        val c = reads.getOrElse(b, new Array[Int](4))
        assertTrue(s"$label: a buffer of $b refilled in ${c(1)} reads: $report", c(1) >= refills)
        assertTrue(s"$label: a buffer of $b moved kept bytes in ${c(2)} reads: $report", c(2) >= compactions)
        assertTrue(s"$label: a buffer of $b grew in ${c(3)} reads: $report", c(3) >= growths)
      }
    }

    /** Each of `blocks` scanned at least `scannedInBlocks` cuts in blocks at
      * its cap. */
    def checkBlocks(label: String, blocks: Seq[Int], scannedInBlocks: Int): Unit =
      blocks.foreach { b =>
        val c = cuts.getOrElse(b, new Array[Int](2))
        assertTrue(s"$label: a block of $b scanned ${c(1)} cuts in blocks at its cap: $report", c(1) >= scannedInBlocks)
      }
  }
}

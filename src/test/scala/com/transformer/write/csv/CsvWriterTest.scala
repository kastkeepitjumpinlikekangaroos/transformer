package com.transformer.write.csv

import com.transformer.core._
import com.transformer.read.csv.{CsvOptions, CsvReader}
import org.junit.Assert._
import org.junit.Test

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters._

class CsvWriterTest {

  private def makeBatch(schema: Schema, rows: Seq[Seq[Any]]): ColumnarBatch = {
    val b = new ColumnarBatch(schema, rows.length max 1)
    rows.zipWithIndex.foreach { case (row, i) =>
      row.zipWithIndex.foreach { case (v, c) =>
        if (v == null) b.column(c).setNull(i) else b.column(c).setBoxed(i, v)
      }
    }
    b.setNumRows(rows.length)
    b
  }

  /** Reader and writer options are read strictly, by one rule
    * ([[OptionValues]]): a boolean is true or false in any case, where each
    * also took yes, no, 1 and 0, and a charset this JVM has, where an unknown
    * one threw the JDK's own exception (plans/robustness/27). */
  /** Partition 0 as one batch, however many batches the reader cut it into:
    * the batch size is `ColumnarBatch.DefaultCapacity`, which the whole suite
    * also runs at 1 and 2 rows (docs/testing.md). */
  private def wholePartition(r: CsvReader): ColumnarBatch = {
    val parts = r.readPartition(0).toVector
    val n = parts.map(_.numRows).sum
    val out = new ColumnarBatch(r.schema, math.max(1, n))
    var row = 0
    parts.foreach { b =>
      var i = 0
      while (i < b.numRows) {
        var c = 0
        while (c < r.schema.length) { b.column(c).copyTo(i, out.column(c), row); c += 1 }
        row += 1
        i += 1
      }
    }
    out.setNumRows(n)
    out
  }

  @Test def csvOptionsAreReadStrictly(): Unit = {
    def refused(body: => Any): String =
      try { body; fail("read"); "" } catch { case e: IllegalArgumentException => e.getMessage }
    for (v <- Seq("yes", "no", "1", "0", "")) {
      assertEquals(s"Option 'header' must be true or false, not '$v'", refused(CsvOptions.fromMap(Map("header" -> v))))
      assertEquals(s"Option 'header' must be true or false, not '$v'", refused(CsvWriteOptions.fromMap(Map("header" -> v))))
    }
    assertEquals("Option 'charset' must name a character set, such as UTF-8, not 'UTF-9'",
      refused(CsvOptions.fromMap(Map("charset" -> "UTF-9"))))
    assertEquals("Option 'charset' must name a character set, such as UTF-8, not 'UTF-9'",
      refused(CsvWriteOptions.fromMap(Map("charset" -> "UTF-9"))))
    assertFalse(CsvOptions.fromMap(Map("header" -> "FALSE", "inferSchema" -> "False")).header)
    assertEquals(StandardCharsets.ISO_8859_1, CsvWriteOptions.fromMap(Map("charset" -> "ISO-8859-1")).charset)
  }

  @Test def writesHeaderAndSimpleRows(): Unit = {
    val s = Schema(Field("id", DataType.IntType), Field("name", DataType.StringType))
    val batch = makeBatch(s, Seq(Seq(1, "alice"), Seq(2, "bob")))
    val tmp = Files.createTempFile("out-", ".csv")
    Files.delete(tmp)
    CsvWriter.writeAll(tmp, s, Iterator(batch))
    val content = Files.readString(tmp)
    assertEquals("id,name\n1,alice\n2,bob\n", content)
  }

  @Test def quotesFieldsContainingDelimiterOrQuoteOrNewline(): Unit = {
    val s = Schema(Field("text", DataType.StringType))
    val batch = makeBatch(s, Seq(
      Seq("hello, world"),
      Seq("she said \"hi\""),
      Seq("line1\nline2")
    ))
    val tmp = Files.createTempFile("out-", ".csv")
    Files.delete(tmp)
    CsvWriter.writeAll(tmp, s, Iterator(batch))
    val content = Files.readString(tmp)
    val expected =
      "text\n\"hello, world\"\n\"she said \"\"hi\"\"\"\n\"line1\nline2\"\n"
    assertEquals(expected, content)
  }

  @Test def nullsWriteAsEmptyByDefault(): Unit = {
    val s = Schema(Field("id", DataType.IntType), Field("name", DataType.StringType))
    val batch = makeBatch(s, Seq(Seq(1, null), Seq(null, "bob")))
    val tmp = Files.createTempFile("out-", ".csv")
    Files.delete(tmp)
    CsvWriter.writeAll(tmp, s, Iterator(batch))
    val content = Files.readString(tmp)
    assertEquals("id,name\n1,\n,bob\n", content)
  }

  @Test def roundtripThroughCsvReader(): Unit = {
    val s = Schema(Field("id", DataType.IntType), Field("score", DataType.DoubleType), Field("name", DataType.StringType))
    val rows = Seq(
      Seq(1, 9.5, "alice"),
      Seq(2, 7.25, "bob, jr."),
      Seq(3, 0.0, "with \"quote\"")
    )
    val batch = makeBatch(s, rows)
    val tmp = Files.createTempFile("out-", ".csv")
    Files.delete(tmp)
    CsvWriter.writeAll(tmp, s, Iterator(batch))

    val r = CsvReader.fromPath(tmp.toString, CsvOptions())
    assertEquals(s.length, r.schema.length)
    assertEquals(DataType.IntType, r.schema.fields(0).dataType)
    assertEquals(DataType.DoubleType, r.schema.fields(1).dataType)
    assertEquals(DataType.StringType, r.schema.fields(2).dataType)
    val out = wholePartition(r)
    assertEquals(3, out.numRows)
    assertEquals(1, out.column(0).asInstanceOf[IntVector].get(0))
    assertEquals(9.5, out.column(1).asInstanceOf[DoubleVector].get(0), 1e-9)
    assertEquals("alice", out.column(2).asInstanceOf[StringVector].get(0))
    assertEquals("bob, jr.", out.column(2).asInstanceOf[StringVector].get(1))
    assertEquals("with \"quote\"", out.column(2).asInstanceOf[StringVector].get(2))
  }

  @Test def abortLeavesNoFileAtTarget(): Unit = {
    val s = Schema(Field("x", DataType.IntType))
    val tmp = Files.createTempFile("out-", ".csv")
    Files.delete(tmp)
    val w = new CsvWriter(tmp, s)
    w.write(makeBatch(s, Seq(Seq(1), Seq(2))))
    w.abort()
    assertFalse(Files.exists(tmp))
  }

  /** A header the charset cannot encode fails the write, and its staged
    * file goes with it: the writer opened the file and then threw writing
    * the header, so the file stayed open and on disk, beside the parts
    * (found by plans/testing/17's leak audit). */
  @Test def aHeaderTheCharsetCannotEncodeLeavesNoStagedFile(): Unit = {
    val dir = Files.createTempDirectory("csv-header-")
    val s = Schema(Field(s"caf${0xe9.toChar}", DataType.IntType))
    val e = assertThrows(classOf[IllegalArgumentException], () => {
      val _ = CsvWriter.writePartitioned(dir, s, IndexedSeq(Iterator(makeBatch(s, Seq(Seq(1))))),
        CsvWriteOptions(charset = StandardCharsets.US_ASCII))
    })
    assertTrue(e.getMessage, e.getMessage.contains("US-ASCII cannot encode"))
    val left = { val l = Files.list(dir); try l.iterator().asScala.map(_.getFileName.toString).toVector finally l.close() }
    assertEquals("no part and no staged file", Vector.empty, left)
  }

  // ---- regressions: plans/robustness/06 ----------------------------------

  private def written(schema: Schema, rows: Seq[Seq[Any]], options: CsvWriteOptions = CsvWriteOptions()): String = {
    val tmp = Files.createTempFile("out-", ".csv")
    Files.delete(tmp)
    CsvWriter.writeAll(tmp, schema, Iterator(makeBatch(schema, rows)), options)
    new String(Files.readAllBytes(tmp), options.charset)
  }

  /** Read back what the writer wrote with the option bag `raw`, the way a
    * DataJob re-reads a task's output. */
  private def roundTrip(schema: Schema, rows: Seq[Seq[Any]], raw: Map[String, String] = Map.empty): Seq[Seq[Any]] = {
    val dir = Files.createTempDirectory("roundtrip-")
    CsvWriter.writePartitioned(dir, schema, IndexedSeq(Iterator(makeBatch(schema, rows))), CsvWriteOptions.fromMap(raw))
    val r = CsvReader.fromPath(dir.toString, CsvOptions.forWrittenFile(raw, schema))
    (0 until r.numPartitions).flatMap(p => r.readPartition(p).flatMap(b => (0 until b.numRows).map(i =>
      (0 until schema.length).map(c => b.column(c).getBoxed(i) match {
        case a: Array[Byte] => a.toSeq
        case v => v
      }))))
  }

  private def failure(body: => Any): String =
    try { body; fail("expected a failure"); "" }
    catch {
      case e: AssertionError => throw e
      case e: IllegalArgumentException => e.getMessage
    }

  /** An empty string and a NULL both used to write as an empty field, so the
    * empty string read back as NULL; a string equal to the null string is
    * quoted now, and only an unquoted one is NULL. */
  @Test def aStringEqualToTheNullStringIsQuoted(): Unit = {
    val s = Schema(Field("s", DataType.StringType), Field("n", DataType.IntType))
    assertEquals("s,n\n\"\",1\n,2\n", written(s, Seq(Seq("", 1), Seq(null, 2))))
    assertEquals(Seq(Seq("", 1), Seq(null, 2)), roundTrip(s, Seq(Seq("", 1), Seq(null, 2))))
    val custom = Map("nullValue" -> "NULL")
    assertEquals("s,n\n\"NULL\",1\nNULL,NULL\n,3\n",
      written(s, Seq(Seq("NULL", 1), Seq(null, null), Seq("", 3)), CsvWriteOptions.fromMap(custom)))
    assertEquals(Seq(Seq("NULL", 1), Seq(null, null), Seq("", 3)),
      roundTrip(s, Seq(Seq("NULL", 1), Seq(null, null), Seq("", 3)), custom))
  }

  /** A NULL in a one-column table writes as a blank line, which the reader
    * used to skip: three rows written, two read back. */
  @Test def aOneColumnTableKeepsItsNullRows(): Unit = {
    val s = Schema(Field("x", DataType.IntType))
    assertEquals(Seq(Seq(1), Seq(null), Seq(3)), roundTrip(s, Seq(Seq(1), Seq(null), Seq(3))))
    val t = Schema(Field("t", DataType.StringType))
    assertEquals(Seq(Seq(null), Seq(""), Seq("a")), roundTrip(t, Seq(Seq(null), Seq(""), Seq("a"))))
    assertEquals(Seq(Seq(null), Seq(""), Seq("a")), roundTrip(t, Seq(Seq(null), Seq(""), Seq("a")), Map("nullValue" -> "NA")))
  }

  /** A BINARY writes as Base64, which the reader could not read back. */
  @Test def aBinaryColumnRoundTrips(): Unit = {
    val s = Schema(Field("b", DataType.BinaryType))
    val rows = Seq(Seq(Array[Byte](1, 2)), Seq(Array[Byte]()), Seq(null), Seq(Array[Byte](-1, 0, -128)))
    assertEquals(Seq(Seq(Seq[Byte](1, 2)), Seq(Seq[Byte]()), Seq(null), Seq(Seq[Byte](-1, 0, -128))), roundTrip(s, rows))
  }

  /** With an escape of its own, the writer escaped the quote but not the escape
    * itself, so the reader took `a\b` for an escaped `b` and a value ending in
    * the escape for an escaped closing quote, which ran into the next field. */
  @Test def theEscapeIsEscaped(): Unit = {
    val s = Schema(Field("s", DataType.StringType), Field("t", DataType.StringType))
    val esc = Map("escape" -> "\\")
    val rows = Seq(Seq("a\\b,c", "x"), Seq("ends\\,", "y"), Seq("q\"\\", "z"), Seq("plain\\", "w"))
    assertEquals("s,t\n\"a\\\\b,c\",x\n\"ends\\\\,\",y\n\"q\\\"\\\\\",z\nplain\\,w\n",
      written(s, rows, CsvWriteOptions.fromMap(esc)))
    assertEquals(rows, roundTrip(s, rows, esc))
  }

  /** A delimiter or quote past ASCII used to throw
    * ArrayIndexOutOfBoundsException from the writer's quoting table. */
  @Test def anyCharacterCanBeTheDelimiterOrQuote(): Unit = {
    val s = Schema(Field("s", DataType.StringType), Field("n", DataType.IntType))
    val opts = Map("delimiter" -> 0xa7.toChar.toString, "quote" -> 0xab.toChar.toString)
    val rows = Seq(Seq("a" + 0xa7.toChar + "b", 1), Seq(s"${0xab.toChar}q", 2), Seq("plain", 3))
    assertEquals(rows, roundTrip(s, rows, opts))
  }

  /** A charset that lacks a character used to write `?` in its place. */
  @Test def aCharacterTheCharsetCannotEncodeFails(): Unit = {
    val s = Schema(Field("id", DataType.IntType), Field("s", DataType.StringType))
    val latin1 = CsvWriteOptions(charset = StandardCharsets.ISO_8859_1)
    assertEquals("id,s\n1,caf" + 0xe9.toChar + "\n", written(s, Seq(Seq(1, "caf" + 0xe9.toChar)), latin1))
    val euro = failure(written(s, Seq(Seq(1, "a"), Seq(2, "5 " + 0x20ac.toChar)), latin1))
    assertTrue(euro, euro.contains("row 2") && euro.contains("'s'") && euro.contains("U+20AC") && euro.contains("ISO-8859-1"))
    // Half of a surrogate pair is no character in any charset.
    val half = failure(written(s, Seq(Seq(1, "x" + 0xd83d.toChar)), CsvWriteOptions()))
    assertTrue(half, half.contains("row 1") && half.contains("surrogate"))
  }

  /** The reader takes a leading U+FEFF for a byte-order mark, so a value that
    * starts with one is quoted. */
  @Test def aValueStartingWithAByteOrderMarkIsQuoted(): Unit = {
    val s = Schema(Field("s", DataType.StringType))
    val bom = s"${0xfeff.toChar}x"
    assertEquals(Seq(Seq(bom)), roundTrip(s, Seq(Seq(bom)), Map("header" -> "false")))
  }

  /** No partitions at all used to write no file, which a reader of the
    * directory cannot open: `No CSV files matched`. */
  @Test def noPartitionsWriteOneEmptyPartFile(): Unit = {
    val s = Schema(Field("x", DataType.IntType))
    val dir = Files.createTempDirectory("no-parts-")
    assertEquals(WrittenParts(Vector("part-00000.csv"), 0L), CsvWriter.writePartitioned(dir, s, IndexedSeq.empty))
    assertEquals("x\n", Files.readString(dir.resolve("part-00000.csv")))
    val r = CsvReader.fromPath(dir.toString, CsvOptions.forWrittenFile(Map.empty, s))
    assertEquals(0, (0 until r.numPartitions).map(p => r.readPartition(p).map(_.numRows).sum).sum)
  }

  /** The files in `dir`, by name, hidden ones too. */
  private def filesIn(dir: Path): Seq[String] = {
    val stream = Files.list(dir)
    try stream.iterator().asScala.map(_.getFileName.toString).toVector.sorted finally stream.close()
  }

  /** A partition whose rows throw. */
  private def failing(after: ColumnarBatch*): Iterator[ColumnarBatch] =
    after.iterator ++ Iterator.continually[ColumnarBatch](throw new IllegalStateException("partition 1 failed")).take(1)

  /** Every part is staged under a hidden name and renamed only once every
    * partition is written, so a partition that fails leaves no part file,
    * staged or committed. Each part was renamed the moment its own partition
    * ended, so `part-00000.csv` stayed beside the failure, and a reader of the
    * directory took it for the output (plans/testing/06). */
  @Test def aPartitionThatFailsLeavesNoPartFile(): Unit = {
    val s = Schema(Field("x", DataType.IntType))
    val dir = Files.createTempDirectory("failed-parts-")
    val thrown =
      try { CsvWriter.writePartitioned(dir, s, IndexedSeq(Iterator(makeBatch(s, Seq(Seq(1)))), failing())); null }
      catch { case e: IllegalStateException => e }
    assertEquals("partition 1 failed", thrown.getMessage)
    assertEquals(Seq.empty, filesIn(dir))
  }

  /** A write names the parts it committed, in partition order, and leaves no
    * staged file behind. */
  @Test def aWriteNamesThePartsItCommitted(): Unit = {
    val s = Schema(Field("x", DataType.IntType))
    val dir = Files.createTempDirectory("written-parts-")
    val written = CsvWriter.writePartitioned(dir, s,
      IndexedSeq(Iterator(makeBatch(s, Seq(Seq(1), Seq(2)))), Iterator.empty, Iterator(makeBatch(s, Seq(Seq(3))))))
    assertEquals(WrittenParts(Vector("part-00000.csv", "part-00001.csv", "part-00002.csv"), 3L), written)
    assertEquals(written.files, filesIn(dir))
  }

  @Test def separatorsThatCannotBeReadBackAreRefused(): Unit = {
    for ((raw, word) <- Seq(
        Map("delimiter" -> ";", "quote" -> ";") -> "both",
        Map("delimiter" -> "\\t", "escape" -> "\\t") -> "both",
        Map("nullValue" -> "a,b") -> "nullValue",
        Map("nullValue" -> "\"x") -> "nullValue",
        Map("lineEnding" -> "|") -> "lineEnding")) {
      val msg = failure(CsvWriteOptions.fromMap(raw))
      assertTrue(s"$raw: $msg", msg.contains(word))
    }
  }

  /** A batch of another schema is refused, and GB18030 encodes every
    * character, so its text is not checked before it is written.
    * (plans/testing/33, W2) */
  @Test def aBatchOfAnotherSchemaIsRefusedAndGb18030IsWrittenUnchecked(): Unit = {
    val s = Schema(Field("x", DataType.IntType))
    val tmp = Files.createTempFile("out-", ".csv")
    Files.delete(tmp)
    val w = new CsvWriter(tmp, s)
    try assertTrue(failure(w.write(makeBatch(Schema(Field("y", DataType.IntType)), Seq(Seq(1))))).startsWith("Batch schema"))
    finally w.abort()
    // A batch whose columns are named as the writer's is written whatever
    // its own schema's types; a first row's empty text is quoted, so it is no
    // blank line; half a surrogate pair is refused.
    val named = new CsvWriter(tmp, s)
    try named.write(makeBatch(Schema(Field("x", DataType.LongType)), Seq(Seq(1L)))) finally named.abort()
    val text1 = Schema(Field("t", DataType.StringType))
    assertEquals("t\n\"\"\nb\n", written(text1, Seq(Seq(""), Seq("b"))))
    assertTrue(failure(written(text1, Seq(Seq(new String(Character.toChars(0xDC00)))))).contains("half of a surrogate pair"))
    assertTrue(failure(written(text1, Seq(Seq("a" + 0xD800.toChar + "b")))).contains("half of a surrogate pair"))
    // With a null string of its own, a header's empty name is quoted all the
    // same, so a one-column header is no blank line a reader skips.
    assertEquals("\"\"\nx\n", written(Schema(Field("", DataType.StringType)), Seq(Seq("x")),
      CsvWriteOptions(nullValue = "NULL")))
    val gb = java.nio.charset.Charset.forName("GB18030")
    val text = Schema(Field("s", DataType.StringType))
    assertEquals("s\n" + "caf" + new String(Character.toChars(0xE9)) + "\n",
      written(text, Seq(Seq("caf" + new String(Character.toChars(0xE9)))), CsvWriteOptions(charset = gb)))
  }

  /** A writer aborted after it committed deletes the file it committed: a
    * partitioned write that fails once a part committed takes the part back
    * (plans/testing/33: the coverage run met this in some runs, by the order
    * a failing write's partitions finished, and not in others). */
  @Test def anAbortAfterTheCommitDeletesTheCommittedFile(): Unit = {
    val s = Schema(Field("x", DataType.IntType))
    val tmp = Files.createTempFile("out-", ".csv")
    Files.delete(tmp)
    val w = new CsvWriter(tmp, s)
    w.write(makeBatch(s, Seq(Seq(1))))
    assertEquals(1L, w.close())
    assertTrue(Files.exists(tmp))
    w.abort()
    assertFalse(Files.exists(tmp))
  }
}

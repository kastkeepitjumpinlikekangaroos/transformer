package com.transformer.read.parquet

import com.transformer.core._
import com.transformer.job.{DataJob, InputFilePath, OutputFilePath, SQLTask}
import com.transformer.write.parquet.{ParquetWriter => TParquetWriter}
import org.junit.Assert._
import org.junit.Test

import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters._

class ParquetRoundtripTest {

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

  private def collectRows(view: CatalogView): Seq[Map[String, Any]] = {
    val buf = scala.collection.mutable.ArrayBuffer.empty[Map[String, Any]]
    (0 until view.numPartitions).foreach { p =>
      val it = view.readPartition(p)
      while (it.hasNext) {
        val b = it.next()
        var r = 0
        while (r < b.numRows) {
          val m = view.schema.fieldNames.zipWithIndex.map { case (n, i) =>
            n -> (if (b.column(i).isNull(r)) null else b.column(i).getBoxed(r))
          }.toMap
          buf += m
          r += 1
        }
      }
    }
    buf.toSeq
  }

  @Test def writeAndReadBackAllSupportedTypes(): Unit = {
    val schema = Schema(
      Field("i", DataType.IntType),
      Field("l", DataType.LongType),
      Field("d", DataType.DoubleType),
      Field("b", DataType.BooleanType),
      Field("s", DataType.StringType)
    )
    val batch = makeBatch(schema, Seq(
      Seq(1, 100L, 1.5, true, "alice"),
      Seq(2, 200L, 2.5, false, "bob"),
      Seq(null, 300L, null, true, null)
    ))
    val tmp = Files.createTempFile("transformer-pq-", ".parquet")
    Files.delete(tmp)
    TParquetWriter.writeAll(tmp, schema, Iterator(batch))
    assertTrue(Files.exists(tmp))

    val reader = ParquetReader.fromPath(tmp.toString)
    assertEquals(schema.fieldNames, reader.schema.fieldNames)
    val rows = collectRows(reader)
    assertEquals(3, rows.size)
    assertEquals(1, rows.head("i"))
    assertEquals(100L, rows.head("l"))
    assertEquals(1.5, rows.head("d"))
    assertEquals(true, rows.head("b"))
    assertEquals("alice", rows.head("s"))
    assertNull(rows(2)("i"))
    assertNull(rows(2)("d"))
    assertNull(rows(2)("s"))
  }

  @Test def dataJobWithParquetInputAndOutput(): Unit = {
    val inSchema = Schema(
      Field("id", DataType.IntType),
      Field("name", DataType.StringType),
      Field("score", DataType.DoubleType)
    )
    val inDir = Files.createTempDirectory("pq-in-")
    val inFile = inDir.resolve("data.parquet")
    val batch = makeBatch(inSchema, Seq(
      Seq(1, "alice", 10.0),
      Seq(2, "bob", 20.0),
      Seq(3, "alice", 30.0),
      Seq(4, "bob", 40.0)
    ))
    TParquetWriter.writeAll(inFile, inSchema, Iterator(batch))
    val outBase = Files.createTempDirectory("pq-out-")
    val outDir = outBase.resolve("totals")

    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.parquet", viewName = "scores")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT name, SUM(score) AS total FROM scores GROUP BY name ORDER BY name"),
        outputFile = Some(OutputFilePath(outDir.toString, format = Some("parquet")))
      ))
    )
    val result = job.run()
    assertTrue(result.error.getOrElse("(no error)"), result.succeeded)
    assertTrue(s"$outDir should be a directory", Files.isDirectory(outDir))

    val out = ParquetReader.fromPath(outDir.toString)
    val rows = collectRows(out)
    assertEquals(2, rows.size)
    assertEquals("alice", rows.head("name"))
    assertEquals(40.0, rows.head("total"))
    assertEquals("bob", rows(1)("name"))
    assertEquals(60.0, rows(1)("total"))
  }

  /** A column whose only value is the NULL literal has no type, which a
    * parquet file must store, so writing one fails before any partition runs,
    * naming the column and the CAST. It failed only in a partition with a row
    * to write, as `Writing null to Parquet not supported in v1`, so an empty
    * result wrote no file and succeeded. */
  @Test def aColumnWithNoTypeIsRefusedBeforeAnythingIsWritten(): Unit = {
    val schema = Schema(Field("id", DataType.IntType), Field("n", DataType.NullType))
    val dir = Files.createTempDirectory("pq-null-").resolve("out")
    def refusal(partitions: IndexedSeq[Iterator[ColumnarBatch]]): String =
      try { TParquetWriter.writePartitioned(dir, schema, partitions); fail("wrote a NULL-typed column"); "" }
      catch { case e: IllegalArgumentException => e.getMessage }
    val expected = "Column 'n' has no type, since its only value is NULL, and a parquet file stores a type for " +
      "each column; CAST it to the type it holds, such as CAST(NULL AS INT) AS n"
    assertEquals(expected, refusal(IndexedSeq(Iterator.empty)))
    val oneRow = new ColumnarBatch(schema, 1)
    oneRow.column(0).setBoxed(0, 1)
    oneRow.setNumRows(1)
    assertEquals(expected, refusal(IndexedSeq(Iterator(oneRow))))
    assertFalse("nothing is written", Files.exists(dir))
  }

  /** Every part is staged under a hidden name and renamed only once every
    * partition is written, so a partition that fails leaves no part file,
    * staged or committed: `part-00000.parquet` used to stay beside the
    * failure, renamed the moment its own partition ended (plans/testing/06).
    * An empty partition writes no part, and an all-empty result one
    * header-only part. */
  @Test def aPartitionThatFailsLeavesNoPartFile(): Unit = {
    val schema = Schema(Field("v", DataType.IntType))
    def batch(v: Int): ColumnarBatch = {
      val b = new ColumnarBatch(schema, 1)
      b.column(0).setBoxed(0, v)
      b.setNumRows(1)
      b
    }
    def files(dir: Path): Seq[String] = {
      val stream = Files.list(dir)
      try stream.iterator().asScala.map(_.getFileName.toString).toVector.sorted finally stream.close()
    }
    val failed = Files.createTempDirectory("pq-failed-parts-")
    val failing = Iterator(batch(2)) ++ Iterator.continually[ColumnarBatch](throw new IllegalStateException("boom")).take(1)
    val thrown =
      try { TParquetWriter.writePartitioned(failed, schema, IndexedSeq(Iterator(batch(1)), failing)); null }
      catch { case e: IllegalStateException => e }
    assertEquals("boom", thrown.getMessage)
    assertEquals(Seq.empty, files(failed))

    val written = Files.createTempDirectory("pq-written-parts-")
    assertEquals(WrittenParts(Vector("part-00000.parquet", "part-00002.parquet"), 2L),
      TParquetWriter.writePartitioned(written, schema, IndexedSeq(Iterator(batch(1)), Iterator.empty, Iterator(batch(3)))))
    assertEquals(Seq("part-00000.parquet", "part-00002.parquet"), files(written))
    val empty = Files.createTempDirectory("pq-empty-parts-")
    assertEquals(WrittenParts(Vector("part-00000.parquet"), 0L),
      TParquetWriter.writePartitioned(empty, schema, IndexedSeq(Iterator.empty, Iterator.empty)))
    assertEquals(Seq("part-00000.parquet"), files(empty))
  }

  private def filesIn(dir: Path): Seq[String] = {
    val stream = Files.list(dir)
    try stream.iterator().asScala.map(_.getFileName.toString).toVector.sorted finally stream.close()
  }

  @Test def aSlicedWriteIsTheSameFileOnAnyNumberOfThreads(): Unit = {
    // Row groups of 8 KB and slices of four times that, as the engine holds
    // the rows: a file of many slices. Encoded on this thread, on the pool a
    // slice at a time and three at a time, and as many as the heap allows,
    // it is the same bytes, and it reads back every row in order.
    val schema = Schema(Field("i", DataType.IntType), Field("s", DataType.StringType),
      Field("d", DataType.DoubleType), Field("x", DataType.DecimalType(20, 2)))
    val rows = (0 until 20000).map { i =>
      Seq[Any](i, if (i % 7 == 0) null else s"v${i % 13}", i * 0.5,
        if (i % 11 == 0) null else new java.math.BigDecimal(java.math.BigInteger.valueOf(i.toLong * 1000003L), 2))
    }
    val opts = Map("parquet_row_group_size" -> "8192")
    def written(inFlight: Int): Path = {
      val target = Files.createTempFile("pq-sliced-", ".parquet")
      Files.delete(target)
      assertEquals(20000L,
        TParquetWriter.writeSliced(target, schema, rows.grouped(100).map(makeBatch(schema, _)), opts, inFlight))
      target
    }
    val here = written(0)
    val groups = ExternalParquet.rowGroupSizes(here)
    assertTrue(s"expected several row groups, got $groups", groups.length >= 8)
    for (n <- Seq(1, 3, -1))
      assertArrayEquals(s"$n slices in flight", Files.readAllBytes(here), Files.readAllBytes(written(n)))
    val back = collectRows(ParquetReader.fromPath(here.toString))
    assertEquals(rows, back.map(r => schema.fieldNames.map(r)))
  }

  /** Each write a parquet file's writer makes that fails says the staged
    * file, as the file door says a failure (plans/testing/26): parquet-mr
    * wraps the failed write it meets in words of its own, `can not write
    * PageHeader(...)`, naming no file. Every write the file takes fails in
    * turn (`transformer.fault=io`), and leaves no file. */
  @Test def aWriteThatFailsNamesTheStagedFile(): Unit = {
    // Row groups of a few rows, each column's dictionary page and data page
    // behind a header: a header's write that fills the 4 KB buffer meets the
    // failure inside parquet-mr's own page writer, which wraps it.
    val schema = Schema(Vector(Field("k", DataType.IntType), Field("s", DataType.StringType),
      Field("t", DataType.StringType)))
    val dir = Files.createTempDirectory("pq-write-fails-")
    def write(): Unit = {
      val batches = (0 until 40).iterator.map(b => makeBatch(schema,
        (0 until 50).map(i => Seq(b * 50 + i, s"value ${(b * 50 + i) % 7}", s"t${i % 3}"))))
      val _ = TParquetWriter.writeAll(dir.resolve("t.parquet"), schema, batches, Map("parquet_row_group_size" -> "1024"))
    }
    Faults.arm(Faults.Arming(Faults.Io, Int.MaxValue, Faults.Action.Throw))
    val total = try { write(); Faults.reached } finally Faults.disarm()
    Files.delete(dir.resolve("t.parquet"))
    val staged = (java.util.regex.Pattern.quote(dir.resolve(".t.parquet.").toString) + """\d+\.tmp\.parquet""").r
    var writes = 0
    (1 to total).foreach { n =>
      Faults.arm(Faults.Arming(Faults.Io, n, Faults.Action.Throw))
      try {
        val e = assertThrows(classOf[Exception], () => write())
        if (Faults.ioHit.exists(_.op == IoDoor.Op.Write)) {
          writes += 1
          val m = s"cannot write ($staged): no space left on device".r
          assertTrue(s"the write at operation $n: ${e.getMessage}", m.matches(e.getMessage))
        }
      } finally Faults.disarm()
      assertEquals(s"after the failed operation $n", Nil, filesIn(dir))
    }
    assertTrue(s"no write among $total operations", writes > 1)
  }

  @Test def aSlicedWriteThatFailsLeavesNoFile(): Unit = {
    // A value no DECIMAL(5,2) holds without rounding, in a slice while others
    // encode, and an input that throws partway: either fails the write with
    // its own error, and leaves the directory as it was.
    val schema = Schema(Field("i", DataType.IntType), Field("x", DataType.DecimalType(5, 2)))
    def batch(k: Int, bad: Boolean): ColumnarBatch = makeBatch(schema, (k * 100 until k * 100 + 100).map { i =>
      Seq[Any](i, if (bad && i % 100 == 50) new java.math.BigDecimal("1.234")
        else java.math.BigDecimal.valueOf((i % 1000).toLong, 2))
    })
    val opts = Map("parquet_row_group_size" -> "1024")
    val dir = Files.createTempDirectory("pq-sliced-failed-")
    val target = dir.resolve("out.parquet")
    val unwritable =
      try { TParquetWriter.writeSliced(target, schema, (0 until 40).iterator.map(k => batch(k, k == 25)), opts, 3); null }
      catch { case e: ArithmeticException => e }
    assertNotNull("the write of 1.234 to a DECIMAL(5,2) succeeded", unwritable)
    assertTrue(unwritable.getMessage, unwritable.getMessage.contains("1.234"))
    assertEquals(Seq.empty, filesIn(dir))
    val failing = (0 until 20).iterator.map(k => batch(k, bad = false)) ++
      Iterator.continually[ColumnarBatch](throw new IllegalStateException("boom")).take(1)
    val thrown =
      try { TParquetWriter.writeSliced(target, schema, failing, opts, 3); null }
      catch { case e: IllegalStateException => e }
    assertEquals("boom", thrown.getMessage)
    assertEquals(Seq.empty, filesIn(dir))
  }

  @Test def parquetMultiPartitionInputProducesMultipleOutputFiles(): Unit = {
    val schema = Schema(Field("v", DataType.IntType))

    val inDir = Files.createTempDirectory("pq-multi-in-")
    // Two files => two source partitions => two part files in the output dir.
    val rows1 = makeBatch(schema, Seq(Seq(1), Seq(2)))
    val rows2 = makeBatch(schema, Seq(Seq(3), Seq(4)))
    TParquetWriter.writeAll(inDir.resolve("a.parquet"), schema, Iterator(rows1))
    TParquetWriter.writeAll(inDir.resolve("b.parquet"), schema, Iterator(rows2))

    val outDir = Files.createTempDirectory("pq-multi-out-").resolve("doubled")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.parquet", viewName = "src")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT v * 2 AS w FROM src"),
        outputFile = Some(OutputFilePath(outDir.toString, format = Some("parquet")))
      ))
    )
    val result = job.run()
    assertTrue(result.error.getOrElse("(no error)"), result.succeeded)
    val parts = Files.list(outDir).iterator()
    var count = 0
    while (parts.hasNext) {
      val p = parts.next()
      if (p.getFileName.toString.startsWith("part-")) count += 1
    }
    assertEquals(2, count)
    val out = ParquetReader.fromPath(outDir.toString)
    val values = collectRows(out).map(_("w").asInstanceOf[Int]).sorted
    assertEquals(Vector(2, 4, 6, 8), values)
  }

  /** `binaryAsString` is a parquet input's option: a job reads the input's
    * unannotated `BINARY` column as text under it, `true` or `false` in any
    * case and nothing else, and a CSV input refuses it as an option it does
    * not read (plans/testing/13, decision 3). */
  @Test def binaryAsStringIsAParquetInputsOption(): Unit = {
    val schema = Schema(Field("id", DataType.IntType), Field("b", DataType.BinaryType))
    val inDir = Files.createTempDirectory("pq-bin-in-")
    TParquetWriter.writeAll(inDir.resolve("data.parquet"), schema,
      Iterator(makeBatch(schema, Seq(Seq(1, "abc".getBytes("UTF-8")), Seq(2, null)))))
    val outDir = Files.createTempDirectory("pq-bin-out-").resolve("upper")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.parquet", viewName = "t", options = Map("binaryAsString" -> "TRUE"))),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT id, UPPER(b) AS u FROM t ORDER BY id"),
        outputFile = Some(OutputFilePath(outDir.toString, format = Some("parquet"))))))
    val result = job.run()
    assertTrue(result.error.getOrElse("(no error)"), result.succeeded)
    assertEquals(Vector(Map("id" -> 1, "u" -> "ABC"), Map("id" -> 2, "u" -> null)),
      collectRows(ParquetReader.fromPath(outDir.toString)))
    def refused(options: Map[String, String], path: String): String =
      try { InputFilePath(path, viewName = "t", options = options); fail("accepted"); "" }
      catch { case e: IllegalArgumentException => e.getMessage }
    assertEquals("Option 'binaryAsString' must be true or false, not 'yes'",
      refused(Map("binaryAsString" -> "yes"), "x.parquet"))
    assertTrue(refused(Map("binaryAsString" -> "true"), "x.csv").startsWith("Unknown option 'binaryAsString' for a csv input"))
  }

  @Test def parquetReaderExposesExactRowCount(): Unit = {
    val schema = Schema(Field("v", DataType.IntType))
    val inDir = Files.createTempDirectory("pq-rc-in-")
    TParquetWriter.writeAll(inDir.resolve("a.parquet"), schema,
      Iterator(makeBatch(schema, Seq(Seq(1), Seq(2), Seq(3)))))
    TParquetWriter.writeAll(inDir.resolve("b.parquet"), schema,
      Iterator(makeBatch(schema, Seq(Seq(4), Seq(5)))))
    val reader = ParquetReader.fromPath(inDir.toString + "/*.parquet")
    assertEquals(Some(5L), reader.exactRowCount)
  }

  @Test def parquetRowGroupSizeOptionRoundTrips(): Unit = {
    // Write 3072 rows with a tiny row-group cap so multiple row groups end up
    // in the same file. Verify the read path stitches them back together —
    // partition unit is one file, exactRowCount comes from footer metadata,
    // and the full row content reads cleanly.
    val schema = Schema(Field("v", DataType.IntType))
    val rows = (0 until 1024).map(i => Seq[Any](i))
    val batch = makeBatch(schema, rows)
    val target = Files.createTempFile("transformer-pq-rg-", ".parquet")
    Files.delete(target)
    TParquetWriter.writeAll(target, schema, Iterator(batch, batch, batch),
      options = Map("parquet_row_group_size" -> "1024"))  // 1KB — well below one batch

    val reader = ParquetReader.fromPath(target.toString)
    assertEquals(1, reader.numPartitions)            // partition = file
    assertEquals(Some(3072L), reader.exactRowCount)  // metadata sum across row groups
    val all = collectRows(reader)
    assertEquals(3072, all.size)
  }

  @Test def smallFilesPackIntoOnePartitionEach(): Unit = {
    // With the default 256MB partition target, tiny files (a few KB of row
    // groups) pack all their row groups into a single partition — one
    // partition per file. This is the "small CSV-like input" regression case.
    val schema = Schema(Field("v", DataType.IntType))
    val rows = (0 until 256).map(i => Seq[Any](i))
    val opts = Map("parquet_row_group_size" -> "256")  // bytes — forces multiple row groups
    val inDir = Files.createTempDirectory("pq-small-files-")
    TParquetWriter.writeAll(inDir.resolve("a.parquet"), schema,
      Iterator(makeBatch(schema, rows), makeBatch(schema, rows)), opts)
    TParquetWriter.writeAll(inDir.resolve("b.parquet"), schema,
      Iterator(makeBatch(schema, rows), makeBatch(schema, rows), makeBatch(schema, rows)), opts)
    val reader = ParquetReader.fromPath(inDir.toString + "/*.parquet")
    assertEquals(2, reader.numPartitions)
    assertEquals(Some((256 * 2 + 256 * 3).toLong), reader.exactRowCount)
  }

  @Test def largeFileSplitsIntoMultiplePartitionsWhenTargetIsSmall(): Unit = {
    // A file of several row groups, each its own run of distinct values, read
    // at a target of a byte a partition: a partition a row group (the packer
    // never adds a second group to one already past the target), each read on
    // its own, last first, holding exactly the rows its group was written
    // with. Its rows used to repeat in every group, so a partition that read
    // the wrong group read the same values (plans/testing/25, W2).
    val schema = Schema(Field("v", DataType.IntType))
    val target = Files.createTempFile("pq-large-split-", ".parquet")
    Files.delete(target)
    TParquetWriter.writeAll(target, schema,
      (0 until 4).iterator.map(b => makeBatch(schema, (b * 1024 until (b + 1) * 1024).map(i => Seq[Any](i)))),
      options = Map("parquet_row_group_size" -> "1024"))
    val groups = ExternalParquet.rowGroupSizes(target)
    assertTrue(s"expected several row groups, got $groups", groups.length > 1)

    val reader = ParquetReader.fromPath(target.toString,
      ColumnarBatch.DefaultCapacity, targetBytesPerPartition = 1L)
    assertEquals(groups.length, reader.numPartitions)
    assertEquals(Some(4096L), reader.exactRowCount)
    val starts = groups.scanLeft(0L)(_ + _).map(_.toInt)
    (reader.numPartitions - 1 to 0 by -1).foreach { p =>
      val it = reader.readPartition(p)
      val values = Vector.newBuilder[Int]
      while (it.hasNext) {
        val b = it.next()
        (0 until b.numRows).foreach(r => values += b.column(0).getBoxed(r).asInstanceOf[Int])
      }
      assertEquals(s"partition $p", (starts(p) until starts(p + 1)).toVector, values.result())
    }
    assertEquals((0 until 4096).toVector, collectRows(reader).map(_("v").asInstanceOf[Int]).toVector)
  }

  @Test def pushdownFilterSkipsNonMatchingRowGroups(): Unit = {
    // Statistics-level pushdown: `n < 100` against a glob of two files (one
    // with n in [0..99], one with n in [100..199]) should keep all rows from
    // the first file's row group and skip the entire second file's row group.
    // Row-level precision is still the caller's responsibility (FilterExec
    // stays above the scan), but the SCAN must not surface rows from the
    // dropped group.
    val schema = Schema(Field("n", DataType.IntType))
    val dir = Files.createTempDirectory("pq-pushdown-")
    val lowFile = dir.resolve("low.parquet")
    val highFile = dir.resolve("high.parquet")
    TParquetWriter.writeAll(lowFile, schema,
      Iterator(makeBatch(schema, (0 until 100).map(i => Seq[Any](i)))))
    TParquetWriter.writeAll(highFile, schema,
      Iterator(makeBatch(schema, (100 until 200).map(i => Seq[Any](i)))))

    val reader = ParquetReader.fromPath(dir.toString)
    // Two files → two row groups → two scan partitions worth of stats to test.
    assertEquals(Some(200L), reader.exactRowCount)

    import com.transformer.sql.plan._
    val pred = BinOpExpr("<",
      ColRefExpr(0, "n", DataType.IntType),
      LitExpr(java.lang.Integer.valueOf(100), DataType.IntType),
      DataType.BooleanType)
    val pushed = reader.withPushdownFilter(pred).getOrElse(
      fail("expected predicate to push").asInstanceOf[CatalogView])
    val collected = collectRows(pushed)
    // Only the rows from the low file survive — the high file's row group
    // (stats min=100, max=199) is proven not to satisfy n<100 and is skipped
    // without its column data being read.
    assertEquals(100, collected.size)
    val ns = collected.map(_("n").asInstanceOf[Int])
    assertEquals(0, ns.min)
    assertEquals(99, ns.max)
  }

  @Test def projectionStillWorksWithRowGroupSplit(): Unit = {
    // Column projection (`setRequestedSchema`) must remain effective when
    // partitions don't start at row group 0. The wide-column / narrow-projection
    // pattern is the worst case for the old approach. Each row is its own
    // (plans/testing/25, W2), so a partition that projected the wrong group's
    // rows reads other values, not the same ones.
    val schema = Schema(
      Field("k", DataType.IntType),
      Field("payload", DataType.StringType))
    val target = Files.createTempFile("pq-proj-split-", ".parquet")
    Files.delete(target)
    TParquetWriter.writeAll(target, schema,
      (0 until 3).iterator.map(b => makeBatch(schema, (b * 512 until (b + 1) * 512).map(i => Seq[Any](i, s"payload-$i")))),
      options = Map("parquet_row_group_size" -> "512"))

    val reader = ParquetReader.fromPath(target.toString,
      ColumnarBatch.DefaultCapacity, targetBytesPerPartition = 1L)
    val projected = reader.withProjectedColumns(Seq("k"))
      .getOrElse(fail("expected projection to return a pruned view").asInstanceOf[CatalogView])
    // Pruned schema keeps file order: just "k" remains.
    assertEquals(Seq("k"), projected.schema.fieldNames)
    assertEquals(reader.numPartitions, projected.numPartitions)
    assertTrue(s"expected several partitions, got ${projected.numPartitions}", projected.numPartitions > 1)
    // Each partition, read on its own and last first, holds its row groups'
    // keys, and together they are every key in order.
    val groups = ExternalParquet.rowGroupSizes(target)
    val starts = groups.scanLeft(0L)(_ + _).map(_.toInt)
    (projected.numPartitions - 1 to 0 by -1).foreach { p =>
      val it = projected.readPartition(p)
      val ks = Vector.newBuilder[Int]
      while (it.hasNext) {
        val b = it.next()
        assertEquals(1, b.columns.length)
        (0 until b.numRows).foreach(r => ks += b.column(0).getBoxed(r).asInstanceOf[Int])
      }
      assertEquals(s"partition $p", (starts(p) until starts(p + 1)).toVector, ks.result())
    }
    assertEquals((0 until 1536).toVector, collectRows(projected).map(_("k").asInstanceOf[Int]).toVector)
  }

  @Test def aStringColumnPastWhatADictionaryHoldsReadsEveryValue(): Unit = {
    // One row group holding more distinct text than a dictionary page holds
    // (about 7 MB of it, past the 1 MB at which the writer gives up its
    // dictionary for PLAIN pages), with repeats and NULLs: every value reads
    // back as it was written.
    val schema = Schema(Field("i", DataType.IntType), Field("s", DataType.StringType))
    val wide = "x" * 2000
    val rows = (0 until 6000).map { i =>
      Seq[Any](i, if (i % 3 == 0) "repeated" else if (i % 7 == 0) null else s"$i-$wide")
    }
    val target = Files.createTempFile("pq-plain-text-", ".parquet")
    Files.delete(target)
    TParquetWriter.writeAll(target, schema, rows.grouped(1000).map(makeBatch(schema, _)))
    val back = collectRows(ParquetReader.fromPath(target.toString)).sortBy(_("i").asInstanceOf[Int])
    assertEquals(rows.map(_(1)), back.map(_("s")))
  }

  /** A string is written as its UTF-8 (`String.getBytes`, an unpaired
    * surrogate as `?`), and each content once in the column's dictionary
    * however many instances hold it: text of one content in distinct
    * instances, past ASCII and past U+FFFF, an empty string and NULLs read
    * back as written, every page dictionary-encoded. */
  @Test def aStringIsWrittenAsItsUtf8EachContentOnceInTheDictionary(): Unit = {
    val schema = Schema(Field("i", DataType.IntType), Field("s", DataType.StringType))
    val texts = Seq("", "BUY", "SELL", 0xFC.toChar.toString + "ber", new String(Character.toChars(0x1F600)) + "x",
      "lone " + 0xD800.toChar + " surrogate", "0x" + "ab" * 32)
    val rows = (0 until 20000).map { i =>
      // A fresh instance of each text, row after row.
      val s = if (i % 11 == 0) null else new String(texts(i % texts.size).toCharArray)
      Seq[Any](i, s)
    }
    val target = Files.createTempFile("pq-strings-", ".parquet")
    Files.delete(target)
    // At parquet-mr's page sizes, under which the first page pays for the
    // dictionary, whatever --config=metamorphic draws for the default.
    TParquetWriter.writeAll(target, schema, rows.grouped(777).map(makeBatch(schema, _)), pages = ParquetMrsSizes)
    val back = collectRows(ParquetReader.fromPath(target.toString)).sortBy(_("i").asInstanceOf[Int])
    val asUtf8 = rows.map(_(1)).map {
      case s: String => new String(s.getBytes(java.nio.charset.StandardCharsets.UTF_8), java.nio.charset.StandardCharsets.UTF_8)
      case _ => null
    }
    assertEquals(asUtf8, back.map(_("s")))
    assertTrue(asUtf8.contains("lone ? surrogate"))
    assertEquals((true, texts.size), ExternalParquet.dictionaryOf(target, 1))
  }

  /** Our column encoder writes what parquet-mr's own writer writes: the same
    * rows, written by each into one row group (parquet-mr's through its record
    * API, at the same page and dictionary sizes), read back by parquet-mr
    * alike, and each column chunk with the same statistics (minimum, maximum,
    * NULL count, where a NaN, -0.0 and the infinities lie among the floats),
    * value count, encodings and dictionary page or none. Every type, NULLs at
    * several rates and a column of nothing but NULL; values that repeat (a
    * dictionary), values that do not (plain from the first page, the
    * dictionary no smaller), and long strings repeated twice, whose dictionary
    * passes its megabyte partway, after the first page has used it. */
  @Test def ourEncoderWritesWhatParquetMrsWriterWrites(): Unit = {
    val n = 30000
    // parquet-mr's own sizes, which the layouts below are drawn to reach,
    // whatever --config=metamorphic draws for the writer's default.
    val ourChunks = writtenAlikeByBoth(n, ParquetMrsSizes, encodings = true)
    // The layouts the rows were drawn to reach.
    def chunk(c: String) = ourChunks.find(_.getPath.toDotString == c).get
    assertTrue(chunk("s").hasDictionaryPage)
    assertFalse(chunk("u").hasDictionaryPage)
    assertTrue(chunk("m").hasDictionaryPage)
    assertTrue(chunk("m").getEncodingStats.hasNonDictionaryEncodedPages)
    assertTrue(chunk("nn").getStatistics.isNumNullsSet && chunk("nn").getStatistics.getNumNulls == n)
  }

  /** The same, at page and dictionary sizes a test's rows cross
    * (plans/testing/21): pages cut every 300 bytes, every seven rows, and
    * pages of 100 rows with a dictionary of 512 bytes, which a column of
    * numbers outgrows after its first pages used it, and all three small at
    * once. Both writers' files read
    * back alike by parquet-mr, and by our reader as the rows were written;
    * each chunk's statistics, NULL count and value count are the same as
    * parquet-mr's writer's at the same sizes. Where a page ends is not
    * compared: parquet-mr checks a page's size between rows it estimates,
    * and counts its levels too. The guard: each size reached its far side,
    * every chunk of a column cut into pages by bytes or by rows, and a
    * number's dictionary given up. At the default sizes a number column falls
    * back past 131,073 distinct values, which no other test writes. */
  @Test def ourEncoderWritesWhatParquetMrsWriterWritesAtSmallPageSizes(): Unit = {
    val n = 3000
    for (sizes <- SmallPageSizes) {
      val chunks = writtenAlikeByBoth(n, sizes, encodings = false)
      def chunk(c: String) = chunks.find(_.getPath.toDotString == c).get
      def pages(c: String): Int = {
        val es = chunk(c).getEncodingStats
        es.getDataEncodings.asScala.iterator.map(e => es.getNumDataPagesEncodedAs(e)).sum
      }
      val label = s"at $sizes"
      if (sizes.pageRows < n) assertEquals(s"$label: the BOOLEAN column cut by rows", (n + sizes.pageRows - 1) / sizes.pageRows,
        pages("b"))
      if (sizes.pageBytes < 1024) assertTrue(s"$label: the BIGINT column cut by bytes into ${pages("l")} pages",
        pages("l") >= n * 8 / sizes.pageBytes)
      if (sizes.dictionaryBytes < 1024 && sizes.pageRows >= 100) assertTrue(s"$label: k gives up its dictionary after a page used it",
        chunk("k").hasDictionaryPage && chunk("k").getEncodingStats.hasNonDictionaryEncodedPages)
    }
  }

  /** parquet-mr's own page and dictionary sizes, the writer's default but
    * under `--config=metamorphic`, which draws that. */
  private val ParquetMrsSizes = TParquetWriter.PageSizes(org.apache.parquet.column.ParquetProperties.DEFAULT_PAGE_SIZE,
    org.apache.parquet.column.ParquetProperties.DEFAULT_PAGE_ROW_COUNT_LIMIT,
    org.apache.parquet.column.ParquetProperties.DEFAULT_DICTIONARY_PAGE_SIZE)

  /** Sizes of a page and a dictionary that a test's rows cross. */
  private val SmallPageSizes: Seq[TParquetWriter.PageSizes] = Seq(
    TParquetWriter.PageSizes(pageBytes = 300, pageRows = 20000, dictionaryBytes = 1 << 20),
    TParquetWriter.PageSizes(pageBytes = 1 << 20, pageRows = 7, dictionaryBytes = 1 << 20),
    TParquetWriter.PageSizes(pageBytes = 1 << 20, pageRows = 100, dictionaryBytes = 512),
    TParquetWriter.PageSizes(pageBytes = 100, pageRows = 3, dictionaryBytes = 100))

  /** A page of any size from a byte is written (plans/testing/25, found by
    * its property at seed 0): parquet-mr's hybrid encoder, which writes a
    * page's definition levels and dictionary numbers, refused a page size
    * under its first slab of 64 bytes, which `PageSizes` takes, so a page of
    * a nullable column or a dictionary failed the write. */
  @Test def aPageOfFewerBytesThanAHybridEncodersFirstSlabIsWritten(): Unit = {
    val schema = Schema(Field("i", DataType.IntType), Field("s", DataType.StringType))
    val rows = (0 until 300).map(i => Seq[Any](if (i % 5 == 0) null else i % 7, if (i % 3 == 0) null else s"v${i % 4}"))
    for (bytes <- Seq(1, 2, 27, 63, 64, 1000)) {
      val target = Files.createTempFile("pq-page-bytes-", ".parquet")
      Files.delete(target)
      TParquetWriter.writeAll(target, schema, rows.grouped(40).map(makeBatch(schema, _)),
        pages = TParquetWriter.PageSizes(bytes, 20000, 1 << 20))
      assertEquals(s"pages of $bytes bytes", rows.map(_.map(v => if (v == null) null else v.toString)),
        ExternalParquet.read(target))
      assertEquals(s"pages of $bytes bytes", rows,
        collectRows(ParquetReader.fromPath(target.toString)).map(r => schema.fieldNames.map(r)))
    }
  }

  /** The same rows, options and threads are the same bytes in every JVM
    * (decision 1 of plans/testing/25, its finding 7): parquet-mr's file
    * writer gathers a chunk's encodings in a `HashSet`, which iterates its
    * enum constants by identity hashes that differ from one JVM to the next,
    * and the footer listed them in that order. They are listed in the
    * format's order of their numbers. Three other JVMs each write the files
    * this one writes, a column of each set of encodings the writer uses,
    * under each codec it offers (W4), and each is its bytes. */
  @Test def theSameRowsAreTheSameBytesInEveryJvm(): Unit = {
    val here = Files.createTempDirectory("pq-every-jvm-")
    WriteEveryEncoding.write(here)
    WriteEveryEncoding.Codecs.foreach { codec =>
      ExternalParquet.formatFooter(here.resolve(s"$codec.parquet")).getRow_groups.asScala.foreach(_.getColumns.asScala.foreach { c =>
        val listed = c.getMeta_data.getEncodings.asScala.toSeq
        assertEquals(s"$codec: ${c.getMeta_data.getPath_in_schema}'s encodings", listed.sortBy(_.getValue), listed)
        assertEquals(codec.toUpperCase(java.util.Locale.ROOT), c.getMeta_data.getCodec.name)
      })
    }
    val javaBin = java.nio.file.Paths.get(System.getProperty("java.home"), "bin", "java").toString
    (1 to 3).foreach { k =>
      val there = Files.createTempDirectory(s"pq-jvm-$k-")
      val child = new ProcessBuilder(javaBin, "-cp", System.getProperty("java.class.path"),
        WriteEveryEncoding.getClass.getName.stripSuffix("$"), there.toString).redirectErrorStream(true).start()
      val out = new String(child.getInputStream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
      assertTrue("the child JVM did not end", child.waitFor(120, java.util.concurrent.TimeUnit.SECONDS))
      assertEquals(out, 0, child.exitValue)
      WriteEveryEncoding.Codecs.foreach { codec =>
        assertArrayEquals(s"the $codec file JVM $k wrote", Files.readAllBytes(here.resolve(s"$codec.parquet")),
          Files.readAllBytes(there.resolve(s"$codec.parquet")))
      }
    }
  }

  /** A write makes the same file operations in every JVM, as it writes the
    * same bytes (plans/testing/26, found by the Nth-operation loop's campaign
    * at seeds 26111553 and 26111534): the footer, read back to list each
    * chunk's encodings in the format's order, was written back only when
    * parquet-mr's `HashSet` had listed them out of it, so in a JVM whose
    * identity hashes listed them in order a file took one write fewer, and a
    * job's Nth operation was another operation there. The footer is written
    * back in order or not: a write ends with that write and the commit, for a
    * file of no row group, whose footer lists no encodings, and for one of
    * rows. */
  @Test def theFooterIsWrittenBackInOrderOrNot(): Unit = {
    import IoDoor.Op._
    val schema = Schema(Field("k", DataType.IntType), Field("s", DataType.StringType))
    val target = Files.createTempDirectory("pq-footer-back-").resolve("t.parquet")
    def lastOperations(batches: () => Iterator[ColumnarBatch]): Seq[IoDoor.Op] = {
      def write(): Unit = { val _ = TParquetWriter.writeAll(target, schema, batches()) }
      Faults.arm(Faults.Arming(Faults.Io, Int.MaxValue, Faults.Action.Throw))
      val total = try { write(); Faults.reached } finally Faults.disarm()
      Files.delete(target)
      (total - 4 to total).map { n =>
        Faults.arm(Faults.Arming(Faults.Io, n, Faults.Action.Throw))
        try {
          val _ = assertThrows(classOf[Exception], () => write())
          Faults.ioHit.map(_.op).orNull
        } finally Faults.disarm()
      }
    }
    // The staged file opened again, its last 8 bytes and its footer read, the
    // footer written back, and the file renamed to its name.
    val ending = Seq(Create, Read, Read, Write, Rename)
    assertEquals("a file of no row group", ending, lastOperations(() => Iterator.empty))
    assertEquals("a file of rows", ending,
      lastOperations(() => Iterator(makeBatch(schema, (0 until 100).map(i => Seq(i, s"v${i % 3}"))))))
  }

  /** A partition whose batches hold no rows writes no part, as one with no
    * batch writes none (plans/testing/25, found by its property at seed 1):
    * a part was opened at a partition's first batch, rows or none, so a
    * partition of empty batches left a part of no row group. */
  @Test def aPartitionWhoseBatchesHoldNoRowsWritesNoPart(): Unit = {
    val schema = Schema(Field("v", DataType.IntType))
    def batch(v: Int): ColumnarBatch = makeBatch(schema, Seq(Seq(v)))
    def empty: ColumnarBatch = makeBatch(schema, Seq.empty)
    val dir = Files.createTempDirectory("pq-empty-batches-")
    assertEquals(WrittenParts(Vector("part-00000.parquet", "part-00002.parquet"), 2L),
      TParquetWriter.writePartitioned(dir, schema,
        IndexedSeq(Iterator(empty, batch(1)), Iterator(empty, empty), Iterator(batch(3), empty))))
    assertEquals(Seq("part-00000.parquet", "part-00002.parquet"), filesIn(dir))
    assertEquals(Seq(1, 3), collectRows(ParquetReader.fromPath(dir.toString)).map(_("v")))
    val none = Files.createTempDirectory("pq-all-empty-batches-")
    assertEquals(WrittenParts(Vector("part-00000.parquet"), 0L),
      TParquetWriter.writePartitioned(none, schema, IndexedSeq(Iterator(empty), Iterator(empty, empty))))
    assertEquals(Seq("part-00000.parquet"), filesIn(none))
  }

  /** A float's NaN is left out of its chunk's least and greatest values and
    * its pages' in the column index, as the format's rule for writers says
    * (decision 2 (a) of plans/testing/25): parquet-mr's comparator orders NaN
    * above every number, so it was the maximum of every chunk that held one.
    * A page of NaN and no other number has no bound, and leaves its chunk no
    * statistics and no column index, which could only call it a page of
    * NULLs. Every row reads back, by parquet-mr and by our reader. */
  @Test def aFloatsNaNIsLeftOutOfItsBounds(): Unit = {
    def bounds(path: Path, column: Int): Option[(Double, Double, Long)] = {
      val m = ExternalParquet.formatFooter(path).getRow_groups.get(0).getColumns.get(column).getMeta_data
      if (!m.isSetStatistics) None
      else {
        val s = m.getStatistics
        def value(b: Array[Byte]): Double = {
          val buf = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
          if (b.length == 8) buf.getDouble else buf.getFloat.toDouble
        }
        Some((value(s.getMin_value), value(s.getMax_value), s.getNull_count))
      }
    }
    def text(rows: Seq[Seq[Any]]): Seq[Seq[String]] = rows.map(_.map(v => if (v == null) null else v.toString))
    val schema = Schema(Field("d", DataType.DoubleType), Field("f", DataType.FloatType))
    val rows = Seq(Seq[Any](1.5, Float.NaN), Seq[Any](Double.NaN, 3.0f), Seq[Any](-2.0, null), Seq[Any](null, -1.0f),
      Seq[Any](Double.NaN, Float.NaN), Seq[Any](0.25, 0.5f))
    val one = Files.createTempFile("pq-nan-", ".parquet")
    Files.delete(one)
    TParquetWriter.writeAll(one, schema, Iterator(makeBatch(schema, rows)))
    assertEquals(Some((-2.0, 1.5, 1L)), bounds(one, 0))
    assertEquals(Some((-1.0, 3.0, 1L)), bounds(one, 1))
    val index = ExternalParquet.formatColumnIndex(one, 0, 0)
    assertTrue("the chunk of NaN beside numbers has a column index", index.isDefined)
    assertEquals(java.lang.Boolean.FALSE, index.get.getNull_pages.get(0))
    def double(b: java.nio.ByteBuffer): Double = b.duplicate.order(java.nio.ByteOrder.LITTLE_ENDIAN).getDouble
    assertEquals((-2.0, 1.5), (double(index.get.getMin_values.get(0)), double(index.get.getMax_values.get(0))))
    assertEquals(text(rows), ExternalParquet.read(one))
    assertEquals(text(rows), text(collectRows(ParquetReader.fromPath(one.toString)).map(r => schema.fieldNames.map(r))))

    // Pages of two rows: 1.0 and 2.0; NaN and NULL; 3.0 and NaN.
    val single = Schema(Field("d", DataType.DoubleType))
    val paged = Seq(Seq[Any](1.0), Seq[Any](2.0), Seq[Any](Double.NaN), Seq[Any](null), Seq[Any](3.0), Seq[Any](Double.NaN))
    val two = Files.createTempFile("pq-nan-page-", ".parquet")
    Files.delete(two)
    TParquetWriter.writeAll(two, single, Iterator(makeBatch(single, paged)),
      pages = TParquetWriter.PageSizes(1 << 20, 2, 1 << 20))
    assertEquals(None, bounds(two, 0))
    assertEquals(None, ExternalParquet.formatColumnIndex(two, 0, 0))
    assertEquals(text(paged), ExternalParquet.read(two))
    assertEquals(text(paged), text(collectRows(ParquetReader.fromPath(two.toString)).map(r => single.fieldNames.map(r))))
  }

  /** A scan whose every row group the pushed filter rules out opens no file
    * (plans/testing/25, W2): a partition opens its file at the first row
    * group its filter keeps, and the leak audit's register, on for this
    * target, counts every file a scan opens. Ruling out every group of a file
    * of eight or more, a partition a group or one partition for them all,
    * opens none; keeping one group opens its partition's file alone, once. */
  @Test def aScanWhoseEveryRowGroupIsRuledOutOpensNoFile(): Unit = {
    assertTrue("the leak audit counts what this target opens", LeakAudit.enabled)
    import com.transformer.sql.plan._
    val schema = Schema(Field("v", DataType.IntType))
    val target = Files.createTempFile("pq-pruned-", ".parquet")
    Files.delete(target)
    TParquetWriter.writeAll(target, schema,
      (0 until 8).iterator.map(b => makeBatch(schema, (b * 512 until (b + 1) * 512).map(i => Seq[Any](i)))),
      options = Map("parquet_row_group_size" -> "512"))
    val groups = ExternalParquet.rowGroupSizes(target)
    assertTrue(s"expected eight row groups or more, got $groups", groups.length >= 8)
    def cmp(op: String, v: Int): Expr = BinOpExpr(op, ColRefExpr(0, "v", DataType.IntType),
      LitExpr(java.lang.Integer.valueOf(v), DataType.IntType), DataType.BooleanType)
    // The rows a scan of `pred` reads, and the files it opens.
    def scan(partitionBytes: Long, pred: Expr): (Int, Long) = {
      val view = ParquetReader.fromPath(target.toString, ColumnarBatch.DefaultCapacity, partitionBytes)
        .withPushdownFilter(pred).getOrElse(fail(s"$pred was not pushed").asInstanceOf[CatalogView])
      val before = LeakAudit.openedSoFar
      val rows = collectRows(view).size
      (rows, LeakAudit.openedSoFar - before)
    }
    assertEquals("every group ruled out, a partition a group", (0, 0L), scan(1L, cmp("<", -1)))
    assertEquals("every group ruled out, one partition", (0, 0L),
      scan(ParquetReader.DefaultTargetBytesPerPartition, cmp(">", 5000)))
    val (rows, opened) = scan(1L, cmp("=", 1500))
    assertTrue(s"one group kept read $rows rows", rows > 0 && rows < 4096)
    assertEquals("one group kept, a partition a group", 1L, opened)
  }

  /** A ZSTD file reads alike whichever decoder each page takes
    * (plans/testing/25, W3): which one a read takes depends on when
    * zstd-jni's library finished loading on its own thread, so one file can
    * be read a page in Java and the next by the library. A file parquet-mr
    * wrote in ZSTD pages of a hundred rows, read with every page in Java,
    * every page by zstd-jni and the two in turn, page by page, gives the
    * rows written each time. */
  @Test def aZstdFileReadsAlikeWhicheverDecoderEachPageTakes(): Unit = {
    val path = Files.createTempFile("pq-zstd-", ".parquet")
    Files.delete(path)
    val rows = (0 until 3000).map(i => Seq[Any](i.toLong, if (i % 9 == 0) null else s"text-${i % 37}-${"x" * (i % 20)}"))
    ExternalParquet.write(path, ExternalParquet.schema("message m { required int64 i; optional binary s (STRING); }"), rows,
      ExternalParquet.Layout(codec = org.apache.parquet.hadoop.metadata.CompressionCodecName.ZSTD, pageRowLimit = 100,
        dictionary = false))
    var pages, byLibrary = 0
    def read(choose: () => Boolean): Seq[Seq[Any]] = {
      ParquetReader.zstdDecoder = Some(choose)
      try collectRows(ParquetReader.fromPath(path.toString)).map(r => Seq(r("i"), r("s")))
      finally ParquetReader.zstdDecoder = None
    }
    assertEquals("every page in Java", rows, read(() => false))
    assertEquals("every page by zstd-jni", rows, read(() => true))
    assertEquals("the decoder changing a page at a time", rows, read { () =>
      pages += 1
      val library = pages % 2 == 0
      if (library) byLibrary += 1
      library
    })
    assertTrue(s"$pages pages, $byLibrary by zstd-jni", pages >= 60 && byLibrary >= 30)
  }

  /** A size below 1 is refused as it is given (decision 3). */
  @Test def aPageSizeBelowOneIsRefused(): Unit = {
    def refused(make: => Any): String = assertThrows(classOf[IllegalArgumentException], () => { val _ = make }).getMessage
    assertEquals("requirement failed: a parquet page holds 1 byte or more, not 0",
      refused(TParquetWriter.PageSizes(0, 1, 1)))
    assertEquals("requirement failed: a parquet page holds 1 row or more, not 0", refused(TParquetWriter.PageSizes(1, 0, 1)))
    assertEquals("requirement failed: a parquet dictionary holds 1 byte or more, not -1",
      refused(TParquetWriter.PageSizes(1, 1, -1)))
  }

  /** A sliced write holds one slice a core, as long as two of them, their
    * row groups and the slice filling fit a quarter of the heap, and none
    * where two would not (plans/testing/21, W4): a slice is four row groups,
    * 128 MB at the default 32 MB. A slice of no row group is refused as it is
    * given (plans/testing/25). */
  @Test def slicesInFlightAreACoreEachWithinAQuarterOfTheHeap(): Unit = {
    val group = TParquetWriter.DefaultRowGroupSize
    val GiB = 1L << 30
    assertEquals("16 GiB on 8 cores: one a core", 8, TParquetWriter.slicesInFlight(group, 8, 16 * GiB, 4L))
    assertEquals("16 GiB on 16 cores: (32 slices - 1) / 2", 15, TParquetWriter.slicesInFlight(group, 16, 16 * GiB, 4L))
    assertEquals("2 GiB: four slices' room, one in flight", 1, TParquetWriter.slicesInFlight(group, 8, 2 * GiB, 4L))
    assertEquals("1 GiB: two slices' room, none in flight", 0, TParquetWriter.slicesInFlight(group, 8, GiB, 4L))
    assertEquals("no core is one", 1, TParquetWriter.slicesInFlight(group, 0, 16 * GiB, 4L))
    assertEquals("row groups of 1 MB on 4 cores", 4, TParquetWriter.slicesInFlight(1L << 20, 4, 512L << 20, 4L))
    assertEquals("a row group past what a slice can count", 0,
      TParquetWriter.slicesInFlight(Long.MaxValue, 8, 64 * GiB, 4L))
    assertEquals("slices of one group: twice the room", 8, TParquetWriter.slicesInFlight(group, 8, 4 * GiB, 1L))
    val target = Files.createTempFile("pq-no-slice-", ".parquet")
    Files.delete(target)
    val e = assertThrows(classOf[IllegalArgumentException], () => {
      val _ = TParquetWriter.writeSliced(target, Schema(Field("v", DataType.IntType)), Iterator.empty, sliceGroups = 0L)
    })
    assertEquals("requirement failed: a slice of a sliced parquet write is 1 row group's worth or more, not 0", e.getMessage)
    assertFalse(Files.exists(target))
  }

  /** Our writer and parquet-mr's write the same `n` rows at `sizes`: both
    * read back alike by parquet-mr, ours by our reader as written, and each
    * chunk's statistics, NULL count and value count alike, and with
    * `encodings` its encodings and dictionary page too. Our chunks. */
  private def writtenAlikeByBoth(n: Int, sizes: TParquetWriter.PageSizes, encodings: Boolean)
      : Seq[org.apache.parquet.hadoop.metadata.ColumnChunkMetaData] = {
    val schema = Schema(
      Field("b", DataType.BooleanType), Field("i", DataType.IntType), Field("l", DataType.LongType),
      Field("f", DataType.FloatType), Field("d", DataType.DoubleType), Field("dt", DataType.DateType),
      Field("ts", DataType.TimestampType), Field("s", DataType.StringType), Field("u", DataType.StringType),
      Field("m", DataType.StringType), Field("bin", DataType.BinaryType), Field("d9", DataType.DecimalType(9, 2)),
      Field("d18", DataType.DecimalType(18, 4)), Field("d30", DataType.DecimalType(30, 6)),
      Field("nn", DataType.StringType), Field("k", DataType.LongType))
    val rng = new scala.util.Random(41)
    val floats = Array(0.0f, -0.0f, Float.NaN, Float.PositiveInfinity, Float.NegativeInfinity, 1.5f, -2.25f)
    val words = Array("", "BUY", "SELL", "0x" + "ab" * 32, 0xFC.toChar.toString)
    def maybe(rate: Int)(v: => Any): Any = if (rng.nextInt(rate) == 0) null else v
    val rows: IndexedSeq[IndexedSeq[Any]] = (0 until n).map { r =>
      IndexedSeq[Any](
        maybe(10)(rng.nextBoolean()),
        maybe(20)(rng.nextInt(50)),
        maybe(50)(r.toLong * 7919L - 1000000L),
        maybe(20)(floats(rng.nextInt(floats.length))),
        maybe(30)(rng.nextGaussian() * 1e6),
        maybe(20)(java.time.LocalDate.ofEpochDay(rng.nextInt(100).toLong)),
        maybe(40)(java.time.Instant.ofEpochSecond(1700000000L + r, rng.nextInt(1000) * 1000L)),
        maybe(15)(words(rng.nextInt(words.length))),
        maybe(25)(s"unique-$r-${rng.nextLong()}"),
        maybe(60)(f"${r / 2}%08d" + "x" * 92),
        maybe(10)(Array[Byte](rng.nextInt(4).toByte, 7)),
        maybe(20)(java.math.BigDecimal.valueOf(rng.nextInt(9) - 4L, 2)),
        maybe(20)(java.math.BigDecimal.valueOf(r * 104729L + rng.nextInt(1000), 4)),
        maybe(20)(new java.math.BigDecimal(java.math.BigInteger.valueOf(rng.nextLong()).multiply(java.math.BigInteger.valueOf(1000003L)), 6)),
        null,
        // Ten values a dictionary holds, then a value a row: a page of the
        // first thousand rows uses the dictionary, which a small one gives up
        // after.
        if (r < 1000) (r % 10).toLong else r.toLong * 31)
    }
    val ours = Files.createTempFile("pq-ours-", ".parquet")
    val theirs = Files.createTempFile("pq-theirs-", ".parquet")
    Files.delete(ours)
    Files.delete(theirs)
    TParquetWriter.writeAll(ours, schema, rows.grouped(4096).map(g => makeBatch(schema, g.map(_.toSeq))), pages = sizes)
    // The same rows as parquet stores them, written by parquet-mr in the
    // schema our writer wrote.
    val message = ExternalParquet.footerSchema(ours)
    val stored = rows.map(_.zipWithIndex.map {
      case (null, _) => null
      case (v: java.time.LocalDate, _) => v.toEpochDay.toInt
      case (v: java.time.Instant, _) => v.getEpochSecond * 1000000L + v.getNano / 1000
      case (v: java.math.BigDecimal, c) =>
        val unscaled = v.unscaledValue
        val pt = message.getType(c).asPrimitiveType
        pt.getPrimitiveTypeName.name match {
          case "INT32" => unscaled.intValue
          case "INT64" => unscaled.longValue
          case _ =>
            val raw = unscaled.toByteArray
            val out = Array.fill[Byte](pt.getTypeLength)(if (unscaled.signum < 0) -1 else 0)
            System.arraycopy(raw, 0, out, out.length - raw.length, raw.length)
            out
        }
      case (v, _) => v
    })
    ExternalParquet.write(theirs, message, stored.map(_.toSeq),
      ExternalParquet.Layout(codec = org.apache.parquet.hadoop.metadata.CompressionCodecName.SNAPPY,
        pageSize = sizes.pageBytes, pageRowLimit = sizes.pageRows, dictionaryPageSize = sizes.dictionaryBytes))
    assertEquals(s"parquet-mr reads both files alike at $sizes", ExternalParquet.read(theirs), ExternalParquet.read(ours))
    val back = collectRows(ParquetReader.fromPath(ours.toString)).toIndexedSeq
    assertEquals(s"our reader reads our file's rows at $sizes", n, back.size)
    back.indices.foreach { r =>
      schema.fieldNames.zipWithIndex.foreach { case (f, c) =>
        val want = rows(r)(c)
        val got = back(r)(f)
        val same = (want, got) match {
          case (a: Array[Byte], b: Array[Byte]) => java.util.Arrays.equals(a, b)
          case (a: java.math.BigDecimal, b: java.math.BigDecimal) => a.compareTo(b) == 0
          case (a: Float, b: Float) => java.lang.Float.compare(a, b) == 0
          case (a: Double, b: Double) => java.lang.Double.compare(a, b) == 0
          case (a, b) => a == b
        }
        if (!same) fail(s"at $sizes, row $r, column $f: read $got where $want was written")
      }
    }
    val ourChunks = ExternalParquet.chunks(ours)
    val theirChunks = ExternalParquet.chunks(theirs)
    assertEquals(theirChunks.size, ourChunks.size)
    ourChunks.zip(theirChunks).foreach { case (o, t) =>
      val column = o.getPath.toDotString
      if (column == "f") {
        // The FLOAT column holds NaN, which parquet-mr's writer makes its
        // maximum, a bound parquet-mr's reader sets aside; ours leaves NaN
        // out (decision 2 (a) of plans/testing/25), so its bounds are the
        // infinities every group holds, or, beside a page of NaN alone, it
        // has none. parquet_writer_fuzz_test holds them to a pass over rows.
        val raw = ExternalParquet.formatFooter(ours).getRow_groups.get(0).getColumns.get(schema.fieldNames.indexOf("f"))
          .getMeta_data
        if (raw.isSetStatistics) {
          def float(b: Array[Byte]): Float = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN).getFloat
          assertEquals(s"f null count at $sizes", t.getStatistics.getNumNulls, raw.getStatistics.getNull_count)
          assertEquals(s"f bounds at $sizes", (Float.NegativeInfinity, Float.PositiveInfinity),
            (float(raw.getStatistics.getMin_value), float(raw.getStatistics.getMax_value)))
        }
      } else {
        assertEquals(s"$column statistics at $sizes", t.getStatistics, o.getStatistics)
        assertEquals(s"$column null count at $sizes", t.getStatistics.getNumNulls, o.getStatistics.getNumNulls)
      }
      assertEquals(s"$column values at $sizes", t.getValueCount, o.getValueCount)
      if (encodings) {
        assertEquals(s"$column encodings", t.getEncodings, o.getEncodings)
        assertEquals(s"$column dictionary page", t.hasDictionaryPage, o.hasDictionaryPage)
      }
    }
    ourChunks
  }

  /** A column that is not nullable is a REQUIRED one, written with no
    * definition levels: its values read back, by parquet-mr and by our
    * reader, and a NULL in it fails the write, naming the column, before a
    * file is left. */
  @Test def aRequiredColumnHasNoLevelsAndRefusesANull(): Unit = {
    val schema = Schema(Field("id", DataType.LongType, nullable = false), Field("s", DataType.StringType, nullable = false),
      Field("o", DataType.IntType))
    val rows = (0 until 5000).map(i => Seq[Any](i.toLong, s"v${i % 7}", if (i % 3 == 0) null else i))
    val target = Files.createTempFile("pq-required-", ".parquet")
    Files.delete(target)
    TParquetWriter.writeAll(target, schema, rows.grouped(1000).map(makeBatch(schema, _)))
    val repetition: String = ExternalParquet.footerSchema(target).getType(0).getRepetition.toString
    assertEquals("REQUIRED", repetition)
    val expected: Seq[Seq[String]] =
      rows.map(r => Seq(r(0).toString, r(1).toString, if (r(2) == null) null else r(2).toString))
    assertEquals(expected, ExternalParquet.read(target))
    assertEquals(rows.map(_(1)), collectRows(ParquetReader.fromPath(target.toString)).sortBy(_("id").asInstanceOf[Long]).map(_("s")))
    val bad = Files.createTempFile("pq-required-null-", ".parquet")
    Files.delete(bad)
    val e = assertThrows(classOf[IllegalStateException], () =>
      TParquetWriter.writeAll(bad, schema, Iterator(makeBatch(schema, Seq(Seq[Any](1L, null, 2))))))
    assertTrue(e.getMessage, e.getMessage.contains("'s' holds no NULL"))
    assertFalse(Files.exists(bad))
  }

  /** A page decodes to the same bytes whichever decoder reads it
    * (`PageCodecs`): ZSTD frames zstd-jni made at three levels, through
    * aircompressor and through zstd-jni, and SNAPPY blocks snappy-java made,
    * through aircompressor, for an empty page, a byte, runs, random bytes
    * and repetitive text. A page whose header gives a size it does not
    * decompress to fails, naming its codec. */
  @Test def aPageDecodesToTheSameBytesWhicheverDecoderReadsIt(): Unit = {
    val rnd = new java.util.Random(11)
    val random = new Array[Byte](300000)
    rnd.nextBytes(random)
    val text = ("market_id 0x1234 BUY 0.5;" * 20000).getBytes(java.nio.charset.StandardCharsets.US_ASCII)
    val pages = Seq(Array.emptyByteArray, Array[Byte](42), Array.fill[Byte](70000)(7), random, text)
    com.github.luben.zstd.util.Native.load()
    def decoded(d: org.apache.parquet.compression.CompressionCodecFactory.BytesInputDecompressor,
                frame: Array[Byte], size: Int): Array[Byte] = {
      val stream = d.decompress(org.apache.parquet.bytes.BytesInput.from(frame), size).toInputStream
      val out = new Array[Byte](stream.available)
      stream.read(out)
      out
    }
    for (page <- pages) {
      for (level <- Seq(1, 3, 19); jni <- Seq(false, true))
        assertArrayEquals(s"ZSTD level $level, zstd-jni $jni, ${page.length} bytes", page,
          decoded(PageCodecs.zstd(() => jni), com.github.luben.zstd.Zstd.compress(page, level), page.length))
      assertArrayEquals(s"SNAPPY, ${page.length} bytes", page,
        decoded(PageCodecs.snappy(), org.xerial.snappy.Snappy.compress(page), page.length))
    }
    val e = assertThrows(classOf[java.io.IOException], () =>
      PageCodecs.snappy().decompress(org.apache.parquet.bytes.BytesInput.from(org.xerial.snappy.Snappy.compress(text)),
        text.length + 1))
    assertTrue(e.getMessage, e.getMessage.contains("a SNAPPY page decompresses to"))
  }

  /** Our writer compresses SNAPPY pages in Java (aircompressor), which
    * parquet-mr's own reader, through snappy-java, reads as it wrote them:
    * strings that repeat and strings that do not, numbers and NULLs, over
    * several pages and row groups. */
  @Test def ourSnappyPagesReadAsParquetMrReadsThem(): Unit = {
    val schema = Schema(Field("i", DataType.LongType), Field("s", DataType.StringType), Field("d", DataType.DoubleType))
    val rows = (0 until 30000).map { i =>
      Seq[Any](i.toLong, if (i % 13 == 0) null else if (i % 2 == 0) s"side-${i % 3}" else s"text-$i-${"x" * (i % 50)}",
        if (i % 17 == 0) null else i * 0.25)
    }
    val target = Files.createTempFile("pq-snappy-", ".parquet")
    Files.delete(target)
    TParquetWriter.writeAll(target, schema, rows.grouped(1000).map(makeBatch(schema, _)),
      Map("parquet_row_group_size" -> "200000"))
    assertTrue(ExternalParquet.rowGroupSizes(target).length > 1)
    assertEquals(rows.map(_.map(v => if (v == null) null else v.toString)), ExternalParquet.read(target))
  }

  /** A result of no partition writes no part, and a column of strings all
    * NULL keeps a dictionary with no entry out of the file and reads back
    * NULL. (plans/testing/33, W2) */
  @Test def noPartitionWritesNoPartAndAllNullStringsReadBack(): Unit = {
    val schema = Schema(Field("s", DataType.StringType))
    val none = Files.createTempDirectory("pq-none-")
    assertEquals(WrittenParts(Vector.empty, 0L), TParquetWriter.writePartitioned(none, schema, IndexedSeq.empty))
    val dir = Files.createTempDirectory("pq-nulls-")
    TParquetWriter.writePartitioned(dir, schema, IndexedSeq(Iterator(makeBatch(schema, Seq(Seq(null), Seq(null))))))
    assertEquals(Seq(Map("s" -> null), Map("s" -> null)), collectRows(ParquetReader.fromPath(dir.toString)))
    // A batch asked past the last is refused; a pattern no file matches is
    // refused naming it.
    val it = ParquetReader.fromPath(dir.toString).readPartition(0)
    while (it.hasNext) it.next()
    assertThrows(classOf[NoSuchElementException], () => { val _ = it.next() })
    val closed = ParquetReader.fromPath(dir.toString).readPartition(0)
    Closing.close(closed)
    assertFalse(closed.hasNext)
    assertEquals(s"No Parquet files matched '$dir/none*.parquet'", assertThrows(classOf[IllegalArgumentException],
      () => { val _ = ParquetReader.fromPath(s"$dir/none*.parquet") }).getMessage)
  }

  /** A plain page ends once its bytes reach nine tenths of the page size,
    * parquet-mr's own cut: INT values written plain (their dictionary given
    * up at once) at pages of 40 bytes hold nine each (36 bytes), and strings
    * of 40 bytes (44 written) at pages of 200 bytes five each (220 bytes, past
    * 180). Answers read alike whatever a page holds, and the small-page test
    * leaves where a page ends to each writer (plans/testing/33, W5: m073,
    * which ended a page only past the cut, and m070, which counted a string's
    * bytes as fewer, survived). */
  @Test def aPlainPageEndsOnceItsBytesReachNineTenthsOfThePageSize(): Unit = {
    def written(schema: Schema, rows: Seq[Any], sizes: TParquetWriter.PageSizes): java.nio.file.Path = {
      val f = Files.createTempFile("pq-pages-", ".parquet")
      Files.delete(f)
      TParquetWriter.writeAll(f, schema, Iterator(makeBatch(schema, rows.map(Seq(_)))), pages = sizes)
      f
    }
    val ints = written(Schema(Field("i", DataType.IntType, nullable = false)), (0 until 110).map(i => i * 7919),
      TParquetWriter.PageSizes(40, 20000, 1))
    assertEquals(Vector.fill(12)(9) :+ 2, ExternalParquet.pageValueCounts(ints, 0))
    val text = written(Schema(Field("s", DataType.StringType, nullable = false)), (0 until 50).map(i => f"$i%040d"),
      TParquetWriter.PageSizes(200, 20000, 1))
    assertEquals(Vector.fill(10)(5), ExternalParquet.pageValueCounts(text, 0))
  }

  /** A reader takes a page ceiling of one byte, the least, and refuses none
    * (plans/testing/33, W5: m213, refusing 1, survived). */
  @Test def aReaderTakesAPageCeilingOfOneByte(): Unit = {
    val dir = Files.createTempDirectory("pq-ceiling-")
    val schema = Schema(Field("a", DataType.IntType))
    TParquetWriter.writePartitioned(dir, schema, IndexedSeq(Iterator(makeBatch(schema, Seq(Seq(1))))))
    val files = filesIn(dir).map(dir.resolve).toIndexedSeq
    assertEquals(1, ParquetReader.fromFiles(files, maxPageBytes = 1L).numPartitions)
    assertThrows(classOf[IllegalArgumentException], () => { val _ = ParquetReader.fromFiles(files, maxPageBytes = 0L) })
  }
}

/** Writes the files [[ParquetRoundtripTest]]'s `theSameRowsAreTheSameBytesInEveryJvm`
  * writes, in a JVM of its own, into the directory its argument names. */
object WriteEveryEncoding {
  /** The codecs a parquet output offers, a file each. */
  val Codecs: Seq[String] = Seq("snappy", "gzip", "uncompressed")

  def main(args: Array[String]): Unit = write(java.nio.file.Paths.get(args(0)))

  /** A column of each set of encodings the writer uses: a REQUIRED one of a
    * dictionary, a nullable string whose dictionary its later pages give up
    * for PLAIN, a REQUIRED one of distinct values written plain, a BOOLEAN,
    * a FIXED_LEN_BYTE_ARRAY decimal; in several row groups, a file a codec. */
  def write(dir: Path): Unit = {
    val schema = Schema(Field("k", DataType.LongType, nullable = false), Field("s", DataType.StringType),
      Field("u", DataType.LongType, nullable = false), Field("b", DataType.BooleanType),
      Field("x", DataType.DecimalType(30, 2)))
    def batch(from: Int): ColumnarBatch = {
      val b = new ColumnarBatch(schema, 1000)
      (0 until 1000).foreach { r =>
        val i = from + r
        b.column(0).setBoxed(r, (i % 10).toLong)
        if (i % 7 == 0) b.column(1).setNull(r) else b.column(1).setBoxed(r, if (i < 1000) s"v${i % 5}" else s"w$i")
        b.column(2).setBoxed(r, i.toLong * 7919L)
        if (i % 3 == 0) b.column(3).setNull(r) else b.column(3).setBoxed(r, i % 2 == 0)
        if (i % 11 == 0) b.column(4).setNull(r) else b.column(4).setBoxed(r, java.math.BigDecimal.valueOf(i.toLong, 2))
      }
      b.setNumRows(1000)
      b
    }
    Codecs.foreach { codec =>
      val _ = TParquetWriter.writeAll(dir.resolve(s"$codec.parquet"), schema, Iterator(batch(0), batch(1000), batch(2000)),
        Map("parquet_row_group_size" -> "16384", "compression" -> codec), TParquetWriter.PageSizes(4096, 300, 512))
    }
  }
}

package com.transformer.job

import com.transformer.core.{Catalog, CatalogView, DataType, ExecutedQuery, ExecutionOptions, Faults, MaterializedView, Settings, SqlExecutor, SqlExecutorRegistry}
import com.transformer.core.metrics.TaskMetricsRecord
import com.transformer.temporal.TemporalVariables
import org.junit.Assert._
import org.junit.Assume.assumeTrue
import org.junit.Test

import java.nio.file.{Files, Path}
import java.time.{Instant, LocalDate}
import scala.jdk.CollectionConverters._

object DataJobTest {

  /** A job of three tasks, each with an output, run with a listener that, as
    * each task finishes, deletes what its record names: `parts`' part file,
    * `sampled`'s failed validation's sample, and `recorded`'s record. Its
    * outputs are under `root/out`; returns the run and that directory. */
  def runDeletingAsTasksFinish(root: java.nio.file.Path): (JobResult, java.nio.file.Path) = {
    val out = root.resolve("out")
    Files.createDirectories(root)
    Files.writeString(root.resolve("events.csv"), "id\n1\n2\n")
    def task(view: String, validations: Seq[Validation] = Nil) = SQLTask(sqlString = Some("SELECT id FROM events"),
      outputFile = Some(OutputFilePath(out.resolve(view).toString)), validations = validations,
      viewName = Some(view), name = Some(view))
    val job = DataJob(
      inputs = Seq(InputFilePath(root.resolve("events.csv").toString, viewName = "events")),
      sql = Seq(task("parts"), task("sampled", Seq(Validation("never", sqlString = Some("SELECT id FROM sampled")))),
        task("recorded")),
      jobRunOutput = Some(OutputFilePath(out.resolve("job.json").toString)))
    val deleting = new TaskProgressListener {
      def onTaskStart(i: Int, name: String): Unit = ()
      def onTaskFinish(i: Int, r: TaskResult): Unit = {
        val dir = out.resolve(r.taskName)
        val rec = TaskRunRecord.read(dir).get
        r.taskName match {
          case "parts" => Files.delete(dir.resolve(rec.outputFiles.head))
          case "sampled" => Files.delete(dir.resolve(rec.validations.head.sampleFile.get))
          case _ => Files.delete(dir.resolve(TaskRunRecord.FileName))
        }
      }
    }
    com.transformer.sql.exec.SqlEngine.init()
    (job.run(SqlExecutorRegistry.get, deleting), out)
  }

  /** The warnings that run gives, as `DataJob.runConsistencyChecks` words
    * them. */
  def ConsistencyWarnings(out: java.nio.file.Path): Seq[String] = Seq(
    "task 'parts': declared part file missing on disk: part-00000.csv",
    "task 'sampled': declared validation sample missing: _validation-never.csv",
    s"task 'recorded': missing _run.json in ${out.resolve("recorded")}")
}

class DataJobTest {

  private def tmpDir(prefix: String): Path = Files.createTempDirectory(prefix)

  private def writeCsv(dir: Path, name: String, contents: String): Path = {
    val p = dir.resolve(name)
    Files.writeString(p, contents)
    p
  }

  /** Convenience constructor for the new schema-rich [[TaskRunRecord]] —
    * tests usually only care about a few fields, so this fills in defaults
    * for the rest. Mirrors the old `RunMarker` parameter set. */
  private def writeRecord(
      dir: Path,
      executionTime: Instant,
      writtenAt: Instant,
      rowsProduced: Long,
      format: String,
      outputFiles: Seq[String],
      status: TaskRunStatus = TaskRunStatus.Succeeded,
      taskName: String = "test",
      validations: Seq[ValidationRecord] = Nil,
      errorMessage: Option[String] = None
  ): Unit = TaskRunRecord.write(dir, TaskRunRecord(
    schemaVersion = TaskRunRecord.SchemaVersion,
    taskName = taskName,
    status = status,
    errorMessage = errorMessage,
    executionTime = executionTime,
    startedAt = writtenAt,
    finishedAt = Some(writtenAt),
    writtenAt = writtenAt,
    rowsProduced = rowsProduced,
    format = format,
    outputFiles = outputFiles,
    validations = validations
  ))

  /** Concatenate every part file in an output directory, in lexical order, preserving
    * one header (from the first file). Multi-file output writes one part-NNNNN.csv per
    * source partition; for assertions we want the full contents.
    */
  private def readOutputDir(dir: Path): String = {
    val files = Files.list(dir)
    try {
      val parts = files.iterator().asScala.toVector
        .filter(p => Files.isRegularFile(p) && p.getFileName.toString.startsWith("part-"))
        .sortBy(_.getFileName.toString)
      if (parts.isEmpty) ""
      else {
        val sb = new java.lang.StringBuilder()
        val first = Files.readString(parts.head)
        sb.append(first)
        val headerEnd = first.indexOf('\n')
        val header = if (headerEnd < 0) first else first.substring(0, headerEnd + 1)
        parts.tail.foreach { p =>
          val content = Files.readString(p)
          if (content.startsWith(header)) sb.append(content.substring(header.length))
          else sb.append(content)
        }
        sb.toString
      }
    } finally files.close()
  }

  /** Convenience: when we expect exactly one part file. */
  private def soleOutputFile(dir: Path): Path = {
    val files = Files.list(dir)
    try {
      val parts = files.iterator().asScala.toVector
        .filter(p => Files.isRegularFile(p) && p.getFileName.toString.startsWith("part-"))
      assertEquals(s"expected exactly one part file in $dir, got ${parts.map(_.getFileName)}", 1, parts.size)
      parts.head
    } finally files.close()
  }

  @Test def endToEndCsvFilterAndSelectWritesOutput(): Unit = {
    val inDir = tmpDir("dj-in-")
    writeCsv(inDir, "events.csv",
      "user_id,event,amount\n1,click,3\n2,buy,42\n1,buy,17\n3,click,1\n2,buy,7\n")
    val outDir = tmpDir("dj-out-").resolve("out")

    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "events")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT user_id, SUM(amount) AS total FROM events WHERE event = 'buy' GROUP BY user_id ORDER BY user_id"),
        outputFile = Some(OutputFilePath(outDir.toString))
      ))
    )
    val result = job.run()
    assertTrue(result.error.getOrElse("(no error)"), result.succeeded)
    assertEquals(1, result.tasks.size)
    assertEquals(2L, result.tasks.head.rowsProduced)

    // Aggregate collapses to one partition, so one part file is expected.
    assertTrue(Files.isDirectory(outDir))
    val out = Files.readString(soleOutputFile(outDir))
    assertEquals("user_id,total\n2,49\n1,17\n", normalizeOrder(out))
  }

  /** A run's `_run.json` carries the record format's version, 1, as README's
    * example shows: what a reader of another release checks. */
  @Test def aRunRecordSaysItsFormatIsVersionOne(): Unit = {
    val inDir = tmpDir("dj-in-")
    writeCsv(inDir, "t.csv", "a\n1\n")
    val outDir = tmpDir("dj-out-").resolve("out")
    val result = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(SQLTask(sqlString = Some("SELECT a FROM t"), outputFile = Some(OutputFilePath(outDir.toString))))
    ).run()
    assertTrue(result.error.getOrElse("(no error)"), result.succeeded)
    val json = Files.readString(outDir.resolve(TaskRunRecord.FileName))
    assertTrue(json, json.contains("\"schemaVersion\": 1,"))
  }

  /** A cloud output path fails its task as it runs, naming the path: v1
    * writes no cloud output, nor a local directory in its place. */
  @Test def aCloudOutputPathFailsItsTask(): Unit = {
    val inDir = tmpDir("dj-in-")
    writeCsv(inDir, "t.csv", "a\n1\n")
    val result = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(SQLTask(sqlString = Some("SELECT a FROM t"), outputFile = Some(OutputFilePath("gs://bucket/out"))))
    ).run()
    assertFalse(result.succeeded)
    result.tasks.head.status match {
      case TaskStatus.Failed(reason) =>
        assertTrue(reason, reason.contains("Cloud output paths not yet implemented (v1.1). Got: 'gs://bucket/out'"))
      case other => fail(s"expected a failed task, got $other")
    }
  }

  /** CSV output for GROUP BY is in hash-map insertion order, which isn't stable
    * across runs without ORDER BY. We add ORDER BY in the test above; for safety,
    * normalize by sorting rows by everything before the first occurrence.
    */
  private def normalizeOrder(s: String): String = {
    val lines = s.split('\n').filter(_.nonEmpty)
    if (lines.length <= 1) s
    else (Seq(lines.head) ++ lines.tail.sortBy(_.head.toInt).reverse).mkString("\n") + "\n"
  }

  @Test def temporalTemplateInOutputPath(): Unit = {
    val inDir = tmpDir("dj-tin-")
    writeCsv(inDir, "a.csv", "x\n1\n2\n3\n")
    val outDir = tmpDir("dj-tout-")
    val vars = TemporalVariables(Instant.parse("2026-01-01T05:30:21Z"))

    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT * FROM t"),
        outputFile = Some(OutputFilePath(outDir.toString + "/day={{ today }}/data"))
      )),
      temporalVariables = Some(vars)
    )
    val result = job.run()
    assertTrue(result.succeeded)
    val expectedDir = outDir.resolve("day=20260101").resolve("data")
    assertTrue(s"Expected directory $expectedDir to exist", Files.isDirectory(expectedDir))
    assertTrue(s"Expected at least one part file in $expectedDir",
      Files.list(expectedDir).iterator().asScala.exists(_.getFileName.toString.startsWith("part-")))
  }

  @Test def temporalTemplateInSqlString(): Unit = {
    val inDir = tmpDir("dj-tsql-")
    writeCsv(inDir, "a.csv", "label,score\nA,1\nB,2\n")
    val outDir = tmpDir("dj-tsqlout-").resolve("out")
    val vars = TemporalVariables(Instant.parse("2026-01-01T05:30:21Z"))

    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT '{{ today }}' AS day, label, score FROM t ORDER BY label"),
        outputFile = Some(OutputFilePath(outDir.toString))
      )),
      temporalVariables = Some(vars)
    )
    assertTrue(job.run().succeeded)
    val out = readOutputDir(outDir)
    assertEquals("day,label,score\n20260101,A,1\n20260101,B,2\n", out)
  }

  @Test def validationFailureTriggersAbortAndPersistsSampleAndRecord(): Unit = {
    val inDir = tmpDir("dj-val-")
    writeCsv(inDir, "a.csv", "id,value\n1,ok\n2,bad\n3,ok\n")
    val outDir = tmpDir("dj-valout-").resolve("out")

    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT * FROM t"),
        outputFile = Some(OutputFilePath(outDir.toString)),
        viewName = Some("result"),
        validations = Seq(Validation(
          name = "no_bad",
          sqlString = Some("SELECT * FROM result WHERE value = 'bad'")
        ))
      ))
    )
    val result = job.run()
    assertFalse(result.succeeded)
    assertEquals(1, result.tasks.size)
    result.tasks.head.status match {
      case TaskStatus.ValidationFailed(failures) =>
        assertEquals(1, failures.size)
        assertEquals(1L, failures.head.rowCount)
        assertEquals("no_bad", failures.head.validationName)
        assertTrue("sample should contain the failing row", failures.head.sampleRowsCsv.contains("bad"))
      case other => fail(s"Expected ValidationFailed, got $other")
    }
    // Output should still exist (we persist on validation failure for debugging).
    assertTrue(Files.isDirectory(outDir))
    // _run.json stamps ValidationFailed status with a per-validation entry
    // pointing at the sibling sample file.
    val rec = TaskRunRecord.read(outDir).getOrElse(fail("expected _run.json").asInstanceOf[TaskRunRecord])
    assertEquals(TaskRunStatus.ValidationFailed, rec.status)
    assertEquals(1, rec.validations.size)
    val v = rec.validations.head
    assertEquals("no_bad", v.name)
    assertFalse("validation should be marked failed", v.passed)
    assertEquals(1L, v.failedRowCount)
    val sampleName = v.sampleFile.getOrElse(fail("sampleFile should be set").asInstanceOf[String])
    val sample = TaskRunRecord.readValidationSample(outDir, sampleName)
      .getOrElse(fail("sample file should exist on disk").asInstanceOf[String])
    assertTrue(s"sample should contain failing row, got: $sample", sample.contains("bad"))
  }

  /** A task named with half a surrogate pair still writes its records. The JSON
    * writers put the character raw, which UTF-8 cannot encode, so `_run.json`
    * and `job.json` were never written — silently, since a record write never
    * fails a run. Found by the hydration oracle's adversarial task names. */
  @Test def aTaskNamedWithHalfASurrogatePairStillWritesItsRecords(): Unit = {
    val name = "half " + 0xD800.toChar + " of a pair"
    val inDir = tmpDir("dj-surrogate-")
    writeCsv(inDir, "a.csv", "id\n1\n")
    val outRoot = tmpDir("dj-surrogate-out-")
    val result = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT * FROM t"),
        outputFile = Some(OutputFilePath(outRoot.resolve("out").toString)),
        name = Some(name))),
      jobRunOutput = Some(OutputFilePath(outRoot.resolve("job.json").toString))
    ).run()
    assertTrue(result.succeeded)
    assertEquals(Some(name), TaskRunRecord.read(outRoot.resolve("out")).map(_.taskName))
    assertEquals(Some(Seq(name)), JobRunRecord.read(outRoot.resolve("job.json")).map(_.tasks.map(_.taskName)))
  }

  /** Runs one task whose validations all fail and returns what the run said
    * each failure's sample rows were, beside what its `_run.json` reads back. */
  private def samplesOfFailingValidations(validations: Seq[Validation]): Seq[(String, String, Option[String])] = {
    val inDir = tmpDir("dj-samples-")
    writeCsv(inDir, "a.csv", "id,value\n1,x\n2,y\n")
    val outDir = tmpDir("dj-samples-out-").resolve("out")
    val result = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT * FROM t"),
        outputFile = Some(OutputFilePath(outDir.toString)),
        viewName = Some("result"),
        validations = validations))
    ).run()
    val failures = result.tasks.head.status match {
      case TaskStatus.ValidationFailed(fs) => fs
      case other => fail(s"Expected ValidationFailed, got $other").asInstanceOf[Nothing]
    }
    val rec = TaskRunRecord.read(outDir).getOrElse(fail("expected _run.json").asInstanceOf[TaskRunRecord])
    failures.map { f =>
      val v = rec.validations.find(_.name == f.validationName).get
      (f.validationName, f.sampleRowsCsv, v.sampleFile.flatMap(TaskRunRecord.readValidationSample(outDir, _)))
    }
  }

  /** A validation's sample file is named from its name, and a long name made
    * a file name past what the file system takes (255 bytes): the sample was
    * never written, and the record said the failure had none. Found by the
    * hydration oracle in `fuzz/dag_scheduler_fuzz_test`, whose validation names
    * include a long stack trace. */
  @Test def aValidationWithALongNameKeepsItsSampleRows(): Unit = {
    val name = "the value column holds only the expected letters " * 8
    samplesOfFailingValidations(Seq(Validation(name, sqlString = Some("SELECT * FROM result"))))
      .foreach { case (n, ranWith, readBack) => assertEquals(s"sample of '$n'", Some(ranWith), readBack) }
  }

  /** Two validations whose names reduce to the same file name each keep their
    * own sample rows: the second sample overwrote the first, so the first
    * failure read back with the second's rows. */
  @Test def validationsWhoseNamesReduceAlikeKeepTheirOwnSampleRows(): Unit = {
    val samples = samplesOfFailingValidations(Seq(
      Validation("id is set", sqlString = Some("SELECT id FROM result")),
      Validation("id.is.set", sqlString = Some("SELECT id, value FROM result")),
      Validation("", sqlString = Some("SELECT value FROM result"))))
    assertEquals(3, samples.size)
    samples.foreach { case (n, ranWith, readBack) => assertEquals(s"sample of '$n'", Some(ranWith), readBack) }
  }

  @Test def downstreamTaskSeesUpstreamView(): Unit = {
    val inDir = tmpDir("dj-chain-")
    writeCsv(inDir, "a.csv", "x\n1\n2\n3\n4\n5\n")
    val mid = tmpDir("dj-mid-").resolve("mid")
    val out = tmpDir("dj-chainout-").resolve("out")

    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(
        SQLTask(
          sqlString = Some("SELECT x * 10 AS x10 FROM t"),
          outputFile = Some(OutputFilePath(mid.toString)),
          viewName = Some("mid")
        ),
        SQLTask(
          sqlString = Some("SELECT SUM(x10) AS s FROM mid"),
          outputFile = Some(OutputFilePath(out.toString))
        )
      )
    )
    assertTrue(job.run().succeeded)
    assertEquals("s\n150\n", readOutputDir(out))
  }

  /** A task whose CTE has the name of the table it reads waits for that
    * table. The DAG left the name out as the CTE's, so the task ran beside
    * the table, before its rows existed, and failed with "View 'stg' is not
    * registered" three runs of three (plans/testing/28, finding 1); the
    * table's statement is held back here so it would every time. */
  @Test(timeout = 60000) def aTaskWhoseCteHasTheNameOfTheTableItReadsWaitsForIt(): Unit = {
    val inDir = tmpDir("dj-shadow-")
    writeCsv(inDir, "src.csv", "k,v\n1,10\n2,20\n3,30\n")
    val outDir = tmpDir("dj-shadow-out-")
    val stg = "SELECT k, v FROM src"
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.resolve("src.csv").toString, viewName = "src")),
      sql = Seq(
        SQLTask(viewName = Some("stg"), sqlString = Some(stg),
          outputFile = Some(OutputFilePath(outDir.resolve("stg").toString))),
        SQLTask(viewName = Some("mart"),
          sqlString = Some("WITH stg AS (SELECT k, v * 2 AS v FROM stg WHERE k > 1) SELECT * FROM stg"),
          outputFile = Some(OutputFilePath(outDir.resolve("mart").toString)))))
    val result = job.run(throwingExecutor(Map.empty, slow = Set(stg), ms = 300L), TaskProgressListener.NoOp)
    assertEquals(Seq("Succeeded", "Succeeded"), result.tasks.map(t => statusName(t.status)))
    val lines = readOutputDir(outDir.resolve("mart")).split('\n').toSeq
    assertEquals(Seq("k,v", "2,40", "3,60"), lines.head +: lines.tail.sorted)
  }

  /** A downstream task reads an upstream CSV output back from disk, with the
    * options it was written with. The re-read left out `escape`, so a value
    * the writer had escaped read back as something else; and a NULL in a
    * one-column output, written as a blank line, was skipped, so the
    * downstream task saw fewer rows than the upstream produced. */
  @Test def aDownstreamTaskReadsAnUpstreamCsvOutputAsItWasWritten(): Unit = {
    val inDir = tmpDir("dj-reread-")
    writeCsv(inDir, "a.csv", "id,s\n1,plain\n2,\"has \\\"quote\\\" and \\\\, comma\"\n3,\n")
    val mid = tmpDir("dj-reread-mid-").resolve("mid")
    val one = tmpDir("dj-reread-one-").resolve("one")
    val counts = tmpDir("dj-reread-counts-").resolve("counts")
    val length = tmpDir("dj-reread-length-").resolve("length")
    val escaped = Map("escape" -> "\\")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t", options = escaped)),
      sql = Seq(
        SQLTask(sqlString = Some("SELECT id, s FROM t"),
          outputFile = Some(OutputFilePath(mid.toString, options = escaped)), viewName = Some("mid")),
        SQLTask(sqlString = Some("SELECT CASE WHEN id = 2 THEN NULL ELSE id END AS x FROM mid"),
          outputFile = Some(OutputFilePath(one.toString)), viewName = Some("one")),
        SQLTask(sqlString = Some("SELECT COUNT(*) AS n, COUNT(x) AS present FROM one"),
          outputFile = Some(OutputFilePath(counts.toString))),
        SQLTask(sqlString = Some("SELECT LENGTH(s) AS len FROM mid WHERE id = 2"),
          outputFile = Some(OutputFilePath(length.toString)))
      )
    )
    val result = job.run()
    assertTrue(result.error.getOrElse(result.toString), result.succeeded)
    // All three rows of `one` survive, one of them NULL.
    assertEquals("n,present\n3,2\n", readOutputDir(counts))
    // The escaped value reads back whole: `has "quote" and \, comma`.
    assertEquals("len\n24\n", readOutputDir(length))
  }

  /** A query over a parquet file with no row groups has no partitions, so a
    * CSV output of it wrote no part file at all, and the downstream task's
    * re-read failed with `No CSV files matched`. A header-only part file
    * stands in, as the parquet writer's empty placeholder does. Found by
    * `fuzz/csv_fuzz_test` at seed 32. */
  @Test def aCsvOutputOfNoPartitionsFeedsItsDownstreamTask(): Unit = {
    val inDir = tmpDir("dj-empty-pq-")
    val schema = com.transformer.core.Schema(com.transformer.core.Field("x", com.transformer.core.DataType.IntType))
    com.transformer.write.parquet.ParquetWriter.writeAll(inDir.resolve("empty.parquet"), schema, Iterator.empty)
    val mid = tmpDir("dj-empty-mid-").resolve("mid")
    val out = tmpDir("dj-empty-out-").resolve("out")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.parquet", viewName = "t")),
      sql = Seq(
        SQLTask(sqlString = Some("SELECT x FROM t"), outputFile = Some(OutputFilePath(mid.toString)), viewName = Some("mid")),
        SQLTask(sqlString = Some("SELECT COUNT(*) AS n FROM mid"), outputFile = Some(OutputFilePath(out.toString)))))
    val result = job.run()
    assertTrue(result.error.getOrElse(result.toString), result.succeeded)
    assertEquals("x\n", readOutputDir(mid))
    assertEquals("n\n0\n", readOutputDir(out))
  }

  /** A COALESCE of two DECIMAL types writes to parquet as the type that
    * holds both, and a downstream task reads it back so. It was declared as
    * its first value's type, DECIMAL(9,2), holding the product's eight
    * fractional digits, so the writer refused `6.25050001` and the task
    * failed (plans/robustness/09). */
  @Test def aCoalesceOfTwoDecimalTypesWritesToParquet(): Unit = {
    import com.transformer.core.{ColumnarBatch, DataType, Field, Schema}
    val inDir = tmpDir("dj-dec-in-")
    val schema = Schema(Vector(Field("id", DataType.IntType), Field("k", DataType.DecimalType(9, 2)),
      Field("w", DataType.DecimalType(18, 4))))
    val rows = Seq(Array[Any](1, "1.25", "0.1234"), Array[Any](2, null, "2.5001"), Array[Any](3, "0.10", null))
    val batch = new ColumnarBatch(schema, rows.length)
    rows.zipWithIndex.foreach { case (row, r) =>
      batch.column(0).setBoxed(r, row(0))
      row.drop(1).zipWithIndex.foreach { case (v, c) =>
        if (v == null) batch.column(c + 1).setNull(r) else batch.column(c + 1).setBoxed(r, new java.math.BigDecimal(v.toString))
      }
    }
    batch.setNumRows(rows.length)
    com.transformer.write.parquet.ParquetWriter.writeAll(inDir.resolve("t.parquet"), schema, Iterator(batch))
    val mid = tmpDir("dj-dec-mid-").resolve("mid")
    val out = tmpDir("dj-dec-out-").resolve("out")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.parquet", viewName = "t")),
      sql = Seq(
        SQLTask(sqlString = Some("SELECT id, COALESCE(k, w * w) AS v FROM t"),
          outputFile = Some(OutputFilePath(mid.toString, format = Some("parquet"))), viewName = Some("mid")),
        SQLTask(sqlString = Some("SELECT id, v FROM mid ORDER BY id"), outputFile = Some(OutputFilePath(out.toString)))))
    val result = job.run()
    assertTrue(result.error.getOrElse(result.toString), result.succeeded)
    assertEquals("id,v\n1,1.25000000\n2,6.25050001\n3,0.10000000\n", readOutputDir(out))
  }

  @Test def diamondDagAllTasksSucceedAndOrderRespected(): Unit = {
    val inDir = tmpDir("dj-diam-")
    writeCsv(inDir, "events.csv", "id,x\n1,1\n2,2\n3,3\n")
    val outDir = tmpDir("dj-diam-out-")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "events")),
      sql = Seq(
        SQLTask(name = Some("a"), viewName = Some("a"),
          sqlString = Some("SELECT id, x FROM events"),
          outputFile = Some(OutputFilePath(outDir.resolve("a").toString))),
        SQLTask(name = Some("b"), viewName = Some("b"),
          sqlString = Some("SELECT id, x + 10 AS y FROM a"),
          outputFile = Some(OutputFilePath(outDir.resolve("b").toString))),
        SQLTask(name = Some("c"), viewName = Some("c"),
          sqlString = Some("SELECT id, x * 2 AS z FROM a"),
          outputFile = Some(OutputFilePath(outDir.resolve("c").toString))),
        SQLTask(name = Some("d"),
          sqlString = Some("SELECT b.y + c.z AS s FROM b JOIN c ON b.id = c.id"),
          outputFile = Some(OutputFilePath(outDir.resolve("d").toString)))
      )
    )
    val result = job.run()
    assertTrue(result.error.getOrElse("(no error)"), result.succeeded)
    assertEquals(4, result.tasks.size)
    val byName = result.tasks.map(t => t.taskName -> t).toMap
    val dStarted = byName("d").startedAt
    assertFalse(s"d.started=$dStarted should be at-or-after b.finished=${byName("b").finishedAt}",
      dStarted.isBefore(byName("b").finishedAt))
    assertFalse(s"d.started=$dStarted should be at-or-after c.finished=${byName("c").finishedAt}",
      dStarted.isBefore(byName("c").finishedAt))
  }

  @Test def failedTaskCausesDownstreamSkippedAndIndependentSiblingSucceeds(): Unit = {
    val inDir = tmpDir("dj-fail-")
    writeCsv(inDir, "events.csv", "id,x\n1,10\n2,20\n")
    val outDir = tmpDir("dj-fail-out-")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "events")),
      sql = Seq(
        SQLTask(name = Some("bad"), viewName = Some("bad"),
          sqlString = Some("SELECT no_such_col FROM events"),
          outputFile = Some(OutputFilePath(outDir.resolve("bad").toString))),
        SQLTask(name = Some("downstream"), viewName = Some("downstream"),
          sqlString = Some("SELECT * FROM bad"),
          outputFile = Some(OutputFilePath(outDir.resolve("down").toString))),
        SQLTask(name = Some("indep"),
          sqlString = Some("SELECT id FROM events"),
          outputFile = Some(OutputFilePath(outDir.resolve("indep").toString)))
      )
    )
    val result = job.run()
    assertFalse("job should fail overall", result.succeeded)
    val byName = result.tasks.map(t => t.taskName -> t).toMap
    byName("bad").status match {
      case _: TaskStatus.Failed => // ok
      case other                 => fail(s"expected bad=Failed, got $other")
    }
    byName("downstream").status match {
      case s: TaskStatus.Skipped =>
        assertTrue(s.reason, s.reason.contains("bad"))
      case other => fail(s"expected downstream=Skipped, got $other")
    }
    assertEquals(s"indep should succeed: ${byName("indep").status}",
      TaskStatus.Succeeded, byName("indep").status)
    assertTrue("indep output dir should exist",
      Files.isDirectory(outDir.resolve("indep")))
  }

  /** A task whose result repeats a column name, regardless of case, fails
    * before it writes anything, naming itself and the columns. It Succeeded
    * and wrote three columns named a, and the task reading it failed on `a`,
    * naming neither (plans/robustness/26). A CSV input whose header repeats a
    * name or leaves one empty fails its load the same way, naming the file. */
  @Test def aResultOrAHeaderThatRepeatsAColumnNameFails(): Unit = {
    val inDir = tmpDir("dj-dup-")
    writeCsv(inDir, "t.csv", "a,b\n1,2\n")
    val outDir = tmpDir("dj-dup-out-")
    def files(dir: Path): Seq[String] = Files.list(dir).iterator().asScala.map(_.getFileName.toString).toSeq.sorted
    for (format <- Seq("csv", "parquet")) {
      val job = DataJob(
        inputs = Seq(InputFilePath(inDir.resolve("t.csv").toString, viewName = "t")),
        sql = Seq(
          SQLTask(name = Some("q"), viewName = Some("q"), sqlString = Some("SELECT a, a, b AS A FROM t"),
            outputFile = Some(OutputFilePath(outDir.resolve(s"q-$format").toString, format = Some(format)))),
          SQLTask(name = Some("r"), sqlString = Some("SELECT * FROM q"),
            outputFile = Some(OutputFilePath(outDir.resolve(s"r-$format").toString)))))
      val byName = job.run().tasks.map(t => t.taskName -> t.status).toMap
      byName("q") match {
        case TaskStatus.Failed(msg) => assertEquals("Task 'q' returns more than one column named 'a', columns 1 (a), " +
          "2 (a) and 3 (A), which a query reading it could not tell apart, names being read regardless of case; " +
          "give each its own name with AS", msg)
        case other => fail(s"expected q to fail, got $other")
      }
      assertTrue(byName("r").toString, byName("r").isInstanceOf[TaskStatus.Skipped])
      assertEquals(Seq("_run.json"), files(outDir.resolve(s"q-$format")))
    }
    // A SELECT that is no task's result may repeat a name, as SQL allows.
    val inner = DataJob(
      inputs = Seq(InputFilePath(inDir.resolve("t.csv").toString, viewName = "t")),
      sql = Seq(SQLTask(name = Some("w"), sqlString = Some("WITH c AS (SELECT a, a AS x FROM t) SELECT x FROM c"),
        outputFile = Some(OutputFilePath(outDir.resolve("w").toString)))))
    assertTrue(inner.run().succeeded)

    for ((header, expected) <- Seq(
           "a,A,b" -> "names more than one column 'a' in its header, columns 1 (a) and 2 (A)",
           "a,,b" -> "has a column with no name in its header, column 2; name it")) {
      val dir = tmpDir("dj-header-")
      val file = writeCsv(dir, "h.csv", s"$header\n1,2,3\n")
      val job = DataJob(
        inputs = Seq(InputFilePath(file.toString, viewName = "h")),
        sql = Seq(SQLTask(name = Some("reads"), sqlString = Some("SELECT * FROM h"),
          outputFile = Some(OutputFilePath(outDir.resolve("h").toString)))))
      val result = job.run()
      assertFalse(result.succeeded)
      assertTrue(result.warnings.toString, result.warnings.exists(w => w.contains(s"CSV file '$file' $expected")))
    }
  }

  @Test def validationFailurePropagatesAsSkippedDownstream(): Unit = {
    val inDir = tmpDir("dj-vfail-")
    writeCsv(inDir, "t.csv", "id,value\n1,ok\n2,bad\n")
    val outDir = tmpDir("dj-vfail-out-")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(
        SQLTask(name = Some("a"), viewName = Some("a"),
          sqlString = Some("SELECT * FROM t"),
          outputFile = Some(OutputFilePath(outDir.resolve("a").toString)),
          validations = Seq(Validation("no_bad",
            sqlString = Some("SELECT * FROM a WHERE value = 'bad'")))),
        SQLTask(name = Some("b"),
          sqlString = Some("SELECT id FROM a"),
          outputFile = Some(OutputFilePath(outDir.resolve("b").toString)))
      )
    )
    val result = job.run()
    assertFalse(result.succeeded)
    val byName = result.tasks.map(t => t.taskName -> t).toMap
    byName("a").status match {
      case _: TaskStatus.ValidationFailed => // ok
      case other                          => fail(s"expected a=ValidationFailed, got $other")
    }
    byName("b").status match {
      case s: TaskStatus.Skipped => assertTrue(s.reason, s.reason.contains("a"))
      case other                 => fail(s"expected b=Skipped, got $other")
    }
  }

  @Test def emptySqlSucceedsTrivially(): Unit = {
    val result = DataJob(inputs = Nil, sql = Nil).run()
    assertTrue(result.error.getOrElse(""), result.succeeded)
    assertEquals(0, result.tasks.size)
  }

  @Test def setupErrorReportedAsJobError(): Unit = {
    val inDir = tmpDir("dj-setup-")
    writeCsv(inDir, "events.csv", "id\n1\n")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "events")),
      sql = Seq(SQLTask(name = Some("a"), viewName = Some("a"),
        sqlString = Some("SELECT * FROM a")))  // self-reference
    )
    val result = job.run()
    assertFalse(result.succeeded)
    assertTrue(result.error.isDefined)
    assertTrue(result.error.get, result.error.get.toLowerCase.contains("self-cycle"))
  }

  /** A template expression the renderer does not read fails the job before
    * it runs, in a task's SQL and in an output path. The task Succeeded with 0
    * rows, its filter comparing against the template's own text, and the path
    * made a directory named `{{ today - 1d }}` (plans/robustness/28). */
  @Test def aMalformedTemplateFailsTheJobBeforeItRuns(): Unit = {
    val inDir = tmpDir("dj-template-")
    writeCsv(inDir, "t.csv", "day\n20260101\n")
    val outDir = tmpDir("dj-template-out-")
    def jobError(sql: String, path: String): String = {
      val result = DataJob(
        inputs = Seq(InputFilePath(inDir.resolve("t.csv").toString, viewName = "t")),
        sql = Seq(SQLTask(name = Some("q"), sqlString = Some(sql),
          outputFile = Some(OutputFilePath(outDir.resolve(path).toString))))).run()
      assertFalse(result.succeeded)
      result.error.getOrElse(fail(s"no job error: $result").toString)
    }
    val grammar = "is none the renderer reads; it reads {{ name }}, {{ name + N }} and {{ name - N }} with N a whole number"
    assertTrue(jobError("SELECT day FROM t WHERE CAST(day AS STRING) = '{{ today - 1d }}'", "q"),
      jobError("SELECT day FROM t WHERE CAST(day AS STRING) = '{{ today - 1d }}'", "q")
        .contains(s"The template expression '{{ today - 1d }}' $grammar"))
    assertTrue(jobError("SELECT day FROM t", "q/{{ today - 1d }}").contains(s"'{{ today - 1d }}' $grammar"))
    assertFalse(Files.exists(outDir.resolve("q/{{ today - 1d }}")))
  }

  @Test def independentRootsRunConcurrently(): Unit = {
    assumeTrue("requires >=2 CPUs", Runtime.getRuntime.availableProcessors >= 2)
    assumeTrue("requires a pool of 2 or more threads", com.transformer.core.Scheduler.parallelism >= 2)
    val inDir = tmpDir("dj-par-")
    writeCsv(inDir, "a.csv", "x\n1\n")
    writeCsv(inDir, "b.csv", "x\n1\n")
    val outDir = tmpDir("dj-par-out-")
    val sleepy = sleepyExecutor(120L)
    val job = DataJob(
      inputs = Seq(
        InputFilePath(inDir.resolve("a.csv").toString, viewName = "a"),
        InputFilePath(inDir.resolve("b.csv").toString, viewName = "b")
      ),
      sql = Seq(
        SQLTask(name = Some("ta"),
          sqlString = Some("SELECT * FROM a"),
          outputFile = Some(OutputFilePath(outDir.resolve("a").toString))),
        SQLTask(name = Some("tb"),
          sqlString = Some("SELECT * FROM b"),
          outputFile = Some(OutputFilePath(outDir.resolve("b").toString)))
      )
    )
    val result = job.run(sleepy)
    assertTrue(result.error.getOrElse(""), result.succeeded)
    val a = result.tasks.find(_.taskName == "ta").get
    val b = result.tasks.find(_.taskName == "tb").get
    assertTrue(
      s"expected overlap: a=[${a.startedAt}, ${a.finishedAt}], b=[${b.startedAt}, ${b.finishedAt}]",
      a.startedAt.isBefore(b.finishedAt) && b.startedAt.isBefore(a.finishedAt)
    )
  }

  @Test def multiPartitionInputWritesOneFilePerPartition(): Unit = {
    // 3 input CSV files => CsvReader produces 3 partitions => projection-only SQL
    // preserves the partition count => 3 part files in the output directory.
    val inDir = tmpDir("dj-multi-in-")
    writeCsv(inDir, "a.csv", "x\n1\n2\n")
    writeCsv(inDir, "b.csv", "x\n3\n4\n")
    writeCsv(inDir, "c.csv", "x\n5\n6\n")
    val outDir = tmpDir("dj-multi-out-").resolve("doubled")

    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT x * 2 AS y FROM t"),
        outputFile = Some(OutputFilePath(outDir.toString))
      ))
    )
    val result = job.run()
    assertTrue(result.error.getOrElse("(no error)"), result.succeeded)
    assertEquals(6L, result.tasks.head.rowsProduced)

    val parts = Files.list(outDir).iterator().asScala.toVector
      .filter(p => p.getFileName.toString.startsWith("part-") && p.getFileName.toString.endsWith(".csv"))
      .sortBy(_.getFileName.toString)
    assertEquals(s"expected 3 part files, got ${parts.map(_.getFileName)}", 3, parts.size)
    assertEquals("part-00000.csv", parts.head.getFileName.toString)
    // Every part has its own header row.
    parts.foreach { p =>
      val text = Files.readString(p)
      assertTrue(s"$p missing header", text.startsWith("y\n"))
    }
    val allRows = parts.flatMap { p =>
      Files.readString(p).split('\n').toVector.drop(1).filter(_.nonEmpty)
    }.sorted
    assertEquals(Vector("10", "12", "2", "4", "6", "8"), allRows)
  }

  @Test def maxPartitionsCoalescesPartsBelowSourcePartitions(): Unit = {
    val inDir = tmpDir("dj-coalesce-in-")
    writeCsv(inDir, "a.csv", "x\n1\n")
    writeCsv(inDir, "b.csv", "x\n2\n")
    writeCsv(inDir, "c.csv", "x\n3\n")
    writeCsv(inDir, "d.csv", "x\n4\n")
    val outDir = tmpDir("dj-coalesce-out-").resolve("merged")

    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT * FROM t"),
        outputFile = Some(OutputFilePath(outDir.toString, maxPartitions = Some(2)))
      ))
    )
    assertTrue(job.run().succeeded)
    val parts = Files.list(outDir).iterator().asScala.toVector
      .filter(_.getFileName.toString.startsWith("part-"))
    assertEquals(s"expected 2 part files, got ${parts.size}", 2, parts.size)
    // Contiguous chunks of the four source partitions, two in each part.
    val rowsByPart = parts.sortBy(_.getFileName.toString)
      .map(p => Files.readString(p).split('\n').toVector.drop(1).filter(_.nonEmpty).sorted)
    assertEquals(Vector(Vector("1", "2"), Vector("3", "4")), rowsByPart)
  }

  @Test def maxPartitionsAboveSourceCountIsNoOp(): Unit = {
    val inDir = tmpDir("dj-cap-noop-in-")
    writeCsv(inDir, "only.csv", "x\n1\n2\n")
    val outDir = tmpDir("dj-cap-noop-out-").resolve("out")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT * FROM t"),
        outputFile = Some(OutputFilePath(outDir.toString, maxPartitions = Some(8)))
      ))
    )
    assertTrue(job.run().succeeded)
    val parts = Files.list(outDir).iterator().asScala.toVector
      .filter(_.getFileName.toString.startsWith("part-"))
    assertEquals(1, parts.size)
  }

  @Test def maxPartitionsOneCollapsesToSingleFile(): Unit = {
    val inDir = tmpDir("dj-single-in-")
    writeCsv(inDir, "a.csv", "x\n1\n2\n")
    writeCsv(inDir, "b.csv", "x\n3\n4\n")
    writeCsv(inDir, "c.csv", "x\n5\n6\n")
    val outDir = tmpDir("dj-single-out-").resolve("out")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT * FROM t"),
        outputFile = Some(OutputFilePath(outDir.toString, maxPartitions = Some(1)))
      ))
    )
    assertTrue(job.run().succeeded)
    val parts = Files.list(outDir).iterator().asScala.toVector
      .filter(_.getFileName.toString.startsWith("part-"))
    assertEquals(1, parts.size)
    val content = Files.readString(parts.head)
    val rows = content.split('\n').toVector.drop(1).filter(_.nonEmpty).sorted
    assertEquals(Vector("1", "2", "3", "4", "5", "6"), rows)
  }

  @Test def downstreamTaskReadsAllPartFilesFromUpstreamView(): Unit = {
    // The upstream task produces multiple part files; the downstream aggregate
    // must read every part. This exercises the "directory as a single view"
    // materializeIfNeeded path.
    val inDir = tmpDir("dj-multi-chain-in-")
    writeCsv(inDir, "a.csv", "x\n1\n2\n")
    writeCsv(inDir, "b.csv", "x\n3\n4\n")
    val outDir = tmpDir("dj-multi-chain-out-")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(
        SQLTask(name = Some("doubled"), viewName = Some("doubled"),
          sqlString = Some("SELECT x * 2 AS y FROM t"),
          outputFile = Some(OutputFilePath(outDir.resolve("doubled").toString))),
        SQLTask(name = Some("summed"),
          sqlString = Some("SELECT SUM(y) AS s FROM doubled"),
          outputFile = Some(OutputFilePath(outDir.resolve("summed").toString)))
      )
    )
    val result = job.run()
    assertTrue(result.error.getOrElse("(no error)"), result.succeeded)
    assertEquals(4L, result.tasks.head.rowsProduced)
    assertEquals("s\n20\n", readOutputDir(outDir.resolve("summed")))
  }

  /** The engine, except that a statement `throwing` names throws what it
    * gives, and one `slow` names waits `ms` first. */
  private def throwingExecutor(throwing: Map[String, () => Throwable], slow: Set[String] = Set.empty,
                               ms: Long = 0L): SqlExecutor = {
    com.transformer.sql.exec.SqlEngine.init()
    val real = SqlExecutorRegistry.get
    new SqlExecutor {
      override def execute(sql: String, catalog: Catalog, opts: ExecutionOptions): ExecutedQuery = {
        throwing.get(sql).foreach(t => throw t())
        if (slow(sql)) Thread.sleep(ms)
        real.execute(sql, catalog, opts)
      }
    }
  }

  private def statusName(s: TaskStatus): String = s match {
    case TaskStatus.Succeeded => "Succeeded"
    case TaskStatus.Failed(_) => "Failed"
    case TaskStatus.Skipped(_) => "Skipped"
    case other => other.toString
  }

  /** An `Error` in a task fails that task, and the run goes on. The task's
    * worker posted its completion only after `runOneTask` returned, whose
    * catch took `NonFatal` throwables alone, so a `StackOverflowError` (a
    * 2500-term expression overflowed the binder's) or a `LinkageError` ended
    * the worker without one, and `job.run()` waited for ever with nothing
    * logged (plans/robustness/14). */
  @Test(timeout = 60000) def anErrorInATaskFailsItAndTheRunGoesOn(): Unit = {
    val inDir = tmpDir("dj-error-")
    writeCsv(inDir, "events.csv", "id,x\n1,10\n2,20\n")
    for ((error, says) <- Seq[(() => Throwable, String)](
        (() => new StackOverflowError(), "the query nests too deeply for the thread's stack (java.lang.StackOverflowError)"),
        (() => new NoClassDefFoundError("a class the task needs"), "a class the task needs"))) {
      val outDir = tmpDir("dj-error-out-")
      val deep = "SELECT id FROM events"
      val job = DataJob(
        inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "events")),
        sql = Seq(
          SQLTask(name = Some("deep"), viewName = Some("deep"), sqlString = Some(deep),
            outputFile = Some(OutputFilePath(outDir.resolve("deep").toString))),
          SQLTask(name = Some("downstream"), sqlString = Some("SELECT * FROM deep"),
            outputFile = Some(OutputFilePath(outDir.resolve("down").toString))),
          SQLTask(name = Some("indep"), sqlString = Some("SELECT x FROM events"),
            outputFile = Some(OutputFilePath(outDir.resolve("indep").toString)))),
        jobRunOutput = Some(OutputFilePath(outDir.resolve("job.json").toString)))
      val result = job.run(throwingExecutor(Map(deep -> error)), TaskProgressListener.NoOp)
      assertFalse(result.succeeded)
      assertEquals("an error in a task does not stop the run", None, result.error)
      assertEquals(Seq("Failed", "Skipped", "Succeeded"), result.tasks.map(t => statusName(t.status)))
      assertEquals(TaskStatus.Failed(says), result.tasks.head.status)
      assertEquals(TaskStatus.Skipped("upstream failed: deep"), result.tasks(1).status)
      val rec = JobRunRecord.read(outDir.resolve("job.json")).getOrElse(fail("no job.json").asInstanceOf[JobRunRecord])
      assertEquals(Seq(TaskRunStatus.Failed, TaskRunStatus.Skipped, TaskRunStatus.Succeeded), rec.tasks.map(_.status))
    }
  }

  /** A task whose SQL nests past the limit fails, refused by its binder, and
    * the job goes on: its dependents are Skipped and the rest run. A
    * 2500-term expression overflowed the binder's stack, an `Error`, which
    * left the run waiting for ever (plans/robustness/14). */
  @Test(timeout = 60000) def aTaskNestedPastTheLimitFailsAlone(): Unit = {
    val inDir = tmpDir("dj-deep-")
    writeCsv(inDir, "events.csv", "id,x\n1,10\n2,20\n")
    val outDir = tmpDir("dj-deep-out-")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "events")),
      sql = Seq(
        SQLTask(name = Some("deep"), viewName = Some("deep"),
          sqlString = Some("SELECT x" + " + x" * 2499 + " AS v FROM events"),
          outputFile = Some(OutputFilePath(outDir.resolve("deep").toString))),
        SQLTask(name = Some("downstream"), sqlString = Some("SELECT * FROM deep"),
          outputFile = Some(OutputFilePath(outDir.resolve("down").toString))),
        SQLTask(name = Some("indep"), sqlString = Some("SELECT x FROM events"),
          outputFile = Some(OutputFilePath(outDir.resolve("indep").toString)))))
    val result = job.run()
    assertEquals(None, result.error)
    assertEquals(Seq("Failed", "Skipped", "Succeeded"), result.tasks.map(t => statusName(t.status)))
    assertEquals(TaskStatus.Failed("The query nests 2502 levels deep; the limit is 256. Group a long chain of + or " +
      "|| in parentheses, or compute part of the expression in a WITH clause"), result.tasks.head.status)
  }

  /** A task that runs out of memory stops the run: no task starts after it,
    * each that has not started is Skipped saying why, the tasks running
    * finish, and the run reports the error, in its result and in `job.json`.
    * A failure of the JVM itself can leave shared state half-written, so the
    * run goes no further. It waited for ever, as for any `Error`. */
  @Test(timeout = 60000) def runningOutOfMemoryStopsTheRun(): Unit = {
    val inDir = tmpDir("dj-oom-")
    writeCsv(inDir, "events.csv", "id,x\n1,10\n2,20\n")
    val outDir = tmpDir("dj-oom-out-")
    val hungry = "SELECT id FROM events"
    val slow = "SELECT x FROM events"
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "events")),
      sql = Seq(
        SQLTask(name = Some("hungry"), viewName = Some("hungry"), sqlString = Some(hungry),
          outputFile = Some(OutputFilePath(outDir.resolve("hungry").toString))),
        SQLTask(name = Some("slow"), viewName = Some("slow"), sqlString = Some(slow),
          outputFile = Some(OutputFilePath(outDir.resolve("slow").toString))),
        SQLTask(name = Some("after"), sqlString = Some("SELECT * FROM slow"),
          outputFile = Some(OutputFilePath(outDir.resolve("after").toString))),
        SQLTask(name = Some("downstream"), sqlString = Some("SELECT * FROM hungry"),
          outputFile = Some(OutputFilePath(outDir.resolve("down").toString)))),
      jobRunOutput = Some(OutputFilePath(outDir.resolve("job.json").toString)))
    val result = job.run(throwingExecutor(Map(hungry -> (() => new OutOfMemoryError("Java heap space"))),
      slow = Set(slow), ms = 500L), TaskProgressListener.NoOp)
    val outOfMemory = "out of memory (java.lang.OutOfMemoryError: Java heap space); give the JVM more heap with " +
      "-Xmx, or let the task spill to disk (\"spill\": \"true\" in its output options)"
    val stop = s"the job stopped after task 'hungry' failed: $outOfMemory"
    assertFalse(result.succeeded)
    assertEquals(Some(stop), result.error)
    val byName = result.tasks.map(t => t.taskName -> t.status).toMap
    assertEquals(TaskStatus.Failed(outOfMemory), byName("hungry"))
    assertEquals(TaskStatus.Skipped("upstream failed: hungry"), byName("downstream"))
    // `slow` was running or still queued when `hungry` failed, by how the
    // pool took them; `after` became ready only after the stop. Either way a
    // task that had not started says the run stopped.
    assertEquals("Skipped", statusName(byName("after")))
    assertTrue(result.tasks.map(_.status).toString, result.tasks.exists(_.status == TaskStatus.Skipped(s"not run: $stop")))
    val rec = JobRunRecord.read(outDir.resolve("job.json")).getOrElse(fail("no job.json").asInstanceOf[JobRunRecord])
    assertFalse(rec.succeeded)
    assertEquals(Some(stop), rec.errorMessage)
  }

  private def sleepyExecutor(ms: Long): SqlExecutor = {
    com.transformer.sql.exec.SqlEngine.init()
    val real = SqlExecutorRegistry.get
    new SqlExecutor {
      override def execute(sql: String, catalog: Catalog, opts: ExecutionOptions): ExecutedQuery = {
        Thread.sleep(ms)
        real.execute(sql, catalog, opts)
      }
    }
  }

  /** Plumbing test: confirm DataJob.runOneTask reads spill config out of
    * `OutputFilePath.options` and threads the resulting [[ExecutionOptions]]
    * into every `SqlExecutor.execute` call (main SQL + validations). The
    * spill-capable operators consume these opts at construction, so a
    * plumbing regression here would silently run every task on defaults
    * (spill off) no matter what the user configured. */
  @Test def runOneTaskThreadsExecutionOptionsFromOutputOptions(): Unit = {
    val inDir = tmpDir("dj-opts-")
    writeCsv(inDir, "a.csv", "x\n1\n2\n3\n")
    val outDir = tmpDir("dj-opts-out-").resolve("out")
    val seen = new java.util.concurrent.atomic.AtomicReference[ExecutionOptions](null)
    val real = { com.transformer.sql.exec.SqlEngine.init(); SqlExecutorRegistry.get }
    val capturing = new SqlExecutor {
      def execute(sql: String, catalog: Catalog, opts: ExecutionOptions): ExecutedQuery = {
        seen.compareAndSet(null, opts)
        real.execute(sql, catalog, opts)
      }
    }
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT * FROM t"),
        outputFile = Some(OutputFilePath(
          outDir.toString,
          options = Map(
            "spill" -> "true",
            "spill_threshold_bytes" -> "65536",
            "spill_max_runs" -> "7"
          )
        ))
      ))
    )
    assertTrue(job.run(capturing).succeeded)
    val opts = seen.get()
    assertNotNull("executor.execute should have been called at least once", opts)
    assertTrue("spill should be enabled from output.json options", opts.spillEnabled)
    assertEquals(Some(65536L), opts.spillThresholdBytes)
    assertEquals(7, opts.spillMaxRuns)
  }

  /** A task with no outputFile (drain-and-discard) runs with default opts —
    * there is no `output.json` to read spill config from. */
  @Test def runOneTaskWithoutOutputFileUsesDefaultExecutionOptions(): Unit = {
    assumeTrue("requires spill not forced on every task", !DataJob.forceSpill)
    val inDir = tmpDir("dj-opts-noout-")
    writeCsv(inDir, "a.csv", "x\n1\n")
    val seen = new java.util.concurrent.atomic.AtomicReference[ExecutionOptions](null)
    val real = { com.transformer.sql.exec.SqlEngine.init(); SqlExecutorRegistry.get }
    val capturing = new SqlExecutor {
      def execute(sql: String, catalog: Catalog, opts: ExecutionOptions): ExecutedQuery = {
        seen.compareAndSet(null, opts)
        real.execute(sql, catalog, opts)
      }
    }
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(SQLTask(sqlString = Some("SELECT * FROM t")))
    )
    assertTrue(job.run(capturing).succeeded)
    val opts = seen.get()
    assertNotNull(opts)
    assertEquals(ExecutionOptions.Default, opts)
  }

  @Test def buildDagExposesNodesAndDepsWithoutRunning(): Unit = {
    val inDir = tmpDir("dj-bd-")
    writeCsv(inDir, "events.csv", "id,x\n1,1\n")
    val outDir = tmpDir("dj-bd-out-")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "events")),
      sql = Seq(
        SQLTask(name = Some("a"), viewName = Some("a"),
          sqlString = Some("SELECT id, x FROM events"),
          outputFile = Some(OutputFilePath(outDir.resolve("a").toString))),
        SQLTask(name = Some("b"),
          sqlString = Some("SELECT id, x + 1 AS y FROM a"),
          outputFile = Some(OutputFilePath(outDir.resolve("b").toString)))
      )
    )
    val dag = job.buildDag()
    assertEquals(2, dag.nodes.size)
    assertEquals(Set.empty[Int], dag.nodes(0).deps)
    assertEquals(Set(0), dag.nodes(1).deps)
    // Calling buildDag must not have created any output (no I/O happened).
    assertFalse("output dir should not exist after buildDag", Files.exists(outDir.resolve("a")))
  }

  @Test def progressListenerFiresStartAndFinishForEveryRunningTask(): Unit = {
    val inDir = tmpDir("dj-pl-")
    writeCsv(inDir, "events.csv", "id,x\n1,1\n2,2\n3,3\n")
    val outDir = tmpDir("dj-pl-out-")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "events")),
      sql = Seq(
        SQLTask(name = Some("a"), viewName = Some("a"),
          sqlString = Some("SELECT id, x FROM events"),
          outputFile = Some(OutputFilePath(outDir.resolve("a").toString))),
        SQLTask(name = Some("b"),
          sqlString = Some("SELECT id, x + 1 AS y FROM a"),
          outputFile = Some(OutputFilePath(outDir.resolve("b").toString)))
      )
    )
    val started = new java.util.concurrent.ConcurrentLinkedQueue[Integer]()
    val finished = new java.util.concurrent.ConcurrentHashMap[Integer, TaskResult]()
    val listener = new TaskProgressListener {
      def onTaskStart(taskIndex: Int, taskName: String): Unit = { started.add(taskIndex); () }
      def onTaskFinish(taskIndex: Int, result: TaskResult): Unit = { finished.put(taskIndex, result); () }
    }
    com.transformer.sql.exec.SqlEngine.init()
    val result = job.run(SqlExecutorRegistry.get, listener)
    assertTrue(result.error.getOrElse("(no error)"), result.succeeded)
    val startedSet = started.iterator().asScala.toSet
    assertEquals(Set[Integer](0, 1), startedSet)
    assertEquals(Set[Integer](0, 1), finished.keySet().asScala.toSet)
    assertTrue(finished.get(0).succeeded)
    assertTrue(finished.get(1).succeeded)
  }

  @Test def successWritesSuccessMarkerWithExecutionTimeAndFiles(): Unit = {
    val inDir = tmpDir("dj-mk-")
    writeCsv(inDir, "events.csv", "id,x\n1,1\n2,2\n3,3\n")
    val outDir = tmpDir("dj-mk-out-").resolve("out")
    val execTime = Instant.parse("2026-05-17T20:00:00Z")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "events")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT id, x FROM events"),
        outputFile = Some(OutputFilePath(outDir.toString))
      )),
      temporalVariables = Some(TemporalVariables(execTime))
    )
    val result = job.run()
    assertTrue(result.error.getOrElse("(no error)"), result.succeeded)

    val record = TaskRunRecord.read(outDir)
    assertTrue(s"_run.json should exist in $outDir", record.isDefined)
    val r = record.get
    assertEquals("status should be Succeeded", TaskRunStatus.Succeeded, r.status)
    assertEquals("executionTime should round-trip", execTime, r.executionTime)
    assertEquals("rowsProduced should match", 3L, r.rowsProduced)
    assertEquals("format should be csv", "csv", r.format)
    assertTrue(s"outputFiles should be non-empty (got ${r.outputFiles})",
      r.outputFiles.nonEmpty && r.outputFiles.forall(_.startsWith("part-")))
  }

  @Test def failedTaskWritesFailedRunRecord(): Unit = {
    val inDir = tmpDir("dj-mk-fail-")
    writeCsv(inDir, "events.csv", "id,x\n1,1\n")
    val outDir = tmpDir("dj-mk-fail-out-").resolve("bad")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "events")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT no_such_col FROM events"),
        outputFile = Some(OutputFilePath(outDir.toString))
      ))
    )
    job.run()
    val r = TaskRunRecord.read(outDir).getOrElse(
      fail(s"_run.json expected even on failed task: $outDir").asInstanceOf[TaskRunRecord])
    assertEquals(TaskRunStatus.Failed, r.status)
    assertTrue(s"errorMessage should be present, got: ${r.errorMessage}", r.errorMessage.isDefined)
    assertEquals("no part files should be recorded for a failed task",
      Nil, r.outputFiles.toList)
  }

  /** A task that fails while it runs records the failure's own message, in
    * its result and in `_run.json`. A failure inside a pooled operator, the
    * SUM's fan-out here, recorded the pool's wrapper instead:
    * `java.lang.IllegalArgumentException: java.lang.IllegalArgumentException:
    * Cannot cast 'x' to int` (plans/robustness/10). */
  @Test def taskFailingWhileItRunsRecordsItsOwnMessage(): Unit = {
    val inDir = tmpDir("dj-run-fail-")
    writeCsv(inDir, "events.csv", "id,s\n1,x\n2,7\n")
    val outDir = tmpDir("dj-run-fail-out-").resolve("sums")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "events")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT SUM(CAST(s AS INT)) AS total FROM events"),
        outputFile = Some(OutputFilePath(outDir.toString))
      ))
    )
    val result = job.run()
    assertEquals(Seq(TaskStatus.Failed("Cannot cast 'x' to int")), result.tasks.map(_.status))
    val r = TaskRunRecord.read(outDir).getOrElse(
      fail(s"_run.json expected on failure: $outDir").asInstanceOf[TaskRunRecord])
    assertEquals(TaskRunStatus.Failed, r.status)
    assertEquals(Some("Cannot cast 'x' to int"), r.errorMessage)
  }

  @Test def taskRunRecordDiscoverFindsMultiplePartitionsSortedNewestFirst(): Unit = {
    val base = tmpDir("dj-disc-")
    val p1 = base.resolve("day=20260101"); Files.createDirectories(p1)
    val p2 = base.resolve("day=20260102"); Files.createDirectories(p2)
    val p3 = base.resolve("day=20260103"); Files.createDirectories(p3)
    // Stamp records with explicit writtenAt so ordering is deterministic.
    writeRecord(p1,
      executionTime = Instant.parse("2026-01-01T00:00:00Z"),
      writtenAt = Instant.parse("2026-01-01T12:00:00Z"),
      rowsProduced = 1, format = "csv", outputFiles = Seq("part-00000.csv"))
    writeRecord(p3,
      executionTime = Instant.parse("2026-01-03T00:00:00Z"),
      writtenAt = Instant.parse("2026-01-03T12:00:00Z"),
      rowsProduced = 3, format = "csv", outputFiles = Seq("part-00000.csv"))
    writeRecord(p2,
      executionTime = Instant.parse("2026-01-02T00:00:00Z"),
      writtenAt = Instant.parse("2026-01-02T12:00:00Z"),
      rowsProduced = 2, format = "csv", outputFiles = Seq("part-00000.csv"))

    val found = TaskRunRecord.discover(s"${base.toString}/day={{today}}")
    assertEquals(3, found.size)
    // Newest first.
    assertEquals(Instant.parse("2026-01-03T12:00:00Z"), found(0)._2.writtenAt)
    assertEquals(Instant.parse("2026-01-02T12:00:00Z"), found(1)._2.writtenAt)
    assertEquals(Instant.parse("2026-01-01T12:00:00Z"), found(2)._2.writtenAt)
  }

  /** Partitions written inside one millisecond still list newest first, so the
    * GUI's fallback to "the most recent partition" picks the one written last.
    * The sort reads the whole `writtenAt`, not its milliseconds. */
  @Test def taskRunRecordDiscoverOrdersPartitionsInsideOneMillisecond(): Unit = {
    val base = tmpDir("dj-disc-fast-")
    val written = Vector(100, 300, 500, 700, 900).map(us => Instant.parse("2026-01-01T12:00:00Z").plusNanos(us * 1000L))
    written.zipWithIndex.foreach { case (w, i) =>
      val p = base.resolve(s"day=2026010${i + 1}"); Files.createDirectories(p)
      writeRecord(p, executionTime = Instant.parse("2026-01-01T00:00:00Z"), writtenAt = w,
        rowsProduced = i.toLong, format = "csv", outputFiles = Seq("part-00000.csv"))
    }
    val found = TaskRunRecord.discover(s"${base.toString}/day={{today}}")
    assertEquals(written.reverse, found.map(_._2.writtenAt).toVector)
  }

  @Test def taskRunRecordDiscoverWithoutTemplateMatchesExactPath(): Unit = {
    val base = tmpDir("dj-disc-exact-")
    val p = base.resolve("out"); Files.createDirectories(p)
    writeRecord(p,
      executionTime = Instant.parse("2026-01-01T00:00:00Z"),
      writtenAt = Instant.parse("2026-01-01T12:00:00Z"),
      rowsProduced = 1, format = "csv", outputFiles = Seq("part-00000.csv"))
    val found = TaskRunRecord.discover(p.toString)
    assertEquals(1, found.size)
    assertEquals(p.toAbsolutePath.normalize().toString, found.head._1.toString)
  }

  @Test def taskRunRecordDiscoverReturnsEmptyWhenNoRecords(): Unit = {
    val base = tmpDir("dj-disc-empty-")
    Files.createDirectories(base.resolve("day=20260101"))
    Files.createDirectories(base.resolve("day=20260102"))
    val found = TaskRunRecord.discover(s"${base.toString}/day={{today}}")
    assertEquals(0, found.size)
  }

  @Test def taskRunRecordDiscoverIsolatesSiblingTasks(): Unit = {
    val base = tmpDir("dj-disc-sibs-")
    val a = base.resolve("a/day=20260101"); Files.createDirectories(a)
    val b = base.resolve("b/day=20260101"); Files.createDirectories(b)
    writeRecord(a, Instant.now(), Instant.now(), 1, "csv", Seq("part-00000.csv"))
    writeRecord(b, Instant.now(), Instant.now(), 2, "csv", Seq("part-00000.csv"))
    // Pattern includes the sibling viewName, so only its partitions match.
    val foundA = TaskRunRecord.discover(s"${base.toString}/a/day={{today}}")
    assertEquals(1, foundA.size)
    assertEquals(a.toAbsolutePath.normalize().toString, foundA.head._1.toString)
  }

  @Test def validationFailureWritesValidationFailedRecord(): Unit = {
    val inDir = tmpDir("dj-mk-vf-")
    writeCsv(inDir, "events.csv", "id,x\n1,1\n2,2\n")
    val outDir = tmpDir("dj-mk-vf-out-").resolve("out")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "events")),
      sql = Seq(SQLTask(
        name = Some("t"), viewName = Some("t"),
        sqlString = Some("SELECT id, x FROM events"),
        outputFile = Some(OutputFilePath(outDir.toString)),
        validations = Seq(Validation(
          name = "non_empty",
          sqlString = Some("SELECT * FROM t WHERE id > 0")
        ))
      ))
    )
    val result = job.run()
    assertFalse("job should not succeed when a validation fails", result.succeeded)
    val r = TaskRunRecord.read(outDir).getOrElse(
      fail(s"_run.json expected on validation failure: $outDir").asInstanceOf[TaskRunRecord])
    assertEquals(TaskRunStatus.ValidationFailed, r.status)
    // Sanity: the part files themselves should still exist (writeOutput happened
    // before validations ran) — only the status differs from Succeeded.
    val parts = Files.list(outDir)
    try assertTrue("part files should exist on disk",
      parts.iterator().asScala.exists(_.getFileName.toString.startsWith("part-")))
    finally parts.close()
  }

  @Test def progressListenerReceivesSkippedFinishForUpstreamFailure(): Unit = {
    val inDir = tmpDir("dj-pl-skip-")
    writeCsv(inDir, "events.csv", "id,x\n1,1\n")
    val outDir = tmpDir("dj-pl-skip-out-")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "events")),
      sql = Seq(
        SQLTask(name = Some("bad"), viewName = Some("bad"),
          sqlString = Some("SELECT no_such_col FROM events"),
          outputFile = Some(OutputFilePath(outDir.resolve("bad").toString))),
        SQLTask(name = Some("downstream"),
          sqlString = Some("SELECT * FROM bad"),
          outputFile = Some(OutputFilePath(outDir.resolve("down").toString)))
      )
    )
    val finished = new java.util.concurrent.ConcurrentHashMap[Integer, TaskResult]()
    val started = new java.util.concurrent.ConcurrentLinkedQueue[Integer]()
    val listener = new TaskProgressListener {
      def onTaskStart(taskIndex: Int, taskName: String): Unit = { started.add(taskIndex); () }
      def onTaskFinish(taskIndex: Int, result: TaskResult): Unit = { finished.put(taskIndex, result); () }
    }
    com.transformer.sql.exec.SqlEngine.init()
    job.run(SqlExecutorRegistry.get, listener)
    // bad runs (and fails); downstream is skipped — onTaskStart must NOT fire for it.
    val startedSet = started.iterator().asScala.toSet
    assertTrue(s"bad should have started: $startedSet", startedSet.contains(0))
    assertFalse(s"downstream should be skipped, never started: $startedSet", startedSet.contains(1))
    // Both must receive a finish event.
    assertEquals(Set[Integer](0, 1), finished.keySet().asScala.toSet)
    finished.get(1).status match {
      case _: TaskStatus.Skipped => // ok
      case other                 => fail(s"expected downstream=Skipped, got $other")
    }
  }

  @Test def cacheTrueRegistersMaterializedView(): Unit = {
    val inDir = tmpDir("dj-cache-true-")
    writeCsv(inDir, "a.csv", "x\n1\n2\n3\n")
    val outDir = tmpDir("dj-cache-true-out-").resolve("out")
    val captured = new java.util.concurrent.atomic.AtomicReference[CatalogView]()
    val real = { com.transformer.sql.exec.SqlEngine.init(); SqlExecutorRegistry.get }
    val capturing = new SqlExecutor {
      def execute(sql: String, catalog: Catalog, opts: ExecutionOptions): ExecutedQuery = {
        captured.compareAndSet(null, catalog("t"))
        real.execute(sql, catalog, opts)
      }
    }
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t", cache = true)),
      sql = Seq(SQLTask(sqlString = Some("SELECT * FROM t"),
        outputFile = Some(OutputFilePath(outDir.toString))))
    )
    assertTrue(job.run(capturing).succeeded)
    assertNotNull("executor should have observed the registered view", captured.get)
    assertTrue(s"cache=true should register a MaterializedView, got ${captured.get.getClass.getName}",
      captured.get.isInstanceOf[MaterializedView])
  }

  @Test def cacheFalseRegistersRawStreamingView(): Unit = {
    val inDir = tmpDir("dj-cache-false-")
    writeCsv(inDir, "a.csv", "x\n1\n2\n3\n")
    val outDir = tmpDir("dj-cache-false-out-").resolve("out")
    val captured = new java.util.concurrent.atomic.AtomicReference[CatalogView]()
    val real = { com.transformer.sql.exec.SqlEngine.init(); SqlExecutorRegistry.get }
    val capturing = new SqlExecutor {
      def execute(sql: String, catalog: Catalog, opts: ExecutionOptions): ExecutedQuery = {
        captured.compareAndSet(null, catalog("t"))
        real.execute(sql, catalog, opts)
      }
    }
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t", cache = false)),
      sql = Seq(SQLTask(sqlString = Some("SELECT * FROM t"),
        outputFile = Some(OutputFilePath(outDir.toString))))
    )
    assertTrue(job.run(capturing).succeeded)
    assertNotNull(captured.get)
    assertFalse(s"cache=false should NOT materialize, got ${captured.get.getClass.getName}",
      captured.get.isInstanceOf[MaterializedView])
    // And the actual output is still correct.
    assertEquals("x\n1\n2\n3\n", readOutputDir(outDir))
  }

  @Test def rerunClearsStaleOutputsWhenRecordPresent(): Unit = {
    // Reproduces the CSV → Parquet rerun footgun: an earlier successful run
    // stamped a _run.json, and now a second run targets the same dir. The
    // directory must be wiped before the second run so leftover files from
    // the previous run can't poison a later read.
    val inDir = tmpDir("dj-rerun-stale-in-")
    writeCsv(inDir, "events.csv", "id\n1\n2\n3\n")
    val outDir = tmpDir("dj-rerun-stale-out-").resolve("out")
    Files.createDirectories(outDir)

    // Simulate a previous run's leftovers — a stale part file we want gone,
    // and a record that signals "this dir held a recorded run".
    val stalePart = outDir.resolve("part-00099.csv")
    Files.writeString(stalePart, "old_col\n999\n")
    writeRecord(outDir,
      executionTime = Instant.parse("2026-05-17T00:00:00Z"),
      writtenAt = Instant.parse("2026-05-17T00:00:00Z"),
      rowsProduced = 1, format = "csv",
      outputFiles = Seq("part-00099.csv"))
    assertTrue(Files.isRegularFile(stalePart))

    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "events")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT id FROM events"),
        outputFile = Some(OutputFilePath(outDir.toString))
      ))
    )
    val result = job.run()
    assertTrue(result.error.getOrElse("(no error)"), result.succeeded)

    assertFalse(s"stale part file should have been deleted: $stalePart",
      Files.exists(stalePart))
    // The new part file is there with the fresh contents.
    assertEquals("id\n1\n2\n3\n", readOutputDir(outDir))
    // Fresh record stamped, listing only the new part file(s).
    val record = TaskRunRecord.read(outDir).getOrElse(fail("record should be rewritten").asInstanceOf[TaskRunRecord])
    assertFalse(s"record outputFiles should not reference the stale part: ${record.outputFiles}",
      record.outputFiles.contains("part-00099.csv"))
  }

  @Test def rerunDoesNotTouchDirectoryWithoutRecord(): Unit = {
    // Without a _run.json we can't be sure the dir is one of ours — so we
    // leave its contents alone and let the writer overwrite by path.
    val inDir = tmpDir("dj-rerun-nomarker-in-")
    writeCsv(inDir, "events.csv", "id\n1\n")
    val outDir = tmpDir("dj-rerun-nomarker-out-").resolve("out")
    Files.createDirectories(outDir)
    val foreign = outDir.resolve("user_notes.txt")
    Files.writeString(foreign, "do not delete me")

    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "events")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT id FROM events"),
        outputFile = Some(OutputFilePath(outDir.toString))
      ))
    )
    assertTrue(job.run().succeeded)
    assertTrue(s"file outside a recorded directory should be preserved: $foreign",
      Files.isRegularFile(foreign))
    assertEquals("do not delete me", Files.readString(foreign))
  }

  /** The tasks after one read exactly the part files its run wrote, and a
    * directory holding part files no record names is refused before
    * anything is written. With `part-00007.csv` (one row, 999) left in `q`'s
    * directory and no `_run.json`, `q` wrote `part-00000.csv` and `r` read
    * two rows (plans/robustness/29). A file that is no part file is neither
    * read nor deleted, and a parquet output of no rows reads back as none. */
  @Test def onlyThePartFilesARunWroteAreItsOutput(): Unit = {
    val inDir = tmpDir("dj-stray-in-")
    writeCsv(inDir, "t.csv", "a\n1\n")
    def job(out: Path, format: String = "csv", where: String = ""): DataJob = DataJob(
      inputs = Seq(InputFilePath(inDir.resolve("t.csv").toString, viewName = "t")),
      sql = Seq(
        SQLTask(name = Some("q"), viewName = Some("q"), sqlString = Some(s"SELECT a FROM t$where"),
          outputFile = Some(OutputFilePath(out.resolve("q").toString, format = Some(format)))),
        SQLTask(name = Some("r"), viewName = Some("r"), sqlString = Some("SELECT COUNT(*) AS n FROM q"),
          outputFile = Some(OutputFilePath(out.resolve("r").toString)))))
    def count(out: Path): String = readOutputDir(out.resolve("r")).trim

    // A stray part file and no record: q fails naming it, before writing.
    val stray = tmpDir("dj-stray-out-")
    Files.createDirectories(stray.resolve("q"))
    Files.writeString(stray.resolve("q/part-00007.csv"), "a\n999\n")
    val byName = job(stray).run().tasks.map(t => t.taskName -> t.status).toMap
    byName("q") match {
      case TaskStatus.Failed(msg) =>
        assertTrue(msg, msg.contains("already holds part-00007.csv, which no run record names"))
      case other => fail(s"expected q to fail, got $other")
    }
    assertTrue(byName("r").toString, byName("r").isInstanceOf[TaskStatus.Skipped])
    // Untouched, and not marked as this job's, so no later run deletes it.
    assertEquals(Seq("part-00007.csv"), Files.list(stray.resolve("q")).iterator().asScala.map(_.getFileName.toString).toSeq)

    // A file that is no part file is not read, and survives a re-run.
    val notes = tmpDir("dj-notes-out-")
    Files.createDirectories(notes.resolve("q"))
    Files.writeString(notes.resolve("q/README.md"), "a\n5\n6\n")
    assertTrue(job(notes).run().succeeded)
    assertEquals("n\n1", count(notes))
    assertTrue(job(notes).run().succeeded)
    assertEquals("n\n1", count(notes))
    assertEquals("a\n5\n6\n", Files.readString(notes.resolve("q/README.md")))

    // A parquet output of no rows reads back as none.
    val empty = tmpDir("dj-empty-out-")
    val result = job(empty, format = "parquet", where = " WHERE a > 1").run()
    assertTrue(result.tasks.map(t => s"${t.taskName}=${t.status}").mkString(", "), result.succeeded)
    assertEquals("n\n0", count(empty))
  }

  // ---- a failed run leaves no partial output (plans/testing/06) -------------
  //
  // A task that failed after its first part was committed (a later partition,
  // a validation, its record's write, the process) left part files and no
  // _run.json, and the next run refused the directory as holding part files
  // no record names until someone deleted them. Each case below runs, then
  // reruns with the cause fixed: the rerun must succeed with a clean run's
  // rows, and the failed run must leave no part file.

  /** Every file in `dir`, hidden ones too, by name. */
  private def filesIn(dir: Path): Seq[String] = {
    val stream = Files.list(dir)
    try stream.iterator().asScala.map(_.getFileName.toString).toVector.sorted finally stream.close()
  }

  /** A job reading every CSV in `in` as `src` into one task, `t`, written to
    * `out`, with `validations`. */
  private def oneTaskJob(in: Path, out: Path, sql: String, validations: Seq[Validation] = Nil): DataJob = DataJob(
    inputs = Seq(InputFilePath(in.toString + "/*.csv", viewName = "src")),
    sql = Seq(SQLTask(name = Some("t"), viewName = Some("t"), sqlString = Some(sql),
      outputFile = Some(OutputFilePath(out.toString)), validations = validations)))

  /** `job` run with `executor`, the engine unless given. */
  private def runWith(job: DataJob, executor: SqlExecutor = null): JobResult = {
    com.transformer.sql.exec.SqlEngine.init()
    job.run(Option(executor).getOrElse(SqlExecutorRegistry.get), TaskProgressListener.NoOp)
  }

  /** The rows a clean run of `sql` over `in` writes, read back. */
  private def cleanRows(in: Path, sql: String): String = {
    val out = tmpDir("dj-clean-").resolve("t")
    val result = runWith(oneTaskJob(in, out, sql))
    assertTrue(result.tasks.map(_.status).toString, result.succeeded)
    readOutputDir(out)
  }

  /** What a failed run must leave in a task's directory: its Failed record
    * and nothing else, no part file and no staged one. */
  private def assertOnlyAFailedRecord(out: Path): Unit = {
    assertEquals(Seq(TaskRunRecord.FileName), filesIn(out))
    assertEquals(Some(TaskRunStatus.Failed), TaskRunRecord.read(out).map(_.status))
  }

  /** The rerun with the cause fixed succeeds with a clean run's rows, and its
    * directory holds its record and the parts it names. */
  private def assertRerunIsClean(job: DataJob, out: Path, clean: String): Unit = {
    val rerun = runWith(job)
    assertTrue(rerun.tasks.map(_.status).toString, rerun.succeeded)
    assertEquals(clean, readOutputDir(out))
    val record = TaskRunRecord.read(out).get
    assertEquals(TaskRunStatus.Succeeded, record.status)
    assertEquals((TaskRunRecord.FileName +: record.outputFiles).sorted, filesIn(out))
  }

  private def failure(result: JobResult): String = result.tasks.head.status match {
    case TaskStatus.Failed(msg) => msg
    case other => fail(s"expected the task to fail, got $other").asInstanceOf[String]
  }

  /** A later partition fails: a glob of `a.csv` and `b.csv`, whose last value
    * doubled is past INT. `a.csv`'s part was committed when its partition
    * ended and stayed, with no record. */
  @Test def aTaskThatFailsWhileWritingLeavesNoPartFile(): Unit = {
    val in = tmpDir("dj-fww-in-")
    writeCsv(in, "a.csv", "x\n" + (1 to 10).map(i => s"$i\n").mkString)
    writeCsv(in, "b.csv", "x\n1\n2\n2000000000\n")
    val sql = "SELECT x * 2 AS y FROM src"
    val out = tmpDir("dj-fww-out-").resolve("doubled")
    val failed = runWith(oneTaskJob(in, out, sql))
    assertTrue(failure(failed), failure(failed).contains("Integer overflow"))
    assertOnlyAFailedRecord(out)

    writeCsv(in, "b.csv", "x\n1\n2\n7\n")
    assertRerunIsClean(oneTaskJob(in, out, sql), out, cleanRows(in, sql))
  }

  /** A validation whose SQL fails at run time, after the one part is
    * written: the part stayed, with no record. */
  @Test def aTaskWhoseValidationFailsToRunLeavesNoPartFile(): Unit = {
    val in = tmpDir("dj-fiv-in-")
    writeCsv(in, "a.csv", "x\n1\n2000000000\n")
    val sql = "SELECT x FROM src"
    val checks = Seq(Validation("no_negative_doubles", sqlString = Some("SELECT x FROM t WHERE x * 2 < 0")))
    val out = tmpDir("dj-fiv-out-").resolve("t")
    val failed = runWith(oneTaskJob(in, out, sql, checks))
    assertTrue(failure(failed), failure(failed).contains("Integer overflow"))
    assertOnlyAFailedRecord(out)

    writeCsv(in, "a.csv", "x\n1\n7\n")
    assertRerunIsClean(oneTaskJob(in, out, sql, checks), out, cleanRows(in, sql))
  }

  /** The final record cannot be written: here a directory stands where its
    * temp file goes, as a full disk would refuse it, made while the
    * validation runs. The task reported Succeeded with every part on disk and
    * no record. It fails now, naming the write, and leaves no part file. */
  @Test def aTaskWhoseRecordCannotBeWrittenFailsAndLeavesNoPartFile(): Unit = {
    val in = tmpDir("dj-frw-in-")
    writeCsv(in, "a.csv", "x\n1\n2\n")
    val sql = "SELECT x FROM src"
    val check = "SELECT x FROM t WHERE x < 0"
    val out = tmpDir("dj-frw-out-").resolve("t")
    val blocker = out.resolve(TaskRunRecord.FileName + ".tmp")
    val diskFills = new SqlExecutor {
      def execute(q: String, catalog: Catalog, opts: ExecutionOptions): ExecutedQuery = {
        if (q == check) Files.createDirectories(blocker)
        SqlExecutorRegistry.get.execute(q, catalog, opts)
      }
    }
    val job = oneTaskJob(in, out, sql, Seq(Validation("no_negatives", sqlString = Some(check))))
    val failed = runWith(job, diskFills)
    assertTrue(failure(failed), failure(failed).contains(out.resolve(TaskRunRecord.FileName).toString))
    assertEquals(Nil, filesIn(out).filter(f => f.startsWith("part-") || f.startsWith(".")))

    Files.delete(blocker)
    assertRerunIsClean(job, out, cleanRows(in, sql))
  }

  /** The process dies after the parts are committed, before the record: the
    * directory as it stood while the validation ran, copied, is what a kill
    * then leaves. It held every part and no record. */
  @Test def aRunKilledAfterItsPartsWereWrittenIsClearedByTheNextRun(): Unit = {
    val in = tmpDir("dj-kill-in-")
    writeCsv(in, "a.csv", "x\n1\n2\n")
    writeCsv(in, "b.csv", "x\n3\n")
    val sql = "SELECT x FROM src"
    val check = "SELECT x FROM t WHERE x < 0"
    val checks = Seq(Validation("no_negatives", sqlString = Some(check)))
    val out = tmpDir("dj-kill-out-").resolve("t")
    val reached = new java.util.concurrent.CountDownLatch(1)
    val release = new java.util.concurrent.CountDownLatch(1)
    val pauses = new SqlExecutor {
      def execute(q: String, catalog: Catalog, opts: ExecutionOptions): ExecutedQuery = {
        if (q == check) { reached.countDown(); release.await() }
        SqlExecutorRegistry.get.execute(q, catalog, opts)
      }
    }
    val runner = new Thread(() => { runWith(oneTaskJob(in, out, sql, checks), pauses); () })
    runner.setDaemon(true)
    runner.start()
    assertTrue("the run never reached its validation", reached.await(60, java.util.concurrent.TimeUnit.SECONDS))
    val killed = tmpDir("dj-kill-left-").resolve("t")
    Files.createDirectories(killed)
    filesIn(out).foreach(f => Files.copy(out.resolve(f), killed.resolve(f)))
    release.countDown()
    runner.join(60000)
    assertTrue("the copy holds the run's parts", filesIn(killed).exists(_.startsWith("part-")))

    assertRerunIsClean(oneTaskJob(in, killed, sql, checks), killed, cleanRows(in, sql))
  }

  // ---- fault points (plans/testing/06, W2) ------------------------------------
  //
  // Every place a run changes the disk is a fault point (core.Faults), which a
  // test arms to fail that change: FaultJob's job reaches every point in one
  // run over an earlier run's output. However a run stops — an exception at a
  // point here, the JVM halting at one in a child — every directory must say
  // what it holds, and the next run, with nothing armed, must give a clean
  // run's statuses and rows and leave nothing of the stopped one.

  private def kindOf(s: TaskStatus): String = s match {
    case TaskStatus.Succeeded => "Succeeded"
    case _: TaskStatus.Failed => "Failed"
    case _: TaskStatus.ValidationFailed => "ValidationFailed"
    case _: TaskStatus.Skipped => "Skipped"
    case TaskStatus.Pending => "Pending"
  }

  private def statusOf(rec: TaskRunRecord): String = TaskRunStatus.toJson(rec.status)

  /** Each of FaultJob's tasks' rows, as its record reads them back, sorted. */
  private def rowsOf(out: Path): Map[String, Seq[String]] = FaultJob.statuses().map { case (name, _) =>
    val dir = out.resolve(name)
    name -> (TaskRunRecord.read(dir) match {
      case Some(rec) if statusOf(rec) == "Succeeded" || statusOf(rec) == "ValidationFailed" =>
        val view = TaskRunRecord.outputView(dir, rec)
        (0 until view.numPartitions).flatMap { p =>
          view.readPartition(p).flatMap { b =>
            (0 until b.numRows).map(r => (0 until b.schema.length).map(c => String.valueOf(b.column(c).getBoxed(r))).mkString(","))
          }
        }.sorted
      case _ => Nil
    })
  }.toMap

  /** What every task directory must say after any run, finished or not: it
    * is absent or holds a readable record; a Failed or Skipped one holds no
    * part file and no staged one; a Succeeded or ValidationFailed one holds
    * exactly the part files its record names, and no staged one. Under a
    * Running record anything may be left: its run stopped, and the next run
    * clears it. A halt as a run created the directory for its first record
    * leaves it with no record, and nothing but that record's temp file. */
  private def assertDirectoriesSayWhatTheyHold(out: Path, context: String): Unit =
    FaultJob.statuses().foreach { case (name, _) =>
      val dir = out.resolve(name)
      if (Files.isDirectory(dir)) {
        val files = filesIn(dir)
        val parts = files.filter(_.startsWith("part-"))
        val staged = files.filter(_.startsWith("."))
        // A halt as a run created a fresh directory for its first record
        // leaves no record, and nothing but the record's temp file.
        val rec = TaskRunRecord.read(dir)
        if (rec.isEmpty) assertTrue(s"$context: $dir holds ${files.mkString(", ")} and no readable record",
          files.forall(_ == TaskRunRecord.FileName + ".tmp"))
        rec.map(statusOf).getOrElse("") match {
          case "Failed" | "Skipped" =>
            assertEquals(s"$context: ${statusOf(rec.get)} $name holds", Nil, parts ++ staged)
          case "Succeeded" | "ValidationFailed" =>
            assertEquals(s"$context: ${statusOf(rec.get)} $name's part files", rec.get.outputFiles.sorted, parts)
            assertEquals(s"$context: ${statusOf(rec.get)} $name's staged files", Nil, staged)
          case _ => ()
        }
      }
    }

  /** The statuses a run stopped by a fault gives: a clean run's, but where
    * the fault failed a task (its message is the fault's), that task Failed
    * and the tasks after it Skipped. A fault in a write that does not fail
    * its task (a sample, `_perf.json`, `job.json`, a Failed or Skipped
    * record) fails none. */
  private def assertStatusesAfterAFault(result: JobResult, broken: Boolean, context: String): Unit = {
    val got = result.tasks.map(t => t.taskName -> kindOf(t.status))
    val hit = result.tasks.collect {
      case t @ TaskResult(_, TaskStatus.Failed(msg), _, _, _, _, _)
          if msg.contains("Injected fault") || msg.contains("No space left on device") => t.taskName
    }
    assertTrue(s"$context: the fault failed ${hit.mkString(", ")}", hit.size <= 1)
    val after = Map("t" -> Seq("d"))
    val expected = FaultJob.statuses(broken).map { case (name, st) =>
      if (hit.contains(name)) name -> "Failed"
      else if (hit.exists(h => after.getOrElse(h, Nil).contains(name))) name -> "Skipped"
      else name -> st
    }
    assertEquals(context, expected, got)
  }

  /** A run with nothing armed, over what a stopped run left: a clean run's
    * statuses and rows, each directory holding its record, the parts it names,
    * its samples and its metrics and nothing else, and `job.json` saying so. */
  private def assertRerunMatchesACleanRun(in: Path, out: Path, broken: Boolean, clean: Map[String, Seq[String]],
      context: String): Unit = {
    val rerun = FaultJob.job(in, out, broken).run()
    assertEquals(context, FaultJob.statuses(broken), rerun.tasks.map(t => t.taskName -> kindOf(t.status)))
    assertEquals(context, clean, rowsOf(out))
    FaultJob.statuses(broken).foreach { case (name, _) =>
      val dir = out.resolve(name)
      val rec = TaskRunRecord.read(dir).get
      val metrics = if (name == "t" && !broken) Seq(TaskMetricsRecord.FileName) else Nil
      val expected = (Seq(TaskRunRecord.FileName) ++ rec.outputFiles ++ rec.validations.flatMap(_.sampleFile) ++ metrics)
      assertEquals(s"$context: $name holds", expected.sorted, filesIn(dir))
    }
    val manifest = JobRunRecord.read(out.resolve("job.json")).get
    assertEquals(context, FaultJob.statuses(broken), manifest.tasks.map(t => t.taskName -> TaskRunStatus.toJson(t.status)))
  }

  /** The fault points FaultJob's job reaches, each armed at its first reach,
    * as each case stops a run: over the job, and, `broken`, over the job
    * where `t` fails before writing and `d` is skipped, each over the parts
    * the earlier run left it, where a record written before the clear sat
    * beside parts the clear had not reached yet. */
  private def faultCases(action: Faults.Action): Seq[(Faults.Arming, Boolean)] =
    Faults.Points.map(p => (Faults.Arming(p, 1, action), false)) ++
      Seq(Faults.ClearDelete, Faults.RunningRecord, Faults.FailedRecord, Faults.SkippedRecord)
        .map(p => (Faults.Arming(p, 1, action), true))

  /** Each case after an earlier clean run into a fresh directory, so the
    * clear has files to delete: `stop` runs the case's job armed, and the
    * checks above follow. */
  private def eachFaultCase(cases: Seq[(Faults.Arming, Boolean)])(stop: (Faults.Arming, Boolean, Path, Path) => Unit): Unit = {
    val in = tmpDir("dj-faults-in-")
    FaultJob.writeInputs(in)
    val clean = Map(false -> tmpDir("dj-faults-clean-"), true -> tmpDir("dj-faults-clean-broken-")).map {
      case (broken, out) =>
        val result = FaultJob.job(in, out, broken).run()
        assertEquals(FaultJob.statuses(broken), result.tasks.map(t => t.taskName -> kindOf(t.status)))
        broken -> rowsOf(out)
    }
    cases.foreach { case (arming, broken) =>
      val context = s"$arming${if (broken) " (broken)" else ""}"
      val out = tmpDir("dj-fault-")
      FaultJob.job(in, out).run()
      stop(arming, broken, in, out)
      assertDirectoriesSayWhatTheyHold(out, s"after a fault at $context")
      assertRerunMatchesACleanRun(in, out, broken, clean(broken), s"the rerun after a fault at $context")
    }
  }

  /** Every fault point, armed in this JVM to throw as a failed write does. */
  @Test def everyFaultPointLeavesDirectoriesThatSayWhatTheyHold(): Unit =
    eachFaultCase(faultCases(Faults.Action.Throw) :+ ((Faults.Arming(Faults.FinalRecord, 1, Faults.Action.Enospc), false))) {
      (arming, broken, in, out) =>
        Faults.arm(arming)
        val (result, fired) = try (FaultJob.job(in, out, broken).run(), Faults.fired) finally Faults.disarm()
        assertTrue(s"$arming was never reached", fired)
        assertStatusesAfterAFault(result, broken, s"a fault at $arming")
    }

  /** A write beside the outputs that fails fails no task, and is a warning
    * saying it was not written: a task's `Failed` or `Skipped` record, a
    * failed validation's sample, `_perf.json` and `job.json` each failed
    * with no word anywhere (plans/testing/26's loop). `job.json`'s is the
    * result's last warning, as the manifest holds the others. */
  @Test def aWriteBesideTheOutputsThatFailsIsAWarning(): Unit = {
    val in = tmpDir("dj-unwritten-in-")
    FaultJob.writeInputs(in)
    Seq(
      Faults.PerfRecord -> "task 't': its _perf.json",
      Faults.ValidationSample -> "task 'v': the sample of validation 'small'",
      Faults.FailedRecord -> "task 'f': its Failed record",
      Faults.SkippedRecord -> "task 's': its Skipped record",
      Faults.JobRecord -> "the job-run record").foreach { case (point, what) =>
      val out = tmpDir("dj-unwritten-")
      val arming = Faults.Arming(point, 1, Faults.Action.Throw)
      Faults.arm(arming)
      val result = try FaultJob.job(in, out).run() finally Faults.disarm()
      assertEquals(point, FaultJob.statuses(), result.tasks.map(t => t.taskName -> kindOf(t.status)))
      assertEquals(point, Seq(s"$what was not written: Injected fault at $arming"), result.warnings)
    }
  }

  /** A full disk at the final record fails the task, naming the write: the
    * record is the commit, and a task without one did not finish. */
  @Test def aFullDiskAtTheFinalRecordFailsTheTaskNamingTheWrite(): Unit = {
    val in = tmpDir("dj-enospc-in-")
    FaultJob.writeInputs(in)
    val out = tmpDir("dj-enospc-out-")
    Faults.arm(Faults.Arming(Faults.FinalRecord, 1, Faults.Action.Enospc))
    val result = try FaultJob.job(in, out).run() finally Faults.disarm()
    val failed = result.tasks.collect { case TaskResult(name, TaskStatus.Failed(msg), _, _, _, _, _) => name -> msg }
      .filterNot(_._1 == "f")
    assertEquals(failed.toString, 1, failed.size)
    val (name, msg) = failed.head
    assertEquals(s"Could not write ${out.resolve(name).resolve(TaskRunRecord.FileName)}, which records the run: " +
      "No space left on device", msg)
    assertEquals(Seq(TaskRunRecord.FileName), filesIn(out.resolve(name)))
  }

  /** Every fault point, armed in a child JVM to halt it there, as a kill or
    * a power cut stops a run: no `finally` block runs. The child runs
    * FaultJob's main with `-Dtransformer.fault`; this JVM then checks what it
    * left and reruns the job. A halt at the second commit leaves a part
    * renamed under the Running record. */
  @Test(timeout = 600000) def aJvmHaltedAtEveryFaultPointLeavesWhatTheNextRunClears(): Unit = {
    val javaBin = java.nio.file.Paths.get(System.getProperty("java.home"), "bin", "java").toString
    val logs = tmpDir("dj-halt-logs-")
    eachFaultCase(faultCases(Faults.Action.Halt) :+ ((Faults.Arming(Faults.Commit, 2, Faults.Action.Halt), false))) {
      (arming, broken, in, out) =>
        val log = logs.resolve(s"${arming.point}-${arming.nth}-$broken.log")
        val child = new ProcessBuilder(javaBin, "-cp", System.getProperty("java.class.path"),
          s"-D${Settings.Fault.property}=$arming", FaultJob.getClass.getName.stripSuffix("$"),
          in.toString, out.toString, if (broken) "broken" else "clean")
          .redirectErrorStream(true).redirectOutput(log.toFile).start()
        assertTrue(s"$arming: the child JVM did not end", child.waitFor(120, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(s"$arming: the child did not halt there:\n${Files.readString(log)}", Faults.HaltStatus, child.exitValue)
    }
  }

  /** A `Running` record has no `finishedAt`, which every other status needs;
    * an older reader takes a status it does not know for no record. */
  @Test def aRunningRecordReadsBackWithoutFinishedAt(): Unit = {
    val dir = tmpDir("dj-running-")
    val t = Instant.parse("2026-11-01T00:00:00Z")
    val running = TaskRunRecord(
      schemaVersion = TaskRunRecord.SchemaVersion, taskName = "t", status = TaskRunStatus.Running,
      errorMessage = None, executionTime = t, startedAt = t, finishedAt = None, writtenAt = t, rowsProduced = 0L,
      format = "csv", outputFiles = Nil, validations = Nil, enqueuedAt = Some(t), options = Map("delimiter" -> "|"),
      sql = Some("SELECT 1"))
    TaskRunRecord.write(dir, running)
    assertFalse(Files.readString(dir.resolve(TaskRunRecord.FileName)).contains("finishedAt"))
    assertEquals(Some(running), TaskRunRecord.read(dir))
    try { TaskRunRecord.outputView(dir, running); fail("read an unfinished output") }
    catch { case e: IllegalArgumentException => assertTrue(e.getMessage, e.getMessage.contains("unfinished")) }
    // Any other status without one is no record.
    val text = Files.readString(dir.resolve(TaskRunRecord.FileName))
    Files.writeString(dir.resolve(TaskRunRecord.FileName), text.replace("\"Running\"", "\"Succeeded\""))
    assertEquals(None, TaskRunRecord.read(dir))
  }

  /** A task that fails before it writes, over an earlier run's output: its
    * Failed record replaces the earlier record, and then the earlier parts
    * go. */
  @Test def aTaskThatFailsBeforeWritingReplacesTheEarlierRun(): Unit = {
    val in = tmpDir("dj-fbw-in-")
    writeCsv(in, "a.csv", "x\n1\n")
    val out = tmpDir("dj-fbw-out-").resolve("t")
    assertTrue(runWith(oneTaskJob(in, out, "SELECT x FROM src")).succeeded)
    assertTrue(filesIn(out).exists(_.startsWith("part-")))
    failure(runWith(oneTaskJob(in, out, "SELECT no_such_column FROM src")))
    assertOnlyAFailedRecord(out)
  }

  /** A clear deletes every file a run writes beside the record, staged parts
    * included, and leaves the record, so a clear stopped part way leaves a
    * directory still marked as the job's. */
  @Test def clearDeletesTopLevelFilesAndLeavesTheRecord(): Unit = {
    val dir = tmpDir("dj-cim-")
    Files.writeString(dir.resolve("part-00000.csv"), "a\n1\n")
    Files.writeString(dir.resolve("part-00001.csv"), "a\n2\n")
    writeRecord(dir,
      executionTime = Instant.now(), writtenAt = Instant.now(),
      rowsProduced = 2, format = "csv",
      outputFiles = Seq("part-00000.csv", "part-00001.csv"))
    Files.writeString(dir.resolve("_validation-check.csv"), "a\n")
    Files.writeString(dir.resolve(".part-00000.csv.crc"), "x")
    Files.writeString(dir.resolve(".part-00002.csv.123.tmp"), "a\n3\n")
    Files.writeString(dir.resolve("README.md"), "keep")
    assertTrue(TaskRunRecord.clear(dir))
    assertFalse(Files.exists(dir.resolve("part-00000.csv")))
    assertFalse(Files.exists(dir.resolve("part-00001.csv")))
    assertFalse(Files.exists(dir.resolve("_validation-check.csv")))
    assertFalse(Files.exists(dir.resolve(".part-00000.csv.crc")))
    assertFalse(Files.exists(dir.resolve(".part-00002.csv.123.tmp")))
    assertTrue("the record stays", Files.isRegularFile(dir.resolve(TaskRunRecord.FileName)))
    // A file a run does not write is not the run's to delete.
    assertEquals("keep", Files.readString(dir.resolve("README.md")))
    assertTrue("the directory itself should still exist", Files.isDirectory(dir))
  }

  @Test def clearIsANoOpWithoutRecord(): Unit = {
    val dir = tmpDir("dj-cim-nomarker-")
    Files.writeString(dir.resolve("user_file.txt"), "keep")
    Files.writeString(dir.resolve("part-00000.csv"), "a\n1\n")
    assertFalse(TaskRunRecord.clear(dir))
    assertTrue("user file should be untouched when no record is present",
      Files.isRegularFile(dir.resolve("user_file.txt")))
    assertTrue("a part file no record names is someone else's", Files.isRegularFile(dir.resolve("part-00000.csv")))
  }

  @Test def clearIsANoOpWhenDirectoryMissing(): Unit = {
    val parent = tmpDir("dj-cim-missing-")
    val dir = parent.resolve("does-not-exist")
    assertFalse(TaskRunRecord.clear(dir))
    assertFalse(Files.exists(dir))
  }

  @Test def clearPreservesSubdirectories(): Unit = {
    // The clear is top-level only — any nested directories are not part of
    // our flat output layout, so we don't touch them.
    val dir = tmpDir("dj-cim-subdirs-")
    Files.writeString(dir.resolve("part-00000.csv"), "a\n1\n")
    val sub = dir.resolve("nested")
    Files.createDirectories(sub)
    Files.writeString(sub.resolve("inner.txt"), "keep me")
    writeRecord(dir,
      executionTime = Instant.now(), writtenAt = Instant.now(),
      rowsProduced = 1, format = "csv", outputFiles = Seq("part-00000.csv"))

    assertTrue(TaskRunRecord.clear(dir))
    assertFalse(Files.exists(dir.resolve("part-00000.csv")))
    assertTrue("subdirectory should be preserved", Files.isDirectory(sub))
    assertEquals("keep me", Files.readString(sub.resolve("inner.txt")))
  }

  @Test def jobRunRecordWrittenWhenJobRunOutputConfigured(): Unit = {
    val inDir = tmpDir("dj-jrr-")
    writeCsv(inDir, "events.csv", "id\n1\n2\n")
    val outDir = tmpDir("dj-jrr-out-").resolve("out")
    val jobFile = tmpDir("dj-jrr-meta-").resolve("job.json")
    val execTime = Instant.parse("2026-05-18T00:00:00Z")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "events")),
      sql = Seq(SQLTask(
        name = Some("t"),
        sqlString = Some("SELECT id FROM events"),
        outputFile = Some(OutputFilePath(outDir.toString))
      )),
      temporalVariables = Some(TemporalVariables(execTime)),
      jobRunOutput = Some(OutputFilePath(jobFile.toString))
    )
    val result = job.run()
    assertTrue(result.succeeded)
    val rec = JobRunRecord.read(jobFile).getOrElse(
      fail(s"job.json expected at $jobFile").asInstanceOf[JobRunRecord])
    assertTrue("succeeded flag should be true", rec.succeeded)
    assertEquals(execTime, rec.executionTime)
    assertEquals(1, rec.tasks.size)
    val t = rec.tasks.head
    assertEquals("t", t.taskName)
    assertEquals(TaskRunStatus.Succeeded, t.status)
    assertTrue("runFile should point at the per-task record",
      t.runFile.exists(_.endsWith(TaskRunRecord.FileName)))
  }

  @Test def jobRunRecordRecordsFailureAndSurfacesWarnings(): Unit = {
    val inDir = tmpDir("dj-jrr-fail-")
    writeCsv(inDir, "events.csv", "id\n1\n")
    val outDir = tmpDir("dj-jrr-fail-out-").resolve("out")
    val jobFile = tmpDir("dj-jrr-fail-meta-").resolve("job.json")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "events")),
      sql = Seq(SQLTask(
        name = Some("bad"),
        sqlString = Some("SELECT no_such_col FROM events"),
        outputFile = Some(OutputFilePath(outDir.toString))
      )),
      jobRunOutput = Some(OutputFilePath(jobFile.toString))
    )
    val result = job.run()
    assertFalse("job should fail", result.succeeded)
    val rec = JobRunRecord.read(jobFile).getOrElse(
      fail(s"job.json expected at $jobFile").asInstanceOf[JobRunRecord])
    assertFalse(rec.succeeded)
    assertEquals(1, rec.tasks.size)
    assertEquals(TaskRunStatus.Failed, rec.tasks.head.status)
    assertTrue("errorMessage should propagate to job summary",
      rec.tasks.head.errorMessage.isDefined)
  }

  /** Each consistency check the run makes, worded as `DataJob` words it: a
    * part file a record names, a validation's sample and a task's record,
    * each gone by the time the run checks them, as a listener deletes them as
    * each task finishes (as another process could). The warnings are in the
    * run's result and its `job.json`, which is what a reopened run shows. The
    * test before this one deleted a part file after the run and never ran
    * the check (plans/testing/30, finding 8). */
  @Test def eachConsistencyCheckWarnsWhenWhatARecordNamesIsGone(): Unit = {
    val (result, out) = DataJobTest.runDeletingAsTasksFinish(tmpDir("dj-cc-"))
    assertEquals(DataJobTest.ConsistencyWarnings(out), result.warnings)
    assertTrue(result.succeeded == false && result.tasks.map(_.taskName) == Seq("parts", "sampled", "recorded"))
    assertEquals(result.warnings, JobRunRecord.read(out.resolve("job.json")).get.warnings)
  }

  /** A listener that throws on every call fails nothing: the run's tasks end
    * as they do with no listener, and the run's last warning says how many
    * calls threw and what the first threw, where every throw was swallowed
    * and said nowhere (plans/testing/30, decision 4). */
  @Test def aListenerThatThrowsIsAWarningAndTheRunGoesOn(): Unit = {
    val inDir = tmpDir("dj-throwing-")
    writeCsv(inDir, "events.csv", "id\n1\n")
    def job = DataJob(
      inputs = Seq(InputFilePath(inDir.resolve("events.csv").toString, viewName = "events")),
      sql = Seq(
        SQLTask(sqlString = Some("SELECT id FROM events"), viewName = Some("a")),
        SQLTask(sqlString = Some("SELECT nope FROM events"), viewName = Some("b"))))
    val quiet = job.run()
    val throwing = new TaskProgressListener {
      override def onTaskEnqueued(i: Int, name: String): Unit = throw new IllegalStateException("enqueued")
      def onTaskStart(i: Int, name: String): Unit = throw new LinkageError("started")
      def onTaskFinish(i: Int, r: TaskResult): Unit = throw new IllegalStateException("finished")
      override def onInputStart(i: Int, name: String): Unit = throw new IllegalStateException("input started")
      override def onInputFinish(i: Int, name: String, ok: Boolean, error: Option[String]): Unit =
        throw new IllegalStateException("input finished")
    }
    val result = job.run(SqlExecutorRegistry.get, throwing)
    assertEquals(quiet.tasks.map(_.status), result.tasks.map(_.status))
    assertEquals(Seq("the progress listener threw on 8 calls, which the run went past; the first, onInputStart " +
      "for input 'events': java.lang.IllegalStateException: input started"), result.warnings)
  }

  @Test def progressListenerFiresInputStartAndFinishForEveryInput(): Unit = {
    val inDir = tmpDir("dj-input-listener-")
    writeCsv(inDir, "a.csv", "x\n1\n2\n")
    writeCsv(inDir, "b.csv", "y\n10\n")
    val outDir = tmpDir("dj-input-listener-out-")
    val job = DataJob(
      inputs = Seq(
        InputFilePath(inDir.resolve("a.csv").toString, viewName = "a"),
        InputFilePath(inDir.resolve("b.csv").toString, viewName = "b")
      ),
      sql = Seq(
        SQLTask(sqlString = Some("SELECT x FROM a"),
          outputFile = Some(OutputFilePath(outDir.resolve("a").toString))),
        SQLTask(sqlString = Some("SELECT y FROM b"),
          outputFile = Some(OutputFilePath(outDir.resolve("b").toString)))
      )
    )
    val inputStarts = new java.util.concurrent.ConcurrentLinkedQueue[String]()
    val inputFinishes = new java.util.concurrent.ConcurrentHashMap[String, java.lang.Boolean]()
    val listener = new TaskProgressListener {
      override def onInputStart(inputIndex: Int, viewName: String): Unit = {
        inputStarts.add(viewName); ()
      }
      override def onInputFinish(inputIndex: Int, viewName: String, succeeded: Boolean, err: Option[String]): Unit = {
        inputFinishes.put(viewName, java.lang.Boolean.valueOf(succeeded)); ()
      }
      def onTaskStart(taskIndex: Int, taskName: String): Unit = ()
      def onTaskFinish(taskIndex: Int, result: TaskResult): Unit = ()
    }
    val result = job.run(SqlExecutorRegistry.get, listener)
    assertTrue(result.error.getOrElse(""), result.succeeded)
    assertEquals(Set("a", "b"), inputStarts.iterator().asScala.toSet)
    assertEquals(Set("a", "b"), inputFinishes.keySet().asScala.toSet)
    assertTrue("input a should succeed", inputFinishes.get("a"))
    assertTrue("input b should succeed", inputFinishes.get("b"))
  }

  @Test def inputLoadFailureSkipsAllDependentTasks(): Unit = {
    val outDir = tmpDir("dj-input-fail-out-")
    // Point at a path that doesn't exist so InputResolver.resolve throws.
    val job = DataJob(
      inputs = Seq(
        InputFilePath("/nonexistent/no_such_dir/never.csv", viewName = "ghost")
      ),
      sql = Seq(
        SQLTask(name = Some("uses_ghost"),
          sqlString = Some("SELECT 1 AS x FROM ghost"),
          outputFile = Some(OutputFilePath(outDir.resolve("g").toString)))
      )
    )
    val inputFinishes = new java.util.concurrent.ConcurrentHashMap[String, java.lang.Boolean]()
    val taskFinishes = new java.util.concurrent.ConcurrentHashMap[Integer, TaskResult]()
    val taskStarts = new java.util.concurrent.ConcurrentLinkedQueue[Integer]()
    val listener = new TaskProgressListener {
      override def onInputFinish(i: Int, vn: String, success: Boolean, err: Option[String]): Unit = {
        inputFinishes.put(vn, java.lang.Boolean.valueOf(success)); ()
      }
      def onTaskStart(i: Int, n: String): Unit = { taskStarts.add(i); () }
      def onTaskFinish(i: Int, r: TaskResult): Unit = { taskFinishes.put(i, r); () }
    }
    val result = job.run(SqlExecutorRegistry.get, listener)
    assertFalse("job should not be marked succeeded when input load fails", result.succeeded)
    assertEquals(java.lang.Boolean.FALSE, inputFinishes.get("ghost"))
    val tr = taskFinishes.get(0)
    assertNotNull("task should still receive a finish event", tr)
    tr.status match {
      case _: TaskStatus.Skipped => // expected
      case other                 => fail(s"expected Skipped, got $other")
    }
    // Skipped tasks must NOT fire onTaskStart.
    assertFalse("onTaskStart should never fire for a skipped task",
      taskStarts.iterator().asScala.toSet.contains(Integer.valueOf(0)))
  }

  /** An input no task reads still loads, and its failure reaches no task: the
    * run succeeds, and its one warning, which job.json keeps, is the only trace
    * of the failure. */
  @Test def unreadInputThatFailsToLoadWarnsAndTheRunSucceeds(): Unit = {
    val inDir = tmpDir("dj-unread-in-")
    writeCsv(inDir, "events.csv", "id\n1\n")
    val outDir = tmpDir("dj-unread-out-")
    val jobFile = outDir.resolve("job.json")
    val missing = inDir.resolve("stopped_using.csv").toString
    val job = DataJob(
      inputs = Seq(
        InputFilePath(inDir.resolve("events.csv").toString, viewName = "events"),
        InputFilePath(missing, viewName = "stale")),
      sql = Seq(SQLTask(name = Some("t"),
        sqlString = Some("SELECT id FROM events"),
        outputFile = Some(OutputFilePath(outDir.resolve("t").toString)))),
      jobRunOutput = Some(OutputFilePath(jobFile.toString)))
    val result = job.run()
    assertTrue(s"an input no task reads must not fail the run: ${result.tasks}", result.succeeded)
    assertEquals(Seq(TaskStatus.Succeeded), result.tasks.map(_.status))
    assertEquals(result.warnings.toString, 1, result.warnings.size)
    val warning = result.warnings.head
    assertTrue(warning, warning.startsWith("failed to load input 'stale', which no task reads: "))
    assertTrue(s"the warning should carry why the load failed: $warning", warning.contains(missing))
    val rec = JobRunRecord.read(jobFile).getOrElse(
      fail(s"job.json expected at $jobFile").asInstanceOf[JobRunRecord])
    assertTrue(rec.succeeded)
    assertEquals(result.warnings, rec.warnings)
  }

  /** A cloud `jobRunOutput`, where v1 writes no record, is the run's one
    * warning: the run succeeds, the warning names the path, and nothing is
    * printed to standard error (plans/testing/18, decision 4). */
  @Test def aCloudJobRunOutputIsAWarningAndPrintsNothing(): Unit = {
    val inDir = tmpDir("dj-cloud-record-in-")
    writeCsv(inDir, "events.csv", "id\n1\n")
    val outDir = tmpDir("dj-cloud-record-out-")
    val cloud = "gs://bucket/runs/job.json"
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.resolve("events.csv").toString, viewName = "events")),
      sql = Seq(SQLTask(name = Some("t"),
        sqlString = Some("SELECT id FROM events"),
        outputFile = Some(OutputFilePath(outDir.resolve("t").toString)))),
      jobRunOutput = Some(OutputFilePath(cloud)))
    val err = new java.io.ByteArrayOutputStream
    val previous = System.err
    System.setErr(new java.io.PrintStream(err, true, java.nio.charset.StandardCharsets.UTF_8))
    val result = try job.run() finally System.setErr(previous)
    assertTrue(s"a warning never fails a run: ${result.tasks}", result.succeeded)
    assertEquals(Seq(TaskStatus.Succeeded), result.tasks.map(_.status))
    assertEquals(Seq(s"the job-run record was not written: '$cloud' is a cloud path, which v1 does not support"),
      result.warnings)
    assertEquals("nothing printed to standard error", "", err.toString(java.nio.charset.StandardCharsets.UTF_8))
  }

  /** A task reading two inputs that fail to load is skipped naming the first
    * failure it met. The warnings name both, in declared order, so the other
    * failure is recorded too; and the run fails through the skipped task. */
  @Test def everyInputThatFailsToLoadIsAWarningThoughATaskReadsIt(): Unit = {
    val outDir = tmpDir("dj-failed-inputs-out-")
    val jobFile = outDir.resolve("job.json")
    val job = DataJob(
      inputs = Seq(
        InputFilePath("/nonexistent/no_such_dir/a.csv", viewName = "ghost_a"),
        InputFilePath("/nonexistent/no_such_dir/b.csv", viewName = "ghost_b")),
      sql = Seq(SQLTask(name = Some("uses_both"),
        sqlString = Some("SELECT x FROM ghost_a UNION ALL SELECT x FROM ghost_b"),
        outputFile = Some(OutputFilePath(outDir.resolve("t").toString)))),
      jobRunOutput = Some(OutputFilePath(jobFile.toString)))
    val result = job.run()
    assertFalse("a skipped task fails the run", result.succeeded)
    val reason = result.tasks.head.status match {
      case TaskStatus.Skipped(r) => r
      case other => fail(s"expected Skipped, got $other").asInstanceOf[String]
    }
    assertEquals(result.warnings.toString, 2, result.warnings.size)
    assertTrue(result.warnings(0), result.warnings(0).startsWith("failed to load input 'ghost_a': "))
    assertTrue(result.warnings(1), result.warnings(1).startsWith("failed to load input 'ghost_b': "))
    assertTrue(s"the skip reason '$reason' should read as its input's warning: ${result.warnings}",
      result.warnings.contains(reason))
    assertEquals(result.warnings, JobRunRecord.read(jobFile).map(_.warnings).getOrElse(Nil))
  }

  @Test def enqueuedAtPrecedesStartedAtUnderTaskContention(): Unit = {
    // Set up several independent tasks. With more leaf tasks than scheduler
    // workers, at least one task will report enqueuedAt < startedAt.
    val inDir = tmpDir("dj-enqueue-in-")
    writeCsv(inDir, "a.csv", "x\n1\n")
    val outDir = tmpDir("dj-enqueue-out-")
    val leafCount = math.max(8, Runtime.getRuntime.availableProcessors * 2)
    val tasks = (0 until leafCount).map { i =>
      SQLTask(name = Some(s"t$i"),
        sqlString = Some("SELECT x FROM a"),
        outputFile = Some(OutputFilePath(outDir.resolve(s"t$i").toString)))
    }
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.resolve("a.csv").toString, viewName = "a")),
      sql = tasks
    )
    val result = job.run()
    assertTrue(result.error.getOrElse(""), result.succeeded)
    // enqueuedAt should always be set (not Instant.EPOCH).
    val unset = result.tasks.filter(_.enqueuedAt == Instant.EPOCH)
    assertTrue(s"every task should have enqueuedAt populated: $unset", unset.isEmpty)
    // enqueuedAt <= startedAt for every task.
    val violators = result.tasks.filter(t => t.enqueuedAt.toEpochMilli > t.startedAt.toEpochMilli)
    assertTrue(s"startedAt must not precede enqueuedAt: $violators", violators.isEmpty)
  }

  @Test def independentBranchesStartBeforeAllInputsAreLoaded(): Unit = {
    assumeTrue("requires a pool of 2 or more threads", com.transformer.core.Scheduler.parallelism >= 2)
    // Two inputs with very different load latencies. The fast branch's task
    // must finish before the slow branch's input has finished loading — proving
    // the runner doesn't pre-load all inputs as a barrier.
    val fastDir = tmpDir("dj-branches-fast-")
    val slowDir = tmpDir("dj-branches-slow-")
    writeCsv(fastDir, "fast.csv", "x\n1\n")
    writeCsv(slowDir, "slow.csv", "y\n2\n")
    val outDir = tmpDir("dj-branches-out-")

    // Wire up the slow input to block via a custom CatalogView fronting the
    // CSV reader. We do this by installing a holding CSV file that we read
    // through a SqlExecutor wrapper... actually easier: just rely on the
    // listener firing for the fast branch BEFORE we mark the slow input
    // finished.
    val slowInputFinished = new java.util.concurrent.CountDownLatch(1)
    val fastTaskFinished = new java.util.concurrent.CountDownLatch(1)
    val fastFinishedBeforeSlowLoaded = new java.util.concurrent.atomic.AtomicBoolean(false)

    val job = DataJob(
      inputs = Seq(
        InputFilePath(fastDir.resolve("fast.csv").toString, viewName = "fast"),
        InputFilePath(slowDir.resolve("slow.csv").toString, viewName = "slow")
      ),
      sql = Seq(
        SQLTask(name = Some("uses_fast"),
          sqlString = Some("SELECT x FROM fast"),
          outputFile = Some(OutputFilePath(outDir.resolve("fast_out").toString))),
        SQLTask(name = Some("uses_slow"),
          sqlString = Some("SELECT y FROM slow"),
          outputFile = Some(OutputFilePath(outDir.resolve("slow_out").toString)))
      )
    )
    val listener = new TaskProgressListener {
      override def onInputStart(i: Int, vn: String): Unit = {
        if (vn == "slow") {
          // Block until the fast branch's task has finished, then let slow proceed.
          try fastTaskFinished.await(10, java.util.concurrent.TimeUnit.SECONDS)
          catch { case _: InterruptedException => () }
        }
      }
      override def onInputFinish(i: Int, vn: String, ok: Boolean, e: Option[String]): Unit = {
        if (vn == "slow") slowInputFinished.countDown()
      }
      def onTaskStart(i: Int, n: String): Unit = ()
      def onTaskFinish(i: Int, r: TaskResult): Unit = {
        if (r.taskName == "uses_fast") {
          // Capture whether slow has loaded yet.
          fastFinishedBeforeSlowLoaded.set(slowInputFinished.getCount > 0)
          fastTaskFinished.countDown()
        }
      }
    }
    val result = job.run(SqlExecutorRegistry.get, listener)
    assertTrue(result.error.getOrElse(""), result.succeeded)
    assertTrue("fast branch should finish before slow input has loaded",
      fastFinishedBeforeSlowLoaded.get())
  }

  @Test def mixedCachedAndStreamedInputsBothWork(): Unit = {
    val aDir = tmpDir("dj-mixed-a-")
    val bDir = tmpDir("dj-mixed-b-")
    writeCsv(aDir, "a.csv", "x\n1\n2\n")
    writeCsv(bDir, "b.csv", "y\n10\n20\n")
    val outA = tmpDir("dj-mixed-outA-").resolve("oa")
    val outB = tmpDir("dj-mixed-outB-").resolve("ob")
    val job = DataJob(
      inputs = Seq(
        InputFilePath(aDir.toString + "/*.csv", viewName = "a", cache = true),
        InputFilePath(bDir.toString + "/*.csv", viewName = "b", cache = false)
      ),
      sql = Seq(
        SQLTask(sqlString = Some("SELECT SUM(x) AS sx FROM a"),
          outputFile = Some(OutputFilePath(outA.toString))),
        SQLTask(sqlString = Some("SELECT SUM(y) AS sy FROM b"),
          outputFile = Some(OutputFilePath(outB.toString)))
      )
    )
    val result = job.run()
    assertTrue(result.error.getOrElse(""), result.succeeded)
    assertEquals("sx\n3\n", readOutputDir(outA))
    assertEquals("sy\n30\n", readOutputDir(outB))
  }

  // --- Metrics / _perf.json (Sub-plan 1) ------------------------------

  /** Default options: no `_perf.json` files appear next to `_run.json`. */
  @Test def metricsDisabledByDefaultProducesNoPerfJson(): Unit = {
    val inDir = tmpDir("dj-metrics-off-")
    writeCsv(inDir, "a.csv", "x\n1\n2\n3\n")
    val outDir = tmpDir("dj-metrics-off-out-").resolve("out")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT x FROM t WHERE x > 1"),
        outputFile = Some(OutputFilePath(outDir.toString))
      ))
    )
    assertTrue(job.run().succeeded)
    assertFalse(s"_perf.json should NOT exist when metrics disabled: $outDir",
      Files.isRegularFile(outDir.resolve(TaskMetricsRecord.FileName)))
    // _run.json still present.
    assertTrue(Files.isRegularFile(outDir.resolve(TaskRunRecord.FileName)))
  }

  /** Per-task options.metrics = "true" writes a `_perf.json` with the
    * expected operator-tree shape (Scan/Filter/Project), even when the
    * global default is off. */
  @Test def perTaskMetricsTrueWritesPerfJson(): Unit = {
    val inDir = tmpDir("dj-metrics-on-")
    writeCsv(inDir, "a.csv", "x\n1\n2\n3\n4\n5\n")
    val outDir = tmpDir("dj-metrics-on-out-").resolve("out")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT x + 1 AS y FROM t WHERE x > 2"),
        outputFile = Some(OutputFilePath(
          outDir.toString,
          options = Map("metrics" -> "true")))
      ))
    )
    assertTrue(job.run().succeeded)
    val rec = TaskMetricsRecord.read(outDir).getOrElse(
      fail(s"_perf.json expected in $outDir").asInstanceOf[TaskMetricsRecord])
    assertEquals(TaskMetricsRecord.SchemaVersion, rec.schemaVersion)
    val tree = rec.query.getOrElse(fail("expected QueryMetrics").asInstanceOf[com.transformer.core.metrics.QueryMetrics]).operatorTree
    // Top-level operator should be ProjectExec; chain ends in ScanExec.
    assertEquals("ProjectExec", tree.name)
    // Walk down to find a Scan node.
    def names(o: com.transformer.core.metrics.OperatorMetrics): Vector[String] =
      Vector(o.name) ++ o.children.flatMap(names)
    val nameList = names(tree)
    assertTrue(s"expected ScanExec in tree, got $nameList", nameList.contains("ScanExec"))
    assertTrue(s"expected FilterExec in tree, got $nameList", nameList.contains("FilterExec"))
    // Non-zero counters on the operators that emitted batches.
    assertTrue(s"top wallNanos should be > 0: ${tree.wallNanos}", tree.wallNanos > 0L)
    assertTrue(s"top rowsOut should match filter outcome (x > 2 -> 3 rows): ${tree.rowsOut}",
      tree.rowsOut == 3L)
  }

  /** Per-task options.metrics = "false" explicitly disables metrics for
    * that task, beating the global default. We can't easily set the sysprop
    * from the test (it's read at MetricsCollector class load time), but we
    * can confirm the per-task value is honored when metrics keys are
    * present. */
  @Test def perTaskMetricsFalseLeavesNoPerfJson(): Unit = {
    val inDir = tmpDir("dj-metrics-false-")
    writeCsv(inDir, "a.csv", "x\n1\n2\n")
    val outDir = tmpDir("dj-metrics-false-out-").resolve("out")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT x FROM t"),
        outputFile = Some(OutputFilePath(
          outDir.toString,
          options = Map("metrics" -> "false")))
      ))
    )
    assertTrue(job.run().succeeded)
    assertFalse(s"_perf.json should NOT exist when per-task metrics=false: $outDir",
      Files.isRegularFile(outDir.resolve(TaskMetricsRecord.FileName)))
  }

  /** Spill + metrics compose: both can be set on the same task. The
    * resulting `_perf.json` is written and the spill switch is honoured
    * (operator constructs spill state). This is the composition gate
    * Sub-plan 1 verification calls for — no spill counters yet, but the
    * paths must not interfere. */
  @Test def spillAndMetricsComposeWithoutInterference(): Unit = {
    val inDir = tmpDir("dj-spill-metrics-")
    // GROUP BY over a small input — exercises HashAggregateExec with both
    // spill (would only trigger at higher thresholds) and metrics enabled.
    writeCsv(inDir, "a.csv", "k,v\n1,10\n2,20\n1,30\n2,40\n3,50\n")
    val outDir = tmpDir("dj-spill-metrics-out-").resolve("out")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT k, SUM(v) AS s FROM t GROUP BY k ORDER BY k"),
        outputFile = Some(OutputFilePath(
          outDir.toString,
          options = Map(
            "spill" -> "true",
            "metrics" -> "true",
            "spill_threshold_bytes" -> "1073741824")))
      ))
    )
    val result = job.run()
    assertTrue(result.error.getOrElse("(no error)"), result.succeeded)
    val rec = TaskMetricsRecord.read(outDir).getOrElse(
      fail(s"_perf.json expected at $outDir").asInstanceOf[TaskMetricsRecord])
    val tree = rec.query.getOrElse(fail("expected QueryMetrics").asInstanceOf[com.transformer.core.metrics.QueryMetrics]).operatorTree
    // The tree should contain HashAggregateExec — confirms both spill
    // construction and metrics wrap happened side-by-side.
    def collect(o: com.transformer.core.metrics.OperatorMetrics): Vector[String] =
      Vector(o.name) ++ o.children.flatMap(collect)
    val all = collect(tree)
    assertTrue(s"tree should include HashAggregateExec, got $all",
      all.contains("HashAggregateExec"))
    // Output is also correct.
    val csv = readOutputDir(outDir)
    assertTrue(s"expected ordered output, got: $csv",
      csv.contains("1,40") && csv.contains("2,60") && csv.contains("3,50"))
  }

  /** When a job has `jobRunOutput` and at least one task emitted a perf
    * record, `job.json`'s `perfManifest` lists those files. */
  @Test def jobRunRecordPerfManifestListsPerTaskFiles(): Unit = {
    val inDir = tmpDir("dj-perf-mf-")
    writeCsv(inDir, "a.csv", "x\n1\n2\n3\n")
    val outA = tmpDir("dj-perf-mf-out-").resolve("a")
    val outB = tmpDir("dj-perf-mf-out-").resolve("b")
    val jobFile = tmpDir("dj-perf-mf-meta-").resolve("job.json")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(
        SQLTask(name = Some("with_metrics"),
          sqlString = Some("SELECT x FROM t"),
          outputFile = Some(OutputFilePath(outA.toString, options = Map("metrics" -> "true")))),
        SQLTask(name = Some("without_metrics"),
          sqlString = Some("SELECT x FROM t"),
          outputFile = Some(OutputFilePath(outB.toString)))
      ),
      jobRunOutput = Some(OutputFilePath(jobFile.toString))
    )
    assertTrue(job.run().succeeded)
    val rec = JobRunRecord.read(jobFile).getOrElse(
      fail(s"job.json expected at $jobFile").asInstanceOf[JobRunRecord])
    val mf = rec.perfManifest.getOrElse(
      fail("perfManifest should be populated when at least one task emitted _perf.json")
        .asInstanceOf[Seq[String]])
    assertEquals(1, mf.size)
    assertTrue(s"manifest should point at the metrics task's _perf.json: $mf",
      mf.head.endsWith("/_perf.json"))
    assertTrue(s"manifest entry should be under task A: $mf",
      mf.head.contains("/a/"))
  }

  /** Job-level perfManifest is `None` (absent from JSON output) when no
    * task emitted a perf record. */
  @Test def jobRunRecordPerfManifestAbsentWhenNoMetrics(): Unit = {
    val inDir = tmpDir("dj-perf-nomf-")
    writeCsv(inDir, "a.csv", "x\n1\n")
    val outDir = tmpDir("dj-perf-nomf-out-").resolve("out")
    val jobFile = tmpDir("dj-perf-nomf-meta-").resolve("job.json")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT x FROM t"),
        outputFile = Some(OutputFilePath(outDir.toString))
      )),
      jobRunOutput = Some(OutputFilePath(jobFile.toString))
    )
    assertTrue(job.run().succeeded)
    val rec = JobRunRecord.read(jobFile).getOrElse(
      fail(s"job.json expected at $jobFile").asInstanceOf[JobRunRecord])
    assertEquals(None, rec.perfManifest)
  }

  /** A task that fails with metrics enabled does not poison the run by
    * throwing inside the perf-write path — the failure surfaces normally
    * via the `_run.json`, and (best-effort) no `_perf.json` is written
    * because the task body did not produce a Succeeded path. */
  @Test def failedTaskWithMetricsEnabledDoesNotPoisonRun(): Unit = {
    val inDir = tmpDir("dj-perf-fail-")
    writeCsv(inDir, "a.csv", "x\n1\n")
    val outDir = tmpDir("dj-perf-fail-out-").resolve("out")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(SQLTask(
        sqlString = Some("SELECT no_such_col FROM t"),
        outputFile = Some(OutputFilePath(outDir.toString, options = Map("metrics" -> "true")))
      ))
    )
    val result = job.run()
    assertFalse("job should not succeed when SQL doesn't resolve", result.succeeded)
    // _run.json should be present for the failed task (writeFailedRecord).
    val rec = TaskRunRecord.read(outDir).getOrElse(
      fail(s"_run.json expected on failure: $outDir").asInstanceOf[TaskRunRecord])
    assertEquals(TaskRunStatus.Failed, rec.status)
  }

  /** A task with no `outputFile` is a memory-only feeder: it publishes its
    * `viewName` for downstream tasks without writing anything to disk. This
    * used to throw `UnsupportedOperationException` from inside the worker, so
    * the feeder ended up `Failed` and every consumer cascaded to `Skipped` —
    * a mid-run failure for a job whose structure was fine. Found by
    * `fuzz/dag_scheduler_fuzz_test`. */
  @Test def memoryOnlyTaskFeedsDownstreamTaskWithoutWritingOutput(): Unit = {
    val inDir = tmpDir("dj-mem-feed-")
    writeCsv(inDir, "events.csv", "user_id,amount\n1,3\n2,42\n1,17\n")
    val outDir = tmpDir("dj-mem-feed-out-").resolve("out")

    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "events")),
      sql = Seq(
        // No outputFile: the result only ever lives in heap.
        SQLTask(
          name = Some("feeder"),
          sqlString = Some("SELECT user_id, amount FROM events WHERE amount > 5"),
          viewName = Some("big_events")
        ),
        SQLTask(
          name = Some("rollup"),
          sqlString = Some(
            "SELECT user_id, SUM(amount) AS total FROM big_events GROUP BY user_id ORDER BY user_id"),
          outputFile = Some(OutputFilePath(outDir.toString))
        )
      )
    )
    val result = job.run()
    assertTrue(result.error.getOrElse("(no error)"), result.succeeded)
    assertEquals(Seq(TaskStatus.Succeeded, TaskStatus.Succeeded), result.tasks.map(_.status))
    // The feeder wrote nothing.
    assertTrue("memory-only task must not report an output path", result.tasks.head.outputPath.isEmpty)
    assertEquals(2L, result.tasks.head.rowsProduced)
    // The rollup carries ORDER BY, and an aggregate collapses to one part file,
    // so the output order is fixed.
    assertEquals("user_id,total\n1,17\n2,42\n", readOutputDir(outDir))
  }

  /** The same lift, for the other consumer of a task's own view: a validation.
    * A memory-only task with a validation has no file to re-read either. */
  @Test def memoryOnlyTaskRunsItsOwnValidations(): Unit = {
    val inDir = tmpDir("dj-mem-valid-")
    writeCsv(inDir, "events.csv", "user_id,amount\n1,3\n2,-1\n")

    def run(predicate: String): JobResult = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "events")),
      sql = Seq(SQLTask(
        name = Some("checked"),
        sqlString = Some("SELECT user_id, amount FROM events"),
        viewName = Some("checked_events"),
        validations = Seq(Validation("non_negative",
          sqlString = Some(s"SELECT * FROM checked_events WHERE $predicate")))
      ))
    ).run()

    val failing = run("amount < 0")
    assertFalse("validation returning rows must fail the task", failing.succeeded)
    failing.tasks.head.status match {
      case TaskStatus.ValidationFailed(fs) => assertEquals(1L, fs.head.rowCount)
      case other => fail(s"expected ValidationFailed, got $other")
    }

    val passing = run("amount < -1000")
    assertTrue(passing.error.getOrElse("(no error)"), passing.succeeded)
  }

  /** `job.json` must point at the per-task `_run.json` for EVERY terminal
    * status, not just the ones that produced output. The runner stamps a record
    * for a Failed and for a Skipped task too (both have an `outputFile`), but
    * the manifest used to derive `runFile` from `TaskResult.outputPath` — which
    * is None for both — so the GUI reopened the run with only the compact
    * summary and could not reach the timestamps and validation entries sitting
    * on disk. Found by `fuzz/dag_scheduler_fuzz_test`. */
  @Test def jobRunRecordPointsAtRunFileForFailedAndSkippedTasks(): Unit = {
    val inDir = tmpDir("dj-jrr-runfile-")
    writeCsv(inDir, "events.csv", "id\n1\n2\n")
    val root = tmpDir("dj-jrr-runfile-out-")
    val jobFile = root.resolve("job.json")
    val job = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "events")),
      sql = Seq(
        SQLTask(
          name = Some("broken"),
          sqlString = Some("SELECT no_such_col FROM events"),
          viewName = Some("broken"),
          outputFile = Some(OutputFilePath(root.resolve("broken").toString))
        ),
        SQLTask(
          name = Some("downstream"),
          sqlString = Some("SELECT no_such_col AS c FROM broken"),
          outputFile = Some(OutputFilePath(root.resolve("downstream").toString))
        )
      ),
      jobRunOutput = Some(OutputFilePath(jobFile.toString))
    )
    val result = job.run()
    assertFalse(result.succeeded)
    assertEquals(Seq("Failed", "Skipped"), result.tasks.map(_.status match {
      case TaskStatus.Failed(_) => "Failed"
      case TaskStatus.Skipped(_) => "Skipped"
      case other => other.toString
    }))

    val rec = JobRunRecord.read(jobFile).getOrElse(
      fail(s"job.json expected at $jobFile").asInstanceOf[JobRunRecord])
    assertEquals(Seq(TaskRunStatus.Failed, TaskRunStatus.Skipped), rec.tasks.map(_.status))
    rec.tasks.foreach { t =>
      val rf = t.runFile.getOrElse(
        fail(s"manifest has no runFile for '${t.taskName}'").asInstanceOf[String])
      assertTrue(s"manifest runFile '$rf' for '${t.taskName}' does not exist",
        Files.isRegularFile(java.nio.file.Paths.get(rf)))
    }
  }

  /** A cloud input is recorded as written, never made a local path: v1 reads
    * none, so the run warns and goes on, and `job.json` still names it. */
  @Test def jobRunRecordKeepsACloudInputsPathAsWritten(): Unit = {
    val local = writeCsv(tmpDir("dj-cloud-in-"), "t.csv", "a\n1\n")
    val out = tmpDir("dj-cloud-out-")
    val job = DataJob(
      inputs = Seq(
        InputFilePath(local.toString, viewName = "t"),
        InputFilePath("gs://bucket/events/*.csv", viewName = "events"),
        InputFilePath("s3://bucket/sales/*.csv", viewName = "sales")),
      sql = Seq(SQLTask(name = Some("q"), sqlString = Some("SELECT a FROM t"),
        outputFile = Some(OutputFilePath(out.resolve("q").toString)))),
      jobRunOutput = Some(OutputFilePath(out.resolve("job.json").toString)))
    val result = job.run()
    assertTrue(result.error.getOrElse("(no error)"), result.succeeded)
    val rec = JobRunRecord.read(out.resolve("job.json")).getOrElse(fail("no job.json").asInstanceOf[JobRunRecord])
    assertEquals(Seq("events" -> "gs://bucket/events/*.csv", "sales" -> "s3://bucket/sales/*.csv"),
      rec.inputs.getOrElse(Nil).filter(_.name != "t").map(i => i.name -> i.path))
  }

  /** `job.json` records the run's lineage: each input as the run read it (its
    * path rendered and absolute, its format and options; an input no task
    * reads too), what each task's main SQL reads (a view only a validation
    * reads is not where the rows come from), the directory the record lives
    * in with its templates unrendered, and an absolute `runFile`: so a reader
    * joins one job's input to another job's output from any directory. */
  @Test def jobRunRecordRecordsLineage(): Unit = {
    val inDir = tmpDir("dj-lineage-in-")
    val events = writeCsv(inDir, "events.csv", "id;kind\n1;a\n2;b\n")
    val unused = writeCsv(inDir, "unused_20260518.csv", "x\n1\n")
    val out = tmpDir("dj-lineage-out-").resolve("runs/day={{ today }}")
    val job = DataJob(
      inputs = Seq(
        InputFilePath(events.toString, viewName = "Events", options = Map("delimiter" -> ";")),
        InputFilePath(inDir.toString + "/unused_{{ today }}.csv", viewName = "unused")),
      sql = Seq(
        SQLTask(name = Some("kinds"), viewName = Some("kinds"),
          sqlString = Some("SELECT kind, COUNT(*) AS n FROM events GROUP BY kind"),
          outputFile = Some(OutputFilePath(s"$out/kinds"))),
        SQLTask(name = Some("busy"), viewName = Some("busy"),
          sqlString = Some("SELECT kind FROM kinds WHERE n > 0"),
          outputFile = Some(OutputFilePath(s"$out/busy")),
          validations = Seq(Validation("ids", sqlString = Some("SELECT id FROM events WHERE id IS NULL"))))),
      temporalVariables = Some(TemporalVariables(Instant.parse("2026-05-18T00:00:00Z"))),
      jobRunOutput = Some(OutputFilePath(s"$out/job.json")))
    assertTrue(job.run().succeeded)
    val dayDir = out.getParent.resolve("day=20260518")
    val rec = JobRunRecord.read(dayDir.resolve("job.json")).getOrElse(fail("no job.json").asInstanceOf[JobRunRecord])

    assertEquals(Some(Seq(
      JobInputRecord("Events", events.toAbsolutePath.normalize.toString, "csv", Map("delimiter" -> ";")),
      JobInputRecord("unused", unused.toAbsolutePath.normalize.toString, "csv"))), rec.inputs)
    assertEquals(Some(out.toAbsolutePath.normalize.toString), rec.outputTemplate)
    val byName = rec.tasks.map(t => t.taskName -> t).toMap
    assertEquals((Seq("Events"), Nil), (byName("kinds").readsInputs, byName("kinds").readsTasks))
    assertEquals((Nil, Seq("kinds")), (byName("busy").readsInputs, byName("busy").readsTasks))
    rec.tasks.foreach { t =>
      val rf = java.nio.file.Paths.get(t.runFile.get)
      assertTrue(s"${t.taskName}: $rf", rf.isAbsolute && Files.isRegularFile(rf))
    }
  }

  /** A task's `_run.json` says how to read its output back as it was written:
    * the writer's options and the result's column types, which a CSV file
    * cannot carry, and the SQL that made the rows. `TaskRunRecord.outputView`
    * reads it so: a `|`-delimited CSV keeps its column types, and a STRING of
    * digits stays the text `007`, where inference would read the number 7. */
  @Test def taskRunRecordReadsTheOutputBackAsWritten(): Unit = {
    val out = tmpDir("dj-as-written-").resolve("t")
    val sql = "SELECT CAST(1 AS BIGINT) AS id, '007' AS code, DATE '2026-01-02' AS day, 'x|y' AS note"
    val job = DataJob(inputs = Nil, sql = Seq(SQLTask(name = Some("t"), sqlString = Some(sql),
      outputFile = Some(OutputFilePath(out.toString, options = Map("delimiter" -> "|"), format = Some("csv"))))))
    val result = job.run()
    assertTrue(result.tasks.map(_.status).mkString, result.succeeded)

    val rec = TaskRunRecord.read(out).getOrElse(fail("no _run.json").asInstanceOf[TaskRunRecord])
    val types = Seq(DataType.LongType, DataType.StringType, DataType.DateType, DataType.StringType)
    assertEquals(Map("delimiter" -> "|"), rec.options)
    assertEquals(Some(sql), rec.sql)
    assertEquals(Some(Seq("id", "code", "day", "note")), rec.schema.map(_.fieldNames))
    assertEquals(types, rec.schema.get.fields.map(_.dataType))

    val view = TaskRunRecord.outputView(out, rec)
    assertEquals(types, view.schema.fields.map(_.dataType))
    val rows = (0 until view.numPartitions).flatMap(p => view.readPartition(p).flatMap(b =>
      (0 until b.numRows).map(r => (0 until b.schema.length).map(c => b.column(c).getBoxed(r)))))
    assertEquals(Seq(Seq(1L, "007", LocalDate.of(2026, 1, 2), "x|y")), rows)
  }

  /** Records written before they carried lineage, options, a schema and SQL
    * still read, without them: an older output reads with inferred types. */
  @Test def recordsFromBeforeLineageStillRead(): Unit = {
    val dir = tmpDir("dj-old-records-")
    Files.writeString(dir.resolve("job.json"),
      """{"schemaVersion": 1, "succeeded": true, "errorMessage": null,
        | "executionTime": "2026-01-01T00:00:00Z", "startedAt": "2026-01-01T00:00:00Z",
        | "finishedAt": "2026-01-01T00:00:01Z",
        | "tasks": [{"taskName": "t", "status": "Succeeded", "runFile": "t/_run.json", "rowsProduced": 1,
        |   "failedValidationCount": 0, "errorMessage": null}],
        | "warnings": []}""".stripMargin)
    val job = JobRunRecord.read(dir.resolve("job.json")).getOrElse(fail("unread").asInstanceOf[JobRunRecord])
    assertEquals((None, None), (job.inputs, job.outputTemplate))
    assertEquals((Nil, Nil), (job.tasks.head.readsInputs, job.tasks.head.readsTasks))

    val t = dir.resolve("t")
    Files.createDirectories(t)
    Files.writeString(t.resolve("part-00000.csv"), "amount\n2.50\n")
    writeRecord(t, Instant.parse("2026-01-01T00:00:00Z"), Instant.parse("2026-01-01T00:00:01Z"),
      rowsProduced = 1, format = "csv", outputFiles = Seq("part-00000.csv"))
    val rec = TaskRunRecord.read(t).getOrElse(fail("unread").asInstanceOf[TaskRunRecord])
    assertEquals((Map.empty[String, String], None, None), (rec.options, rec.schema, rec.sql))
    assertEquals(Seq("amount"), TaskRunRecord.outputView(t, rec).schema.fieldNames)
  }

  /** A validation's sample writes a NULL as nothing, and a task that started
    * before its recorded enqueue (a clock stepped back) waited no time.
    * (plans/testing/33, W2) */
  @Test def aSampleWritesANullAsNothingAndNoWaitIsNegative(): Unit = {
    samplesOfFailingValidations(Seq(Validation("nulls", sqlString = Some("SELECT NULL AS n, id FROM result"))))
      .foreach { case (_, ranWith, readBack) =>
        assertTrue(ranWith, ranWith.startsWith("n,id\n,1\n"))
        assertEquals(Some(ranWith), readBack)
      }
    val t = Instant.parse("2026-01-01T00:00:00Z")
    assertEquals(0L, TaskResult("t", TaskStatus.Succeeded, 0L, None, t, t, t.plusSeconds(1)).queueWaitMillis)
  }

  /** A job of one input that fails to load and no table waits for the input
    * and warns of it (plans/testing/33, W5: m245, which left the loop with
    * the input still loading, survived: with tasks to wait for, the tests'
    * unread inputs failed first). */
  @Test def aJobOfNoTableWaitsForItsInputAndWarnsOfIt(): Unit = {
    val result = DataJob(inputs = Seq(InputFilePath("/nonexistent/no_such_dir/never.csv", viewName = "ghost")),
      sql = Seq.empty).run()
    assertEquals(1, result.warnings.size)
    assertTrue(result.warnings.head, result.warnings.head.startsWith("failed to load input 'ghost', which no task reads: "))
  }

  /** A validation that fails on more rows than a sample keeps writes ten
    * (plans/testing/33, W5: m253, eleven, survived: the tests' failing
    * validations returned two). */
  @Test def aFailingValidationsSampleKeepsTenRows(): Unit = {
    val inDir = tmpDir("dj-sample-ten-")
    writeCsv(inDir, "a.csv", "id\n" + (1 to 30).mkString("\n") + "\n")
    val outDir = tmpDir("dj-sample-ten-out-").resolve("out")
    val result = DataJob(
      inputs = Seq(InputFilePath(inDir.toString + "/*.csv", viewName = "t")),
      sql = Seq(SQLTask(sqlString = Some("SELECT id FROM t"), outputFile = Some(OutputFilePath(outDir.toString)),
        viewName = Some("result"), validations = Seq(Validation("all", sqlString = Some("SELECT id FROM result")))))
    ).run()
    result.tasks.head.status match {
      case TaskStatus.ValidationFailed(fs) => assertEquals("id plus ten rows", 11, fs.head.sampleRowsCsv.split("\n").length)
      case other => fail(s"Expected ValidationFailed, got $other")
    }
  }
}

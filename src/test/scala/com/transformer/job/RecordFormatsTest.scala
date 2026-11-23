package com.transformer.job

import com.transformer.core.Closing
import com.transformer.temporal.TemporalVariables
import org.junit.Assert._
import org.junit.Test

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import java.time.Instant
import scala.jdk.CollectionConverters._

/** The records a run writes, `_run.json` and `job.json`, as every writer the
  * project has had wrote them and as today's writes them
  * (plans/testing/30, W5).
  *
  * `src/test/data/records/` holds one output tree per generation of the
  * format, each written by that generation's own writer: the engine of its
  * commit, compiled from git history, running one fixed job (MANIFEST there
  * says how). Each is read here as a reader reads it today, as Lucene keeps
  * its old indexes; and today's writer is held to a golden of what it writes
  * for the same job, so a change of the format shows as a diff of the golden
  * and is a new generation. */
class RecordFormatsTest {
  import RecordFormatsTest._

  /** Each generation's records read back: every task's status and rows, the
    * fields that generation wrote and, for those it did not, what a reader
    * takes them as; and each output that was written reads back as rows. */
  @Test def everyGenerationOfRecordsReadsAsItsWriterWroteIt(): Unit = {
    val found = listDirs(Root).filter(d => Files.isDirectory(d.resolve("out"))).map(_.getFileName.toString)
    assertEquals("the generations under src/test/data/records", Generations.map(_.dir), found)
    Generations.foreach { g =>
      val out = Root.resolve(g.dir).resolve("out")
      val job = JobRunRecord.load(out.resolve("job.json")).fold(why => throw new AssertionError(s"${g.dir}: $why"), identity)
      assertEquals(g.dir, (false, Seq("kept", "checked", "broken", "skipped")), (job.succeeded, job.tasks.map(_.taskName)))
      assertEquals(g.dir, Seq(TaskRunStatus.Succeeded, TaskRunStatus.ValidationFailed, TaskRunStatus.Failed,
        TaskRunStatus.Skipped), job.tasks.map(_.status))
      assertEquals(g.dir, Seq(3L, 3L, 0L, 0L), job.tasks.map(_.rowsProduced))
      assertEquals(g.dir, Seq(0, 1, 0, 0), job.tasks.map(_.failedValidationCount))
      // What each generation added to job.json, and what a reader takes it as before.
      assertEquals(g.dir, g.entryTimes, job.tasks.forall(t => t.startedAt.isDefined && t.finishedAt.isDefined))
      assertEquals(g.dir, if (g.entryTimes) Seq(FailedValidation("k_at_most_1", 2L)) else Nil,
        job.tasks(1).failedValidations)
      assertEquals(g.dir, g.lineage, job.inputs.isDefined)
      assertEquals(g.dir, if (g.lineage) Seq("events") else Nil, job.tasks.head.readsInputs)
      assertEquals(g.dir, if (g.lineage) Seq("kept") else Nil, job.tasks(1).readsTasks)
      assertEquals(g.dir, g.perfManifest, job.perfManifest.isDefined)
      // Each task's own record.
      Seq("kept", "checked", "broken", "skipped").zip(job.tasks).foreach { case (task, entry) =>
        val dir = out.resolve(task)
        val rec = TaskRunRecord.load(dir).fold(why => throw new AssertionError(s"${g.dir} $task: $why"), identity)
        assertEquals(s"${g.dir} $task", (task, entry.status, entry.rowsProduced), (rec.taskName, rec.status, rec.rowsProduced))
        assertEquals(s"${g.dir} $task", Instant.parse("2026-01-02T03:04:05Z"), rec.executionTime)
        assertEquals(s"${g.dir} $task enqueuedAt", g.enqueuedAt, rec.enqueuedAt.isDefined)
        assertEquals(s"${g.dir} $task schema", g.schema && TaskRunStatus.wroteOutput(rec.status), rec.schema.isDefined)
        assertEquals(s"${g.dir} $task sql", g.schema, rec.sql.isDefined)
      }
      // The outputs read back as the tasks after them read them.
      assertEquals(g.dir, Seq(Seq(1, 10), Seq(2, 20), Seq(3, 30)), rows(out.resolve("kept")))
      assertEquals(g.dir, Seq(Seq(1, 20), Seq(2, 40), Seq(3, 60)), rows(out.resolve("checked")))
      val checked = TaskRunRecord.read(out.resolve("checked")).get
      val sample = checked.validations.find(!_.passed).flatMap(_.sampleFile)
        .flatMap(TaskRunRecord.readValidationSample(out.resolve("checked"), _))
      assertEquals(g.dir, Some("k\n2\n3\n"), sample)
      assertTrue(g.dir, TaskRunRecord.read(out.resolve("broken")).get.errorMessage.exists(_.contains("nope")))
    }
  }

  /** Today's writer writes the golden, its instants and the directory it ran
    * in replaced by placeholders. A difference is a change of the format:
    * add the old golden's tree as a generation (docs/conventions.md, "A record
    * format change adds a fixture generation") and copy the printed records
    * into `src/test/data/records/golden/`. */
  @Test def todaysWriterWritesTheGolden(): Unit = {
    val root = Files.createTempDirectory("records-golden-").toRealPath()
    FixedJob.run(root)
    val out = root.resolve("out")
    // Where a record differs, today's is saved among the test's outputs
    // (bazel-testlogs/.../record_formats_test/test.outputs), to copy over the
    // golden once the change is meant.
    val saved = Option(System.getenv("TEST_UNDECLARED_OUTPUTS_DIR")).map(Paths.get(_).resolve("golden"))
    val differ = GoldenFiles.filter { name =>
      val written = normalized(Files.readString(out.resolve(name)), root)
      val golden = Root.resolve("golden").resolve(name)
      val same = Files.isRegularFile(golden) && Files.readString(golden) == written
      if (!same) saved.foreach { dir =>
        Files.createDirectories(dir.resolve(name).getParent)
        Files.writeString(dir.resolve(name), written)
      }
      !same
    }
    assertTrue(s"today's writer differs from the golden in ${differ.mkString(", ")}; its records are in the " +
      "test's outputs (golden/), and a change of the format is a new generation (src/test/data/records/MANIFEST)",
      differ.isEmpty)
  }

  /** README's two examples of a record read with the readers, as the fields
    * README names them. */
  @Test def readmesRecordExamplesReadAsDocumented(): Unit = {
    val readme = new String(Files.readAllBytes(Paths.get("README.md")), StandardCharsets.UTF_8)
    def example(section: String): String = {
      val from = readme.indexOf(section)
      assertTrue(s"README has no $section", from >= 0)
      val start = readme.indexOf("```json\n", from) + "```json\n".length
      readme.substring(start, readme.indexOf("```", start))
    }
    val dir = Files.createTempDirectory("records-readme-")
    Files.writeString(dir.resolve(TaskRunRecord.FileName), example("### Per-task `_run.json`"))
    val rec = TaskRunRecord.load(dir).fold(why => throw new AssertionError(why), identity)
    assertEquals(("spend_by_tier", TaskRunStatus.ValidationFailed, 2L), (rec.taskName, rec.status, rec.rowsProduced))
    assertEquals(Map("delimiter" -> "|"), rec.options)
    assertEquals(Some(Seq("tier", "spend")), rec.schema.map(_.fieldNames.toSeq))
    assertEquals(Seq("customer_id_unique" -> false, "row_count_positive" -> true), rec.validations.map(v => v.name -> v.passed))
    assertTrue(rec.sql.exists(_.startsWith("SELECT tier")))
    Files.writeString(dir.resolve("job.json"), example("### Per-job `job.json`"))
    val job = JobRunRecord.load(dir.resolve("job.json")).fold(why => throw new AssertionError(why), identity)
    assertEquals(Some("/data/runs/marketing/day={{ today }}"), job.outputTemplate)
    assertEquals(Some(Seq(JobInputRecord("customers", "/data/runs/jaffle_shop/customers", "parquet"))), job.inputs)
    assertEquals(Seq("customer_segments"), job.tasks.map(_.taskName))
    assertEquals(Seq(Seq("customers")), job.tasks.map(_.readsInputs))
  }

  /** A record of a schema version this build does not read is unreadable,
    * saying which version, where it was read as version 1 whatever its fields
    * meant; one with no version is from before records carried one, and is. */
  @Test def aRecordOfAnotherSchemaVersionIsNeverReadAsVersion1(): Unit = {
    val src = Root.resolve(Generations.last.dir).resolve("out")
    val dir = Files.createTempDirectory("records-version-")
    val record = Files.readString(src.resolve("kept").resolve(TaskRunRecord.FileName))
    val job = Files.readString(src.resolve("job.json"))
    Seq("2", "0", "1.5", "\"1\"").foreach { v =>
      Files.writeString(dir.resolve(TaskRunRecord.FileName), record.replace("\"schemaVersion\": 1,", s"\"schemaVersion\": $v,"))
      assertEquals(v, Left(s"unreadable: _run.json at ${dir.resolve(TaskRunRecord.FileName)} is of schema version " +
        s"${v.replace("\"", "")}, which this build does not read; it reads version 1"), TaskRunRecord.load(dir))
      assertEquals(v, None, TaskRunRecord.read(dir))
      Files.writeString(dir.resolve("job.json"), job.replace("\"schemaVersion\": 1,", s"\"schemaVersion\": $v,"))
      assertTrue(v, JobRunRecord.load(dir.resolve("job.json")).left.exists(_.contains(s"is of schema version")))
    }
    Files.writeString(dir.resolve(TaskRunRecord.FileName), record.replace("\"schemaVersion\": 1,\n", ""))
    assertEquals(Some(1), TaskRunRecord.read(dir).map(_.schemaVersion))
    assertEquals(Left("missing"), TaskRunRecord.load(dir.resolve("nowhere")))
  }

  /** A record is read through the one door a text file is read by
    * (`core/TextFile`; plans/testing/24, W4): a leading byte-order mark is
    * skipped, and a byte that is not UTF-8 makes the record unreadable,
    * naming the file and the byte's offset, `_run.json`, `job.json` and
    * `_perf.json` alike. A record read with `Files.readString` named no
    * offset, and one of another charset was refused in Java's words. */
  @Test def aRecordIsReadAsUtf8ItsByteOrderMarkSkipped(): Unit = {
    val src = Root.resolve(Generations.last.dir).resolve("out")
    val dir = Files.createTempDirectory("records-encoding-")
    val bom = Array(0xef, 0xbb, 0xbf).map(_.toByte)
    def write(name: String, bytes: Array[Byte]): Path = Files.write(dir.resolve(name), bytes)
    def latin1(text: String): Array[Byte] = {
      val at = text.indexOf("\"kept\"")
      val bytes = text.getBytes(StandardCharsets.UTF_8)
      bytes(at + 1) = 0xe9.toByte
      bytes
    }
    for (name <- Seq(TaskRunRecord.FileName, "job.json", "_perf.json")) {
      val text = Files.readString(src.resolve(if (name == "job.json") name else s"kept/$name"))
      val file = write(name, bom ++ text.getBytes(StandardCharsets.UTF_8))
      name match {
        case TaskRunRecord.FileName => assertTrue(TaskRunRecord.load(dir).isRight)
        case "job.json" => assertTrue(JobRunRecord.load(file).isRight)
        case _ => assertTrue(com.transformer.core.metrics.TaskMetricsRecord.read(dir).isDefined)
      }
      val bad = latin1(text)
      write(name, bad)
      val offset = text.indexOf("\"kept\"") + 1
      val why = s"$file is not UTF-8 text: the byte at offset $offset, 0xE9, is no part of a UTF-8 character; " +
        "save the file as UTF-8"
      name match {
        case TaskRunRecord.FileName => assertEquals(Left(s"unreadable: $why"), TaskRunRecord.load(dir))
        case "job.json" => assertEquals(Left(s"unreadable: $why"), JobRunRecord.load(file))
        case _ => assertEquals(None, com.transformer.core.metrics.TaskMetricsRecord.read(dir))
      }
    }
  }

  /** Why a record cannot be read names its file, whatever made it so: a
    * record that is no JSON was `unreadable: JSON parse error at position
    * 40: ...`, and one whose time is no instant `unreadable: Text '...' could
    * not be parsed`, naming no file (found by csv_fuzz_test's mutation
    * property, plans/testing/24 W8). */
  @Test def anUnreadableRecordNamesItsFile(): Unit = {
    val src = Root.resolve(Generations.last.dir).resolve("out")
    val dir = Files.createTempDirectory("records-located-")
    val record = Files.readString(src.resolve("kept").resolve(TaskRunRecord.FileName))
    val file = dir.resolve(TaskRunRecord.FileName)
    for (broken <- Seq(record.take(40), record.replaceFirst("\"executionTime\": \"2", "\"executionTime\": \"x"))) {
      Files.writeString(file, broken)
      val why = TaskRunRecord.load(dir).swap.getOrElse(throw new AssertionError("read"))
      assertTrue(why, why.startsWith(s"unreadable: _run.json at $file: "))
    }
    val job = dir.resolve("job.json")
    Files.writeString(job, Files.readString(src.resolve("job.json")).take(30))
    val why = JobRunRecord.load(job).swap.getOrElse(throw new AssertionError("read"))
    assertTrue(why, why.startsWith(s"unreadable: job.json at $job: JSON parse error at position "))
  }

  /** Every path a `job.json` holds is absolute, as README says, a relative
    * output's too: `perfManifest` held `relout/t/_perf.json` beside an
    * absolute `runFile` (plans/testing/30, finding 6). */
  @Test def everyPathAJobRecordHoldsIsAbsolute(): Unit = {
    val name = s"records-relative-${System.nanoTime()}"
    val rel = Paths.get(name)
    try {
      FixedJob.run(rel)
      val job = JobRunRecord.read(rel.resolve("out").resolve("job.json")).get
      val paths = job.tasks.flatMap(_.runFile) ++ job.perfManifest.getOrElse(Nil) ++ job.outputTemplate.toSeq ++
        job.inputs.getOrElse(Nil).map(_.path)
      assertEquals(4 + 1 + 1 + 1, paths.size)
      paths.foreach(p => assertTrue(p, Paths.get(p).isAbsolute))
    } finally Files.walk(rel).iterator().asScala.toSeq.reverse.foreach(Files.deleteIfExists(_))
  }

  /** A record of a status no build wrote is unreadable, one whose schema
    * holds an entry that is no column reads without a schema, a remote
    * pattern discovers no record, a directory named as a part file is no
    * part, and a sample is written into a directory not there yet.
    * (plans/testing/33, W2) */
  @Test def aRecordsEdgesReadAsNoOtherTestReadsThem(): Unit = {
    val dir = Files.createTempDirectory("record-edges-")
    def record(status: String, schema: String): String =
      s"""{"schemaVersion": 1, "taskName": "t", "status": "$status", "errorMessage": null, """ +
        """"executionTime": "2026-01-01T00:00:00Z", "startedAt": "2026-01-01T00:00:00Z", """ +
        """"finishedAt": "2026-01-01T00:00:00Z", "writtenAt": "2026-01-01T00:00:00Z", "rowsProduced": 1, """ +
        s""""format": "csv", "outputFiles": [], "validations": [], "schema": $schema}"""
    Files.writeString(dir.resolve("_run.json"), record("Bogus", "[]"))
    assertTrue(TaskRunRecord.load(dir).isLeft)
    Files.writeString(dir.resolve("_run.json"), record("Succeeded", "[1]"))
    assertEquals(Right(None), TaskRunRecord.load(dir).map(_.schema))
    assertEquals(Nil, TaskRunRecord.discover("gs://bucket/out/{{ today }}"))
    Files.createDirectories(dir.resolve("part-00000.csv"))
    Files.writeString(dir.resolve("part-00001.csv"), "a\n")
    assertEquals(Seq("part-00001.csv"), TaskRunRecord.listPartFiles(dir))
    val samples = dir.resolve("not/yet")
    val name = TaskRunRecord.writeValidationSample(samples, "v", "a\n1\n", Set.empty)
    assertEquals(Some("a\n1\n"), TaskRunRecord.readValidationSample(samples, name))
  }
}

object RecordFormatsTest {

  val Root: Path = Paths.get("src/test/data/records")

  /** What a generation's writer wrote: its directory, and which of the fields
    * added since the first it has. */
  final case class Generation(dir: String, enqueuedAt: Boolean, perfManifest: Boolean, entryTimes: Boolean,
      schema: Boolean, lineage: Boolean)

  /** Every generation, oldest first (MANIFEST). */
  val Generations: Seq[Generation] = Seq(
    Generation("2026-05-18-d3c7234", enqueuedAt = false, perfManifest = false, entryTimes = false, schema = false, lineage = false),
    Generation("2026-05-19-b23364e", enqueuedAt = true, perfManifest = false, entryTimes = false, schema = false, lineage = false),
    Generation("2026-05-20-4010927", enqueuedAt = true, perfManifest = true, entryTimes = false, schema = false, lineage = false),
    Generation("2026-10-15-9612506", enqueuedAt = true, perfManifest = true, entryTimes = true, schema = false, lineage = false),
    Generation("2026-11-01-de45124", enqueuedAt = true, perfManifest = true, entryTimes = true, schema = true, lineage = true))

  /** The records the golden holds, under `out/`. */
  val GoldenFiles: Seq[String] =
    Seq("job.json") ++ Seq("kept", "checked", "broken", "skipped").map(t => s"$t/${TaskRunRecord.FileName}")

  /** `text` with every instant but the execution time `<instant>`, and the
    * directory the job ran in `<root>`. */
  def normalized(text: String, root: Path): String =
    text.replace(root.toString, "<root>")
      .replaceAll("\"\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?Z\"", "\"<instant>\"")
      .replace("\"executionTime\": \"<instant>\"", "\"executionTime\": \"2026-01-02T03:04:05Z\"")

  /** An output's rows, read as the tasks after it read it, as INT pairs. */
  def rows(dir: Path): Seq[Seq[Int]] = {
    val view = TaskRunRecord.outputView(dir, TaskRunRecord.read(dir).get)
    (0 until view.numPartitions).flatMap { p =>
      Closing.draining(view.readPartition(p))(_.toVector).flatMap { b =>
        (0 until b.numRows).map(r => (0 until b.schema.length).map(c => b.column(c).getBoxed(r).toString.toInt))
      }
    }.sortBy(_.head)
  }

  private def listDirs(dir: Path): Seq[Path] = {
    val s = Files.list(dir)
    try s.iterator().asScala.filter(Files.isDirectory(_)).toVector.sortBy(_.getFileName.toString)
    finally s.close()
  }

  /** The job every generation's fixture was written by (the fixtures'
    * MANIFEST names the driver, which runs the same job at each commit). */
  object FixedJob {
    def run(root: Path): JobResult = {
      Files.createDirectories(root.resolve("data"))
      Files.writeString(root.resolve("data/events.csv"), "k,v\n1,10\n2,20\n3,30\n")
      val out = root.resolve("out")
      def output(view: String, format: String, options: Map[String, String] = Map.empty) =
        Some(OutputFilePath(out.resolve(view).toString, options = options, format = Some(format)))
      DataJob(
        inputs = Seq(InputFilePath(root.resolve("data/events.csv").toString, "events")),
        sql = Seq(
          SQLTask(sqlString = Some("SELECT k, v FROM events"), outputFile = output("kept", "csv", Map("metrics" -> "true")),
            validations = Seq(Validation("no_negative_k", sqlString = Some("SELECT k FROM kept WHERE k < 0"))),
            viewName = Some("kept"), name = Some("kept")),
          SQLTask(sqlString = Some("SELECT k, v * 2 AS doubled FROM kept"), outputFile = output("checked", "parquet"),
            validations = Seq(Validation("k_at_most_1", sqlString = Some("SELECT k FROM checked WHERE k > 1"))),
            viewName = Some("checked"), name = Some("checked")),
          SQLTask(sqlString = Some("SELECT nope FROM events"), outputFile = output("broken", "csv"),
            viewName = Some("broken"), name = Some("broken")),
          SQLTask(sqlString = Some("SELECT k FROM broken"), outputFile = output("skipped", "csv"),
            viewName = Some("skipped"), name = Some("skipped"))),
        temporalVariables = Some(TemporalVariables(Instant.parse("2026-01-02T03:04:05Z"))),
        jobRunOutput = Some(OutputFilePath(out.resolve("job.json").toString))).run()
    }
  }
}

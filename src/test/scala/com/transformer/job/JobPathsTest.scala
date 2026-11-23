package com.transformer.job

import com.google.common.jimfs.{Configuration, Jimfs}
import com.transformer.core.PathScheme
import com.transformer.read.csv.PathGlob
import com.transformer.temporal.TemporalVariables
import org.junit.Assert._
import org.junit.Test

import java.nio.file.{Files, Path, Paths}
import java.time.Instant
import java.util.Locale

/** The paths a job builds from text: what a templated output path finds on
  * disk for the GUI's partition picker, and what a path's scheme says. */
class JobPathsTest {

  private def record(dir: Path, writtenAt: Instant): Unit =
    TaskRunRecord.write(dir, TaskRunRecord(
      schemaVersion = TaskRunRecord.SchemaVersion,
      taskName = "t",
      status = TaskRunStatus.Succeeded,
      errorMessage = None,
      executionTime = writtenAt,
      startedAt = writtenAt,
      finishedAt = Some(writtenAt),
      writtenAt = writtenAt,
      rowsProduced = 1L,
      format = "csv",
      outputFiles = Nil,
      validations = Nil))

  private val Jan1 = Instant.parse("2026-01-01T00:00:00Z")
  private val Jan2 = Instant.parse("2026-01-02T00:00:00Z")

  /** Every character of a templated output path outside its placeholders is
    * itself: the whole path was read as a pattern, so under `Projects [work]`
    * the picker found no run, and under `star*dir` it found a stranger's
    * beside its own (plans/testing/30, finding 1). */
  @Test def discoverReadsEveryCharacterOutsideAPlaceholderAsItIs(): Unit = {
    val root = Files.createTempDirectory("paths-discover-")
    val decoys = Map("star*dir" -> "starXdir", "what?dir" -> "whatXdir", "a{b,c}" -> "ab")
    Seq("Projects [work]", "a]b", "Projects {work}", "a{b,c}", "star*dir", "what?dir").foreach { name =>
      val base = root.resolve(name).resolve("out").resolve("t")
      record(base.resolve("day=20260101"), Jan1)
      record(base.resolve("day=20260102"), Jan2)
      decoys.get(name).foreach(d => record(root.resolve(d).resolve("out/t/day=20260103"), Jan2.plusSeconds(1)))
      val found = TaskRunRecord.discover(base.toString + "/day={{ today }}")
      assertEquals(name, Seq(base.resolve("day=20260102"), base.resolve("day=20260101")), found.map(_._1))
    }
  }

  /** A segment's text around its placeholders is itself, each placeholder any
    * characters, at any depth after the first. */
  @Test def discoverMatchesEachTemplatedSegmentByItsOwnText(): Unit = {
    val root = Files.createTempDirectory("paths-segments-")
    record(root.resolve("dt=2026-01-01/hour=05"), Jan1)
    record(root.resolve("dt=2026-01-02/hour=07"), Jan2)
    record(root.resolve("dt=2026-01-02/minute=07"), Jan2)
    record(root.resolve("x=2026-01-02/hour=07"), Jan2)
    val found = TaskRunRecord.discover(root.toString + "/dt={{ iso_date }}/hour={{ current_hour_pad }}")
    assertEquals(Seq(root.resolve("dt=2026-01-02/hour=07"), root.resolve("dt=2026-01-01/hour=05")), found.map(_._1))
  }

  /** A pattern whose first templated segment sits right under the root is
    * walked from the root, where it used to be walked from the working
    * directory, so `/day=20260101/_run.json` was never found and a working
    * directory's `day=...` was (plans/testing/19's held m235). On an
    * in-memory file system, which can be written at its root. */
  @Test def discoverWalksAPatternRightUnderTheRootFromTheRoot(): Unit = {
    val fs = Jimfs.newFileSystem(Configuration.unix())
    try {
      record(fs.getPath("/day=20260101"), Jan1)
      // The working directory of this file system is /work: what the old root
      // read found.
      record(fs.getPath("").toAbsolutePath.resolve("day=20260102"), Jan2)
      assertEquals(Seq(fs.getPath("/day=20260101")), TaskRunRecord.discover(fs, "/day={{ today }}").map(_._1))
      assertEquals(Seq(fs.getPath("/work/day=20260102")), TaskRunRecord.discover(fs, "day={{ today }}").map(_._1))
    } finally fs.close()
  }

  // ---- a path's scheme (plans/testing/30, decision 2) ----------------------

  /** Schemes a user might write, other than `file`. */
  private val RemoteSchemes = Seq("gs", "s3", "s3a", "s3n", "hdfs", "abfs", "abfss", "wasbs", "gcs", "http", "https", "ftp")

  /** `scheme` in lower case, upper case and with a capital first letter. */
  private def spellings(scheme: String): Seq[String] =
    Seq(scheme, scheme.toUpperCase(Locale.ROOT), scheme.head.toUpper.toString + scheme.tail).distinct

  /** What a path's scheme is, and whether it is on this machine. */
  @Test def aSchemeIsTwoCharactersOrMoreBeforeColonSlashSlash(): Unit = {
    assertEquals(Some("gs"), PathScheme.of("gs://b/x.csv"))
    assertEquals(Some("S3A"), PathScheme.of("S3A://b/x"))
    assertEquals(Some("git+ssh"), PathScheme.of("git+ssh://h/x"))
    Seq("data/x.csv", "/data/x.csv", "C://data", "c:/data", "C:\\data", "://x", "1a://x", "a b://x", "file:x.csv",
      "data/s3://x").foreach(p => assertEquals(p, None, PathScheme.of(p)))
    Seq("data/x.csv", "/x", "file:///x", "FILE:///x", "File://localhost/x").foreach(p =>
      assertFalse(p, PathScheme.isRemote(p)))
    Seq("gs://b", "S3://b", "s3a://b", "hdfs://nn/x", "file://otherhost/x", "file://").foreach(p =>
      assertTrue(p, PathScheme.isRemote(p)))
    assertEquals("/data/x.csv", PathScheme.local("file:///data/x.csv"))
    assertEquals("/data/x.csv", PathScheme.local("FILE://localhost/data/x.csv"))
    assertEquals("data/x.csv", PathScheme.local("data/x.csv"))
  }

  /** A scheme starts with an ASCII letter and holds ASCII alone, `+`, `-`
    * and `.` among its others; a `file:///C:/` path names its drive where
    * the file system's separator is a backslash, and keeps its slash
    * elsewhere. (plans/testing/33, W2) */
  @Test def aSchemeIsAsciiAndADriveIsWindowsAlone(): Unit = {
    val e = new String(Character.toChars(0xE9))
    Seq(e + "a://x", "a" + e + "://x").foreach(p => assertEquals(p, None, PathScheme.of(p)))
    assertEquals(Some("a-b.c"), PathScheme.of("a-b.c://x"))
    val windows = Jimfs.newFileSystem(Configuration.windows())
    assertEquals("C:/data", PathScheme.local("file:///C:/data", windows))
    assertEquals("/C:/data", PathScheme.local("file:///C:/data", Jimfs.newFileSystem(Configuration.unix())))
    assertEquals("/1:/data", PathScheme.local("file:///1:/data", windows))
    assertEquals("/x", PathScheme.local("file:///x", windows))
  }

  /** A path's format is its extension's, else a `.parquet` or `.csv` within
    * it (a glob's), else CSV; an output's partition count is 1 or more.
    * (plans/testing/33, W2) */
  @Test def aPathsFormatIsItsExtensionsElseOneWithinIt(): Unit = {
    assertEquals("parquet", InputFilePath("data.parquet/part-*", viewName = "a").detectedFormat)
    assertEquals("csv", InputFilePath("data.csv.d/x", viewName = "a").detectedFormat)
    assertEquals(Seq("parquet", "csv", "parquet", "csv", "csv"),
      Seq("out.parquet", "out.csv", "out.parquet/x", "out.csv/x", "out").map(OutputFilePath(_).detectedFormat))
    assertTrue(assertThrows(classOf[IllegalArgumentException],
      () => { val _ = OutputFilePath("out", maxPartitions = Some(0)) }).getMessage.contains("must be >= 1"))
  }

  /** A task skipped because its input failed to load writes no record when
    * its output is remote: there is no place here to write one.
    * (plans/testing/33, W2) */
  @Test def aSkippedTaskWithARemoteOutputWritesNoRecord(): Unit = {
    val result = DataJob(
      inputs = Seq(InputFilePath("/nonexistent/no_such_dir/never.csv", viewName = "ghost")),
      sql = Seq(SQLTask(name = Some("t"), viewName = Some("t"), sqlString = Some("SELECT * FROM ghost"),
        outputFile = Some(OutputFilePath("gs://bucket/out/t"))))).run()
    assertTrue(result.tasks.head.status.toString, result.tasks.head.status.isInstanceOf[TaskStatus.Skipped])
  }

  /** Every scheme but `file`, in each letter case, is refused as `gs://` and
    * `s3://` are: as an input its load fails and the task reading it is
    * skipped, as an output its task fails, and as the run's record the run
    * says it was not written. Only a lowercase `gs://` or `s3://` used to
    * count, so the others were written under the working directory as
    * relative paths (`./s3a:/bucket/out`) and the run succeeded
    * (plans/testing/30, finding 2). */
  @Test def everySchemeButFileIsRefusedInEveryCaseAsAnInputAnOutputAndARunRecord(): Unit = {
    val root = Files.createTempDirectory("paths-schemes-")
    val data = root.resolve("data.csv")
    Files.writeString(data, "k\n1\n")
    for (scheme <- RemoteSchemes; written <- spellings(scheme)) {
      val remote = s"$written://bucket"
      val job = DataJob(
        inputs = Seq(InputFilePath(s"$remote/in.csv", "remote_in"), InputFilePath(data.toString, "local_in")),
        sql = Seq(
          SQLTask(sqlString = Some("SELECT k FROM remote_in"), viewName = Some("reads_remote"),
            outputFile = Some(OutputFilePath(root.resolve(s"out-$written").resolve("a").toString))),
          SQLTask(sqlString = Some("SELECT k FROM local_in"), viewName = Some("writes_remote"),
            outputFile = Some(OutputFilePath(s"$remote/out/b")))),
        temporalVariables = Some(TemporalVariables(Jan1)),
        jobRunOutput = Some(OutputFilePath(s"$remote/runs/job.json")))
      val result = job.run()
      val inputRefusal =
        s"failed to load input 'remote_in': Cloud paths are not yet implemented (v1.1). Got: '$remote/in.csv'. " +
          "For v1, download files locally first or use a local path."
      assertEquals(written, Seq(
        TaskStatus.Skipped(inputRefusal),
        TaskStatus.Failed(s"Cloud output paths not yet implemented (v1.1). Got: '$remote/out/b'")),
        result.tasks.map(_.status))
      assertEquals(written, Seq(inputRefusal,
        s"the job-run record was not written: '$remote/runs/job.json' is a cloud path, which v1 does not support"),
        result.warnings)
      // Nothing was written under the working directory as a relative path.
      assertFalse(written, Files.exists(Paths.get(written + ":")))
    }
  }

  /** A `file://` path, in each letter case, is a path on this machine: read
    * as an input, written as an output, and the run's record written there
    * naming the task's record by its local path. `file:///...` used to be
    * written under the working directory as `./file:/...`. */
  @Test def aFilePathInEveryCaseIsAPathOnThisMachine(): Unit = {
    val root = Files.createTempDirectory("paths-file-").toRealPath()
    val data = root.resolve("data.csv")
    Files.writeString(data, "k\n1\n2\n")
    for (written <- spellings("file") :+ "file://localhost") {
      def url(p: Path): String = if (written.endsWith("localhost")) s"$written$p" else s"$written://$p"
      val out = root.resolve(s"out-${written.replace("://", "-")}")
      val job = DataJob(
        inputs = Seq(InputFilePath(url(data), "in")),
        sql = Seq(SQLTask(sqlString = Some("SELECT k FROM in"), viewName = Some("t"),
          outputFile = Some(OutputFilePath(url(out.resolve("t")))))),
        temporalVariables = Some(TemporalVariables(Jan1)),
        jobRunOutput = Some(OutputFilePath(url(out.resolve("job.json")))))
      val result = job.run()
      assertTrue(s"$written: ${result.tasks} ${result.warnings}", result.succeeded)
      assertEquals(written, Nil, result.warnings)
      assertEquals(written, Some(out.resolve("t").toString), result.tasks.head.outputPath)
      assertEquals(written, Some(2L), TaskRunRecord.read(out.resolve("t")).map(_.rowsProduced))
      val record = JobRunRecord.read(out.resolve("job.json")).getOrElse(throw new AssertionError(s"$written: no job.json"))
      assertEquals(written, Some(out.resolve("t").resolve(TaskRunRecord.FileName).toString), record.tasks.head.runFile)
      assertEquals(written, Some(Seq(data.toString)), record.inputs.map(_.map(_.path)))
    }
    assertFalse(Files.exists(Paths.get("file:")))
  }

  /** A job directory's input written with a scheme is the scheme's: a
    * `file://` one is read, any other refused, never joined to the job
    * directory as a relative path. */
  @Test def aDirectoryJobsInputWithASchemeIsNeverJoinedToTheJobDirectory(): Unit = {
    val jobDir = Files.createTempDirectory("paths-job-scheme-")
    val data = jobDir.resolve("elsewhere.csv")
    Files.writeString(data, "k\n1\n")
    Files.createDirectories(jobDir.resolve("inputs/local"))
    Files.writeString(jobDir.resolve("inputs/local/config.json"), s"""{"path": "file://$data"}""")
    Files.createDirectories(jobDir.resolve("inputs/remote"))
    Files.writeString(jobDir.resolve("inputs/remote/config.json"), """{"path": "S3A://bucket/x.csv"}""")
    val job = DirectoryJobLoader.load(jobDir, outputDir = Some(jobDir.resolve("out").toString))
    assertEquals(Seq(s"file://$data", "S3A://bucket/x.csv"), job.inputs.map(_.path))
  }

  // ---- the file-system matrix (plans/testing/30, W10) ----------------------

  /** A directory job of two CSV inputs, `data/users.csv` (3 rows) and a
    * pattern over the two files in `data/events`, and one table counting
    * both, at `jobDir`. */
  private def countingJob(jobDir: Path): Path = {
    def write(rel: String, text: String): Unit = {
      val p = jobDir.resolve(rel)
      Files.createDirectories(p.getParent)
      Files.writeString(p, text)
    }
    write("data/users.csv", "id\n1\n2\n3\n")
    write("data/events/e1.csv", "id\n1\n")
    write("data/events/e2.csv", "id\n2\n")
    write("inputs/users/config.json", """{"path": "data/users.csv"}""")
    write("inputs/events/config.json", """{"path": "data/events/*.csv"}""")
    write("tables/counts/main.sql",
      "WITH u AS (SELECT COUNT(*) AS n FROM users), e AS (SELECT COUNT(*) AS n FROM events) " +
        "SELECT u.n AS users, e.n AS events FROM u CROSS JOIN e")
    jobDir
  }

  private def counts(out: Path): String = {
    val rec = TaskRunRecord.read(out.resolve("counts")).get
    Files.readString(out.resolve("counts").resolve(rec.outputFiles.head))
  }

  /** A job directory reached through a link, and a data directory that is a
    * link, read as their targets: a pattern under a linked directory matched
    * nothing, the walk following no link (a literal path through it was
    * read). */
  @Test def aLinkedJobDirectoryAndALinkedDataDirectoryAreRead(): Unit = {
    val root = Files.createTempDirectory("paths-links-")
    val real = countingJob(root.resolve("real"))
    val linkedJob = Files.createSymbolicLink(root.resolve("linked-job"), real)
    val result = DirectoryJobLoader.load(linkedJob, outputDir = Some(root.resolve("out1").toString)).run()
    assertTrue(s"${result.warnings} ${result.tasks}", result.succeeded)
    assertEquals("users,events\n3,2\n", counts(root.resolve("out1")))
    // The directory a pattern walks a link to another: the walk started at
    // the link, which it did not follow.
    val other = Files.createDirectories(root.resolve("elsewhere"))
    Files.move(real.resolve("data/events"), other.resolve("events"))
    Files.createSymbolicLink(real.resolve("data/events"), other.resolve("events"))
    val linkedData = DirectoryJobLoader.load(real, outputDir = Some(root.resolve("out2").toString)).run()
    assertTrue(s"${linkedData.warnings} ${linkedData.tasks}", linkedData.succeeded)
    assertEquals("users,events\n3,2\n", counts(root.resolve("out2")))
  }

  /** A job under a long path, and under names with spaces and letters past
    * ASCII, runs, and its record names its input as written. */
  @Test def aJobUnderALongPathOrNamesPastAsciiRuns(): Unit = {
    val root = Files.createTempDirectory("paths-names-")
    val accented = s"d${0xed.toChar}a ${0xfc.toChar}n${0xef.toChar}c${0xf6.toChar}d${0xe9.toChar}"
    val deep = (1 to 12).foldLeft(root)((p, i) => p.resolve(f"level $i%02d " + "x" * 40))
    Seq(root.resolve("My Jobs").resolve(accented), deep).foreach { dir =>
      val jobDir = countingJob(dir.resolve("job"))
      val out = dir.resolve("out")
      val result = DirectoryJobLoader.load(jobDir, outputDir = Some(out.toString)).run()
      assertTrue(s"${jobDir.toString.length}: ${result.warnings} ${result.tasks}", result.succeeded)
      assertEquals("users,events\n3,2\n", counts(out))
      val inputs = JobRunRecord.read(out.resolve("job.json")).get.inputs.get.map(_.path)
      assertEquals(Seq(jobDir.resolve("data/events/*.csv").toString, jobDir.resolve("data/users.csv").toString), inputs)
    }
    assertTrue(deep.toString.length > 500)
  }

  /** An output directory the run cannot write fails its task, naming the
    * directory, and the run goes on; once writable, the rerun succeeds. An
    * input the run cannot read fails its load, which the run's warning names,
    * and skips the task reading it. */
  @Test def anUnwritableOutputAndAnUnreadableInputFailWhatTheyMust(): Unit = {
    val root = Files.createTempDirectory("paths-perms-")
    val jobDir = countingJob(root.resolve("job"))
    val out = Files.createDirectories(root.resolve("out"))
    val readOnly = java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x")
    val writable = java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x")
    Files.setPosixFilePermissions(out, readOnly)
    org.junit.Assume.assumeFalse("the test runs as a user who may write anywhere", Files.isWritable(out))
    try {
      val refused = DirectoryJobLoader.load(jobDir, outputDir = Some(out.toString)).run()
      refused.tasks.head.status match {
        case TaskStatus.Failed(reason) => assertTrue(reason, reason.contains(out.resolve("counts").toString))
        case other => fail(s"a task writing a read-only directory ended $other")
      }
    } finally Files.setPosixFilePermissions(out, writable)
    assertTrue(DirectoryJobLoader.load(jobDir, outputDir = Some(out.toString)).run().succeeded)
    val users = jobDir.resolve("data/users.csv")
    Files.setPosixFilePermissions(users, java.nio.file.attribute.PosixFilePermissions.fromString("-w-------"))
    try {
      val unread = DirectoryJobLoader.load(jobDir, outputDir = Some(root.resolve("out2").toString)).run()
      assertTrue(unread.warnings.toString, unread.warnings.exists(_.startsWith("failed to load input 'users': ")))
      assertTrue(unread.tasks.head.status.isInstanceOf[TaskStatus.Skipped])
    } finally Files.setPosixFilePermissions(users, writable)
  }

  /** Two tasks whose names differ only by case are one name, which the job
    * refuses: a directory job cannot even hold both on a volume that does not
    * tell case apart, and their outputs collide by place (`TaskDagTest`). */
  @Test def twoTablesWhoseNamesDifferOnlyByCaseAreRefused(): Unit = {
    val msg = try {
      TaskDag.build(Seq(SQLTask(sqlString = Some("SELECT 1 AS k"), viewName = Some("Sales")),
        SQLTask(sqlString = Some("SELECT 2 AS k"), viewName = Some("sales"))), Set.empty,
        TemporalVariables(Jan1)); ""
    } catch { case e: IllegalArgumentException => e.getMessage }
    assertTrue(msg, msg.startsWith("Duplicate task viewName 'sales'"))
  }

  // ---- Windows' rules, on an in-memory file system (decision 5) ------------

  /** Every path the job module builds from text, by Windows' rules: a
    * drive's root, `\` and `/` both separators, a `*` that is no path, names
    * that ignore case. Read off an in-memory file system that answers as
    * Windows' does, as the product's jar ships for Windows. A task's output
    * path holds no pattern character, so the default file system reads it on
    * Windows as anywhere, and a SQL file's path is its job directory's. */
  @Test def everyPathTheJobModuleBuildsFromTextFollowsWindowsRules(): Unit = {
    val fs = Jimfs.newFileSystem(Configuration.windows())
    try {
      // What is absolute, asked of the part before any pattern character.
      assertTrue(PathGlob.isAbsolute(fs, "C:\\data\\*.csv"))
      assertTrue(PathGlob.isAbsolute(fs, "C:/data/*.csv"))
      assertFalse(PathGlob.isAbsolute(fs, "data\\*.csv"))
      assertFalse(PathGlob.isAbsolute(fs, "data/*.csv"))
      assertEquals("C:\\work\\data\\*.csv", PathGlob.absolute(fs, "data\\*.csv"))
      assertEquals("C:\\work\\x.csv", PathGlob.absolute(fs, "data\\..\\x.csv"))
      // A job directory under a name a pattern would read, its files found by
      // a pattern written with either separator.
      val jobDir = fs.getPath("C:\\work\\Projects [work]\\job")
      Files.createDirectories(jobDir.resolve("data").resolve("events"))
      Seq("e1.csv", "e2.csv").foreach(f => Files.writeString(jobDir.resolve("data").resolve("events").resolve(f), "id\n1\n"))
      Files.writeString(jobDir.resolve("data").resolve("users.csv"), "id\n1\n")
      val events = Seq("e1.csv", "e2.csv").map(jobDir.resolve("data").resolve("events").resolve(_))
      assertEquals(events, PathGlob.expand(Some(jobDir), "data/events/*.csv"))
      assertEquals(events, PathGlob.expand(Some(jobDir), "data\\events\\*.csv"))
      assertEquals(events, PathGlob.expand(Some(jobDir), jobDir.toString + "\\data\\events\\*.CSV"))
      assertEquals(Seq(jobDir.resolve("data\\users.csv")), PathGlob.expand(Some(jobDir), "DATA\\Users.csv"))
      // The loader joins a relative path to the job directory, which stays a
      // base never read as a pattern.
      Files.createDirectories(jobDir.resolve("inputs").resolve("events"))
      Files.writeString(jobDir.resolve("inputs").resolve("events").resolve("config.json"), """{"path": "data/events/*.csv"}""")
      Files.createDirectories(jobDir.resolve("tables"))
      val loaded = DirectoryJobLoader.load(jobDir, outputDir = Some("C:\\out"))
      val in = loaded.inputs.head
      assertEquals(Some(jobDir.toString), in.baseDir)
      assertEquals(events, PathGlob.expand(Some(fs.getPath(in.baseDir.get)), in.path))
      // The GUI writes a path under the job directory relative, with `/`.
      val config = JobFiles.addInput(jobDir, "users", jobDir.resolve("data\\users.csv").toString, None, cache = true, Map.empty)
      assertTrue(Files.readString(config), Files.readString(config).contains("\"path\": \"data/users.csv\""))
      // The partition picker, on Windows' separators.
      record(fs.getPath("C:\\out\\t\\day=20260101"), Jan1)
      assertEquals(Seq(fs.getPath("C:\\out\\t\\day=20260101")), TaskRunRecord.discover(fs, "C:\\out\\t\\day={{ today }}").map(_._1))
      assertEquals(Seq(fs.getPath("C:\\out\\t\\day=20260101")), TaskRunRecord.discover(fs, "C:/out/t/day={{ today }}").map(_._1))
      // Two outputs whose names differ only by case are one directory.
      Files.createDirectories(fs.getPath("C:\\out\\Sales"))
      assertEquals(OutputPlace.of("C:\\out\\Sales", fs), OutputPlace.of("c:\\OUT\\sales", fs))
      assertNotEquals(OutputPlace.of("C:\\out\\Sales", fs), OutputPlace.of("C:\\out\\Sales2", fs))
      // A file:// path of a drive.
      assertEquals("C:/data/x.csv", PathScheme.local("file:///C:/data/x.csv", fs))
    } finally fs.close()
  }
}

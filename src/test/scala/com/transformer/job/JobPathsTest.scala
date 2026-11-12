package com.transformer.job

import com.google.common.jimfs.{Configuration, Jimfs}
import com.transformer.core.PathScheme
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
}

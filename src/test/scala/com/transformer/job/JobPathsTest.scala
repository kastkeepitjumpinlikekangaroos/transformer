package com.transformer.job

import com.google.common.jimfs.{Configuration, Jimfs}
import org.junit.Assert._
import org.junit.Test

import java.nio.file.{Files, Path}
import java.time.Instant

/** The paths a job builds from text: what a templated output path finds on
  * disk for the GUI's partition picker. */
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
}

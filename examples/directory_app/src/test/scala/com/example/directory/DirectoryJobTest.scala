package com.example.directory

import com.transformer.job.{DirectoryJobLoader, TaskStatus}
import com.transformer.temporal.TemporalVariables

import org.junit.Assert._
import org.junit.Test

import java.nio.file.{Files, Paths}
import java.time.Instant

/** The directory example as its deploy jar runs it, in the default suite and
  * so under every whole-suite configuration: its two tasks Succeeded, the
  * validation found no row, each task's rows what its data makes, and the
  * output directory templated by the execution time's day. */
class DirectoryJobTest {

  @Test def bothTasksSucceedIntoTheDaysDirectory(): Unit = {
    val out = Files.createTempDirectory("directory-out")
    val job = DirectoryJobLoader.load(
      jobDir = Paths.get("examples/directory_app/job"),
      outputDir = Some(out.toString + "/day={{ today }}"),
      temporalVariables = Some(TemporalVariables(Instant.parse("2026-01-01T05:30:21Z"))))
    assertEquals("validations", 1, job.sql.map(_.validations.size).sum)
    val result = job.run()
    val notSucceeded = result.tasks.filter(_.status != TaskStatus.Succeeded).map(t => s"${t.taskName}: ${t.status}")
    assertEquals(s"tasks that did not succeed (the job's error: ${result.error})", Nil, notSucceeded)
    // Every event joined to its user, and the buys of each of the two tiers
    // that bought.
    assertEquals(Map("enriched_events" -> 11L, "spend_by_tier" -> 2L),
      result.tasks.map(t => t.taskName -> t.rowsProduced).toMap)
    Seq("enriched_events", "spend_by_tier").foreach { t =>
      assertTrue(s"$t's directory", Files.isDirectory(out.resolve("day=20260101").resolve(t)))
    }
  }
}

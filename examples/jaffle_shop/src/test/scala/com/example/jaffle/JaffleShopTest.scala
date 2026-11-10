package com.example.jaffle

import com.transformer.core.KeyHash
import com.transformer.job.{DirectoryJobLoader, TaskStatus}
import com.transformer.temporal.TemporalVariables

import org.junit.Assert._
import org.junit.Assume.assumeTrue
import org.junit.Test

import java.nio.file.{Files, Paths}
import java.time.Instant

/** The jaffle-shop job as CLAUDE.md's second step runs it by hand, in the
  * default suite and so under every whole-suite configuration: the job
  * directory run into the test's temporary directory, every one of its 15
  * tasks Succeeded, so each of its 26 validations (DBT's data tests) found no
  * row, and each task's rows as many as the job has always made, since a
  * validation passes over a table that came out empty too. */
class JaffleShopTest {

  /** The rows each task writes, from the deploy jar's run (2026-11-10). */
  private val Rows: Map[String, Long] = Map(
    "customer_orders_summary" -> 935L,
    "customers" -> 935L,
    "locations" -> 6L,
    "order_items" -> 90900L,
    "order_items_summary" -> 61465L,
    "order_supplies_summary" -> 10L,
    "orders" -> 61948L,
    "products" -> 10L,
    "stg_customers" -> 935L,
    "stg_locations" -> 6L,
    "stg_order_items" -> 90900L,
    "stg_orders" -> 61948L,
    "stg_products" -> 10L,
    "stg_supplies" -> 65L,
    "supplies" -> 65L)

  @Test def everyTaskSucceedsWithEveryValidationPassing(): Unit = {
    // Every key hash 0 (--config=hashzero) makes each of the job's hash maps,
    // up to 90,900 keys, a scan per lookup on one core: the job took 286 s of
    // the target's 300 there (2026-11-10), and 2 s under every other
    // configuration. hash_zero_test holds every operator to collisions on
    // queries of its own.
    assumeTrue("every key hash 0 makes the job's hash maps a scan per lookup, minutes on one core", !KeyHash.zero)
    val out = Files.createTempDirectory("jaffle-out")
    val job = DirectoryJobLoader.load(
      jobDir = Paths.get("examples/jaffle_shop/job"),
      outputDir = Some(out.toString),
      temporalVariables = Some(TemporalVariables(Instant.parse("2026-01-01T00:00:00Z"))))
    assertEquals("tables", 15, job.sql.size)
    assertEquals("validations", 26, job.sql.map(_.validations.size).sum)
    val result = job.run()
    val notSucceeded = result.tasks.filter(_.status != TaskStatus.Succeeded).map(t => s"${t.taskName}: ${t.status}")
    assertEquals(s"tasks that did not succeed (the job's error: ${result.error})", Nil, notSucceeded)
    assertTrue(result.succeeded)
    assertEquals(Rows, result.tasks.map(t => t.taskName -> t.rowsProduced).toMap)
  }
}

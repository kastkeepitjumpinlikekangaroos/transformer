package com.transformer.bench

import com.transformer.core.metrics.{MetricsCollector, OperatorMetrics, TaskMetricsRecord}
import com.transformer.job.{DataJob, DirectoryJobLoader}
import com.transformer.temporal.TemporalVariables

import org.junit.Assert._
import org.junit.Test

import java.nio.file.{Files, Path, Paths}
import java.time.Instant
import scala.collection.mutable

/** Perf-tagged regression guard for the jaffle workload, run as two targets,
  * one a mode: `jaffle_regression_test` with spill off, and
  * `jaffle_spill_regression_test` with spill on for every task
  * (`transformer.macro.force_spill`), which fails an iteration whose operators
  * spilled nothing (its hash joins spill, grace hash; its aggregates stay under
  * their threshold). Both settings are read once a JVM (`DataJob.forceSpill`,
  * `MetricsCollector.globalDefault`), so each target's JVM starts with its own
  * (`jvm_flags`); set inside the test, as they were, the spill-on mode ran
  * unspilled after the spill-off one and was compared with the spill-on
  * baseline, which had not spilled either (plans/testing/20, finding 7).
  *
  * Opt-in via `bazel test //... --test_tag_filters=perf`: the baselines are
  * the machine's that captured them, so the threshold means something only
  * there (docs/benchmarking.md §5).
  *
  * # Approach
  *
  * In-process invocation of [[DataJob.run]] rather than running the
  * pre-built deploy jar via a `ProcessBuilder`, which would need the jar as a
  * test resource or a cross-package binary dependency. The in-process route
  * runs the same `DataJob.run` code path the deploy jar would. The regression
  * threshold is set conservatively (20% spill-off, 25% spill-on) to absorb the
  * in-process warm-JIT advantage over the macro bench's fresh JVM an
  * iteration, from which the baselines come (docs/benchmarking.md).
  *
  * # Iterations
  *
  * Two warmup iterations + three measurement iterations. Three medians is
  * the smallest reliable median; the warmups compile the operator-tree hot
  * paths. */
class JaffleRegressionTest {

  @Test def jaffleRegressionGuard(): Unit = {
    assertTrue("metrics on for the whole JVM (the target's jvm_flags)", MetricsCollector.globalDefault)
    val spill = DataJob.forceSpill
    val threshold = if (spill) 0.25 else 0.20
    val workspace = locateWorkspace()
    val jobDir = workspace.resolve("examples/jaffle_shop/job")
    assertTrue(s"the jaffle job at $jobDir (the target's data)", Files.isDirectory(jobDir))
    val baselineFile = workspace.resolve(
      if (spill) "benchmarks/baseline/jaffle_shop_spill.json" else "benchmarks/baseline/jaffle_shop.json")
    assertTrue(s"the baseline at $baselineFile", Files.isRegularFile(baselineFile))
    val baseline = BenchDiff.parseBenchJson(Files.readString(baselineFile))
    val baselineRows = baseline.iterator.map(r => r.taskName -> r.wallNanosMedian).toMap

    val warmup = 2
    val measurements = 3
    val tmp = Files.createTempDirectory(s"jaffle_regression_${if (spill) "spill_on" else "spill_off"}_")
    val perTask = mutable.LinkedHashMap.empty[String, mutable.ArrayBuffer[Long]]
    var i = 0
    while (i < warmup + measurements) {
      val iterDir = tmp.resolve(s"iter-$i")
      Files.createDirectories(iterDir)
      runJaffleOnce(jobDir, iterDir)
      val records = harvest(iterDir)
      if (spill) {
        val spilled = records.map(r => r.query.fold(0L)(q => JaffleRegressionTest.bytesSpilled(q.operatorTree))).sum
        assertTrue(s"iteration $i spilled nothing with spill on for every task", spilled > 0)
      }
      if (i >= warmup) records.foreach { r =>
        val nanos = java.time.Duration.between(r.startedAt, r.finishedAt).toNanos
        perTask.getOrElseUpdate(r.taskName, mutable.ArrayBuffer.empty[Long]) += nanos
      }
      i += 1
    }
    assertEquals("every task's _perf.json", 15, perTask.size)
    val regressions = mutable.ArrayBuffer.empty[String]
    perTask.foreach { case (name, samples) =>
      val median = MacroBenchRunner.median(samples.toIndexedSeq)
      val baseMedian = baselineRows.getOrElse(name, 0L)
      if (baseMedian > 0L) {
        val pct = (median - baseMedian).toDouble / baseMedian.toDouble
        if (pct > threshold) {
          regressions += f"  $name%-32s  baseline=${baseMedian / 1.0e6}%.2f ms  measured=${median / 1.0e6}%.2f ms  delta=${pct * 100}%+6.2f%% (threshold ${(threshold * 100).toInt}%%)"
        }
      }
    }
    if (regressions.nonEmpty) {
      val mode = if (spill) "spill-on" else "spill-off"
      fail(s"jaffle $mode regression:\n" + regressions.mkString("\n"))
    }
  }

  /** Invoke the jaffle workload once, as [[com.example.jaffle.JaffleShopExample.main]]
    * does through [[DirectoryJobLoader]]. */
  private def runJaffleOnce(jobDir: Path, outputDir: Path): Unit = {
    val job = DirectoryJobLoader.load(
      jobDir = jobDir,
      outputDir = Some(outputDir.toString),
      temporalVariables = Some(TemporalVariables(Instant.parse("2026-01-01T00:00:00Z"))))
    val result = job.run()
    assertTrue(s"jaffle iteration must succeed; got error=${result.error}", result.succeeded)
  }

  /** Every `_perf.json` an iteration wrote. */
  private def harvest(iterDir: Path): Vector[TaskMetricsRecord] = {
    val out = mutable.ArrayBuffer.empty[TaskMetricsRecord]
    val walk = Files.walk(iterDir)
    try walk.filter(p => Files.isRegularFile(p) && p.getFileName.toString == TaskMetricsRecord.FileName).forEach { p =>
      TaskMetricsRecord.read(p.getParent).foreach(out += _)
    } finally walk.close()
    out.toVector
  }

  /** The workspace root: the runfiles root in Bazel, where the job and the
    * baselines are the target's data. */
  private def locateWorkspace(): Path = Paths.get(".").toAbsolutePath.normalize()
}

object JaffleRegressionTest {

  /** The bytes an operator tree wrote to spill files: every counter whose
    * name starts `bytesSpilled` (a join's two sides, every other spilling
    * operator's one). */
  def bytesSpilled(op: OperatorMetrics): Long = {
    val own = op.counterNames.indices.iterator.filter(i => op.counterNames(i).startsWith("bytesSpilled")).map(op.counters(_)).sum
    own + op.children.iterator.map(bytesSpilled).sum
  }
}

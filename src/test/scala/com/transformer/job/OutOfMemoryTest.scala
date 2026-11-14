package com.transformer.job

import com.transformer.core.{Catalog, ExecutedQuery, ExecutionOptions, Faults, SqlExecutor, SqlExecutorRegistry}
import com.transformer.sql.exec.SqlEngine
import org.junit.Assert._
import org.junit.Test

import java.nio.file.{Files, Path}

/** Out of memory where a test can make it happen (plans/testing/26, W6;
  * finding 7): the error is injected, as the heap running out throws it
  * wherever a thread stands. A task whose query runs out of memory stops the
  * run, and a cached input whose load does is a warning with its hint.
  * `job:small_heap_test` runs the heap out for real, in child JVMs.
  *
  * The pool is serial (`jvm_flags`), so a task queued behind the one that
  * stops the run starts after the stop: the runner's worker skips it `not
  * run`, a path no test reached before. */
class OutOfMemoryTest {

  private def tmpDir(prefix: String): Path = Files.createTempDirectory(prefix)

  private def input(in: Path): Path = {
    val f = in.resolve("a.csv")
    Files.writeString(f, "x\n1\n2\n")
    f
  }

  /** `a` and `b`, each over input `src`, each writing CSV, and `c`, over
    * `a`; `a` is queued first. */
  private def job(in: Path, out: Path): DataJob = {
    def output(name: String) = Some(OutputFilePath(out.resolve(name).toString, format = Some("csv")))
    DataJob(
      inputs = Seq(InputFilePath(in.resolve("a.csv").toString, viewName = "src")),
      sql = Seq(
        SQLTask(name = Some("a"), viewName = Some("a"), sqlString = Some("SELECT x FROM src"), outputFile = output("a")),
        SQLTask(name = Some("b"), viewName = Some("b"), sqlString = Some("SELECT x * 2 AS y FROM src"),
          outputFile = output("b")),
        SQLTask(name = Some("c"), viewName = Some("c"), sqlString = Some("SELECT x * 3 AS z FROM a"),
          outputFile = output("c"))),
      jobRunOutput = Some(OutputFilePath(out.resolve("job.json").toString)))
  }

  @Test def runsOnASerialPool(): Unit =
    assertEquals(1, com.transformer.core.Scheduler.parallelism)

  /** `a`'s query runs out of memory: `a` fails saying so, with what to do;
    * the run says it stopped after `a`; `b`, queued behind `a`, is skipped
    * `not run` by the pool thread that picks it up after the stop, and `c`,
    * after `a`, as its upstream failed; each record and `job.json` say so,
    * and a rerun answers as a clean run, with no cleanup. */
  @Test def aTaskOutOfMemoryStopsTheRunAndTheTaskQueuedBehindItIsNotRun(): Unit = {
    val in = tmpDir("oom-in-")
    input(in)
    val out = tmpDir("oom-out-")
    SqlEngine.init()
    val engine = SqlExecutorRegistry.get
    val stopping = new SqlExecutor {
      def execute(sql: String, catalog: Catalog, opts: ExecutionOptions): ExecutedQuery =
        if (sql.trim == "SELECT x FROM src") throw new OutOfMemoryError("Java heap space")
        else engine.execute(sql, catalog, opts)
    }
    val result = job(in, out).run(stopping, TaskProgressListener.NoOp)
    val failure = "out of memory (java.lang.OutOfMemoryError: Java heap space); give the JVM more heap with -Xmx, " +
      "or let the task spill to disk (\"spill\": \"true\" in its output options)"
    val stop = s"the job stopped after task 'a' failed: $failure"
    assertEquals(Some(stop), result.error)
    assertFalse(result.succeeded)
    assertEquals(Seq(TaskStatus.Failed(failure), TaskStatus.Skipped(s"not run: $stop"),
      TaskStatus.Skipped("upstream failed: a")), result.tasks.map(_.status))
    assertEquals(Seq("Failed", "Skipped", "Skipped"),
      Seq("a", "b", "c").map(t => TaskRunRecord.read(out.resolve(t)).map(r => TaskRunStatus.toJson(r.status)).getOrElse("none")))
    assertEquals(Some(stop), JobRunRecord.read(out.resolve("job.json")).flatMap(_.errorMessage))
    val rerun = job(in, out).run()
    assertEquals(None, rerun.error)
    assertEquals(Seq(TaskStatus.Succeeded, TaskStatus.Succeeded, TaskStatus.Succeeded), rerun.tasks.map(_.status))
  }

  /** A cached input whose load runs out of memory fails to load, and its
    * warning says how to stop caching it (`DataJob.oomHint`, which no test
    * reached); its task is skipped with it. The error is injected at the
    * load's first file operation (`transformer.fault=io:1:oom`). */
  @Test def aCachedInputOutOfMemoryIsAWarningWithItsHint(): Unit = {
    val in = tmpDir("oom-in-")
    val f = input(in)
    val out = tmpDir("oom-out-")
    val one = DataJob(
      inputs = Seq(InputFilePath(f.toString, viewName = "src")),
      sql = Seq(SQLTask(name = Some("t"), viewName = Some("t"), sqlString = Some("SELECT x FROM src"),
        outputFile = Some(OutputFilePath(out.resolve("t").toString, format = Some("csv"))))))
    SqlEngine.init()
    Faults.arm(Faults.Arming(Faults.Io, 1, Faults.Action.Oom))
    val result = try one.run() finally Faults.disarm()
    val warning = s"failed to load input 'src': Injected fault at io:1:oom (open $f)\nHint: an input is too large " +
      "to cache in memory. Set `cache: false` on the input (in its config.json, or via InputFilePath(cache = false)) " +
      "so it streams from disk on each query instead of being fully materialized."
    assertEquals(Seq(warning), result.warnings)
    assertEquals(Seq(TaskStatus.Skipped(warning)), result.tasks.map(_.status))
  }
}

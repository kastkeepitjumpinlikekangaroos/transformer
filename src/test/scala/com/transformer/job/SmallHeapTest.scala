package com.transformer.job

import com.transformer.cli.Cli
import com.transformer.core.Settings
import org.junit.Assert._
import org.junit.Test

import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.TimeUnit
import scala.jdk.CollectionConverters._

/** A heap too small for the rows (plans/testing/26, W5; findings 5 and 6):
  * each operator that holds rows runs in a child JVM at a small `-Xmx`,
  * `transformer run` over a directory job, its one task reading `big`, a
  * million rows read from disk (`cache: false`), more than that heap holds.
  * Without spill each runs out: the run ends within a bound, exits 1,
  * prints the task's out-of-memory failure with what to do about it, and
  * leaves its task's directory holding its `Failed` record, no part file and
  * no spill directory. With spill on (`"spill": "true"`, a 2 MB threshold)
  * a sort completes at 64 MB and a join at 128 MB, each over the failed
  * run's directory: the rerun needs no cleanup. A window over every row has
  * no spill, and a GROUP BY and a DISTINCT fold every spilled run back into
  * one map before they emit (finding 6, decision 2 (a) held), so each of
  * those runs out with spill as without, and reruns clean at 512 MB. A
  * window with a PARTITION BY runs out at 96 MB with spill as without:
  * its sixteen bucket files' writers each hold their pages until the bucket
  * closes, as much heap as its rows take at this size (held for the user,
  * plans/testing/26).
  *
  * Tagged `exclusive`: a heap's bound is a time, and nothing else of the
  * suite runs beside it. The children run at the default configuration,
  * `JAVA_TOOL_OPTIONS` out of their environment. */
class SmallHeapTest {
  import SmallHeapTest._

  @Test def aSortRunsOutAt64MbAndCompletesWithSpill(): Unit =
    spillBounds("sorted", "SELECT k, s FROM big ORDER BY s, k", "64m")

  @Test def aJoinsBuildSideRunsOutAt128MbAndCompletesWithSpill(): Unit =
    spillBounds("joined", "SELECT a.k, b.s FROM big a JOIN big b ON a.k = b.k", "128m")

  @Test def aWindowOverEveryRowRunsOutWithSpillAsWithout(): Unit =
    spillDoesNotBound("numbered", "SELECT k, ROW_NUMBER() OVER (ORDER BY s, k) AS rn FROM big", "64m")

  @Test def aGroupByOfMoreGroupsThanTheHeapHoldsRunsOutWithSpillAsWithout(): Unit =
    spillDoesNotBound("grouped", "SELECT k, COUNT(*) AS n, MIN(s) AS m FROM big GROUP BY k", "64m")

  @Test def aDistinctOfMoreRowsThanTheHeapHoldsRunsOutWithSpillAsWithout(): Unit =
    spillDoesNotBound("distinct", "SELECT DISTINCT k, s FROM big", "64m")

  @Test def aPartitionedWindowRunsOutAt96MbWithSpillAsWithout(): Unit =
    spillDoesNotBound("ranked", "SELECT k, ROW_NUMBER() OVER (PARTITION BY g ORDER BY s, k) AS rn FROM big", "96m")
}

object SmallHeapTest {

  /** A heap that holds every operator's rows. */
  val BigHeap = "512m"

  /** The rows of `big`. */
  val Rows = 1000000

  /** The seconds a child may take: each ran in 4 to 14 s (2026-11-14). */
  val BoundSeconds = 180L

  private lazy val root: Path = Files.createTempDirectory("small-heap-")

  /** `big.csv`: `k` 0 to [[Rows]], `g` a group of 1,000 rows, `s` text. */
  private lazy val data: Path = {
    val f = root.resolve("big.csv")
    val w = Files.newBufferedWriter(f)
    try {
      w.write("k,g,s\n")
      var i = 0
      while (i < Rows) { w.write(s"$i,${i % 1000},text ${(i.toLong * 7919) % Rows}\n"); i += 1 }
    } finally w.close()
    f
  }

  /** A job directory with input `big` and one task, `name`, of `sql`, to
    * CSV. `spill` writes the task's output.json with spill on. */
  private def writeJob(job: Path, name: String, sql: String, spill: Boolean): Unit = {
    val in = Files.createDirectories(job.resolve("inputs").resolve("big"))
    Files.writeString(in.resolve("config.json"), s"""{"path": "$data", "cache": false}""")
    val t = Files.createDirectories(job.resolve("tables").resolve(name))
    Files.writeString(t.resolve("main.sql"), sql + "\n")
    val options = if (spill) """{"spill": "true", "spill_threshold_bytes": "2097152"}""" else "{}"
    Files.writeString(t.resolve("output.json"), s"""{"format": "csv", "options": $options}""")
  }

  private def filesIn(dir: Path): Seq[String] =
    if (!Files.isDirectory(dir)) Nil
    else {
      val s = Files.list(dir)
      try s.iterator().asScala.map(_.getFileName.toString).toVector.sorted finally s.close()
    }

  /** `transformer run <job> --output <out>` in a child JVM at `heap`,
    * spilling into `spill`: its exit status, what it printed, its seconds. */
  private def run(job: Path, out: Path, heap: String, spill: Path): (Int, String, Long) = {
    val javaBin = Paths.get(System.getProperty("java.home"), "bin", "java").toString
    val log = Files.createTempFile(root, "child-", ".log")
    val pb = new ProcessBuilder(javaBin, s"-Xmx$heap", "-cp", System.getProperty("java.class.path"),
      s"-D${Settings.SpillDir.property}=$spill", HeapRun.getClass.getName.stripSuffix("$"),
      "run", job.toString, "--output", out.toString)
      .redirectErrorStream(true).redirectOutput(log.toFile)
    pb.environment().remove("JAVA_TOOL_OPTIONS")
    val started = System.nanoTime()
    val child = pb.start()
    try assertTrue(s"$job at -Xmx$heap did not end within $BoundSeconds s", child.waitFor(BoundSeconds, TimeUnit.SECONDS))
    finally if (child.isAlive) { val _ = child.destroyForcibly() }
    (child.exitValue, Files.readString(log), (System.nanoTime() - started) / 1000000L)
  }

  /** `name`'s run at `heap`, which runs out: exit 1, the failure with what to
    * do, the task's directory its `Failed` record alone, no spill left. */
  private def runsOut(job: Path, out: Path, name: String, heap: String, spill: Path, ctx: String): Unit = {
    val (status, said, millis) = run(job, out, heap, spill)
    val where = s"$ctx at -Xmx$heap, $millis ms:\n$said"
    assertEquals(where, 1, status)
    assertTrue(where, said.contains("out of memory (java.lang.OutOfMemoryError"))
    assertTrue(where, said.contains("give the JVM more heap with -Xmx, or let the task spill to disk"))
    val dir = out.resolve(name)
    assertEquals(where, Some(TaskRunStatus.Failed), TaskRunRecord.read(dir).map(_.status))
    assertEquals(where, Seq(TaskRunRecord.FileName), filesIn(dir))
    assertEquals(s"$where\nthe spill directory", Nil, filesIn(spill))
    println(s"[small-heap] $ctx ran out at -Xmx$heap in $millis ms")
  }

  /** `name`'s run at `heap` that completes over `out` with no cleanup. */
  private def completes(job: Path, out: Path, name: String, heap: String, spill: Path, ctx: String): Unit = {
    val (status, said, millis) = run(job, out, heap, spill)
    assertEquals(s"$ctx at -Xmx$heap, $millis ms:\n$said", 0, status)
    val dir = out.resolve(name)
    val rec = TaskRunRecord.read(dir).get
    assertEquals(said, (Seq(TaskRunRecord.FileName) ++ rec.outputFiles).sorted, filesIn(dir))
    assertEquals(Nil, filesIn(spill))
    println(s"[small-heap] $ctx completed at -Xmx$heap in $millis ms")
  }

  /** Runs out at `heap` without spill; with spill completes there, over the
    * failed run's directory. */
  def spillBounds(name: String, sql: String, heap: String): Unit = {
    val job = Files.createDirectories(root.resolve(name))
    val out = job.resolve("out")
    val spill = Files.createDirectories(job.resolve("spill"))
    writeJob(job, name, sql, spill = false)
    runsOut(job, out, name, heap, spill, s"$name without spill")
    writeJob(job, name, sql, spill = true)
    completes(job, out, name, heap, spill, s"$name with spill")
  }

  /** Runs out at `heap` without spill and with it, and reruns clean at
    * [[BigHeap]]. */
  def spillDoesNotBound(name: String, sql: String, heap: String): Unit = {
    val job = Files.createDirectories(root.resolve(name))
    val out = job.resolve("out")
    val spill = Files.createDirectories(job.resolve("spill"))
    writeJob(job, name, sql, spill = false)
    runsOut(job, out, name, heap, spill, s"$name without spill")
    writeJob(job, name, sql, spill = true)
    runsOut(job, out, name, heap, spill, s"$name with spill")
    completes(job, out, name, BigHeap, spill, s"the rerun of $name")
  }
}

/** `transformer run`, as the deploy jar's main runs it, without the GUI the
  * jar's main also opens: the main [[SmallHeapTest]]'s children run. */
object HeapRun {
  def main(args: Array[String]): Unit = Cli.parse(args.toSeq) match {
    case Right(cmd: Cli.Command.Run) => System.exit(Cli.run(cmd, System.out, System.err))
    case other => throw new IllegalArgumentException(s"not a run: $other")
  }
}

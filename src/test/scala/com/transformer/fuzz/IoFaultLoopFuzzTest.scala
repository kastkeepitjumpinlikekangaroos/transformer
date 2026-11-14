package com.transformer.fuzz

import com.transformer.core.{Faults, IoDoor, LeakAudit, Scheduler, Settings, Spill}
import com.transformer.core.metrics.TaskMetricsRecord
import com.transformer.fuzz.oracle.DagSchedule
import com.transformer.job._
import org.junit.Assert._
import org.junit.{After, Test}

import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.TimeUnit
import scala.jdk.CollectionConverters._

/** The Nth file operation fails, for every N (plans/testing/26, W2), as
  * SQLite's I/O-error loop fails the Nth call: [[IoLoopJob]], a job small
  * enough to loop over, runs once over an earlier run's output with every
  * operation of the file door counted ([[IoDoor]], `transformer.fault=io`),
  * then once for each N with the Nth failing as that operation fails
  * ([[Faults.Action.Throw]]: an open that finds no file, a full disk at a
  * create, a write or a sync, permission denied at a listing, a rename or a
  * delete, an I/O error at a read) or, the reads and writes, coming back short
  * ([[Faults.Action.Short]]). After each:
  *
  *   - the run ends, and either answers as a clean run does or fails a task
  *     (or an input, a warning) with a message naming the operation and the
  *     file (W3); the tasks after a failed one are skipped;
  *   - every directory says what it holds (plans/testing/06): a record, and
  *     beside a finished one exactly the part files it names;
  *   - no spill directory is left but one whose own deletion (its listing,
  *     or a delete in it) failed, and the leak audit finds nothing open;
  *   - a rerun with nothing armed answers as a clean run, with no cleanup.
  *
  * Halted ([[fuzzIoFaultHalted]]): a child JVM runs the job with the Nth
  * operation halting it, and the same holds at the next start.
  *
  * A seed is a case, not a draw: seed `s` fails operation
  * `1 + ((s / 2) * Stride) mod total`, thrown at an even seed and short at an
  * odd one, so a block of `2 * total` seeds fails every operation both ways
  * ([[Props.forEachSeed]]); a child JVM's halt is operation
  * `1 + (s * Stride) mod total`. The default suite runs a sample; the
  * campaign (`io_fault_loop_fuzz_campaign`, nightly) the whole loop.
  */
class IoFaultLoopFuzzTest {
  import IoFaultLoopFuzzTest._

  @After def leavesNoSpillDirectory(): Unit =
    assertEquals("spill directories left", Nil, Spill.operatorDirsLeft)

  @Test def fuzzIoFaultThrown(): Unit =
    Props.forEachSeed[Case]("io-fault-thrown", seed => Case.thrown(seed, Loop.total),
      Props.seedCountOr(DefaultThrownSeeds))(Loop.thrown)

  /** A JVM a case: half a campaign's count, which is twice the operations,
    * so a night halts at every one. */
  @Test def fuzzIoFaultHalted(): Unit =
    Props.forEachSeed[Case]("io-fault-halted", seed => Case.halted(seed, Loop.childTotal),
      Props.seedShareOr(DefaultHaltedSeeds, 2))(Loop.halted)

  /** The loop is a loop: two counts of the job's operations agree, so the
    * Nth is one operation, and a child JVM's run makes the same operations
    * but for its spill directory, so the Nth is the same operation in every
    * JVM; and the job makes every kind of operation the fault form counts. */
  @Test def theLoopReachesEveryKindOfOperation(): Unit = {
    assertEquals("two counts of the job's operations", Loop.total, Loop.count())
    val kinds = Loop.kinds
    IoDoor.Op.Counted.foreach(op => assertTrue(s"no ${op.name} in the job: $kinds", kinds.getOrElse(op, 0) > 0))
    // A child JVM makes the spill root and its own directory under it, and
    // lists the root for those dead JVMs left. A parquet file's footer
    // written back only out of order had a child make 41 writes fewer where
    // parquet-mr's order was the format's (plans/testing/26).
    val ownSpillDirectory = Map[IoDoor.Op, Int](IoDoor.Op.MakeDirectory -> 2, IoDoor.Op.List -> 1)
    assertEquals("a child JVM's operations of each kind",
      kinds.map { case (op, n) => op -> (n + ownSpillDirectory.getOrElse(op, 0)) }, Loop.childKinds)
    println(s"[io-fault] the job makes ${Loop.total} operations: $kinds; a child JVM ${Loop.childTotal}")
  }
}

object IoFaultLoopFuzzTest {

  /** The default suite's sample: a twelfth of the thrown loop, about 13 s,
    * and three halts. */
  val DefaultThrownSeeds: Int = 200
  val DefaultHaltedSeeds: Int = 3

  /** Coprime to every count a job here makes, so `s * Stride mod total`
    * runs through every operation as `s` runs through `total` seeds. */
  private val Stride: Long = 1000003L

  /** Operation `nth` of a run fails with `action`. */
  final case class Case(nth: Int, action: Faults.Action) {
    def arming: Faults.Arming = Faults.Arming(Faults.Io, nth, action)
    override def toString: String = arming.toString
  }

  object Case {
    def thrown(seed: Long, total: Int): Case =
      Case(1 + Math.floorMod(Math.floorDiv(seed, 2L) * Stride, total.toLong).toInt,
        if (Math.floorMod(seed, 2L) == 0L) Faults.Action.Throw else Faults.Action.Short)

    def halted(seed: Long, total: Int): Case =
      Case(1 + Math.floorMod(seed * Stride, total.toLong).toInt, Faults.Action.Halt)
  }

  /** The loop's state, made once a JVM: the inputs, a clean run's rows, and
    * the count of a run's operations. */
  private object Loop {
    val root: Path = Files.createTempDirectory("io-fault-loop-")
    val in: Path = root.resolve("in")
    IoLoopJob.writeInputs(in)

    /** A clean run's rows, each task's sorted. */
    val clean: Map[String, Seq[String]] = {
      val out = fresh("clean")
      val result = IoLoopJob.job(in, out).run()
      assertEquals(s"a clean run: ${result.tasks}", IoLoopJob.Tasks.map(_ -> "Succeeded"), statuses(result))
      rowsOf(out)
    }

    private var made = 0
    def fresh(what: String): Path = { made += 1; root.resolve(s"$what-$made") }

    /** A run over an earlier run's output, its door operations counted by
      * kind and in all. */
    def count(): Int = countWith(_ => ())._1

    private def countWith(seen: Path => Unit): (Int, Map[IoDoor.Op, Int]) = {
      val out = fresh("count")
      IoLoopJob.job(in, out).run()
      Faults.arm(Faults.Arming(Faults.Io, Int.MaxValue, Faults.Action.Throw))
      val kinds = try { IoLoopJob.job(in, out).run(); Faults.ioKinds } finally Faults.disarm()
      seen(out)
      (kinds.values.sum, kinds)
    }

    private lazy val counted: (Int, Map[IoDoor.Op, Int]) = countWith(_ => ())
    def total: Int = counted._1
    def kinds: Map[IoDoor.Op, Int] = counted._2

    /** What the counting child printed. */
    var childLog: String = ""

    /** The operations a child JVM's run makes, from its start: it makes the
      * JVM's spill directory too. */
    lazy val childTotal: Int = {
      val out = fresh("child-count")
      IoLoopJob.job(in, out).run()
      val log = runChild(out, Faults.Arming(Faults.Io, Int.MaxValue, Faults.Action.Halt))
      childLog = log
      val counted = """\[io-loop\] operations (\d+)""".r.findFirstMatchIn(log).map(_.group(1).toInt)
      counted.getOrElse(throw new AssertionError(s"the child counted nothing:\n$log"))
    }

    /** The counting child's operations of each kind, as it printed them. */
    def childKinds: Map[IoDoor.Op, Int] = {
      val _ = childTotal
      val line = childLog.linesIterator.find(_.startsWith("[io-loop] operations")).getOrElse("")
      """\((\w+),(\d+)\)""".r.findAllMatchIn(line).map { m =>
        IoDoor.Op.Counted.find(_.toString == m.group(1)).getOrElse(
          throw new AssertionError(s"no kind ${m.group(1)}: $line")) -> m.group(2).toInt
      }.toMap
    }

    /** The action of the case running. */
    private var lastAction: Faults.Action = Faults.Action.Throw

    /** `c` thrown in this JVM over an earlier run's output. */
    def thrown(c: Case): Unit = {
      lastAction = c.action
      val out = fresh("thrown")
      IoLoopJob.job(in, out).run()
      Faults.arm(c.arming)
      val (result, hit) = try {
        val r = DagSchedule.watched(s"the run with $c", 120000)(IoLoopJob.job(in, out).run())
        (r, Faults.ioHit)
      } finally Faults.disarm()
      val _ = Scheduler.pool.awaitQuiescence(30, TimeUnit.SECONDS)
      val ctx = s"$c, at ${hit.getOrElse("no operation")}"
      checkStopped(result, hit, out, ctx)
      // A spill directory whose own deletion failed, its listing or a delete
      // in it, is left: the deletion is all there is to do, and it failed. The
      // JVM's exit deletes it.
      val cleanupFailed = hit.exists(h => (h.op == IoDoor.Op.Delete || h.op == IoDoor.Op.List) &&
        h.path.startsWith(Spill.rootDir))
      if (cleanupFailed) Spill.operatorDirsLeft.foreach(IoDoor.deleteTree)
      assertEquals(s"$ctx: spill directories left", Nil, Spill.operatorDirsLeft)
      assertEquals(s"$ctx: left open", Nil, LeakAudit.openNow)
      assertRerunIsClean(out, ctx)
    }

    /** `c` halting a child JVM over an earlier run's output. */
    def halted(c: Case): Unit = {
      val out = fresh("halted")
      IoLoopJob.job(in, out).run()
      val log = runChild(out, c.arming)
      // A child that ends without halting made fewer operations than the
      // counting child: its operations by kind, beside the counting child's,
      // say which.
      assertTrue(s"$c: the child did not halt (the counting child: $childLog):\n$log",
        log.contains("[io-loop] exit " + Faults.HaltStatus))
      assertDirectoriesSayWhatTheyHold(out, s"after a halt at $c")
      assertRerunIsClean(out, s"the rerun after a halt at $c")
    }

    /** The job in a child JVM armed with `arming`, over `out`: its log, and
      * the exit status at its end. */
    private def runChild(out: Path, arming: Faults.Arming): String = {
      val javaBin = Paths.get(System.getProperty("java.home"), "bin", "java").toString
      val log = Files.createTempFile(root, "child-", ".log")
      val spill = Files.createDirectories(fresh("child-spill"))
      // A serial pool, as this JVM's, so the Nth operation is one operation:
      // on a pool of threads, the operations of partitions run at once come
      // in the order the threads reach them.
      val child = new ProcessBuilder(javaBin, "-cp", System.getProperty("java.class.path"),
        s"-D${Settings.Fault.property}=$arming", s"-D${Settings.SpillDir.property}=$spill",
        s"-D${Settings.Parallelism.property}=1", IoLoopJob.getClass.getName.stripSuffix("$"), in.toString, out.toString)
        .redirectErrorStream(true).redirectOutput(log.toFile).start()
      assertTrue(s"$arming: the child JVM did not end", child.waitFor(120, TimeUnit.SECONDS))
      Files.readString(log) + s"\n[io-loop] exit ${child.exitValue}\n"
    }

    /** What a run stopped by the fault `hit` says and leaves. */
    private def checkStopped(result: JobResult, hit: Option[Faults.IoHit], out: Path, ctx: String): Unit = {
      assertEquals(s"$ctx: a load error", None, result.error)
      val failed = result.tasks.collect { case TaskResult(name, TaskStatus.Failed(msg), _, _, _, _, _) => name -> msg }
      val warnings = result.warnings
      assertTrue(s"$ctx: more than one task failed: $failed", failed.size <= 1)
      // A failure names the operation and its file.
      (failed.map(_._2) ++ warnings).foreach { msg =>
        assertTrue(s"$ctx: the failure says no file operation: $msg", hit.exists(h => msg.contains(h.path.toString)))
      }
      // A thrown failure is said: a task failed, or a warning. A short read or
      // write is no failure, and a spill directory's own deletion, which is
      // all there is to do, says nothing; the JVM's exit deletes what is left.
      val thrown = hit.exists(_ => Faults.Action.Throw == lastAction)
      val cleanup = hit.exists(h => (h.op == IoDoor.Op.Delete || h.op == IoDoor.Op.List) && h.path.startsWith(Spill.rootDir))
      if (thrown && !cleanup)
        assertTrue(s"$ctx: the failed operation is said nowhere", failed.nonEmpty || warnings.nonEmpty)
      val inputFailed = warnings.exists(_.startsWith("failed to load input"))
      val expected = IoLoopJob.expected(failed.map(_._1).toSet, inputFailed)
      assertEquals(s"$ctx: statuses ($failed, $warnings)", expected, statuses(result))
      assertDirectoriesSayWhatTheyHold(out, ctx)
      if (failed.isEmpty && !inputFailed) assertEquals(s"$ctx: the rows of a run that failed nothing", clean, rowsOf(out))
    }

    /** A run with nothing armed: every task succeeds, with a clean run's rows,
      * each directory holding its record, the parts it names, its metrics and
      * nothing else, and `job.json` saying so. */
    private def assertRerunIsClean(out: Path, ctx: String): Unit = {
      val rerun = IoLoopJob.job(in, out).run()
      assertEquals(s"$ctx: the rerun", IoLoopJob.Tasks.map(_ -> "Succeeded"), statuses(rerun))
      assertEquals(s"$ctx: the rerun's rows", clean, rowsOf(out))
      IoLoopJob.Tasks.foreach { name =>
        val dir = out.resolve(name)
        val rec = TaskRunRecord.read(dir).get
        val metrics = if (IoLoopJob.Measured.contains(name)) Seq(TaskMetricsRecord.FileName) else Nil
        assertEquals(s"$ctx: $name holds", (Seq(TaskRunRecord.FileName) ++ rec.outputFiles ++ metrics).sorted,
          filesIn(dir))
      }
      val manifest = JobRunRecord.read(out.resolve("job.json")).get
      assertEquals(s"$ctx: job.json", IoLoopJob.Tasks.map(_ -> "Succeeded"),
        manifest.tasks.map(t => t.taskName -> TaskRunStatus.toJson(t.status)))
    }
  }

  private def statuses(result: JobResult): Seq[(String, String)] =
    result.tasks.map(t => t.taskName -> DagSchedule.kind(t.status))

  private def filesIn(dir: Path): Seq[String] = {
    val s = Files.list(dir)
    try s.iterator().asScala.filter(Files.isRegularFile(_)).map(_.getFileName.toString).toVector.sorted
    finally s.close()
  }

  /** Each task's rows, as its record reads them back, sorted. */
  private def rowsOf(out: Path): Map[String, Seq[String]] = IoLoopJob.Tasks.map { name =>
    val dir = out.resolve(name)
    name -> (TaskRunRecord.read(dir) match {
      case Some(rec) if TaskRunStatus.wroteOutput(rec.status) =>
        val view = TaskRunRecord.outputView(dir, rec)
        (0 until view.numPartitions).flatMap { p =>
          val it = view.readPartition(p)
          it.flatMap { b =>
            (0 until b.numRows).map(r => (0 until b.schema.length).map(c => String.valueOf(b.column(c).getBoxed(r))).mkString(","))
          }.toVector
        }.sorted
      case _ => Nil
    })
  }.toMap

  /** Every task directory is absent or holds a readable record; a Failed or
    * Skipped one holds no part file and no staged one; a finished one holds
    * exactly the part files its record names and no staged one; a Running
    * one anything, which the next run clears. A run stopped as it created a
    * fresh directory for its first record leaves it holding nothing but that
    * record's temp file. */
  private def assertDirectoriesSayWhatTheyHold(out: Path, ctx: String): Unit =
    IoLoopJob.Tasks.foreach { name =>
      val dir = out.resolve(name)
      if (Files.isDirectory(dir)) {
        val files = filesIn(dir)
        val parts = files.filter(_.startsWith("part-"))
        val staged = files.filter(_.startsWith("."))
        TaskRunRecord.read(dir) match {
          case None =>
            assertTrue(s"$ctx: $dir holds ${files.mkString(", ")} and no readable record",
              files.forall(_ == TaskRunRecord.FileName + ".tmp"))
          case Some(rec) => TaskRunStatus.toJson(rec.status) match {
            case "Failed" | "Skipped" => assertEquals(s"$ctx: ${rec.status} $name holds", Nil, parts ++ staged)
            case "Succeeded" | "ValidationFailed" =>
              assertEquals(s"$ctx: $name's part files", rec.outputFiles.sorted, parts)
              assertEquals(s"$ctx: $name's staged files", Nil, staged)
            case _ => ()
          }
        }
      }
    }
}

/** The job [[IoFaultLoopFuzzTest]] loops over: a CSV input read by its scan
  * (not cached) and a parquet input cached, and five tasks, each spilling at
  * a small threshold: `joined`, a join, to parquet; `by_region`, a GROUP BY,
  * to CSV with its metrics and a validation; `ranked`, a window, to parquet;
  * `sorted`, a sort, to CSV; `regions`, a DISTINCT, to CSV; and `job.json`.
  *
  * Also the main a child JVM runs it through: `IoLoopJob <in> <out>`. It
  * prints how many operations the door made, in all and of each kind, then
  * exits 0, whatever the job's verdict, unless an armed halt stopped it
  * first.
  */
object IoLoopJob {

  val Tasks: Seq[String] = Seq("joined", "by_region", "ranked", "sorted", "regions")

  /** The tasks that write `_perf.json`. */
  val Measured: Set[String] = Set("by_region")

  /** What each task reads, of the tasks before it. */
  private val reads: Map[String, Set[String]] = Map(
    "joined" -> Set.empty, "by_region" -> Set("joined"), "ranked" -> Set("joined"), "sorted" -> Set("joined"),
    "regions" -> Set("joined"))

  def writeInputs(in: Path): Unit = {
    val orders = Files.createDirectories(in.resolve("orders"))
    (0 until 2).foreach { f =>
      val lines = (0 until 600).map { i =>
        val id = f * 600 + i
        s"$id,${id * 7 % 37},${(id * 31) % 1000}"
      }
      Files.writeString(orders.resolve(s"part-$f.csv"), ("id,customer,amount" +: lines).mkString("", "\n", "\n"))
    }
    val customers = Files.createDirectories(in.resolve("customers"))
    val lines = (0 until 37).map(c => s"$c,region ${c % 5}")
    Files.writeString(customers.resolve("customers.csv"), ("id,region" +: lines).mkString("", "\n", "\n"))
  }

  private val spill = Map("spill" -> "true", "spill_threshold_bytes" -> "8192")

  def job(in: Path, out: Path): DataJob = {
    def output(name: String, format: String, more: Map[String, String] = Map.empty) =
      Some(OutputFilePath(out.resolve(name).toString, options = spill ++ more, format = Some(format)))
    DataJob(
      inputs = Seq(
        InputFilePath(in.resolve("orders").toString + "/*.csv", viewName = "orders", cache = false),
        InputFilePath(in.resolve("customers").resolve("customers.csv").toString, viewName = "customers")),
      sql = Seq(
        SQLTask(name = Some("joined"), viewName = Some("joined"), sqlString = Some(
          "SELECT o.id, o.customer, o.amount, c.region FROM orders o JOIN customers c ON o.customer = c.id"),
          outputFile = output("joined", "parquet")),
        SQLTask(name = Some("by_region"), viewName = Some("by_region"), sqlString = Some(
          "SELECT region, COUNT(*) AS n, SUM(amount) AS total FROM joined GROUP BY region"),
          outputFile = output("by_region", "csv", Map("metrics" -> "true")),
          validations = Seq(Validation("counted", sqlString = Some("SELECT * FROM by_region WHERE n < 1")))),
        SQLTask(name = Some("ranked"), viewName = Some("ranked"), sqlString = Some(
          "SELECT id, region, amount, ROW_NUMBER() OVER (PARTITION BY region ORDER BY amount, id) AS rn FROM joined"),
          outputFile = output("ranked", "parquet")),
        SQLTask(name = Some("sorted"), viewName = Some("sorted"), sqlString = Some(
          "SELECT id, amount FROM joined ORDER BY amount DESC, id"),
          outputFile = output("sorted", "csv")),
        SQLTask(name = Some("regions"), viewName = Some("regions"), sqlString = Some(
          "SELECT DISTINCT region FROM joined"),
          outputFile = output("regions", "csv"))),
      jobRunOutput = Some(OutputFilePath(out.resolve("job.json").toString)))
  }

  /** The statuses of a run in which `failed` failed, and, `inputFailed`, an
    * input failed to load: a task after a failed one, or reading a failed
    * input, skipped; the rest succeeded. */
  def expected(failed: Set[String], inputFailed: Boolean): Seq[(String, String)] =
    Tasks.map { name =>
      if (failed.contains(name)) name -> "Failed"
      else if (inputFailed || reads(name).exists(failed.contains)) name -> "Skipped"
      else name -> "Succeeded"
    }

  def main(args: Array[String]): Unit = {
    val _ = job(Paths.get(args(0)), Paths.get(args(1))).run()
    println(s"[io-loop] operations ${Faults.reached}, ${Faults.ioKinds.toSeq.sortBy(_._1.name).mkString(" ")}")
    System.exit(0)
  }
}

package com.transformer.job

import com.transformer.core.{Catalog, ColumnarBatch, ExecutedQuery, ExecutionOptions, Settings, SqlExecutor,
  SqlExecutorRegistry}
import com.transformer.sql.exec.SqlEngine
import org.junit.Assert._
import org.junit.Test

import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.TimeUnit
import scala.jdk.CollectionConverters._

/** A run stopped by SIGTERM, whose shutdown hooks run (plans/testing/26, W7;
  * finding 8): only a kill, which runs none, was tested. A child JVM runs
  * [[TermJob]], a task whose sort spills, held once its writer has the
  * first batch: its `Running` record is written, its staged part begun and
  * its spill directory holds the sort's runs. Sent TERM there, it exits
  * (143), its spill directory is gone (its own hook deletes it), the task's
  * directory holds its `Running` record and no committed part, as
  * plans/testing/06 says a stopped run leaves one, and a rerun succeeds with
  * no cleanup. The child runs at the default configuration
  * (`JAVA_TOOL_OPTIONS` taken out of its environment): under `--config=leaks`
  * the leak audit's exit report would stand in for the JVM's own exit. Only
  * the child this test started is ever signalled. */
class SigtermTest {

  private def filesIn(dir: Path): Seq[String] = {
    val s = Files.list(dir)
    try s.iterator().asScala.map(_.getFileName.toString).toVector.sorted finally s.close()
  }

  @Test(timeout = 180000) def aRunStoppedByTermLeavesItsRunningRecordAndNoSpillDirectory(): Unit = {
    val root = Files.createTempDirectory("term-")
    val in = root.resolve("in")
    TermJob.writeInputs(in)
    val out = root.resolve("out")
    val spill = Files.createDirectories(root.resolve("spill"))
    val log = root.resolve("child.log")
    val javaBin = Paths.get(System.getProperty("java.home"), "bin", "java").toString
    val pb = new ProcessBuilder(javaBin, "-cp", System.getProperty("java.class.path"),
      s"-D${Settings.SpillDir.property}=$spill", TermJob.getClass.getName.stripSuffix("$"), in.toString, out.toString)
      .redirectErrorStream(true).redirectOutput(log.toFile)
    pb.environment().remove("JAVA_TOOL_OPTIONS")
    val started = System.nanoTime()
    val child = pb.start()
    val heldAt = try {
      def said = Files.readString(log)
      // Measured at about 1 s from the start; the bound is sixty.
      val deadline = started + TimeUnit.SECONDS.toNanos(60)
      while (!said.contains(TermJob.Held) && child.isAlive && System.nanoTime() < deadline) Thread.sleep(10)
      assertTrue(s"the child was never held mid-task:\n$said", said.contains(TermJob.Held))
      val operatorDirs = filesIn(spill).flatMap(jvm => filesIn(spill.resolve(jvm)))
      assertTrue(s"the child's spill directory holds no operator's: ${filesIn(spill)}", operatorDirs.nonEmpty)
      val held = (System.nanoTime() - started) / 1000000
      child.destroy()
      assertTrue("the child did not end within a minute of TERM", child.waitFor(60, TimeUnit.SECONDS))
      held
    } finally if (child.isAlive) { val _ = child.destroyForcibly() }
    assertEquals(s"the child's exit status after TERM:\n${Files.readString(log)}", 143, child.exitValue)
    assertEquals("the child's spill directory", Nil, filesIn(spill))
    val dir = out.resolve("t")
    assertEquals(Some(TaskRunStatus.Running), TaskRunRecord.read(dir).map(_.status))
    assertEquals("committed parts", Nil, filesIn(dir).filter(_.startsWith("part-")))
    val rerun = TermJob.job(in, out).run()
    assertEquals(Seq(TaskStatus.Succeeded), rerun.tasks.map(_.status))
    val rec = TaskRunRecord.read(dir).get
    assertEquals((Seq(TaskRunRecord.FileName) ++ rec.outputFiles).sorted, filesIn(dir))
    println(s"[term] held mid-task ${heldAt} ms after the child started")
  }
}

/** The job [[SigtermTest]] stops: input `src`, 40,000 rows, and task `t`, a
  * sort spilling every 64 KB, to CSV. Also the main a child JVM runs it
  * through, its query held once the writer has its first batch:
  * `TermJob <in> <out>`, which prints [[Held]] then. */
object TermJob {

  val Held = "[term] held mid-task"

  def writeInputs(in: Path): Unit = {
    Files.createDirectories(in)
    val lines = (0 until 40000).map(i => s"$i,value ${(i * 7919) % 40000}")
    Files.writeString(in.resolve("src.csv"), ("k,s" +: lines).mkString("", "\n", "\n"))
  }

  def job(in: Path, out: Path): DataJob = DataJob(
    inputs = Seq(InputFilePath(in.resolve("src.csv").toString, viewName = "src", cache = false)),
    sql = Seq(SQLTask(name = Some("t"), viewName = Some("t"), sqlString = Some("SELECT k, s FROM src ORDER BY s, k"),
      outputFile = Some(OutputFilePath(out.resolve("t").toString, format = Some("csv"),
        options = Map("spill" -> "true", "spill_threshold_bytes" -> "65536"))))))

  /** `it`, held for ever once its first batch has been read: the run waits
    * mid-task for its signal. */
  private def heldAfterTheFirst(it: Iterator[ColumnarBatch]): Iterator[ColumnarBatch] = new Iterator[ColumnarBatch] {
    private var read = 0
    def hasNext: Boolean = {
      if (read == 1) {
        println(Held)
        System.out.flush()
        new java.util.concurrent.CountDownLatch(1).await()
      }
      it.hasNext
    }
    def next(): ColumnarBatch = { read += 1; it.next() }
  }

  def main(args: Array[String]): Unit = {
    SqlEngine.init()
    val engine = SqlExecutorRegistry.get
    val holding = new SqlExecutor {
      def execute(sql: String, catalog: Catalog, opts: ExecutionOptions): ExecutedQuery = {
        val q = engine.execute(sql, catalog, opts)
        new ExecutedQuery(q.schema, (0 until q.numPartitions).map(i => heldAfterTheFirst(q.partition(i))))
      }
    }
    val _ = job(Paths.get(args(0)), Paths.get(args(1))).run(holding, TaskProgressListener.NoOp)
    System.exit(0)
  }
}

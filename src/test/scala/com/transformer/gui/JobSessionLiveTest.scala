package com.transformer.gui

import com.transformer.core.SqlExecutorRegistry
import com.transformer.job.{JobFiles, TaskStatus}
import com.transformer.sql.exec.SqlEngine

import org.junit.Assert._
import org.junit.{After, Before, Test}

import java.nio.file.{Files, Path}
import java.time.Instant
import java.util.Comparator
import java.util.concurrent.{LinkedBlockingQueue, TimeUnit}
import scala.jdk.CollectionConverters._

/** A [[JobSession]] fed from a real run, as the GUI's Run feeds it
  * ([[RunFlow]]): the run's callbacks post each update to a queue this test
  * drains, as the FX thread would, and after each the state every panel
  * reads is held to what the run has said so far. At the end the session
  * shows what a fresh reopen of the run's output shows, which the DAG
  * fuzzer's Hydration oracle holds to the run (plans/testing/31, W4). */
class JobSessionLiveTest {

  private var tmpDir: Path = _
  private val ExecutionTime = Instant.parse("2026-01-01T05:30:21Z")

  @Before def setUp(): Unit = tmpDir = Files.createTempDirectory("job-session-live-")

  @After def tearDown(): Unit =
    if (tmpDir != null && Files.exists(tmpDir))
      Files.walk(tmpDir).sorted(Comparator.reverseOrder()).iterator().asScala.foreach(Files.deleteIfExists(_))

  /** One task per outcome and an input that fails: `a_ok` succeeds,
    * `b_fail` reads a column that does not exist, `c_val` fails its
    * validation, `d_skip` reads `b_fail`, and `e_gone` reads `gone`, an
    * input whose file is not there. */
  private def writeJob(): Path = {
    val jobDir = tmpDir.resolve("job")
    Files.createDirectories(jobDir.resolve("data"))
    Files.writeString(jobDir.resolve("data").resolve("x.csv"), "k,v\n1,10\n2,20\n")
    JobFiles.addInput(jobDir, "x", "data/x.csv", None, cache = true, Map.empty)
    JobFiles.addInput(jobDir, "gone", "data/gone.csv", None, cache = true, Map.empty)
    JobFiles.addTable(jobDir, "a_ok", "SELECT k, v FROM x", None, None, None)
    JobFiles.addTable(jobDir, "b_fail", "SELECT k, nope AS v FROM x", None, None, None)
    JobFiles.addTable(jobDir, "c_val", "SELECT k, v FROM a_ok", None, None, None)
    JobFiles.addValidation(jobDir, "c_val", "always", "SELECT k FROM c_val")
    JobFiles.addTable(jobDir, "d_skip", "SELECT k, v FROM b_fail", None, None, None)
    JobFiles.addTable(jobDir, "e_gone", "SELECT * FROM gone", None, None, None)
    jobDir
  }

  private def open(jobDir: Path): JobSession = {
    val s = new JobSession()
    s.setExecutionTime(ExecutionTime)
    s.openJobDir(jobDir)
    assertEquals(RunState.Idle, s.runState)
    s
  }

  /** How far a task's state has come: a state may only move forward. */
  private def rank(s: UiTaskState): Int = s match {
    case UiTaskState.Pending => 0
    case UiTaskState.Queued => 1
    case UiTaskState.Running => 2
    case _: UiTaskState.Done => 3
    case _: UiTaskState.Unfinished => -1
  }

  private def rank(s: UiInputState): Int = s match {
    case UiInputState.Pending => 0
    case UiInputState.Loading => 1
    case _ => 2
  }

  @Test def aSessionFedFromItsRunShowsWhatAReopenOfTheRunShows(): Unit = {
    val jobDir = writeJob()
    val session = open(jobDir)
    val names = session.dag.get.nodes.map(_.task.displayName).toVector
    assertEquals(Vector("a_ok", "b_fail", "c_val", "d_skip", "e_gone"), names)
    assertTrue(session.canRun)

    val queue = new LinkedBlockingQueue[() => Unit]()
    val worker = RunFlow.start(session, () => { SqlEngine.init(); SqlExecutorRegistry.get },
      body => queue.put(() => body)).getOrElse(throw new AssertionError("Run did not start"))
    assertTrue(session.isRunning)
    assertFalse("Run while a run is in flight", session.canRun)
    assertEquals(None, RunFlow.start(session, () => SqlExecutorRegistry.get, _ => ()))
    assertTrue(session.taskStates.forall(_ == UiTaskState.Pending))
    assertTrue(session.inputStates.forall(_ == UiInputState.Pending))

    var updates = 0
    while (!session.runState.isInstanceOf[RunState.Done]) {
      val update = queue.poll(60, TimeUnit.SECONDS)
      assertNotNull(s"no update in 60 s after $updates; states ${session.taskStates}", update)
      val tasksBefore = session.taskStates
      val inputsBefore = session.inputStates
      update()
      updates += 1
      session.taskStates.indices.foreach { i =>
        assertTrue(s"${names(i)} went back from ${tasksBefore(i)} to ${session.taskStates(i)}",
          rank(session.taskStates(i)) >= rank(tasksBefore(i)))
        session.taskStates(i) match {
          case UiTaskState.Done(r) =>
            assertEquals(s"${names(i)}'s output", r.outputPath, session.outputPathFor(i))
            // Every task writes a record where it writes, a failed or a
            // skipped one too, and the session reads it once it finishes.
            assertEquals(s"${names(i)}'s record", Some(names(i)), session.taskRecordFor(i).map(_.taskName))
          case _ => assertEquals(s"${names(i)}'s output before it finished", None, session.outputPathFor(i))
        }
      }
      session.inputStates.indices.foreach { i =>
        assertTrue(s"input $i went back from ${inputsBefore(i)} to ${session.inputStates(i)}",
          rank(session.inputStates(i)) >= rank(inputsBefore(i)))
      }
      if (!session.runState.isInstanceOf[RunState.Done]) {
        assertTrue(session.isRunning)
        assertFalse(session.canRun)
      }
    }
    worker.join(60000)
    assertFalse(worker.isAlive)
    assertTrue("updates left after the run's end", queue.isEmpty)

    val result = session.runState match {
      case RunState.Done(r) => r
      case other => throw new AssertionError(s"$other")
    }
    assertFalse(session.isRunning)
    assertTrue(session.canRun)
    assertEquals(Vector("Succeeded", "Failed", "ValidationFailed", "Skipped", "Skipped"),
      result.tasks.map(_.status.getClass.getSimpleName.stripSuffix("$")).toVector)
    assertEquals(result.tasks.map(r => UiTaskState.Done(r)).toVector, session.taskStates)
    val inputNames = session.inputs.map(_.viewName)
    assertEquals(UiInputState.Loaded, session.inputStates(inputNames.indexOf("x")))
    assertTrue(session.inputStates(inputNames.indexOf("gone")).isInstanceOf[UiInputState.Failed])
    assertTrue("a skipped task says why", result.tasks.forall {
      case r if r.status.isInstanceOf[TaskStatus.Skipped] => r.status.asInstanceOf[TaskStatus.Skipped].reason.nonEmpty
      case _ => true
    })

    // What every panel reads, as a fresh reopen of the run's output has it.
    val reopened = open(jobDir)
    names.indices.foreach { i =>
      assertEquals(s"${names(i)}'s state", reopened.taskStates(i), session.taskStates(i))
      assertEquals(s"${names(i)}'s output", reopened.outputPathFor(i), session.outputPathFor(i))
      assertEquals(s"${names(i)}'s record", reopened.taskRecordFor(i), session.taskRecordFor(i))
      assertEquals(s"${names(i)}'s runs", reopened.historicalRunsFor(i), session.historicalRunsFor(i))
      assertEquals(s"${names(i)}'s reason", reopened.summaryReasonFor(i), session.summaryReasonFor(i))
    }
    assertEquals("job.json", reopened.jobRecord, session.jobRecord)
    assertEquals("the run picker", reopened.availableRuns, session.availableRuns)
    assertEquals("warnings", reopened.hydrationWarnings, session.hydrationWarnings)
  }

  /** A job that cannot run ends the run failed, with its message, and the
    * session can run again. */
  @Test def aRunThatThrowsEndsFailedWithItsMessage(): Unit = {
    val session = open(writeJob())
    val queue = new LinkedBlockingQueue[() => Unit]()
    val worker = RunFlow.start(session, () => throw new IllegalStateException("no engine"),
      body => queue.put(() => body)).get
    while (!session.runState.isInstanceOf[RunState.Done]) Option(queue.poll(60, TimeUnit.SECONDS)).get.apply()
    worker.join(60000)
    session.runState match {
      case RunState.Done(r) =>
        assertFalse(r.succeeded)
        assertEquals(Some("no engine"), r.error)
        assertTrue(r.tasks.isEmpty)
      case other => throw new AssertionError(s"$other")
    }
    assertTrue(session.canRun)
  }
}

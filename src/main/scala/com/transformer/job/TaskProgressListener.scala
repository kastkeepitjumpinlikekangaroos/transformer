package com.transformer.job

import java.util.concurrent.atomic.{AtomicInteger, AtomicReference}

/** Callbacks [[DataJob.run]] makes as its inputs load and its tasks run, so a
  * display can follow a run (the GUI's DAG canvas, the CLI's one line a task).
  * The protocol, which `fuzz/oracle/DagSchedule` holds every generated run
  * to (plans/testing/30, W6):
  *
  *   - '''An input''' gets `onInputStart`, then `onInputFinish`, once each,
  *     both on the pool thread that loads it. `succeeded = false` means the
  *     catalog never received the view: every task that reads it is
  *     Skipped, and the run's [[JobResult.warnings]] name it.
  *   - '''A task that runs''' gets `onTaskEnqueued` the moment it becomes
  *     eligible (all its inputs and upstream tasks done), on the thread that
  *     called `run`; then `onTaskStart` once a pool thread picks it up, and
  *     `onTaskFinish` with its terminal result (Succeeded, ValidationFailed,
  *     Failed), both on that pool thread. Pairing the first two lets a
  *     display tell "queued" from "running".
  *   - '''A task skipped''' because an upstream failed or was skipped, or
  *     that became eligible after the run stopped, gets one `onTaskFinish`
  *     with a [[TaskStatus.Skipped]] result, on the thread that called
  *     `run`. One that was queued before the run stopped and picked up after
  *     it gets `onTaskEnqueued`, then that `onTaskFinish` on the pool thread,
  *     and no `onTaskStart`.
  *   - '''Order.''' A task's first callback comes after the `onTaskFinish`
  *     of every task it reads and the `onInputFinish` of every input it
  *     reads. The result `onTaskFinish` passes is the one [[JobResult.tasks]]
  *     holds for the task, and `run` returns only after every callback has.
  *   - '''A callback that throws''' does not fail the run (decision 4): the
  *     run goes on as if it had returned, and its warnings say how many calls
  *     threw and what the first threw. A display's error used to vanish.
  *
  * Callbacks fire from the runner's threads at once: UI surfaces (JavaFX,
  * Swing) marshal to their own thread inside the listener; the runner does
  * not do this on their behalf.
  *
  * Defaults are no-ops so a listener need not touch the input callbacks. */
trait TaskProgressListener {
  def onTaskEnqueued(taskIndex: Int, taskName: String): Unit = ()
  def onTaskStart(taskIndex: Int, taskName: String): Unit
  def onTaskFinish(taskIndex: Int, result: TaskResult): Unit

  /** Fired when the runner begins loading input `inputIndex`. Inputs are
    * indexed by their position in `DataJob.inputs`. */
  def onInputStart(inputIndex: Int, viewName: String): Unit = ()

  /** Fired when input `inputIndex` finishes — succeeded or failed.
    * `succeeded = false` means the catalog never received this view, every
    * SQL task that referenced it will be marked Skipped, and the run's
    * [[JobResult.warnings]] will name it. */
  def onInputFinish(inputIndex: Int, viewName: String, succeeded: Boolean, errorMessage: Option[String]): Unit = ()
}

object TaskProgressListener {
  val NoOp: TaskProgressListener = new TaskProgressListener {
    def onTaskStart(taskIndex: Int, taskName: String): Unit = ()
    def onTaskFinish(taskIndex: Int, result: TaskResult): Unit = ()
  }

  /** `listener` as a run calls it: a call that throws, whatever it throws, is
    * counted and its first failure kept, never passed on, so neither a task
    * nor the run's own bookkeeping fails on a display's error ([[warning]]
    * says so on the run). An `Error` is kept as well: one passed on from a
    * pool thread's last callback left the run waiting for ever. */
  private[job] final class Guarded(listener: TaskProgressListener) extends TaskProgressListener {
    private val failed = new AtomicInteger
    private val first = new AtomicReference[String]()

    private def guard(call: => String)(body: => Unit): Unit =
      try body
      catch {
        case t: Throwable =>
          failed.incrementAndGet()
          val _ = first.compareAndSet(null, s"$call: ${Option(t.getMessage).fold(t.toString)(m => s"${t.getClass.getName}: $m")}")
      }

    override def onTaskEnqueued(taskIndex: Int, taskName: String): Unit =
      guard(s"onTaskEnqueued for task '$taskName'")(listener.onTaskEnqueued(taskIndex, taskName))
    def onTaskStart(taskIndex: Int, taskName: String): Unit =
      guard(s"onTaskStart for task '$taskName'")(listener.onTaskStart(taskIndex, taskName))
    def onTaskFinish(taskIndex: Int, result: TaskResult): Unit =
      guard(s"onTaskFinish for task '${result.taskName}'")(listener.onTaskFinish(taskIndex, result))
    override def onInputStart(inputIndex: Int, viewName: String): Unit =
      guard(s"onInputStart for input '$viewName'")(listener.onInputStart(inputIndex, viewName))
    override def onInputFinish(inputIndex: Int, viewName: String, succeeded: Boolean, errorMessage: Option[String]): Unit =
      guard(s"onInputFinish for input '$viewName'")(listener.onInputFinish(inputIndex, viewName, succeeded, errorMessage))

    /** The run's warning that its listener threw, once every call is made. */
    def warning: Option[String] = Option(first.get).map { f =>
      val n = failed.get
      s"the progress listener threw on ${if (n == 1) "1 call" else s"$n calls"}, which the run went past; the first, $f"
    }
  }
}

package com.transformer.gui

import com.transformer.core.SqlExecutor
import com.transformer.job.{DataJob, JobResult, TaskProgressListener, TaskResult}

import scala.util.control.NonFatal

/** What Run does to a [[JobSession]], with no JavaFX: the session begins the
  * run, the job runs on a thread of its own and reports each input and task
  * through a listener, and the session ends the run with what it returned.
  * Every change to the session goes through `post`, which runs it where the
  * session lives: the GUI passes `FxHelpers.onFx`, the FX thread; a test, a
  * queue it drains. The session itself is never touched from the run's
  * threads. */
object RunFlow {

  /** The listener the run reports to: each callback posts the session's
    * matching mark. */
  def listener(session: JobSession, post: (=> Unit) => Unit): TaskProgressListener = new TaskProgressListener {
    override def onTaskEnqueued(taskIndex: Int, taskName: String): Unit = post(session.markTaskQueued(taskIndex))
    def onTaskStart(taskIndex: Int, taskName: String): Unit = post(session.markTaskRunning(taskIndex))
    def onTaskFinish(taskIndex: Int, result: TaskResult): Unit = post(session.markTaskFinished(taskIndex, result))
    override def onInputStart(inputIndex: Int, viewName: String): Unit = post(session.markInputLoading(inputIndex))
    override def onInputFinish(inputIndex: Int, viewName: String, succeeded: Boolean, errorMessage: Option[String]): Unit =
      post(session.markInputFinished(inputIndex, succeeded, errorMessage))
  }

  /** Run the session's job: begins the run (on the caller's thread, which
    * must be the session's), then runs the job on a daemon thread named
    * `transformer-gui-runner` with the executor `executor` makes there, and
    * posts the end. A run that cannot start (no job loaded, one running)
    * returns None. A job or an executor that throws ends the run failed,
    * with its message. */
  def start(session: JobSession, executor: () => SqlExecutor, post: (=> Unit) => Unit): Option[Thread] = {
    if (!session.canRun) return None
    val job = session.dataJob.getOrElse(return None)
    session.beginRun()
    val l = listener(session, post)
    val worker = new Thread(() => {
      val result = run(job, executor, l)
      post(session.endRun(result))
    }, "transformer-gui-runner")
    worker.setDaemon(true)
    worker.start()
    Some(worker)
  }

  /** `job` run with `listener`, or the failed result a throw makes. */
  def run(job: DataJob, executor: () => SqlExecutor, listener: TaskProgressListener): JobResult =
    try job.run(executor(), listener)
    catch {
      case NonFatal(e) => JobResult(succeeded = false, tasks = Nil, error = Some(Option(e.getMessage).getOrElse(e.toString)))
    }
}

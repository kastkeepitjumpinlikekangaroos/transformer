package com.transformer.job

import java.time.Instant

sealed trait TaskStatus
object TaskStatus {
  case object Pending extends TaskStatus
  case object Succeeded extends TaskStatus
  final case class Failed(reason: String) extends TaskStatus
  final case class ValidationFailed(failures: Seq[ValidationFailure]) extends TaskStatus
  final case class Skipped(reason: String) extends TaskStatus
}

final case class ValidationFailure(
    validationName: String,
    rowCount: Long,
    sampleRowsCsv: String
)

/** Outcome of one [[SQLTask]] run.
  *
  * Time fields are recorded by the runner to let the GUI distinguish "queued
  * waiting for a worker" from "actually running":
  *
  *   - [[enqueuedAt]]  — when the task became eligible to run (i.e. when all
  *     of its task-deps AND input-deps had completed). Recorded by the
  *     scheduler before handing the task off to a worker thread.
  *   - [[startedAt]]   — when a worker thread actually began executing the
  *     task body, after waiting in the [[com.transformer.core.Scheduler]]
  *     queue.
  *   - [[finishedAt]]  — when the task body returned.
  *
  * For Skipped tasks (upstream failure) all three timestamps coincide — no
  * work was done. For other terminal statuses,
  * `queueWaitMillis = startedAt - enqueuedAt` measures scheduler pressure and
  * `durationMillis = finishedAt - startedAt` measures useful CPU/IO work. The
  * GUI surfaces both so users don't conflate "ran fast" with "made progress
  * promptly". Defaulting `enqueuedAt` to [[Instant.EPOCH]] keeps older
  * call-sites that build a `TaskResult` with five timestamps source-compatible.
  */
final case class TaskResult(
    taskName: String,
    status: TaskStatus,
    rowsProduced: Long,
    outputPath: Option[String],
    startedAt: Instant,
    finishedAt: Instant,
    enqueuedAt: Instant = Instant.EPOCH
) {
  def durationMillis: Long = finishedAt.toEpochMilli - startedAt.toEpochMilli
  /** Time spent waiting in the scheduler queue before a worker picked the task
    * up. 0 when `enqueuedAt == startedAt` (ran immediately on enqueue) or when
    * the field wasn't populated by an older code path — `enqueuedAt` at the
    * epoch is unknown, not a wait since 1970.
    */
  def queueWaitMillis: Long =
    if (enqueuedAt == Instant.EPOCH) 0L
    else {
      val w = startedAt.toEpochMilli - enqueuedAt.toEpochMilli
      if (w < 0L) 0L else w
    }
  def succeeded: Boolean = status == TaskStatus.Succeeded
}

/** Final outcome of a [[DataJob.run]] call.
  *
  * `succeeded` is true iff every task succeeded, whatever `warnings` holds: a
  * warning never fails a run on its own.
  *
  * `warnings` carries what the user should know before acting on the data,
  * in order: each input that failed to load, in declared order, whether or not
  * a task reads it (one that no task reads fails nothing, and its warning is the
  * only trace of the failure), then disk state that disagrees with the manifest
  * (e.g. a declared part file that's missing, a `runFile` reference that no
  * longer exists), then a cloud run record not written, then how many calls of
  * the run's progress listener threw. `job.json` keeps them, and the GUI's
  * run-log panel shows them.
  */
final case class JobResult(
    succeeded: Boolean,
    tasks: Seq[TaskResult],
    error: Option[String] = None,
    warnings: Seq[String] = Nil
)

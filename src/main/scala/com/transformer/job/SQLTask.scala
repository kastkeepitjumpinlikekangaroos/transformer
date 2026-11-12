package com.transformer.job

import com.transformer.core.TextFile

import java.nio.file.Paths

/** One SQL transform inside a [[DataJob]].
  *
  * Exactly one of `sqlString` / `sqlFile` must be set. `outputFile`, when present,
  * persists the task's result.
  *
  * If `viewName` is set, the result is also registered in the catalog so subsequent
  * SQLTasks can reference it, and so can this task's own validations. How that view
  * is published depends on `outputFile`: with one, the runner re-reads the directory
  * it just wrote, so the view stays backed by disk; without one, the task is a
  * memory-only feeder and its result is held in heap for the rest of the run. A
  * result nothing reads — no downstream task, no validation — is drained and
  * discarded either way.
  */
final case class SQLTask(
    sqlString: Option[String] = None,
    sqlFile: Option[String] = None,
    outputFile: Option[OutputFilePath] = None,
    validations: Seq[Validation] = Nil,
    viewName: Option[String] = None,
    name: Option[String] = None
) {
  require(
    sqlString.isDefined ^ sqlFile.isDefined,
    "Exactly one of sqlString or sqlFile must be set on SQLTask"
  )

  /** The task's SQL: its string, or its file's text ([[TextFile.read]]: a
    * byte-order mark skipped, bytes that are not UTF-8 refused). */
  def loadSql(): String = sqlString.getOrElse(TextFile.read(Paths.get(sqlFile.get)))

  def displayName: String =
    name.orElse(viewName).orElse(outputFile.map(_.path)).getOrElse(loadSql().take(40))
}

/** DBT-style data quality check. The query runs against the catalog (including the
  * just-produced task result, available under `viewName` if set). A result with
  * > 0 rows is a validation failure.
  */
final case class Validation(
    name: String,
    sqlString: Option[String] = None,
    sqlFile: Option[String] = None
) {
  require(
    sqlString.isDefined ^ sqlFile.isDefined,
    s"Validation '$name': exactly one of sqlString or sqlFile must be set"
  )

  /** The validation's SQL, read as [[SQLTask.loadSql]] reads a task's. */
  def loadSql(): String = sqlString.getOrElse(TextFile.read(Paths.get(sqlFile.get)))
}

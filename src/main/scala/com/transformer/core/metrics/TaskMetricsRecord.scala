package com.transformer.core.metrics

import com.transformer.core.{Json, JsonObject, TextFile}

import java.nio.file.{Files, Path, StandardCopyOption}
import java.time.Instant

/** Per-task performance record written into each task's output directory
  * alongside `_run.json` when `ExecutionOptions.metricsEnabled` is true.
  *
  * File name: `_perf.json` (the `_` prefix means
  * [[com.transformer.read.csv.PathGlob]] and friends skip it when re-reading
  * the directory as data, same as `_run.json`).
  *
  * Schema versioning: this file is **developer-facing**. Unlike `_run.json` —
  * which the GUI hydrates and a future GUI integration may render — `_perf.json`
  * is consumed by `benchmarks/macro/` and ad-hoc developer tooling, and is
  * free to evolve. Each release bumps [[SchemaVersion]] if the
  * schema changes; consumers should check it and reject older versions rather
  * than try to back-fill missing fields.
  *
  * On rerun the file is overwritten in place (most-recent-only), matching
  * `_run.json`'s policy. Historical perf data lives in
  * `benchmarks/macro/` outputs and the checked-in
  * `benchmarks/baseline/jaffle_shop.json`.
  *
  * @param schemaVersion   Always [[SchemaVersion]] when written.
  * @param taskName        Task display name, matches `_run.json.taskName`.
  * @param executionTime   Job-level execution time, same as `_run.json`'s
  *                        field. Lets consumers cross-reference perf data
  *                        with the corresponding `_run.json` without
  *                        re-parsing both files.
  * @param enqueuedAt      Task enqueue time (queue admission).
  * @param startedAt       Task body actually started executing.
  * @param finishedAt      Task body returned.
  * @param query           Per-query timings + the operator-metrics tree.
  *                        `None` when the metrics framework failed to
  *                        capture (e.g. a partial failure inside SqlEngine
  *                        before the tree was materialized).
  * @param cpuNanos        Per-thread CPU time consumed by the task body, as
  *                        `finishedThreadCpu - startedThreadCpu`. -1L
  *                        when the JVM doesn't support thread CPU sampling.
  * @param allocBytes      Bytes allocated by the task thread during the body.
  *                        -1L on non-HotSpot JVMs.
  * @param gcDeltaCount    Number of GC collections that fired across the
  *                        whole process during the task body. Process-level,
  *                        not thread-level — single-node, shared GC.
  * @param gcDeltaNanos    Cumulative GC wall time that fired during the task
  *                        body.
  */
final case class TaskMetricsRecord(
    schemaVersion: Int,
    taskName: String,
    executionTime: Instant,
    enqueuedAt: Instant,
    startedAt: Instant,
    finishedAt: Instant,
    query: Option[QueryMetrics],
    cpuNanos: Long,
    allocBytes: Long,
    gcDeltaCount: Long,
    gcDeltaNanos: Long
)

object TaskMetricsRecord {

  val FileName: String = "_perf.json"
  val SchemaVersion: Int = 1

  /** Atomic write of `record` to `<dir>/_perf.json`. Creates `dir` if needed.
    * Mirrors [[com.transformer.job.TaskRunRecord.write]] — temp-then-rename
    * with a fallback for filesystems that don't support atomic move.
    *
    * Callers should wrap this in a `try/catch NonFatal` so a failed perf
    * write never poisons an otherwise-successful task. */
  def write(dir: Path, record: TaskMetricsRecord): Unit = {
    if (!Files.isDirectory(dir)) Files.createDirectories(dir)
    val text = serialize(record)
    val target = dir.resolve(FileName)
    val tmp = dir.resolve(FileName + ".tmp")
    Files.writeString(tmp, text)
    try {
      Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } catch {
      case _: java.nio.file.AtomicMoveNotSupportedException =>
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
    }
  }

  /** Read `<dir>/_perf.json`. Returns None when missing or unparseable —
    * consumers (benchmarks/macro/, developer scripts) treat both the same.
    *
    * Intentionally permissive: the developer-facing schema may evolve, and a
    * macro-bench run scanning hundreds of `_perf.json` files should skip
    * unreadable ones rather than abort. Use [[read]]'s `None` result to
    * detect drift; do not try to reconstruct partial state. */
  def read(dir: Path): Option[TaskMetricsRecord] = {
    val p = dir.resolve(FileName)
    if (!Files.isRegularFile(p)) None
    else {
      try Some(parse(TextFile.read(p)))
      catch { case _: Throwable => None }
    }
  }

  // ---- serialization -----------------------------------------------------

  private def serialize(r: TaskMetricsRecord): String = {
    val sb = new java.lang.StringBuilder()
    sb.append("{\n")
    sb.append("  \"schemaVersion\": ").append(r.schemaVersion).append(",\n")
    sb.append("  \"taskName\": \"").append(Json.escape(r.taskName)).append("\",\n")
    sb.append("  \"executionTime\": \"").append(Json.escape(r.executionTime.toString)).append("\",\n")
    sb.append("  \"enqueuedAt\": \"").append(Json.escape(r.enqueuedAt.toString)).append("\",\n")
    sb.append("  \"startedAt\": \"").append(Json.escape(r.startedAt.toString)).append("\",\n")
    sb.append("  \"finishedAt\": \"").append(Json.escape(r.finishedAt.toString)).append("\",\n")
    sb.append("  \"cpuNanos\": ").append(r.cpuNanos).append(",\n")
    sb.append("  \"allocBytes\": ").append(r.allocBytes).append(",\n")
    sb.append("  \"gcDeltaCount\": ").append(r.gcDeltaCount).append(",\n")
    sb.append("  \"gcDeltaNanos\": ").append(r.gcDeltaNanos).append(",\n")
    sb.append("  \"query\": ")
    r.query match {
      case Some(qm) => sb.append(QueryMetrics.serializeFragment(qm))
      case None     => sb.append("null")
    }
    sb.append('\n')
    sb.append("}\n")
    sb.toString
  }

  // ---- parsing (developer-facing only) ------------------------------------

  /** A `_perf.json` record, read by the one JSON parser ([[Json]]), which the
    * job module reads its config files and run records by too.
    *
    * Failure mode: throws on malformed JSON or missing required fields; the
    * caller in [[read]] catches everything and returns None. */
  private[metrics] def parse(text: String): TaskMetricsRecord = {
    val ctx = FileName
    val v = Json.parse(text).asObject(ctx)
    def time(key: String): Instant = Instant.parse(v.field(key, ctx).asString(ctx))
    val query = v.get("query").flatMap {
      case com.transformer.core.JsonNull => None
      case jv => Some(parseQuery(jv.asObject(ctx)))
    }
    TaskMetricsRecord(
      schemaVersion = Math.toIntExact(v.field("schemaVersion", ctx).asLong(ctx)),
      taskName = v.field("taskName", ctx).asString(ctx),
      executionTime = time("executionTime"),
      enqueuedAt = time("enqueuedAt"),
      startedAt = time("startedAt"),
      finishedAt = time("finishedAt"),
      query = query,
      cpuNanos = v.field("cpuNanos", ctx).asLong(ctx),
      allocBytes = v.field("allocBytes", ctx).asLong(ctx),
      gcDeltaCount = v.field("gcDeltaCount", ctx).asLong(ctx),
      gcDeltaNanos = v.field("gcDeltaNanos", ctx).asLong(ctx)
    )
  }

  private def parseQuery(o: JsonObject): QueryMetrics = {
    val ctx = s"$FileName's query"
    QueryMetrics(
      parseNanos = o.field("parseNanos", ctx).asLong(ctx),
      // Tolerate records written before this phase field existed (default 0).
      cteMaterializeNanos = o.get("cteMaterializeNanos").map(_.asLong(ctx)).getOrElse(0L),
      optimizeNanos = o.field("optimizeNanos", ctx).asLong(ctx),
      physicalPlanNanos = o.field("physicalPlanNanos", ctx).asLong(ctx),
      executeNanos = o.field("executeNanos", ctx).asLong(ctx),
      operatorTree = parseOperator(o.field("operatorTree", ctx).asObject(ctx))
    )
  }

  private def parseOperator(o: JsonObject): OperatorMetrics = {
    val ctx = s"$FileName's operator"
    val counters = o.field("counters", ctx).asObject(ctx).fields
    OperatorMetrics(
      id = Math.toIntExact(o.field("id", ctx).asLong(ctx)),
      name = o.field("name", ctx).asString(ctx),
      partition = Math.toIntExact(o.field("partition", ctx).asLong(ctx)),
      rowsIn = o.field("rowsIn", ctx).asLong(ctx),
      rowsOut = o.field("rowsOut", ctx).asLong(ctx),
      batchesIn = o.field("batchesIn", ctx).asLong(ctx),
      batchesOut = o.field("batchesOut", ctx).asLong(ctx),
      wallNanos = o.field("wallNanos", ctx).asLong(ctx),
      counters = counters.valuesIterator.map(_.asLong(ctx)).toArray,
      counterNames = counters.keysIterator.toArray,
      children = o.field("children", ctx).asArray(ctx).map(c => parseOperator(c.asObject(ctx)))
    )
  }
}

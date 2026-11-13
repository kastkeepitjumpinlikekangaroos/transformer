package com.transformer.bench

import com.transformer.core.{Json, JsonArray, JsonNumber, JsonObject, JsonString}

import java.nio.file.{Files, Paths}
import scala.collection.mutable

/** Compare two macro-bench result JSONs and surface per-task wall-time deltas.
  *
  * Exit code:
  *   - **0** when every task in `fresh` is within `--threshold` (default 20%)
  *     of the same task in `baseline` (including tasks that are faster).
  *   - **1** when any task regressed by more than `--threshold`.
  *   - **2** when arguments are malformed.
  *
  * # CLI surface
  *
  * {{{
  *   bazel run //benchmarks/macro:bench_diff -- \
  *       benchmarks/baseline/jaffle_shop.json /tmp/jaffle_fresh.json
  *
  *   bazel run //benchmarks/macro:bench_diff -- \
  *       benchmarks/baseline/jaffle_shop.json /tmp/jaffle_fresh.json \
  *       --threshold 0.1
  * }}}
  *
  * # Output
  *
  * For every task in the union of both files:
  *
  *   - `baseline.json` median wall time
  *   - `fresh.json`    median wall time
  *   - delta in % (positive = slower in fresh)
  *   - marker `*` when delta exceeds the threshold
  *   - marker `?` when the task is present in only one side
  *
  * # Use cases
  *
  *   - PR check: diff against the checked-in baseline; non-zero exit fails
  *     the PR's perf job.
  *   - Local: diff two ad-hoc runs to confirm an optimization actually moved
  *     the number.
  *   - Self-diff: diff a file against itself to confirm BenchDiff reports
  *     zero regressions (this is the smoke-test the regression-guard test
  *     uses).
  */
object BenchDiff {

  def main(args: Array[String]): Unit = {
    val parsed = try parseArgs(args)
    catch {
      case e: IllegalArgumentException =>
        System.err.println(s"bench_diff: ${e.getMessage}")
        System.err.println("Usage: bench_diff <baseline.json> <fresh.json> [--threshold 0.2]")
        System.exit(2); return
    }
    val baselineText = Files.readString(Paths.get(parsed.baselinePath))
    val freshText = Files.readString(Paths.get(parsed.freshPath))
    val baseline = parseBenchJson(baselineText)
    val fresh = parseBenchJson(freshText)
    val (rows, regressed) = diff(baseline, fresh, parsed.threshold)
    println(formatTable(rows, parsed.threshold))
    val rowsDiffer = rowsOutDiffs(operatorRows(baselineText), operatorRows(freshText))
    if (rowsDiffer.nonEmpty) {
      System.err.println(s"\nFAIL: ${rowsDiffer.size} operator(s) returned other rows than the baseline's:")
      rowsDiffer.foreach(d => System.err.println(s"  $d"))
      System.exit(1)
    }
    if (regressed.nonEmpty) {
      System.err.println(
        s"\nFAIL: ${regressed.size} task(s) regressed by more than ${(parsed.threshold * 100).toInt}%:")
      regressed.foreach { r =>
        val bms = r.baselineNanos / 1.0e6
        val fms = r.freshNanos / 1.0e6
        System.err.println(f"  ${r.taskName}%-32s  ${r.deltaPct}%+6.2f%%  (baseline $bms%.2f ms -> fresh $fms%.2f ms)")
      }
      System.exit(1)
    } else {
      println(s"\nOK: no task regressed by more than ${(parsed.threshold * 100).toInt}%")
    }
  }

  /** Each task's operators, in the order their tree lists them (an
    * operator, then its children), each its name and `rowsOut`: from a bench
    * JSON's `operatorTreeMedian`, which a baseline holds and nothing
    * compared. */
  def operatorRows(text: String): Map[String, Vector[(String, Long)]] = {
    def walk(op: JsonObject): Vector[(String, Long)] =
      (op.field("name", "an operator").asString("an operator") -> op.field("rowsOut", "an operator").asLong("an operator")) +:
        op.get("children").map(_.asArray("an operator's children")).getOrElse(Vector.empty)
          .flatMap(c => walk(c.asObject("an operator")))
    tasks(text).flatMap { t =>
      t.get("operatorTreeMedian").collect { case tree: JsonObject =>
        t.field("taskName", "a task").asString("a task") -> walk(tree)
      }
    }.toMap
  }

  /** The objects of a bench JSON's `tasks` array, read by the one JSON parser
    * ([[Json]]). */
  private def tasks(text: String): Vector[JsonObject] =
    Json.parse(text).asObject("a bench result").get("tasks") match {
      case Some(JsonArray(items)) => items.map(_.asObject("a task"))
      case _ => throw new IllegalArgumentException("input missing 'tasks' field")
    }

  /** Where `fresh`'s operators return other rows than `baseline`'s, a task
    * at a time: a plan of other operators, named both ways, or an operator's
    * `rowsOut`. A task one side lacks is the wall-time table's to show. A
    * difference is a wrong answer, or a plan that changed; either is for a
    * person to look at before the baseline is captured again. */
  def rowsOutDiffs(baseline: Map[String, Vector[(String, Long)]],
      fresh: Map[String, Vector[(String, Long)]]): Vector[String] =
    baseline.keys.toVector.sorted.filter(fresh.contains).flatMap { task =>
      val (b, f) = (baseline(task), fresh(task))
      if (b.map(_._1) != f.map(_._1))
        Vector(s"task '$task': its plan changed, ${b.map(_._1).mkString(" ")} -> ${f.map(_._1).mkString(" ")}")
      else b.indices.collect { case i if b(i)._2 != f(i)._2 =>
        s"task '$task': operator $i, ${b(i)._1}, returned ${f(i)._2} rows where the baseline's returned ${b(i)._2}"
      }.toVector
    }

  /** Parsed CLI args. */
  private[bench] final case class Args(baselinePath: String, freshPath: String, threshold: Double)

  /** Per-task diff row used both internally and by the regression test. */
  final case class DiffRow(
      taskName: String,
      baselineNanos: Long,
      freshNanos: Long,
      deltaPct: Double,
      regressed: Boolean,
      onlyIn: Option[String])

  /** Internal-only view of a parsed bench JSON: just what BenchDiff needs. */
  private[bench] final case class BenchRow(taskName: String, wallNanosMedian: Long)

  private[bench] def parseArgs(args: Array[String]): Args = {
    if (args.length < 2) throw new IllegalArgumentException("two positional args required: <baseline> <fresh>")
    val positional = mutable.ArrayBuffer.empty[String]
    var threshold: Double = 0.2
    var i = 0
    while (i < args.length) {
      args(i) match {
        case "--threshold" =>
          i += 1
          if (i >= args.length) throw new IllegalArgumentException("--threshold requires a value")
          threshold = args(i).toDouble
          if (threshold <= 0.0) throw new IllegalArgumentException("--threshold must be > 0")
        case other =>
          positional += other
      }
      i += 1
    }
    if (positional.size != 2) throw new IllegalArgumentException("expected exactly two positional args")
    Args(positional(0), positional(1), threshold)
  }

  /** Compare `baseline` and `fresh`; return per-task diff rows plus the
    * subset that triggered a regression. */
  def diff(baseline: Vector[BenchRow], fresh: Vector[BenchRow], threshold: Double): (Vector[DiffRow], Vector[DiffRow]) = {
    val byBaseline = baseline.iterator.map(r => r.taskName -> r).toMap
    val byFresh = fresh.iterator.map(r => r.taskName -> r).toMap
    // Preserve baseline order, then append any fresh-only tasks.
    val seen = mutable.LinkedHashSet.empty[String]
    val ordered = mutable.ArrayBuffer.empty[String]
    baseline.foreach { r => if (seen.add(r.taskName)) ordered += r.taskName }
    fresh.foreach { r => if (seen.add(r.taskName)) ordered += r.taskName }
    val rows = ordered.iterator.map { name =>
      (byBaseline.get(name), byFresh.get(name)) match {
        case (Some(b), Some(f)) =>
          val pct = if (b.wallNanosMedian == 0L) 0.0
            else ((f.wallNanosMedian - b.wallNanosMedian).toDouble / b.wallNanosMedian.toDouble) * 100.0
          DiffRow(name, b.wallNanosMedian, f.wallNanosMedian, pct, regressed = pct > threshold * 100.0, onlyIn = None)
        case (Some(b), None) =>
          DiffRow(name, b.wallNanosMedian, 0L, deltaPct = Double.NaN, regressed = false, onlyIn = Some("baseline"))
        case (None, Some(f)) =>
          DiffRow(name, 0L, f.wallNanosMedian, deltaPct = Double.NaN, regressed = false, onlyIn = Some("fresh"))
        case (None, None) =>
          // Impossible (the name came from `ordered` which is the union).
          throw new IllegalStateException(s"task '$name' in ordered set but neither map")
      }
    }.toVector
    (rows, rows.filter(_.regressed))
  }

  /** Render the diff as a human-readable table. */
  private[bench] def formatTable(rows: Vector[DiffRow], threshold: Double): String = {
    val sb = new java.lang.StringBuilder
    sb.append(f"${"task"}%-32s  ${"baseline"}%10s  ${"fresh"}%10s  ${"delta"}%8s  marker\n")
    sb.append("-" * 78).append('\n')
    rows.foreach { r =>
      val bms = if (r.baselineNanos == 0L) "--" else f"${r.baselineNanos / 1.0e6}%.2f ms"
      val fms = if (r.freshNanos == 0L) "--" else f"${r.freshNanos / 1.0e6}%.2f ms"
      val deltaStr =
        if (r.onlyIn.isDefined) "--"
        else f"${r.deltaPct}%+6.2f%%"
      val marker = r.onlyIn match {
        case Some(side) => s"? (only in $side)"
        case None => if (r.regressed) s"* (> ${(threshold * 100).toInt}%)" else ""
      }
      sb.append(f"${r.taskName}%-32s  $bms%10s  $fms%10s  $deltaStr%8s  $marker\n")
    }
    sb.toString
  }

  /** The `tasks` array of a macro-bench result JSON, one row per task that
    * names itself and its median wall time. */
  private[bench] def parseBenchJson(text: String): Vector[BenchRow] =
    tasks(text).flatMap { t =>
      (t.get("taskName"), t.get("wallNanosMedian")) match {
        case (Some(JsonString(name)), Some(n: JsonNumber)) => n.longValue.map(BenchRow(name, _))
        case _ => None
      }
    }

}

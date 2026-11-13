package com.transformer.fuzz.oracle

import com.transformer.core._
import com.transformer.fuzz.QueryGen.{OrderKey, QueryCase}
import com.transformer.fuzz.{DataGen, QueryGen, RowOracle}
import com.transformer.sql.plan.{LogicalBuilder, Ops}

/** The mode-differential property for one `(dataset, query)`: every execution
  * mode the engine exposes must produce the SAME result multiset.
  *
  * This is the generated generalization of the hand-written `*SpillTest` parity
  * checks (which pin "spill-on equals spill-off" on fixed fixtures). The query
  * text is fixed, so all modes parse, bind, optimize and plan it identically —
  * only [[ExecutionOptions]] and the physical input layout vary:
  *
  *   - '''spill''' on vs off, at the threshold the case draws
  *     (`DataGen.SpillThreshold`: a byte, forcing a flush a batch; a batch
  *     and a half's worth, read in four-row batches; past the input);
  *   - '''metrics''' on (operators wrapped in metered iterators) vs off;
  *   - '''layout''' — the same logical rows replayed as a [[MaterializedView]]
  *     with one big batch, many tiny batches, several partitions, partitions
  *     left empty at the head / interior / tail, and batches scrambled
  *     (`DataGen.Dataset.scrambled`: values at their types' edges under every
  *     NULL bit and past the rows, stale NULL bits past the rows in every
  *     other batch, plans/testing/27).
  *
  * Sharded-vs-collapsing aggregation is NOT a mode here: the gate
  * (`LogicalPlanCardinality.MinShardableSize`) is read once at class load, so it
  * cannot be toggled within a JVM — that equivalence is a separate cross-JVM
  * target.
  *
  * Comparison is a multiset (the K-way merge and the collapsing aggregate emit
  * rows in a layout-dependent order) with a tolerance on `Double` columns only
  * (the order-dependent aggregates) — see [[RowOracle.multisetEquals]]. When a
  * query carries `ORDER BY`, the oracle additionally checks each run's output is
  * actually sorted by the primary order key (multiset equality alone would not
  * notice an unsorted `SortExec`).
  *
  * A query that the engine REJECTS at bind/plan time (an `IllegalArgumentException`
  * from the generator's own SQL) is not a finding — [[check]] returns
  * [[Rejected]] and the caller counts it. Only a successfully-planned query whose
  * modes disagree throws (an `AssertionError`, which the harness minimizes).
  *
  * '''A query that fails on its data.''' The corpus draws values at their
  * types' edges, so a query can fail while it runs: an overflow, a decimal
  * past its type's digits, a date past its range (`CleanRejection.isDataError`).
  * By decision 1 of plans/testing/15, every mode must agree on whether the
  * query fails, and where it answers, on the answer; the one exception is a
  * failure a WHERE condition can cause (`GenQuery.movableFailure`), which the
  * optimizer may evaluate ahead of the condition that guards it. Which
  * failure a mode reports is not compared, since its rows meet the failing
  * values in another order.
  */
object ModeDifferential {

  sealed trait Result
  /** All modes agreed (or the query produced no surprises). */
  case object Agreed extends Result
  /** The engine rejected the generated SQL at bind/plan time. */
  final case class Rejected(reason: String) extends Result

  private val MetricsOn: ExecutionOptions =
    ExecutionOptions(metricsEnabled = true)

  /** Run `qc` under every mode and assert agreement. Returns [[Agreed]] /
    * [[Rejected]]; throws `AssertionError` on a genuine divergence. */
  def check(qc: QueryCase): Result = {
    val sql = qc.sql
    val dataset = qc.dataset
    val baselineView = dataset.singlePartition()

    // The baseline doubles as the bind/plan probe: `SqlEngine.execute` runs
    // parse -> bind -> optimize -> plan eagerly, so an IllegalArgumentException
    // it throws that is not a failure on the data (which `RelEngine.answer`
    // returns, a global aggregate running as it is planned) is a bind/plan
    // rejection, not an execution divergence. Because binding and planning are
    // independent of ExecutionOptions and of partition layout, a query that
    // plans for the baseline plans for every mode.
    val baseline =
      try RelEngine.answer(catalogOf(baselineView), sql, ExecutionOptions.Default)
      catch { case e: IllegalArgumentException => return Rejected(rejectReason(e)) }
    baseline.foreach(a => assertSorted(a.schema, a.rows, qc.query.orderBy, "baseline", sql))
    val movable = qc.query.movableFailure

    modes(dataset, qc.spill).foreach { case (label, view, opts) =>
      // Drain-then-snapshot exercises the metrics path end to end without
      // affecting the result; the snapshot is discarded.
      val other = RelEngine.answer(catalogOf(view), sql, opts, q => if (opts.metricsEnabled) q.metricsSnapshot)
      (baseline, other) match {
        case (Right(baselineAnswer), Right(answer)) =>
          RowOracle.multisetEquals(baselineAnswer.schema, baselineAnswer.rows, answer.rows).foreach { diff =>
            throw new AssertionError(
              s"[mode-differential] $label disagrees with baseline.\n  sql = $sql\n$diff")
          }
          assertSorted(baselineAnswer.schema, answer.rows, qc.query.orderBy, label, sql)
        case (Left(_), Left(_)) => ()
        case _ if movable => ()
        case (Left(failure), Right(_)) =>
          throw new AssertionError(s"[mode-differential] $label answers where the baseline fails on its data " +
            s"($failure), and no WHERE condition that can fail is there to move.\n  sql = $sql")
        case (Right(_), Left(failure)) =>
          throw new AssertionError(s"[mode-differential] $label fails on its data ($failure) where the baseline " +
            s"answers, and no WHERE condition that can fail is there to move.\n  sql = $sql")
      }
    }
    Agreed
  }

  /** Lightweight bind probe used by the reject-rate report: did the engine accept
    * and plan this query? Runs the eager parse/bind/plan only (no drain). */
  def binds(qc: QueryCase): Boolean = bindReject(qc).isEmpty

  /** `Some(reason)` if the engine rejects the generated SQL at bind time, `None`
    * if it accepts it. Uses the parse+bind front door directly (no planning or
    * execution) so the reject-rate report is cheap; for single-table queries the
    * later optimize/plan stages add no rejections. */
  def bindReject(qc: QueryCase): Option[String] =
    try { LogicalBuilder.build(qc.sql, catalogOf(qc.dataset.singlePartition())); None }
    catch { case e: IllegalArgumentException => Some(rejectReason(e)) }

  /** The baseline and every comparison mode, for a property that holds each
    * to an answer of its own rather than to the baseline; the spilling modes at
    * `spill`. */
  private[fuzz] def allModes(d: DataGen.Dataset, spill: DataGen.SpillThreshold = DataGen.SpillThreshold.OneByte)
      : Seq[(String, MaterializedView, ExecutionOptions)] =
    ("baseline", d.singlePartition(), ExecutionOptions.Default) +: modes(d, spill)

  /** The comparison modes (baseline excluded): each is a (label, input layout,
    * options). One execution per entry; keep the count modest so the default
    * `bazel test //...` run stays fast. The two spilling modes run at `spill`,
    * the first reading four-row batches when the threshold is a batch and a
    * half's worth, which one batch of every row could not hold. */
  private def modes(d: DataGen.Dataset, spill: DataGen.SpillThreshold)
      : Seq[(String, MaterializedView, ExecutionOptions)] = {
    val spillView =
      if (spill == DataGen.SpillThreshold.FewBatches) d.singlePartition(batchRows = DataGen.SpillThreshold.FewBatchRows)
      else d.singlePartition()
    val spillMetricsView = d.evenPartitions(3, batchRows = 4)
    Seq(
      ("layout=1part/tiny-batches", d.singlePartition(batchRows = 3), ExecutionOptions.Default),
      ("layout=4-partitions", d.evenPartitions(4, batchRows = 5), ExecutionOptions.Default),
      ("layout=empty-partitions", d.withEmptyPartitions(5, batchRows = 4), ExecutionOptions.Default),
      ("layout=scrambled", d.scrambled(2, batchRows = 3), ExecutionOptions.Default),
      (s"spill-on at $spill", spillView, DataGen.SpillThreshold.options(spill, Seq(spillView))),
      ("metrics-on", d.singlePartition(), MetricsOn),
      (s"spill+metrics/4-partitions at $spill", spillMetricsView,
        DataGen.SpillThreshold.options(spill, Seq(spillMetricsView), metrics = true)))
  }

  /** What `qc`'s spill+metrics mode did in its GROUP BYs and DISTINCTs: the
    * runs they flushed and the batches they read, summed, or None for a
    * query with neither, or one that does not run. The coverage guard reads it
    * to show each threshold reaches its side (plans/testing/21). */
  private[fuzz] def spillReach(qc: QueryCase): Option[(Long, Long)] = {
    val view = qc.dataset.evenPartitions(3, batchRows = 4)
    val opts = DataGen.SpillThreshold.options(qc.spill, Seq(view), metrics = true)
    var snapshot: Option[com.transformer.core.metrics.QueryMetrics] = None
    try { val _ = RelEngine.answer(catalogOf(view), qc.sql, opts, q => snapshot = q.metricsSnapshot) }
    catch { case _: IllegalArgumentException => () }
    snapshot.flatMap { m =>
      val spilling = flatten(m.operatorTree).filter(o => o.name == "HashAggregateExec" || o.name == "DistinctExec")
      if (spilling.isEmpty) None
      else Some((spilling.iterator.map(_.counter("spillEvents")).sum,
        spilling.iterator.map(_.children.iterator.map(_.batchesOut).sum).sum))
    }
  }

  private def flatten(o: com.transformer.core.metrics.OperatorMetrics): Seq[com.transformer.core.metrics.OperatorMetrics] =
    o +: o.children.flatMap(flatten)

  private def catalogOf(view: MaterializedView): Catalog = {
    val c = new Catalog
    c.register(QueryGen.ViewName, view)
    c
  }

  /** Assert the output is sorted by the primary ORDER BY key: its NULLs sit
    * together at the end the key places them (an explicit `NULLS FIRST` /
    * `NULLS LAST`, or the default — first under ASC, last under DESC), and its
    * non-NULL values are monotonic in the key's direction. Ties on the primary
    * key may be reordered by the unstable merge, but neither property can
    * change. */
  private def assertSorted(
      schema: Schema,
      rows: Seq[Array[Any]],
      orderBy: Vector[OrderKey],
      label: String,
      sql: String): Unit = {
    if (orderBy.isEmpty) return
    val primary = orderBy.head
    val key = primary.col
    val asc = primary.asc
    val idx = schema.indexOf(key.name)
    if (idx < 0) return // key not projected into the output — nothing to check
    val isNull = rows.map(_(idx) == null)
    // NULLS FIRST: no NULL after the first non-NULL. NULLS LAST: no NULL
    // before the last non-NULL.
    val misplaced =
      if (primary.placesNullsFirst) {
        val firstNonNull = isNull.indexOf(false)
        firstNonNull >= 0 && isNull.drop(firstNonNull).contains(true)
      } else {
        val lastNonNull = isNull.lastIndexOf(false)
        lastNonNull >= 0 && isNull.take(lastNonNull).contains(true)
      }
    if (misplaced)
      throw new AssertionError(
        s"[mode-differential] $label output does not place NULLs ${if (primary.placesNullsFirst) "first" else "last"} " +
          s"for ${key.name}: nulls at ${isNull.zipWithIndex.collect { case (true, i) => i }.mkString(",")} of ${rows.length}\n  sql = $sql")
    var prev: Any = null
    var havePrev = false
    var i = 0
    while (i < rows.length) {
      val v = rows(i)(idx)
      if (v != null) {
        if (havePrev) {
          val c = Ops.cmp(prev, v)
          val ok = if (asc) c <= 0 else c >= 0
          if (!ok) {
            throw new AssertionError(
              s"[mode-differential] $label output not sorted by ${key.name} " +
                s"${if (asc) "ASC" else "DESC"}: ${RowOracle.describe(prev)} then ${RowOracle.describe(v)}\n  sql = $sql")
          }
        }
        prev = v
        havePrev = true
      }
      i += 1
    }
  }

  private def rejectReason(e: IllegalArgumentException): String = {
    val m = Option(e.getMessage).getOrElse(e.getClass.getName)
    if (m.length <= 200) m else m.take(200) + "..."
  }
}

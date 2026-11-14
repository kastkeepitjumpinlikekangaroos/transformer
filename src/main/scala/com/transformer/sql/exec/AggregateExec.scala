package com.transformer.sql.exec

import com.transformer.core._
import com.transformer.core.metrics.MetricsNode
import com.transformer.read.parquet.ParquetReader
import com.transformer.sql.plan._
import com.transformer.write.parquet.ParquetWriter

import java.io.{DataInput, DataOutput}
import java.nio.file.Path
import java.util
import java.util.concurrent.Callable
import scala.collection.mutable

/** Hash-based GROUP BY. Two execution modes share this one operator,
  * selected by whether `child` is an [[ExchangeExec]]:
  *
  *   - **Per-shard** (child is `ExchangeExec`): the planner has inserted an
  *     exchange above this operator that hash-partitions by the group keys
  *     into K shards. Each shard is key-disjoint from every other, so this
  *     operator's `execute(p)` consumes only shard `p`, builds one final
  *     map, and emits it. No cross-shard merge. The operator's
  *     `numPartitions` equals the child exchange's K so downstream
  *     operators see all K partitions in parallel.
  *   - **Collapsing** (child is anything else): no exchange. The operator
  *     fans out across the child's partitions through [[Scheduler]] in
  *     `executeCollapsing`, merges the partials, and emits a single
  *     output partition. Reached when `groupKeys.isEmpty` (every row
  *     aggregates into the same bucket) or when the planner can't prove
  *     the input has at least [[LogicalPlanCardinality.MinShardableSize]]
  *     rows (small or unknown-size inputs — the exchange overhead would
  *     outweigh the per-shard parallelism). The zero-row insertion for
  *     `COUNT(*) FROM <empty>`-style queries lives in this mode (only
  *     fires when `groupKeys.isEmpty`).
  *
  * Output schema = group keys ++ aggregate results (in the order given).
  *
  * Group keys are encoded via [[KeyCodec]] — packed `byte[]` (with cached
  * hashCode and `Arrays.equals` equality) for fixed-width-only keys, cached-
  * hash `Array[AnyRef]` otherwise. When every group expression is a pure
  * [[ColRefExpr]] (the common case) the codec reads primitives directly from
  * the batch's typed [[ColumnVector]]s, avoiding the per-row boxing the old
  * `Seq[Any]`-keyed implementation paid.
  *
  * Per-row aggregate-arg evaluation is hoisted out of the inner loop: each
  * batch evaluates every aggregate's args once via [[Expr.evalVec]] into a
  * cached `Array[ColumnVector]` and the per-row state update reads typed
  * primitives directly from those vectors via [[AggState.updateAt]]. That
  * eliminates the boxed `Number`/`Boolean` allocations the old per-row
  * `Expr.eval` path created on every row × every aggregate.
  */
final case class HashAggregateExec(
    child: PhysicalPlan,
    groupKeys: Seq[(Expr, String)],
    aggregates: Seq[(AggExpr, String)],
    opts: ExecutionOptions = ExecutionOptions.Default,
    metricsNode: MetricsNode = null
) extends PhysicalPlan {

  val outputSchema: Schema = Schema(
    (groupKeys.map { case (e, n) => Field(n, e.dataType) } ++
      aggregates.map { case (a, n) => Field(n, a.resultType) }).toVector
  )

  /** True when the planner has wrapped `child` in an `ExchangeExec` that
    * has hash-partitioned by the same `groupKeys`. Drives the per-shard vs
    * collapsing dispatch in [[execute]]. */
  private val isSharded: Boolean = ExchangeExec.feeds(child)

  def numPartitions: Int = if (isSharded) child.numPartitions else 1

  private val keyExprs: Array[Expr] = groupKeys.iterator.map(_._1).toArray
  private val nKeys: Int = keyExprs.length
  private val keyTypes: Array[DataType] = keyExprs.map(_.dataType)
  private val keysAreColRefs: Boolean = keyExprs.forall(_.isInstanceOf[ColRefExpr])
  private val keyCodec: KeyCodec = {
    val indices =
      if (keysAreColRefs) keyExprs.map(_.asInstanceOf[ColRefExpr].index)
      else new Array[Int](nKeys)
    KeyCodec.forColumns(indices, keyTypes)
  }

  // Fast path: a single key of a fixed-width type a long holds (a column, or
  // an expression such as `ts - ts % 3600000`, evaluated once a batch), read
  // as a primitive long out of its [[ColumnVector]]. Skips the codec entirely —
  // keys go into a [[LongHashMap]] without boxing.
  private val useLongKey: Boolean =
    nKeys == 1 && KeyCodec.isLongFittable(keyTypes(0))

  // Encode which key-encoding path runs for this operator. Stable across the
  // whole task: per-shard / collapsing chooses the same codec. Surfaced once
  // at execute() entry into the keyCodecPath counter; downstream consumers
  // read it from `_perf.json` to attribute time to packed-bytes vs object-
  // array codec performance under different schemas. See [[HashAggregateExec]]
  // companion for the Idx<Name> constants.
  private val keyCodecPathCode: Long = {
    if (useLongKey) HashAggregateExec.KeyPathLong
    else if (nKeys == 0) HashAggregateExec.KeyPathPacked  // EmptyKeyCodec — treat as packed (no boxing)
    else if (keyTypes.forall(KeyCodec.isPackable)) HashAggregateExec.KeyPathPacked
    else if (nKeys == 1) HashAggregateExec.KeyPathSingleObject  // SingleObjectKeyCodec
    else HashAggregateExec.KeyPathObject
  }

  // Effective spill switch: user opted in, there are group keys, AND every
  // aggregate is spillable. Without group keys every row folds into one
  // group, so there is no map to bound: a spill would write that one state
  // to disk and read it back, and with no aggregates either (`SELECT 1 FROM
  // t GROUP BY ()`) the state has no columns, which no parquet file holds.
  // Queries with a DISTINCT aggregate (COUNT / SUM / AVG(DISTINCT ...)) fall
  // back to the heap-only path: the HashSet[Any] of values doesn't round-trip
  // through the typed spill schema.
  private val spillEnabled: Boolean =
    opts.spillEnabled && groupKeys.nonEmpty &&
      AggStateSerde.allSpillable(aggregates.iterator.map(_._1).toIndexedSeq)

  /** Effective threshold in bytes. Lazy so the Runtime.maxMemory() call is
    * paid once per plan, not per task. */
  private lazy val spillThresholdBytes: Long =
    Spill.effectiveThresholdBytes(opts, Scheduler.parallelism)

  // Stamp the constant key-codec path code into the metrics node once at
  // construction. The path is stable across every partition / shard for a
  // given operator, so a single write at init avoids redundant per-partition
  // bookkeeping. See [[HashAggregateExec]] companion for the path codes.
  if (metricsNode != null) {
    metricsNode.counters(HashAggregateExec.IdxKeyCodecPath).add(keyCodecPathCode)
  }

  def execute(partition: Int): Iterator[ColumnarBatch] = {
    if (isSharded) executePerShard(partition)
    else if (useLongKey) executeCollapsingLong(partition)
    else executeCollapsing(partition)
  }

  // ---- Per-shard path: exchange above; one shard per `execute(p)` -----------

  private def executePerShard(partition: Int): Iterator[ColumnarBatch] = {
    require(partition >= 0 && partition < numPartitions,
      s"partition $partition out of range [0,$numPartitions)")
    // One final map per shard. No fan-out across child.numPartitions; the
    // exchange already routed rows so each shard's input is key-disjoint.
    // The spill runs are folded back into the map before it emits, so the
    // directory goes before the output is read, or once the work failed.
    val spillDir = if (spillEnabled) Some(Spill.openOperatorDir("agg-shard")) else None
    try {
      val stats = if (metricsNode == null) null else new AggStateSerde.SerdeStats
      if (useLongKey) {
        val pa = partialAggregateLong(partition, spillDir)
        val tFold = if (metricsNode != null) System.nanoTime() else 0L
        AggSpiller.foldLongSpillFiles(pa.spillFiles, aggArr, pa.map, stats)
        recordSpillFoldMetrics(tFold, pa.spillFiles.length.toLong, stats)
        if (metricsNode != null) metricsNode.counters(HashAggregateExec.IdxGroupCount).add(pa.map.size.toLong)
        emitLong(pa.map)
      } else {
        val pa = partialAggregate(partition, spillDir)
        val tFold = if (metricsNode != null) System.nanoTime() else 0L
        AggSpiller.foldCodecSpillFiles(pa.spillFiles, keyCodec, nKeys, aggArr, pa.map, stats)
        recordSpillFoldMetrics(tFold, pa.spillFiles.length.toLong, stats)
        if (metricsNode != null) metricsNode.counters(HashAggregateExec.IdxGroupCount).add(pa.map.size.toLong)
        emit(pa.map)
      }
    } finally spillDir.foreach(_.close())
  }

  // ---- Collapsing paths: no exchange; fan out + merge -----------------------

  /** Codec / no-GROUP-BY path. Each child partition builds a partial
    * `LinkedHashMap` (keyed by the encoded codec key, or the empty-key
    * sentinel for no-GROUP-BY), and the merge step combines partials. The
    * empty-input zero-row insertion lives here. */
  private def executeCollapsing(partition: Int): Iterator[ColumnarBatch] = {
    require(partition == 0,
      s"collapsing aggregate has only one partition; got partition=$partition")
    val spillDir = if (spillEnabled) Some(Spill.openOperatorDir("agg")) else None
    try executeCollapsing(spillDir) finally spillDir.foreach(_.close())
  }

  /** [[executeCollapsing]]'s work, its spill runs in `spillDir`, folded back
    * into the merged map before it emits. */
  private def executeCollapsing(spillDir: Option[OperatorSpillDir]): Iterator[ColumnarBatch] = {
    val tasks: Seq[Callable[PartialAgg]] =
      (0 until child.numPartitions).map { p =>
        new Callable[PartialAgg] {
          def call(): PartialAgg = partialAggregate(p, spillDir)
        }
      }
    val partials: Seq[PartialAgg] = Scheduler.submitAndAwaitAll(tasks)
    val tMerge = if (metricsNode != null) System.nanoTime() else 0L
    val merged = partials.map(_.map).reduceOption(merge)
      .getOrElse(new util.LinkedHashMap[AnyRef, Array[AggState]]())
    if (metricsNode != null) metricsNode.counters(HashAggregateExec.IdxMergeNanos).add(System.nanoTime() - tMerge)
    // Fold every partition's spill files into the merged map. The dependency
    // direction is forward: spill files written during ingestion contain
    // partial states that must be combined with anything currently in
    // `merged` for the same key.
    val stats = if (metricsNode == null) null else new AggStateSerde.SerdeStats
    val tFold = if (metricsNode != null) System.nanoTime() else 0L
    var runsRead = 0L
    partials.foreach { p =>
      AggSpiller.foldCodecSpillFiles(p.spillFiles, keyCodec, nKeys, aggArr, merged, stats)
      runsRead += p.spillFiles.length.toLong
    }
    recordSpillFoldMetrics(tFold, runsRead, stats)
    // No-GROUP-BY aggregates require one row of output even on empty input
    // (e.g., `COUNT(*) FROM <empty>` → 0). With group keys, an empty input
    // is correctly an empty output (no groups).
    if (groupKeys.isEmpty && merged.isEmpty) {
      merged.put(keyCodec.encodeBoxed(EmptyKeyBuf), newStates())
    }
    if (metricsNode != null) metricsNode.counters(HashAggregateExec.IdxGroupCount).add(merged.size.toLong)
    emit(merged)
  }

  /** Long-key collapsing path. Same fan-out + merge shape as
    * [[executeCollapsing]], but each partition builds a [[LongHashMap]]
    * keyed by the primitive long extracted directly from the source
    * column. Used when GROUP BY is a single fixed-width-numeric ColRef —
    * the codec / boxing-free fast path that the planner picks at runtime
    * (`useLongKey`). */
  private def executeCollapsingLong(partition: Int): Iterator[ColumnarBatch] = {
    require(partition == 0,
      s"collapsing aggregate has only one partition; got partition=$partition")
    val spillDir = if (spillEnabled) Some(Spill.openOperatorDir("agg-long")) else None
    try executeCollapsingLong(spillDir) finally spillDir.foreach(_.close())
  }

  /** [[executeCollapsingLong]]'s work, its spill runs in `spillDir`, folded
    * back into the merged map before it emits. */
  private def executeCollapsingLong(spillDir: Option[OperatorSpillDir]): Iterator[ColumnarBatch] = {
    val tasks: Seq[Callable[PartialAggLong]] =
      (0 until child.numPartitions).map { p =>
        new Callable[PartialAggLong] {
          def call(): PartialAggLong = partialAggregateLong(p, spillDir)
        }
      }
    val partials = Scheduler.submitAndAwaitAll(tasks)
    val tMerge = if (metricsNode != null) System.nanoTime() else 0L
    val merged = partials.map(_.map).reduceOption(mergeLong)
      .getOrElse(new LongHashMap[Array[AggState]]())
    if (metricsNode != null) metricsNode.counters(HashAggregateExec.IdxMergeNanos).add(System.nanoTime() - tMerge)
    val stats = if (metricsNode == null) null else new AggStateSerde.SerdeStats
    val tFold = if (metricsNode != null) System.nanoTime() else 0L
    var runsRead = 0L
    partials.foreach { p =>
      AggSpiller.foldLongSpillFiles(p.spillFiles, aggArr, merged, stats)
      runsRead += p.spillFiles.length.toLong
    }
    recordSpillFoldMetrics(tFold, runsRead, stats)
    if (metricsNode != null) metricsNode.counters(HashAggregateExec.IdxGroupCount).add(merged.size.toLong)
    emitLong(merged)
  }

  /** Merge `b` into `a` for the long-key map, in place. Used by
    * [[executeCollapsingLong]] to combine per-partition partials. */
  private def mergeLong(
      a: LongHashMap[Array[AggState]],
      b: LongHashMap[Array[AggState]]): LongHashMap[Array[AggState]] = {
    val counting = AggMerges.counting
    b.forEach { (isNull, k, bs) =>
      val existing = if (isNull) a.getNull else a.get(k)
      if (existing != null) {
        var i = 0
        while (i < existing.length) {
          if (counting) AggMerges.merge(existing(i), bs(i)) else existing(i).merge(bs(i))
          i += 1
        }
      } else {
        val _ = if (isNull) a.putNull(bs) else a.put(k, bs)
      }
    }
    a
  }

  private val EmptyKeyBuf: Array[Any] = new Array[Any](0)
  private val aggCount: Int = aggregates.size
  private val aggArr: Array[AggExpr] = aggregates.iterator.map(_._1).toArray
  // Pre-compute each aggregate's arg-Expr array once at plan time so the
  // per-batch arg-eval loop doesn't allocate a new Seq.toArray view per batch.
  private val aggArgsArr: Array[Array[Expr]] =
    aggArr.map(_.args.toArray)

  /** Schema of the group key columns alone, carrying the user's [[groupKeys]]
    * aliases. Used to size and type the spill file's key columns; the spill
    * writer renames them positionally (`_k0`, `_k1`, ...) via
    * [[AggSpiller.spillSchema]] so name-colliding keys round-trip through
    * parquet, and adds one Binary state column per aggregate on top. */
  private val groupKeySchema: Schema =
    Schema(groupKeys.map { case (e, n) => Field(n, e.dataType) }.toVector)

  /** Record the counters for folding spill runs back into a final map: fold
    * wall time, run-file count, and codec serde time. `IdxGroupCount` is
    * deliberately NOT recorded here — the collapsing path counts groups only
    * after its empty-input zero-row insertion, so each caller records it at
    * the point its map is final. */
  private def recordSpillFoldMetrics(
      tFoldStart: Long, runsRead: Long, stats: AggStateSerde.SerdeStats): Unit = {
    if (metricsNode == null) return
    metricsNode.counters(HashAggregateExec.IdxMergeFromSpillNanos).add(System.nanoTime() - tFoldStart)
    metricsNode.counters(HashAggregateExec.IdxSpillRunsRead).add(runsRead)
    if (stats != null) {
      metricsNode.counters(HashAggregateExec.IdxSerdeReadNanos).add(stats.readNanos)
      metricsNode.counters(HashAggregateExec.IdxSerdeWriteNanos).add(stats.writeNanos)
    }
  }

  /** Record one mid-stream spill flush: event count, bytes on disk (read
    * after the writer closed, so the size is final), run count, serde write
    * time. */
  private def recordSpillFlushMetrics(file: Path, stats: AggStateSerde.SerdeStats): Unit = {
    if (metricsNode == null) return
    metricsNode.counters(HashAggregateExec.IdxSpillEvents).increment()
    metricsNode.counters(HashAggregateExec.IdxBytesSpilled).add(file.toFile.length())
    metricsNode.counters(HashAggregateExec.IdxSpillRunsWritten).increment()
    if (stats != null) metricsNode.counters(HashAggregateExec.IdxSerdeWriteNanos).add(stats.writeNanos)
  }

  /** Record one partition's ingestion pass: wall time plus peak resident map
    * size / estimated bytes. Peaks accumulate across partitions into a
    * sum-of-peaks (`LongAdder` has no max-reduction); consumers read it as
    * a per-partition worst-case aggregate. */
  private def recordPartialMetrics(tStart: Long, peakMapSize: Long, peakBytes: Long): Unit = {
    if (metricsNode == null) return
    metricsNode.counters(HashAggregateExec.IdxPartialAggregateNanos).add(System.nanoTime() - tStart)
    metricsNode.counters(HashAggregateExec.IdxHashMapPeakSize).add(peakMapSize)
    metricsNode.counters(HashAggregateExec.IdxPeakInMemoryBytes).add(peakBytes)
  }

  private def newStates(): Array[AggState] = {
    val out = new Array[AggState](aggCount)
    var i = 0
    while (i < aggCount) { out(i) = AggState.init(aggArr(i)); i += 1 }
    out
  }

  /** Per-batch scratch: evaluate every aggregate's args via `evalVec` and
    * stash the resulting per-arg vectors into a 2D array reused across
    * batches. Returns the populated 2D array. ColRef args alias directly
    * to the source column (no alloc); computed args allocate one vector
    * per arg per batch (not per row). */
  private final class ArgVecsCache {
    private val argVecs: Array[Array[ColumnVector]] = {
      val a = new Array[Array[ColumnVector]](aggCount)
      var i = 0
      while (i < aggCount) {
        a(i) = new Array[ColumnVector](aggArgsArr(i).length)
        i += 1
      }
      a
    }
    def populate(batch: ColumnarBatch): Array[Array[ColumnVector]] = {
      var a = 0
      while (a < aggCount) {
        val args = aggArgsArr(a)
        val vecs = argVecs(a)
        var k = 0
        while (k < args.length) { vecs(k) = args(k).evalVec(batch); k += 1 }
        a += 1
      }
      argVecs
    }
  }

  /** A GROUP BY's update of a batch's first `n` rows, each of which has its
    * group's states in `rows`: one aggregate at a time over every row
    * ([[AggState.updateRows]]), so the argument's type is dispatched on once a
    * batch rather than once a row. */
  private def updateGroups(rows: Array[Array[AggState]], argVecsByAgg: Array[Array[ColumnVector]], n: Int): Unit = {
    var a = 0
    while (a < aggCount) {
      rows(0)(a).updateRows(rows, a, argVecsByAgg(a), n)
      a += 1
    }
  }

  /** The states of each row of a batch, filled before [[updateGroups]];
    * grown to the largest batch seen. */
  private final class RowStates {
    private var rows: Array[Array[AggState]] = new Array[Array[AggState]](ColumnarBatch.DefaultCapacity)
    def forBatch(n: Int): Array[Array[AggState]] = {
      if (rows.length < n) rows = new Array[Array[AggState]](n)
      rows
    }
  }

  /** A batch's single GROUP BY column when it holds its values as objects (a
    * string, a byte array, a decimal), else null: a row whose value is the
    * very object the row before it held is in that row's group, which a
    * reader's dictionary makes common, and needs no lookup. */
  private def objectKeys(batch: ColumnarBatch): Array[_ <: AnyRef] =
    if (nKeys != 1 || !keysAreColRefs) null
    else batch.column(keyExprs(0).asInstanceOf[ColRefExpr].index) match {
      case v: StringVector => v.values
      case v: BinaryVector => v.values
      case v: DecimalVector => v.values
      case _ => null
    }

  /** Whole-batch update for the no-GROUP-BY fast path. Each state walks the
    * pre-evaluated arg vectors with the column-type pattern match hoisted
    * outside the row loop — one tight loop per state per batch. */
  private def updateStatesBatch(
      states: Array[AggState], argVecsByAgg: Array[Array[ColumnVector]], n: Int): Unit = {
    var a = 0
    while (a < aggCount) {
      states(a).updateBatchAt(argVecsByAgg(a), n)
      a += 1
    }
  }

  private def partialAggregate(p: Int, spillDir: Option[OperatorSpillDir]): PartialAgg = {
    val tStart = if (metricsNode != null) System.nanoTime() else 0L
    val map = new util.LinkedHashMap[AnyRef, Array[AggState]]()
    val spillFiles = mutable.ArrayBuffer.empty[Path]
    val threshold = if (spillDir.isDefined) spillThresholdBytes else Long.MaxValue
    var bytesSinceFlush: Long = 0L
    var peakMapSize: Long = 0L
    var peakBytes: Long = 0L
    val it = child.execute(p)
    val keyBuf: Array[Any] = if (keysAreColRefs) null else new Array[Any](nKeys)
    val keyVecsScratch: Array[ColumnVector] = if (keysAreColRefs) null else new Array[ColumnVector](nKeys)
    val argVecsCache = new ArgVecsCache()
    // Scratch key reused across the whole partition for ColRef GROUP-BY keys
    // (the common case). On a HashMap hit it stays uninserted; on a miss the
    // codec materializes an owned copy via `ownFromScratch` before insert.
    // For computed keys we still pay the per-row `encodeBoxed` allocation
    // because the codec's scratch API works off direct ColumnVector reads.
    val scratchKey: AnyRef = if (keysAreColRefs && groupKeys.nonEmpty) keyCodec.newScratch() else null
    val rowStates = new RowStates
    try while (it.hasNext) {
      val batch = it.next()
      val nrows = batch.numRows
      if (spillDir.isDefined) {
        val est = Spill.estimateBytes(batch)
        bytesSinceFlush += est
        if (bytesSinceFlush > peakBytes) peakBytes = bytesSinceFlush
      }
      if (nrows > 0) {
        val argVecsByAgg = argVecsCache.populate(batch)
        if (groupKeys.isEmpty) {
          // No-GROUP-BY fast path. Every row aggregates into the single
          // empty-key bucket — skip per-row encode + map lookup and walk
          // each state's arg vectors with the column-type pattern match
          // hoisted outside the row loop.
          val emptyKey = keyCodec.encodeBoxed(EmptyKeyBuf)
          var states = map.get(emptyKey)
          if (states == null) {
            states = newStates()
            map.put(emptyKey, states)
          }
          updateStatesBatch(states, argVecsByAgg, nrows)
        } else if (keysAreColRefs) {
          // ColRef + scratch-key fast path: encode in-place into a reusable
          // wrapper, probe the map without allocation. Only on a miss do we
          // clone the bytes/values into an owned key for insertion.
          val rows = rowStates.forBatch(nrows)
          val objects = objectKeys(batch)
          var r = 0
          while (r < nrows) {
            if (objects != null && r > 0 && (objects(r) eq objects(r - 1))) rows(r) = rows(r - 1)
            else {
              keyCodec.encodeIntoScratch(scratchKey, batch, r)
              var states = map.get(scratchKey)
              if (states == null) {
                states = newStates()
                map.put(keyCodec.ownFromScratch(scratchKey), states)
              }
              rows(r) = states
            }
            r += 1
          }
          updateGroups(rows, argVecsByAgg, nrows)
        } else {
          // GROUP BY computed keys: hoist the per-row `Expr.eval` calls
          // out by computing each key expression's whole-batch vector once
          // via `evalVec`, then reading the per-row boxed value into
          // `keyBuf`. The codec's scratch API doesn't help here (it reads
          // straight from raw ColumnVectors, not from precomputed boxed
          // values) so we still pay the per-row `encodeBoxed` allocation.
          var i = 0
          while (i < nKeys) { keyVecsScratch(i) = keyExprs(i).evalVec(batch); i += 1 }
          val rows = rowStates.forBatch(nrows)
          var r = 0
          while (r < nrows) {
            var k = 0
            while (k < nKeys) {
              val kv = keyVecsScratch(k)
              keyBuf(k) = if (kv.isNull(r)) null else kv.getBoxed(r)
              k += 1
            }
            val key = keyCodec.encodeBoxed(keyBuf)
            var states = map.get(key)
            if (states == null) {
              states = newStates()
              map.put(key, states)
            }
            rows(r) = states
            r += 1
          }
          updateGroups(rows, argVecsByAgg, nrows)
        }
      }
      // Track peak in-memory map size across the whole partition. Reset on
      // spill flush below — the metric is "peak resident size", not
      // "cumulative".
      val sz = map.size.toLong
      if (sz > peakMapSize) peakMapSize = sz
      if (bytesSinceFlush >= threshold && spillDir.isDefined && !map.isEmpty) {
        val file = spillDir.get.newSpillFile(".parquet")
        val stats = if (metricsNode == null) null else new AggStateSerde.SerdeStats
        AggSpiller.writeCodecMap(file, keyCodec, groupKeySchema, aggArr, map, stats)
        recordSpillFlushMetrics(file, stats)
        map.clear()
        spillFiles += file
        bytesSinceFlush = 0L
        if (spillFiles.length > opts.spillMaxRuns)
          throw new RuntimeException(
            s"HashAggregateExec produced ${spillFiles.length} spill runs in partition $p, " +
            s"exceeding spill_max_runs=${opts.spillMaxRuns}.")
      }
    } finally Closing.close(it)
    recordPartialMetrics(tStart, peakMapSize, peakBytes)
    PartialAgg(map, spillFiles.toArray)
  }

  private def merge(
      a: util.LinkedHashMap[AnyRef, Array[AggState]],
      b: util.LinkedHashMap[AnyRef, Array[AggState]]): util.LinkedHashMap[AnyRef, Array[AggState]] = {
    val counting = AggMerges.counting
    val it = b.entrySet().iterator()
    while (it.hasNext) {
      val entry = it.next()
      val k = entry.getKey
      val bs = entry.getValue
      val existing = a.get(k)
      if (existing != null) {
        var i = 0
        while (i < existing.length) {
          if (counting) AggMerges.merge(existing(i), bs(i)) else existing(i).merge(bs(i))
          i += 1
        }
      } else {
        a.put(k, bs)
      }
    }
    a
  }

  private def emit(map: util.LinkedHashMap[AnyRef, Array[AggState]]): Iterator[ColumnarBatch] = {
    val capacity = ColumnarBatch.DefaultCapacity
    val iter = map.entrySet().iterator()
    new Iterator[ColumnarBatch] {
      def hasNext: Boolean = iter.hasNext
      def next(): ColumnarBatch = {
        val out = new ColumnarBatch(outputSchema, capacity)
        var row = 0
        while (row < capacity && iter.hasNext) {
          val entry = iter.next()
          val key = entry.getKey
          val states = entry.getValue
          keyCodec.decode(key, out, 0, row)
          var a = 0
          while (a < states.length) {
            val v = states(a).finish()
            val idx = nKeys + a
            if (v == null) out.column(idx).setNull(row) else out.column(idx).setBoxed(row, v)
            a += 1
          }
          row += 1
        }
        out.setNumRows(row)
        out
      }
    }
  }

  // ---- Long-key path: single Int / Long / Date / Timestamp / Boolean ColRef -
  // Reached from both dispatch routes: per-shard (exchange above) through
  // `executePerShard`, and collapsing (no exchange — small-cardinality or
  // unknown-size plans) through `executeCollapsingLong`, which combines the
  // per-partition partials with `mergeLong`.

  private def partialAggregateLong(p: Int, spillDir: Option[OperatorSpillDir]): PartialAggLong = {
    val tStart = if (metricsNode != null) System.nanoTime() else 0L
    // var so we can swap in a fresh map after a spill flush (LongHashMap
    // has no `clear()` and grows in place).
    var map = new LongHashMap[Array[AggState]]()
    val spillFiles = mutable.ArrayBuffer.empty[Path]
    val threshold = if (spillDir.isDefined) spillThresholdBytes else Long.MaxValue
    var bytesSinceFlush: Long = 0L
    var peakMapSize: Long = 0L
    var peakBytes: Long = 0L
    val it = child.execute(p)
    val argVecsCache = new ArgVecsCache()
    val rowStates = new RowStates
    try while (it.hasNext) {
      val batch = it.next()
      val col = keyExprs(0).evalVec(batch)
      val nrows = batch.numRows
      if (spillDir.isDefined) {
        val est = Spill.estimateBytes(batch)
        bytesSinceFlush += est
        if (bytesSinceFlush > peakBytes) peakBytes = bytesSinceFlush
      }
      if (nrows > 0) {
        val argVecsByAgg = argVecsCache.populate(batch)
        val rows = rowStates.forBatch(nrows)
        var r = 0
        var prevKey = 0L
        var prevNull = false
        while (r < nrows) {
          // Inline get-then-put pattern — same rationale as the codec path
          // above: avoid the per-row Function0 allocation `getOrInsert` would
          // create from its by-name parameter. A row whose key is the row
          // before it's is in that row's group, with no lookup.
          rows(r) =
            if (col.isNull(r)) {
              if (r > 0 && prevNull) rows(r - 1)
              else {
                prevNull = true
                var s = map.getNull
                if (s == null) { s = newStates(); val _ = map.putNull(s) }
                s
              }
            } else {
              val k = KeyCodec.readAsLong(col, r)
              if (r > 0 && !prevNull && k == prevKey) rows(r - 1)
              else {
                prevNull = false
                prevKey = k
                var s = map.get(k)
                if (s == null) { s = newStates(); val _ = map.put(k, s) }
                s
              }
            }
          r += 1
        }
        updateGroups(rows, argVecsByAgg, nrows)
      }
      val sz = map.size.toLong
      if (sz > peakMapSize) peakMapSize = sz
      if (bytesSinceFlush >= threshold && spillDir.isDefined && map.size > 0) {
        val file = spillDir.get.newSpillFile(".parquet")
        val stats = if (metricsNode == null) null else new AggStateSerde.SerdeStats
        AggSpiller.writeLongMap(file, groupKeySchema.fields(0), aggArr, map, stats)
        recordSpillFlushMetrics(file, stats)
        map = new LongHashMap[Array[AggState]]()
        spillFiles += file
        bytesSinceFlush = 0L
        if (spillFiles.length > opts.spillMaxRuns)
          throw new RuntimeException(
            s"HashAggregateExec produced ${spillFiles.length} spill runs in partition $p (long key), " +
            s"exceeding spill_max_runs=${opts.spillMaxRuns}.")
      }
    } finally Closing.close(it)
    recordPartialMetrics(tStart, peakMapSize, peakBytes)
    PartialAggLong(map, spillFiles.toArray)
  }

  private def emitLong(map: LongHashMap[Array[AggState]]): Iterator[ColumnarBatch] = {
    val capacity = ColumnarBatch.DefaultCapacity
    val iter = map.iterator
    new Iterator[ColumnarBatch] {
      def hasNext: Boolean = iter.hasNext
      def next(): ColumnarBatch = {
        val out = new ColumnarBatch(outputSchema, capacity)
        val keyCol = out.column(0)
        var row = 0
        while (row < capacity && iter.hasNext) {
          val (k, states) = iter.next()
          if (k == null) keyCol.setNull(row)
          else KeyCodec.writeLongTo(keyCol, row, k.longValue)
          var a = 0
          while (a < states.length) {
            val v = states(a).finish()
            val idx = 1 + a
            if (v == null) out.column(idx).setNull(row) else out.column(idx).setBoxed(row, v)
            a += 1
          }
          row += 1
        }
        out.setNumRows(row)
        out
      }
    }
  }
}

object HashAggregateExec {
  // ---- Counter indices ------------------------------------------------------
  // In-memory path counters: always populated when metrics enabled, regardless
  // of spill outcome.
  final val IdxGroupCount: Int             = 0
  final val IdxHashMapPeakSize: Int        = 1
  final val IdxKeyCodecPath: Int           = 2
  final val IdxMergeNanos: Int             = 3
  final val IdxPartialAggregateNanos: Int  = 4
  // Spill path counters: zero on sub-threshold workloads. Disjoint index range
  // so the in-memory + spill counter groups never collide.
  final val IdxSpillEvents: Int            = 5
  final val IdxBytesSpilled: Int           = 6
  final val IdxSpillRunsWritten: Int       = 7
  final val IdxSpillRunsRead: Int          = 8
  final val IdxSerdeWriteNanos: Int        = 9
  final val IdxSerdeReadNanos: Int         = 10
  final val IdxMergeFromSpillNanos: Int    = 11
  final val IdxPeakInMemoryBytes: Int      = 12

  /** Path codes written into the `keyCodecPath` counter. Consumers map back
    * to the named strategy via this table; the codes are stable across
    * releases. */
  final val KeyPathLong: Long         = 0L
  final val KeyPathPacked: Long       = 1L
  final val KeyPathObject: Long       = 2L
  final val KeyPathSingleObject: Long = 3L

  /** Name array parallel to the Idx* constants above. Length is asserted to
    * equal `highest Idx<Name> + 1` in `operator_counters_test.scala` so a
    * later counter add can't silently leave a gap. */
  val IdxCounterNames: Array[String] = Array(
    "groupCount",
    "hashMapPeakSize",
    "keyCodecPath",
    "mergeNanos",
    "partialAggregateNanos",
    "spillEvents",
    "bytesSpilled",
    "spillRunsWritten",
    "spillRunsRead",
    "serdeWriteNanos",
    "serdeReadNanos",
    "mergeFromSpillNanos",
    "peakInMemoryBytes")
}

// ---------------------------------------------------------------------------
// Per-aggregate state. Designed for partial + merge: each partition builds its own
// states; merge() combines them; finish() returns the final value.
//
// A state reads its arguments' values off vectors the caller evaluated
// (`updateAt(argVecs, row)` and the batch forms over it): `HashAggregateExec`
// evaluates each aggregate's args once a batch (`Expr.evalVec`), and
// `WindowExec` at the one row a frame takes (`RowArgs`), into vectors of one
// row. No per-row Expr.eval dispatch in the state, no boxing for primitive
// types.
// ---------------------------------------------------------------------------

sealed trait AggState {
  /** Pre-evaluated-args fast path. `argVecs(i)` is the vector for the i-th
    * arg of this state's underlying [[AggExpr]]; the caller populates it
    * once per batch via [[Expr.evalVec]]. The state reads typed primitives
    * directly from the vector. */
  def updateAt(argVecs: Array[ColumnVector], row: Int): Unit

  /** Whole-batch update over pre-evaluated args. Default loops per-row.
    * Primitive states override for a tight loop over a typed vector. */
  def updateBatchAt(argVecs: Array[ColumnVector], n: Int): Unit = {
    var r = 0
    while (r < n) { updateAt(argVecs, r); r += 1 }
  }

  /** A GROUP BY's update of one aggregate over a batch: row `r` of the first
    * `n` goes to its group's state for this aggregate, `rows(r)(a)`, every
    * one of this state's class (this state is one of them). The default is
    * [[updateAt]] a row at a time. The primitive states override it to read
    * the argument's vector through one type dispatch a batch, and not to ask
    * a row whether it is NULL when the vector has no NULLs. A state sees its
    * rows in the order it would row by row, so its answer is the same. */
  def updateRows(rows: Array[Array[AggState]], a: Int, argVecs: Array[ColumnVector], n: Int): Unit = {
    var r = 0
    while (r < n) { rows(r)(a).updateAt(argVecs, r); r += 1 }
  }

  def merge(other: AggState): Unit
  def finish(): Any

  /** Whether this state has taken no value: no row for a `COUNT(*)`, no
    * TRUE for a `COUNT_IF`, no non-NULL value for any other. A merge into
    * such a state is one [[AggMerges]] counts apart. */
  def holdsNone: Boolean

  /** Write this state's internal accumulator fields to `out`. Used by
    * [[AggStateSerde]] when an operator spills a partial map to disk. The
    * default throws — only states the plan promises to support
    * (Count, Sum, Avg, Min, Max, CountIf, Moment, Covar, Corr) override.
    * `CountDistinctState` and `DistinctState` deliberately do not — a
    * `HashSet[Any]` has no typed-schema round-trip.
    *
    * The on-disk encoding is opaque to the operator — `writeSelf` /
    * `readSelf` are paired by type, never by external schema. Operators
    * may store the resulting bytes in any container (a Binary parquet
    * column, an inline buffer, etc). */
  private[exec] def writeSelf(out: DataOutput): Unit =
    throw new UnsupportedOperationException(s"${getClass.getSimpleName} cannot be spilled in v1")

  /** Mutate this state in place by reading fields written by [[writeSelf]].
    * Caller is responsible for constructing the right state subtype first
    * (typically via `AggState.init(agg)`) before invoking `readSelf`. */
  private[exec] def readSelf(in: DataInput): Unit =
    throw new UnsupportedOperationException(s"${getClass.getSimpleName} cannot be spilled in v1")
}

/** How many merges of each aggregate state's class this JVM made while
  * [[counting]]: into a state that held no value ([[AggState.holdsNone]]) of
  * one that did, and of two that did. Read only by tests, whose guard holds
  * that a corpus merges every aggregate both ways (plans/testing/29, W4), so
  * that a check of states that merge compares merged states: the one into
  * an empty state is the branch a merge most often gets wrong (a COVAR's and
  * a CORR's took the other's mean and count whole). Every merge
  * [[HashAggregateExec]] makes, of the partitions' partial maps and of the
  * runs a spill folds back, goes through [[merge]] while [[counting]]. A
  * merge is a group's, not a batch's as `Kernels` counts: counted always, they
  * cost a GROUP BY of a million groups over eight files 13% of its time, so
  * they are counted only while a test turns [[counting]] on, and otherwise
  * cost one read of it a map or a run merged. */
object AggMerges {

  /** Whether [[merge]] counts: off, but while a test that reads the counts
    * runs. */
  @volatile var counting: Boolean = false

  private val byName = new java.util.concurrent.ConcurrentHashMap[String, Array[java.util.concurrent.atomic.LongAdder]]()

  private val byClass = new ClassValue[Array[java.util.concurrent.atomic.LongAdder]] {
    override protected def computeValue(c: Class[_]): Array[java.util.concurrent.atomic.LongAdder] =
      byName.computeIfAbsent(c.getSimpleName, _ => Array.fill(2)(new java.util.concurrent.atomic.LongAdder))
  }

  /** `from` merged into `into`, and counted: a merge site calls it while
    * [[counting]], read once a map or a run it merges, and merges directly
    * otherwise. */
  def merge(into: AggState, from: AggState): Unit = {
    if (!from.holdsNone) byClass.get(into.getClass)(if (into.holdsNone) 0 else 1).increment()
    into.merge(from)
  }

  /** The merges each state's class made in this JVM so far, by the class's
    * simple name: into a state that held none, and of two that held values. */
  def snapshot(): Map[String, (Long, Long)] = {
    val out = Map.newBuilder[String, (Long, Long)]
    byName.forEach((name, counts) => out += name -> ((counts(0).sum, counts(1).sum)))
    out.result()
  }
}

object AggState {
  def init(agg: AggExpr): AggState = agg match {
    case _: AggExprCountStar => new CountStarState()
    case AggExprCount(_, false) => new CountState()
    case AggExprCount(child, true) => new CountDistinctState(child.dataType)
    case d: AggExprDistinct => new DistinctState(d.inner)
    case s: AggExprSum => SumState.init(s)
    case a: AggExprAvg => a.resultType match {
      case d: DataType.DecimalType => new DecimalAvgState(d)
      case _ if DataType.isIntegral(a.child.dataType) => new IntegerAvgState()
      case _ => new AvgState()
    }
    case m: AggExprMin => new MinMaxState(min = true, m.resultType)
    case m: AggExprMax => new MinMaxState(min = false, m.resultType)
    case _: AggExprCountIf => new CountIfState()
    case s: AggExprStddev => new MomentState(sample = s.sample, stddev = true)
    case v: AggExprVariance => new MomentState(sample = v.sample, stddev = false)
    case c: AggExprCovar => new CovarState(sample = c.sample)
    case _: AggExprCorr => new CorrState()
  }

  /** Read a numeric cell as a Double with the vector-type dispatch in one
    * place. Shared by the bivariate states (Covar / Corr), whose two-arg
    * update can't hoist the match out of the row loop the way the
    * single-arg states do. */
  private[exec] def readNumericAsDouble(c: ColumnVector, r: Int): Double = c match {
    case dv: DoubleVector => dv.values(r)
    case fv: FloatVector => fv.values(r).toDouble
    case lv: LongVector => lv.values(r).toDouble
    case iv: IntVector => iv.values(r).toDouble
    case other => other.getBoxed(r).asInstanceOf[Number].doubleValue
  }
}

final class CountStarState extends AggState {
  private var c: Long = 0L
  def updateAt(argVecs: Array[ColumnVector], r: Int): Unit = { c += 1 }
  override def updateBatchAt(argVecs: Array[ColumnVector], n: Int): Unit = { c += n }
  override def updateRows(rows: Array[Array[AggState]], a: Int, argVecs: Array[ColumnVector], n: Int): Unit = {
    var r = 0
    while (r < n) { rows(r)(a).asInstanceOf[CountStarState].c += 1; r += 1 }
  }
  def holdsNone: Boolean = c == 0L
  def merge(o: AggState): Unit = c += o.asInstanceOf[CountStarState].c
  def finish(): Any = c

  override private[exec] def writeSelf(out: DataOutput): Unit = out.writeLong(c)
  override private[exec] def readSelf(in: DataInput): Unit = { c = in.readLong() }
}

final class CountState extends AggState {
  private var c: Long = 0L
  def updateAt(argVecs: Array[ColumnVector], r: Int): Unit = {
    if (!argVecs(0).isNull(r)) c += 1
  }
  override def updateBatchAt(argVecs: Array[ColumnVector], n: Int): Unit = {
    val vec = argVecs(0)
    if (ColumnVector.noNullBits(vec)) c += n
    else {
      var r = 0
      while (r < n) { if (!vec.isNull(r)) c += 1; r += 1 }
    }
  }
  override def updateRows(rows: Array[Array[AggState]], a: Int, argVecs: Array[ColumnVector], n: Int): Unit = {
    val vec = argVecs(0)
    var r = 0
    if (ColumnVector.noNullBits(vec)) while (r < n) { rows(r)(a).asInstanceOf[CountState].c += 1; r += 1 }
    else while (r < n) { if (!vec.isNull(r)) rows(r)(a).asInstanceOf[CountState].c += 1; r += 1 }
  }
  def holdsNone: Boolean = c == 0L
  def merge(o: AggState): Unit = c += o.asInstanceOf[CountState].c
  def finish(): Any = c

  override private[exec] def writeSelf(out: DataOutput): Unit = out.writeLong(c)
  override private[exec] def readSelf(in: DataInput): Unit = { c = in.readLong() }
}

/** The element a DISTINCT set holds for a value of type `t`: one whose
  * `equals` and `hashCode` agree with GROUP BY's [[KeyCodec]]. A byte array
  * compares by content inside a [[BytesKey]], and a decimal is its
  * [[KeyCodec.decimalKey]]; every other boxed value already agrees. */
private[exec] object DistinctElement {
  def of(v: Any, t: DataType): Any = v match {
    case a: Array[Byte] => new BytesKey(a)
    case d: java.math.BigDecimal =>
      t match {
        case DataType.DecimalType(_, scale) => KeyCodec.decimalKey(d, scale)
        case _ => d.stripTrailingZeros
      }
    case f @ (_: java.lang.Double | _: java.lang.Float) => KeyCodec.floatKeyValue(f.asInstanceOf[AnyRef])
    case other => other
  }

  /** The value an element stands for. */
  def value(e: Any): Any = e match {
    case k: BytesKey => k.bytes
    case other => other
  }
}

/** The strings a DISTINCT set took last, by hash: a parquet row group's rows
  * share its dictionary's instances, so a string the set already holds is
  * mostly found here by identity, without hashing into the set. Only for a
  * state that takes whole batches (no GROUP BY: one state a partition). */
private[exec] final class SeenStrings {
  private val slots = new Array[String](SeenStrings.Slots)

  /** Add each non-NULL string of the first `n` of `vals` to `set`, skipping
    * the ones this very instance was added for last time it was seen. */
  def addAll(vals: Array[String], n: Int, set: util.HashSet[Any]): Unit = {
    var r = 0
    while (r < n) {
      val s = vals(r)
      if (s != null) {
        val slot = s.hashCode & (SeenStrings.Slots - 1)
        if (slots(slot) ne s) {
          set.add(s)
          slots(slot) = s
        }
      }
      r += 1
    }
  }
}

private[exec] object SeenStrings {
  val Slots: Int = 1 << 14
}

final class CountDistinctState(t: DataType) extends AggState {
  private val set = new util.HashSet[Any]()
  private var seen: SeenStrings = null
  def updateAt(argVecs: Array[ColumnVector], r: Int): Unit = {
    val vec = argVecs(0)
    if (!vec.isNull(r)) set.add(DistinctElement.of(vec.getBoxed(r), t))
  }
  override def updateBatchAt(argVecs: Array[ColumnVector], n: Int): Unit = argVecs(0) match {
    case v: StringVector =>
      if (seen == null) seen = new SeenStrings
      seen.addAll(v.values, n, set)
    case _ => super.updateBatchAt(argVecs, n)
  }
  def holdsNone: Boolean = set.isEmpty
  def merge(o: AggState): Unit = set.addAll(o.asInstanceOf[CountDistinctState].set)
  def finish(): Any = set.size.toLong
}

/** `AGG(DISTINCT x)` for an aggregate other than COUNT: the distinct non-NULL
  * values seen, under the same `equals` as [[CountDistinctState]] so the two
  * agree on what DISTINCT means, replayed into the inner aggregate's own state
  * at `finish`. The replay runs in `Ops.cmp` order, so a DOUBLE sum does not
  * depend on the order values arrived or partials merged in. Like
  * `CountDistinctState` it holds every distinct value in heap and has no spill
  * encoding, so an aggregate carrying one runs on the in-memory path. */
final class DistinctState(inner: AggExpr) extends AggState {
  private val t: DataType = inner.args.head.dataType
  private val set = new util.HashSet[Any]()
  private var seen: SeenStrings = null
  def updateAt(argVecs: Array[ColumnVector], r: Int): Unit = {
    val vec = argVecs(0)
    if (!vec.isNull(r)) set.add(DistinctElement.of(vec.getBoxed(r), t))
  }
  override def updateBatchAt(argVecs: Array[ColumnVector], n: Int): Unit = argVecs(0) match {
    case v: StringVector =>
      if (seen == null) seen = new SeenStrings
      seen.addAll(v.values, n, set)
    case _ => super.updateBatchAt(argVecs, n)
  }
  def holdsNone: Boolean = set.isEmpty
  def merge(o: AggState): Unit = set.addAll(o.asInstanceOf[DistinctState].set)
  def finish(): Any = {
    val values: Array[AnyRef] = set.toArray.map(e => DistinctElement.value(e).asInstanceOf[AnyRef])
    java.util.Arrays.sort(values, (a: AnyRef, b: AnyRef) => Ops.cmp(a, b))
    val n = values.length
    val batch = new ColumnarBatch(Schema(Vector(Field("v", inner.args.head.dataType))), math.max(1, n))
    var i = 0
    while (i < n) { batch.column(0).setBoxed(i, values(i)); i += 1 }
    batch.setNumRows(n)
    val state = AggState.init(inner)
    state.updateBatchAt(Array(batch.column(0)), n)
    state.finish()
  }
}

final class CountIfState extends AggState {
  private var c: Long = 0L
  def updateAt(argVecs: Array[ColumnVector], r: Int): Unit = {
    argVecs(0) match {
      case bv: BooleanVector =>
        if (!bv.isNull(r) && bv.values(r)) c += 1
      case other =>
        if (!other.isNull(r) && other.getBoxed(r).asInstanceOf[Boolean]) c += 1
    }
  }
  override def updateBatchAt(argVecs: Array[ColumnVector], n: Int): Unit = {
    argVecs(0) match {
      case bv: BooleanVector =>
        var r = 0
        while (r < n) { if (!bv.isNull(r) && bv.values(r)) c += 1; r += 1 }
      case other =>
        var r = 0
        while (r < n) {
          if (!other.isNull(r) && other.getBoxed(r).asInstanceOf[Boolean]) c += 1
          r += 1
        }
    }
  }
  override def updateRows(rows: Array[Array[AggState]], a: Int, argVecs: Array[ColumnVector], n: Int): Unit =
    argVecs(0) match {
      case bv: BooleanVector =>
        val vals = bv.values
        val none = bv.nulls.isEmpty
        var r = 0
        if (bv.nulls.isEmpty) while (r < n) { if (vals(r)) rows(r)(a).asInstanceOf[CountIfState].c += 1; r += 1 }
        else while (r < n) { if (vals(r) && (none || !bv.nulls.get(r))) rows(r)(a).asInstanceOf[CountIfState].c += 1; r += 1 }
      case _ => super.updateRows(rows, a, argVecs, n)
    }
  def holdsNone: Boolean = c == 0L
  def merge(o: AggState): Unit = c += o.asInstanceOf[CountIfState].c
  def finish(): Any = c

  override private[exec] def writeSelf(out: DataOutput): Unit = out.writeLong(c)
  override private[exec] def readSelf(in: DataInput): Unit = { c = in.readLong() }
}

sealed trait SumState extends AggState
object SumState {
  def init(agg: AggExprSum): SumState = agg.resultType match {
    case DataType.LongType => new LongSumState()
    case d: DataType.DecimalType => new DecimalSumState(d)
    case _ => new DoubleSumState()
  }
}
/** A running sum of INTs or BIGINTs, exact: 128 bits, the two's complement
  * `hi`:`lo`, which no number of rows can overflow. */
private[exec] final class ExactLongSum {
  var lo: Long = 0L
  var hi: Long = 0L

  /** Add the 128-bit `aHi`:`aLo`: the low words as unsigned 64-bit numbers,
    * their carry into the high words. */
  def add(aHi: Long, aLo: Long): Unit = {
    val s = lo + aLo
    hi += aHi + (if (java.lang.Long.compareUnsigned(s, lo) < 0) 1L else 0L)
    lo = s
  }
  /** Add `v`, sign-extended to 128 bits. */
  def add(v: Long): Unit = add(v >> 63, v)

  /** Whether the sum is a BIGINT's value, `lo`. */
  def fitsLong: Boolean = hi == (lo >> 63)

  def toBigInteger: java.math.BigInteger =
    java.math.BigInteger.valueOf(hi).shiftLeft(64).add(new java.math.BigInteger(java.lang.Long.toUnsignedString(lo)))

  def write(out: DataOutput): Unit = { out.writeLong(lo); out.writeLong(hi) }
  def read(in: DataInput): Unit = { lo = in.readLong(); hi = in.readLong() }
}

/** `SUM` of INTs or BIGINTs, exact ([[ExactLongSum]]), so whether the answer
  * fits its BIGINT is decided once, from the true sum, at [[finish]]: an
  * error there is the SUM's, never a partial sum's that the row order, the
  * partitions or a spill happened to reach first (`MAX + 1 - 1` in one order
  * and `MAX - 1 + 1` in another). */
final class LongSumState extends SumState {
  private val sum = new ExactLongSum
  private var sawAny: Boolean = false

  private def add(v: Long): Unit = sum.add(v)

  def updateAt(argVecs: Array[ColumnVector], r: Int): Unit = argVecs(0) match {
    case lv: LongVector =>
      if (!lv.isNull(r)) { add(lv.values(r)); sawAny = true }
    case iv: IntVector =>
      if (!iv.isNull(r)) { add(iv.values(r).toLong); sawAny = true }
    case other =>
      if (!other.isNull(r)) {
        add(other.getBoxed(r).asInstanceOf[Number].longValue)
        sawAny = true
      }
  }
  override def updateBatchAt(argVecs: Array[ColumnVector], n: Int): Unit = argVecs(0) match {
    case lv: LongVector =>
      val none = lv.nulls.isEmpty
      var r = 0
      while (r < n) {
        if (none || !lv.nulls.get(r)) { add(lv.values(r)); sawAny = true }
        r += 1
      }
    case iv: IntVector =>
      val none = iv.nulls.isEmpty
      var r = 0
      while (r < n) {
        if (none || !iv.nulls.get(r)) { add(iv.values(r).toLong); sawAny = true }
        r += 1
      }
    case other =>
      var r = 0
      while (r < n) {
        if (!other.isNull(r)) {
          add(other.getBoxed(r).asInstanceOf[Number].longValue)
          sawAny = true
        }
        r += 1
      }
  }
  override def updateRows(rows: Array[Array[AggState]], a: Int, argVecs: Array[ColumnVector], n: Int): Unit =
    argVecs(0) match {
      case lv: LongVector =>
        val vals = lv.values
        val none = lv.nulls.isEmpty
        var r = 0
        while (r < n) {
          if (none || !lv.nulls.get(r)) { val s = rows(r)(a).asInstanceOf[LongSumState]; s.add(vals(r)); s.sawAny = true }
          r += 1
        }
      case iv: IntVector =>
        val vals = iv.values
        val none = iv.nulls.isEmpty
        var r = 0
        while (r < n) {
          if (none || !iv.nulls.get(r)) { val s = rows(r)(a).asInstanceOf[LongSumState]; s.add(vals(r).toLong); s.sawAny = true }
          r += 1
        }
      case _ => super.updateRows(rows, a, argVecs, n)
    }
  def holdsNone: Boolean = !sawAny
  def merge(o: AggState): Unit = {
    val that = o.asInstanceOf[LongSumState]
    sum.add(that.sum.hi, that.sum.lo)
    sawAny = sawAny || that.sawAny
  }
  def finish(): Any =
    if (!sawAny) null
    else if (sum.fitsLong) sum.lo
    else Integers.sumFits(sum.toBigInteger)

  override private[exec] def writeSelf(out: DataOutput): Unit = {
    out.writeBoolean(sawAny); sum.write(out)
  }
  override private[exec] def readSelf(in: DataInput): Unit = {
    sawAny = in.readBoolean(); sum.read(in)
  }
}
final class DoubleSumState extends SumState {
  private var sum: Double = 0.0
  private var sawAny: Boolean = false
  def updateAt(argVecs: Array[ColumnVector], r: Int): Unit = argVecs(0) match {
    case dv: DoubleVector =>
      if (!dv.isNull(r)) { sum += dv.values(r); sawAny = true }
    case fv: FloatVector =>
      if (!fv.isNull(r)) { sum += fv.values(r).toDouble; sawAny = true }
    case lv: LongVector =>
      if (!lv.isNull(r)) { sum += lv.values(r).toDouble; sawAny = true }
    case iv: IntVector =>
      if (!iv.isNull(r)) { sum += iv.values(r).toDouble; sawAny = true }
    case other =>
      if (!other.isNull(r)) {
        sum += other.getBoxed(r).asInstanceOf[Number].doubleValue
        sawAny = true
      }
  }
  override def updateBatchAt(argVecs: Array[ColumnVector], n: Int): Unit = argVecs(0) match {
    case dv: DoubleVector =>
      val none = dv.nulls.isEmpty
      var r = 0
      while (r < n) {
        if (none || !dv.nulls.get(r)) { sum += dv.values(r); sawAny = true }
        r += 1
      }
    case fv: FloatVector =>
      val none = fv.nulls.isEmpty
      var r = 0
      while (r < n) {
        if (none || !fv.nulls.get(r)) { sum += fv.values(r).toDouble; sawAny = true }
        r += 1
      }
    case lv: LongVector =>
      val none = lv.nulls.isEmpty
      var r = 0
      while (r < n) {
        if (none || !lv.nulls.get(r)) { sum += lv.values(r).toDouble; sawAny = true }
        r += 1
      }
    case iv: IntVector =>
      val none = iv.nulls.isEmpty
      var r = 0
      while (r < n) {
        if (none || !iv.nulls.get(r)) { sum += iv.values(r).toDouble; sawAny = true }
        r += 1
      }
    case other =>
      var r = 0
      while (r < n) {
        if (!other.isNull(r)) {
          sum += other.getBoxed(r).asInstanceOf[Number].doubleValue
          sawAny = true
        }
        r += 1
      }
  }
  override def updateRows(rows: Array[Array[AggState]], a: Int, argVecs: Array[ColumnVector], n: Int): Unit =
    argVecs(0) match {
      case dv: DoubleVector =>
        val vals = dv.values
        val none = dv.nulls.isEmpty
        var r = 0
        while (r < n) {
          if (none || !dv.nulls.get(r)) { val s = rows(r)(a).asInstanceOf[DoubleSumState]; s.sum += vals(r); s.sawAny = true }
          r += 1
        }
      case fv: FloatVector =>
        val vals = fv.values
        val none = fv.nulls.isEmpty
        var r = 0
        while (r < n) {
          if (none || !fv.nulls.get(r)) { val s = rows(r)(a).asInstanceOf[DoubleSumState]; s.sum += vals(r).toDouble; s.sawAny = true }
          r += 1
        }
      case _ => super.updateRows(rows, a, argVecs, n)
    }
  def holdsNone: Boolean = !sawAny
  def merge(o: AggState): Unit = {
    val that = o.asInstanceOf[DoubleSumState]
    sum += that.sum
    sawAny = sawAny || that.sawAny
  }
  def finish(): Any = if (sawAny) sum else null

  override private[exec] def writeSelf(out: DataOutput): Unit = {
    out.writeBoolean(sawAny); out.writeDouble(sum)
  }
  override private[exec] def readSelf(in: DataInput): Unit = {
    sawAny = in.readBoolean(); sum = in.readDouble()
  }
}

/** `SUM` of a DECIMAL, exact: partial sums add as `BigDecimal`s, which do
  * not round, so the answer is the same in whatever order rows arrive and
  * partials merge, spilled or not. It is fitted to `resultType` once, at the
  * end. */
final class DecimalSumState(resultType: DataType.DecimalType) extends SumState {
  /** NULL until a value arrives. */
  private var sum: java.math.BigDecimal = null

  private def add(v: Any): Unit = {
    val d = Casts.toDecimal(v.asInstanceOf[Number])
    sum = if (sum == null) d else sum.add(d)
  }
  def updateAt(argVecs: Array[ColumnVector], r: Int): Unit = {
    val vec = argVecs(0)
    if (!vec.isNull(r)) add(vec.getBoxed(r))
  }
  override def updateBatchAt(argVecs: Array[ColumnVector], n: Int): Unit = {
    val vec = argVecs(0)
    var r = 0
    while (r < n) { if (!vec.isNull(r)) add(vec.getBoxed(r)); r += 1 }
  }
  def holdsNone: Boolean = sum == null
  def merge(o: AggState): Unit = {
    val that = o.asInstanceOf[DecimalSumState]
    if (that.sum != null) add(that.sum)
  }
  def finish(): Any = if (sum == null) null else Decimals.fit(sum, resultType)

  override private[exec] def writeSelf(out: DataOutput): Unit = AggStateSerde.writeDecimal(out, sum)
  override private[exec] def readSelf(in: DataInput): Unit = { sum = AggStateSerde.readDecimal(in) }
}

/** `AVG` of a DECIMAL: the exact sum and the count, divided once at the end
  * and rounded half up to `resultType`'s scale, so like [[DecimalSumState]]
  * the answer does not depend on row order, merge order or spill. */
final class DecimalAvgState(resultType: DataType.DecimalType) extends AggState {
  private var sum: java.math.BigDecimal = java.math.BigDecimal.ZERO
  private var count: Long = 0L

  private def add(v: Any): Unit = {
    sum = sum.add(Casts.toDecimal(v.asInstanceOf[Number]))
    count += 1
  }
  def updateAt(argVecs: Array[ColumnVector], r: Int): Unit = {
    val vec = argVecs(0)
    if (!vec.isNull(r)) add(vec.getBoxed(r))
  }
  override def updateBatchAt(argVecs: Array[ColumnVector], n: Int): Unit = {
    val vec = argVecs(0)
    var r = 0
    while (r < n) { if (!vec.isNull(r)) add(vec.getBoxed(r)); r += 1 }
  }
  def holdsNone: Boolean = count == 0L
  def merge(o: AggState): Unit = {
    val that = o.asInstanceOf[DecimalAvgState]
    sum = sum.add(that.sum)
    count += that.count
  }
  def finish(): Any =
    if (count == 0L) null
    else Decimals.fit(
      sum.divide(java.math.BigDecimal.valueOf(count), resultType.scale, java.math.RoundingMode.HALF_UP), resultType)

  override private[exec] def writeSelf(out: DataOutput): Unit = {
    out.writeLong(count); AggStateSerde.writeDecimal(out, sum)
  }
  override private[exec] def readSelf(in: DataInput): Unit = {
    count = in.readLong(); sum = AggStateSerde.readDecimal(in)
  }
}

/** `AVG` of INTs or BIGINTs: the exact sum ([[ExactLongSum]]) and the count,
  * divided once at the end to the DOUBLE nearest the mean, so the answer does
  * not depend on row order, partitions or spill. Summed as doubles, a BIGINT
  * past 2^53 lost its low digits differently in each order: the mean of
  * 2^53 and four 1s was 1.8014398509481985E15 over one partition and
  * 1.8014398509481988E15 over two. */
final class IntegerAvgState extends AggState {
  private val sum = new ExactLongSum
  private var count: Long = 0L

  private def add(v: Long): Unit = { sum.add(v); count += 1 }
  def updateAt(argVecs: Array[ColumnVector], r: Int): Unit = argVecs(0) match {
    case lv: LongVector => if (!lv.isNull(r)) add(lv.values(r))
    case iv: IntVector => if (!iv.isNull(r)) add(iv.values(r).toLong)
    case other => if (!other.isNull(r)) add(other.getBoxed(r).asInstanceOf[Number].longValue)
  }
  override def updateBatchAt(argVecs: Array[ColumnVector], n: Int): Unit = argVecs(0) match {
    case lv: LongVector =>
      var r = 0
      while (r < n) { if (!lv.isNull(r)) add(lv.values(r)); r += 1 }
    case iv: IntVector =>
      var r = 0
      while (r < n) { if (!iv.isNull(r)) add(iv.values(r).toLong); r += 1 }
    case other =>
      var r = 0
      while (r < n) { if (!other.isNull(r)) add(other.getBoxed(r).asInstanceOf[Number].longValue); r += 1 }
  }
  override def updateRows(rows: Array[Array[AggState]], a: Int, argVecs: Array[ColumnVector], n: Int): Unit =
    argVecs(0) match {
      case lv: LongVector =>
        val vals = lv.values
        val none = lv.nulls.isEmpty
        var r = 0
        while (r < n) { if (none || !lv.nulls.get(r)) rows(r)(a).asInstanceOf[IntegerAvgState].add(vals(r)); r += 1 }
      case iv: IntVector =>
        val vals = iv.values
        val none = iv.nulls.isEmpty
        var r = 0
        while (r < n) { if (none || !iv.nulls.get(r)) rows(r)(a).asInstanceOf[IntegerAvgState].add(vals(r).toLong); r += 1 }
      case _ => super.updateRows(rows, a, argVecs, n)
    }
  def holdsNone: Boolean = count == 0L
  def merge(o: AggState): Unit = {
    val that = o.asInstanceOf[IntegerAvgState]
    sum.add(that.sum.hi, that.sum.lo)
    count += that.count
  }
  /** A sum a double holds exactly, divided by a count it holds, is one
    * correctly rounded division; a larger one is divided as a decimal. */
  def finish(): Any =
    if (count == 0L) null
    else if (sum.fitsLong && sum.lo >= -(1L << 53) && sum.lo <= (1L << 53)) sum.lo.toDouble / count.toDouble
    else new java.math.BigDecimal(sum.toBigInteger)
      .divide(java.math.BigDecimal.valueOf(count), java.math.MathContext.DECIMAL128).doubleValue

  override private[exec] def writeSelf(out: DataOutput): Unit = {
    out.writeLong(count); sum.write(out)
  }
  override private[exec] def readSelf(in: DataInput): Unit = {
    count = in.readLong(); sum.read(in)
  }
}

/** `AVG` of FLOATs or DOUBLEs, summed as a DOUBLE. */
final class AvgState extends AggState {
  private var sum: Double = 0.0
  private var count: Long = 0L
  def updateAt(argVecs: Array[ColumnVector], r: Int): Unit = argVecs(0) match {
    case dv: DoubleVector =>
      if (!dv.isNull(r)) { sum += dv.values(r); count += 1 }
    case fv: FloatVector =>
      if (!fv.isNull(r)) { sum += fv.values(r).toDouble; count += 1 }
    case lv: LongVector =>
      if (!lv.isNull(r)) { sum += lv.values(r).toDouble; count += 1 }
    case iv: IntVector =>
      if (!iv.isNull(r)) { sum += iv.values(r).toDouble; count += 1 }
    case other =>
      if (!other.isNull(r)) {
        sum += other.getBoxed(r).asInstanceOf[Number].doubleValue
        count += 1
      }
  }
  override def updateBatchAt(argVecs: Array[ColumnVector], n: Int): Unit = argVecs(0) match {
    case dv: DoubleVector =>
      val none = dv.nulls.isEmpty
      var r = 0
      while (r < n) {
        if (none || !dv.nulls.get(r)) { sum += dv.values(r); count += 1 }
        r += 1
      }
    case fv: FloatVector =>
      val none = fv.nulls.isEmpty
      var r = 0
      while (r < n) {
        if (none || !fv.nulls.get(r)) { sum += fv.values(r).toDouble; count += 1 }
        r += 1
      }
    case lv: LongVector =>
      val none = lv.nulls.isEmpty
      var r = 0
      while (r < n) {
        if (none || !lv.nulls.get(r)) { sum += lv.values(r).toDouble; count += 1 }
        r += 1
      }
    case iv: IntVector =>
      val none = iv.nulls.isEmpty
      var r = 0
      while (r < n) {
        if (none || !iv.nulls.get(r)) { sum += iv.values(r).toDouble; count += 1 }
        r += 1
      }
    case other =>
      var r = 0
      while (r < n) {
        if (!other.isNull(r)) {
          sum += other.getBoxed(r).asInstanceOf[Number].doubleValue
          count += 1
        }
        r += 1
      }
  }
  override def updateRows(rows: Array[Array[AggState]], a: Int, argVecs: Array[ColumnVector], n: Int): Unit =
    argVecs(0) match {
      case dv: DoubleVector =>
        val vals = dv.values
        val none = dv.nulls.isEmpty
        var r = 0
        while (r < n) {
          if (none || !dv.nulls.get(r)) { val s = rows(r)(a).asInstanceOf[AvgState]; s.sum += vals(r); s.count += 1 }
          r += 1
        }
      case fv: FloatVector =>
        val vals = fv.values
        val none = fv.nulls.isEmpty
        var r = 0
        while (r < n) {
          if (none || !fv.nulls.get(r)) { val s = rows(r)(a).asInstanceOf[AvgState]; s.sum += vals(r).toDouble; s.count += 1 }
          r += 1
        }
      case lv: LongVector =>
        val vals = lv.values
        val none = lv.nulls.isEmpty
        var r = 0
        while (r < n) {
          if (none || !lv.nulls.get(r)) { val s = rows(r)(a).asInstanceOf[AvgState]; s.sum += vals(r).toDouble; s.count += 1 }
          r += 1
        }
      case iv: IntVector =>
        val vals = iv.values
        val none = iv.nulls.isEmpty
        var r = 0
        while (r < n) {
          if (none || !iv.nulls.get(r)) { val s = rows(r)(a).asInstanceOf[AvgState]; s.sum += vals(r).toDouble; s.count += 1 }
          r += 1
        }
      case _ => super.updateRows(rows, a, argVecs, n)
    }
  def holdsNone: Boolean = count == 0L
  def merge(o: AggState): Unit = {
    val that = o.asInstanceOf[AvgState]
    sum += that.sum
    count += that.count
  }
  def finish(): Any = if (count == 0L) null else sum / count

  override private[exec] def writeSelf(out: DataOutput): Unit = {
    out.writeLong(count); out.writeDouble(sum)
  }
  override private[exec] def readSelf(in: DataInput): Unit = {
    count = in.readLong(); sum = in.readDouble()
  }
}

final class MinMaxState(min: Boolean, dt: DataType) extends AggState {
  // Primitive specialization: track a typed running min/max in unboxed slots
  // to avoid the `java.lang.Long`/`Double`/`Integer` wrapper allocation the
  // older `current: Any` path created on every row that updated the extremum.
  // `currentBoxed` holds the boxed extremum ONLY for reference types
  // (String, Binary, Decimal); for primitives it's null and the primitive
  // slots are the source of truth. Booleans are primitives here: they ride
  // `longCur` as 0/1, which orders them the SQL way (FALSE < TRUE). Every
  // path — update, merge, finish, and the spill format — must agree on which
  // slot a given `dt` uses, or a spilled state restores as NULL.
  //
  // The Float/Double slot advances through `java.lang.Double.compare`, not raw
  // IEEE `<` / `>`. It orders as `Ops.floatCompare` does, NaN above every other
  // value, and more finely in one place: -0.0 below 0.0, which `Ops` calls
  // equal. So of two equal zeros MIN keeps -0.0 and MAX 0.0 whatever order they
  // arrive in, rather than whichever came first, and the answer, equal either
  // way, does not move with row order, partitions or spill. Raw IEEE compares
  // false against NaN in both directions, which made the extremum depend on
  // where the NaN landed, `merge` included. `compare` takes primitive doubles,
  // so unlike `Ops.cmp(a: Any, b: Any)` it keeps these loops allocation-free.
  private var hasValue: Boolean = false
  private var longCur: Long = 0L
  private var doubleCur: Double = 0.0
  private var currentBoxed: Any = null

  /** Take `v` into the long slot. */
  private def offerLong(v: Long): Unit =
    if (!hasValue) { longCur = v; hasValue = true }
    else if ((min && v < longCur) || (!min && v > longCur)) longCur = v

  /** Take `v` into the double slot, in `java.lang.Double.compare`'s order:
    * the one place this state compares two doubles, so every path (a row, a
    * batch, a GROUP BY's rows and a merge) breaks a tie between two zeros
    * alike. */
  private def offerDouble(v: Double): Unit =
    if (!hasValue) { doubleCur = v; hasValue = true }
    else {
      val c = java.lang.Double.compare(v, doubleCur)
      if ((min && c < 0) || (!min && c > 0)) doubleCur = v
    }

  override def updateRows(rows: Array[Array[AggState]], a: Int, argVecs: Array[ColumnVector], n: Int): Unit =
    argVecs(0) match {
      case lv: LongVector =>
        val vals = lv.values
        val none = lv.nulls.isEmpty
        var r = 0
        while (r < n) { if (none || !lv.nulls.get(r)) rows(r)(a).asInstanceOf[MinMaxState].offerLong(vals(r)); r += 1 }
      case iv: IntVector =>
        val vals = iv.values
        val none = iv.nulls.isEmpty
        var r = 0
        while (r < n) { if (none || !iv.nulls.get(r)) rows(r)(a).asInstanceOf[MinMaxState].offerLong(vals(r).toLong); r += 1 }
      case dv: DoubleVector =>
        val vals = dv.values
        val none = dv.nulls.isEmpty
        var r = 0
        while (r < n) { if (none || !dv.nulls.get(r)) rows(r)(a).asInstanceOf[MinMaxState].offerDouble(vals(r)); r += 1 }
      case fv: FloatVector =>
        val vals = fv.values
        val none = fv.nulls.isEmpty
        var r = 0
        while (r < n) { if (none || !fv.nulls.get(r)) rows(r)(a).asInstanceOf[MinMaxState].offerDouble(vals(r).toDouble); r += 1 }
      case tv: TimestampVector =>
        val vals = tv.values
        val none = tv.nulls.isEmpty
        var r = 0
        while (r < n) { if (none || !tv.nulls.get(r)) rows(r)(a).asInstanceOf[MinMaxState].offerLong(vals(r)); r += 1 }
      case dv: DateVector =>
        val vals = dv.values
        val none = dv.nulls.isEmpty
        var r = 0
        while (r < n) { if (none || !dv.nulls.get(r)) rows(r)(a).asInstanceOf[MinMaxState].offerLong(vals(r).toLong); r += 1 }
      case _ => super.updateRows(rows, a, argVecs, n)
    }

  def updateAt(argVecs: Array[ColumnVector], r: Int): Unit = argVecs(0) match {
    case lv: LongVector =>
      if (!lv.isNull(r)) {
        val v = lv.values(r)
        offerLong(v)
      }
    case iv: IntVector =>
      if (!iv.isNull(r)) {
        val v = iv.values(r).toLong
        offerLong(v)
      }
    case dv: DoubleVector =>
      if (!dv.isNull(r)) {
        val v = dv.values(r)
        offerDouble(v)
      }
    case fv: FloatVector =>
      if (!fv.isNull(r)) {
        val v = fv.values(r).toDouble
        offerDouble(v)
      }
    case tv: TimestampVector =>
      if (!tv.isNull(r)) {
        val v = tv.values(r)
        offerLong(v)
      }
    case dv: DateVector =>
      if (!dv.isNull(r)) {
        val v = dv.values(r).toLong
        offerLong(v)
      }
    case bv: BooleanVector =>
      if (!bv.isNull(r)) {
        val v = if (bv.values(r)) 1L else 0L
        offerLong(v)
      }
    case other =>
      if (!other.isNull(r)) {
        val v = other.getBoxed(r)
        if (!hasValue) { currentBoxed = v; hasValue = true }
        else {
          val c = Ops.cmp(v, currentBoxed)
          if ((min && c < 0) || (!min && c > 0)) currentBoxed = v
        }
      }
  }

  override def updateBatchAt(argVecs: Array[ColumnVector], n: Int): Unit = argVecs(0) match {
    case lv: LongVector =>
      val none = lv.nulls.isEmpty
      var r = 0
      while (r < n) {
        if (none || !lv.nulls.get(r)) {
          val v = lv.values(r)
          offerLong(v)
        }
        r += 1
      }
    case iv: IntVector =>
      val none = iv.nulls.isEmpty
      var r = 0
      while (r < n) {
        if (none || !iv.nulls.get(r)) {
          val v = iv.values(r).toLong
          offerLong(v)
        }
        r += 1
      }
    case dv: DoubleVector =>
      val none = dv.nulls.isEmpty
      var r = 0
      while (r < n) {
        if (none || !dv.nulls.get(r)) {
          val v = dv.values(r)
          offerDouble(v)
        }
        r += 1
      }
    case fv: FloatVector =>
      val none = fv.nulls.isEmpty
      var r = 0
      while (r < n) {
        if (none || !fv.nulls.get(r)) {
          val v = fv.values(r).toDouble
          offerDouble(v)
        }
        r += 1
      }
    case tv: TimestampVector =>
      val none = tv.nulls.isEmpty
      var r = 0
      while (r < n) {
        if (none || !tv.nulls.get(r)) {
          val v = tv.values(r)
          offerLong(v)
        }
        r += 1
      }
    case dv: DateVector =>
      val none = dv.nulls.isEmpty
      var r = 0
      while (r < n) {
        if (none || !dv.nulls.get(r)) {
          val v = dv.values(r).toLong
          offerLong(v)
        }
        r += 1
      }
    case bv: BooleanVector =>
      val none = bv.nulls.isEmpty
      var r = 0
      while (r < n) {
        if (none || !bv.nulls.get(r)) {
          val v = if (bv.values(r)) 1L else 0L
          offerLong(v)
        }
        r += 1
      }
    case other =>
      var r = 0
      while (r < n) {
        if (!other.isNull(r)) {
          val v = other.getBoxed(r)
          if (!hasValue) { currentBoxed = v; hasValue = true }
          else {
            val c = Ops.cmp(v, currentBoxed)
            if ((min && c < 0) || (!min && c > 0)) currentBoxed = v
          }
        }
        r += 1
      }
  }

  def holdsNone: Boolean = !hasValue
  def merge(o: AggState): Unit = {
    val that = o.asInstanceOf[MinMaxState]
    if (!that.hasValue) return
    if (!hasValue) {
      hasValue = true
      longCur = that.longCur
      doubleCur = that.doubleCur
      currentBoxed = that.currentBoxed
    } else {
      // Pick the right slot based on the *result type* dt. Primitives
      // carry their value in longCur/doubleCur; reference types use
      // currentBoxed. This keeps merge boxing-free for primitives.
      dt match {
        case DataType.IntType | DataType.LongType | DataType.DateType
           | DataType.TimestampType | DataType.BooleanType =>
          offerLong(that.longCur)
        case DataType.FloatType | DataType.DoubleType =>
          offerDouble(that.doubleCur)
        case _ =>
          val v = that.currentBoxed
          val c = Ops.cmp(v, currentBoxed)
          if ((min && c < 0) || (!min && c > 0)) currentBoxed = v
      }
    }
  }
  def finish(): Any =
    if (!hasValue) null
    else dt match {
      case DataType.IntType => java.lang.Integer.valueOf(longCur.toInt)
      case DataType.LongType => java.lang.Long.valueOf(longCur)
      case DataType.DateType => java.lang.Integer.valueOf(longCur.toInt)
      case DataType.TimestampType => java.lang.Long.valueOf(longCur)
      case DataType.FloatType => java.lang.Float.valueOf(doubleCur.toFloat)
      case DataType.DoubleType => java.lang.Double.valueOf(doubleCur)
      case DataType.BooleanType => java.lang.Boolean.valueOf(longCur != 0L)
      // Equal decimals tie in `Ops.cmp` whatever their scale, so the slot
      // holds whichever spelling arrived first. Spell the answer the way a
      // GROUP BY key of the column reads back, so it does not depend on that.
      case DataType.DecimalType(_, scale) =>
        currentBoxed match {
          case d: java.math.BigDecimal => KeyCodec.decimalKey(d, scale)
          case other => other
        }
      case _ => currentBoxed
    }

  // Spill SerDe. Encoded shape depends on `dt`:
  //   hasValue (boolean) -> if false, that's the whole record.
  //   Otherwise:
  //     - Int/Long/Date/Timestamp/Boolean: longCur (long)
  //     - Float/Double: doubleCur (double)
  //     - reference types (String/Binary/Decimal/Null): nullable boxed
  //       payload — encoded by type.
  override private[exec] def writeSelf(out: DataOutput): Unit = {
    out.writeBoolean(hasValue)
    if (hasValue) dt match {
      case DataType.IntType | DataType.LongType | DataType.DateType
         | DataType.TimestampType | DataType.BooleanType =>
        out.writeLong(longCur)
      case DataType.FloatType | DataType.DoubleType =>
        out.writeDouble(doubleCur)
      case _ => MinMaxState.writeBoxed(out, dt, currentBoxed)
    }
  }
  override private[exec] def readSelf(in: DataInput): Unit = {
    hasValue = in.readBoolean()
    if (hasValue) dt match {
      case DataType.IntType | DataType.LongType | DataType.DateType
         | DataType.TimestampType | DataType.BooleanType =>
        longCur = in.readLong()
      case DataType.FloatType | DataType.DoubleType =>
        doubleCur = in.readDouble()
      case _ => currentBoxed = MinMaxState.readBoxed(in, dt)
    }
  }
}

object MinMaxState {
  /** Reference-type serialization for `currentBoxed`. The boxed value is
    * never `null` once `hasValue == true` — every state class only flips
    * `hasValue` after observing a non-null input — but the serializer is
    * defensive: a one-byte `nonNull` flag precedes each payload. */
  private[exec] def writeBoxed(out: DataOutput, dt: DataType, v: Any): Unit = {
    if (v == null) { out.writeBoolean(false); return }
    out.writeBoolean(true)
    dt match {
      case DataType.StringType =>
        val s = v.asInstanceOf[String]
        val bytes = s.getBytes(java.nio.charset.StandardCharsets.UTF_8)
        out.writeInt(bytes.length); out.write(bytes)
      case DataType.BinaryType =>
        val a = v.asInstanceOf[Array[Byte]]
        out.writeInt(a.length); out.write(a)
      case _: DataType.DecimalType =>
        val bd = v.asInstanceOf[java.math.BigDecimal]
        val unscaled = bd.unscaledValue.toByteArray
        out.writeInt(unscaled.length); out.write(unscaled)
        out.writeInt(bd.scale)
      case DataType.NullType =>
        () // no payload — the type's only inhabitant is null, and we already wrote nonNull=true defensively
      case other =>
        throw new UnsupportedOperationException(
          s"MinMaxState cannot serialize reference-typed value of $other")
    }
  }

  private[exec] def readBoxed(in: DataInput, dt: DataType): Any = {
    if (!in.readBoolean()) return null
    dt match {
      case DataType.StringType =>
        val n = in.readInt()
        val bytes = new Array[Byte](n); in.readFully(bytes)
        new String(bytes, java.nio.charset.StandardCharsets.UTF_8)
      case DataType.BinaryType =>
        val n = in.readInt()
        val a = new Array[Byte](n); in.readFully(a)
        a
      case _: DataType.DecimalType =>
        val n = in.readInt()
        val unscaled = new Array[Byte](n); in.readFully(unscaled)
        val scale = in.readInt()
        new java.math.BigDecimal(new java.math.BigInteger(unscaled), scale)
      case DataType.NullType => null
      case other =>
        throw new UnsupportedOperationException(
          s"MinMaxState cannot deserialize reference-typed value of $other")
    }
  }
}

/** Univariate variance / standard deviation.
  *
  * A FLOAT or DOUBLE argument by Welford's update and Chan's parallel merge:
  * numerically stable, and, as in every engine, its last bit moves with the
  * order the rows arrive in. An INT, BIGINT or DECIMAL argument exactly: its
  * count, sum and sum of squares, an INT's or BIGINT's in longs (a 128-bit
  * sum and a 192-bit sum of squares, so no value overflows them) and a
  * DECIMAL's in `BigDecimal`, the variance `(n * sum(x^2) - sum(x)^2) /
  * (n * (n - 1))` (or `n * n`) worked out once, at the end. No plan, shard,
  * spill or row order changes it: a forced join order fed a UNION's
  * VAR_SAMP of integers its rows in another order, Welford's last bit came
  * out apart, and the UNION's DISTINCT kept both answers. */
final class MomentState(sample: Boolean, stddev: Boolean) extends AggState {
  import MomentState._

  private var n: Long = 0L
  // What the rows were: none yet, or one kind for all, the argument's type.
  private var kind: Int = KindNone
  // KindDouble: Welford's running mean and sum of squared deviations.
  private var mean: Double = 0.0
  private var m2: Double = 0.0
  // KindInteger: the sum as a signed 128-bit number, the sum of squares as an
  // unsigned 192-bit one, a long a word, most significant first.
  private var sumHi: Long = 0L
  private var sumLo: Long = 0L
  private var sq2: Long = 0L
  private var sq1: Long = 0L
  private var sq0: Long = 0L
  // KindDecimal: the sum and the sum of squares.
  private var decSum: java.math.BigDecimal = java.math.BigDecimal.ZERO
  private var decSq: java.math.BigDecimal = java.math.BigDecimal.ZERO

  def updateAt(argVecs: Array[ColumnVector], r: Int): Unit = argVecs(0) match {
    case dv: DoubleVector =>
      if (!dv.isNull(r)) ingest(dv.values(r))
    case fv: FloatVector =>
      if (!fv.isNull(r)) ingest(fv.values(r).toDouble)
    case lv: LongVector =>
      if (!lv.isNull(r)) ingestLong(lv.values(r))
    case iv: IntVector =>
      if (!iv.isNull(r)) ingestLong(iv.values(r).toLong)
    case other =>
      if (!other.isNull(r)) other.getBoxed(r) match {
        case d: java.math.BigDecimal => ingestDecimal(d)
        case x: java.lang.Long => ingestLong(x.longValue)
        case x: java.lang.Integer => ingestLong(x.longValue)
        case x => ingest(x.asInstanceOf[Number].doubleValue)
      }
  }

  private def ingest(x: Double): Unit = {
    kind = KindDouble
    n += 1
    val delta = x - mean
    mean += delta / n
    m2 += delta * (x - mean)
  }

  private def ingestLong(x: Long): Unit = {
    kind = KindInteger
    n += 1
    addToSum(x >> 63, x)
    addToSquares(0L, Math.multiplyHigh(x, x), x * x)
  }

  private def ingestDecimal(x: java.math.BigDecimal): Unit = {
    kind = KindDecimal
    n += 1
    decSum = decSum.add(x)
    decSq = decSq.add(x.multiply(x))
  }

  /** Add the signed 128-bit `(hi, lo)` to the sum. */
  private def addToSum(hi: Long, lo: Long): Unit = {
    val l = sumLo + lo
    sumHi = sumHi + hi + (if (java.lang.Long.compareUnsigned(l, sumLo) < 0) 1L else 0L)
    sumLo = l
  }

  /** Add the unsigned 192-bit `(w2, w1, w0)` to the sum of squares. */
  private def addToSquares(w2: Long, w1: Long, w0: Long): Unit = {
    val a0 = sq0 + w0
    val c0 = if (java.lang.Long.compareUnsigned(a0, sq0) < 0) 1L else 0L
    val b1 = sq1 + w1
    val c1 = if (java.lang.Long.compareUnsigned(b1, sq1) < 0) 1L else 0L
    val a1 = b1 + c0
    val c2 = if (java.lang.Long.compareUnsigned(a1, b1) < 0) 1L else 0L
    sq2 = sq2 + w2 + c1 + c2
    sq1 = a1
    sq0 = a0
  }

  def holdsNone: Boolean = n == 0L
  def merge(o: AggState): Unit = {
    val that = o.asInstanceOf[MomentState]
    if (that.n == 0L) return
    if (n == 0L) {
      kind = that.kind
      n = that.n
      mean = that.mean; m2 = that.m2
      sumHi = that.sumHi; sumLo = that.sumLo
      sq2 = that.sq2; sq1 = that.sq1; sq0 = that.sq0
      decSum = that.decSum; decSq = that.decSq
    } else if (kind != that.kind) {
      throw new IllegalStateException(s"A variance of kind $kind merged with one of kind ${that.kind}")
    } else if (kind == KindDouble) {
      val newN = n + that.n
      val delta = that.mean - mean
      m2 = m2 + that.m2 + delta * delta * n.toDouble * that.n.toDouble / newN.toDouble
      mean = mean + delta * that.n.toDouble / newN.toDouble
      n = newN
    } else if (kind == KindInteger) {
      n += that.n
      addToSum(that.sumHi, that.sumLo)
      addToSquares(that.sq2, that.sq1, that.sq0)
    } else {
      n += that.n
      decSum = decSum.add(that.decSum)
      decSq = decSq.add(that.decSq)
    }
  }

  def finish(): Any = {
    if (n < (if (sample) 2L else 1L)) return null
    val variance = kind match {
      case KindDouble => m2 / (if (sample) n - 1 else n).toDouble
      case KindInteger => exactVariance(new java.math.BigDecimal(signed128(sumHi, sumLo)),
        new java.math.BigDecimal(unsigned192(sq2, sq1, sq0)))
      case _ => exactVariance(decSum, decSq)
    }
    if (stddev) math.sqrt(variance) else variance
  }

  /** `(n * sq - sum^2) / (n * (n - 1))`, or over `n * n` for the population,
    * worked out exactly and then to the double nearest its first 34 digits. */
  private def exactVariance(sum: java.math.BigDecimal, sq: java.math.BigDecimal): Double = {
    val count = java.math.BigDecimal.valueOf(n)
    val numerator = count.multiply(sq).subtract(sum.multiply(sum))
    val denominator = count.multiply(if (sample) java.math.BigDecimal.valueOf(n - 1) else count)
    numerator.divide(denominator, java.math.MathContext.DECIMAL128).doubleValue
  }

  // `sample` / `stddev` flags come from the AggExpr at construction time
  // (AggState.init) and never change — no need to round-trip them.
  override private[exec] def writeSelf(out: DataOutput): Unit = {
    out.writeByte(kind)
    out.writeLong(n)
    kind match {
      case KindDouble => out.writeDouble(mean); out.writeDouble(m2)
      case KindInteger =>
        out.writeLong(sumHi); out.writeLong(sumLo); out.writeLong(sq2); out.writeLong(sq1); out.writeLong(sq0)
      case KindDecimal => AggStateSerde.writeDecimal(out, decSum); AggStateSerde.writeDecimal(out, decSq)
      case _ => ()
    }
  }
  override private[exec] def readSelf(in: DataInput): Unit = {
    kind = in.readByte().toInt
    n = in.readLong()
    kind match {
      case KindDouble => mean = in.readDouble(); m2 = in.readDouble()
      case KindInteger =>
        sumHi = in.readLong(); sumLo = in.readLong(); sq2 = in.readLong(); sq1 = in.readLong(); sq0 = in.readLong()
      case KindDecimal => decSum = AggStateSerde.readDecimal(in); decSq = AggStateSerde.readDecimal(in)
      case _ => ()
    }
  }
}

object MomentState {
  private final val KindNone = 0
  private final val KindDouble = 1
  private final val KindInteger = 2
  private final val KindDecimal = 3

  /** The signed 128-bit number of words `hi`, `lo`. */
  private[exec] def signed128(hi: Long, lo: Long): java.math.BigInteger =
    java.math.BigInteger.valueOf(hi).shiftLeft(64).add(unsigned64(lo))

  /** The unsigned 192-bit number of words `w2`, `w1`, `w0`. */
  private[exec] def unsigned192(w2: Long, w1: Long, w0: Long): java.math.BigInteger =
    unsigned64(w2).shiftLeft(128).add(unsigned64(w1).shiftLeft(64)).add(unsigned64(w0))

  private def unsigned64(w: Long): java.math.BigInteger =
    if (w >= 0) java.math.BigInteger.valueOf(w) else java.math.BigInteger.valueOf(w & Long.MaxValue).setBit(63)
}

/** Bivariate covariance via the parallel Welford / Pébay update. Pairs are
  * skipped when either side is NULL. */
final class CovarState(sample: Boolean) extends AggState {
  protected var n: Long = 0L
  protected var meanX: Double = 0.0
  protected var meanY: Double = 0.0
  protected var cAcc: Double = 0.0
  def updateAt(argVecs: Array[ColumnVector], r: Int): Unit = {
    val vxCol = argVecs(0)
    val vyCol = argVecs(1)
    if (!vxCol.isNull(r) && !vyCol.isNull(r)) {
      val x = AggState.readNumericAsDouble(vxCol, r)
      val y = AggState.readNumericAsDouble(vyCol, r)
      n += 1
      val dx = x - meanX
      meanX += dx / n
      val dy = y - meanY
      meanY += dy / n
      cAcc += dx * (y - meanY)
    }
  }
  def holdsNone: Boolean = n == 0L
  def merge(o: AggState): Unit = {
    val that = o.asInstanceOf[CovarState]
    if (that.n == 0L) return
    if (n == 0L) {
      n = that.n; meanX = that.meanX; meanY = that.meanY; cAcc = that.cAcc
    } else {
      val newN = n + that.n
      val dx = that.meanX - meanX
      val dy = that.meanY - meanY
      cAcc = cAcc + that.cAcc + dx * dy * n.toDouble * that.n.toDouble / newN.toDouble
      meanX = meanX + dx * that.n.toDouble / newN.toDouble
      meanY = meanY + dy * that.n.toDouble / newN.toDouble
      n = newN
    }
  }
  def finish(): Any =
    if (sample) { if (n < 2L) null else cAcc / (n - 1).toDouble }
    else { if (n < 1L) null else cAcc / n.toDouble }

  override private[exec] def writeSelf(out: DataOutput): Unit = {
    out.writeLong(n); out.writeDouble(meanX); out.writeDouble(meanY); out.writeDouble(cAcc)
  }
  override private[exec] def readSelf(in: DataInput): Unit = {
    n = in.readLong(); meanX = in.readDouble(); meanY = in.readDouble(); cAcc = in.readDouble()
  }
}

/** Pearson correlation: tracks the same partial sums as covariance plus
  * second moments for x and y to normalize. */
final class CorrState extends AggState {
  private var n: Long = 0L
  private var meanX: Double = 0.0
  private var meanY: Double = 0.0
  private var m2x: Double = 0.0
  private var m2y: Double = 0.0
  private var cAcc: Double = 0.0
  def updateAt(argVecs: Array[ColumnVector], r: Int): Unit = {
    val vxCol = argVecs(0)
    val vyCol = argVecs(1)
    if (!vxCol.isNull(r) && !vyCol.isNull(r)) {
      val x = AggState.readNumericAsDouble(vxCol, r)
      val y = AggState.readNumericAsDouble(vyCol, r)
      n += 1
      val dx = x - meanX
      val dy = y - meanY
      meanX += dx / n
      meanY += dy / n
      val dx2 = x - meanX
      val dy2 = y - meanY
      m2x += dx * dx2
      m2y += dy * dy2
      cAcc += dx * dy2
    }
  }
  def holdsNone: Boolean = n == 0L
  def merge(o: AggState): Unit = {
    val that = o.asInstanceOf[CorrState]
    if (that.n == 0L) return
    if (n == 0L) {
      n = that.n; meanX = that.meanX; meanY = that.meanY
      m2x = that.m2x; m2y = that.m2y; cAcc = that.cAcc
    } else {
      val newN = n + that.n
      val dx = that.meanX - meanX
      val dy = that.meanY - meanY
      val na = n.toDouble; val nb = that.n.toDouble; val nc = newN.toDouble
      m2x = m2x + that.m2x + dx * dx * na * nb / nc
      m2y = m2y + that.m2y + dy * dy * na * nb / nc
      cAcc = cAcc + that.cAcc + dx * dy * na * nb / nc
      meanX = meanX + dx * nb / nc
      meanY = meanY + dy * nb / nc
      n = newN
    }
  }
  def finish(): Any = {
    if (n < 2L) null
    else {
      val denom = math.sqrt(m2x * m2y)
      if (denom == 0.0) null else cAcc / denom
    }
  }

  override private[exec] def writeSelf(out: DataOutput): Unit = {
    out.writeLong(n)
    out.writeDouble(meanX); out.writeDouble(meanY)
    out.writeDouble(m2x); out.writeDouble(m2y); out.writeDouble(cAcc)
  }
  override private[exec] def readSelf(in: DataInput): Unit = {
    n = in.readLong()
    meanX = in.readDouble(); meanY = in.readDouble()
    m2x = in.readDouble(); m2y = in.readDouble(); cAcc = in.readDouble()
  }
}

// ---------------------------------------------------------------------------
// Spill support. The PartialAgg / PartialAggLong wrappers
// carry both the in-memory tail of a partition's aggregation AND any spill
// files written mid-stream. AggSpiller is the read/write boundary for those
// spill files; the per-file format is one parquet file with
// (groupKey-columns ++ N Binary columns of serialized state).
// ---------------------------------------------------------------------------

private[exec] final case class PartialAgg(
    map: java.util.LinkedHashMap[AnyRef, Array[AggState]],
    spillFiles: Array[Path])

private[exec] final case class PartialAggLong(
    map: LongHashMap[Array[AggState]],
    spillFiles: Array[Path])

private[exec] object AggSpiller {

  /** Spill file schema: N group-key columns + N Binary columns, one per agg.
    * Both key and state columns get positional, collision-free names (`_k0`,
    * `_k1`, ... then `_agg0`, `_agg1`, ...). Renaming the keys matters: two
    * GROUP BY keys that render to the same name (`GROUP BY t0.k, t1.k`) would
    * otherwise emit two parquet columns sharing the path `k`, and parquet's
    * by-name column model reads the second one back as null (see
    * [[com.transformer.core.Spill.positionalSchema]]). The fold path addresses
    * key columns by index `[0, nKeys)` and state columns by `nKeys + a`, so the
    * names are never read back. A key's type goes through
    * [[com.transformer.core.Spill.storedType]], as every spill file's does. */
  def spillSchema(groupKeySchema: Schema, numAggs: Int): Schema = {
    val keyFields = Vector.tabulate(groupKeySchema.length)(i =>
      Field(s"_k$i", Spill.storedType(groupKeySchema.fields(i).dataType)))
    val stateFields = Vector.tabulate(numAggs)(i => Field(s"_agg$i", DataType.BinaryType))
    Schema(keyFields ++ stateFields)
  }

  // ---- Codec map (LinkedHashMap[AnyRef, Array[AggState]]) ------------------

  def writeCodecMap(
      file: Path,
      codec: KeyCodec,
      groupKeySchema: Schema,
      aggs: Array[AggExpr],
      map: java.util.LinkedHashMap[AnyRef, Array[AggState]]): Unit =
    writeCodecMap(file, codec, groupKeySchema, aggs, map, null)

  /** Instrumented variant: timings (when `stats != null`) flow into
    * `stats.writeNanos`. Bytes written are unchanged; only the caller's
    * counters see a difference. */
  def writeCodecMap(
      file: Path,
      codec: KeyCodec,
      groupKeySchema: Schema,
      aggs: Array[AggExpr],
      map: java.util.LinkedHashMap[AnyRef, Array[AggState]],
      stats: AggStateSerde.SerdeStats): Unit = {
    if (map.isEmpty) return
    val outSchema = spillSchema(groupKeySchema, aggs.length)
    val nKeys = groupKeySchema.length
    val nAggs = aggs.length
    val capacity = ColumnarBatch.DefaultCapacity
    val entryIter = map.entrySet().iterator()
    val batchIter = new Iterator[ColumnarBatch] {
      def hasNext: Boolean = entryIter.hasNext
      def next(): ColumnarBatch = {
        val out = new ColumnarBatch(outSchema, capacity)
        var r = 0
        while (r < capacity && entryIter.hasNext) {
          val entry = entryIter.next()
          codec.decode(entry.getKey, out, 0, r)
          val states = entry.getValue
          var a = 0
          while (a < nAggs) {
            val bytes = AggStateSerde.serializeBytes(states(a), stats)
            out.column(nKeys + a).asInstanceOf[BinaryVector].set(r, bytes)
            a += 1
          }
          r += 1
        }
        out.setNumRows(r)
        out
      }
    }
    val _ = ParquetWriter.writeAll(file, outSchema, batchIter)
  }

  /** Fold every spill file's entries into `target`. For each row in each
    * spill file, decode the key via `codec.encodeBoxed` (uniform across the
    * ColRef/computed-key axis since the spill file's key columns are at
    * indices [0, nKeys)) and either merge into an existing entry or insert
    * a freshly-constructed state array. */
  def foldCodecSpillFiles(
      files: Array[Path],
      codec: KeyCodec,
      nKeys: Int,
      aggs: Array[AggExpr],
      target: java.util.LinkedHashMap[AnyRef, Array[AggState]]): Unit =
    foldCodecSpillFiles(files, codec, nKeys, aggs, target, null)

  /** Instrumented variant: deserialize time flows into `stats.readNanos`. */
  def foldCodecSpillFiles(
      files: Array[Path],
      codec: KeyCodec,
      nKeys: Int,
      aggs: Array[AggExpr],
      target: java.util.LinkedHashMap[AnyRef, Array[AggState]],
      stats: AggStateSerde.SerdeStats): Unit = {
    if (files.isEmpty) return
    val nAggs = aggs.length
    val counting = AggMerges.counting
    val keyBuf = new Array[Any](nKeys)
    var f = 0
    while (f < files.length) {
      val reader = ParquetReader.fromPath(files(f).toString)
      var part = 0
      while (part < reader.numPartitions) {
        val batchIt = reader.readPartition(part)
        try while (batchIt.hasNext) {
          val batch = batchIt.next()
          var r = 0
          while (r < batch.numRows) {
            var k = 0
            while (k < nKeys) {
              val col = batch.column(k)
              keyBuf(k) = if (col.isNull(r)) null else col.getBoxed(r)
              k += 1
            }
            val key = codec.encodeBoxed(keyBuf)
            val existing = target.get(key)
            if (existing != null) {
              var a = 0
              while (a < nAggs) {
                val bytes = batch.column(nKeys + a).asInstanceOf[BinaryVector].get(r)
                val incoming = AggStateSerde.deserializeBytes(aggs(a), bytes, stats)
                if (counting) AggMerges.merge(existing(a), incoming) else existing(a).merge(incoming)
                a += 1
              }
            } else {
              val states = new Array[AggState](nAggs)
              var a = 0
              while (a < nAggs) {
                val bytes = batch.column(nKeys + a).asInstanceOf[BinaryVector].get(r)
                states(a) = AggStateSerde.deserializeBytes(aggs(a), bytes, stats)
                a += 1
              }
              target.put(key, states)
            }
            r += 1
          }
        } finally Closing.close(batchIt)
        part += 1
      }
      f += 1
    }
  }

  // ---- Long map (LongHashMap[Array[AggState]]) -----------------------------

  def writeLongMap(
      file: Path,
      keyField: Field,
      aggs: Array[AggExpr],
      map: LongHashMap[Array[AggState]]): Unit =
    writeLongMap(file, keyField, aggs, map, null)

  /** Instrumented variant: serialize time flows into `stats.writeNanos`. */
  def writeLongMap(
      file: Path,
      keyField: Field,
      aggs: Array[AggExpr],
      map: LongHashMap[Array[AggState]],
      stats: AggStateSerde.SerdeStats): Unit = {
    if (map.isEmpty) return
    val outSchema = spillSchema(Schema(Vector(keyField)), aggs.length)
    val nAggs = aggs.length
    val capacity = ColumnarBatch.DefaultCapacity
    val it = map.iterator
    val batchIter = new Iterator[ColumnarBatch] {
      def hasNext: Boolean = it.hasNext
      def next(): ColumnarBatch = {
        val out = new ColumnarBatch(outSchema, capacity)
        val keyCol = out.column(0)
        var r = 0
        while (r < capacity && it.hasNext) {
          val (boxedKey, states) = it.next()
          if (boxedKey == null) keyCol.setNull(r)
          else KeyCodec.writeLongTo(keyCol, r, boxedKey.longValue)
          var a = 0
          while (a < nAggs) {
            val bytes = AggStateSerde.serializeBytes(states(a), stats)
            out.column(1 + a).asInstanceOf[BinaryVector].set(r, bytes)
            a += 1
          }
          r += 1
        }
        out.setNumRows(r)
        out
      }
    }
    val _ = ParquetWriter.writeAll(file, outSchema, batchIter)
  }

  def foldLongSpillFiles(
      files: Array[Path],
      aggs: Array[AggExpr],
      target: LongHashMap[Array[AggState]]): Unit =
    foldLongSpillFiles(files, aggs, target, null)

  /** Instrumented variant: deserialize time flows into `stats.readNanos`. */
  def foldLongSpillFiles(
      files: Array[Path],
      aggs: Array[AggExpr],
      target: LongHashMap[Array[AggState]],
      stats: AggStateSerde.SerdeStats): Unit = {
    if (files.isEmpty) return
    val nAggs = aggs.length
    val counting = AggMerges.counting
    var f = 0
    while (f < files.length) {
      val reader = ParquetReader.fromPath(files(f).toString)
      var part = 0
      while (part < reader.numPartitions) {
        val batchIt = reader.readPartition(part)
        try while (batchIt.hasNext) {
          val batch = batchIt.next()
          val keyCol = batch.column(0)
          var r = 0
          while (r < batch.numRows) {
            val isNull = keyCol.isNull(r)
            val k = if (isNull) 0L else KeyCodec.readAsLong(keyCol, r)
            val existing: Array[AggState] =
              if (isNull) target.getNull else target.get(k)
            if (existing != null) {
              var a = 0
              while (a < nAggs) {
                val bytes = batch.column(1 + a).asInstanceOf[BinaryVector].get(r)
                val incoming = AggStateSerde.deserializeBytes(aggs(a), bytes, stats)
                if (counting) AggMerges.merge(existing(a), incoming) else existing(a).merge(incoming)
                a += 1
              }
            } else {
              val states = new Array[AggState](nAggs)
              var a = 0
              while (a < nAggs) {
                val bytes = batch.column(1 + a).asInstanceOf[BinaryVector].get(r)
                states(a) = AggStateSerde.deserializeBytes(aggs(a), bytes, stats)
                a += 1
              }
              val _ = if (isNull) target.putNull(states) else target.put(k, states)
            }
            r += 1
          }
        } finally Closing.close(batchIt)
        part += 1
      }
      f += 1
    }
  }
}

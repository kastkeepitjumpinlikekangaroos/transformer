package com.transformer.sql.exec

import com.transformer.core._
import com.transformer.core.metrics.MetricsNode
import com.transformer.read.parquet.ParquetReader
import com.transformer.sql.plan._
import com.transformer.write.parquet.{ParquetWriter => TParquetWriter}

import java.nio.file.Path

/** Window-function projection: materializes the child, groups rows by spec,
  * sorts within partition, and writes one output column per [[WindowDef]].
  *
  * Two execution modes, selected by whether `child` is an [[ExchangeExec]]:
  *
  *   - **Per-shard** (child is `ExchangeExec`): the planner has wrapped the
  *     child in an exchange partitioned by the windows' shared PARTITION BY
  *     keys (only possible when every [[WindowSpec]] in `windows` shares the
  *     same non-empty `partitionKeys`). Rows belonging to the same window
  *     partition land in the same shard, so each shard processes its rows
  *     independently — no cross-shard coordination. `numPartitions = K`.
  *   - **Collapsing** (child is anything else): no exchange. The operator
  *     reads every child partition, in parallel on the pool
  *     ([[ParallelDrain.eachPartition]]), materializes each into a buffer of
  *     its own, concatenates them in partition order (so ties come out as
  *     they would read one partition after another), and emits as a single
  *     output partition. Reached when PARTITION BY is
  *     empty (whole-result window), when window specs disagree on their
  *     PARTITION BY keys (no single sharding satisfies both), or when the
  *     planner's cardinality estimate is below
  *     [[com.transformer.sql.plan.LogicalPlanCardinality.MinShardableSize]].
  *
  * Output schema is `child.outputSchema ++ windowOutputs` — original column
  * indices are preserved so projections bound against the child can still
  * reference them by index.
  *
  * ## Spill
  *
  * Window's correctness requires full visibility within each partition. The
  * spill design exploits the same property: route every input row to
  * `hash(partitionKey) % K` (K=16) disk parquet buckets, then process each
  * bucket independently — every row sharing a partition key collocates in
  * the same bucket, so the in-memory window computation per bucket sees a
  * complete view of every partition it contains.
  *
  * Gated on `opts.spillEnabled && canSpill`, where `canSpill` requires all
  * window specs to agree on the same non-empty PARTITION BY key set (the
  * same gate the planner uses for sharded windows). When specs disagree or
  * the window spans the whole result (empty PARTITION BY), spill is
  * silently disabled — the in-memory path runs unchanged.
  *
  * Limitations:
  *   - A single PARTITION BY key whose rows exceed heap will still OOM at
  *     the bucket-processing step. Recursive sub-bucketing is v1.1.
  *   - LAG / LEAD / aggregate frames all stay correct because the bucket
  *     holds every row of every partition it contains. No cross-bucket
  *     reads are ever needed.
  *
  * ## Holding the rows
  *
  * Rows are held as a sort holds them ([[SortRun]]): copied, a range of a
  * batch at a time, into chunks of a batch's capacity, each spec's partition
  * and order keys beside them, a key that is a column of the child's read in
  * place and any other evaluated once a batch ([[SortLayout]]). A row is named
  * `chunk << SortRun.Shift | row`. Each spec groups the names by partition key
  * ([[KeyedRows.partitions]]: hashed a key column at a time, a NULL equal to a
  * NULL), sorts each partition's names by its order keys
  * ([[NameSorter]]: stable, so ties keep the order read), and writes
  * each window's values into a vector a chunk. A chunk goes out as it is,
  * the windows' vectors beside its columns, so the rows leave in the order
  * they came. Nothing is boxed but a LAG or LEAD's value, an aggregate's
  * arguments (each evaluated at the one row the frame takes, as often as a
  * frame takes it) and a RANGE offset's bound.
  */
final case class WindowExec(
    child: PhysicalPlan,
    windows: Seq[WindowDef],
    opts: ExecutionOptions = ExecutionOptions.Default,
    metricsNode: MetricsNode = null
) extends PhysicalPlan {

  val outputSchema: Schema = Schema(
    child.outputSchema.fields ++ windows.map(w => Field(w.outputName, w.fn.resultType))
  )

  /** True when the planner has wrapped `child` in an `ExchangeExec`
    * partitioned by the shared PARTITION BY keys of every WindowSpec. The
    * planner only does this when all specs agree on a single non-empty
    * PARTITION BY key set; the operator just trusts the wrapper. */
  private val isSharded: Boolean = ExchangeExec.feeds(child)

  def numPartitions: Int = if (isSharded) child.numPartitions else 1

  /** Spill-eligibility check. We can only safely bucket child rows when
    * every WindowSpec agrees on the same non-empty PARTITION BY key set
    * — same gate the planner uses for sharded windows. Empty PARTITION
    * BY (whole-result window) means a single global partition that can't
    * be bucketed without losing visibility; mixed PARTITION BYs would
    * each need a different bucketing. A key that reads RAND() would be read
    * twice, to choose the bucket and to partition in it. */
  private val canSpill: Boolean = {
    val distinctParts = windows.map(_.spec.partitionKeys).distinct
    distinctParts.length == 1 && distinctParts.head.nonEmpty && !distinctParts.head.exists(Expr.readsRandom)
  }

  private val spillEnabled: Boolean = opts.spillEnabled && canSpill

  /** Distinct specs in declaration order. One spec → one partitioning pass. */
  private val specs: Array[WindowSpec] = windows.iterator.map(_.spec).toArray.distinct

  /** Bucket count for the spill path. Fixed at 16 — same default as
    * [[HashJoinExec]]'s grace hash. Power-of-two so `& (K-1)` works for
    * the modulo. Recursive sub-bucketing for hot keys is v1.1. */
  private val SpillBuckets: Int = 16

  /** Where the rows held keep each spec's keys: every spec's partition keys
    * and then its order keys, spec after spec, a column of the child's read
    * in place and any other computed into a column of its own. */
  private val layout: SortLayout = new SortLayout(child.outputSchema,
    specs.iterator.flatMap(s => s.partitionKeys.iterator.map(e => SortKey(e, asc = true)) ++ s.orderKeys.iterator).toSeq)

  /** Spec `si`'s partition keys are the layout's keys from `partStart(si)`
    * on, its order keys from `orderStart(si)` on. */
  private val partStart: Array[Int] =
    specs.indices.map(si => specs.iterator.take(si).map(s => s.partitionKeys.length + s.orderKeys.length).sum).toArray
  private val orderStart: Array[Int] = specs.indices.map(si => partStart(si) + specs(si).partitionKeys.length).toArray

  def execute(partition: Int): Iterator[ColumnarBatch] = {
    require(partition >= 0 && partition < numPartitions,
      s"partition $partition out of range [0,$numPartitions)")
    if (spillEnabled) executeSpilled(partition)
    else if (isSharded) Closing.draining(child.execute(partition))(processBatches)
    else {
      // Every child partition read at once, each into its own buffer, a
      // failure in one stopping the rest at their next batch.
      val stopped = new java.util.concurrent.atomic.AtomicBoolean(false)
      val stop = ParallelDrain.Stop(() => stopped.get || opts.stopped(), () => stopped.set(true))
      val n = child.numPartitions
      val parts = ParallelDrain.eachPartition(n, ParallelDrain.inFlight(n), stop)(child.execute)((_, it) => collect(it))
      process(parts)
    }
  }

  /** Spill execute path: route every input row into K disk parquet buckets
    * keyed by `hash(partitionKey) % K`, then run the in-memory window
    * pipeline over each bucket independently. Bucket iterators chain so
    * peak memory is one bucket's materialized state at a time. */
  private def executeSpilled(partition: Int): Iterator[ColumnarBatch] = {
    val K = SpillBuckets
    val spillDir = Spill.openOperatorDir("window")
    val childParts: Seq[Int] =
      if (isSharded) Seq(partition) else 0 until child.numPartitions

    val bucketFiles =
      try routeChildToBuckets(childParts, K, spillDir)
      catch { case t: Throwable => spillDir.close(); throw t }

    // Each bucket is read whole when the one before it runs out; the
    // directory goes when the output is drained or closed.
    val concat = Closing.concat(bucketFiles.iterator.map { file => () =>
      if (file == null) Iterator.empty
      else {
        val reader = ParquetReader.fromPath(file.toString)
        Closing.draining(Closing.concat((0 until reader.numPartitions).iterator.map(p => () => reader.readPartition(p))))(
          processBatches)
      }
    })
    spillDir.closeOnDrain(concat)
  }

  /** Route every input row into K bucket files by
    * `fmix32(hash(partitionKey)) % K`. Returns the K file paths (null
    * entries for buckets that received no rows). The routing key is the
    * shared PARTITION BY key set, guaranteed non-empty by [[canSpill]]. */
  private def routeChildToBuckets(
      parts: Seq[Int],
      K: Int,
      spillDir: OperatorSpillDir): Array[Path] = {
    val schema = child.outputSchema
    // Buckets are read back by index (see processBatches); positional names
    // keep a duplicate-named child schema round-trippable. See
    // Spill.positionalSchema.
    val spillFileSchema = Spill.positionalSchema(schema)
    val ncols = schema.length
    val routingKeyExprs = windows.head.spec.partitionKeys.toArray
    val nKeys = routingKeyExprs.length

    val files = new Array[Path](K)
    val writers = new Array[TParquetWriter](K)
    val pending = Array.fill(K)(new ColumnarBatch(schema, ColumnarBatch.DefaultCapacity))
    val pendingCounts = new Array[Int](K)
    var peakBuffered: Long = 0L

    def flushBucket(b: Int): Unit = {
      val n = pendingCounts(b)
      if (n == 0) return
      val out = pending(b)
      out.setNumRows(n)
      if (writers(b) == null) {
        files(b) = spillDir.newSpillFile(s".window.b$b.parquet")
        writers(b) = new TParquetWriter(files(b), spillFileSchema, Map.empty)
      }
      writers(b).write(out)
      if (metricsNode != null) metricsNode.counters(WindowExec.IdxPartitionSpillEvents).increment()
      pending(b) = new ColumnarBatch(schema, ColumnarBatch.DefaultCapacity)
      pendingCounts(b) = 0
    }

    try parts.foreach { p =>
      val it = child.execute(p)
      try while (it.hasNext) {
        val batch = it.next()
        val nrows = batch.numRows
        if (nrows > 0) {
          // Evaluate the partition-key columns once per batch.
          val keyVecs = new Array[ColumnVector](nKeys)
          var k = 0
          while (k < nKeys) { keyVecs(k) = routingKeyExprs(k).evalVec(batch); k += 1 }
          var r = 0
          while (r < nrows) {
            val bucket = bucketIndex(keyVecs, r, K)
            val dst = pending(bucket)
            val dstRow = pendingCounts(bucket)
            var c = 0
            while (c < ncols) {
              batch.column(c).copyTo(r, dst.column(c), dstRow)
              c += 1
            }
            pendingCounts(bucket) = dstRow + 1
            if (pendingCounts(bucket) > peakBuffered) peakBuffered = pendingCounts(bucket).toLong
            if (pendingCounts(bucket) >= ColumnarBatch.DefaultCapacity) flushBucket(bucket)
            r += 1
          }
        }
      } finally Closing.close(it)
    }
    catch {
      case t: Throwable =>
        writers.foreach(w => if (w != null) w.abort())
        throw t
    }
    var b = 0
    try {
      while (b < K) { flushBucket(b); b += 1 }
      b = 0
      while (b < K) {
        val w = writers(b)
        if (w != null) { val _ = w.close() }
        b += 1
      }
    } catch {
      case t: Throwable =>
        writers.foreach(w => if (w != null) w.abort())
        throw t
    }
    if (metricsNode != null) {
      metricsNode.counters(WindowExec.IdxPeakBufferedRows).add(peakBuffered)
      var total: Long = 0L
      var i = 0
      while (i < K) {
        val f = files(i)
        if (f != null) total += f.toFile.length()
        i += 1
      }
      metricsNode.counters(WindowExec.IdxBytesSpilled).add(total)
    }
    files
  }

  /** Bucket index = `fmix32(combinedHash(partitionKeys)) % K`. Mirrors the
    * mixing strategy used by [[HashJoinExec]]'s grace hash (same shape as
    * `HashPartitioner.fmix32`). NULL partition keys deterministically
    * land in bucket 0 — equivalent rows go together so window semantics
    * survive (NULL is its own partition under SQL's `GROUP BY` rules). */
  private def bucketIndex(keyVecs: Array[ColumnVector], row: Int, K: Int): Int = {
    var h = 1
    var anyNull = false
    var k = 0
    val nKeys = keyVecs.length
    while (k < nKeys) {
      val col = keyVecs(k)
      if (col.isNull(row)) anyNull = true
      else h = 31 * h + HashJoinExec.columnHashCode(col, row)
      k += 1
    }
    if (anyNull) return 0
    val mixed = KeyHash(HashJoinExec.fmix32(h))
    (mixed & 0x7FFFFFFF) % K
  }

  /** The window over every row of `it`: the sharded path (a shard), the
    * spill path (one bucket file) and, through [[collect]] per partition,
    * the collapsing path. Memory bound = the iterator's full row content;
    * correctness depends on every row sharing a partition key collocating
    * in this iterator's input. */
  private def processBatches(it: Iterator[ColumnarBatch]): Iterator[ColumnarBatch] = process(IndexedSeq(collect(it)))

  /** Every row of `it`, copied into a run with each spec's computed keys. */
  private def collect(it: Iterator[ColumnarBatch]): SortRun = {
    val run = new SortRun(layout, countsBytes = false)
    while (it.hasNext) run.append(it.next())
    run
  }

  /** The window functions over `runs`' rows, one run after another, emitted
    * in that order: each chunk's columns, the windows' values beside them. */
  private def process(runs: IndexedSeq[SortRun]): Iterator[ColumnarBatch] = {
    val chunks: Array[ColumnarBatch] = runs.iterator.flatMap(r => Iterator.tabulate(r.chunkCount)(r.chunk)).toArray
    if (chunks.length > WindowExec.MaxChunks)
      throw new IllegalStateException(s"a window holds at most ${WindowExec.MaxChunks} chunks of rows a partition")
    val counts = chunks.map(_.numRows)
    val values: Array[Array[ColumnVector]] =
      Array.tabulate(windows.length)(w => chunks.map(ch => ColumnVector.allocate(windows(w).fn.resultType, ch.numRows)))
    var si = 0
    while (si < specs.length) {
      processSpec(si, chunks, counts, values)
      si += 1
    }
    emit(chunks, values)
  }

  /** Spec `si`'s windows over every row: its partitions grouped, each sorted
    * by its order keys, and each window's value at each row written into
    * `values(w)`, a vector a chunk. */
  private def processSpec(si: Int, chunks: Array[ColumnarBatch], counts: Array[Int], values: Array[Array[ColumnVector]]): Unit = {
    val spec = specs(si)
    val shift = SortRun.Shift
    val nParts = spec.partitionKeys.length
    val (rows, offsets) =
      if (nParts == 0) {
        // One partition: every row, in the order read.
        val all = new Array[Int](counts.sum)
        var i = 0
        var c = 0
        while (c < chunks.length) {
          var r = 0
          while (r < counts(c)) { all(i) = (c << shift) | r; i += 1; r += 1 }
          c += 1
        }
        (all, Array(0, all.length))
      } else {
        val partCols = chunks.map(ch => Array.tabulate(nParts)(k => ch.columns(layout.keyCols(partStart(si) + k))))
        val g = KeyedRows.partitions(partCols, counts, shift, spec.partitionKeys.iterator.map(_.dataType).toArray)
        (g.rows, g.offsets)
      }
    val groups = offsets.length - 1

    if (metricsNode != null) {
      var peakRows = 0L
      var g = 0
      while (g < groups) { peakRows = math.max(peakRows, (offsets(g + 1) - offsets(g)).toLong); g += 1 }
      metricsNode.counters(WindowExec.IdxPartitionCount).add(groups.toLong)
      metricsNode.counters(WindowExec.IdxPeakPartitionRows).add(peakRows)
    }

    val nOrder = spec.orderKeys.length
    val orderCols: Array[Array[ColumnVector]] =
      Array.tabulate(nOrder)(k => chunks.map(_.columns(layout.keyCols(orderStart(si) + k))))
    val orders = java.util.Arrays.copyOfRange(layout.orders, orderStart(si), orderStart(si) + nOrder)
    val orderTypes = spec.orderKeys.iterator.map(_.expr.dataType).toArray
    val cmp = SortRun.comparator(orderCols, orders, orderTypes)
    val fns = windows.indices.filter(w => windows(w).spec == spec).toArray
    val sorter = new NameSorter(orderCols, orders, orderTypes)
    val tFrame = if (metricsNode != null) System.nanoTime() else 0L
    var g = 0
    while (g < groups) {
      val part = Partition(rows, offsets(g), offsets(g + 1) - offsets(g), chunks, cmp)
      sorter.sort(rows, part.from, part.from + part.n)
      var f = 0
      while (f < fns.length) {
        computeFunction(part, spec, orderCols, windows(fns(f)).fn, values(fns(f)))
        f += 1
      }
      g += 1
    }
    if (metricsNode != null) metricsNode.counters(WindowExec.IdxFrameEvalNanos).add(System.nanoTime() - tFrame)
  }

  /** One window function over one sorted partition, into `out`. */
  private def computeFunction(part: Partition, spec: WindowSpec, orderCols: Array[Array[ColumnVector]], fn: WindowFn,
      out: Array[ColumnVector]): Unit = {
    val n = part.n
    fn match {
      case _: WindowFnRowNumber =>
        var p = 0
        while (p < n) { part.putLong(out, p, p + 1L); p += 1 }

      case _: WindowFnRank =>
        var rank = 1L
        var p = 0
        while (p < n) {
          if (p > 0 && !part.peers(p - 1, p)) rank = p + 1L
          part.putLong(out, p, rank)
          p += 1
        }

      case _: WindowFnDenseRank =>
        var rank = 1L
        var p = 0
        while (p < n) {
          if (p > 0 && !part.peers(p - 1, p)) rank += 1
          part.putLong(out, p, rank)
          p += 1
        }

      case lag: WindowFnLag => computeLagLead(part, lag.child, -lag.offset.toLong, lag.default, out)

      case lead: WindowFnLead => computeLagLead(part, lead.child, lead.offset.toLong, lead.default, out)

      case wa: WindowFnAgg => computeAgg(part, spec, orderCols, wa.agg, out)
    }
  }

  /** LAG or LEAD: each row's value of `arg` at the row `delta` places on in
    * its partition, evaluated there, or past either end `default` evaluated
    * at the row itself (NULL without one). */
  private def computeLagLead(part: Partition, arg: Expr, delta: Long, default: Option[Expr], out: Array[ColumnVector]): Unit = {
    val n = part.n
    var p = 0
    while (p < n) {
      val target = p + delta
      val v: Any =
        if (target >= 0 && target < n) part.eval(arg, target.toInt)
        else default match {
          case Some(d) => part.eval(d, p)
          case None => null
        }
      part.put(out, p, v)
      p += 1
    }
  }

  /** An aggregate over each row's frame. A frame over the whole partition is
    * one aggregate for every row. A frame that starts at UNBOUNDED PRECEDING
    * only grows as the current row moves on, so one state takes each row once
    * and every row reads its `finish` (a running total in one pass); one that
    * ends at UNBOUNDED FOLLOWING is the same from the other end. Any other
    * frame aggregates its own rows. Each row's frame is [[frameBounds]]'s. A
    * state takes a row by its arguments evaluated at that row alone
    * ([[RowArgs]]), each time a frame takes it. */
  private def computeAgg(part: Partition, spec: WindowSpec, orderCols: Array[Array[ColumnVector]], agg: AggExpr,
      out: Array[ColumnVector]): Unit = {
    val n = part.n
    val frame = spec.frame
    val args = new RowArgs(agg)
    def take(state: AggState, p: Int): Unit = state.updateAt(args.at(part, p), 0)

    if (frame.isWholePartition) {
      val state = AggState.init(agg)
      var p = 0
      while (p < n) { take(state, p); p += 1 }
      val v = state.finish()
      p = 0
      while (p < n) { part.put(out, p, v); p += 1 }
      return
    }

    val (lo, hi) = frameBounds(part, spec, orderCols)
    if (frame.start == FrameBound.UnboundedPreceding) {
      val state = AggState.init(agg)
      var taken = -1 // the last row the state holds
      var p = 0
      while (p < n) {
        while (taken < hi(p)) { taken += 1; take(state, taken) }
        part.put(out, p, state.finish())
        p += 1
      }
    } else if (frame.end == FrameBound.UnboundedFollowing) {
      val state = AggState.init(agg)
      var taken = n // the first row the state holds
      var p = n - 1
      while (p >= 0) {
        while (taken > lo(p)) { taken -= 1; take(state, taken) }
        part.put(out, p, state.finish())
        p -= 1
      }
    } else {
      var p = 0
      while (p < n) {
        val state = AggState.init(agg)
        var k = lo(p)
        while (k <= hi(p)) { take(state, k); k += 1 }
        part.put(out, p, state.finish())
        p += 1
      }
    }
  }

  /** Each row's frame as the inclusive positions [lo, hi] of the sorted
    * partition: lo in [0, n] and hi in [-1, n - 1], an empty frame where
    * lo > hi.
    *
    * A ROWS bound counts rows, in long arithmetic clamped to the partition, so
    * an offset as large as an INT allows neither overflows nor runs past it.
    * A RANGE bound finds rows by the sort's own comparison: `CURRENT ROW` is
    * the first or last of the current row's peers, which tie it on every
    * ORDER BY key, and `k PRECEDING` / `k FOLLOWING` the first or last row
    * whose single key lies within `k` of the current row's on that side of it
    * in the sort ([[shifted]], compared through [[SortKey.compare]]). Both put
    * NULL and NaN where the sort did: a NULL current row's offset frame is its
    * NULL peers, a NaN's its NaN peers, and rows of NULL keys at one end of
    * the partition lie inside an UNBOUNDED side and outside every offset. Both
    * are binary searches over the sorted keys, which the comparison is
    * monotone across. */
  private def frameBounds(part: Partition, spec: WindowSpec, orderCols: Array[Array[ColumnVector]]): (Array[Int], Array[Int]) = {
    val n = part.n
    val lo = new Array[Int](n)
    val hi = new Array[Int](n)
    val keys = spec.orderKeys.toArray
    // The first position whose keys are at or after a target's, and the last
    // at or before it, `vs(m)` ordering position m's keys against it.
    def firstAtLeast(vs: Int => Int): Int = {
      var (l, h) = (0, n) // the answer is in [l, h]
      while (l < h) { val m = (l + h) >>> 1; if (vs(m) >= 0) h = m else l = m + 1 }
      l
    }
    def lastAtMost(vs: Int => Int): Int = {
      var (l, h) = (-1, n - 1) // the answer is in [l, h]
      while (l < h) { val m = (l + h + 1) >>> 1; if (vs(m) <= 0) l = m else h = m - 1 }
      l
    }
    def rowsBound(p: Int, b: FrameBound, isStart: Boolean): Int = b match {
      case FrameBound.UnboundedPreceding => if (isStart) 0 else -1
      case FrameBound.UnboundedFollowing => if (isStart) n else n - 1
      case FrameBound.CurrentRow => p
      case FrameBound.Preceding(k) => clamp(p.toLong - k, isStart, n)
      // An offset may be any BIGINT, which a row's position added to wraps.
      case FrameBound.Following(k) => clamp(if (k > Long.MaxValue - p) Long.MaxValue else p + k, isStart, n)
      case other => throw new IllegalStateException(s"$other in a ROWS frame")
    }
    def rangeBound(p: Int, b: FrameBound, isStart: Boolean): Int = {
      val vs: Int => Int = b match {
        case FrameBound.UnboundedPreceding => return if (isStart) 0 else -1
        case FrameBound.UnboundedFollowing => return if (isStart) n else n - 1
        case FrameBound.CurrentRow => m => part.order(m, p)
        case FrameBound.ValuePreceding(k) =>
          val target = shifted(keys(0), part.boxed(orderCols(0), p), k, forward = false)
          m => keys(0).compare(part.boxed(orderCols(0), m), target)
        case FrameBound.ValueFollowing(k) =>
          val target = shifted(keys(0), part.boxed(orderCols(0), p), k, forward = true)
          m => keys(0).compare(part.boxed(orderCols(0), m), target)
        case other => throw new IllegalStateException(s"$other in a RANGE frame")
      }
      if (isStart) firstAtLeast(vs) else lastAtMost(vs)
    }
    val rangeFrame = spec.frame.frameType == FrameType.Range
    var p = 0
    while (p < n) {
      if (rangeFrame) {
        lo(p) = rangeBound(p, spec.frame.start, isStart = true)
        hi(p) = rangeBound(p, spec.frame.end, isStart = false)
      } else {
        lo(p) = rowsBound(p, spec.frame.start, isStart = true)
        hi(p) = rowsBound(p, spec.frame.end, isStart = false)
      }
      p += 1
    }
    (lo, hi)
  }

  /** A ROWS bound's position clamped to the partition: a start in [0, n], an
    * end in [-1, n - 1]. */
  private def clamp(p: Long, isStart: Boolean, n: Int): Int =
    if (isStart) math.min(math.max(p, 0L), n.toLong).toInt
    else math.min(math.max(p, -1L), n.toLong - 1).toInt

  /** The ORDER BY value `k` away from `v` in the direction the sort moves
    * (`forward`) or against it: `v + k` forward under ASC, `v - k` under DESC.
    * An integer or a DECIMAL moves exactly, a FLOAT or DOUBLE as a double
    * (NaN and the infinities do not move, so their frame is their peers). A
    * NULL does not move either: its frame is its NULL peers. */
  private def shifted(key: SortKey, v: Any, k: java.math.BigDecimal, forward: Boolean): Any = {
    val up = forward == key.asc
    v match {
      case null => null
      case d @ (_: java.lang.Double | _: java.lang.Float) =>
        val x = d.asInstanceOf[Number].doubleValue
        val step = k.doubleValue
        java.lang.Double.valueOf(if (up) x + step else x - step)
      case n: Number =>
        val x = Casts.toDecimal(n)
        if (up) x.add(k) else x.subtract(k)
      case other => throw new IllegalStateException(s"a RANGE offset over $other")
    }
  }

  /** Each chunk as it was held, the windows' values beside its columns. */
  private def emit(chunks: Array[ColumnarBatch], values: Array[Array[ColumnVector]]): Iterator[ColumnarBatch] = {
    val ncols = child.outputSchema.length
    val nWindows = windows.length
    val schema = outputSchema
    Iterator.tabulate(chunks.length) { c =>
      val chunk = chunks(c)
      val cols = new Array[ColumnVector](ncols + nWindows)
      System.arraycopy(chunk.columns, 0, cols, 0, ncols)
      var w = 0
      while (w < nWindows) {
        cols(ncols + w) = values(w)(c)
        values(w)(c) = null
        w += 1
      }
      chunks(c) = null
      ColumnarBatch.fromColumns(schema, cols, chunk.numRows)
    }
  }
}

/** One partition of a window, sorted: its rows are the names `rows(from)`
  * until `rows(from + n)` (`chunk << SortRun.Shift | row` of `chunks`), and
  * `cmp` orders them by the spec's order keys. A row is named here by its
  * position in the partition. */
private[exec] final case class Partition(rows: Array[Int], from: Int, n: Int, chunks: Array[ColumnarBatch], cmp: IntComparator) {

  /** Whether positions `p` and `q` are ORDER BY peers: tied on every order
    * key, by the comparison the sort used, so RANK shares a rank exactly
    * where the sort left a tie (`NaN` with `NaN`, `-0.0` with `0.0`, NULL with
    * NULL). */
  def peers(p: Int, q: Int): Boolean = cmp.compare(rows(from + p), rows(from + q)) == 0

  /** Position `p`'s order keys against position `q`'s. */
  def order(p: Int, q: Int): Int = cmp.compare(rows(from + p), rows(from + q))

  /** `e` evaluated at position `p`'s row. */
  def eval(e: Expr, p: Int): Any = {
    val name = rows(from + p)
    e.eval(chunks(name >>> SortRun.Shift), name & SortRun.Mask)
  }

  /** Position `p`'s value of `cols`, a column a chunk, boxed, or null. */
  def boxed(cols: Array[ColumnVector], p: Int): Any = {
    val name = rows(from + p)
    val v = cols(name >>> SortRun.Shift)
    val r = name & SortRun.Mask
    if (v.isNull(r)) null else v.getBoxed(r)
  }

  /** Position `p`'s cell of `out`, a vector a chunk, set to `v`. */
  def put(out: Array[ColumnVector], p: Int, v: Any): Unit = {
    val name = rows(from + p)
    val o = out(name >>> SortRun.Shift)
    val r = name & SortRun.Mask
    if (v == null) o.setNull(r) else o.setBoxed(r, v)
  }

  /** Position `p`'s cell of `out`, BIGINT vectors, set to `v`. */
  def putLong(out: Array[ColumnVector], p: Int, v: Long): Unit = {
    val name = rows(from + p)
    out(name >>> SortRun.Shift).asInstanceOf[LongVector].set(name & SortRun.Mask, v)
  }
}

/** An aggregate's arguments at one row, each evaluated at that row alone into
  * a vector of one row: what a window's frame hands a state a row at a time
  * ([[AggState.updateAt]] at row 0), so no argument is evaluated at a row no
  * frame takes. */
private[exec] final class RowArgs(agg: AggExpr) {
  private val args: Array[Expr] = agg.args.toArray
  private val vecs: Array[ColumnVector] = args.map(a => ColumnVector.allocate(a.dataType, 1))

  /** The arguments at partition position `p`'s row. */
  def at(part: Partition, p: Int): Array[ColumnVector] = {
    var i = 0
    while (i < args.length) {
      val v = part.eval(args(i), p)
      if (v == null) vecs(i).setNull(0) else vecs(i).setBoxed(0, v)
      i += 1
    }
    vecs
  }
}

object WindowExec {
  /** The most chunks a window holds: as many as names `chunk << Shift | row`
    * can tell apart ([[maxChunks]]). */
  private[exec] val MaxChunks: Int = maxChunks(SortRun.Shift)

  /** The most chunks names `chunk << shift | row` tell apart, each name a
    * non-negative `Int`: 2^(31 - shift), or, at a shift of 0 (a chunk of one
    * row, where a name is its chunk's number), the largest `Int`, since
    * 2^31 is one past it, and as `1 << 31` was `Int.MinValue`. */
  private[exec] def maxChunks(shift: Int): Int = math.min(Int.MaxValue.toLong, 1L << (31 - shift)).toInt

  // ---- Counter indices ------------------------------------------------------
  // In-memory path counters.
  final val IdxPartitionCount: Int       = 0
  final val IdxPeakPartitionRows: Int    = 1
  final val IdxFrameEvalNanos: Int       = 2
  // Spill (per-partition bucket spill) counters.
  final val IdxPartitionSpillEvents: Int = 3
  final val IdxBytesSpilled: Int         = 4
  final val IdxPeakBufferedRows: Int     = 5

  /** Name array parallel to the Idx* constants above. */
  val IdxCounterNames: Array[String] = Array(
    "partitionCount",
    "peakPartitionRows",
    "frameEvalNanos",
    "partitionSpillEvents",
    "bytesSpilled",
    "peakBufferedRows")
}

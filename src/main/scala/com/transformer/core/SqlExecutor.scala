package com.transformer.core

import java.util.concurrent.atomic.{AtomicInteger, LongAdder}

import com.transformer.core.metrics.QueryMetrics

/** Boundary between the job runner and the SQL engine. Implementations live in
  * the `sql` module. The job runner gets one via [[SqlExecutorRegistry]].
  *
  * Two overloads:
  *   - `execute(sql, catalog, opts)` is the primary; concrete implementations
  *     must override this and may consult [[ExecutionOptions]] to enable
  *     spill, set per-operator thresholds, etc.
  *   - `execute(sql, catalog)` is a `final` shim that delegates with
  *     [[ExecutionOptions.Default]]. Callers that don't carry per-task config
  *     (ad-hoc tests) use it without thinking about opts.
  */
trait SqlExecutor {
  def execute(sql: String, catalog: Catalog, opts: ExecutionOptions): ExecutedQuery

  final def execute(sql: String, catalog: Catalog): ExecutedQuery =
    execute(sql, catalog, ExecutionOptions.Default)
}

/** Result of running one SQL statement.
  *
  * The executor produces one logical *partition* per independent stream of
  * [[ColumnarBatch]]es (e.g. one input file, one Parquet row group). Callers can
  * either drain everything sequentially via [[batches]] or consume partitions
  * individually via [[partition]] — the latter is what the multi-file writer uses
  * to fan out one output file per partition in parallel, and [[ParallelDrain]]
  * to read a whole result on several threads.
  *
  * `rowsProduced` is filled in lazily as batches are pulled; it is safe to
  * read from any thread once all partitions have been drained (it uses a
  * [[LongAdder]] internally).
  *
  * Metrics: when the executor was invoked with
  * [[ExecutionOptions.metricsEnabled]] = true, [[metricsSnapshot]] returns
  * a fresh [[QueryMetrics]] computed from the underlying operator tree —
  * call after the partitions have been drained so the counter values are
  * final. Returns None when metrics were disabled.
  *
  * Its consumer closes it ([[close]]) once it stops reading, however it
  * stops: a query that was read to its end has released what it opened, and a
  * read that fails or is stopped closes its partition and every partition no
  * one has read or claimed ([[claim]]) as the failure goes by, but one read in
  * part holds its files and spill directories until it is closed
  * ([[Closing]]).
  */
final class ExecutedQuery(
    val schema: Schema,
    partitionSources: IndexedSeq[Iterator[ColumnarBatch]]
) extends AutoCloseable {
  private val _rows = new LongAdder()

  /** Each partition's state: unread, read or claimed by a reader, or closed
    * unread when another's read failed. A reader's first touch and [[failed]]
    * each take a partition from unread in one step, so a partition is never
    * closed under a reader that has begun on it: a reader that looked first
    * saw a batch, and then read a source another failure had closed under
    * it, `CsvPartitionIterator exhausted`, which a writer reported in place
    * of the failure (found by plans/testing/30's DAG campaign). */
  private val state = Array.fill(partitionSources.length)(new AtomicInteger(ExecutedQuery.Unread))

  /** A read of a partition failed or was stopped: the partitions no one has
    * read yet are closed, as nothing will read them now. One being read on
    * another thread, or claimed by a reader ([[claim]]), is its reader's to
    * close, or [[close]]'s. */
  private def failed(): Unit =
    partitionSources.indices.foreach { j =>
      if (state(j).compareAndSet(ExecutedQuery.Unread, ExecutedQuery.ClosedUnread)) Closing.close(partitionSources(j))
    }

  /** Whether partition `i` was closed unread by another's failure; once not,
    * it is its reader's for good. */
  private def closedUnread(i: Int): Boolean = {
    val _ = state(i).compareAndSet(ExecutedQuery.Unread, ExecutedQuery.Reading)
    state(i).get == ExecutedQuery.ClosedUnread
  }

  // Lazy snapshot supplier. The captured operator tree is mutable and only
  // settles after the partition iterators have been drained, so we don't
  // freeze the snapshot at executor construction time.
  @volatile private var _metricsSupplier: () => QueryMetrics = null

  def numPartitions: Int = partitionSources.length

  /** Counted view of partition `i`. The underlying source iterator is consumed
    * lazily. Partitions may be read on several threads at once, each by one
    * thread at a time (the underlying physical-plan iterator is not itself
    * thread-safe): one partition may move from thread to thread between
    * reads, each finished before the next begins, as a pool task's completion
    * comes before the next task is submitted ([[ParallelDrain]], a hash
    * join's waves). That holds because no iterator keeps state tied to the
    * thread that reads it, and no batch is changed once `next()` has returned
    * it.
    */
  def partition(i: Int): Iterator[ColumnarBatch] = new Iterator[ColumnarBatch] with AutoCloseable {
    private val src = partitionSources(i)
    // A read that fails ends the partition, and the query: it is closed, and
    // so is every partition no one has read yet, and the failure goes on. A
    // partition closed so before its reader began holds no batch: the query
    // failed, which the failing partition's reader says.
    override def hasNext: Boolean =
      !closedUnread(i) && (try src.hasNext catch { case t: Throwable => close(); failed(); throw t })
    override def next(): ColumnarBatch = {
      if (closedUnread(i)) throw new NoSuchElementException(
        s"partition $i was closed unread when another partition's read failed")
      val b = try src.next() catch { case t: Throwable => close(); failed(); throw t }
      _rows.add(b.numRows.toLong)
      b
    }
    def close(): Unit = Closing.close(src)
  }

  /** Partition `i` as [[partition]] gives it, claimed by a reader that reads
    * partitions on several threads ([[ParallelDrain]]): a failure reading
    * another partition does not close it, as it closes a partition no one has
    * read yet, since that close could come while a thread was reading it. Its
    * reader closes it, and [[close]] does. */
  def claim(i: Int): Iterator[ColumnarBatch] = {
    val _ = closedUnread(i)
    partition(i)
  }

  /** Release what every partition holds, read or not: the files its scans
    * read and the spill directories its operators wrote. Call it once the
    * query is read, however reading it ended; a second call does nothing. */
  def close(): Unit = partitionSources.foreach(Closing.close)

  /** Flat view across all partitions, in partition order. Useful for callers that
    * don't care about partition boundaries (validation drains, in-memory
    * materialization, etc.).
    */
  def batches: Iterator[ColumnarBatch] =
    (0 until numPartitions).iterator.flatMap(partition)

  def rowsProduced: Long = _rows.sum()

  /** Hook the SQL engine uses to attach a metrics snapshot supplier. The
    * supplier is called on demand by [[metricsSnapshot]]; consumers should
    * call it AFTER the partition iterators have been drained so the counter
    * values are final. Public so unit tests can verify metrics plumbing
    * without an end-to-end DataJob run; not part of the user-facing API.
    */
  def attachMetrics(supplier: () => QueryMetrics): Unit = {
    _metricsSupplier = supplier
  }

  /** Snapshot of per-query metrics. Returns None when metrics were disabled
    * for this execution (`opts.metricsEnabled = false`). When enabled, each
    * call materializes a fresh snapshot from the live operator-metrics tree
    * — callers that snapshot mid-drain see partial counts and that is
    * intentional. */
  def metricsSnapshot: Option[QueryMetrics] = {
    val s = _metricsSupplier
    if (s == null) None else Some(s())
  }
}

object ExecutedQuery {
  /** A partition's states (`state`). */
  private val Unread = 0
  private val Reading = 1
  private val ClosedUnread = 2

  /** Convenience for callers that have a single, already-flattened iterator. */
  def single(schema: Schema, batches: Iterator[ColumnarBatch]): ExecutedQuery =
    new ExecutedQuery(schema, IndexedSeq(batches))
}

/** Global registry so the job module can find an executor at runtime without
  * depending on the sql module at compile time. The sql module's entry point
  * installs itself here.
  */
object SqlExecutorRegistry {
  @volatile private var executor: Option[SqlExecutor] = None

  def install(e: SqlExecutor): Unit = { executor = Some(e) }

  def get: SqlExecutor = executor.getOrElse(
    throw new IllegalStateException(
      "No SqlExecutor is installed. Ensure com.transformer.sql.exec.SqlEngine is on the classpath " +
        "and was initialized (depend on the //src/main/scala/com/transformer/sql/exec:exec target)."
    )
  )

  def isInstalled: Boolean = executor.isDefined

  /** For tests: clear the installed executor. */
  def reset(): Unit = { executor = None }
}

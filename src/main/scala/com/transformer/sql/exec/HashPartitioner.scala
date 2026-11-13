package com.transformer.sql.exec

import com.transformer.core._

/** Compute the shard index for a row given its pre-evaluated key column
  * vectors. The intra-JVM analog of Spark's "ExchangeKeyHash" — the deciding
  * function for which downstream partition a row lands in after a pipeline
  * breaker.
  *
  * The hash here is independent of [[KeyCodec]]'s hash (which sizes the
  * intra-shard map). All callers that need to land matching keys on the same
  * shard — both sides of a join exchange, the build and probe inside one
  * shard, repeated exchanges over the same logical key set — must route
  * through this object so they share one pinned hash. The function uses
  * Murmur3-style mixing per cell and 31-style accumulation across cells so
  * column reordering changes the shard for the same multiset of values
  * (callers must keep key column order stable across build / probe).
  *
  * NULL handling has two policies:
  *
  *   - [[NullsToLast]] (default): NULLs route to shard `K - 1`. Use for
  *     GROUP BY / DISTINCT / PARTITION BY, where SQL treats NULL keys as a
  *     single group and they need to land together.
  *   - [[NullsToZero]]: NULLs route to shard `0`. Use for equi-join probes,
  *     where a NULL key can never match by SQL three-valued logic but the
  *     row must still surface in some shard so the outer-join "unmatched
  *     probe" emission sees it. Picking shard 0 is arbitrary but pinned.
  *
  * Empty key list collapses to shard 0 — the operator never sees this in
  * practice because the planner skips ExchangeExec when there are no
  * partitioning keys, but the defensive zero keeps the function total.
  */
object HashPartitioner {

  sealed trait NullPolicy
  case object NullsToLast extends NullPolicy
  case object NullsToZero extends NullPolicy

  /** Shard index for row `row` of pre-evaluated key vectors. Returns a value
    * in `[0, numShards)`. */
  def shardIdx(
      keyVecs: Array[ColumnVector],
      row: Int,
      numShards: Int,
      nullPolicy: NullPolicy): Int = {
    require(numShards > 0, s"numShards must be positive, got $numShards")
    val nKeys = keyVecs.length
    if (nKeys == 0) return 0
    var anyNull = false
    var i = 0
    while (i < nKeys && !anyNull) {
      if (keyVecs(i).isNull(row)) anyNull = true
      i += 1
    }
    if (anyNull) nullPolicy match {
      case NullsToLast => numShards - 1
      case NullsToZero => 0
    } else {
      val h = hashRow(keyVecs, row)
      val nonNeg = h & 0x7FFFFFFF
      nonNeg % numShards
    }
  }

  /** [[shardIdx]] of each of the first `n` rows of `keyVecs`, into `out`,
    * and how many rows have a NULL key: the same shards, worked out a key
    * column at a time, one loop over its typed array, where a row at a time
    * matched every cell's vector type and asked it for NULL. A sharded join of
    * 5.6M rows a side spent a third of its CPU routing rows. */
  def shardsOf(keyVecs: Array[ColumnVector], n: Int, numShards: Int, nullPolicy: NullPolicy, out: Array[Int]): Int = {
    require(numShards > 0, s"numShards must be positive, got $numShards")
    if (keyVecs.length == 0) {
      java.util.Arrays.fill(out, 0, n, 0)
      return 0
    }
    // Each row's 31-style accumulation, as hashRow makes it; a NULL cell's
    // slot is worked out too, and thrown away with its row.
    java.util.Arrays.fill(out, 0, n, 1)
    val nulls = new java.util.BitSet(n)
    var k = 0
    while (k < keyVecs.length) {
      addColumnHashes(keyVecs(k), n, out, nulls)
      k += 1
    }
    var r = 0
    while (r < n) {
      out(r) = (KeyHash(fmix32(out(r))) & 0x7FFFFFFF) % numShards
      r += 1
    }
    val nullShard = nullPolicy match {
      case NullsToLast => numShards - 1
      case NullsToZero => 0
    }
    var i = nulls.nextSetBit(0)
    while (i >= 0 && i < n) {
      out(i) = nullShard
      i = nulls.nextSetBit(i + 1)
    }
    // A key vector's bits past the batch's rows were ORed in with its rows'
    // and mean nothing (docs/architecture.md §2, "What a vector holds past
    // its rows"): only the rows' are counted.
    val past = nulls.length
    if (past > n) nulls.clear(n, past)
    nulls.cardinality
  }

  /** Fold `col`'s cell hashes ([[hashCell]]) into `h`, a row's as
    * `31 * h + cell`, and mark its NULL rows in `nulls`. */
  private def addColumnHashes(col: ColumnVector, n: Int, h: Array[Int], nulls: java.util.BitSet): Unit = {
    var r = 0
    col match {
      case v: IntVector => val a = v.values; while (r < n) { h(r) = 31 * h(r) + fmix32(a(r)); r += 1 }
      case v: LongVector => val a = v.values; while (r < n) { h(r) = 31 * h(r) + fmix64ToInt(a(r)); r += 1 }
      case v: FloatVector =>
        val a = v.values; while (r < n) { h(r) = 31 * h(r) + fmix32(KeyCodec.floatKeyBits(a(r))); r += 1 }
      case v: DoubleVector =>
        val a = v.values; while (r < n) { h(r) = 31 * h(r) + fmix64ToInt(KeyCodec.doubleKeyBits(a(r))); r += 1 }
      case v: BooleanVector => val a = v.values; while (r < n) { h(r) = 31 * h(r) + (if (a(r)) 1231 else 1237); r += 1 }
      case v: DateVector => val a = v.values; while (r < n) { h(r) = 31 * h(r) + fmix32(a(r)); r += 1 }
      case v: TimestampVector => val a = v.values; while (r < n) { h(r) = 31 * h(r) + fmix64ToInt(a(r)); r += 1 }
      case v: StringVector =>
        val a = v.values
        while (r < n) { val s = a(r); if (s == null) nulls.set(r) else h(r) = 31 * h(r) + s.hashCode; r += 1 }
      case v: BinaryVector =>
        val a = v.values
        while (r < n) {
          val b = a(r); if (b == null) nulls.set(r) else h(r) = 31 * h(r) + java.util.Arrays.hashCode(b); r += 1
        }
      case v: DecimalVector =>
        val a = v.values
        while (r < n) { val d = a(r); if (d == null) nulls.set(r) else h(r) = 31 * h(r) + decimalHash(d); r += 1 }
      case other =>
        while (r < n) {
          if (other.isNull(r)) nulls.set(r) else h(r) = 31 * h(r) + other.getBoxed(r).hashCode
          r += 1
        }
    }
    val bits = ColumnVector.nullBits(col)
    if (bits != null && !bits.isEmpty) nulls.or(bits)
  }

  /** The pinned cross-column hash. Per-column hashing dispatches on the
    * vector's concrete subtype so primitive cells stay unboxed; reference
    * cells (String, Binary, Decimal) go through their `hashCode` /
    * `Arrays.hashCode`. Cross-column combination uses Murmur3's 32-bit
    * finalizer applied to a 31-style accumulator — the finalizer spreads
    * bits enough that contiguous small-integer keys don't cluster after the
    * `% numShards`. */
  def hashRow(keyVecs: Array[ColumnVector], row: Int): Int = {
    var h = 1
    var i = 0
    while (i < keyVecs.length) {
      h = 31 * h + hashCell(keyVecs(i), row)
      i += 1
    }
    KeyHash(fmix32(h))
  }

  /** Hash one cell. NULL is the caller's concern — this is only reached for
    * non-null cells. Float/Double hash their key bits
    * (`KeyCodec.floatKeyBits`, `-0.0` as `0.0`), [[PackedBytesCodec]]'s
    * layout, so a row's partitioner-shard membership is consistent with the
    * codec's bucket computation downstream and two values `=` calls equal go
    * to one shard. A byte array hashes its content and a decimal
    * its value ([[decimalHash]]), the equality the codec keys them by. */
  def hashCell(col: ColumnVector, row: Int): Int = col match {
    case v: IntVector       => fmix32(v.values(row))
    case v: LongVector      => fmix64ToInt(v.values(row))
    case v: FloatVector     => fmix32(KeyCodec.floatKeyBits(v.values(row)))
    case v: DoubleVector    => fmix64ToInt(KeyCodec.doubleKeyBits(v.values(row)))
    case v: BooleanVector   => if (v.values(row)) 1231 else 1237
    case v: DateVector      => fmix32(v.values(row))
    case v: TimestampVector => fmix64ToInt(v.values(row))
    case v: StringVector    => v.values(row).hashCode
    case v: BinaryVector    => java.util.Arrays.hashCode(v.values(row))
    case v: DecimalVector   => decimalHash(v.values(row))
    case _                  => col.getBoxed(row).hashCode
  }

  /** A decimal's value as a hash, whatever its scale. `BigDecimal.hashCode`
    * includes the scale, so 1.0 and 1.00 would route apart while `=` and the
    * codec call them one key; and the two sides of a join, or of a UNION, can
    * declare different scales, so normalizing to a declared scale would not
    * do. The nearest double is a function of the value alone and costs no
    * allocation. Decimals too close for a double to tell apart share a route,
    * which costs balance, never correctness: the codec behind every route
    * tells them apart. Also routes grace-hash join and window spill buckets,
    * through [[HashJoinExec.columnHashCode]]. */
  def decimalHash(v: java.math.BigDecimal): Int = fmix64ToInt(java.lang.Double.doubleToLongBits(v.doubleValue))

  /** Murmur3 32-bit finalizer. Spreads bits so the resulting modulo
    * distribution is even even when the input is a contiguous range of small
    * integers (the pathological case for `Int.hashCode % K`). */
  private def fmix32(h0: Int): Int = {
    var h = h0
    h ^= (h >>> 16)
    h *= 0x85ebca6b
    h ^= (h >>> 13)
    h *= 0xc2b2ae35
    h ^= (h >>> 16)
    h
  }

  /** Fold a 64-bit value into an Int via Murmur64 mixing. Avoids the
    * pathological clustering plain `Long.hashCode` (xor of halves) shows on
    * dense Long keys. */
  private def fmix64ToInt(v: Long): Int = {
    var h = v
    h ^= (h >>> 33)
    h *= 0xff51afd7ed558ccdL
    h ^= (h >>> 33)
    h *= 0xc4ceb9fe1a85ec53L
    h ^= (h >>> 33)
    ((h ^ (h >>> 32)) & 0xffffffffL).toInt
  }
}

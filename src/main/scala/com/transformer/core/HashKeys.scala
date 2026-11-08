package com.transformer.core

/** Allocation-light key encoding for pipeline-breaking operators that build
  * `HashMap[KeyValues, ...]` over GROUP BY / DISTINCT / JOIN / PARTITION BY keys.
  *
  * Two concrete strategies, picked automatically by [[KeyCodec.forColumns]]:
  *
  *   - All key columns are fixed-width primitive types (Int/Long/Float/Double/
  *     Boolean/Date/Timestamp) → [[PackedBytesCodec]] packs them into a small
  *     `byte[]` wrapped in a [[BytesKey]] (cached hashCode, `Arrays.equals` for
  *     equality — JIT-intrinsified to SIMD on hot loops). The fast-path
  *     [[KeyCodec.encodeFromBatch]] reads primitive arrays directly out of the
  *     [[ColumnVector]]s, avoiding the per-row boxing the old `Expr.eval`-and-
  *     `Seq.apply` path paid on every value.
  *   - At least one key column is variable-width (String / Binary / Decimal /
  *     NullType) → [[ObjectArrayCodec]] copies the boxed values into a fresh
  *     `Array[AnyRef]` wrapped in an [[ObjectArrayKey]] (cached hashCode,
  *     per-element `equals`/`hashCode` with `Array[Byte]` special-cased for
  *     structural equality). A decimal is stored as its
  *     [[KeyCodec.decimalKey]], so every spelling of one value is one key.
  *
  * Either way two keys are equal exactly when SQL `=` (`Ops.eq`) calls every
  * pair of their values equal, except that NULL meets NULL, as GROUP BY needs.
  * A float key is its bits with -0.0 read as 0.0 ([[KeyCodec.floatKeyBits]]),
  * and every NaN has one bit pattern, as `=` calls every NaN equal.
  *
  * Two operator-facing entry points:
  *
  *   - [[KeyCodec.encodeFromBatch]] reads typed primitives directly from
  *     `batch.column(idx)` at the indices bound at construction time. Use this
  *     when every key expression is a pure column reference (the common case
  *     for GROUP BY / JOIN ON / PARTITION BY) — saves per-row boxing on the
  *     fixed-width path.
  *   - [[KeyCodec.encodeBoxed]] takes a pre-evaluated `Array[Any]` of boxed
  *     values. Use when key expressions are computed (e.g. `GROUP BY a + b`).
  *
  * NULL semantics: GROUP BY / DISTINCT / PARTITION BY group NULLs together —
  * the codec assigns a deterministic, single bucket to NULL values per column.
  * [[encodeFromBatchSkipIfAnyNull]] returns the Java `null` sentinel instead
  * of a key when any key column is NULL — for hash-join probes where SQL
  * three-valued logic says a NULL key can never match.
  *
  * Decoding [[decode]] writes a previously-encoded key back into the requested
  * output columns. The aggregate emit path uses this to materialize group keys
  * into output [[ColumnarBatch]]es alongside their aggregate results.
  *
  * Thread safety: a [[KeyCodec]] holds only immutable configuration. It is
  * safe to share across threads. The per-row buffers operators may keep
  * around [[KeyCodec.encodeBoxed]] (an `Array[Any]` of length `numKeys`) are
  * NOT thread-safe — each worker holds its own.
  */
sealed trait KeyCodec {
  def numKeys: Int

  /** Encode a key from a row of pre-evaluated boxed values. `values.length`
    * must equal [[numKeys]]. The codec does NOT retain the array — callers
    * may reuse it for the next row. */
  def encodeBoxed(values: Array[Any]): AnyRef

  /** Encode a key by reading primitives directly out of `batch`'s columns at
    * the indices bound at construction. */
  def encodeFromBatch(batch: ColumnarBatch, row: Int): AnyRef

  /** Variant of [[encodeFromBatch]] that returns `null` (the Java null) when
    * any key column is NULL at `row`. Used by hash-join probe — a NULL key
    * can never match under SQL three-valued equi-join semantics. */
  def encodeFromBatchSkipIfAnyNull(batch: ColumnarBatch, row: Int): AnyRef

  /** Write the key back into `out`'s columns `[baseCol, baseCol + numKeys)`
    * at row `outRow`. The target columns must have the same [[DataType]]s as
    * the key columns this codec was built for. */
  def decode(key: AnyRef, out: ColumnarBatch, baseCol: Int, outRow: Int): Unit

  /** Allocate a scratch key wrapper sized for this codec, suitable for
    * reuse across many lookups in a row loop. Each worker holds its own
    * scratch — they're stateful. */
  def newScratch(): AnyRef

  /** Rewrite the scratch wrapper to encode the key at `(batch, row)` and
    * recompute its cached hash. After this call the scratch is a valid
    * lookup key in a `HashMap` keyed by the codec's owned key type
    * ([[BytesKey]] for fixed-width, [[ObjectArrayKey]] for variable-width).
    * On a hit, no further allocation is needed. On a miss the caller
    * materializes an owned copy via [[ownFromScratch]] before inserting. */
  def encodeIntoScratch(scratch: AnyRef, batch: ColumnarBatch, row: Int): Unit

  /** Materialize an immutable owned key from the current scratch state.
    * Use this on the insert-into-map branch — the scratch must NOT be
    * inserted directly since the operator will rewrite it on the next row. */
  def ownFromScratch(scratch: AnyRef): AnyRef
}

object KeyCodec {

  /** Build a codec bound to the given column indices and types. Both arrays
    * must have the same length. When the key spans zero columns (e.g. a
    * `GROUP BY ()` from `SELECT COUNT(*)`), returns [[EmptyKeyCodec]] which
    * collapses every encode to a singleton sentinel. */
  def forColumns(columnIndices: Array[Int], columnTypes: Array[DataType]): KeyCodec = {
    require(columnIndices.length == columnTypes.length,
      s"columnIndices.length ${columnIndices.length} != columnTypes.length ${columnTypes.length}")
    if (columnTypes.length == 0) EmptyKeyCodec
    else {
      var allPackable = true
      var i = 0
      while (i < columnTypes.length) {
        if (!isPackable(columnTypes(i))) allPackable = false
        i += 1
      }
      if (allPackable) new PackedBytesCodec(columnIndices.clone(), columnTypes.clone())
      else if (columnTypes.length == 1) new SingleObjectKeyCodec(columnIndices(0), columnTypes(0))
      else new ObjectArrayCodec(columnIndices.clone(), columnTypes.clone())
    }
  }

  /** Convenience overload taking `Seq`s. */
  def forColumns(columnIndices: Seq[Int], columnTypes: Seq[DataType]): KeyCodec =
    forColumns(columnIndices.toArray, columnTypes.toArray)

  /** True iff a value of `t` fits in a small fixed-width slot we can pack
    * into a `byte[]` without an interner. */
  def isPackable(t: DataType): Boolean = t match {
    case DataType.IntType | DataType.LongType | DataType.FloatType | DataType.DoubleType => true
    case DataType.BooleanType | DataType.DateType | DataType.TimestampType => true
    case _ => false
  }

  /** True iff a value of `t` round-trips through a `Long` without loss — the
    * gate for [[LongHashMap]]'s single-column primitive-key fast path. Float
    * / Double are deliberately excluded: their key is not their raw bits
    * (`-0.0` keys as `0.0`, [[KeyCodec.floatKeyBits]]), so they go through
    * [[PackedBytesCodec]], which applies that rule. */
  def isLongFittable(t: DataType): Boolean = t match {
    case DataType.IntType | DataType.LongType | DataType.BooleanType => true
    case DataType.DateType | DataType.TimestampType => true
    case _ => false
  }

  /** The value a decimal key stands for, spelled one way. `=` compares
    * decimals by value, so 1.0, 1.00 and 1 are one key, but `BigDecimal.equals`
    * and `hashCode` include the scale and would make them three. Every spelling
    * of a value maps to one: the value at `scale`, the declared scale of its
    * column, when it can be written there exactly, and otherwise the value
    * without trailing zeros. A column does not enforce its declared scale on
    * what it holds, so both cases arise. The first is also how a GROUP BY or
    * DISTINCT key reads back, which keeps the output from depending on which
    * spelling arrived first. A value already at `scale` comes back as is, so a
    * column that holds its declared scale pays nothing. */
  def decimalKey(v: java.math.BigDecimal, scale: Int): java.math.BigDecimal =
    if (v.scale == scale) v
    else if (v.scale < scale) v.setScale(scale)
    else {
      val stripped = v.stripTrailingZeros
      if (stripped.scale <= scale) stripped.setScale(scale) else stripped
    }

  /** The declared scale of each key column that holds decimals, and
    * [[NotDecimal]] for every other column. */
  private[core] def decimalScales(columnTypes: Array[DataType]): Array[Int] =
    columnTypes.map {
      case DataType.DecimalType(_, scale) => scale
      case _ => NotDecimal
    }

  private[core] val NotDecimal: Int = Int.MinValue

  /** `v` as the key value [[decimalScales]] calls for at `scale`, a float as
    * [[floatKeyValue]]. */
  private[core] def keyValue(v: AnyRef, scale: Int): AnyRef =
    if (v == null) v
    else if (scale == NotDecimal) floatKeyValue(v)
    else v match {
      case d: java.math.BigDecimal => decimalKey(d, scale)
      case other => other
    }

  /** A FLOAT key's bits: `-0.0` as `0.0`, which `=` calls equal to it, and
    * every NaN as the one `floatToIntBits` gives, `=` calling every NaN equal.
    * A GROUP BY or DISTINCT key reads back as these bits, so `-0.0`'s group
    * is `0.0`'s. */
  def floatKeyBits(f: Float): Int = java.lang.Float.floatToIntBits(if (f == 0.0f) 0.0f else f)

  /** A DOUBLE key's bits, by the rule of [[floatKeyBits]]. */
  def doubleKeyBits(d: Double): Long = java.lang.Double.doubleToLongBits(if (d == 0.0) 0.0 else d)

  /** A boxed key value with `-0.0` read as `0.0`, so that `equals` and
    * `hashCode`, which separate the two, agree with `=`. A boxed NaN already
    * equals every other NaN. */
  def floatKeyValue(v: AnyRef): AnyRef = v match {
    case d: java.lang.Double => if (d.doubleValue == 0.0) java.lang.Double.valueOf(0.0) else d
    case f: java.lang.Float => if (f.floatValue == 0.0f) java.lang.Float.valueOf(0.0f) else f
    case other => other
  }

  /** Read column `col` at `row` as a primitive long. Callers must check
    * `col.isNull(row)` first — this is a NULL-unsafe primitive read. */
  def readAsLong(col: ColumnVector, row: Int): Long = col match {
    case v: LongVector      => v.values(row)
    case v: IntVector       => v.values(row).toLong
    case v: BooleanVector   => if (v.values(row)) 1L else 0L
    case v: DateVector      => v.values(row).toLong
    case v: TimestampVector => v.values(row)
    case other              => throw new IllegalStateException(
      s"readAsLong: unsupported column type ${other.dataType}")
  }

  /** Write a primitive long into `col` at `row`, narrowing to the column's
    * type. Inverse of [[readAsLong]]. */
  def writeLongTo(col: ColumnVector, row: Int, v: Long): Unit = col match {
    case c: LongVector      => c.set(row, v)
    case c: IntVector       => c.set(row, v.toInt)
    case c: BooleanVector   => c.set(row, v != 0L)
    case c: DateVector      => c.set(row, v.toInt)
    case c: TimestampVector => c.set(row, v)
    case other              => throw new IllegalStateException(
      s"writeLongTo: unsupported column type ${other.dataType}")
  }

  /** Unbox a value that came out of `ColumnVector.getBoxed` for a long-fittable
    * type back into a primitive `Long`. Used by [[HashJoinExec]]'s build-side
    * keymap build path, where rows are materialized as `Array[Any]` (boxed)
    * but the keymap stores primitive long keys. */
  def boxedToLong(v: Any, t: DataType): Long = t match {
    case DataType.LongType      => v.asInstanceOf[java.lang.Long].longValue
    case DataType.IntType       => v.asInstanceOf[java.lang.Integer].intValue.toLong
    case DataType.BooleanType   => if (v.asInstanceOf[java.lang.Boolean].booleanValue) 1L else 0L
    case DataType.DateType      => DateVector.epochDay(v.asInstanceOf[java.time.LocalDate]).toLong
    case DataType.TimestampType => TimestampVector.epochMicros(v.asInstanceOf[java.time.Instant])
    case other => throw new IllegalStateException(s"boxedToLong: unsupported type $other")
  }
}

/** Every key hash the engine computes: the hash maps GROUP BY, DISTINCT and
  * joins key their rows by, the shard an exchange routes a row to, the spill
  * bucket a grace hash join or a spilling window writes it to. Under
  * `-Dtransformer.hash_zero=true` ([[Settings.HashZero]]), read once per
  * JVM, each is 0, DuckDB's
  * `HASH_ZERO` build: every hash map meets only collisions and every
  * exchange and spill sends every row to one shard or bucket, so an operator
  * that took two keys of one hash for one key answers wrong. The whole suite
  * runs under it with `--config=hashzero`. */
object KeyHash {
  val zero: Boolean = Settings.HashZero.get

  /** `h`, or 0 under `transformer.hash_zero`. */
  @inline def apply(h: Int): Int = if (zero) 0 else h
}

/** Hashmap-suitable wrapper around a `byte[]`. Caches `hashCode`; `equals`
  * does `Arrays.equals` after a same-hash check.
  *
  * Subclassed by [[BytesKeyScratch]] which lets the operator reuse one
  * wrapper across many lookups in a row loop. The stored-key path always
  * allocates a fresh `BytesKey` so the bytes are stable.
  */
sealed class BytesKey(val bytes: Array[Byte], protected var hash: Int) {
  def this(bytes: Array[Byte]) = this(bytes, KeyHash(java.util.Arrays.hashCode(bytes)))
  override def hashCode(): Int = hash
  override def equals(other: Any): Boolean = other match {
    case k: BytesKey => (k eq this) || (k.hash == hash && java.util.Arrays.equals(bytes, k.bytes))
    case _ => false
  }
}

/** Mutable lookup wrapper. The operator holds one of these per worker and
  * rewrites its `bytes` slice in place per row, then uses it to probe the
  * `HashMap`. On a hit no allocation happens; on a miss the operator clones
  * the bytes into a fresh [[BytesKey]] to insert. The probe path's hash is
  * recomputed in place via [[setHashFor]] (called by the codec after
  * rewriting). */
final class BytesKeyScratch(initialCapacity: Int)
    extends BytesKey(new Array[Byte](initialCapacity), 0) {
  /** Ensure the backing array is at least `len` bytes. May resize. Returns
    * the backing array for direct rewriting. */
  def writableBuffer(len: Int): Array[Byte] = {
    // The codec sizes the buffer at construction time and never grows it
    // (the packed layout is static per codec). We sanity-check here.
    if (bytes.length != len)
      throw new IllegalStateException(
        s"BytesKeyScratch capacity ${bytes.length} != requested $len — codec size mismatch")
    // Wipe the bytes before re-use so stale data from the previous row
    // can't bleed into a key whose new content happens to be shorter.
    java.util.Arrays.fill(bytes, 0.toByte)
    bytes
  }
  /** Recompute the hash for the current `bytes` content. Called by the codec
    * after rewriting `bytes`. */
  def recomputeHash(): Unit = {
    hash = KeyHash(java.util.Arrays.hashCode(bytes))
  }
  /** Materialize an immutable copy for insertion. */
  def toOwned: BytesKey = new BytesKey(bytes.clone(), hash)
}

/** Hashmap-suitable wrapper around an `Array[AnyRef]`. Caches `hashCode`;
  * `equals` is element-wise with `Array[Byte]` special-cased for structural
  * equality (raw arrays would fall back to reference equality otherwise, which
  * is incorrect for any non-singleton binary key).
  *
  * Subclassed by [[ObjectArrayKeyScratch]] for in-place lookup reuse — the
  * stored-key path always allocates a fresh `ObjectArrayKey` so the values
  * array is stable.
  */
sealed class ObjectArrayKey(val values: Array[AnyRef], protected var hash: Int) {
  def this(values: Array[AnyRef]) = this(values, ObjectArrayKey.computeHash(values))
  override def hashCode(): Int = hash
  override def equals(other: Any): Boolean = other match {
    case k: ObjectArrayKey =>
      if (k eq this) return true
      if (k.hash != hash || k.values.length != values.length) return false
      var i = 0
      while (i < values.length) {
        val a = values(i); val b = k.values(i)
        val same =
          if (a == null) b == null
          else if (b == null) false
          else (a, b) match {
            case (x: Array[Byte], y: Array[Byte]) => java.util.Arrays.equals(x, y)
            case (x, y)                           => x.equals(y)
          }
        if (!same) return false
        i += 1
      }
      true
    case _ => false
  }
}

object ObjectArrayKey {
  def computeHash(values: Array[AnyRef]): Int = {
    var h = 1
    var i = 0
    while (i < values.length) {
      val v = values(i)
      val eh =
        if (v == null) 0
        else v match {
          case b: Array[Byte] => java.util.Arrays.hashCode(b)
          case other          => other.hashCode
        }
      h = 31 * h + eh
      i += 1
    }
    KeyHash(h)
  }
}

/** Mutable lookup wrapper. The operator holds one per worker and rewrites
  * its `values` array in place per row before probing the `HashMap`. On a
  * hit no allocation happens; on a miss the operator clones the values into
  * a fresh [[ObjectArrayKey]]. The probe's hash is recomputed via
  * [[recomputeHash]] after rewriting. */
final class ObjectArrayKeyScratch(numKeys: Int)
    extends ObjectArrayKey(new Array[AnyRef](numKeys), 0) {
  def writableValues: Array[AnyRef] = values
  def recomputeHash(): Unit = {
    hash = ObjectArrayKey.computeHash(values)
  }
  /** Materialize an immutable copy for insertion. */
  def toOwned: ObjectArrayKey = new ObjectArrayKey(values.clone(), hash)
}

/** Codec for zero-column keys (e.g. ungrouped aggregation). Every encode
  * returns the same sentinel object so all rows collapse into one bucket. */
object EmptyKeyCodec extends KeyCodec {
  private val SENTINEL: AnyRef = new Object()
  def numKeys: Int = 0
  def encodeBoxed(values: Array[Any]): AnyRef = SENTINEL
  def encodeFromBatch(batch: ColumnarBatch, row: Int): AnyRef = SENTINEL
  def encodeFromBatchSkipIfAnyNull(batch: ColumnarBatch, row: Int): AnyRef = SENTINEL
  def decode(key: AnyRef, out: ColumnarBatch, baseCol: Int, outRow: Int): Unit = ()
  def newScratch(): AnyRef = SENTINEL
  def encodeIntoScratch(scratch: AnyRef, batch: ColumnarBatch, row: Int): Unit = ()
  def ownFromScratch(scratch: AnyRef): AnyRef = SENTINEL
}

/** Fixed-width packed codec. Key layout in the resulting `byte[]`:
  *
  *   [null_bits ...][value_bytes ...]
  *
  * `null_bits` is `ceil(numKeys / 8)` bytes — column `i`'s NULL flag lives in
  * bit `i & 7` of byte `i >> 3`. `value_bytes` are the column values
  * concatenated in column order; a NULL column's value bytes are zeros (the
  * null bit distinguishes "this column is NULL" from "this column equals 0").
  *
  * Per-row allocations on the encode path: one fresh `byte[]` of size
  * `nullBytes + Σ width(type)` and one [[BytesKey]] wrapper. No boxing on
  * [[encodeFromBatch]] — primitives come straight out of the typed
  * [[ColumnVector]]s. */
final class PackedBytesCodec private[core] (
    private val columnIndices: Array[Int],
    private val columnTypes: Array[DataType]) extends KeyCodec {

  val numKeys: Int = columnTypes.length

  private val nullByteCount: Int = (numKeys + 7) / 8

  private val valueOffsets: Array[Int] = {
    val a = new Array[Int](numKeys)
    var off = nullByteCount
    var i = 0
    while (i < numKeys) {
      a(i) = off
      off += widthOf(columnTypes(i))
      i += 1
    }
    a
  }

  private val totalBytes: Int = {
    var sum = nullByteCount
    var i = 0
    while (i < numKeys) { sum += widthOf(columnTypes(i)); i += 1 }
    sum
  }

  def encodeFromBatch(batch: ColumnarBatch, row: Int): AnyRef = {
    val bytes = new Array[Byte](totalBytes)
    var i = 0
    while (i < numKeys) {
      val col = batch.column(columnIndices(i))
      if (col.isNull(row)) setNullBit(bytes, i)
      else writeFromBatch(bytes, valueOffsets(i), columnTypes(i), col, row)
      i += 1
    }
    new BytesKey(bytes)
  }

  def encodeFromBatchSkipIfAnyNull(batch: ColumnarBatch, row: Int): AnyRef = {
    var i = 0
    while (i < numKeys) {
      if (batch.column(columnIndices(i)).isNull(row)) return null
      i += 1
    }
    encodeFromBatch(batch, row)
  }

  def encodeBoxed(values: Array[Any]): AnyRef = {
    val bytes = new Array[Byte](totalBytes)
    var i = 0
    while (i < numKeys) {
      val v = values(i)
      if (v == null) setNullBit(bytes, i)
      else writeFromBoxed(bytes, valueOffsets(i), columnTypes(i), v)
      i += 1
    }
    new BytesKey(bytes)
  }

  def decode(key: AnyRef, out: ColumnarBatch, baseCol: Int, outRow: Int): Unit = {
    val bytes = key.asInstanceOf[BytesKey].bytes
    var i = 0
    while (i < numKeys) {
      val outCol = out.column(baseCol + i)
      if (isNullBit(bytes, i)) outCol.setNull(outRow)
      else writeToColumn(bytes, valueOffsets(i), columnTypes(i), outCol, outRow)
      i += 1
    }
  }

  def newScratch(): AnyRef = new BytesKeyScratch(totalBytes)

  def encodeIntoScratch(scratch: AnyRef, batch: ColumnarBatch, row: Int): Unit = {
    val s = scratch.asInstanceOf[BytesKeyScratch]
    val bytes = s.writableBuffer(totalBytes)
    var i = 0
    while (i < numKeys) {
      val col = batch.column(columnIndices(i))
      if (col.isNull(row)) setNullBit(bytes, i)
      else writeFromBatch(bytes, valueOffsets(i), columnTypes(i), col, row)
      i += 1
    }
    s.recomputeHash()
  }

  def ownFromScratch(scratch: AnyRef): AnyRef =
    scratch.asInstanceOf[BytesKeyScratch].toOwned

  // ---- helpers --------------------------------------------------------------

  private def setNullBit(bytes: Array[Byte], i: Int): Unit = {
    bytes(i >> 3) = (bytes(i >> 3) | (1 << (i & 7))).toByte
  }

  private def isNullBit(bytes: Array[Byte], i: Int): Boolean =
    (bytes(i >> 3) & (1 << (i & 7))) != 0

  private def widthOf(t: DataType): Int = t match {
    case DataType.IntType       => 4
    case DataType.LongType      => 8
    case DataType.FloatType     => 4
    case DataType.DoubleType    => 8
    case DataType.BooleanType   => 1
    case DataType.DateType      => 4
    case DataType.TimestampType => 8
    case other =>
      throw new IllegalStateException(s"PackedBytesCodec does not support $other")
  }

  private def writeFromBatch(
      bytes: Array[Byte], off: Int, t: DataType, col: ColumnVector, row: Int): Unit = t match {
    case DataType.IntType       => writeInt(bytes, off, col.asInstanceOf[IntVector].values(row))
    case DataType.LongType      => writeLong(bytes, off, col.asInstanceOf[LongVector].values(row))
    case DataType.FloatType     =>
      writeInt(bytes, off, KeyCodec.floatKeyBits(col.asInstanceOf[FloatVector].values(row)))
    case DataType.DoubleType    =>
      writeLong(bytes, off, KeyCodec.doubleKeyBits(col.asInstanceOf[DoubleVector].values(row)))
    case DataType.BooleanType   => bytes(off) = if (col.asInstanceOf[BooleanVector].values(row)) 1 else 0
    case DataType.DateType      => writeInt(bytes, off, col.asInstanceOf[DateVector].values(row))
    case DataType.TimestampType => writeLong(bytes, off, col.asInstanceOf[TimestampVector].values(row))
    case other                  => throw new IllegalStateException(s"PackedBytesCodec does not support $other")
  }

  private def writeFromBoxed(
      bytes: Array[Byte], off: Int, t: DataType, v: Any): Unit = t match {
    case DataType.IntType       => writeInt(bytes, off, v.asInstanceOf[Number].intValue)
    case DataType.LongType      => writeLong(bytes, off, v.asInstanceOf[Number].longValue)
    case DataType.FloatType     =>
      writeInt(bytes, off, KeyCodec.floatKeyBits(v.asInstanceOf[Number].floatValue))
    case DataType.DoubleType    =>
      writeLong(bytes, off, KeyCodec.doubleKeyBits(v.asInstanceOf[Number].doubleValue))
    case DataType.BooleanType   => bytes(off) = if (v.asInstanceOf[Boolean]) 1 else 0
    case DataType.DateType      =>
      v match {
        case d: java.time.LocalDate => writeInt(bytes, off, DateVector.epochDay(d))
        case n: Number              => writeInt(bytes, off, n.intValue)
        case other                  => throw new IllegalStateException(s"Cannot pack date from ${other.getClass.getName}")
      }
    case DataType.TimestampType =>
      v match {
        case i: java.time.Instant => writeLong(bytes, off, TimestampVector.epochMicros(i))
        case n: Number            => writeLong(bytes, off, n.longValue)
        case other                => throw new IllegalStateException(s"Cannot pack timestamp from ${other.getClass.getName}")
      }
    case other => throw new IllegalStateException(s"PackedBytesCodec does not support $other")
  }

  private def writeToColumn(
      bytes: Array[Byte], off: Int, t: DataType, col: ColumnVector, row: Int): Unit = t match {
    case DataType.IntType       => col.asInstanceOf[IntVector].set(row, readInt(bytes, off))
    case DataType.LongType      => col.asInstanceOf[LongVector].set(row, readLong(bytes, off))
    case DataType.FloatType     =>
      col.asInstanceOf[FloatVector].set(row, java.lang.Float.intBitsToFloat(readInt(bytes, off)))
    case DataType.DoubleType    =>
      col.asInstanceOf[DoubleVector].set(row, java.lang.Double.longBitsToDouble(readLong(bytes, off)))
    case DataType.BooleanType   => col.asInstanceOf[BooleanVector].set(row, bytes(off) != 0)
    case DataType.DateType      => col.asInstanceOf[DateVector].set(row, readInt(bytes, off))
    case DataType.TimestampType => col.asInstanceOf[TimestampVector].set(row, readLong(bytes, off))
    case other                  => throw new IllegalStateException(s"PackedBytesCodec does not support $other")
  }

  private def writeInt(bytes: Array[Byte], off: Int, v: Int): Unit = {
    bytes(off)     = (v        & 0xff).toByte
    bytes(off + 1) = ((v >>> 8)  & 0xff).toByte
    bytes(off + 2) = ((v >>> 16) & 0xff).toByte
    bytes(off + 3) = ((v >>> 24) & 0xff).toByte
  }

  private def writeLong(bytes: Array[Byte], off: Int, v: Long): Unit = {
    bytes(off)     = (v        & 0xff).toByte
    bytes(off + 1) = ((v >>> 8)  & 0xff).toByte
    bytes(off + 2) = ((v >>> 16) & 0xff).toByte
    bytes(off + 3) = ((v >>> 24) & 0xff).toByte
    bytes(off + 4) = ((v >>> 32) & 0xff).toByte
    bytes(off + 5) = ((v >>> 40) & 0xff).toByte
    bytes(off + 6) = ((v >>> 48) & 0xff).toByte
    bytes(off + 7) = ((v >>> 56) & 0xff).toByte
  }

  private def readInt(bytes: Array[Byte], off: Int): Int =
    (bytes(off)        & 0xff)        |
    ((bytes(off + 1) & 0xff) << 8)    |
    ((bytes(off + 2) & 0xff) << 16)   |
    ((bytes(off + 3) & 0xff) << 24)

  private def readLong(bytes: Array[Byte], off: Int): Long =
    (bytes(off).toLong         & 0xffL)         |
    ((bytes(off + 1).toLong  & 0xffL) << 8)     |
    ((bytes(off + 2).toLong  & 0xffL) << 16)    |
    ((bytes(off + 3).toLong  & 0xffL) << 24)    |
    ((bytes(off + 4).toLong  & 0xffL) << 32)    |
    ((bytes(off + 5).toLong  & 0xffL) << 40)    |
    ((bytes(off + 6).toLong  & 0xffL) << 48)    |
    ((bytes(off + 7).toLong  & 0xffL) << 56)
}

/** Open-addressing primitive-long-keyed map, ordered by insertion. Used by
  * the operator fast path when the key reduces to a single fixed-width
  * numeric column (Int / Long / Date / Timestamp / Boolean) — values fit in
  * a `Long`, the table stores them unboxed, the inner loop pays neither a
  * `Seq` allocation nor a `Long` boxing per row.
  *
  * Layout:
  *   - **Slot table** (open-addressing, power-of-two capacity): `slotKeys`
  *     primitive `Long`s + `slotEntryIdx` pointing into the insertion-order
  *     arrays + `slotOccupied` bitset (every `Long` value is a legal key, so
  *     a sentinel doesn't work — the bitset is the source of truth for
  *     "this slot has an entry").
  *   - **Entry arrays** (insertion-order): `entryKeys` + `entryValues` +
  *     `entryIsNull` (the NULL-keyed entry's `entryKeys` slot is ignored).
  *     `entryIsNull` makes the NULL entry an integral part of insertion
  *     order so emit re-materializes it at the right place.
  *
  * Resize doubles `capacity`, rehashes the slot table, and updates pointers.
  * Entry arrays grow independently when full — slot indices stored in
  * `slotEntryIdx` stay valid across grows.
  *
  * Thread safety: same as `mutable.LinkedHashMap` — one writer at a time. */
final class LongHashMap[V >: Null <: AnyRef](initialCapacity: Int = 16, loadFactor: Float = 0.75f) {
  require(initialCapacity > 0 && (initialCapacity & (initialCapacity - 1)) == 0,
    s"initialCapacity $initialCapacity must be a positive power of 2")
  require(loadFactor > 0f && loadFactor < 1f, s"loadFactor must be in (0,1)")

  private var capacity: Int = initialCapacity
  private var mask: Int = capacity - 1
  private var threshold: Int = math.max(1, (capacity * loadFactor).toInt)
  private var slotKeys: Array[Long] = new Array[Long](capacity)
  private var slotEntryIdx: Array[Int] = new Array[Int](capacity)
  private var slotOccupied: java.util.BitSet = new java.util.BitSet(capacity)

  private var entryKeys: Array[Long] = new Array[Long](16)
  private var entryValues: Array[AnyRef] = new Array[AnyRef](16)
  private val entryIsNull: java.util.BitSet = new java.util.BitSet(16)
  private var _size: Int = 0
  private var nullEntryIdx: Int = -1

  def size: Int = _size
  def isEmpty: Boolean = _size == 0

  /** Look up the value for a primitive-long key. Returns `null` if absent. */
  def get(key: Long): V = {
    var i = hash(key) & mask
    while (slotOccupied.get(i)) {
      if (slotKeys(i) == key) return entryValues(slotEntryIdx(i)).asInstanceOf[V]
      i = (i + 1) & mask
    }
    null
  }

  /** Look up the value for the NULL key. Returns `null` if no NULL entry exists. */
  def getNull: V = {
    if (nullEntryIdx >= 0) entryValues(nullEntryIdx).asInstanceOf[V] else null
  }

  /** If `key` is absent, evaluate `supplier`, store it, and return it; else
    * return the existing value. The supplier is lazy (Scala by-name), so a
    * fresh `Array[AggState]` initializer only runs on insert. */
  def getOrInsert(key: Long, supplier: => V): V = {
    var i = hash(key) & mask
    while (slotOccupied.get(i)) {
      if (slotKeys(i) == key) return entryValues(slotEntryIdx(i)).asInstanceOf[V]
      i = (i + 1) & mask
    }
    val v = supplier
    val entryIdx = appendEntry(key, v, isNull = false)
    slotKeys(i) = key
    slotEntryIdx(i) = entryIdx
    slotOccupied.set(i)
    if (_size > threshold) resize()
    v
  }

  /** [[getOrInsert]] for the NULL key. */
  def getOrInsertNull(supplier: => V): V = {
    if (nullEntryIdx >= 0) return entryValues(nullEntryIdx).asInstanceOf[V]
    val v = supplier
    nullEntryIdx = appendEntry(0L, v, isNull = true)
    v
  }

  /** Strict-arg variant of [[getOrInsertNull]] for hot paths that already
    * built the value and want to skip the by-name Function0 allocation
    * Scala creates per call site. Returns the previous value (or `null` if
    * the NULL key wasn't present). */
  def putNull(value: V): V = {
    if (nullEntryIdx >= 0) {
      val prev = entryValues(nullEntryIdx).asInstanceOf[V]
      entryValues(nullEntryIdx) = value
      return prev
    }
    nullEntryIdx = appendEntry(0L, value, isNull = true)
    null
  }

  /** Unconditionally store `value` at `key`. Overwrites if `key` already
    * exists; preserves the original insertion position. Returns the previous
    * value (or `null`). */
  def put(key: Long, value: V): V = {
    var i = hash(key) & mask
    while (slotOccupied.get(i)) {
      if (slotKeys(i) == key) {
        val prev = entryValues(slotEntryIdx(i))
        entryValues(slotEntryIdx(i)) = value
        return prev.asInstanceOf[V]
      }
      i = (i + 1) & mask
    }
    val entryIdx = appendEntry(key, value, isNull = false)
    slotKeys(i) = key
    slotEntryIdx(i) = entryIdx
    slotOccupied.set(i)
    if (_size > threshold) resize()
    null
  }

  /** Iterate `(boxed key, value)` pairs in insertion order. NULL key yields
    * `(null, value)`. The boxing is per-group (not per-row), so this is the
    * idiomatic merge entry point. */
  def iterator: Iterator[(java.lang.Long, V)] = new Iterator[(java.lang.Long, V)] {
    private var pos = 0
    def hasNext: Boolean = pos < _size
    def next(): (java.lang.Long, V) = {
      val key: java.lang.Long = if (entryIsNull.get(pos)) null else java.lang.Long.valueOf(entryKeys(pos))
      val v = entryValues(pos).asInstanceOf[V]
      pos += 1
      (key, v)
    }
  }

  /** Iterate entries WITHOUT boxing the key. The callback receives
    * `(isNull, keyIfNotNull, value)`. Used by hot merge loops where the
    * per-group boxing in [[iterator]] is itself the bottleneck. */
  def forEach(action: (Boolean, Long, V) => Unit): Unit = {
    var pos = 0
    while (pos < _size) {
      val isNull = entryIsNull.get(pos)
      val key = if (isNull) 0L else entryKeys(pos)
      action(isNull, key, entryValues(pos).asInstanceOf[V])
      pos += 1
    }
  }

  // ---- internal --------------------------------------------------------------

  private def appendEntry(key: Long, v: V, isNull: Boolean): Int = {
    if (_size >= entryKeys.length) growEntries()
    val idx = _size
    entryKeys(idx) = key
    entryValues(idx) = v
    if (isNull) entryIsNull.set(idx)
    _size += 1
    idx
  }

  private def growEntries(): Unit = {
    val newCap = entryKeys.length * 2
    entryKeys = java.util.Arrays.copyOf(entryKeys, newCap)
    entryValues = java.util.Arrays.copyOf(entryValues, newCap)
    // entryIsNull is a BitSet — grows automatically when high bits are set.
  }

  private def resize(): Unit = {
    val newCap = capacity * 2
    val newMask = newCap - 1
    val newSlotKeys = new Array[Long](newCap)
    val newSlotEntryIdx = new Array[Int](newCap)
    val newOccupied = new java.util.BitSet(newCap)
    var i = 0
    while (i < capacity) {
      if (slotOccupied.get(i)) {
        val k = slotKeys(i)
        var j = hash(k) & newMask
        while (newOccupied.get(j)) j = (j + 1) & newMask
        newSlotKeys(j) = k
        newSlotEntryIdx(j) = slotEntryIdx(i)
        newOccupied.set(j)
      }
      i += 1
    }
    slotKeys = newSlotKeys
    slotEntryIdx = newSlotEntryIdx
    slotOccupied = newOccupied
    capacity = newCap
    mask = newMask
    threshold = math.max(1, (capacity * loadFactor).toInt)
  }

  /** Mix the long to spread the low bits across the slot index. Uses Murmur's
    * 64-bit constant for avalanche; the result is xor-folded to fit in an
    * `Int` slot index. Avoids the pathological clustering plain `Long.hashCode`
    * causes when keys are dense small integers. */
  private def hash(key: Long): Int = {
    val h = key * 0x9E3779B97F4A7C15L
    KeyHash(((h ^ (h >>> 32)) & 0x7FFFFFFFL).toInt)
  }
}

/** Boxed-values codec for keys that include at least one variable-width
  * column (String, Binary, Decimal, NullType). Each encode copies the row's
  * key values into a fresh `Array[AnyRef]` wrapped in an [[ObjectArrayKey]],
  * a decimal as its [[KeyCodec.decimalKey]]. */
final class ObjectArrayCodec private[core] (
    private val columnIndices: Array[Int],
    private val columnTypes: Array[DataType]) extends KeyCodec {

  val numKeys: Int = columnTypes.length

  private val decimalScales: Array[Int] = KeyCodec.decimalScales(columnTypes)

  def encodeFromBatch(batch: ColumnarBatch, row: Int): AnyRef = {
    val arr = new Array[AnyRef](numKeys)
    var i = 0
    while (i < numKeys) {
      val col = batch.column(columnIndices(i))
      arr(i) =
        if (col.isNull(row)) null
        else KeyCodec.keyValue(col.getBoxed(row).asInstanceOf[AnyRef], decimalScales(i))
      i += 1
    }
    new ObjectArrayKey(arr)
  }

  def encodeFromBatchSkipIfAnyNull(batch: ColumnarBatch, row: Int): AnyRef = {
    val arr = new Array[AnyRef](numKeys)
    var i = 0
    while (i < numKeys) {
      val col = batch.column(columnIndices(i))
      if (col.isNull(row)) return null
      arr(i) = KeyCodec.keyValue(col.getBoxed(row).asInstanceOf[AnyRef], decimalScales(i))
      i += 1
    }
    new ObjectArrayKey(arr)
  }

  def encodeBoxed(values: Array[Any]): AnyRef = {
    val arr = new Array[AnyRef](numKeys)
    var i = 0
    while (i < numKeys) {
      arr(i) = KeyCodec.keyValue(values(i).asInstanceOf[AnyRef], decimalScales(i))
      i += 1
    }
    new ObjectArrayKey(arr)
  }

  def decode(key: AnyRef, out: ColumnarBatch, baseCol: Int, outRow: Int): Unit = {
    val arr = key.asInstanceOf[ObjectArrayKey].values
    var i = 0
    while (i < numKeys) {
      val v = arr(i)
      val outCol = out.column(baseCol + i)
      if (v == null) outCol.setNull(outRow) else outCol.setBoxed(outRow, v)
      i += 1
    }
  }

  def newScratch(): AnyRef = new ObjectArrayKeyScratch(numKeys)

  def encodeIntoScratch(scratch: AnyRef, batch: ColumnarBatch, row: Int): Unit = {
    val s = scratch.asInstanceOf[ObjectArrayKeyScratch]
    val arr = s.writableValues
    var i = 0
    while (i < numKeys) {
      val col = batch.column(columnIndices(i))
      arr(i) =
        if (col.isNull(row)) null
        else KeyCodec.keyValue(col.getBoxed(row).asInstanceOf[AnyRef], decimalScales(i))
      i += 1
    }
    s.recomputeHash()
  }

  def ownFromScratch(scratch: AnyRef): AnyRef =
    scratch.asInstanceOf[ObjectArrayKeyScratch].toOwned
}

/** Hashmap-suitable wrapper around a single `AnyRef` key value. Caches
  * `hashCode`; `equals` is element-equality with `Array[Byte]` special-cased
  * for structural equality (same rule as [[ObjectArrayKey]] — for binary
  * column keys raw arrays would otherwise fall back to reference equality
  * and break the GROUP BY contract).
  *
  * Used by [[SingleObjectKeyCodec]] when the codec wraps a single
  * variable-width column (the common `GROUP BY market_id` shape in
  * polymarket-style workloads). Saves the `Array[AnyRef]` indirection
  * [[ObjectArrayKey]] pays for one-element arrays — one fewer object header
  * + length word + indirection in the hot hashCode/equals path.
  *
  * Subclassed by [[SingleObjectKeyScratch]] for in-place lookup reuse — the
  * stored-key path always allocates a fresh [[SingleObjectKey]] so the
  * value is stable across map operations.
  */
sealed class SingleObjectKey(protected var _value: AnyRef, protected var hash: Int) {
  def this(value: AnyRef) = this(value, SingleObjectKey.computeHash(value))
  /** Read the wrapped key. Effectively immutable for stored entries; the
    * scratch subclass mutates `_value` in place per probe. */
  def value: AnyRef = _value
  override def hashCode(): Int = hash
  override def equals(other: Any): Boolean = other match {
    case k: SingleObjectKey =>
      if (k eq this) return true
      if (k.hash != hash) return false
      val a = _value; val b = k._value
      if (a == null) b == null
      else if (b == null) false
      else (a, b) match {
        case (x: Array[Byte], y: Array[Byte]) => java.util.Arrays.equals(x, y)
        case (x, y)                           => x.equals(y)
      }
    case _ => false
  }
}

object SingleObjectKey {
  def computeHash(v: AnyRef): Int = {
    val eh =
      if (v == null) 0
      else v match {
        case b: Array[Byte] => java.util.Arrays.hashCode(b)
        case other          => other.hashCode
      }
    // Match [[ObjectArrayKey.computeHash]]'s 31*1 + eh form so a single-key
    // wrapper hashes identically to a one-element ObjectArrayKey covering
    // the same value. Lets a future refactor that materializes a one-key
    // map under either codec migrate without re-hashing.
    KeyHash(31 + eh)
  }
}

/** Mutable lookup wrapper. The operator holds one per worker and rewrites
  * its value in place per row before probing the `HashMap`. On a hit no
  * allocation happens; on a miss the operator clones the value into a fresh
  * [[SingleObjectKey]]. The probe's hash is recomputed via
  * [[recomputeHash]] after rewriting. */
final class SingleObjectKeyScratch
    extends SingleObjectKey(null, 0) {
  def writableSet(v: AnyRef): Unit = { _value = v }
  def recomputeHash(): Unit = {
    hash = SingleObjectKey.computeHash(_value)
  }
  /** Materialize an immutable copy for insertion. */
  def toOwned: SingleObjectKey = new SingleObjectKey(_value, hash)
}

/** Single-column variable-width codec. The single GROUP BY / DISTINCT /
  * JOIN key column is read directly from the source [[ColumnVector]] and
  * stored as the wrapper's `value` field — no enclosing `Array[AnyRef]`,
  * one fewer indirection in the hot hashCode/equals path.
  *
  * Picked by [[KeyCodec.forColumns]] when `numKeys == 1` and the key
  * column's type is not [[KeyCodec.isPackable]] (i.e. String / Binary /
  * Decimal / NullType). The dominant target shape in the polymarket
  * pipeline is `GROUP BY market_id` over an aggregation of 100M+ rows,
  * where `market_id` is a fixed-width hex string the parquet reader decodes
  * to one `String` per distinct value of a row group's dictionary — so
  * `encodeFromBatch` returns that shared reference and the wrapper carries
  * it through the map without copying. */
final class SingleObjectKeyCodec private[core] (
    private val columnIndex: Int,
    private val columnType: DataType) extends KeyCodec {

  val numKeys: Int = 1

  private val decimalScale: Int = KeyCodec.decimalScales(Array(columnType))(0)

  def encodeFromBatch(batch: ColumnarBatch, row: Int): AnyRef = {
    val col = batch.column(columnIndex)
    val v: AnyRef =
      if (col.isNull(row)) null
      else KeyCodec.keyValue(col.getBoxed(row).asInstanceOf[AnyRef], decimalScale)
    new SingleObjectKey(v)
  }

  def encodeFromBatchSkipIfAnyNull(batch: ColumnarBatch, row: Int): AnyRef = {
    val col = batch.column(columnIndex)
    if (col.isNull(row)) return null
    new SingleObjectKey(KeyCodec.keyValue(col.getBoxed(row).asInstanceOf[AnyRef], decimalScale))
  }

  def encodeBoxed(values: Array[Any]): AnyRef =
    new SingleObjectKey(KeyCodec.keyValue(values(0).asInstanceOf[AnyRef], decimalScale))

  def decode(key: AnyRef, out: ColumnarBatch, baseCol: Int, outRow: Int): Unit = {
    val v = key.asInstanceOf[SingleObjectKey].value
    val outCol = out.column(baseCol)
    if (v == null) outCol.setNull(outRow) else outCol.setBoxed(outRow, v)
  }

  def newScratch(): AnyRef = new SingleObjectKeyScratch()

  def encodeIntoScratch(scratch: AnyRef, batch: ColumnarBatch, row: Int): Unit = {
    val s = scratch.asInstanceOf[SingleObjectKeyScratch]
    val col = batch.column(columnIndex)
    s.writableSet(
      if (col.isNull(row)) null
      else KeyCodec.keyValue(col.getBoxed(row).asInstanceOf[AnyRef], decimalScale))
    s.recomputeHash()
  }

  def ownFromScratch(scratch: AnyRef): AnyRef =
    scratch.asInstanceOf[SingleObjectKeyScratch].toOwned
}

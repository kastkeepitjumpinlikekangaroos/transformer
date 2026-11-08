package com.transformer.sql.exec

import com.transformer.core._

/** A hash join's build rows grouped by key, for a key a single long does not
  * hold (the one-long key has [[LongHashMap]]): each distinct key's rows are
  * contiguous in [[rows]], in the order they were read, from `offsets(g)` to
  * `offsets(g + 1)` for group `g`.
  *
  * A key is found through an open-addressing table of longs, one a group:
  * the high half of its key's 64-bit hash ([[JoinKeys.hashes]], worked out a
  * key column at a time) beside the group's number plus one, 0 an empty slot.
  * A slot whose half matches is told apart from a collision by comparing the
  * key's columns with its group's first row ([[JoinKeys.same]]), which is
  * where the group's rows start, so neither a build row nor a probe row makes
  * a key object: a `java.util.HashMap` of key objects (an `Object[]` with a
  * boxed `Long` for a string and a number) was 45% of a self-join's CPU, and
  * some 150 bytes a distinct key.
  *
  * A row with a NULL key is in no group: it matches nothing. Read-only once
  * made, by every probe of a broadcast join at once. */
private[exec] final class KeyedRows private (
    /** The build rows, a group's together, each group's in the order read. */
    val rows: Array[Int],
    /** Group `g`'s rows are `rows(offsets(g))` until `rows(offsets(g + 1))`. */
    val offsets: Array[Int],
    keys: Array[ColumnVector],
    types: Array[DataType],
    slots: Array[Long]) {

  private val mask: Int = slots.length - 1

  /** The group whose key row `r` of `probeKeys` holds, its hash `h`
    * ([[JoinKeys.hashes]] of those columns), or -1 for none. */
  def find(h: Long, probeKeys: Array[ColumnVector], r: Int): Int = {
    val tag = h & KeyedRows.TagMask
    var slot = h.toInt & mask
    while (true) {
      val e = slots(slot)
      if (e == 0L) return -1
      if ((e & KeyedRows.TagMask) == tag) {
        val g = e.toInt - 1
        if (JoinKeys.same(probeKeys, r, keys, rows(offsets(g)), types)) return g
      }
      slot = (slot + 1) & mask
    }
    -1
  }
}

private[exec] object KeyedRows {

  /** The bits of a slot holding its key's hash: the high half, the low half
    * choosing the slot. */
  private val TagMask: Long = 0xffffffff00000000L

  /** The first `n` rows of `keys`, columns of `types`, grouped by key. */
  def apply(keys: Array[ColumnVector], types: Array[DataType], n: Int): KeyedRows = {
    val hashes = new Array[Long](math.max(1, n))
    val nulls = new java.util.BitSet(n)
    JoinKeys.hashes(keys, types, n, hashes, nulls)
    // Slots at most three quarters full, however many keys are distinct.
    var capacity = 16
    while (capacity < n + n / 3 + 1) capacity <<= 1
    val mask = capacity - 1
    val slots = new Array[Long](capacity)
    val groupOf = new Array[Int](math.max(1, n))
    // Each group's first row, its key's columns compared until the rows are laid out.
    var firstRow = new Array[Int](16)
    var groups = 0
    var i = 0
    while (i < n) {
      if (nulls.get(i)) groupOf(i) = -1
      else {
        val h = hashes(i)
        val tag = h & TagMask
        var slot = h.toInt & mask
        var placed = false
        while (!placed) {
          val e = slots(slot)
          if (e == 0L) {
            if (groups == firstRow.length) firstRow = java.util.Arrays.copyOf(firstRow, groups * 2)
            firstRow(groups) = i
            slots(slot) = tag | (groups + 1).toLong
            groupOf(i) = groups
            groups += 1
            placed = true
          } else if ((e & TagMask) == tag && JoinKeys.same(keys, i, keys, firstRow(e.toInt - 1), types)) {
            groupOf(i) = e.toInt - 1
            placed = true
          } else slot = (slot + 1) & mask
        }
      }
      i += 1
    }
    // Each group's rows together, in the order read: a count a group, the
    // counts' running sum, then the rows placed in order.
    val offsets = new Array[Int](groups + 1)
    i = 0
    while (i < n) { val g = groupOf(i); if (g >= 0) offsets(g + 1) += 1; i += 1 }
    var g = 0
    while (g < groups) { offsets(g + 1) += offsets(g); g += 1 }
    val rows = new Array[Int](offsets(groups))
    val filled = java.util.Arrays.copyOf(offsets, groups)
    i = 0
    while (i < n) {
      val gi = groupOf(i)
      if (gi >= 0) {
        rows(filled(gi)) = i
        filled(gi) += 1
      }
      i += 1
    }
    new KeyedRows(rows, offsets, keys, types, slots)
  }
}

/** A join key's hash and equality, a key being the values of its columns in
  * one row, compared as `=` compares them and as every key codec keys them
  * ([[KeyCodec]]): an integer, date, timestamp or boolean as its long, a
  * FLOAT or DOUBLE by its key bits (`-0.0` as `0.0`, every NaN as one), a
  * DECIMAL by value, whatever its scale ([[KeyCodec.decimalKey]] at its
  * column's scale), a string and a byte array by content. */
private[exec] object JoinKeys {

  /** Each of the first `n` rows' key hash, into `out`, a key column at a time,
    * and each row with a NULL key into `nulls`. Every hash is 0 under
    * `transformer.hash_zero` ([[KeyHash]]). */
  def hashes(keys: Array[ColumnVector], types: Array[DataType], n: Int, out: Array[Long], nulls: java.util.BitSet): Unit = {
    java.util.Arrays.fill(out, 0, n, 0x51ed27da7c19e3b5L)
    var k = 0
    while (k < keys.length) {
      addColumn(keys(k), types(k), n, out, nulls)
      k += 1
    }
    var r = 0
    while (r < n) {
      out(r) = if (KeyHash.zero) 0L else mix(out(r))
      r += 1
    }
  }

  /** Whether row `ra` of `a` and row `rb` of `b`, keys of `types`, hold one
    * key: equal in every column, neither NULL in any. */
  def same(a: Array[ColumnVector], ra: Int, b: Array[ColumnVector], rb: Int, types: Array[DataType]): Boolean = {
    var k = 0
    while (k < a.length) {
      if (!sameCell(a(k), ra, b(k), rb, types(k))) return false
      k += 1
    }
    true
  }

  private def sameCell(x: ColumnVector, i: Int, y: ColumnVector, j: Int, t: DataType): Boolean =
    if (x.isNull(i) || y.isNull(j)) false
    else x match {
      case sx: StringVector if t == DataType.StringType => y match {
        case sy: StringVector => sx.values(i).equals(sy.values(j))
        case _ => sameBoxed(x, i, y, j, t)
      }
      case fx: FloatVector if t == DataType.FloatType => y match {
        case fy: FloatVector => KeyCodec.floatKeyBits(fx.values(i)) == KeyCodec.floatKeyBits(fy.values(j))
        case _ => sameBoxed(x, i, y, j, t)
      }
      case dx: DoubleVector if t == DataType.DoubleType => y match {
        case dy: DoubleVector => KeyCodec.doubleKeyBits(dx.values(i)) == KeyCodec.doubleKeyBits(dy.values(j))
        case _ => sameBoxed(x, i, y, j, t)
      }
      case bx: BinaryVector if t == DataType.BinaryType => y match {
        case by: BinaryVector => java.util.Arrays.equals(bx.values(i), by.values(j))
        case _ => sameBoxed(x, i, y, j, t)
      }
      case dx: DecimalVector => (t, y) match {
        case (DataType.DecimalType(_, scale), dy: DecimalVector) =>
          KeyCodec.decimalKey(dx.values(i), scale).equals(KeyCodec.decimalKey(dy.values(j), scale))
        case _ => sameBoxed(x, i, y, j, t)
      }
      case _ if KeyCodec.isLongFittable(t) && longs(x) && longs(y) => KeyCodec.readAsLong(x, i) == KeyCodec.readAsLong(y, j)
      case _ => sameBoxed(x, i, y, j, t)
    }

  private def sameBoxed(x: ColumnVector, i: Int, y: ColumnVector, j: Int, t: DataType): Boolean =
    java.util.Objects.equals(boxedKey(x, i, t), boxedKey(y, j, t))

  /** Fold column `col`'s cell hashes into `h`, marking its NULL rows. */
  private def addColumn(col: ColumnVector, t: DataType, n: Int, h: Array[Long], nulls: java.util.BitSet): Unit = {
    var r = 0
    (t, col) match {
      case (DataType.FloatType, v: FloatVector) =>
        val a = v.values
        while (r < n) { h(r) = combine(h(r), KeyCodec.floatKeyBits(a(r)).toLong); r += 1 }
      case (DataType.DoubleType, v: DoubleVector) =>
        val a = v.values
        while (r < n) { h(r) = combine(h(r), KeyCodec.doubleKeyBits(a(r))); r += 1 }
      case (DataType.StringType, v: StringVector) =>
        val a = v.values
        while (r < n) { val s = a(r); if (s == null) nulls.set(r) else h(r) = combine(h(r), s.hashCode.toLong); r += 1 }
      case (DataType.BinaryType, v: BinaryVector) =>
        val a = v.values
        while (r < n) {
          val b = a(r); if (b == null) nulls.set(r) else h(r) = combine(h(r), java.util.Arrays.hashCode(b).toLong); r += 1
        }
      case (DataType.DecimalType(_, scale), v: DecimalVector) =>
        val a = v.values
        while (r < n) {
          val d = a(r)
          if (d == null) nulls.set(r) else h(r) = combine(h(r), KeyCodec.decimalKey(d, scale).hashCode.toLong)
          r += 1
        }
      case (_, v: LongVector) if KeyCodec.isLongFittable(t) =>
        val a = v.values; while (r < n) { h(r) = combine(h(r), a(r)); r += 1 }
      case (_, v: IntVector) if KeyCodec.isLongFittable(t) =>
        val a = v.values; while (r < n) { h(r) = combine(h(r), a(r).toLong); r += 1 }
      case (_, v: DateVector) if KeyCodec.isLongFittable(t) =>
        val a = v.values; while (r < n) { h(r) = combine(h(r), a(r).toLong); r += 1 }
      case (_, v: TimestampVector) if KeyCodec.isLongFittable(t) =>
        val a = v.values; while (r < n) { h(r) = combine(h(r), a(r)); r += 1 }
      case (_, v: BooleanVector) if KeyCodec.isLongFittable(t) =>
        val a = v.values; while (r < n) { h(r) = combine(h(r), if (a(r)) 1L else 0L); r += 1 }
      case _ =>
        while (r < n) {
          if (col.isNull(r)) nulls.set(r)
          else h(r) = combine(h(r), java.util.Objects.hashCode(boxedKey(col, r, t)).toLong)
          r += 1
        }
    }
    val bits = ColumnVector.nullBits(col)
    if (bits != null && !bits.isEmpty) nulls.or(bits)
  }

  /** Whether `v` is one of the vectors [[KeyCodec.readAsLong]] reads. */
  private def longs(v: ColumnVector): Boolean = v match {
    case _: LongVector | _: IntVector | _: DateVector | _: TimestampVector | _: BooleanVector => true
    case _ => false
  }

  /** Row `r` of `col` as a key codec keys it, for a vector of no type above. */
  private def boxedKey(col: ColumnVector, r: Int, t: DataType): AnyRef = {
    val v = col.getBoxed(r).asInstanceOf[AnyRef]
    t match {
      case DataType.DecimalType(_, scale) => v match {
        case d: java.math.BigDecimal => KeyCodec.decimalKey(d, scale)
        case other => other
      }
      case DataType.BinaryType => v match {
        case b: Array[Byte] => java.nio.ByteBuffer.wrap(b)
        case other => other
      }
      case _ => KeyCodec.floatKeyValue(v)
    }
  }

  private def combine(h: Long, x: Long): Long = (h ^ mix(x)) * 0x9e3779b97f4a7c15L

  /** Murmur3's 64-bit finalizer. */
  private def mix(x: Long): Long = {
    var z = x
    z = (z ^ (z >>> 33)) * 0xff51afd7ed558ccdL
    z = (z ^ (z >>> 33)) * 0xc4ceb9fe1a85ec53L
    z ^ (z >>> 33)
  }
}

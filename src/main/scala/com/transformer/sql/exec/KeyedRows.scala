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

  /** The first `n` rows of `keys`, columns of `types`, grouped by key, a row
    * with a NULL key in no group, as a join's build side: its table sized for
    * a group a row. */
  def apply(keys: Array[ColumnVector], types: Array[DataType], n: Int): KeyedRows = apply(keys, types, n, n)

  /** The same, the table first sized for `expectedGroups` groups, and grown
    * past them: a test's few, so a join's table grows. */
  def apply(keys: Array[ColumnVector], types: Array[DataType], n: Int, expectedGroups: Int): KeyedRows = {
    val g = group(Array(keys), Array(n), 31, types, nullsGroup = false, expectedGroups = expectedGroups)
    new KeyedRows(g.rows, g.offsets, keys, types, g.slots)
  }

  /** The rows of several chunks grouped by key as PARTITION BY groups them:
    * a NULL equal to a NULL, so every row is in a group. Chunk `c` holds
    * `counts(c)` rows of key columns `chunks(c)`, and row `r` of it is named
    * `c << shift | r`. Each group's names, in the order of the chunks and of
    * the rows in each, are `rows(offsets(g))` until `rows(offsets(g + 1))`. */
  def partitions(chunks: Array[Array[ColumnVector]], counts: Array[Int], shift: Int, types: Array[DataType]): Grouped =
    group(chunks, counts, shift, types, nullsGroup = true, expectedGroups = counts.iterator.map(_.toLong).sum.toInt / 16)

  /** Rows grouped: each group's names together in `rows`, from `offsets(g)` to
    * `offsets(g + 1)`, and the slots that found each group by its key. */
  final class Grouped(val rows: Array[Int], val offsets: Array[Int], val slots: Array[Long]) {
    def groups: Int = offsets.length - 1
  }

  /** The rows of `chunks` grouped, the table first sized for
    * `expectedGroups` groups (a join's build side: one a row, most keys
    * being distinct; a window's partitions: far fewer) and grown past them. */
  private def group(chunks: Array[Array[ColumnVector]], counts: Array[Int], shift: Int,
      types: Array[DataType], nullsGroup: Boolean, expectedGroups: Int): Grouped = {
    val total = counts.iterator.map(_.toLong).sum
    require(total <= Int.MaxValue, s"cannot group $total rows")
    val n = total.toInt
    val rowMask = if (shift == 31) Int.MaxValue else (1 << shift) - 1
    val hashes = new Array[Long](math.max(1, n))
    val nulls = new java.util.BitSet(n)
    var at = 0
    var c = 0
    while (c < chunks.length) {
      JoinKeys.hashes(chunks(c), types, counts(c), hashes, at, nulls)
      at += counts(c)
      c += 1
    }
    // Slots at most three quarters full: the table grows with the groups,
    // each moved by its hash, so few keys over many rows probe a small one.
    var capacity = 16
    while (capacity < (1 << 29) && capacity.toLong * 3 < expectedGroups.toLong * 4 + 4) capacity <<= 1
    var slots = new Array[Long](capacity)
    var mask = slots.length - 1
    // Whether more groups than the table holds can come: only then is each
    // group's hash kept, to move it by.
    val mayGrow = capacity.toLong * 3 < n.toLong * 4
    val groupOf = new Array[Int](math.max(1, n))
    // Each group's first row, by name: the row its key's columns are compared
    // with until the rows are laid out; and its key's hash.
    var firstRow = new Array[Int](16)
    var groupHash = if (mayGrow) new Array[Long](16) else null
    var groups = 0
    var i = 0
    c = 0
    while (c < chunks.length) {
      val keys = chunks(c)
      val m = counts(c)
      var r = 0
      while (r < m) {
        if (!nullsGroup && nulls.get(i)) groupOf(i) = -1
        else {
          val h = hashes(i)
          val tag = h & TagMask
          var slot = h.toInt & mask
          var placed = false
          while (!placed) {
            val e = slots(slot)
            if (e == 0L) {
              if (groups == firstRow.length) {
                firstRow = java.util.Arrays.copyOf(firstRow, groups * 2)
                if (mayGrow) groupHash = java.util.Arrays.copyOf(groupHash, groups * 2)
              }
              firstRow(groups) = (c << shift) | r
              if (mayGrow) groupHash(groups) = h
              slots(slot) = tag | (groups + 1).toLong
              groupOf(i) = groups
              groups += 1
              placed = true
              if (mayGrow && groups.toLong * 4 > slots.length.toLong * 3) {
                slots = grown(slots, groupHash, groups)
                mask = slots.length - 1
              }
            } else if ((e & TagMask) == tag && {
                val first = firstRow(e.toInt - 1)
                val other = chunks(first >>> shift)
                if (nullsGroup) JoinKeys.sameGroup(keys, r, other, first & rowMask, types)
                else JoinKeys.same(keys, r, other, first & rowMask, types)
              }) {
              groupOf(i) = e.toInt - 1
              placed = true
            } else slot = (slot + 1) & mask
          }
        }
        i += 1
        r += 1
      }
      c += 1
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
    c = 0
    while (c < chunks.length) {
      val m = counts(c)
      var r = 0
      while (r < m) {
        val gi = groupOf(i)
        if (gi >= 0) {
          rows(filled(gi)) = (c << shift) | r
          filled(gi) += 1
        }
        i += 1
        r += 1
      }
      c += 1
    }
    new Grouped(rows, offsets, slots)
  }

  /** A table of twice `slots`' size holding the first `groups` groups, each
    * at the slot its hash `groupHash(g)` leads to. */
  private def grown(slots: Array[Long], groupHash: Array[Long], groups: Int): Array[Long] = {
    require(slots.length <= (1 << 29), s"cannot hold $groups groups")
    val bigger = new Array[Long](slots.length * 2)
    val mask = bigger.length - 1
    var g = 0
    while (g < groups) {
      val h = groupHash(g)
      var slot = h.toInt & mask
      while (bigger(slot) != 0L) slot = (slot + 1) & mask
      bigger(slot) = (h & TagMask) | (g + 1).toLong
      g += 1
    }
    bigger
  }
}

/** A key's hash and equality, a key being the values of its columns in one
  * row, compared as `=` compares them and as every key codec keys them
  * ([[KeyCodec]]): an integer, date, timestamp or boolean as its long, a
  * FLOAT or DOUBLE by its key bits (`-0.0` as `0.0`, every NaN as one), a
  * DECIMAL by value, whatever its scale ([[KeyCodec.decimalKey]] at its
  * column's scale), a string and a byte array by content. A join's keys
  * ([[same]]) match nothing where a column is NULL; a partition's
  * ([[sameGroup]]) hold a NULL equal to a NULL. */
private[exec] object JoinKeys {

  /** What a NULL cell adds to its row's hash: one value for every NULL, so
    * rows NULL in the same columns and equal in the rest hash alike. */
  private val NullCell: Long = 0x6a09e667f3bcc909L

  /** Each of the first `n` rows' key hash, into `out(at)` on, a key column at a
    * time, and each row with a NULL in its key into `nulls`, at `at` on. Every
    * hash is 0 under `transformer.hash_zero` ([[KeyHash]]). */
  def hashes(keys: Array[ColumnVector], types: Array[DataType], n: Int, out: Array[Long], at: Int,
      nulls: java.util.BitSet): Unit = {
    java.util.Arrays.fill(out, at, at + n, 0x51ed27da7c19e3b5L)
    var k = 0
    while (k < keys.length) {
      addColumn(keys(k), types(k), n, out, at, nulls)
      k += 1
    }
    var r = at
    while (r < at + n) {
      out(r) = if (KeyHash.zero) 0L else mix(out(r))
      r += 1
    }
  }

  /** Whether row `ra` of `a` and row `rb` of `b`, keys of `types`, are one
    * join key: equal in every column, neither NULL in any. */
  def same(a: Array[ColumnVector], ra: Int, b: Array[ColumnVector], rb: Int, types: Array[DataType]): Boolean = {
    var k = 0
    while (k < a.length) {
      val x = a(k)
      val y = b(k)
      if (x.isNull(ra) || y.isNull(rb) || !sameValue(x, ra, y, rb, types(k))) return false
      k += 1
    }
    true
  }

  /** Whether row `ra` of `a` and row `rb` of `b`, keys of `types`, are in one
    * partition: in every column both NULL, or neither and equal. */
  def sameGroup(a: Array[ColumnVector], ra: Int, b: Array[ColumnVector], rb: Int, types: Array[DataType]): Boolean = {
    var k = 0
    while (k < a.length) {
      val x = a(k)
      val y = b(k)
      val xNull = x.isNull(ra)
      if (xNull != y.isNull(rb) || (!xNull && !sameValue(x, ra, y, rb, types(k)))) return false
      k += 1
    }
    true
  }

  /** Whether two values neither of which is NULL are one key value. */
  private def sameValue(x: ColumnVector, i: Int, y: ColumnVector, j: Int, t: DataType): Boolean =
    x match {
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

  /** Fold column `col`'s cell hashes into `h(at)` on, marking its NULL rows. */
  private def addColumn(col: ColumnVector, t: DataType, n: Int, h: Array[Long], at: Int, nulls: java.util.BitSet): Unit = {
    // The vector's NULL rows, where it keeps them apart from its values.
    val bits = {
      val b = ColumnVector.nullBits(col)
      if (b == null || b.isEmpty) null else b
    }
    var r = 0
    (t, col) match {
      case (DataType.FloatType, v: FloatVector) =>
        val a = v.values
        if (bits == null) while (r < n) { h(at + r) = combine(h(at + r), KeyCodec.floatKeyBits(a(r)).toLong); r += 1 }
        else while (r < n) {
          h(at + r) = combine(h(at + r), if (bits.get(r)) NullCell else KeyCodec.floatKeyBits(a(r)).toLong); r += 1
        }
      case (DataType.DoubleType, v: DoubleVector) =>
        val a = v.values
        if (bits == null) while (r < n) { h(at + r) = combine(h(at + r), KeyCodec.doubleKeyBits(a(r))); r += 1 }
        else while (r < n) {
          h(at + r) = combine(h(at + r), if (bits.get(r)) NullCell else KeyCodec.doubleKeyBits(a(r))); r += 1
        }
      case (DataType.StringType, v: StringVector) =>
        val a = v.values
        while (r < n) {
          val s = a(r)
          if (s == null) { nulls.set(at + r); h(at + r) = combine(h(at + r), NullCell) }
          else h(at + r) = combine(h(at + r), s.hashCode.toLong)
          r += 1
        }
      case (DataType.BinaryType, v: BinaryVector) =>
        val a = v.values
        while (r < n) {
          val b = a(r)
          if (b == null) { nulls.set(at + r); h(at + r) = combine(h(at + r), NullCell) }
          else h(at + r) = combine(h(at + r), java.util.Arrays.hashCode(b).toLong)
          r += 1
        }
      case (DataType.DecimalType(_, scale), v: DecimalVector) =>
        val a = v.values
        while (r < n) {
          val d = a(r)
          if (d == null) { nulls.set(at + r); h(at + r) = combine(h(at + r), NullCell) }
          else h(at + r) = combine(h(at + r), KeyCodec.decimalKey(d, scale).hashCode.toLong)
          r += 1
        }
      case (_, v: LongVector) if KeyCodec.isLongFittable(t) =>
        val a = v.values
        if (bits == null) while (r < n) { h(at + r) = combine(h(at + r), a(r)); r += 1 }
        else while (r < n) { h(at + r) = combine(h(at + r), if (bits.get(r)) NullCell else a(r)); r += 1 }
      case (_, v: IntVector) if KeyCodec.isLongFittable(t) =>
        val a = v.values
        if (bits == null) while (r < n) { h(at + r) = combine(h(at + r), a(r).toLong); r += 1 }
        else while (r < n) { h(at + r) = combine(h(at + r), if (bits.get(r)) NullCell else a(r).toLong); r += 1 }
      case (_, v: DateVector) if KeyCodec.isLongFittable(t) =>
        val a = v.values
        if (bits == null) while (r < n) { h(at + r) = combine(h(at + r), a(r).toLong); r += 1 }
        else while (r < n) { h(at + r) = combine(h(at + r), if (bits.get(r)) NullCell else a(r).toLong); r += 1 }
      case (_, v: TimestampVector) if KeyCodec.isLongFittable(t) =>
        val a = v.values
        if (bits == null) while (r < n) { h(at + r) = combine(h(at + r), a(r)); r += 1 }
        else while (r < n) { h(at + r) = combine(h(at + r), if (bits.get(r)) NullCell else a(r)); r += 1 }
      case (_, v: BooleanVector) if KeyCodec.isLongFittable(t) =>
        val a = v.values
        while (r < n) {
          h(at + r) = combine(h(at + r), if (bits != null && bits.get(r)) NullCell else if (a(r)) 1L else 0L); r += 1
        }
      case _ =>
        while (r < n) {
          if (col.isNull(r)) { nulls.set(at + r); h(at + r) = combine(h(at + r), NullCell) }
          else h(at + r) = combine(h(at + r), java.util.Objects.hashCode(boxedKey(col, r, t)).toLong)
          r += 1
        }
    }
    if (bits != null) {
      var b = bits.nextSetBit(0)
      while (b >= 0 && b < n) { nulls.set(at + b); b = bits.nextSetBit(b + 1) }
    }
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

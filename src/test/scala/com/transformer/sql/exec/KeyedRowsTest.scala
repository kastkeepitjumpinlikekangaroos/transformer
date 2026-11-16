package com.transformer.sql.exec

import com.transformer.core._
import org.junit.Assert._
import org.junit.Test

import scala.util.Random

/** A hash join groups its build rows by key without key objects
  * ([[KeyedRows]], [[JoinKeys]]): two rows are one key exactly when the key
  * codec every other keyed operator uses makes them one key, equal keys hash
  * alike, every row with no NULL key is in one group, in the order read, and
  * a probe finds the group of its key and no other. */
class KeyedRowsTest {

  /** The key the engine makes for row `r` of `b`: a scratch key filled from
    * the batch, then owned, as an operator does with a key it has not seen. */
  private def rowKey(codec: KeyCodec, b: ColumnarBatch, r: Int): AnyRef = {
    val scratch = codec.newScratch()
    codec.encodeIntoScratch(scratch, b, r)
    codec.ownFromScratch(scratch)
  }

  private val rnd = new Random(29)

  private val types: Vector[DataType] = Vector(DataType.IntType, DataType.LongType, DataType.FloatType,
    DataType.DoubleType, DataType.BooleanType, DataType.DateType, DataType.TimestampType, DataType.StringType,
    DataType.BinaryType, DataType.DecimalType(12, 3))

  /** A value of `t` from a pool of few, so keys repeat: the zeros and NaN
    * among the floats, a decimal at its column's scale and at others, a
    * string and a byte array of one content in distinct instances. */
  private def value(t: DataType): Any =
    if (rnd.nextInt(10) == 0) null
    else t match {
      case DataType.IntType => rnd.nextInt(4)
      case DataType.LongType => rnd.nextInt(4).toLong - 1L
      case DataType.FloatType => Seq(0.0f, -0.0f, Float.NaN, 1.5f)(rnd.nextInt(4))
      case DataType.DoubleType => Seq(0.0, -0.0, Double.NaN, 2.5, java.lang.Double.longBitsToDouble(0x7ff0000000000001L))(rnd.nextInt(5))
      case DataType.BooleanType => rnd.nextBoolean()
      case DataType.DateType => java.time.LocalDate.ofEpochDay(rnd.nextInt(3).toLong)
      case DataType.TimestampType => java.time.Instant.ofEpochSecond(rnd.nextInt(3).toLong)
      // `ab` and `bC` have one hashCode, so one hash and one tag: the table
      // must tell them apart by their values (plans/testing/27, finding 6).
      case DataType.StringType => new String(Seq("a", "bb", "", "ab", "bC")(rnd.nextInt(5)).toCharArray)
      case DataType.BinaryType => Array[Byte](rnd.nextInt(2).toByte, 9)
      case _ => Seq(new java.math.BigDecimal("1.5"), new java.math.BigDecimal("1.500"), new java.math.BigDecimal("1.50000"),
        new java.math.BigDecimal("2"), new java.math.BigDecimal("2.0001"))(rnd.nextInt(5))
    }

  private def column(t: DataType, cells: Seq[Any]): ColumnVector = {
    val v = ColumnVector.allocate(t, math.max(1, cells.size))
    cells.zipWithIndex.foreach { case (x, r) => if (x == null) v.setNull(r) else v.setBoxed(r, x) }
    v
  }

  @Test def twoRowsAreOneKeyExactlyWhenTheKeyCodecSaysSo(): Unit =
    for (_ <- 0 until 40) {
      val keyTypes = Array.fill(1 + rnd.nextInt(3))(types(rnd.nextInt(types.size)))
      val n = 60
      val cells = keyTypes.map(t => Seq.fill(n)(value(t)))
      val keys = keyTypes.indices.map(k => column(keyTypes(k), cells(k))).toArray
      val codec = KeyCodec.forColumns(keyTypes.indices.toArray, keyTypes)
      val batch = ColumnarBatch.fromColumns(Schema(keyTypes.indices.map(k => Field(s"k$k", keyTypes(k))).toVector), keys, n)
      // A key with a NULL in it matches nothing: no codec key.
      val codecKeys = (0 until n).map(r => if (keys.exists(_.isNull(r))) null else rowKey(codec, batch, r))
      val hashes = new Array[Long](n)
      val nulls = new java.util.BitSet(n)
      JoinKeys.hashes(keys, keyTypes, n, hashes, 0, nulls)
      val what = keyTypes.mkString(", ")
      for (i <- 0 until n) {
        assertEquals(s"$what row $i NULL", codecKeys(i) == null, nulls.get(i))
        for (j <- 0 until n if codecKeys(i) != null && codecKeys(j) != null) {
          val one = codecKeys(i) == codecKeys(j)
          assertEquals(s"$what rows $i and $j", one, JoinKeys.same(keys, i, keys, j, keyTypes))
          if (one) assertEquals(s"$what rows $i and $j hash", hashes(i), hashes(j))
        }
      }
      // Grouped: every row with a key in one group, its rows in order, and a
      // probe of every row's key, or of a key no row has, finding its own.
      // Its table sized for a group a row, as a join's is, and for one, so
      // the table grows past three quarters of its slots as groups come
      // (plans/testing/21), which only a window's grouping did.
      for (expected <- Seq(n, 1)) {
      val keyed = KeyedRows(keys, keyTypes, n, expected)
      val groupOfRow = new Array[Int](n)
      java.util.Arrays.fill(groupOfRow, -1)
      for (g <- 0 until keyed.offsets.length - 1) {
        val members = (keyed.offsets(g) until keyed.offsets(g + 1)).map(keyed.rows)
        assertEquals(members.sorted, members)
        members.foreach(r => { assertEquals(-1, groupOfRow(r)); groupOfRow(r) = g })
        members.foreach(r => assertEquals(codecKeys(members.head), codecKeys(r)))
      }
      for (i <- 0 until n) {
        assertEquals(s"$what row $i grouped", codecKeys(i) != null, groupOfRow(i) >= 0)
        if (codecKeys(i) != null) assertEquals(groupOfRow(i), keyed.find(hashes(i), keys, i))
      }
      val absent = keyTypes.map {
        case DataType.StringType => column(DataType.StringType, Seq("absent"))
        case DataType.BinaryType => column(DataType.BinaryType, Seq(Array[Byte](42)))
        case DataType.DecimalType(p, s) => column(DataType.DecimalType(p, s), Seq(new java.math.BigDecimal("777")))
        case DataType.FloatType => column(DataType.FloatType, Seq(77.0f))
        case DataType.DoubleType => column(DataType.DoubleType, Seq(77.0))
        case DataType.BooleanType => column(DataType.BooleanType, Seq(true))
        case t @ DataType.DateType => column(t, Seq(java.time.LocalDate.ofEpochDay(777L)))
        case t @ DataType.TimestampType => column(t, Seq(java.time.Instant.ofEpochSecond(777L)))
        case t @ DataType.IntType => column(t, Seq(777))
        case t => column(t, Seq(777L))
      }
      val absentHash = new Array[Long](1)
      JoinKeys.hashes(absent, keyTypes, 1, absentHash, 0, new java.util.BitSet(1))
      if (!keyTypes.forall(_ == DataType.BooleanType))
        assertEquals(s"$what absent key", -1, keyed.find(absentHash(0), absent, 0))
      }
    }

  /** A NULL cell's slot holding a value beside its NULL bit, as a vector
    * written row by row can leave it: no hash or comparison may read it. */
  private def garble(v: ColumnVector): Unit = v match {
    case x: IntVector => (0 until x.capacity).foreach(r => if (x.nulls.get(r)) x.values(r) = rnd.nextInt())
    case x: LongVector => (0 until x.capacity).foreach(r => if (x.nulls.get(r)) x.values(r) = rnd.nextLong())
    case x: FloatVector => (0 until x.capacity).foreach(r => if (x.nulls.get(r)) x.values(r) = rnd.nextFloat())
    case x: DoubleVector => (0 until x.capacity).foreach(r => if (x.nulls.get(r)) x.values(r) = rnd.nextDouble())
    case x: BooleanVector => (0 until x.capacity).foreach(r => if (x.nulls.get(r)) x.values(r) = rnd.nextBoolean())
    case x: DateVector => (0 until x.capacity).foreach(r => if (x.nulls.get(r)) x.values(r) = rnd.nextInt())
    case x: TimestampVector => (0 until x.capacity).foreach(r => if (x.nulls.get(r)) x.values(r) = rnd.nextLong())
    case _ =>
  }

  /** A window's partitions over rows held in chunks: two rows are in one
    * exactly when the key codec, which groups NULLs together, makes them one
    * key, whatever a NULL slot holds and whatever NULL bits a chunk keeps past
    * its rows; every row is in a group, each group's rows in the order held. */
  @Test def partitionsGroupRowsAsTheKeyCodecDoesANullWithANull(): Unit =
    for (_ <- 0 until 40) {
      val keyTypes = Array.fill(1 + rnd.nextInt(3))(types(rnd.nextInt(types.size)))
      val n = 60
      val cells = keyTypes.map(t => Seq.fill(n)(value(t)))
      val keys = keyTypes.indices.map(k => column(keyTypes(k), cells(k))).toArray
      val codec = KeyCodec.forColumns(keyTypes.indices.toArray, keyTypes)
      val batch = ColumnarBatch.fromColumns(Schema(keyTypes.indices.map(k => Field(s"k$k", keyTypes(k))).toVector), keys, n)
      val codecKeys = (0 until n).map(r => rowKey(codec, batch, r))
      // The rows in chunks of 1 to 16, each chunk's vectors of capacity 16,
      // NULL bits set past its rows.
      val shift = 4
      val bounds = {
        val b = scala.collection.mutable.ArrayBuffer(0)
        while (b.last < n) b += math.min(n, b.last + 1 + rnd.nextInt(16))
        b.toVector
      }
      val chunks = bounds.zip(bounds.tail).map { case (from, until) =>
        keyTypes.indices.map { k =>
          val v = ColumnVector.allocate(keyTypes(k), 16)
          (from until until).foreach(i => if (cells(k)(i) == null) v.setNull(i - from) else v.setBoxed(i - from, cells(k)(i)))
          (until - from until 16).foreach(r => v.setNull(r))
          garble(v)
          v
        }.toArray
      }.toArray
      val counts = bounds.zip(bounds.tail).map { case (from, until) => until - from }.toArray
      val chunkOf = (0 until n).map(i => bounds.lastIndexWhere(_ <= i)).toArray
      def rowIn(i: Int): Int = i - bounds(chunkOf(i))
      val hashes = new Array[Long](n)
      val nulls = new java.util.BitSet(n)
      var at = 0
      chunks.indices.foreach { c => JoinKeys.hashes(chunks(c), keyTypes, counts(c), hashes, at, nulls); at += counts(c) }
      val what = keyTypes.mkString(", ")
      for (i <- 0 until n) {
        assertEquals(s"$what row $i NULL", keys.exists(_.isNull(i)), nulls.get(i))
        for (j <- 0 until n) {
          val one = codecKeys(i) == codecKeys(j)
          assertEquals(s"$what rows $i and $j", one,
            JoinKeys.sameGroup(chunks(chunkOf(i)), rowIn(i), chunks(chunkOf(j)), rowIn(j), keyTypes))
          if (one) assertEquals(s"$what rows $i and $j hash", hashes(i), hashes(j))
        }
      }
      val grouped = KeyedRows.partitions(chunks, counts, shift, keyTypes)
      def dense(name: Int): Int = bounds(name >>> shift) + (name & ((1 << shift) - 1))
      val groupOfRow = Array.fill(n)(-1)
      for (g <- 0 until grouped.groups) {
        val members = (grouped.offsets(g) until grouped.offsets(g + 1)).map(k => dense(grouped.rows(k)))
        assertEquals(members.sorted, members)
        members.foreach(r => { assertEquals(-1, groupOfRow(r)); groupOfRow(r) = g })
        members.foreach(r => assertEquals(codecKeys(members.head), codecKeys(r)))
      }
      assertTrue(s"$what every row grouped", groupOfRow.forall(_ >= 0))
      assertEquals(s"$what one group a key", codecKeys.distinct.size, grouped.groups)
    }
}

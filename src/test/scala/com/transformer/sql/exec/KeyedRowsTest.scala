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
      case DataType.StringType => new String(Seq("a", "bb", "")(rnd.nextInt(3)).toCharArray)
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
      val codecKeys = (0 until n).map(r => if (keys.exists(_.isNull(r))) null else codec.encodeFromBatch(batch, r))
      val hashes = new Array[Long](n)
      val nulls = new java.util.BitSet(n)
      JoinKeys.hashes(keys, keyTypes, n, hashes, nulls)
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
      val keyed = KeyedRows(keys, keyTypes, n)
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
      JoinKeys.hashes(absent, keyTypes, 1, absentHash, new java.util.BitSet(1))
      if (!keyTypes.forall(_ == DataType.BooleanType))
        assertEquals(s"$what absent key", -1, keyed.find(absentHash(0), absent, 0))
    }
}

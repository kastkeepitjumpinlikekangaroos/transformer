package com.transformer.core

import org.junit.Assert._
import org.junit.Test

class HashKeysTest {

  /** The key the engine makes for row `r` of `b`: a scratch key filled from
    * the batch, then owned, as an operator does with a key it has not seen. */
  private def rowKey(codec: KeyCodec, b: ColumnarBatch, r: Int): AnyRef = {
    val scratch = codec.newScratch()
    codec.encodeIntoScratch(scratch, b, r)
    codec.ownFromScratch(scratch)
  }

  // ---------------------------------------------------------------------------
  // Selection: forColumns picks PackedBytesCodec for fixed-width-only keys,
  // SingleObjectKeyCodec for one variable-width column (the common GROUP BY
  // market_id shape), ObjectArrayCodec when two+ columns include a variable-
  // width one, EmptyKeyCodec for zero.
  // ---------------------------------------------------------------------------

  @Test def forColumnsPicksPackedBytesForFixedWidthOnly(): Unit = {
    val c = KeyCodec.forColumns(Array(0, 1), Array[DataType](DataType.LongType, DataType.IntType))
    assertTrue(c.isInstanceOf[PackedBytesCodec])
  }

  @Test def forColumnsPicksObjectArrayWhenStringPresent(): Unit = {
    val c = KeyCodec.forColumns(Array(0, 1), Array[DataType](DataType.StringType, DataType.LongType))
    assertTrue(c.isInstanceOf[ObjectArrayCodec])
  }

  @Test def forColumnsPicksSingleObjectForSingleDecimal(): Unit = {
    val c = KeyCodec.forColumns(Array(0), Array[DataType](DataType.DecimalType(10, 2)))
    assertTrue(c.isInstanceOf[SingleObjectKeyCodec])
  }

  @Test def forColumnsPicksSingleObjectForSingleBinary(): Unit = {
    val c = KeyCodec.forColumns(Array(0), Array[DataType](DataType.BinaryType))
    assertTrue(c.isInstanceOf[SingleObjectKeyCodec])
  }

  @Test def forColumnsPicksSingleObjectForSingleString(): Unit = {
    val c = KeyCodec.forColumns(Array(0), Array[DataType](DataType.StringType))
    assertTrue(c.isInstanceOf[SingleObjectKeyCodec])
  }

  @Test def forColumnsReturnsEmptyKeyCodecForZero(): Unit = {
    val c = KeyCodec.forColumns(Array.empty[Int], Array.empty[DataType])
    assertSame(EmptyKeyCodec, c)
  }

  @Test def forColumnsRejectsMismatchedLengths(): Unit = {
    try {
      KeyCodec.forColumns(Array(0, 1), Array[DataType](DataType.IntType))
      fail("expected IAE")
    } catch { case _: IllegalArgumentException => () }
  }

  // ---------------------------------------------------------------------------
  // EmptyKeyCodec: every encode returns the same key, decode is a no-op,
  // safe to use as a map key. Empty-group COUNT(*) relies on this.
  // ---------------------------------------------------------------------------

  @Test def emptyCodecCollapsesToSentinel(): Unit = {
    val c = EmptyKeyCodec
    val b = new ColumnarBatch(Schema(Field("x", DataType.IntType)), 1)
    b.setNumRows(1)
    val k1 = rowKey(c, b, 0)
    val k2 = rowKey(c, b, 0)
    val k3 = c.encodeBoxed(new Array[Any](0))
    assertSame(k1, k2)
    assertSame(k1, k3)
  }

  // ---------------------------------------------------------------------------
  // BytesKey & ObjectArrayKey: structural equality + cached hash, distinct
  // instances with same content compare equal.
  // ---------------------------------------------------------------------------

  @Test def bytesKeyEqualsByContent(): Unit = {
    val a = new BytesKey(Array[Byte](1, 2, 3))
    val b = new BytesKey(Array[Byte](1, 2, 3))
    val c = new BytesKey(Array[Byte](1, 2, 4))
    assertEquals(a, b)
    assertEquals(a.hashCode(), b.hashCode())
    assertNotEquals(a, c)
  }

  /** A scratch key is as wide as its codec's packed layout; a request for
    * another width is a codec of another size, refused before a row's bytes
    * overrun it or leave stale ones behind. */
  @Test def bytesKeyScratchRefusesAnotherWidth(): Unit = {
    val scratch = new BytesKeyScratch(8)
    assertEquals(8, scratch.writableBuffer(8).length)
    val e = assertThrows(classOf[IllegalStateException], () => { val _ = scratch.writableBuffer(16) })
    assertTrue(e.getMessage, e.getMessage.contains("capacity 8 != requested 16"))
  }

  @Test def objectArrayKeyEqualsByContent(): Unit = {
    val a = new ObjectArrayKey(Array[AnyRef](java.lang.Long.valueOf(1L), "hello"))
    val b = new ObjectArrayKey(Array[AnyRef](java.lang.Long.valueOf(1L), new String("hello")))
    val c = new ObjectArrayKey(Array[AnyRef](java.lang.Long.valueOf(1L), "world"))
    assertEquals(a, b)
    assertEquals(a.hashCode(), b.hashCode())
    assertNotEquals(a, c)
  }

  /** Equal hashes do not make keys equal: under `transformer.hash_zero` every
    * key's hash is 0, and a key is still equal only to one as wide with equal
    * values, whichever side asks. */
  @Test def objectArrayKeysOfOtherWidthsDifferUnderOneHash(): Unit = {
    val short = new ObjectArrayKey(Array[AnyRef]("a"), 0)
    val long = new ObjectArrayKey(Array[AnyRef]("a", "b"), 0)
    assertNotEquals(short, long)
    assertNotEquals(long, short)
    assertEquals(short, new ObjectArrayKey(Array[AnyRef]("a"), 0))
  }

  @Test def objectArrayKeyHandlesNullElement(): Unit = {
    val a = new ObjectArrayKey(Array[AnyRef](java.lang.Long.valueOf(1L), null))
    val b = new ObjectArrayKey(Array[AnyRef](java.lang.Long.valueOf(1L), null))
    assertEquals(a, b)
    assertEquals(a.hashCode(), b.hashCode())
  }

  @Test def objectArrayKeyTreatsByteArrayElementsStructurally(): Unit = {
    val a = new ObjectArrayKey(Array[AnyRef](Array[Byte](1, 2, 3): AnyRef, "x"))
    val b = new ObjectArrayKey(Array[AnyRef](Array[Byte](1, 2, 3): AnyRef, "x"))
    val c = new ObjectArrayKey(Array[AnyRef](Array[Byte](1, 2, 4): AnyRef, "x"))
    assertEquals(a, b)
    assertEquals(a.hashCode(), b.hashCode())
    assertNotEquals(a, c)
  }

  // ---------------------------------------------------------------------------
  // PackedBytesCodec: round-trip every supported primitive type, including NULL
  // sentinels and the scratch path.
  // ---------------------------------------------------------------------------

  @Test def packedRoundTripLong(): Unit = {
    val schema = Schema(Field("x", DataType.LongType))
    val codec = KeyCodec.forColumns(Array(0), Array[DataType](DataType.LongType))
    val src = new ColumnarBatch(schema, 4)
    val v = src.column(0).asInstanceOf[LongVector]
    v.set(0, 42L); v.set(1, -1L); v.setNull(2); v.set(3, Long.MaxValue)
    src.setNumRows(4)

    val out = new ColumnarBatch(schema, 4)
    out.setNumRows(4)
    var r = 0
    while (r < 4) {
      val key = rowKey(codec, src, r)
      codec.decode(key, out, 0, r)
      r += 1
    }
    val ov = out.column(0).asInstanceOf[LongVector]
    assertEquals(42L, ov.values(0))
    assertEquals(-1L, ov.values(1))
    assertTrue(ov.isNull(2))
    assertEquals(Long.MaxValue, ov.values(3))
  }

  @Test def packedRoundTripAllFixedWidthTypes(): Unit = {
    val schema = Schema(
      Field("i", DataType.IntType),
      Field("l", DataType.LongType),
      Field("f", DataType.FloatType),
      Field("d", DataType.DoubleType),
      Field("b", DataType.BooleanType),
      Field("dt", DataType.DateType),
      Field("ts", DataType.TimestampType)
    )
    val codec = KeyCodec.forColumns(
      Array(0, 1, 2, 3, 4, 5, 6),
      Array[DataType](DataType.IntType, DataType.LongType, DataType.FloatType,
                      DataType.DoubleType, DataType.BooleanType, DataType.DateType, DataType.TimestampType))
    assertTrue(codec.isInstanceOf[PackedBytesCodec])

    val src = new ColumnarBatch(schema, 1)
    src.column(0).asInstanceOf[IntVector].set(0, Int.MinValue)
    src.column(1).asInstanceOf[LongVector].set(0, Long.MaxValue)
    src.column(2).asInstanceOf[FloatVector].set(0, 1.5f)
    src.column(3).asInstanceOf[DoubleVector].set(0, math.Pi)
    src.column(4).asInstanceOf[BooleanVector].set(0, true)
    src.column(5).asInstanceOf[DateVector].set(0, 12345)
    src.column(6).asInstanceOf[TimestampVector].set(0, 1700000000000000L)
    src.setNumRows(1)

    val key = rowKey(codec, src, 0)
    val out = new ColumnarBatch(schema, 1); out.setNumRows(1)
    codec.decode(key, out, 0, 0)
    assertEquals(Int.MinValue, out.column(0).asInstanceOf[IntVector].values(0))
    assertEquals(Long.MaxValue, out.column(1).asInstanceOf[LongVector].values(0))
    assertEquals(1.5f, out.column(2).asInstanceOf[FloatVector].values(0), 0.0f)
    assertEquals(math.Pi, out.column(3).asInstanceOf[DoubleVector].values(0), 0.0)
    assertTrue(out.column(4).asInstanceOf[BooleanVector].values(0))
    assertEquals(12345, out.column(5).asInstanceOf[DateVector].values(0))
    assertEquals(1700000000000000L, out.column(6).asInstanceOf[TimestampVector].values(0))
  }

  /** Eight packed key columns share a NULL byte, a ninth begins a second and
    * a seventeenth a third (`PackedBytesCodec`): each column's NULL is a bit of
    * its own, read back as NULL, and two keys that differ only in which column
    * is NULL differ (plans/testing/21, W5; the unit tests stopped at seven). */
  @Test def packedKeysPastEightColumnsKeepEachColumnsNull(): Unit =
    for (width <- Seq(7, 8, 9, 12, 16, 17)) {
      val types = Array.fill[DataType](width)(DataType.IntType)
      val schema = Schema(types.indices.map(i => Field(s"c$i", DataType.IntType)).toVector)
      val codec = KeyCodec.forColumns(types.indices.toArray, types)
      assertTrue(codec.isInstanceOf[PackedBytesCodec])
      // Row r holds a NULL in column r alone, the last row none, every other
      // cell 0.
      val rows = width + 1
      val b = new ColumnarBatch(schema, rows)
      for (r <- 0 until rows; c <- 0 until width)
        if (c == r) b.column(c).setNull(r) else b.column(c).asInstanceOf[IntVector].set(r, 0)
      b.setNumRows(rows)
      val keys = (0 until rows).map(r => rowKey(codec, b, r))
      assertEquals(s"$width columns: a key a NULL's place", rows, keys.distinct.size)
      assertEquals(s"$width columns: a key is itself", keys(width - 1), rowKey(codec, b, width - 1))
      val out = new ColumnarBatch(schema, rows)
      out.setNumRows(rows)
      keys.indices.foreach(r => codec.decode(keys(r), out, 0, r))
      for (r <- 0 until rows; c <- 0 until width) {
        assertEquals(s"$width columns, row $r, column $c NULL", c == r, out.column(c).isNull(r))
        if (c != r) assertEquals(0, out.column(c).asInstanceOf[IntVector].values(r))
      }
    }

  @Test def packedNullsGroupTogether(): Unit = {
    val schema = Schema(Field("x", DataType.LongType), Field("y", DataType.IntType))
    val codec = KeyCodec.forColumns(Array(0, 1), Array[DataType](DataType.LongType, DataType.IntType))
    val b = new ColumnarBatch(schema, 3)
    val xs = b.column(0).asInstanceOf[LongVector]
    val ys = b.column(1).asInstanceOf[IntVector]
    xs.setNull(0); ys.set(0, 5)
    xs.setNull(1); ys.set(1, 5)
    xs.set(2, 0L); ys.set(2, 5)
    b.setNumRows(3)
    val k0 = rowKey(codec, b, 0)
    val k1 = rowKey(codec, b, 1)
    val k2 = rowKey(codec, b, 2)
    assertEquals(k0, k1)
    assertEquals(k0.hashCode(), k1.hashCode())
    assertNotEquals(k0, k2) // NULL distinct from 0
  }

  @Test def packedBoxedAndDirectAgree(): Unit = {
    val schema = Schema(Field("x", DataType.LongType), Field("y", DataType.IntType))
    val codec = KeyCodec.forColumns(Array(0, 1), Array[DataType](DataType.LongType, DataType.IntType))
    val b = new ColumnarBatch(schema, 1)
    b.column(0).asInstanceOf[LongVector].set(0, 42L)
    b.column(1).asInstanceOf[IntVector].set(0, 7)
    b.setNumRows(1)
    val direct = rowKey(codec, b, 0)
    val boxed = codec.encodeBoxed(Array[Any](java.lang.Long.valueOf(42L), java.lang.Integer.valueOf(7)))
    assertEquals(direct, boxed)
    assertEquals(direct.hashCode(), boxed.hashCode())
  }

  @Test def packedDistinguishesColumnOrder(): Unit = {
    val schema = Schema(Field("a", DataType.IntType), Field("b", DataType.IntType))
    val codec = KeyCodec.forColumns(Array(0, 1), Array[DataType](DataType.IntType, DataType.IntType))
    val b = new ColumnarBatch(schema, 2)
    val xs = b.column(0).asInstanceOf[IntVector]
    val ys = b.column(1).asInstanceOf[IntVector]
    xs.set(0, 1); ys.set(0, 2)
    xs.set(1, 2); ys.set(1, 1)
    b.setNumRows(2)
    val k0 = rowKey(codec, b, 0)
    val k1 = rowKey(codec, b, 1)
    assertNotEquals(k0, k1)
  }

  // ---------------------------------------------------------------------------
  // ObjectArrayCodec: round-trip strings + binary + decimal + null, including
  // structural equality for distinct-instance strings (covers
  // "Equal-but-different-instance Strings hash to the same key" from the plan).
  // ---------------------------------------------------------------------------

  @Test def objectArrayRoundTripString(): Unit = {
    val schema = Schema(Field("s", DataType.StringType), Field("l", DataType.LongType))
    val codec = KeyCodec.forColumns(Array(0, 1), Array[DataType](DataType.StringType, DataType.LongType))
    assertTrue(codec.isInstanceOf[ObjectArrayCodec])
    val src = new ColumnarBatch(schema, 3)
    val ss = src.column(0).asInstanceOf[StringVector]
    val ls = src.column(1).asInstanceOf[LongVector]
    ss.set(0, "alice"); ls.set(0, 1L)
    ss.setNull(1);      ls.set(1, 2L)
    ss.set(2, "bob");   ls.setNull(2)
    src.setNumRows(3)

    val out = new ColumnarBatch(schema, 3); out.setNumRows(3)
    var r = 0
    while (r < 3) {
      val key = rowKey(codec, src, r)
      codec.decode(key, out, 0, r)
      r += 1
    }
    val oss = out.column(0).asInstanceOf[StringVector]
    val ols = out.column(1).asInstanceOf[LongVector]
    assertEquals("alice", oss.get(0));  assertEquals(1L, ols.values(0))
    assertTrue(oss.isNull(1));          assertEquals(2L, ols.values(1))
    assertEquals("bob", oss.get(2));    assertTrue(ols.isNull(2))
  }

  @Test def objectArrayDifferentInstanceStringsCompareEqual(): Unit = {
    val schema = Schema(Field("s", DataType.StringType))
    val codec = KeyCodec.forColumns(Array(0), Array[DataType](DataType.StringType))
    val src = new ColumnarBatch(schema, 2)
    val ss = src.column(0).asInstanceOf[StringVector]
    ss.set(0, new String("foo".toCharArray)) // forces a fresh String instance
    ss.set(1, "foo")
    src.setNumRows(2)
    val k0 = rowKey(codec, src, 0)
    val k1 = rowKey(codec, src, 1)
    assertEquals(k0, k1)
    assertEquals(k0.hashCode(), k1.hashCode())
  }

  @Test def objectArrayRoundTripBinary(): Unit = {
    val schema = Schema(Field("b", DataType.BinaryType))
    val codec = KeyCodec.forColumns(Array(0), Array[DataType](DataType.BinaryType))
    val src = new ColumnarBatch(schema, 1)
    src.column(0).asInstanceOf[BinaryVector].set(0, Array[Byte](7, 8, 9))
    src.setNumRows(1)
    val key = rowKey(codec, src, 0)

    val src2 = new ColumnarBatch(schema, 1)
    src2.column(0).asInstanceOf[BinaryVector].set(0, Array[Byte](7, 8, 9))
    src2.setNumRows(1)
    val key2 = rowKey(codec, src2, 0)
    assertEquals(key, key2)
    assertEquals(key.hashCode(), key2.hashCode())

    val out = new ColumnarBatch(schema, 1); out.setNumRows(1)
    codec.decode(key, out, 0, 0)
    val decoded = out.column(0).asInstanceOf[BinaryVector].get(0)
    assertArrayEquals(Array[Byte](7, 8, 9), decoded)
  }

  @Test def objectArrayRoundTripDecimal(): Unit = {
    val dt = DataType.DecimalType(10, 2)
    val schema = Schema(Field("d", dt))
    val codec = KeyCodec.forColumns(Array(0), Array[DataType](dt))
    val src = new ColumnarBatch(schema, 2)
    val dv = src.column(0).asInstanceOf[DecimalVector]
    dv.set(0, new java.math.BigDecimal("123.45"))
    dv.set(1, null)
    src.setNumRows(2)
    val k0 = rowKey(codec, src, 0)
    val k1 = rowKey(codec, src, 1)
    assertNotEquals(k0, k1)

    val out = new ColumnarBatch(schema, 2); out.setNumRows(2)
    codec.decode(k0, out, 0, 0)
    codec.decode(k1, out, 0, 1)
    val od = out.column(0).asInstanceOf[DecimalVector]
    assertEquals(new java.math.BigDecimal("123.45"), od.get(0))
    assertTrue(od.isNull(1))
  }

  /** A decimal key is its value, not its spelling: every scale of one value
    * encodes to one key, through the single-column codec and the multi-column
    * one, by the batch, boxed and scratch paths alike. The key decodes at the
    * column's declared scale when the value has one there, and otherwise
    * without its trailing zeros. `BigDecimal.equals` compares the scale too,
    * which made GROUP BY split 1.0 from 1.00 while `=` called them equal. */
  @Test def decimalKeysAreValuesNotSpellings(): Unit = {
    val dt = DataType.DecimalType(10, 3)
    val schema = Schema(Field("d", dt), Field("s", DataType.StringType))
    val codecs = Seq(
      KeyCodec.forColumns(Array(0), Array[DataType](dt)),
      KeyCodec.forColumns(Array(0, 1), Array[DataType](dt, DataType.StringType)))
    assertTrue(codecs(0).isInstanceOf[SingleObjectKeyCodec])
    assertTrue(codecs(1).isInstanceOf[ObjectArrayCodec])
    val classes = Seq(
      Seq("1", "1.0", "1.00", "1.000", "1.0000", "1E+0") -> "1.000",
      Seq("2.5", "2.50", "25E-1") -> "2.500",
      Seq("0", "0.0", "0E+3", "-0.000") -> "0.000",
      Seq("1.0005", "1.00050", "1.000500") -> "1.0005",
      Seq("-12345678901234567890.1", "-12345678901234567890.10") -> "-12345678901234567890.100")
    for (codec <- codecs) {
      val n = codec.numKeys
      def keyOf(spelling: String): (AnyRef, AnyRef, AnyRef) = {
        val b = new ColumnarBatch(schema, 1)
        b.column(0).asInstanceOf[DecimalVector].set(0, new java.math.BigDecimal(spelling))
        b.column(1).asInstanceOf[StringVector].set(0, "x")
        b.setNumRows(1)
        val scratch = codec.newScratch()
        codec.encodeIntoScratch(scratch, b, 0)
        (rowKey(codec, b, 0),
          codec.encodeBoxed(Array[Any](new java.math.BigDecimal(spelling), "x").take(n)),
          codec.ownFromScratch(scratch))
      }
      val representatives = classes.map { case (spellings, decoded) =>
        val keys = spellings.flatMap { sp => val (a, b, c) = keyOf(sp); Seq(a, b, c) }
        keys.foreach { k =>
          assertEquals(s"$codec ${spellings.head}", keys.head, k)
          assertEquals(s"$codec ${spellings.head} hash", keys.head.hashCode, k.hashCode)
        }
        val out = new ColumnarBatch(schema, 1); out.setNumRows(1)
        codec.decode(keys.head, out, 0, 0)
        assertEquals(s"$codec decodes ${spellings.head}", new java.math.BigDecimal(decoded),
          out.column(0).asInstanceOf[DecimalVector].get(0))
        keys.head
      }
      assertEquals(s"$codec keeps distinct values apart", classes.length, representatives.distinct.length)
    }
  }

  @Test def objectArrayBoxedAndDirectAgree(): Unit = {
    val schema = Schema(Field("s", DataType.StringType), Field("l", DataType.LongType))
    val codec = KeyCodec.forColumns(Array(0, 1), Array[DataType](DataType.StringType, DataType.LongType))
    val b = new ColumnarBatch(schema, 1)
    b.column(0).asInstanceOf[StringVector].set(0, "abc")
    b.column(1).asInstanceOf[LongVector].set(0, 99L)
    b.setNumRows(1)
    val direct = rowKey(codec, b, 0)
    val boxed = codec.encodeBoxed(Array[Any]("abc", java.lang.Long.valueOf(99L)))
    assertEquals(direct, boxed)
    assertEquals(direct.hashCode(), boxed.hashCode())
  }

  @Test def objectArrayDistinguishesColumnOrder(): Unit = {
    val schema = Schema(Field("a", DataType.StringType), Field("b", DataType.StringType))
    val codec = KeyCodec.forColumns(Array(0, 1), Array[DataType](DataType.StringType, DataType.StringType))
    val b = new ColumnarBatch(schema, 2)
    b.column(0).asInstanceOf[StringVector].set(0, "x")
    b.column(1).asInstanceOf[StringVector].set(0, "y")
    b.column(0).asInstanceOf[StringVector].set(1, "y")
    b.column(1).asInstanceOf[StringVector].set(1, "x")
    b.setNumRows(2)
    val k0 = rowKey(codec, b, 0)
    val k1 = rowKey(codec, b, 1)
    assertNotEquals(k0, k1)
  }

  // ---------------------------------------------------------------------------
  // HashMap usability: keys from distinct rows that should match really do
  // bucket together when used as java.util.HashMap keys (exercises hashCode +
  // equals in concert). This is the property both DistinctExec and
  // HashAggregateExec rely on.
  // ---------------------------------------------------------------------------

  @Test def packedKeysWorkAsHashMapKeys(): Unit = {
    val schema = Schema(Field("a", DataType.LongType), Field("b", DataType.IntType))
    val codec = KeyCodec.forColumns(Array(0, 1), Array[DataType](DataType.LongType, DataType.IntType))
    val b1 = new ColumnarBatch(schema, 1)
    b1.column(0).asInstanceOf[LongVector].set(0, 7L)
    b1.column(1).asInstanceOf[IntVector].set(0, 3)
    b1.setNumRows(1)
    val b2 = new ColumnarBatch(schema, 1)
    b2.column(0).asInstanceOf[LongVector].set(0, 7L)
    b2.column(1).asInstanceOf[IntVector].set(0, 3)
    b2.setNumRows(1)
    val map = new java.util.HashMap[AnyRef, Int]()
    map.put(rowKey(codec, b1, 0), 42)
    assertEquals(java.lang.Integer.valueOf(42), map.get(rowKey(codec, b2, 0)))
  }

  @Test def objectArrayKeysWorkAsHashMapKeys(): Unit = {
    val schema = Schema(Field("s", DataType.StringType), Field("l", DataType.LongType))
    val codec = KeyCodec.forColumns(Array(0, 1), Array[DataType](DataType.StringType, DataType.LongType))
    val b1 = new ColumnarBatch(schema, 1)
    b1.column(0).asInstanceOf[StringVector].set(0, "hi")
    b1.column(1).asInstanceOf[LongVector].set(0, 100L)
    b1.setNumRows(1)
    val b2 = new ColumnarBatch(schema, 1)
    b2.column(0).asInstanceOf[StringVector].set(0, new String("hi".toCharArray))
    b2.column(1).asInstanceOf[LongVector].set(0, 100L)
    b2.setNumRows(1)
    val map = new java.util.HashMap[AnyRef, Int]()
    map.put(rowKey(codec, b1, 0), 7)
    assertEquals(java.lang.Integer.valueOf(7), map.get(rowKey(codec, b2, 0)))
  }

  // ---------------------------------------------------------------------------
  // LongHashMap
  // ---------------------------------------------------------------------------

  @Test def longHashMapBasicPutAndGet(): Unit = {
    val m = new LongHashMap[String]()
    assertEquals(0, m.size)
    assertNull(m.get(42L))
    assertNull(m.put(42L, "answer"))
    assertEquals("answer", m.get(42L))
    assertEquals(1, m.size)
    assertEquals("answer", m.put(42L, "new"))
    assertEquals("new", m.get(42L))
    assertEquals(1, m.size)
  }

  @Test def longHashMapNullKey(): Unit = {
    val m = new LongHashMap[String]()
    assertNull(m.getNull)
    m.putNull("absent")
    assertEquals("absent", m.getNull)
    assertNull("the NULL key is no long key", m.get(0L))
    assertEquals(1, m.size)
  }

  @Test def longHashMapInsertionOrderPreserved(): Unit = {
    val m = new LongHashMap[String]()
    m.put(3L, "three")
    m.put(1L, "one")
    m.putNull("null")
    m.put(2L, "two")
    m.put(1L, "one-overwrite") // overwrite doesn't change position
    val pairs = m.iterator.toList
    assertEquals(4, pairs.size)
    assertEquals(java.lang.Long.valueOf(3L), pairs(0)._1); assertEquals("three", pairs(0)._2)
    assertEquals(java.lang.Long.valueOf(1L), pairs(1)._1); assertEquals("one-overwrite", pairs(1)._2)
    assertNull(pairs(2)._1);                                assertEquals("null", pairs(2)._2)
    assertEquals(java.lang.Long.valueOf(2L), pairs(3)._1); assertEquals("two", pairs(3)._2)
  }

  @Test def longHashMapResizesWithoutLosingEntries(): Unit = {
    // Force several resize cycles: 16 → 32 → 64 → 128 → 256.
    val m = new LongHashMap[java.lang.Long]()
    var i = 0L
    while (i < 200L) { m.put(i, java.lang.Long.valueOf(i * 10L)); i += 1L }
    assertEquals(200, m.size)
    i = 0L
    while (i < 200L) {
      assertEquals(s"key $i lookup", java.lang.Long.valueOf(i * 10L), m.get(i))
      i += 1L
    }
    // Insertion order preserved across resizes
    val keys = m.iterator.map(_._1.longValue).toList
    assertEquals((0L until 200L).toList, keys)
  }

  @Test def longHashMapHandlesNegativeAndExtremeKeys(): Unit = {
    val m = new LongHashMap[String]()
    m.put(0L, "zero")
    m.put(-1L, "neg-one")
    m.put(Long.MaxValue, "max")
    m.put(Long.MinValue, "min")
    m.put(1L, "one")
    assertEquals("zero", m.get(0L))
    assertEquals("neg-one", m.get(-1L))
    assertEquals("max", m.get(Long.MaxValue))
    assertEquals("min", m.get(Long.MinValue))
    assertEquals("one", m.get(1L))
    assertEquals(5, m.size)
  }

  @Test def longHashMapForEachAvoidsBoxing(): Unit = {
    val m = new LongHashMap[String]()
    m.put(10L, "a")
    m.put(20L, "b")
    m.putNull("c")
    m.put(30L, "d")
    val collected = scala.collection.mutable.ArrayBuffer.empty[(Boolean, Long, String)]
    m.forEach { (isNull, k, v) => collected += ((isNull, k, v)) }
    assertEquals(4, collected.size)
    assertEquals((false, 10L, "a"), collected(0))
    assertEquals((false, 20L, "b"), collected(1))
    assertEquals((true,   0L, "c"), collected(2))
    assertEquals((false, 30L, "d"), collected(3))
  }

  @Test def isLongFittableMatchesExpectedTypes(): Unit = {
    assertTrue(KeyCodec.isLongFittable(DataType.IntType))
    assertTrue(KeyCodec.isLongFittable(DataType.LongType))
    assertTrue(KeyCodec.isLongFittable(DataType.BooleanType))
    assertTrue(KeyCodec.isLongFittable(DataType.DateType))
    assertTrue(KeyCodec.isLongFittable(DataType.TimestampType))
    assertFalse(KeyCodec.isLongFittable(DataType.FloatType))
    assertFalse(KeyCodec.isLongFittable(DataType.DoubleType))
    assertFalse(KeyCodec.isLongFittable(DataType.StringType))
    assertFalse(KeyCodec.isLongFittable(DataType.BinaryType))
    assertFalse(KeyCodec.isLongFittable(DataType.DecimalType(10, 2)))
  }

  @Test def readAsLongRoundTripsThroughWriteLongTo(): Unit = {
    val schema = Schema(
      Field("i", DataType.IntType),
      Field("l", DataType.LongType),
      Field("b", DataType.BooleanType),
      Field("dt", DataType.DateType),
      Field("ts", DataType.TimestampType)
    )
    val src = new ColumnarBatch(schema, 1)
    src.column(0).asInstanceOf[IntVector].set(0, Int.MinValue)
    src.column(1).asInstanceOf[LongVector].set(0, Long.MaxValue)
    src.column(2).asInstanceOf[BooleanVector].set(0, true)
    src.column(3).asInstanceOf[DateVector].set(0, 12345)
    src.column(4).asInstanceOf[TimestampVector].set(0, 1700000000000000L)
    src.setNumRows(1)
    val dst = new ColumnarBatch(schema, 1); dst.setNumRows(1)
    var c = 0
    while (c < schema.length) {
      KeyCodec.writeLongTo(dst.column(c), 0, KeyCodec.readAsLong(src.column(c), 0))
      c += 1
    }
    assertEquals(Int.MinValue, dst.column(0).asInstanceOf[IntVector].values(0))
    assertEquals(Long.MaxValue, dst.column(1).asInstanceOf[LongVector].values(0))
    assertTrue(dst.column(2).asInstanceOf[BooleanVector].values(0))
    assertEquals(12345, dst.column(3).asInstanceOf[DateVector].values(0))
    assertEquals(1700000000000000L, dst.column(4).asInstanceOf[TimestampVector].values(0))
  }

  /** A key equals only a key of its own kind: a map holds one kind, so the
    * other is never asked, but `equals` answers it all the same. The empty
    * codec keys no column. (plans/testing/33, W2: no test asked.) */
  @Test def aKeyIsNoValueOfAnotherKind(): Unit = {
    val bytes = new BytesKey(Array[Byte](1))
    val objects = new ObjectArrayKey(Array[AnyRef]("a"))
    val single = new SingleObjectKey("a")
    assertFalse(bytes.equals("a"))
    assertFalse(objects.equals(single))
    assertFalse(single.equals(objects))
    assertEquals(0, EmptyKeyCodec.numKeys)
  }

  /** A map of longs is refused a capacity that is no power of two or a load
    * factor outside (0, 1). (plans/testing/33, W2) */
  @Test def aLongHashMapIsRefusedASizeItCannotHold(): Unit = {
    for ((capacity, load) <- Seq((0, 0.5f), (3, 0.5f), (16, 0f), (16, 1f)))
      assertThrows(s"$capacity, $load", classOf[IllegalArgumentException],
        () => { val _ = new LongHashMap[String](capacity, load) })
  }
}

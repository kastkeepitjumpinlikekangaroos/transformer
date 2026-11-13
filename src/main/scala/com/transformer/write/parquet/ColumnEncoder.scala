package com.transformer.write.parquet

import com.transformer.core._
import org.apache.parquet.bytes.{BytesInput, BytesUtils, HeapByteBufferAllocator}
import org.apache.parquet.column.{ColumnDescriptor, Encoding, ParquetProperties}
import org.apache.parquet.column.page.{DictionaryPage, PageWriter}
import org.apache.parquet.column.statistics.{SizeStatistics, Statistics}
import org.apache.parquet.column.values.rle.RunLengthBitPackingHybridEncoder
import org.apache.parquet.io.api.Binary
import org.apache.parquet.schema.PrimitiveType.PrimitiveTypeName

import java.nio.charset.StandardCharsets
import scala.annotation.nowarn

/** One column chunk of a row group, encoded a vector at a time into the pages
  * parquet-mr's own column writer makes of it (`ColumnWriterV1` under
  * `DefaultV1ValuesWriterFactory`), handed to its page store (`pages`), which
  * compresses them and writes their headers, CRCs, column and offset indexes:
  *
  *   - Data pages v1: no repetition levels (`BIT_PACKED`, none written), the
  *     definition levels of an OPTIONAL column in the RLE / bit-packed hybrid
  *     after their length in four bytes (`RLE`), then the values.
  *   - Values: BOOLEAN plain, bit-packed; FIXED_LEN_BYTE_ARRAY plain; any
  *     other type by a dictionary (`PLAIN_DICTIONARY`: the bit width in a
  *     byte, then each value's dictionary number in the hybrid), until the
  *     dictionary passes the dictionary page's size, from when the column is
  *     written plain; and plain from the start when the first page, as a
  *     dictionary, would not have been smaller than plain. A dictionary page,
  *     of the entries the dictionary-encoded pages used, closes the chunk.
  *   - A page ends once its values' plain size reaches nine tenths of the page
  *     size, or it holds the page row limit's rows (20,000), as parquet-mr's
  *     column store ends one.
  *   - Each page's statistics are parquet-mr's own (`Statistics.createStats`,
  *     min and max by the type's comparator, the NULLs counted), fed each
  *     distinct value of a dictionary-encoded page once and every value of a
  *     plain one: a minimum and a maximum do not change when a value comes
  *     again. Its size statistics count the levels and a BINARY's bytes.
  *   - A FLOAT's or DOUBLE's NaN is left out of a page's minimum and maximum,
  *     as the format's rule for writers says (decision 2 (a) of
  *     plans/testing/25): parquet-mr's comparator orders NaN above every
  *     number, so it was every such chunk's maximum. A page holding NaN and
  *     no other number has no bound, and is given to parquet-mr with no
  *     statistics, which leaves its chunk none and no column index: a column
  *     index could only call such a page one of NULLs.
  *
  * What parquet-mr's writer pays a call a value for (the level writers, the
  * value writer behind a fallback check, a statistics comparison, a size
  * statistics update, a dictionary keyed on `Binary`, hashed a byte at a
  * time) is a loop over the vector here, a dictionary keyed on the value
  * itself (a long, or a `String` whose hash it caches), and a comparison for
  * each value new to a page. */
private[parquet] final class ColumnEncoder(
    descriptor: ColumnDescriptor,
    dataType: DataType,
    name: String,
    pages: PageWriter,
    props: ParquetProperties) {

  import ColumnEncoder._

  private val primitive = descriptor.getPrimitiveType
  private val physical: PrimitiveTypeName = primitive.getPrimitiveTypeName
  private val optional: Boolean = descriptor.getMaxDefinitionLevel > 0
  private val fixedLength: Int = if (physical == PrimitiveTypeName.FIXED_LEN_BYTE_ARRAY) primitive.getTypeLength else 0

  // When a page ends: its values' plain size within a tenth of the page size,
  // or its rows at the limit.
  private val pageBytes: Long = props.getPageSizeThreshold - (props.getPageSizeThreshold * 0.1).toLong
  private val pageRowLimit: Int = props.getPageRowCountLimit
  private val maxDictionaryBytes: Long = props.getDictionaryPageSizeThreshold.toLong

  // The dictionary, for the types that have one: keyed on a long (an INT32,
  // INT64, FLOAT's or DOUBLE's bits), a string's content, or a byte array's.
  private val usesDictionary: Boolean =
    props.isDictionaryEnabled(descriptor) &&
      physical != PrimitiveTypeName.BOOLEAN && physical != PrimitiveTypeName.FIXED_LEN_BYTE_ARRAY
  private var longIds: LongIds = null
  private var binaryIds: BinaryIds = null
  if (usesDictionary) {
    if (physical == PrimitiveTypeName.BINARY) binaryIds = new BinaryIds(dataType == DataType.StringType)
    else longIds = new LongIds
  }
  private var dictionaryBytes = 0L
  // Whether the column is written plain from here on, whether a page was
  // written dictionary-encoded, and the dictionary's size when one last was.
  private var fellBack = !usesDictionary
  private var dictionaryUsed = false
  private var usedEntries = 0
  private var firstPage = true

  // The page being filled.
  private var rows = 0
  private var nulls = 0
  private val nullRows = new java.util.BitSet()
  private var plainSize = 0L
  private var binaryBytes = 0L
  private var ids = new Array[Int](1024)
  private var nids = 0
  private val plain = new LittleEndianBytes
  private var stats: Statistics[_] = Statistics.createStats(primitive)
  // The page each dictionary entry was last given to the statistics in.
  private var page = 1
  private var entryPage = new Array[Int](1024)
  // A BOOLEAN page's values seen, for its statistics.
  private var sawFalse = false
  private var sawTrue = false
  // Whether a FLOAT or DOUBLE page holds a NaN, which its statistics leave out.
  private var sawNaN = false

  /** The bytes held: the pages written, compressed, and the page being filled,
    * by its values' plain size, as parquet-mr's column store counts it. */
  def bufferedSize: Long = pages.getMemSize + plainSize + rows / 8

  /** The first `n` rows of `v`. */
  def write(v: ColumnVector, n: Int): Unit =
    if (v.isInstanceOf[NullVectorImpl]) {
      // A NULL-typed column, which a spill file stores as an all-NULL BOOLEAN
      // (`Spill.positionalSchema`), is a NULL a row whatever its declared type.
      var r = 0
      while (r < n) { addNull(); r += 1 }
    } else dataType match {
      case DataType.IntType =>
        val x = v.asInstanceOf[IntVector]
        writeInts(x.values, nullsOf(x.nulls), n)
      case DataType.DateType =>
        val x = v.asInstanceOf[DateVector]
        writeInts(x.values, nullsOf(x.nulls), n)
      case DataType.LongType =>
        val x = v.asInstanceOf[LongVector]
        writeLongs(x.values, nullsOf(x.nulls), n)
      case DataType.TimestampType =>
        val x = v.asInstanceOf[TimestampVector]
        writeLongs(x.values, nullsOf(x.nulls), n)
      case DataType.FloatType =>
        val x = v.asInstanceOf[FloatVector]
        val vals = x.values
        val ns = nullsOf(x.nulls)
        var r = 0
        while (r < n) {
          if (ns != null && ns.get(r)) addNull()
          else addLong(java.lang.Float.floatToIntBits(vals(r)).toLong)
          r += 1
        }
      case DataType.DoubleType =>
        val x = v.asInstanceOf[DoubleVector]
        val vals = x.values
        val ns = nullsOf(x.nulls)
        var r = 0
        while (r < n) {
          if (ns != null && ns.get(r)) addNull()
          else addLong(java.lang.Double.doubleToLongBits(vals(r)))
          r += 1
        }
      case DataType.BooleanType =>
        val x = v.asInstanceOf[BooleanVector]
        val vals = x.values
        val ns = nullsOf(x.nulls)
        var r = 0
        while (r < n) {
          if (ns != null && ns.get(r)) addNull() else addBoolean(vals(r))
          r += 1
        }
      case DataType.StringType =>
        val vals = v.asInstanceOf[StringVector].values
        var r = 0
        while (r < n) {
          val s = vals(r)
          if (s == null) addNull() else addString(s)
          r += 1
        }
      case DataType.BinaryType =>
        val vals = v.asInstanceOf[BinaryVector].values
        var r = 0
        while (r < n) {
          val b = vals(r)
          if (b == null) addNull() else addBytes(b)
          r += 1
        }
      case d: DataType.DecimalType =>
        val vals = v.asInstanceOf[DecimalVector].values
        var r = 0
        while (r < n) {
          val x = vals(r)
          if (x == null) addNull()
          else {
            val unscaled = ColumnEncoder.unscaledAtScale(x, d, name)
            physical match {
              case PrimitiveTypeName.INT32 => addLong(unscaled.intValue.toLong)
              case PrimitiveTypeName.INT64 => addLong(unscaled.longValue)
              case _ => addFixed(ColumnEncoder.signExtended(unscaled, fixedLength))
            }
          }
          r += 1
        }
      case other => throw new UnsupportedOperationException(s"Writing $other to Parquet not supported")
    }

  /** The last page, and the dictionary page if a page used the dictionary. */
  def finish(): Unit = {
    if (rows > 0) writePage()
    if (dictionaryUsed && usedEntries > 0) {
      val out = new LittleEndianBytes
      var id = 0
      while (id < usedEntries) { writePlainEntry(out, id); id += 1 }
      pages.writeDictionaryPage(new DictionaryPage(BytesInput.from(out.toByteArray), usedEntries, PlainDictionary))
    }
  }

  private def writeInts(vals: Array[Int], ns: java.util.BitSet, n: Int): Unit = {
    var r = 0
    while (r < n) {
      if (ns != null && ns.get(r)) addNull() else addLong(vals(r).toLong)
      r += 1
    }
  }

  private def writeLongs(vals: Array[Long], ns: java.util.BitSet, n: Int): Unit = {
    var r = 0
    while (r < n) {
      if (ns != null && ns.get(r)) addNull() else addLong(vals(r))
      r += 1
    }
  }

  private def nullsOf(b: java.util.BitSet): java.util.BitSet = if (b == null || b.isEmpty) null else b

  private def addNull(): Unit = {
    if (!optional)
      throw new IllegalStateException(s"Parquet column '$name' holds no NULL, and a row of it is NULL")
    nullRows.set(rows)
    nulls += 1
    stats.incrementNumNulls()
    endRow()
  }

  /** An INT32 or INT64 value, or a FLOAT's or DOUBLE's bits (`floatToIntBits`,
    * which writes every NaN as one, as parquet-mr's plain writer does). */
  private def addLong(key: Long): Unit = {
    plainSize += valueBytes
    if (!fellBack) {
      val id = longIds.idOf(key)
      if (longIds.isNew) {
        dictionaryBytes += valueBytes
        grow(id)
      }
      addId(id)
      if (dictionaryBytes > maxDictionaryBytes) fallBack()
    } else {
      writePlainLong(plain, key)
      updateStatsLong(key)
    }
    endRow()
  }

  private def addString(s: String): Unit = {
    if (!fellBack) {
      val id = binaryIds.idOfString(s)
      val entry = binaryIds.entry(id)
      plainSize += 4L + entry.length
      binaryBytes += entry.length
      if (binaryIds.isNew) {
        dictionaryBytes += 4L + entry.length
        grow(id)
      }
      addId(id)
      if (dictionaryBytes > maxDictionaryBytes) fallBack()
    } else {
      val b = Binary.fromConstantByteArray(s.getBytes(StandardCharsets.UTF_8))
      plainSize += 4L + b.length
      binaryBytes += b.length
      writePlainBinary(plain, b)
      stats.updateStats(b)
    }
    endRow()
  }

  private def addBytes(a: Array[Byte]): Unit = {
    plainSize += 4L + a.length
    binaryBytes += a.length
    if (!fellBack) {
      val id = binaryIds.idOfBytes(a)
      if (binaryIds.isNew) {
        dictionaryBytes += 4L + a.length
        grow(id)
      }
      addId(id)
      if (dictionaryBytes > maxDictionaryBytes) fallBack()
    } else {
      val b = Binary.fromConstantByteArray(a)
      writePlainBinary(plain, b)
      stats.updateStats(b)
    }
    endRow()
  }

  private def addFixed(a: Array[Byte]): Unit = {
    plainSize += fixedLength
    plain.write(a, 0, a.length)
    stats.updateStats(Binary.fromConstantByteArray(a))
    endRow()
  }

  private def addBoolean(b: Boolean): Unit = {
    plain.writeBit(b)
    plainSize = (plain.bits + 7) / 8
    if (b) { if (!sawTrue) { sawTrue = true; stats.updateStats(true) } }
    else if (!sawFalse) { sawFalse = true; stats.updateStats(false) }
    endRow()
  }

  /** Dictionary entry `id` as a value of the page: its number, and its value
    * to the page's statistics the first time the page meets it. */
  private def addId(id: Int): Unit = {
    if (nids == ids.length) ids = java.util.Arrays.copyOf(ids, nids * 2)
    ids(nids) = id
    nids += 1
    if (entryPage(id) != page) {
      entryPage(id) = page
      if (longIds != null) updateStatsLong(longIds.key(id))
      else stats.updateStats(binaryIds.entry(id))
    }
  }

  private def grow(id: Int): Unit =
    if (id >= entryPage.length) entryPage = java.util.Arrays.copyOf(entryPage, math.max(id + 1, entryPage.length * 2))

  private def endRow(): Unit = {
    rows += 1
    if (plainSize >= pageBytes || rows >= pageRowLimit) writePage()
  }

  /** The bytes a fixed-width value takes plain. */
  private val valueBytes: Long = physical match {
    case PrimitiveTypeName.INT32 | PrimitiveTypeName.FLOAT => 4L
    case PrimitiveTypeName.INT64 | PrimitiveTypeName.DOUBLE => 8L
    case _ => 0L
  }

  private def updateStatsLong(key: Long): Unit = physical match {
    case PrimitiveTypeName.INT32 => stats.updateStats(key.toInt)
    case PrimitiveTypeName.INT64 => stats.updateStats(key)
    case PrimitiveTypeName.FLOAT =>
      val f = java.lang.Float.intBitsToFloat(key.toInt)
      if (java.lang.Float.isNaN(f)) sawNaN = true else stats.updateStats(f)
    case PrimitiveTypeName.DOUBLE =>
      val d = java.lang.Double.longBitsToDouble(key)
      if (java.lang.Double.isNaN(d)) sawNaN = true else stats.updateStats(d)
    case other => throw new IllegalStateException(s"a long key for a $other column")
  }

  /** From now on plain: the page's dictionary numbers written plain, and the
    * dictionary dropped if no page used it. */
  private def fallBack(): Unit = {
    fellBack = true
    var i = 0
    while (i < nids) { writePlainEntry(plain, ids(i)); i += 1 }
    nids = 0
    if (usedEntries == 0) {
      longIds = null
      binaryIds = null
      dictionaryBytes = 0L
    }
  }

  private def writePlainEntry(out: LittleEndianBytes, id: Int): Unit =
    if (longIds != null) writePlainLong(out, longIds.key(id)) else writePlainBinary(out, binaryIds.entry(id))

  private def writePlainLong(out: LittleEndianBytes, key: Long): Unit =
    if (valueBytes == 4L) out.writeInt(key.toInt) else out.writeLong(key)

  private def writePlainBinary(out: LittleEndianBytes, b: Binary): Unit = {
    out.writeInt(b.length)
    val bytes = b.getBytesUnsafe
    out.write(bytes, 0, bytes.length)
  }

  private def writePage(): Unit = {
    var encoding = Encoding.PLAIN
    var values: BytesInput = null
    if (!fellBack) {
      val bitWidth = BytesUtils.getWidthFromMaxInt(dictionarySize - 1)
      val encoded = BytesInput.concat(BytesInput.from(Array[Byte](bitWidth.toByte)), hybrid(ids, nids, bitWidth))
      usedEntries = dictionarySize
      if (firstPage && encoded.size + dictionaryBytes >= plainSize) {
        // The first page as a dictionary would be no smaller than plain: the
        // column is written plain, and no page uses the dictionary.
        fallBack()
        values = BytesInput.from(plain.toByteArray)
      } else {
        values = encoded
        encoding = PlainDictionary
        dictionaryUsed = true
      }
    } else values = BytesInput.from(plain.toByteArray)
    val bytes =
      if (!optional) values
      else {
        val levels = definitionLevels()
        BytesInput.concat(BytesInput.fromInt(Math.toIntExact(levels.size)), levels, values)
      }
    val definition = new java.util.ArrayList[java.lang.Long]()
    if (optional) definition.add(nulls.toLong)
    definition.add((rows - nulls).toLong)
    val repetition = new java.util.ArrayList[java.lang.Long]()
    repetition.add(rows.toLong)
    val sizes = new SizeStatistics(primitive, if (physical == PrimitiveTypeName.BINARY) binaryBytes else 0L,
      repetition, definition)
    // A page of NaN and no other number has no bound: no statistics.
    val bounded: Statistics[_] = if (sawNaN && !stats.hasNonNullValue) null else stats
    pages.writePage(bytes, rows, rows, bounded, sizes, NoLevels, if (optional) Encoding.RLE else NoLevels, encoding)
    rows = 0
    nulls = 0
    nullRows.clear()
    plainSize = 0L
    binaryBytes = 0L
    nids = 0
    plain.reset()
    stats = Statistics.createStats(primitive)
    page += 1
    sawFalse = false
    sawTrue = false
    sawNaN = false
    firstPage = false
  }

  private def dictionarySize: Int = if (longIds != null) longIds.size else binaryIds.size

  /** The page's definition levels in the hybrid encoding: 1 a value, 0 a
    * NULL; one run when the page holds no NULL. */
  private def definitionLevels(): BytesInput =
    if (nulls == 0) {
      val out = new LittleEndianBytes
      out.writeUnsignedVarInt(rows << 1)
      out.writeByte(1)
      BytesInput.from(out.toByteArray)
    } else {
      val levels = new Array[Int](rows)
      var r = 0
      while (r < rows) { levels(r) = if (nullRows.get(r)) 0 else 1; r += 1 }
      hybrid(levels, rows, 1)
    }

  /** The first `n` of `vals` in the RLE / bit-packed hybrid at `bitWidth`:
    * the encoder's own buffer, which the page store reads as it compresses
    * the page, before the encoder is dropped. The encoder's buffer starts at
    * [[HybridSlabBytes]] and grows in slabs toward the page size, a hint it
    * refuses below its first slab: a page of fewer bytes (`PageSizes` takes
    * one from a byte) gives it the first slab as its hint, which changes no
    * byte it writes. */
  private def hybrid(vals: Array[Int], n: Int, bitWidth: Int): BytesInput = {
    val encoder = new RunLengthBitPackingHybridEncoder(bitWidth, HybridSlabBytes,
      math.max(HybridSlabBytes, props.getPageSizeThreshold), Allocator)
    var i = 0
    while (i < n) { encoder.writeInt(vals(i)); i += 1 }
    encoder.toBytes
  }
}

private[parquet] object ColumnEncoder {

  private val Allocator = new HeapByteBufferAllocator

  /** The first buffer of a hybrid encoder: parquet-mr's own writers' least
    * slab (`CapacityByteArrayOutputStream`'s heuristic's floor). */
  private val HybridSlabBytes: Int = 64

  // The encodings parquet-mr's data pages v1 writer labels pages with, as we
  // label ours: PLAIN_DICTIONARY for a dictionary page and the data pages
  // using it, BIT_PACKED for levels a column does not have. Both are
  // deprecated for data pages v2, which we do not write.
  @nowarn("cat=deprecation")
  private val PlainDictionary: Encoding = Encoding.PLAIN_DICTIONARY
  @nowarn("cat=deprecation")
  private val NoLevels: Encoding = Encoding.BIT_PACKED

  /** `v`'s unscaled value at the column's declared scale. A column does not
    * hold every value at its declared scale, and parquet stores one scale per
    * column, so a value is written there when it can be exactly (1.5 as 1.50)
    * and otherwise fails the write: rounding would store a number other than
    * the one the query produced, and a value with more digits than the
    * precision would be no DECIMAL of that type for any reader. */
  def unscaledAtScale(v: java.math.BigDecimal, d: DataType.DecimalType, column: String): java.math.BigInteger = {
    val atScale =
      try v.setScale(d.scale)
      catch {
        case _: ArithmeticException => throw new ArithmeticException(
          s"Cannot write ${v.toPlainString} to parquet column '$column', a $d, without rounding it")
      }
    if (atScale.precision > d.precision) throw new ArithmeticException(
      s"Cannot write ${v.toPlainString} to parquet column '$column': a $d holds ${d.precision} digits")
    atScale.unscaledValue
  }

  /** `unscaled`'s two's-complement big-endian bytes, sign-extended to `len`:
    * a FIXED_LEN_BYTE_ARRAY decimal. */
  def signExtended(unscaled: java.math.BigInteger, len: Int): Array[Byte] = {
    val raw = unscaled.toByteArray
    if (raw.length == len) raw
    else {
      val out = new Array[Byte](len)
      val pad: Byte = if (unscaled.signum < 0) -1 else 0
      java.util.Arrays.fill(out, 0, len - raw.length, pad)
      System.arraycopy(raw, 0, out, len - raw.length, raw.length)
      out
    }
  }

  /** A dictionary of longs: each key's number, in the order first met. */
  final class LongIds {
    private var keys = new Array[Long](16)
    private var slots = { val a = new Array[Int](32); java.util.Arrays.fill(a, -1); a }
    var size = 0
    /** Whether the last [[idOf]] added its key. */
    var isNew = false

    def key(id: Int): Long = keys(id)

    def idOf(k: Long): Int = {
      val mask = slots.length - 1
      var s = mix(k) & mask
      while (true) {
        val id = slots(s)
        if (id < 0) {
          if (size == keys.length) keys = java.util.Arrays.copyOf(keys, size * 2)
          keys(size) = k
          slots(s) = size
          size += 1
          isNew = true
          if (size * 2 > slots.length) rehash()
          return size - 1
        }
        if (keys(id) == k) { isNew = false; return id }
        s = (s + 1) & mask
      }
      -1
    }

    private def rehash(): Unit = {
      slots = new Array[Int](slots.length * 2)
      java.util.Arrays.fill(slots, -1)
      val mask = slots.length - 1
      var id = 0
      while (id < size) {
        var s = mix(keys(id)) & mask
        while (slots(s) >= 0) s = (s + 1) & mask
        slots(s) = id
        id += 1
      }
    }
  }

  /** A dictionary of strings' or byte arrays' contents: each one's number, in
    * the order first met, and its bytes as the `Binary` the dictionary page,
    * a plain page and the statistics take. A string is found first by
    * identity: a row group's rows share their dictionary's instances. */
  final class BinaryIds(strings: Boolean) {
    private var keys = new Array[AnyRef](16)
    private var hashes = new Array[Int](16)
    private var entries = new Array[Binary](16)
    private var slots = { val a = new Array[Int](32); java.util.Arrays.fill(a, -1); a }
    private var lastKey: AnyRef = null
    private var lastId = -1
    var size = 0
    var isNew = false

    def entry(id: Int): Binary = entries(id)

    def idOfString(s: String): Int =
      if (s eq lastKey) { isNew = false; lastId }
      else {
        val id = find(s, s.hashCode)
        lastKey = s
        lastId = id
        id
      }

    def idOfBytes(a: Array[Byte]): Int = find(a, java.util.Arrays.hashCode(a))

    private def same(x: AnyRef, y: AnyRef): Boolean =
      (x eq y) || (if (strings) x.asInstanceOf[String].equals(y)
                   else java.util.Arrays.equals(x.asInstanceOf[Array[Byte]], y.asInstanceOf[Array[Byte]]))

    private def find(k: AnyRef, h: Int): Int = {
      val mask = slots.length - 1
      var s = mix(h.toLong) & mask
      while (true) {
        val id = slots(s)
        if (id < 0) {
          if (size == keys.length) {
            keys = java.util.Arrays.copyOf(keys, size * 2)
            hashes = java.util.Arrays.copyOf(hashes, size * 2)
            entries = java.util.Arrays.copyOf(entries, size * 2)
          }
          keys(size) = k
          hashes(size) = h
          entries(size) =
            if (strings) Binary.fromConstantByteArray(k.asInstanceOf[String].getBytes(StandardCharsets.UTF_8))
            else Binary.fromConstantByteArray(k.asInstanceOf[Array[Byte]])
          slots(s) = size
          size += 1
          isNew = true
          if (size * 2 > slots.length) rehash()
          return size - 1
        }
        if (hashes(id) == h && same(keys(id), k)) { isNew = false; return id }
        s = (s + 1) & mask
      }
      -1
    }

    private def rehash(): Unit = {
      slots = new Array[Int](slots.length * 2)
      java.util.Arrays.fill(slots, -1)
      val mask = slots.length - 1
      var id = 0
      while (id < size) {
        var s = mix(hashes(id).toLong) & mask
        while (slots(s) >= 0) s = (s + 1) & mask
        slots(s) = id
        id += 1
      }
    }
  }

  /** A slot for a hash: Murmur3's 64-bit finalizer, folded to an int. */
  private def mix(x: Long): Int = {
    var z = x
    z = (z ^ (z >>> 33)) * 0xff51afd7ed558ccdL
    z = (z ^ (z >>> 33)) * 0xc4ceb9fe1a85ec53L
    z = z ^ (z >>> 33)
    (z ^ (z >>> 32)).toInt
  }

  /** A growing byte array written little-endian, and a BOOLEAN page's bits,
    * least significant first. */
  final class LittleEndianBytes {
    private var buf = new Array[Byte](256)
    private var len = 0
    /** Bits written by [[writeBit]]. */
    var bits = 0

    private def room(n: Int): Unit =
      if (len + n > buf.length) buf = java.util.Arrays.copyOf(buf, math.max(len + n, buf.length * 2))

    def writeByte(b: Int): Unit = { room(1); buf(len) = b.toByte; len += 1 }

    def writeInt(v: Int): Unit = {
      room(4)
      buf(len) = v.toByte
      buf(len + 1) = (v >>> 8).toByte
      buf(len + 2) = (v >>> 16).toByte
      buf(len + 3) = (v >>> 24).toByte
      len += 4
    }

    def writeLong(v: Long): Unit = {
      room(8)
      var i = 0
      while (i < 8) { buf(len + i) = (v >>> (8 * i)).toByte; i += 1 }
      len += 8
    }

    def write(a: Array[Byte], off: Int, n: Int): Unit = {
      room(n)
      System.arraycopy(a, off, buf, len, n)
      len += n
    }

    def writeUnsignedVarInt(v: Int): Unit = {
      var x = v
      while ((x & ~0x7f) != 0) { writeByte((x & 0x7f) | 0x80); x >>>= 7 }
      writeByte(x)
    }

    def writeBit(b: Boolean): Unit = {
      if ((bits & 7) == 0) { room(1); buf(len) = 0; len += 1 }
      if (b) buf(len - 1) = (buf(len - 1) | (1 << (bits & 7))).toByte
      bits += 1
    }

    def toByteArray: Array[Byte] = java.util.Arrays.copyOf(buf, len)

    def reset(): Unit = { len = 0; bits = 0 }
  }
}

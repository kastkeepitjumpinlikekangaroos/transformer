package com.transformer.read.parquet

import com.transformer.core._

import org.apache.parquet.bytes.{ByteBufferInputStream, BytesInput}
import org.apache.parquet.column.{ColumnDescriptor, Encoding, ValuesType}
import org.apache.parquet.column.page.{DataPageV1, DataPageV2, PageReader}
import org.apache.parquet.column.values.ValuesReader
import org.apache.parquet.column.values.bitpacking.{BytePacker, Packer}
import org.apache.parquet.schema.LogicalTypeAnnotation.TimeUnit
import org.apache.parquet.schema.PrimitiveType.PrimitiveTypeName

import java.nio.{ByteBuffer, ByteOrder}
import java.nio.charset.{CharacterCodingException, CharsetDecoder, StandardCharsets}

import scala.annotation.nowarn

/** One column chunk of a row group, read into [[ColumnVector]]s a batch at a
  * time.
  *
  * parquet-mr reads the chunk's pages, decompressing each and checking its
  * checksum; everything after that is decoded here, in bulk: a page's
  * definition levels and its dictionary indices a run at a time (Parquet's
  * RLE / bit-packing hybrid), a PLAIN page's fixed-width values copied out of
  * its bytes a range at a time, and a dictionary page's values turned into the
  * engine's once a chunk, so a dictionary-encoded string column is one shared
  * `String` for each of its distinct values, gathered by index, and never a
  * `String` a row. The encodings few writers use (the DELTA ones,
  * BYTE_STREAM_SPLIT) are read through parquet-mr's own value readers, a value
  * at a time.
  *
  * Only flat columns reach here ([[ParquetColumns.decoding]] refuses the
  * rest), so the chunk has no repetition levels, its definition levels are 0
  * (NULL) or 1, and each page holds one value for each of its rows, NULL or
  * not.
  *
  * A page that does not decode throws: the bytes run out before the values,
  * a run claims more than the page holds, a dictionary index is past the
  * dictionary. [[ParquetPartitionIterator]] turns that into its refusal of the
  * page. A value the engine has no value for fails in the reader's own words,
  * as before.
  *
  * Reads one partition's file on one thread at a time.
  */
private[parquet] final class ColumnChunkReader(
    pages: PageReader,
    descriptor: ColumnDescriptor,
    decoding: ParquetColumns.Decoding,
    fileLabel: String,
    columnName: String,
    strictUtf8: () => CharsetDecoder
) {
  import ColumnChunkReader._

  private val physical: PrimitiveTypeName = descriptor.getPrimitiveType.getPrimitiveTypeName
  private val maxDef: Int = descriptor.getMaxDefinitionLevel
  private val levelWidth: Int = 32 - Integer.numberOfLeadingZeros(maxDef)

  // The chunk's dictionary, read as the chunk is opened, as parquet-mr does,
  // so a dictionary page that does not decode fails the row group's opening.
  // PLAIN_DICTIONARY is deprecated for writers, but files written before
  // parquet 2.0 mark their dictionary pages so.
  @nowarn("cat=deprecation")
  private val dictionary: ChunkDictionary = {
    val page = pages.readDictionaryPage()
    if (page == null) null
    else {
      page.getEncoding match {
        case Encoding.PLAIN | Encoding.PLAIN_DICTIONARY => ()
        case other => throw new ParquetReader.Malformed("dictionary-encoding", s"a dictionary page encoded $other")
      }
      val bytes = PageBytes.of(page.getBytes)
      new ChunkDictionary(physical, descriptor.getPrimitiveType.getTypeLength, bytes, page.getDictionarySize)
    }
  }

  // The page being read: how many of its rows are left, its definition
  // levels and its values.
  private var pageRowsLeft: Int = 0
  private var levels: Levels = _
  private var values: Values = _
  private val rleLevels = new RleLevels
  private val plain = new PlainValues(physical, descriptor.getPrimitiveType.getTypeLength)
  private lazy val dictionaryValues = new DictionaryValues(dictionary)

  // A segment's definition levels, and its non-NULL values packed together
  // before they are spread over its rows.
  private var defs: Array[Int] = new Array[Int](0)
  private var packed: ColumnVector = _
  private var ints: Array[Int] = new Array[Int](0)
  private var longs: Array[Long] = new Array[Long](0)
  private var slices: Slices = _

  /** Read the next `n` rows of the chunk into rows `at` to `at + n - 1` of
    * `vec`, a vector of the decoding's type freshly allocated (its NULL bits
    * clear). `firstRow` is the file row, counted from 0, of `vec`'s row 0, for
    * a refusal naming a value's row. */
  def read(vec: ColumnVector, at: Int, n: Int, firstRow: Long): Unit = {
    var done = 0
    while (done < n) {
      if (pageRowsLeft == 0) nextPage()
      val k = math.min(n - done, pageRowsLeft)
      segment(vec, at + done, k, firstRow)
      done += k
      pageRowsLeft -= k
    }
  }

  /** Rows `at` to `at + k - 1` of `vec` from the page being read. */
  private def segment(vec: ColumnVector, at: Int, k: Int, firstRow: Long): Unit = {
    if (k == 0) return
    if (maxDef == 0 || levels.skipIfAll(k, maxDef)) {
      decodeValues(vec, at, k)
      if (decoding == ParquetColumns.Decoding.BinaryText) checkText(vec, at, k, allDefined = true, firstRow)
    } else {
      if (defs.length < k) defs = new Array[Int](math.max(k, ColumnarBatch.DefaultCapacity))
      levels.read(defs, 0, k)
      var m = 0
      var i = 0
      while (i < k) { if (defs(i) == maxDef) m += 1; i += 1 }
      if (m == k) decodeValues(vec, at, k)
      else if (m == 0) { i = 0; while (i < k) { vec.setNull(at + i); i += 1 } }
      else {
        if (packed == null || packed.capacity < m)
          packed = ColumnVector.allocate(decoding.dataType, math.max(m, ColumnarBatch.DefaultCapacity))
        decodeValues(packed, 0, m)
        spread(packed, vec, at, k)
      }
      if (decoding == ParquetColumns.Decoding.BinaryText) checkText(vec, at, k, allDefined = m == k, firstRow)
    }
  }

  /** The next `m` values of the page, every one non-NULL, into rows `at` to
    * `at + m - 1` of `vec`. */
  private def decodeValues(vec: ColumnVector, at: Int, m: Int): Unit = {
    import ParquetColumns.Decoding
    decoding match {
      case Decoding.Ints | Decoding.UnsignedNarrowInts => values.ints(vec.asInstanceOf[IntVector].values, at, m)
      case Decoding.Dates => values.ints(vec.asInstanceOf[DateVector].values, at, m)
      case Decoding.UnsignedInts =>
        val src = intScratch(m)
        values.ints(src, 0, m)
        val out = vec.asInstanceOf[LongVector].values
        var i = 0
        while (i < m) { out(at + i) = Integer.toUnsignedLong(src(i)); i += 1 }
      case Decoding.IntDecimals(_, scale) =>
        val src = intScratch(m)
        values.ints(src, 0, m)
        val out = vec.asInstanceOf[DecimalVector].values
        var i = 0
        while (i < m) { out(at + i) = java.math.BigDecimal.valueOf(src(i).toLong, scale); i += 1 }
      case Decoding.Longs => values.longs(vec.asInstanceOf[LongVector].values, at, m)
      case Decoding.UnsignedLongs =>
        val src = longScratch(m)
        values.longs(src, 0, m)
        val out = vec.asInstanceOf[DecimalVector].values
        var i = 0
        while (i < m) {
          val bits = src(i)
          out(at + i) =
            if (bits >= 0L) java.math.BigDecimal.valueOf(bits)
            else new java.math.BigDecimal(java.math.BigInteger.valueOf(bits).add(ParquetPartitionIterator.TwoTo64))
          i += 1
        }
      case Decoding.LongDecimals(_, scale) =>
        val src = longScratch(m)
        values.longs(src, 0, m)
        val out = vec.asInstanceOf[DecimalVector].values
        var i = 0
        while (i < m) { out(at + i) = java.math.BigDecimal.valueOf(src(i), scale); i += 1 }
      case Decoding.Timestamps(unit) =>
        val out = vec.asInstanceOf[TimestampVector].values
        values.longs(out, at, m)
        unit match {
          case TimeUnit.MICROS => ()
          case TimeUnit.MILLIS =>
            var i = 0
            while (i < m) {
              val millis = out(at + i)
              if (millis > ParquetPartitionIterator.MaxMillis || millis < ParquetPartitionIterator.MinMillis)
                throw new ParquetReader.OutOfRange(
                  s"Parquet file '$fileLabel' column '$columnName' holds TIMESTAMP(MILLIS) " +
                    s"$millis, which is past the range of a timestamp in microseconds")
              out(at + i) = millis * 1000L
              i += 1
            }
          case TimeUnit.NANOS =>
            var i = 0
            while (i < m) { out(at + i) = Math.floorDiv(out(at + i), 1000L); i += 1 }
        }
      case Decoding.Int96Timestamps =>
        val s = sliceScratch(m)
        values.binaries(s, m)
        val out = vec.asInstanceOf[TimestampVector].values
        var i = 0
        while (i < m) {
          out(at + i) =
            try ParquetPartitionIterator.int96ToMicros(s.bytes(i))
            catch {
              case e: ArithmeticException => throw new ParquetReader.OutOfRange(
                s"Parquet file '$fileLabel' column '$columnName' holds an ${e.getMessage}, " +
                  "which is past the range of a timestamp in microseconds")
            }
          i += 1
        }
      case Decoding.Floats => values.floats(vec.asInstanceOf[FloatVector].values, at, m)
      case Decoding.HalfFloats =>
        val s = sliceScratch(m)
        values.binaries(s, m)
        val out = vec.asInstanceOf[FloatVector].values
        var i = 0
        while (i < m) {
          if (s.lengths(i) != 2) throw new ParquetReader.Malformed("float16-length", s"a FLOAT16 of ${s.lengths(i)} bytes")
          val a = s.arrays(i)
          val o = s.offsets(i)
          out(at + i) = java.lang.Float.float16ToFloat(((a(o + 1) & 0xff) << 8 | (a(o) & 0xff)).toShort)
          i += 1
        }
      case Decoding.Doubles => values.doubles(vec.asInstanceOf[DoubleVector].values, at, m)
      case Decoding.Booleans => values.booleans(vec.asInstanceOf[BooleanVector].values, at, m)
      case Decoding.Strings =>
        values.objects(vec.asInstanceOf[StringVector].values.asInstanceOf[Array[AnyRef]], at, m, LenientText)
      case Decoding.BinaryText =>
        values.objects(vec.asInstanceOf[StringVector].values.asInstanceOf[Array[AnyRef]], at, m, strictText)
      case Decoding.Bytes =>
        values.objects(vec.asInstanceOf[BinaryVector].values.asInstanceOf[Array[AnyRef]], at, m, CopiedBytes)
      case Decoding.ByteDecimals(_, scale) =>
        values.objects(vec.asInstanceOf[DecimalVector].values.asInstanceOf[Array[AnyRef]], at, m, byteDecimal(scale))
    }
  }

  /** Spread `src`'s values, packed together, over the rows `at` to
    * `at + k - 1` of `dst` whose definition level (`defs`) says they hold one;
    * the rest are NULL. */
  private def spread(src: ColumnVector, dst: ColumnVector, at: Int, k: Int): Unit = {
    val d = defs
    val full = maxDef
    (src, dst) match {
      case (s: IntVector, o: IntVector) =>
        var j = 0; var i = 0
        while (i < k) { if (d(i) == full) { o.values(at + i) = s.values(j); j += 1 } else o.setNull(at + i); i += 1 }
      case (s: LongVector, o: LongVector) =>
        var j = 0; var i = 0
        while (i < k) { if (d(i) == full) { o.values(at + i) = s.values(j); j += 1 } else o.setNull(at + i); i += 1 }
      case (s: FloatVector, o: FloatVector) =>
        var j = 0; var i = 0
        while (i < k) { if (d(i) == full) { o.values(at + i) = s.values(j); j += 1 } else o.setNull(at + i); i += 1 }
      case (s: DoubleVector, o: DoubleVector) =>
        var j = 0; var i = 0
        while (i < k) { if (d(i) == full) { o.values(at + i) = s.values(j); j += 1 } else o.setNull(at + i); i += 1 }
      case (s: BooleanVector, o: BooleanVector) =>
        var j = 0; var i = 0
        while (i < k) { if (d(i) == full) { o.values(at + i) = s.values(j); j += 1 } else o.setNull(at + i); i += 1 }
      case (s: DateVector, o: DateVector) =>
        var j = 0; var i = 0
        while (i < k) { if (d(i) == full) { o.values(at + i) = s.values(j); j += 1 } else o.setNull(at + i); i += 1 }
      case (s: TimestampVector, o: TimestampVector) =>
        var j = 0; var i = 0
        while (i < k) { if (d(i) == full) { o.values(at + i) = s.values(j); j += 1 } else o.setNull(at + i); i += 1 }
      case (s: StringVector, o: StringVector) =>
        var j = 0; var i = 0
        while (i < k) { if (d(i) == full) { o.values(at + i) = s.values(j); j += 1 } else o.setNull(at + i); i += 1 }
      case (s: BinaryVector, o: BinaryVector) =>
        var j = 0; var i = 0
        while (i < k) { if (d(i) == full) { o.values(at + i) = s.values(j); j += 1 } else o.setNull(at + i); i += 1 }
      case (s: DecimalVector, o: DecimalVector) =>
        var j = 0; var i = 0
        while (i < k) { if (d(i) == full) { o.values(at + i) = s.values(j); j += 1 } else o.setNull(at + i); i += 1 }
      case _ => throw new IllegalStateException(s"no spread from ${src.getClass.getName} to ${dst.getClass.getName}")
    }
  }

  /** A `binaryAsString` column's values are UTF-8, strictly: a value that is
    * not decodes to no string ([[strictText]]), which fails the read at its
    * row. */
  private def checkText(vec: ColumnVector, at: Int, k: Int, allDefined: Boolean, firstRow: Long): Unit = {
    val v = vec.asInstanceOf[StringVector].values
    var i = 0
    while (i < k) {
      if (v(at + i) == null && (allDefined || defs(i) == maxDef))
        throw new ParquetReader.Unreadable(
          s"Parquet file '$fileLabel' column '$columnName' row ${firstRow + at + i + 1} is " +
            "not valid UTF-8, which binaryAsString reads the column as", null)
      i += 1
    }
  }

  private val strictText: Conversion = new Conversion {
    def apply(a: Array[Byte], off: Int, len: Int): AnyRef =
      try strictUtf8().decode(ByteBuffer.wrap(a, off, len)).toString
      catch { case _: CharacterCodingException => null }
  }

  private def byteDecimal(scale: Int): Conversion = new Conversion {
    def apply(a: Array[Byte], off: Int, len: Int): AnyRef = {
      if (len == 0) throw new ParquetReader.Unreadable(
        s"Parquet file '$fileLabel' column '$columnName' holds a DECIMAL with no bytes", null)
      // BigInteger reads big-endian two's complement and copies what it keeps.
      new java.math.BigDecimal(new java.math.BigInteger(a, off, len), scale)
    }
  }

  private def intScratch(m: Int): Array[Int] = {
    if (ints.length < m) ints = new Array[Int](math.max(m, ColumnarBatch.DefaultCapacity))
    ints
  }

  private def longScratch(m: Int): Array[Long] = {
    if (longs.length < m) longs = new Array[Long](math.max(m, ColumnarBatch.DefaultCapacity))
    longs
  }

  private def sliceScratch(m: Int): Slices = {
    if (slices == null || slices.capacity < m) slices = new Slices(math.max(m, ColumnarBatch.DefaultCapacity))
    slices
  }

  /** Open the chunk's next data page: its definition levels and its values,
    * each read as its encoding says. */
  private def nextPage(): Unit = {
    val page = pages.readPage()
    if (page == null)
      throw new ParquetReader.Malformed("chunk-ends-early", "the column chunk ends before its row group's last row")
    page match {
      case p: DataPageV1 =>
        val bytes = PageBytes.of(p.getBytes)
        var from = bytes.from
        if (maxDef > 0) p.getDlEncoding match {
          case Encoding.RLE =>
            val length = PageBytes.intAt(bytes.array, from, bytes.until)
            from += 4
            if (length < 0 || length > bytes.until - from)
              throw new ParquetReader.Malformed("levels-length",
                s"its definition levels give $length bytes, where the page holds ${bytes.until - from}")
            rleLevels.reset(bytes.array, from, from + length, levelWidth)
            levels = rleLevels
            from += length
          case other =>
            // BIT_PACKED, which only old writers used: parquet-mr's reader,
            // which takes the bytes it needs off the front of the page.
            val reader = other.getValuesReader(descriptor, ValuesType.DEFINITION_LEVEL)
            val in = ByteBufferInputStream.wrap(ByteBuffer.wrap(bytes.array, from, bytes.until - from))
            reader.initFromPage(p.getValueCount, in)
            from = bytes.until - in.available()
            levels = new LibraryLevels(reader)
        }
        values = valuesOf(p.getValueEncoding, bytes.array, from, bytes.until, p.getValueCount)
      case p: DataPageV2 =>
        if (maxDef > 0) {
          val d = PageBytes.of(p.getDefinitionLevels)
          rleLevels.reset(d.array, d.from, d.until, levelWidth)
          levels = rleLevels
        }
        val data = PageBytes.of(p.getData)
        values = valuesOf(p.getDataEncoding, data.array, data.from, data.until, p.getValueCount)
      case other => throw new IllegalStateException(s"a data page of ${other.getClass.getName}")
    }
    pageRowsLeft = page.getValueCount
  }

  /** The reader of a page's values, encoded `encoding`, in `buf` from `from`
    * to `until`. PLAIN_DICTIONARY is deprecated for writers, but files written
    * before parquet 2.0 mark their dictionary-encoded pages so. */
  @nowarn("cat=deprecation")
  private def valuesOf(encoding: Encoding, buf: Array[Byte], from: Int, until: Int, count: Int): Values =
    encoding match {
      case Encoding.PLAIN =>
        plain.reset(buf, from, until)
        plain
      case Encoding.PLAIN_DICTIONARY | Encoding.RLE_DICTIONARY =>
        if (dictionary == null)
          throw new ParquetReader.Malformed("dictionary-missing", "a dictionary-encoded page in a chunk with no dictionary")
        // A page of NULLs alone may have no bytes at all; any value read
        // from it then fails, as it should.
        val width = if (from < until) buf(from) & 0xff else 0
        if (width > 32) throw new ParquetReader.Malformed("dictionary-index-width", s"dictionary indices of $width bits")
        dictionaryValues.reset(buf, math.min(from + 1, until), until, width)
        dictionaryValues
      case Encoding.RLE if physical == PrimitiveTypeName.BOOLEAN =>
        val length = PageBytes.intAt(buf, from, until)
        if (length < 0 || length > until - from - 4)
          throw new ParquetReader.Malformed("booleans-length", s"its booleans give $length bytes, where the page holds ${until - from - 4}")
        val rle = new RleBooleans
        rle.reset(buf, from + 4, from + 4 + length)
        rle
      // The delta encodings through parquet-mr's readers, which allocate
      // what a stream's header says before reading it: each stream is walked
      // first (`Deltas.end`). DELTA_BYTE_ARRAY is put together here, each
      // value's prefix checked against the value before it.
      case Encoding.DELTA_BYTE_ARRAY =>
        val _ = Deltas.end(buf, Deltas.end(buf, from, until, count), until, count)
        val in = ByteBufferInputStream.wrap(ByteBuffer.wrap(buf, from, until - from))
        val prefixes = new org.apache.parquet.column.values.delta.DeltaBinaryPackingValuesReader
        prefixes.initFromPage(count, in)
        val suffixes = new org.apache.parquet.column.values.deltalengthbytearray.DeltaLengthByteArrayValuesReader
        suffixes.initFromPage(count, in)
        new DeltaStrings(prefixes, suffixes)
      case other =>
        if (other == Encoding.DELTA_BINARY_PACKED || other == Encoding.DELTA_LENGTH_BYTE_ARRAY) {
          val _ = Deltas.end(buf, from, until, count)
        }
        val reader = other.getValuesReader(descriptor, ValuesType.VALUES)
        reader.initFromPage(count, ByteBufferInputStream.wrap(ByteBuffer.wrap(buf, from, until - from)))
        new LibraryValues(reader)
    }
}

private[parquet] object ColumnChunkReader {

  /** What a stored byte array becomes: a `String`, a copy of its bytes, a
    * decimal. A dictionary converts each of its values once. */
  abstract class Conversion {
    def apply(a: Array[Byte], off: Int, len: Int): AnyRef
  }

  /** UTF-8 into a `String`, a malformed sequence read as U+FFFD, as
    * parquet-mr's `Binary.toStringUsingUTF8` reads it. */
  val LenientText: Conversion = new Conversion {
    def apply(a: Array[Byte], off: Int, len: Int): AnyRef = new String(a, off, len, StandardCharsets.UTF_8)
  }

  /** The bytes, copied out of the page. */
  val CopiedBytes: Conversion = new Conversion {
    def apply(a: Array[Byte], off: Int, len: Int): AnyRef = java.util.Arrays.copyOfRange(a, off, off + len)
  }

  /** Byte-array values as where they lie: an array, and the offset and length
    * of each value in it. */
  final class Slices(val capacity: Int) {
    val arrays: Array[Array[Byte]] = new Array[Array[Byte]](capacity)
    val offsets: Array[Int] = new Array[Int](capacity)
    val lengths: Array[Int] = new Array[Int](capacity)
    def bytes(i: Int): Array[Byte] = java.util.Arrays.copyOfRange(arrays(i), offsets(i), offsets(i) + lengths(i))
  }

  /** A page's bytes as an array and the range of it they fill. */
  final class PageBytes(val array: Array[Byte], val from: Int, val until: Int)

  object PageBytes {
    /** The bytes of `in`, without a copy when they already lie in one array. */
    def of(in: BytesInput): PageBytes = {
      val stream = in.toInputStream
      val bb = stream.slice(stream.available)
      if (bb.hasArray) new PageBytes(bb.array, bb.arrayOffset + bb.position, bb.arrayOffset + bb.limit)
      else {
        val a = new Array[Byte](bb.remaining)
        bb.duplicate.get(a)
        new PageBytes(a, 0, a.length)
      }
    }

    /** The little-endian `Int` at `at`, which must end by `until`. */
    def intAt(a: Array[Byte], at: Int, until: Int): Int = {
      if (at < 0 || at + 4 > until) throw new ParquetReader.Malformed("length-past-page", "a page ends inside a length")
      (a(at) & 0xff) | (a(at + 1) & 0xff) << 8 | (a(at + 2) & 0xff) << 16 | (a(at + 3) & 0xff) << 24
    }
  }

  /** Parquet's RLE / bit-packing hybrid encoding, decoded a run at a time:
    * a run is one value repeated (its count, then the value in the bytes its
    * bit width needs) or groups of eight values packed `bitWidth` bits each,
    * least significant bit first. Holds definition levels, dictionary indices
    * and RLE-encoded booleans. */
  final class RleHybrid {
    private var buf: Array[Byte] = Array.emptyByteArray
    private var pos: Int = 0
    private var limit: Int = 0
    private var bitWidth: Int = 0
    private var valueBytes: Int = 0
    private var packer: BytePacker = _
    private var repeatLeft: Int = 0
    private var repeatValue: Int = 0
    private var groupsLeft: Int = 0
    private val unpacked = new Array[Int](RleHybrid.BlockValues)
    private var unpackedPos: Int = 0
    private var unpackedLimit: Int = 0

    def reset(buf: Array[Byte], from: Int, until: Int, bitWidth: Int): Unit = {
      if (bitWidth < 0 || bitWidth > 32) throw new IllegalStateException(s"a run of $bitWidth-bit values")
      this.buf = buf
      pos = from
      limit = until
      this.bitWidth = bitWidth
      valueBytes = (bitWidth + 7) / 8
      packer = Packer.LITTLE_ENDIAN.newBytePacker(bitWidth)
      repeatLeft = 0
      groupsLeft = 0
      unpackedPos = 0
      unpackedLimit = 0
    }

    /** Whether the next `n` values are all `value`; they are read if so, and
      * nothing is read if not. */
    def skipIfAll(n: Int, value: Int): Boolean = {
      while (repeatLeft == 0 && unpackedPos == unpackedLimit && groupsLeft == 0) nextRun()
      if (repeatLeft >= n && repeatValue == value) { repeatLeft -= n; true }
      else false
    }

    /** The next `n` values into `out` from `at`. */
    def read(out: Array[Int], at: Int, n: Int): Unit = {
      var i = at
      val end = at + n
      while (i < end) {
        if (repeatLeft > 0) {
          val k = math.min(repeatLeft, end - i)
          java.util.Arrays.fill(out, i, i + k, repeatValue)
          i += k
          repeatLeft -= k
        } else if (unpackedPos < unpackedLimit) {
          val k = math.min(unpackedLimit - unpackedPos, end - i)
          System.arraycopy(unpacked, unpackedPos, out, i, k)
          i += k
          unpackedPos += k
        } else if (groupsLeft > 0) unpackBlock()
        else nextRun()
      }
    }

    private def nextRun(): Unit = {
      if (pos >= limit) throw new ParquetReader.Malformed("rle-ends", "RLE / bit-packed data ends before its values")
      var header = 0
      var shift = 0
      var b = 0
      do {
        if (pos >= limit || shift > 28) throw new ParquetReader.Malformed("rle-header", "a run header past its data")
        b = buf(pos) & 0xff
        pos += 1
        header |= (b & 0x7f) << shift
        shift += 7
      } while ((b & 0x80) != 0)
      if ((header & 1) == 0) {
        if (pos + valueBytes > limit) throw new ParquetReader.Malformed("rle-value", "an RLE run's value past its data")
        var v = 0
        var i = 0
        while (i < valueBytes) { v |= (buf(pos + i) & 0xff) << (8 * i); i += 1 }
        pos += valueBytes
        repeatValue = v
        repeatLeft = header >>> 1
      } else groupsLeft = header >>> 1
    }

    /** Unpack the next groups of the bit-packed run being read, as many as
    * [[RleHybrid.BlockValues]] holds. The packers' `Array[Byte]` forms are
    * deprecated only for their `ByteBuffer` twins, which read the same bytes
    * through a buffer's bounds checks. */
    @nowarn("cat=deprecation")
    private def unpackBlock(): Unit = {
      val groups = math.min(groupsLeft, RleHybrid.BlockValues / 8)
      val bytes = groups * bitWidth
      var src = buf
      var at = pos
      // The block's values whose bits its page holds: all of them, but where
      // the page stops short of the block.
      var held = groups * 8
      if (pos + bytes > limit) {
        // The last run of a page may stop short of its last group's bytes,
        // the padding past its last value, which some writers leave off: the
        // values whose bits the page holds are read, and the run ends with
        // the page, so reading a value past them fails as data that ends
        // before its values. Read as zeros, as parquet-mr reads them, such
        // values were never written: a column whose page parquet-mr's reader
        // handed over without its last bytes read rows 8 to 24 as its
        // dictionary's first value (plans/testing/23, P1). A width of 0 needs
        // no bytes, so a short block has a width of 1 or more.
        val present = math.max(0, limit - pos)
        src = new Array[Byte](bytes)
        System.arraycopy(buf, pos, src, 0, present)
        at = 0
        pos = limit
        held = present * 8 / bitWidth
        groupsLeft = groups
      } else pos += bytes
      if (bitWidth == 0) java.util.Arrays.fill(unpacked, 0, groups * 8, 0)
      else {
        var g = 0
        var o = 0
        while (g + 4 <= groups) { packer.unpack32Values(src, at, unpacked, o); at += 4 * bitWidth; o += 32; g += 4 }
        while (g < groups) { packer.unpack8Values(src, at, unpacked, o); at += bitWidth; o += 8; g += 1 }
      }
      groupsLeft -= groups
      unpackedPos = 0
      unpackedLimit = held
    }
  }

  object RleHybrid {
    /** The values a bit-packed run is unpacked into at a time: 64 groups. */
    val BlockValues: Int = 512
  }

  /** A data page's definition levels. */
  abstract class Levels {
    /** Whether the next `n` levels are all `level`; they are read if so, and
      * nothing is read if not. */
    def skipIfAll(n: Int, level: Int): Boolean
    def read(out: Array[Int], at: Int, n: Int): Unit
  }

  final class RleLevels extends Levels {
    private val rle = new RleHybrid
    def reset(buf: Array[Byte], from: Int, until: Int, bitWidth: Int): Unit = rle.reset(buf, from, until, bitWidth)
    def skipIfAll(n: Int, level: Int): Boolean = rle.skipIfAll(n, level)
    def read(out: Array[Int], at: Int, n: Int): Unit = rle.read(out, at, n)
  }

  /** Levels through parquet-mr's reader, a level at a time. */
  final class LibraryLevels(reader: ValuesReader) extends Levels {
    def skipIfAll(n: Int, level: Int): Boolean = false
    def read(out: Array[Int], at: Int, n: Int): Unit = {
      var i = 0
      while (i < n) { out(at + i) = reader.readInteger(); i += 1 }
    }
  }

  /** A data page's non-NULL values, read as its physical type: an `Int`
    * column's `ints`, a byte-array column's `binaries` or `objects`. */
  abstract class Values {
    def ints(out: Array[Int], at: Int, n: Int): Unit = throw wrongType("INT32")
    def longs(out: Array[Long], at: Int, n: Int): Unit = throw wrongType("INT64")
    def floats(out: Array[Float], at: Int, n: Int): Unit = throw wrongType("FLOAT")
    def doubles(out: Array[Double], at: Int, n: Int): Unit = throw wrongType("DOUBLE")
    def booleans(out: Array[Boolean], at: Int, n: Int): Unit = throw wrongType("BOOLEAN")
    /** The next `n` byte arrays as where they lie. */
    def binaries(out: Slices, n: Int): Unit = throw wrongType("a byte array")
    /** The next `n` byte arrays converted by `conv` into `out` from `at`. */
    def objects(out: Array[AnyRef], at: Int, n: Int, conv: Conversion): Unit = {
      val s = new Slices(n)
      binaries(s, n)
      var i = 0
      while (i < n) { out(at + i) = conv(s.arrays(i), s.offsets(i), s.lengths(i)); i += 1 }
    }
    private def wrongType(what: String): IllegalStateException =
      new IllegalStateException(s"${getClass.getSimpleName} holds no $what values")
  }

  /** PLAIN: fixed-width values little-endian one after another, BOOLEANs a
    * bit each, a BYTE_ARRAY its length then its bytes. */
  final class PlainValues(physical: PrimitiveTypeName, typeLength: Int) extends Values {
    private var buf: Array[Byte] = Array.emptyByteArray
    private var pos: Int = 0
    private var limit: Int = 0
    private var le: ByteBuffer = _
    private var bit: Long = 0L

    def reset(buf: Array[Byte], from: Int, until: Int): Unit = {
      this.buf = buf
      pos = from
      limit = until
      le = ByteBuffer.wrap(buf, from, until - from).order(ByteOrder.LITTLE_ENDIAN)
      bit = 0L
    }

    private def take(bytes: Long): Int = {
      if (bytes > limit - pos) throw new ParquetReader.Malformed("plain-ends", "a page ends before its values")
      val at = pos
      pos += bytes.toInt
      at
    }

    override def ints(out: Array[Int], at: Int, n: Int): Unit = {
      val from = take(4L * n)
      le.position(from)
      le.asIntBuffer().get(out, at, n)
    }

    override def longs(out: Array[Long], at: Int, n: Int): Unit = {
      val from = take(8L * n)
      le.position(from)
      le.asLongBuffer().get(out, at, n)
    }

    override def floats(out: Array[Float], at: Int, n: Int): Unit = {
      val from = take(4L * n)
      le.position(from)
      le.asFloatBuffer().get(out, at, n)
    }

    override def doubles(out: Array[Double], at: Int, n: Int): Unit = {
      val from = take(8L * n)
      le.position(from)
      le.asDoubleBuffer().get(out, at, n)
    }

    override def booleans(out: Array[Boolean], at: Int, n: Int): Unit = {
      var i = 0
      while (i < n) {
        val byte = pos + (bit >>> 3)
        if (byte >= limit) throw new ParquetReader.Malformed("booleans-ends", "a page ends before its booleans")
        out(at + i) = ((buf(byte.toInt) >>> (bit & 7).toInt) & 1) != 0
        bit += 1
        i += 1
      }
    }

    override def binaries(out: Slices, n: Int): Unit = physical match {
      case PrimitiveTypeName.BINARY =>
        var i = 0
        while (i < n) {
          val len = PageBytes.intAt(buf, pos, limit)
          if (len < 0 || len > limit - pos - 4)
            throw new ParquetReader.Malformed("binary-length", s"a byte array of $len bytes past its page")
          out.arrays(i) = buf
          out.offsets(i) = pos + 4
          out.lengths(i) = len
          pos += 4 + len
          i += 1
        }
      case _ =>
        val width = if (physical == PrimitiveTypeName.INT96) 12 else typeLength
        var i = 0
        while (i < n) {
          out.arrays(i) = buf
          out.offsets(i) = take(width)
          out.lengths(i) = width
          i += 1
        }
    }

    override def objects(out: Array[AnyRef], at: Int, n: Int, conv: Conversion): Unit = physical match {
      case PrimitiveTypeName.BINARY =>
        var i = 0
        while (i < n) {
          val len = PageBytes.intAt(buf, pos, limit)
          if (len < 0 || len > limit - pos - 4)
            throw new ParquetReader.Malformed("binary-length-converted", s"a byte array of $len bytes past its page")
          out(at + i) = conv(buf, pos + 4, len)
          pos += 4 + len
          i += 1
        }
      case _ => super.objects(out, at, n, conv)
    }
  }

  /** A chunk's dictionary: its values decoded once, as the physical type
    * they are, and each byte-array value converted on its first use. */
  final class ChunkDictionary(physical: PrimitiveTypeName, typeLength: Int, page: PageBytes, size: Int) {
    if (size < 0) throw new ParquetReader.Malformed("dictionary-size-negative", s"a dictionary of $size values")
    // Every value takes bytes of the page, a byte array its length's four at
    // least: a dictionary is checked against them before its arrays are made.
    private val least: Long = physical match {
      case PrimitiveTypeName.INT64 | PrimitiveTypeName.DOUBLE => 8L
      case PrimitiveTypeName.INT96 => 12L
      case PrimitiveTypeName.FIXED_LEN_BYTE_ARRAY => math.max(1L, typeLength.toLong)
      case PrimitiveTypeName.INT32 | PrimitiveTypeName.FLOAT | PrimitiveTypeName.BINARY => 4L
      case other => throw new ParquetReader.Malformed("dictionary-type", s"a dictionary of $other values")
    }
    if (size * least > page.until - page.from)
      throw new ParquetReader.Malformed("dictionary-size-past-its-bytes",
        s"a dictionary of $size values in ${page.until - page.from} bytes, which hold ${(page.until - page.from) / least} at most")
    private val plain = new PlainValues(physical, typeLength)
    plain.reset(page.array, page.from, page.until)
    val ints: Array[Int] = if (physical == PrimitiveTypeName.INT32) { val a = new Array[Int](size); plain.ints(a, 0, size); a } else null
    val longs: Array[Long] = if (physical == PrimitiveTypeName.INT64) { val a = new Array[Long](size); plain.longs(a, 0, size); a } else null
    val floats: Array[Float] = if (physical == PrimitiveTypeName.FLOAT) { val a = new Array[Float](size); plain.floats(a, 0, size); a } else null
    val doubles: Array[Double] = if (physical == PrimitiveTypeName.DOUBLE) { val a = new Array[Double](size); plain.doubles(a, 0, size); a } else null
    val slices: Slices = physical match {
      case PrimitiveTypeName.BINARY | PrimitiveTypeName.FIXED_LEN_BYTE_ARRAY | PrimitiveTypeName.INT96 =>
        val s = new Slices(size); plain.binaries(s, size); s
      case _ => null
    }
    // Each byte-array value as its conversion made it, null until its first use.
    val converted: Array[AnyRef] = if (slices == null) null else new Array[AnyRef](size)
  }

  /** RLE_DICTIONARY / PLAIN_DICTIONARY: indices into the chunk's dictionary. */
  final class DictionaryValues(dict: ChunkDictionary) extends Values {
    private val indices = new RleHybrid
    private var idx: Array[Int] = new Array[Int](ColumnarBatch.DefaultCapacity)

    def reset(buf: Array[Byte], from: Int, until: Int, bitWidth: Int): Unit = indices.reset(buf, from, until, bitWidth)

    private def next(n: Int): Array[Int] = {
      if (idx.length < n) idx = new Array[Int](n)
      indices.read(idx, 0, n)
      idx
    }

    override def ints(out: Array[Int], at: Int, n: Int): Unit = {
      val d = dict.ints
      if (d == null) super.ints(out, at, n)
      val ix = next(n)
      var i = 0
      while (i < n) { out(at + i) = d(ix(i)); i += 1 }
    }

    override def longs(out: Array[Long], at: Int, n: Int): Unit = {
      val d = dict.longs
      if (d == null) super.longs(out, at, n)
      val ix = next(n)
      var i = 0
      while (i < n) { out(at + i) = d(ix(i)); i += 1 }
    }

    override def floats(out: Array[Float], at: Int, n: Int): Unit = {
      val d = dict.floats
      if (d == null) super.floats(out, at, n)
      val ix = next(n)
      var i = 0
      while (i < n) { out(at + i) = d(ix(i)); i += 1 }
    }

    override def doubles(out: Array[Double], at: Int, n: Int): Unit = {
      val d = dict.doubles
      if (d == null) super.doubles(out, at, n)
      val ix = next(n)
      var i = 0
      while (i < n) { out(at + i) = d(ix(i)); i += 1 }
    }

    override def binaries(out: Slices, n: Int): Unit = {
      val d = dict.slices
      if (d == null) super.binaries(out, n)
      val ix = next(n)
      var i = 0
      while (i < n) {
        val j = ix(i)
        out.arrays(i) = d.arrays(j)
        out.offsets(i) = d.offsets(j)
        out.lengths(i) = d.lengths(j)
        i += 1
      }
    }

    override def objects(out: Array[AnyRef], at: Int, n: Int, conv: Conversion): Unit = {
      val d = dict.slices
      if (d == null) super.objects(out, at, n, conv)
      val cache = dict.converted
      val ix = next(n)
      var i = 0
      while (i < n) {
        val j = ix(i)
        var v = cache(j)
        if (v == null) {
          v = conv(d.arrays(j), d.offsets(j), d.lengths(j))
          cache(j) = v
        }
        out(at + i) = v
        i += 1
      }
    }
  }

  /** RLE-encoded BOOLEANs: the hybrid encoding at a bit width of 1. */
  final class RleBooleans extends Values {
    private val rle = new RleHybrid
    private var bits: Array[Int] = new Array[Int](ColumnarBatch.DefaultCapacity)

    def reset(buf: Array[Byte], from: Int, until: Int): Unit = rle.reset(buf, from, until, 1)

    override def booleans(out: Array[Boolean], at: Int, n: Int): Unit = {
      if (bits.length < n) bits = new Array[Int](n)
      rle.read(bits, 0, n)
      var i = 0
      while (i < n) { out(at + i) = bits(i) != 0; i += 1 }
    }
  }

  /** DELTA_BINARY_PACKED streams, walked before parquet-mr's reader reads
    * them: it allocates an array of the values a stream's header gives, padded
    * to its miniblocks, and one of its miniblocks' widths, before reading a
    * value. */
  object Deltas {

    /** The most values a block may hold: 512 times parquet-mr's, Arrow's and
      * parquet-rs's 128, 32 times DuckDB's 2,048. */
    val MaxBlockValues: Long = 65536L

    /** The byte after the DELTA_BINARY_PACKED stream in `buf` from `from`
      * to `until`, which holds at most `count` values: its header held to the
      * format's rules (a block a multiple of 128 values, a miniblock a
      * multiple of 8), its values to `count`, and each block's widths and
      * miniblocks to the bytes left. */
    def end(buf: Array[Byte], from: Int, until: Int, count: Int): Int = {
      var pos = from
      def malformed(what: String) = new ParquetReader.Malformed("delta-header", s"a DELTA_BINARY_PACKED stream $what")
      def varint(): Long = {
        var v = 0L
        var shift = 0
        var more = true
        while (more) {
          if (pos >= until || shift > 63) throw malformed("ends inside a number")
          val b = buf(pos) & 0xff
          pos += 1
          v |= (b & 0x7fL) << shift
          shift += 7
          more = (b & 0x80) != 0
        }
        v
      }
      val block = varint()
      val miniblocks = varint()
      val total = varint()
      val _ = varint()
      if (block <= 0 || block % 128 != 0 || block > MaxBlockValues)
        throw malformed(s"of blocks of $block values, where a block holds a multiple of 128 up to $MaxBlockValues")
      if (miniblocks <= 0 || block % miniblocks != 0 || (block / miniblocks) % 8 != 0)
        throw malformed(s"of $miniblocks miniblocks a block of $block values, where a miniblock holds a multiple of 8")
      if (total > count) throw malformed(s"of $total values in a page of $count")
      val per = block / miniblocks
      var left = total - 1
      while (left > 0) {
        val _ = varint()
        if (until - pos < miniblocks) throw malformed("ends inside a block's widths")
        val widths = pos
        pos += miniblocks.toInt
        var i = 0
        while (i < miniblocks && left > 0) {
          val w = buf(widths + i) & 0xff
          if (w > 64) throw malformed(s"of $w-bit deltas")
          val bytes = w * per / 8
          if (bytes > until - pos) throw malformed("ends inside a miniblock")
          pos += bytes.toInt
          left -= per
          i += 1
        }
      }
      pos
    }
  }

  /** DELTA_BYTE_ARRAY: each value a prefix of the value before it, its
    * length from `prefixes`, and a suffix from `suffixes`, which parquet-mr's
    * own reader allocated before checking the prefix against the value it
    * comes from. A page's first value has none before it. */
  final class DeltaStrings(prefixes: ValuesReader, suffixes: ValuesReader) extends Values {
    private var previous: Array[Byte] = Array.emptyByteArray

    override def binaries(out: Slices, n: Int): Unit = {
      var i = 0
      while (i < n) {
        val p = prefixes.readInteger()
        val suffix = suffixes.readBytes()
        if (p < 0 || p > previous.length)
          throw new ParquetReader.Malformed("delta-prefix",
            s"a DELTA_BYTE_ARRAY value's prefix of $p bytes, past the ${previous.length} of the value before it")
        val v = new Array[Byte](p + suffix.length)
        System.arraycopy(previous, 0, v, 0, p)
        suffix.toByteBuffer.get(v, p, suffix.length)
        previous = v
        out.arrays(i) = v
        out.offsets(i) = 0
        out.lengths(i) = v.length
        i += 1
      }
    }
  }

  /** Any other encoding, through parquet-mr's reader for it, a value at a
    * time. */
  final class LibraryValues(reader: ValuesReader) extends Values {
    override def ints(out: Array[Int], at: Int, n: Int): Unit = {
      var i = 0
      while (i < n) { out(at + i) = reader.readInteger(); i += 1 }
    }
    override def longs(out: Array[Long], at: Int, n: Int): Unit = {
      var i = 0
      while (i < n) { out(at + i) = reader.readLong(); i += 1 }
    }
    override def floats(out: Array[Float], at: Int, n: Int): Unit = {
      var i = 0
      while (i < n) { out(at + i) = reader.readFloat(); i += 1 }
    }
    override def doubles(out: Array[Double], at: Int, n: Int): Unit = {
      var i = 0
      while (i < n) { out(at + i) = reader.readDouble(); i += 1 }
    }
    override def booleans(out: Array[Boolean], at: Int, n: Int): Unit = {
      var i = 0
      while (i < n) { out(at + i) = reader.readBoolean(); i += 1 }
    }
    override def binaries(out: Slices, n: Int): Unit = {
      var i = 0
      while (i < n) {
        val b = reader.readBytes().getBytes
        out.arrays(i) = b
        out.offsets(i) = 0
        out.lengths(i) = b.length
        i += 1
      }
    }
  }
}

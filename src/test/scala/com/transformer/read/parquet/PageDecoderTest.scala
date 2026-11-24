package com.transformer.read.parquet

import com.transformer.core.{ColumnVector, ColumnarBatch}

import org.apache.parquet.VersionParser
import org.apache.parquet.bytes.{BytesInput, HeapByteBufferAllocator}
import org.apache.parquet.column.{ColumnDescriptor, Encoding}
import org.apache.parquet.column.impl.ColumnReaderImpl
import org.apache.parquet.column.page.{DataPage, DataPageV1, DataPageV2, DictionaryPage, PageReader}
import org.apache.parquet.column.statistics.Statistics
import org.apache.parquet.column.values.ValuesWriter
import org.apache.parquet.column.values.bitpacking.Packer
import org.apache.parquet.column.values.bitpacking.ByteBitPackingValuesWriter
import org.apache.parquet.column.values.bytestreamsplit.ByteStreamSplitValuesWriter
import org.apache.parquet.column.values.delta.{DeltaBinaryPackingValuesWriterForInteger, DeltaBinaryPackingValuesWriterForLong}
import org.apache.parquet.column.values.deltalengthbytearray.DeltaLengthByteArrayValuesWriter
import org.apache.parquet.column.values.deltastrings.DeltaByteArrayWriter
import org.apache.parquet.column.values.plain.{BooleanPlainValuesWriter, FixedLenByteArrayPlainValuesWriter, PlainValuesWriter}
import org.apache.parquet.column.values.rle.{RunLengthBitPackingHybridEncoder, RunLengthBitPackingHybridValuesWriter}
import org.apache.parquet.io.api.{Binary, PrimitiveConverter}
import org.apache.parquet.schema.PrimitiveType.PrimitiveTypeName
import org.apache.parquet.schema.{PrimitiveType, Types}
import org.junit.Assert._
import org.junit.Test

import java.nio.charset.StandardCharsets
import scala.annotation.nowarn
import scala.collection.mutable

/** The page decoder against parquet-mr's, a page at a time, in memory
  * (plans/testing/23, W2).
  *
  * `ColumnChunkReader` decodes a page's definition levels, dictionary
  * indices, PLAIN values and RLE booleans itself, and nothing tested it but
  * whole files, which never held a run of 3- or 4-byte values, a bit-packed
  * group cut short by its page's end, a zero-length run or old `BIT_PACKED`
  * levels. Here parquet-mr's own value writers encode pages of every
  * physical type in every encoding, with and without NULLs, as data pages v1
  * and v2, their runs shaped on purpose and their dictionary indices at every
  * bit width from 0 to 32; the decoder and parquet-mr's `ColumnReaderImpl`
  * read the same pages, the decoder at several batch sizes, and must give
  * the same values and NULLs. Each guard of the decoder then has a page made
  * by hand that makes it refuse, in the reader's words.
  */
class PageDecoderTest {
  import PageDecoderTest._

  /** Every physical type in every encoding the decoder reads, optional and
    * required, as pages v1 and v2, the rows cut into one to four pages, the
    * NULLs in runs and scattered, each read by both readers. */
  @Test def everyTypeAndEncodingDecodesAsParquetMrReadsIt(): Unit = {
    var compared = 0
    for {
      column <- Columns
      encoding <- encodingsOf(column.physical)
      optional <- Seq(false, true)
      v2 <- Seq(false, true)
      seed <- 0 until 6
    } {
      val rnd = new java.util.Random(seed * 7919L + column.hashCode + encoding.hashCode)
      val rows = 1 + rnd.nextInt(if (seed < 2) 40 else 1500)
      val nulls = if (!optional) NullShape.None else NullShape.All(seed % NullShape.All.length)
      val shape = RunShape.All(rnd.nextInt(RunShape.All.length))
      val seedOf = rnd.nextLong()
      def built(s: RunShape) =
        Chunk.build(column, optional, encoding, v2, rows, nulls, s, levelsBitPacked = false, new java.util.Random(seedOf))
      compare(built(shape), s"${column.physical}${column.length.fold("")(l => s"($l)")} $encoding optional=$optional " +
        s"v2=$v2 rows=$rows nulls=$nulls shape=$shape seed=$seed",
        if (shape == RunShape.ZeroRunFirst) Some(built(RunShape.Packed)) else None)
      compared += 1
    }
    // 26 pairings of a type and an encoding, each optional and required, v1
    // and v2, six seeds.
    assertEquals(26 * 2 * 2 * 6, compared)
  }

  /** Dictionary indices at every bit width from 0 to 32, wider than they
    * need, in each run shape: RLE runs whose value takes up to four bytes,
    * bit-packed runs whose last group the page cuts short, a zero-length run
    * first, runs that alternate and one that ends the page. */
  @Test def dictionaryIndicesOfEveryWidthDecodeAsParquetMrReadsThem(): Unit = {
    for (width <- 0 to 32; shape <- RunShape.All; optional <- Seq(false, true); v2 <- Seq(false, true)) {
      val rows = 3 + new java.util.Random(width * 31L + shape.hashCode).nextInt(700)
      def built(s: RunShape) = Chunk.build(Int32, optional, Encoding.RLE_DICTIONARY, v2, rows,
        if (optional) NullShape.Scattered else NullShape.None, s, levelsBitPacked = false,
        new java.util.Random(width * 131L + rows), indexWidth = Some(width))
      compare(built(shape), s"width=$width shape=$shape optional=$optional v2=$v2",
        if (shape == RunShape.ZeroRunFirst) Some(built(RunShape.Packed)) else None)
    }
  }

  /** `BIT_PACKED` definition levels, which old writers wrote and parquet-mr
    * 1.14 no longer does: the decoder reads them through parquet-mr's own
    * reader (`LibraryLevels`), which nothing else reaches. */
  @Test def bitPackedDefinitionLevelsDecodeAsParquetMrReadsThem(): Unit =
    for (column <- Columns; encoding <- encodingsOf(column.physical); seed <- 0 until 3) {
      val rnd = new java.util.Random(seed * 13L + column.hashCode)
      val chunk = Chunk.build(column, optional = true, encoding, v2 = false, 1 + rnd.nextInt(600),
        NullShape.All(seed % NullShape.All.length), RunShape.Packed, levelsBitPacked = true, rnd)
      compare(chunk, s"BIT_PACKED levels, ${column.physical} $encoding seed=$seed")
    }

  /** A bit-packed run whose page ends before the values it gives: the
    * values whose bits the page holds read, and the next one fails as data
    * that ends before its values, where the bits past the page read as
    * zeros, values never written. Its last group cut short of its padding
    * alone still reads every value (`RunShape.CutShort` above). parquet-mr's
    * reader handed over a page so cut (plans/testing/23, P1: its
    * `WorkaroundChunk` reads the bytes a page runs past its chunk into a
    * buffer it never flips, so the page holds none of them), and the
    * decoder read its rows 8 to 24 as the dictionary's first value. */
  @nowarn("cat=deprecation")
  @Test def aBitPackedRunPastItsPageReadsOnlyTheValuesItHolds(): Unit = {
    // 25 indices at 5 bits in a run of four groups (20 bytes), of which the
    // page holds the first group's 5 bytes.
    val indices = Array.tabulate(25)(i => (i * 7 + 3) % 32)
    val e = new RunLengthBitPackingHybridEncoder(5, 64, 1 << 20, Alloc)
    indices.foreach(e.writeInt)
    val run = e.toBytes.toByteArray
    assertEquals(9, run(0).toInt)
    val dictionary = Some(dictionaryOf(Int32, (0 until 32).map(i => i * 100)))
    def page(bytes: Array[Byte]) = Chunk.raw(Int32, optional = false, Encoding.RLE_DICTIONARY, 25,
      Array[Byte](5) ++ bytes, dictionary = dictionary)
    assertEquals(indices.map(i => Some(i * 100)).toVector, decode(page(run), 25, batch = 64))
    assertEquals(indices.take(8).map(i => Some(i * 100)).toVector, decode(page(run.take(6)), 8, batch = 64))
    val thrown = try { decode(page(run.take(6)), 25, batch = 64); null } catch { case e: ParquetReader.Malformed => e }
    assertNotNull("the rows past the page's bytes were read", thrown)
    assertEquals("rle-ends", thrown.guard)
  }

  /** Each of the decoder's checks, made to fire by a page built by hand:
    * the reader refuses it in its own words, naming what the page gives,
    * which the refusal of the file says. A check the format cannot reach is
    * named with why: `RleHybrid.reset`'s width is checked before it is
    * reached, at 32 bits at most for dictionary indices and at most 1 for a
    * flat column's levels. */
  @Test def everyCheckRefusesInTheReadersWords(): Unit = {
    val fired = mutable.Map.empty[String, String]
    def refused(guard: String, chunk: => Chunk, rows: Int): Unit = {
      val thrown = try { decode(chunk, rows, batch = 64); null } catch { case e: Throwable => e }
      assertNotNull(s"$guard: the page was read", thrown)
      val m = ParquetReader.causes(thrown).collectFirst { case m: ParquetReader.Malformed => m }
      assertTrue(s"$guard: ${thrown.getClass.getName}: ${thrown.getMessage}", m.isDefined)
      assertEquals(guard, m.get.guard)
      val said = ParquetReader.pageProblem(thrown)
      assertEquals(s"a page does not decode: ${m.get.what}", said)
      LibraryWords.foreach(w => assertFalse(s"$guard: '$w' in: $said", said.contains(w)))
      fired(guard) = said
    }
    val plainInts = Chunk.build(Int32, optional = false, Encoding.PLAIN, v2 = false, 10, NullShape.None, RunShape.Packed,
      levelsBitPacked = false, new java.util.Random(1))
    refused("chunk-ends-early", plainInts, rows = 11)
    refused("levels-length", Chunk.raw(Int32, optional = true, Encoding.PLAIN, 3, le(1000) ++ Array[Byte](1, 2, 3)), 3)
    refused("length-past-page", Chunk.raw(Int32, optional = true, Encoding.PLAIN, 3, Array[Byte](1, 2)), 3)
    refused("dictionary-missing", Chunk.raw(Int32, optional = false, Encoding.RLE_DICTIONARY, 3, Array[Byte](2, 6, 1)), 3)
    refused("dictionary-index-width", Chunk.raw(Int32, optional = false, Encoding.RLE_DICTIONARY, 3, Array[Byte](33, 6, 1),
      dictionary = Some(dictionaryOf(Int32, Seq(1, 2, 3)))), 3)
    refused("booleans-length", Chunk.raw(Bool, optional = false, Encoding.RLE, 3, le(50) ++ Array[Byte](6, 1)), 3)
    // Levels whose runs end before the page's values: an RLE run of 2 for 3.
    refused("rle-ends", Chunk.raw(Int32, optional = true, Encoding.PLAIN, 3, le(2) ++ Array[Byte](4, 1) ++ le(5) ++ le(6)), 3)
    refused("rle-header", Chunk.raw(Int32, optional = true, Encoding.PLAIN, 3,
      le(6) ++ Array.fill[Byte](6)(0x80.toByte) ++ le(5)), 3)
    refused("rle-value", Chunk.raw(Int32, optional = true, Encoding.PLAIN, 3, le(1) ++ Array[Byte](6)), 3)
    refused("plain-ends", Chunk.raw(Int32, optional = false, Encoding.PLAIN, 3, le(1) ++ le(2)), 3)
    refused("booleans-ends", Chunk.raw(Bool, optional = false, Encoding.PLAIN, 12, Array[Byte](1)), 12)
    refused("binary-length-converted", Chunk.raw(Bytes, optional = false, Encoding.PLAIN, 2, le(1) ++ Array[Byte](7) ++ le(40)), 2)
    refused("binary-length", Chunk.raw(Bytes, optional = false, Encoding.RLE_DICTIONARY, 2, Array[Byte](1, 4, 0),
      dictionary = Some(new DictionaryPage(BytesInput.from(le(2) ++ Array[Byte](7, 8) ++ le(99)), 2, Encoding.PLAIN))), 2)
    refused("dictionary-size-negative", Chunk.raw(Int32, optional = false, Encoding.RLE_DICTIONARY, 1, Array[Byte](0, 2, 0),
      dictionary = Some(new DictionaryPage(BytesInput.from(le(5)), -1, Encoding.PLAIN))), 1)
    refused("dictionary-size-past-its-bytes", Chunk.raw(Int32, optional = false, Encoding.RLE_DICTIONARY, 1,
      Array[Byte](0, 2, 0), dictionary = Some(new DictionaryPage(BytesInput.from(le(5)), 1000, Encoding.PLAIN))), 1)
    refused("dictionary-encoding", Chunk.raw(Int32, optional = false, Encoding.RLE_DICTIONARY, 1, Array[Byte](0, 2, 0),
      dictionary = Some(new DictionaryPage(BytesInput.from(le(5)), 1, Encoding.RLE))), 1)
    refused("dictionary-type", Chunk.raw(Bool, optional = false, Encoding.RLE_DICTIONARY, 1, Array[Byte](0, 2, 0),
      dictionary = Some(new DictionaryPage(BytesInput.from(Array[Byte](1)), 1, Encoding.PLAIN))), 1)
    // A delta stream whose header gives blocks of 100 values.
    refused("delta-header", Chunk.raw(Int32, optional = false, Encoding.DELTA_BINARY_PACKED, 2,
      Array[Byte](100, 4, 2, 0, 0, 0, 0, 0, 0)), 2)
    refused("delta-prefix", deltaStrings(prefixes = Seq(0, 5), suffixes = Seq("ab", "c")), 2)
    refused("float16-length", deltaStrings(prefixes = Seq(0, 0), suffixes = Seq("ab", "abc"), column = Half), 2)
    val unreachable = Set("rle-width")
    println(s"[page-decoder] ${fired.size} checks fired; unreachable from a page: ${unreachable.mkString(", ")}")
    assertEquals(Guards.Decoder -- unreachable, fired.keySet.toSet)
  }

  /** A page's little-endian length reads whole with every byte's high bit
    * set (plans/testing/33, W5: m061, which dropped the second byte's, survived:
    * no file the tests read has a length with bit 15 set). */
  @Test def aPagesLengthReadsWholeWithEveryHighBitSet(): Unit = {
    val bytes = Array(0x81, 0x82, 0x83, 0x04).map(_.toByte)
    assertEquals(0x04838281, ColumnChunkReader.PageBytes.intAt(bytes, 0, 4))
  }
}

// parquet-mr's writers hand their bytes over as a `BytesInput`, whose
// `toByteArray` and `copy` are deprecated only for their allocator-taking
// twins; PLAIN_DICTIONARY and BIT_PACKED, deprecated for writers, are what old
// files hold, so the decoder reads them.
@nowarn("cat=deprecation")
object PageDecoderTest {

  val LibraryWords: Seq[String] = Seq("org.apache", "shaded.", "java.", "Exception", "Cannot invoke", "Struct:")

  /** The checks `ColumnChunkReader` and its decoders make, by the guard each
    * names in its `ParquetReader.Malformed`. */
  object Guards {
    val Decoder: Set[String] = Set("chunk-ends-early", "levels-length", "length-past-page", "dictionary-missing",
      "dictionary-index-width", "booleans-length", "rle-ends", "rle-header", "rle-value", "plain-ends",
      "booleans-ends", "binary-length", "binary-length-converted", "dictionary-size-negative",
      "dictionary-size-past-its-bytes", "dictionary-encoding", "dictionary-type", "delta-header", "delta-prefix",
      "float16-length", "rle-width")
  }

  /** A flat column of one physical type: its length for a fixed one. */
  final case class Column(physical: PrimitiveTypeName, length: Option[Int] = None, half: Boolean = false) {
    def descriptor(optional: Boolean): ColumnDescriptor = {
      val b = (if (optional) Types.optional(physical) else Types.required(physical))
      val t: PrimitiveType = (length match {
        case Some(n) => b.length(n)
        case None => b
      }) match {
        case lb if half => lb.as(org.apache.parquet.schema.LogicalTypeAnnotation.float16Type()).named("c")
        case lb => lb.named("c")
      }
      new ColumnDescriptor(Array("c"), t, 0, if (optional) 1 else 0)
    }

    def decoding: ParquetColumns.Decoding = physical match {
      case PrimitiveTypeName.BOOLEAN => ParquetColumns.Decoding.Booleans
      case PrimitiveTypeName.INT32 => ParquetColumns.Decoding.Ints
      case PrimitiveTypeName.INT64 => ParquetColumns.Decoding.Longs
      case PrimitiveTypeName.INT96 => ParquetColumns.Decoding.Int96Timestamps
      case PrimitiveTypeName.FLOAT => ParquetColumns.Decoding.Floats
      case PrimitiveTypeName.DOUBLE => ParquetColumns.Decoding.Doubles
      case _ if half => ParquetColumns.Decoding.HalfFloats
      case _ => ParquetColumns.Decoding.Bytes
    }
  }

  val Bool = Column(PrimitiveTypeName.BOOLEAN)
  val Int32 = Column(PrimitiveTypeName.INT32)
  val Int64 = Column(PrimitiveTypeName.INT64)
  val Int96 = Column(PrimitiveTypeName.INT96)
  val Float32 = Column(PrimitiveTypeName.FLOAT)
  val Float64 = Column(PrimitiveTypeName.DOUBLE)
  val Bytes = Column(PrimitiveTypeName.BINARY)
  val Fixed = Column(PrimitiveTypeName.FIXED_LEN_BYTE_ARRAY, Some(5))
  val Half = Column(PrimitiveTypeName.FIXED_LEN_BYTE_ARRAY, Some(2), half = true)

  val Columns: Seq[Column] = Seq(Bool, Int32, Int64, Int96, Float32, Float64, Bytes, Fixed)

  def encodingsOf(p: PrimitiveTypeName): Seq[Encoding] = p match {
    case PrimitiveTypeName.BOOLEAN => Seq(Encoding.PLAIN, Encoding.RLE)
    case PrimitiveTypeName.INT32 | PrimitiveTypeName.INT64 =>
      Seq(Encoding.PLAIN, Encoding.RLE_DICTIONARY, Encoding.DELTA_BINARY_PACKED, Encoding.BYTE_STREAM_SPLIT)
    case PrimitiveTypeName.INT96 => Seq(Encoding.PLAIN, Encoding.RLE_DICTIONARY)
    case PrimitiveTypeName.FLOAT | PrimitiveTypeName.DOUBLE =>
      Seq(Encoding.PLAIN, Encoding.RLE_DICTIONARY, Encoding.BYTE_STREAM_SPLIT)
    case PrimitiveTypeName.BINARY =>
      Seq(Encoding.PLAIN, Encoding.RLE_DICTIONARY, Encoding.DELTA_LENGTH_BYTE_ARRAY, Encoding.DELTA_BYTE_ARRAY)
    case PrimitiveTypeName.FIXED_LEN_BYTE_ARRAY =>
      Seq(Encoding.PLAIN, Encoding.RLE_DICTIONARY, Encoding.DELTA_BYTE_ARRAY, Encoding.BYTE_STREAM_SPLIT)
  }

  /** Where a column's NULLs are. */
  sealed trait NullShape
  object NullShape {
    case object None extends NullShape
    case object Scattered extends NullShape
    case object InRuns extends NullShape
    case object AllNull extends NullShape
    case object NoneNull extends NullShape
    val All: Vector[NullShape] = Vector(Scattered, InRuns, AllNull, NoneNull)
  }

  /** How the values an RLE / bit-packing hybrid stream holds repeat, which
    * decides its runs: one value (RLE runs), no value eight times running
    * (bit-packed), the two in turn, a stream that ends in an RLE run, one
    * that ends in a bit-packed group the page cuts short, and a zero-length
    * run first. */
  sealed trait RunShape
  object RunShape {
    case object Rle extends RunShape
    case object Packed extends RunShape
    case object Alternating extends RunShape
    case object EndsInRle extends RunShape
    case object CutShort extends RunShape
    case object ZeroRunFirst extends RunShape
    val All: Vector[RunShape] = Vector(Rle, Packed, Alternating, EndsInRle, CutShort, ZeroRunFirst)

    /** `n` indices below `distinct`, in `shape`. */
    def indices(shape: RunShape, n: Int, distinct: Int, rnd: java.util.Random): Array[Int] = {
      def any() = if (distinct <= 1) 0 else rnd.nextInt(distinct)
      def packed(k: Int): Array[Int] = Array.tabulate(k)(i => if (distinct <= 1) 0 else (i * 7 + 3) % distinct)
      shape match {
        case Rle => Array.fill(n)(if (distinct <= 1) 0 else distinct - 1)
        case Packed | CutShort | ZeroRunFirst => packed(n)
        case Alternating =>
          val out = mutable.ArrayBuffer.empty[Int]
          while (out.length < n) { val v = any(); out ++= Array.fill(12)(v); out ++= packed(9) }
          out.take(n).toArray
        case EndsInRle => packed(n / 2) ++ Array.fill(n - n / 2)(any())
      }
    }
  }

  private val Alloc = new HeapByteBufferAllocator
  private def plain() = new PlainValuesWriter(64, 1 << 20, Alloc)

  /** The little-endian four bytes of `v`. */
  def le(v: Int): Array[Byte] = Array[Byte](v.toByte, (v >> 8).toByte, (v >> 16).toByte, (v >> 24).toByte)

  /** `values` held in an RLE / bit-packing hybrid stream at `width` bits,
    * shaped as `shape` asks: cut short by the bytes of its last group's
    * padding, or after a zero-length RLE run. */
  def hybrid(values: Array[Int], width: Int, shape: RunShape): Array[Byte] = {
    val e = new RunLengthBitPackingHybridEncoder(width, 64, 1 << 20, Alloc)
    values.foreach(e.writeInt)
    val bytes = e.toBytes.toByteArray
    shape match {
      case RunShape.CutShort if values.length % 8 != 0 && lastRunIsPacked(bytes, width) =>
        val real = values.length % 8
        bytes.dropRight(width - (real * width + 7) / 8)
      case RunShape.ZeroRunFirst => Array[Byte](0) ++ Array.fill[Byte]((width + 7) / 8)(0) ++ Array[Byte](1) ++ bytes
      case _ => bytes
    }
  }

  /** Whether the last run of the hybrid stream `bytes` at `width` bits is a
    * bit-packed one, whose last group's padding a page may leave off. */
  def lastRunIsPacked(bytes: Array[Byte], width: Int): Boolean = {
    var pos = 0
    var packed = false
    while (pos < bytes.length) {
      var header = 0L
      var shift = 0
      var more = true
      while (more) { val b = bytes(pos) & 0xff; header |= (b & 0x7fL) << shift; shift += 7; pos += 1; more = (b & 0x80) != 0 }
      packed = (header & 1) == 1
      pos += (if (packed) ((header >>> 1) * width).toInt else (width + 7) / 8)
    }
    packed
  }

  /** A column chunk of pages, its rows' values as `Some` or NULL. */
  final case class Chunk(column: Column, optional: Boolean, dictionary: Option[DictionaryPage], pages: Seq[DataPage]) {
    def descriptor: ColumnDescriptor = column.descriptor(optional)
    def reader: PageReader = new PageReader {
      private val it = pages.iterator
      def readDictionaryPage(): DictionaryPage = dictionary.orNull
      def getTotalValueCount: Long = pages.iterator.map(_.getValueCount.toLong).sum
      def readPage(): DataPage = if (it.hasNext) it.next() else null
    }
    def rows: Int = pages.iterator.map(_.getValueCount).sum
  }

  object Chunk {

    /** A chunk of one page whose values section is `values` as it is, after
      * `levels` all 1 for an optional column. */
    def raw(column: Column, optional: Boolean, encoding: Encoding, rows: Int, values: Array[Byte],
        dictionary: Option[DictionaryPage] = None): Chunk = {
      val levels = if (!optional) Array.emptyByteArray else values
      val body = if (optional) levels else values
      Chunk(column, optional, dictionary, Seq(new DataPageV1(BytesInput.from(body), rows, body.length,
        Statistics.getBuilderForReading(column.descriptor(optional).getPrimitiveType).build(),
        Encoding.RLE, Encoding.RLE, encoding)))
    }

    def build(column: Column, optional: Boolean, encoding: Encoding, v2: Boolean, rows: Int, nulls: NullShape,
        shape: RunShape, levelsBitPacked: Boolean, rnd: java.util.Random, indexWidth: Option[Int] = None): Chunk = {
      val present: Array[Boolean] = nulls match {
        case NullShape.None | NullShape.NoneNull => Array.fill(rows)(true)
        case NullShape.AllNull => Array.fill(rows)(false)
        case NullShape.Scattered => Array.fill(rows)(rnd.nextInt(3) != 0)
        case NullShape.InRuns => Array.tabulate(rows)(i => (i / 37) % 2 == 0)
      }
      val distinct = 1 + rnd.nextInt(if (encoding == Encoding.RLE_DICTIONARY) 60 else 1000)
      val pool = Array.fill(distinct)(Values.draw(column, rnd))
      val dictIndices = RunShape.indices(shape, rows, distinct, rnd)
      val values: Array[Any] = Array.tabulate(rows)(i =>
        if (encoding == Encoding.RLE_DICTIONARY || encoding == Encoding.RLE || column.physical == PrimitiveTypeName.BOOLEAN)
          pool(dictIndices(i)) else Values.draw(column, rnd))
      val dictionary = if (encoding != Encoding.RLE_DICTIONARY) None else {
        val w = Values.plainWriter(column)
        pool.foreach(Values.write(w, column, _))
        Some(new DictionaryPage(BytesInput.copy(w.getBytes), distinct, if (v2) Encoding.PLAIN else Encoding.PLAIN_DICTIONARY))
      }
      val minWidth = 32 - Integer.numberOfLeadingZeros(distinct - 1)
      val width = indexWidth.map(math.max(_, minWidth)).getOrElse(minWidth + (if (rnd.nextBoolean()) rnd.nextInt(33 - minWidth) else 0))
      // One to four pages, cut anywhere.
      val cuts = (Seq(0, rows) ++ Seq.fill(rnd.nextInt(4))(rnd.nextInt(rows + 1))).distinct.sorted
      val pages = cuts.sliding(2).collect { case Seq(a, b) if b > a => (a, b) }.map { case (a, b) =>
        val here = present.slice(a, b)
        val kept = (a until b).filter(present(_))
        val valuesBytes: Array[Byte] = encoding match {
          case Encoding.RLE_DICTIONARY =>
            Array(width.toByte) ++ hybrid(kept.map(dictIndices(_)).toArray, width, shape)
          case Encoding.RLE =>
            val w = new RunLengthBitPackingHybridValuesWriter(1, 64, 1 << 20, Alloc)
            kept.foreach(i => w.writeInteger(if (values(i).asInstanceOf[Boolean]) 1 else 0))
            w.getBytes.toByteArray
          case e =>
            val w = Values.writer(column, e)
            kept.foreach(i => Values.write(w, column, values(i)))
            w.getBytes.toByteArray
        }
        val levels = here.map(if (_) 1 else 0)
        val stats: Statistics[_] = Statistics.getBuilderForReading(column.descriptor(optional).getPrimitiveType).build()
        if (v2) {
          val defs = if (!optional) Array.emptyByteArray else hybrid(levels, 1, shape)
          DataPageV2.uncompressed(b - a, levels.count(_ == 0), b - a, BytesInput.empty, BytesInput.from(defs),
            encoding, BytesInput.from(valuesBytes), stats): DataPage
        } else {
          val (defs, dl) =
            if (!optional) (Array.emptyByteArray, Encoding.RLE)
            else if (levelsBitPacked) {
              val w = new ByteBitPackingValuesWriter(1, Packer.BIG_ENDIAN)
              levels.foreach(w.writeInteger)
              (w.getBytes.toByteArray, Encoding.BIT_PACKED)
            } else {
              val h = hybrid(levels, 1, shape)
              (le(h.length) ++ h, Encoding.RLE)
            }
          val body = defs ++ valuesBytes
          new DataPageV1(BytesInput.from(body), b - a, body.length, stats, Encoding.RLE, dl, encoding): DataPage
        }
      }.toSeq
      Chunk(column, optional, dictionary, pages)
    }
  }

  /** Values as each physical type stores them, drawn from pools that put
    * its edges side by side. */
  object Values {
    def draw(c: Column, rnd: java.util.Random): Any = c.physical match {
      case PrimitiveTypeName.BOOLEAN => rnd.nextBoolean()
      case PrimitiveTypeName.INT32 => Seq(0, -1, 1, Int.MinValue, Int.MaxValue, rnd.nextInt())(rnd.nextInt(6))
      case PrimitiveTypeName.INT64 => Seq(0L, -1L, Long.MinValue, Long.MaxValue, rnd.nextLong())(rnd.nextInt(5))
      case PrimitiveTypeName.FLOAT =>
        Seq(0.0f, -0.0f, Float.NaN, Float.PositiveInfinity, Float.MinPositiveValue, rnd.nextFloat() * 1000)(rnd.nextInt(6))
      case PrimitiveTypeName.DOUBLE =>
        Seq(0.0, -0.0, Double.NaN, Double.NegativeInfinity, Double.MaxValue, rnd.nextGaussian())(rnd.nextInt(6))
      case PrimitiveTypeName.INT96 =>
        // Nanoseconds of a day and a Julian day a few years either side of 1970.
        val b = java.nio.ByteBuffer.allocate(12).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.putLong((rnd.nextLong() & Long.MaxValue) % 86400000000000L).putInt(2440588 + rnd.nextInt(4000) - 2000)
        b.array
      case PrimitiveTypeName.FIXED_LEN_BYTE_ARRAY => Array.fill[Byte](c.length.get)(rnd.nextInt(256).toByte)
      case _ => Array.fill[Byte](rnd.nextInt(12))(rnd.nextInt(256).toByte)
    }

    def plainWriter(c: Column): ValuesWriter = c.physical match {
      case PrimitiveTypeName.BOOLEAN => new BooleanPlainValuesWriter
      case PrimitiveTypeName.INT96 => new FixedLenByteArrayPlainValuesWriter(12, 64, 1 << 20, Alloc)
      case PrimitiveTypeName.FIXED_LEN_BYTE_ARRAY => new FixedLenByteArrayPlainValuesWriter(c.length.get, 64, 1 << 20, Alloc)
      case _ => plain()
    }

    def writer(c: Column, e: Encoding): ValuesWriter = (e, c.physical) match {
      case (Encoding.PLAIN, _) => plainWriter(c)
      case (Encoding.DELTA_BINARY_PACKED, PrimitiveTypeName.INT32) => new DeltaBinaryPackingValuesWriterForInteger(64, 1 << 20, Alloc)
      case (Encoding.DELTA_BINARY_PACKED, _) => new DeltaBinaryPackingValuesWriterForLong(64, 1 << 20, Alloc)
      case (Encoding.DELTA_LENGTH_BYTE_ARRAY, _) => new DeltaLengthByteArrayValuesWriter(64, 1 << 20, Alloc)
      case (Encoding.DELTA_BYTE_ARRAY, _) => new DeltaByteArrayWriter(64, 1 << 20, Alloc)
      case (Encoding.BYTE_STREAM_SPLIT, PrimitiveTypeName.FLOAT) =>
        new ByteStreamSplitValuesWriter.FloatByteStreamSplitValuesWriter(64, 1 << 20, Alloc)
      case (Encoding.BYTE_STREAM_SPLIT, PrimitiveTypeName.DOUBLE) =>
        new ByteStreamSplitValuesWriter.DoubleByteStreamSplitValuesWriter(64, 1 << 20, Alloc)
      case (Encoding.BYTE_STREAM_SPLIT, PrimitiveTypeName.INT32) =>
        new ByteStreamSplitValuesWriter.IntegerByteStreamSplitValuesWriter(64, 1 << 20, Alloc)
      case (Encoding.BYTE_STREAM_SPLIT, PrimitiveTypeName.INT64) =>
        new ByteStreamSplitValuesWriter.LongByteStreamSplitValuesWriter(64, 1 << 20, Alloc)
      case (Encoding.BYTE_STREAM_SPLIT, _) =>
        new ByteStreamSplitValuesWriter.FixedLenByteArrayByteStreamSplitValuesWriter(c.length.get, 64, 1 << 20, Alloc)
      case other => throw new IllegalArgumentException(s"no writer for $other")
    }

    def write(w: ValuesWriter, c: Column, v: Any): Unit = v match {
      case b: Boolean => w.writeBoolean(b)
      case i: Int => w.writeInteger(i)
      case l: Long => w.writeLong(l)
      case f: Float => w.writeFloat(f)
      case d: Double => w.writeDouble(d)
      case a: Array[Byte] => w.writeBytes(Binary.fromConstantByteArray(a))
      case other => throw new IllegalArgumentException(s"no value $other")
    }
  }

  /** A dictionary page of `values`, PLAIN. */
  def dictionaryOf(c: Column, values: Seq[Any]): DictionaryPage = {
    val w = Values.plainWriter(c)
    values.foreach(Values.write(w, c, _))
    new DictionaryPage(BytesInput.copy(w.getBytes), values.length, Encoding.PLAIN)
  }

  /** A DELTA_BYTE_ARRAY page of `prefixes` and `suffixes` as they are, made
    * of parquet-mr's own delta writers. */
  def deltaStrings(prefixes: Seq[Int], suffixes: Seq[String], column: Column = Bytes): Chunk = {
    val p = new DeltaBinaryPackingValuesWriterForInteger(64, 1 << 20, Alloc)
    prefixes.foreach(p.writeInteger)
    val s = new DeltaLengthByteArrayValuesWriter(64, 1 << 20, Alloc)
    suffixes.foreach(x => s.writeBytes(Binary.fromString(x)))
    Chunk.raw(column, optional = false, Encoding.DELTA_BYTE_ARRAY, prefixes.length,
      p.getBytes.toByteArray ++ s.getBytes.toByteArray)
  }

  /** The chunk's rows as the decoder reads them, `batch` at a time: each a
    * value as its vector boxes it, or None for NULL. */
  def decode(chunk: Chunk, rows: Int, batch: Int): Vector[Option[Any]] = {
    val utf8 = StandardCharsets.UTF_8.newDecoder()
    val reader = new ColumnChunkReader(chunk.reader, chunk.descriptor, chunk.column.decoding, "page", "c", () => utf8)
    val out = Vector.newBuilder[Option[Any]]
    var done = 0
    while (done < rows) {
      val n = math.min(batch, rows - done)
      val vec = ColumnVector.allocate(chunk.column.decoding.dataType, math.max(n, ColumnarBatch.DefaultCapacity))
      reader.read(vec, 0, n, done.toLong)
      (0 until n).foreach(i => out += (if (vec.isNull(i)) None else Some(vec match {
        case t: com.transformer.core.TimestampVector => t.values(i)
        case _ => normal(vec.getBoxed(i))
      })))
      done += n
    }
    out.result()
  }

  /** The chunk's rows as parquet-mr's `ColumnReaderImpl` reads them, each
    * converted to what the decoder gives for it. */
  def library(chunk: Chunk): Vector[Option[Any]] = {
    val d = chunk.descriptor
    val r = new ColumnReaderImpl(d, chunk.reader, new PrimitiveConverter {}, VersionParser.parse("parquet-mr version 1.14.3 (build x)"))
    Vector.fill(chunk.rows) {
      val v =
        if (r.getCurrentDefinitionLevel < d.getMaxDefinitionLevel) None
        else Some(chunk.column.physical match {
          case PrimitiveTypeName.BOOLEAN => r.getBoolean
          case PrimitiveTypeName.INT32 => r.getInteger
          case PrimitiveTypeName.INT64 => r.getLong
          case PrimitiveTypeName.FLOAT => normal(r.getFloat)
          case PrimitiveTypeName.DOUBLE => normal(r.getDouble)
          case PrimitiveTypeName.INT96 => ParquetPartitionIterator.int96ToMicros(r.getBinary.getBytes)
          case _ => r.getBinary.getBytes.toSeq
        })
      r.consume()
      v
    }
  }

  /** A value compared by what it is: a float or a double by its bits, so
    * NaN equals itself and -0.0 is not 0.0; bytes by content. */
  def normal(v: Any): Any = v match {
    case f: Float => ("float", java.lang.Float.floatToRawIntBits(f))
    case d: Double => ("double", java.lang.Double.doubleToRawLongBits(d))
    case a: Array[Byte] => a.toSeq
    case other => other
  }

  /** `chunk` read by the decoder at several batch sizes against parquet-mr's
    * reading. parquet-mr's hybrid decoder reads a zero-length RLE run's value
    * as every value after it (its count goes below zero and never comes back
    * to it), so a chunk whose streams start with zero-length runs is compared
    * with `plain`, the same chunk without them, which parquet-mr reads. */
  def compare(chunk: Chunk, what: String, plain: Option[Chunk] = None): Unit = {
    val want =
      try library(plain.getOrElse(chunk))
      catch { case e: Exception => throw new AssertionError(s"$what: parquet-mr does not read it", e) }
    for (batch <- Seq(1, 7, 64, 4096)) {
      val got = decode(chunk, chunk.rows, batch)
      if (got != want) {
        val i = got.indices.find(i => got(i) != want(i)).getOrElse(got.length)
        fail(s"$what, batches of $batch: row $i is ${got.lift(i)}, where parquet-mr reads ${want.lift(i)}")
      }
    }
  }
}

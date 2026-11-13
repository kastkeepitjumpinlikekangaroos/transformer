package com.transformer.read.parquet

import io.airlift.compress.lz4.Lz4Decompressor
import io.airlift.compress.snappy.SnappyDecompressor
import io.airlift.compress.zstd.ZstdDecompressor
import org.apache.parquet.bytes.BytesInput
import org.apache.parquet.compression.CompressionCodecFactory
import org.apache.parquet.hadoop.CodecFactory
import org.apache.parquet.hadoop.metadata.CompressionCodecName

import java.io.{ByteArrayInputStream, IOException}
import java.nio.ByteBuffer
import java.util.zip.GZIPInputStream

/** The decompressors a parquet read decodes pages with: every codec the
  * reader reads, each checked against what its page's bytes can hold before
  * anything is allocated for it.
  *
  * A page's header gives the size it decompresses to, and the page is
  * decompressed into an array of that size. A header that lies would have the
  * reader allocate whatever it says: a 4.8 KB file whose bytes were changed
  * asked for 1.8 GB (plans/testing/23, finding 1). So the size is checked
  * first, against the input's ceiling (`maxPageBytes`, [[PastCeiling]]) and
  * against the page's own bytes: a SNAPPY block and every ZSTD frame that
  * carries one give their length, which must be the header's; a ZSTD frame
  * without one is walked a block at a time for the most its blocks can make;
  * and GZIP, LZ4 and LZ4_RAW, whose bytes give no length, cannot decompress to
  * more than their codec's most compact encoding of a byte allows (1,032 to
  * 1 for deflate, 255 to 1 for LZ4). Hadoop's LZ4 frame gives each block's
  * length, each checked against the bytes left before the block is read.
  *
  * parquet-mr's ZSTD and SNAPPY codecs are zstd-jni and snappy-java, each of
  * which copies a native library out of its jar to a temporary file the first
  * time a JVM uses it, deletes it as the JVM exits, and loads it, which macOS
  * checks as it would any new library: 170 ms of every query over a ZSTD
  * file, which every file of the polymarket dataset is, before its first page
  * decoded. A SNAPPY page is decoded by aircompressor, written in Java, which
  * ships with parquet-mr and decodes as fast. A ZSTD page is decoded by
  * zstd-jni once its library has loaded, which the first ZSTD reader starts
  * on a thread of its own, and by aircompressor until then: in Java, ZSTD
  * decodes slower, a top-n over three columns of the orderbook day 0.6 s
  * slower, but a query over a small file ends before the library would have
  * loaded. Both decode a page to the same bytes; a test chooses the decoder a
  * page at a time (`ParquetReader.zstdDecoder`) to hold them to it. GZIP is inflated by the
  * JDK, and both LZ4s by aircompressor; parquet-mr's own codecs (Hadoop's)
  * allocated what a frame's lengths said before reading them.
  *
  * A reader's own (`ParquetReader.open`): parquet-mr asks it for a
  * decompressor a column chunk, on the reader's thread, and releases it as
  * the reader closes. */
private[parquet] final class PageCodecs(maxPageBytes: Long) extends CompressionCodecFactory {

  private var parquetMr: CodecFactory = _

  private def library: CodecFactory = {
    if (parquetMr == null) parquetMr = new CodecFactory(ParquetReader.defaultConf, 0)
    parquetMr
  }

  def getDecompressor(codec: CompressionCodecName): CompressionCodecFactory.BytesInputDecompressor = codec match {
    case CompressionCodecName.ZSTD =>
      ParquetReader.zstdDecoder match {
        // zstd-jni's library loads as its class does, on the first page
        // given to it.
        case Some(choose) => PageCodecs.zstd(choose, maxPageBytes)
        case None =>
          PageCodecs.loadZstdJni()
          PageCodecs.zstd(() => PageCodecs.zstdJniLoaded, maxPageBytes)
      }
    case CompressionCodecName.SNAPPY => PageCodecs.snappy(maxPageBytes)
    case CompressionCodecName.GZIP => PageCodecs.gzip(maxPageBytes)
    case CompressionCodecName.LZ4 => PageCodecs.lz4Hadoop(maxPageBytes)
    case CompressionCodecName.LZ4_RAW => PageCodecs.lz4Raw(maxPageBytes)
    case CompressionCodecName.UNCOMPRESSED => PageCodecs.uncompressed(maxPageBytes)
    // BROTLI and LZO, whose codec classes nothing here ships: a view holding
    // them is refused as it opens (`ParquetReader.decompresses`).
    case other => PageCodecs.checked(library.getDecompressor(other), other.name, maxPageBytes)
  }

  /** A read compresses nothing; parquet-mr's, should anything ask. */
  def getCompressor(codec: CompressionCodecName): CompressionCodecFactory.BytesInputCompressor =
    library.getCompressor(codec)

  def release(): Unit =
    if (parquetMr != null) {
      parquetMr.release()
      parquetMr = null
    }
}

private[parquet] object PageCodecs {

  /** A page whose header gives more bytes uncompressed than the input's
    * ceiling allows (`maxPageBytes`, decision 1 of plans/testing/23): refused
    * before anything is allocated for it, naming the size and the option. */
  final class PastCeiling(val claimed: Long, val ceiling: Long)
      extends RuntimeException(s"a page holds $claimed bytes uncompressed, past the $ceiling bytes maxPageBytes allows")

  /** Whether a page of `codec` is decoded here, never by parquet-mr. */
  def decodes(codec: CompressionCodecName): Boolean = codec match {
    case CompressionCodecName.ZSTD | CompressionCodecName.SNAPPY | CompressionCodecName.GZIP |
         CompressionCodecName.LZ4 | CompressionCodecName.LZ4_RAW | CompressionCodecName.UNCOMPRESSED => true
    case _ => false
  }

  /** The most bytes deflate (GZIP) and LZ4 can decompress one byte of their
    * input to: zlib's documented 1,032 to 1, and LZ4's 255 to 1, a length
    * byte of a match adding 255. A GZIP member's header and trailer, and a
    * LZ4 block's token, only lower what a page can hold. */
  val DeflateExpansion: Long = 1032L
  val Lz4Expansion: Long = 255L

  /** ZSTD pages, decoded by zstd-jni when `jni` says its library has loaded,
    * by aircompressor otherwise. */
  def zstd(jni: () => Boolean, maxPageBytes: Long = ParquetReader.DefaultMaxPageBytes)
      : CompressionCodecFactory.BytesInputDecompressor = new Zstd(jni, maxPageBytes)

  /** SNAPPY pages, decoded by aircompressor. */
  def snappy(maxPageBytes: Long = ParquetReader.DefaultMaxPageBytes): CompressionCodecFactory.BytesInputDecompressor =
    new Snappy(maxPageBytes)

  def gzip(maxPageBytes: Long = ParquetReader.DefaultMaxPageBytes): CompressionCodecFactory.BytesInputDecompressor =
    new Gzip(maxPageBytes)

  def lz4Raw(maxPageBytes: Long = ParquetReader.DefaultMaxPageBytes): CompressionCodecFactory.BytesInputDecompressor =
    new Lz4Raw(maxPageBytes)

  def lz4Hadoop(maxPageBytes: Long = ParquetReader.DefaultMaxPageBytes): CompressionCodecFactory.BytesInputDecompressor =
    new Lz4Hadoop(maxPageBytes)

  /** An uncompressed page is its bytes, which parquet-mr has already read
    * out of the chunk: only the ceiling is checked. */
  def uncompressed(maxPageBytes: Long): CompressionCodecFactory.BytesInputDecompressor =
    new CompressionCodecFactory.BytesInputDecompressor {
      def decompress(bytes: BytesInput, uncompressedSize: Int): BytesInput = {
        claimed("UNCOMPRESSED", uncompressedSize, maxPageBytes)
        bytes
      }
      def decompress(input: ByteBuffer, compressedSize: Int, output: ByteBuffer, uncompressedSize: Int): Unit = {
        claimed("UNCOMPRESSED", uncompressedSize, maxPageBytes)
        val in = input.duplicate
        in.limit(in.position + compressedSize)
        output.put(in)
        ()
      }
      def release(): Unit = ()
    }

  /** parquet-mr's decompressor for `codec`, behind the ceiling. */
  def checked(inner: CompressionCodecFactory.BytesInputDecompressor, codec: String, maxPageBytes: Long)
      : CompressionCodecFactory.BytesInputDecompressor =
    new CompressionCodecFactory.BytesInputDecompressor {
      def decompress(bytes: BytesInput, uncompressedSize: Int): BytesInput = {
        claimed(codec, uncompressedSize, maxPageBytes)
        inner.decompress(bytes, uncompressedSize)
      }
      def decompress(input: ByteBuffer, compressedSize: Int, output: ByteBuffer, uncompressedSize: Int): Unit = {
        claimed(codec, uncompressedSize, maxPageBytes)
        inner.decompress(input, compressedSize, output, uncompressedSize)
      }
      def release(): Unit = inner.release()
    }

  /** A size a page's header gives, checked as a size before anything else:
    * not negative, and within the ceiling. */
  private def claimed(codec: String, uncompressedSize: Int, maxPageBytes: Long): Unit = {
    if (uncompressedSize < 0)
      throw new ParquetReader.Malformed("page-size-negative", s"a $codec page's header gives $uncompressedSize bytes uncompressed")
    if (uncompressedSize > maxPageBytes) throw new PastCeiling(uncompressedSize.toLong, maxPageBytes)
  }

  private val zstdJniStarted = new java.util.concurrent.atomic.AtomicBoolean(false)
  @volatile private var zstdJniLoaded = false

  /** Load zstd-jni's library on a thread of its own, once a JVM. A library
    * that does not load leaves ZSTD to aircompressor. */
  private def loadZstdJni(): Unit =
    if (zstdJniStarted.compareAndSet(false, true)) {
      val t = new Thread(() => {
        try {
          com.github.luben.zstd.util.Native.load()
          zstdJniLoaded = true
        } catch { case _: Throwable => () }
      }, "transformer-zstd-jni-load")
      t.setDaemon(true)
      t.start()
    }

  /** Pages of one codec, each decompressed whole into an array of the size
    * its header gives, which it must fill exactly, once that size is checked
    * against the ceiling and against what the page's bytes can hold
    * ([[Frame]]). */
  private abstract class Pages(val codec: String, maxPageBytes: Long)
      extends CompressionCodecFactory.BytesInputDecompressor {

    /** What a page's bytes, `a` from `from` to `until`, can decompress to,
      * by its codec's own frame or its codec's most compact encoding; throws
      * when the bytes are no frame of the codec. */
    protected def frame(a: Array[Byte], from: Int, until: Int): Frame

    /** Decompress `a` from `from` to `until` into `out`, whole; the bytes
      * written. */
    protected def decode(a: Array[Byte], from: Int, until: Int, out: Array[Byte]): Int

    def decompress(bytes: BytesInput, uncompressedSize: Int): BytesInput = {
      val in = ColumnChunkReader.PageBytes.of(bytes)
      BytesInput.from(decompressed(in.array, in.from, in.until, uncompressedSize))
    }

    def decompress(input: ByteBuffer, compressedSize: Int, output: ByteBuffer, uncompressedSize: Int): Unit = {
      val in = new Array[Byte](compressedSize)
      input.duplicate.get(in)
      output.put(decompressed(in, 0, compressedSize, uncompressedSize))
      ()
    }

    private def decompressed(a: Array[Byte], from: Int, until: Int, uncompressedSize: Int): Array[Byte] = {
      claimed(codec, uncompressedSize, maxPageBytes)
      // No bytes for no bytes: a page v2 of no values compresses its empty
      // values to nothing, which is no SNAPPY block or ZSTD frame, and which
      // parquet-mr's codecs read as nothing.
      if (until == from && uncompressedSize == 0) return Array.emptyByteArray
      val f = frame(a, from, until)
      if (f.exact >= 0 && f.exact != uncompressedSize)
        throw new ParquetReader.Malformed("page-size-not-its-frames",
          s"a $codec page decompresses to ${f.exact} bytes, not the $uncompressedSize its header gives")
      if (uncompressedSize > f.most)
        throw new ParquetReader.Malformed("page-size-past-its-bytes",
          s"its header gives $uncompressedSize bytes uncompressed, more than the ${f.most} a $codec page of " +
            s"${until - from} bytes holds")
      val out = new Array[Byte](uncompressedSize)
      val written = decode(a, from, until, out)
      if (written != uncompressedSize)
        throw new IOException(s"a $codec page decompresses to $written bytes, not the $uncompressedSize its header gives")
      out
    }

    def release(): Unit = ()
  }

  /** What a page's bytes decompress to: `exact`, when its frame gives it
    * (-1 when not), and at `most`. */
  final case class Frame(most: Long, exact: Long)

  /** The most `compressed` bytes of a codec that gives no length decompress
    * to, by the codec's most compact encoding of a byte, `expansion` to 1. */
  private def unframed(compressed: Int, expansion: Long): Frame = Frame(expansion * compressed, -1L)

  /** A SNAPPY block starts with its length, a varint, which must be the
    * header's. */
  private final class Snappy(maxPageBytes: Long) extends Pages("SNAPPY", maxPageBytes) {
    private val decompressor = new SnappyDecompressor

    protected def frame(a: Array[Byte], from: Int, until: Int): Frame = {
      var n = 0L
      var shift = 0
      var i = from
      var more = true
      while (more) {
        if (i >= until || shift > 28)
          throw new ParquetReader.Malformed("snappy-length", "a SNAPPY page whose block gives no length")
        val b = a(i) & 0xff
        n |= (b & 0x7fL) << shift
        shift += 7
        i += 1
        more = (b & 0x80) != 0
      }
      Frame(n, n)
    }

    protected def decode(a: Array[Byte], from: Int, until: Int, out: Array[Byte]): Int =
      decompressor.decompress(a, from, until - from, out, 0, out.length)
  }

  /** ZSTD frames, decoded by zstd-jni when `jni` says its library has
    * loaded and by aircompressor until then; what they make is what
    * [[zstdFrame]] walks them to. */
  private final class Zstd(jni: () => Boolean, maxPageBytes: Long) extends Pages("ZSTD", maxPageBytes) {
    private val inJava = new ZstdDecompressor

    protected def frame(a: Array[Byte], from: Int, until: Int): Frame = zstdFrame(a, from, until)

    protected def decode(a: Array[Byte], from: Int, until: Int, out: Array[Byte]): Int =
      if (!jni()) inJava.decompress(a, from, until - from, out, 0, out.length)
      else {
        val n = com.github.luben.zstd.Zstd.decompressByteArray(out, 0, out.length, a, from, until - from)
        if (com.github.luben.zstd.Zstd.isError(n))
          throw new IOException(s"a ZSTD page does not decompress: ${com.github.luben.zstd.Zstd.getErrorName(n)}")
        n.toInt
      }
  }

  /** What the ZSTD frames in `a` from `from` to `until` decompress to (RFC
    * 8878): exactly the content sizes they give, when every frame gives one;
    * at most, for a frame that does not, its raw and RLE blocks' sizes and,
    * for each compressed block, the most a block makes, 128 KiB or the
    * frame's window if smaller. A skippable frame makes nothing. Throws when
    * the bytes are not ZSTD frames. */
  def zstdFrame(a: Array[Byte], from: Int, until: Int): Frame = {
    def malformed(why: String) = new ParquetReader.Malformed("zstd-frame", s"a ZSTD page whose bytes $why")
    def le(at: Int, n: Int): Long = {
      if (at + n > until) throw malformed("end inside a frame's header")
      var v = 0L
      var i = 0
      while (i < n) { v |= (a(at + i) & 0xffL) << (8 * i); i += 1 }
      v
    }
    var pos = from
    var total = 0L
    var allSized = true
    while (pos < until) {
      val magic = le(pos, 4)
      pos += 4
      if ((magic & 0xfffffff0L) == 0x184d2a50L) {
        val size = le(pos, 4)
        pos += 4
        if (size > until - pos) throw malformed("hold a skippable frame past their end")
        pos += size.toInt
      } else if (magic == 0xfd2fb528L) {
        val fhd = le(pos, 1).toInt
        pos += 1
        if ((fhd & 0x08) != 0) throw malformed("set a frame header's reserved bit")
        val single = (fhd & 0x20) != 0
        var window = 0L
        if (!single) {
          val wd = le(pos, 1).toInt
          pos += 1
          val exponent = wd >>> 3
          val base = 1L << (10 + exponent)
          window = base + (base / 8) * (wd & 7)
        }
        pos += Array(0, 1, 2, 4)(fhd & 3)
        val fcsBytes = (fhd >>> 6) match {
          case 0 => if (single) 1 else 0
          case 1 => 2
          case 2 => 4
          case _ => 8
        }
        val contentSize = if (fcsBytes == 0) -1L else {
          val v = le(pos, fcsBytes)
          if (fcsBytes == 2) v + 256 else v
        }
        pos += fcsBytes
        if (single) window = contentSize
        val blockMost = if (window < 0 || window > 131072L) 131072L else window
        var made = 0L
        var last = false
        while (!last) {
          val header = le(pos, 3).toInt
          pos += 3
          last = (header & 1) != 0
          val size = header >>> 3
          (header >>> 1) & 3 match {
            case 0 =>
              if (size > until - pos) throw malformed("hold a raw block past their end")
              pos += size
              made += size
            case 1 =>
              if (pos >= until) throw malformed("hold an RLE block past their end")
              pos += 1
              made += size
            case 2 =>
              if (size > until - pos) throw malformed("hold a compressed block past their end")
              pos += size
              made += blockMost
            case _ => throw malformed("hold a block of the reserved type")
          }
        }
        if ((fhd & 0x04) != 0) {
          if (until - pos < 4) throw malformed("end inside a frame's checksum")
          pos += 4
        }
        if (contentSize < 0) allSized = false
        total += (if (contentSize >= 0) contentSize else made)
      } else throw malformed("are not a ZSTD frame")
    }
    Frame(total, if (allSized) total else -1L)
  }

  /** GZIP members, inflated by the JDK, which reads one member after
    * another as parquet-mr's codec does. */
  private final class Gzip(maxPageBytes: Long) extends Pages("GZIP", maxPageBytes) {
    protected def frame(a: Array[Byte], from: Int, until: Int): Frame = unframed(until - from, DeflateExpansion)

    protected def decode(a: Array[Byte], from: Int, until: Int, out: Array[Byte]): Int = {
      val in = new GZIPInputStream(new ByteArrayInputStream(a, from, until - from))
      try {
        var n = 0
        var r = 0
        while (n < out.length && { r = in.read(out, n, out.length - n); r > 0 }) n += r
        // Bytes past the header's size: the page is not the one its header
        // describes. A member whose trailer (its CRC and its size) is cut
        // short or missing, once the header's bytes are out, reads as
        // Hadoop's codec read it, never looking at the trailer (DuckDB's
        // oob_gzip files).
        val more = n == out.length && (try in.read() >= 0 catch { case _: IOException => false })
        if (more)
          throw new ParquetReader.Malformed("gzip-past-its-size",
            s"a GZIP page decompresses to more than the ${out.length} bytes its header gives")
        n
      } finally in.close()
    }
  }

  /** LZ4_RAW: one LZ4 block, with no length of its own. */
  private final class Lz4Raw(maxPageBytes: Long) extends Pages("LZ4_RAW", maxPageBytes) {
    private val decompressor = new Lz4Decompressor

    protected def frame(a: Array[Byte], from: Int, until: Int): Frame = unframed(until - from, Lz4Expansion)

    protected def decode(a: Array[Byte], from: Int, until: Int, out: Array[Byte]): Int =
      decompressor.decompress(a, from, until - from, out, 0, out.length)
  }

  /** LZ4 as Hadoop frames it, which parquet's `LZ4` is: blocks, each its
    * length uncompressed (four bytes, big-endian), then chunks of LZ4, each
    * its length compressed and its bytes, until the block's length is made.
    * Every length is checked against the bytes left and the array left
    * before a chunk is decoded. */
  private final class Lz4Hadoop(maxPageBytes: Long) extends Pages("LZ4", maxPageBytes) {
    private val decompressor = new Lz4Decompressor

    protected def frame(a: Array[Byte], from: Int, until: Int): Frame = unframed(until - from, Lz4Expansion)

    private def be(a: Array[Byte], at: Int, until: Int): Int = {
      if (until - at < 4) throw new ParquetReader.Malformed("lz4-frame", "an LZ4 page whose frame ends inside a length")
      (a(at) & 0xff) << 24 | (a(at + 1) & 0xff) << 16 | (a(at + 2) & 0xff) << 8 | (a(at + 3) & 0xff)
    }

    protected def decode(a: Array[Byte], from: Int, until: Int, out: Array[Byte]): Int = {
      var pos = from
      var n = 0
      while (pos < until) {
        val block = be(a, pos, until)
        pos += 4
        if (block < 0 || block > out.length - n)
          throw new ParquetReader.Malformed("lz4-frame",
            s"an LZ4 page whose frame gives a block of $block bytes, past the ${out.length - n} its header leaves")
        val end = n + block
        while (n < end) {
          val chunk = be(a, pos, until)
          pos += 4
          if (chunk < 0 || chunk > until - pos)
            throw new ParquetReader.Malformed("lz4-frame",
              s"an LZ4 page whose frame gives a chunk of $chunk bytes, past the ${until - pos} it holds")
          n += decompressor.decompress(a, pos, chunk, out, n, end - n)
          pos += chunk
        }
      }
      n
    }
  }
}

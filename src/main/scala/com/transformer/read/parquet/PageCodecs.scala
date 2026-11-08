package com.transformer.read.parquet

import com.github.luben.zstd.Zstd
import io.airlift.compress.Decompressor
import io.airlift.compress.snappy.SnappyDecompressor
import io.airlift.compress.zstd.ZstdDecompressor
import org.apache.hadoop.conf.Configuration
import org.apache.parquet.bytes.BytesInput
import org.apache.parquet.compression.CompressionCodecFactory
import org.apache.parquet.hadoop.CodecFactory
import org.apache.parquet.hadoop.metadata.CompressionCodecName

import java.io.IOException
import java.nio.ByteBuffer

/** The decompressors a parquet read decodes pages with: ZSTD and SNAPPY
  * without waiting for a native library, and every other codec by
  * parquet-mr's own factory, made only when a file holds one.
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
  * loaded. Both decode a page to the same bytes.
  *
  * A reader's own (`ParquetReader.open`): parquet-mr asks it for a
  * decompressor a column chunk, on the reader's thread, and releases it as
  * the reader closes. */
private[parquet] final class PageCodecs(conf: Configuration) extends CompressionCodecFactory {

  private var parquetMr: CodecFactory = _

  private def library: CodecFactory = {
    if (parquetMr == null) parquetMr = new CodecFactory(conf, 0)
    parquetMr
  }

  def getDecompressor(codec: CompressionCodecName): CompressionCodecFactory.BytesInputDecompressor = codec match {
    case CompressionCodecName.ZSTD =>
      PageCodecs.loadZstdJni()
      PageCodecs.zstd(() => PageCodecs.zstdJniLoaded)
    case CompressionCodecName.SNAPPY => PageCodecs.snappy
    case other => library.getDecompressor(other)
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

  /** Whether a page of `codec` is decoded here, never by parquet-mr. */
  def decodes(codec: CompressionCodecName): Boolean =
    codec == CompressionCodecName.ZSTD || codec == CompressionCodecName.SNAPPY

  /** ZSTD pages, decoded by zstd-jni when `jni` says its library has loaded,
    * by aircompressor otherwise. */
  def zstd(jni: () => Boolean): CompressionCodecFactory.BytesInputDecompressor = new Pages(new ZstdPages(jni), "ZSTD")

  /** SNAPPY pages, decoded by aircompressor. */
  def snappy: CompressionCodecFactory.BytesInputDecompressor = new Pages(new SnappyDecompressor, "SNAPPY")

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

  /** ZSTD frames, decoded by zstd-jni when `jni` says its library has
    * loaded and by aircompressor until then. */
  private final class ZstdPages(jni: () => Boolean) extends Decompressor {
    private val inJava = new ZstdDecompressor

    def decompress(in: Array[Byte], inOffset: Int, inLength: Int, out: Array[Byte], outOffset: Int, maxLength: Int): Int =
      if (!jni()) inJava.decompress(in, inOffset, inLength, out, outOffset, maxLength)
      else {
        val n = Zstd.decompressByteArray(out, outOffset, maxLength, in, inOffset, inLength)
        if (Zstd.isError(n)) throw new IOException(s"a ZSTD page does not decompress: ${Zstd.getErrorName(n)}")
        n.toInt
      }

    def decompress(in: ByteBuffer, out: ByteBuffer): Unit = inJava.decompress(in, out)
  }

  /** Pages of one codec, each decompressed whole into an array of the size
    * its header gives, which it must fill exactly. */
  private final class Pages(decompressor: Decompressor, codec: String)
      extends CompressionCodecFactory.BytesInputDecompressor {

    def decompress(bytes: BytesInput, uncompressedSize: Int): BytesInput = {
      val in = ColumnChunkReader.PageBytes.of(bytes)
      // No bytes for no bytes: a page v2 of no values compresses its empty
      // values to nothing, which is no SNAPPY block or ZSTD frame, and which
      // parquet-mr's codecs read as nothing.
      if (in.until == in.from && uncompressedSize == 0) return BytesInput.empty
      val out = new Array[Byte](uncompressedSize)
      filled(decompressor.decompress(in.array, in.from, in.until - in.from, out, 0, uncompressedSize), uncompressedSize)
      BytesInput.from(out)
    }

    def decompress(input: ByteBuffer, compressedSize: Int, output: ByteBuffer, uncompressedSize: Int): Unit = {
      val in = new Array[Byte](compressedSize)
      input.duplicate.get(in)
      val out = new Array[Byte](uncompressedSize)
      filled(decompressor.decompress(in, 0, compressedSize, out, 0, uncompressedSize), uncompressedSize)
      output.put(out)
      ()
    }

    private def filled(written: Int, expected: Int): Unit =
      if (written != expected)
        throw new IOException(s"a $codec page decompresses to $written bytes, not the $expected its header gives")

    def release(): Unit = ()
  }
}

package com.transformer.read.parquet

import com.transformer.core.{CatalogView, ColumnarBatch}
import org.apache.parquet.column.ParquetProperties.WriterVersion
import org.apache.parquet.format.PageType
import org.apache.parquet.hadoop.metadata.CompressionCodecName
import org.junit.Assert._
import org.junit.Test

import java.lang.management.ManagementFactory
import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.TimeUnit

/** A length, count or offset a parquet file gives is checked against the
  * bytes that can hold it before anything is allocated for it
  * (plans/testing/23, W1).
  *
  * Each test hands the reader a file that lies about one size at one of the
  * places a size was trusted, and holds the read to two things: it ends in
  * the reader's refusal naming the file, the column and the row group, and
  * every thread of the JVM allocates less than [[Bound]] doing it. Each lie
  * claims hundreds of megabytes, which the reader allocated, or tried to,
  * before (a 4.8 KB file asked for 17 GB). The files are written by
  * parquet-mr and edited with [[ExternalParquet.rewritePages]] and
  * `rewriteFooter`, which keep every other offset true.
  */
class ParquetMalformedTest {
  import ParquetMalformedTest._

  /** The audit's mutant (finding 1): `pyarrow/nulls_at_page_edges.parquet`
    * with bytes 6381 to 6384 set to `ff ff ff 7f`, which turns the last
    * column chunk's `total_compressed_size`, a varint, into 17 GB. parquet-mr
    * allocated that, 8 MB at a time, before reading a byte of it, and the
    * read ended in `OutOfMemoryError` at 1 GB of heap. */
  @Test def findingOnesMutantIsRefusedBeforeItsChunkIsAllocated(): Unit = {
    val bytes = Files.readAllBytes(Paths.get("src/test/data/parquet-testing/pyarrow/nulls_at_page_edges.parquet"))
    assertEquals(6753, bytes.length)
    Seq(0xff, 0xff, 0xff, 0x7f).zipWithIndex.foreach { case (b, i) => bytes(6381 + i) = b.toByte }
    val file = newDir().resolve("mutant.parquet")
    Files.write(file, bytes)
    val msg = refusalWithin(file)(readAll(file))
    assertEquals(s"Parquet file '$file' column 's', row group 11: its column chunk of 17179869164 bytes at byte 4199 " +
      "runs past the file's end, at byte 6753", msg)
  }

  /** A column chunk the footer places past the file's end, or gives a
    * negative size or start, is refused as the view opens. */
  @Test def aColumnChunkPastTheFilesEndIsRefusedAsTheViewOpens(): Unit = {
    for ((size, start, what) <- Seq(
        (Some(1L << 34), None, "its column chunk of 17179869184 bytes at byte"),
        (Some(-1L), None, "its column chunk is -1 bytes long"),
        (None, Some(-5L), "its column chunk starts at byte -5"))) {
      val file = ints(rows = 100)
      ExternalParquet.rewriteFooter(file) { fm =>
        val m = fm.getRow_groups.get(0).getColumns.get(1).getMeta_data
        size.foreach(m.setTotal_compressed_size)
        start.foreach(s => m.setData_page_offset(s))
      }
      val msg = refusalWithin(file)(ParquetReader.fromPath(file.toString))
      assertTrue(msg, msg.startsWith(s"Parquet file '$file' column 'b', row group 0: $what"))
    }
  }

  /** A row group whose footer gives it fewer than no rows read as none, and
    * the partition that read it returned no more rows without closing the
    * file, which `--config=leaks` found left open (the mutation property, at
    * its last checks); `COUNT(*)` counted it below zero. It is refused as the
    * view opens. */
  @Test def aRowGroupOfNegativeRowsIsRefusedAsTheViewOpens(): Unit = {
    val file = ints(rows = 20)
    ExternalParquet.rewriteFooter(file)(_.getRow_groups.get(0).setNum_rows(-1L))
    val msg = refusalWithin(file)(ParquetReader.fromPath(file.toString))
    assertEquals(s"Parquet file '$file' row group 0: its footer gives it -1 rows", msg)
  }

  /** A page whose header says it runs past its column chunk: parquet-mr
    * reads the last chunk of a row group on past its end, for files whose
    * writer left a dictionary page's header out of the chunk's length, and
    * allocated what the header said before reading it. The last chunk's
    * pages may run on to the file's end and no further; any other's, to its
    * chunk's end. */
  @Test def aPageRunningPastItsChunkIsRefusedBeforeItIsRead(): Unit =
    for (column <- Seq(2, 0)) {
      val file = ints(rows = 100)
      ExternalParquet.rewritePages(file) { p =>
        if (p.column == column && p.index == 0) {
          p.header.setCompressed_page_size(Claim)
          Some((ExternalParquet.headerBytes(p.header), p.data))
        } else None
      }
      val name = if (column == 2) "c" else "a"
      val msg = refusalWithin(file)(readAll(file))
      assertTrue(msg, msg.startsWith(s"Parquet file '$file' column '$name', row group 0: a page does not decode: " +
        s"its page of $Claim bytes at byte "))
      val end = if (column == 2) Files.size(file) else ExternalParquet.chunks(file)(0).getStartingPos +
        ExternalParquet.chunks(file)(0).getTotalSize
      assertTrue(msg, msg.endsWith(s"runs past its column chunk's end, at byte $end"))
    }

  /** A compressed page whose header gives a size uncompressed its bytes
    * cannot make: a SNAPPY block and a ZSTD frame give their own length, and
    * GZIP, LZ4 and LZ4_RAW cannot make more than their most compact encoding
    * allows. Each page was decompressed into an array of the header's size:
    * SNAPPY and ZSTD by the reader's own codecs, the rest by parquet-mr's. */
  @Test def aPageClaimingMoreThanItsCodecMakesIsRefused(): Unit =
    for (codec <- Seq(CompressionCodecName.SNAPPY, CompressionCodecName.ZSTD, CompressionCodecName.GZIP,
        CompressionCodecName.LZ4, CompressionCodecName.LZ4_RAW)) {
      val file = ints(rows = 500, layout = ExternalParquet.Layout(dictionary = false, codec = codec))
      ExternalParquet.rewritePages(file) { p =>
        if (p.column == 0 && p.index == 0) {
          p.header.setUncompressed_page_size(Claim)
          Some((ExternalParquet.headerBytes(p.header), p.data))
        } else None
      }
      val msg = refusalWithin(file)(readAll(file))
      val name = codec.name
      assertTrue(s"$codec: $msg", msg.startsWith(s"Parquet file '$file' column 'a', row group 0: a page does not decode: "))
      assertTrue(s"$codec: $msg",
        msg.contains(s"a $name page decompresses to ") && msg.endsWith(s"not the $Claim its header gives") ||
          msg.contains(s"its header gives $Claim bytes uncompressed, more than the ") && msg.contains(s"a $name page of"))
    }

  /** A page past the input's ceiling, `maxPageBytes`, is refused naming the
    * option and the size, and reads when the option is raised; a header past
    * the default ceiling, 1 GiB, is refused before anything is allocated for
    * it (decision 1 of plans/testing/23). */
  @Test def aPagePastTheCeilingIsRefusedNamingTheOption(): Unit = {
    val file = ints(rows = 500, layout = ExternalParquet.Layout(dictionary = false))
    val page = ExternalParquet.dataPageOffsets(file).head.head
    val size = {
      var s = 0
      ExternalParquet.rewritePages(file) { p => if (p.column == 0 && p.index == 0) s = p.header.getUncompressed_page_size; None }
      s
    }
    val msg = refusalWithin(file)(readAll(file, maxPageBytes = size - 1L))
    assertEquals(s"Parquet file '$file' column 'a', row group 0: a page holds $size bytes uncompressed, past the " +
      s"${size - 1} bytes the input's maxPageBytes allows; raise maxPageBytes to read it", msg)
    assertEquals(500L, readAll(file, maxPageBytes = size.toLong))
    assertTrue(page > 0)
    for (codec <- Seq(CompressionCodecName.UNCOMPRESSED, CompressionCodecName.SNAPPY)) {
      val past = ints(rows = 500, layout = ExternalParquet.Layout(dictionary = false, codec = codec))
      ExternalParquet.rewritePages(past) { p =>
        if (p.column == 0 && p.index == 0) {
          p.header.setUncompressed_page_size((1 << 30) + 1)
          Some((ExternalParquet.headerBytes(p.header), p.data))
        } else None
      }
      val m = refusalWithin(past)(readAll(past))
      assertEquals(s"$codec", s"Parquet file '$past' column 'a', row group 0: a page holds 1073741825 bytes uncompressed, " +
        "past the 1073741824 bytes the input's maxPageBytes allows; raise maxPageBytes to read it", m)
    }
  }

  /** A dictionary page whose header gives more values than its bytes hold,
    * four bytes a value: its arrays were made at the header's size before a
    * value was read. */
  @Test def aDictionaryOfMoreValuesThanItsBytesIsRefused(): Unit = {
    val file = ints(rows = 300, distinct = 7)
    ExternalParquet.rewritePages(file) { p =>
      if (p.column == 0 && p.header.getType == PageType.DICTIONARY_PAGE) {
        p.header.getDictionary_page_header.setNum_values(50 << 20)
        Some((ExternalParquet.headerBytes(p.header), p.data))
      } else None
    }
    val msg = refusalWithin(file)(readAll(file))
    assertEquals(s"Parquet file '$file' column 'a', row group 0: a page does not decode: a dictionary of 52428800 values " +
      "in 28 bytes, which hold 7 at most", msg)
  }

  /** A DELTA_BINARY_PACKED stream whose header gives more values than its
    * page: parquet-mr's reader made an array of them, eight bytes each,
    * before reading one. */
  @Test def aDeltaStreamOfMoreValuesThanItsPageIsRefused(): Unit = {
    val file = newDir().resolve("delta.parquet")
    ExternalParquet.write(file, ExternalParquet.schema("message m { required int64 a; }"),
      (0 until 300).map(i => Seq[Any](i * 7L)),
      ExternalParquet.Layout(dictionary = false, writerVersion = WriterVersion.PARQUET_2_0, checksums = false))
    ExternalParquet.rewritePages(file) { p =>
      if (p.index == 0) {
        // The stream's header: block size, miniblocks, then the count.
        val (_, a) = varint(p.data, 0)
        val (_, b) = varint(p.data, a)
        val (_, c) = varint(p.data, b)
        val data = p.data.take(b) ++ unsignedVarint(20L << 20) ++ p.data.drop(c)
        Some((resized(p, data), data))
      } else None
    }
    val msg = refusalWithin(file)(readAll(file))
    assertEquals(s"Parquet file '$file' column 'a', row group 0: a page does not decode: a DELTA_BINARY_PACKED stream " +
      "of 20971520 values in a page of 300", msg)
  }

  /** A DELTA_BYTE_ARRAY value whose prefix is longer than the value before
    * it: parquet-mr's reader made the value's array, prefix and suffix,
    * before copying the prefix out of the value before. */
  @Test def aDeltaPrefixPastTheValueBeforeItIsRefused(): Unit = {
    val file = newDir().resolve("strings.parquet")
    ExternalParquet.write(file, ExternalParquet.schema("message m { required binary s (STRING); }"),
      (0 until 50).map(i => Seq[Any](s"value-$i")),
      ExternalParquet.Layout(dictionary = false, writerVersion = WriterVersion.PARQUET_2_0, checksums = false))
    ExternalParquet.rewritePages(file) { p =>
      if (p.index == 0) {
        // The prefix lengths' header: block size, miniblocks, count, then the
        // first value, the first string's prefix, a zigzag varint.
        val (_, a) = varint(p.data, 0)
        val (_, b) = varint(p.data, a)
        val (_, c) = varint(p.data, b)
        val (_, d) = varint(p.data, c)
        val data = p.data.take(c) ++ unsignedVarint(2L * Claim) ++ p.data.drop(d)
        Some((resized(p, data), data))
      } else None
    }
    val msg = refusalWithin(file)(readAll(file))
    assertEquals(s"Parquet file '$file' column 's', row group 0: a page does not decode: a DELTA_BYTE_ARRAY value's " +
      s"prefix of $Claim bytes, past the 0 of the value before it", msg)
  }

  /** Hadoop's LZ4 frame gives each chunk's compressed length before its
    * bytes, which Hadoop's codec allocated before reading them. */
  @Test def anLz4FrameWhoseChunkRunsPastItsPageIsRefused(): Unit = {
    val file = ints(rows = 500, layout = ExternalParquet.Layout(dictionary = false, codec = CompressionCodecName.LZ4,
      checksums = false))
    ExternalParquet.rewritePages(file) { p =>
      if (p.column == 0 && p.index == 0) {
        val data = p.data.clone
        java.nio.ByteBuffer.wrap(data, 4, 4).putInt(Claim)
        Some((ExternalParquet.headerBytes(p.header), data))
      } else None
    }
    val msg = refusalWithin(file)(readAll(file))
    assertTrue(msg, msg.startsWith(s"Parquet file '$file' column 'a', row group 0: a page does not decode: an LZ4 page " +
      s"whose frame gives a chunk of $Claim bytes, past the "))
  }

  /** A footer list longer than the footer: parquet-mr's Thrift made a list
    * of that many row groups before reading one. */
  @Test def aFooterListLongerThanItsBytesIsRefused(): Unit = {
    val file = ints(rows = 10)
    // FileMetaData's num_rows (field 3, an i64, 0x16, of 10, zigzag 0x14),
    // then its row groups (field 4, a list, 0x19) of one struct (0x1c):
    // written as a list of 50 Mi, its count a varint.
    ExternalParquet.rewriteFooterBytes(file)(bytes => replaceOnce(bytes, Seq(0x16, 0x14, 0x19, 0x1c),
      Seq(0x16, 0x14, 0x19, 0xfc) ++ unsignedVarint(50L << 20).map(_ & 0xff)))
    val msg = refusalWithin(file)(ParquetReader.fromPath(file.toString))
    assertEquals(s"Parquet file '$file' has a footer that is not valid parquet metadata", msg)
  }

  /** A page header whose byte string is longer than its page: parquet-mr's
    * Thrift made an array of that length, up to 100 MB, before reading it. */
  @Test def aPageHeaderStringLongerThanItsBytesIsRefused(): Unit = {
    val file = ints(rows = 100)
    val marker = Array.fill[Byte](16)('M'.toByte)
    ExternalParquet.rewritePages(file) { p =>
      if (p.column == 0 && p.index == 0) {
        val stats = new org.apache.parquet.format.Statistics()
        stats.setMin_value(marker)
        p.header.getData_page_header.setStatistics(stats)
        val header = ExternalParquet.headerBytes(p.header)
        val at = header.indexOfSlice(marker.toSeq)
        assertEquals(16, header(at - 1).toInt)
        Some((header.take(at - 1) ++ unsignedVarint(90L << 20) ++ header.drop(at), p.data))
      } else None
    }
    val msg = refusalWithin(file)(readAll(file))
    assertTrue(msg, msg.startsWith(s"Parquet file '$file' column 'a', row group 0: a page does not decode: its header at byte "))
    assertTrue(msg, msg.endsWith(s"is not a page header: a count of ${90L << 20} past the bytes left"))
  }

  /** A page header's 32-bit field written as a varint past 32 bits:
    * parquet-mr reads such a varint as some other 32-bit number, and a page
    * v2's definition levels so read ran a group's last chunk on past its end
    * by 2 GB, read three times over (6 GB, found by the mutation campaign,
    * seed 23014992: `rle_boolean_encoding.parquet`'s levels' length written
    * as `Long.MaxValue`). The walk read it as the 64-bit number it is, which
    * added to the repetition levels' length went past `Long.MaxValue` to a
    * negative length, under the page's bytes. */
  @Test def aPageHeaderFieldPast32BitsIsRefused(): Unit = {
    val file = newDir().resolve("v2.parquet")
    ExternalParquet.write(file, ExternalParquet.schema("message m { optional int32 a; }"),
      (0 until 50).map(i => Seq[Any](if (i % 3 == 0) null else i)),
      ExternalParquet.Layout(dictionary = false, writerVersion = WriterVersion.PARQUET_2_0))
    ExternalParquet.rewritePages(file) { p =>
      if (p.index == 0) {
        val header = ExternalParquet.headerBytes(p.header)
        // The levels' length, a one-byte zigzag varint after field 5's
        // header (delta 1, an i32: 0x15) in the v2 header.
        val length = p.header.getData_page_header_v2.getDefinition_levels_byte_length
        val at = header.indexOfSlice(Seq[Byte](0x15, (length * 2).toByte))
        assertTrue(at > 0)
        Some((header.take(at + 1) ++ Array.fill[Byte](9)(0xfe.toByte).take(1) ++ Array.fill[Byte](8)(0xff.toByte) ++
          Array[Byte](1) ++ header.drop(at + 2), p.data))
      } else None
    }
    val msg = refusalWithin(file)(readAll(file))
    assertTrue(msg, msg.startsWith(s"Parquet file '$file' column 'a', row group 0: a page does not decode: its header at byte "))
    assertTrue(msg, msg.endsWith("gives 9223372036854775807, past 32 bits, for field 5"))
  }

  /** A read that runs out of heap is refused naming the file, the column and
    * the row group, where the JVM's error went out naming none: a page of
    * 80 MB, ten values of 8 MB, which SNAPPY holds in 4, read in a JVM of
    * 64 MB. */
  @Test def aReadThatRunsOutOfHeapIsRefusedNamingWhatItRead(): Unit = {
    val file = newDir().resolve("big.parquet")
    ExternalParquet.write(file, ExternalParquet.schema("message m { required binary z; }"),
      (0 until 10).map(_ => Seq[Any](Array.fill[Byte](8 << 20)(7))),
      ExternalParquet.Layout(dictionary = false, codec = CompressionCodecName.SNAPPY, pageSize = 256 << 20))
    val javaBin = Paths.get(System.getProperty("java.home"), "bin", "java").toString
    val child = new ProcessBuilder(javaBin, "-Xmx64m", "-cp", System.getProperty("java.class.path"),
      "com.transformer.read.parquet.ReadParquetFile", file.toString).redirectErrorStream(true).start()
    val out = new String(child.getInputStream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8)
    assertTrue("the child JVM did not end", child.waitFor(120, TimeUnit.SECONDS))
    assertTrue(out, out.contains(s"refused: Parquet file '$file' column 'z', row group 0: reading it needs more " +
      "memory than the heap has; give the JVM more heap with -Xmx"))
  }
}

object ParquetMalformedTest {

  /** What each lie claims: 300 MiB. */
  val Claim: Int = 300 << 20

  /** The most every thread may allocate reading one of these files: a
    * hundredth of what the lies claim, and many times what reading the
    * files allocates (under 2 MB). */
  val Bound: Long = 16L << 20

  def newDir(): Path = Files.createTempDirectory("pq-malformed-")

  /** A file of `rows` rows of three INT32 columns `a`, `b` and `c`, each
    * value one of `distinct`, in one row group. */
  def ints(rows: Int, distinct: Int = Int.MaxValue,
      layout: ExternalParquet.Layout = ExternalParquet.Layout()): Path = {
    val file = newDir().resolve("ints.parquet")
    ExternalParquet.write(file, ExternalParquet.schema("message m { required int32 a; required int32 b; required int32 c; }"),
      (0 until rows).map(i => Seq[Any](i % distinct, i * 3, -i)), layout)
    file
  }

  /** Every row of every partition of `file`, read at `maxPageBytes`. */
  def readAll(file: Path, maxPageBytes: Long = ParquetReader.DefaultMaxPageBytes): Long = {
    val view: CatalogView = ParquetReader.fromPath(file.toString, ColumnarBatch.DefaultCapacity,
      ParquetReader.DefaultTargetBytesPerPartition, false, maxPageBytes)
    var n = 0L
    (0 until view.numPartitions).foreach { p =>
      val it = view.readPartition(p)
      while (it.hasNext) n += it.next().numRows
    }
    n
  }

  private lazy val threads = ManagementFactory.getThreadMXBean.asInstanceOf[com.sun.management.ThreadMXBean]

  /** The bytes every live thread has allocated. */
  def allocated(): Long = threads.getThreadAllocatedBytes(threads.getAllThreadIds).iterator.filter(_ > 0).sum

  /** The message of the refusal reading `file` with `read` meets, held to
    * the rule every refusal of a parquet file keeps (an
    * `IllegalArgumentException` naming the file first, none of the
    * library's words), and to [[Bound]] bytes allocated on every thread. */
  def refusalWithin(file: Path)(read: => Any): String = {
    val before = allocated()
    val thrown =
      try { read; null }
      catch { case e: Throwable if !e.isInstanceOf[AssertionError] => e }
    val spent = allocated() - before
    assertNotNull(s"$file was read", thrown)
    assertTrue(s"$file: ${thrown.getClass.getName}: ${thrown.getMessage}", thrown.isInstanceOf[IllegalArgumentException])
    val msg = thrown.getMessage
    assertTrue(msg, msg != null && msg.startsWith(s"Parquet file '$file' "))
    Seq("org.apache", "shaded.", "java.", "Exception", "Cannot invoke", "Struct:").foreach(w =>
      assertFalse(s"'$w' in: $msg", msg.contains(w)))
    assertTrue(s"$file: $spent bytes allocated refusing it, past $Bound: $msg", spent < Bound)
    msg
  }

  /** The unsigned varint at `at` of `a`, and the byte after it. */
  def varint(a: Array[Byte], at: Int): (Long, Int) = {
    var v = 0L
    var shift = 0
    var i = at
    var more = true
    while (more) {
      val b = a(i) & 0xff
      v |= (b & 0x7fL) << shift
      shift += 7
      i += 1
      more = (b & 0x80) != 0
    }
    (v, i)
  }

  def unsignedVarint(v: Long): Array[Byte] = {
    val out = scala.collection.mutable.ArrayBuffer.empty[Byte]
    var n = v
    while ((n & ~0x7fL) != 0) { out += ((n & 0x7f) | 0x80).toByte; n >>>= 7 }
    out += n.toByte
    out.toArray
  }

  /** `p`'s header with its sizes those of `data`, an uncompressed page. */
  def resized(p: ExternalParquet.Page, data: Array[Byte]): Array[Byte] = {
    p.header.setCompressed_page_size(data.length)
    p.header.setUncompressed_page_size(data.length)
    ExternalParquet.headerBytes(p.header)
  }

  /** `bytes` with `from`, which occurs in it exactly once, replaced by `to`. */
  def replaceOnce(bytes: Array[Byte], from: Seq[Int], to: Seq[Int]): Array[Byte] = {
    val pattern = from.map(_.toByte).toArray
    val at = bytes.indices.filter(i => bytes.length - i >= pattern.length &&
      java.util.Arrays.equals(bytes, i, i + pattern.length, pattern, 0, pattern.length))
    assertEquals(s"occurrences of ${from.map(b => f"$b%02x").mkString(" ")}", 1, at.length)
    bytes.take(at.head) ++ to.map(_.toByte) ++ bytes.drop(at.head + pattern.length)
  }
}

/** Reads every row of the parquet file its argument names and prints how
  * many, or the refusal: what [[ParquetMalformedTest]] runs in a JVM of a
  * small heap. */
object ReadParquetFile {
  def main(args: Array[String]): Unit = {
    try println(s"read ${ParquetMalformedTest.readAll(Paths.get(args(0)))} rows")
    catch { case e: Throwable => println(s"refused: ${e.getMessage} (${e.getClass.getName})") }
    System.out.flush()
  }
}

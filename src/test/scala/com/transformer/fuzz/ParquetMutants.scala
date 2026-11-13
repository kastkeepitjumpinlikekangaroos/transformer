package com.transformer.fuzz

import com.transformer.fuzz.oracle.ParquetDifferential
import org.apache.parquet.format.Util

import java.io.ByteArrayInputStream
import java.nio.{ByteBuffer, ByteOrder}
import java.nio.file.{Files, Path, Paths}
import scala.collection.mutable
import scala.jdk.CollectionConverters._

/** Byte mutants of small valid parquet files (plans/testing/23, W3): a file
  * other programs wrote and the engine reads (one of parquet-testing's, or
  * pyarrow's for this repo), or one [[ParquetGen]] draws at small page sizes
  * with or without page CRCs, with one to four bytes changed, an integer
  * field of its footer or of a page header written as an extreme, or bytes
  * cut out of it.
  *
  * A mutant names its file and its edits, never their bytes, so a seed
  * rebuilds it and a shrink drops an edit. An edit's place is a number the
  * file's length reduces, so it lands in any file.
  */
object ParquetMutants {

  /** Where the vendored files are: the runfiles tree under Bazel. */
  val Root: Path = Paths.get("src/test/data/parquet-testing")

  sealed trait Source
  /** A vendored file that reads, by its path under [[Root]]. */
  final case class Vendored(file: String) extends Source
  /** The first file of the case [[ParquetGen]] draws from `seed`, its pages
    * written with CRCs or without. */
  final case class Drawn(seed: Long, checksums: Boolean) extends Source

  sealed trait Edit
  /** The byte at `at` (of the file's length) set to `value`. */
  final case class SetByte(at: Long, value: Int) extends Edit
  /** The integer field at `at` (of the integer fields of the footer and
    * the page headers) written as `extreme`, its varint's bytes replaced. */
  final case class ExtremeField(at: Long, extreme: Long) extends Edit
  /** The four bytes at `at` written as the little-endian `extreme`: a page's
    * own lengths (a byte array's, its levels') are four bytes. */
  final case class ExtremeInt(at: Long, extreme: Int) extends Edit
  /** `length` bytes cut out at `at`, short of the file's last eight. */
  final case class Cut(at: Long, length: Int) extends Edit
  /** One of the first sixteen bytes of a page's bytes (the page `at`, of the
    * file's pages, its byte `offset`) set to `value`: where a page's own
    * lengths, run headers and widths are. */
  final case class PageStart(at: Long, offset: Int, value: Int) extends Edit

  final case class Mutant(source: Source, edits: Vector[Edit]) {
    override def toString: String = s"Mutant($source, ${edits.mkString(", ")})"
  }

  val ExtremeLongs: Vector[Long] = Vector(-1L, 0L, Int.MaxValue.toLong, Int.MinValue.toLong, 1L << 31, 1L << 34,
    Long.MaxValue, 300L << 20)
  val ExtremeInts: Vector[Int] = Vector(-1, 0, Int.MaxValue, Int.MinValue, 0x7ffffff0, 300 << 20, 0x00ffffff)

  /** The vendored files that read, under 20 KB: the MANIFEST's `reads`
    * lines, but the fuzzers' own finds (`arrow-testing/`, `duckdb/`), which
    * are mutants already. */
  lazy val vendored: Vector[String] = {
    val manifest = new String(Files.readAllBytes(Root.resolve("MANIFEST")), "UTF-8")
    manifest.split("\n").toVector.map(_.takeWhile(_ != '#').trim).filter(_.nonEmpty).map(_.split("\\s+"))
      .collect { case Array(f, "reads", _*) if Files.size(Root.resolve(f)) < 20000 => f }
      .filterNot(f => f.startsWith("arrow-testing/") || f.startsWith("duckdb/"))
  }

  def generate(rng: Rng): Mutant = {
    val source =
      if (rng.bool(0.55)) Vendored(rng.oneOf(vendored))
      else Drawn(rng.nextInt(DrawnFiles).toLong, checksums = rng.bool(0.4))
    val edits = Vector.fill(1 + rng.nextInt(4)) {
      rng.weighted(
        (6, () => SetByte(rng.nextLong() & Long.MaxValue, rng.nextInt(256))),
        (3, () => ExtremeField(rng.nextLong() & Long.MaxValue, rng.oneOf(ExtremeLongs))),
        (2, () => ExtremeInt(rng.nextLong() & Long.MaxValue, rng.oneOf(ExtremeInts))),
        (1, () => Cut(rng.nextLong() & Long.MaxValue, 1 + rng.nextInt(64))),
        (3, () => PageStart(rng.nextLong() & Long.MaxValue, rng.nextInt(16), rng.nextInt(256))))()
    }
    Mutant(source, edits)
  }

  /** The files [[ParquetGen]] draws for mutants: its first [[DrawnFiles]]
    * seeds, at the small page sizes it draws. */
  val DrawnFiles: Int = 48

  private val sources = new java.util.concurrent.ConcurrentHashMap[Source, Array[Byte]]()

  /** The bytes of `source`, made once. A drawn case whose first file has no
    * rows, or does not read (it may hold a value no engine value holds, a
    * `MILLIS` timestamp past a long of microseconds), is drawn on from the
    * next seed. */
  def bytesOf(source: Source): Array[Byte] = sources.computeIfAbsent(source, {
    case Vendored(f) => Files.readAllBytes(Root.resolve(f))
    case Drawn(seed, checksums) =>
      Iterator.from(0).map(k => ParquetGen.generate(new Rng(seed * 1000 + k))).map { c =>
        c.copy(files = c.files.take(1).map(f => f.copy(groups = f.groups.map(g =>
          g.copy(layout = g.layout.copy(checksums = checksums))))))
      }.filter(_.files.exists(_.groups.nonEmpty)).map { c =>
        val dir = Files.createTempDirectory("parquet-mutant-source-")
        try {
          ParquetGen.writeTo(dir, c)
          val file = dir.resolve(c.files.head.name)
          val reads = try { oracle.ParquetMutation.readAll(file); true } catch { case _: Exception => false }
          if (reads) Some(Files.readAllBytes(file)) else None
        } finally ParquetDifferential.deleteRecursively(dir)
      }.collectFirst { case Some(b) => b }.get
  })

  /** What a valid file holds, for the edits to find their places and for
    * the oracle: where each integer field of its footer and its page headers
    * is (its varint's offset and length), and each page's bytes and whether
    * its header carries a CRC. */
  final case class Layout(fields: Vector[(Int, Int)], pages: Vector[(Int, Int, Boolean)], footerStart: Int)

  private val layouts = new java.util.concurrent.ConcurrentHashMap[Source, Layout]()

  def layoutOf(source: Source): Layout = layouts.computeIfAbsent(source, s => layout(bytesOf(s)))

  def layout(bytes: Array[Byte]): Layout = {
    val footerLength = ByteBuffer.wrap(bytes, bytes.length - 8, 4).order(ByteOrder.LITTLE_ENDIAN).getInt
    val footerStart = bytes.length - 8 - footerLength
    val fields = Vector.newBuilder[(Int, Int)]
    new Fields(bytes, footerStart, fields).struct()
    val pages = Vector.newBuilder[(Int, Int, Boolean)]
    val metadata = Util.readFileMetaData(new ByteArrayInputStream(bytes, footerStart, footerLength))
    metadata.getRow_groups.asScala.foreach(_.getColumns.asScala.foreach { c =>
      val m = c.getMeta_data
      val start = if (m.isSetDictionary_page_offset && m.getDictionary_page_offset > 0 &&
        m.getDictionary_page_offset < m.getData_page_offset) m.getDictionary_page_offset else m.getData_page_offset
      // Its pages, read as parquet-mr reads them: until they hold the
      // chunk's values (a chunk of no rows holds none).
      var pos = start.toInt
      val end = (start + m.getTotal_compressed_size).toInt
      var values = 0L
      while (values < m.getNum_values && pos < end) {
        val in = new ByteArrayInputStream(bytes, pos, end - pos)
        val header = Util.readPageHeader(in)
        val dataAt = end - in.available
        new Fields(bytes, pos, fields).struct()
        pages += ((dataAt, dataAt + header.getCompressed_page_size, header.isSetCrc))
        if (header.isSetData_page_header) values += header.getData_page_header.getNum_values
        if (header.isSetData_page_header_v2) values += header.getData_page_header_v2.getNum_values
        pos = dataAt + header.getCompressed_page_size
      }
    })
    Layout(fields.result(), pages.result(), footerStart)
  }

  /** The integer fields of the compact-Thrift struct at `from` of `b`, each
    * its varint's offset and length, into `out`. */
  private final class Fields(b: Array[Byte], from: Int, out: mutable.Builder[(Int, Int), Vector[(Int, Int)]]) {
    private var pos = from
    private def byte(): Int = { val v = b(pos) & 0xff; pos += 1; v }
    private def varint(): Long = {
      var v = 0L; var shift = 0; var more = true
      while (more) { val x = byte(); v |= (x & 0x7fL) << shift; shift += 7; more = (x & 0x80) != 0 }
      v
    }
    def struct(): Unit = {
      var h = byte()
      while (h != 0) {
        if ((h >>> 4) == 0) { val _ = varint() }
        value(h & 0x0f)
        h = byte()
      }
    }
    private def value(t: Int): Unit = t match {
      case 1 | 2 => ()
      case 3 => pos += 1
      case 4 | 5 | 6 => val at = pos; val _ = varint(); out += ((at, pos - at))
      case 7 => pos += 8
      case 8 => val n = varint(); pos += n.toInt
      case 9 | 10 =>
        val h = byte()
        val n = if ((h >>> 4) == 15) varint().toInt else h >>> 4
        (0 until n).foreach(_ => if ((h & 0x0f) == 1 || (h & 0x0f) == 2) pos += 1 else value(h & 0x0f))
      case 11 =>
        val n = varint().toInt
        if (n > 0) { val kv = byte(); (0 until n).foreach { _ => value(kv >>> 4); value(kv & 0x0f) } }
      case 12 => struct()
      case _ => throw new IllegalStateException(s"type $t in a valid file")
    }
  }

  /** The zigzag varint of `v`. */
  def zigzag(v: Long): Array[Byte] = {
    var n = (v << 1) ^ (v >> 63)
    val out = mutable.ArrayBuffer.empty[Byte]
    while ((n & ~0x7fL) != 0) { out += ((n & 0x7f) | 0x80).toByte; n >>>= 7 }
    out += n.toByte
    out.toArray
  }

  /** The mutant's bytes, and the bytes of the source each one changed, by
    * their place in the source (none for a cut or a field that changed
    * length, which moved what follows). */
  def apply(m: Mutant): (Array[Byte], Option[Set[Int]]) = {
    val source = bytesOf(m.source)
    val layout = layoutOf(m.source)
    var bytes = source.clone
    var footerLength = ByteBuffer.wrap(source, source.length - 8, 4).order(ByteOrder.LITTLE_ENDIAN).getInt
    var footerStart = layout.footerStart
    var aligned = true
    val changed = mutable.Set.empty[Int]
    m.edits.foreach {
      case SetByte(at, value) =>
        val i = (at % bytes.length).toInt
        if (bytes(i) != value.toByte) changed += i
        bytes(i) = value.toByte
      case ExtremeInt(at, extreme) =>
        val i = (at % math.max(1, bytes.length - 3)).toInt
        (0 until 4).foreach { k =>
          if (bytes(i + k) != (extreme >>> (8 * k)).toByte) changed += i + k
          bytes(i + k) = (extreme >>> (8 * k)).toByte
        }
      case ExtremeField(at, extreme) if aligned && layout.fields.nonEmpty =>
        val (i, length) = layout.fields((at % layout.fields.length).toInt)
        val v = zigzag(extreme)
        bytes = bytes.take(i) ++ v ++ bytes.drop(i + length)
        if (v.length != length) {
          aligned = false
          if (i >= footerStart) footerLength += v.length - length else footerStart += v.length - length
        } else (0 until length).foreach(k => if (source(i + k) != v(k)) changed += i + k)
      case ExtremeField(_, _) => ()
      case PageStart(at, offset, value) if aligned && layout.pages.nonEmpty =>
        val (from, until, _) = layout.pages((at % layout.pages.length).toInt)
        if (until > from) {
          val i = from + offset % math.min(16, until - from)
          if (bytes(i) != value.toByte) changed += i
          bytes(i) = value.toByte
        }
      case PageStart(_, _, _) => ()
      case Cut(at, length) =>
        val room = bytes.length - 8 - length
        if (room > 0) {
          val i = (at % room).toInt
          bytes = bytes.take(i) ++ bytes.drop(i + length)
          aligned = false
          if (i >= footerStart) footerLength -= length else footerStart -= length
        }
    }
    // The footer's length, where an edit inside it changed it, so the
    // footer is still found where it begins.
    if (!aligned) {
      val n = bytes.length
      ByteBuffer.wrap(bytes, n - 8, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(footerLength)
    }
    (bytes, if (aligned) Some(changed.toSet) else None)
  }

  def shrink(m: Mutant): Iterator[Mutant] =
    m.edits.indices.iterator.filter(_ => m.edits.length > 1).map(i => m.copy(edits = m.edits.patch(i, Nil, 1)))
}

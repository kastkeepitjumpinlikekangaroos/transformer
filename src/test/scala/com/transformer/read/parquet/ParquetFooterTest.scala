package com.transformer.read.parquet

import org.junit.Assert._
import org.junit.Test

import java.io.ByteArrayOutputStream
import java.nio.{ByteBuffer, ByteOrder}
import java.nio.file.{Files, Path}

/** The footer's compact-Thrift walker (`CompactThrift`), on its own and as
  * the reader walks a footer before parquet-mr reads it (plans/testing/23,
  * W5). Each of its guards fires on a valid footer's bytes changed to make
  * it, and a footer holding a Thrift map, which no parquet footer holds and
  * a newer writer could add, is read past.
  */
class ParquetFooterTest {
  import ParquetFooterTest._

  /** Every compact-Thrift type, read by `struct` as its value and walked by
    * `check`, which keep nothing, to the same end. */
  @Test def everyTypeIsReadAndWalked(): Unit = {
    val t = new Thrift
    t.field(1, 1) // a boolean true, in its header
    t.field(2, 2) // false
    t.field(3, 3); t.byte(0x7f)
    t.field(4, 4); t.zigzag(-300)
    t.field(5, 5); t.zigzag(70000)
    t.field(6, 6); t.zigzag(Long.MinValue)
    t.field(7, 7); t.double(2.5)
    t.field(8, 8); t.binary("text".getBytes("UTF-8"))
    t.field(9, 9); t.listHeader(3, 5); t.zigzag(1); t.zigzag(2); t.zigzag(3)
    t.field(10, 10); t.listHeader(2, 1); t.byte(1); t.byte(2) // a set of booleans, a byte each
    // A map of two i32 keys (5) to byte strings (8): each key, then its value.
    t.field(11, 11); t.varint(2); t.byte(0x58); t.zigzag(4); t.binary("k".getBytes("UTF-8")); t.zigzag(5); t.binary("l".getBytes("UTF-8"))
    t.field(12, 12); t.nested { t.field(1, 5); t.zigzag(9) }
    // A field whose id is not one past the last: written long, its id a
    // zigzag varint after a header of delta 0.
    t.longField(300, 5); t.zigzag(1)
    // A list of 20 elements, past the header's four bits: its count a varint.
    t.field(301, 9); t.listHeader(20, 5); (0 until 20).foreach(t.zigzag(_))
    t.stop()
    val bytes = t.bytes
    val m = CompactThrift.struct(bytes)
    assertEquals(true, m(1)); assertEquals(false, m(2)); assertEquals(0x7fL, m(3)); assertEquals(-300L, m(4))
    assertEquals(70000L, m(5)); assertEquals(Long.MinValue, m(6)); assertEquals(2.5, m(7))
    assertEquals("text", new String(m(8).asInstanceOf[Array[Byte]], "UTF-8"))
    assertEquals(Vector(1L, 2L, 3L), m(9)); assertEquals(Vector(true, false), m(10))
    assertEquals(2, m(11).asInstanceOf[Vector[_]].length)
    assertEquals(Map(1 -> 9L), m(12)); assertEquals(1L, m(300)); assertEquals((0 until 20).map(_.toLong).toVector, m(301))
    CompactThrift.check(bytes)
    // The page-header reader, from the bytes in place, ends where the struct
    // ends, its byte strings skipped.
    val (fromBytes, end) = CompactThrift.structAt(new Segments(Seq((100L, ByteBuffer.wrap(bytes))), 100L + bytes.length), 100L)
    assertEquals(100L + bytes.length, end)
    assertEquals(CompactThrift.Skipped(4), fromBytes(8))
  }

  /** Each guard of the walker, made to fire by changing a valid footer:
    * the bytes ending inside a value, a varint of eleven bytes, a count past
    * the bytes left (of a byte string, a list and a map), structs nested past
    * 64, a double past the bytes left, a type that is none of Thrift's. Each
    * fires in `struct` and `check` alike, and the reader refuses the file as
    * one whose footer is not valid parquet metadata, the guard kept with the
    * refusal. */
  @Test def everyGuardFiresOnAFooterChangedToMakeIt(): Unit = {
    val file = parquetMrFile()
    val footer = footerOf(file)
    val cases: Seq[(String, Array[Byte])] = Seq(
      "bytes-end" -> footer.take(footer.length - 3),
      "varint-length" -> (footer.take(footer.length - 1) ++ Array[Byte](0x16) ++ Array.fill[Byte](11)(0x80.toByte) ++ Array[Byte](0, 0)),
      "count-past-bytes" -> (footer.take(footer.length - 1) ++ Array[Byte](0x18) ++ varint(1000) ++ Array[Byte](1, 2, 0)),
      "count-past-bytes" -> (footer.take(footer.length - 1) ++ Array[Byte](0x19, 0xf5.toByte) ++ varint(1 << 20) ++ Array[Byte](0)),
      "count-past-bytes" -> (footer.take(footer.length - 1) ++ Array[Byte](0x1b) ++ varint(1 << 20) ++ Array[Byte](0x55, 0)),
      "depth" -> (footer.take(footer.length - 1) ++ Array.fill[Byte](70)(0x1c) ++ Array.fill[Byte](71)(0)),
      "double-past-bytes" -> (footer.take(footer.length - 1) ++ Array[Byte](0x17, 1, 2, 3)),
      "type" -> (footer.take(footer.length - 1) ++ Array[Byte](0x1d, 0)))
    cases.foreach { case (guard, bytes) =>
      val walked = try { CompactThrift.check(bytes); None } catch { case e: CompactThrift.Malformed => Some(e.guard) }
      assertEquals(s"check: $guard", Some(guard), walked)
      val read = try { CompactThrift.struct(bytes); None } catch { case e: CompactThrift.Malformed => Some(e.guard) }
      assertEquals(s"struct: $guard", Some(guard), read)
      val changed = Files.createTempDirectory("pq-footer-").resolve("f.parquet")
      Files.copy(file, changed)
      ExternalParquet.rewriteFooterBytes(changed)(_ => bytes)
      val thrown = try { ParquetReader.fromPath(changed.toString); null } catch { case e: IllegalArgumentException => e }
      assertNotNull(s"$guard: the file was read", thrown)
      assertEquals(s"Parquet file '$changed' has a footer that is not valid parquet metadata", thrown.getMessage)
      val kept = ParquetReader.causes(thrown).toSeq.flatMap(t => t +: t.getSuppressed.toSeq)
        .collect { case m: CompactThrift.Malformed => m.guard }
      assertTrue(s"$guard: ${kept.mkString(", ")}", kept.contains(guard))
    }
  }

  /** A footer holding a Thrift map: no parquet footer holds one, and a
    * newer writer's field of one is read past. `struct` reads it as its
    * pairs, `check` walks it, and the file reads as it did, parquet-mr
    * skipping a field it does not know. */
  @Test def aFooterHoldingAThriftMapIsReadPast(): Unit = {
    val file = parquetMrFile()
    val footer = footerOf(file)
    val map = new Thrift
    // FileMetaData's last field is its column orders (7); field 30, a map of
    // two i32 keys to byte strings, then the struct's end.
    map.longField(30, 11); map.varint(2); map.byte(0x58)
    map.zigzag(1); map.binary("one".getBytes("UTF-8")); map.zigzag(2); map.binary("two".getBytes("UTF-8"))
    map.stop()
    val bytes = footer.take(footer.length - 1) ++ map.bytes
    CompactThrift.check(bytes)
    val pairs = CompactThrift.struct(bytes)(30).asInstanceOf[Vector[(Any, Any)]]
    assertEquals(Vector(1L, 2L), pairs.map(_._1))
    assertEquals(Vector("one", "two"), pairs.map(p => new String(p._2.asInstanceOf[Array[Byte]], "UTF-8")))
    ExternalParquet.rewriteFooterBytes(file)(_ => bytes)
    assertEquals(Vector(Vector(1, "a"), Vector(2, "b")), readRows(file))
  }

  /** `struct` and `check` agree on every byte string: a valid footer with
    * one to four bytes changed, cut or lengthened, 3,000 times; each accepts
    * exactly what the other does, and `structAt`, reading the bytes where a
    * read put them, ends where `struct` does. */
  @Test def theReaderAndTheWalkAgree(): Unit = {
    val footer = footerOf(parquetMrFile())
    val rnd = new java.util.Random(23)
    var accepted, refused = 0
    (0 until 3000).foreach { i =>
      val b = footer.clone
      (0 to rnd.nextInt(4)).foreach(_ => b(rnd.nextInt(b.length)) = rnd.nextInt(256).toByte)
      val bytes = if (i % 5 == 0) b.take(rnd.nextInt(b.length)) else b
      val read = try Right(CompactThrift.struct(bytes)) catch { case e: CompactThrift.Malformed => Left(e.guard) }
      val walked = try Right(CompactThrift.check(bytes)) catch { case e: CompactThrift.Malformed => Left(e.guard) }
      assertEquals(s"mutant $i", read.left.toOption, walked.left.toOption)
      read.foreach { _ =>
        accepted += 1
        val (_, end) = CompactThrift.structAt(new Segments(Seq((0L, ByteBuffer.wrap(bytes))), bytes.length.toLong), 0L)
        assertTrue(s"mutant $i ended at $end of ${bytes.length}", end <= bytes.length)
      }
      if (read.isLeft) refused += 1
    }
    assertTrue(s"$accepted accepted, $refused refused", accepted > 100 && refused > 100)
  }
}

object ParquetFooterTest {

  /** A file parquet-mr wrote: two columns, two rows. */
  def parquetMrFile(): Path = {
    val file = Files.createTempDirectory("pq-footer-").resolve("f.parquet")
    ExternalParquet.write(file, ExternalParquet.schema("message m { required int32 a; required binary s (STRING); }"),
      Seq(Seq[Any](1, "a"), Seq[Any](2, "b")))
    file
  }

  def footerOf(file: Path): Array[Byte] = {
    val bytes = Files.readAllBytes(file)
    val length = ByteBuffer.wrap(bytes, bytes.length - 8, 4).order(ByteOrder.LITTLE_ENDIAN).getInt
    java.util.Arrays.copyOfRange(bytes, bytes.length - 8 - length, bytes.length - 8)
  }

  /** The unsigned varint of `v`. */
  def varint(v: Long): Array[Byte] = {
    val out = scala.collection.mutable.ArrayBuffer.empty[Byte]
    var n = v
    while ((n & ~0x7fL) != 0) { out += ((n & 0x7f) | 0x80).toByte; n >>>= 7 }
    out += n.toByte
    out.toArray
  }

  /** Every row of `file`, each cell as its vector boxes it. */
  def readRows(file: Path): Vector[Vector[Any]] = {
    val view = ParquetReader.fromPath(file.toString)
    (0 until view.numPartitions).toVector.flatMap { p =>
      view.readPartition(p).toVector.flatMap(b => (0 until b.numRows).map(r => (0 until b.schema.length).map(c => b.column(c).getBoxed(r)).toVector))
    }
  }

  /** The bytes `segments` hold, where they lie, up to `until`. */
  final class Segments(segments: Seq[(Long, ByteBuffer)], until: Long) extends CompactThrift.Bytes(until) {
    def apply(pos: Long): Int = {
      val (at, b) = segments.find { case (at, b) => pos >= at && pos - at < b.remaining }.get
      b.get(b.position + (pos - at).toInt) & 0xff
    }
  }

  /** Compact Thrift written by hand. */
  final class Thrift {
    private val out = new ByteArrayOutputStream
    private var last = 0
    def byte(b: Int): Unit = out.write(b)
    def varint(v: Long): Unit = out.write(ParquetFooterTest.varint(v))
    def zigzag(v: Long): Unit = varint((v << 1) ^ (v >> 63))
    def double(d: Double): Unit = out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putDouble(d).array)
    def binary(b: Array[Byte]): Unit = { varint(b.length.toLong); out.write(b) }
    def field(id: Int, t: Int): Unit = { byte(((id - last) << 4) | t); last = id }
    def longField(id: Int, t: Int): Unit = { byte(t); zigzag(id.toLong); last = id }
    def listHeader(n: Int, t: Int): Unit = if (n < 15) byte((n << 4) | t) else { byte(0xf0 | t); varint(n.toLong) }
    def stop(): Unit = { byte(0); last = 0 }
    /** A struct inside the one being written: its fields' ids start again. */
    def nested(body: => Unit): Unit = { val outer = last; last = 0; body; byte(0); last = outer }
    def bytes: Array[Byte] = out.toByteArray
  }
}

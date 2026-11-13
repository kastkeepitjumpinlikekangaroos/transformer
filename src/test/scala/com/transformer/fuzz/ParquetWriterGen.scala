package com.transformer.fuzz

import com.transformer.core._

/** Cases for the writer property (`ParquetWriterFuzzTest`): a table of every
  * type the engine holds, written by the engine's own parquet writer
  * (`write.parquet.ParquetWriter`) down one of its three paths, under a codec
  * it offers, at page, dictionary, row-group and slice sizes drawn small so a
  * table of a few hundred rows crosses each (plans/testing/25, W1).
  *
  * A column's values come from a narrow pool, so they repeat and a dictionary
  * holds them, or are drawn a row at a time, so they do not and the
  * dictionary gives up; its NULLs are none, some, half or all of its rows; a
  * string or a byte array is short or runs to thousands of bytes. The rows
  * reach the writer in batches of one size or of many, empty ones among them,
  * and a partitioned write hands each partition a run of them, none to some.
  */
object ParquetWriterGen {

  /** How a case's rows reach the writer. */
  sealed abstract class WritePath(val label: String)

  object WritePath {
    /** `writeAll`: one file, encoded on the calling thread. */
    case object All extends WritePath("writeAll")

    /** `writeSliced`: one file, its rows cut into slices of `sliceGroups` row
      * groups' worth each, `inFlight` of them encoding on the pool at once (0
      * encodes each batch on the calling thread). */
    final case class Sliced(inFlight: Int, sliceGroups: Int) extends WritePath("writeSliced")

    /** `writePartitioned`: a part file a partition with rows. Partition `i`
      * takes the next `partitions(i)` of the case's batches, in order;
      * `parallelism` is the `parquet_write_parallelism` option, if given. */
    final case class Partitioned(partitions: Vector[Int], parallelism: Option[Int])
        extends WritePath("writePartitioned")
  }

  /** The sizes the writer is given: a page's bytes and rows and a
    * dictionary's bytes (`ParquetWriter.PageSizes`), and a row group's bytes
    * (`parquet_row_group_size`). */
  final case class Sizes(pageBytes: Int, pageRows: Int, dictionaryBytes: Int, rowGroupBytes: Long) {
    override def toString: String =
      s"Sizes(pageBytes=$pageBytes, pageRows=$pageRows, dictionaryBytes=$dictionaryBytes, rowGroupBytes=$rowGroupBytes)"
  }

  /** One case: the table (`rows`, each aligned to `schema`, SQL NULL as
    * `null`), the batches it reaches the writer in (each the rows it holds, in
    * order; 0 is an empty batch), the path, the `compression` option as a
    * user writes it (None: the default), the sizes, and the batch size the
    * engine's reader reads it back at. */
  final case class WriterCase(
      schema: Schema,
      rows: Vector[Vector[Any]],
      batches: Vector[Int],
      path: WritePath,
      codec: Option[String],
      sizes: Sizes,
      readBatch: Int) {

    /** The options the writer is given. */
    def options: Map[String, String] = {
      val parallelism = path match {
        case WritePath.Partitioned(_, Some(p)) => Map("parquet_write_parallelism" -> p.toString)
        case _ => Map.empty[String, String]
      }
      codec.map(c => Map("compression" -> c)).getOrElse(Map.empty) ++
        Map("parquet_row_group_size" -> sizes.rowGroupBytes.toString) ++ parallelism
    }

    /** The engine's page sizes for the writer. */
    def pageSizes: com.transformer.write.parquet.ParquetWriter.PageSizes =
      com.transformer.write.parquet.ParquetWriter.PageSizes(sizes.pageBytes, sizes.pageRows, sizes.dictionaryBytes)

    /** The rows each batch holds, in order: `batches`' runs of `rows`. */
    def batchRows: Vector[Vector[Vector[Any]]] = {
      var at = 0
      batches.map { n =>
        val b = rows.slice(at, at + n)
        at += n
        b
      }
    }

    override def toString: String = {
      val cols = schema.fields.map(f => s"${f.name}:${f.dataType}${if (f.nullable) "" else " NOT NULL"}").mkString(", ")
      val preview = rows.take(8).map(_.map(RowOracle.show).mkString("(", ", ", ")")).mkString("; ")
      val more = if (rows.length > 8) s" ... (+${rows.length - 8} rows)" else ""
      s"WriterCase(path=$path, codec=${codec.getOrElse("(default)")}, $sizes, readBatch=$readBatch\n" +
        s"  schema=[$cols]\n  batches=${batches.mkString("[", ",", "]")}\n  rows=[$preview$more])"
    }
  }

  /** The codecs the writer offers, as an output's `compression` option is
    * written: none given (SNAPPY), each by name, and `none` and capitals,
    * which the option takes too. */
  private val Codecs: Seq[(Int, Option[String])] = Seq(
    (2, None), (1, Some("snappy")), (2, Some("gzip")), (2, Some("uncompressed")), (1, Some("none")), (1, Some("GZIP")))

  def generate(rng: Rng): WriterCase = {
    val shapeRng = rng.split()
    val dataRng = rng.split()
    val layoutRng = rng.split()
    val ncols = shapeRng.between(1, 5)
    val specs = Vector.tabulate(ncols)(i => drawSpec(shapeRng, i))
    val schema = Schema(specs.map(_.field))
    // A column whose values stop repeating has rows past where they stop.
    val n = specs.map(_.switchAt).max match {
      case 0 => drawRowCount(shapeRng)
      case at => at + shapeRng.between(50, 600)
    }
    val rows = Vector.tabulate(n)(r => specs.map(s => if (s.nullProb > 0 && dataRng.bool(s.nullProb)) null else s.draw(dataRng, r)))
    val batches = drawBatches(layoutRng, n)
    val path = layoutRng.weighted(
      (2, WritePath.All: WritePath),
      (3, WritePath.Sliced(layoutRng.between(0, 4), layoutRng.between(1, 4))),
      (2, WritePath.Partitioned(drawPartitions(layoutRng, batches.length),
        if (layoutRng.bool(0.5)) Some(layoutRng.between(1, 4)) else None)))
    val codec = layoutRng.weighted(Codecs: _*)
    val sizes = Sizes(
      pageBytes = layoutRng.weighted((3, layoutRng.between(1, 64)), (3, layoutRng.between(65, 4096)), (1, 1 << 20)),
      pageRows = layoutRng.weighted((2, layoutRng.between(1, 3)), (2, layoutRng.between(4, 100)), (1, 20000)),
      dictionaryBytes = layoutRng.weighted((2, layoutRng.between(1, 64)), (2, layoutRng.between(65, 4096)), (1, 1 << 20)),
      rowGroupBytes = layoutRng.weighted((2, layoutRng.between(1, 512).toLong), (2, layoutRng.between(513, 65536).toLong),
        (1, 32L << 20)))
    WriterCase(schema, rows, batches, path, codec, sizes, layoutRng.oneOf(Seq(1, 2, 7, 64, 8192)))
  }

  // ---- columns --------------------------------------------------------------

  /** A column: its field, the share of its rows that are NULL, how its
    * value in a row is drawn, and the row its values stop repeating at (0:
    * they repeat throughout, or never do). */
  private final case class Spec(field: Field, nullProb: Double, draw: (Rng, Int) => Any, switchAt: Int)

  private def drawSpec(rng: Rng, i: Int): Spec = {
    val dt = ExprGen.pick(rng, DataGen.ColumnTypes)
    val nullProb = rng.weighted((5, 0.0), (4, 0.15), (2, 0.5), (1, 1.0))
    // A column with no NULL is REQUIRED on some cases, written with no
    // definition levels at all.
    val nullable = nullProb > 0 || rng.bool(0.6)
    val name = rng.weighted((9, s"c$i"), (1, rng.oneOf(Seq(s"c.$i", s"c $i", s"C$i", TextPool.text(0xe9, 0x30 + i)))))
    // Values that repeat, which a dictionary holds; values that do not,
    // whose first page is no smaller as a dictionary; and values that repeat
    // for some rows and then do not, whose dictionary a page uses and the
    // rest outgrow, as a key sorted by its count would.
    val textual = dt == DataType.StringType || dt == DataType.BinaryType
    val domain = rng.weighted((5, "narrow"), (3, "wide"), (if (textual) 5 else 2, "narrow, then wide"))
    val switchAt = if (domain == "narrow, then wide") rng.between(10, 100) else 0
    val long = rng.bool(if (switchAt > 0) 0.5 else 0.25)
    val pool = if (domain == "wide") null else narrowPool(rng, dt)
    def drawValue(r: Rng, row: Int): Any =
      if (pool == null || (switchAt > 0 && row >= switchAt)) wide(r, dt, long) else DataGen.fresh(r.oneOf(pool))
    Spec(Field(name, dt, nullable), nullProb, drawValue, switchAt)
  }

  /** A few values a column repeats: a dictionary holds them. */
  private def narrowPool(rng: Rng, dt: DataType): IndexedSeq[Any] = dt match {
    case DataType.IntType =>
      val base = rng.oneOf(Seq(-2, -1, 0))
      val window = (0 until rng.oneOf(Seq(1, 2, 3, 5, 8))).map(k => (base + k): Any)
      if (rng.bool(0.3)) window ++ DataGen.Edges.of(dt) else window
    case DataType.LongType =>
      val base = rng.oneOf(Seq(-2L, -1L, 0L))
      val window = (0 until rng.oneOf(Seq(1, 2, 3, 5, 8))).map(k => (base + k): Any)
      if (rng.bool(0.3)) window ++ DataGen.Edges.of(dt) else window
    case DataType.FloatType =>
      DataGen.withSpecialDoubles(rng, slice(rng, DoublePool.map(d => d.toFloat: Any)), _.toFloat) ++
        (if (rng.bool(0.3)) IndexedSeq[Any](-0.0f, 0.0f) else IndexedSeq.empty)
    case DataType.DoubleType =>
      DataGen.withSpecialDoubles(rng, slice(rng, DoublePool.map(d => d: Any)), identity) ++
        (if (rng.bool(0.3)) IndexedSeq[Any](-0.0, 0.0, NaNWithPayload) else IndexedSeq.empty)
    case DataType.BooleanType => rng.oneOf(Seq(IndexedSeq[Any](true, false), IndexedSeq[Any](true), IndexedSeq[Any](false)))
    case DataType.StringType =>
      if (rng.bool(0.5)) TextPool.slice(rng, 6) else slice(rng, StringPool.map(s => s: Any))
    case DataType.DateType =>
      slice(rng, ExprGen.DatePool.toIndexedSeq.map(d => d: Any)) ++ (if (rng.bool(0.3)) DataGen.DateEdges else IndexedSeq.empty)
    case DataType.TimestampType =>
      slice(rng, ExprGen.TimestampPool.toIndexedSeq.map(t => t: Any)) ++
        (if (rng.bool(0.3)) DataGen.TimestampEdges else IndexedSeq.empty)
    case DataType.BinaryType => slice(rng, ExprGen.BinaryPool.toIndexedSeq.map(b => b: Any))
    case d: DataType.DecimalType =>
      slice(rng, DataGen.DecimalPools(d).map(x => x: Any)) ++ (if (rng.bool(0.3)) DataGen.Edges.of(d) else IndexedSeq.empty)
    case other => throw new IllegalArgumentException(s"no pool for $other")
  }

  /** A value drawn a row at a time, rarely the same twice; `long` strings and
    * byte arrays run to thousands of bytes. */
  private def wide(rng: Rng, dt: DataType, long: Boolean): Any = dt match {
    case DataType.IntType => rng.weighted((3, rng.nextInt()), (2, rng.between(-1000, 1000)), (1, rng.oneOf(IntEdges)))
    case DataType.LongType =>
      rng.weighted((3, rng.nextLong()), (2, rng.between(-1000, 1000).toLong), (1, rng.oneOf(LongEdges)))
    case DataType.FloatType =>
      rng.weighted((3, java.lang.Float.intBitsToFloat(rng.nextInt())), (2, (rng.nextDouble() * 2000 - 1000).toFloat),
        (1, rng.oneOf(FloatSpecials)))
    case DataType.DoubleType =>
      rng.weighted((3, java.lang.Double.longBitsToDouble(rng.nextLong())), (2, rng.nextDouble() * 2e6 - 1e6),
        (1, rng.oneOf(DoubleSpecials)))
    case DataType.BooleanType => rng.bool()
    case DataType.StringType => text(rng, if (long) rng.between(100, 3000) else rng.between(0, 12))
    case DataType.BinaryType =>
      val a = new Array[Byte](if (long) rng.between(100, 3000) else rng.between(0, 12))
      var i = 0
      while (i < a.length) { a(i) = rng.nextInt(256).toByte; i += 1 }
      a
    case DataType.DateType =>
      java.time.LocalDate.ofEpochDay(rng.weighted((3, rng.between(-800000, 3000000).toLong), (1, rng.nextInt().toLong)))
    case DataType.TimestampType =>
      val micros = rng.weighted((3, rng.nextLong() % 100000000000000000L), (1, rng.nextLong()))
      java.time.Instant.ofEpochSecond(Math.floorDiv(micros, 1000000L), Math.floorMod(micros, 1000000L) * 1000L)
    case d: DataType.DecimalType =>
      val digits = rng.between(1, d.precision)
      val unscaled = new java.math.BigInteger(digitsText(rng, digits))
      val v = new java.math.BigDecimal(if (rng.bool()) unscaled.negate else unscaled, d.scale)
      // Now and then the same number at a smaller scale, which the writer
      // stores at the column's.
      if (rng.bool(0.2)) { val s = v.stripTrailingZeros; if (s.scale >= 0) s else v } else v
    case other => throw new IllegalArgumentException(s"no values for $other")
  }

  private def digitsText(rng: Rng, n: Int): String = {
    val sb = new StringBuilder
    var i = 0
    while (i < n) { sb.append(('0' + rng.nextInt(10)).toChar); i += 1 }
    sb.toString
  }

  /** `n` characters: ASCII letters, the text pool's characters past ASCII
    * (two UTF-8 bytes, three, a pair of UTF-16 units), and now and then half
    * a surrogate pair, which the writer stores as `?` (`String.getBytes`). */
  private def text(rng: Rng, n: Int): String = {
    val sb = new java.lang.StringBuilder
    while (sb.length < n) {
      rng.weighted((6, 1), (3, 2), (1, 3)) match {
        case 1 => sb.append(('a' + rng.nextInt(26)).toChar)
        case 2 => sb.appendCodePoint(rng.oneOf(PastAscii))
        case _ => sb.append(rng.oneOf(Seq(0xd800, 0xdbff, 0xdc00, 0xdfff)).toChar)
      }
    }
    sb.toString
  }

  private val PastAscii: Seq[Int] = Seq(0xe9, 0xfc, 0xdf, 0x131, 0x301, 0xa0, 0xe000, 0xfffd, 0x1f600, 0x1d11e, 0xff21)

  private val DoublePool: IndexedSeq[Double] = IndexedSeq(0.0, 0.25, 0.5, 1.0, 2.0, -1.0, -2.5, 3.5, 10.0, 100.0)
  private val StringPool: IndexedSeq[String] = IndexedSeq("", " ", "a", " a", "a ", "b", "c", "ab", "abc", "x", "y", "z")
  private val IntEdges: Seq[Int] = Seq(Int.MinValue, Int.MinValue + 1, -1, 0, 1, Int.MaxValue - 1, Int.MaxValue)
  private val LongEdges: Seq[Long] = Seq(Long.MinValue, Long.MinValue + 1, -1L, 0L, 1L, Long.MaxValue - 1, Long.MaxValue)
  /** A NaN other than `Double.NaN`'s bits, which the writer stores as the
    * one NaN (`doubleToLongBits`). */
  private val NaNWithPayload: Double = java.lang.Double.longBitsToDouble(0x7ff8000000000001L)
  private val FloatSpecials: Seq[Float] = Seq(Float.NaN, -0.0f, 0.0f, Float.PositiveInfinity, Float.NegativeInfinity,
    Float.MinPositiveValue, -Float.MaxValue, java.lang.Float.intBitsToFloat(0x7fc00001))
  private val DoubleSpecials: Seq[Double] = Seq(Double.NaN, -0.0, 0.0, Double.PositiveInfinity, Double.NegativeInfinity,
    Double.MinPositiveValue, -Double.MaxValue, NaNWithPayload)

  /** `pool`'s neighbours, 1 to 6 of them. */
  private def slice(rng: Rng, pool: IndexedSeq[Any]): IndexedSeq[Any] = {
    val w = rng.between(1, math.min(6, pool.length))
    val start = rng.between(0, pool.length - w)
    pool.slice(start, start + w)
  }

  /** None, one, a handful, tens, hundreds, and now and then a few thousand
    * rows, past a number dictionary's small sizes. */
  private def drawRowCount(rng: Rng): Int = rng.weighted(
    (1, 0), (2, 1), (4, rng.between(2, 20)), (4, rng.between(21, 150)), (2, rng.between(151, 600)),
    (1, rng.between(601, 2500)))

  /** Batch sizes summing to `n`: one size throughout, or each its own; an
    * empty batch now and then, which the writer skips. */
  private def drawBatches(rng: Rng, n: Int): Vector[Int] = {
    val fixed = if (rng.bool(0.5)) Some(rng.oneOf(Seq(1, 2, 3, 7, 64, 1024))) else None
    val out = Vector.newBuilder[Int]
    var left = n
    val empties = rng.bool(0.2)
    while (left > 0) {
      if (empties && rng.bool(0.15)) out += 0
      val b = math.min(left, fixed.getOrElse(rng.between(1, 40)))
      out += b
      left -= b
    }
    if (empties && rng.bool(0.5)) out += 0
    out.result()
  }

  /** How many of `batches` batches each of 1 to 4 partitions takes, in
    * order: a partition may take none, and every one may. */
  private def drawPartitions(rng: Rng, batches: Int): Vector[Int] = {
    val k = rng.between(1, 4)
    val cuts = Vector.fill(k - 1)(rng.between(0, batches)).sorted
    val bounds = (0 +: cuts) :+ batches
    Vector.tabulate(k)(i => bounds(i + 1) - bounds(i))
  }

  // ---- shrinking ------------------------------------------------------------

  /** Smaller cases: a column dropped, the rows cut to a prefix (the batches
    * and partitions cut with them), the default codec, one path. */
  def shrink(c: WriterCase): Iterator[WriterCase] = {
    val dropColumn =
      if (c.schema.length <= 1) Iterator.empty
      else (0 until c.schema.length).iterator.map { i =>
        c.copy(schema = Schema(c.schema.fields.patch(i, Nil, 1)), rows = c.rows.map(_.patch(i, Nil, 1)))
      }
    val prefixes = Iterator(c.rows.length / 2, c.rows.length - 1).filter(k => k >= 0 && k < c.rows.length).distinct
      .map(k => prefix(c, k))
    dropColumn ++ prefixes
  }

  /** `c` with its first `k` rows only. */
  private def prefix(c: WriterCase, k: Int): WriterCase = {
    val batches = Vector.newBuilder[Int]
    var left = k
    var kept = 0
    c.batches.foreach { b =>
      if (left > 0 || b == 0) {
        val t = math.min(b, left)
        if (t > 0 || b == 0) { batches += t; kept += 1 }
        left -= t
      }
    }
    val bs = batches.result()
    val path = c.path match {
      case WritePath.Partitioned(parts, p) =>
        var at = 0
        WritePath.Partitioned(parts.map { n => val t = math.max(0, math.min(n, bs.length - at)); at += t; t }, p)
      case other => other
    }
    c.copy(rows = c.rows.take(k), batches = bs, path = path)
  }

  /** The strict-decrease measure [[shrink]] follows: rows, then columns. */
  def size(c: WriterCase): Long = c.rows.length.toLong * 16L + c.schema.length
}

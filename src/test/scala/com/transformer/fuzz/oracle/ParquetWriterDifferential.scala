package com.transformer.fuzz.oracle

import com.transformer.core._
import com.transformer.fuzz.{ParquetGen, RowOracle}
import com.transformer.fuzz.ParquetWriterGen.{WritePath, WriterCase}
import com.transformer.read.parquet.{ExternalParquet, ParquetReader}
import com.transformer.write.parquet.{ParquetSchema, ParquetWriter => EngineWriter}
import org.apache.parquet.format.{BoundaryOrder, ColumnChunk, FileMetaData, PageHeader, PageType, Util, Encoding => FEncoding}

import java.io.ByteArrayInputStream
import java.nio.{ByteBuffer, ByteOrder}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import java.time.temporal.ChronoUnit
import scala.collection.mutable
import scala.jdk.CollectionConverters._

/** The writer differential (plans/testing/25, W1): a table the engine's
  * parquet writer wrote, against what its rows say the file must hold, read
  * by readers that are not the writer.
  *
  * For one case, in order:
  *
  *   1. The writer returns the rows it was given, and a second write of the
  *      same rows, options and thread count is the same bytes, file for file
  *      (decision 1); a sliced write on another number of threads too.
  *   2. Each file's footer: its schema the one `ParquetSchema` gives the
  *      table; its row groups each holding rows, together the file's, in
  *      order; each column chunk of the codec asked for, its values the
  *      group's rows.
  *   3. Each chunk's pages, walked in the file's bytes: a dictionary page,
  *      if any, first; data pages v1, each with the CRC of its bytes; their
  *      levels' encodings what the column's repetition says, their values
  *      PLAIN or the dictionary's, a dictionary only for a type that has one;
  *      the encodings the footer lists exactly the ones the pages use, in the
  *      format's order of their numbers; the encoding statistics the pages'
  *      counts; the offset index each data page's place, size and first row;
  *      no page past the page row limit.
  *   4. Each chunk's statistics against a pass over the group's rows: the
  *      NULLs counted, the least and the greatest value by the column's
  *      order (a float's by its total order, NaN left out, decision 2 (a));
  *      none when a page holds a NaN and no other number, which no bound can
  *      describe and no column index can mark as anything but a page of
  *      NULLs; none past the 4,096 bytes parquet-mr's footer keeps a chunk's
  *      bounds within. A column index, where one is written, bounds every
  *      page's values, marks exactly the pages of NULLs, counts each page's
  *      NULLs and orders its pages as it says.
  *   5. parquet-mr's reader reads each file's rows in order, each cell as its
  *      own stringifier prints the value the engine wrote
  *      (`ParquetGen.Kind.rendered`).
  *   6. The engine's reader reads the files' rows in order, each cell the
  *      value written (`RowOracle.identical`; a string as its UTF-8, a
  *      decimal at its column's scale), at a partition a row group, a few
  *      groups a partition and a file a partition, every partition whole row
  *      groups.
  */
object ParquetWriterDifferential {

  /** What a case's files held, for the guards. */
  final case class Report(
      files: Int,
      rowGroups: Int,
      pages: Int,
      pagesCutByRows: Int,
      pagesCutByBytes: Int,
      allNullPages: Int,
      fellBack: Set[String],
      chunksWithoutDictionary: Int,
      nanLeftOut: Int,
      statisticsDropped: Int,
      statisticsPastLimit: Int,
      columnIndexes: Int)

  /** The bytes a chunk's least and greatest values may take together before
    * parquet-mr leaves its statistics out of the footer
    * (`ParquetMetadataConverter`'s `MAX_STATS_SIZE`). */
  val MaxStatisticsBytes: Int = 4096

  def check(c: WriterCase): Report = {
    val dir = Files.createTempDirectory("parquet-writer-")
    try {
      val first = write(c, dir.resolve("a"), c.path)
      sameFiles(first, write(c, dir.resolve("b"), c.path), s"a second write of the same rows down ${c.path}")
      c.path match {
        case WritePath.Sliced(inFlight, groups) =>
          val other = (inFlight + 2) % 5
          sameFiles(first, write(c, dir.resolve("c"), WritePath.Sliced(other, groups)),
            s"a sliced write on $other slices in flight, not $inFlight")
        case _ => ()
      }
      checkWritten(c, first)
    } finally ParquetDifferential.deleteRecursively(dir)
  }

  /** Checks 2 to 6 of what `w` wrote of `c`. */
  private[fuzz] def checkWritten(c: WriterCase, w: Written): Report = {
    val tally = new Tally
    w.files.zip(w.fileRows).foreach { case (f, rows) => checkFile(c, f, rows, tally) }
    w.files.zip(w.fileRows).foreach { case (f, rows) => checkParquetMr(c, f, rows) }
    checkEngineReader(c, w)
    tally.result(w.files.length)
  }

  // ---- 1. writing ------------------------------------------------------------

  /** What a write made: the path the reader is given (the file, or the
    * directory of parts), the files in order, and the rows each holds. */
  private[fuzz] final case class Written(target: Path, files: Vector[Path], fileRows: Vector[Vector[Vector[Any]]])

  private[fuzz] def write(c: WriterCase, into: Path, path: WritePath): Written = {
    Files.createDirectories(into)
    def batches(rows: Vector[Vector[Vector[Any]]]): Iterator[ColumnarBatch] = rows.iterator.map(batch(c.schema, _))
    path match {
      case WritePath.All =>
        val target = into.resolve("t.parquet")
        val n = EngineWriter.writeAll(target, c.schema, batches(c.batchRows), c.options, c.pageSizes)
        if (n != c.rows.length) fail(s"writeAll returned $n rows written, not ${c.rows.length}")
        Written(target, Vector(target), Vector(c.rows))
      case WritePath.Sliced(inFlight, groups) =>
        val target = into.resolve("t.parquet")
        val n = EngineWriter.writeSliced(target, c.schema, batches(c.batchRows), c.options, inFlight, c.pageSizes,
          groups.toLong)
        if (n != c.rows.length) fail(s"writeSliced returned $n rows written, not ${c.rows.length}")
        Written(target, Vector(target), Vector(c.rows))
      case WritePath.Partitioned(parts, _) =>
        val target = into.resolve("t")
        val all = c.batchRows
        var at = 0
        val partRows: Vector[Vector[Vector[Vector[Any]]]] = parts.map { k => val p = all.slice(at, at + k); at += k; p }
        val written = EngineWriter.writePartitioned(target, c.schema, partRows.map(batches), c.options, c.pageSizes)
        // A part a partition with rows, named by the partition's place; a
        // result of no rows one header-only part.
        val withRows = partRows.indices.filter(i => partRows(i).exists(_.nonEmpty))
        val names = if (withRows.isEmpty) Vector(0) else withRows.toVector
        val expected = WrittenParts(names.map(i => f"part-$i%05d.parquet"), c.rows.length.toLong)
        if (written != expected) fail(s"writePartitioned returned $written, not $expected")
        Written(target, names.map(i => target.resolve(f"part-$i%05d.parquet")),
          if (withRows.isEmpty) Vector(Vector.empty) else names.map(i => partRows(i).flatten))
    }
  }

  /** One batch of `rows`, each cell its own copy (a byte array cloned). */
  private def batch(schema: Schema, rows: Vector[Vector[Any]]): ColumnarBatch = {
    val n = rows.length
    val cols = Array.tabulate[ColumnVector](schema.length) { c =>
      val v = ColumnVector.allocate(schema.fields(c).dataType, math.max(1, n))
      var r = 0
      while (r < n) {
        val x = rows(r)(c)
        if (x == null) v.setNull(r) else v.setBoxed(r, x match { case a: Array[Byte] => a.clone(); case o => o })
        r += 1
      }
      v
    }
    ColumnarBatch.fromColumns(schema, cols, n)
  }

  private def sameFiles(a: Written, b: Written, what: String): Unit = {
    if (a.files.map(_.getFileName) != b.files.map(_.getFileName))
      fail(s"$what wrote ${b.files.map(_.getFileName)}, not ${a.files.map(_.getFileName)}")
    a.files.zip(b.files).foreach { case (x, y) =>
      val (bx, by) = (Files.readAllBytes(x), Files.readAllBytes(y))
      if (!java.util.Arrays.equals(bx, by)) {
        val at = bx.indices.find(i => i >= by.length || bx(i) != by(i)).getOrElse(bx.length)
        fail(s"$what is other bytes: ${x.getFileName} of ${bx.length} bytes and ${by.length}, first differing at byte $at")
      }
    }
  }

  // ---- 2-4. the file ----------------------------------------------------------

  /** The column a chunk stores, as the checks read it. */
  private final class Col(val field: Field) {
    val dt: DataType = field.dataType
    val physical: String = dt match {
      case DataType.BooleanType => "BOOLEAN"
      case DataType.IntType | DataType.DateType => "INT32"
      case DataType.LongType | DataType.TimestampType => "INT64"
      case DataType.FloatType => "FLOAT"
      case DataType.DoubleType => "DOUBLE"
      case DataType.StringType | DataType.BinaryType => "BINARY"
      case d: DataType.DecimalType =>
        if (d.precision <= ParquetSchema.MaxIntDecimalDigits) "INT32"
        else if (d.precision <= ParquetSchema.MaxLongDecimalDigits) "INT64" else "FIXED_LEN_BYTE_ARRAY"
      case other => throw new IllegalArgumentException(s"no column of $other")
    }
    val float: Boolean = physical == "FLOAT" || physical == "DOUBLE"
    /** Whether a chunk of it may have a dictionary: every type but a BOOLEAN
      * and a FIXED_LEN_BYTE_ARRAY, which the writer writes plain. */
    val dictionaryType: Boolean = physical != "BOOLEAN" && physical != "FIXED_LEN_BYTE_ARRAY"
    /** What a fallback guard counts it as. */
    val kind: String = physical match {
      case "BINARY" => if (dt == DataType.StringType) "string" else "bytes"
      case "BOOLEAN" => "boolean"
      case "FIXED_LEN_BYTE_ARRAY" => "fixed"
      case _ => "number"
    }

    private val parquetKind: ParquetGen.Kind = dt match {
      case DataType.BooleanType => ParquetGen.Kind.Bool
      case DataType.IntType => ParquetGen.Kind.Int32(None, signed = true)
      case DataType.LongType => ParquetGen.Kind.Int64(annotated = false)
      case DataType.FloatType => ParquetGen.Kind.Float32
      case DataType.DoubleType => ParquetGen.Kind.Float64
      case DataType.StringType => ParquetGen.Kind.Text("STRING")
      case DataType.BinaryType => ParquetGen.Kind.Bytes(None, None)
      case DataType.DateType => ParquetGen.Kind.Date
      case DataType.TimestampType => ParquetGen.Kind.Timestamp(ChronoUnit.MICROS, utc = true)
      case d: DataType.DecimalType =>
        val layout = physical match { case "INT32" => "int32"; case "INT64" => "int64"; case _ => "fixed" }
        ParquetGen.Kind.Decimal(d.precision, d.scale, layout,
          if (layout == "fixed") Some(ParquetSchema.decimalBytes(d.precision)) else None)
      case other => throw new IllegalArgumentException(s"no column of $other")
    }

    /** `v` as the file stores it: what [[ParquetGen.Kind]] reads. */
    def stored(v: Any): Any = (v, dt) match {
      case (s: String, _) => new String(s.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8)
      case (d: java.time.LocalDate, _) => Math.toIntExact(d.toEpochDay)
      // Exact wherever the microseconds fit a long, as every TIMESTAMP's do:
      // a product past a long's end wraps back by the sum's.
      case (t: java.time.Instant, _) => t.getEpochSecond * 1000000L + (t.getNano / 1000).toLong
      case (x: java.math.BigDecimal, d: DataType.DecimalType) =>
        val unscaled = x.setScale(d.scale).unscaledValue
        physical match {
          case "INT32" => unscaled.intValueExact
          case "INT64" => unscaled.longValueExact
          case _ => signExtended(unscaled, ParquetSchema.decimalBytes(d.precision))
        }
      case _ => v
    }

    /** `v` as the engine reads it back: a string as its UTF-8 (half a
      * surrogate pair as `?`), a decimal at its column's scale. */
    def engine(v: Any): Any = (v, dt) match {
      case (null, _) => null
      case (s: String, _) => new String(s.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8)
      case (x: java.math.BigDecimal, d: DataType.DecimalType) => x.setScale(d.scale)
      case _ => v
    }

    /** `v` as parquet-mr's stringifier prints it. */
    def rendered(v: Any): String = if (v == null) null else parquetKind.rendered(stored(v)).getOrElse(
      throw new IllegalStateException(s"no rendering of $dt"))

    def isNaN(v: Any): Boolean = v match {
      case f: Float => f.isNaN
      case d: Double => d.isNaN
      case _ => false
    }

    /** `v` as a statistic holds it: its PLAIN bytes. */
    def statBytes(v: Any): Array[Byte] = stored(v) match {
      case b: Boolean => Array[Byte](if (b) 1 else 0)
      case i: Int => ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(i).array
      case l: Long => ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(l).array
      case f: Float => ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(java.lang.Float.floatToIntBits(f)).array
      case d: Double => ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(java.lang.Double.doubleToLongBits(d)).array
      case s: String => s.getBytes(StandardCharsets.UTF_8)
      case a: Array[Byte] => a
      case other => throw new IllegalStateException(s"no statistic of ${other.getClass.getName}")
    }

    /** The column's order over statistics' bytes: parquet-mr's comparator
      * for its type. */
    def compare(a: Array[Byte], b: Array[Byte]): Int = physical match {
      case "BOOLEAN" => Integer.compare(a(0), b(0))
      case "INT32" => Integer.compare(le(a).getInt, le(b).getInt)
      case "INT64" => java.lang.Long.compare(le(a).getLong, le(b).getLong)
      case "FLOAT" => java.lang.Float.compare(java.lang.Float.intBitsToFloat(le(a).getInt), java.lang.Float.intBitsToFloat(le(b).getInt))
      case "DOUBLE" =>
        java.lang.Double.compare(java.lang.Double.longBitsToDouble(le(a).getLong), java.lang.Double.longBitsToDouble(le(b).getLong))
      case "BINARY" => java.util.Arrays.compareUnsigned(a, b)
      case _ => new java.math.BigInteger(a).compareTo(new java.math.BigInteger(b))
    }

    def bytesAreNaN(a: Array[Byte]): Boolean = physical match {
      case "FLOAT" => a.length == 4 && java.lang.Float.intBitsToFloat(le(a).getInt).isNaN
      case "DOUBLE" => a.length == 8 && java.lang.Double.longBitsToDouble(le(a).getLong).isNaN
      case _ => false
    }

    def show(a: Array[Byte]): String = physical match {
      case "INT32" if a.length == 4 => le(a).getInt.toString
      case "INT64" if a.length == 8 => le(a).getLong.toString
      case "FLOAT" if a.length == 4 => java.lang.Float.intBitsToFloat(le(a).getInt).toString
      case "DOUBLE" if a.length == 8 => java.lang.Double.longBitsToDouble(le(a).getLong).toString
      case _ => RowOracle.show(a)
    }
  }

  private def le(a: Array[Byte]): ByteBuffer = ByteBuffer.wrap(a).order(ByteOrder.LITTLE_ENDIAN)

  private def signExtended(unscaled: java.math.BigInteger, len: Int): Array[Byte] = {
    val raw = unscaled.toByteArray
    val out = Array.fill[Byte](len)(if (unscaled.signum < 0) -1 else 0)
    System.arraycopy(raw, 0, out, len - raw.length, raw.length)
    out
  }

  /** A page of a chunk as the file holds it: where its header starts, the
    * header, where its bytes start and how many there are. */
  private final case class Page(at: Long, header: PageHeader, dataAt: Long, dataBytes: Int) {
    def isDictionary: Boolean = header.getType == PageType.DICTIONARY_PAGE
  }

  /** What the checks of a case's files count, for the guards. */
  private final class Tally {
    var rowGroups, pages, pagesCutByRows, pagesCutByBytes, allNullPages, chunksWithoutDictionary = 0
    var nanLeftOut, statisticsDropped, statisticsPastLimit, columnIndexes = 0
    val fellBack = mutable.Set.empty[String]
    def result(files: Int): Report = Report(files, rowGroups, pages, pagesCutByRows, pagesCutByBytes, allNullPages,
      fellBack.toSet, chunksWithoutDictionary, nanLeftOut, statisticsDropped, statisticsPastLimit, columnIndexes)
  }

  private def checkFile(c: WriterCase, f: Path, rows: Vector[Vector[Any]], tally: Tally): Unit = {
    val name = f.getFileName.toString
    val bytes = Files.readAllBytes(f)
    val magic = "PAR1".getBytes(StandardCharsets.US_ASCII)
    if (bytes.length < 12 || !java.util.Arrays.equals(bytes.take(4), magic) || !java.util.Arrays.equals(bytes.takeRight(4), magic))
      fail(s"$name does not begin and end with PAR1")
    val meta = footer(bytes)
    val schemaText = ExternalParquet.footerSchema(f).toString
    val want = ParquetSchema.toMessageType(c.schema).toString
    if (schemaText != want) fail(s"$name's schema is\n$schemaText\nnot\n$want")
    val cols = c.schema.fields.map(new Col(_))
    val groups = meta.getRow_groups.asScala.toVector
    if (meta.getNum_rows != rows.length) fail(s"$name's footer gives ${meta.getNum_rows} rows, not ${rows.length}")
    val groupRows = groups.map(_.getNum_rows)
    if (groupRows.exists(_ <= 0)) fail(s"$name has a row group of no rows: $groupRows")
    if (groupRows.sum != rows.length) fail(s"$name's row groups hold ${groupRows.sum} rows, not ${rows.length}")
    var at = 0
    groups.zipWithIndex.foreach { case (g, gi) =>
      val groupRows = rows.slice(at, at + g.getNum_rows.toInt)
      at += g.getNum_rows.toInt
      if (g.getColumns.size != cols.length) fail(s"$name row group $gi has ${g.getColumns.size} chunks, not ${cols.length}")
      g.getColumns.asScala.zipWithIndex.foreach { case (cc, ci) =>
        checkChunk(c, s"$name row group $gi column '${cols(ci).field.name}'", bytes, cc, cols(ci),
          groupRows.map(_(ci)), tally)
      }
      tally.rowGroups += 1
    }
  }

  private def footer(bytes: Array[Byte]): FileMetaData = {
    val length = le(bytes.slice(bytes.length - 8, bytes.length - 4)).getInt
    Util.readFileMetaData(new ByteArrayInputStream(bytes, bytes.length - 8 - length, length))
  }

  /** The format's name for the codec an output's `compression` option asks
    * for. */
  private def codecName(c: WriterCase): String = c.codec.map(_.toUpperCase(java.util.Locale.ROOT)) match {
    case None | Some("SNAPPY") => "SNAPPY"
    case Some("NONE") | Some("UNCOMPRESSED") => "UNCOMPRESSED"
    case Some(other) => other
  }

  private def checkChunk(c: WriterCase, where: String, bytes: Array[Byte], cc: ColumnChunk, col: Col,
      values: Vector[Any], tally: Tally): Unit = {
    val m = cc.getMeta_data
    if (m.getCodec.name != codecName(c)) fail(s"$where is ${m.getCodec}, not ${codecName(c)}")
    if (m.getNum_values != values.length) fail(s"$where holds ${m.getNum_values} values, not ${values.length}")

    // 3. The pages.
    val hasDictionary = m.isSetDictionary_page_offset && m.getDictionary_page_offset > 0
    val start = if (hasDictionary) m.getDictionary_page_offset else m.getData_page_offset
    val pages = walk(bytes, start, m.getTotal_compressed_size, where)
    if (hasDictionary != pages.headOption.exists(_.isDictionary))
      fail(s"$where's footer ${if (hasDictionary) "gives" else "gives no"} dictionary page, and its pages begin with " +
        pages.headOption.map(_.header.getType).getOrElse("nothing"))
    val data = if (hasDictionary) pages.drop(1) else pages
    if (data.isEmpty || data.exists(_.header.getType != PageType.DATA_PAGE))
      fail(s"$where holds pages ${pages.map(_.header.getType)}: data pages v1 after at most one dictionary page")
    if (data.head.at != m.getData_page_offset) fail(s"$where's first data page is at ${data.head.at}, not ${m.getData_page_offset}")
    pages.foreach { p =>
      val crc = new java.util.zip.CRC32
      crc.update(bytes, p.dataAt.toInt, p.dataBytes)
      if (!p.header.isSetCrc || p.header.getCrc != crc.getValue.toInt)
        fail(s"$where's ${p.header.getType} at ${p.at} carries no CRC of its bytes")
    }
    val counts = data.map(_.header.getData_page_header.getNum_values)
    if (counts.sum != values.length) fail(s"$where's data pages hold ${counts.sum} values, not ${values.length}")
    if (counts.exists(n => n < 1 || n > c.sizes.pageRows))
      fail(s"$where has a page of rows outside 1 to the limit ${c.sizes.pageRows}: $counts")
    val definition = if (col.field.nullable) FEncoding.RLE else FEncoding.BIT_PACKED
    data.foreach { p =>
      val h = p.header.getData_page_header
      if (h.getRepetition_level_encoding != FEncoding.BIT_PACKED || h.getDefinition_level_encoding != definition)
        fail(s"$where's page at ${p.at} labels its levels ${h.getRepetition_level_encoding} and " +
          s"${h.getDefinition_level_encoding}, not BIT_PACKED and $definition")
      val e = h.getEncoding
      if (e != FEncoding.PLAIN && !(e == FEncoding.PLAIN_DICTIONARY && hasDictionary))
        fail(s"$where's page at ${p.at} is $e${if (hasDictionary) "" else " with no dictionary page"}")
    }
    if (hasDictionary) {
      if (!col.dictionaryType) fail(s"$where, a ${col.physical}, has a dictionary")
      if (pages.head.header.getDictionary_page_header.getEncoding != FEncoding.PLAIN_DICTIONARY)
        fail(s"$where's dictionary page is ${pages.head.header.getDictionary_page_header.getEncoding}")
      if (!data.exists(_.header.getData_page_header.getEncoding == FEncoding.PLAIN_DICTIONARY))
        fail(s"$where has a dictionary page no data page uses")
    }
    val used: Set[FEncoding] = pages.flatMap { p =>
      if (p.isDictionary) Seq(p.header.getDictionary_page_header.getEncoding)
      else {
        val h = p.header.getData_page_header
        Seq(h.getRepetition_level_encoding, h.getDefinition_level_encoding, h.getEncoding)
      }
    }.toSet
    val listed = m.getEncodings.asScala.toVector
    if (listed.toSet != used || listed.distinct.length != listed.length)
      fail(s"$where's footer lists the encodings ${listed.mkString(", ")}, where its pages use ${used.mkString(", ")}")
    if (listed != listed.sortBy(_.getValue))
      fail(s"$where's footer lists its encodings as ${listed.mkString(", ")}, not in the format's order " +
        s"${listed.sortBy(_.getValue).mkString(", ")}: an order that changes from run to run changes the file's bytes")
    val stats = m.getEncoding_stats.asScala.map(s => (s.getPage_type, s.getEncoding) -> s.getCount).toMap
    val pageStats = pages.groupBy { p =>
      if (p.isDictionary) (PageType.DICTIONARY_PAGE, p.header.getDictionary_page_header.getEncoding)
      else (PageType.DATA_PAGE, p.header.getData_page_header.getEncoding)
    }.map { case (k, ps) => k -> ps.length }
    if (stats != pageStats) fail(s"$where's encoding statistics are $stats, where its pages are $pageStats")

    // The offset index: each data page's place, size and first row.
    if (!cc.isSetOffset_index_offset) fail(s"$where has no offset index")
    val offsets = Util.readOffsetIndex(new ByteArrayInputStream(bytes, cc.getOffset_index_offset.toInt, cc.getOffset_index_length))
      .getPage_locations.asScala.toVector
    val firstRows = counts.scanLeft(0L)(_ + _).dropRight(1)
    if (offsets.length != data.length || offsets.zip(data).zip(firstRows).exists { case ((l, p), first) =>
        l.getOffset != p.at || l.getCompressed_page_size != (p.dataAt - p.at + p.dataBytes) || l.getFirst_row_index != first })
      fail(s"$where's offset index ${offsets.map(l => (l.getOffset, l.getCompressed_page_size, l.getFirst_row_index))} " +
        s"is not its pages ${data.zip(firstRows).map { case (p, r) => (p.at, p.dataAt - p.at + p.dataBytes, r) }}")

    // The pages' values, for the statistics and the column index.
    val pageStarts = counts.scanLeft(0)(_ + _)
    val pageValues = counts.indices.map(i => values.slice(pageStarts(i), pageStarts(i + 1))).toVector
    tally.pages += data.length
    pageValues.zipWithIndex.foreach { case (vs, i) =>
      if (vs.length == c.sizes.pageRows) tally.pagesCutByRows += 1
      else if (i < pageValues.length - 1) tally.pagesCutByBytes += 1
      if (vs.forall(_ == null)) tally.allNullPages += 1
    }
    if (col.dictionaryType) {
      if (!hasDictionary) tally.chunksWithoutDictionary += 1
      else if (data.exists(_.header.getData_page_header.getEncoding == FEncoding.PLAIN)) tally.fellBack += col.kind
    }

    // 4. The statistics, against a pass over the rows.
    val nulls = values.count(_ == null)
    val numbers = values.filter(v => v != null && !col.isNaN(v))
    val withoutBound = col.float && pageValues.exists(vs => vs.exists(col.isNaN) && !vs.exists(v => v != null && !col.isNaN(v)))
    if (withoutBound) {
      tally.statisticsDropped += 1
      if (m.isSetStatistics)
        fail(s"$where holds a page of NaN and no other number, which no bound describes, and its footer gives statistics " +
          describe(col, m.getStatistics))
      if (cc.isSetColumn_index_offset)
        fail(s"$where holds a page of NaN and no other number, which a column index could only mark a page of NULLs, " +
          "and has a column index")
    } else {
      if (numbers.nonEmpty && values.exists(col.isNaN)) tally.nanLeftOut += 1
      val bounds = if (numbers.isEmpty) None else {
        val bs = numbers.map(col.statBytes)
        Some((bs.reduce((a, b) => if (col.compare(a, b) <= 0) a else b), bs.reduce((a, b) => if (col.compare(a, b) >= 0) a else b)))
      }
      val past = bounds.exists { case (lo, hi) => lo.length + hi.length >= MaxStatisticsBytes }
      if (!m.isSetStatistics) fail(s"$where has no statistics")
      val s = m.getStatistics
      if (past) {
        tally.statisticsPastLimit += 1
        if (s.isSetNull_count || s.isSetMin_value || s.isSetMax_value || s.isSetMin || s.isSetMax)
          fail(s"$where's least and greatest values take ${bounds.map { case (a, b) => a.length + b.length }.get} bytes, " +
            s"past the $MaxStatisticsBytes the footer keeps, and its statistics are ${describe(col, s)}")
      } else {
        if (!s.isSetNull_count || s.getNull_count != nulls)
          fail(s"$where holds $nulls NULLs, and its statistics are ${describe(col, s)}")
        bounds match {
          case None =>
            if (s.isSetMin_value || s.isSetMax_value || s.isSetMin || s.isSetMax)
              fail(s"$where holds no ${if (col.float) "number" else "value"}, and its statistics are ${describe(col, s)}")
          case Some((lo, hi)) =>
            if (!s.isSetMin_value || !s.isSetMax_value || !java.util.Arrays.equals(s.getMin_value, lo) ||
                !java.util.Arrays.equals(s.getMax_value, hi))
              fail(s"$where's least value is ${col.show(lo)} and its greatest ${col.show(hi)}" +
                (if (values.exists(col.isNaN)) " (NaN left out)" else "") + s", and its statistics are ${describe(col, s)}")
            if ((s.isSetMin && !java.util.Arrays.equals(s.getMin, lo)) || (s.isSetMax && !java.util.Arrays.equals(s.getMax, hi)))
              fail(s"$where's statistics' old min and max differ from its bounds: ${describe(col, s)}")
        }
      }
      if (cc.isSetColumn_index_offset) {
        tally.columnIndexes += 1
        checkColumnIndex(where, bytes, cc, col, pageValues)
      } else if (!past) fail(s"$where has no column index")
    }
  }

  private def describe(col: Col, s: org.apache.parquet.format.Statistics): String = Seq(
    if (s.isSetNull_count) Some(s"null_count=${s.getNull_count}") else None,
    if (s.isSetMin_value) Some(s"min_value=${col.show(s.getMin_value)}") else None,
    if (s.isSetMax_value) Some(s"max_value=${col.show(s.getMax_value)}") else None,
    if (s.isSetMin) Some(s"min=${col.show(s.getMin)}") else None,
    if (s.isSetMax) Some(s"max=${col.show(s.getMax)}") else None).flatten.mkString("{", ", ", "}")

  /** Every page of a chunk of `length` bytes from `start`. */
  private def walk(bytes: Array[Byte], start: Long, length: Long, where: String): Vector[Page] = {
    val end = start + length
    if (start < 4 || end > bytes.length) fail(s"$where's chunk of $length bytes at $start lies outside the file")
    val out = Vector.newBuilder[Page]
    var pos = start
    while (pos < end) {
      val in = new ByteArrayInputStream(bytes, pos.toInt, (end - pos).toInt)
      val header = Util.readPageHeader(in)
      val dataAt = end - in.available
      if (dataAt + header.getCompressed_page_size > end) fail(s"$where's page at $pos runs past its chunk")
      out += Page(pos, header, dataAt, header.getCompressed_page_size)
      pos = dataAt + header.getCompressed_page_size
    }
    out.result()
  }

  /** A column index bounds every page's values, marks exactly the pages of
    * NULLs, counts each page's NULLs, and orders its pages as it says. */
  private def checkColumnIndex(where: String, bytes: Array[Byte], cc: ColumnChunk, col: Col,
      pages: Vector[Vector[Any]]): Unit = {
    val index = Util.readColumnIndex(new ByteArrayInputStream(bytes, cc.getColumn_index_offset.toInt, cc.getColumn_index_length))
    val nullPages = index.getNull_pages.asScala.toVector.map(_.booleanValue)
    if (nullPages.length != pages.length) fail(s"$where's column index has ${nullPages.length} pages, not ${pages.length}")
    if (index.isSetNull_counts && index.getNull_counts.asScala.map(_.longValue).toVector != pages.map(_.count(_ == null).toLong))
      fail(s"$where's column index counts ${index.getNull_counts} NULLs a page, not ${pages.map(_.count(_ == null))}")
    val mins = index.getMin_values.asScala.toVector.map(b => { val a = new Array[Byte](b.remaining); b.duplicate.get(a); a })
    val maxs = index.getMax_values.asScala.toVector.map(b => { val a = new Array[Byte](b.remaining); b.duplicate.get(a); a })
    pages.indices.foreach { i =>
      val vs = pages(i)
      val allNull = vs.forall(_ == null)
      if (nullPages(i) != allNull)
        fail(s"$where's column index marks page $i ${if (nullPages(i)) "a page of NULLs" else "a page of values"}, " +
          s"and it holds ${vs.count(_ != null)} values of ${vs.length}")
      if (!allNull) {
        if (col.bytesAreNaN(mins(i)) || col.bytesAreNaN(maxs(i)))
          fail(s"$where's column index bounds page $i by NaN: ${col.show(mins(i))} to ${col.show(maxs(i))}")
        vs.filter(v => v != null && !col.isNaN(v)).foreach { v =>
          val b = col.statBytes(v)
          if (col.compare(mins(i), b) > 0 || col.compare(b, maxs(i)) > 0)
            fail(s"$where's column index bounds page $i by ${col.show(mins(i))} to ${col.show(maxs(i))}, which leave out " +
              s"${RowOracle.show(v)}")
        }
      }
    }
    val bounded = pages.indices.filterNot(nullPages)
    def ordered(sign: Int): Boolean = bounded.sliding(2).forall {
      case Seq(a, b) => sign * col.compare(mins(a), mins(b)) <= 0 && sign * col.compare(maxs(a), maxs(b)) <= 0
      case _ => true
    }
    index.getBoundary_order match {
      case BoundaryOrder.ASCENDING => if (!ordered(1)) fail(s"$where's column index says its pages ascend, and they do not")
      case BoundaryOrder.DESCENDING => if (!ordered(-1)) fail(s"$where's column index says its pages descend, and they do not")
      case _ => ()
    }
  }

  // ---- 5. parquet-mr ---------------------------------------------------------

  private def checkParquetMr(c: WriterCase, f: Path, rows: Vector[Vector[Any]]): Unit = {
    val cols = c.schema.fields.map(new Col(_))
    val read = ExternalParquet.read(f)
    if (read.length != rows.length) fail(s"parquet-mr reads ${read.length} rows of ${f.getFileName}, not ${rows.length}")
    rows.indices.foreach { r =>
      cols.indices.foreach { i =>
        val want = cols(i).rendered(rows(r)(i))
        if (want != read(r)(i)) fail(s"parquet-mr reads ${f.getFileName} row $r column '${cols(i).field.name}' as " +
          s"${Option(read(r)(i)).getOrElse("NULL")}, where ${Option(want).getOrElse("NULL")} (${RowOracle.show(rows(r)(i))}) " +
          "was written")
      }
    }
  }

  // ---- 6. the engine's reader -------------------------------------------------

  private def checkEngineReader(c: WriterCase, w: Written): Unit = {
    val cols = c.schema.fields.map(new Col(_))
    val expected = w.fileRows.flatten.map(r => r.indices.map(i => cols(i).engine(r(i))).toVector)
    val groups = w.files.map(f => footer(Files.readAllBytes(f)).getRow_groups.size)
    val groupEnds = w.files.indices.flatMap { fi =>
      val sizes = footer(Files.readAllBytes(w.files(fi))).getRow_groups.asScala.map(_.getNum_rows.toInt)
      val before = w.fileRows.take(fi).map(_.length).sum
      sizes.scanLeft(before)(_ + _).drop(1)
    }.toSet
    for (target <- Seq(1L, 2048L, ParquetReader.DefaultTargetBytesPerPartition)) {
      val view = ParquetReader.fromPath(w.target.toString, c.readBatch, target)
      val wantSchema = Schema(c.schema.fields.map(f => Field(f.name, f.dataType, f.nullable)))
      if (view.schema != wantSchema) fail(s"the engine's reader gives the schema ${view.schema}, not $wantSchema")
      if (view.exactRowCount != Some(expected.length.toLong))
        fail(s"the engine's reader counts ${view.exactRowCount} rows, not ${expected.length}")
      if (target == 1L && view.numPartitions != groups.sum)
        fail(s"at a partition target of a byte the engine's reader gives ${view.numPartitions} partitions for ${groups.sum} row groups")
      var at = 0
      (0 until view.numPartitions).foreach { p =>
        val it = view.readPartition(p)
        while (it.hasNext) {
          val b = it.next()
          if (b.numRows < 1 || b.numRows > c.readBatch) fail(s"partition $p gave a batch of ${b.numRows} rows (batch size ${c.readBatch})")
          var r = 0
          while (r < b.numRows) {
            if (at >= expected.length) fail(s"the engine's reader reads past the ${expected.length} rows written")
            cols.indices.foreach { i =>
              val got = b.column(i).getBoxed(r)
              if (!RowOracle.identical(expected(at)(i), got)) fail(
                s"the engine's reader reads row $at column '${cols(i).field.name}' as ${RowOracle.describe(got)}, " +
                  s"where ${RowOracle.describe(expected(at)(i))} was written (partition target $target)")
            }
            at += 1
            r += 1
          }
        }
        if (at > 0 && !groupEnds.contains(at)) fail(s"partition $p ends at row $at, inside a row group (target $target)")
      }
      if (at != expected.length) fail(s"the engine's reader reads $at rows, not ${expected.length} (partition target $target)")
    }
  }

  private def fail(msg: String): Nothing = throw new AssertionError(s"[parquet-writer] $msg")
}

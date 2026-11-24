package com.transformer.read.parquet

import org.apache.hadoop.conf.Configuration
import org.apache.hadoop.fs.{Path => HPath}
import org.apache.parquet.column.ParquetProperties
import org.apache.parquet.column.ParquetProperties.WriterVersion
import org.apache.parquet.example.data.Group
import org.apache.parquet.example.data.simple.SimpleGroupFactory
import org.apache.parquet.filter2.compat.FilterCompat
import org.apache.parquet.filter2.predicate.FilterPredicate
import org.apache.parquet.format.{FileMetaData, Statistics, Util}
import org.apache.parquet.hadoop.{ParquetFileWriter, ParquetReader => MrReader}
import org.apache.parquet.hadoop.example.{ExampleParquetWriter, GroupReadSupport}
import org.apache.parquet.hadoop.metadata.CompressionCodecName
import org.apache.parquet.hadoop.util.{HadoopInputFile, HadoopOutputFile}
import org.apache.parquet.io.api.Binary
import org.apache.parquet.schema.{MessageType, MessageTypeParser}
import org.apache.parquet.schema.PrimitiveType.PrimitiveTypeName

import java.io.{ByteArrayInputStream, ByteArrayOutputStream}
import java.nio.{ByteBuffer, ByteOrder}
import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.collection.mutable
import scala.jdk.CollectionConverters._

/** Parquet files written and read by parquet-mr's own example object model,
  * never by transformer's `ParquetWriter` or `ParquetReader`.
  *
  * A file our writer produced cannot test our reader's reading of the format:
  * the two share every assumption, so they agree with each other while both
  * disagree with a file neither wrote. This writes the files other tools write
  * (a `MILLIS` timestamp, a decimal stored four ways, an unsigned integer), and
  * reads files back the way another tool would, so a test can stand our reader
  * or our writer next to an implementation that is not ours.
  */
object ExternalParquet {

  /** Parquet's schema text, as a footer prints it:
    * `message m { optional int64 ts (TIMESTAMP(MILLIS,true)); }`. */
  def schema(text: String): MessageType = MessageTypeParser.parseMessageType(text)

  /** How parquet-mr lays out what it writes: the choices other writers make
    * differently, each of which changes the bytes a reader meets and none of
    * which changes what they mean. The defaults are parquet-mr's own.
    *
    *   - `dictionary` encodes a column chunk as a dictionary page plus indices,
    *     falling back to plain pages for the rest of the chunk once the
    *     dictionary passes `dictionaryPageSize` bytes, so a small size gives a
    *     chunk of both kinds.
    *   - `pageSize` (bytes) and `pageRowLimit` (rows) end a data page, so a
    *     small value of either splits a row group's values across many pages.
    *   - `writerVersion` `PARQUET_2_0` writes data pages v2, and plain values
    *     in the delta encodings rather than PLAIN.
    *   - `byteStreamSplit` stores FLOAT and DOUBLE values byte-plane by
    *     byte-plane.
    *   - `codec` compresses each page.
    *   - `statisticsTruncateLength` cuts a byte or string column's bounds in
    *     the footer to that many bytes, the minimum to a prefix of itself and
    *     the maximum to one raised past every value it bounds, as parquet-mr's
    *     `BinaryTruncator` does (a string at a character's end).
    *   - `checksums` writes a CRC of each page's bytes into its header. */
  final case class Layout(
      dictionary: Boolean = ParquetProperties.DEFAULT_IS_DICTIONARY_ENABLED,
      dictionaryPageSize: Int = ParquetProperties.DEFAULT_DICTIONARY_PAGE_SIZE,
      pageSize: Int = ParquetProperties.DEFAULT_PAGE_SIZE,
      pageRowLimit: Int = ParquetProperties.DEFAULT_PAGE_ROW_COUNT_LIMIT,
      writerVersion: WriterVersion = WriterVersion.PARQUET_1_0,
      byteStreamSplit: Boolean = ParquetProperties.DEFAULT_IS_BYTE_STREAM_SPLIT_ENABLED,
      codec: CompressionCodecName = CompressionCodecName.UNCOMPRESSED,
      statisticsTruncateLength: Int = ParquetProperties.DEFAULT_STATISTICS_TRUNCATE_LENGTH,
      checksums: Boolean = ParquetProperties.DEFAULT_PAGE_WRITE_CHECKSUM_ENABLED) {

    /** Only what differs from parquet-mr's defaults, so a failure message
      * shows the choices that were made. */
    override def toString: String = {
      val d = Layout()
      Seq(
        if (dictionary != d.dictionary) Some(s"dictionary=$dictionary") else None,
        if (dictionaryPageSize != d.dictionaryPageSize) Some(s"dictionaryPageSize=$dictionaryPageSize") else None,
        if (pageSize != d.pageSize) Some(s"pageSize=$pageSize") else None,
        if (pageRowLimit != d.pageRowLimit) Some(s"pageRowLimit=$pageRowLimit") else None,
        if (writerVersion != d.writerVersion) Some(s"$writerVersion") else None,
        if (byteStreamSplit != d.byteStreamSplit) Some("byteStreamSplit") else None,
        if (codec != d.codec) Some(s"$codec") else None,
        if (statisticsTruncateLength != d.statisticsTruncateLength)
          Some(s"statisticsTruncateLength=$statisticsTruncateLength") else None,
        if (checksums != d.checksums) Some(s"checksums=$checksums") else None
      ).flatten.mkString("Layout(", ", ", ")")
    }
  }

  /** Write `rows` to a new file at `path`. Each row has one cell per field, in
    * schema order, holding the value parquet stores rather than the value it
    * stands for: an `Int` for INT32, a `Long` for INT64, a `Float`, `Double` or
    * `Boolean`, and an `Array[Byte]` for INT96, FIXED_LEN_BYTE_ARRAY and BINARY
    * (a `String` for BINARY is its UTF-8 bytes). A `null` leaves an OPTIONAL
    * field unset. parquet-mr decides where row groups end, which for a small
    * file is after the last row. */
  def write(path: Path, schema: MessageType, rows: Seq[Seq[Any]], layout: Layout = Layout()): Unit = {
    val factory = new SimpleGroupFactory(schema)
    val writer = ExampleParquetWriter.builder(new HPath(path.toUri))
      .withConf(conf)
      .withType(schema)
      .withDictionaryEncoding(layout.dictionary)
      .withDictionaryPageSize(layout.dictionaryPageSize)
      .withPageSize(layout.pageSize)
      .withPageRowCountLimit(layout.pageRowLimit)
      // A page ends only where parquet-mr checks its size, every 100 rows
      // by default, so a small `pageSize` needs a check after every row.
      .withMinRowCountForPageSizeCheck(if (layout.pageSize < ParquetProperties.DEFAULT_PAGE_SIZE) 1
        else ParquetProperties.DEFAULT_MINIMUM_RECORD_COUNT_FOR_CHECK)
      .withWriterVersion(layout.writerVersion)
      .withByteStreamSplitEncoding(layout.byteStreamSplit)
      .withCompressionCodec(layout.codec)
      .withStatisticsTruncateLength(layout.statisticsTruncateLength)
      .withPageWriteChecksumEnabled(layout.checksums)
      .build()
    try {
      rows.foreach { row =>
        require(row.length == schema.getFieldCount,
          s"row has ${row.length} cells for ${schema.getFieldCount} fields: $row")
        val g = factory.newGroup()
        row.iterator.zipWithIndex.foreach {
          case (null, _) => ()
          case (v: Int, i) => g.add(i, v)
          case (v: Long, i) => g.add(i, v)
          case (v: Float, i) => g.add(i, v)
          case (v: Double, i) => g.add(i, v)
          case (v: Boolean, i) => g.add(i, v)
          case (v: String, i) => g.add(i, Binary.fromString(v))
          case (v: Array[Byte], i) => g.add(i, Binary.fromConstantByteArray(v))
          case (v, i) => throw new IllegalArgumentException(
            s"no parquet value for ${v.getClass.getName} in field '${schema.getFieldName(i)}'")
        }
        writer.write(g)
      }
    } finally writer.close()
  }

  /** Write a file at `path` whose row groups are exactly `groups`, in order:
    * each one's rows (as [[write]] takes them) laid out its own way. No group
    * may be empty, and no groups at all is a file with a schema and no rows.
    *
    * Each group is written as a file of its own, which a group this small
    * fills in one row group, and the files are joined by parquet-mr's
    * `appendFile`, which copies their column chunks and statistics as they
    * are and writes a footer listing them all: what `parquet-tools merge`
    * does. A real writer chooses where groups end by bytes buffered, and this
    * chooses by row, so a test can put a boundary anywhere. */
  def writeRowGroups(path: Path, schema: MessageType, groups: Seq[(Seq[Seq[Any]], Layout)]): Unit = {
    require(groups.forall(_._1.nonEmpty), "a row group holds at least one row")
    val parts = Files.createTempDirectory("external-parquet-groups-")
    try {
      val writer = new ParquetFileWriter(
        HadoopOutputFile.fromPath(new HPath(path.toUri), conf), schema, ParquetFileWriter.Mode.CREATE,
        // The groups are already cut; this bounds only padding, of which
        // there is none.
        org.apache.parquet.hadoop.ParquetWriter.DEFAULT_BLOCK_SIZE.toLong, 0,
        ParquetProperties.DEFAULT_COLUMN_INDEX_TRUNCATE_LENGTH, ParquetProperties.DEFAULT_STATISTICS_TRUNCATE_LENGTH,
        ParquetProperties.DEFAULT_PAGE_WRITE_CHECKSUM_ENABLED)
      writer.start()
      groups.zipWithIndex.foreach { case ((rows, layout), i) =>
        val part = parts.resolve(s"group-$i.parquet")
        write(part, schema, rows, layout)
        val blocks = footer(part).getBlocks.size
        require(blocks == 1, s"group $i was written as $blocks row groups, not one")
        writer.appendFile(HadoopInputFile.fromPath(new HPath(part.toUri), conf))
      }
      writer.end(java.util.Collections.emptyMap[String, String]())
    } finally {
      Files.list(parts).iterator.asScala.foreach(Files.deleteIfExists)
      Files.deleteIfExists(parts)
    }
  }

  /** Every row of `path`, each cell as parquet-mr renders the stored value for
    * the type the footer declares (its own decimal and timestamp stringifiers),
    * or null for an unset OPTIONAL field. */
  def read(path: Path): Seq[Seq[String]] = {
    val reader = MrReader.builder(new GroupReadSupport(), new HPath(path.toUri)).withConf(conf).build()
    val out = mutable.ArrayBuffer.empty[Seq[String]]
    try {
      var g: Group = reader.read()
      while (g != null) {
        val fields = g.getType.getFields
        out += (0 until fields.size).map { i =>
          if (g.getFieldRepetitionCount(i) == 0) null
          else {
            val pt = fields.get(i).asPrimitiveType
            val text = pt.stringifier
            pt.getPrimitiveTypeName match {
              case PrimitiveTypeName.INT32 => text.stringify(g.getInteger(i, 0))
              case PrimitiveTypeName.INT64 => text.stringify(g.getLong(i, 0))
              case PrimitiveTypeName.FLOAT => text.stringify(g.getFloat(i, 0))
              case PrimitiveTypeName.DOUBLE => text.stringify(g.getDouble(i, 0))
              case PrimitiveTypeName.BOOLEAN => text.stringify(g.getBoolean(i, 0))
              case PrimitiveTypeName.INT96 => text.stringify(g.getInt96(i, 0))
              case PrimitiveTypeName.BINARY | PrimitiveTypeName.FIXED_LEN_BYTE_ARRAY =>
                text.stringify(g.getBinary(i, 0))
            }
          }
        }
        g = reader.read()
      }
    } finally reader.close()
    out.toSeq
  }

  /** Rewrite the footer of the file at `path` in place: `edit` changes the
    * format's own Thrift record of it (`org.apache.parquet.format`), as a
    * writer that got a field wrong would have written it. The pages are left
    * as they are, so every offset the footer gives still holds. */
  def rewriteFooter(path: Path)(edit: FileMetaData => Unit): Unit =
    rewriteFooterBytes(path) { bytes =>
      val metadata = Util.readFileMetaData(new ByteArrayInputStream(bytes))
      edit(metadata)
      val footer = new ByteArrayOutputStream
      Util.writeFileMetaData(metadata, footer)
      footer.toByteArray
    }

  /** A page of a file as [[rewritePages]] gives it: where it is, by row
    * group, column (in the footer's order) and its place in its chunk; its
    * header's Thrift record; and its bytes as stored, compressed if its
    * chunk is. */
  final case class Page(group: Int, column: Int, index: Int, header: org.apache.parquet.format.PageHeader, data: Array[Byte])

  /** Rewrite pages of the file at `path` in place, as a writer that got a
    * page wrong would have written it: `edit` gives the header, as the bytes
    * of its Thrift, and the bytes to write in place of a page, or None to
    * leave it. The header bytes are written as given, so they may say what
    * the format's Thrift classes cannot hold, a length its bytes do not
    * have; [[headerBytes]] writes a record as parquet-mr does. Every offset
    * the footer gives past a page that changed length moves with it, and each
    * chunk's and row group's sizes with its pages: what the edit says, and
    * nothing else, is wrong. A CRC is not taken again. */
  def rewritePages(path: Path)(edit: Page => Option[(Array[Byte], Array[Byte])]): Unit = {
    val bytes = Files.readAllBytes(path)
    val footerLength = ByteBuffer.wrap(bytes, bytes.length - 8, 4).order(ByteOrder.LITTLE_ENDIAN).getInt
    val footerStart = bytes.length - 8 - footerLength
    val metadata = Util.readFileMetaData(new ByteArrayInputStream(bytes, footerStart, footerLength))
    // Every chunk, by where it starts, with its pages' (start, header length, data length).
    final case class Chunk(group: Int, column: Int, meta: org.apache.parquet.format.ColumnMetaData, start: Long, end: Long)
    val chunks = metadata.getRow_groups.asScala.zipWithIndex.flatMap { case (g, gi) =>
      g.getColumns.asScala.zipWithIndex.map { case (c, ci) =>
        val m = c.getMeta_data
        val start = if (m.isSetDictionary_page_offset && m.getDictionary_page_offset > 0 &&
          m.getDictionary_page_offset < m.getData_page_offset) m.getDictionary_page_offset else m.getData_page_offset
        Chunk(gi, ci, m, start, start + m.getTotal_compressed_size)
      }
    }.sortBy(_.start).toVector
    val out = new ByteArrayOutputStream
    // Where each byte that starts something the footer points at moved to.
    val moved = mutable.Map.empty[Long, Long]
    var copied = 0L
    def copyTo(until: Long): Unit = { out.write(bytes, copied.toInt, (until - copied).toInt); copied = until }
    val newEnds = mutable.Map.empty[(Int, Int), (Long, Long)]
    chunks.foreach { c =>
      copyTo(c.start)
      val newStart = out.size.toLong
      var pos = c.start
      var index = 0
      while (pos < c.end) {
        moved(pos) = out.size.toLong
        val in = new ByteArrayInputStream(bytes, pos.toInt, (c.end - pos).toInt)
        val header = Util.readPageHeader(in)
        val headerLength = (c.end - pos).toInt - in.available
        val dataAt = pos + headerLength
        val data = java.util.Arrays.copyOfRange(bytes, dataAt.toInt, (dataAt + header.getCompressed_page_size).toInt)
        edit(Page(c.group, c.column, index, header, data)) match {
          case Some((h, d)) => out.write(h); out.write(d)
          case None => out.write(bytes, pos.toInt, headerLength + data.length)
        }
        pos = dataAt + data.length
        copied = pos
        index += 1
      }
      newEnds((c.group, c.column)) = (newStart, out.size.toLong)
    }
    copyTo(footerStart.toLong)
    val shift = out.size.toLong - footerStart
    def at(old: Long): Long = moved.getOrElse(old, if (old >= chunks.last.end) old + shift else old)
    metadata.getRow_groups.asScala.zipWithIndex.foreach { case (g, gi) =>
      var total = 0L
      g.getColumns.asScala.zipWithIndex.foreach { case (c, ci) =>
        val m = c.getMeta_data
        val (start, end) = newEnds((gi, ci))
        val grew = (end - start) - m.getTotal_compressed_size
        m.setData_page_offset(at(m.getData_page_offset))
        if (m.isSetDictionary_page_offset && m.getDictionary_page_offset > 0) m.setDictionary_page_offset(at(m.getDictionary_page_offset))
        if (m.isSetIndex_page_offset) m.setIndex_page_offset(at(m.getIndex_page_offset))
        m.setTotal_compressed_size(end - start)
        m.setTotal_uncompressed_size(m.getTotal_uncompressed_size + grew)
        if (c.isSetOffset_index_offset) c.setOffset_index_offset(at(c.getOffset_index_offset))
        if (c.isSetColumn_index_offset) c.setColumn_index_offset(at(c.getColumn_index_offset))
        if (m.isSetBloom_filter_offset) m.setBloom_filter_offset(at(m.getBloom_filter_offset))
        total += end - start
      }
      if (g.isSetFile_offset) g.setFile_offset(newEnds((gi, 0))._1)
      if (g.isSetTotal_compressed_size) g.setTotal_compressed_size(total)
    }
    val footer = new ByteArrayOutputStream
    Util.writeFileMetaData(metadata, footer)
    out.write(footer.toByteArray)
    out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(footer.size).array)
    out.write("PAR1".getBytes(StandardCharsets.US_ASCII))
    Files.write(path, out.toByteArray)
  }

  /** A page header's Thrift record as parquet-mr writes it. */
  def headerBytes(header: org.apache.parquet.format.PageHeader): Array[Byte] = {
    val out = new ByteArrayOutputStream
    Util.writePageHeader(header, out)
    out.toByteArray
  }

  /** Rewrite each column chunk's statistics in the footer of the file at
    * `path` in place, as another writer would have written them: `edit(group,
    * column, statistics)` takes the format's own Thrift record of the
    * statistics of chunk `column` of row group `group` (null where it has
    * none) and gives the record to write instead, null for none. A chunk's
    * pages, and the statistics each page header carries, are left as they
    * are. */
  def rewriteStatistics(path: Path)(edit: (Int, Int, Statistics) => Statistics): Unit =
    rewriteFooter(path) { metadata =>
      metadata.getRow_groups.asScala.zipWithIndex.foreach { case (rowGroup, g) =>
        rowGroup.getColumns.asScala.zipWithIndex.foreach { case (chunk, c) =>
          val meta = chunk.getMeta_data
          val edited = edit(g, c, if (meta.isSetStatistics) meta.getStatistics else null)
          if (edited == null) meta.unsetStatistics() else meta.setStatistics(edited)
        }
      }
    }

  /** The statistics Arrow writes for a FLOAT or DOUBLE column chunk holding
    * `values` (each a `Float`, a `Double` or null): the NULLs it counts, and
    * bounds over the values that are not NaN, a minimum of 0.0 written as
    * -0.0 and a maximum of -0.0 as 0.0, or no bounds when no value is a
    * number (`CleanStatistic` in Arrow's `statistics.cc`, as pyarrow 26
    * writes them; the format says to leave NaN out of a bound). parquet-mr
    * keeps a NaN as the maximum, and its reader then sets the bounds aside. */
  def arrowFloatStatistics(values: Seq[Any]): Statistics = {
    val s = new Statistics()
    s.setNull_count(values.count(_ == null).toLong)
    val floats = values.exists(_.isInstanceOf[Float])
    val numbers = values.collect { case f: Float => f.toDouble; case d: Double => d }.filterNot(_.isNaN)
    if (numbers.nonEmpty) {
      val min = numbers.min(Ordering.Double.TotalOrdering)
      val max = numbers.max(Ordering.Double.TotalOrdering)
      // Either zero orders as the other: the bound that could be either is
      // the one that keeps both.
      val (lo, hi) = (if (min == 0.0) -0.0 else min, if (max == 0.0) 0.0 else max)
      def bytes(d: Double): Array[Byte] =
        if (floats) plain(d.toFloat) else plain(d)
      s.setMin_value(bytes(lo)); s.setMax_value(bytes(hi))
      s.setMin(bytes(lo)); s.setMax(bytes(hi))
    }
    s
  }

  /** `v` as PLAIN encodes it, which is how a footer's statistics hold a
    * bound: an `Int`, `Long`, `Float` or `Double` little-endian, a `String`
    * as its UTF-8 bytes, a byte array as it is. */
  def plain(v: Any): Array[Byte] = v match {
    case i: Int => ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(i).array
    case l: Long => ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(l).array
    case f: Float => ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(f).array
    case d: Double => ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putDouble(d).array
    case s: String => s.getBytes(StandardCharsets.UTF_8)
    case b: Array[Byte] => b
    case other => throw new IllegalArgumentException(s"no PLAIN bytes for ${other.getClass.getName}")
  }

  /** Rewrite the footer of the file at `path` in place as bytes: `edit`
    * takes the footer's compact Thrift and gives the footer to write, which
    * may say what the format's Thrift classes cannot hold, such as a logical
    * type newer than they are. `magic` ends the file. */
  def rewriteFooterBytes(path: Path, magic: String = "PAR1")(edit: Array[Byte] => Array[Byte]): Unit = {
    val bytes = Files.readAllBytes(path)
    val footerLength = ByteBuffer.wrap(bytes, bytes.length - 8, 4).order(ByteOrder.LITTLE_ENDIAN).getInt
    val footerStart = bytes.length - 8 - footerLength
    val footer = edit(java.util.Arrays.copyOfRange(bytes, footerStart, footerStart + footerLength))
    val out = new ByteArrayOutputStream
    out.write(bytes, 0, footerStart)
    out.write(footer)
    out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(footer.length).array)
    out.write(magic.getBytes(StandardCharsets.US_ASCII))
    Files.write(path, out.toByteArray)
  }

  /** The values of INT32 column `id` in every row parquet-mr's own reader
    * gives of the file at `path` when it skips what `filter` lets its
    * statistics, dictionary and column-index filters skip, and filters no row
    * itself: the rows a reader that trusts the file's footer reads. */
  def idsRead(path: Path, filter: FilterPredicate, id: String): Set[Int] = {
    val reader = MrReader.builder(new GroupReadSupport(), new HPath(path.toUri)).withConf(conf)
      .withFilter(FilterCompat.get(filter))
      .useStatsFilter(true).useDictionaryFilter(true).useColumnIndexFilter(true).useRecordFilter(false)
      .build()
    val out = Set.newBuilder[Int]
    try {
      var g: Group = reader.read()
      while (g != null) {
        out += g.getInteger(id, 0)
        g = reader.read()
      }
    } finally reader.close()
    out.result()
  }

  /** The statistics of every column chunk of `path`, as parquet-mr's reader
    * makes them of its footer: by row group, then column, in file order. */
  def statistics(path: Path): Seq[Seq[org.apache.parquet.column.statistics.Statistics[_]]] =
    footer(path).getBlocks.asScala.map(_.getColumns.asScala.map(c => c.getStatistics: org.apache.parquet.column.statistics.Statistics[_]).toSeq).toSeq

  /** The footer of `path` as the format's own Thrift record holds it, as
    * written: parquet-mr's reading of a footer keeps a chunk's encodings in
    * a set, and sets aside a float's bounds that hold NaN. */
  def formatFooter(path: Path): FileMetaData = {
    val bytes = Files.readAllBytes(path)
    val footerLength = ByteBuffer.wrap(bytes, bytes.length - 8, 4).order(ByteOrder.LITTLE_ENDIAN).getInt
    Util.readFileMetaData(new ByteArrayInputStream(bytes, bytes.length - 8 - footerLength, footerLength))
  }

  /** The column index of chunk `column` of row group `group` of `path`, as
    * the format's own record, or None where the chunk has none. */
  def formatColumnIndex(path: Path, group: Int, column: Int): Option[org.apache.parquet.format.ColumnIndex] = {
    val chunk = formatFooter(path).getRow_groups.get(group).getColumns.get(column)
    if (!chunk.isSetColumn_index_offset) None
    else {
      val bytes = Files.readAllBytes(path)
      Some(Util.readColumnIndex(new ByteArrayInputStream(bytes, chunk.getColumn_index_offset.toInt,
        chunk.getColumn_index_length)))
    }
  }

  /** The footer schema of `path`, as parquet-mr reads it. */
  def footerSchema(path: Path): MessageType = footer(path).getFileMetaData.getSchema

  /** Where each column chunk's first data page starts, by row group and then
    * column, in file order. */
  def dataPageOffsets(path: Path): Seq[Seq[Long]] =
    footer(path).getBlocks.asScala.map(_.getColumns.asScala.map(_.getFirstDataPageOffset).toSeq).toSeq

  /** The number of rows in each row group of `path`, in file order. */
  def rowGroupSizes(path: Path): Seq[Long] = footer(path).getBlocks.asScala.map(_.getRowCount).toSeq

  /** Each column chunk of row group 0 of `path`, as parquet-mr's footer
    * gives it: its statistics, value count, encodings and dictionary page. */
  def chunks(path: Path): Seq[org.apache.parquet.hadoop.metadata.ColumnChunkMetaData] =
    footer(path).getBlocks.get(0).getColumns.asScala.toSeq

  /** The values each data page of column `column` of row group 0 of `path`
    * holds, in order, as parquet-mr reads the pages. */
  def pageValueCounts(path: Path, column: Int): Seq[Int] = {
    val r = org.apache.parquet.hadoop.ParquetFileReader.open(HadoopInputFile.fromPath(new HPath(path.toUri), conf))
    try {
      val descriptor = r.getFooter.getFileMetaData.getSchema.getColumns.get(column)
      val pages = r.readNextRowGroup().getPageReader(descriptor)
      Iterator.continually(pages.readPage()).takeWhile(_ != null).map(_.getValueCount).toVector
    } finally r.close()
  }

  /** Column `column` of row group 0 of `path`: whether every data page is
    * dictionary-encoded, and how many values its dictionary page holds (0
    * for none), as parquet-mr reads them. */
  def dictionaryOf(path: Path, column: Int): (Boolean, Int) = {
    val r = org.apache.parquet.hadoop.ParquetFileReader.open(HadoopInputFile.fromPath(new HPath(path.toUri), conf))
    try {
      val chunk = r.getFooter.getBlocks.get(0).getColumns.get(column)
      val allDictionary = !chunk.getEncodingStats.hasNonDictionaryEncodedPages
      val descriptor = r.getFooter.getFileMetaData.getSchema.getColumns.get(column)
      val page = r.readNextRowGroup().getPageReader(descriptor).readDictionaryPage()
      (allDictionary, if (page == null) 0 else page.getDictionarySize)
    } finally r.close()
  }

  private def footer(path: Path): org.apache.parquet.hadoop.metadata.ParquetMetadata = {
    val r = org.apache.parquet.hadoop.ParquetFileReader.open(HadoopInputFile.fromPath(new HPath(path.toUri), conf))
    try r.getFooter finally r.close()
  }

  /** One Hadoop configuration for every call: building one reads Hadoop's
    * default resources, which costs more than writing a small file. */
  private lazy val conf: Configuration = {
    val c = new Configuration()
    c.set("fs.defaultFS", "file:///")
    // No `.crc` sidecars next to the fixtures.
    c.set("fs.file.impl", "org.apache.hadoop.fs.RawLocalFileSystem")
    c
  }
}

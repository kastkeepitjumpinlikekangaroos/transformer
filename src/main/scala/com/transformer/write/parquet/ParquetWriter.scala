package com.transformer.write.parquet

import com.transformer.core._

import org.apache.hadoop.conf.Configuration
import org.apache.parquet.bytes.BytesInput
import org.apache.parquet.column.{ColumnWriteStore, ColumnWriter, ParquetProperties}
import org.apache.parquet.compression.CompressionCodecFactory
import org.apache.parquet.hadoop.{CodecFactory, ColumnChunkPageWriteStore, ParquetFileWriter}
import org.apache.parquet.hadoop.ParquetWriter.DEFAULT_PAGE_SIZE
import org.apache.parquet.hadoop.metadata.CompressionCodecName
import org.apache.parquet.io.LocalOutputFile
import org.apache.parquet.io.api.Binary
import org.apache.parquet.schema.MessageType

import java.nio.file.{Files, Path, StandardCopyOption}
import java.util.Locale
import java.util.concurrent.Callable
import scala.collection.mutable.ArrayBuffer

/** Writes a stream of [[ColumnarBatch]]es to a single Parquet file.
  *
  * The file is staged: written under a hidden temp name in the same directory
  * (`.<name>.<nanos>.tmp.parquet`), which [[finish]] closes, and renamed to
  * the target path by [[commit]]. [[close]] does both, for a file written on
  * its own; a partitioned write finishes every part first and commits them
  * together ([[ParquetWriter.writePartitioned]]). Compression defaults to
  * SNAPPY; override per call site (or per table via
  * `output.json -> options.compression`).
  *
  * Encode is column-at-a-time ([[RowGroupEncoder]]): each batch's vectors
  * go straight to parquet-mr's column writers, a column at a time, and a row
  * group's pages, once it is full, to parquet-mr's file writer, which writes
  * the pages, their indexes and the footer as its own writer does. parquet-mr's
  * record API (a `RecordConsumer` a row, `startField` and `endField` a cell)
  * took most of a write's CPU before.
  *
  * [[write]] encodes on the calling thread, as a part file of a partitioned
  * write or a spill file is written, several at once. [[writeSliced]] encodes
  * one file on several threads: its rows are cut into slices, each slice is
  * encoded into row groups on the pool while the next fills, and the row
  * groups go to the file in order.
  */
final class ParquetWriter(target: Path, schema: Schema, options: Map[String, String]) {

  private val tmp: Path = {
    val parent = target.getParent
    if (parent != null) Files.createDirectories(parent)
    val name = s".${target.getFileName.toString}.${System.nanoTime()}.tmp.parquet"
    if (parent != null) parent.resolve(name) else Path.of(name)
  }

  private val messageType: MessageType = ParquetSchema.toMessageType(schema)

  // Default SNAPPY — matches Spark / pyarrow / DuckDB. Dictionary encoding is
  // on (`ParquetWriter.Properties`), and on high-cardinality string columns
  // (the `market_id`-style 66-char hex columns common in this library's
  // workloads) the dictionary pages themselves dominate the on-disk bytes:
  // SNAPPY compresses those dictionary pages 30-50% so the write actually
  // finishes faster despite the compression CPU (less disk I/O wins on SSD
  // too). UNCOMPRESSED is the right opt-in for pure-narrow-numeric tables
  // where dictionaries don't help much; override per-table via `output.json`
  // -> `options.compression`. Accepts `SNAPPY`, `GZIP`, `UNCOMPRESSED` /
  // `NONE` (the legacy alias is kept for symmetry with Spark's option
  // strings).
  private val codec: CompressionCodecName = ParquetWriter.codecOf(options)

  // Row group size = peak heap held per writer (the encoded pages waiting to
  // flush). parquet-mr's 128MB default times N parallel partition writers blows
  // past modest heaps in writePartitioned. 32MB is a healthy compromise:
  // still good IO patterns and compression ratios, but bounded enough that 10
  // in-flight writers fit in <1GB. Override via
  // options("parquet_row_group_size") (bytes).
  private val rowGroupSize: Long = ParquetWriter.rowGroupSizeOf(options)

  private val file: ParquetFileWriter = {
    val f = new ParquetFileWriter(new LocalOutputFile(tmp), messageType, ParquetFileWriter.Mode.CREATE, rowGroupSize,
      org.apache.parquet.hadoop.ParquetWriter.MAX_PADDING_SIZE_DEFAULT, null, ParquetWriter.Properties)
    try f.start() catch { case e: Throwable => try f.close() catch { case _: Throwable => () }; throw e }
    f
  }
  LeakAudit.opened(this, s"the parquet file '$tmp', being written")

  // The row group being encoded, made by the first batch that has rows.
  private var group: RowGroupEncoder = _
  private var rowsWritten: Long = 0L
  private var ended = false

  /** Encode `batch` into the row group being filled, which goes to the file
    * once it holds about the row group size. */
  def write(batch: ColumnarBatch): Unit = {
    if (batch.numRows == 0) return
    if (group == null) group = new RowGroupEncoder(schema, messageType, codec)
    group.add(batch)
    rowsWritten += batch.numRows
    if (group.reached(rowGroupSize)) endGroup()
  }

  /** Send the row group being filled, if any, to the file. */
  private def endGroup(): Unit =
    if (group != null) {
      val g = group
      group = null
      g.appendTo(file)
    }

  /** Write every batch of `batches` a slice at a time. A slice ends after
    * the batch that brings it to [[ParquetWriter.SliceGroups]] times the row
    * group size, as the engine holds batches ([[Spill.estimateBytes]]); it is
    * encoded on the pool into row groups of about the row group size each
    * ([[encodeSlice]]) while the next slice fills, and its row groups go to
    * the file here, in order. At most `inFlight` slices are held, encoding or
    * waiting to be appended, besides the one filling; with none, each batch
    * is encoded here as it comes, into the same row groups.
    *
    * The slices are cut by their rows alone, never by when a thread gets to
    * them, so the file is the same, byte for byte, on any number of threads.
    * A row group never spans two slices: one written by [[write]] instead
    * ends only when its pages reach the row group size. */
  private[parquet] def writeSliced(batches: Iterator[ColumnarBatch], inFlight: Int): Unit = {
    val sliceBytes = ParquetWriter.sliceBytesOf(rowGroupSize)
    if (inFlight < 1) {
      var held = 0L
      while (batches.hasNext) {
        val b = batches.next()
        if (b.numRows > 0) {
          write(b)
          held += Spill.estimateBytes(b)
          if (held >= sliceBytes) {
            endGroup()
            held = 0L
          }
        }
      }
      return
    }
    val encoding = new java.util.ArrayDeque[Scheduler.Submitted[Array[RowGroupEncoder]]]()
    var slice = new ArrayBuffer[ColumnarBatch]
    var held = 0L
    def submit(): Unit = {
      val of = slice.toArray
      slice = new ArrayBuffer[ColumnarBatch]
      held = 0L
      encoding.add(Scheduler.submit(new Callable[Array[RowGroupEncoder]] {
        def call(): Array[RowGroupEncoder] = encodeSlice(of)
      }))
    }
    try {
      while (batches.hasNext) {
        val b = batches.next()
        if (b.numRows > 0) {
          slice += b
          rowsWritten += b.numRows
          held += Spill.estimateBytes(b)
          if (held >= sliceBytes) {
            submit()
            while (encoding.size > inFlight) appendGroups(encoding.poll().await())
          }
        }
      }
      if (slice.nonEmpty) submit()
      while (!encoding.isEmpty) appendGroups(encoding.poll().await())
    } catch {
      case t: Throwable =>
        // Every slice still encoding is waited for, so none is left running,
        // and its row groups let go.
        while (!encoding.isEmpty) {
          try encoding.poll().await().foreach(_.release()) catch { case _: Throwable => () }
        }
        throw t
    }
  }

  /** `batches`, one slice, encoded into row groups: a group ends after the
    * batch that brings its pages to the row group size, and at the slice's
    * end. Each batch is let go once encoded. */
  private def encodeSlice(batches: Array[ColumnarBatch]): Array[RowGroupEncoder] = {
    val groups = new ArrayBuffer[RowGroupEncoder]
    try {
      var group: RowGroupEncoder = null
      var i = 0
      while (i < batches.length) {
        if (group == null) {
          group = new RowGroupEncoder(schema, messageType, codec)
          groups += group
        }
        group.add(batches(i))
        batches(i) = null
        if (group.reached(rowGroupSize)) {
          group.seal()
          group = null
        }
        i += 1
      }
      if (group != null) group.seal()
      groups.toArray
    } catch {
      case t: Throwable =>
        groups.foreach(g => try g.release() catch { case _: Throwable => () })
        throw t
    }
  }

  /** Append `groups` to the file in order, letting go of any not appended
    * if one fails. */
  private def appendGroups(groups: Array[RowGroupEncoder]): Unit = {
    var i = 0
    try {
      while (i < groups.length) {
        val g = groups(i)
        i += 1
        g.appendTo(file)
      }
    } finally {
      while (i < groups.length) {
        try groups(i).release() catch { case _: Throwable => () }
        i += 1
      }
    }
  }

  private var committed = false

  /** Write the footer and close the staged file, still under its temp name.
    * Returns the rows written. */
  def finish(): Long = {
    endGroup()
    file.end(new java.util.HashMap[String, String]())
    ended = true
    LeakAudit.closed(this)
    rowsWritten
  }

  /** Rename the finished file to the target path, atomically. */
  def commit(): Unit = {
    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    committed = true
  }

  /** Finish and commit: a file written on its own. Returns the rows written. */
  def close(): Long = {
    val n = finish()
    commit()
    n
  }

  /** Discard the file: the staged one, or the target once it is committed. */
  def abort(): Unit = {
    if (group != null) { try group.release() catch { case _: Throwable => () }; group = null }
    if (!ended) { try file.close() catch { case _: Throwable => () }; ended = true }
    LeakAudit.closed(this)
    try Files.deleteIfExists(tmp) catch { case _: Throwable => () }
    if (committed) try Files.deleteIfExists(target) catch { case _: Throwable => () }
    ()
  }
}

object ParquetWriter {

  /** The encoding every file is written with: parquet-mr's defaults (data
    * pages v1, a CRC on each page, column and offset indexes, dictionary
    * pages of 1 MB at most) with dictionary encoding on and pages of 1 MB. */
  private[parquet] val Properties: ParquetProperties = ParquetProperties.builder()
    .withPageSize(DEFAULT_PAGE_SIZE)
    .withDictionaryEncoding(true)
    .build()

  /** The Hadoop configuration every writer starts from, which parquet-mr
    * reads its codec settings from. Built once: a writer copies it, which
    * clones its properties rather than parsing Hadoop's default resources
    * again, a millisecond or two a file. Files are written through `java.nio`
    * (parquet-mr's `LocalOutputFile`), so no Hadoop file system is involved,
    * and none writes a `.crc` sidecar beside the file: Hadoop's local file
    * system made one, and set its permissions, some 2.5 ms a file. */
  private[parquet] lazy val baseConf: Configuration = {
    val c = new Configuration()
    c.set("fs.defaultFS", "file:///")
    c
  }

  /** The option keys a parquet output's writer reads. */
  val Keys: Seq[String] = Seq("compression", "parquet_row_group_size", "parquet_write_parallelism")

  /** Read each option [[Keys]] names in `options`, failing on one that is no
    * value of its key, as the writer would once a task had run; the map
    * carries the task's execution options too, whose keys the caller checks. */
  def checkOptions(options: Map[String, String]): Unit = {
    val _ = codecOf(options)
    val _ = rowGroupSizeOf(options)
    val _ = writeParallelismOf(options)
  }

  /** `compression`: `snappy` (the default), `gzip`, or `uncompressed` and
    * its alias `none`, in any case. */
  private[parquet] def codecOf(options: Map[String, String]): CompressionCodecName =
    options.get("compression").map(v => (v, v.toUpperCase(Locale.ROOT))) match {
      case None | Some((_, "SNAPPY")) => CompressionCodecName.SNAPPY
      case Some((_, "UNCOMPRESSED")) | Some((_, "NONE")) => CompressionCodecName.UNCOMPRESSED
      case Some((_, "GZIP")) => CompressionCodecName.GZIP
      case Some((v, _)) => throw new IllegalArgumentException(
        s"Option 'compression' must be snappy, gzip, uncompressed or none, not '$v'")
    }

  /** `parquet_row_group_size`: a whole number of bytes. */
  private[parquet] def rowGroupSizeOf(options: Map[String, String]): Long =
    options.get("parquet_row_group_size").map(OptionValues.positiveLong("parquet_row_group_size", _))
      .getOrElse(DefaultRowGroupSize)

  /** `parquet_write_parallelism`: how many part files are written at once. */
  private[parquet] def writeParallelismOf(options: Map[String, String]): Option[Int] =
    options.get("parquet_write_parallelism").map(OptionValues.positiveInt("parquet_write_parallelism", _))
  /** Per-writer row-group buffer cap. parquet-mr defaults to 128MB which OOMs
    * when several writers run in parallel under a modest heap; 32MB keeps page
    * dictionaries effective while letting `writePartitioned` fan out safely.
    */
  val DefaultRowGroupSize: Long = 32L * 1024L * 1024L

  /** Heap headroom we reserve per in-flight writer. Each writer pins a 32MB row
    * group buffer (see [[DefaultRowGroupSize]]) plus per-column dictionary pages
    * (~1MB × column count). 256MB gives safe headroom for wide schemas without
    * being so conservative that small jobs underuse the box.
    */
  val PerWriterHeapMb: Long = 256L

  /** Default fan-out for `writePartitioned` when neither
    * `options("parquet_write_parallelism")` nor the heap-derived cap is set
    * explicitly. We pick the smaller of:
    *   * `availableProcessors` — there's no point spawning more writer threads
    *     than the OS will run concurrently;
    *   * `maxHeap / PerWriterHeapMb` — bounded so wide schemas don't OOM under
    *     many simultaneous row-group buffers.
    *
    * Override per-task via `options("parquet_write_parallelism")` for jobs that
    * need to push harder or stay more conservative than the default.
    */
  def defaultWriteParallelism(): Int = {
    val cores = math.max(1, Runtime.getRuntime.availableProcessors)
    val heapMb = Runtime.getRuntime.maxMemory / (1024L * 1024L)
    val byHeap = math.max(1L, heapMb / PerWriterHeapMb).toInt
    math.min(cores, byHeap)
  }

  /** Drain an iterator of batches into a single Parquet file, encoded on the
    * calling thread: a spill file, written from an operator's partition
    * while others write theirs. Returns rows written. */
  def writeAll(target: Path, schema: Schema, batches: Iterator[ColumnarBatch],
               options: Map[String, String] = Map.empty): Long = {
    val w = new ParquetWriter(target, schema, options)
    try {
      while (batches.hasNext) w.write(batches.next())
      w.close()
    } catch {
      case e: Throwable =>
        w.abort()
        throw e
    }
  }

  /** Drain an iterator of batches into a single Parquet file, encoded on the
    * pool a slice of rows at a time ([[ParquetWriter.writeSliced]] says how),
    * at most `inFlight` slices at once (by default as many as
    * [[slicesInFlight]] says; 0 encodes them on this thread): a query's
    * result written to one file. Returns rows written. */
  def writeSliced(target: Path, schema: Schema, batches: Iterator[ColumnarBatch],
                  options: Map[String, String] = Map.empty, inFlight: Int = -1): Long = {
    val w = new ParquetWriter(target, schema, options)
    try {
      w.writeSliced(batches, if (inFlight >= 0) inFlight else slicesInFlight(rowGroupSizeOf(options)))
      w.close()
    } catch {
      case e: Throwable =>
        w.abort()
        throw e
    }
  }

  /** A slice of a sliced write is this many row groups' worth of rows, as
    * the engine holds them. Smaller slices spread a file over more threads
    * but repeat each column's dictionary in more, smaller row groups: at 4,
    * the 20M rows of polymarket's orderbook a `LIKE '0x1%'` keeps are 68 row
    * groups, 7% larger a file than as 6 row groups, and at 2 they are 133,
    * 15% larger, with no faster a write. */
  val SliceGroups: Long = 4L

  /** The bytes of a slice, as the engine holds them, of a write of row groups
    * of `rowGroupSize` bytes. */
  private[parquet] def sliceBytesOf(rowGroupSize: Long): Long =
    if (rowGroupSize > Long.MaxValue / SliceGroups) Long.MaxValue else SliceGroups * rowGroupSize

  /** How many slices a sliced write holds at once: one a core, as long as
    * they, their row groups and the slice filling fit in a quarter of the
    * JVM's heap, taking a slice's row groups to be as large as its rows; and
    * none, each batch encoded on the calling thread as it comes, when two
    * would not. */
  private[parquet] def slicesInFlight(rowGroupSize: Long): Int = {
    val cores = math.max(1, Runtime.getRuntime.availableProcessors)
    val slices = Runtime.getRuntime.maxMemory / 4L / sliceBytesOf(rowGroupSize)
    math.max(0L, math.min(cores.toLong, (slices - 1L) / 2L)).toInt
  }

  /** Write a sequence of partition iterators into `targetDir` as
    * `part-00000.parquet`, ... — one file per input partition that has rows,
    * each staged in parallel. Once every partition is written the parts are
    * committed, renamed to their names in partition order; a result whose
    * every partition was empty commits one header-only `part-00000.parquet`,
    * and one of no partitions commits none. If any partition fails, or a
    * rename does, every part is discarded, staged or committed, and the
    * failure is rethrown: the directory gains no part file.
    *
    * Returns the part files committed and the rows they hold.
    */
  def writePartitioned(
      targetDir: Path,
      schema: Schema,
      partitions: IndexedSeq[Iterator[ColumnarBatch]],
      options: Map[String, String] = Map.empty
  ): WrittenParts = {
    // A schema parquet cannot store fails here, before any partition runs,
    // rather than in the first partition with a row to write: an empty result
    // would otherwise succeed where any other fails.
    val _ = ParquetSchema.toMessageType(schema)
    Files.createDirectories(targetDir)
    val n = partitions.length
    if (n == 0) return WrittenParts(Vector.empty, 0L)
    // Cap concurrency for parquet: each in-flight writer holds a row-group buffer
    // (32MB) + per-column dictionary pages (≈1MB × column count). On wide schemas a
    // pool of `cores` writers blows past a modest heap before any data flushes;
    // `defaultWriteParallelism` clamps to `min(cores, heap/256MB)`. Override via
    // options("parquet_write_parallelism") when the workload knows better.
    val cap = writeParallelismOf(options).getOrElse(defaultWriteParallelism())
    val parallelism = math.max(1, math.min(n, cap))
    val writers = new Array[ParquetWriter](n)
    def partName(i: Int): String = "part-%05d.parquet".formatLocal(Locale.ROOT, i)

    def writerTask(i: Int): Callable[Long] = new Callable[Long] {
      def call(): Long = {
        val it = partitions(i)
        // Skip empty partitions: opening a writer creates a parquet
        // header + footer + atomic-renames an empty file. Filter-pushdown
        // workloads (e.g. polymarket's orderbook scan, which eliminates
        // 98% of row groups) leave most partitions empty after the upstream
        // operator drains; emitting them as zero-row part-files costs an
        // open/write/close round-trip here AND forces downstream readers
        // to open + parse each empty footer. The hasNext peek runs the
        // partition's full scan-+-filter-+-project chain to first non-zero
        // batch (or end-of-stream), so the work is the same — we just skip
        // the file IO when nothing survived.
        if (!it.hasNext) return 0L
        val w = new ParquetWriter(targetDir.resolve(partName(i)), schema, options)
        writers(i) = w
        var first = true
        while (it.hasNext) {
          w.write(it.next())
          if (first) { first = false; Faults.at(Faults.FirstBatch) }
        }
        w.finish()
      }
    }

    // Windowed submission: at most `parallelism` writers in-flight at once. We
    // keep the slots occupied by submitting the next task as soon as the
    // oldest finishes — that bounds heap (and other concurrent SQL tasks aren't
    // blocked by writer threads sitting in semaphore-wait holding FJP workers).
    val futures = new Array[Scheduler.Submitted[Long]](n)
    var submitted = 0
    var collected = 0
    var total = 0L
    var firstError: Throwable = null
    while (submitted < parallelism && submitted < n) {
      futures(submitted) = Scheduler.submit(writerTask(submitted))
      submitted += 1
    }
    while (collected < n) {
      // A partition never submitted, after another failed, has no future.
      if (futures(collected) != null) {
        try total += futures(collected).await()
        catch { case t: Throwable => if (firstError == null) firstError = t }
      }
      collected += 1
      if (submitted < n && firstError == null) {
        futures(submitted) = Scheduler.submit(writerTask(submitted))
        submitted += 1
      }
    }
    if (firstError == null) {
      try {
        // Every partition empty: a header-only placeholder, so the directory
        // reads back as the empty table rather than as no file. Cost: a few
        // hundred bytes of parquet header + footer once per all-empty job.
        if (writers.forall(_ == null)) {
          val w = new ParquetWriter(targetDir.resolve(partName(0)), schema, options)
          writers(0) = w
          val _ = w.finish()
        }
        writers.foreach(w => if (w != null) { Chaos.at(Chaos.WriterCommit); Faults.at(Faults.Commit); w.commit() })
      } catch { case t: Throwable => firstError = t }
    }
    if (firstError != null) {
      abortAll(writers)
      throw firstError
    }
    WrittenParts(writers.indices.collect { case i if writers(i) != null => partName(i) }.toVector, total)
  }

  private def abortAll(writers: Array[ParquetWriter]): Unit = {
    var i = 0
    while (i < writers.length) {
      val w = writers(i)
      if (w != null) try w.abort() catch { case _: Throwable => () }
      i += 1
    }
  }
}

/** One row group's pages, encoded from [[ColumnarBatch]]es a column at a
  * time and held in memory, compressed, until [[appendTo]] writes them to
  * the file: what parquet-mr's own record writer keeps under its record API
  * (a page store and a column store of the same properties), driven
  * straight from the vectors. Each batch writes every row of one column, then
  * the next, through the column's writer (`write(value, 0, level)`, or
  * `writeNull` for a NULL), and then ends its rows, so the column store's
  * page-size checks run as a record writer's would, a batch later at most.
  *
  * A string is written as its UTF-8 bytes in an array (`fromConstantByteArray`;
  * parquet-mr's `fromString` wraps a `ByteBuffer`, which its dictionary then
  * hashes and compares a `get` at a time), and every row of the row group
  * holding the same string as one `Binary`, kept by the string's content
  * ([[strings]]), so each distinct string is encoded once and the column's
  * dictionary, finding it by its hash, compares the very array it holds. A
  * column stops keeping them past the dictionary page's size, where
  * parquet-mr writes the rest of the column plain, with no dictionary to find.
  *
  * Has a compressor of its own: parquet-mr's are not safe to share between
  * threads. SNAPPY pages are compressed by aircompressor, written in Java
  * ([[RowGroupEncoder.SnappyPages]]), any other codec by parquet-mr's codec
  * factory. */
private[parquet] final class RowGroupEncoder(schema: Schema, messageType: MessageType, codec: CompressionCodecName) {
  private val props = ParquetWriter.Properties
  private val codecs: CodecFactory =
    if (codec == CompressionCodecName.SNAPPY) null else new CodecFactory(ParquetWriter.baseConf, props.getPageSizeThreshold)
  private val compressor: CompressionCodecFactory.BytesInputCompressor =
    if (codecs == null) new RowGroupEncoder.SnappyPages else codecs.getCompressor(codec)
  private val pages = new ColumnChunkPageWriteStore(compressor, messageType, props.getAllocator,
    props.getColumnIndexTruncateLength, props.getPageWriteChecksumEnabled)
  private val columns: ColumnWriteStore = props.newColumnWriteStore(messageType, pages, pages)
  private val ncols = schema.length
  private val names: Array[String] = Array.tabulate(ncols)(i => schema.fields(i).name)
  private val dataTypes: Array[DataType] = Array.tabulate(ncols)(i => schema.fields(i).dataType)
  private val writers: Array[ColumnWriter] = {
    val descriptors = messageType.getColumns
    Array.tabulate(ncols)(i => columns.getColumnWriter(descriptors.get(i)))
  }
  // A column's definition level for a value: 1 when it is OPTIONAL, 0 when
  // REQUIRED, which holds no NULL.
  private val levels: Array[Int] = {
    val descriptors = messageType.getColumns
    Array.tabulate(ncols)(i => descriptors.get(i).getMaxDefinitionLevel)
  }
  // Each STRING column's strings written so far, each content's one Binary,
  // and the bytes they hold: null for any other column, or once past the
  // dictionary page's size.
  private val strings: Array[java.util.HashMap[String, Binary]] =
    dataTypes.map(t => if (t == DataType.StringType) new java.util.HashMap[String, Binary]() else null)
  private val stringBytes = new Array[Long](ncols)
  private val dictionaryBytes: Long = props.getDictionaryPageSizeThreshold.toLong
  // The FIXED_LEN_BYTE_ARRAY length of each DECIMAL too wide for an INT64
  // (ParquetSchema decides the layout), and 0 for every other column.
  private val decimalLengths: Array[Int] = dataTypes.map {
    case d: DataType.DecimalType if d.precision > ParquetSchema.MaxLongDecimalDigits =>
      ParquetSchema.decimalBytes(d.precision)
    case _ => 0
  }

  /** The rows encoded. */
  var rows: Long = 0L

  def add(batch: ColumnarBatch): Unit = {
    val n = batch.numRows
    var c = 0
    while (c < ncols) { writeColumn(c, batch.column(c), n); c += 1 }
    var r = 0
    while (r < n) { columns.endRecord(); r += 1 }
    rows += n
  }

  /** Whether the pages held reach `threshold` bytes, or come within two rows
    * of it, as parquet-mr's record writer judges a row group full. */
  def reached(threshold: Long): Boolean = {
    val held = columns.getBufferedSize
    held > threshold - 2 * (held / math.max(1L, rows))
  }

  private var ready = false
  private var released = false

  /** Encode the rows' last pages and each column's dictionary page: all the
    * CPU work of the row group, which then only needs writing. */
  def seal(): Unit =
    if (!ready) {
      columns.flush()
      ready = true
    }

  /** Write the row group to `file`, sealed first if it is not yet, and let
    * go of everything it held. */
  def appendTo(file: ParquetFileWriter): Unit =
    try {
      seal()
      file.startBlock(rows)
      pages.flushToFileWriter(file)
      file.endBlock()
    } finally release()

  /** Let go of the pages and the compressors, once. */
  def release(): Unit =
    if (!released) {
      released = true
      try columns.close()
      finally {
        try pages.close()
        finally if (codecs != null) codecs.release()
      }
    }

  private def nullAt(c: Int): Unit =
    if (levels(c) == 0) throw new IllegalStateException(s"Parquet column '${names(c)}' holds no NULL, and a row of it is NULL")
    else writers(c).writeNull(0, 0)

  private def writeColumn(c: Int, v: ColumnVector, n: Int): Unit = {
    val w = writers(c)
    val level = levels(c)
    var r = 0
    // A NULL-typed column, which a spill file stores as an all-NULL BOOLEAN
    // (`Spill.positionalSchema`), is a NULL a row whatever its declared type.
    if (v.isInstanceOf[NullVectorImpl]) {
      while (r < n) { nullAt(c); r += 1 }
      return
    }
    dataTypes(c) match {
      case DataType.BooleanType =>
        val x = v.asInstanceOf[BooleanVector]; val vals = x.values; val none = x.nulls.isEmpty
        while (r < n) { if (none || !x.nulls.get(r)) w.write(vals(r), 0, level) else nullAt(c); r += 1 }
      case DataType.IntType =>
        val x = v.asInstanceOf[IntVector]; val vals = x.values; val none = x.nulls.isEmpty
        while (r < n) { if (none || !x.nulls.get(r)) w.write(vals(r), 0, level) else nullAt(c); r += 1 }
      case DataType.LongType =>
        val x = v.asInstanceOf[LongVector]; val vals = x.values; val none = x.nulls.isEmpty
        while (r < n) { if (none || !x.nulls.get(r)) w.write(vals(r), 0, level) else nullAt(c); r += 1 }
      case DataType.FloatType =>
        val x = v.asInstanceOf[FloatVector]; val vals = x.values; val none = x.nulls.isEmpty
        while (r < n) { if (none || !x.nulls.get(r)) w.write(vals(r), 0, level) else nullAt(c); r += 1 }
      case DataType.DoubleType =>
        val x = v.asInstanceOf[DoubleVector]; val vals = x.values; val none = x.nulls.isEmpty
        while (r < n) { if (none || !x.nulls.get(r)) w.write(vals(r), 0, level) else nullAt(c); r += 1 }
      case DataType.DateType =>
        val x = v.asInstanceOf[DateVector]; val vals = x.values; val none = x.nulls.isEmpty
        while (r < n) { if (none || !x.nulls.get(r)) w.write(vals(r), 0, level) else nullAt(c); r += 1 }
      case DataType.TimestampType =>
        val x = v.asInstanceOf[TimestampVector]; val vals = x.values; val none = x.nulls.isEmpty
        while (r < n) { if (none || !x.nulls.get(r)) w.write(vals(r), 0, level) else nullAt(c); r += 1 }
      case DataType.StringType =>
        val vals = v.asInstanceOf[StringVector].values
        var last: String = null
        var lastBytes: Binary = null
        while (r < n) {
          val s = vals(r)
          if (s == null) nullAt(c)
          else {
            if (s ne last) { lastBytes = binary(c, s); last = s }
            w.write(lastBytes, 0, level)
          }
          r += 1
        }
      case DataType.BinaryType =>
        val vals = v.asInstanceOf[BinaryVector].values
        while (r < n) {
          val b = vals(r)
          if (b == null) nullAt(c) else w.write(Binary.fromConstantByteArray(b), 0, level)
          r += 1
        }
      case d: DataType.DecimalType =>
        val vals = v.asInstanceOf[DecimalVector].values
        while (r < n) {
          val x = vals(r)
          if (x == null) nullAt(c)
          else {
            val unscaled = unscaledAtScale(x, d, names(c))
            if (d.precision <= ParquetSchema.MaxIntDecimalDigits) w.write(unscaled.intValue, 0, level)
            else if (d.precision <= ParquetSchema.MaxLongDecimalDigits) w.write(unscaled.longValue, 0, level)
            else w.write(Binary.fromConstantByteArray(signExtended(unscaled, decimalLengths(c))), 0, level)
          }
          r += 1
        }
      case other => throw new UnsupportedOperationException(s"Writing $other to Parquet not supported")
    }
  }

  /** `s` as column `c` writes it: the one `Binary` of its content this row
    * group, made on its first row. */
  private def binary(c: Int, s: String): Binary = {
    val kept = strings(c)
    if (kept == null) return Binary.fromConstantByteArray(s.getBytes(java.nio.charset.StandardCharsets.UTF_8))
    var b = kept.get(s)
    if (b == null) {
      b = Binary.fromConstantByteArray(s.getBytes(java.nio.charset.StandardCharsets.UTF_8))
      stringBytes(c) += b.length + 4L
      if (stringBytes(c) > dictionaryBytes) strings(c) = null else kept.put(s, b)
    }
    b
  }

  /** `v`'s unscaled value at the column's declared scale. A column does not
    * hold every value at its declared scale, and parquet stores one scale per
    * column, so a value is written there when it can be exactly (1.5 as 1.50)
    * and otherwise fails the write: rounding would store a number other than
    * the one the query produced, and a value with more digits than the
    * precision would be no DECIMAL of that type for any reader. */
  private def unscaledAtScale(v: java.math.BigDecimal, d: DataType.DecimalType, column: String): java.math.BigInteger = {
    val atScale =
      try v.setScale(d.scale)
      catch {
        case _: ArithmeticException => throw new ArithmeticException(
          s"Cannot write ${v.toPlainString} to parquet column '$column', a $d, without rounding it")
      }
    if (atScale.precision > d.precision) throw new ArithmeticException(
      s"Cannot write ${v.toPlainString} to parquet column '$column': a $d holds ${d.precision} digits")
    atScale.unscaledValue
  }

  /** `unscaled` as `length` big-endian two's-complement bytes. */
  private def signExtended(unscaled: java.math.BigInteger, length: Int): Array[Byte] = {
    val minimal = unscaled.toByteArray
    if (minimal.length == length) minimal
    else {
      val out = new Array[Byte](length)
      if (unscaled.signum < 0) java.util.Arrays.fill(out, 0, length - minimal.length, (-1).toByte)
      System.arraycopy(minimal, 0, out, length - minimal.length, minimal.length)
      out
    }
  }
}

private[parquet] object RowGroupEncoder {

  /** SNAPPY pages, compressed by aircompressor, which ships with parquet-mr.
    * parquet-mr's SNAPPY codec is snappy-java, which copies its native library
    * out of its jar to a temporary file the first time a JVM compresses,
    * deletes it as the JVM exits, and loads it, which macOS checks as it would
    * any new library: 180 ms of the first SNAPPY page every run writes. A
    * page compresses to the same bytes on every run, as a sliced write needs
    * ([[ParquetWriter.writeSliced]]). */
  final class SnappyPages extends CompressionCodecFactory.BytesInputCompressor {
    private val snappy = new io.airlift.compress.snappy.SnappyCompressor

    def compress(bytes: BytesInput): BytesInput = {
      // The page's bytes where they lie, when they lie in one array.
      val stream = bytes.toInputStream
      val n = stream.available
      val in = stream.slice(n)
      val (array, from) =
        if (in.hasArray) (in.array, in.arrayOffset + in.position)
        else { val a = new Array[Byte](n); in.duplicate.get(a); (a, 0) }
      val out = new Array[Byte](snappy.maxCompressedLength(n))
      BytesInput.from(out, 0, snappy.compress(array, from, n, out, 0, out.length))
    }

    def getCodecName: CompressionCodecName = CompressionCodecName.SNAPPY

    def release(): Unit = ()
  }
}

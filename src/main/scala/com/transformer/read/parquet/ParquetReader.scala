package com.transformer.read.parquet

import com.transformer.core._
import com.transformer.read.csv.PathGlob
import com.transformer.sql.plan.Expr

import org.apache.hadoop.conf.Configuration
import org.apache.parquet.column.ColumnDescriptor
import org.apache.parquet.column.page.PageReadStore
import org.apache.parquet.conf.PlainParquetConfiguration
import org.apache.parquet.filter2.predicate.FilterPredicate
import org.apache.parquet.filter2.statisticslevel.StatisticsFilter
import org.apache.parquet.ParquetReadOptions
import org.apache.parquet.hadoop.{CodecFactory, ParquetFileReader}
import org.apache.parquet.hadoop.metadata.{BlockMetaData, ColumnChunkMetaData, CompressionCodecName, FileMetaData,
  ParquetMetadata}
import org.apache.parquet.io.{InputFile, SeekableInputStream}
import org.apache.parquet.schema.MessageType

import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.channels.{ClosedByInterruptException, FileChannel}
import java.nio.file.{Files, Path}
import java.util.concurrent.Callable
import scala.collection.mutable
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

/** Reads a folder/glob of Parquet files as a single named view.
  *
  * Partition unit = a contiguous selection of row groups inside one file, packed
  * to ~`targetBytesPerPartition` of compressed data each. A small file with a
  * few row groups becomes one partition; a multi-GB file with 100+ row groups
  * becomes ~`fileBytes / targetBytesPerPartition` partitions. That lets a
  * single huge file saturate `cores` worker threads — the old "one partition
  * per file" rule meant a one-file glob was single-threaded regardless of how
  * many row groups were inside.
  *
  * Each partition opens its own [[ParquetFileReader]], through `java.nio`
  * ([[LocalParquetFile]]) rather than a Hadoop file system, for just the row
  * groups in its range ([[ParquetReader.openGroups]]), and reads them via
  * `readNextRowGroup()`; a file whose footer places a group where that
  * filter misses it is opened whole and its first groups skipped with
  * `skipNextRowGroup()`, a metadata pointer's advance a group.
  *
  * Decode is vectorized: parquet-mr reads each row group's pages, and
  * [[ColumnChunkReader]] decodes them a column at a time, in bulk, straight
  * into a [[ColumnarBatch]]'s typed vectors (definition levels and dictionary
  * indices a run at a time, PLAIN values a range at a time, a dictionary's
  * values converted once a chunk).
  *
  * Predicate pushdown is supported via [[withPushdownFilter]]. The supplied
  * predicate is best-effort translated to parquet's `FilterPredicate` and
  * applied against each row group's column statistics at iterator time — groups
  * whose min/max prove they can't match are skipped entirely (their column
  * data is never read). The caller is expected to keep the original filter on
  * top of the scan since stats can only PROVE non-matching groups, never PROVE
  * matching ones.
  */
final class ParquetReader private (
    files: IndexedSeq[Path],
    batchSize: Int,
    projectedNames: Option[Set[String]],
    parquetSchema_ : Schema,
    partitions: IndexedSeq[ParquetReader.PartitionMeta],
    pushdownFilter: Option[FilterPredicate],
    comparableColumns: Set[String],
    binaryAsString: Boolean,
    maxPageBytes: Long
) extends CatalogView {
  require(files.nonEmpty, "ParquetReader requires at least one file")

  /** Effective output schema. With projection, only the kept fields, in the
    * order they appear in the underlying file's schema (we never reorder —
    * callers' ColRefExpr indices only need a name → new-position lookup).
    */
  val schema: Schema = projectedNames match {
    case Some(keep) => Schema(parquetSchema_.fields.filter(f => keep.contains(f.name)))
    case None => parquetSchema_
  }

  def numPartitions: Int = partitions.length

  /** Its strings are decoded from UTF-8, which cannot encode half a
    * surrogate pair. */
  override def stringsAreText: Boolean = true

  def readPartition(p: Int): Iterator[ColumnarBatch] = {
    val m = partitions(p)
    new ParquetPartitionIterator(m.file, schema, batchSize,
      m.startRowGroup, m.endRowGroup, pushdownFilter, null, binaryAsString, m.label, m.footer, maxPageBytes)
  }

  /** Instrumented partition read — funnels per-partition decode statistics
    * into `recorder`. Behavior is identical to [[readPartition]] otherwise;
    * the only change is per-row-group / per-batch bookkeeping that bumps
    * the recorder.
    *
    * Called by [[com.transformer.sql.exec.ScanExec]] when metrics are
    * enabled and the wrapped view is a [[ParquetReader]]. */
  def readPartitionWithMetrics(p: Int, recorder: ParquetReader.MetricsRecorder): Iterator[ColumnarBatch] = {
    val m = partitions(p)
    // Record whether a predicate is pushed down for this partition's reader.
    // The check fires once per partition; the per-row-group skip counting
    // happens inside ParquetPartitionIterator's loadNextGroup.
    if (pushdownFilter.isDefined) recorder.addPredicatePushedDown(1L)
    new ParquetPartitionIterator(m.file, schema, batchSize,
      m.startRowGroup, m.endRowGroup, pushdownFilter, recorder, binaryAsString, m.label, m.footer, maxPageBytes)
  }

  /** Sum the per-partition row counts already collected from each footer. Used
    * by the SQL planner to short-circuit `SELECT COUNT(*) FROM <parquet>` —
    * we already paid for the footer reads at construction time. Unaffected by
    * projection. NB: this is the unfiltered count even when a pushdown filter
    * is set — filter-eliminated row groups still contribute their full row
    * count here, since the count is consumed by `COUNT(*)` paths that don't
    * see the filter.
    */
  override val exactRowCount: Option[Long] = {
    var sum = 0L
    var i = 0
    while (i < partitions.length) { sum += partitions(i).rowCount; i += 1 }
    Some(sum)
  }

  /** Return a reader that decodes only the named columns. Names not present in
    * the underlying schema are silently dropped (matches `MessageType.intersection`
    * semantics on the parquet side). Returns None only if no requested name
    * matches anything — in that case the caller stays on the full scan.
    *
    * Schema + per-partition footer metadata already live in this reader; the
    * projected variant reuses them so the planner can ask for narrow projections
    * under the metadata fast path without paying the open-every-file cost again.
    */
  override def withProjectedColumns(names: Seq[String]): Option[CatalogView] = {
    val available = parquetSchema_.fieldNames.toSet
    val keep = names.iterator.filter(available.contains).toSet
    if (keep.isEmpty || keep.size == parquetSchema_.length) None
    else Some(new ParquetReader(files, batchSize, Some(keep), parquetSchema_, partitions, pushdownFilter, comparableColumns,
      binaryAsString, maxPageBytes))
  }

  /** Translate `predicate` into a parquet `FilterPredicate` and attach it to a
    * new reader. Returns None when nothing in the predicate could be pushed
    * (e.g. a computed expression like `a - b > 0`). The caller keeps the
    * original [[Expr]] in its [[com.transformer.sql.exec.FilterExec]] above
    * the scan; the filter here only enables row-group skipping in the
    * iterator.
    *
    * A comparison is pushed only on a column that every file stores as the
    * engine's own values, in the engine's order
    * (`ParquetColumns.Decoding.pushesComparisons`), since parquet-mr judges it
    * against the statistics of the stored values, in the file's order: an
    * unsigned `INT32` read as a `BIGINT`, or a `FLOAT16` read as a `FLOAT`, is
    * bounded by statistics of other bits, and an unsigned 8-bit integer is
    * ordered as unsigned, which puts a negative bound above every value. */
  def withPushdownFilter(predicate: Expr): Option[CatalogView] = {
    ParquetFilterTranslator.translate(predicate, comparableColumns.contains).map { fp =>
      new ParquetReader(files, batchSize, projectedNames, parquetSchema_, partitions, Some(fp), comparableColumns,
        binaryAsString, maxPageBytes)
    }
  }
}

object ParquetReader {
  /** Per-partition decode statistics surfaced through
    * [[ParquetReader.readPartitionWithMetrics]]. The concrete implementation
    * is wired in [[com.transformer.sql.exec.ScanExec]] — the trait stays in
    * `read.parquet` so it doesn't introduce a reverse dependency on
    * `sql.exec`.
    *
    * All methods are bumped from the partition's own thread (the iterator
    * is single-threaded per partition). Implementations route bumps to a
    * `MetricsNode.counters(...).add(n)` against the operator's slot.
    *
    * Bytes accounting: we report the row group's compressed size as the IO
    * cost proxy. Decompressed size would require summing per-column page
    * metadata at read time and is not currently surfaced through parquet-mr
    * cheaply enough. */
  trait MetricsRecorder {
    def addBytesRead(n: Long): Unit
    def addRowGroupsRead(n: Long): Unit
    def addRowGroupsSkipped(n: Long): Unit
    /** Bumped once per partition iterator when the wrapped reader has a
      * pushdown filter set. Not per-row-group — the filter is set or unset
      * for the whole partition. */
    def addPredicatePushedDown(n: Long): Unit
    /** Bumped for each row group whose statistics could not judge the
      * pushed filter, which is read as one they did not rule out
      * ([[ParquetReader.pruningFailuresFail]]). */
    def addPruningFailures(n: Long): Unit
  }

  /** Whether a row group whose statistics cannot judge the pushed filter
    * fails the read: under `--config=verify` (`transformer.verify`, read once
    * a JVM, as [[BatchInvariants.enabled]] is), it does, naming the file and
    * the row group, so a test meets it. Otherwise the group is read as one
    * the statistics did not rule out, which costs only the skip, and counted
    * in the scan's `pruningFailures` (decision 3 of plans/testing/22). A
    * failure there was taken for "keep the group" and never seen: every
    * `NOT` the translator wrapped in parquet-mr's `not` failed so, and
    * pruned nothing. */
  private[parquet] val pruningFailuresFail: Boolean = BatchInvariants.enabled

  /** The Hadoop configuration parquet-mr's codecs other than SNAPPY and
    * ZSTD are made with, built once: a `new Configuration()` parses Hadoop's
    * default resources the first time it is read. */
  private lazy val baseConf: Configuration = new Configuration()

  /** A copy of [[baseConf]], which clones its properties rather than parsing
    * them again: what parquet-mr's codecs other than SNAPPY and ZSTD are made
    * with (`PageCodecs`). A read touches no Hadoop file system. */
  private[parquet] def defaultConf: Configuration = new Configuration(baseConf)

  /** `file` opened for reading, every row group of it, with read options of
    * its own: they hold a codec factory, which is not shared safely.
    *
    * A page whose header carries a CRC is checked against it as its row
    * group is read (`verifyChecksums`), so a page whose bytes changed after
    * they were written fails the read rather than decoding to whatever they
    * now say. parquet-mr and pyarrow check none by default. A file need not
    * carry them: Arrow writes none unless asked, parquet-mr one on every page.
    * Only a refusal's diagnosis reads with them unchecked. */
  private[parquet] def open(file: LocalParquetFile, verifyChecksums: Boolean = true,
      maxPageBytes: Long = DefaultMaxPageBytes): ParquetFileReader = {
    // parquet-mr's Thrift reads a list or a byte string into an array of the
    // length it gives, up to 100 MB, and a list of structs of any length:
    // the footer is walked first by a reader that holds every length to the
    // bytes left.
    ParquetFooter.check(file.path)
    new ParquetFileReader(file, readOptions(verifyChecksums, range = None, maxPageBytes))
  }

  /** `file` opened for row groups `[start, end)` of `footer`, the footer its
    * view read, and where the first of them lies among the reader's groups.
    * parquet-mr decodes the footer again, but builds its metadata only for
    * the groups whose middle byte lies in the bytes those groups span
    * (`withRange`): 5 ms of the polymarket orderbook day's 324-group footer,
    * whose whole metadata takes 10. The reader is then checked to hold just
    * those groups, in order; one a writer's offsets placed elsewhere (a
    * dictionary page at offset 0) fails the check, and the file is opened
    * whole, its first `start` groups to be skipped. */
  private[parquet] def openGroups(file: LocalParquetFile, footer: ParquetMetadata, start: Int, end: Int,
      maxPageBytes: Long): (ParquetFileReader, Int) = {
    val blocks = footer.getBlocks
    if (start < 0 || start >= end || end > blocks.size) return (open(file, maxPageBytes = maxPageBytes), start)
    val until = if (end < blocks.size) blocks.get(end).getStartingPos else file.getLength
    val reader = new ParquetFileReader(file,
      readOptions(verifyChecksums = true, range = Some((blocks.get(start).getStartingPos, until)), maxPageBytes))
    val held = reader.getRowGroups
    val same = held.size == end - start && (0 until held.size).forall { i =>
      val a = held.get(i)
      val b = blocks.get(start + i)
      a.getStartingPos == b.getStartingPos && a.getRowCount == b.getRowCount && a.getColumns.size == b.getColumns.size
    }
    if (same) (reader, 0)
    else {
      reader.close()
      (open(file, maxPageBytes = maxPageBytes), start)
    }
  }

  /** A reader's options: its pages checked against their CRCs when asked,
    * decompressed by [[PageCodecs]] within `maxPageBytes` each, and, given a
    * `range`, only the row groups whose middle byte lies in it. Built over
    * parquet-mr's plain configuration, which reads no Hadoop resource. */
  private def readOptions(verifyChecksums: Boolean, range: Option[(Long, Long)], maxPageBytes: Long): ParquetReadOptions = {
    val b = new ParquetReadOptions.Builder(new PlainParquetConfiguration())
      .usePageChecksumVerification(verifyChecksums)
      .withCodecFactory(new PageCodecs(maxPageBytes))
    range.foreach { case (from, until) => b.withRange(from, until) }
    b.build()
  }

  /** A parquet file the reader refuses, in its own words: the message names
    * the file, and the column and row group where the reader knows them, and
    * `cause` keeps what parquet-mr threw, which the message never quotes (a
    * library's exception names its classes and its code's state, and changes
    * with its version). An `IllegalArgumentException`, as every failure the
    * input caused is. */
  final class Unreadable(message: String, cause: Throwable) extends IllegalArgumentException(message, cause)

  /** A length, count, width or offset a file gives that its bytes cannot
    * hold, found by one of the reader's own checks before anything is
    * allocated or looped over for it (plans/testing/23): `guard` names the
    * check, and `what` says what the file gives. An `IOException`, as
    * parquet-mr's failures to read a file are, which the reader turns into
    * its refusal naming the file, the column and the row group, `what` in
    * its words. */
  final class Malformed(val guard: String, val what: String) extends java.io.IOException(what)

  /** The input option that sets the most bytes one page may hold
    * uncompressed ([[DefaultMaxPageBytes]]). */
  val MaxPageBytesOption: String = "maxPageBytes"

  /** The most bytes one page may hold uncompressed unless an input says
    * otherwise (`maxPageBytes`): 1 GiB, 32 times the 32 MiB row group the
    * engine's writer cuts, and a thousand times the 1 MiB pages parquet-mr,
    * pyarrow and the engine write. A page whose header gives more is refused
    * before anything is allocated for it, naming the option (decision 1 of
    * plans/testing/23): the check against a codec's own frame catches a
    * header that lies, and this catches one whose codec gives no length. */
  val DefaultMaxPageBytes: Long = 1L << 30

  /** Which decoder each ZSTD page goes to (`PageCodecs`): None, zstd-jni
    * once its library has loaded on its own thread and aircompressor until
    * then, so which one decodes a page depends on when the library finished
    * loading; or this function's answer for each page, true for zstd-jni and
    * false for aircompressor, for a test that holds the two to one reading
    * (plans/testing/25, W3). A test hook, never a setting a user gives. */
  @volatile private[transformer] var zstdDecoder: Option[() => Boolean] = None

  /** What a refusal says of a read that ran out of memory: the read of the
    * file needed more than the heap had, which, with every size the file
    * gives checked against its bytes and the ceiling first, is a heap too
    * small for what the file holds. */
  private[parquet] val NeedsMoreHeap: String =
    "reading it needs more memory than the heap has; give the JVM more heap with -Xmx"

  /** Whether `t`, or a cause of it, is the heap running out. */
  private[parquet] def outOfMemory(t: Throwable): Boolean = causes(t).exists(_.isInstanceOf[OutOfMemoryError])

  /** What a refusal of a page says about `thrown`: the reader's own check
    * that found the page malformed, in its words, or that the page does not
    * decode, its cause kept. */
  private[parquet] def pageProblem(thrown: Throwable): String =
    causes(thrown).collectFirst {
      case c: PageCodecs.PastCeiling =>
        s"a page holds ${c.claimed} bytes uncompressed, past the ${c.ceiling} bytes the input's $MaxPageBytesOption " +
          s"allows; raise $MaxPageBytesOption to read it"
      case m: Malformed => s"a page does not decode: ${m.what}"
    }.getOrElse("a page does not decode")

  /** Every column chunk of `blocks`, the row groups of the file `label`
    * of `length` bytes, within the file: parquet-mr reads a row group's
    * chunks into buffers of the sizes its footer gives before reading a byte
    * of them, so a chunk the footer says is 17 GB long had a 4.8 KB file
    * allocate that (plans/testing/23, finding 1). */
  private[parquet] def checkChunks(label: String, length: Long, blocks: java.util.List[BlockMetaData]): Unit = {
    var g = 0
    while (g < blocks.size) {
      // A row group of fewer than no rows read as none, its file left open
      // by the partition that read it, and counted below zero by COUNT(*).
      val rows = blocks.get(g).getRowCount
      if (rows < 0)
        throw new Unreadable(s"Parquet file '$label' row group $g: its footer gives it $rows rows",
          new Malformed("rows-negative", s"its footer gives it $rows rows"))
      val it = blocks.get(g).getColumns.iterator
      while (it.hasNext) {
        val c = it.next()
        val start = c.getStartingPos
        val size = c.getTotalSize
        val what =
          if (size < 0) s"its column chunk is $size bytes long"
          else if (start < 0) s"its column chunk starts at byte $start"
          else if (size > length - start) s"its column chunk of $size bytes at byte $start runs past the file's end, at byte $length"
          else null
        if (what != null)
          throw new Unreadable(s"Parquet file '$label' column '${c.getPath.toDotString}', row group $g: $what",
            new Malformed("chunk-past-file", what))
      }
      g += 1
    }
  }

  /** The page headers of the column chunks a read of `requested` reads of
    * row group `group` (`block`) of the file `label`, of `length` bytes,
    * walked in the bytes the read reads (`LocalParquetFile.Stream` hands
    * them over as it reads them, [[record]]) before parquet-mr parses them,
    * and so before it allocates what they say ([[walkPages]]). */
  private[parquet] final class PageCheck(val label: String, val group: Int, val chunks: Vector[ColumnChunkMetaData],
      val maxPageBytes: Long, val length: Long) {
    /** The bytes the read reads: each chunk's, as parquet-mr reads them. */
    val bytes: Long = chunks.iterator.map(_.getTotalSize).sum
    private val segments = mutable.ArrayBuffer.empty[(Long, ByteBuffer)]
    private var recorded = 0L

    /** The bytes `read` holds, which a read put at byte `at` of the file;
      * whether the chunks' bytes are all read now. */
    def record(at: Long, read: ByteBuffer): Boolean = {
      segments += ((at, read))
      recorded += read.remaining
      recorded >= bytes
    }

    /** Walk the chunks' pages in the bytes read, `channel`, `file`'s, reading
      * any past them (a group's last chunk read on past its end). */
    def run(channel: FileChannel, file: Path): Unit =
      walkPages(this, new CompactThrift.SegmentBytes(segments.toSeq, channel, file, length))
  }

  /** The check of the pages a read of `requested` reads of `block`. */
  private[parquet] def pageCheck(label: String, group: Int, block: BlockMetaData, requested: MessageType,
      maxPageBytes: Long, length: Long): PageCheck = {
    val paths = requested.getColumns.asScala.iterator.map(d => d.getPath.mkString(".")).toSet
    new PageCheck(label, group, block.getColumns.asScala.filter(c => paths(c.getPath.toDotString)).toVector,
      maxPageBytes, length)
  }

  /** Every page of `check`'s chunks, its header walked in `bytes`: a page's
    * header must be a page header whose byte strings its bytes hold, its
    * bytes must lie in its chunk, a page v2's levels in its bytes, and its
    * size uncompressed within `maxPageBytes`. parquet-mr's Thrift reads a
    * header's byte strings into arrays of the lengths they give before
    * reading them; and it reads the last chunk of a group past the chunk's
    * end when a page says it is longer (its `WorkaroundChunk`, for files
    * whose writer left a dictionary page's header out of the chunk's
    * length), allocating what the page's header says before reading it. So
    * that chunk's pages may run on to the file's end, as parquet-mr reads
    * them, and no further. Throws the refusal of the page, naming the file,
    * the column and the row group. */
  private[parquet] def walkPages(check: PageCheck, bytes: CompactThrift.Bytes): Unit = {
    val length = check.length
    val chunks = check.chunks
    chunks.indices.foreach { i =>
      val c = chunks(i)
      val column = c.getPath.toDotString
      def refuse(guard: String, what: String) =
        new Unreadable(s"Parquet file '${check.label}' column '$column', row group ${check.group}: a page does not decode: $what",
          new Malformed(guard, what))
      // Where the chunk's pages must end: the chunk's end, or for the group's
      // last chunk read, the file's.
      val limit = if (i == chunks.length - 1) length else math.min(length, c.getStartingPos + c.getTotalSize)
      val within = bytes.upTo(limit)
      var pos = c.getStartingPos
      var values = 0L
      val total = c.getValueCount
      while (values < total) {
        if (pos >= limit) throw refuse("page-header", s"its pages end at byte $pos, before its chunk's ${total - values} last values")
        val (header, end) =
          try CompactThrift.structAt(within, pos)
          catch { case e: CompactThrift.Malformed => throw refuse("page-header", s"its header at byte $pos is not a page header: ${e.getMessage}") }
        // Each a 32-bit field, which parquet-mr reads as one: a varint
        // past 32 bits reads there as some other number.
        def int(m: Map[Int, Any], id: Int): Long = m.get(id) match {
          case Some(v: Long) if v == v.toInt => v
          case Some(v: Long) => throw refuse("page-header", s"its header at byte $pos gives $v, past 32 bits, for field $id")
          case _ => throw refuse("page-header", s"its header at byte $pos gives no field $id")
        }
        def struct(id: Int): Option[Map[Int, Any]] = header.get(id).collect { case m: Map[Int, Any] @unchecked => m }
        val compressed = int(header, 3)
        val uncompressed = int(header, 2)
        if (compressed < 0) throw refuse("page-size-negative", s"its header at byte $pos gives $compressed bytes")
        if (compressed > limit - end)
          throw refuse("page-past-chunk", s"its page of $compressed bytes at byte $end runs past its column chunk's end, " +
            s"at byte $limit")
        if (uncompressed < 0) throw refuse("page-size-negative", s"its header at byte $pos gives $uncompressed bytes uncompressed")
        if (uncompressed > check.maxPageBytes) {
          val past = new PageCodecs.PastCeiling(uncompressed, check.maxPageBytes)
          throw new Unreadable(s"Parquet file '${check.label}' column '$column', row group ${check.group}: ${pageProblem(past)}", past)
        }
        int(header, 1) match {
          case 0 => struct(5).foreach(d => values += int(d, 1))
          case 3 => struct(8).foreach { d =>
            val levels = int(d, 5) + int(d, 6)
            if (int(d, 5) < 0 || int(d, 6) < 0 || levels > compressed)
              throw refuse("page-levels-past-page", s"its header at byte $pos gives levels of $levels bytes in a page of $compressed")
            values += int(d, 1)
          }
          case _ => ()
        }
        pos = end + compressed
      }
    }
  }

  /** A stored value that has no engine value, a timestamp past the range of
    * microseconds: a failure on the data, as a CAST that cannot read its text
    * is. */
  final class OutOfRange(message: String) extends ArithmeticException(message)

  /** Whether `e`, thrown as parquet-mr reads a file, is the library's own
    * failure on it, which the reader names in its own words: anything but the
    * reader's own refusals, a fatal error other than the heap running out,
    * and an interruption. A codec whose library is missing throws a
    * `LinkageError` (`NoClassDefFoundError`), which is the file's codec at
    * fault, not the JVM. */
  private[parquet] def libraryFailure(e: Throwable): Boolean = e match {
    case _: Unreadable | _: OutOfRange => false
    case _: LinkageError => true
    // A read that ran out of memory: refused naming the file, the column and
    // the row group, as needing more heap ([[NeedsMoreHeap]]), where it went
    // out as the JVM's own error, naming nothing.
    case _: OutOfMemoryError => true
    case _ => NonFatal(e) && !causes(e).exists {
      case _: InterruptedException | _: java.io.InterruptedIOException | _: ClosedByInterruptException => true
      case _ => false
    }
  }

  /** `t` and its causes, outermost first. */
  private[parquet] def causes(t: Throwable): Iterator[Throwable] =
    Iterator.iterate(t)(_.getCause).takeWhile(_ != null).take(20)

  private val codecsDecompressed = new java.util.concurrent.ConcurrentHashMap[CompressionCodecName, java.lang.Boolean]()

  /** Whether a page of `codec` can be decompressed on this classpath: ZSTD
    * and SNAPPY by [[PageCodecs]], any other if parquet-mr makes a
    * decompressor for it, asked once a codec. `BROTLI` and `LZO` need codec
    * classes nothing here ships, and Hadoop's `LZ4` needs the lz4 library. */
  private[parquet] def decompresses(codec: CompressionCodecName): Boolean =
    codecsDecompressed.computeIfAbsent(codec, c => java.lang.Boolean.valueOf(
      c == CompressionCodecName.UNCOMPRESSED || PageCodecs.decodes(c) || {
        val factory = new CodecFactory(defaultConf, 0)
        try { factory.getDecompressor(c); true }
        catch { case e: Throwable if NonFatal(e) || e.isInstanceOf[LinkageError] => false }
        finally factory.release()
      })).booleanValue

  /** Compressed-bytes target for one partition's worth of work. Picked to
    * balance:
    *   * enough work per task that scheduling overhead is negligible
    *     (decoding 256MB of compressed parquet is seconds, not microseconds);
    *   * few enough in-flight buffers that a `cores`-wide reader pool stays
    *     under typical heap budgets (8 × ~256MB compressed ≈ ~2GB heap);
    *   * granular enough that a multi-GB file splits into several partitions
    *     so a single big file can saturate worker threads.
    *
    * Override per-input via `options("read_partition_size_bytes")`.
    */
  val DefaultTargetBytesPerPartition: Long = 256L * 1024L * 1024L

  /** One reader partition: a half-open row-group range [startRowGroup, endRowGroup)
    * inside `file`, with the total `rowCount` pre-computed for fast COUNT(*),
    * and the file as messages name it, the path it was given by.
    *
    * Most partitions cover several row groups (packed up to
    * [[DefaultTargetBytesPerPartition]]). A file whose total compressed size
    * fits in one target becomes one partition spanning all of its row groups.
    */
  private[parquet] final case class PartitionMeta(
      file: LocalParquetFile,
      rowCount: Long,
      startRowGroup: Int,
      endRowGroup: Int,
      label: String,
      footer: ParquetMetadata = null
  )

  def fromPath(pathOrGlob: String, batchSize: Int = ColumnarBatch.DefaultCapacity): ParquetReader =
    fromPath(pathOrGlob, batchSize, DefaultTargetBytesPerPartition)

  def fromPath(pathOrGlob: String, batchSize: Int, targetBytesPerPartition: Long): ParquetReader =
    fromPath(pathOrGlob, batchSize, targetBytesPerPartition, binaryAsString = false)

  /** `binaryAsString` reads each unannotated `BINARY` column as a `STRING`
    * of its UTF-8 bytes, a value that is not UTF-8 failing the read, naming
    * its row (an input's option of the name). */
  def fromPath(
      pathOrGlob: String,
      batchSize: Int,
      targetBytesPerPartition: Long,
      binaryAsString: Boolean
  ): ParquetReader = fromPath(pathOrGlob, batchSize, targetBytesPerPartition, binaryAsString, DefaultMaxPageBytes)

  /** `maxPageBytes` is the most bytes one page may hold uncompressed (an
    * input's option of the name, [[DefaultMaxPageBytes]]). */
  def fromPath(
      pathOrGlob: String,
      batchSize: Int,
      targetBytesPerPartition: Long,
      binaryAsString: Boolean,
      maxPageBytes: Long
  ): ParquetReader = {
    val files = PathGlob.expand(pathOrGlob).toIndexedSeq
    if (files.isEmpty)
      throw new IllegalArgumentException(s"No Parquet files matched '$pathOrGlob'")
    fromFiles(files, batchSize, targetBytesPerPartition, binaryAsString, maxPageBytes)
  }

  /** A view of exactly `files`, as a task's output is read back: the part
    * files its run wrote, by name, never what else its directory holds. */
  def fromFiles(
      files: IndexedSeq[Path],
      batchSize: Int = ColumnarBatch.DefaultCapacity,
      targetBytesPerPartition: Long = DefaultTargetBytesPerPartition,
      binaryAsString: Boolean = false,
      maxPageBytes: Long = DefaultMaxPageBytes
  ): ParquetReader = {
    require(files.nonEmpty, "ParquetReader requires at least one file")
    require(maxPageBytes >= 1, s"a parquet page may hold 1 byte or more, not $maxPageBytes")
    val footers = readFooters(files, math.max(1L, targetBytesPerPartition), binaryAsString)
    new ParquetReader(files, batchSize, projectedNames = None, footers.schema, footers.partitions,
      pushdownFilter = None, footers.comparableColumns, binaryAsString, maxPageBytes)
  }

  /** What [[readFooters]] learns from every file of a view: its schema, its
    * partitions, and the names of the columns on which every file's
    * statistics can judge a comparison (`Decoding.pushesComparisons`). */
  private final case class Footers(
      schema: Schema,
      partitions: IndexedSeq[PartitionMeta],
      comparableColumns: Set[String])

  /** Open every file in parallel, decode the footer once, and chunk row groups
    * into partitions. Reused by `withProjectedColumns` so a pruned variant
    * doesn't re-open the world.
    *
    * The view's schema is the first file's. Every file is checked against it
    * here, so a glob whose files disagree fails when it is opened, naming the
    * file, rather than partway through a scan.
    */
  private def readFooters(
      files: IndexedSeq[Path],
      targetBytesPerPartition: Long,
      binaryAsString: Boolean
  ): Footers = {
    val tasks: Seq[Callable[FileFooter]] = files.map { f =>
      new Callable[FileFooter] {
        def call(): FileFooter = {
          val file = new LocalParquetFile(f)
          val reader =
            try ParquetReader.open(file)
            catch { case e: Throwable if libraryFailure(e) => throw ParquetFooter.refusal(f.toString, f, e) }
          try {
            // A file whose footer is plain text but whose columns are not
            // opens; reading a column of it would fail on its first page.
            if (reader.getFooter.getFileMetaData.getEncryptionType != FileMetaData.EncryptionType.UNENCRYPTED)
              throw new Unreadable(s"Parquet file '$f' ${ParquetFooter.Encrypted}", null)
            val blocks = reader.getRowGroups
            checkChunks(f.toString, file.getLength, blocks)
            val codecs = blocks.asScala.iterator.flatMap(_.getColumns.asScala.map(c => c.getPath.toDotString -> c.getCodec))
              .toVector.distinct
            // Each partition judges its row groups by this footer's
            // statistics and opens the file for just its own groups
            // (`openGroups`).
            val footer = reader.getFooter
            FileFooter(footer.getFileMetaData.getSchema,
              packRowGroups(file, f.toString, blocks, targetBytesPerPartition).map(_.copy(footer = footer)), codecs)
          } finally reader.close()
        }
      }
    }
    val results = Scheduler.submitAndAwaitAll(tasks)
    val footers = files.map(_.toString).zip(results.map(_.schema))
    val schema = ParquetColumns.viewSchema(footers, binaryAsString)
    val decodings = footers.map { case (label, mt) => ParquetColumns.resolve(schema, mt, label, binaryAsString).decodings }
    // A codec this classpath cannot decompress fails the view when it opens,
    // naming the column, rather than its first page partway through a scan.
    val viewColumns = schema.fieldNames.toSet
    footers.zip(results).foreach { case ((label, _), r) =>
      r.codecs.find { case (column, codec) => viewColumns(column) && !decompresses(codec) }.foreach {
        case (column, codec) => throw new Unreadable(
          s"Parquet file '$label' column '$column' is compressed with $codec, which transformer cannot decompress", null)
      }
    }
    val comparable = schema.fields.indices.collect {
      case i if decodings.forall(_(i).pushesComparisons) => schema.fields(i).name
    }.toSet
    Footers(schema, results.flatMap(_.partitions).toIndexedSeq, comparable)
  }

  /** What one file's footer gives: its schema, its partitions, and the codec
    * of each of its columns (by dotted path; a column in several codecs, one
    * row group to the next, is listed once each). */
  private final case class FileFooter(
      schema: MessageType,
      partitions: IndexedSeq[PartitionMeta],
      codecs: Vector[(String, CompressionCodecName)])

  /** Greedily pack contiguous row groups into partitions of close to `target`
    * bytes each. A row group that is by itself larger than `target` becomes
    * its own partition (we never split a row group across partitions —
    * there's no public API to read part of one).
    *
    * Every group lands in exactly one partition, whatever bytes its footer
    * gives it: a group counts as the larger of its `total_byte_size` and its
    * column chunks' compressed bytes, and as one byte at least, and the last
    * partition closes whenever it holds a group. Packed by `total_byte_size`
    * alone, with a partition emitted only when its bytes were above 0, a file
    * whose writer left that field 0 read as empty (parquet-testing's
    * `nation.dict-malformed.parquet`, 25 rows read as none, `COUNT(*)` 0), and a
    * zero-byte group after a full partition was dropped the same way.
    */
  private[parquet] def packRowGroups(
      file: LocalParquetFile,
      label: String,
      blocks: java.util.List[BlockMetaData],
      target: Long
  ): IndexedSeq[PartitionMeta] = {
    val n = blocks.size
    val out = mutable.ArrayBuffer.empty[PartitionMeta]
    var startGroup = 0
    var accBytes = 0L
    var accRows = 0L
    var i = 0
    while (i < n) {
      val b = blocks.get(i)
      val groupBytes = math.max(math.max(b.getTotalByteSize, b.getCompressedSize), 1L)
      // If adding this group would push us past target AND we already have at
      // least one group in the partition, close out the current partition first.
      if (i > startGroup && accBytes + groupBytes > target) {
        out += PartitionMeta(file, accRows, startGroup, i, label)
        startGroup = i
        accBytes = 0L
        accRows = 0L
      }
      accBytes += groupBytes
      accRows += b.getRowCount
      i += 1
    }
    if (startGroup < n) out += PartitionMeta(file, accRows, startGroup, n, label)
    out.toIndexedSeq
  }
}

/** Iterator that reads a half-open row-group range `[startRowGroup, endRowGroup)`
  * from one parquet file as batches of `batchSize`.
  *
  * Uses the low-level [[ParquetFileReader]], opened for just its range of row
  * groups (or the whole file, the groups before its range skipped by
  * `skipNextRowGroup`, which reads no column data), rather than parquet-mr's
  * row-at-a-time reader.
  *
  * Decode is column-at-a-time. For each loaded row group we open one
  * [[ColumnChunkReader]] per output column over its chunk's pages, then per
  * `next()` each decodes up to `batchSize` rows in bulk into the matching
  * vector of a fresh [[ColumnarBatch]].
  *
  * `schema` is the view's (all of the first file's columns, or the projected
  * subset). Its columns are found in this file by name and decoded as this
  * file declares them, and only those column chunks are fetched: the request
  * goes to parquet-mr through `setRequestedSchema`, built from this file's own
  * column types, since parquet-mr decodes a chunk as whatever type the request
  * names.
  *
  * If `pushdownFilter` is set, each candidate row group's column statistics
  * are checked against the filter before opening it; groups proven not to
  * match are skipped without reading their column data.
  *
  * The file is open from construction until its last row group is read or
  * [[close]] is called, whichever comes first ([[Closing]]).
  */
final class ParquetPartitionIterator(
    file: LocalParquetFile,
    schema: Schema,
    batchSize: Int,
    startRowGroup: Int = 0,
    endRowGroup: Int = Int.MaxValue,
    pushdownFilter: Option[FilterPredicate] = None,
    metricsRecorder: ParquetReader.MetricsRecorder = null,
    binaryAsString: Boolean = false,
    label: String = null,
    footer: ParquetMetadata = null,
    maxPageBytes: Long = ParquetReader.DefaultMaxPageBytes
) extends Iterator[ColumnarBatch] with AutoCloseable {

  // The file as messages name it: the path its view was given, else its own.
  private val fileLabel: String = if (label != null) label else file.path.toString

  // The file as this iterator's reader reads it, its own: a row group's
  // page headers are walked in the bytes its reader reads (`PageCheck`),
  // which a file shared by a view's partitions cannot carry.
  private val own: LocalParquetFile = new LocalParquetFile(file.path)

  // The file, open from the first row group read to the last. Over the view's
  // footer it opens for just this partition's row groups (`openGroups`), and
  // only at the first group the pushdown filter does not rule out, so a
  // partition whose every group the statistics rule out never opens it: the
  // polymarket job's scan of 21 orderbook days, 20 of them ruled out, opened
  // some 360 partitions for nothing, each decoding its day's footer again.
  // Without the view's footer it opens here, for the whole file.
  private var reader: ParquetFileReader = _
  // The row group, by its place in the file, the reader reads or skips next.
  private var readerAt: Int = 0

  /** Open the file for this partition's groups and request its columns,
    * the reader then at `startRowGroup`. */
  private def openReader(): Unit = {
    val (r, skip) =
      try if (footer != null) ParquetReader.openGroups(own, footer, startRowGroup, endRowGroup, maxPageBytes)
        else (ParquetReader.open(own, maxPageBytes = maxPageBytes), startRowGroup)
      catch {
        case e: Throwable if ParquetReader.libraryFailure(e) => throw ParquetFooter.refusal(fileLabel, file.path, e)
      }
    reader = r
    LeakAudit.opened(this, s"the parquet file '$fileLabel'")
    // `setRequestedSchema` must come before any read/skip: it tells parquet-mr
    // which column chunks to fetch. A reader of the whole file then skips to
    // `startRowGroup`, a metadata pointer's advance a group, no data read.
    try {
      reader.setRequestedSchema(columns.requested)
      var i = 0
      while (i < skip) { reader.skipNextRowGroup(); i += 1 }
      readerAt = startRowGroup
    } catch {
      case e: Throwable =>
        closeQuietly()
        if (!ParquetReader.libraryFailure(e)) throw e
        throw groupUnreadable(startRowGroup, e)
    }
  }

  /** The refusal of row group `group`, whose opening failed with `thrown`. */
  private def groupUnreadable(group: Int, thrown: Throwable): ParquetReader.Unreadable =
    new ParquetReader.Unreadable(s"Parquet file '$fileLabel' row group $group " +
      (if (ParquetReader.outOfMemory(thrown)) s"cannot be read: ${ParquetReader.NeedsMoreHeap}" else "cannot be read"), thrown)

  if (footer == null) {
    val r =
      try ParquetReader.open(own, maxPageBytes = maxPageBytes)
      catch {
        case e: Throwable if ParquetReader.libraryFailure(e) => throw ParquetFooter.refusal(fileLabel, file.path, e)
      }
    reader = r
    LeakAudit.opened(this, s"the parquet file '$fileLabel'")
    try ParquetReader.checkChunks(fileLabel, own.getLength, r.getRowGroups)
    catch { case e: Throwable => closeQuietly(); throw e }
  }
  private val columns: ParquetColumns.FileColumns =
    try ParquetColumns.resolve(schema, (if (footer != null) footer else reader.getFooter).getFileMetaData.getSchema,
      fileLabel, binaryAsString)
    catch { case e: Throwable => closeQuietly(); throw e }
  if (footer == null) {
    try {
      reader.setRequestedSchema(columns.requested)
      var i = 0
      while (i < startRowGroup) { reader.skipNextRowGroup(); i += 1 }
      readerAt = startRowGroup
    } catch {
      case e: Throwable =>
        closeQuietly()
        if (!ParquetReader.libraryFailure(e)) throw e
        throw groupUnreadable(startRowGroup, e)
    }
  }

  // Every row group of the file, for the stats-level pushdown check and the
  // rows before each, indexed by a group's place in the file: the view's
  // footer's, since a reader over it holds only this partition's groups.
  private val allBlocks: java.util.List[BlockMetaData] = if (footer != null) footer.getBlocks else reader.getRowGroups

  // Column descriptors of the requested columns, indexed in the same order as
  // the output ColumnarBatch's vectors.
  private val columnDescriptors: Array[ColumnDescriptor] = {
    val mc = columns.requested.getColumns
    Array.tabulate(mc.size)(i => mc.get(i))
  }
  private val decodings: Array[ParquetColumns.Decoding] = columns.decodings
  // Strict UTF-8, for a binaryAsString column; one an iterator, which one
  // thread at a time reads.
  private lazy val utf8: java.nio.charset.CharsetDecoder = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
  private val strictUtf8: () => java.nio.charset.CharsetDecoder = () => utf8

  private val groupsToProcess: Int = math.max(0, endRowGroup - startRowGroup)
  private var groupsAdvanced: Int = 0
  // Column chunk readers + remaining row count for the row group currently
  // being decoded. Reset whenever we advance to a new row group.
  private var chunks: Array[ColumnChunkReader] = _
  private var currentRowsRemaining: Long = 0L
  // The row group being read, by its place in the file, for a refusal, and
  // its rows.
  private var currentGroup: Int = startRowGroup
  private var currentGroupRows: Long = 0L
  private var closed: Boolean = false

  private def closeQuietly(): Unit = {
    if (!closed) {
      closed = true
      if (reader != null) {
        try reader.close() catch { case _: Throwable => () }
        LeakAudit.closed(this)
      }
      // The row group being read is let go with the file.
      chunks = null
      currentRowsRemaining = 0L
    }
  }

  /** Close the file, whether or not every row group was read. */
  def close(): Unit = closeQuietly()

  /** Load the next row group's [[PageReadStore]] and prime per-column
    * readers, transparently skipping any row groups whose statistics prove
    * the pushdown filter excludes them. Returns false when our assigned
    * physical range is exhausted.
    */
  private def loadNextGroup(): Boolean = {
    while (true) {
      if (closed || groupsAdvanced >= groupsToProcess) {
        closeQuietly()
        return false
      }
      val absoluteIdx = startRowGroup + groupsAdvanced
      groupsAdvanced += 1
      val canDrop = pushdownFilter.exists { fp =>
        val block = allBlocks.get(absoluteIdx)
        val cols = block.getColumns.asInstanceOf[java.util.List[ColumnChunkMetaData]]
        try StatisticsFilter.canDrop(fp, cols)
        catch {
          case e: Throwable if NonFatal(e) =>
            if (ParquetReader.pruningFailuresFail) {
              closeQuietly()
              throw new IllegalStateException(
                s"Parquet file '$fileLabel' row group $absoluteIdx: its statistics could not judge the pushed filter $fp", e)
            }
            if (metricsRecorder != null) metricsRecorder.addPruningFailures(1L)
            false
        }
      }
      if (canDrop) {
        // Skip this group's column data without decoding: a reader not open
        // yet skips it as it opens.
        if (reader != null) {
          try reader.skipNextRowGroup() catch { case _: Throwable => () }
          readerAt += 1
        }
        if (metricsRecorder != null) metricsRecorder.addRowGroupsSkipped(1L)
      } else {
        currentGroup = absoluteIdx
        if (reader == null) openReader()
        while (readerAt < absoluteIdx) {
          try reader.skipNextRowGroup() catch { case _: Throwable => () }
          readerAt += 1
        }
        // The group's page headers are walked in the bytes the read reads,
        // before parquet-mr parses them and allocates what they say; a read
        // that did not go through the stream as it reads a group is walked
        // in the file after.
        own.pending = ParquetReader.pageCheck(fileLabel, absoluteIdx, allBlocks.get(absoluteIdx), columns.requested,
          maxPageBytes, own.getLength)
        val pages: PageReadStore =
          try {
            val p = reader.readNextRowGroup()
            val unwalked = own.pending
            own.pending = null
            if (unwalked != null && p != null) own.walk(unwalked)
            p
          }
          catch { case e: Throwable if ParquetReader.libraryFailure(e) => own.pending = null; throw groupRefusal(absoluteIdx, e) }
          finally own.pending = null
        readerAt += 1
        if (pages == null) {
          closeQuietly()
          return false
        }
        // Opening a column's chunk reads its dictionary page.
        chunks = Array.tabulate(columnDescriptors.length) { c =>
          try new ColumnChunkReader(pages.getPageReader(columnDescriptors(c)), columnDescriptors(c), decodings(c),
            fileLabel, schema.fields(c).name, strictUtf8)
          catch { case e: Throwable if ParquetReader.libraryFailure(e) => throw columnRefusal(c, absoluteIdx, e) }
        }
        currentRowsRemaining = pages.getRowCount
        currentGroupRows = pages.getRowCount
        if (metricsRecorder != null) {
          metricsRecorder.addRowGroupsRead(1L)
          // Compressed bytes for the row group from the footer — cheap and
          // attributable. Total decompressed size would require summing per-
          // column page sizes which is expensive; the compressed total is
          // the practical IO-cost proxy.
          val block = allBlocks.get(absoluteIdx)
          metricsRecorder.addBytesRead(block.getCompressedSize)
        }
        return true
      }
    }
    false
  }

  /** A read that fails, on a row group or a value the file cannot give,
    * closes the file: nothing reads it after. */
  override def hasNext: Boolean =
    try {
      while (currentRowsRemaining == 0L && !closed) {
        if (!loadNextGroup()) return false
      }
      // A partition with no more rows lets its file go, however it ends.
      val more = currentRowsRemaining > 0L
      if (!more) closeQuietly()
      more
    } catch { case e: Throwable => closeQuietly(); throw e }

  /** The first row of the file in the batch being decoded, counted from 0,
    * for a refusal that names a value's row. */
  private var batchFirstRow: Long = 0L

  /** The rows of the file before each row group. */
  private lazy val groupFirstRow: Array[Long] =
    allBlocks.asScala.iterator.map(_.getRowCount).scanLeft(0L)(_ + _).toArray

  override def next(): ColumnarBatch = {
    if (!hasNext) throw new NoSuchElementException
    val rowsThisBatch = math.min(batchSize.toLong, currentRowsRemaining).toInt
    batchFirstRow = groupFirstRow(currentGroup) + (currentGroupRows - currentRowsRemaining)
    val out = new ColumnarBatch(schema, rowsThisBatch)
    val ncols = schema.length
    var c = 0
    try while (c < ncols) {
      try chunks(c).read(out.column(c), 0, rowsThisBatch, batchFirstRow)
      catch { case e: Throwable if ParquetReader.libraryFailure(e) => throw columnRefusal(c, currentGroup, e) }
      c += 1
    } catch { case e: Throwable => closeQuietly(); throw e }
    out.setNumRows(rowsThisBatch)
    currentRowsRemaining -= rowsThisBatch.toLong
    out
  }

  /** The refusal for column `c` of row group `group`, a page of which
    * failed to decode with `thrown`: what the reader's check found wrong, in
    * its words ([[ParquetReader.pageProblem]]), or that the read needed more
    * heap. Closes the file. */
  private def columnRefusal(c: Int, group: Int, thrown: Throwable): ParquetReader.Unreadable = {
    closeQuietly()
    val what = if (ParquetReader.outOfMemory(thrown)) ParquetReader.NeedsMoreHeap else ParquetReader.pageProblem(thrown)
    new ParquetReader.Unreadable(s"Parquet file '$fileLabel' column '${schema.fields(c).name}', row group $group: $what", thrown)
  }

  /** The refusal for row group `group`, whose column chunks parquet-mr failed
    * to read with `thrown`: it reads every chunk with its pages' headers
    * together, checking each page's CRC, so the column at fault is found by
    * reading each alone, and a column that reads alone with the checks left
    * off has a page whose bytes are not the ones its CRC was taken of.
    * Closes the file. */
  private def groupRefusal(group: Int, thrown: Throwable): ParquetReader.Unreadable = {
    closeQuietly()
    // A read that ran out of heap would run out again read a column at a time.
    if (ParquetReader.outOfMemory(thrown)) return groupUnreadable(group, thrown)
    columnDescriptors.indices.find(c => !readsAlone(c, group, verifyChecksums = true)) match {
      case Some(c) =>
        val what =
          if (readsAlone(c, group, verifyChecksums = false)) "a page does not match its checksum, so its bytes are not the ones written"
          else ParquetReader.pageProblem(thrown)
        new ParquetReader.Unreadable(s"Parquet file '$fileLabel' column '${schema.fields(c).name}', row group $group: $what", thrown)
      case None => groupUnreadable(group, thrown)
    }
  }

  /** Whether column `c`'s chunk of row group `group`, its pages' headers
    * included, reads when it is the only column read. */
  private def readsAlone(c: Int, group: Int, verifyChecksums: Boolean): Boolean = {
    val alone =
      try ParquetReader.open(file, verifyChecksums, maxPageBytes)
      catch { case e: Throwable if ParquetReader.libraryFailure(e) => return false }
    try {
      alone.setRequestedSchema(new MessageType(columns.requested.getName, columns.requested.getType(c)))
      var i = 0
      while (i < group) { alone.skipNextRowGroup(); i += 1 }
      alone.readNextRowGroup()
      true
    } catch { case e: Throwable if ParquetReader.libraryFailure(e) => false }
    finally alone.close()
  }
}

object ParquetPartitionIterator {
  // Added to a negative INT64's value, its value read as unsigned.
  private[parquet] val TwoTo64: java.math.BigInteger = java.math.BigInteger.ONE.shiftLeft(64)

  // The TIMESTAMP(MILLIS) values that have a microsecond value: times 1000,
  // anything past these overflows a long.
  private[parquet] val MaxMillis: Long = Long.MaxValue / 1000L
  private[parquet] val MinMillis: Long = Long.MinValue / 1000L

  // Parquet's INT96 timestamp encoding: 8 bytes nanos-of-day (little-endian)
  // followed by 4 bytes julian day. Convert to micros since epoch the same
  // way Spark / Hive / DuckDB do.
  private val JulianEpochOffsetDays: Long = 2440588L  // 1970-01-01 in julian-day
  private val MicrosPerDay: Long = 86400000000L
  private val NanosPerMicro: Long = 1000L

  private[parquet] def int96ToMicros(b: Array[Byte]): Long = {
    require(b.length == 12, s"INT96 must be 12 bytes, got ${b.length}")
    val nanos =
      (b(0) & 0xffL) |
      ((b(1) & 0xffL) << 8) |
      ((b(2) & 0xffL) << 16) |
      ((b(3) & 0xffL) << 24) |
      ((b(4) & 0xffL) << 32) |
      ((b(5) & 0xffL) << 40) |
      ((b(6) & 0xffL) << 48) |
      ((b(7) & 0xffL) << 56)
    val julianDay =
      (b(8) & 0xff) |
      ((b(9) & 0xff) << 8) |
      ((b(10) & 0xff) << 16) |
      ((b(11) & 0xff) << 24)
    // A day this far from 1970 has no microsecond a long counts, which the
    // product wrapped round to another instant (plans/robustness/25).
    try Math.addExact(Math.multiplyExact(julianDay.toLong - JulianEpochOffsetDays, MicrosPerDay), nanos / NanosPerMicro)
    catch {
      case _: ArithmeticException =>
        throw new ArithmeticException(s"INT96 timestamp of Julian day $julianDay and $nanos nanoseconds")
    }
  }
}

/** A local parquet file, read through `java.nio`, for parquet-mr to read
  * from without a Hadoop file system: Hadoop's `FileSystem.get` makes every
  * file system on the classpath (`ViewFileSystem`'s logging the user in
  * through JAAS among them) and parses its XML configuration, 0.12 s before
  * the first footer of every query was read. A stream reads its channel at a
  * position of its own. */
private[parquet] final class LocalParquetFile(val path: Path) extends InputFile {
  private lazy val size: Long = Files.size(path)

  def getLength: Long = size

  def newStream(): SeekableInputStream = new LocalParquetFile.Stream(IoDoor.openRead(path), path, this)

  /** The page check the next row group read through this file's stream
    * runs on the bytes it reads ([[ParquetReader.PageCheck]]), set by the
    * one iterator that reads through it. */
  private[parquet] var pending: ParquetReader.PageCheck = null

  /** Walk `check`'s pages in the file itself. */
  private[parquet] def walk(check: ParquetReader.PageCheck): Unit = {
    val channel = IoDoor.openRead(path)
    try check.run(channel, path) finally channel.close()
  }

  override def toString: String = path.toString
}

private[parquet] object LocalParquetFile {

  private final class Stream(channel: FileChannel, path: Path, file: LocalParquetFile) extends SeekableInputStream {
    private var pos: Long = 0L

    def getPos: Long = pos

    def seek(newPos: Long): Unit = pos = newPos

    /** `channel.read(buf, at)`, a failure said as the door says one. */
    private def readAt(buf: ByteBuffer, at: Long): Int =
      try channel.read(buf, at) catch { case e: java.io.IOException => throw IoDoor.failed(IoDoor.Op.Read, path, e) }

    override def read(): Int = {
      val one = ByteBuffer.allocate(1)
      if (readAt(one, pos) <= 0) -1
      else {
        pos += 1
        one.get(0) & 0xff
      }
    }

    override def read(b: Array[Byte], off: Int, len: Int): Int =
      if (len == 0) 0 else read(ByteBuffer.wrap(b, off, len))

    def read(buf: ByteBuffer): Int = {
      val n = readAt(buf, pos)
      if (n > 0) pos += n
      n
    }

    def readFully(bytes: Array[Byte]): Unit = readFully(ByteBuffer.wrap(bytes))

    def readFully(bytes: Array[Byte], start: Int, len: Int): Unit = readFully(ByteBuffer.wrap(bytes, start, len))

    def readFully(buf: ByteBuffer): Unit = {
      val at = pos
      val from = buf.position
      while (buf.hasRemaining) {
        val n = readAt(buf, pos)
        if (n < 0) throw new EOFException(s"$path ends at byte $pos, ${buf.remaining} bytes before what was asked of it")
        pos += n
      }
      // A row group's chunks, read a buffer at a time: once they are all
      // read, their pages are walked before parquet-mr parses one.
      val check = file.pending
      if (check != null) {
        val read = buf.duplicate
        read.position(from)
        read.limit(buf.position)
        if (check.record(at, read)) {
          file.pending = null
          check.run(channel, path)
        }
      }
    }

    override def skip(n: Long): Long = {
      val skipped = math.max(0L, math.min(n, channel.size - pos))
      pos += skipped
      skipped
    }

    override def available(): Int = math.min(Int.MaxValue.toLong, math.max(0L, channel.size - pos)).toInt

    override def close(): Unit = channel.close()
  }
}

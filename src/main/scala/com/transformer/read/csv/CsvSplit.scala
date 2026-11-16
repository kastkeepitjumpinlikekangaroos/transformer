package com.transformer.read.csv

import com.transformer.core.{IoDoor, Metamorphic, Scheduler}

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.{Files, Path}
import java.util.concurrent.Callable

/** A CSV file cut into byte ranges of whole rows, each a partition read on a
  * thread of its own.
  *
  * Where a row starts depends on everything before it: a line break inside a
  * quoted field ends no row, and a quote inside an unquoted field opens none
  * (`a"b` is three characters). So the file is cut into chunks of about
  * `target` bytes, and each chunk is scanned on its own, in parallel, from
  * each of the states the parser can be in where the chunk begins: at the
  * start of a row, of a field, inside an unquoted field (or after a closing
  * quote, which moves alike), inside a quoted one, just after a quote or an
  * escape inside one, or just after the carriage return that ended a row. A
  * scan notes where it first finds a row starting and the state it ends the
  * chunk in, skipping the bytes that cannot move it: outside quotes all but a
  * quote and a line break, inside them all but a quote and the escape. Two
  * scans in the same state at the same place go on alike, so they merge, and
  * a chunk costs about one pass. Then, in file order, the state the first
  * chunk starts in (a row's start) gives the state the next one starts in,
  * and each chunk's rows start at the first row start its true state found;
  * a chunk where no row starts holds none.
  *
  * The scan is the transitions of [[CsvRowParser]] and [[CsvByteParser]]
  * over bytes, which holds for a charset in which every byte of a multi-byte
  * character is past ASCII and every separator is ASCII, as in UTF-8; the
  * reader cuts no other file ([[CsvReader]]).
  */
private[csv] object CsvSplit {

  /** One partition of `file`: the rows that start in `[from, until)`.
    * `first` is the range at the file's start, which holds its byte-order
    * mark and its header, if any. */
  final case class Range(file: Path, from: Long, until: Long, first: Boolean)

  // The parser's states, as far as where a row starts goes. After a closing
  // quote a field moves exactly as an unquoted one does, so the two are one.
  private final val RowStart = 0
  private final val FieldStart = 1
  private final val Unquoted = 2
  private final val Quoted = 3
  private final val QuoteInQuoted = 4
  private final val EscapeInQuoted = 5
  private final val AfterCr = 6
  private final val States = 7

  /** The bytes of a chunk a scan reads at a time: the first block small, 4
    * KB, so the scans from every state merge early, each next one twice the
    * last, up to the block's cap, 1 MB, or a draw from 1 byte to it under
    * `transformer.metamorphic` (`Metamorphic`). */
  val FirstBlockBytes: Int = 1 << 12
  val BlockBytes: Int = Metamorphic.int("csv_block_bytes", 1 << 20, 1, 1 << 20)

  /** `file`, of `size` bytes, as ranges of about `target` bytes each: one
    * range when it is no larger. A scan reads at most `blockBytes` at a time
    * ([[BlockBytes]] but in this module's tests, which give it a byte or a
    * few), its first block at most [[FirstBlockBytes]]. */
  def ranges(file: Path, size: Long, options: CsvOptions, target: Long,
      blockBytes: Int = BlockBytes): IndexedSeq[Range] = {
    require(target >= 1, s"a CSV range is 1 byte or more, not $target")
    require(blockBytes >= 1, s"a CSV scan reads 1 byte or more at a time, not $blockBytes")
    val whole = IndexedSeq(Range(file, 0L, size, first = true))
    if (size <= target) return whole
    val head = firstBytes(file, 3)
    // A gzipped file is one range, which its reader refuses as it opens.
    if (gzipped(head, head.length)) return whole
    // The rows start after a byte-order mark, which is no text: the chunks
    // are cut from there, and the first range starts at the file's start,
    // whose parser skips it.
    val dataStart = if (head.length == 3 && head(0) == 0xef.toByte && head(1) == 0xbb.toByte && head(2) == 0xbf.toByte) 3L
      else 0L
    val n = ((size - dataStart + target - 1) / target).toInt
    if (n <= 1) return whole
    val bounds = Array.tabulate(n + 1)(k => math.min(size, dataStart + k.toLong * target))
    val scans = Scheduler.submitAndAwaitAll((0 until n).map { k =>
      new Callable[Chunk] { def call(): Chunk = scan(file, bounds(k), bounds(k + 1), options, blockBytes) }
    })
    // In file order: the state each chunk starts in, and the first row it
    // holds.
    val starts = Array.fill(n)(-1L)
    var state = RowStart
    var k = 0
    while (k < n) {
      val c = scans(k)
      starts(k) = c.firstRow(state)
      state = c.endState(state)
      k += 1
    }
    val out = IndexedSeq.newBuilder[Range]
    k = 0
    while (k < n) {
      if (starts(k) >= 0) {
        var next = k + 1
        while (next < n && starts(next) < 0) next += 1
        val until = if (next < n) starts(next) else size
        out += Range(file, if (k == 0) 0L else starts(k), until, first = k == 0)
      }
      k += 1
    }
    out.result()
  }

  /** What a scan of one chunk found from each state it could begin in: the
    * state it ends in, and where its first row starts (-1 for none). */
  private final class Chunk(val endState: Array[Int], val firstRow: Array[Long])

  /** Scan `[from, until)` of `file` from every state at once, `blockBytes` at
    * a time at most. */
  private def scan(file: Path, from: Long, until: Long, options: CsvOptions, blockBytes: Int): Chunk = {
    val m = new Machine(options)
    val state = Array.tabulate(States)(identity)
    val firstRow = Array.fill(States)(-1L)
    // The scan a state's follows, once it has merged into another: its own
    // index until then.
    val leader = Array.tabulate(States)(identity)
    firstRow(RowStart) = from
    val channel = IoDoor.openRead(file)
    try {
      val buf = new Array[Byte](blockBytes)
      var at = from
      var block = math.min(FirstBlockBytes, blockBytes)
      while (at < until) {
        val len = math.min(block.toLong, until - at).toInt
        block = math.min(blockBytes.toLong, block * 2L).toInt
        val _ = readFully(channel, file, buf, at, len)
        var s = 0
        while (s < States) {
          if (leader(s) == s) state(s) = m.advance(buf, len, state(s), at, firstRow, s)
          s += 1
        }
        // Two scans in one state at one place go on alike, so the later
        // follows the earlier: to the end of the chunk, and, when neither
        // has found a row yet, to the first row the earlier finds.
        s = 1
        while (s < States) {
          if (leader(s) == s) {
            var t = 0
            while (t < s && !(leader(t) == t && state(t) == state(s) && (firstRow(t) >= 0) == (firstRow(s) >= 0)))
              t += 1
            if (t < s) leader(s) = t
          }
          s += 1
        }
        at += len
      }
      val endState = Array.tabulate(States)(s => state(root(leader, s)))
      // A scan that merged before it found a row has the first row the scan
      // it followed found: the first scan along its chain that found one
      // itself, which may have merged again, after finding it.
      val first = Array.tabulate(States) { s =>
        var r = s
        while (firstRow(r) < 0 && leader(r) != r) r = leader(r)
        firstRow(r)
      }
      new Chunk(endState, first)
    } finally channel.close()
  }

  private def root(leader: Array[Int], s: Int): Int = {
    var r = s
    while (leader(r) != r) r = leader(r)
    r
  }

  /** The parser's moves over a chunk's bytes, as far as where rows start. */
  private final class Machine(options: CsvOptions) {
    private val delim = options.delimiter.toByte
    private val quote = options.quote.toByte
    private val esc = options.escape.toByte
    private val distinctEscape = options.escape != options.quote

    /** The state after the `len` bytes of `buf`, the chunk's bytes from file
      * offset `at`, from state `from`, noting in `firstRow(s)` where scan `s`
      * first finds a row starting. Outside quotes only a quote or a line
      * break can move it (a quote opens a field only at a field's start,
      * which the byte before it says), and inside them only a quote or the
      * escape, so it skips to the next of those. */
    def advance(buf: Array[Byte], len: Int, from: Int, at: Long, firstRow: Array[Long], s: Int): Int = {
      var st = from
      var i = 0
      while (i < len) {
        if (st == Quoted) {
          while (i < len && { val b = buf(i); b != quote && b != esc }) i += 1
        } else if (st == Unquoted || st == FieldStart || st == RowStart) {
          var j = i
          while (j < len && { val b = buf(j); b != quote && b != '\r' && b != '\n' }) j += 1
          // Past text the field is unquoted, and just past a delimiter a
          // field starts.
          if (j > i) st = if (buf(j - 1) == delim) FieldStart else Unquoted
          i = j
        }
        if (i < len) {
          val b = buf(i)
          if (st == AfterCr) {
            if (b == '\n') st = RowStart
            else {
              // The row the carriage return ended starts here.
              if (firstRow(s) < 0) firstRow(s) = at + i
              st = step(RowStart, b)
            }
          } else st = step(st, b)
          if (st == RowStart && firstRow(s) < 0) firstRow(s) = at + i + 1
          i += 1
        }
      }
      st
    }

    /** The state after `b` in state `st` (any but [[AfterCr]]), as the parser
      * moves: a row ends at a line break outside quotes, a quote opens a
      * quoted field only at a field's start, a doubled quote is one quote, an
      * escape other than the quote takes the byte after it, and anything
      * after a closing quote joins the field until the delimiter or the
      * line's end, as in an unquoted field. Inside quotes `b` is the quote
      * or the escape: [[advance]] skips every other byte there. */
    private def step(st: Int, b: Byte): Int =
      st match {
        case RowStart | FieldStart =>
          if (b == quote) Quoted
          else if (b == delim) FieldStart
          else if (b == '\r') AfterCr
          else if (b == '\n') RowStart
          else Unquoted
        case Unquoted =>
          if (b == delim) FieldStart
          else if (b == '\r') AfterCr
          else if (b == '\n') RowStart
          else Unquoted
        case Quoted =>
          if (distinctEscape && b == esc) EscapeInQuoted
          else QuoteInQuoted
        case EscapeInQuoted => Quoted
        case _ => // QuoteInQuoted
          if (b == quote) Quoted
          else step(Unquoted, b)
      }
  }

  /** Read `len` bytes of `channel`, `file`'s, at `at` into `buf`; fewer only
    * at the end of the file. */
  private def readFully(channel: FileChannel, file: Path, buf: Array[Byte], at: Long, len: Int): Int = {
    val bb = ByteBuffer.wrap(buf, 0, len)
    var pos = at
    while (bb.hasRemaining) {
      val n = try channel.read(bb, pos) catch { case e: IOException => throw IoDoor.failed(IoDoor.Op.Read, file, e) }
      if (n < 0) return bb.position()
      pos += n
    }
    bb.position()
  }

  /** Whether files read with `options` can be cut: UTF-8, whose multi-byte
    * characters are bytes past ASCII, and separators that are ASCII. */
  def cuts(options: CsvOptions): Boolean =
    options.charset == java.nio.charset.StandardCharsets.UTF_8 &&
      options.delimiter < 0x80 && options.quote < 0x80 && options.escape < 0x80

  /** `file`'s size. */
  def sizeOf(file: Path): Long = Files.size(file)

  /** Whether the first `len` bytes of `buf` start with gzip's magic bytes. */
  def gzipped(buf: Array[Byte], len: Int): Boolean =
    len >= 2 && buf(0) == 0x1f.toByte && buf(1) == 0x8b.toByte

  /** Up to the first `n` bytes of `file`. */
  private def firstBytes(file: Path, n: Int): Array[Byte] = {
    val channel = IoDoor.openRead(file)
    try {
      val bytes = new Array[Byte](n)
      java.util.Arrays.copyOf(bytes, readFully(channel, file, bytes, 0L, n))
    } finally channel.close()
  }
}

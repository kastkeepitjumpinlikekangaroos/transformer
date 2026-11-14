package com.transformer.read.csv

import com.transformer.core.{IoDoor, Metamorphic}

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.{CharacterCodingException, CodingErrorAction, StandardCharsets}
import java.nio.file.Path
import scala.collection.mutable.ArrayBuffer

/** The rows a CSV parser reads, one at a time: [[CsvRowParser]] over decoded
  * text, or [[CsvByteParser]] over a range of a UTF-8 file's bytes. Both read
  * the same text to the same rows, fields, NULLs, blank lines and line
  * numbers, and fail on the same text in the same words. */
private[csv] trait CsvRows extends AutoCloseable {
  /** The next row, or None at the end. */
  def readRow(): Option[Array[String]]
  /** The line the row last returned starts on. */
  def line: Long
  /** Whether the row last returned was a blank line. */
  def blank: Boolean
  def close(): Unit
}

/** [[CsvRowParser]]'s rows read straight off the bytes `[from, until)` of a
  * UTF-8 `file`: a range [[CsvSplit]] cut at the start of a row, or the whole
  * file. `atFileStart` skips a byte-order mark; a range at the file's start
  * starts on line 1, and any other finds the line it starts on, by counting
  * the line breaks before it, only when a row's line is asked for, which only
  * a row that fails does.
  *
  * Its separators are ASCII ([[CsvSplit.cuts]]), so no byte of a multi-byte
  * character is one, and the parser moves byte by byte through the same
  * states as `CsvRowParser` moves character by character. An unquoted field
  * and a quoted one with nothing to unescape are decoded from where they lie
  * (ASCII as Latin-1, which keeps a one-byte `String`; anything else as
  * strict UTF-8, bytes that are no UTF-8 failing as `CsvRowParser` fails on
  * them); a quoted field with a doubled quote or an escape, or text after
  * its closing quote, is copied out as it is read. The file is read a buffer
  * at a time, the buffer `bufferBytes` long at first ([[CsvByteParser.BufferBytes]]
  * but in this module's tests, which give it a byte or a few so every token
  * straddles a refill); a row that runs past the buffer is read again once
  * the buffer holds it whole, and a row longer than the buffer doubles it.
  * A row of more than `opts.maxRowChars` characters fails as the text
  * parser fails it, in the same words and on the same line
  * ([[CsvRowParser.tooLong]]), whether the buffer ends inside it or holds
  * it whole: its characters are counted only once its bytes are past the
  * limit, so a row within it costs a comparison.
  */
private[csv] final class CsvByteParser(
    file: Path,
    from: Long,
    until: Long,
    atFileStart: Boolean,
    opts: CsvOptions,
    source: String,
    bufferBytes: Int = CsvByteParser.BufferBytes) extends CsvRows {
  import CsvByteParser._

  require(bufferBytes >= 1, s"a CSV parser's buffer holds 1 byte or more, not $bufferBytes")
  private val channel = IoDoor.openRead(file)
  private var buf = new Array[Byte](bufferBytes)
  private var pos = 0
  private var limit = 0
  // The file offset of the next byte to read into the buffer.
  private var nextRead = from

  private val delim = opts.delimiter.toByte
  private val quote = opts.quote.toByte
  private val esc = opts.escape.toByte
  private val distinctEscape = opts.escape != opts.quote
  private val nullValue = opts.nullValue
  private val maxRowChars = opts.maxRowChars
  private val decoder = StandardCharsets.UTF_8.newDecoder()
    .onMalformedInput(CodingErrorAction.REPORT)
    .onUnmappableCharacter(CodingErrorAction.REPORT)

  // Lines counted from the range's start, which is line 0 of them.
  private var currentLine = 0L
  private var rowLine = 0L
  private var rowBlank = false
  private val fields = new ArrayBuffer[String](16)
  // A field's text when it is not a run of the buffer as it lies.
  private var scratch = new Array[Byte](256)
  private var scratchLen = 0

  /** How often a row the buffer ended inside of was read again from a fuller
    * buffer, the bytes kept were moved to the buffer's start, and the buffer
    * grew: what the tests' guards count, to show a small buffer reaches each. */
  private[csv] var refills, compactions, growths = 0

  /** The row's line in the file. */
  def line: Long = firstLine + rowLine

  /** The file offset of the byte after the row last read. */
  def offset: Long = nextRead - limit + pos
  def blank: Boolean = rowBlank

  /** The line the range starts on. */
  private lazy val firstLine: Long = if (from == 0L) 1L else 1L + CsvByteParser.breaksBefore(file, from, LineCountBytes)

  // A file that starts with gzip's magic bytes is refused as compressed, as
  // CsvReader.open refuses it; a byte-order mark is not text. Both are told
  // by the file's first three bytes, which a buffer smaller than that grows
  // to hold.
  locally {
    if (atFileStart) {
      try {
        fill()
        while (limit < 3 && nextRead < until) fill()
        if (CsvSplit.gzipped(buf, limit)) throw new IllegalArgumentException(
          s"CSV file '$file' is compressed with gzip, and CSV is read as text: decompress it first")
      } catch { case e: Throwable => channel.close(); throw e }
      if (limit >= 3 && buf(0) == 0xef.toByte && buf(1) == 0xbb.toByte && buf(2) == 0xbf.toByte) pos = 3
    }
  }

  def readRow(): Option[Array[String]] = {
    var row = parseRow()
    while (row eq NeedMore) {
      // A row the buffer ended inside of: its bytes are kept, to read again.
      if (limit > pos) refills += 1
      fill()
      row = parseRow()
    }
    row
  }

  /** The next row from `pos`, or [[NeedMore]] when the buffer ends before it
    * does and more of the range is to read: `pos` and the line are left at
    * the row's start, to read it again from a fuller buffer. */
  private def parseRow(): Option[Array[String]] = {
    val rowStart = pos
    rowLine = currentLine
    rowBlank = false
    fields.clear()
    var sawAnything = false
    var state = FieldStart
    var fieldStart = 0
    var fieldEnd = 0
    var simple = true
    var quoteOpenedOn = 0L
    scratchLen = 0

    def again(): Option[Array[String]] = {
      pos = rowStart
      currentLine = rowLine
      NeedMore
    }

    while (true) {
      if (pos >= limit) {
        // A row that has run past the limit is refused before more of it is
        // read, so a quote left open is never read to the file's end.
        if (pos - rowStart > maxRowChars) checkRowLength(rowStart, pos)
        if (nextRead < until) return again()
        // The end of the range: the end of the file, or the start of the next
        // range's first row.
        if (state == FieldStart && !sawAnything) return None
        if (state == InQuoted) throw new IllegalArgumentException(
          s"CSV file '$source': the quoted field that opens on line ${firstLine + quoteOpenedOn} is never closed")
        state match {
          case InUnquoted => unquotedField(fieldStart, pos)
          case AfterQuoted => quotedField(fieldStart, fieldEnd, simple)
          case _ => unquotedField(pos, pos)
        }
        return row(rowStart)
      }
      (state: @scala.annotation.switch) match {
        case FieldStart =>
          sawAnything = true
          val b = buf(pos)
          pos += 1
          if (b == quote) {
            state = InQuoted
            fieldStart = pos
            simple = true
            scratchLen = 0
            quoteOpenedOn = currentLine
          } else if (b == delim) unquotedField(pos, pos)
          else if (b == '\r' || b == '\n') {
            if (b == '\r' && !consumeLf()) return again()
            currentLine += 1
            rowBlank = fields.isEmpty
            unquotedField(pos, pos)
            return row(rowStart)
          } else {
            state = InUnquoted
            fieldStart = pos - 1
          }

        case InUnquoted =>
          // The field runs to the delimiter or the line's end.
          var i = pos
          while (i < limit && { val c = buf(i); c != delim && c != '\r' && c != '\n' }) i += 1
          pos = i
          if (i < limit) {
            val b = buf(i)
            pos = i + 1
            unquotedField(fieldStart, i)
            if (b == delim) state = FieldStart
            else {
              if (b == '\r' && !consumeLf()) return again()
              currentLine += 1
              return row(rowStart)
            }
          }

        case InQuoted =>
          if (simple) {
            // Plain text runs to the next quote, escape or line break.
            var i = pos
            while (i < limit && { val c = buf(i); c != quote && c != esc && c != '\r' && c != '\n' }) i += 1
            pos = i
          }
          if (pos < limit) {
            val b = buf(pos)
            pos += 1
            if (distinctEscape && b == esc) {
              // The byte after the escape is text, whatever it is.
              if (pos >= limit) {
                if (nextRead < until) return again()
                // An escape at the end of the file leaves the field open.
              } else {
                toScratch(fieldStart, pos - 1, simple)
                simple = false
                val n = buf(pos)
                pos += 1
                append(n)
                if (!countLine(n)) return again()
              }
            } else if (b == quote) {
              if (pos >= limit && nextRead < until) return again()
              if (pos < limit && buf(pos) == quote) {
                // A doubled quote is one quote.
                toScratch(fieldStart, pos - 1, simple)
                simple = false
                append(quote)
                pos += 1
              } else {
                state = AfterQuoted
                fieldEnd = pos - 1
              }
            } else {
              if (!simple) append(b)
              if (!countLine(b)) return again()
            }
          }

        case AfterQuoted =>
          val b = buf(pos)
          pos += 1
          if (b == delim) {
            quotedField(fieldStart, fieldEnd, simple)
            state = FieldStart
          } else if (b == '\r' || b == '\n') {
            if (b == '\r' && !consumeLf()) return again()
            currentLine += 1
            quotedField(fieldStart, fieldEnd, simple)
            return row(rowStart)
          } else {
            // Text after the closing quote joins the field.
            toScratch(fieldStart, fieldEnd, simple)
            simple = false
            append(b)
          }
      }
    }
    None
  }

  /** The row read, `[start, pos)` of the buffer, once its length is within
    * the limit. */
  private def row(start: Int): Option[Array[String]] = {
    if (pos - start > maxRowChars) checkRowLength(start, pos)
    Some(fields.toArray)
  }

  /** Refuse the row whose bytes `[start, end)` of the buffer are, when it
    * holds more than [[maxRowChars]] characters (UTF-16's: a character past
    * the Basic Multilingual Plane is two, as the text parser counts it),
    * as the text parser refuses it: naming the line of the quoted field open
    * at its first character past the limit, read as that parser reads it (a
    * doubled quote and an escape keep a field open; a quote closes one, and
    * opens one only at a field's start), else the line the row starts on. */
  private def checkRowLength(start: Int, end: Int): Unit = {
    def width(b: Byte): Int = if ((b & 0xc0) == 0x80) 0 else if ((b & 0xf8) == 0xf0) 2 else 1
    var chars = 0L
    var i = start
    while (i < end && chars <= maxRowChars) { chars += width(buf(i)); i += 1 }
    if (chars <= maxRowChars) return
    chars = 0L
    i = start
    var line = rowLine
    var inQuote = false
    var atFieldStart = true
    var quoteLine = 0L
    def take(): Unit = { chars += width(buf(i)); i += 1 }
    while (chars <= maxRowChars) {
      val b = buf(i)
      if (!inQuote) {
        if (atFieldStart && b == quote) { inQuote = true; quoteLine = line; atFieldStart = false }
        else atFieldStart = b == delim
        take()
      } else if (distinctEscape && b == esc) {
        take()
        if (i < end) {
          val n = buf(i)
          if (n == '\n' || (n == '\r' && (i + 1 >= end || buf(i + 1) != '\n'))) line += 1
          take()
        }
      } else if (b == quote) {
        take()
        if (i < end && buf(i) == quote) take() else inQuote = false
      } else {
        if (b == '\n' || (b == '\r' && (i + 1 >= end || buf(i + 1) != '\n'))) line += 1
        take()
      }
    }
    throw CsvRowParser.tooLong(source, maxRowChars, if (inQuote) Some(firstLine + quoteLine) else None, firstLine + rowLine)
  }

  /** After a carriage return that ends a row: take the line feed after it,
    * if any. False when the buffer ends first and more is to read. */
  private def consumeLf(): Boolean =
    if (pos < limit) { if (buf(pos) == '\n') pos += 1; true }
    else nextRead >= until

  /** Count a line break inside a quoted field: a line feed, or a carriage
    * return no line feed follows (that line feed counts instead). False when
    * the buffer ends before the byte after a carriage return and more is to
    * read. */
  private def countLine(b: Byte): Boolean =
    if (b == '\n') { currentLine += 1; true }
    else if (b == '\r') {
      if (pos < limit) { if (buf(pos) != '\n') currentLine += 1; true }
      else if (nextRead < until) false
      else { currentLine += 1; true }
    } else true

  /** Start a field's copy, with its text so far, `[start, end)` of the
    * buffer, when it is still read as it lies. */
  private def toScratch(start: Int, end: Int, simple: Boolean): Unit =
    if (simple) {
      scratchLen = 0
      var i = start
      while (i < end) { append(buf(i)); i += 1 }
    }

  private def append(b: Byte): Unit = {
    if (scratchLen == scratch.length) scratch = java.util.Arrays.copyOf(scratch, scratch.length * 2)
    scratch(scratchLen) = b
    scratchLen += 1
  }

  /** An unquoted field: the null string is NULL. */
  private def unquotedField(start: Int, end: Int): Unit = {
    val text = if (end == start) "" else decode(buf, start, end - start)
    fields += (if (text == nullValue) null else text)
  }

  /** A quoted field: its text, never NULL. */
  private def quotedField(start: Int, end: Int, simple: Boolean): Unit =
    fields += (if (simple) decode(buf, start, end - start) else decode(scratch, 0, scratchLen))

  /** `len` bytes of `a` at `off` as text: ASCII as it is, anything else as
    * strict UTF-8. */
  private def decode(a: Array[Byte], off: Int, len: Int): String = {
    var i = off
    val end = off + len
    while (i < end && a(i) >= 0) i += 1
    if (i == end) new String(a, off, len, StandardCharsets.ISO_8859_1)
    else
      try decoder.decode(ByteBuffer.wrap(a, off, len)).toString
      catch {
        case _: CharacterCodingException => throw new CsvRowParser.InvalidText(
          s"CSV file '$source' is not valid ${opts.charset.name}")
      }
  }

  /** Read more of the range into the buffer, keeping the row being read: the
    * bytes from `pos` move to the buffer's start, and a buffer the row fills
    * doubles. */
  private def fill(): Unit = {
    val keep = limit - pos
    if (keep > 0 && pos > 0) {
      System.arraycopy(buf, pos, buf, 0, keep)
      compactions += 1
    }
    limit = keep
    pos = 0
    if (limit == buf.length) {
      buf = java.util.Arrays.copyOf(buf, buf.length * 2)
      growths += 1
    }
    val want = math.min((buf.length - limit).toLong, until - nextRead).toInt
    val bb = ByteBuffer.wrap(buf, limit, want)
    var at = nextRead
    while (bb.hasRemaining) {
      val n = try channel.read(bb, at) catch { case e: IOException => throw IoDoor.failed(IoDoor.Op.Read, file, e) }
      if (n < 0) throw new IllegalStateException(s"CSV file '$source' ends before byte $until")
      at += n
    }
    limit += want
    nextRead += want
  }

  def close(): Unit = channel.close()
}

private[csv] object CsvByteParser {
  private final val FieldStart = 0
  private final val InUnquoted = 1
  private final val InQuoted = 2
  private final val AfterQuoted = 3

  /** The buffer's first size, 1 MB, or a draw from 1 byte to it under
    * `transformer.metamorphic` (`Metamorphic`); a row longer than it doubles
    * it. */
  val BufferBytes: Int = Metamorphic.int("csv_buffer_bytes", 1 << 20, 1, 1 << 20)

  /** The row read that the buffer ended: read it again. */
  private val NeedMore: Option[Array[String]] = Some(Array.empty[String])

  /** The bytes [[breaksBefore]] reads at a time, 64 KB. The byte parser's
    * long texts, of megabytes, cut into ranges whose every row's line is
    * asked, cross it. */
  val LineCountBytes: Int = 1 << 16

  /** The line breaks in `file` before byte `at`, as the parsers count lines:
    * a line feed, and a carriage return no line feed follows; read `chunk`
    * bytes at a time. */
  private def breaksBefore(file: Path, at: Long, chunk: Int): Long = {
    val channel = IoDoor.openRead(file)
    try {
      val buf = new Array[Byte](chunk)
      var n = 0L
      var pos = 0L
      var lastCr = false
      while (pos < at) {
        val bb = ByteBuffer.wrap(buf, 0, math.min(buf.length.toLong, at - pos).toInt)
        val read = try channel.read(bb, pos) catch { case e: IOException => throw IoDoor.failed(IoDoor.Op.Read, file, e) }
        if (read <= 0) return n + (if (lastCr) 1 else 0)
        var i = 0
        while (i < read) {
          val b = buf(i)
          if (lastCr && b != '\n') n += 1
          if (b == '\n') n += 1
          lastCr = b == '\r'
          i += 1
        }
        pos += read
      }
      // A carriage return just before `at`: a line break unless a line feed
      // is the byte at `at`.
      if (lastCr) {
        val one = ByteBuffer.allocate(1)
        val read = try channel.read(one, at) catch { case e: IOException => throw IoDoor.failed(IoDoor.Op.Read, file, e) }
        if (read <= 0 || one.get(0) != '\n') n += 1
      }
      n
    } finally channel.close()
  }
}

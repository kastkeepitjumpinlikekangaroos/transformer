package com.transformer.core

import java.nio.{ByteBuffer, CharBuffer}
import java.nio.charset.{CodingErrorAction, StandardCharsets}
import java.nio.file.{Files, Path}
import java.util.Locale

/** The text of a file the product reads as UTF-8: a job's SQL files and its
  * config files (plans/testing/30, W3, by plans/testing/24's rule, its
  * decision 2 (a)). A leading UTF-8 byte-order mark, which editors on Windows
  * write, is skipped, as the CSV reader skips one; bytes that are not UTF-8
  * are refused, naming the file and the offset of the first. A `main.sql`
  * with the mark failed its job with a parse error at line 1, column 1, and a
  * Latin-1 one with Java's `Input length = 3`, naming no file. */
object TextFile {

  /** `file`'s text, its byte-order mark skipped; bytes that are not UTF-8
    * throw, naming the file and where. */
  def read(file: Path): String = decode(Files.readAllBytes(file), file.toString)

  /** `bytes` as text by the same rule, `source` naming where they came from
    * in a refusal. */
  def decode(bytes: Array[Byte], source: String): String = {
    val start = if (startsWithByteOrderMark(bytes)) 3 else 0
    val in = ByteBuffer.wrap(bytes, start, bytes.length - start)
    val out = CharBuffer.allocate(bytes.length - start)
    val decoder = StandardCharsets.UTF_8.newDecoder()
      .onMalformedInput(CodingErrorAction.REPORT)
      .onUnmappableCharacter(CodingErrorAction.REPORT)
    val result = decoder.decode(in, out, true)
    if (result.isError) {
      val at = in.position()
      throw new IllegalArgumentException(
        s"$source is not UTF-8 text: the byte at offset $at, " +
          String.format(Locale.ROOT, "0x%02X", Int.box(bytes(at) & 0xff)) +
          ", is no part of a UTF-8 character; save the file as UTF-8")
    }
    val _ = decoder.flush(out)
    out.flip()
    out.toString
  }

  /** Whether `bytes` start with UTF-8's byte-order mark, EF BB BF. */
  private def startsWithByteOrderMark(bytes: Array[Byte]): Boolean =
    bytes.length >= 3 && (bytes(0) & 0xff) == 0xef && (bytes(1) & 0xff) == 0xbb && (bytes(2) & 0xff) == 0xbf
}

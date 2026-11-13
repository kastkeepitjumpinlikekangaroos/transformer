package com.transformer.core

import java.io.InputStream
import java.nio.{ByteBuffer, CharBuffer}
import java.nio.charset.{CodingErrorAction, StandardCharsets}
import java.nio.file.{Files, Path}
import java.util.Locale

/** The one door a text file the product is given is read by, as UTF-8: a
  * SQL script (`transformer query`'s `--file`, `.read` and standard input), a
  * task's `main.sql` and its validations, a `config.json` and an
  * `output.json`, a run record (`_run.json`, `job.json`, `_perf.json`) and a
  * validation's sample (plans/testing/24, W4, decision 2 (a)). A leading UTF-8
  * byte-order mark, which editors on Windows write, is skipped, as the CSV
  * reader skips one; bytes that are not UTF-8 are refused, naming the file,
  * or standard input, and the offset of the first. A `main.sql` with the mark
  * failed its job with a parse error at line 1, column 1, and a Latin-1 one
  * with Java's `Input length = 3`, naming no file; a `--file` that was not
  * UTF-8 ended `transformer query` with a Java stack trace, and standard
  * input's bad bytes were each replaced by U+FFFD unsaid. A CSV input is read
  * in the charset its options name, by its own rule. Bytecode rule R12 holds
  * that nothing else reads a file or a stream as text. */
object TextFile {

  /** `file`'s text, its byte-order mark skipped; bytes that are not UTF-8
    * throw, naming the file and where. */
  def read(file: Path): String = decode(Files.readAllBytes(file), file.toString)

  /** All of `in` as text by the same rule, `source` naming it in a refusal
    * (`standard input`). */
  def readStream(in: InputStream, source: String): String = decode(in.readAllBytes(), source)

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

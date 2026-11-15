package com.transformer.cli

import com.transformer.core.KeyHash
import org.junit.Assert._
import org.junit.Test

/** Every transcript under `src/test/transcripts` is what the program prints
  * ([[Transcript]], [[Transcripts]]): each command run as `java -jar` of the
  * deploy jar in a child JVM, in a scratch copy of the transcript's files,
  * its standard output, standard error and exit code the transcript's, line
  * for line, a difference failing with the lines around it. */
class TranscriptTest {

  @Test def everyTranscriptIsWhatTheProgramPrints(): Unit = {
    val started = System.nanoTime()
    // Every key hash 0 (--config=hashzero) makes the jaffle-shop job's hash
    // maps a scan per lookup, so a run of it took past a command's 120 s in a
    // child JVM, as jaffle_shop_test's takes minutes: a transcript that copies
    // the example runs under every other configuration.
    val (files, skipped) = Transcripts.files().partition(f => !KeyHash.zero || !Transcripts.copiesTheExample(f))
    skipped.foreach(f => println(s"${f.getFileName}: not run, every key hash 0 makes the example's run minutes long"))
    val outcomes = Transcripts.runAll(files, Transcripts.scratch)
    println(Transcripts.timings(outcomes))
    println(s"transcripts: ${outcomes.map(_.results.size).sum} commands in ${(System.nanoTime() - started) / 1000000L} ms")
    val diffs = outcomes.flatMap(_.diff)
    assertTrue(diffs.mkString("\n") + "\nIf what the program prints changed on purpose, write the transcripts again with\n" +
      "  bazel run //src/test/scala/com/transformer/cli:transcripts -- --update\n" +
      "and review the diff in the same commit.", diffs.isEmpty)
  }

  /** The format reads back what it writes: every byte, a line no line break
    * ends, the characters a reader cannot see, and a `<` that would read as
    * an escape. */
  @Test def aTranscriptReadsBackWhatItWrites(): Unit = {
    val awkward = Seq("", "\n", "a", "a\n", "a\nb", "\n\n", "x ", " ", "<U+0041>", "<0x41>", "<", "<U+", "a<b",
      "tab\there", "cr\r\n", new String(Character.toChars(0x1d11e)), 7.toChar.toString, 0x2028.toChar.toString,
      0x202e.toChar.toString, 0xa0.toChar.toString, 0.toChar.toString)
    val bytes = awkward.map(_.getBytes(java.nio.charset.StandardCharsets.UTF_8)) ++
      Seq(Array[Byte](0xe9.toByte), Array[Byte]('a', 0xc3.toByte), Array[Byte](0xed.toByte, 0xa0.toByte, 0x80.toByte))
    bytes.foreach { b =>
      val r = Transcript.Result(b, b, 3)
      val c = Transcript.Command(Vector("$ transformer help"), Vector("help"), None, None, r)
      val t = Transcript("t", Vector(Transcript.FileItem(Vector("file f") ++ Transcript.fileLines(b), "f", b), c))
      val back = Transcript.parse("t", t.render())
      val shown = t.render()
      assertTrue(shown, shown.codePoints.allMatch(cp => cp == '\n' || !Transcript.Escape.hidden(cp)))
      back.items match {
        case Vector(f: Transcript.FileItem, c2: Transcript.Command) =>
          assertArrayEquals(shown, b, f.bytes)
          assertArrayEquals(shown, b, c2.expected.out)
          assertArrayEquals(shown, b, c2.expected.err)
          assertEquals(3, c2.expected.exit)
        case other => fail(s"$shown read back as $other")
      }
    }
  }

  /** A command's words are a shell's: quotes, a backslash, a line continued
    * after one or inside a quote, `< file` and `| head -n N` at the end. */
  @Test def aCommandIsReadAsAShellReadsIt(): Unit = {
    val t = Transcript.parse("t",
      "$ transformer query --table 't=a b.csv' \\\n    \"SELECT 'x' AS \\\"y\\\"\nFROM t\" < in.sql | head -n 2\nexit 0\n" +
        "$ transformer query -- '-- note<U+000A>SELECT 7'\nexit 0\n")
    val Vector(a, b) = t.commands
    assertEquals(Vector("query", "--table", "t=a b.csv", "SELECT 'x' AS \"y\"\nFROM t"), a.args)
    assertEquals(Some("in.sql"), a.stdin)
    assertEquals(Some(2), a.head)
    assertEquals(Vector("query", "--", "-- note\nSELECT 7"), b.args)
  }
}

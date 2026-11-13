package com.transformer.core

import com.transformer.fuzz.{Props, Rng, Shrinker}
import org.junit.Assert._
import org.junit.Test

import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters._

/** nst/JSONTestSuite (src/test/data/json/README.md) held against `Json`,
  * each file read through `TextFile`, the one door a text file is read by
  * (plans/testing/24, W3): every `y_` file is read, and written and read
  * back equal; every `n_` file is refused at a position, the parser's or the
  * offset of the first byte that is not UTF-8; and every `i_` file and every
  * `test_transform` file is as `MANIFEST` pins it, with its reason. Beside
  * them a property: any text is read, written and read back equal, or
  * refused with `JSON parse error at position N`, within a time bound, never
  * with another exception or an `Error`. */
class JsonTestSuiteTest {

  private val Root = Paths.get("src/test/data/json")
  private val Suite = Root.resolve("JSONTestSuite")

  private def files(dir: String, prefix: String = ""): Seq[Path] = {
    val stream = Files.list(Suite.resolve(dir))
    try stream.iterator.asScala.filter(_.getFileName.toString.startsWith(prefix)).toVector.sortBy(_.getFileName.toString)
    finally stream.close()
  }

  /** A file's value, or its refusal's words. */
  private def read(p: Path): Either[String, JsonValue] =
    try Right(Json.parse(TextFile.decode(Files.readAllBytes(p), p.getFileName.toString)))
    catch { case e: IllegalArgumentException => Left(e.getMessage) }

  private val AtPosition = """JSON parse error at position (\d+): \S.*""".r
  private val NotUtf8 = """\S+ is not UTF-8 text: the byte at offset (\d+), 0x[0-9A-F]{2}, is no part of a UTF-8 character; .+""".r

  /** Every `y_` file is read and written back equal, but the two that write
    * a key twice in one object, which the engine refuses by its decision
    * (plans/robustness/27: a key written twice is a mistake whichever value
    * was meant, and the second replaced the first unsaid), each a line of
    * MANIFEST. */
  @Test def everyYFileIsReadAndWrittenBackEqual(): Unit = {
    val ys = files("test_parsing", "y_")
    assertEquals(95, ys.size)
    val refusedByDecision = manifest.filter(_._1.startsWith("y_")).map(_._1).toSet
    assertEquals(Set("y_object_duplicated_key.json", "y_object_duplicated_key_and_value.json"), refusedByDecision)
    for (p <- ys if !refusedByDecision(p.getFileName.toString)) read(p) match {
      case Right(v) => assertEquals(p.getFileName.toString, v, Json.parse(Json.write(v)))
      case Left(why) => fail(s"${p.getFileName} was refused: $why")
    }
  }

  @Test def everyNFileIsRefusedAtAPosition(): Unit = {
    val ns = files("test_parsing", "n_")
    assertEquals(188, ns.size)
    var parser, encoding = 0
    for (p <- ns) {
      val size = Files.size(p)
      read(p) match {
        case Right(v) => fail(s"${p.getFileName} was read as ${Json.write(v).take(80)}")
        case Left(AtPosition(n)) => parser += 1; assertTrue(s"${p.getFileName}: position $n of $size", n.toLong <= size)
        case Left(NotUtf8(n)) => encoding += 1; assertTrue(s"${p.getFileName}: offset $n of $size", n.toLong < size)
        case Left(other) => fail(s"${p.getFileName} was refused in other words: $other")
      }
    }
    println(s"[json] JSONTestSuite's n_ files: $parser refused by the parser, $encoding by the encoding rule")
  }

  /** MANIFEST: a line a file, `<file>\t<read|refused>\t<what>\t<why>`, `<what>`
    * the value as `Json.write` writes it (`-` for one too long to pin) or the
    * words a refusal holds. */
  private def manifest: Seq[(String, String, String, String)] =
    Files.readAllLines(Root.resolve("MANIFEST")).asScala.toSeq
      .filter(l => l.nonEmpty && !l.startsWith("#"))
      .map { l =>
        val cells = l.split("\t", -1)
        assertEquals(s"MANIFEST line '$l' has 4 cells", 4, cells.length)
        (cells(0), cells(1), cells(2), cells(3))
      }

  @Test def everyIFileAndTransformFileIsAsTheManifestPinsIt(): Unit = {
    val pinned = manifest
    val dirOf = (files("test_parsing", "i_").map(p => p.getFileName.toString -> p) ++
      files("test_parsing", "y_").filter(p => pinned.exists(_._1 == p.getFileName.toString))
        .map(p => p.getFileName.toString -> p) ++
      files("test_transform").map(p => p.getFileName.toString -> p)).toMap
    assertEquals(35, files("test_parsing", "i_").size)
    assertEquals(22, files("test_transform").size)
    assertEquals("the files MANIFEST pins", dirOf.keySet, pinned.map(_._1).toSet)
    assertEquals("MANIFEST pins each file once", pinned.size, pinned.map(_._1).distinct.size)
    for ((file, outcome, what, why) <- pinned) {
      assertTrue(s"$file has a reason", why.nonEmpty)
      (outcome, read(dirOf(file))) match {
        case ("read", Right(v)) => if (what != "-") assertEquals(file, what, Json.write(v))
        case ("refused", Left(msg)) =>
          assertTrue(s"$file's refusal holds '$what': $msg", msg.contains(what))
          assertTrue(s"$file's refusal is located: $msg", AtPosition.matches(msg) || NotUtf8.matches(msg))
        case (_, got) => fail(s"$file: MANIFEST says $outcome, it was ${got.fold("refused: " + _, v => "read: " + Json.write(v).take(80))}")
      }
    }
  }

  // ---- the property -------------------------------------------------------------

  /** Text from every corner of the grammar: a corpus file's, a generated
    * document's, a run of the grammar's own characters, or nesting about the
    * limit, then cut, joined or mutated a character at a time. */
  private lazy val Seeds: Vector[String] =
    (files("test_parsing") ++ files("test_transform")).flatMap { p =>
      try Some(TextFile.decode(Files.readAllBytes(p), p.toString)) catch { case _: IllegalArgumentException => None }
    }.toVector

  private val Alphabet: Vector[String] = Vector("{", "}", "[", "]", ":", ",", "\"", "\\", "/", " ", "\t", "\n", "\r",
    "0", "1", "9", "-", "+", ".", "e", "E", "x", "true", "false", "null", "u", "a", "F", 0.toChar.toString,
    0x1f.toChar.toString, 0x7f.toChar.toString, 0xe9.toChar.toString, 0xd800.toChar.toString, 0xdc00.toChar.toString,
    0xfeff.toChar.toString, new String(Character.toChars(0x1f600)), "\\u", "\\uD800", "\\uDC00", "\\u0000", "1e999999999999")

  private def document(rng: Rng, depth: Int): String =
    if (depth > 4 || rng.bool(0.4)) rng.oneOf(Seq("0", "-1.5e-3", "12345678901234567890", "true", "false", "null",
      "\"\"", "\"a\\\"b\"", "\"\\uD83D\\uDE00\"", "\"\\u0000\"", "1E400", "-0"))
    else if (rng.bool(0.5)) (0 until rng.between(0, 4)).map(_ => document(rng, depth + 1)).mkString("[", ",", "]")
    else (0 until rng.between(0, 4)).map(i => s""""k$i": ${document(rng, depth + 1)}""").mkString("{", ", ", "}")

  private def jsonText(rng: Rng): String = {
    val base = rng.weighted[() => String](
      (4, () => rng.oneOf(Seeds)),
      (3, () => document(rng, 0)),
      (2, () => (0 until rng.between(0, 40)).map(_ => rng.oneOf(Alphabet)).mkString),
      (1, () => {
        val d = Json.MaxDepth + rng.between(-3, 3)
        val (open, close) = if (rng.bool(0.5)) ("[", "]") else ("{\"a\":", "}")
        open * d + rng.oneOf(Seq("1", "")) + close * rng.between(0, d)
      }))()
    // Up to four edits: a character dropped, replaced or put in, or the text cut.
    var text = base
    (0 until rng.between(0, 4)).foreach { _ =>
      if (text.nonEmpty) {
        val at = rng.nextInt(text.length)
        text = rng.weighted[() => String](
          (3, () => text.patch(at, "", 1)),
          (3, () => text.patch(at, rng.oneOf(Alphabet), 1)),
          (3, () => text.patch(at, rng.oneOf(Alphabet), 0)),
          (1, () => text.take(at)))()
      }
    }
    text
  }

  /** Any text is read, and written and read back equal, or refused with
    * `JSON parse error at position N`, N within the text, its message free of
    * control characters, within a time bound: the two parsers it replaced
    * answered `1.2.3` in Java's words, a truncated object with a NUL in the
    * message, and 200,000 `[` with a `StackOverflowError`. */
  @Test def anyTextIsReadOrRefusedAtAPosition(): Unit = {
    val worker = java.util.concurrent.Executors.newSingleThreadExecutor { (r: Runnable) =>
      val t = new Thread(null, r, "json-text", 1L << 20); t.setDaemon(true); t
    }
    try Props.forAll[String]("json-text", jsonText, Shrinker.string, count = Props.seedCountOr(3000)) { text =>
      val outcome = worker.submit(new java.util.concurrent.Callable[Either[String, JsonValue]] {
        def call(): Either[String, JsonValue] =
          try Right(Json.parse(text)) catch { case e: IllegalArgumentException => Left(e.getMessage) }
      })
      val shown = text.take(60).flatMap(c => if (c < 0x20 || c > 0x7e) "\\u%04x".formatLocal(java.util.Locale.ROOT, c.toInt) else c.toString)
      val got =
        try outcome.get(5, java.util.concurrent.TimeUnit.SECONDS)
        catch {
          case _: java.util.concurrent.TimeoutException => throw new AssertionError(s"[json-text] '$shown': not read within 5 s")
          case e: java.util.concurrent.ExecutionException =>
            throw new AssertionError(s"[json-text] '$shown': ${e.getCause.getClass.getName}", e.getCause)
        }
      got match {
        case Right(v) =>
          assertEquals(s"[json-text] '$shown' written back", v, Json.parse(Json.write(v)))
        case Left(msg @ AtPosition(n)) =>
          assertTrue(s"[json-text] '$shown': position $n of ${text.length}", n.toInt <= text.length)
          assertFalse(s"[json-text] '$shown': a control character in '$msg'", msg.exists(_ < 0x20))
        case Left(msg) => throw new AssertionError(s"[json-text] '$shown' refused in other words: $msg")
      }
    } finally { val _ = worker.shutdownNow() }
  }

  /** The property's corpus reaches text read and text refused, nesting past
    * the limit, and a refusal at a string, a number, a literal and a
    * container, or it holds of text that never reaches them. */
  @Test def jsonTextReachesEveryKindOfRefusal(): Unit = {
    val n = 3000
    val counts = scala.collection.mutable.Map.empty[String, Int].withDefaultValue(0)
    (0 until n).foreach { seed =>
      val text = jsonText(new Rng(seed.toLong))
      try { Json.parse(text); counts("read") += 1 }
      catch {
        case e: IllegalArgumentException =>
          val m = e.getMessage
          counts("refused") += 1
          if (m.contains("deeper than")) counts("nested past the limit") += 1
          if (m.contains("a string") || m.contains("escape")) counts("at a string") += 1
          if (m.contains("number")) counts("at a number") += 1
          if (m.contains("expected a value")) counts("at a literal or a value") += 1
          if (m.contains("after an array's value") || m.contains("after an object's value") || m.contains("ends inside"))
            counts("at a container") += 1
      }
    }
    println(s"[json] text over $n seeds: ${counts.toSeq.sorted.map { case (k, v) => s"$k $v" }.mkString(", ")}")
    for (k <- Seq("read", "refused")) assertTrue(s"$k: ${counts(k)}", counts(k) > n / 10)
    for (k <- Seq("nested past the limit", "at a string", "at a number", "at a literal or a value", "at a container"))
      assertTrue(s"$k: ${counts(k)}", counts(k) > n / 100)
  }
}

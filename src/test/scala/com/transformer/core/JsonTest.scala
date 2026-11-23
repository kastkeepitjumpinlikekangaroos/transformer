package com.transformer.core

import org.junit.Assert._
import org.junit.Test

import scala.collection.immutable.VectorMap

/** `Json`, the one JSON reader and writer: a job's config files, its run
  * records and a task's `_perf.json` are read by it (plans/testing/24, W2). */
class JsonTest {

  private def refusal(text: String): String =
    try { Json.parse(text); fail(s"${text.take(40)} was read"); "" }
    catch { case e: IllegalArgumentException => e.getMessage }

  @Test def parsesScalars(): Unit = {
    assertEquals(JsonString("hello"), Json.parse(""""hello""""))
    assertEquals(JsonBool(true), Json.parse("true"))
    assertEquals(JsonBool(false), Json.parse("false"))
    assertEquals(JsonNull, Json.parse("null"))
    assertEquals(JsonNumber("42"), Json.parse("42"))
    assertEquals(JsonNumber("-3.5"), Json.parse(" -3.5 "))
    assertEquals(JsonNumber("1.5e3"), Json.parse("1.5e3"))
  }

  @Test def parsesStringEscapes(): Unit = {
    assertEquals(JsonString("a\"b"), Json.parse(""""a\"b""""))
    assertEquals(JsonString("a\nb"), Json.parse(""""a\nb""""))
    assertEquals(JsonString("a\\b"), Json.parse(""""a\\b""""))
    assertEquals(JsonString("a/b\b\f\r\t"), Json.parse(""""a\/b\b\f\r\t""""))
    val bs = 92.toChar
    assertEquals(JsonString("A"), Json.parse("\"" + bs + "u0041\""))
    assertEquals(JsonString("A"), Json.parse("\"" + bs + "u0041\""))
    assertEquals(JsonString(0xdbff.toChar.toString), Json.parse("\"" + bs + "uDbFf\""))
  }

  /** `Json.escape` writes any string as JSON text a UTF-8 file holds, which
    * `parse` reads back unchanged: every escape, every control character, a
    * surrogate pair as itself, and half of one — or a pair in the wrong order —
    * as `\\u` escapes. Written raw, half a pair is a character UTF-8 cannot
    * encode, so a record holding one was never written. */
  @Test def escapedTextIsUtf8AndParsesBackUnchanged(): Unit = {
    val high = 0xD800.toChar.toString
    val low = 0xDC00.toChar.toString
    val strings = Seq(
      "", "plain", "\"quoted\" \\ /", "a\nb\r\nc\td",
      (0 until 32).map(_.toChar).mkString + 127.toChar,
      new String(Character.toChars(0x1F600)),
      "half " + high + " of " + low + " a pair",
      low + high,
      high)
    strings.foreach { s =>
      val text = "\"" + Json.escape(s) + "\""
      assertTrue(s"escaped text UTF-8 cannot encode: ${text.map(_.toInt)}",
        java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(text))
      assertEquals(JsonString(s), Json.parse(text))
      assertEquals(JsonString(s), Json.parse(Json.write(JsonString(s))))
    }
  }

  @Test def parsesContainersKeepingTheWrittenOrder(): Unit = {
    assertEquals(JsonObject(VectorMap.empty[String, JsonValue]), Json.parse("{}"))
    assertEquals(JsonArray(Vector.empty), Json.parse("[ ]"))
    val keys = (1 to 20).map(i => s"k$i").reverse
    val obj = Json.parse(keys.map(k => s""""$k": 1""").mkString("{", ",", "}")).asObject("test")
    assertEquals(keys, obj.fields.keys.toSeq)
    assertEquals(Vector(JsonNumber("1"), JsonString("two"), JsonBool(true), JsonNull),
      Json.parse("""[1, "two", true, null]""").asArray("test"))
  }

  @Test def readsAConfigsFields(): Unit = {
    val obj = Json.parse(
      """{
        |  "path": "data/x.csv",
        |  "options": {"delimiter": ",", "header": true, "batchSize": 1000, "ratio": 2.50, "size": 1e3},
        |  "cache": false
        |}""".stripMargin).asObject("test")
    assertEquals("data/x.csv", obj.requiredString("path", "test"))
    assertEquals(Some(false), obj.optBool("cache", "test"))
    assertEquals(Map("delimiter" -> ",", "header" -> "true", "batchSize" -> "1000", "ratio" -> "2.50", "size" -> "1000"),
      obj.optStringMap("options", "test").get)
    assertTrue(refusal2(() => obj.requiredString("baz", "ctx")).contains("missing required field 'baz'"))
    assertTrue(refusal2(() => Json.parse("""{"x": 5}""").asObject("ctx").requiredString("x", "ctx"))
      .contains("expected string for 'x'"))
    assertTrue(refusal2(() => Json.parse("""{"o": {"k": {"nested": 1}}}""").asObject("ctx").optStringMap("o", "ctx"))
      .contains("must be a scalar"))
  }

  private def refusal2(body: () => Any): String =
    try { body(); fail("no refusal"); "" } catch { case e: IllegalArgumentException => e.getMessage }

  /** A number keeps its text, so a whole one reads back as the very integer
    * written: both parsers read every number as a DOUBLE, so a count past
    * 2^53 lost digits, and the metrics' reader truncated `1.5` to 1. A whole
    * number a BIGINT holds is that integer, `1.0` and `1.2e1` too; any other
    * is none, its text read at once whatever its exponent. */
  @Test def aWholeNumberReadsBackAsTheIntegerWritten(): Unit = {
    for ((text, want) <- Seq("9007199254740993" -> Some(9007199254740993L), "-9223372036854775808" -> Some(Long.MinValue),
        "9223372036854775807" -> Some(Long.MaxValue), "1.0" -> Some(1L), "1.2e1" -> Some(12L), "-0" -> Some(0L),
        "0e5" -> Some(0L), "1e18" -> Some(1000000000000000000L), "9223372036854775808" -> None, "1.5" -> None,
        "1e19" -> None, "-1e-5" -> None, "1e999999999999" -> None, "1e-999999999999" -> None, "123e-2" -> None))
      assertEquals(text, want, Json.parse(text).asInstanceOf[JsonNumber].longValue)
    assertEquals("9007199254740993", Json.parse("9007199254740993").stringValue)
    assertEquals("1.25e-3", Json.parse("1.25e-3").stringValue)
    assertEquals(42L, Json.parse("""{"n": 42}""").asObject("t").field("n", "t").asLong("t"))
    assertEquals("t: expected a whole number a BIGINT holds, got 1.5",
      refusal2(() => Json.parse("1.5").asLong("t")))
  }

  /** RFC 8259's grammar and nothing else, each refusal `JSON parse error at
    * position N` in the parser's own words: they were Java's (`multiple
    * points`, `For input string: "1e"`, `For input string: "ZZZZ" under
    * radix 16`), `"\u-001"` was read as U+FFFF, and a truncated object's
    * message held a NUL (plans/testing/24, finding 2). */
  @Test def everyRefusalIsAPositionInTheParsersOwnWords(): Unit = {
    val bs = 92.toChar
    for ((text, want) <- Seq(
        "1.2.3" -> "position 3: text follows the value: '.'",
        "[1.2.3]" -> "position 4: expected ',' or ']' after an array's value, found '.'",
        "1e" -> "position 2: a number's exponent is followed by the end of the text, not a digit",
        "1e+x" -> "position 3: a number's exponent is followed by 'x', not a digit",
        "01" -> "position 1: a number's integer part starts with 0, and JSON writes no leading zero",
        "-" -> "position 1: a number's minus sign is followed by the end of the text, not a digit",
        "-a" -> "position 1: a number's minus sign is followed by 'a', not a digit",
        "1." -> "position 2: a number's point is followed by the end of the text, not a digit",
        ".5" -> "position 0: expected a value (an object, an array, a string, a number, true, false or null), found '.'",
        "+1" -> "position 0: expected a value (an object, an array, a string, a number, true, false or null), found '+'",
        "NaN" -> "position 0: expected a value (an object, an array, a string, a number, true, false or null), found 'N'",
        "tru" -> "position 0: expected a value (an object, an array, a string, a number, true, false or null), found 't'",
        "\"" + bs + "uZZZZ\"" -> "position 1: a \\u escape is not followed by four hex digits",
        "\"" + bs + "u-001\"" -> "position 1: a \\u escape is not followed by four hex digits",
        "\"" + bs + "u12\"" -> "position 1: a \\u escape is not followed by four hex digits",
        "\"" + bs + "x\"" -> "position 1: a backslash in a string is followed by 'x', which starts no escape JSON has",
        "\"a\tb\"" -> "position 2: a string holds the control character U+0009, which JSON writes escaped",
        "\"abc" -> "position 0: the string that opens here is never closed",
        "{\"path\": \"data/t.csv\"" -> "position 21: the text ends inside an object",
        "{\"a\" 1}" -> "position 5: expected ':' after an object's key, found '1'",
        "{1: 2}" -> "position 1: expected an object's key, a string, found '1'",
        "{\"a\": 1,}" -> "position 8: expected an object's key, a string, found '}'",
        "[1,]" -> "position 3: expected a value (an object, an array, a string, a number, true, false or null), found ']'",
        "[1" -> "position 2: the text ends inside an array",
        "" -> "position 0: the text ends where a value was expected",
        "{\"a\": 1} junk" -> "position 9: text follows the value: 'j'",
        "[" + 0.toChar + "]" -> "position 1: expected a value (an object, an array, a string, a number, true, false or null), found U+0000",
        "{\"path\": \"t.csv\", \"path\": \"missing.csv\"}" -> "position 18: the key \"path\" is written twice in one object"))
      assertEquals(text, "JSON parse error at " + want, refusal(text))
    // A key written twice in a nested object too; the same key in two objects is two keys.
    assertTrue(refusal("""{"options": {"header": true, "header": false}}""").contains("the key \"header\" is written twice"))
    assertEquals(JsonString("x"), Json.parse("""{"a": {"k": 1}, "b": {"k": "x"}}""").asObject("ctx")
      .field("b", "ctx").asObject("ctx").field("k", "ctx"))
  }

  /** Nesting past [[Json.MaxDepth]] is refused at the bracket that passes it,
    * as SQL nesting past its limit is: 200,000 `[` overflowed the parser's
    * stack, a `StackOverflowError` with a Java stack trace. A document at the
    * limit is read, written and read back on a thread of 512 KB, half Linux's
    * default, so neither overflows any machine's stack. */
  @Test def nestingPastTheLimitIsRefusedAndTheLimitIsRead(): Unit = {
    val d = Json.MaxDepth
    assertEquals(s"JSON parse error at position $d: the text nests arrays and objects deeper than $d levels",
      refusal("[" * (d + 1) + "]" * (d + 1)))
    assertEquals(s"JSON parse error at position $d: the text nests arrays and objects deeper than $d levels",
      refusal("[" * 200000))
    assertTrue(refusal("{\"a\":" * (d + 1) + "1" + "}" * (d + 1)).contains(s"deeper than $d levels"))
    val result = new java.util.concurrent.atomic.AtomicReference[Throwable]()
    val t = new Thread(null, () => {
      try {
        val deep = "[" * d + "]" * d
        assertEquals(deep, Json.write(Json.parse(Json.write(Json.parse(deep)))))
        val objects = "{\"a\":" * d + "1" + "}" * d
        assertEquals(objects, Json.write(Json.parse(Json.write(Json.parse(objects)))))
      } catch { case e: Throwable => result.set(e) }
    }, "json-depth", 512L * 1024)
    t.start()
    t.join()
    if (result.get != null) throw result.get
  }

  /** `write` writes any value as JSON text that reads back as that value. */
  @Test def writtenValuesReadBackEqual(): Unit = {
    val v = JsonObject(VectorMap[String, JsonValue](
      "z" -> JsonArray(Vector(JsonNumber("-0.5e-7"), JsonNull, JsonBool(false), JsonString("a\u0001b"))),
      "a" -> JsonObject(VectorMap[String, JsonValue]("" -> JsonString(""))),
      "\"" -> JsonNumber("12345678901234567890123")))
    assertEquals(v, Json.parse(Json.write(v)))
    assertEquals(Seq("z", "a", "\""), Json.parse(Json.write(v)).asObject("t").fields.keys.toSeq)
  }

  /** A value read as another kind is refused naming the context and the kind
    * it is: an object, an array, a string and a number asked of a value of
    * another kind; a nested value is no string scalar, and `null` is the
    * empty one. An object built of fields keeps their order. (plans/testing/33,
    * W2: no test asked a value for the wrong kind.) */
  @Test def aValueAskedForAnotherKindIsRefusedNamingIt(): Unit = {
    def refused(read: => Any): String =
      assertThrows(classOf[IllegalArgumentException], () => { val _ = read }).getMessage
    assertEquals("cfg: expected JSON object, got number", refused(Json.parse("1").asObject("cfg")))
    assertEquals("cfg: expected JSON array, got object", refused(Json.parse("{}").asArray("cfg")))
    assertEquals("cfg: expected JSON string, got boolean", refused(Json.parse("true").asString("cfg")))
    assertEquals("cfg: expected JSON number, got null", refused(Json.parse("null").asLong("cfg")))
    assertEquals("Cannot represent array as a string scalar", refused(Json.parse("[1]").stringValue))
    assertEquals("", JsonNull.stringValue)
    assertEquals(Vector("b", "a"), JsonObject("b" -> JsonNull, "a" -> JsonBool(true)).fields.keys.toVector)
  }
}

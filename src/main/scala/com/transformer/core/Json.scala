package com.transformer.core

import java.util.Locale
import scala.collection.immutable.VectorMap

/** A JSON value, as [[Json.parse]] reads one: RFC 8259's grammar and nothing
  * else. An object keeps its keys in the order they were written, and a key
  * written twice in one object is refused (plans/robustness/27). A number
  * keeps its text as it was written, so it is exact, whole or not, and a
  * whole one within a BIGINT reads back as that integer ([[JsonNumber.longValue]]). */
sealed trait JsonValue {
  def typeName: String = this match {
    case _: JsonObject => "object"
    case _: JsonArray  => "array"
    case _: JsonString => "string"
    case _: JsonNumber => "number"
    case _: JsonBool   => "boolean"
    case JsonNull      => "null"
  }

  def asObject(ctx: String): JsonObject = this match {
    case o: JsonObject => o
    case _ => throw new IllegalArgumentException(s"$ctx: expected JSON object, got $typeName")
  }

  def asArray(ctx: String): Vector[JsonValue] = this match {
    case JsonArray(values) => values
    case _ => throw new IllegalArgumentException(s"$ctx: expected JSON array, got $typeName")
  }

  def asString(ctx: String): String = this match {
    case JsonString(s) => s
    case _ => throw new IllegalArgumentException(s"$ctx: expected JSON string, got $typeName")
  }

  /** A whole number a BIGINT holds, exactly. */
  def asLong(ctx: String): Long = this match {
    case n: JsonNumber => n.longValue.getOrElse(
      throw new IllegalArgumentException(s"$ctx: expected a whole number a BIGINT holds, got ${n.text}"))
    case _ => throw new IllegalArgumentException(s"$ctx: expected JSON number, got $typeName")
  }

  /** A scalar's text, for a string-keyed option bag (CSV options and the
    * like) whose values may be written as numbers or booleans: a string as
    * itself, a boolean as `true` or `false`, a whole number a BIGINT holds as
    * its digits (`1e3` as `1000`) and any other number as it was written, and
    * `null` as the empty string. */
  def stringValue: String = this match {
    case JsonString(s) => s
    case JsonBool(b)   => b.toString
    case n: JsonNumber => n.longValue.fold(n.text)(_.toString)
    case JsonNull      => ""
    case _ => throw new IllegalArgumentException(s"Cannot represent $typeName as a string scalar")
  }
}

case object JsonNull extends JsonValue
final case class JsonBool(value: Boolean) extends JsonValue
final case class JsonString(value: String) extends JsonValue
final case class JsonArray(values: Vector[JsonValue]) extends JsonValue

/** A number, as its text was written: RFC 8259's grammar, which [[Json.parse]]
  * has checked, read exactly. */
final case class JsonNumber(text: String) extends JsonValue {
  /** The number, when it is whole and a BIGINT holds it: `12`, `1.0` and
    * `1.2e1` are 12, 1 and 12; `1.5`, `1e19` and `-1e-5` are none. Judged by
    * its digits before an integer is made, so an exponent of any length is
    * read at once. */
  def longValue: Option[Long] =
    try {
      val d = new java.math.BigDecimal(text)
      if (d.signum == 0) Some(0L)
      else if (d.precision.toLong - d.scale > 19) None
      else Some(d.longValueExact)
    } catch { case _: ArithmeticException | _: NumberFormatException => None }
}

final case class JsonObject(fields: VectorMap[String, JsonValue]) extends JsonValue {

  def get(key: String): Option[JsonValue] = fields.get(key)

  /** The value of `key`, which must be there. */
  def field(key: String, ctx: String): JsonValue =
    fields.getOrElse(key, throw new IllegalArgumentException(s"$ctx: missing required field '$key'"))

  def requiredString(key: String, ctx: String): String = fields.get(key) match {
    case Some(JsonString(s)) => s
    case Some(other) => throw new IllegalArgumentException(s"$ctx: expected string for '$key', got ${other.typeName}")
    case None => throw new IllegalArgumentException(s"$ctx: missing required field '$key'")
  }

  def optString(key: String, ctx: String): Option[String] = fields.get(key).flatMap {
    case JsonNull      => None
    case JsonString(s) => Some(s)
    case other => throw new IllegalArgumentException(s"$ctx: expected string for '$key', got ${other.typeName}")
  }

  def optBool(key: String, ctx: String): Option[Boolean] = fields.get(key).flatMap {
    case JsonNull    => None
    case JsonBool(b) => Some(b)
    case other => throw new IllegalArgumentException(s"$ctx: expected boolean for '$key', got ${other.typeName}")
  }

  /** An object of scalars as a flat `Map[String, String]` ([[JsonValue.stringValue]]);
    * a nested object or array is refused naming it. */
  def optStringMap(key: String, ctx: String): Option[Map[String, String]] =
    fields.get(key).flatMap {
      case JsonNull => None
      case JsonObject(fs) =>
        Some(Map.from(fs.iterator.map { case (k, v) =>
          if (v.isInstanceOf[JsonObject] || v.isInstanceOf[JsonArray])
            throw new IllegalArgumentException(s"$ctx: '$key.$k' must be a scalar, got ${v.typeName}")
          k -> v.stringValue
        }))
      case other => throw new IllegalArgumentException(s"$ctx: expected object for '$key', got ${other.typeName}")
    }
}

object JsonObject {
  def apply(fields: (String, JsonValue)*): JsonObject = JsonObject(VectorMap(fields: _*))
}

/** The one JSON reader and writer: a job's `config.json` and `output.json`,
  * its run records (`_run.json`, `job.json`) and a task's `_perf.json` are
  * read by [[parse]] and written through [[escape]] or [[write]].
  *
  * [[parse]] reads RFC 8259's grammar and nothing else: no comments, no
  * trailing comma, no `NaN`, a number with no leading zero or plus sign and
  * digits on both sides of its point, a string with no control character
  * written raw and `\u` followed by four hex digits. A string may hold half
  * a surrogate pair, as `\uD800`, which the writer escapes so (a name may
  * hold one) and the grammar allows. Every refusal is `JSON parse error at
  * position N: ...`, N the character it found wrong, in the parser's own
  * words, and nesting deeper than [[MaxDepth]] is one, as SQL nesting past
  * its limit is (plans/robustness/14), where 200,000 `[` overflowed the
  * stack. Two parsers read JSON before, the job module's and the metrics'
  * own, which had parted: one refused a duplicate key and the other kept the
  * last, and errors came out in Java's words (`multiple points`,
  * `For input string: "ZZZZ" under radix 16`); `"\u-001"` was read as U+FFFF
  * (plans/testing/24, decision 1). */
object Json {

  /** The deepest a document nests, in arrays and objects. */
  val MaxDepth: Int = 512

  def parse(input: String): JsonValue = {
    val parser = new JsonParser(input)
    parser.skipWs()
    val v = parser.parseValue(0)
    parser.skipWs()
    if (!parser.atEnd) throw parser.error(s"text follows the value: ${parser.shown}")
    v
  }

  /** `v` as JSON text on one line, which [[parse]] reads back as `v`. A
    * level of nesting is one frame of the stack, so a document at
    * [[MaxDepth]] is written on any thread [[parse]] reads it on. */
  def write(v: JsonValue): String = {
    val sb = new java.lang.StringBuilder
    def go(v: JsonValue): Unit = v match {
      case JsonNull => sb.append("null")
      case JsonBool(b) => sb.append(b)
      case JsonNumber(text) => sb.append(text)
      case JsonString(s) => sb.append('"').append(escape(s)).append('"')
      case JsonArray(values) =>
        sb.append('[')
        var i = 0
        while (i < values.length) {
          if (i > 0) sb.append(',')
          go(values(i))
          i += 1
        }
        sb.append(']')
      case JsonObject(fields) =>
        sb.append('{')
        val it = fields.iterator
        var first = true
        while (it.hasNext) {
          val (k, x) = it.next()
          if (!first) sb.append(',')
          first = false
          sb.append('"').append(escape(k)).append("\":")
          go(x)
        }
        sb.append('}')
    }
    go(v)
    sb.toString
  }

  /** The text between the quotes of a JSON string holding `s`, which [[parse]]
    * reads back as `s`: quote, backslash, newline, carriage return and tab
    * escaped by name, every other control character and every surrogate not in
    * a pair as a hex escape, the rest as itself. Half a surrogate pair is a
    * character UTF-8 cannot encode, so written raw it fails the write of the
    * whole file. Every JSON file the product writes goes through here. */
  def escape(s: String): String = {
    val sb = new java.lang.StringBuilder(s.length + 8)
    var i = 0
    while (i < s.length) {
      val c = s.charAt(i)
      c match {
        case '"'           => sb.append("\\\"")
        case '\\'          => sb.append("\\\\")
        case '\n'          => sb.append("\\n")
        case '\r'          => sb.append("\\r")
        case '\t'          => sb.append("\\t")
        case c if c < 0x20 => hex(sb, c)
        case c if Character.isHighSurrogate(c) && i + 1 < s.length && Character.isLowSurrogate(s.charAt(i + 1)) =>
          sb.append(c).append(s.charAt(i + 1))
          i += 1
        case c if Character.isSurrogate(c) => hex(sb, c)
        case c             => sb.append(c)
      }
      i += 1
    }
    sb.toString
  }

  /** `values` as a JSON array of strings, on one line. */
  def stringArray(values: Seq[String]): String =
    values.iterator.map(v => "\"" + escape(v) + "\"").mkString("[", ", ", "]")

  /** `map` as a JSON object of strings, on one line, its keys sorted so a
    * record reads the same from run to run. */
  def stringMap(map: Map[String, String]): String =
    map.toSeq.sortBy(_._1).iterator.map { case (k, v) => "\"" + escape(k) + "\": \"" + escape(v) + "\"" }
      .mkString("{", ", ", "}")

  private def hex(sb: java.lang.StringBuilder, c: Char): Unit =
    sb.append('\\').append('u').append("%04x".formatLocal(Locale.ROOT, c.toInt))
}

private final class JsonParser(input: String) {
  private var pos: Int = 0

  def atEnd: Boolean = pos >= input.length

  /** The character at the position, as a message shows it. */
  def shown: String = shownAt(pos)

  /** The character at `at`, as a message shows it: a printable ASCII one
    * quoted, any other by its code. */
  def shownAt(at: Int): String =
    if (at >= input.length) "the end of the text"
    else {
      val c = input.charAt(at)
      if (c >= 0x20 && c < 0x7f) s"'$c'" else "U+%04X".formatLocal(Locale.ROOT, c.toInt)
    }

  def parseValue(depth: Int): JsonValue = {
    skipWs()
    if (atEnd) throw error("the text ends where a value was expected")
    input.charAt(pos) match {
      case '{' => parseObject(depth + 1)
      case '[' => parseArray(depth + 1)
      case '"' => JsonString(parseString())
      case 't' => literal("true"); JsonBool(true)
      case 'f' => literal("false"); JsonBool(false)
      case 'n' => literal("null"); JsonNull
      case c if c == '-' || (c >= '0' && c <= '9') => parseNumber()
      case _ => throw error(s"expected a value (an object, an array, a string, a number, true, false or null), found $shown")
    }
  }

  private def nest(depth: Int): Unit =
    if (depth > Json.MaxDepth) throw error(s"the text nests arrays and objects deeper than ${Json.MaxDepth} levels")

  private def parseObject(depth: Int): JsonObject = {
    nest(depth)
    pos += 1 // '{'
    val fields = VectorMap.newBuilder[String, JsonValue]
    val seen = scala.collection.mutable.HashSet.empty[String]
    skipWs()
    if (!atEnd && input.charAt(pos) == '}') { pos += 1; return JsonObject(fields.result()) }
    while (true) {
      skipWs()
      if (atEnd || input.charAt(pos) != '"') throw error(s"expected an object's key, a string, found $shown")
      val keyAt = pos
      val key = parseString()
      // A key written twice in one object is a mistake whichever value was
      // meant, and the second used to replace the first unsaid
      // (plans/robustness/27).
      if (!seen.add(key)) { pos = keyAt; throw error("the key \"" + Json.escape(key) + "\" is written twice in one object") }
      skipWs()
      if (atEnd || input.charAt(pos) != ':') throw error(s"expected ':' after an object's key, found $shown")
      pos += 1
      fields += key -> parseValue(depth)
      skipWs()
      if (atEnd) throw error("the text ends inside an object")
      input.charAt(pos) match {
        case ',' => pos += 1
        case '}' => pos += 1; return JsonObject(fields.result())
        case _   => throw error(s"expected ',' or '}' after an object's value, found $shown")
      }
    }
    throw new IllegalStateException("unreachable")
  }

  private def parseArray(depth: Int): JsonArray = {
    nest(depth)
    pos += 1 // '['
    val values = Vector.newBuilder[JsonValue]
    skipWs()
    if (!atEnd && input.charAt(pos) == ']') { pos += 1; return JsonArray(values.result()) }
    while (true) {
      values += parseValue(depth)
      skipWs()
      if (atEnd) throw error("the text ends inside an array")
      input.charAt(pos) match {
        case ',' => pos += 1
        case ']' => pos += 1; return JsonArray(values.result())
        case _   => throw error(s"expected ',' or ']' after an array's value, found $shown")
      }
    }
    throw new IllegalStateException("unreachable")
  }

  private def parseString(): String = {
    val open = pos
    pos += 1 // '"'
    val sb = new java.lang.StringBuilder()
    while (true) {
      if (atEnd) { pos = open; throw error("the string that opens here is never closed") }
      val c = input.charAt(pos)
      if (c == '"') { pos += 1; return sb.toString }
      if (c < 0x20) throw error(s"a string holds the control character $shown, which JSON writes escaped")
      pos += 1
      if (c != '\\') sb.append(c)
      else {
        if (atEnd) { pos = open; throw error("the string that opens here is never closed") }
        val esc = input.charAt(pos)
        esc match {
          case '"'  => sb.append('"')
          case '\\' => sb.append('\\')
          case '/'  => sb.append('/')
          case 'b'  => sb.append('\b')
          case 'f'  => sb.append('\f')
          case 'n'  => sb.append('\n')
          case 'r'  => sb.append('\r')
          case 't'  => sb.append('\t')
          case 'u'  =>
            var code = 0
            var k = 1
            while (k <= 4) {
              val h = if (pos + k < input.length) hexDigit(input.charAt(pos + k)) else -1
              if (h < 0) { pos -= 1; throw error("a \\u escape is not followed by four hex digits") }
              code = code * 16 + h
              k += 1
            }
            sb.append(code.toChar)
            pos += 4
          case _ =>
            pos -= 1
            throw error(s"a backslash in a string is followed by ${shownAt(pos + 1)}, which starts no escape JSON has")
        }
        pos += 1
      }
    }
    throw new IllegalStateException("unreachable")
  }

  /** The value of an ASCII hex digit, or -1. */
  private def hexDigit(c: Char): Int =
    if (c >= '0' && c <= '9') c - '0'
    else if (c >= 'a' && c <= 'f') c - 'a' + 10
    else if (c >= 'A' && c <= 'F') c - 'A' + 10
    else -1

  private def isDigit(c: Char): Boolean = c >= '0' && c <= '9'

  private def digits(): Int = {
    val start = pos
    while (!atEnd && isDigit(input.charAt(pos))) pos += 1
    pos - start
  }

  private def parseNumber(): JsonNumber = {
    val start = pos
    if (input.charAt(pos) == '-') pos += 1
    if (atEnd || !isDigit(input.charAt(pos))) throw error(s"a number's minus sign is followed by $shown, not a digit")
    if (input.charAt(pos) == '0') {
      pos += 1
      if (!atEnd && isDigit(input.charAt(pos))) throw error("a number's integer part starts with 0, and JSON writes no leading zero")
    } else { val _ = digits() }
    if (!atEnd && input.charAt(pos) == '.') {
      pos += 1
      if (digits() == 0) throw error(s"a number's point is followed by $shown, not a digit")
    }
    if (!atEnd && (input.charAt(pos) == 'e' || input.charAt(pos) == 'E')) {
      pos += 1
      if (!atEnd && (input.charAt(pos) == '+' || input.charAt(pos) == '-')) pos += 1
      if (digits() == 0) throw error(s"a number's exponent is followed by $shown, not a digit")
    }
    JsonNumber(input.substring(start, pos))
  }

  private def literal(text: String): Unit = {
    if (!input.startsWith(text, pos)) throw error(s"expected a value (an object, an array, a string, a number, true, false or null), found $shown")
    pos += text.length
  }

  def skipWs(): Unit =
    while (!atEnd && { val c = input.charAt(pos); c == ' ' || c == '\t' || c == '\n' || c == '\r' }) pos += 1

  /** The refusal at the position reached, for its caller to throw. */
  def error(msg: String): IllegalArgumentException =
    new IllegalArgumentException(s"JSON parse error at position $pos: $msg")
}

package com.transformer.gui

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path}
import scala.jdk.CollectionConverters._

/** A case of the vim engine's corpus (src/test/data/vim/README.md): a text and
  * a cursor, keys, and what Neovim left after them.
  *
  * A corpus file is UTF-8 text, one case a line, its fields separated by tabs,
  * and `#` lines of comment before them, the first ones its header. Fields:
  *
  *   1. `id`: `g<seed>` for a case [[com.transformer.fuzz.VimKeyGen]] drew,
  *      `vscodevim:<file>:<n>` for one of VSCodeVim's tests.
  *   2. the text before, with `|` at the cursor ([[mark]]);
  *   3. the keys, in vim's notation as `VimKey.render` writes them;
  *   4. the text after, with `|` at the cursor;
  *   5. the mode after: `n`, `no` (an operator waiting), `i`, `R`, `c`, or
  *      `v:<anchor>` and `V:<anchor>`, the selection's other end as an offset
  *      into the text after;
  *   6. `bell` when Neovim rang its bell at least once, `-` when not;
  *   7. `-`, or the id of the row of docs/gotchas.md's vim ledger by which
  *      the engine answers otherwise;
  *   8. and on: a register the keys name, `<name>=` when it is empty, or
  *      `<name>=v:<text>` (characters) and `<name>=V:<text>` (lines); and for
  *      one of VSCodeVim's cases, `vscodevim=<text after>` and
  *      `vscodevim-mode=<mode>`, the answer its test gives.
  *
  * Text in a field is escaped: `\\` a backslash, `\|` a bar, `\n` a line
  * break, `\t` a tab, `\x{hh}` any other character outside printable ASCII.
  */
final case class VimCase(
    id: String,
    before: String,
    cursor: Int,
    keys: String,
    after: String,
    afterCursor: Int,
    mode: String,
    anchor: Option[Int],
    bell: Boolean,
    decision: Option[String],
    registers: Vector[(Char, Option[(String, Boolean)])],
    extra: Vector[(String, String)]) {

  def line: String = {
    val modeField = anchor.map(a => s"$mode:$a").getOrElse(mode)
    val regs = registers.map {
      case (r, None) => s"$r="
      case (r, Some((text, lines))) => s"$r=${if (lines) "V" else "v"}:${VimCases.escape(text)}"
    }
    (Vector(id, VimCases.mark(before, cursor), keys, VimCases.mark(after, afterCursor), modeField,
      if (bell) "bell" else "-", decision.getOrElse("-")) ++ regs ++ extra.map { case (k, v) => s"$k=$v" })
      .mkString("\t")
  }
}

object VimCases {

  def escape(s: String): String = {
    val sb = new StringBuilder
    s.foreach {
      case '\\' => sb.append("\\\\")
      case '|' => sb.append("\\|")
      case '\n' => sb.append("\\n")
      case '\t' => sb.append("\\t")
      case c if c < 0x20 || c > 0x7e => sb.append("\\x{").append(Integer.toHexString(c)).append('}')
      case c => sb.append(c)
    }
    sb.toString
  }

  /** The text of an escaped field, and where its unescaped `|` stood, if it
    * holds one. */
  def unescape(s: String): (String, Option[Int]) = {
    val sb = new StringBuilder
    var bar: Option[Int] = None
    var i = 0
    while (i < s.length) {
      val c = s.charAt(i)
      if (c == '\\' && i + 1 < s.length) {
        s.charAt(i + 1) match {
          case '\\' => sb.append('\\'); i += 2
          case '|' => sb.append('|'); i += 2
          case 'n' => sb.append('\n'); i += 2
          case 't' => sb.append('\t'); i += 2
          case 'x' if i + 2 < s.length && s.charAt(i + 2) == '{' =>
            val close = s.indexOf('}', i + 3)
            require(close > 0, s"an unclosed \\x{ in '$s'")
            sb.append(Integer.parseInt(s.substring(i + 3, close), 16).toChar)
            i = close + 1
          case other => throw new IllegalArgumentException(s"an unknown escape \\$other in '$s'")
        }
      } else if (c == '|') {
        require(bar.isEmpty, s"two cursors in '$s'")
        bar = Some(sb.length)
        i += 1
      } else {
        sb.append(c)
        i += 1
      }
    }
    (sb.toString, bar)
  }

  /** `text` with `|` at `cursor`, escaped. */
  def mark(text: String, cursor: Int): String = escape(text.substring(0, cursor)) + "|" + escape(text.substring(cursor))

  private def unmark(field: String, what: String): (String, Int) = {
    val (text, bar) = unescape(field)
    (text, bar.getOrElse(throw new IllegalArgumentException(s"$what '$field' has no cursor")))
  }

  def parse(line: String): VimCase = {
    val f = line.split("\t", -1).toVector
    require(f.length >= 7, s"a case needs seven fields at least: '$line'")
    val (before, cursor) = unmark(f(1), "the text before")
    val (after, afterCursor) = unmark(f(3), "the text after")
    val (mode, anchor) = f(4).indexOf(':') match {
      case -1 => (f(4), None)
      case k => (f(4).substring(0, k), Some(f(4).substring(k + 1).toInt))
    }
    require(Set("n", "no", "i", "R", "c", "v", "V").contains(mode), s"an unknown mode '${f(4)}' in '$line'")
    require(f(5) == "bell" || f(5) == "-", s"the bell field is '${f(5)}' in '$line'")
    val (regs, extra) = f.drop(7).partition(x => x.length >= 2 && x.charAt(1) == '=')
    VimCase(
      id = f(0), before = before, cursor = cursor, keys = f(2), after = after, afterCursor = afterCursor,
      mode = mode, anchor = anchor, bell = f(5) == "bell", decision = Some(f(6)).filter(_ != "-"),
      registers = regs.map { r =>
        val name = r.charAt(0)
        val value = r.substring(2)
        if (value.isEmpty) (name, None)
        else {
          require(value.startsWith("v:") || value.startsWith("V:"), s"register '$r' in '$line'")
          (name, Some((unescape(value.substring(2))._1, value.charAt(0) == 'V')))
        }
      },
      extra = extra.map { x =>
        val eq = x.indexOf('=')
        require(eq > 0, s"a field '$x' that is no register and no key=value in '$line'")
        (x.substring(0, eq), x.substring(eq + 1))
      })
  }

  /** A corpus file's header (its first comment lines) and its cases. */
  def read(path: Path): (Vector[String], Vector[VimCase]) = {
    val lines = Files.readAllLines(path, StandardCharsets.UTF_8).asScala.toVector
    val header = lines.takeWhile(_.startsWith("#"))
    val cases = lines.drop(header.length).filter(l => l.nonEmpty && !l.startsWith("#")).map(parse)
    (header, cases)
  }

  def write(path: Path, header: Seq[String], cases: Seq[VimCase]): Unit = {
    val text = (header ++ cases.map(_.line)).mkString("", "\n", "\n")
    Files.write(path, text.getBytes(StandardCharsets.UTF_8))
  }

  /** The registers worth reading back after `keys`: the unnamed one and each
    * a `"x` names (a capital one by its own name), but none a `q` records
    * into, whose keys Neovim and the engine write down differently. */
  def namedRegisters(keys: String): Vector[Char] = {
    val named = "\"([A-Za-z0-9+*\\-])".r.findAllMatchIn(keys).map(_.group(1).charAt(0).toLower).toSet
    val recorded = "q([a-zA-Z0-9])".r.findAllMatchIn(keys).map(_.group(1).charAt(0).toLower).toSet
    ('"' +: (named -- recorded).toVector.sorted).distinct
  }
}

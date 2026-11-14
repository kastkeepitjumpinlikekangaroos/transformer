package com.transformer.gui

import java.util.regex.{Pattern, PatternSyntaxException}

/** The text arithmetic the vim engine moves and edits by: lines, words,
  * paragraphs, brackets, quoted strings and searches over one string, with
  * every position a character offset. Pure functions with no state.
  *
  * A line ends at its `\n`, which belongs to it, so a position on a `\n` is the
  * end of that line. Text ending in `\n` has an empty last line after it, as
  * the editor shows.
  */
private[gui] object VimText {

  /** A span of text a text object covers. Charwise, `end` is exclusive.
    * Linewise, `start` and `end` are the starts of the first and the last line
    * it covers. */
  final case class Span(start: Int, end: Int, linewise: Boolean)

  // ---- lines ----

  def lineStart(t: String, pos: Int): Int = {
    val p = math.min(math.max(pos, 0), t.length)
    if (p == 0) 0 else t.lastIndexOf('\n', p - 1) + 1
  }

  def lineEnd(t: String, pos: Int): Int = {
    val i = t.indexOf('\n', math.max(pos, 0))
    if (i < 0) t.length else i
  }

  def lineOf(t: String, pos: Int): Int = {
    var n = 0
    var i = 0
    val end = math.min(pos, t.length)
    while (i < end) {
      if (t.charAt(i) == '\n') n += 1
      i += 1
    }
    n
  }

  def lineCount(t: String): Int = lineOf(t, t.length) + 1

  /** The start of line `line`, clamped to the first and the last line. */
  def lineStartOf(t: String, line: Int): Int = {
    if (line <= 0) return 0
    var n = 0
    var i = 0
    while (i < t.length) {
      if (t.charAt(i) == '\n') {
        n += 1
        if (n == line) return i + 1
      }
      i += 1
    }
    lineStart(t, t.length)
  }

  def column(t: String, pos: Int): Int = pos - lineStart(t, pos)

  def hasNextLine(t: String, pos: Int): Boolean = lineEnd(t, pos) < t.length
  def nextLineStart(t: String, pos: Int): Int = lineEnd(t, pos) + 1
  def prevLineStart(t: String, pos: Int): Int = lineStart(t, lineStart(t, pos) - 1)

  def isEmptyLine(t: String, pos: Int): Boolean = lineStart(t, pos) == lineEnd(t, pos)

  def isBlank(c: Char): Boolean = c == ' ' || c == '\t'

  /** The first character of the line that is not a space or a tab, or the
    * line's end when there is none. */
  def firstNonBlank(t: String, pos: Int): Int = {
    val e = lineEnd(t, pos)
    var p = lineStart(t, pos)
    while (p < e && isBlank(t.charAt(p))) p += 1
    p
  }

  /** The last character of the line that is not a space or a tab, or the
    * line's start when there is none. */
  def lastNonBlank(t: String, pos: Int): Int = {
    val s = lineStart(t, pos)
    var p = lineEnd(t, pos) - 1
    while (p > s && isBlank(t.charAt(p))) p -= 1
    math.max(p, s)
  }

  /** The leading spaces and tabs of the line. */
  def indentOf(t: String, pos: Int): String =
    t.substring(lineStart(t, pos), firstNonBlank(t, pos))

  /** Where a cursor that sits on a character goes for `pos`: on the line's
    * last character at most, or the line's start when the line is empty. */
  def onChar(t: String, pos: Int): Int = {
    val p = math.min(math.max(pos, 0), t.length)
    val s = lineStart(t, p)
    val e = lineEnd(t, p)
    if (e == s) s else math.min(p, e - 1)
  }

  /** Columns a tab reaches to the next multiple of, on screen and in indent. */
  val TabStop: Int = 8

  private def nextColumn(c: Char, col: Int): Int = if (c == '\t') (col / TabStop + 1) * TabStop else col + 1

  /** The screen column the character at `pos` starts at. */
  def virtualColumn(t: String, pos: Int): Int = {
    var col = 0
    var i = lineStart(t, pos)
    while (i < pos && i < t.length) {
      col = nextColumn(t.charAt(i), col)
      i += 1
    }
    col
  }

  /** The column `j` and `k` aim for from `pos`: its screen column, or on a
    * tab the tab's last column, where vim shows the cursor. */
  def cursorColumn(t: String, pos: Int): Int =
    if (pos < t.length && t.charAt(pos) == '\t') nextColumn('\t', virtualColumn(t, pos)) - 1
    else virtualColumn(t, pos)

  /** The character on the line holding `pos` that covers screen column
    * `column`, or the line's last character when the line is shorter. */
  def atColumn(t: String, pos: Int, column: Int): Int = {
    val s = lineStart(t, pos)
    val e = lineEnd(t, pos)
    if (e == s) return s
    if (column == Int.MaxValue) return e - 1
    var col = 0
    var i = s
    while (i < e) {
      val next = nextColumn(t.charAt(i), col)
      if (column < next) return i
      col = next
      i += 1
    }
    e - 1
  }

  // ---- words ----

  /** vim's character class: 0 for blank (space, tab, line break), 2 for a
    * keyword character (a letter, a digit, `_`), 1 for anything else. A WORD
    * has two: blank, and not. */
  def charClass(c: Char, big: Boolean): Int =
    if (c == ' ' || c == '\t' || c == '\n' || c == '\r') 0
    else if (big) 1
    else if (Character.isLetterOrDigit(c) || c == '_') 2
    else 1

  def isKeywordChar(c: Char): Boolean = charClass(c, big = false) == 2

  /** True when `pos` starts an empty line, which the word motions treat as a
    * word of its own. */
  private def emptyLineAt(t: String, pos: Int): Boolean =
    (pos == t.length || t.charAt(pos) == '\n') && (pos == 0 || t.charAt(pos - 1) == '\n')

  /** `w`: the start of the next word, or the end of the text. */
  def wordForward(t: String, pos: Int, big: Boolean): Int = {
    val n = t.length
    if (pos >= n) return n
    var p = pos
    val sc = charClass(t.charAt(p), big)
    if (sc != 0) while (p < n && charClass(t.charAt(p), big) == sc) p += 1
    while (p < n && charClass(t.charAt(p), big) == 0) {
      if (p != pos && emptyLineAt(t, p)) return p
      p += 1
    }
    p
  }

  /** `b`: the start of this word, or of the one before when already there. */
  def wordBackward(t: String, pos: Int, big: Boolean): Int = {
    if (pos <= 0) return 0
    var p = math.min(pos, t.length) - 1
    while (charClass(t.charAt(p), big) == 0) {
      if (emptyLineAt(t, p)) return p
      if (p == 0) return 0
      p -= 1
    }
    val c = charClass(t.charAt(p), big)
    while (p > 0 && charClass(t.charAt(p - 1), big) == c) p -= 1
    p
  }

  /** `e`: the end of this word, or of the next one when already there. Stays
    * at `pos` when no word follows. */
  def wordEnd(t: String, pos: Int, big: Boolean): Int = {
    val n = t.length
    if (pos >= n - 1) return pos
    val sc = charClass(t.charAt(pos), big)
    var p = pos + 1
    if (sc != 0 && charClass(t.charAt(p), big) == sc) {
      while (p < n && charClass(t.charAt(p), big) == sc) p += 1
      return p - 1
    }
    while (p < n && charClass(t.charAt(p), big) == 0) p += 1
    if (p >= n) return pos
    val c = charClass(t.charAt(p), big)
    while (p < n && charClass(t.charAt(p), big) == c) p += 1
    p - 1
  }

  /** `ge`: the end of the word before this one. */
  def wordEndBackward(t: String, pos: Int, big: Boolean): Int = {
    if (pos <= 0) return 0
    var p = math.min(pos, t.length)
    val sc = if (p < t.length) charClass(t.charAt(p), big) else 0
    p -= 1
    if (sc != 0) {
      while (p > 0 && charClass(t.charAt(p), big) == sc) p -= 1
      if (p == 0 && charClass(t.charAt(0), big) == sc) return 0
    }
    while (charClass(t.charAt(p), big) == 0) {
      if (emptyLineAt(t, p)) return p
      if (p == 0) return 0
      p -= 1
    }
    p
  }

  /** The keyword under or after `pos` on its line, as a charwise span, for
    * `*` and `#`. */
  def keywordAt(t: String, pos: Int): Option[(Int, Int)] = {
    val e = lineEnd(t, pos)
    var p = math.max(pos, lineStart(t, pos))
    while (p < e && !isKeywordChar(t.charAt(p))) p += 1
    if (p >= e) return None
    var s = p
    while (s > 0 && isKeywordChar(t.charAt(s - 1)) && t.charAt(s - 1) != '\n') s -= 1
    var end = p
    while (end < e && isKeywordChar(t.charAt(end))) end += 1
    Some((s, end))
  }

  // ---- paragraphs ----

  /** `}`: the `count`-th empty line after a line of text, or the end of the
    * text when the last count runs out there. None when an earlier count
    * runs out, as vim fails it. */
  def paragraphForward(t: String, pos: Int, count: Int): Option[Int] =
    paragraphLine(t, lineOf(t, pos), count, 1).map { line =>
      val ls = lineStartOf(t, line)
      if (line == lineCount(t) - 1 && !isEmptyLine(t, ls)) t.length else ls
    }

  /** `{`: the `count`-th empty line before a line of text, or the start of
    * the text when the last count runs out there. None when an earlier count
    * runs out. */
  def paragraphBackward(t: String, pos: Int, count: Int): Option[Int] =
    paragraphLine(t, lineOf(t, pos), count, -1).map(lineStartOf(t, _))

  /** vim's findpar: from `line`, `count` times, past a line of text to the
    * next empty one in direction `dir`, stopping at the first or the last
    * line on the last count and failing on an earlier one. */
  private def paragraphLine(t: String, line: Int, count: Int, dir: Int): Option[Int] = {
    val last = lineCount(t) - 1
    var curr = line
    var left = count
    while (left > 0) {
      left -= 1
      var skipped = false
      var first = true
      var going = true
      while (going) {
        val empty = isEmptyLine(t, lineStartOf(t, curr))
        if (!empty) skipped = true
        if (!first && skipped && empty) going = false
        else if (curr + dir < 0 || curr + dir > last) {
          if (left > 0) return None
          going = false
        } else curr += dir
        first = false
      }
    }
    Some(curr)
  }

  // ---- characters in a line ----

  /** The `count`-th `c` after (or before) `pos` on its line. */
  def findInLine(t: String, pos: Int, c: Char, forward: Boolean, count: Int): Option[Int] = {
    val s = lineStart(t, pos)
    val e = lineEnd(t, pos)
    var p = pos
    var k = 0
    while (k < count) {
      if (forward) {
        p += 1
        while (p < e && t.charAt(p) != c) p += 1
        if (p >= e) return None
      } else {
        p -= 1
        while (p >= s && t.charAt(p) != c) p -= 1
        if (p < s) return None
      }
      k += 1
    }
    Some(p)
  }

  // ---- brackets ----

  private val Brackets = "()[]{}"

  /** `%`: the bracket matching the one under or after `pos` on its line. */
  def matchPair(t: String, pos: Int): Option[Int] = {
    val e = lineEnd(t, pos)
    var p = pos
    while (p < e && Brackets.indexOf(t.charAt(p)) < 0) p += 1
    if (p >= e) return None
    val i = Brackets.indexOf(t.charAt(p))
    val open = Brackets.charAt(i - i % 2)
    val close = Brackets.charAt(i - i % 2 + 1)
    if (i % 2 == 0) closeOf(t, p, open, close) else openOf(t, p, open, close)
  }

  /** The `close` matching the `open` at `openPos`. */
  private def closeOf(t: String, openPos: Int, open: Char, close: Char): Option[Int] = {
    var depth = 0
    var q = openPos
    while (q < t.length) {
      val ch = t.charAt(q)
      if (ch == open) depth += 1
      else if (ch == close) {
        depth -= 1
        if (depth == 0) return Some(q)
      }
      q += 1
    }
    None
  }

  /** The `open` matching the `close` at `closePos`. */
  private def openOf(t: String, closePos: Int, open: Char, close: Char): Option[Int] =
    unmatchedOpenBefore(t, closePos, open, close)

  /** The nearest `open` before `from` that no `close` between closes. */
  private def unmatchedOpenBefore(t: String, from: Int, open: Char, close: Char): Option[Int] = {
    var depth = 0
    var q = from - 1
    while (q >= 0) {
      val ch = t.charAt(q)
      if (ch == close) depth += 1
      else if (ch == open) {
        if (depth == 0) return Some(q)
        depth -= 1
      }
      q -= 1
    }
    None
  }

  /** `i(` / `a(` and their kin: the `count`-th pair of brackets around `pos`,
    * with them or without; when no pair is around it, Neovim's next pair
    * after it, across lines, the `count`-th one in. When the open bracket
    * ends its line and the close bracket starts one, the inner span is the
    * lines between, linewise; when only the close bracket starts its line,
    * the inner span stops before that line, as in vim. At the end of the text
    * (an empty editor, or the empty line after a last line break) the search
    * starts at the last character. */
  def bracketObject(t: String, pos: Int, open: Char, close: Char, inner: Boolean, count: Int): Option[Span] = {
    val first =
      if (pos < t.length && t.charAt(pos) == open) Some(pos)
      else if (pos < t.length && t.charAt(pos) == close) unmatchedOpenBefore(t, pos, open, close)
      else unmatchedOpenBefore(t, math.min(pos + 1, t.length), open, close)
    val o = first match {
      case Some(around) =>
        var p = around
        var k = 1
        while (k < count) {
          p = unmatchedOpenBefore(t, p, open, close).getOrElse(return None)
          k += 1
        }
        p
      case None =>
        var p = pos
        var k = 0
        while (k < count) {
          p = openAfter(t, p, open, close).getOrElse(return None)
          k += 1
        }
        p
    }
    val c = closeOf(t, o, open, close).getOrElse(return None)
    if (!inner) return Some(Span(o, c + 1, linewise = false))
    val s = if (o + 1 < c && t.charAt(o + 1) == '\n') o + 2 else o + 1
    val closeLine = lineStart(t, c)
    val closeStartsLine = closeLine > o && (closeLine until c).forall(i => isBlank(t.charAt(i)))
    if (s > o + 1 && closeStartsLine && closeLine > s) Some(Span(s, lineStart(t, closeLine - 1), linewise = true))
    else if (closeStartsLine) Some(Span(s, math.max(s, closeLine - 1), linewise = false))
    else Some(Span(s, math.max(s, c), linewise = false))
  }

  /** The first `open` after `pos` that no `close` before it leaves the
    * cursor's block for (vim's findmatchlimit forward): None at a `close`
    * that closes a block the cursor is in, or past the end. */
  private def openAfter(t: String, pos: Int, open: Char, close: Char): Option[Int] = {
    var depth = 0
    var q = pos + 1
    while (q < t.length) {
      val ch = t.charAt(q)
      if (ch == close) depth += 1
      else if (ch == open) {
        if (depth == 0) return Some(q)
        depth -= 1
      }
      q += 1
    }
    None
  }

  // ---- quotes ----

  /** `i"` / `a"`: the quoted string on the line that holds `pos`, or the first
    * one after it. Quotes pair up from the start of the line. The `a` form
    * takes the white space after the string, or before it when none follows. */
  def quoteObject(t: String, pos: Int, quote: Char, inner: Boolean): Option[Span] = {
    val s = lineStart(t, pos)
    val e = lineEnd(t, pos)
    val quotes = (s until e).filter(i => t.charAt(i) == quote)
    val pairs = quotes.grouped(2).collect { case Seq(a, b) => (a, b) }.toVector
    val chosen = pairs.find { case (a, b) => a <= pos && pos <= b }.orElse(pairs.find(_._1 > pos))
    chosen.map { case (a, b) =>
      if (inner) Span(a + 1, b, linewise = false)
      else {
        var end = b + 1
        while (end < e && isBlank(t.charAt(end))) end += 1
        var start = a
        if (end == b + 1) while (start > s && isBlank(t.charAt(start - 1))) start -= 1
        Span(start, end, linewise = false)
      }
    }
  }

  // ---- words as objects ----

  /** Where a text object leaves the cursor in vim's terms: from `start` to
    * `end`, `end` included or not. In visual mode `start` is the selection's
    * new anchor and `end` its cursor. */
  final case class Reach(start: Int, end: Int, inclusive: Boolean)

  /** `iw` / `aw` (and `iW` / `aW`) as vim's current_word finds them: the
    * word, or run of white space or of punctuation, under the cursor, and
    * `count` - 1 more after it, across lines; the `a` form takes the white
    * space after a word, or before it when none follows (not a line's
    * indent). In visual mode with a selection wider than a character
    * (`anchor` not the cursor), the selection grows by `count` objects
    * instead, toward the cursor's side. Where vim fails it (too few words
    * before the end of the text), Left of where its search stopped, which is
    * where vim leaves the cursor. */
  def wordObject(t: String, cursor: Int, anchor: Option[Int], big: Boolean, inner: Boolean, count: Int): Either[Int, Reach] =
    new WordWalk(t, cursor, big).current(anchor, include = !inner, count)

  /** vim's cursor movements over words (inc, dec, cls, fwd_word, end_word,
    * bck_word, bckend_word) on the flat text: a line's `\n` is where vim's
    * cursor sits past its last character, and the end of the text that of
    * the last line. */
  private final class WordWalk(t: String, var cur: Int, big: Boolean) {
    def col0: Boolean = cur == lineStart(t, cur)
    def lineEmpty: Boolean = col0 && (cur == t.length || t.charAt(cur) == '\n')
    def cls(): Int = if (cur >= t.length) 0 else charClass(t.charAt(cur), big)

    /** -1 at the end of the text, 1 onto the next line, 2 onto a line's end,
      * else 0. */
    def inc(): Int =
      if (cur >= t.length) -1
      else if (t.charAt(cur) == '\n') { cur += 1; 1 }
      else { cur += 1; if (cur >= t.length || t.charAt(cur) == '\n') 2 else 0 }

    /** -1 at the start of the text, 1 onto the line before's end, else 0. */
    def dec(): Int =
      if (cur == 0) -1
      else if (col0) { cur -= 1; 1 }
      else { cur -= 1; 0 }

    def incl(): Int = { val r = inc(); if (r >= 1 && !col0) inc() else r }
    def decl(): Int = { val r = dec(); if (r == 1 && !col0) dec() else r }
    def oneleft(): Boolean = if (col0) false else { cur -= 1; true }

    def backInLine(): Unit = {
      val sclass = cls()
      var going = true
      while (going && !col0) {
        val _ = dec()
        if (cls() != sclass) { val _ = inc(); going = false }
      }
    }

    /** True when the end of the text stopped it. */
    private def skipChars(cclass: Int, forward: Boolean): Boolean = {
      while (cls() == cclass) if ((if (forward) inc() else dec()) == -1) return true
      false
    }

    def fwdWord(eol: Boolean): Boolean = {
      val sclass = cls()
      val lastLine = lineEnd(t, cur) == t.length
      var i = inc()
      if (i == -1 || (i >= 1 && lastLine)) return false
      if (i >= 1 && eol) return true
      if (sclass != 0) {
        while (cls() == sclass) {
          i = inc()
          if (i == -1 || (i >= 1 && eol)) return true
        }
      }
      while (cls() == 0) {
        if (lineEmpty) return true
        i = inc()
        if (i == -1 || (i >= 1 && eol)) return true
      }
      true
    }

    def endWord(stop: Boolean): Boolean = {
      val sclass = cls()
      if (inc() == -1) return false
      if (cls() == sclass && sclass != 0) {
        if (skipChars(sclass, forward = true)) return false
      } else if (!stop || sclass == 0) {
        while (cls() == 0) {
          if (lineEmpty) return true
          if (inc() == -1) return false
        }
        if (skipChars(cls(), forward = true)) return false
      }
      val _ = dec()
      true
    }

    def bckWord(stop: Boolean): Boolean = {
      val sclass = cls()
      if (dec() == -1) return false
      if (!stop || sclass == cls() || sclass == 0) {
        while (cls() == 0) {
          if (lineEmpty) return true
          if (dec() == -1) return true
        }
        if (skipChars(cls(), forward = false)) return true
      }
      val _ = inc()
      true
    }

    def bckendWord(eol: Boolean): Boolean = {
      val sclass = cls()
      var i = dec()
      if (i == -1) return false
      if (eol && i == 1) return true
      if (sclass != 0) {
        while (cls() == sclass) {
          i = dec()
          if (i == -1 || (eol && i == 1)) return true
        }
      }
      while (cls() == 0) {
        if (lineEmpty) return true
        i = dec()
        if (i == -1 || (eol && i == 1)) return true
      }
      true
    }

    /** vim's current_word. */
    def current(anchor0: Option[Int], include: Boolean, count0: Int): Either[Int, Reach] = {
      var anchor = anchor0
      var count = count0
      var start = cur
      var inclusive = true
      var includeWhite = false
      if (anchor.isEmpty || anchor.contains(cur)) {
        backInLine()
        start = cur
        if ((cls() == 0) == include) {
          if (!endWord(stop = true)) return Left(cur)
        } else {
          val _ = fwdWord(eol = true)
          if (col0) { val _ = decl() } else { val _ = oneleft() }
          if (include) includeWhite = true
        }
        if (anchor.isDefined) anchor = Some(start)
        count -= 1
      }
      while (count > 0) {
        inclusive = true
        if (anchor.exists(cur < _)) {
          if (decl() == -1) return Left(cur)
          if (include != (cls() != 0)) { if (!bckWord(stop = true)) return Left(cur) }
          else {
            if (!bckendWord(eol = true)) return Left(cur)
            val _ = incl()
          }
        } else {
          if (incl() == -1) return Left(cur)
          if (include != (cls() == 0)) {
            if (!fwdWord(eol = true) && count > 1) return Left(cur)
            if (!oneleft()) inclusive = false
          } else if (!endWord(stop = true)) return Left(cur)
        }
        count -= 1
      }
      if (includeWhite && (cls() != 0 || (col0 && !inclusive))) {
        // No white space after: take the white space before, but not a
        // line's indent.
        val end = cur
        cur = start
        if (oneleft()) {
          backInLine()
          if (cls() == 0 && !col0) { if (anchor.isDefined) anchor = Some(cur) else start = cur }
        }
        cur = end
      }
      Right(Reach(anchor.getOrElse(start), cur, inclusive))
    }
  }

  // ---- paragraphs as objects ----

  /** What a paragraph object takes: lines `start` to `end`, whole; and, in
    * visual mode, whether the selection only grew (its anchor kept). `failed`
    * where vim fails it, which in visual mode can still move the cursor. */
  final case class Paragraphs(start: Int, end: Int, grown: Boolean, failed: Boolean)

  /** `ip` / `ap` as vim's current_par finds them, by line: the run of lines
    * around `line` that are all white (empty or blanks) or all not, `count`
    * of them; the `a` form takes the white lines after a paragraph (or, with
    * none after it, those before it). None where vim fails it: too few
    * paragraphs before the end of the text. In visual mode (`anchor`, the
    * selection's other line, and whether the mode is by lines) a selection
    * over more than one line, or a whole-line selection the object would not
    * grow, grows by `count` runs toward the cursor's side instead. */
  def paragraphObject(t: String, line: Int, anchor: Option[(Int, Boolean)], inner: Boolean, count: Int): Option[Paragraphs] = {
    val last = lineCount(t) - 1
    def white(l: Int): Boolean = { val ls = lineStartOf(t, l); firstNonBlank(t, ls) == lineEnd(t, ls) }
    def empty(l: Int): Boolean = isEmptyLine(t, lineStartOf(t, l))
    val include = !inner

    def extend(from: Int, to: Int): Paragraphs = {
      var startLine = from
      val dir = if (startLine < to) -1 else 1
      val edge = if (dir < 0) 0 else last
      var failed = false
      var i = count
      while (i > 0 && !failed) {
        i -= 1
        if (startLine == edge) failed = true
        else {
          var prevWhite: Option[Boolean] = None
          var k = 0
          var going = true
          while (k < 2 && going) {
            startLine += dir
            val isWhite = white(startLine)
            if (prevWhite.contains(isWhite)) { startLine -= dir; going = false }
            else {
              var walking = true
              while (walking) {
                if (startLine == edge) walking = false
                else if (isWhite != white(startLine + dir) || (!isWhite && empty(startLine + (if (dir > 0) 1 else 0)))) walking = false
                else startLine += dir
              }
              if (!include || startLine == edge) going = false
              prevWhite = Some(isWhite)
              k += 1
            }
          }
        }
      }
      Paragraphs(to, startLine, grown = true, failed = failed)
    }

    anchor match {
      case Some((a, _)) if a != line => return Some(extend(line, a))
      case _ => ()
    }
    var startLine = line
    val whiteInFront = white(startLine)
    var walking = true
    while (startLine > 0 && walking) {
      if (whiteInFront) { if (!white(startLine - 1)) walking = false }
      else if (white(startLine - 1) || empty(startLine)) walking = false
      if (walking) startLine -= 1
    }
    var endLine = startLine
    while (endLine <= last && white(endLine)) endLine += 1
    endLine -= 1
    var i = count
    if (!include && whiteInFront) i -= 1
    var doWhite = false
    var stop = false
    while (i > 0 && !stop) {
      i -= 1
      if (endLine == last) return None
      if (!include) doWhite = white(endLine + 1)
      if (include || !doWhite) {
        endLine += 1
        while (endLine < last && !white(endLine + 1) && !empty(endLine + 1)) endLine += 1
      }
      if (i == 0 && whiteInFront && include) stop = true
      else if (include || doWhite) while (endLine < last && white(endLine + 1)) endLine += 1
    }
    if (!whiteInFront && !white(endLine) && include) while (startLine > 0 && white(startLine - 1)) startLine -= 1
    anchor match {
      // A whole-line selection the object would not grow grows instead.
      case Some((a, true)) if startLine == line => Some(extend(line, a))
      case _ => Some(Paragraphs(startLine, endLine, grown = false, failed = false))
    }
  }

  // ---- search ----

  /** A vim search pattern as a java regex. Vim's magic syntax is translated
    * (`\(`, `\|`, `\+`, `\?`, `\{n,m}` and `\<` `\>` are special, and a bare
    * `(`, `|`, `+`, `?`, `{` is literal), `\c` anywhere makes the search ignore
    * case, and a pattern java cannot compile is searched for as literal
    * text. */
  def compilePattern(vimPattern: String): Pattern = {
    val (regex, ignoreCase) = translate(vimPattern)
    val flags = if (ignoreCase) Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE else 0
    try Pattern.compile(regex, flags | Pattern.MULTILINE)
    catch {
      case _: PatternSyntaxException =>
        Pattern.compile(Pattern.quote(vimPattern.replace("\\c", "").replace("\\C", "")), flags)
    }
  }

  private def translate(vim: String): (String, Boolean) = {
    val sb = new StringBuilder
    var ignoreCase = false
    var inBrace = false
    var i = 0
    while (i < vim.length) {
      val c = vim.charAt(i)
      if (c == '\\' && i + 1 < vim.length) {
        val d = vim.charAt(i + 1)
        d match {
          case '(' | ')' | '|' | '+' | '?' => sb.append(d)
          case '=' => sb.append('?')
          case '{' => sb.append('{'); inBrace = true
          case '}' => sb.append('}'); inBrace = false
          case '<' | '>' => sb.append("\\b")
          case 'c' => ignoreCase = true
          case 'C' => ignoreCase = false
          case 's' | 'S' | 'd' | 'D' | 'w' | 'W' | 'n' | 't' | 'r' => sb.append('\\'); sb.append(d)
          case 'a' => sb.append("[A-Za-z]")
          case 'l' => sb.append("[a-z]")
          case 'u' => sb.append("[A-Z]")
          case 'x' => sb.append("[0-9A-Fa-f]")
          case other => sb.append(Pattern.quote(other.toString))
        }
        i += 2
      } else {
        c match {
          case '(' | ')' | '|' | '+' | '?' | '{' => sb.append('\\'); sb.append(c)
          case '}' =>
            if (inBrace) { sb.append('}'); inBrace = false }
            else sb.append("\\}")
          case other => sb.append(other)
        }
        i += 1
      }
    }
    (sb.toString, ignoreCase)
  }

  /** The start of the next match after `from` (forward) or the last one
    * before it (backward), wrapping around the end of the text. The flag says
    * whether the search wrapped. */
  def search(t: String, pattern: Pattern, from: Int, forward: Boolean): Option[(Int, Boolean)] = {
    val m = pattern.matcher(t)
    if (forward) {
      if (from + 1 <= t.length && m.find(from + 1)) Some((m.start, false))
      else if (m.find(0) && m.start <= from) Some((m.start, true))
      else None
    } else {
      var before = -1
      var last = -1
      while (m.find()) {
        if (m.start < from) before = m.start
        last = m.start
      }
      if (before >= 0) Some((before, false))
      else if (last >= 0) Some((last, true))
      else None
    }
  }
}

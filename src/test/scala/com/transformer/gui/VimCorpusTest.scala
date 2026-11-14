package com.transformer.gui

import com.transformer.fuzz.VimKeyGen

import org.junit.Assert._
import org.junit.Test

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Paths}
import scala.collection.mutable
import scala.jdk.CollectionConverters._

/** The vim engine held to Neovim's answers (src/test/data/vim/README.md): each
  * case of the corpus is typed into an engine over a string, from its text and
  * cursor, and must leave what Neovim left: the text and the cursor, the mode
  * (and in visual mode the selection's other end), whether the bell rang, and
  * each register the keys name. A case the engine answers otherwise by a
  * decision cites the row of docs/gotchas.md's vim ledger it follows, and
  * must still differ, so no citation outlives its reason.
  */
class VimCorpusTest {
  import VimCorpusTest._

  private val Dir = Paths.get("src/test/data/vim")

  private def replay(c: VimCase): Outcome = {
    val b = new Window(c.before, c.cursor)
    val e = new VimEngine(b)
    e.reset()
    VimKey.parse(c.keys).foreach(k => e.handleKey(k))
    val mode = e.mode match {
      case VimMode.Normal => if (operatorWaits(e.pendingKeys)) "no" else "n"
      case VimMode.Insert => "i"
      case VimMode.Replace => "R"
      case VimMode.Visual => "v"
      case VimMode.VisualLine => "V"
      case VimMode.CommandLine => "c"
    }
    val anchor = if (mode == "v" || mode == "V") Some(e.anchorOffset) else None
    Outcome(b.text, e.cursorOffset, mode, anchor, e.bells > 0,
      c.registers.map { case (r, _) => (r, e.registerContent(r)) })
  }

  /** Keys waiting in normal mode hold an operator: past a count and a
    * register, `d`, `c`, `y`, `<`, `>`, `g~`, `gu` or `gU`. */
  private def operatorWaits(pending: String): Boolean = {
    val rest = pending.replaceFirst("^([0-9]*(\"[^ ])?)*", "")
    rest.startsWith("d") || rest.startsWith("c") || rest.startsWith("y") || rest.startsWith("<lt>") ||
      rest.startsWith(">") || rest.startsWith("g~") || rest.startsWith("gu") || rest.startsWith("gU")
  }

  private def expected(c: VimCase): Outcome =
    Outcome(c.after, c.afterCursor, c.mode, c.anchor, c.bell, c.registers)

  /** How the engine's outcome differs from Neovim's, in words; empty when it
    * does not. */
  private def differences(want: Outcome, got: Outcome): Vector[String] = {
    val out = Vector.newBuilder[String]
    if (want.text != got.text || want.cursor != got.cursor)
      out += s"text ${VimCases.mark(got.text, math.min(got.cursor, got.text.length))}, Neovim ${VimCases.mark(want.text, want.cursor)}"
    if (want.mode != got.mode || want.anchor != got.anchor)
      out += s"mode ${got.mode}${got.anchor.map(":" + _).getOrElse("")}, Neovim ${want.mode}${want.anchor.map(":" + _).getOrElse("")}"
    if (want.bell != got.bell) out += (if (want.bell) "no bell, Neovim rang it" else "the bell, Neovim rang none")
    want.registers.zip(got.registers).foreach { case ((r, w), (_, g)) =>
      def shown(v: Option[(String, Boolean)]): String =
        v.map { case (t, l) => s"${if (l) "V" else "v"}:${VimCases.escape(t)}" }.getOrElse("empty")
      if (w != g) out += s"register $r ${shown(g)}, Neovim ${shown(w)}"
    }
    out.result()
  }

  /** Every case of `file` replayed: the engine agrees with each case that
    * cites no decision, and differs from each that cites one, which is a
    * row of the vim ledger. */
  private def holdsTo(file: String): Unit = {
    val (_, cases) = VimCases.read(Dir.resolve(file))
    assertTrue(s"$file holds no case", cases.nonEmpty)
    val ledger = VimLedger.ids
    val wrong = mutable.ArrayBuffer.empty[String]
    // Every case the engine answers otherwise, a citation's too.
    val all = mutable.ArrayBuffer.empty[String]
    var cited = 0
    cases.foreach { c =>
      val got =
        try replay(c)
        catch {
          case e: Exception =>
            wrong += s"${c.id}: '${c.keys}' on '${VimCases.mark(c.before, c.cursor)}' threw $e"
            null
        }
      if (got != null) {
        val diff = differences(expected(c), got)
        if (diff.nonEmpty) all += s"${c.id}${c.decision.map(d => s" [$d]").getOrElse("")}: '${c.keys}' on " +
          s"'${VimCases.mark(c.before, c.cursor)}': ${diff.mkString("; ")}"
        c.decision match {
          case None =>
            if (diff.nonEmpty)
              wrong += s"${c.id}: '${c.keys}' on '${VimCases.mark(c.before, c.cursor)}': ${diff.mkString("; ")}"
          case Some(id) =>
            cited += 1
            if (!ledger.contains(id)) wrong += s"${c.id} cites '$id', which is no row of the vim ledger"
            else if (diff.isEmpty) wrong += s"${c.id} cites '$id', yet the engine now gives Neovim's answer"
        }
      }
    }
    println(s"[vim-corpus] $file: ${cases.size} cases, ${cases.size - cited} agreeing with Neovim, " +
      s"$cited by a decision of the ledger")
    // Every difference, a cited one too, for a person to read; the failure
    // shows the first of those that are wrong.
    Option(System.getenv("TEST_UNDECLARED_OUTPUTS_DIR")).foreach { out =>
      Files.write(Paths.get(out).resolve(file.stripSuffix(".txt") + "-differences.txt"),
        all.mkString("", "\n", "\n").getBytes(StandardCharsets.UTF_8))
    }
    if (wrong.nonEmpty)
      fail(s"${wrong.size} of ${cases.size} cases of $file:\n  " + wrong.take(60).mkString("\n  ") +
        (if (wrong.size > 60) s"\n  ... and ${wrong.size - 60} more" else ""))
  }

  @Test def neovimsAnswersToGeneratedKeys(): Unit = holdsTo("neovim.txt")

  /** The inputs of VSCodeVim's tests (plans/testing/31, decision 2 (a)),
    * written by people for the keys people use, held to Neovim's answers to
    * them as the generated cases are; VSCodeVim's own answer rides along in
    * each case for a person comparing the three. */
  @Test def neovimsAnswersToVscodevimsTests(): Unit = holdsTo("vscodevim.txt")

  /** The generated corpus is the generator's: each `g<seed>` case's text,
    * cursor and keys are what [[VimKeyGen]] draws for its seed now, so the
    * guard below describes the corpus. A change to the generator records the
    * corpus again (README.md). */
  @Test def theCorpusIsTheGeneratorsCases(): Unit = {
    val (_, cases) = VimCases.read(Dir.resolve("neovim.txt"))
    val stale = cases.filter { c =>
      val g = VimKeyGen.generate(c.id.stripPrefix("g").toLong)
      g.text != c.before || g.cursor != c.cursor || g.keys != c.keys
    }
    assertTrue(s"${stale.size} cases are not what VimKeyGen draws for their seeds now, first ${stale.take(3).map(_.id)}; " +
      "record the corpus again (src/test/data/vim/README.md)", stale.isEmpty)
  }

  /** The guard: over the corpus's seeds, the generator draws every key
    * README's vim section lists (but those that leave the editor), every
    * count and register form and every text object, each in three cases or
    * more. */
  @Test def generatorDrawsEveryListedKey(): Unit = {
    val (_, cases) = VimCases.read(Dir.resolve("neovim.txt"))
    val counts = mutable.Map.empty[String, Int].withDefaultValue(0)
    cases.foreach(c => VimKeyGen.generate(c.id.stripPrefix("g").toLong).features.foreach(f => counts(f) += 1))
    val rare = VimKeyGen.Features.filter(f => counts(f) < 3)
    println(s"[vim-corpus] the generator over ${cases.size} seeds: " +
      VimKeyGen.Features.map(f => s"$f ${counts(f)}").mkString(", "))
    assertTrue(s"drawn in fewer than three cases: ${rare.map(f => s"$f (${counts(f)})").mkString(", ")}", rare.isEmpty)
  }
}

object VimCorpusTest {

  /** The buffer a case is typed into: a string, a clipboard of its own, and
    * a window of [[WindowLines]] lines that follows the cursor, as the editor
    * scrolls to keep its caret in view and as Neovim's headless window is. */
  final class Window(initial: String, at: Int) extends VimBuffer {
    var text: String = initial
    var caret: Int = at
    var top: Int = 0
    var clip: Option[String] = None
    def editable: Boolean = true
    def replace(start: Int, end: Int, replacement: String): Unit =
      text = text.substring(0, start) + replacement + text.substring(end)
    def select(anchor: Int, c: Int): Unit = {
      caret = c
      val line = VimText.lineOf(text, math.min(c, text.length))
      if (line < top) top = line
      if (line > top + WindowLines - 1) top = line - WindowLines + 1
    }
    def visibleLines: (Int, Int) = (top, top + WindowLines - 1)
    def scrollTo(line: Int, where: VimScroll): Unit = top = where match {
      case VimScroll.Top => line
      case VimScroll.Center => math.max(0, line - WindowLines / 2)
      case VimScroll.Bottom => math.max(0, line - WindowLines + 1)
    }
    def clipboard: Option[String] = clip
    def setClipboard(s: String): Unit = clip = Some(s)
    def write(): Option[String] = Some("E32: No file name")
    def quit(force: Boolean): Option[String] = Some("E37: No write since last change (add ! to override)")
  }

  /** The lines Neovim's headless window shows: 24 rows less its status
    * line and command line. */
  val WindowLines = 22

  /** What the engine leaves after `c`'s keys, in the corpus's terms. */
  final case class Outcome(text: String, cursor: Int, mode: String, anchor: Option[Int], bell: Boolean,
      registers: Vector[(Char, Option[(String, Boolean)])])
}

/** The vim ledger: the table under "Keys the vim engine answers otherwise than
  * Neovim" in docs/gotchas.md, whose ids the corpus's cases cite. */
object VimLedger {
  val Heading = "## Keys the vim engine answers otherwise than Neovim"

  lazy val ids: Set[String] = {
    val lines = Files.readAllLines(Paths.get("docs/gotchas.md"), StandardCharsets.UTF_8).asScala.toVector
    val start = lines.indexWhere(_.trim == Heading)
    require(start >= 0, s"docs/gotchas.md has no '$Heading'")
    val end = lines.indexWhere(_.startsWith("## "), start + 1) match { case -1 => lines.length; case k => k }
    lines.slice(start + 1, end).filter(_.trim.startsWith("| `vim-")).map { row =>
      row.trim.stripPrefix("| `").takeWhile(_ != '`')
    }.toSet
  }
}

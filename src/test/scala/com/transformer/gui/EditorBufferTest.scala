package com.transformer.gui

import org.junit.Assert._
import org.junit.Test

/** The vim engine's buffer over the editor's text area, and the status line,
  * with no JavaFX (EditorBuffer, VimStatus). */
class EditorBufferTest {

  private final class Area(var text: String) extends EditorArea {
    var caret: Int = 0
    var anchor: Int = 0
    var editable: Boolean = true
    var followed: Int = 0
    var laidOut: Boolean = false
    var shown: List[String] = Nil
    def replaceText(start: Int, end: Int, replacement: String): Unit =
      text = text.substring(0, start) + replacement + text.substring(end)
    def selectRange(a: Int, c: Int): Unit = { anchor = a; caret = c }
    def followCaret(): Unit = followed += 1
    def visibleParagraphs: (Int, Int) = if (laidOut) (1, 2) else throw new IllegalStateException("not laid out")
    def paragraphCount: Int = text.count(_ == '\n') + 1
    def showParagraphAtTop(line: Int): Unit = shown ::= s"top $line"
    def showParagraphAtCenter(line: Int): Unit = shown ::= s"center $line"
    def showParagraphAtBottom(line: Int): Unit = shown ::= s"bottom $line"
  }

  @Test def theBufferIsTheAreaAndSelectingShowsTheCaret(): Unit = {
    val area = new Area("ab\ncd\nef")
    var clip: Option[String] = Some("x\r\ny")
    val b = new EditorBuffer(area, () => clip, s => clip = Some(s), () => None, _ => Some("E37"))
    b.replace(0, 1, "Z")
    assertEquals("Zb\ncd\nef", b.text)
    b.select(1, 4)
    assertEquals((1, 4, 1), (area.anchor, area.caret, area.followed))
    assertEquals("every line until the area is laid out", (0, 2), b.visibleLines)
    area.laidOut = true
    assertEquals((1, 2), b.visibleLines)
    b.scrollTo(2, VimScroll.Center)
    assertEquals(List("center 2"), area.shown)
    assertEquals("the clipboard's line breaks are \\n", Some("x\ny"), b.clipboard)
    b.setClipboard("q")
    assertEquals(Some("q"), clip)
    assertEquals(None, b.write())
    assertEquals(Some("E37"), b.quit(force = false))
  }

  @Test def theEngineDrivesTheAreaThroughIt(): Unit = {
    val area = new Area("foo bar")
    val e = new VimEngine(new EditorBuffer(area, () => None, _ => (), () => None, _ => None))
    VimKey.parse("wdw").foreach(k => e.handleKey(k))
    assertEquals("foo ", area.text)
    assertEquals(3, area.caret)
  }

  @Test def theStatusLineSaysTheModeAndTheMessage(): Unit = {
    assertEquals(("V-LINE", "visual"), VimStatus.mode(VimMode.VisualLine))
    assertEquals(("NORMAL", "normal"), VimStatus.mode(VimMode.Normal))
    val area = new Area("abc")
    val e = new VimEngine(new EditorBuffer(area, () => None, _ => (), () => None, _ => None))
    assertEquals("", VimStatus.message(e))
    VimKey.parse("qa").foreach(k => e.handleKey(k))
    assertEquals("recording @a", VimStatus.message(e))
    VimKey.parse(":s/x").foreach(k => e.handleKey(k))
    assertEquals("the command line first", ":s/x", VimStatus.message(e))
    VimKey.parse("/y<CR>").foreach(k => e.handleKey(k))
    assertEquals("then the last message", "E486: Pattern not found: x", VimStatus.message(e))
  }
}

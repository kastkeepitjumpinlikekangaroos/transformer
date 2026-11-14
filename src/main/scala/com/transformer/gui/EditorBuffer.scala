package com.transformer.gui

import scala.util.control.NonFatal

/** The SQL editor's text area as the vim engine reaches it: the few things a
  * code area does that [[EditorBuffer]] asks of it. `SqlEditor` implements
  * it over RichTextFX's `CodeArea`; a test, over a string. */
trait EditorArea {
  def text: String
  def caret: Int
  def editable: Boolean
  def replaceText(start: Int, end: Int, replacement: String): Unit
  /** Select from `anchor` to `caret`, the caret at `caret`. */
  def selectRange(anchor: Int, caret: Int): Unit
  /** Scroll so the caret shows. */
  def followCaret(): Unit
  /** The first and last paragraph on screen; it may throw before the area
    * has been laid out. */
  def visibleParagraphs: (Int, Int)
  def paragraphCount: Int
  def showParagraphAtTop(line: Int): Unit
  def showParagraphAtCenter(line: Int): Unit
  def showParagraphAtBottom(line: Int): Unit
}

/** The vim engine's [[VimBuffer]] over an editor's text area, with no
  * JavaFX: selecting shows the caret, the lines on screen are every line
  * until the area has been laid out, the clipboard's line breaks are `\n`,
  * and `:w` and `:q` are what the host says. */
final class EditorBuffer(
    area: EditorArea,
    readClipboard: () => Option[String],
    writeClipboard: String => Unit,
    onWrite: () => Option[String],
    onQuit: Boolean => Option[String]) extends VimBuffer {

  def text: String = area.text
  def caret: Int = area.caret
  def editable: Boolean = area.editable
  def replace(start: Int, end: Int, replacement: String): Unit = area.replaceText(start, end, replacement)
  def select(anchor: Int, caret: Int): Unit = {
    area.selectRange(anchor, caret)
    area.followCaret()
  }
  def visibleLines: (Int, Int) =
    try area.visibleParagraphs
    catch { case NonFatal(_) => (0, math.max(0, area.paragraphCount - 1)) }
  def scrollTo(line: Int, where: VimScroll): Unit = where match {
    case VimScroll.Top => area.showParagraphAtTop(line)
    case VimScroll.Center => area.showParagraphAtCenter(line)
    case VimScroll.Bottom => area.showParagraphAtBottom(line)
  }
  def clipboard: Option[String] = readClipboard().map(_.replace("\r\n", "\n"))
  def setClipboard(text: String): Unit = writeClipboard(text)
  def write(): Option[String] = onWrite()
  def quit(force: Boolean): Option[String] = onQuit(force)
}

/** What the editor's status line says of the vim engine, with no JavaFX. */
object VimStatus {

  /** The mode's name in the status line and the style class it takes. */
  def mode(m: VimMode): (String, String) = m match {
    case VimMode.Normal => ("NORMAL", "normal")
    case VimMode.Insert => ("INSERT", "insert")
    case VimMode.Replace => ("REPLACE", "replace")
    case VimMode.Visual => ("VISUAL", "visual")
    case VimMode.VisualLine => ("V-LINE", "visual")
    case VimMode.CommandLine => ("COMMAND", "command")
  }

  /** The message beside the mode: the command line being typed, else the
    * last message, else the register a macro records into. */
  def message(e: VimEngine): String =
    e.commandLine
      .orElse(Some(e.lastMessage).filter(_.nonEmpty))
      .orElse(e.recording.map(r => s"recording @$r"))
      .getOrElse("")
}

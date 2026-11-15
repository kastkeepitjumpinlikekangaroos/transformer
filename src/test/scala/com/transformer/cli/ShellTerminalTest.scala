package com.transformer.cli

import com.transformer.core._
import org.jline.terminal.{Size, Terminal}
import org.jline.terminal.impl.ExternalTerminal
import org.junit.Assert._
import org.junit.{After, Test}

import java.io.{ByteArrayOutputStream, PipedInputStream, PipedOutputStream, PrintStream}
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Path}
import java.util.concurrent.{CountDownLatch, TimeUnit}

/** The shell on a terminal JLine treats as capable, not dumb
  * (plans/testing/32, W4; finding 2): an `ExternalTerminal` of type
  * `xterm-256color` over a pair of pipes, its line discipline the one a
  * pseudo-terminal has, so keys arrive as a person types them: Tab
  * completes, Enter (a carriage return) accepts a line, and Ctrl-C (byte 3)
  * is the INT signal, at the prompt as while a statement runs. What a real
  * pseudo-terminal alone gives (the system terminal, its width, the default
  * history file under the home directory) is `tools/checks/shell_pty.py`'s,
  * a check of the runner (docs/testing.md, "The opt-in checks"). */
class ShellTerminalTest {
  import ShellTerminalTest._

  private val dir = Files.createTempDirectory("shell-terminal-")
  private var shells: List[Typing] = Nil

  @After def close(): Unit = shells.foreach(_.close())

  /** The shell on a terminal, once it shows its first prompt: keys typed
    * before it, while the terminal is not yet the shell's, would be read as
    * the terminal's own line. */
  private def start(session: QuerySession, history: Option[Path] = None, columns: Int = 120): Typing = {
    val t = new Typing(session, history, columns)
    shells ::= t
    t.awaitOut(Shell.Prompt)
    t
  }

  /** Tab completes a table's name, a keyword and a dot command; Enter in a
    * statement without its `;` asks for another line; the statement over
    * lines is one entry of the history, which goes to the file given. */
  @Test def tabCompletesAndAStatementOverLinesIsOneEntry(): Unit = {
    val session = new QuerySession
    val csv = dir.resolve("stores.csv")
    Files.writeString(csv, "id,name\n1,Brooklyn\n2,Philadelphia\n")
    session.addTable("stores", csv.toString, None, Map.empty)
    val history = dir.resolve("history")
    val shell = start(session, Some(history))
    shell.typeKeys("SELECT name FROM sto\t")
    shell.awaitOut("SELECT name FROM stores")
    // A completed word takes a space after it, as a person's Tab gives it.
    shell.typeKeys("WHERE id\r")
    shell.awaitOut(ContinuationPrompt)
    shell.typeKeys("= 2;\r")
    shell.awaitOut("Philadelphia")
    shell.typeKeys("sel\t1 AS one;\r")
    shell.awaitOut("1 row", times = 2)
    shell.typeKeys(".sch\tstores\r")
    shell.awaitOut("column_name")
    shell.typeKeys(".quit\r")
    shell.awaitEnd()
    assertEquals("", shell.err)
    assertEquals(Seq("SELECT name FROM stores WHERE id\\n= 2;", "SELECT 1 AS one;", ".schema stores", ".quit"),
      entries(history))
  }

  /** Ctrl-C while typing drops the input, and the shell reads on. */
  @Test def ctrlCAtThePromptDropsTheInput(): Unit = {
    val shell = start(new QuerySession)
    shell.typeKeys("SELECT 'dropped' AS x")
    shell.awaitOut("dropped")
    shell.typeKeys(CtrlC)
    shell.awaitOut(Shell.Prompt, times = 2)
    shell.typeKeys("SELECT 'kept' AS y;\r")
    shell.awaitOut("kept   ")
    shell.typeKeys(".quit\r")
    shell.awaitEnd()
    assertFalse(shell.visible, shell.visible.contains("dropped   "))
    assertEquals("", shell.err)
  }

  /** Ctrl-C, typed while a statement reads a table without end, stops it,
    * says so, and the shell runs the next statement. */
  @Test def ctrlCDuringAStatementStopsIt(): Unit = {
    val session = new QuerySession
    val started = new CountDownLatch(1)
    session.addTable("endless", endless(started, None), "a test")
    val shell = start(session)
    shell.typeKeys("SELECT x, COUNT(*) AS n FROM endless GROUP BY x;\r")
    assertTrue("the statement never read", started.await(30, TimeUnit.SECONDS))
    shell.typeKeys(CtrlC)
    shell.awaitErr("Cancelled\n")
    shell.typeKeys("SELECT 'next' AS z;\r")
    shell.awaitOut("next   ")
    shell.typeKeys(".quit\r")
    shell.awaitEnd()
    assertEquals("Cancelled\n", shell.err)
  }

  /** A statement inside work that does not stop at once: the first Ctrl-C
    * asks it to stop, the second returns to the prompt without waiting, and
    * says the statement finishes what it holds in the background. */
  @Test def aSecondCtrlCReturnsWithoutWaiting(): Unit = {
    val session = new QuerySession
    val started = new CountDownLatch(1)
    val release = new CountDownLatch(1)
    session.addTable("held", endless(started, Some(release)), "a test")
    val shell = start(session)
    shell.typeKeys("SELECT x FROM held;\r")
    assertTrue("the statement never read", started.await(30, TimeUnit.SECONDS))
    shell.typeKeys(CtrlC)
    Thread.sleep(200)
    assertEquals("one Ctrl-C waits for the statement", "", shell.err)
    shell.typeKeys(CtrlC)
    shell.awaitErr("Cancelled; the statement finishes the work it holds in the background\n")
    shell.typeKeys("SELECT 'after' AS w;\r")
    shell.awaitOut("after  ")
    release.countDown()
    shell.typeKeys(".quit\r")
    shell.awaitEnd()
  }

  /** A table fits the terminal's width: the columns in the middle give way. */
  @Test def aTableFitsTheTerminalsWidth(): Unit = {
    val shell = start(new QuerySession, columns = 40)
    shell.typeKeys("SELECT 'aaaaaaaaaa' AS a, 'bbbbbbbbbb' AS b, 'cccccccccc' AS c, 'dddddddddd' AS d;\r")
    shell.awaitOut("4 columns (2 shown)")
    shell.typeKeys(".quit\r")
    shell.awaitEnd()
  }
}

object ShellTerminalTest {

  val CtrlC: String = 3.toChar.toString

  val ContinuationPrompt: String = Shell.ContinuationPrompt.trim

  /** A terminal's escape sequences: a control sequence and a keypad mode. */
  private val Escapes: String = {
    val esc = 27.toChar.toString
    esc + "\\[[0-9;?]*[A-Za-z]|" + esc + "[=>]"
  }

  /** The history file's entries, each without its time. */
  def entries(history: Path): Seq[String] =
    Files.readAllLines(history).toArray.toSeq.map(_.toString.dropWhile(_ != ':').drop(1))

  /** A table of two partitions without end; each partition says when it
    * first reads, and, with `release`, waits for it inside its first batch,
    * where no stop is asked. */
  def endless(started: CountDownLatch, release: Option[CountDownLatch]): CatalogView = {
    val rows = Schema(Vector(Field("x", DataType.IntType)))
    new CatalogView {
      def schema: Schema = rows
      def numPartitions: Int = 2
      def readPartition(p: Int): Iterator[ColumnarBatch] = Iterator.continually {
        started.countDown()
        release.foreach(_.await(60, TimeUnit.SECONDS))
        val b = new ColumnarBatch(rows, 1)
        b.column(0).setBoxed(0, p)
        b.setNumRows(1)
        b
      }
    }
  }

  /** The shell on an `xterm-256color` terminal over pipes, on a thread of its
    * own: keys typed in, and what it shows read back. */
  final class Typing(session: QuerySession, history: Option[Path], columns: Int) {
    private val keys = new PipedOutputStream()
    private val in = new PipedInputStream(keys, 1 << 16)
    private val out = new ByteArrayOutputStream()
    private val errBytes = new ByteArrayOutputStream()
    val terminal: Terminal = new ExternalTerminal("test", "xterm-256color", in, out, UTF_8)
    terminal.setSize(Size.of(columns, 24))
    private val thread = new Thread(() => Shell.run(session, terminal, new PrintStream(errBytes, true, UTF_8), history),
      "shell-terminal-test")
    thread.setDaemon(true)
    thread.start()

    def typeKeys(s: String): Unit = { keys.write(s.getBytes(UTF_8)); keys.flush() }

    /** What the terminal shows, its escape sequences left out. */
    def visible: String = out.synchronized(out.toString(UTF_8)).replaceAll(Escapes, "").replace("\r", "")

    def err: String = errBytes.synchronized(errBytes.toString(UTF_8))

    def awaitOut(text: String, times: Int = 1): Unit = await(s"'$text' shown", visible.sliding(text.length).count(_ == text) >= times)

    def awaitErr(text: String): Unit = await(s"'$text' on standard error", err.contains(text))

    def awaitEnd(): Unit = {
      thread.join(TimeUnit.SECONDS.toMillis(30))
      assertFalse(s"the shell did not end; it showed:\n$visible", thread.isAlive)
    }

    private def await(what: String, done: => Boolean): Unit = {
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
      while (!done && System.nanoTime() < deadline) Thread.sleep(20)
      assertTrue(s"never $what; the terminal showed:\n$visible\nstandard error:\n$err", done)
    }

    def close(): Unit = {
      keys.close()
      terminal.close()
    }
  }
}

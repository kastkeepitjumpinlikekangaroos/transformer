package com.transformer.gui

import com.transformer.job.{JobFiles, TaskStatus}

import javafx.scene.control.{Button, Label, Tab, TabPane, TextField}
import javafx.scene.input.{KeyCode, KeyEvent}
import javafx.stage.{Stage, Window}
import org.fxmisc.richtext.CodeArea
import org.junit.Assert._
import org.junit.Test

import java.nio.file.{Files, Path, Paths}
import java.time.Instant
import scala.collection.mutable
import scala.jdk.CollectionConverters._

/** The job GUI as a person uses it, built on Monocle's headless platform in
  * a JVM of its own (plans/testing/31, W6): a job opened, run, its rows
  * previewed, queried, charted and persisted from the console, opened again
  * over its two runs, and vim keys typed into an editor. Every check reads
  * the scene graph (a label's text, a grid's rows, an editor's text), never
  * pixels; a picture of the last scene goes to the test's undeclared
  * outputs for a person to look at. The job is written to the test's
  * temporary directory: a run writes beside it. */
class SceneSmokeTest {

  private val tmp: Path = Files.createTempDirectory(
    Paths.get(Option(System.getenv("TEST_TMPDIR")).getOrElse(System.getProperty("java.io.tmpdir"))), "scene-")
  private val Day1 = Instant.parse("2026-11-01T06:00:00Z")
  private val Day2 = Instant.parse("2026-11-02T06:00:00Z")

  /** Three tasks, one per outcome: `a_ok` (two rows, a partition a day),
    * `b_fail` (a column that does not exist) and `c_val` (a validation that
    * fails). */
  private def writeJob(): Path = {
    val jobDir = tmp.resolve("job")
    Files.createDirectories(jobDir.resolve("data"))
    Files.writeString(jobDir.resolve("data").resolve("x.csv"), "k,v\n1,10\n2,20\n")
    JobFiles.addInput(jobDir, "x", "data/x.csv", None, cache = true, Map.empty)
    JobFiles.addTable(jobDir, "a_ok", "SELECT k, v FROM x", None, Some("day={{ today }}"), None)
    JobFiles.addTable(jobDir, "b_fail", "SELECT k, nope AS v FROM x", None, None, None)
    JobFiles.addTable(jobDir, "c_val", "SELECT k, v FROM a_ok", None, None, None)
    JobFiles.addValidation(jobDir, "c_val", "always", "SELECT k FROM c_val")
    jobDir
  }

  private def press(code: KeyCode): KeyEvent = new KeyEvent(KeyEvent.KEY_PRESSED, "", "", code, false, false, false, false)
  private def typed(c: Char): KeyEvent = new KeyEvent(KeyEvent.KEY_TYPED, c.toString, "", KeyCode.UNDEFINED, false, false, false, false)

  /** A key as a keyboard sends it to the focused editor: pressed, and typed
    * when it types a character. */
  private def key(area: CodeArea, k: String): Unit = k match {
    case "<Esc>" => area.fireEvent(press(KeyCode.ESCAPE))
    case s =>
      val c = s.head
      area.fireEvent(press(KeyCode.getKeyCode(c.toUpper.toString)))
      area.fireEvent(typed(c))
  }

  @Test def aJobOpensRunsPreviewsQueriesPersistsAndReopens(): Unit = {
    Fx.start()
    val jobDir = writeJob()
    val times = mutable.LinkedHashMap.empty[String, Long]
    val (stage, session) = Fx.onFx {
      val st = new Stage()
      val s = new JobSession()
      GuiApp.show(st, s)
      (st, s)
    }
    val root = Fx.onFx(stage.getScene.getRoot)

    // Opened: the header and the DAG's counts name the three tasks; a task's
    // SQL is in its details' editor.
    Fx.onFx { session.setExecutionTime(Day1); session.openJobDir(jobDir) }
    times("open") = Fx.waitFor("the header names three tasks") { Fx.texts(root).contains("3 tasks") }
    assertTrue(Fx.onFx(Fx.texts(root)).contains("3 pending"))
    Fx.onFx(session.selectTask(Some(0)))
    times("select") = Fx.waitFor("a_ok's SQL in its details") {
      Fx.find(root, classOf[SqlEditor]).exists(_.text.contains("SELECT k, v FROM x"))
    }

    // Run: every task ends as the run says, and the DAG counts each outcome.
    val runButton = Fx.onFx(Fx.find(root, classOf[Button]).find(_.getText == "Run").get)
    Fx.onFx(runButton.fire())
    times("run") = Fx.waitFor("the run ends", 120) { session.runState.isInstanceOf[RunState.Done] }
    val statuses = Fx.onFx(session.taskStates.map {
      case UiTaskState.Done(r) => r.status.getClass.getSimpleName.stripSuffix("$")
      case other => other.toString
    })
    assertEquals(Vector("Succeeded", "Failed", "ValidationFailed"), statuses)
    Fx.waitFor("the DAG counts each outcome") {
      val t = Fx.texts(root)
      t.contains("1 succeeded") && t.contains("1 failed") && t.contains("1 validation failed")
    }
    Fx.onFx(session.selectTask(Some(1)))
    Fx.onFx(session.selectTask(Some(0)))
    times("rows shown") = Fx.waitFor("a_ok's two rows in its details") { Fx.texts(root).contains("2 rows") }

    // Preview: the grid holds a_ok's rows.
    val results = Fx.onFx(Fx.find(root, classOf[ResultsTabPane]).head)
    Fx.onFx(results.loadTaskOutput(0))
    times("preview") = Fx.waitFor("a_ok's rows in a grid") {
      Fx.find(root, classOf[DataGrid]).exists(g => g.getItems.size == 2 && g.getColumns.size == 2)
    }

    // The console: a query's rows, its chart, then persisted through the
    // dialog to a directory.
    val console = Fx.onFx(Fx.find(root, classOf[QueryConsole]).head)
    Fx.onFx { console.setQuery("SELECT k, v FROM a_ok ORDER BY k"); console.runQuery() }
    times("query") = Fx.waitFor("the console's two rows") {
      Fx.find(console, classOf[DataGrid]).exists(_.getItems.size == 2)
    }
    Fx.onFx {
      Fx.find(console, classOf[TabPane]).foreach { tp =>
        tp.getTabs.asScala.find(_.getText == "Chart").foreach((t: Tab) => tp.getSelectionModel.select(t))
      }
    }
    times("chart") = Fx.waitFor("the chart of the rows") {
      Fx.find(console, classOf[ChartCanvas]).exists(_.chart.exists(_.series.nonEmpty))
    }
    val persistTo = tmp.resolve("persisted")
    val before = Fx.onFx(Window.getWindows.asScala.toSet)
    val persist = Fx.onFx(Fx.find(console, classOf[Button]).find(_.getText.startsWith("Persist")).get)
    Fx.later(persist.fire())
    Fx.waitFor("the persist dialog") { Window.getWindows.asScala.exists(w => !before(w) && w.isShowing) }
    Fx.onFx {
      val dialog = Window.getWindows.asScala.find(w => !before(w) && w.isShowing).get
      val pane = dialog.getScene.getRoot
      Fx.find(pane, classOf[TextField]).head.setText(persistTo.toString)
      Fx.find(pane, classOf[Button]).find(_.getText == "Write").get.fire()
    }
    times("persist") = Fx.waitFor("the console's rows persisted") {
      Fx.texts(console).exists(_.startsWith("Persisted 2 row(s)"))
    }
    assertTrue("a part file written", Files.list(persistTo).iterator().asScala.exists(_.getFileName.toString.startsWith("part-")))

    // Reopened over a second run: a_ok's partition picker lists both runs,
    // and its details show its record.
    Fx.onFx { session.setExecutionTime(Day2) }
    Fx.onFx(runButton.fire())
    Fx.waitFor("the second run ends", 120) { session.runState.isInstanceOf[RunState.Done] }
    Fx.onFx { session.openJobDir(jobDir); session.selectTask(Some(0)) }
    times("reopen") = Fx.waitFor("a_ok reopened from its record with both runs") {
      session.taskRecordFor(0).exists(_.taskName == "a_ok") && session.historicalRunsFor(0).size == 2 &&
        Fx.texts(root).contains("2 rows")
    }
    Fx.onFx(results.loadTaskOutput(0))
    Fx.waitFor("the output's picker lists both runs") {
      Fx.find(results, classOf[javafx.scene.control.ComboBox[_]]).exists(_.getItems.size == 2)
    }
    assertTrue(Fx.onFx(session.taskStates(1)) match {
      case UiTaskState.Done(r) => r.status.isInstanceOf[TaskStatus.Failed]
      case _ => false
    })

    // Vim keys typed into the console's editor: its text and mode line follow
    // the engine.
    val editor = console.editor
    val area = Fx.onFx(Fx.find(editor, classOf[CodeArea]).head)
    Fx.onFx { console.setQuery("abc"); area.requestFocus() }
    Fx.onFx(Seq("x", "i", "Z").foreach(key(area, _)))
    Fx.waitFor("the editor reads Zbc in insert mode") {
      editor.text == "Zbc" && Fx.find(editor, classOf[Label]).exists(_.getText == "INSERT")
    }
    Fx.onFx(key(area, "<Esc>"))
    times("vim") = Fx.waitFor("the mode line says NORMAL") { Fx.find(editor, classOf[Label]).exists(_.getText == "NORMAL") }

    Fx.snapshot(stage.getScene, "job-gui")
    Fx.onFx(stage.close())
    println(s"[scene] the job GUI: ${times.map { case (k, v) => s"$k ${v} ms" }.mkString(", ")}")
  }
}

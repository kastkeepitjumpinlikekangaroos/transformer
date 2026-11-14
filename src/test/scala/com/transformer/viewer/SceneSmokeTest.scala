package com.transformer.viewer

import com.transformer.gui.{DataGrid, Fx, QueryConsole}
import com.transformer.job.{DataJob, InputFilePath, OutputFilePath, SQLTask}
import com.transformer.temporal.TemporalVariables

import javafx.stage.Stage
import org.junit.Assert._
import org.junit.Test

import java.nio.file.{Files, Path, Paths}
import java.time.Instant
import scala.collection.mutable

/** The data viewer as a person uses it, built on Monocle's headless platform
  * in a JVM of its own (plans/testing/31, W6): a folder of two jobs' outputs,
  * the second reading the first's table, listed; a query across both; a
  * table inspected; its lineage. Every check reads the scene graph or the
  * session behind it, never pixels; a picture of the last scene goes to the
  * test's undeclared outputs for a person to look at. */
class SceneSmokeTest {

  private val tmp: Path = Files.createTempDirectory(
    Paths.get(Option(System.getenv("TEST_TMPDIR")).getOrElse(System.getProperty("java.io.tmpdir"))), "scene-")
  private val Day = Instant.parse("2026-11-01T06:00:00Z")

  private def run(output: String, inputs: Seq[InputFilePath], tasks: Seq[(String, String)]): Unit = {
    val job = DataJob(
      inputs = inputs,
      sql = tasks.map { case (view, sql) =>
        SQLTask(name = Some(view), viewName = Some(view), sqlString = Some(sql),
          outputFile = Some(OutputFilePath(s"$output/$view", format = Some("csv"))))
      },
      temporalVariables = Some(TemporalVariables(Day)),
      jobRunOutput = Some(OutputFilePath(s"$output/job.json")))
    assertTrue(job.run().succeeded)
  }

  /** `shop` makes customers from a CSV outside the folder; `marketing` reads
    * them as its input. */
  private def twoJobs(): Path = {
    val folder = Files.createDirectories(tmp.resolve("outputs")).toRealPath()
    val raw = tmp.resolve("raw_customers.csv")
    Files.writeString(raw, "id,name,tier\n1,Ada,gold\n2,Bo,silver\n3,Cy,gold\n")
    run(s"$folder/shop", Seq(InputFilePath(raw.toString, "raw_customers")),
      Seq("customers" -> "SELECT id, name, tier FROM raw_customers"))
    run(s"$folder/marketing", Seq(InputFilePath(s"$folder/shop/customers", "shop_customers", format = Some("csv"))),
      Seq("segments" -> "SELECT tier, COUNT(*) AS customers FROM shop_customers GROUP BY tier"))
    folder
  }

  @Test def aFolderOfTwoJobsListsQueriesInspectsAndShowsLineage(): Unit = {
    Fx.start()
    val folder = twoJobs()
    val times = mutable.LinkedHashMap.empty[String, Long]
    val (stage, session) = Fx.onFx {
      val st = new Stage()
      val s = new ViewerSession
      ViewerApp.show(st, s)
      (st, s)
    }
    val root = Fx.onFx(stage.getScene.getRoot)

    // The list: both datasets and their tables.
    Fx.onFx(ViewerApp.open(session, folder))
    times("open") = Fx.waitFor("the list shows both jobs' tables") {
      val t = Fx.texts(root)
      session.datasets.size == 2 && Seq("shop", "marketing", "customers", "segments").forall(n => t.exists(_.contains(n)))
    }

    // A query across both.
    val tabs = Fx.onFx(Fx.find(root, classOf[ViewerTabs]).head)
    Fx.onFx(tabs.newQueryTab())
    val console = Fx.onFx(Fx.find(root, classOf[QueryConsole]).last)
    Fx.onFx {
      console.setQuery(
        "SELECT c.tier, COUNT(*) AS n, MAX(s.customers) AS segment FROM shop__customers c " +
          "JOIN marketing__segments s ON c.tier = s.tier GROUP BY c.tier ORDER BY c.tier")
      console.runQuery()
    }
    times("query") = Fx.waitFor("the query's two rows") {
      Fx.find(console, classOf[DataGrid]).exists(_.getItems.size == 2)
    }

    // A table inspected: its rows.
    val shop = Fx.onFx(session.datasets.indexWhere(_.name == "shop"))
    val customers = ViewerSelection.OfNode(NodeId.Table(shop, "customers"))
    Fx.onFx(tabs.inspect(customers, pin = true))
    times("inspect") = Fx.waitFor("the customers' three rows") {
      tabs.currentInspector.exists(i => Fx.find(i, classOf[DataGrid]).exists(_.getItems.size == 3))
    }

    // Its lineage: the shop's customers, the CSV they came from, and
    // marketing's segments read from them.
    Fx.onFx(tabs.showLineage())
    times("lineage") = Fx.waitFor("the lineage draws the table, its input and what reads it") {
      tabs.lineageCanvas.exists { c =>
        val drawn = c.drawn
        drawn.contains(NodeId.Table(shop, "customers")) && drawn.exists(_.name == "segments") && drawn.size >= 3
      }
    }

    Fx.snapshot(stage.getScene, "viewer")
    Fx.onFx(stage.close())
    println(s"[scene] the viewer: ${times.map { case (k, v) => s"$k ${v} ms" }.mkString(", ")}")
  }
}

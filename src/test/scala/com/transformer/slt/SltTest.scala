package com.transformer.slt

import org.junit.Assert._
import org.junit.{AfterClass, Test}
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import org.junit.runners.Parameterized.Parameters

import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters._

/** Every sqllogictest script under `src/test/slt`, one JUnit case each.
  *
  * A script is read in the dialect of its directory ([[Dialect.forPath]]):
  * under `sqlite/` a file of SQLite's corpus, under `cockroach/` one of
  * CockroachDB's logic tests, under `datafusion/` one of DataFusion's, under
  * `tpch/` RisingWave's TPC-H queries; every other script in
  * [[Dialect.Transformer]], this repo's own, or under `postgres/` and `spark/`
  * a port of PostgreSQL's or Spark's tests with their answers. Either way each record must pass: a record the
  * engine answers differently by design carries `skipif transformer <id>`,
  * the id of its rule in the ledger in `docs/gotchas.md` ([[Ledger]]), and
  * fails the script once it no longer diverges as the rule says. Every query
  * also runs under each verification mode ([[Modes.Verification]]) and must
  * print what the baseline printed. A port of Postgres's tests is also held to
  * Postgres's own output beside it ([[PgExpected]]): an expected block that
  * says other than Postgres printed fails the script.
  *
  * Set `SLT_FILTER` to a substring of a script's path to run only those
  * scripts. A directory of [[SltTest.OwnTargets]] runs in its own target,
  * which names it in the system property `slt.only`.
  */
@RunWith(classOf[Parameterized])
class SltTest(name: String, path: Path) {

  @Test def scriptPasses(): Unit = SltTest.check(name, path, Modes.Verification, againstPostgres = true)
}

object SltTest {

  /** Run the script `name` at `path` under the baseline and `modes`, and
    * fail with its problems; a port of Postgres's tests is held to
    * Postgres's own output too, when `againstPostgres`. */
  def check(name: String, path: Path, modes: Seq[Modes.Mode], againstPostgres: Boolean): Unit = {
    val result = new Runner(Dialect.forPath(name), SltTest.ledger, modes).run(name, path)
    val problems = result.problems
    val differences =
      if (againstPostgres && name.startsWith("postgres/")) PgExpected.check(name, path, SltTest.ledger) else Vector.empty
    assertTrue(s"$name says other than Postgres printed:\n  ${differences.mkString("\n  ")}", differences.isEmpty)
    if (problems.nonEmpty || result.stoppedAt.isDefined) {
      val shown = problems.take(10).map { r =>
        val sql = r.record match {
          case q: Script.Query => q.sql
          case s: Script.Statement => s.sql
          case _ => ""
        }
        s"  line ${r.record.line}: ${Runner.show(r.outcome)}\n    ${sql.replace("\n", "\n    ")}"
      }
      fail(s"${result.summary}\n${shown.mkString("\n")}" +
        (if (problems.length > 10) s"\n  ... and ${problems.length - 10} more" else ""))
    }
    assertTrue(s"$name checked nothing", result.results.exists(r => r.record match {
      case _: Script.Query => true
      case s: Script.Statement => s.expectError
      case _ => false
    }))
  }

  /** Every spill threshold a query can draw ([[Modes.spillThreshold]],
    * plans/testing/21) ran a fifth of the spilling modes' queries in this
    * JVM's scripts, once they ran 300 or more. */
  @AfterClass def everySpillThresholdRan(): Unit = {
    val runs = Modes.SpillRuns.map(_.get)
    val total = runs.sum
    val report = Modes.SpillThresholds.zip(runs).map { case (t, n) => s"$t bytes: $n" }.mkString(", ")
    println(s"[slt] spilling modes' queries by threshold: $report")
    if (total >= 300) runs.indices.foreach(i =>
      assertTrue(s"a threshold of ${Modes.SpillThresholds(i)} bytes ran ${runs(i)} of $total: $report", runs(i) >= total / 5))
  }


  /** Where the scripts are: the runfiles tree under Bazel, the source tree
    * otherwise. */
  private val Root: Path = Paths.get("src/test/slt")

  /** The directories whose scripts run in a target of their own, given them
    * by the system property `slt.only` (a comma-separated list of path
    * prefixes), and not in `slt_test`, whose shards are past half their
    * timeout under the `serial` configuration: DuckDB's own scripts
    * (`slt_duckdb_test`) and Spark's ports of PostgreSQL's tests
    * (`slt_spark_postgresql_test`), both of plans/testing/34. */
  val OwnTargets: Seq[String] = Seq("duckdb/", "spark/postgresql/")

  /** The ledger every script's conditions on transformer cite. */
  private lazy val ledger: Ledger = Ledger.load(Ledger.DefaultPath)

  @Parameters(name = "{0}")
  def scripts(): java.util.Collection[Array[AnyRef]] = {
    require(Files.isDirectory(Root), s"no scripts at ${Root.toAbsolutePath}")
    val filter = Option(System.getenv("SLT_FILTER")).filter(_.nonEmpty)
    val only = Option(System.getProperty("slt.only")).filter(_.nonEmpty).map(_.split(",").toSeq)
    def here(name: String): Boolean = only match {
      case Some(prefixes) => prefixes.exists(name.startsWith)
      case None => !OwnTargets.exists(name.startsWith)
    }
    val walk = Files.walk(Root)
    val files =
      try walk.iterator.asScala.filter(_.toString.endsWith(".test")).toVector.sortBy(_.toString)
      finally walk.close()
    files
      .map(p => Root.relativize(p).toString.replace('\\', '/') -> p)
      .filter { case (n, _) => here(n) && filter.forall(n.contains) }
      .map { case (n, p) => Array[AnyRef](n, p) }
      .asJava
  }
}

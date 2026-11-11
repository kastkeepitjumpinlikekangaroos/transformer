package com.transformer.fuzz

import com.transformer.core.{BooleanVector, CatalogView, ColumnarBatch, DataType, MaterializedView, Schema}
import com.transformer.fuzz.ParquetGen.{Kind, Stats}
import com.transformer.fuzz.PushdownGen.{PushdownCase, Writer}
import com.transformer.fuzz.oracle.{ParquetDifferential, PushdownDifferential}
import com.transformer.read.parquet.{ExternalParquet, ParquetReader}
import org.junit.Assert._
import org.junit.Test

import java.nio.file.Files
import scala.collection.mutable

/** A pushed predicate answers as the unpushed one, through SQL
  * (plans/testing/22, W3 and W5).
  *
  * A case is a glob of parquet files from [[ParquetGen]], written by
  * parquet-mr with its statistics in one of four states a writer leaves them
  * in ([[ParquetGen.Stats]]: parquet-mr's, Arrow's with NaN left out of a
  * float's bounds, none, a string's bounds cut short), or by the engine's own
  * writer; its columns are named as a path into the file could misread them;
  * and it runs a few queries whose WHERE clause [[PushdownSql]] draws from
  * each column's values and bounds and spells as a user does, so the binder
  * casts what it casts. Each query, and its mirror, must answer over the
  * parquet view, whose scan skips what the statistics rule out, as over the
  * view's rows held in memory, which nothing can skip
  * ([[oracle.PushdownDifferential]]); over the engine's files, parquet-mr's
  * own reader, trusting the footer the engine wrote, must read every row the
  * query keeps too ([[PushdownGen.check]]).
  *
  * `parquet_fuzz_test`'s pushdown check builds its predicates as literals of
  * each column's own type and judged them against parquet-mr's statistics
  * alone, so it saw neither a float's NaN that Arrow leaves out of its bounds
  * nor a name with a dot in it, both of which lost rows.
  *
  * Budgets are small (each case writes and reads real files, and runs every
  * query twice over two views) and scale with `-Dfuzz.seeds=N` /
  * `FUZZ_SEEDS=N` against `parquet_pushdown_fuzz_campaign`.
  */
class ParquetPushdownFuzzTest {
  import ParquetPushdownFuzzTest._

  /** Default budget. */
  private val DefaultSeeds: Int = 150

  @Test def fuzzPushdownThroughSql(): Unit =
    Props.forAll[PushdownCase](
      name = "parquet-pushdown",
      gen = PushdownGen.generate,
      shrink = Shrinker.pushdownCase,
      count = Props.seedCountOr(DefaultSeeds)
    ) { c => PushdownGen.check(c); () }

  // ---- corpus health --------------------------------------------------------

  /** Coverage guard, read off generated cases alone: each statistics state
    * of a parquet-mr file, both writers, each kind of name, each kind of
    * predicate and literal, and the shapes of the two wrong answers the
    * survey found (a float column of an Arrow file holding NaN under `>`,
    * `>=` or `<>`; a predicate on a dotted name). Each count is printed beside
    * its bound. */
  @Test def generatorReachesEveryStateNameAndPredicate(): Unit = {
    val n = Props.seedCountOr(3000)
    val counts = mutable.Map.empty[String, Int].withDefaultValue(0)
    var i = 0
    while (i < n) {
      shapes(PushdownGen.generate(new Rng(Props.baseSeed + i))).foreach(s => counts(s) += 1)
      i += 1
    }
    println(s"[parquet-pushdown] over $n seeds:")
    counts.toSeq.sortBy(_._1).foreach { case (k, v) => println(f"  $v%6d  $k") }
    val bounds = Seq(
      "statistics written" -> n / 10, "statistics arrow" -> n / 10, "statistics absent" -> n / 20,
      "statistics truncated" -> n / 20, "writer parquet-mr" -> n / 2, "writer engine" -> n / 10,
      "name plain" -> n / 2, "name with a dot" -> n / 10, "name ending in a dot" -> n / 40,
      "name ending in a dot that another column's is" -> n / 100, "name with a space" -> n / 40,
      "name with a quote" -> n / 40, "name past ASCII" -> n / 40, "name in capitals" -> n / 40,
      "predicate compare" -> n / 2, "predicate in" -> n / 10, "predicate not in" -> n / 20,
      "predicate between" -> n / 10, "predicate not between" -> n / 40, "predicate is null" -> n / 5,
      "predicate like" -> n / 20, "predicate not like" -> n / 100, "predicate not" -> n / 10,
      "predicate and" -> n / 10, "predicate or" -> n / 10,
      "literal held" -> n / 5, "literal min" -> n / 5, "literal max" -> n / 5, "literal between" -> n / 10,
      "literal below" -> n / 10, "literal above" -> n / 10, "literal null" -> n / 10, "literal NaN" -> n / 40,
      "literal 0.0" -> n / 40, "literal -0.0" -> n / 40, "literal infinity" -> n / 40,
      "a float column of an Arrow file holds NaN under >, >= or <>" -> n / 200,
      "a predicate reads a dotted name" -> n / 20)
    bounds.foreach { case (label, bound) =>
      assertTrue(s"$label on ${counts(label)} of $n seeds, under $bound", counts(label) >= bound)
    }
  }

  /** Coverage guard over real reads: a share of the queries bind, push a
    * filter and skip row groups, under each statistics state and over the
    * engine's files, where parquet-mr's reader is held to them too (a
    * soundness check over scans that skip nothing proves nothing); and the
    * binder refuses few of them, since a refused query checks nothing. */
  @Test def queriesPushAndSkipUnderEveryStateAndRarelyFailToBind(): Unit = {
    val n = Props.seedCountOr(120)
    val counts = mutable.Map.empty[String, Long].withDefaultValue(0L)
    var i = 0
    while (i < n) {
      val c = PushdownGen.generate(new Rng(Props.baseSeed + 500000 + i))
      val r = PushdownGen.check(c)
      val labels = c.writer match {
        case Writer.Engine => Seq("engine")
        case Writer.ParquetMr => c.data.files.map(f => stateLabel(f.statistics)).distinct
      }
      if (r.unreadable) counts("cases unreadable") += 1
      counts("queries") += r.queries
      counts("queries refused") += r.rejected
      counts("queries pushed") += r.pushed
      counts("queries skipping") += r.skipping
      counts("parquet-mr reads of the engine's files") += r.parquetMrReads
      labels.foreach { l =>
        counts(s"$l: queries pushed") += r.pushed
        counts(s"$l: queries skipping") += r.skipping
      }
      i += 1
    }
    println(s"[parquet-pushdown] over $n read cases:")
    counts.toSeq.sortBy(_._1).foreach { case (k, v) => println(f"  $v%8d  $k") }
    val queries = counts("queries")
    assertTrue(s"queries refused ${counts("queries refused")} of $queries", counts("queries refused") * 10 <= queries)
    assertTrue(s"queries pushed ${counts("queries pushed")} of $queries", counts("queries pushed") * 4 >= queries)
    assertTrue(s"queries skipping ${counts("queries skipping")} of $queries", counts("queries skipping") * 20 >= queries)
    Seq("written", "arrow", "truncated", "engine").foreach { l =>
      assertTrue(s"$l: queries skipping ${counts(s"$l: queries skipping")}", counts(s"$l: queries skipping") >= n / 30)
    }
    assertTrue(s"parquet-mr reads ${counts("parquet-mr reads of the engine's files")}",
      counts("parquet-mr reads of the engine's files") >= n / 20)
  }

  // ---- the oracle itself -----------------------------------------------------

  /** The oracle must report a scan that loses a row its query keeps: here a
    * view of a file's rows that drops the first row of every batch, as a
    * wrongly skipped row group drops its rows. */
  @Test def theOracleReportsARowAScanLost(): Unit = {
    val dir = Files.createTempDirectory("parquet-pushdown-oracle-")
    try {
      val path = dir.resolve("f.parquet")
      ExternalParquet.writeRowGroups(path, ExternalParquet.schema("message m { optional int32 x; }"),
        Seq((Seq(Seq[Any](1), Seq[Any](2)), ExternalParquet.Layout()), (Seq(Seq[Any](3), Seq[Any](4)), ExternalParquet.Layout())))
      val view = ParquetReader.fromPath(path.toString, ColumnarBatch.DefaultCapacity, 1L)
      val held = MaterializedView.materializeInParallel(view)
      assertEquals(PushdownDifferential.Outcome(rejected = false, pushed = true, skipped = 1L),
        PushdownDifferential.check("SELECT x FROM t WHERE x > 2", view, held, "the file"))
      val losing = new CatalogView {
        def schema: Schema = view.schema
        def numPartitions: Int = view.numPartitions
        def readPartition(p: Int): Iterator[ColumnarBatch] = view.readPartition(p).map { b =>
          val n = math.max(1, b.numRows)
          b.selectByBoolean(new BooleanVector(Array.tabulate(n)(_ > 0), new java.util.BitSet, n))
        }
        override def stringsAreText: Boolean = true
      }
      val reported = try { PushdownDifferential.check("SELECT x FROM t WHERE x > 0", losing, held, "the file"); false }
      catch { case _: AssertionError => true }
      assertTrue("the oracle missed a lost row", reported)
    } finally ParquetDifferential.deleteRecursively(dir)
  }

  /** The seed is the repro key: the same seed must rebuild the same case. */
  @Test def sameSeedReproduces(): Unit =
    assertEquals(PushdownGen.generate(new Rng(4242L)).toString, PushdownGen.generate(new Rng(4242L)).toString)

  /** The shrinker must terminate and strictly reduce. */
  @Test def shrinkerReduces(): Unit = {
    var i = 0
    while (i < 40) {
      val c = PushdownGen.generate(new Rng(i.toLong))
      val size = c.queries.length.toLong * 10000000000000L + Shrinker.parquetSize(c.data)
      Shrinker.pushdownCase(c).take(60).foreach { s =>
        val smaller = s.queries.length.toLong * 10000000000000L + Shrinker.parquetSize(s.data)
        assertTrue(s"shrink did not reduce: $size -> $smaller", smaller < size)
        assertTrue(s"shrink left no query: $s", s.queries.nonEmpty)
      }
      i += 1
    }
  }
}

object ParquetPushdownFuzzTest {

  def stateLabel(s: Stats): String = s match {
    case Stats.Written => "written"
    case Stats.Arrow => "arrow"
    case Stats.Absent => "absent"
    case Stats.Truncated(_) => "truncated"
  }

  /** Whether `sql` names the column `name`, in any case. */
  private def reads(sql: String, name: String): Boolean =
    sql.toLowerCase(java.util.Locale.ROOT).contains(("\"" + name.replace("\"", "\"\"") + "\"").toLowerCase(java.util.Locale.ROOT))

  /** What a generated case puts in front of the scan, read off the case
    * alone (no file is written), for the guards. */
  def shapes(c: PushdownCase): Set[String] = {
    val files = c.data.files
    val names = c.data.viewColumns
    val nameKinds = names.flatMap { n =>
      Seq(
        if (n.matches("c[0-9]+")) Some("name plain") else None,
        if (n.contains('.')) Some("name with a dot") else None,
        if (n.endsWith(".")) Some("name ending in a dot") else None,
        if (n.endsWith(".") && names.contains(n.dropRight(1))) Some("name ending in a dot that another column's is") else None,
        if (n.contains(' ')) Some("name with a space") else None,
        if (n.contains('"')) Some("name with a quote") else None,
        if (n.exists(_ > 0x7f)) Some("name past ASCII") else None,
        if (n.exists(_.isUpper)) Some("name in capitals") else None).flatten
    }
    val kinds = c.queries.flatMap(_.predicate.kinds).map { k =>
      if (k.startsWith("literal ")) k else s"predicate $k"
    }
    val states = c.writer match {
      case Writer.ParquetMr => files.map(f => s"statistics ${stateLabel(f.statistics)}")
      case Writer.Engine => Nil
    }
    // Finding 1's shape: an Arrow file's float column holding NaN in a group,
    // under a comparison judged by the maximum.
    val nanUnderMax = c.writer == Writer.ParquetMr && files.exists { f =>
      f.statistics == Stats.Arrow && f.columns.indices.exists { i =>
        val col = f.columns(i)
        (col.kind == Kind.Float32 || col.kind == Kind.Float64) && f.groups.exists(_.rows.exists(r => PushdownSql.isNaN(r(i)))) &&
          c.queries.exists(q => reads(q.predicate.sql, col.name) && Seq(" > ", " >= ", " <> ", " != ").exists(q.predicate.sql.contains))
      }
    }
    val dotted = c.queries.exists(q => names.exists(n => n.contains('.') && reads(q.predicate.sql, n)))
    val typesHit = names.map(n => files.head.columns.find(_.name == n).get.kind.engineType).toSet
    (nameKinds ++ kinds ++ states ++ Seq(s"writer ${if (c.writer == Writer.Engine) "engine" else "parquet-mr"}") ++
      (if (nanUnderMax) Seq("a float column of an Arrow file holds NaN under >, >= or <>") else Nil) ++
      (if (dotted) Seq("a predicate reads a dotted name") else Nil) ++
      (if (typesHit.contains(DataType.DoubleType) || typesHit.contains(DataType.FloatType)) Seq("a float column") else Nil)).toSet
  }
}

package com.transformer.fuzz

import com.transformer.core._
import com.transformer.fuzz.MetaQueryGen.MetaCase
import com.transformer.fuzz.QueryGen.QueryCase
import com.transformer.job.TaskDag
import com.transformer.sql.parse.SqlParser
import com.transformer.sql.plan.LogicalBuilder
import net.sf.jsqlparser.statement.Statement
import net.sf.jsqlparser.statement.select.{ParenthesedSelect, PlainSelect, Select, SetOperationList}
import net.sf.jsqlparser.util.TablesNamesFinder
import org.junit.Assert._
import org.junit.Test

import java.util.Locale
import scala.collection.mutable
import scala.jdk.CollectionConverters._

/** The names a statement reads: the views [[TaskDag.viewsRead]] says a
  * statement reads, which a job waits for, `transformer query` and the
  * viewer register and a run records as lineage, are the views binding it
  * reads, the binder's answer (plans/testing/28, W1). Over the queries of
  * [[QueryGen]], [[MetaQueryGen]] and [[SqlTextGen]], with CTEs named as the
  * tables on purpose: MetaQueryGen's own CTEs take its relations' names
  * ([[MetaQueryGen.generateShadowing]]), and every other query is checked
  * as it is and inside [[Contexts]], which shadow its tables with CTEs of
  * their names, one of them read in the CTE's own body.
  *
  * A statement that does not parse, or that the binder refuses, has no
  * views to compare; the guard counts the ones that bind, and of those the
  * ones that shadow a table, so the corpus cannot quietly stop reaching the
  * shape the property is about, and it shows the rule `viewsRead` had
  * before, every name a WITH defines left out everywhere, failing it.
  */
class NamesFuzzTest {

  import NamesFuzzTest._

  @Test def fuzzWhatSingleTableQueriesReadUnderShadowingCtes(): Unit =
    Props.forAll[QueryCase](
      name = "names-read-query",
      gen = QueryGen.generate,
      shrink = Shrinker.queryCase,
      count = Props.seedCountOr(DefaultSeeds)
    ) { qc =>
      val catalog = queryCatalog(qc)
      (qc.sql +: Contexts.map(_(qc.sql, QueryGen.ViewName))).foreach(sql => readsWhatBindingReads(sql, catalog))
    }

  @Test def fuzzWhatMultiRelationQueriesReadWithCtesNamedAsTheirRelations(): Unit =
    Props.forAll[MetaCase](
      name = "names-read-meta",
      gen = MetaQueryGen.generateShadowing,
      shrink = Shrinker.metaCase,
      count = Props.seedCountOr(DefaultSeeds)
    ) { mc => readsWhatBindingReads(mc.bodySql, mc.env.catalog()); () }

  @Test def fuzzWhatFrontendTextsReadUnderShadowingCtes(): Unit =
    Props.forAll[SqlTextGen.TextCase](
      name = "names-read-text",
      gen = SqlTextGen.genTextCase,
      shrink = Shrinker.textCase,
      count = Props.seedCountOr(DefaultSeeds)
    ) { tc =>
      val catalog = tc.tables.catalog()
      val shadowed = Seq("t", "u")
      (tc.sql +: shadowed.flatMap(table => Contexts.map(_(tc.sql, table)))).foreach(sql =>
        readsWhatBindingReads(sql, catalog))
    }

  /** Over a fixed sample of every generator, enough statements bind, and
    * enough of those name a CTE as a table, and read that table in the CTE's
    * body, the shape of finding 1. The rule `viewsRead` had before disagrees
    * with the binder on that shape, so the property sees it. */
  @Test def theCorpusShadowsTablesAndTheOldRuleFailsIt(): Unit = {
    val counts = mutable.HashMap.empty[String, Int].withDefaultValue(0)
    val oldRuleWrong = mutable.ArrayBuffer.empty[String]
    def visit(sql: String, catalog: Catalog): Unit = {
      val verdict = readsWhatBindingReads(sql, catalog)
      counts(verdict) += 1
      if (verdict == "bound") {
        val stmt = SqlParser.parse(sql)
        val tables = catalog.viewNames.toSet
        val shadows = withItems(stmt).filter(item => tables(name(item.getAlias.getName)))
        if (shadows.nonEmpty) counts("shadowing") += 1
        if (shadows.exists(item => namesIn(item.getSelect)(name(item.getAlias.getName)))) counts("reads its own name") += 1
        if (oldViewsRead(sql) != TaskDag.viewsRead(sql)) oldRuleWrong += sql
      }
    }
    (0 until GuardSeeds).foreach { i =>
      val qc = QueryGen.generate(new Rng(GuardBase + i))
      (qc.sql +: Contexts.map(_(qc.sql, QueryGen.ViewName))).foreach(visit(_, queryCatalog(qc)))
      val mc = MetaQueryGen.generateShadowing(new Rng(GuardBase + i))
      visit(mc.bodySql, mc.env.catalog())
      val tc = SqlTextGen.genTextCase(new Rng(GuardBase + i))
      (tc.sql +: Seq("t", "u").flatMap(table => Contexts.map(_(tc.sql, table)))).foreach(visit(_, tc.tables.catalog()))
    }
    val report = s"${counts.toSeq.sortBy(_._1).mkString(", ")}; the old rule wrong on ${oldRuleWrong.size}"
    println(s"[names-read] $report")
    assertTrue(s"too few statements bind: $report", counts("bound") >= GuardSeeds * 4)
    assertTrue(s"too few shadow a table: $report", counts("shadowing") >= GuardSeeds * 2)
    assertTrue(s"too few read a table in the body of a CTE of its name: $report",
      counts("reads its own name") >= GuardSeeds)
    assertTrue(s"the old rule, every CTE's name left out, should fail on these: $report",
      oldRuleWrong.size >= GuardSeeds / 2)
  }

  /** The finding, and the shapes beside it, by hand. */
  @Test def aCteNamedAsTheTableItReadsReadsTheTable(): Unit = {
    val catalog = SqlTextGen.ReferenceTables.catalog()
    def reads(sql: String): Set[String] = {
      assertEquals(sql, "bound", readsWhatBindingReads(sql, catalog))
      TaskDag.viewsRead(sql)
    }
    assertEquals(Set("t"), reads("WITH t AS (SELECT a, b * 2 AS b FROM t WHERE a > 1) SELECT * FROM t"))
    assertEquals(Set("t"), reads("WITH x AS (SELECT * FROM t), t AS (SELECT * FROM x) SELECT a FROM t"))
    assertEquals(Set("t"), reads("WITH u AS (SELECT a FROM t) SELECT * FROM u JOIN u AS v ON u.a = v.a"))
    assertEquals(Set("t", "u"), reads("WITH u AS (SELECT a FROM u) SELECT u.a FROM u JOIN t ON u.a = t.a"))
    assertEquals(Set("u"), reads("WITH y AS (WITH u AS (SELECT a FROM u) SELECT * FROM u) SELECT * FROM y"))
  }
}

object NamesFuzzTest {

  val DefaultSeeds: Int = 300
  val GuardSeeds: Int = 200
  val GuardBase: Long = 280000L

  /** Ways to put a query that reads `table` under CTEs of that name: one
    * whose body is the query, which reads the table; the table copied into
    * a CTE and a CTE of its name over that copy, which the query then reads;
    * and the first inside another CTE's body. */
  val Contexts: Seq[(String, String) => String] = Seq(
    (q, table) => s"WITH $table AS ($q) SELECT * FROM $table",
    (q, table) => s"WITH x AS (SELECT * FROM $table), $table AS (SELECT * FROM x), q AS ($q) SELECT * FROM q",
    (q, table) => s"WITH y AS (WITH $table AS ($q) SELECT * FROM $table) SELECT * FROM y")

  def queryCatalog(qc: QueryCase): Catalog = {
    val c = new Catalog
    c.register(QueryGen.ViewName, qc.dataset.singlePartition())
    c
  }

  /** Whether the views `sql` reads, by [[TaskDag.viewsRead]], are the views
    * binding it over `catalog` reads: `bound` when they are, `unparsed` or
    * `refused` when there is nothing to compare; an assertion failure
    * otherwise. */
  def readsWhatBindingReads(sql: String, catalog: Catalog): String = {
    val said =
      try TaskDag.viewsRead(sql)
      catch { case _: IllegalArgumentException => return "unparsed" }
    val recorded = new Recorded(catalog)
    try { val _ = LogicalBuilder.build(sql, recorded.catalog) }
    catch { case _: IllegalArgumentException | _: ArithmeticException => return "refused" }
    assertEquals(s"the views this statement reads, as viewsRead says and as binding it reads them:\n  $sql",
      recorded.read.toSet, said)
    "bound"
  }

  /** `catalog`'s views, each recording its name when binding reads it. */
  private final class Recorded(of: Catalog) {
    val read: mutable.Set[String] = mutable.Set.empty
    val catalog: Catalog = new Catalog
    of.viewNames.foreach { name =>
      val view = of(name)
      catalog.register(name, new CatalogView {
        def schema: Schema = { read += name; view.schema }
        def numPartitions: Int = view.numPartitions
        def readPartition(p: Int): Iterator[ColumnarBatch] = view.readPartition(p)
      })
    }
  }

  private def name(written: String): String = SqlParser.unquote(written).toLowerCase(Locale.ROOT)

  /** Every WITH definition in `stmt`, nested ones included. */
  private def withItems(stmt: Statement): Seq[net.sf.jsqlparser.statement.select.WithItem[_]] = stmt match {
    case s: Select =>
      val own = Option(s.getWithItemsList).map(_.asScala.toSeq).getOrElse(Nil)
      val inner = s match {
        case l: SetOperationList => l.getSelects.asScala.toSeq.flatMap(withItems)
        case p: ParenthesedSelect => withItems(p.getSelect)
        case _: PlainSelect => Nil
        case _ => Nil
      }
      own.flatMap(item => item +: withItems(item.getSelect)) ++ inner
    case _ => Nil
  }

  /** The table names `select` writes anywhere, CTE or not. */
  private def namesIn(select: Select): Set[String] =
    new TablesNamesFinder().getTables(select: Statement).asScala.map(name).toSet ++
      withItems(select).flatMap(item => namesIn(item.getSelect))

  /** `viewsRead` as it was before plans/testing/28: the finder's tables
    * without any name a WITH anywhere in the statement defines. */
  def oldViewsRead(sql: String): Set[String] = {
    val stmt = SqlParser.parse(SqlParser.explained(sql).fold(sql)(_.query))
    val ctes = withItems(stmt).map(item => name(item.getAlias.getName)).toSet
    new TablesNamesFinder().getTables(stmt).asScala.iterator.map(name).filterNot(ctes).toSet
  }
}

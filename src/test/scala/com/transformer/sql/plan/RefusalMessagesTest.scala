package com.transformer.sql.plan

import com.transformer.bytecode.{ClassFile, ClassFiles}
import com.transformer.core.{Catalog, DataType, Field, MaterializedView, Schema}
import com.transformer.sql.parse.SqlParser
import org.junit.Assert._
import org.junit.Test

import java.nio.charset.StandardCharsets
import java.nio.file.{Files, Path, Paths}
import scala.jdk.CollectionConverters._

/** Every message a refusal in `sql/plan` and `sql/parse` can raise is read by
  * a test or a script ([[RefusalMessages]]), or has its line in the ledger,
  * `refusals.tsv`, with the reason none can read it (plans/testing/28, W4). A
  * refusal whose text no test reads can say anything, the wrong thing
  * included, and nothing fails. */
class RefusalMessagesTest {

  import RefusalMessagesTest._

  @Test def everyRefusalIsReadByATestOrHasItsLedgerLine(): Unit = {
    val sites = RefusalMessages.sites(classFiles)
    val readers = RefusalMessages.readers(testFiles, Paths.get(""))
    val ledger = Ledger
    val byId = sites.groupBy(_.id)
    val read = sites.flatMap(s => readers.readerOf(s).map(s -> _))
    val unread = sites.filterNot(s => read.exists(_._1 == s))
    val unlisted = unread.filterNot(s => ledger.contains(s.id))
    val stale = ledger.keys.filterNot(byId.contains).toSeq.sorted
    val nowRead = read.collect { case (s, by) if ledger.contains(s.id) => s"${s.id.replace("\t", " ")}: now read by $by" }
    val tallies = s"${sites.size} sites: ${read.size} read by a test, ${unread.size} in the ledger " +
      s"(${ledger.values.count(_.startsWith("unreachable"))} unreachable, ${ledger.values.count(_.startsWith("held"))} held, " +
      s"${ledger.values.count(r => !r.startsWith("unreachable") && !r.startsWith("held"))} read another way)"
    println(s"[refusals] $tallies")
    def lines(xs: Seq[String]) = xs.map("\n  " + _).mkString
    assertTrue(s"$tallies\nThese refusals' texts no test reads. Write a test that reads each, or give it a line in " +
      s"src/test/scala/com/transformer/sql/plan/refusals.tsv (where, template, reason):" +
      lines(unlisted.map(s => s"${s.id}\t(line ${s.line})")), unlisted.isEmpty)
    assertTrue(s"The ledger lists sites that are gone; delete their lines:${lines(stale)}", stale.isEmpty)
    assertTrue(s"A test reads these now; delete their ledger lines:${lines(nowRead)}", nowRead.isEmpty)
  }

  /** The refusals no other test read, each run as a query writes it and
    * held to its words. */
  @Test def theRefusalsNoOtherTestReadSayWhatTheQueryWrote(): Unit = {
    def bound(sql: String): String = refusal(LogicalBuilder.build(sql, catalog))
    assertEquals("OFFSET given twice: as LIMIT offset, count and as OFFSET", bound("SELECT a FROM t LIMIT 1, 2 OFFSET 3"))
    assertEquals("ALL is not supported in this position", bound("SELECT a, ALL FROM t"))
    assertEquals("ALL is not supported in this position", bound("SELECT a FROM t GROUP BY ALL"))
    assertEquals("LAG requires an argument", bound("SELECT LAG() OVER (ORDER BY a) FROM t"))
    assertEquals("SUM requires an argument", bound("SELECT SUM() OVER () FROM t"))
    assertEquals("Empty SQL statement", refusal(SqlParser.parse("  ")))
    // JSqlParser overflows its own thread's stack on 2000 nested CASEs, in a
    // third of a second, before the depth is measured.
    assertEquals("The query nests too deeply to parse; the limit is 256 levels",
      refusal(SqlParser.parse("SELECT " + "CASE WHEN TRUE THEN " * 10000 + "1" + " END" * 10000)))
  }
}

object RefusalMessagesTest {

  /** `t(a INT, b INT)`, with no rows: what the refusals below bind over. */
  private lazy val catalog: Catalog = {
    val c = new Catalog
    c.register("t", new MaterializedView(Schema(Vector(Field("a", DataType.IntType), Field("b", DataType.IntType))),
      IndexedSeq(IndexedSeq.empty)))
    c
  }

  private def refusal(refused: => Any): String =
    try { refused; fail("accepted"); "" } catch { case e: IllegalArgumentException => e.getMessage }


  private lazy val classFiles: Seq[ClassFile] =
    Seq(LogicalBuilder.getClass, SqlParser.getClass).map(ClassFiles.locationOf).distinct.flatMap(ClassFiles.read)

  /** The test sources and scripts the runfiles hold. */
  private lazy val testFiles: Seq[Path] = {
    val roots = Seq("src/test").map(Paths.get(_)).filter(Files.isDirectory(_))
    roots.flatMap(r => Files.walk(r).iterator.asScala.filter(p => Files.isRegularFile(p) &&
      Seq(".scala", ".test", ".txt").exists(p.toString.endsWith)).toSeq)
  }

  /** `refusals.tsv`: each site no test reads, by its id, and why. */
  private lazy val Ledger: Map[String, String] = {
    val path = Paths.get("src/test/scala/com/transformer/sql/plan/refusals.tsv")
    new String(Files.readAllBytes(path), StandardCharsets.UTF_8).split("\n").toSeq
      .filter(l => l.trim.nonEmpty && !l.startsWith("#"))
      .map { l =>
        val parts = l.split("\t", 3)
        require(parts.length == 3, s"a ledger line is where, template and reason: $l")
        s"${parts(0)}\t${parts(1)}" -> parts(2)
      }.toMap
  }
}

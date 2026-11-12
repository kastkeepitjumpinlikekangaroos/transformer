package com.transformer.sql.plan

import com.transformer.core._
import com.transformer.fuzz.DataGen
import com.transformer.fuzz.oracle.CleanRejection
import com.transformer.job.TaskDag
import com.transformer.sql.exec.SqlEngine
import com.transformer.sql.plan.Semantics.{Generated, Raised}

import scala.util.control.NonFatal

/** The table of names, `names.txt` (plans/testing/28, W3): small statements
  * over two fixed tables, each with the views it reads (`TaskDag.viewsRead`,
  * the binder's answer) and what it returns, its columns and rows, or the
  * refusal that says why it returns nothing. Each column of the tables holds
  * values no other column holds, so a row shows which column each name read.
  *
  * The lines are grouped as the rules are: a column qualified, unqualified
  * and ambiguous; names that differ only by case, quoted and not; an output
  * name in ORDER BY, GROUP BY and HAVING; ORDER BY a name against a
  * position; a star, qualified, with an alias, over a join; a CTE shadowing a
  * table, another table's name and another CTE; two columns of one name read
  * by name, by star and by position; and the expressions a GROUP BY key
  * matches. A finding held for the user has its line, the answer as it is,
  * under a comment that says so. */
object NameTable {

  val File = "names.txt"

  /** `t(a INT, b INT, s STRING, f DOUBLE)` and `u(a INT, c INT)`. */
  private val T: DataGen.Dataset = DataGen.Dataset(
    Schema(Vector(Field("a", DataType.IntType), Field("b", DataType.IntType), Field("s", DataType.StringType),
      Field("f", DataType.DoubleType))),
    IndexedSeq[Array[Any]](
      Array[Any](1, 10, "x", 1.5),
      Array[Any](2, 20, "y", Double.NaN),
      Array[Any](3, 30, null, -0.0)))

  private val U: DataGen.Dataset = DataGen.Dataset(
    Schema(Vector(Field("a", DataType.IntType), Field("c", DataType.IntType))),
    IndexedSeq[Array[Any]](Array[Any](1, 100), Array[Any](3, 300)))

  def catalog(): Catalog = {
    val c = new Catalog
    c.register("t", T.singlePartition())
    c.register("u", U.singlePartition())
    c
  }

  /** The statements, each group under its heading; a line starting `# ` is a
    * comment the table keeps above the next statement. */
  val Groups: Seq[(String, Seq[String])] = Seq(
    "A column: unqualified, qualified by its table or its alias, ambiguous between two tables, unknown" -> Seq(
      "SELECT a FROM t",
      "SELECT t.a FROM t",
      "SELECT x.a FROM t x",
      "SELECT t.a FROM t x",
      "SELECT b, c FROM t JOIN u ON t.a = u.a",
      "SELECT a FROM t JOIN u ON t.a = u.a",
      "SELECT t.a, u.a FROM t JOIN u ON t.a = u.a",
      "SELECT u.b FROM t JOIN u ON t.a = u.a",
      "SELECT nope FROM t"),
    "Names that differ only by case, quoted and not: one name" -> Seq(
      "SELECT A, T.B FROM T",
      "SELECT \"A\", \"t\".\"B\" FROM \"T\"",
      "SELECT a AS \"Mixed Case\" FROM t ORDER BY \"mixed case\" DESC",
      "WITH \"Q\" AS (SELECT a FROM t) SELECT q.a FROM Q"),
    "An output name in ORDER BY: the output column first, then the input's" -> Seq(
      "SELECT -a AS a FROM t ORDER BY a",
      "SELECT -a AS a FROM t ORDER BY t.a",
      "SELECT -a AS a FROM t ORDER BY a + 0",
      "SELECT -a AS b FROM t ORDER BY b",
      "SELECT a AS x FROM t ORDER BY x DESC",
      "SELECT a AS x FROM t ORDER BY x + 0 DESC",
      "SELECT a AS x, b AS x FROM t ORDER BY x"),
    "An output name in GROUP BY and HAVING: the input's column" -> Seq(
      "SELECT a + 1 AS a, COUNT(*) AS n FROM t GROUP BY a",
      "SELECT b AS a, COUNT(*) AS n FROM t GROUP BY b, a HAVING a > 1",
      "# Held for the user (plans/testing/11): GROUP BY an output column's name, which Postgres reads and SQL does not.",
      "SELECT a % 2 AS p, COUNT(*) AS n FROM t GROUP BY p",
      "SELECT a, COUNT(*) AS n FROM t GROUP BY a HAVING n > 1"),
    "ORDER BY a name against a position" -> Seq(
      "SELECT b, a FROM t ORDER BY 2 DESC",
      "SELECT b, a FROM t ORDER BY (2) DESC",
      "SELECT b, a FROM t ORDER BY 3",
      "SELECT a AS \"2\" FROM t ORDER BY \"2\" DESC",
      "SELECT b, a FROM t ORDER BY +2"),
    "A star: every column, qualified by a table or an alias, beside other items" -> Seq(
      "SELECT * FROM t",
      "SELECT t.* FROM t",
      "SELECT x.* FROM t x",
      "SELECT t.* FROM t x",
      "SELECT *, a AS a2 FROM u",
      "SELECT t.*, u.c FROM t JOIN u ON t.a = u.a",
      "SELECT * FROM t JOIN u ON t.a = u.a",
      "# Held for the user (plans/testing/12, C1): an alias after a qualified star, which names no column, is dropped.",
      "SELECT u.* AS foo FROM u"),
    "A CTE's name: the CTE after its definition, the table of that name in its own body and before it" -> Seq(
      "WITH t AS (SELECT a, b * 2 AS b FROM t WHERE a > 1) SELECT a, b FROM t",
      "WITH u AS (SELECT a FROM t) SELECT * FROM u",
      "WITH x AS (SELECT * FROM t), t AS (SELECT a FROM x WHERE a < 3) SELECT * FROM t",
      "WITH c AS (SELECT a FROM t), d AS (WITH c AS (SELECT a * 10 AS a FROM c) SELECT * FROM c) SELECT * FROM d",
      "WITH c AS (SELECT a FROM t), d AS (WITH t AS (SELECT a FROM u) SELECT * FROM t) SELECT * FROM c JOIN d ON c.a = d.a",
      "WITH c AS (SELECT a FROM t), c AS (SELECT a FROM u) SELECT * FROM c",
      "WITH c AS (SELECT a FROM c) SELECT * FROM c",
      "WITH RECURSIVE r AS (SELECT 1 AS n UNION ALL SELECT n + 1 FROM r WHERE n < 3) SELECT * FROM r"),
    "Two columns of one name: ambiguous by name, each itself by star and by position" -> Seq(
      "WITH c AS (SELECT a AS x, b AS x FROM t) SELECT x FROM c",
      "WITH c AS (SELECT a AS x, b AS x FROM t) SELECT * FROM c",
      "WITH c AS (SELECT a AS x, b AS x FROM t) SELECT c.* FROM c",
      "WITH c AS (SELECT a AS x, b AS x FROM t) SELECT * FROM c ORDER BY 2 DESC",
      "WITH c AS (SELECT a AS x, b AS x FROM t) SELECT * FROM c ORDER BY x",
      "WITH c AS (SELECT a AS x, b AS x FROM t) SELECT COUNT(*) AS n FROM c",
      "WITH c AS (SELECT a AS x, b AS x FROM t) SELECT * FROM c GROUP BY 1, 2",
      "WITH c (p, q) AS (SELECT a AS x, b AS x FROM t) SELECT p, q FROM c",
      "WITH c AS (SELECT * FROM t JOIN u ON t.a = u.a) SELECT * FROM c",
      "WITH c AS (SELECT * FROM t JOIN u ON t.a = u.a) SELECT a FROM c"),
    "A GROUP BY key: the expression it is however it is written, literals by type and bits" -> Seq(
      "SELECT a % 2 AS p, COUNT(*) AS n FROM t GROUP BY a % 2",
      "SELECT t.a % 2 AS p, COUNT(*) AS n FROM t GROUP BY (A % 2)",
      "SELECT a % 2 AS p, COUNT(*) AS n FROM t GROUP BY 1",
      "SELECT 2 % a AS p, COUNT(*) AS n FROM t GROUP BY a % 2",
      "SELECT f = 'NaN' AS k, COUNT(*) AS n FROM t GROUP BY f = 'NaN'",
      "SELECT f = 'NaN' AS k, COUNT(*) AS n FROM t GROUP BY 1",
      "SELECT COALESCE(f, '-0.0') AS k, COUNT(*) AS n FROM t GROUP BY COALESCE(f, '-0.0')",
      "SELECT COALESCE(f, '-0.0') AS k, COUNT(*) AS n FROM t GROUP BY COALESCE(f, '0.0')",
      "SELECT MAX(CASE WHEN a = 3 THEN CAST('-0.0' AS DOUBLE) END) AS m0, " +
        "MAX(CASE WHEN a = 3 THEN CAST('0.0' AS DOUBLE) END) AS m1 FROM t"))

  def generate(): Generated = {
    val catalog = this.catalog()
    val raised = Vector.newBuilder[Raised]
    val body = Groups.flatMap { case (heading, lines) =>
      ("" +: s"# $heading" +: lines.map { sql =>
        if (sql.startsWith("# ")) sql
        else {
          val (shown, error) = outcome(sql, catalog)
          error.foreach(raised += _)
          s"$sql\n    -> $shown"
        }
      }).flatMap(_.split("\n", -1))
    }
    Generated(Semantics.header(File, About) ++ body.drop(1), raised.result(), Vector.empty)
  }

  private val About: Seq[String] = Seq(
    "The names a query reads, groups by and outputs (plans/testing/28, W3): each statement, the views it reads",
    "(TaskDag.viewsRead, which a job waits for and the binder agrees with), and what it returns, its columns and",
    "rows (in the order returned under ORDER BY, sorted otherwise), or the refusal that says why it returns nothing.",
    "",
    "t(a INT, b INT, s STRING, f DOUBLE) holds (1, 10, 'x', 1.5), (2, 20, 'y', NaN) and (3, 30, NULL, -0.0);",
    "u(a INT, c INT) holds (1, 100) and (3, 300). No value of one column is another's, so a row shows which column",
    "each name read. A group of zeros reads back as 0.0, as README's NaN and -0.0 say.")

  /** What `sql` returns over `catalog`, as the table shows it, and the error
    * it raised, if it raised one. */
  private def outcome(sql: String, catalog: Catalog): (String, Option[Raised]) = {
    val reads =
      try Some(TaskDag.viewsRead(sql).toSeq.sorted).filter(_.nonEmpty).fold("nothing")(_.mkString(", "))
      catch { case NonFatal(e) => s"(${Semantics.message(e)})" }
    val bound = try Right(LogicalBuilder.build(sql, catalog)) catch { case NonFatal(e) => Left(e) }
    bound match {
      case Left(e) => (s"reads $reads; bind error: ${Semantics.message(e)}", Some(Raised(sql, CleanRejection.Phase.Bind, e)))
      case Right(_) =>
        try {
          val q = SqlEngine.execute(sql, catalog)
          val types = q.schema.fields.map(_.dataType)
          val rows = scala.collection.mutable.ArrayBuffer.empty[String]
          try q.batches.foreach { b =>
            (0 until b.numRows).foreach { r =>
              rows += types.indices.map(c =>
                Semantics.showValue(if (b.column(c).isNull(r)) null else b.column(c).getBoxed(r), types(c)))
                .mkString("(", ", ", ")")
            }
          } finally q.close()
          val ordered = if (sql.contains("ORDER BY")) rows.toSeq else rows.toSeq.sorted
          val columns = q.schema.fields.map(f => s"${f.name} ${DataType.sqlName(f.dataType)}").mkString(", ")
          (s"reads $reads; $columns: ${ordered.mkString(" ")}", None)
        } catch {
          case NonFatal(e) => (s"reads $reads; run error: ${Semantics.message(e)}", Some(Raised(sql, CleanRejection.Phase.Run, e)))
        }
    }
  }
}

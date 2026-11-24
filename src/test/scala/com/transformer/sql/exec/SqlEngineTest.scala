package com.transformer.sql.exec

import com.transformer.core._
import com.transformer.read.csv.{CsvOptions, CsvReader}
import com.transformer.sql.plan.{AggExprMin, ColRefExpr}
import org.junit.Assert._
import org.junit.Test

import java.nio.file.{Files, Path}

class SqlEngineTest {

  private def tmpCsv(name: String, contents: String): Path = {
    val dir = Files.createTempDirectory("sql-engine-")
    val p = dir.resolve(name)
    Files.writeString(p, contents)
    p
  }

  private def catalogWith(view: (String, CatalogView)): Catalog = {
    val c = new Catalog
    c.register(view._1, view._2)
    c
  }

  private def collectAllRows(q: ExecutedQuery): Seq[Map[String, Any]] = {
    val buf = scala.collection.mutable.ArrayBuffer.empty[Map[String, Any]]
    while (q.batches.hasNext) {
      val b = q.batches.next()
      var r = 0
      while (r < b.numRows) {
        buf += q.schema.fieldNames.zipWithIndex.map { case (n, i) =>
          n -> (if (b.column(i).isNull(r)) null else b.column(i).getBoxed(r))
        }.toMap
        r += 1
      }
    }
    buf.toSeq
  }

  // ---- Found by --config=verify and decided by plans/testing/17 ---------

  /** A view built in Scala over `rows` of one column `s` of `t`. */
  private def scalaView(t: DataType, rows: Any*): Catalog = {
    val schema = Schema(Vector(Field("s", t)))
    val b = new ColumnarBatch(schema, math.max(1, rows.size))
    rows.zipWithIndex.foreach { case (v, r) => b.column(0).setBoxed(r, v) }
    b.setNumRows(rows.size)
    catalogWith("v" -> new CatalogView {
      def schema: Schema = b.schema
      def numPartitions: Int = 1
      def readPartition(p: Int): Iterator[ColumnarBatch] = Iterator.single(b)
    })
  }

  /** A UNION ALL's result is named as its left side is, and so is every
    * batch of it: the right side's batches kept the right side's names, so
    * `CsvWriter` refused them ("Batch schema Schema(k:int?) does not match
    * writer schema Schema(x:int?)"). */
  @Test def aUnionAllsBatchesCarryItsNamesAndWriteAsCsv(): Unit = {
    val t = tmpCsv("t.csv", "a,b\n1,x\n2,y\n")
    val u = tmpCsv("u.csv", "k,n\n3,z\n")
    val c = new Catalog
    c.register("t", CsvReader.fromPath(t.toString, CsvOptions()))
    c.register("u", CsvReader.fromPath(u.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT a AS x FROM t UNION ALL SELECT k FROM u", c)
    val dir = Files.createTempDirectory("sql-engine-union-")
    val written = com.transformer.write.csv.CsvWriter.writePartitioned(dir, q.schema,
      (0 until q.numPartitions).map(q.partition))
    assertEquals(3L, written.rows)
    val back = SqlEngine.execute("SELECT x FROM r ORDER BY x",
      catalogWith("r" -> CsvReader.fromPath(dir.toString, CsvOptions())))
    assertEquals(Seq(1, 2, 3), collectAllRows(back).map(_("x")))
    val again = SqlEngine.execute("SELECT a AS x FROM t UNION ALL SELECT k FROM u", c)
    again.batches.foreach(b => assertEquals(Vector("x"), b.schema.fieldNames))
  }

  /** ABS(NULL) is NULL of the NULL type, its vector one of NULLs: it was a
    * DOUBLE vector under a column declared NULL. */
  @Test def absOfNullIsANullColumn(): Unit = {
    val q = SqlEngine.execute("SELECT ABS(NULL) AS x", new Catalog)
    assertEquals(DataType.NullType, q.schema.fields.head.dataType)
    val b = q.batches.next()
    assertEquals(DataType.NullType, b.column(0).dataType)
    assertTrue(b.column(0).isNull(0))
  }

  /** Half a surrogate pair is no text (decision 2 of plans/testing/17): SQL
    * passed through the Scala API, as a Java string, can hold one in a
    * literal, and the literal is refused. */
  @Test def aStringLiteralHoldingHalfASurrogatePairIsRefused(): Unit = {
    val half = s"ab${0xd800.toChar}"
    val e = assertThrows(classOf[IllegalArgumentException], () => { val _ = SqlEngine.execute(s"SELECT '$half' AS s", new Catalog) })
    assertEquals("The string literal 'ab\\ud800' holds half a surrogate pair, U+D800 at char 2, which is no text",
      e.getMessage)
    val esc = assertThrows(classOf[IllegalArgumentException], () => {
      val _ = SqlEngine.execute(s"SELECT 'x' LIKE 'x' ESCAPE '${0xdc00.toChar}' AS m", new Catalog)
    })
    assertTrue(esc.getMessage, esc.getMessage.contains("holds half a surrogate pair, U+DC00"))
    val whole = s"a${0xd83d.toChar}${0xde00.toChar}"
    val q = SqlEngine.execute(s"SELECT '$whole' AS s", new Catalog)
    assertEquals(whole, q.batches.next().column(0).getBoxed(0))
  }

  /** A view built in Scala can hold half a surrogate pair, and is refused:
    * a [[MaterializedView]] when it is built, a view of one's own when a
    * scan reads it, naming the column and row. */
  @Test def aViewBuiltInScalaHoldingHalfASurrogatePairIsRefused(): Unit = {
    val half = s"x${0xdbff.toChar}"
    val schema = Schema(Vector(Field("s", DataType.StringType)))
    val b = new ColumnarBatch(schema, 2)
    b.column(0).setBoxed(0, "fine")
    b.column(0).setBoxed(1, half)
    b.setNumRows(2)
    val built = assertThrows(classOf[IllegalArgumentException], () => { val _ = new MaterializedView(schema, IndexedSeq(IndexedSeq(b))) })
    assertTrue(built.getMessage, built.getMessage.startsWith("Column 's' of a view built in Scala, row 1 of a batch: 'x\\udbff' holds half a surrogate pair, U+DBFF at char 1"))
    val scanned = assertThrows(classOf[IllegalArgumentException], () =>
      SqlEngine.execute("SELECT UPPER(s) AS u FROM v", scalaView(DataType.StringType, "ok", half)).batches.foreach(_ => ()))
    assertTrue(scanned.getMessage, scanned.getMessage.startsWith("Column 's' of a view built in Scala, row 1 of a batch"))
    val fine = SqlEngine.execute("SELECT s FROM v", scalaView(DataType.StringType, "ok", s"${0xd83d.toChar}${0xde00.toChar}"))
    assertEquals(2, collectAllRows(fine).size)
  }

  @Test def selectStarReturnsAllRows(): Unit = {
    val p = tmpCsv("a.csv", "id,name\n1,alice\n2,bob\n3,charlie\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT * FROM t", cat)
    assertEquals(Vector("id", "name"), q.schema.fieldNames)
    val rows = collectAllRows(q)
    assertEquals(3, rows.size)
    assertEquals(1, rows.head("id"))
    assertEquals("alice", rows.head("name"))
  }

  @Test def whereFiltersRows(): Unit = {
    val p = tmpCsv("a.csv", "id,score\n1,10\n2,90\n3,30\n4,75\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT id FROM t WHERE score > 50", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq(2, 4), rows.map(_("id")))
  }

  @Test def projectArithmeticAndAlias(): Unit = {
    val p = tmpCsv("a.csv", "x\n1\n2\n3\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT x * 2 AS doubled FROM t", cat)
    assertEquals(Vector("doubled"), q.schema.fieldNames)
    val rows = collectAllRows(q)
    assertEquals(Seq(2, 4, 6), rows.map(_("doubled")))
  }

  @Test def caseExpressionBranches(): Unit = {
    val p = tmpCsv("a.csv", "x\n5\n50\n500\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT CASE WHEN x < 10 THEN 'small' WHEN x < 100 THEN 'mid' ELSE 'big' END AS bucket FROM t", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq("small", "mid", "big"), rows.map(_("bucket")))
  }

  @Test def groupByCountAndSum(): Unit = {
    val p = tmpCsv("a.csv", "cat,score\nA,1\nA,2\nB,3\nB,4\nB,5\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT cat, COUNT(*) AS n, SUM(score) AS s FROM t GROUP BY cat", cat)
    val rows = collectAllRows(q).sortBy(_("cat").toString)
    assertEquals(2, rows.size)
    assertEquals("A", rows(0)("cat"))
    assertEquals(2L, rows(0)("n"))
    assertEquals(3L, rows(0)("s"))
    assertEquals("B", rows(1)("cat"))
    assertEquals(3L, rows(1)("n"))
    assertEquals(12L, rows(1)("s"))
  }

  @Test def groupByPositionalOrdinal(): Unit = {
    val p = tmpCsv("a.csv",
      "product_id,is_food_item\n1,true\n1,false\n2,true\n2,true\n3,false\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    // `GROUP BY 2` should mean "group by the 2nd select item" (product_id),
    // matching BigQuery/Postgres semantics.
    val q = SqlEngine.execute(
      "SELECT MAX(CASE WHEN is_food_item THEN 1 ELSE 0 END) AS m, product_id " +
        "FROM t GROUP BY 2", cat)
    val rows = collectAllRows(q).sortBy(_("product_id").toString)
    assertEquals(3, rows.size)
    assertEquals(1, rows(0)("product_id"))
    assertEquals(1, rows(0)("m"))
    assertEquals(2, rows(1)("product_id"))
    assertEquals(1, rows(1)("m"))
    assertEquals(3, rows(2)("product_id"))
    assertEquals(0, rows(2)("m"))
  }

  @Test def groupByOrdinalMixedWithColumn(): Unit = {
    val p = tmpCsv("a.csv", "cat,sub,score\nA,x,1\nA,x,2\nA,y,3\nB,x,4\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT cat, sub, SUM(score) AS s FROM t GROUP BY 1, sub", cat)
    val rows = collectAllRows(q).sortBy(r => (r("cat").toString, r("sub").toString))
    assertEquals(3, rows.size)
    assertEquals(("A", "x", 3L), (rows(0)("cat"), rows(0)("sub"), rows(0)("s")))
    assertEquals(("A", "y", 3L), (rows(1)("cat"), rows(1)("sub"), rows(1)("s")))
    assertEquals(("B", "x", 4L), (rows(2)("cat"), rows(2)("sub"), rows(2)("s")))
  }

  @Test def groupByOrdinalOutOfRangeRejected(): Unit = {
    val p = tmpCsv("a.csv", "x\n1\n2\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val ex = try { SqlEngine.execute("SELECT x, COUNT(*) FROM t GROUP BY 5", cat); null }
      catch { case e: IllegalArgumentException => e }
    assertNotNull(ex)
    assertTrue(ex.getMessage, ex.getMessage.contains("GROUP BY position 5"))
  }

  @Test def groupByOrdinalReferencingAggregateRejected(): Unit = {
    val p = tmpCsv("a.csv", "cat,score\nA,1\nA,2\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val ex = try { SqlEngine.execute("SELECT cat, SUM(score) FROM t GROUP BY 2", cat); null }
      catch { case e: IllegalArgumentException => e }
    assertNotNull(ex)
    assertTrue(ex.getMessage, ex.getMessage.contains("aggregate"))
  }

  @Test def orderByPositionalOrdinal(): Unit = {
    val p = tmpCsv("a.csv", "id,score\n1,10\n2,90\n3,30\n4,75\n5,5\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    // `ORDER BY 2 DESC` means "sort by the 2nd select item" (score), matching
    // BigQuery/Postgres semantics and `GROUP BY <ordinal>` above.
    val q = SqlEngine.execute("SELECT id, score FROM t ORDER BY 2 DESC", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq(2, 4, 3, 1, 5), rows.map(_("id")))
    assertEquals(Seq(90, 75, 30, 10, 5), rows.map(_("score")))
  }

  @Test def orderByOrdinalMixedWithColumnAndDirections(): Unit = {
    val p = tmpCsv("a.csv", "cat,score\nB,1\nA,2\nB,3\nA,1\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT cat, score FROM t ORDER BY 1 ASC, score DESC", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq("A", "A", "B", "B"), rows.map(_("cat")))
    assertEquals(Seq(2, 1, 3, 1), rows.map(_("score")))
  }

  @Test def orderByOrdinalReferencingAggregate(): Unit = {
    val p = tmpCsv("a.csv", "cat,score\nA,1\nA,2\nB,30\nB,4\nC,7\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    // Unlike GROUP BY, an ORDER BY position may point at an aggregate output.
    val q = SqlEngine.execute(
      "SELECT cat, SUM(score) AS s FROM t GROUP BY cat ORDER BY 2 DESC", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq("B", "C", "A"), rows.map(_("cat")))
    assertEquals(Seq(34L, 7L, 3L), rows.map(_("s")))
  }

  @Test def orderByOrdinalReferencingGroupKey(): Unit = {
    val p = tmpCsv("a.csv", "cat,score\nA,1\nC,2\nB,30\nB,4\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT cat, COUNT(*) AS n FROM t GROUP BY cat ORDER BY 1 DESC", cat)
    assertEquals(Seq("C", "B", "A"), collectAllRows(q).map(_("cat")))
  }

  @Test def orderByOrdinalOverDistinct(): Unit = {
    val p = tmpCsv("a.csv", "a,b\n1,x\n2,y\n1,x\n3,z\n2,y\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    // With DISTINCT the sort sits above the dedup and binds against the
    // projection, so the ordinal is a direct position in the output schema.
    val q = SqlEngine.execute("SELECT DISTINCT a, b FROM t ORDER BY 2 DESC", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq("z", "y", "x"), rows.map(_("b")))
    assertEquals(Seq(3, 2, 1), rows.map(_("a")))
  }

  @Test def orderByOrdinalOverDistinctExpression(): Unit = {
    val p = tmpCsv("a.csv", "x\n3\n1\n3\n2\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT DISTINCT x * 10 AS s FROM t ORDER BY 1", cat)
    assertEquals(Seq(10, 20, 30), collectAllRows(q).map(_("s")))
  }

  @Test def orderByOrdinalOverUnion(): Unit = {
    val a = tmpCsv("a.csv", "id,v\n2,b\n4,d\n")
    val b = tmpCsv("b.csv", "id,v\n1,a\n3,c\n")
    val cat = new Catalog
    cat.register("a", CsvReader.fromPath(a.toString, CsvOptions()))
    cat.register("b", CsvReader.fromPath(b.toString, CsvOptions()))
    // The union's ORDER BY binds against the union output, so the ordinal is a
    // position in that schema (names come from the leftmost arm).
    val q = SqlEngine.execute(
      "SELECT id, v FROM a UNION ALL SELECT id, v FROM b ORDER BY 1 DESC", cat)
    assertEquals(Seq(4, 3, 2, 1), collectAllRows(q).map(_("id")))
  }

  @Test def orderByOrdinalOverWindowColumn(): Unit = {
    val p = tmpCsv("a.csv", "name,score\na,10\nb,30\nc,20\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT name, ROW_NUMBER() OVER (ORDER BY score DESC) AS rn FROM t ORDER BY 2", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq("b", "c", "a"), rows.map(_("name")))
    assertEquals(Seq(1L, 2L, 3L), rows.map(_("rn")))
  }

  @Test def orderByOrdinalOutOfRangeRejected(): Unit = {
    val p = tmpCsv("a.csv", "x\n1\n2\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val ex = try { SqlEngine.execute("SELECT x FROM t ORDER BY 5", cat); null }
      catch { case e: IllegalArgumentException => e }
    assertNotNull(ex)
    assertTrue(ex.getMessage, ex.getMessage.contains("ORDER BY position 5"))
  }

  @Test def orderByOrdinalZeroRejected(): Unit = {
    val p = tmpCsv("a.csv", "x\n1\n2\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val ex = try { SqlEngine.execute("SELECT DISTINCT x FROM t ORDER BY 0", cat); null }
      catch { case e: IllegalArgumentException => e }
    assertNotNull(ex)
    assertTrue(ex.getMessage, ex.getMessage.contains("ORDER BY position 0"))
  }

  @Test def orderBySignedLiteralIsNotAnOrdinal(): Unit = {
    val p = tmpCsv("a.csv", "id,score\n3,10\n1,90\n2,30\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    // Only a BARE integer literal is an ordinal; `+9` parses as a
    // SignedExpression, matching GROUP BY and BigQuery/Postgres/MySQL, so it
    // is no out-of-range position. It is a constant, which orders nothing,
    // and is refused as one (plans/robustness/23).
    val ex = try { SqlEngine.execute("SELECT id, score FROM t ORDER BY +9", cat); null }
      catch { case e: IllegalArgumentException => e }
    assertNotNull(ex)
    assertTrue(ex.getMessage, ex.getMessage.startsWith("ORDER BY +9 reads no column"))
  }

  @Test def orderByOrdinalAndNameBothReachAnAlias(): Unit = {
    val p = tmpCsv("a.csv", "a,b\n1,5\n4,4\n2,1\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    // A position and the alias both name the output column, which the sort
    // reads above the projection.
    val named = SqlEngine.execute("SELECT a + b AS s FROM t ORDER BY s DESC", cat)
    assertEquals(Seq(8, 6, 3), collectAllRows(named).map(_("s")))
    val q = SqlEngine.execute("SELECT a + b AS s FROM t ORDER BY 1 DESC", cat)
    assertEquals(Seq(8, 6, 3), collectAllRows(q).map(_("s")))
  }

  @Test def orderByOrdinalOverWindowInsideArithmetic(): Unit = {
    val p = tmpCsv("a.csv", "id,val\n1,10\n2,40\n3,15\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    // The ordinal names the output column `val - LAG(val) OVER (...)`, which
    // the projection computes before the sort reads it.
    val q = SqlEngine.execute(
      "SELECT id, val - LAG(val, 1, 0) OVER (ORDER BY id) AS delta FROM t ORDER BY 2 DESC", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq(2, 1, 3), rows.map(_("id")))
    assertEquals(Seq(30, 10, -25), rows.map(_("delta")))
  }

  // --- Grouping parentheses -------------------------------------------------
  // JSqlParser parses `(expr)` as a single-element ParenthesedExpressionList,
  // so every AST walk in LogicalBuilder has to see through it. These pin the
  // shapes that reach a different walk: the binder, `childExpressions` (which
  // drives aggregate / window collection), the post-aggregation rebinder, alias
  // derivation, and ordinal recognition.

  @Test def groupingParenNestedInArithmetic(): Unit = {
    val p = tmpCsv("a.csv", "a,b,c\n2,3,4\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    // The paren node is NOT at the top here — it is the Multiplication's left
    // operand, so the binder only reaches it by recursing.
    val q = SqlEngine.execute("SELECT (a + b) * c AS s FROM t", cat)
    assertEquals(Seq(20), collectAllRows(q).map(_("s")))
  }

  @Test def groupingParenChangesPrecedence(): Unit = {
    val p = tmpCsv("a.csv", "a,b,c\n2,3,4\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    // The parens have to actually group: same operands, different answer.
    val parens = SqlEngine.execute("SELECT (a + b) * c AS s FROM t", cat)
    val bare = SqlEngine.execute("SELECT a + b * c AS s FROM t", cat)
    assertEquals(Seq(20), collectAllRows(parens).map(_("s")))
    assertEquals(Seq(14), collectAllRows(bare).map(_("s")))
  }

  @Test def groupingParenAtTopOfSelectItem(): Unit = {
    val p = tmpCsv("a.csv", "a\n1\n2\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    // Parens are transparent to naming too — `(a)` names its output `a`, the
    // same as a bare `a` would, matching Postgres and DuckDB.
    val q = SqlEngine.execute("SELECT (a) FROM t", cat)
    assertEquals(Vector("a"), q.schema.fieldNames)
    assertEquals(Seq(1, 2), collectAllRows(q).map(_("a")))
  }

  @Test def groupingParenNestedTwice(): Unit = {
    val p = tmpCsv("a.csv", "a,b\n2,3\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT ((a + b)) AS s FROM t", cat)
    assertEquals(Seq(5), collectAllRows(q).map(_("s")))
  }

  @Test def groupingParenInWhereAndJoinOn(): Unit = {
    val left = tmpCsv("l.csv", "id,name\n1,alice\n2,bob\n3,carol\n")
    val right = tmpCsv("r.csv", "user_id,score\n1,100\n2,50\n3,99\n")
    val cat = new Catalog
    cat.register("u", CsvReader.fromPath(left.toString, CsvOptions()))
    cat.register("s", CsvReader.fromPath(right.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT u.name FROM u JOIN s ON (u.id = s.user_id) WHERE (s.score > 60) ORDER BY u.id", cat)
    assertEquals(Seq("alice", "carol"), collectAllRows(q).map(_("name")))
  }

  @Test def groupingParenAroundBareAggregate(): Unit = {
    val p = tmpCsv("a.csv", "x\n10\n20\n30\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    // Reaches `childExpressions`: without a paren case there the aggregate is
    // never collected and the binder reports "used in non-aggregating position".
    val q = SqlEngine.execute("SELECT (SUM(x)) AS s FROM t", cat)
    assertEquals(Seq(60L), collectAllRows(q).map(_("s")))
  }

  @Test def groupingParenAroundAggregateInArithmetic(): Unit = {
    val p = tmpCsv("a.csv", "a,b\n10,1\n10,2\n20,5\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT (a + SUM(b)) AS s FROM t GROUP BY a ORDER BY a", cat)
    assertEquals(Seq(13L, 25L), collectAllRows(q).map(_("s")))
  }

  @Test def groupingParenAroundGroupKeyExpression(): Unit = {
    val p = tmpCsv("a.csv", "a,b\n1,2\n1,2\n3,4\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    // The post-aggregation rebinder matches a projection to a group key by
    // canonical text, so it has to strip the paren before looking `a + b` up.
    val q = SqlEngine.execute("SELECT (a + b) AS s FROM t GROUP BY a + b ORDER BY 1", cat)
    assertEquals(Seq(3, 7), collectAllRows(q).map(_("s")))
  }

  @Test def groupingParenAroundWindowFunction(): Unit = {
    val p = tmpCsv("a.csv", "name,score\na,10\nb,30\nc,20\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    // Reaches `collectWindows`, the third walk over `childExpressions`.
    val q = SqlEngine.execute(
      "SELECT name, (ROW_NUMBER() OVER (ORDER BY score DESC)) AS rn FROM t ORDER BY name", cat)
    assertEquals(Seq(3L, 1L, 2L), collectAllRows(q).map(_("rn")))
  }

  @Test def groupingParenInHaving(): Unit = {
    val p = tmpCsv("a.csv", "cat\nA\nA\nB\nC\nC\nC\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT cat, COUNT(*) AS n FROM t GROUP BY cat HAVING (COUNT(*) > 1) ORDER BY cat", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq("A", "C"), rows.map(_("cat")))
    assertEquals(Seq(2L, 3L), rows.map(_("n")))
  }

  @Test def orderByParenthesizedOrdinal(): Unit = {
    val p = tmpCsv("a.csv", "id,score\n1,10\n2,90\n3,30\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    // Postgres and MySQL both drop a redundant paren before the positional
    // check, so `(2)` is position 2, not a constant sort key that silently
    // leaves scan order in place.
    val q = SqlEngine.execute("SELECT id, score FROM t ORDER BY (2) DESC", cat)
    assertEquals(Seq(2, 3, 1), collectAllRows(q).map(_("id")))

    val ex = try { SqlEngine.execute("SELECT id, score FROM t ORDER BY (5)", cat); null }
      catch { case e: IllegalArgumentException => e }
    assertNotNull(ex)
    assertTrue(ex.getMessage, ex.getMessage.contains("ORDER BY position 5"))
  }

  @Test def rowValueConstructorStillRejected(): Unit = {
    val p = tmpCsv("a.csv", "a,b,c,d\n1,2,1,2\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    // A multi-element list is a row-value constructor, not a grouping paren.
    // It is refused by name rather than bound as its first element.
    val ex = try { SqlEngine.execute("SELECT a FROM t WHERE (a, b) = (c, d)", cat); null }
      catch { case e: IllegalArgumentException => e }
    assertNotNull(ex)
    assertEquals("A row value (a, b, ...) is not supported", ex.getMessage)
  }

  // --- TRIM -----------------------------------------------------------------
  // JSqlParser gives TRIM its own node (TrimFunction) rather than the generic
  // Function node UPPER / LOWER get, because it carries the extended
  // `TRIM([LEADING|TRAILING|BOTH] [remstr] FROM str)` grammar. `Funcs`
  // implements the single-argument whitespace trim only.

  @Test def trimSingleArgument(): Unit = {
    val p = tmpCsv("a.csv", "name\n  alice  \nbob \n carol\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT TRIM(name) AS n FROM t", cat)
    assertEquals(Vector("n"), q.schema.fieldNames)
    assertEquals(Seq("alice", "bob", "carol"), collectAllRows(q).map(_("n")))
  }

  @Test def trimComposesWithOtherExpressions(): Unit = {
    val p = tmpCsv("a.csv", "name\n  alice  \n bob\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT UPPER(TRIM(name)) AS u, TRIM(UPPER(name)) AS v, LENGTH(TRIM((name))) AS len " +
        "FROM t WHERE TRIM(name) = 'alice'", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq("ALICE"), rows.map(_("u")))
    assertEquals(Seq("ALICE"), rows.map(_("v")))
    assertEquals(Seq(5), rows.map(_("len")))
  }

  @Test def trimOverAggregateOutput(): Unit = {
    val p = tmpCsv("a.csv", "g,name\nA,  ann  \nA, amy\nB,  bea\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    // `childExpressions` has to report TRIM's operand, or MAX is never
    // collected and the binder rejects it as non-aggregating.
    val q = SqlEngine.execute("SELECT g, TRIM(MAX(name)) AS m FROM t GROUP BY g ORDER BY g", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq("A", "B"), rows.map(_("g")))
    assertEquals(Seq("amy", "bea"), rows.map(_("m")))
  }

  @Test def trimExtendedGrammarRejected(): Unit = {
    val p = tmpCsv("a.csv", "name\nxxaxx\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    // Every extended form parks the string to trim in `getFromExpression` and
    // the remstr in `getExpression`, so binding `getExpression` would trim the
    // wrong operand (or hit a null). Reject loudly instead.
    val forms = Seq(
      "SELECT TRIM(BOTH 'x' FROM name) AS n FROM t",
      "SELECT TRIM(LEADING FROM name) AS n FROM t",
      "SELECT TRIM(TRAILING 'x' FROM name) AS n FROM t",
      "SELECT TRIM('x' FROM name) AS n FROM t",
      "SELECT TRIM(BOTH name) AS n FROM t",
      "SELECT TRIM(name, 'x') AS n FROM t")
    forms.foreach { sql =>
      val ex = try { SqlEngine.execute(sql, cat); null }
        catch { case e: IllegalArgumentException => e }
      assertNotNull(sql, ex)
      assertTrue(s"$sql -> ${ex.getMessage}",
        ex.getMessage.contains("single-argument TRIM(x)"))
    }
  }

  @Test def countDistinct(): Unit = {
    val p = tmpCsv("a.csv", "cat\nA\nA\nB\nB\nC\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT COUNT(DISTINCT cat) AS c FROM t", cat)
    val rows = collectAllRows(q)
    assertEquals(1, rows.size)
    assertEquals(3L, rows.head("c"))
  }

  /** A DISTINCT aggregate over strings a batch at a time (no GROUP BY: one
    * state a partition) skips a string met again as the very instance it
    * added, and asks its set about every other: each content counts once,
    * whether it comes as one instance over and over or as a fresh instance
    * each row, texts of one hash ("Aa" and "BB") count apart, and NULLs not
    * at all; a row at a time (as under GROUP BY) counts the same. */
  @Test def aDistinctAggregateOfStringsCountsEachContentOnce(): Unit = {
    val texts = Vector("Aa", "BB", "AaAa", "BBBB", "AaBB", "x", "")
    assertEquals("Aa".hashCode, "BB".hashCode)
    val shared = texts.map(t => new String(t.toCharArray))
    val rng = new scala.util.Random(5)
    val batched = new CountDistinctState(DataType.StringType)
    val rowwise = new CountDistinctState(DataType.StringType)
    val min = new DistinctState(AggExprMin(ColRefExpr(0, "s", DataType.StringType)))
    for (round <- 0 until 30) {
      val n = 1 + rng.nextInt(300)
      val vec = new StringVector(new Array[String](n), n)
      (0 until n).foreach { r =>
        val k = rng.nextInt(texts.size + 1)
        vec.values(r) =
          if (k == texts.size) null
          else if (rng.nextBoolean()) shared(k)
          else new String(texts(k).toCharArray)
      }
      // The first rounds draw from all but the last two texts.
      if (round < 10) (0 until n).foreach(r => if (vec.values(r) == "x" || vec.values(r) == "") vec.values(r) = null)
      batched.updateBatchAt(Array(vec), n)
      min.updateBatchAt(Array(vec), n)
      (0 until n).foreach(r => rowwise.updateAt(Array(vec), r))
      if (round == 9) assertEquals(texts.size.toLong - 2, batched.finish())
    }
    assertEquals(texts.size.toLong, batched.finish())
    assertEquals(texts.size.toLong, rowwise.finish())
    assertEquals("", min.finish())
  }

  @Test def avgMinMax(): Unit = {
    val p = tmpCsv("a.csv", "x\n10\n20\n30\n40\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT AVG(x) AS a, MIN(x) AS lo, MAX(x) AS hi FROM t", cat)
    val rows = collectAllRows(q)
    assertEquals(1, rows.size)
    assertEquals(25.0, rows.head("a").asInstanceOf[Double], 1e-9)
    assertEquals(10, rows.head("lo"))
    assertEquals(40, rows.head("hi"))
  }

  @Test def innerJoin(): Unit = {
    val left = tmpCsv("l.csv", "id,name\n1,alice\n2,bob\n3,charlie\n")
    val right = tmpCsv("r.csv", "user_id,score\n1,100\n3,50\n4,99\n")
    val cat = new Catalog
    cat.register("u", CsvReader.fromPath(left.toString, CsvOptions()))
    cat.register("s", CsvReader.fromPath(right.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT u.name, s.score FROM u JOIN s ON u.id = s.user_id ORDER BY u.id", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq("alice", "charlie"), rows.map(_("name")))
    assertEquals(Seq(100, 50), rows.map(_("score")))
  }

  @Test def leftOuterJoinKeepsAll(): Unit = {
    val left = tmpCsv("l.csv", "id,name\n1,alice\n2,bob\n3,charlie\n")
    val right = tmpCsv("r.csv", "user_id,score\n1,100\n3,50\n")
    val cat = new Catalog
    cat.register("u", CsvReader.fromPath(left.toString, CsvOptions()))
    cat.register("s", CsvReader.fromPath(right.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT u.name, s.score FROM u LEFT JOIN s ON u.id = s.user_id ORDER BY u.id", cat)
    val rows = collectAllRows(q)
    assertEquals(3, rows.size)
    assertEquals(Seq("alice", "bob", "charlie"), rows.map(_("name")))
    assertEquals(Seq(100, null, 50), rows.map(_("score")))
  }

  @Test def innerJoinWithLeftSideFilterStillCorrect(): Unit = {
    // Exercises FilterPushdown: l.id = 1 should push under the left scan.
    val left = tmpCsv("l.csv", "id,name\n1,alice\n2,bob\n3,charlie\n")
    val right = tmpCsv("r.csv", "user_id,score\n1,100\n2,80\n3,50\n")
    val cat = new Catalog
    cat.register("u", CsvReader.fromPath(left.toString, CsvOptions()))
    cat.register("s", CsvReader.fromPath(right.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT u.name, s.score FROM u JOIN s ON u.id = s.user_id WHERE u.id = 1", cat)
    val rows = collectAllRows(q)
    assertEquals(1, rows.size)
    assertEquals("alice", rows.head("name"))
    assertEquals(100, rows.head("score"))
  }

  @Test def innerJoinWithRightSideFilterStillCorrect(): Unit = {
    // s.score > 70 should push under the right scan.
    val left = tmpCsv("l.csv", "id,name\n1,alice\n2,bob\n3,charlie\n")
    val right = tmpCsv("r.csv", "user_id,score\n1,100\n2,80\n3,50\n")
    val cat = new Catalog
    cat.register("u", CsvReader.fromPath(left.toString, CsvOptions()))
    cat.register("s", CsvReader.fromPath(right.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT u.name, s.score FROM u JOIN s ON u.id = s.user_id WHERE s.score > 70 ORDER BY u.id", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq("alice", "bob"), rows.map(_("name")))
    assertEquals(Seq(100, 80), rows.map(_("score")))
  }

  @Test def innerJoinWithCrossSideFilterStillCorrect(): Unit = {
    // u.id + s.score > 100 — references both sides, must stay above the join.
    val left = tmpCsv("l.csv", "id,name\n1,alice\n2,bob\n3,charlie\n")
    val right = tmpCsv("r.csv", "user_id,score\n1,100\n2,80\n3,50\n")
    val cat = new Catalog
    cat.register("u", CsvReader.fromPath(left.toString, CsvOptions()))
    cat.register("s", CsvReader.fromPath(right.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT u.name, s.score FROM u JOIN s ON u.id = s.user_id WHERE u.id + s.score > 100 ORDER BY u.id", cat)
    val rows = collectAllRows(q)
    // u.id + s.score: (1,100)=101>100, (2,80)=82, (3,50)=53. Only alice qualifies.
    assertEquals(1, rows.size)
    assertEquals("alice", rows.head("name"))
  }

  @Test def leftOuterJoinWithRightSideFilterStillKeepsUnmatchedAsNull(): Unit = {
    // Critical correctness: `WHERE s.score > 60` on a LEFT JOIN must NOT be
    // pushed into the right child — pushing it would change the result for
    // unmatched left rows (which should still survive as null-extended, but
    // become subject to `null > 60` = unknown = filtered out, matching the
    // post-join filter semantics). The optimizer leaves it above and SQL
    // behaviour is preserved.
    //
    // Expected results: SQL's natural WHERE-filters-null behaviour drops bob
    // (no match) and charlie (score=50). Only alice (score=100) survives.
    val left = tmpCsv("l.csv", "id,name\n1,alice\n2,bob\n3,charlie\n")
    val right = tmpCsv("r.csv", "user_id,score\n1,100\n3,50\n")
    val cat = new Catalog
    cat.register("u", CsvReader.fromPath(left.toString, CsvOptions()))
    cat.register("s", CsvReader.fromPath(right.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT u.name, s.score FROM u LEFT JOIN s ON u.id = s.user_id WHERE s.score > 60", cat)
    val rows = collectAllRows(q)
    assertEquals(1, rows.size)
    assertEquals("alice", rows.head("name"))
    assertEquals(100, rows.head("score"))
  }

  @Test def leftOuterJoinAntiJoinPatternStillWorks(): Unit = {
    // WHERE s.user_id IS NULL — the classic anti-join shape. Pushing the
    // IS NULL into the right child would change its semantics (test the
    // actual right-side user_id values rather than the null-extended ones
    // from unmatched left rows). The optimizer keeps it above.
    val left = tmpCsv("l.csv", "id,name\n1,alice\n2,bob\n3,charlie\n")
    val right = tmpCsv("r.csv", "user_id,score\n1,100\n3,50\n")
    val cat = new Catalog
    cat.register("u", CsvReader.fromPath(left.toString, CsvOptions()))
    cat.register("s", CsvReader.fromPath(right.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT u.name FROM u LEFT JOIN s ON u.id = s.user_id WHERE s.user_id IS NULL", cat)
    val rows = collectAllRows(q)
    // Only bob (id=2) lacks a match on the right side.
    assertEquals(1, rows.size)
    assertEquals("bob", rows.head("name"))
  }

  @Test def selfJoinThroughOptimizerStillCorrect(): Unit = {
    // Self-join with the optimizer's name-based pruning would over-keep
    // colliding column names — but the RESULT must be correct.
    val p = tmpCsv("t.csv", "k,x\n1,10\n2,20\n3,30\n")
    val cat = new Catalog
    cat.register("t", CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT a.x AS ax, b.x AS bx FROM t a JOIN t b ON a.k = b.k ORDER BY a.k", cat)
    val rows = collectAllRows(q)
    assertEquals(3, rows.size)
    assertEquals(Seq(10, 20, 30), rows.map(_("ax")))
    assertEquals(Seq(10, 20, 30), rows.map(_("bx")))
  }

  @Test def orderByDescAndLimit(): Unit = {
    val p = tmpCsv("a.csv", "id,score\n1,10\n2,90\n3,30\n4,75\n5,5\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT id, score FROM t ORDER BY score DESC LIMIT 3", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq(2, 4, 3), rows.map(_("id")))
    assertEquals(Seq(90, 75, 30), rows.map(_("score")))
  }

  @Test def distinct(): Unit = {
    val p = tmpCsv("a.csv", "cat\nA\nA\nB\nA\nB\nC\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT DISTINCT cat FROM t ORDER BY cat", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq("A", "B", "C"), rows.map(_("cat")))
  }

  @Test def havingFiltersGroups(): Unit = {
    val p = tmpCsv("a.csv", "cat,score\nA,1\nA,2\nB,3\nB,4\nB,5\nC,10\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT cat, COUNT(*) AS n FROM t GROUP BY cat HAVING COUNT(*) > 1", cat)
    val rows = collectAllRows(q).sortBy(_("cat").toString)
    assertEquals(2, rows.size)
    assertEquals(Seq("A", "B"), rows.map(_("cat")))
  }

  @Test def likePredicate(): Unit = {
    val p = tmpCsv("a.csv", "name\nalice\nbob\ncharlie\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT name FROM t WHERE name LIKE 'a%' OR name LIKE '%lie'", cat)
    val rows = collectAllRows(q).map(_("name")).toSet
    assertEquals(Set("alice", "charlie"), rows)
  }

  @Test def isNullPredicate(): Unit = {
    val p = tmpCsv("a.csv", "id,name\n1,alice\n2,\n3,charlie\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT id FROM t WHERE name IS NULL", cat)
    val rows = collectAllRows(q)
    assertEquals(1, rows.size)
    assertEquals(2, rows.head("id"))
  }

  @Test def scalarFunctions(): Unit = {
    val p = tmpCsv("a.csv", "s\nhello\nWorld\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT UPPER(s) AS u, LENGTH(s) AS n FROM t", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq("HELLO", "WORLD"), rows.map(_("u")))
    assertEquals(Seq(5, 5), rows.map(_("n")))
  }

  @Test def emptyAggregationReturnsOneRow(): Unit = {
    val p = tmpCsv("a.csv", "x\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions(inferSchema = false,
      columns = Some(Seq(Field("x", DataType.IntType))))))
    val q = SqlEngine.execute("SELECT COUNT(*) AS c, SUM(x) AS s FROM t", cat)
    val rows = collectAllRows(q)
    assertEquals(1, rows.size)
    assertEquals(0L, rows.head("c"))
    assertNull(rows.head("s"))
  }

  @Test def countIfWithoutGroupBy(): Unit = {
    val p = tmpCsv("a.csv", "x\n1\n2\n3\n4\n5\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT COUNT_IF(x > 2) AS c FROM t", cat)
    val rows = collectAllRows(q)
    assertEquals(1, rows.size)
    assertEquals(3L, rows.head("c"))
  }

  @Test def countIfGroupedAndIgnoresNulls(): Unit = {
    val p = tmpCsv("a.csv", "cat,x\nA,1\nA,\nA,5\nB,2\nB,4\nB,6\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT cat, COUNT_IF(x > 3) AS hi, COUNT_IF(x IS NULL) AS n FROM t GROUP BY cat",
      cat)
    val rows = collectAllRows(q).sortBy(_("cat").toString)
    assertEquals(2, rows.size)
    assertEquals("A", rows(0)("cat"))
    assertEquals(1L, rows(0)("hi"))
    assertEquals(1L, rows(0)("n"))
    assertEquals("B", rows(1)("cat"))
    assertEquals(2L, rows(1)("hi"))
    assertEquals(0L, rows(1)("n"))
  }

  @Test def countIfEmptyInputReturnsZero(): Unit = {
    val p = tmpCsv("a.csv", "x\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions(inferSchema = false,
      columns = Some(Seq(Field("x", DataType.IntType))))))
    val q = SqlEngine.execute("SELECT COUNT_IF(x > 0) AS c FROM t", cat)
    val rows = collectAllRows(q)
    assertEquals(1, rows.size)
    assertEquals(0L, rows.head("c"))
  }

  @Test def countIfAsWindowAggregate(): Unit = {
    val p = tmpCsv("a.csv", "cat,score\nA,10\nA,40\nA,60\nB,5\nB,80\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT cat, score, COUNT_IF(score >= 30) OVER (PARTITION BY cat) AS hi FROM t",
      cat)
    val rows = collectAllRows(q).sortBy(r => (r("cat").toString, r("score").asInstanceOf[Int]))
    assertEquals(Seq(2L, 2L, 2L, 1L, 1L), rows.map(_("hi")))
  }

  @Test def countIfLowercaseIsNotNull(): Unit = {
    val p = tmpCsv("a.csv", "prev_order_for_product\n1\n\n2\n\n3\n")
    val cat = catalogWith("raw_test" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT count_if(prev_order_for_product is not null) FROM raw_test LIMIT 100",
      cat)
    val rows = collectAllRows(q)
    assertEquals(1, rows.size)
    assertEquals(3L, rows.head(q.schema.fieldNames.head))
  }

  // ---------------------------------------------------------------------------
  // Window functions
  // ---------------------------------------------------------------------------

  @Test def rowNumberPartitionedAndOrdered(): Unit = {
    val p = tmpCsv("a.csv", "cat,score\nA,10\nA,30\nA,20\nB,50\nB,40\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT cat, score, ROW_NUMBER() OVER (PARTITION BY cat ORDER BY score DESC) AS rn FROM t",
      cat)
    assertEquals(Vector("cat", "score", "rn"), q.schema.fieldNames)
    val rows = collectAllRows(q).sortBy(r => (r("cat").toString, -r("score").asInstanceOf[Int]))
    assertEquals(Seq(1L, 2L, 3L, 1L, 2L), rows.map(_("rn")))
    assertEquals(Seq("A", "A", "A", "B", "B"), rows.map(_("cat")))
    assertEquals(Seq(30, 20, 10, 50, 40), rows.map(_("score")))
  }

  @Test def rankWithTies(): Unit = {
    val p = tmpCsv("a.csv", "score\n100\n90\n90\n80\n70\n70\n70\n60\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT score, RANK() OVER (ORDER BY score DESC) AS r, DENSE_RANK() OVER (ORDER BY score DESC) AS dr FROM t",
      cat)
    val rows = collectAllRows(q).sortBy(r => (-r("score").asInstanceOf[Int], r("r").asInstanceOf[Long]))
    assertEquals(Seq(1L, 2L, 2L, 4L, 5L, 5L, 5L, 8L), rows.map(_("r")))
    assertEquals(Seq(1L, 2L, 2L, 3L, 4L, 4L, 4L, 5L), rows.map(_("dr")))
  }

  @Test def lagAndLeadWithDefault(): Unit = {
    val p = tmpCsv("a.csv", "id,val\n1,10\n2,20\n3,30\n4,40\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT id, val, " +
        "LAG(val) OVER (ORDER BY id) AS prev, " +
        "LEAD(val) OVER (ORDER BY id) AS nxt, " +
        "LAG(val, 2, -1) OVER (ORDER BY id) AS prev2 " +
        "FROM t",
      cat)
    val rows = collectAllRows(q).sortBy(_("id").asInstanceOf[Int])
    assertEquals(Seq(null, 10, 20, 30), rows.map(_("prev")))
    assertEquals(Seq(20, 30, 40, null), rows.map(_("nxt")))
    assertEquals(Seq(-1, -1, 10, 20), rows.map(_("prev2")))
  }

  @Test def runningSumWithOrderBy(): Unit = {
    val p = tmpCsv("a.csv", "id,score\n1,10\n2,20\n3,30\n4,40\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT id, SUM(score) OVER (ORDER BY id) AS running FROM t",
      cat)
    val rows = collectAllRows(q).sortBy(_("id").asInstanceOf[Int])
    assertEquals(Seq(10L, 30L, 60L, 100L), rows.map(_("running")))
  }

  @Test def aggregateOverEntirePartition(): Unit = {
    val p = tmpCsv("a.csv", "cat,score\nA,10\nA,20\nA,30\nB,100\nB,200\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT cat, score, " +
        "SUM(score) OVER (PARTITION BY cat) AS s, " +
        "AVG(score) OVER (PARTITION BY cat) AS a, " +
        "COUNT(*) OVER (PARTITION BY cat) AS c " +
        "FROM t",
      cat)
    val rows = collectAllRows(q).sortBy(r => (r("cat").toString, r("score").asInstanceOf[Int]))
    assertEquals(Seq(60L, 60L, 60L, 300L, 300L), rows.map(_("s")))
    assertEquals(Seq(20.0, 20.0, 20.0, 150.0, 150.0), rows.map(_("a").asInstanceOf[Double]))
    assertEquals(Seq(3L, 3L, 3L, 2L, 2L), rows.map(_("c")))
  }

  @Test def windowWithoutPartitionByCoversWholeInput(): Unit = {
    val p = tmpCsv("a.csv", "x\n1\n2\n3\n4\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT x, SUM(x) OVER () AS total FROM t", cat)
    val rows = collectAllRows(q)
    assertEquals(4, rows.size)
    rows.foreach(r => assertEquals(10L, r("total")))
  }

  @Test def rowsBetweenSlidingFrame(): Unit = {
    val p = tmpCsv("a.csv", "id,val\n1,1\n2,2\n3,3\n4,4\n5,5\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT id, SUM(val) OVER (ORDER BY id ROWS BETWEEN 1 PRECEDING AND 1 FOLLOWING) AS s FROM t",
      cat)
    val rows = collectAllRows(q).sortBy(_("id").asInstanceOf[Int])
    // Frame: [-1, +1] inclusive. Row 1: 1+2=3. Row 2: 1+2+3=6. Row 3: 2+3+4=9. Row 4: 3+4+5=12. Row 5: 4+5=9.
    assertEquals(Seq(3L, 6L, 9L, 12L, 9L), rows.map(_("s")))
  }

  @Test def orderByReferencesWindowExpression(): Unit = {
    val p = tmpCsv("a.csv", "name,score\nalice,90\nbob,70\ncarol,80\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT name FROM t ORDER BY ROW_NUMBER() OVER (ORDER BY score DESC)",
      cat)
    val rows = collectAllRows(q)
    assertEquals(Seq("alice", "carol", "bob"), rows.map(_("name")))
  }

  @Test def windowFunctionInExpression(): Unit = {
    val p = tmpCsv("a.csv", "id,val\n1,10\n2,20\n3,30\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT id, val - LAG(val) OVER (ORDER BY id) AS delta FROM t",
      cat)
    val rows = collectAllRows(q).sortBy(_("id").asInstanceOf[Int])
    assertEquals(Seq(null, 10, 10), rows.map(_("delta")))
  }

  @Test def windowFunctionAfterGroupBy(): Unit = {
    val p = tmpCsv("a.csv", "cat,score\nA,1\nA,2\nB,3\nB,4\nB,5\nC,1\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT cat, COUNT(*) AS n, RANK() OVER (ORDER BY COUNT(*) DESC) AS r FROM t GROUP BY cat",
      cat)
    val rows = collectAllRows(q).sortBy(_("r").asInstanceOf[Long])
    // B has 3 (rank 1), A has 2 (rank 2), C has 1 (rank 3).
    assertEquals(Seq("B", "A", "C"), rows.map(_("cat")))
    assertEquals(Seq(3L, 2L, 1L), rows.map(_("n")))
    assertEquals(Seq(1L, 2L, 3L), rows.map(_("r")))
  }

  @Test def windowFunctionInNonWindowPositionThrows(): Unit = {
    val p = tmpCsv("a.csv", "x\n1\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val ex = try {
      SqlEngine.execute("SELECT x FROM t WHERE ROW_NUMBER() OVER (ORDER BY x) = 1", cat)
      null
    } catch { case e: IllegalArgumentException => e }
    assertNotNull(ex)
    assertTrue(ex.getMessage.toLowerCase.contains("window function"))
  }

  // ---- COUNT(*) metadata fast path ----

  /** Stand-in for a "knows its own count" view (e.g. parquet). `readPartition`
    * throws so the test fails loudly if the planner regresses and falls back
    * to the per-row aggregate path.
    */
  private final class MetadataOnlyView(val n: Long) extends CatalogView {
    val schema: Schema = Schema(Vector(Field("x", DataType.IntType)))
    def numPartitions: Int = 1
    def readPartition(p: Int): Iterator[ColumnarBatch] =
      throw new AssertionError("planner should have short-circuited to metadata; no scan expected")
    override val exactRowCount: Option[Long] = Some(n)
  }

  @Test def countStarUsesExactRowCountWithoutScanning(): Unit = {
    val cat = catalogWith("t" -> new MetadataOnlyView(123456L))
    val q = SqlEngine.execute("SELECT COUNT(*) AS n FROM t", cat)
    val rows = collectAllRows(q)
    assertEquals(1, rows.size)
    assertEquals(123456L, rows.head("n"))
  }

  @Test def countStarMetadataPathWorksWithoutAlias(): Unit = {
    val cat = catalogWith("t" -> new MetadataOnlyView(7L))
    val q = SqlEngine.execute("SELECT COUNT(*) FROM t", cat)
    val rows = collectAllRows(q)
    assertEquals(1, rows.size)
    assertEquals(7L, rows.head(q.schema.fieldNames.head))
  }

  @Test def countStarWithWhereStillScans(): Unit = {
    // Filter requires actually reading rows — the fast path must not engage.
    val p = tmpCsv("a.csv", "x\n1\n2\n3\n4\n5\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT COUNT(*) AS n FROM t WHERE x > 2", cat)
    assertEquals(3L, collectAllRows(q).head("n"))
  }

  @Test def countStarWithGroupByStillScans(): Unit = {
    val p = tmpCsv("a.csv", "cat\nA\nA\nB\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT cat, COUNT(*) AS n FROM t GROUP BY cat", cat)
    val rows = collectAllRows(q).sortBy(_("cat").toString)
    assertEquals(Seq(("A", 2L), ("B", 1L)), rows.map(r => (r("cat"), r("n"))))
  }

  // ---- Column projection push-down ----

  /** Tracks which columns the SQL engine asked the view to project. `readPartition`
    * decodes only those (asserted via the projected schema), and the test inspects
    * `projectedTo` to verify push-down happened.
    */
  private final class TrackingProjectableView(
      val fullSchema: Schema,
      rowsByCol: Map[String, Array[Any]]
  ) extends CatalogView {
    val schema: Schema = fullSchema
    def numPartitions: Int = 1
    @volatile var projectedTo: Option[Seq[String]] = None
    def readPartition(p: Int): Iterator[ColumnarBatch] = readWith(fullSchema)
    private def readWith(s: Schema): Iterator[ColumnarBatch] = {
      val n = rowsByCol.values.head.length
      val batch = new ColumnarBatch(s, math.max(1, n))
      var c = 0
      while (c < s.length) {
        val name = s.fields(c).name
        val data = rowsByCol(name)
        var r = 0
        while (r < n) { batch.column(c).setBoxed(r, data(r)); r += 1 }
        c += 1
      }
      batch.setNumRows(n)
      Iterator.single(batch)
    }
    override def withProjectedColumns(names: Seq[String]): Option[CatalogView] = {
      val keep = names.toSet
      val pruned = Schema(fullSchema.fields.filter(f => keep.contains(f.name)))
      projectedTo = Some(pruned.fieldNames)
      Some(new CatalogView {
        val schema: Schema = pruned
        def numPartitions: Int = 1
        def readPartition(p: Int): Iterator[ColumnarBatch] = readWith(pruned)
      })
    }
  }

  @Test def projectionPushdownDropsUnusedColumns(): Unit = {
    val schema = Schema(Vector(
      Field("a", DataType.IntType),
      Field("big_blob", DataType.StringType),
      Field("b", DataType.IntType)
    ))
    val view = new TrackingProjectableView(schema, Map(
      "a" -> Array[Any](1, 2, 3),
      "big_blob" -> Array[Any]("x", "y", "z"),
      "b" -> Array[Any](10, 20, 30)
    ))
    val cat = catalogWith("t" -> view)
    val q = SqlEngine.execute("SELECT a + b AS s FROM t ORDER BY a", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq(11, 22, 33), rows.map(_("s")))
    assertEquals(Some(Seq("a", "b")), view.projectedTo)
  }

  @Test def projectionPushdownThroughAggregate(): Unit = {
    val schema = Schema(Vector(
      Field("cat", DataType.StringType),
      Field("score", DataType.IntType),
      Field("ignored", DataType.StringType)
    ))
    val view = new TrackingProjectableView(schema, Map(
      "cat" -> Array[Any]("A", "A", "B"),
      "score" -> Array[Any](1, 2, 3),
      "ignored" -> Array[Any]("x", "y", "z")
    ))
    val cat = catalogWith("t" -> view)
    val q = SqlEngine.execute(
      "SELECT cat, SUM(score) AS s FROM t GROUP BY cat", cat)
    val rows = collectAllRows(q).sortBy(_("cat").toString)
    assertEquals(Seq(("A", 3L), ("B", 3L)), rows.map(r => (r("cat"), r("s"))))
    assertEquals(Some(Seq("cat", "score")), view.projectedTo)
  }

  @Test def projectionPushdownAllColumnsUsedSkipsRewrite(): Unit = {
    val schema = Schema(Vector(
      Field("a", DataType.IntType),
      Field("b", DataType.IntType)
    ))
    val view = new TrackingProjectableView(schema, Map(
      "a" -> Array[Any](1, 2),
      "b" -> Array[Any](3, 4)
    ))
    val cat = catalogWith("t" -> view)
    SqlEngine.execute("SELECT a, b FROM t", cat).batches.foreach(_ => ())
    // Full schema used → planner shouldn't bother asking for a projection.
    assertEquals(None, view.projectedTo)
  }

  // ---- UNION / UNION ALL ----

  @Test def unionAllConcatenatesRows(): Unit = {
    val p = tmpCsv("a.csv", "id,name\n1,alice\n2,bob\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT * FROM t UNION ALL SELECT * FROM t", cat)
    assertEquals(Vector("id", "name"), q.schema.fieldNames)
    val rows = collectAllRows(q)
    assertEquals(4, rows.size)
    assertEquals(Seq(1, 2, 1, 2), rows.map(_("id")))
  }

  @Test def unionDedupsDuplicateRows(): Unit = {
    val p = tmpCsv("a.csv", "id,name\n1,alice\n2,bob\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT * FROM t UNION SELECT * FROM t", cat)
    val rows = collectAllRows(q).sortBy(_("id").asInstanceOf[Int])
    assertEquals(2, rows.size)
    assertEquals(Seq(1, 2), rows.map(_("id")))
  }

  @Test def unionAllChainsThreeArms(): Unit = {
    val a = tmpCsv("a.csv", "id\n1\n")
    val b = tmpCsv("b.csv", "id\n2\n")
    val c = tmpCsv("c.csv", "id\n3\n")
    val cat = new Catalog
    cat.register("a", CsvReader.fromPath(a.toString, CsvOptions()))
    cat.register("b", CsvReader.fromPath(b.toString, CsvOptions()))
    cat.register("c", CsvReader.fromPath(c.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT id FROM a UNION ALL SELECT id FROM b UNION ALL SELECT id FROM c", cat)
    assertEquals(Seq(1, 2, 3), collectAllRows(q).map(_("id")))
  }

  @Test def unionMismatchedColumnCountRejected(): Unit = {
    val p = tmpCsv("a.csv", "id,name\n1,alice\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val ex = try {
      SqlEngine.execute("SELECT * FROM t UNION ALL SELECT id FROM t", cat)
      null
    } catch { case e: IllegalArgumentException => e }
    assertNotNull(ex)
    assertTrue(ex.getMessage.toLowerCase.contains("column count"))
  }

  @Test def intersectRejected(): Unit = {
    val p = tmpCsv("a.csv", "id\n1\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val ex = try {
      SqlEngine.execute("SELECT id FROM t INTERSECT SELECT id FROM t", cat)
      null
    } catch { case e: IllegalArgumentException => e }
    assertNotNull(ex)
    assertTrue(ex.getMessage.toUpperCase.contains("UNION"))
  }

  @Test def unionAllOrderByOnUnionOutput(): Unit = {
    val a = tmpCsv("a.csv", "id\n2\n4\n")
    val b = tmpCsv("b.csv", "id\n1\n3\n")
    val cat = new Catalog
    cat.register("a", CsvReader.fromPath(a.toString, CsvOptions()))
    cat.register("b", CsvReader.fromPath(b.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT id FROM a UNION ALL SELECT id FROM b ORDER BY id DESC", cat)
    assertEquals(Seq(4, 3, 2, 1), collectAllRows(q).map(_("id")))
  }

  @Test def unionAllLimit(): Unit = {
    val a = tmpCsv("a.csv", "id\n1\n2\n3\n")
    val b = tmpCsv("b.csv", "id\n4\n5\n6\n")
    val cat = new Catalog
    cat.register("a", CsvReader.fromPath(a.toString, CsvOptions()))
    cat.register("b", CsvReader.fromPath(b.toString, CsvOptions()))
    // JSqlParser parks the trailing `LIMIT 4` on the last arm; we hoist it to
    // the union to match Postgres-style semantics. Result: 4 rows across both
    // arms in arrival order (a's three rows first, then b's first row).
    val q = SqlEngine.execute(
      "SELECT id FROM a UNION ALL SELECT id FROM b LIMIT 4", cat)
    val rows = collectAllRows(q).map(_("id"))
    assertEquals(Seq(1, 2, 3, 4), rows)
  }

  @Test def unionAllPerArmLimitWithParens(): Unit = {
    // Parens around the last arm should keep the LIMIT per-arm, not hoist it.
    val a = tmpCsv("a.csv", "id\n1\n2\n3\n")
    val b = tmpCsv("b.csv", "id\n4\n5\n6\n")
    val cat = new Catalog
    cat.register("a", CsvReader.fromPath(a.toString, CsvOptions()))
    cat.register("b", CsvReader.fromPath(b.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT id FROM a UNION ALL (SELECT id FROM b LIMIT 2)", cat)
    val rows = collectAllRows(q).map(_("id"))
    assertEquals(Seq(1, 2, 3, 4, 5), rows)
  }

  @Test def unionAllOrderByLimitTogether(): Unit = {
    val a = tmpCsv("a.csv", "id\n5\n1\n")
    val b = tmpCsv("b.csv", "id\n4\n2\n3\n")
    val cat = new Catalog
    cat.register("a", CsvReader.fromPath(a.toString, CsvOptions()))
    cat.register("b", CsvReader.fromPath(b.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT id FROM a UNION ALL SELECT id FROM b ORDER BY id ASC LIMIT 3", cat)
    assertEquals(Seq(1, 2, 3), collectAllRows(q).map(_("id")))
  }

  @Test def unionOrderByUsesLeftArmColumnName(): Unit = {
    // UNION output schema comes from the leftmost arm — so ORDER BY references
    // the left arm's column name even if the right arm aliases differently.
    val a = tmpCsv("a.csv", "x\n3\n1\n")
    val b = tmpCsv("b.csv", "y\n2\n4\n")
    val cat = new Catalog
    cat.register("a", CsvReader.fromPath(a.toString, CsvOptions()))
    cat.register("b", CsvReader.fromPath(b.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT x FROM a UNION ALL SELECT y FROM b ORDER BY x ASC", cat)
    assertEquals(Vector("x"), q.schema.fieldNames)
    assertEquals(Seq(1, 2, 3, 4), collectAllRows(q).map(_("x")))
  }

  @Test def projectionPushdownPicksNarrowestColumnWhenNoneReferenced(): Unit = {
    // COUNT(1) doesn't reference any column, but the scan still has to drive
    // batches forward to feed the per-row count. Without push-down it would
    // decode every column — including the multi-MB string blob — to produce
    // a single Long. We should ask the view for its narrowest column instead.
    val schema = Schema(Vector(
      Field("big_blob", DataType.StringType),
      Field("ts", DataType.LongType),
      Field("flag", DataType.BooleanType)
    ))
    val view = new TrackingProjectableView(schema, Map(
      "big_blob" -> Array[Any]("aaa", "bbb", "ccc", "ddd"),
      "ts" -> Array[Any](1L, 2L, 3L, 4L),
      "flag" -> Array[Any](true, false, true, false)
    ))
    val cat = catalogWith("t" -> view)
    val q = SqlEngine.execute("SELECT COUNT(1) AS n FROM t", cat)
    val rows = collectAllRows(q)
    assertEquals(4L, rows.head("n"))
    assertEquals(Some(Seq("flag")), view.projectedTo)
  }

  @Test def projectionPushdownNarrowestSkipsStringWhenPrimitiveAvailable(): Unit = {
    // Tie-break preference: fixed-width primitives over variable-width strings,
    // regardless of column order in the source schema.
    val schema = Schema(Vector(
      Field("blob", DataType.StringType),
      Field("id", DataType.IntType)
    ))
    val view = new TrackingProjectableView(schema, Map(
      "blob" -> Array[Any]("x", "y"),
      "id"   -> Array[Any](1, 2)
    ))
    val cat = catalogWith("t" -> view)
    SqlEngine.execute("SELECT COUNT(1) FROM t", cat).batches.foreach(_ => ())
    assertEquals(Some(Seq("id")), view.projectedTo)
  }

  @Test def projectionPushdownNarrowestForLiteralProject(): Unit = {
    // `SELECT 1 FROM t LIMIT 2` evaluates a literal per row — no column refs
    // anywhere. Same narrowest-column push-down should apply.
    val schema = Schema(Vector(
      Field("payload", DataType.StringType),
      Field("n", DataType.IntType)
    ))
    val view = new TrackingProjectableView(schema, Map(
      "payload" -> Array[Any]("aaa", "bbb", "ccc"),
      "n" -> Array[Any](1, 2, 3)
    ))
    val cat = catalogWith("t" -> view)
    val q = SqlEngine.execute("SELECT 1 AS one FROM t LIMIT 2", cat)
    val rows = collectAllRows(q)
    assertEquals(2, rows.size)
    assertEquals(Seq(1, 1), rows.map(_("one")))
    assertEquals(Some(Seq("n")), view.projectedTo)
  }

  // ---------------------------------------------------------------------------
  // Math scalar functions
  // ---------------------------------------------------------------------------

  private val DoubleEps = 1e-9

  @Test def mathLogarithmsAndExp(): Unit = {
    val p = tmpCsv("a.csv", "x\n1.0\n2.71828182845904523536\n10.0\n8.0\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT LN(x) AS ln, LOG(2, x) AS log2_, " +
        "LOG10(x) AS l10, LOG2(x) AS l2, EXP(0) AS e0, EXP(1) AS e1 FROM t",
      cat)
    val rows = collectAllRows(q)
    assertEquals(4, rows.size)
    // LN(1) == 0
    assertEquals(0.0, rows(0)("ln").asInstanceOf[Double], DoubleEps)
    // LN(e) ≈ 1
    assertEquals(1.0, rows(1)("ln").asInstanceOf[Double], 1e-6)
    // LOG10(10) == 1, LOG2(8) == 3
    assertEquals(1.0, rows(2)("l10").asInstanceOf[Double], DoubleEps)
    assertEquals(3.0, rows(3)("l2").asInstanceOf[Double], DoubleEps)
    // LOG(2, 8) == 3
    assertEquals(3.0, rows(3)("log2_").asInstanceOf[Double], DoubleEps)
    // EXP(0) == 1, EXP(1) ≈ e
    assertEquals(1.0, rows(0)("e0").asInstanceOf[Double], DoubleEps)
    assertEquals(math.E, rows(0)("e1").asInstanceOf[Double], 1e-12)
  }

  /** A function of a number outside its domain is NULL, as a division by
    * zero is, since no number answers it: a square root of less than zero, a
    * logarithm of zero or less or to a base of zero or less or of 1, an
    * arcsine or arccosine past -1 or 1, a sine, cosine or tangent of an
    * infinity, zero to a negative power, and a number below zero to a power
    * that is not whole. Each was Java's NaN, or an infinity. NaN stays NaN,
    * -0.0 is zero, and an INT, a BIGINT, a DECIMAL and a DOUBLE agree. */
  @Test def aMathFunctionOutsideItsDomainIsNull(): Unit = {
    val c = new Catalog
    val schema = Schema(Vector(Field("id", DataType.IntType), Field("i", DataType.IntType),
      Field("b", DataType.LongType), Field("m", DataType.DecimalType(5, 2)), Field("d", DataType.DoubleType)))
    c.register("t", memView(schema, Seq(Seq(
      Array[Any](1, -4, -4L, dec("-4.00"), -4.0),
      Array[Any](2, 0, 0L, dec("0.00"), -0.0),
      Array[Any](3, 4, 4L, dec("4.00"), 4.0)))))
    // As text, so NaN equals NaN and -0.0 is told from 0.0.
    def v(expr: String): Seq[String] = column(s"SELECT $expr AS v FROM t ORDER BY id", c, "v").map(String.valueOf)
    for (x <- Seq("i", "b", "m", "d")) {
      val zero = if (x == "d") "-0.0" else "0.0"
      assertEquals(x, Seq("null", zero, "2.0"), v(s"SQRT($x)"))
      assertEquals(x, Seq("null", "null", s"${math.log(4)}"), v(s"LN($x)"))
      assertEquals(x, Seq("null", "null", s"${math.log10(4)}"), v(s"LOG10($x)"))
      assertEquals(x, Seq("null", "null", "2.0"), v(s"LOG2($x)"))
      // As the value and as the base.
      assertEquals(x, Seq("null", "null", "2.0"), v(s"LOG(2, $x)"))
      assertEquals(x, Seq("null", "null", "0.5"), v(s"LOG($x, 2)"))
      assertEquals(x, Seq("null", zero, "null"), v(s"ASIN($x)"))
      assertEquals(x, Seq("null", s"${math.Pi / 2}", "null"), v(s"ACOS($x)"))
      // A negative number to a whole power, or zero to a positive one, is a number.
      assertEquals(x, Seq("-0.25", "null", "0.25"), v(s"POWER($x, -1)"))
      assertEquals(x, Seq("null", "0.0", "2.0"), v(s"POWER($x, 0.5)"))
      assertEquals(x, Seq("16.0", "0.0", "16.0"), v(s"POWER($x, 2)"))
      assertEquals(x, Seq("0.0625", "1.0", "16.0"), v(s"POWER(2, $x)"))
    }
    // Every power of 1 is 1, so no logarithm has base 1.
    assertEquals(Seq.fill(3)("null"), v("LOG(1, ABS(d) + 1)"))
    assertEquals(Seq.fill(3)("null"), v("LOG(1.0, 5)"))
    assertEquals(Seq.fill(3)("null"), v("LN(CAST('-Infinity' AS DOUBLE))"))
    assertEquals(Seq.fill(3)("Infinity"), v("LN(CAST('Infinity' AS DOUBLE))"))
    for (f <- Seq("SIN", "COS", "TAN"); inf <- Seq("Infinity", "-Infinity"))
      assertEquals(s"$f($inf)", Seq.fill(3)("null"), v(s"$f(CAST('$inf' AS DOUBLE))"))
    // Past those, POWER is C's pow, as Postgres, DuckDB and SQLite answer: 1
    // to any power is 1, and so is -1 to an infinite power (Java gave NaN).
    assertEquals(Seq.fill(3)("1.0"), v("POWER(1, CAST('NaN' AS DOUBLE))"))
    assertEquals(Seq.fill(3)("1.0"), v("POWER(1.0, CAST('Infinity' AS DOUBLE))"))
    assertEquals(Seq.fill(3)("1.0"), v("POWER(-1, CAST('-Infinity' AS DOUBLE))"))
    assertEquals(Seq.fill(3)("1.0"), v("POWER(CAST('NaN' AS DOUBLE), 0)"))
    assertEquals(Seq.fill(3)("Infinity"), v("POWER(-2, CAST('Infinity' AS DOUBLE))"))
    assertEquals(Seq.fill(3)("null"), v("POWER(0, CAST('-Infinity' AS DOUBLE))"))
    assertEquals(Seq.fill(3)("null"), v("POWER(CAST('-Infinity' AS DOUBLE), 0.5)"))
    for (f <- Seq("SQRT(x)", "LN(x)", "LOG10(x)", "LOG2(x)", "LOG(2, x)", "LOG(x, 2)", "ASIN(x)", "ACOS(x)", "SIN(x)",
      "POWER(x, 2)", "POWER(2, x)"))
      assertEquals(f, Seq.fill(3)("NaN"), v(f.replace("x", "CAST('NaN' AS DOUBLE)")))
  }

  @Test def mathSqrtCbrtAndSign(): Unit = {
    val p = tmpCsv("a.csv", "x\n9.0\n-27.0\n0.0\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT SQRT(ABS(x)) AS s, CBRT(x) AS c, SIGN(x) AS sg FROM t",
      cat)
    val rows = collectAllRows(q)
    assertEquals(3.0, rows(0)("s").asInstanceOf[Double], DoubleEps)
    assertEquals(-3.0, rows(1)("c").asInstanceOf[Double], DoubleEps)
    assertEquals(1, rows(0)("sg"))
    assertEquals(-1, rows(1)("sg"))
    assertEquals(0, rows(2)("sg"))
  }

  @Test def mathTrigAndConversions(): Unit = {
    val p = tmpCsv("a.csv", "x\n0\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT SIN(0) AS s0, COS(0) AS c0, TAN(0) AS t0, " +
        "ATAN2(1, 1) AS a, DEGREES(PI()) AS deg, RADIANS(180) AS rad, " +
        "PI() AS pi, E() AS e FROM t",
      cat)
    val rows = collectAllRows(q)
    assertEquals(1, rows.size)
    val r = rows.head
    assertEquals(0.0, r("s0").asInstanceOf[Double], DoubleEps)
    assertEquals(1.0, r("c0").asInstanceOf[Double], DoubleEps)
    assertEquals(0.0, r("t0").asInstanceOf[Double], DoubleEps)
    assertEquals(math.Pi / 4, r("a").asInstanceOf[Double], DoubleEps)
    assertEquals(180.0, r("deg").asInstanceOf[Double], 1e-9)
    assertEquals(math.Pi, r("rad").asInstanceOf[Double], 1e-9)
    assertEquals(math.Pi, r("pi").asInstanceOf[Double], DoubleEps)
    assertEquals(math.E, r("e").asInstanceOf[Double], DoubleEps)
  }

  @Test def mathTruncTwoArg(): Unit = {
    val p = tmpCsv("a.csv", "x\n3.14159\n-3.789\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT TRUNC(x) AS t0, TRUNC(x, 2) AS t2 FROM t", cat)
    val rows = collectAllRows(q)
    assertEquals(3.0, rows(0)("t0").asInstanceOf[Double], DoubleEps)
    assertEquals(3.14, rows(0)("t2").asInstanceOf[Double], DoubleEps)
    assertEquals(-3.0, rows(1)("t0").asInstanceOf[Double], DoubleEps)
    assertEquals(-3.78, rows(1)("t2").asInstanceOf[Double], DoubleEps)
  }

  @Test def mathGreatestLeastSkipsNulls(): Unit = {
    val p = tmpCsv("a.csv", "a,b,c\n1,5,3\n,7,2\n,,\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT GREATEST(a, b, c) AS g, LEAST(a, b, c) AS l FROM t", cat)
    val rows = collectAllRows(q)
    assertEquals(5, rows(0)("g"))
    assertEquals(1, rows(0)("l"))
    assertEquals(7, rows(1)("g"))
    assertEquals(2, rows(1)("l"))
    assertNull(rows(2)("g"))
    assertNull(rows(2)("l"))
  }

  @Test def mathNullInputsReturnNull(): Unit = {
    val p = tmpCsv("a.csv", "id,x\n1,\n2,4\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions(inferSchema = false,
      columns = Some(Seq(Field("id", DataType.IntType), Field("x", DataType.DoubleType))))))
    val q = SqlEngine.execute(
      "SELECT id, LN(x) AS l, SQRT(x) AS s, SIN(x) AS sn, SIGN(x) AS sg FROM t",
      cat)
    val rows = collectAllRows(q).sortBy(_("id").asInstanceOf[Int])
    assertNull(rows(0)("l"))
    assertNull(rows(0)("s"))
    assertNull(rows(0)("sn"))
    assertNull(rows(0)("sg"))
    assertEquals(math.log(4.0), rows(1)("l").asInstanceOf[Double], DoubleEps)
    assertEquals(2.0, rows(1)("s").asInstanceOf[Double], DoubleEps)
  }

  @Test def randIsBoundedDouble(): Unit = {
    val p = tmpCsv("a.csv", "x\n1\n2\n3\n4\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT RAND() AS r, RAND(42) AS rs FROM t", cat)
    val rows = collectAllRows(q)
    assertEquals(4, rows.size)
    rows.foreach { r =>
      val v = r("r").asInstanceOf[Double]
      assertTrue(s"RAND() not in [0,1): $v", v >= 0.0 && v < 1.0)
      val s = r("rs").asInstanceOf[Double]
      assertTrue(s"RAND(42) not in [0,1): $s", s >= 0.0 && s < 1.0)
    }
    // Seed should be deterministic across rows in a batch.
    assertEquals(rows.head("rs"), rows.last("rs"))
  }

  // ---------------------------------------------------------------------------
  // Statistical aggregates
  // ---------------------------------------------------------------------------

  @Test def stddevAndVarianceSampleAndPop(): Unit = {
    val p = tmpCsv("a.csv", "x\n2\n4\n4\n4\n5\n5\n7\n9\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT VAR_POP(x) AS vp, VAR_SAMP(x) AS vs, " +
        "STDDEV_POP(x) AS sp, STDDEV_SAMP(x) AS ss, " +
        "VARIANCE(x) AS ve, STDDEV(x) AS sde FROM t",
      cat)
    val rows = collectAllRows(q)
    assertEquals(1, rows.size)
    // Reference values: mean=5, sum sq dev = 32, n=8.
    // pop variance = 32/8 = 4 ; sample variance = 32/7 ≈ 4.5714286
    assertEquals(4.0, rows.head("vp").asInstanceOf[Double], 1e-9)
    assertEquals(32.0 / 7.0, rows.head("vs").asInstanceOf[Double], 1e-9)
    assertEquals(2.0, rows.head("sp").asInstanceOf[Double], 1e-9)
    assertEquals(math.sqrt(32.0 / 7.0), rows.head("ss").asInstanceOf[Double], 1e-9)
    // VARIANCE / STDDEV default to sample.
    assertEquals(32.0 / 7.0, rows.head("ve").asInstanceOf[Double], 1e-9)
    assertEquals(math.sqrt(32.0 / 7.0), rows.head("sde").asInstanceOf[Double], 1e-9)
  }

  @Test def stddevIgnoresNullsAndSingleRowSampleIsNull(): Unit = {
    val p = tmpCsv("a.csv", "id,x\n1,10\n2,\n3,10\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions(inferSchema = false,
      columns = Some(Seq(Field("id", DataType.IntType), Field("x", DataType.IntType))))))
    val q = SqlEngine.execute(
      "SELECT STDDEV_SAMP(x) AS ss, STDDEV_POP(x) AS sp, " +
        "VAR_SAMP(x) AS vs, VAR_POP(x) AS vp, COUNT(x) AS c FROM t",
      cat)
    val rows = collectAllRows(q)
    // Two equal non-null values (NULL row skipped) → variance 0; count 2.
    assertEquals(2L, rows.head("c"))
    assertEquals(0.0, rows.head("ss").asInstanceOf[Double], 1e-12)
    assertEquals(0.0, rows.head("sp").asInstanceOf[Double], 1e-12)
    assertEquals(0.0, rows.head("vs").asInstanceOf[Double], 1e-12)
    assertEquals(0.0, rows.head("vp").asInstanceOf[Double], 1e-12)

    val p2 = tmpCsv("b.csv", "id,x\n1,42\n")
    val cat2 = catalogWith("t" -> CsvReader.fromPath(p2.toString, CsvOptions(inferSchema = false,
      columns = Some(Seq(Field("id", DataType.IntType), Field("x", DataType.IntType))))))
    val q2 = SqlEngine.execute("SELECT STDDEV_SAMP(x) AS ss, STDDEV_POP(x) AS sp FROM t", cat2)
    val r2 = collectAllRows(q2).head
    // Sample stddev requires n >= 2.
    assertNull(r2("ss"))
    assertEquals(0.0, r2("sp").asInstanceOf[Double], 1e-12)
  }

  @Test def stddevWithGroupBy(): Unit = {
    val p = tmpCsv("a.csv", "cat,x\nA,1\nA,3\nA,5\nB,10\nB,20\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT cat, STDDEV_POP(x) AS sp, VAR_POP(x) AS vp FROM t GROUP BY cat",
      cat)
    val rows = collectAllRows(q).sortBy(_("cat").toString)
    // A: values 1,3,5 → mean 3, m2 = 8, varpop = 8/3
    assertEquals(8.0 / 3.0, rows(0)("vp").asInstanceOf[Double], 1e-9)
    assertEquals(math.sqrt(8.0 / 3.0), rows(0)("sp").asInstanceOf[Double], 1e-9)
    // B: values 10,20 → mean 15, m2 = 50, varpop = 25
    assertEquals(25.0, rows(1)("vp").asInstanceOf[Double], 1e-9)
    assertEquals(5.0, rows(1)("sp").asInstanceOf[Double], 1e-9)
  }

  @Test def covarianceAndCorrelation(): Unit = {
    val p = tmpCsv("a.csv", "x,y\n1,2\n2,4\n3,6\n4,8\n5,10\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT COVAR_POP(x, y) AS cp, COVAR_SAMP(x, y) AS cs, CORR(x, y) AS r FROM t",
      cat)
    val rows = collectAllRows(q)
    // y = 2x. mean(x)=3, mean(y)=6. dev products: (-2*-4)+(-1*-2)+0+(1*2)+(2*4) = 8+2+0+2+8 = 20.
    // pop covariance = 20/5 = 4. sample = 20/4 = 5. CORR = 1 (perfect linear).
    assertEquals(4.0, rows.head("cp").asInstanceOf[Double], 1e-9)
    assertEquals(5.0, rows.head("cs").asInstanceOf[Double], 1e-9)
    assertEquals(1.0, rows.head("r").asInstanceOf[Double], 1e-9)
  }

  @Test def correlationConstantSeriesIsNull(): Unit = {
    // CORR is undefined when either series has zero variance.
    val p = tmpCsv("a.csv", "x,y\n1,5\n2,5\n3,5\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT CORR(x, y) AS r FROM t", cat)
    val rows = collectAllRows(q)
    assertNull(rows.head("r"))
  }

  @Test def stddevAsWindowAggregate(): Unit = {
    val p = tmpCsv("a.csv", "cat,x\nA,1\nA,3\nA,5\nB,10\nB,20\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT cat, x, STDDEV_POP(x) OVER (PARTITION BY cat) AS sp FROM t",
      cat)
    val rows = collectAllRows(q).sortBy(r => (r("cat").toString, r("x").asInstanceOf[Int]))
    // A rows share the same partition stddev (sqrt(8/3)); B rows share 5.0.
    val a = math.sqrt(8.0 / 3.0)
    assertEquals(a, rows(0)("sp").asInstanceOf[Double], 1e-9)
    assertEquals(a, rows(1)("sp").asInstanceOf[Double], 1e-9)
    assertEquals(a, rows(2)("sp").asInstanceOf[Double], 1e-9)
    assertEquals(5.0, rows(3)("sp").asInstanceOf[Double], 1e-9)
    assertEquals(5.0, rows(4)("sp").asInstanceOf[Double], 1e-9)
  }

  // ---- KeyCodec coverage ---------------------------------------------------
  // Tests below stress every codec path the pipeline-breaking operators pick
  // — single-Long PackedBytes, multi-Long PackedBytes, ObjectArray with
  // strings, NULL keys grouping together, multi-column joins with NULLs,
  // wide DISTINCT.

  @Test def groupByLongOnlyExercisesLongHashMapFastPath(): Unit = {
    // Single Long-fittable ColRef key → LongHashMap fast path,
    // primitive long stored unboxed in the hash table.
    val p = tmpCsv("a.csv", "k,v\n100,1\n200,2\n100,3\n200,4\n100,5\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT k, SUM(v) AS s, COUNT(*) AS n FROM t GROUP BY k", cat)
    val rows = collectAllRows(q).sortBy(_("k").asInstanceOf[Int])
    assertEquals(2, rows.size)
    assertEquals((100, 9L, 3L), (rows(0)("k"), rows(0)("s"), rows(0)("n")))
    assertEquals((200, 6L, 2L), (rows(1)("k"), rows(1)("s"), rows(1)("n")))
  }

  @Test def groupByThreeLongsExercisesPackedCodec(): Unit = {
    // 3-column packed key → PackedBytesCodec with 24 value bytes + 1 null byte.
    val p = tmpCsv("a.csv", "a,b,c,v\n1,1,1,10\n1,2,1,20\n1,1,1,30\n2,1,1,40\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT a, b, c, SUM(v) AS s FROM t GROUP BY a, b, c", cat)
    val rows = collectAllRows(q).sortBy(r =>
      (r("a").asInstanceOf[Int], r("b").asInstanceOf[Int], r("c").asInstanceOf[Int]))
    assertEquals(3, rows.size)
    assertEquals((1, 1, 1, 40L), (rows(0)("a"), rows(0)("b"), rows(0)("c"), rows(0)("s")))
    assertEquals((1, 2, 1, 20L), (rows(1)("a"), rows(1)("b"), rows(1)("c"), rows(1)("s")))
    assertEquals((2, 1, 1, 40L), (rows(2)("a"), rows(2)("b"), rows(2)("c"), rows(2)("s")))
  }

  @Test def groupByLongAndStringExercisesObjectArrayCodec(): Unit = {
    // Mixed key (String + Long) → ObjectArrayCodec.
    val p = tmpCsv("a.csv", "cat,k,v\nA,100,1\nB,100,2\nA,100,3\nA,200,4\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT cat, k, SUM(v) AS s FROM t GROUP BY cat, k", cat)
    val rows = collectAllRows(q).sortBy(r => (r("cat").toString, r("k").asInstanceOf[Int]))
    assertEquals(3, rows.size)
    assertEquals(("A", 100, 4L), (rows(0)("cat"), rows(0)("k"), rows(0)("s")))
    assertEquals(("A", 200, 4L), (rows(1)("cat"), rows(1)("k"), rows(1)("s")))
    assertEquals(("B", 100, 2L), (rows(2)("cat"), rows(2)("k"), rows(2)("s")))
  }

  @Test def groupByNullKeysCollapseTogether(): Unit = {
    // SQL GROUP BY puts all NULLs in one bucket. The packed codec uses a null
    // bit per column; the object-array codec uses element == null.
    val p = tmpCsv("a.csv", "cat,v\nA,1\n,2\nA,3\n,4\nB,5\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT cat, SUM(v) AS s FROM t GROUP BY cat", cat)
    val rows = collectAllRows(q).sortBy(r => Option(r("cat")).map(_.toString).getOrElse("~"))
    assertEquals(3, rows.size)
    assertEquals("A", rows(0)("cat")); assertEquals(4L, rows(0)("s"))
    assertEquals("B", rows(1)("cat")); assertEquals(5L, rows(1)("s"))
    assertNull(rows(2)("cat"));        assertEquals(6L, rows(2)("s"))
  }

  @Test def groupByNullPackedKeysCollapseTogether(): Unit = {
    // Same property on the PackedBytesCodec path (numeric column with NULLs).
    val p = tmpCsv("a.csv", "k,v\n1,10\n,20\n1,30\n,40\n2,50\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions(
      inferSchema = false,
      columns = Some(Seq(Field("k", DataType.LongType), Field("v", DataType.IntType))))))
    val q = SqlEngine.execute("SELECT k, SUM(v) AS s FROM t GROUP BY k", cat)
    val rows = collectAllRows(q)
    val nullRows = rows.filter(r => r("k") == null)
    val nonNullRows = rows.filter(r => r("k") != null).sortBy(_("k").asInstanceOf[Long])
    assertEquals(1, nullRows.size)
    assertEquals(60L, nullRows.head("s"))
    assertEquals(2, nonNullRows.size)
    assertEquals(40L, nonNullRows(0)("s")) // k=1: 10+30
    assertEquals(50L, nonNullRows(1)("s")) // k=2: 50
  }

  @Test def distinctOverWideMixedSchemaRoundTrips(): Unit = {
    // 5-column key mixing int, long, string, double, boolean → ObjectArrayCodec.
    // Two duplicate rows + two distinct rows ⇒ 3 output rows.
    val p = tmpCsv("a.csv",
      "i,l,s,d,b\n" +
      "1,100,alice,1.5,true\n" +
      "1,100,alice,1.5,true\n" +
      "2,200,bob,2.5,false\n" +
      "3,300,charlie,3.5,true\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT DISTINCT i, l, s, d, b FROM t", cat)
    val rows = collectAllRows(q).sortBy(_("i").asInstanceOf[Int])
    assertEquals(3, rows.size)
    assertEquals((1, 100, "alice", 1.5, true),
      (rows(0)("i"), rows(0)("l"), rows(0)("s"), rows(0)("d"), rows(0)("b")))
    assertEquals(2, rows(1)("i"))
    assertEquals("charlie", rows(2)("s"))
  }

  @Test def distinctOverFixedWidthOnlyExercisesPackedCodec(): Unit = {
    // No variable-width columns → PackedBytesCodec for the whole-row key.
    val p = tmpCsv("a.csv", "i,l,b\n1,100,true\n1,100,true\n2,200,false\n2,200,false\n3,300,true\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT DISTINCT i, l, b FROM t", cat)
    val rows = collectAllRows(q).sortBy(_("i").asInstanceOf[Int])
    assertEquals(3, rows.size)
    assertEquals((1, 100, true), (rows(0)("i"), rows(0)("l"), rows(0)("b")))
    assertEquals((2, 200, false), (rows(1)("i"), rows(1)("l"), rows(1)("b")))
    assertEquals((3, 300, true), (rows(2)("i"), rows(2)("l"), rows(2)("b")))
  }

  @Test def joinOnMultiColumnKeyHonorsNullSemantics(): Unit = {
    // Equi-join on (k1, k2). Rows where any key column is NULL must not match
    // anything — SQL three-valued logic. The PackedBytesCodec /
    // ObjectArrayCodec must round-trip the same way the old Seq[Any] keys did.
    val left = tmpCsv("l.csv",
      "k1,k2,name\n1,A,alice\n2,B,bob\n3,,charlie\n,A,danny\n")
    val right = tmpCsv("r.csv",
      "k1,k2,score\n1,A,100\n2,B,80\n3,A,50\n,A,99\n")
    val cat = new Catalog
    cat.register("u", CsvReader.fromPath(left.toString, CsvOptions()))
    cat.register("s", CsvReader.fromPath(right.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT u.name, s.score FROM u JOIN s ON u.k1 = s.k1 AND u.k2 = s.k2 ORDER BY u.name", cat)
    val rows = collectAllRows(q)
    assertEquals(2, rows.size)
    assertEquals(Seq("alice", "bob"), rows.map(_("name")))
    assertEquals(Seq(100, 80), rows.map(_("score")))
  }

  @Test def joinOnTwoIntegerKeysGroupsBuildRowsByBoth(): Unit = {
    // Both join columns are integers, two of them: the build rows are grouped
    // by KeyedRows (a LongHashMap needs a single column).
    val left = tmpCsv("l.csv", "a,b,n\n1,10,one\n2,20,two\n3,30,three\n")
    val right = tmpCsv("r.csv", "a,b,m\n1,10,X\n2,20,Y\n2,21,Z\n")
    val cat = new Catalog
    cat.register("u", CsvReader.fromPath(left.toString, CsvOptions()))
    cat.register("s", CsvReader.fromPath(right.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT n, m FROM u JOIN s ON u.a = s.a AND u.b = s.b ORDER BY n", cat)
    val rows = collectAllRows(q)
    assertEquals(2, rows.size)
    assertEquals(Seq("one", "two"), rows.map(_("n")))
    assertEquals(Seq("X", "Y"), rows.map(_("m")))
  }

  @Test def joinOnSingleLongKeyHitsLongHashMapFastPath(): Unit = {
    // Single Long-fittable ColRef on both sides → LongHashMap (fast
    // path). Includes NULL keys on both sides — must produce no-match per SQL
    // 3VL, identical to the codec path.
    val left = tmpCsv("l.csv",
      "id,n\n1,alice\n2,bob\n3,charlie\n,danny\n")
    val right = tmpCsv("r.csv",
      "user_id,score\n1,100\n3,50\n,99\n4,80\n")
    val cat = new Catalog
    cat.register("u", CsvReader.fromPath(left.toString, CsvOptions()))
    cat.register("s", CsvReader.fromPath(right.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT u.n, s.score FROM u JOIN s ON u.id = s.user_id ORDER BY u.n", cat)
    val rows = collectAllRows(q)
    assertEquals(2, rows.size) // alice + charlie; danny's NULL id matches nothing
    assertEquals(Seq("alice", "charlie"), rows.map(_("n")))
    assertEquals(Seq(100, 50), rows.map(_("score")))
  }

  @Test def leftJoinOnSingleLongKeyPreservesUnmatched(): Unit = {
    // LEFT outer with single-Long join key — LongHashMap fast path must still
    // emit unmatched-left rows with NULL right-side columns, including the
    // left row whose key is NULL itself.
    val left = tmpCsv("l.csv",
      "id,n\n1,alice\n2,bob\n,danny\n")
    val right = tmpCsv("r.csv",
      "user_id,score\n1,100\n3,50\n")
    val cat = new Catalog
    cat.register("u", CsvReader.fromPath(left.toString, CsvOptions()))
    cat.register("s", CsvReader.fromPath(right.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT u.n, s.score FROM u LEFT JOIN s ON u.id = s.user_id ORDER BY u.n", cat)
    val rows = collectAllRows(q)
    assertEquals(3, rows.size)
    assertEquals(Seq("alice", "bob", "danny"), rows.map(_("n")))
    assertEquals(Seq(100, null, null), rows.map(_("score")))
  }

  @Test def groupBySingleLongWithNullKeyOnLongHashMapPath(): Unit = {
    // Single-Long GROUP BY with NULL keys — LongHashMap path must put all
    // NULL-keyed rows into one bucket (matching SQL GROUP BY semantics).
    val p = tmpCsv("a.csv", "k,v\n1,10\n,20\n1,30\n,40\n2,50\n,60\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions(
      inferSchema = false,
      columns = Some(Seq(Field("k", DataType.LongType), Field("v", DataType.IntType))))))
    val q = SqlEngine.execute("SELECT k, COUNT(*) AS n, SUM(v) AS s FROM t GROUP BY k", cat)
    val rows = collectAllRows(q)
    val byKey: Map[Any, (Long, Long)] = rows.map { r =>
      (r("k"), (r("n").asInstanceOf[Long], r("s").asInstanceOf[Long]))
    }.toMap
    assertEquals(3, byKey.size)
    assertEquals((2L, 40L), byKey(1L))     // k=1: 10+30
    assertEquals((1L, 50L), byKey(2L))     // k=2: 50
    assertEquals((3L, 120L), byKey(null))  // NULL: 20+40+60
  }

  // ---- Sharded aggregation: HashAggregate via ExchangeExec -----------------

  @Test def groupBySmallCsvInputUsesCollapsingPath(): Unit = {
    // Cardinality gate: CSV inputs report no exactRowCount, so the planner can't
    // prove the input is ≥ MinShardableSize and skips the exchange — small
    // GROUP BYs go through the historic collapsing aggregate. The point of
    // this test is the correctness path: the result must still be right
    // (8 distinct keys, count = 1 each) and the output must be a single
    // partition because no exchange was inserted.
    val p = tmpCsv("a.csv", "k,v\n1,10\n2,20\n3,30\n4,40\n5,50\n6,60\n7,70\n8,80\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT k, COUNT(*) AS n FROM t GROUP BY k", cat)
    assertEquals("collapsing path emits one partition", 1, q.numPartitions)
    val rows = collectAllRows(q).sortBy(_("k").toString.toInt)
    assertEquals(8, rows.size)
    assertEquals((1 to 8).toVector, rows.map(_("k").asInstanceOf[Int]).toVector)
    assertEquals(Vector.fill(8)(1L), rows.map(_("n").asInstanceOf[Long]).toVector)
  }

  @Test def groupByOverEmptyInputEmitsNoRows(): Unit = {
    // GROUP BY contract: with no input rows there are no groups, so the
    // output is empty. Distinct from the no-GROUP-BY case (covered by
    // `emptyAggregationReturnsOneRow`), which surfaces one zero-row per SQL
    // semantics. Per-shard execution must not leak a spurious zero-row from
    // any shard.
    val p = tmpCsv("a.csv", "k,v\n")  // header only, no rows
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions(inferSchema = false,
      columns = Some(Seq(Field("k", DataType.IntType), Field("v", DataType.IntType))))))
    val q = SqlEngine.execute("SELECT k, COUNT(*) AS n, SUM(v) AS s FROM t GROUP BY k", cat)
    val rows = collectAllRows(q)
    assertEquals(0, rows.size)
  }

  @Test def groupByManyDistinctKeysAcrossShardsAllSurface(): Unit = {
    // Insert enough distinct keys (1..200) that the hash partitioner spreads
    // them across multiple shards. Every key must surface exactly once with
    // its correct aggregate, regardless of which shard it landed in.
    val sb = new StringBuilder("k,v\n")
    var i = 1
    while (i <= 200) { sb.append(i).append(',').append(i * 10).append('\n'); i += 1 }
    val p = tmpCsv("a.csv", sb.toString)
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("SELECT k, SUM(v) AS s FROM t GROUP BY k", cat)
    val rows = collectAllRows(q)
    assertEquals("every distinct key must surface exactly once", 200, rows.size)
    val byKey: Map[Int, Long] = rows.map { r =>
      r("k").asInstanceOf[Int] -> r("s").asInstanceOf[Long]
    }.toMap
    assertEquals("no key duplicated or missing", 200, byKey.size)
    var k = 1
    while (k <= 200) {
      assertEquals(s"sum for key $k", (k * 10).toLong, byKey(k))
      k += 1
    }
  }

  @Test def equiJoinOnSmallCsvUsesBroadcastPath(): Unit = {
    // Cardinality gate: CSV inputs have no exactRowCount, so the planner can't
    // prove either side is ≥ BroadcastBuildThreshold and falls back to the
    // broadcast hash join: build one side once, stream the other, in the
    // probe side's partitions (a CSV file each, three here). The point is
    // correctness on the broadcast path remains intact; the partition-shape
    // changes are exercised at the operator level in [[ExchangeExecTest]] /
    // [[JoinSwapTest]] / [[StreamingJoinTest]].
    val dir = Files.createTempDirectory("sql-engine-")
    Files.writeString(dir.resolve("l1.csv"), "id,name\n1,a\n2,b\n3,c\n")
    Files.writeString(dir.resolve("l2.csv"), "id,name\n4,d\n5,e\n6,f\n")
    Files.writeString(dir.resolve("l3.csv"), "id,name\n7,g\n8,h\n")
    val right = tmpCsv("r.csv", "uid,score\n1,10\n2,20\n3,30\n4,40\n5,50\n6,60\n7,70\n8,80\n")
    val cat = new Catalog
    cat.register("u", CsvReader.fromPath(dir.resolve("l*.csv").toString, CsvOptions()))
    cat.register("s", CsvReader.fromPath(right.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT u.name, s.score FROM u JOIN s ON u.id = s.uid", cat)
    assertEquals("a broadcast join runs in its probe side's partitions", 3, q.numPartitions)
    val rows = collectAllRows(q).sortBy(_("name").toString)
    assertEquals(8, rows.size)
    assertEquals(Vector("a", "b", "c", "d", "e", "f", "g", "h"),
      rows.map(_("name").asInstanceOf[String]).toVector)
    assertEquals(Vector(10, 20, 30, 40, 50, 60, 70, 80),
      rows.map(_("score").asInstanceOf[Int]).toVector)
  }

  @Test def leftOuterJoinAcrossShardsPreservesUnmatchedLeft(): Unit = {
    // Per-shard outer-join semantics: an unmatched left row must still
    // surface even though the join runs K independent times. Left's
    // unmatched-probe emission lives inside the per-shard probe loop.
    val left = tmpCsv("l.csv",
      "id,name\n1,alice\n2,bob\n3,charlie\n4,danny\n5,eve\n6,frank\n")
    val right = tmpCsv("r.csv", "uid,score\n1,100\n3,30\n5,50\n")
    val cat = new Catalog
    cat.register("u", CsvReader.fromPath(left.toString, CsvOptions()))
    cat.register("s", CsvReader.fromPath(right.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT u.name, s.score FROM u LEFT JOIN s ON u.id = s.uid", cat)
    val rows = collectAllRows(q).sortBy(_("name").toString)
    assertEquals(6, rows.size)
    val byName = rows.map(r => r("name").toString -> r("score")).toMap
    assertEquals(100, byName("alice"))
    assertNull(byName("bob"))
    assertEquals(30, byName("charlie"))
    assertNull(byName("danny"))
    assertEquals(50, byName("eve"))
    assertNull(byName("frank"))
  }

  @Test def rightOuterJoinAcrossShardsPreservesUnmatchedBuild(): Unit = {
    // Per-shard outer-join semantics for the "unmatched build" emission —
    // each shard tracks its own matched-build bitset and after probing
    // emits the build rows in that shard that no probe row hit. Correct
    // because matching probe rows would have hashed to the same shard.
    val left = tmpCsv("l.csv", "id,name\n1,alice\n3,charlie\n5,eve\n")
    val right = tmpCsv("r.csv",
      "uid,score\n1,100\n2,200\n3,30\n4,400\n5,50\n6,600\n")
    val cat = new Catalog
    cat.register("u", CsvReader.fromPath(left.toString, CsvOptions()))
    cat.register("s", CsvReader.fromPath(right.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT u.name, s.score FROM u RIGHT JOIN s ON u.id = s.uid", cat)
    val rows = collectAllRows(q).sortBy(_("score").toString.toInt)
    assertEquals(6, rows.size)
    val byScore = rows.map(r => r("score").asInstanceOf[Int] -> r("name")).toMap
    assertEquals("alice", byScore(100))
    assertNull(byScore(200))
    assertEquals("charlie", byScore(30))
    assertNull(byScore(400))
    assertEquals("eve", byScore(50))
    assertNull(byScore(600))
  }

  @Test def fullOuterJoinAcrossShardsPreservesBothSides(): Unit = {
    // FULL OUTER: both per-shard "unmatched probe" and per-shard "unmatched
    // build" emissions must fire. The shards' unmatched rows compose into
    // the global unmatched set without any cross-shard coordination.
    val left = tmpCsv("l.csv", "id,name\n1,a\n2,b\n3,c\n")
    val right = tmpCsv("r.csv", "uid,score\n2,20\n3,30\n4,40\n")
    val cat = new Catalog
    cat.register("u", CsvReader.fromPath(left.toString, CsvOptions()))
    cat.register("s", CsvReader.fromPath(right.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT u.id, u.name, s.uid, s.score FROM u FULL OUTER JOIN s ON u.id = s.uid", cat)
    val rows = collectAllRows(q)
    assertEquals(4, rows.size)
    // Build a name → matched-rhs map so the assertions are order-agnostic.
    val byKey: Map[String, (Any, Any)] = rows.map { r =>
      val left = if (r("id") != null) r("id").toString else "NULL"
      val right = if (r("uid") != null) r("uid").toString else "NULL"
      s"$left-$right" -> (r("name"), r("score"))
    }.toMap
    assertEquals(("a", null), byKey("1-NULL"))         // unmatched left
    assertEquals(("b", 20), byKey("2-2"))               // matched
    assertEquals(("c", 30), byKey("3-3"))               // matched
    assertEquals((null, 40), byKey("NULL-4"))           // unmatched right
  }

  @Test def equiJoinManyDistinctKeysAcrossShardsAllMatch(): Unit = {
    // Insert enough distinct join keys (1..200) that the hash partitioner
    // spreads them across many shards. Every probe key with a matching
    // build key must surface; the per-shard build/probe must not lose a
    // match because the keys happened to land in different shards (the
    // pinned HashPartitioner guarantees they don't).
    val lsb = new StringBuilder("id,name\n")
    val rsb = new StringBuilder("uid,score\n")
    var i = 1
    while (i <= 200) {
      lsb.append(i).append(",name").append(i).append('\n')
      rsb.append(i).append(',').append(i * 10).append('\n')
      i += 1
    }
    val left = tmpCsv("l.csv", lsb.toString)
    val right = tmpCsv("r.csv", rsb.toString)
    val cat = new Catalog
    cat.register("u", CsvReader.fromPath(left.toString, CsvOptions()))
    cat.register("s", CsvReader.fromPath(right.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT u.id, s.score FROM u JOIN s ON u.id = s.uid", cat)
    val rows = collectAllRows(q)
    assertEquals(200, rows.size)
    val byId: Map[Int, Int] = rows.map { r =>
      r("id").asInstanceOf[Int] -> r("score").asInstanceOf[Int]
    }.toMap
    assertEquals(200, byId.size)
    var k = 1
    while (k <= 200) {
      assertEquals(s"score for id $k", k * 10, byId(k))
      k += 1
    }
  }

  @Test def groupByThenOrderByLimitWorksAcrossShards(): Unit = {
    // ORDER BY + LIMIT downstream of a sharded GROUP BY: the sort still
    // collapses to a single output partition (the planner above the sort
    // wraps in GlobalLimit), so the top-N over K shards is correct.
    val sb = new StringBuilder("k,v\n")
    var i = 1
    while (i <= 50) { sb.append(i).append(',').append(i).append('\n'); i += 1 }
    val p = tmpCsv("a.csv", sb.toString)
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "SELECT k, SUM(v) AS s FROM t GROUP BY k ORDER BY SUM(v) DESC LIMIT 5", cat)
    val rows = collectAllRows(q)
    assertEquals(5, rows.size)
    assertEquals(Vector(50, 49, 48, 47, 46), rows.map(_("k").asInstanceOf[Int]).toVector)
    assertEquals(Vector(50L, 49L, 48L, 47L, 46L), rows.map(_("s").asInstanceOf[Long]).toVector)
  }

  // ---------------------------------------------------------------------------
  // CTEs (WITH clause)
  // ---------------------------------------------------------------------------

  @Test def simpleCte(): Unit = {
    val p = tmpCsv("a.csv", "id,name\n1,alice\n2,bob\n3,charlie\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("WITH c AS (SELECT id, name FROM t) SELECT id, name FROM c", cat)
    assertEquals(Vector("id", "name"), q.schema.fieldNames)
    val rows = collectAllRows(q)
    assertEquals(Seq(1, 2, 3), rows.map(_("id")))
    assertEquals(Seq("alice", "bob", "charlie"), rows.map(_("name")))
  }

  @Test def cteOuterFilterReferencesCarriedColumn(): Unit = {
    // The CTE projects `score`; the outer query both filters on it and drops it
    // from its own SELECT list. The carried column must resolve in outer scope.
    val p = tmpCsv("a.csv", "id,score\n1,10\n2,90\n3,30\n4,75\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "WITH hi AS (SELECT id, score FROM t WHERE score > 20) SELECT id FROM hi WHERE score > 50 ORDER BY id", cat)
    assertEquals(Vector("id"), q.schema.fieldNames)
    val rows = collectAllRows(q)
    assertEquals(Seq(2, 4), rows.map(_("id")))
  }

  @Test def cteChainReferencesEarlierCte(): Unit = {
    // `top` reads from `base`, an earlier CTE in the same WITH clause.
    val p = tmpCsv("a.csv", "id,score\n1,10\n2,90\n3,30\n4,75\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "WITH base AS (SELECT id, score FROM t WHERE score > 20), " +
        "top AS (SELECT id FROM base WHERE score > 50) " +
        "SELECT id FROM top ORDER BY id", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq(2, 4), rows.map(_("id")))
  }

  @Test def multipleCtesJoined(): Unit = {
    val p = tmpCsv("a.csv", "id,score\n1,10\n2,90\n3,30\n4,75\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "WITH a AS (SELECT id, score FROM t WHERE score >= 30), " +
        "b AS (SELECT id, score FROM t WHERE score <= 75) " +
        "SELECT a.id AS id, a.score AS ascore, b.score AS bscore " +
        "FROM a JOIN b ON a.id = b.id ORDER BY a.id", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq(3, 4), rows.map(_("id")))
    assertEquals(Seq(30, 75), rows.map(_("ascore")))
    assertEquals(Seq(30, 75), rows.map(_("bscore")))
  }

  @Test def cteJoinedToRealTable(): Unit = {
    val left = tmpCsv("l.csv", "id,name\n1,alice\n2,bob\n3,charlie\n")
    val right = tmpCsv("r.csv", "user_id,score\n1,100\n2,40\n3,80\n")
    val cat = new Catalog
    cat.register("u", CsvReader.fromPath(left.toString, CsvOptions()))
    cat.register("s", CsvReader.fromPath(right.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "WITH big AS (SELECT user_id, score FROM s WHERE score > 60) " +
        "SELECT u.name, big.score FROM u JOIN big ON u.id = big.user_id ORDER BY u.id", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq("alice", "charlie"), rows.map(_("name")))
    assertEquals(Seq(100, 80), rows.map(_("score")))
  }

  @Test def cteReferencedTwiceActsLikeSelfJoin(): Unit = {
    // Same CTE name appears twice in FROM. Referenced twice, `c` is materialized
    // once and both references scan the shared result; the output is still the
    // self-join (exactly like `FROM t a JOIN t b`). Compute-once is asserted
    // directly in CteMaterializationTest; here we only pin the result.
    val p = tmpCsv("a.csv", "id,score\n1,10\n2,10\n3,30\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "WITH c AS (SELECT id, score FROM t) " +
        "SELECT x.id AS xid, y.id AS yid FROM c x JOIN c y ON x.score = y.score " +
        "WHERE x.id < y.id ORDER BY x.id, y.id", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq(1), rows.map(_("xid")))
    assertEquals(Seq(2), rows.map(_("yid")))
  }

  @Test def cteWithAggregateInsideFilteredOutside(): Unit = {
    val p = tmpCsv("a.csv", "cat,score\nA,1\nA,2\nB,3\nB,4\nB,5\nC,9\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "WITH agg AS (SELECT cat, COUNT(*) AS n FROM t GROUP BY cat) " +
        "SELECT cat, n FROM agg WHERE n > 1 ORDER BY cat", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq("A", "B"), rows.map(_("cat")))
    assertEquals(Seq(2L, 3L), rows.map(_("n")))
  }

  @Test def cteWithExplicitColumnAliasList(): Unit = {
    // WITH c(uid, sc) AS (...) renames the body's output columns.
    val p = tmpCsv("a.csv", "id,score\n1,10\n2,20\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "WITH c(uid, sc) AS (SELECT id, score FROM t) SELECT uid, sc FROM c ORDER BY uid", cat)
    assertEquals(Vector("uid", "sc"), q.schema.fieldNames)
    val rows = collectAllRows(q)
    assertEquals(Seq(1, 2), rows.map(_("uid")))
    assertEquals(Seq(10, 20), rows.map(_("sc")))
  }

  @Test def cteInUnionAll(): Unit = {
    // WITH clause attaches to the top-level SetOperationList; both arms must
    // see the CTE scope.
    val p = tmpCsv("a.csv", "id,score\n1,10\n2,90\n3,30\n4,75\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "WITH lo AS (SELECT id FROM t WHERE score < 40), " +
        "hi AS (SELECT id FROM t WHERE score > 60) " +
        "SELECT id FROM lo UNION ALL SELECT id FROM hi ORDER BY id", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq(1, 2, 3, 4), rows.map(_("id")))
  }

  @Test def cteNameIsCaseInsensitive(): Unit = {
    val p = tmpCsv("a.csv", "id,name\n1,alice\n2,bob\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val q = SqlEngine.execute("WITH MyCte AS (SELECT id FROM t) SELECT id FROM mycte ORDER BY id", cat)
    val rows = collectAllRows(q)
    assertEquals(Seq(1, 2), rows.map(_("id")))
  }

  @Test def cteShadowsCatalogTable(): Unit = {
    // A CTE named `t` takes precedence over a registered view also named `t`.
    val realT = tmpCsv("real.csv", "id,v\n9,9\n")
    val src = tmpCsv("src.csv", "id,v\n1,100\n2,10\n3,80\n")
    val cat = new Catalog
    cat.register("t", CsvReader.fromPath(realT.toString, CsvOptions()))
    cat.register("src", CsvReader.fromPath(src.toString, CsvOptions()))
    val q = SqlEngine.execute(
      "WITH t AS (SELECT id, v FROM src WHERE v > 50) SELECT id, v FROM t ORDER BY id", cat)
    val rows = collectAllRows(q)
    // If the CTE shadowed the view we see src's filtered rows, not the real t's (9,9).
    assertEquals(Seq(1, 3), rows.map(_("id")))
    assertEquals(Seq(100, 80), rows.map(_("v")))
  }

  @Test def recursiveCteRejected(): Unit = {
    val p = tmpCsv("a.csv", "id\n1\n2\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val ex = try {
      SqlEngine.execute("WITH RECURSIVE c AS (SELECT id FROM t) SELECT id FROM c", cat); null
    } catch { case e: IllegalArgumentException => e }
    assertNotNull(ex)
    assertTrue(ex.getMessage, ex.getMessage.contains("Recursive"))
  }

  @Test def cteColumnAliasArityMismatchRejected(): Unit = {
    val p = tmpCsv("a.csv", "id,score\n1,10\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val ex = try {
      SqlEngine.execute("WITH c(a, b, x) AS (SELECT id, score FROM t) SELECT a FROM c", cat); null
    } catch { case e: IllegalArgumentException => e }
    assertNotNull(ex)
    assertTrue(ex.getMessage, ex.getMessage.contains("column alias"))
  }

  // --- Clauses JSqlParser parses but the binder does not implement ----------
  // Each of these used to parse, run, and answer a different question than the
  // one asked (plans/robustness/01). UnsupportedClauses now rejects them before
  // binding. The data is the plan's, so the comment on each case records the
  // answer the clause used to give.

  private def clauseCatalog(): Catalog = {
    val c = new Catalog
    def csv(name: String, contents: String): Unit =
      c.register(name, CsvReader.fromPath(tmpCsv(s"$name.csv", contents).toString, CsvOptions()))
    csv("t", "a\n1\n2\n2\n3\n")
    csv("s", "a\n2\n3\n")
    csv("t4", "a\n1\n2\n3\n4\n")
    csv("tn", "id,a\n1,1\n2,2\n3,2\n4,3\n5,\n")
    csv("ts", "id,s\n1,Ab\n2,\n3,xy\n4,A_b\n")
    csv("tg", "g,a\nx,1\nx,2\ny,3\ny,4\n")
    c
  }

  /** `sql` fails at bind time with a message naming `clause`. */
  private def assertRejected(sql: String, cat: Catalog, clause: String): Unit = {
    val ex = try { SqlEngine.execute(sql, cat); null }
      catch { case e: IllegalArgumentException => e }
    assertNotNull(s"$sql was accepted", ex)
    assertTrue(s"$sql -> ${ex.getMessage}", ex.getMessage.contains(clause))
    assertTrue(s"$sql -> ${ex.getMessage}", ex.getMessage.contains("is not supported"))
  }

  @Test def joinConditionClausesRejected(): Unit = {
    val cat = clauseCatalog()
    // Both dropped the join condition: 8 rows, the cartesian product, not 3.
    assertRejected("SELECT * FROM t JOIN s USING (a)", cat, "JOIN ... USING")
    assertRejected("SELECT * FROM t NATURAL JOIN s", cat, "NATURAL JOIN")
    // A semi join ran as a left outer join: (1)(2)(3)(4), not (2)(3).
    assertRejected("SELECT t.a FROM t4 t LEFT SEMI JOIN s u ON t.a = u.a", cat, "SEMI JOIN")
    // Both ran as INNER joins: (2)(3) instead of the outer join's (1)(2)(3)(4).
    assertRejected("SELECT t.a FROM t4 t OUTER JOIN s ON t.a = s.a", cat, "OUTER JOIN without LEFT")
    assertRejected("SELECT t.a FROM t4 t, s WHERE t.a = s.a(+)", cat, "(+)")
  }

  @Test def distinctAggregatesSeeEachValueOnce(): Unit = {
    val cat = clauseCatalog() // t.a is 1, 2, 2, 3; tn.a adds a NULL
    // The plan's case: 6. The dropped DISTINCT gave 8.
    assertEquals(Seq(6L), column("SELECT SUM(DISTINCT a) AS s FROM t", cat, "s"))
    assertEquals(Seq(2.0), column("SELECT AVG(DISTINCT a) AS v FROM t", cat, "v"))
    // DISTINCT cannot move an extreme.
    assertEquals(Seq(1), column("SELECT MIN(DISTINCT a) AS m FROM t", cat, "m"))
    assertEquals(Seq(3), column("SELECT MAX(DISTINCT a) AS m FROM t", cat, "m"))
    // A NULL is skipped, as the plain aggregates skip it.
    assertEquals(Seq(6L), column("SELECT SUM(DISTINCT a) AS s FROM tn", cat, "s"))
    // No input at all is NULL, like SUM.
    assertEquals(Seq(null), column("SELECT SUM(DISTINCT a) AS s FROM t WHERE a > 10", cat, "s"))
    // Beside the plain form and COUNT(DISTINCT) in one query: separate slots.
    val row = collectAllRows(SqlEngine.execute(
      "SELECT SUM(a) AS s, SUM(DISTINCT a) AS d, COUNT(DISTINCT a) AS c, AVG(a) AS v FROM t", cat)).head
    assertEquals(Seq(8L, 6L, 3L, 2.0), Seq(row("s"), row("d"), row("c"), row("v")))
    // The aggregates DISTINCT is not implemented for still say so.
    assertRejected("SELECT STDDEV(DISTINCT a) FROM t", cat, "STDDEV(DISTINCT ...)")
    assertRejected("SELECT COUNT_IF(DISTINCT a > 1) FROM t", cat, "COUNT_IF(DISTINCT ...)")
  }

  /** An aggregate ORDER BY names but the SELECT list does not is still
    * computed. Aggregate collection used to read only SELECT and HAVING, so
    * binding died with an internal NoSuchElementException looking up its slot. */
  @Test def orderByAggregateMissingFromTheSelectList(): Unit = {
    val cat = clauseCatalog() // tg: x -> 1, 2 and y -> 3, 4
    assertEquals(Seq("y", "x"), column("SELECT g FROM tg GROUP BY g ORDER BY SUM(a) DESC", cat, "g"))
    assertEquals(Seq("x", "y"), column("SELECT g FROM tg GROUP BY g ORDER BY MAX(a)", cat, "g"))
    // The counts tie, so the second key decides.
    assertEquals(Seq("y", "x"), column("SELECT g FROM tg GROUP BY g ORDER BY COUNT(*), g DESC", cat, "g"))
    // Beside one the SELECT list does name.
    assertEquals(Seq(3L, 7L),
      column("SELECT g, SUM(a) AS s FROM tg GROUP BY g ORDER BY MIN(a) + SUM(a)", cat, "s"))
    // Above a DISTINCT the ORDER BY must name the SELECT list, so this stays a
    // bind error, now a clean one.
    val ex = try { SqlEngine.execute("SELECT DISTINCT g FROM tg GROUP BY g ORDER BY SUM(a)", cat); null }
      catch { case e: IllegalArgumentException => e }
    assertNotNull(ex)
    assertTrue(ex.getMessage, ex.getMessage.contains("SUM"))
  }

  /** A HAVING with no GROUP BY groups the whole input into one group, as in
    * standard SQL. Only the aggregate path read HAVING, so unless the SELECT
    * list held an aggregate it was dropped: every query below returned its
    * input rows unfiltered. */
  @Test def havingWithoutGroupByAggregatesOneGroup(): Unit = {
    val cat = clauseCatalog() // t.a is 1, 2, 2, 3
    // Four rows of 1 each, where the single group's count fails or passes.
    assertEquals(Nil, column("SELECT 1 AS x FROM t HAVING COUNT(*) > 10", cat, "x"))
    assertEquals(Seq(1), column("SELECT 1 AS x FROM t HAVING COUNT(*) > 1", cat, "x"))
    assertEquals(Seq(8), column("SELECT 8 AS x FROM t HAVING SUM(a) = 8", cat, "x"))
    // The one group exists over an empty input too.
    assertEquals(Seq("empty"), column("SELECT 'empty' AS s FROM t WHERE a > 9 HAVING COUNT(*) = 0", cat, "s"))
    // And over the one row of a FROM-less SELECT.
    assertEquals(Nil, column("SELECT 1 AS x HAVING 1 = 0", cat, "x"))
    // With an aggregate in the SELECT list it already worked; unchanged.
    assertEquals(Nil, column("SELECT COUNT(*) AS c FROM t HAVING COUNT(*) > 10", cat, "c"))
    assertEquals(Seq(4L), column("SELECT COUNT(*) AS c FROM t HAVING COUNT(*) > 1", cat, "c"))
    // A column outside an aggregate has no single value in the group, so this
    // is an error rather than the filter MySQL makes of it. It returned (1)(2)(2)(3).
    val ex = try { SqlEngine.execute("SELECT a FROM t HAVING a > 1", cat); null }
      catch { case e: IllegalArgumentException => e }
    assertNotNull(ex)
    assertEquals("Column 'a' must appear in GROUP BY or inside an aggregate", ex.getMessage)
  }

  @Test def distinctAggregatesPerGroupInHavingAndOrderBy(): Unit = {
    val p = tmpCsv("d.csv", "g,a\nx,1\nx,1\nx,2\ny,5\ny,5\nz,\n")
    val cat = catalogWith("d" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val rows = collectAllRows(SqlEngine.execute(
      "SELECT g, SUM(DISTINCT a) AS s, AVG(DISTINCT a) AS v FROM d GROUP BY g ORDER BY g", cat))
    assertEquals(Seq("x", "y", "z"), rows.map(_("g")))
    assertEquals(Seq(3L, 5L, null), rows.map(_("s")))
    assertEquals(Seq(1.5, 5.0, null), rows.map(_("v")))
    assertEquals(Seq("y"), column("SELECT g FROM d GROUP BY g HAVING SUM(DISTINCT a) > 4", cat, "g"))
    assertEquals(Seq("y", "x"),
      column("SELECT g FROM d GROUP BY g HAVING COUNT(a) > 0 ORDER BY SUM(DISTINCT a) DESC", cat, "g"))
  }

  @Test def aggregateFilterRejected(): Unit = {
    // FILTER parses as a window function, so it dropped the predicate AND
    // stopped the aggregate collapsing: five rows of 8, not one row of 7.
    val cat = clauseCatalog()
    assertRejected("SELECT SUM(a) FILTER (WHERE a > 1) AS s FROM tn", cat, "FILTER (WHERE ...)")
    assertRejected("SELECT COUNT(*) FILTER (WHERE a > 1) AS c FROM tn", cat, "FILTER (WHERE ...)")
  }

  private def column(sql: String, cat: Catalog, name: String): Seq[Any] =
    collectAllRows(SqlEngine.execute(sql, cat)).map(_(name))

  @Test def offsetSkipsRowsAfterTheSort(): Unit = {
    val cat = clauseCatalog()
    // The plan's page: (2)(2). Dropping the clause gave (1)(2).
    assertEquals(Seq(2, 2), column("SELECT a FROM t ORDER BY a LIMIT 2 OFFSET 1", cat, "a"))
    // Without a LIMIT, everything after the skipped rows (dropping it gave all four).
    assertEquals(Seq(2, 2, 3), column("SELECT a FROM t ORDER BY a OFFSET 1", cat, "a"))
    // The standard OFFSET n ROWS spelling, and MySQL's LIMIT offset, count.
    assertEquals(Seq(2, 3), column("SELECT a FROM t ORDER BY a OFFSET 2 ROWS", cat, "a"))
    assertEquals(Seq(2, 2), column("SELECT a FROM t ORDER BY a LIMIT 1, 2", cat, "a"))
    // Past the end, and zero.
    assertEquals(Nil, column("SELECT a FROM t ORDER BY a OFFSET 10", cat, "a"))
    assertEquals(Seq(1, 2, 2, 3), column("SELECT a FROM t ORDER BY a OFFSET 0", cat, "a"))
    // OFFSET counts output rows: after DISTINCT, and after GROUP BY.
    assertEquals(Seq(2, 3), column("SELECT DISTINCT a FROM t ORDER BY a OFFSET 1", cat, "a"))
    assertEquals(Seq(3), column("SELECT a, COUNT(*) AS n FROM t GROUP BY a ORDER BY a LIMIT 5 OFFSET 2", cat, "a"))
    // Inside a CTE body.
    assertEquals(Seq(3), column("WITH c AS (SELECT a FROM t ORDER BY a OFFSET 3) SELECT a FROM c", cat, "a"))
  }

  /** OFFSET drops n rows of the whole result. A per-partition skip — the
    * limit's push-down shape — would drop n rows from every partition. */
  @Test def offsetIsGlobalAcrossPartitionsAndBatches(): Unit = {
    val schema = Schema(Vector(Field("v", DataType.IntType)))
    def batch(values: Seq[Int]): ColumnarBatch = {
      val b = new ColumnarBatch(schema, values.length)
      values.zipWithIndex.foreach { case (v, i) => b.column(0).setBoxed(i, java.lang.Integer.valueOf(v)) }
      b.setNumRows(values.length)
      b
    }
    // 4 partitions x 3 batches x 5 rows: v = 1..60, dealt round-robin so no
    // partition holds a contiguous run.
    val values = (1 to 60).toVector
    val partitions = (0 until 4).map { p =>
      values.filter(v => (v - 1) % 4 == p).grouped(5).map(batch).toIndexedSeq
    }
    val cat = catalogWith("m" -> new MaterializedView(schema, partitions))
    // Unordered: 53 rows, whichever they are. A per-partition skip would leave 32.
    assertEquals(53, column("SELECT v FROM m OFFSET 7", cat, "v").size)
    // Ordered: the skip starts mid-batch of the merged stream.
    assertEquals(Seq(8, 9, 10, 11, 12), column("SELECT v FROM m ORDER BY v LIMIT 5 OFFSET 7", cat, "v"))
    assertEquals((53 to 60).toList, column("SELECT v FROM m ORDER BY v OFFSET 52", cat, "v"))
  }

  @Test def offsetAppliesToAWholeUnion(): Unit = {
    val cat = clauseCatalog()
    // t UNION ALL s is 1,2,2,3,2,3. With no ORDER BY, JSqlParser parks the tail
    // on the last arm; it still belongs to the union.
    assertEquals(2, column("SELECT a FROM t UNION ALL SELECT a FROM s OFFSET 4", cat, "a").size)
    assertEquals(1, column("SELECT a FROM t UNION ALL SELECT a FROM s LIMIT 2 OFFSET 5", cat, "a").size)
    assertEquals(Seq(2, 2), column("SELECT a FROM t UNION ALL SELECT a FROM s ORDER BY a LIMIT 2 OFFSET 1", cat, "a"))
    // Inside parentheses the OFFSET is the arm's own: s sorted is 2,3, so (3).
    assertEquals(Seq(1, 2, 2, 3, 3),
      column("SELECT a FROM t UNION ALL (SELECT a FROM s ORDER BY a OFFSET 1) ORDER BY a", cat, "a"))
    // After a parenthesized query it is still rejected, like ORDER BY and LIMIT there.
    assertRejected("(SELECT a FROM t) OFFSET 1", cat, "after a parenthesized query")
  }

  @Test def countAllCountsNonNullValues(): Unit = {
    val cat = clauseCatalog() // tn.a is 1, 2, 2, 3, NULL
    // ALL is the default quantifier: COUNT(ALL a) is COUNT(a), 4. It used to
    // bind as COUNT(*) and count the NULL too.
    assertEquals(Seq(4L), column("SELECT COUNT(ALL a) AS c FROM tn", cat, "c"))
    assertEquals(Seq(5L), column("SELECT COUNT(*) AS c FROM tn", cat, "c"))
    assertEquals(Seq(8L), column("SELECT SUM(ALL a) AS s FROM tn", cat, "s"))
    // The same under OVER.
    assertEquals(Seq.fill(5)(4L), column("SELECT COUNT(ALL a) OVER () AS c FROM tn", cat, "c"))
    assertEquals(Seq.fill(5)(5L), column("SELECT COUNT(*) OVER () AS c FROM tn", cat, "c"))
  }

  @Test def nullsFirstAndLastPlaceNullsInOrderBy(): Unit = {
    val cat = clauseCatalog() // tn.a is 1, 2, 2, 3, NULL
    // Without a NULLS clause the placement is unchanged: NULL sorts as the
    // smallest value, first under ASC and last under DESC.
    assertEquals(Seq(null, 1, 2, 2, 3), column("SELECT a FROM tn ORDER BY a", cat, "a"))
    assertEquals(Seq(3, 2, 2, 1, null), column("SELECT a FROM tn ORDER BY a DESC", cat, "a"))
    // An explicit clause wins in either direction. NULLS LAST used to be
    // dropped, leaving the NULL first.
    assertEquals(Seq(1, 2, 2, 3, null), column("SELECT a FROM tn ORDER BY a NULLS LAST", cat, "a"))
    assertEquals(Seq(1, 2, 2, 3, null), column("SELECT a FROM tn ORDER BY a ASC NULLS LAST", cat, "a"))
    assertEquals(Seq(null, 1, 2, 2, 3), column("SELECT a FROM tn ORDER BY a ASC NULLS FIRST", cat, "a"))
    assertEquals(Seq(null, 3, 2, 2, 1), column("SELECT a FROM tn ORDER BY a DESC NULLS FIRST", cat, "a"))
    assertEquals(Seq(3, 2, 2, 1, null), column("SELECT a FROM tn ORDER BY a DESC NULLS LAST", cat, "a"))
    // Every sort site: above DISTINCT, above a UNION, past a GROUP BY, and an
    // ordinal key.
    assertEquals(Seq(1, 2, 3, null), column("SELECT DISTINCT a FROM tn ORDER BY a NULLS LAST", cat, "a"))
    assertEquals(Seq(1, 2, 2, 2, 3, 3, null),
      column("SELECT a FROM tn UNION ALL SELECT a FROM s ORDER BY a NULLS LAST", cat, "a"))
    assertEquals(Seq(1, 2, 3, null), column("SELECT a, COUNT(*) AS n FROM tn GROUP BY a ORDER BY a NULLS LAST", cat, "a"))
    assertEquals(Seq(1, 2, 2, 3, null), column("SELECT a FROM tn ORDER BY 1 NULLS LAST", cat, "a"))
    // The page moves with the NULL.
    assertEquals(Seq(3, null), column("SELECT a FROM tn ORDER BY a NULLS LAST LIMIT 2 OFFSET 3", cat, "a"))
  }

  @Test def nullPlacementIsPerKey(): Unit = {
    val p = tmpCsv("p.csv", "g,a\nx,1\nx,\ny,2\n,3\ny,\n")
    val cat = catalogWith("p" -> CsvReader.fromPath(p.toString, CsvOptions()))
    // g NULLS LAST puts the NULL group at the end; within each g, a DESC NULLS
    // FIRST puts that group's NULL a first.
    val rows = collectAllRows(SqlEngine.execute("SELECT g, a FROM p ORDER BY g NULLS LAST, a DESC NULLS FIRST", cat))
    assertEquals(Seq("x", "x", "y", "y", null), rows.map(_("g")))
    assertEquals(Seq(null, 1, null, 2, 3), rows.map(_("a")))
  }

  @Test def nullPlacementInsideOver(): Unit = {
    val cat = clauseCatalog() // tn: id 5 is the row whose a is NULL
    def byId(sql: String, col: String): Map[Any, Any] =
      collectAllRows(SqlEngine.execute(sql, cat)).map(r => r("id") -> r(col)).toMap
    // Default: the NULL sorts first under ASC, so it is row 1.
    assertEquals(1L, byId("SELECT id, ROW_NUMBER() OVER (ORDER BY a) AS n FROM tn", "n")(5))
    // NULLS LAST makes it row 5. The clause used to be dropped here too.
    assertEquals(5L, byId("SELECT id, ROW_NUMBER() OVER (ORDER BY a NULLS LAST) AS n FROM tn", "n")(5))
    // RANK under DESC NULLS FIRST: NULL 1, then 3 at 2, the two 2s at 3, and 1 at 5.
    val ranks = byId("SELECT id, RANK() OVER (ORDER BY a DESC NULLS FIRST) AS r FROM tn", "r")
    assertEquals(Map[Any, Any](5 -> 1L, 4 -> 2L, 2 -> 3L, 3 -> 3L, 1 -> 5L), ranks)
  }

  @Test def fetchFirstAndTopAreSpellingsOfLimit(): Unit = {
    val cat = clauseCatalog() // t4.a is 1..4, t.a is 1, 2, 2, 3, s.a is 2, 3
    // The plan's cases: both returned all four rows.
    assertEquals(Seq(1, 2), column("SELECT TOP 2 a FROM t4 ORDER BY a", cat, "a"))
    assertEquals(Seq(1, 2), column("SELECT a FROM t4 ORDER BY a FETCH FIRST 2 ROWS ONLY", cat, "a"))
    // The other spellings: TOP (n); NEXT, ROW, and a count left out, which is one.
    assertEquals(Seq(4, 3), column("SELECT TOP (2) a FROM t4 ORDER BY a DESC", cat, "a"))
    assertEquals(Seq(1), column("SELECT a FROM t4 ORDER BY a FETCH NEXT 1 ROW ONLY", cat, "a"))
    assertEquals(Seq(1), column("SELECT a FROM t4 ORDER BY a FETCH FIRST ROW ONLY", cat, "a"))
    assertEquals(Nil, column("SELECT TOP 0 a FROM t4", cat, "a"))
    // The standard page: OFFSET, then FETCH.
    assertEquals(Seq(2, 3), column("SELECT a FROM t4 ORDER BY a OFFSET 1 ROWS FETCH NEXT 2 ROWS ONLY", cat, "a"))
    // Like LIMIT, both count after DISTINCT.
    assertEquals(Seq(1, 2), column("SELECT DISTINCT TOP 2 a FROM t ORDER BY a", cat, "a"))
    assertEquals(Seq(3, 2), column("SELECT DISTINCT a FROM t ORDER BY a DESC FETCH FIRST 2 ROWS ONLY", cat, "a"))
    // After a UNION, FETCH limits the whole union; JSqlParser parks it on the
    // list and an OFFSET without ORDER BY on the last arm, and both apply to
    // the union: 6 rows, skip 5, keep 1. (Read per arm: s skips to nothing,
    // and the union keeps 2.)
    assertEquals(Seq(1, 2, 2),
      column("SELECT a FROM t4 UNION ALL SELECT a FROM s ORDER BY a FETCH FIRST 3 ROWS ONLY", cat, "a"))
    assertEquals(1,
      column("SELECT a FROM t4 UNION ALL SELECT a FROM s OFFSET 5 ROWS FETCH NEXT 2 ROWS ONLY", cat, "a").size)
    // TOP belongs to its own arm, even the last one, and to a CTE body.
    assertEquals(Seq(3, 4), column(
      "(SELECT TOP 1 a FROM t4 ORDER BY a DESC) UNION ALL (SELECT TOP 1 a FROM s ORDER BY a DESC) ORDER BY a",
      cat, "a"))
    assertEquals(5, column("SELECT a FROM t4 UNION ALL SELECT TOP 1 a FROM s", cat, "a").size)
    assertEquals(Seq(4), column("WITH c AS (SELECT TOP 1 a FROM t4 ORDER BY a DESC) SELECT a FROM c", cat, "a"))
    // The modifiers neither spelling of LIMIT can express.
    assertRejected("SELECT TOP 50 PERCENT a FROM t", cat, "TOP n PERCENT")
    assertRejected("SELECT TOP 2 WITH TIES a FROM t ORDER BY a", cat, "TOP n WITH TIES")
    assertRejected("SELECT a FROM t ORDER BY a FETCH FIRST 2 ROWS WITH TIES", cat, "FETCH ... WITH TIES")
    assertRejected("SELECT a FROM t FETCH FIRST 50 PERCENT ROWS ONLY", cat, "FETCH ... PERCENT")
    assertRejected("(SELECT a FROM t) FETCH FIRST 1 ROWS ONLY", cat, "after a parenthesized query")
    // Two counts, or TOP with a skip, are an error rather than a guess.
    def bindError(sql: String): String =
      try { SqlEngine.execute(sql, cat); fail(s"$sql was accepted"); "" }
      catch { case e: IllegalArgumentException => e.getMessage }
    assertTrue(bindError("SELECT TOP 2 a FROM t LIMIT 1").contains("LIMIT and TOP both limit the rows"))
    assertTrue(bindError("SELECT a FROM t LIMIT 3 FETCH FIRST 2 ROWS ONLY")
      .contains("LIMIT and FETCH FIRST both limit the rows"))
    assertTrue(bindError("SELECT a FROM t4 UNION ALL SELECT a FROM s LIMIT 3 FETCH FIRST 2 ROWS ONLY")
      .contains("LIMIT and FETCH FIRST both limit the rows"))
    assertTrue(bindError("SELECT TOP 2 a FROM t ORDER BY a OFFSET 1 ROWS").contains("TOP n with OFFSET is not supported"))
    // The count must be an integer literal, as LIMIT's must.
    assertEquals("TOP must be a non-negative integer literal", bindError("SELECT TOP (1 + 1) a FROM t"))
    assertEquals("FETCH FIRST must be a non-negative integer literal",
      bindError("SELECT a FROM t FETCH FIRST -1 ROWS ONLY"))
  }

  @Test def ilikeMatchesRegardlessOfCase(): Unit = {
    val cat = clauseCatalog() // ts.s is 'Ab', NULL, 'xy', 'A_b'
    // The plan's case: (1). It used to run as a case-sensitive LIKE: no rows.
    assertEquals(Seq(1), column("SELECT id FROM ts WHERE s ILIKE 'ab'", cat, "id"))
    assertEquals(Seq(1, 4), column("SELECT id FROM ts WHERE s ILIKE 'a%' ORDER BY id", cat, "id"))
    // NOT ILIKE, with the NULL row dropped as NOT LIKE drops it.
    assertEquals(Seq(3, 4), column("SELECT id FROM ts WHERE s NOT ILIKE 'ab' ORDER BY id", cat, "id"))
    // A computed pattern takes the per-row path.
    assertEquals(Seq(1, 3, 4), column("SELECT id FROM ts WHERE LOWER(s) ILIKE UPPER(s) ORDER BY id", cat, "id"))
    // LIKE itself stays case-sensitive.
    assertEquals(Nil, column("SELECT id FROM ts WHERE s LIKE 'ab'", cat, "id"))
  }

  @Test def likeEscapeMakesTheNextCharacterLiteral(): Unit = {
    val cat = clauseCatalog() // ts.s is 'Ab', NULL, 'xy', 'A_b'
    // The plan's case: (4). The ignored escape gave no rows.
    assertEquals(Seq(4), column("SELECT id FROM ts WHERE s LIKE 'A!_b' ESCAPE '!'", cat, "id"))
    // Without ESCAPE the backslash escapes, as it always has; ESCAPE '' turns
    // escaping off, so the backslash is an ordinary character.
    assertEquals(Seq(4), column("SELECT id FROM ts WHERE s LIKE 'A\\_b'", cat, "id"))
    assertEquals(Nil, column("SELECT id FROM ts WHERE s LIKE 'A\\_b' ESCAPE ''", cat, "id"))
    // The escape escapes itself and %; a trailing one, which escapes nothing,
    // is an error (aDanglingEscapeOrANegativeLengthIsAnError).
    assertEquals(Seq(1), column("SELECT id FROM ts WHERE s || '!' LIKE 'Ab!!' ESCAPE '!'", cat, "id"))
    assertEquals(Seq(3), column("SELECT id FROM ts WHERE s || '%' LIKE 'xy!%' ESCAPE '!'", cat, "id"))
    // With ILIKE: a letter as the escape still escapes only itself, and the
    // rest matches regardless of case.
    assertEquals(Seq(4), column("SELECT id FROM ts WHERE s ILIKE 'aX_B' ESCAPE 'X'", cat, "id"))
    // Only a one-character literal is an escape character.
    Seq("SELECT id FROM ts WHERE s LIKE 'a' ESCAPE '!!'", "SELECT id FROM ts WHERE s LIKE 'a' ESCAPE s").foreach { sql =>
      val ex = try { SqlEngine.execute(sql, cat); null } catch { case e: IllegalArgumentException => e }
      assertNotNull(sql, ex)
      assertTrue(s"$sql -> ${ex.getMessage}", ex.getMessage.contains("ESCAPE must be a single-character"))
    }
  }

  @Test def selectWithoutFromReadsOneRow(): Unit = {
    // Used to die with an internal NullPointerException.
    val cat = new Catalog
    assertEquals(Seq(Map("x" -> 1, "s" -> "a", "y" -> 5)),
      collectAllRows(SqlEngine.execute("SELECT 1 AS x, 'a' AS s, 2 + 3 AS y", cat)))
    // One row: an aggregate sees it once, and a false WHERE removes it.
    assertEquals(Seq(1L), column("SELECT COUNT(*) AS c", cat, "c"))
    assertEquals(Seq(2L), column("SELECT SUM(2) AS s", cat, "s"))
    assertEquals(Nil, column("SELECT 1 AS x WHERE 1 = 0", cat, "x"))
    assertEquals(Nil, column("SELECT 1 AS x OFFSET 1", cat, "x"))
    // As union arms and as a CTE body.
    assertEquals(Seq(1, 2), column("SELECT 2 AS x UNION ALL SELECT 1 ORDER BY x", cat, "x"))
    assertEquals(Seq(3), column("WITH c AS (SELECT 3 AS v) SELECT v FROM c", cat, "v"))
    // No column name resolves, and a star has nothing to expand.
    val unknown = try { SqlEngine.execute("SELECT a", cat); null } catch { case e: IllegalArgumentException => e }
    assertNotNull(unknown)
    assertTrue(unknown.getMessage, unknown.getMessage.contains("Unknown column"))
    for (sql <- Seq("SELECT *", "SELECT *, 1 AS x")) {
      val star = try { SqlEngine.execute(sql, cat); null } catch { case e: IllegalArgumentException => e }
      assertNotNull(sql, star)
      assertTrue(star.getMessage, star.getMessage.contains("SELECT * needs a FROM clause"))
    }
    val tableStar = try { SqlEngine.execute("SELECT t.*", cat); null } catch { case e: IllegalArgumentException => e }
    assertNotNull(tableStar)
    assertTrue(tableStar.getMessage, tableStar.getMessage.contains("Unknown table in 't.*'"))
  }

  /** README listed CURRENT_DATE and CURRENT_TIMESTAMP, but JSqlParser parses
    * the keywords as a TimeKeyExpression the binder did not handle, so both
    * failed as an unsupported expression. They read one instant per statement,
    * in UTC. */
  @Test def currentDateAndTimestampReadOneInstantPerStatement(): Unit = {
    val schema = Schema(Vector(Field("v", DataType.IntType)))
    def batch(values: Seq[Int]): ColumnarBatch = {
      val b = new ColumnarBatch(schema, values.length)
      values.zipWithIndex.foreach { case (v, i) => b.column(0).setBoxed(i, java.lang.Integer.valueOf(v)) }
      b.setNumRows(values.length)
      b
    }
    // 4 partitions x 50 batches x 100 rows: reading the clock per row, or per
    // batch, would stamp them with many different values.
    val partitions = (0 until 4).map(p => (0 until 50).map(b => batch((0 until 100).map(i => p * 5000 + b * 100 + i))))
    val cat = catalogWith("m" -> new MaterializedView(schema, partitions))
    cat.register("tt", CsvReader.fromPath(tmpCsv("tt.csv",
      "d,ts\n2026-01-01,2026-01-01T05:30:21Z\n2999-01-01,2999-01-01T00:00:00Z\n").toString, CsvOptions()))

    val before = java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MICROS)
    val q = SqlEngine.execute("SELECT v, CURRENT_DATE AS d, CURRENT_TIMESTAMP AS ts FROM m", cat)
    assertEquals(Vector(DataType.IntType, DataType.DateType, DataType.TimestampType), q.schema.fields.map(_.dataType))
    val rows = collectAllRows(q)
    val after = java.time.Instant.now()
    assertEquals(20000, rows.size)
    val stamps = rows.map(_("ts")).distinct
    assertEquals(1, stamps.size)
    val ts = stamps.head.asInstanceOf[java.time.Instant]
    assertTrue(s"$ts is not between $before and $after", !ts.isBefore(before) && !ts.isAfter(after))
    // CURRENT_DATE is the same instant's date in UTC.
    assertEquals(Seq(java.time.LocalDate.ofInstant(ts, java.time.ZoneOffset.UTC)), rows.map(_("d")).distinct)

    // Every spelling JSqlParser has for the two keywords reads the same
    // instant, including `CURRENT_DATE ()`, which it parses as a call.
    val spelled = collectAllRows(SqlEngine.execute(
      "SELECT current_date AS a, CURRENT_DATE() AS b, CURRENT DATE AS c, CURRENT_DATE () AS e, " +
        "current_timestamp AS x, CURRENT_TIMESTAMP() AS y, CURRENT TIMESTAMP AS z, CURRENT_TIMESTAMP () AS w",
      cat)).head
    assertEquals(1, Seq(spelled("a"), spelled("b"), spelled("c"), spelled("e")).distinct.size)
    assertEquals(1, Seq(spelled("x"), spelled("y"), spelled("z"), spelled("w")).distinct.size)
    assertEquals(java.time.LocalDate.ofInstant(spelled("x").asInstanceOf[java.time.Instant], java.time.ZoneOffset.UTC),
      spelled("a"))
    // So does an inlined CTE body.
    assertEquals(Seq(true), column(
      "WITH c AS (SELECT CURRENT_TIMESTAMP AS ts) SELECT ts = CURRENT_TIMESTAMP AS same FROM c", cat, "same"))

    // Against stored dates and timestamps of the same type.
    assertEquals(Seq(java.time.LocalDate.parse("2026-01-01")), column("SELECT d FROM tt WHERE d < CURRENT_DATE", cat, "d"))
    assertEquals(Seq(java.time.Instant.parse("2999-01-01T00:00:00Z")),
      column("SELECT ts FROM tt WHERE ts > CURRENT_TIMESTAMP", cat, "ts"))
    val text = collectAllRows(SqlEngine.execute("SELECT CURRENT_DATE AS d, CAST(CURRENT_DATE AS STRING) AS s", cat)).head
    assertEquals(text("d").toString, text("s"))
    // There is no TIME type for CURRENT_TIME to return.
    assertRejected("SELECT CURRENT_TIME AS t FROM tt", cat, "CURRENT_TIME")
  }

  /** README listed TIMESTAMP among the CAST types, but CAST to TIMESTAMP threw
    * "not implemented", and so did every `TIMESTAMP '...'` literal, which
    * JSqlParser parses as that cast. */
  @Test def castToTimestampAndTimestampLiterals(): Unit = {
    val cat = new Catalog
    cat.register("tt", CsvReader.fromPath(tmpCsv("tt.csv",
      "d,ts\n2026-01-01,2026-01-01T05:30:21Z\n2999-01-01,2999-01-01T00:00:00Z\n").toString, CsvOptions()))
    def one(sql: String): Any = collectAllRows(SqlEngine.execute(sql, cat)).head("v")
    val at = java.time.Instant.parse("2026-01-01T05:30:21Z")
    // SQL's space before the time, ISO's T, a Z or an offset; no zone is UTC.
    assertEquals(at, one("SELECT TIMESTAMP '2026-01-01 05:30:21' AS v"))
    assertEquals(at, one("SELECT CAST('2026-01-01T05:30:21Z' AS TIMESTAMP) AS v"))
    assertEquals(at, one("SELECT CAST('2026-01-01T05:30:21' AS TIMESTAMP) AS v"))
    assertEquals(at, one("SELECT CAST('2026-01-01 07:30:21+02:00' AS TIMESTAMP) AS v"))
    assertEquals(at, one("SELECT {ts '2026-01-01 05:30:21'} AS v"))
    // A date alone is its midnight; a fraction keeps the microseconds a
    // TimestampVector holds.
    assertEquals(java.time.Instant.parse("2026-01-01T00:00:00Z"), one("SELECT CAST('2026-01-01' AS TIMESTAMP) AS v"))
    assertEquals(java.time.Instant.parse("2026-01-01T05:30:21.123456Z"),
      one("SELECT TIMESTAMP '2026-01-01 05:30:21.123456789' AS v"))
    // Between the two types: a timestamp's date in UTC, and a date's midnight.
    assertEquals(Seq(java.time.LocalDate.parse("2026-01-01"), java.time.LocalDate.parse("2999-01-01")),
      column("SELECT CAST(ts AS DATE) AS v FROM tt ORDER BY ts", cat, "v"))
    assertEquals(Seq(java.time.Instant.parse("2026-01-01T00:00:00Z"), java.time.Instant.parse("2999-01-01T00:00:00Z")),
      column("SELECT CAST(d AS TIMESTAMP) AS v FROM tt ORDER BY d", cat, "v"))
    assertEquals(java.time.LocalDate.parse("2026-01-01"),
      one("SELECT CAST(CAST('2026-01-01 23:59:59' AS TIMESTAMP) AS DATE) AS v"))
    assertEquals(true, one("SELECT CAST(CURRENT_TIMESTAMP AS DATE) = CURRENT_DATE AS v"))
    // A typed literal compares as a timestamp, within the day too.
    assertEquals(Seq(at), column("SELECT ts FROM tt WHERE ts < TIMESTAMP '2026-01-01 06:00:00'", cat, "ts"))
    // Mixing the two types takes a CAST that says which meaning is wanted.
    assertEquals(Seq(java.time.LocalDate.parse("2026-01-01")),
      column("SELECT d FROM tt WHERE CAST(d AS TIMESTAMP) < CURRENT_TIMESTAMP", cat, "d"))
    assertEquals(Seq(java.time.LocalDate.parse("2026-01-01")),
      column("SELECT d FROM tt WHERE CAST(d AS TIMESTAMP) = TIMESTAMP '2026-01-01 00:00:00'", cat, "d"))
    // A typed literal is read when the query is bound, so a bad one fails
    // before anything runs, naming the text.
    def bindError(sql: String): String =
      try { SqlEngine.execute(sql, cat); fail(s"$sql was accepted"); "" }
      catch { case e: IllegalArgumentException => e.getMessage }
    assertTrue(bindError("SELECT TIMESTAMP 'noon' AS v").contains("Cannot cast 'noon' to timestamp"))
    assertTrue(bindError("SELECT ts FROM tt WHERE 1 = 0 AND ts < CAST('noon' AS TIMESTAMP)")
      .contains("Cannot cast 'noon' to timestamp"))
    // DATE reads an ISO date and nothing more: where a time of day falls
    // depends on its zone, so that goes through TIMESTAMP.
    assertTrue(bindError("SELECT DATE '2026-1-5' AS v").contains("Cannot cast '2026-1-5' to date"))
    assertTrue(bindError("SELECT CAST('2026-01-01 23:59:59' AS DATE) AS v")
      .contains("cast it to TIMESTAMP first, then to DATE"))
  }

  /** A DATE or TIMESTAMP meets another type only as a string literal, read as
    * that type when the query is bound; anything else is an error naming the
    * CAST to write. A string beside a timestamp used to compare as text, so the
    * `T` of `2026-01-01T05:30:21Z` met the space of a SQL-style literal and
    * decided the order. */
  @Test def temporalComparisonsAreTypedOrRejected(): Unit = {
    val cat = new Catalog
    cat.register("tt", CsvReader.fromPath(tmpCsv("tt.csv",
      "d,ts,s\n2026-01-01,2026-01-01T05:30:21Z,first day\n2999-01-01,2999-01-01T00:00:00Z,last day\n").toString,
      CsvOptions()))
    val early = java.time.Instant.parse("2026-01-01T05:30:21Z")
    val late = java.time.Instant.parse("2999-01-01T00:00:00Z")
    // Within the day. These found no row, the late one, and no row.
    assertEquals(Seq(early), column("SELECT ts FROM tt WHERE ts < '2026-01-01 06:00:00'", cat, "ts"))
    assertEquals(Seq(late), column("SELECT ts FROM tt WHERE ts > '2026-01-01 06:00:00'", cat, "ts"))
    assertEquals(Seq(early),
      column("SELECT ts FROM tt WHERE ts BETWEEN '2026-01-01 00:00:00' AND '2026-01-01 06:00:00'", cat, "ts"))
    // A date alone is midnight beside a timestamp, as in a CAST.
    assertEquals(Seq(early), column("SELECT ts FROM tt WHERE ts < '2026-01-02'", cat, "ts"))
    // Every place a pair of operands is unified: a CASE switch and an IN list.
    assertEquals(Seq("first", "other"),
      column("SELECT CASE d WHEN '2026-01-01' THEN 'first' ELSE 'other' END AS c FROM tt ORDER BY d", cat, "c"))
    assertEquals(Seq(early), column("SELECT ts FROM tt WHERE ts IN ('2026-01-01 05:30:21', '2026-06-01')", cat, "ts"))
    assertEquals(Seq(java.time.LocalDate.parse("2026-01-01")),
      column("SELECT d FROM tt WHERE d IN ('2026-01-01', '2026-06-01')", cat, "d"))
    assertEquals(Seq(java.time.LocalDate.parse("2026-01-01")), column("SELECT d FROM tt WHERE d = '2026-01-01'", cat, "d"))

    def bindError(sql: String): String =
      try { SqlEngine.execute(sql, cat); fail(s"$sql was accepted"); "" }
      catch { case e: IllegalArgumentException => e.getMessage }
    // A literal that is not one is an error at bind time, rows or no rows.
    // These matched nothing, or compared as text.
    assertTrue(bindError("SELECT ts FROM tt WHERE ts < 'noon'").contains("Cannot cast 'noon' to timestamp"))
    assertTrue(bindError("SELECT d FROM tt WHERE 1 = 0 AND d = '2026-1-5'").contains("Cannot cast '2026-1-5' to date"))
    assertTrue(bindError("SELECT d FROM tt WHERE d = '2026-01-01 00:00:00'").contains("Cannot cast '2026-01-01 00:00:00' to date"))
    // A string that is not a literal needs a CAST to say which comparison it means.
    for (sql <- Seq("SELECT d FROM tt WHERE d = s", "SELECT d FROM tt WHERE s < d", "SELECT d FROM tt WHERE d IN (s)"))
      assertTrue(sql, bindError(sql).contains("Cannot compare DATE with STRING; only a string literal"))
    // So does a DATE beside a TIMESTAMP: a midnight, or a date in UTC.
    for (sql <- Seq("SELECT d FROM tt WHERE d = ts", "SELECT d FROM tt WHERE d < CURRENT_TIMESTAMP",
                    "SELECT d FROM tt WHERE d IN (TIMESTAMP '2026-01-01 00:00:00')",
                    "SELECT ts FROM tt WHERE ts BETWEEN DATE '2026-01-01' AND DATE '2026-01-02'"))
      assertTrue(sql, bindError(sql).contains("CAST one side: a DATE as a TIMESTAMP is its midnight"))
    // And a number is neither, in a comparison or a CAST.
    assertTrue(bindError("SELECT d FROM tt WHERE d = 20260101").contains("Cannot compare DATE with INT"))
    assertTrue(bindError("SELECT CAST(1 AS DATE) AS v").contains("Cannot cast INT to DATE"))
    assertTrue(bindError("SELECT CAST(ts AS BIGINT) AS v FROM tt").contains("Cannot cast TIMESTAMP to LONG"))
    // There is no interval type for arithmetic to produce.
    assertTrue(bindError("SELECT d + 1 AS v FROM tt").contains("Arithmetic on DATE is not supported"))
    assertTrue(bindError("SELECT ts - ts AS v FROM tt").contains("Arithmetic on TIMESTAMP is not supported"))
    assertTrue(bindError("SELECT -d AS v FROM tt").contains("Arithmetic on DATE is not supported"))
  }

  /** The rule a date follows holds for every type: a string literal beside a
    * number or a boolean is read as that type when the query is bound, and a
    * string expression beside one is an error naming the CAST to write. Both
    * used to compare as text, so `9` met `'10'` as `'9'` and sorted after it. */
  @Test def numberAndBooleanComparisonsAreTypedOrRejected(): Unit = {
    val cat = new Catalog
    cat.register("tn", CsvReader.fromPath(tmpCsv("tn.csv",
      "i,l,d,b,s\n9,9000000000,1.0,true,9\n10,10000000000,2.5,false,x10\n").toString, CsvOptions()))
    def col(sql: String): Seq[Any] = column(sql, cat, "v")
    // Each of these found no row as text.
    assertEquals(Seq(9), col("SELECT i AS v FROM tn WHERE i < '10'"))
    assertEquals(Seq(9), col("SELECT i AS v FROM tn WHERE '10' > i"))
    assertEquals(Seq(9000000000L), col("SELECT l AS v FROM tn WHERE l < '10000000000'"))
    assertEquals(Seq(1.0), col("SELECT d AS v FROM tn WHERE d = '1'"))
    assertEquals(Seq(true), col("SELECT b AS v FROM tn WHERE b = 'TRUE'"))
    assertEquals(Seq(false), col("SELECT b AS v FROM tn GROUP BY b HAVING SUM(i) > '9'"))
    // These found the 10 alone, both rows, and no 'one'.
    assertEquals(Seq(9, 10), col("SELECT i AS v FROM tn WHERE i BETWEEN '1' AND '10' ORDER BY i"))
    assertEquals(Seq(true), col("SELECT b AS v FROM tn WHERE b <> 'False'"))
    assertEquals(Seq("one", "other"),
      col("SELECT CASE d WHEN '1' THEN 'one' ELSE 'other' END AS v FROM tn ORDER BY d"))
    // An IN list takes the widest type among its operands. It cast its items
    // to the left side's type instead, so 9.5 and 2^32 + 9 both matched 9.
    assertEquals(Seq(), col("SELECT i AS v FROM tn WHERE i IN (9.5)"))
    assertEquals(Seq(), col("SELECT i AS v FROM tn WHERE i IN (4294967305)"))
    assertEquals(Seq(10), col("SELECT i AS v FROM tn WHERE i IN (9.5, '10')"))
    // Arithmetic reads the literal the same way; this failed mid-drain.
    assertEquals(Seq(10, 11), col("SELECT i + '1' AS v FROM tn ORDER BY i"))
    // The CAST the errors below name compares text on purpose.
    assertEquals(Seq(9), col("SELECT i AS v FROM tn WHERE CAST(i AS STRING) = s"))

    def bindError(sql: String): String =
      try { SqlEngine.execute(sql, cat); fail(s"$sql was accepted"); "" }
      catch { case e: IllegalArgumentException => e.getMessage }
    // A literal that is no such value fails at bind time, rows or no rows, and
    // an INT reads an integer only.
    assertTrue(bindError("SELECT i FROM tn WHERE i < 'ten'").contains("Cannot cast 'ten' to int"))
    assertTrue(bindError("SELECT i FROM tn WHERE 1 = 0 AND d = 'x'").contains("Cannot cast 'x' to double"))
    assertTrue(bindError("SELECT i FROM tn WHERE i = '9.5'").contains("Cannot cast '9.5' to int"))
    assertTrue(bindError("SELECT i FROM tn WHERE i IN ('9', 'ten')").contains("Cannot cast 'ten' to int"))
    assertTrue(bindError("SELECT b FROM tn WHERE b = 'yes'").contains("Cannot cast 'yes' to boolean"))
    // A string column needs a CAST to say whether numbers or text are meant,
    // in every place operands meet.
    for (sql <- Seq("SELECT s FROM tn WHERE s = 9", "SELECT s FROM tn WHERE 9 < s",
                    "SELECT s FROM tn WHERE s IN (9, 10)", "SELECT i FROM tn WHERE i IN (s)",
                    "SELECT s FROM tn WHERE s BETWEEN 1 AND 10",
                    "SELECT CASE s WHEN 9 THEN 'nine' END AS c FROM tn",
                    "SELECT x.i FROM tn x JOIN tn y ON x.i = y.s"))
      assertTrue(sql, bindError(sql).contains("Cannot compare INT with STRING; only a string literal is read as an INT"))
    assertTrue(bindError("SELECT b FROM tn WHERE b = s")
      .contains("Cannot compare BOOLEAN with STRING; only a string literal is read as a BOOLEAN"))
    // A boolean is no number, until a CAST says it is 1 or 0. These found no row.
    assertTrue(bindError("SELECT b FROM tn WHERE b = 1")
      .contains("Cannot compare BOOLEAN with INT; CAST the BOOLEAN to INT for 1 and 0"))
    assertTrue(bindError("SELECT i FROM tn WHERE i IN (TRUE)")
      .contains("Cannot compare INT with BOOLEAN; CAST the BOOLEAN to INT for 1 and 0"))
    assertEquals(Seq(true), col("SELECT b AS v FROM tn WHERE CAST(b AS INT) = 1"))
    // Arithmetic is on numbers; each of these failed mid-drain.
    for (sql <- Seq("SELECT s + 1 AS v FROM tn", "SELECT '1' + '2' AS v", "SELECT -s AS v FROM tn"))
      assertTrue(sql, bindError(sql).contains("Arithmetic on STRING is not supported; CAST it to a number"))
    for (sql <- Seq("SELECT b + 1 AS v FROM tn", "SELECT -b AS v FROM tn"))
      assertTrue(sql, bindError(sql).contains("Arithmetic on BOOLEAN is not supported"))
  }

  /** CAST reads text as a number or a boolean the way a comparison reads a
    * literal: a string literal when the query is bound, and a string column
    * with a clean error naming the text, where it threw NumberFormatException
    * mid-drain and read any text but `true` as false. */
  @Test def castReadsNumbersAndBooleansStrictly(): Unit = {
    val cat = new Catalog
    cat.register("tn", CsvReader.fromPath(tmpCsv("tn.csv", "s\n9\nx10\n").toString, CsvOptions()))
    def one(sql: String): Any = collectAllRows(SqlEngine.execute(sql, cat)).head("v")
    assertEquals(9, one("SELECT CAST('9' AS INT) AS v"))
    assertEquals(true, one("SELECT CAST('TRUE' AS BOOLEAN) AS v"))
    assertEquals(false, one("SELECT CAST('false' AS BOOLEAN) AS v"))

    def bindError(sql: String): String =
      try { SqlEngine.execute(sql, cat); fail(s"$sql was accepted"); "" }
      catch { case e: IllegalArgumentException => e.getMessage }
    assertTrue(bindError("SELECT s FROM tn WHERE 1 = 0 AND CAST('ten' AS INT) > 0").contains("Cannot cast 'ten' to int"))
    assertTrue(bindError("SELECT CAST('yes' AS BOOLEAN) AS v").contains("Cannot cast 'yes' to boolean"))

    // Text in a column is read as it arrives, so its error comes while the
    // result drains, as an IllegalArgumentException naming the text.
    def drainError(sql: String): IllegalArgumentException =
      try { collectAllRows(SqlEngine.execute(sql, cat)); fail(s"$sql drained"); null }
      catch { case e: IllegalArgumentException => e }
    for ((sql, text) <- Seq(
           "SELECT CAST(s AS INT) AS v FROM tn" -> "Cannot cast 'x10' to int",
           "SELECT CAST(s AS BIGINT) AS v FROM tn" -> "Cannot cast 'x10' to long",
           "SELECT CAST(s AS DOUBLE) AS v FROM tn" -> "Cannot cast 'x10' to double",
           "SELECT CAST(s AS BOOLEAN) AS v FROM tn" -> "Cannot cast '9' to boolean")) {
      val e = drainError(sql)
      assertEquals(sql, classOf[IllegalArgumentException], e.getClass)
      assertTrue(sql, e.getMessage.contains(text))
    }
  }

  @Test def groupingSetsRejectedWithoutLeakingAnInternalName(): Unit = {
    // Used to fail binding with "Unknown column 'g'. Available: [_agg0]".
    val cat = clauseCatalog()
    val sql = "SELECT g, SUM(a) FROM tg GROUP BY GROUPING SETS ((g), ())"
    assertRejected(sql, cat, "GROUPING SETS")
    val ex = try { SqlEngine.execute(sql, cat); null } catch { case e: IllegalArgumentException => e }
    assertFalse(ex.getMessage, ex.getMessage.contains("_agg"))
  }

  @Test def otherDroppedClausesRejected(): Unit = {
    val cat = clauseCatalog()
    val cases = Seq(
      // All four rows, as if the clause were absent.
      ("SELECT a, ROW_NUMBER() OVER (ORDER BY a) AS n FROM t QUALIFY n = 1", "QUALIFY"),
      // Plain DISTINCT, four rows instead of one per g.
      ("SELECT DISTINCT ON (g) a FROM tg", "DISTINCT ON"),
      // A plain LAG: (NULL)(Ab)(NULL)(xy) instead of skipping the NULL.
      ("SELECT id, LAG(s) IGNORE NULLS OVER (ORDER BY id) AS l FROM ts", "IGNORE NULLS"),
      // No rollup row.
      ("SELECT g, SUM(a) FROM tg GROUP BY g WITH ROLLUP", "WITH ROLLUP"),
      // Returned the rows and created no table.
      ("SELECT a INTO newtab FROM t", "SELECT ... INTO"),
      // The window specification was dropped, so the numbering followed scan order.
      ("SELECT a, ROW_NUMBER() OVER w AS n FROM t WINDOW w AS (ORDER BY a DESC)", "WINDOW <name> AS"),
      // NOTNULL ran as IS NULL: (2), not (1)(3)(4).
      ("SELECT id FROM ts WHERE s NOTNULL", "NOTNULL"),
      // RLIKE ran as LIKE, matching 'A.b' literally.
      ("SELECT id FROM ts WHERE s RLIKE 'A.b'", "RLIKE"),
      // ORDER BY and LIMIT after the parentheses were both dropped.
      ("(SELECT a FROM t) ORDER BY a DESC LIMIT 1", "after a parenthesized query"),
      // The pivot, the column exclusion and the hierarchy were all dropped.
      ("SELECT * FROM tg PIVOT (SUM(a) FOR g IN ('x', 'y'))", "PIVOT"),
      ("SELECT * EXCEPT (id) FROM ts", "* EXCEPT"),
      ("SELECT a FROM t START WITH a = 1 CONNECT BY PRIOR a = a", "CONNECT BY"),
      // UNIQUE was dropped: 4, not 3.
      ("SELECT COUNT(UNIQUE a) FROM t", "COUNT(UNIQUE ...)"),
      // Ran as a running SUM over the WITHIN GROUP order: (1)(3)(5)(8).
      ("SELECT SUM(a) WITHIN GROUP (ORDER BY a) FROM t", "WITHIN GROUP"),
      // The argument and the second argument were ignored.
      ("SELECT ROW_NUMBER(a) OVER (ORDER BY a) FROM t", "ROW_NUMBER with an argument"),
      ("SELECT SUM(a, 2) OVER () FROM t", "SUM with more than one argument"),
      // The array type and the subscript were dropped.
      ("SELECT CAST(a AS INT[]) FROM t", "array type"),
      ("SELECT ts.s[1] FROM ts", "array subscript"),
      // The schema was dropped and the name resolved to t.
      ("SELECT a FROM other.t", "qualified table name"))
    cases.foreach { case (sql, clause) => assertRejected(sql, cat, clause) }
  }

  // ---------------------------------------------------------------------------
  // BINARY compares by content and DECIMAL by value
  //
  // `Ops.eq` / `Ops.cmp` dispatched on the boxed value's class. A byte array is
  // neither a Number nor Comparable, so `=` was reference equality and ORDER BY
  // compared identity-hash strings. A BigDecimal is a Number, so both went
  // through `doubleValue` and lost every digit past double's 53-bit mantissa.
  // The hash side disagreed with both, in opposite directions: GROUP BY
  // collapsed byte arrays `=` called different, and split 1.0 from 1.00, which
  // `=` called equal. The comment on each assertion records the old answer.
  // ---------------------------------------------------------------------------

  private def bytes(xs: Int*): Array[Byte] = xs.map(_.toByte).toArray
  private def dec(s: String): java.math.BigDecimal = new java.math.BigDecimal(s)

  /** A byte array as hex text, so a cell that holds one compares by content. */
  private def hex(v: Any): Any = v match {
    case a: Array[Byte] => a.map(b => f"${b & 0xff}%02x").mkString
    case other => other
  }

  /** An in-memory view with one inner Seq of rows per partition. */
  private def memView(schema: Schema, partitions: Seq[Seq[Array[Any]]]): MaterializedView =
    new MaterializedView(schema, partitions.map { rows =>
      val b = new ColumnarBatch(schema, math.max(1, rows.length))
      rows.zipWithIndex.foreach { case (row, r) =>
        row.zipWithIndex.foreach { case (v, c) =>
          if (v == null) b.column(c).setNull(r) else b.column(c).setBoxed(r, v)
        }
      }
      b.setNumRows(rows.length)
      IndexedSeq(b)
    }.toIndexedSeq)

  /** `tb` holds equal bytes in `b` and `b2` as distinct arrays, so reference
    * equality and identity-hash order both show. `tu` holds bytes whose signed
    * and unsigned orders differ, the empty array, and a prefix of a longer
    * array; `tp` four values one per partition, so MIN and MAX meet them in
    * merge; `tg` two columns for GREATEST and LEAST. */
  private def binaryCatalog(): Catalog = {
    val c = new Catalog
    val tb = Schema(Vector(Field("id", DataType.IntType), Field("b", DataType.BinaryType),
      Field("b2", DataType.BinaryType)))
    c.register("tb", memView(tb, Seq(Seq(
      Array[Any](1, bytes(3, 3), bytes(3, 3)),
      Array[Any](2, bytes(1, 1), bytes(1, 1)),
      Array[Any](3, bytes(2, 2), bytes(2, 2)),
      Array[Any](4, bytes(1, 1), bytes(1, 1))))))
    val tu = Schema(Vector(Field("id", DataType.IntType), Field("b", DataType.BinaryType)))
    c.register("tu", memView(tu, Seq(Seq(
      Array[Any](1, bytes(0xff)), Array[Any](2, bytes(0x7f)), Array[Any](3, bytes(0x80)),
      Array[Any](4, bytes()), Array[Any](5, bytes(0x00)), Array[Any](6, bytes(0x7f, 0x00))))))
    c.register("tp", memView(tu,
      Seq(bytes(2, 2), bytes(3, 3), bytes(1, 1), bytes(0x80)).zipWithIndex.map { case (v, i) =>
        Seq(Array[Any](i, v))
      }))
    c.register("tg", memView(tb, Seq(Seq(
      Array[Any](1, bytes(0x80), bytes(0x7f)), Array[Any](2, bytes(0x00), bytes(0xff))))))
    c
  }

  @Test def binaryEqualityComparesContent(): Unit = {
    val cat = binaryCatalog()
    def ids(sql: String): Seq[Any] = column(sql, cat, "id")
    // Each of these found no row, or every row.
    assertEquals(Seq(1, 2, 3, 4), ids("SELECT id FROM tb WHERE b = b2 ORDER BY id"))
    assertEquals(Seq(), ids("SELECT id FROM tb WHERE b <> b2"))
    assertEquals(Seq(1, 2, 3, 4), ids("SELECT id FROM tb WHERE b IN (b2) ORDER BY id"))
    assertEquals(Seq(1, 2, 3, 4), ids("SELECT id FROM tb WHERE b BETWEEN b2 AND b2 ORDER BY id"))
    // NULLIF returned b on every row.
    assertEquals(Seq(null, null, null, null), column("SELECT NULLIF(b, b2) AS v FROM tb", cat, "v"))
    // The same join matched six pairs as a hash key and none as a residual
    // predicate.
    def count(sql: String): Any = column(sql, cat, "n").head
    assertEquals(6L, count("SELECT COUNT(*) AS n FROM tb x JOIN tb y ON x.b = y.b2"))
    assertEquals(6L, count("SELECT COUNT(*) AS n FROM tb x JOIN tb y ON x.b <= y.b2 AND x.b >= y.b2"))
  }

  @Test def binaryOrdersByUnsignedBytes(): Unit = {
    val cat = binaryCatalog()
    def hexes(sql: String, name: String): Seq[Any] = column(sql, cat, name).map(hex)
    // Identity-hash order: 03 03 first one run, 02 02 the next.
    assertEquals(Seq("0101", "0101", "0202", "0303"), hexes("SELECT b FROM tb ORDER BY b", "b"))
    assertEquals(Seq("0303", "0202", "0101", "0101"), hexes("SELECT b FROM tb ORDER BY b DESC", "b"))
    // A byte is unsigned, so 80 follows 7f; a prefix sorts before the longer
    // array, and nothing sorts before the empty one.
    assertEquals(Seq("", "00", "7f", "7f00", "80", "ff"), hexes("SELECT b FROM tu ORDER BY b", "b"))
    // MIN and MAX followed row order, and partition order where each value
    // arrived through merge: (01 01, 01 01), (80, 7f) and (03 03, 02 02).
    def extrema(table: String): (Any, Any) = {
      val row = collectAllRows(SqlEngine.execute(s"SELECT MIN(b) AS lo, MAX(b) AS hi FROM $table", cat)).head
      (hex(row("lo")), hex(row("hi")))
    }
    assertEquals(("0101", "0303"), extrema("tb"))
    assertEquals(("", "ff"), extrema("tu"))
    assertEquals(("0101", "80"), extrema("tp"))
    assertEquals(Seq("80", "ff"), hexes("SELECT GREATEST(b, b2) AS v FROM tg ORDER BY id", "v"))
    assertEquals(Seq("7f", "00"), hexes("SELECT LEAST(b, b2) AS v FROM tg ORDER BY id", "v"))
    // The rows RANK ties are the ones the sort ties: (1,1) (2,3) (3,2) (4,4).
    val ranks = collectAllRows(SqlEngine.execute("SELECT id, RANK() OVER (ORDER BY b) AS r FROM tb", cat))
      .map(r => r("id") -> r("r")).toMap
    assertEquals(Map(2 -> 1L, 4 -> 1L, 3 -> 3L, 1 -> 4L), ranks)
  }

  /** `td` holds two decimals one apart, past double's 53-bit mantissa, and
    * `tk` three such values ascending (`tkr` descending), in one partition and
    * one per partition (`tkp`, `tkpr`). `ts` holds one value at four scales
    * and 2.50 in a DECIMAL(10,3) column, `ts2` 1.00 and 2.5, and `ti` a
    * DECIMAL beside an INT and a DOUBLE. */
  private def decimalCatalog(): Catalog = {
    val c = new Catalog
    val big = DataType.DecimalType(38, 0)
    c.register("td", memView(Schema(Vector(Field("a", big), Field("b", big))),
      Seq(Seq(Array[Any](dec("10000000000000000001"), dec("10000000000000000002"))))))
    val ks = Seq("10000000000000000001", "10000000000000000002", "10000000000000000003").map(dec)
    val k = Schema(Vector(Field("k", big)))
    c.register("tk", memView(k, Seq(ks.map(v => Array[Any](v)))))
    c.register("tkr", memView(k, Seq(ks.reverse.map(v => Array[Any](v)))))
    c.register("tkp", memView(k, ks.map(v => Seq(Array[Any](v)))))
    c.register("tkpr", memView(k, ks.reverse.map(v => Seq(Array[Any](v)))))
    val scaled = DataType.DecimalType(10, 3)
    val ts = Schema(Vector(Field("id", DataType.IntType), Field("k", scaled)))
    c.register("ts", memView(ts, Seq(Seq(
      Array[Any](1, dec("1.0")), Array[Any](2, dec("1.00")), Array[Any](3, dec("1.000")),
      Array[Any](4, dec("1")), Array[Any](5, dec("2.50"))))))
    c.register("ts2", memView(ts, Seq(Seq(Array[Any](10, dec("1.00")), Array[Any](11, dec("2.5"))))))
    val ti = Schema(Vector(Field("id", DataType.IntType), Field("k", scaled),
      Field("i", DataType.IntType), Field("d", DataType.DoubleType)))
    c.register("ti", memView(ti, Seq(Seq(
      Array[Any](1, dec("1.00"), 1, 1.0), Array[Any](2, dec("2.50"), 3, 2.5),
      Array[Any](3, dec("0.10"), 0, 0.1)))))
    c.register("tnan", memView(ti, Seq(Seq(Array[Any](1, dec("1.00"), 1, Double.NaN)))))
    c
  }

  /** Decimals equal by value, whatever their scale. */
  private def assertSameDecimals(label: String, expected: Seq[String], actual: Seq[Any]): Unit = {
    assertEquals(label, expected.length, actual.length)
    expected.zip(actual).foreach { case (e, a) =>
      assertTrue(s"$label: expected $e, got $a", dec(e).compareTo(a.asInstanceOf[java.math.BigDecimal]) == 0)
    }
  }

  @Test def decimalComparesByValueAtFullPrecision(): Unit = {
    val cat = decimalCatalog()
    // A match, and no match: both sides were 1.0E19 as doubles.
    assertEquals(Seq(), column("SELECT a FROM td WHERE a = b", cat, "a"))
    assertEquals(Seq(dec("10000000000000000001")), column("SELECT a FROM td WHERE a < b", cat, "a"))
    assertEquals(Seq(dec("10000000000000000001")), column("SELECT a FROM td WHERE a IN (b, a)", cat, "a"))
    assertEquals(Seq(), column("SELECT a FROM td WHERE a IN (b)", cat, "a"))
    assertEquals(Seq(dec("10000000000000000001")), column("SELECT NULLIF(a, b) AS v FROM td", cat, "v"))
    assertEquals(Seq(dec("10000000000000000002")), column("SELECT GREATEST(a, b) AS v FROM td", cat, "v"))
    // (001, 001) ascending and (003, 003) descending, in one partition and
    // across three: the first value seen won every comparison.
    for (t <- Seq("tk", "tkr", "tkp", "tkpr")) {
      val row = collectAllRows(SqlEngine.execute(s"SELECT MIN(k) AS lo, MAX(k) AS hi FROM $t", cat)).head
      assertEquals(t, (dec("10000000000000000001"), dec("10000000000000000003")), (row("lo"), row("hi")))
    }
    // Every row tied: input order, and one rank for all three.
    assertEquals(Seq("10000000000000000001", "10000000000000000002", "10000000000000000003").map(dec),
      column("SELECT k FROM tkr ORDER BY k", cat, "k"))
    assertEquals(Seq(1L, 2L, 3L), column("SELECT RANK() OVER (ORDER BY k) AS r FROM tkr ORDER BY k", cat, "r"))
    // Scale is not part of the value: 1.0, 1.00, 1.000 and 1 are peers.
    assertEquals(Seq(1L, 1L, 1L, 1L, 5L), column("SELECT RANK() OVER (ORDER BY k) AS r FROM ts ORDER BY id", cat, "r"))
  }

  /** Numbers meet a DECIMAL by widening to it, as they meet any wider number:
    * an integer exactly, and a FLOAT or DOUBLE as the decimal it prints as.
    * Each of these threw "CAST to decimal(10,3) not implemented" mid-drain. */
  @Test def decimalMeetsOtherNumbersByWidening(): Unit = {
    val cat = decimalCatalog()
    def ids(sql: String): Seq[Any] = column(sql, cat, "id")
    assertEquals(Seq(1), ids("SELECT id FROM ti WHERE k = 1"))
    assertEquals(Seq(1), ids("SELECT id FROM ti WHERE k = i"))
    assertEquals(Seq(2), ids("SELECT id FROM ti WHERE k = 2.5"))
    assertEquals(Seq(3), ids("SELECT id FROM ti WHERE k = 0.1"))
    assertEquals(Seq(1, 2, 3), ids("SELECT id FROM ti WHERE k = d ORDER BY id"))
    assertEquals(Seq(1, 2), ids("SELECT id FROM ti WHERE k IN (1, 2.5) ORDER BY id"))
    assertEquals(Seq(1, 2), ids("SELECT id FROM ti WHERE k BETWEEN 0 AND i ORDER BY id"))
    assertEquals(Seq(2), ids("SELECT id FROM ti WHERE CASE k WHEN 2.5 THEN TRUE ELSE FALSE END"))
    assertSameDecimals("GREATEST", Seq("1", "3", "0.1"),
      column("SELECT GREATEST(k, i) AS v FROM ti ORDER BY id", cat, "v"))
    // A BIGINT widens exactly, where a double would have rounded.
    assertEquals(Seq(dec("10000000000000000001")),
      column("SELECT a FROM td WHERE a > 9223372036854775807", cat, "a"))

    // NaN has no decimal value: an error naming it, not a guess at an order.
    val drained = try { collectAllRows(SqlEngine.execute("SELECT id FROM tnan WHERE k = d", cat)); null }
      catch { case e: IllegalArgumentException => e }
    assertNotNull("a NaN met a decimal without an error", drained)
    assertTrue(drained.getMessage, drained.getMessage.contains("Cannot cast NaN to decimal(10,3)"))
  }

  /** GROUP BY, DISTINCT, UNION, COUNT(DISTINCT), PARTITION BY and an equi-join
    * key decide equality the way `=` does. A decimal key comes back at its
    * column's declared scale, and so do MIN and MAX, so neither depends on
    * which row arrived first. */
  @Test def groupingAgreesWithEqualityForBinaryAndDecimal(): Unit = {
    val cat = decimalCatalog()
    // Five groups, one per scale.
    val groups = collectAllRows(SqlEngine.execute("SELECT k, COUNT(*) AS n FROM ts GROUP BY k ORDER BY k", cat))
    assertEquals(Seq((dec("1.000"), 4L), (dec("2.500"), 1L)), groups.map(r => (r("k"), r("n"))))
    // 5, five rows, and six rows.
    assertEquals(Seq(2L), column("SELECT COUNT(DISTINCT k) AS n FROM ts", cat, "n"))
    assertEquals(Seq(dec("1.000"), dec("2.500")), column("SELECT DISTINCT k FROM ts ORDER BY k", cat, "k"))
    assertEquals(Seq(dec("1.000"), dec("2.500")),
      column("SELECT k FROM ts UNION SELECT k FROM ts2", cat, "k")
        .sortWith((a, b) => a.asInstanceOf[java.math.BigDecimal].compareTo(b.asInstanceOf[java.math.BigDecimal]) < 0))
    // Each row's window partition held only that row.
    assertEquals(Seq(4L, 4L, 4L, 4L, 1L),
      column("SELECT id, COUNT(*) OVER (PARTITION BY k) AS n FROM ts ORDER BY id", cat, "n"))
    // The hash key matched 1.00 alone, and the residual predicate every row.
    assertEquals(Seq(1, 2, 3, 4, 5), column("SELECT x.id FROM ts x JOIN ts2 y ON x.k = y.k ORDER BY x.id", cat, "id"))
    assertEquals(Seq(1, 2, 3, 4, 5),
      column("SELECT x.id FROM ts x JOIN ts2 y ON x.k <= y.k AND x.k >= y.k ORDER BY x.id", cat, "id"))
    val minMax = collectAllRows(SqlEngine.execute("SELECT MIN(k) AS lo, MAX(k) AS hi FROM ts", cat)).head
    assertEquals((dec("1.000"), dec("2.500")), (minMax("lo"), minMax("hi")))
    assertEquals(Seq(dec("1.000")), column("SELECT MIN(DISTINCT k) AS v FROM ts", cat, "v"))

    val bcat = binaryCatalog()
    // COUNT(DISTINCT) counted array objects: 4.
    assertEquals(Seq(3L), column("SELECT COUNT(DISTINCT b) AS n FROM tb", bcat, "n"))
    val bgroups = collectAllRows(SqlEngine.execute("SELECT b, COUNT(*) AS n FROM tb GROUP BY b", bcat))
    assertEquals(Map("0101" -> 2L, "0202" -> 1L, "0303" -> 1L), bgroups.map(r => hex(r("b")) -> r("n")).toMap)
    assertEquals(Seq("0101", "0202", "0303"), column("SELECT DISTINCT b FROM tb ORDER BY b", bcat, "b").map(hex))
    assertEquals(Seq(2L, 2L), column("SELECT id, COUNT(*) OVER (PARTITION BY b) AS n FROM tb WHERE id IN (2, 4)", bcat, "n"))
  }

  /** ABS of a decimal is the decimal without its sign, exactly and at the
    * value's own scale. It computed in DOUBLE: each value lost the digits past
    * double's precision and read back as a Double under a DECIMAL type, and MAX
    * over it came back NULL, because MIN / MAX picks its accumulator slot from
    * the type and the vector filled the other one. The plan 04 corpus found it
    * (seed 98 of `expr_parity_fuzz_test`). */
  @Test def absOfADecimalIsExact(): Unit = {
    val cat = new Catalog
    val schema = Schema(Vector(Field("id", DataType.IntType), Field("k", DataType.DecimalType(38, 18))))
    cat.register("tn", memView(schema, Seq(Seq(
      Array[Any](1, dec("-12345678901234567890.123456789012345678")), Array[Any](2, dec("-2.50")),
      Array[Any](3, dec("1.000000000000000001")), Array[Any](4, null)))))
    // 1.2345678901234567E19, 2.5, 1.0 and NULL, as Doubles.
    assertEquals(Seq(dec("12345678901234567890.123456789012345678"), dec("2.50"), dec("1.000000000000000001"), null),
      column("SELECT ABS(k) AS v FROM tn ORDER BY id", cat, "v"))
    // NULL and NULL.
    val extrema = collectAllRows(SqlEngine.execute("SELECT MIN(ABS(k)) AS lo, MAX(ABS(k)) AS hi FROM tn", cat)).head
    assertSameDecimals("MIN / MAX of ABS", Seq("1.000000000000000001", "12345678901234567890.123456789012345678"),
      Seq(extrema("lo"), extrema("hi")))
    // Missed 3: its ABS was 1.0, which is not more than 1.
    assertEquals(Seq(1, 2, 3), column("SELECT id FROM tn WHERE ABS(k) > 1 ORDER BY id", cat, "id"))
  }

  /** `tm` holds DECIMAL(3,2) values whose doubles do not add up exactly (0.10
    * and 0.20), and whose sum outgrows three digits (9.99 twice), in two
    * partitions, so partial sums merge; `big` holds two decimals one past
    * double's 53 bits, and `ta` a DECIMAL(5,2) and a DECIMAL(10,4) beside an
    * INT, a BIGINT and a DOUBLE. */
  private def decimalArithCatalog(): Catalog = {
    val c = new Catalog
    val tm = Schema(Vector(Field("id", DataType.IntType), Field("g", DataType.IntType),
      Field("k", DataType.DecimalType(3, 2)), Field("b", DataType.DecimalType(38, 0))))
    c.register("tm", memView(tm, Seq(
      Seq(Array[Any](1, 1, dec("0.10"), dec("10000000000000000001")), Array[Any](2, 1, dec("0.20"), null),
        Array[Any](3, 2, dec("9.99"), dec("10000000000000000001"))),
      Seq(Array[Any](4, 2, dec("9.99"), dec("1")), Array[Any](5, 3, null, null)))))
    val ta = Schema(Vector(Field("id", DataType.IntType), Field("a", DataType.DecimalType(5, 2)),
      Field("c", DataType.DecimalType(10, 4)), Field("i", DataType.IntType), Field("l", DataType.LongType),
      Field("d", DataType.DoubleType)))
    c.register("ta", memView(ta, Seq(Seq(
      Array[Any](1, dec("1.25"), dec("0.0001"), 3, 10000000000L, 0.5),
      Array[Any](2, dec("-2.50"), dec("3.0000"), 0, null, 1.5),
      Array[Any](3, null, dec("0.3333"), 7, 1L, null)))))
    c
  }

  /** The declared type of `sql`'s only column, and its values in order. */
  private def typedColumn(sql: String, cat: Catalog): (DataType, Seq[Any]) = {
    val q = SqlEngine.execute(sql, cat)
    val t = q.schema.fields.last.dataType
    (t, collectAllRows(q).map(_(q.schema.fields.last.name)))
  }

  /** SUM over a DECIMAL adds exactly and is a DECIMAL(38,s); AVG divides the
    * exact sum and is a DECIMAL with four more fractional digits. SUM added in
    * DOUBLE and kept its input's DECIMAL(p,s): 0.30000000000000004 for 0.10 +
    * 0.20, 19.98 in a DECIMAL(3,2) that parquet would not write, and
    * 20000000000000000000 for two 10000000000000000001s. AVG was a DOUBLE. */
  @Test def decimalSumAndAvgAreExact(): Unit = {
    val cat = decimalArithCatalog()
    assertEquals((DataType.DecimalType(38, 2), Seq(dec("0.30"), dec("19.98"), null)),
      typedColumn("SELECT g, SUM(k) AS s FROM tm GROUP BY g ORDER BY g", cat))
    assertEquals((DataType.DecimalType(7, 6), Seq(dec("0.150000"), dec("9.990000"), null)),
      typedColumn("SELECT g, AVG(k) AS v FROM tm GROUP BY g ORDER BY g", cat))
    assertEquals((DataType.DecimalType(38, 0), Seq(dec("20000000000000000003"))),
      typedColumn("SELECT SUM(b) AS s FROM tm", cat))
    // 20000000000000000003 / 3, rounded half up at a DECIMAL(38,4)'s scale.
    assertEquals((DataType.DecimalType(38, 4), Seq(dec("6666666666666666667.6667"))),
      typedColumn("SELECT AVG(b) AS v FROM tm", cat))
    assertEquals((DataType.DecimalType(38, 2), Seq(dec("10.29"))),
      typedColumn("SELECT SUM(DISTINCT k) AS s FROM tm", cat))
    // The window forms take the same states.
    assertEquals((DataType.DecimalType(38, 2), Seq(dec("0.10"), dec("0.30"), dec("10.29"), dec("20.28"), dec("20.28"))),
      typedColumn("SELECT id, SUM(k) OVER (ORDER BY id) AS s FROM tm ORDER BY id", cat))
    assertEquals((DataType.DecimalType(7, 6), Seq(dec("0.150000"), dec("0.150000"), dec("9.990000"), dec("9.990000"), null)),
      typedColumn("SELECT id, AVG(k) OVER (PARTITION BY g) AS v FROM tm ORDER BY id", cat))
  }

  /** Arithmetic on a DECIMAL threw `IllegalStateException: Arithmetic on
    * decimal(5,2) not supported` mid-drain. Each side is read as a DECIMAL of
    * its own (an INT as DECIMAL(10,0), a BIGINT as DECIMAL(19,0), a number in
    * the query as the digits it has) and the result is declared as Spark and
    * SQL Server declare it, so every exact answer fits, and a quotient rounds
    * half up. */
  @Test def decimalArithmeticIsExactAndTyped(): Unit = {
    val cat = decimalArithCatalog()
    def typed(expr: String): (DataType, Seq[Any]) = typedColumn(s"SELECT id, $expr AS v FROM ta ORDER BY id", cat)
    def d(p: Int, s: Int): DataType = DataType.DecimalType(p, s)
    assertEquals((d(11, 4), Seq(dec("1.2501"), dec("0.5000"), null)), typed("a + c"))
    assertEquals((d(11, 4), Seq(dec("1.2499"), dec("-5.5000"), null)), typed("a - c"))
    assertEquals((d(16, 6), Seq(dec("0.000125"), dec("-7.500000"), null)), typed("a * c"))
    assertEquals((d(20, 13), Seq(dec("12500.0000000000000"), dec("-0.8333333333333"), null)), typed("a / c"))
    assertEquals((d(7, 4), Seq(dec("0.0000"), dec("-2.5000"), null)), typed("a % c"))
    assertEquals((d(13, 2), Seq(dec("4.25"), dec("-2.50"), null)), typed("a + i"))
    assertEquals((d(25, 2), Seq(dec("12500000000.00"), null, null)), typed("a * l"))
    assertEquals((d(7, 2), Seq(dec("2.50"), dec("-5.00"), null)), typed("a * 2"))
    assertEquals((d(8, 3), Seq(dec("1.875"), dec("-3.750"), null)), typed("a * 1.5"))
    assertEquals((d(8, 3), Seq(dec("-1.875"), dec("3.750"), null)), typed("-1.5 * a"))
    assertEquals((d(9, 6), Seq(dec("0.416667"), dec("-0.833333"), null)), typed("a / 3"))
    assertEquals((d(5, 2), Seq(dec("-1.25"), dec("2.50"), null)), typed("-a"))
    assertEquals((d(6, 2), Seq(null, null, null)), typed("a + NULL"))
    // Division and remainder by zero are NULL, as for integers.
    assertEquals((d(9, 6), Seq(null, null, null)), typed("a / 0"))
    assertEquals((d(5, 2), Seq(dec("1.25"), null, null)), typed("a % i"))
    // MOD is %, typed the same way.
    assertEquals((d(3, 2), Seq(dec("0.25"), dec("-0.50"), null)), typed("MOD(a, 1)"))
    assertEquals((DataType.IntType, Seq(1, 0, 1)), typed("MOD(i, 2)"))
    // A constant beside a DECIMAL is computed in DECIMAL: alone, `1 + 0.05`
    // and `1.5 * 2.5` are DOUBLEs. Integer arithmetic in one keeps an
    // integer's answer, so `10 / 4` is 2 here as it is anywhere.
    assertEquals((d(10, 4), Seq(dec("1.3125"), dec("-2.6250"), null)), typed("a * (1 + 0.05)"))
    assertEquals((d(6, 2), Seq(dec("5.00"), dec("1.25"), null)), typed("a + 1.5 * 2.5"))
    assertEquals((d(16, 2), Seq(dec("2.50"), dec("-5.00"), null)), typed("a * (10 / 4)"))
    assertEquals((d(18, 3), Seq(dec("3.125"), dec("-6.250"), null)), typed("a * (10 / 4 + 0.5)"))
    // An expression over the result runs on the row path too: a sort key.
    assertEquals(Seq(2, 1), column("SELECT id FROM ta WHERE a IS NOT NULL ORDER BY a * c", cat, "id"))
    // A DOUBLE that is not written in the query has no scale for the result
    // to keep. A DOUBLE computation is a CAST away.
    def bindError(sql: String): String =
      try { SqlEngine.execute(sql, cat); fail(s"$sql was accepted"); "" }
      catch { case e: IllegalArgumentException => e.getMessage }
    for (sql <- Seq("SELECT a + d AS v FROM ta", "SELECT d * a AS v FROM ta", "SELECT a + CAST(1.5 AS DOUBLE) AS v FROM ta",
                    "SELECT a * (i + 0.5) AS v FROM ta"))
      assertEquals(sql, "Arithmetic on DECIMAL(5,2) and DOUBLE is not supported: a DOUBLE has no scale for a " +
        "DECIMAL result to keep; CAST the DECIMAL to DOUBLE to compute in DOUBLE", bindError(sql))
    assertEquals((DataType.DoubleType, Seq(1.75, -1.0, null)), typed("CAST(a AS DOUBLE) + d"))
  }

  /** A result whose integer part is too long for its type is an error naming
    * the value, never a rounded or a wrapped one. `b + 1` and `SUM(b)` over a
    * DECIMAL(38,0) are DECIMAL(38,0)s, since 38 digits is all a DECIMAL
    * holds. */
  @Test def decimalOverflowIsAnError(): Unit = {
    val cat = new Catalog
    val nines = dec("99999999999999999999999999999999999999")
    cat.register("tb", memView(Schema(Vector(Field("b", DataType.DecimalType(38, 0)))),
      Seq(Seq(Array[Any](nines), Array[Any](nines)))))
    def overflow(sql: String): String =
      try { collectAllRows(SqlEngine.execute(sql, cat)); fail(s"$sql overflowed silently"); "" }
      catch { case e: ArithmeticException => e.getMessage }
    assertEquals("Decimal overflow: 100000000000000000000000000000000000000 does not fit decimal(38,0)",
      overflow("SELECT b + 1 AS v FROM tb"))
    assertEquals("Decimal overflow: 199999999999999999999999999999999999998 does not fit decimal(38,0)",
      overflow("SELECT SUM(b) AS v FROM tb"))
  }

  /** `CAST(x AS DECIMAL(p,s))` and `NUMERIC(p,s)`: a number rounded half up
    * to the scale and an error past the precision, a number written in the
    * query read as the decimal it is written as, text read now when it is a
    * literal, and the cast's type the one arithmetic types its result from.
    * A DECIMAL short of its precision or scale, or past their range, is
    * refused, naming what to write; a date is no number. */
  @Test def castToDecimalFitsTheValueToTheType(): Unit = {
    val cat = decimalArithCatalog()
    def typed(expr: String): (DataType, Seq[Any]) = typedColumn(s"SELECT id, $expr AS v FROM ta ORDER BY id", cat)
    def d(p: Int, s: Int): DataType = DataType.DecimalType(p, s)
    assertEquals((d(3, 1), Seq(dec("1.3"), dec("-2.5"), null)), typed("CAST(a AS DECIMAL(3,1))"))
    assertEquals((d(38, 10), Seq(dec("0.0001000000"), dec("3.0000000000"), dec("0.3333000000"))), typed("CAST(c AS NUMERIC(38, 10))"))
    assertEquals((d(4, 0), Seq(dec("3"), dec("0"), dec("7"))), typed("CAST(i AS DECIMAL(4,0))"))
    assertEquals((d(5, 2), Seq(dec("0.50"), dec("1.50"), null)), typed("CAST(d AS decimal(5, 2))"))
    // The cast's type is what arithmetic reads: DECIMAL(4,1) * DECIMAL(10,0),
    // over 0.881, 30.88 and 4.213 rounded to 0.9, 30.9 and 4.2.
    assertEquals((d(15, 1), Seq(dec("2.7"), dec("0.0"), dec("29.4"))),
      typed("CAST(c * 10 + 0.88 AS DECIMAL(4,1)) * i"))
    // Written numbers keep every digit, where a DOUBLE keeps about seventeen.
    assertEquals((d(38, 37), Seq.fill(3)(dec("1.0000000000000000000000000000000000001"))),
      typed("CAST(1.0000000000000000000000000000000000001 AS DECIMAL(38,37))"))
    assertEquals((d(5, 2), Seq.fill(3)(dec("2.68"))), typed("CAST(2.675 AS DECIMAL(5,2))"))
    assertEquals((d(3, 2), Seq.fill(3)(dec("-0.01"))), typed("CAST(-0.005 AS DECIMAL(3,2))"))
    assertEquals((d(5, 1), Seq.fill(3)(dec("-150.0"))), typed("CAST('-1.5e2' AS DECIMAL(5,1))"))
    assertEquals((d(4, 2), Seq.fill(3)(dec("1.00"))), typed("CAST(TRUE AS DECIMAL(4,2))"))
    assertEquals((d(4, 2), Seq.fill(3)(null)), typed("CAST(NULL AS DECIMAL(4,2))"))
    def runError(sql: String): String =
      try { collectAllRows(SqlEngine.execute(sql, cat)); fail(s"$sql ran"); "" }
      catch { case e: ArithmeticException => e.getMessage }
    assertEquals("Decimal overflow: 123.45 does not fit decimal(4,2)", runError("SELECT CAST(123.45 AS DECIMAL(4,2)) AS v FROM ta"))
    assertEquals("Decimal overflow: 10000000000 does not fit decimal(10,0)", runError("SELECT CAST(l AS DECIMAL(10,0)) AS v FROM ta"))
    assertEquals("Cannot cast NaN to decimal(4,2)",
      try { collectAllRows(SqlEngine.execute("SELECT CAST(CAST('NaN' AS DOUBLE) AS DECIMAL(4,2)) AS v FROM ta", cat)); "" }
      catch { case e: IllegalArgumentException => e.getMessage })
    // Text that is no number, or too long for the type, fails before the query runs.
    assertEquals("Cannot cast '1e9' to decimal(5,1)", bindRejection("SELECT CAST('1e9' AS DECIMAL(5,1)) AS v FROM ta", cat))
    assertEquals("Cannot cast 'ten' to decimal(5,1)", bindRejection("SELECT CAST('ten' AS DECIMAL(5,1)) AS v FROM ta", cat))
    val bare = "A CAST to DECIMAL names its precision and scale: write DECIMAL(p,s), with p digits in all (1 to 38) " +
      "and s of them after the point (0 to p)"
    assertEquals(bare, bindRejection("SELECT CAST(a AS DECIMAL) AS v FROM ta", cat))
    assertEquals(bare, bindRejection("SELECT CAST(a AS DECIMAL(10)) AS v FROM ta", cat))
    assertEquals(bare.replace("DECIMAL", "NUMERIC"), bindRejection("SELECT CAST(a AS numeric) AS v FROM ta", cat))
    for ((p, s) <- Seq((39, 2), (0, 0), (5, 6)))
      assertEquals(s"DECIMAL($p,$s) is no DECIMAL: one has 1 to 38 digits in all, its precision, and 0 to that many " +
        "after the point, its scale", bindRejection(s"SELECT CAST(a AS DECIMAL($p,$s)) AS v FROM ta", cat))
    assertEquals("Cannot cast DATE to DECIMAL(5,2)", bindRejection("SELECT CAST(DATE '2026-01-01' AS DECIMAL(5,2)) AS v FROM ta", cat))
  }

  /** Text cast to a DECIMAL is judged by its digits and exponent before any
    * power of ten is computed. `CAST('1e100000000' AS DECIMAL(10,2))` and
    * `'1e-300000000'` were still running after 90 seconds, a literal as the
    * query bound and a CSV cell as it ran, since the text was read as a
    * `BigDecimal` and its scale set first (plans/testing/24, finding 1): one
    * cell could hang a job. Now the first is refused as any number too long
    * for the type is, and the second is 0 at the type's scale, as `1e-400`
    * always was. */
  @Test def textCastToADecimalIsJudgedBeforeAPowerOfTenIsComputed(): Unit = {
    val cat = new Catalog
    assertEquals("Cannot cast '1e100000000' to decimal(10,2)",
      within(10)(bindRejection("SELECT CAST('1e100000000' AS DECIMAL(10,2)) AS v", cat)))
    assertEquals(Seq(new java.math.BigDecimal("0.00")),
      within(10)(collectAllRows(SqlEngine.execute("SELECT CAST('1e-300000000' AS DECIMAL(10,2)) AS v", cat)).map(_("v"))))
    val csv = catalogWith("t" -> CsvReader.fromPath(tmpCsv("t.csv", "s\n1e100000000\n1e-300000000\n").toString, CsvOptions()))
    assertEquals("Cannot cast '1e100000000' to decimal(10,2)",
      within(10) {
        try { collectAllRows(SqlEngine.execute("SELECT CAST(s AS DECIMAL(10,2)) AS v FROM t", csv)); "ran" }
        catch { case e: IllegalArgumentException => e.getMessage }
      })
    assertEquals(Seq(new java.math.BigDecimal("0.00")), within(10)(collectAllRows(SqlEngine.execute(
      "SELECT CAST(s AS DECIMAL(10,2)) AS v FROM t WHERE s LIKE '%-%'", csv)).map(_("v"))))
  }

  /** A DOUBLE and a FLOAT print as the shortest digits that read back as
    * them, as Gay's `dtoa` gives them: google/double-conversion's vectors
    * (src/test/data/numbers/README.md), every float entry and a fifth of the
    * double entries in every run, each printed by a CAST to STRING and as a
    * CSV file holds it, the digits and the decimal point each entry says
    * (plans/testing/24, W5). With `SHORTEST_VECTORS` naming a file of every
    * double entry, all 100,000 (docs/testing.md, the offline run). */
  @Test def aDoubleAndAFloatPrintAsTheShortestDigitsThatReadBackAsThem(): Unit = {
    /** The digits of a printed number, leading and trailing zeros dropped,
      * and where its point is: `1.25E-3` is `125` and -2. */
    def digits(printed: String): (String, Int) = {
      val t = printed.stripPrefix("-")
      val (mantissa, exponent) = t.indexOf('E') match {
        case -1 => (t, 0)
        case e => (t.substring(0, e), t.substring(e + 1).toInt)
      }
      val dot = mantissa.indexOf('.')
      val all = mantissa.replace(".", "")
      var point = (if (dot < 0) mantissa.length else dot) + exponent
      val lead = all.takeWhile(_ == '0').length
      point -= lead
      (all.drop(lead).reverse.dropWhile(_ == '0').reverse, point)
    }
    def check(file: java.nio.file.Path, single: Boolean): Int = {
      var n = 0
      val lines = java.nio.file.Files.readAllLines(file).iterator()
      while (lines.hasNext) {
        val Array(value, want, point) = lines.next().split(" ")
        val printed =
          if (single) {
            val f = java.lang.Float.parseFloat(value)
            val v = ColumnVector.allocate(DataType.FloatType, 1).asInstanceOf[FloatVector]; v.set(0, f)
            Seq(com.transformer.sql.plan.Casts.cast(f, DataType.FloatType, DataType.StringType).toString,
              com.transformer.read.csv.CsvValues.format(v, 0))
          } else {
            val d = java.lang.Double.parseDouble(value)
            val v = ColumnVector.allocate(DataType.DoubleType, 1).asInstanceOf[DoubleVector]; v.set(0, d)
            Seq(com.transformer.sql.plan.Casts.cast(d, DataType.DoubleType, DataType.StringType).toString,
              com.transformer.read.csv.CsvValues.format(v, 0))
          }
        printed.foreach(p => assertEquals(s"$value printed '$p'", (want, point.toInt), digits(p)))
        n += 1
      }
      n
    }
    val dir = java.nio.file.Paths.get("src/test/data/numbers/double-conversion")
    assertEquals(10000, check(dir.resolve("shortest-single.txt"), single = true))
    sys.env.get("SHORTEST_VECTORS") match {
      case Some(all) => assertEquals(100000, check(java.nio.file.Paths.get(all), single = false))
      case None => assertEquals(20000, check(dir.resolve("shortest-sample.txt"), single = false))
    }
  }

  /** `body`'s result, or a failure once it has run `seconds`: it runs on a
    * daemon thread, so one that does not return holds neither the test nor
    * the JVM. */
  private def within[A](seconds: Int)(body: => A): A = {
    val result = new java.util.concurrent.atomic.AtomicReference[Either[Throwable, A]]()
    val thread = new Thread(() => result.set(try Right(body) catch { case e: Throwable => Left(e) }), "time-bound")
    thread.setDaemon(true)
    thread.start()
    thread.join(seconds * 1000L)
    if (thread.isAlive) throw new AssertionError(s"not done within $seconds s")
    result.get.fold(e => throw e, identity)
  }

  /** Arithmetic on NULL alone is NULL. A projection or a WHERE, which run on
    * the vector path, threw `IllegalStateException: Arithmetic on null not
    * supported` (and `Unary - on null`), and so did an aggregate over one. A
    * DECIMAL has no typed NULL, so `d * NULL` is typed by `d` but `NULL * NULL`
    * beside a decimal reached this. */
  @Test def arithmeticOnNullAloneIsNull(): Unit = {
    val cat = decimalArithCatalog()
    assertEquals(Seq(null, null, null), column("SELECT id, NULL + NULL AS v FROM ta ORDER BY id", cat, "v"))
    assertEquals(Seq(null, null, null), column("SELECT id, - NULL AS v FROM ta ORDER BY id", cat, "v"))
    assertEquals(Seq(1, 2, 3), column("SELECT id FROM ta WHERE NULL / NULL IS NULL ORDER BY id", cat, "id"))
    assertEquals(Seq(null), column("SELECT SUM(NULL % NULL) AS v FROM ta", cat, "v"))
  }

  /** A decimal SUM, AVG and arithmetic result fits its declared type, so it
    * writes to parquet as it is: spilling a sort over one, and an aggregate
    * whose partial sums spill, give the run without spill's answer. A sum kept
    * its input's DECIMAL(3,2) and 19.98 failed the spill's write. */
  @Test def decimalResultsSpill(): Unit = {
    val cat = decimalArithCatalog()
    val queries = Seq(
      "SELECT g, SUM(k) AS s, AVG(k) AS v FROM tm GROUP BY g ORDER BY 2",
      "SELECT id, a * c AS p, a / 3 AS q FROM ta ORDER BY 2, 1")
    try {
      for (sql <- queries) {
        def run(opts: ExecutionOptions): Seq[Map[String, Any]] = collectAllRows(SqlEngine.execute(sql, cat, opts))
        val expected = run(ExecutionOptions.Default)
        assertTrue(s"expected a non-empty result: $sql", expected.nonEmpty)
        assertEquals(sql, expected, run(ExecutionOptions(spillEnabled = true, spillThresholdBytes = Some(1L))))
      }
    } finally assertEquals("spill directories left", Nil, Spill.operatorDirsLeft)
  }

  // ---- Values that become one result ----------------------------------------

  /** `t` is plans/robustness/09's table, plus a column of each other type a
    * branch can mix with; `t38` holds decimals whose types need more than 38
    * digits to hold both. */
  private def branchCatalog(): Catalog = {
    val c = new Catalog
    val t = Schema(Vector(Field("id", DataType.IntType), Field("k", DataType.DecimalType(9, 2)),
      Field("w", DataType.DecimalType(18, 4)), Field("i", DataType.IntType), Field("d", DataType.DoubleType),
      Field("s", DataType.StringType), Field("dt", DataType.DateType), Field("ts", DataType.TimestampType)))
    def day(s: String) = java.time.LocalDate.parse(s)
    def at(s: String) = java.time.Instant.parse(s)
    c.register("t", memView(t, Seq(Seq(
      Array[Any](1, dec("1.25"), dec("0.1234"), 1, 1.5, "a", day("2026-01-01"), at("2026-01-01T05:00:00Z")),
      Array[Any](2, null, dec("2.5000"), 2, 2.5, "b", day("2026-01-02"), null),
      Array[Any](3, dec("0.10"), null, 3, null, null, null, null)))))
    val t38 = Schema(Vector(Field("id", DataType.IntType), Field("a", DataType.DecimalType(38, 0)),
      Field("b", DataType.DecimalType(38, 10))))
    c.register("t38", memView(t38, Seq(Seq(
      Array[Any](1, dec("1"), dec("1.0000000001")), Array[Any](2, null, dec("2.0000005")),
      Array[Any](3, dec("99999999999999999999999999999999"), null)))))
    c.register("t38big", memView(t38, Seq(Seq(Array[Any](1, dec("100000000000000000000000000000000"), null)))))
    c
  }

  private def bindRejection(sql: String, cat: Catalog): String =
    try { SqlEngine.execute(sql, cat); fail(s"$sql was accepted"); "" }
    catch { case e: IllegalArgumentException => e.getMessage }

  /** The values of a CASE, COALESCE, IF, GREATEST or LEAST, and a UNION's
    * columns, take the type that holds every one of them. Each took its first
    * value's type (plans/robustness/09): a decimal with more digits was kept
    * under it as it was, so `COALESCE(k, w * w)` was a DECIMAL(9,2) holding
    * 6.25000000, which parquet refused, `IF` was typed by its argument order,
    * and `THEN 1 ELSE 2.5` was the INT 2. */
  @Test def valuesThatBecomeOneResultTakeATypeThatHoldsEach(): Unit = {
    val cat = branchCatalog()
    def typed(expr: String): (DataType, Seq[Any]) = typedColumn(s"SELECT id, $expr AS v FROM t ORDER BY id", cat)
    def d(p: Int, s: Int): DataType = DataType.DecimalType(p, s)
    assertEquals((d(28, 6), Seq(dec("0.154250"), null, dec("0.100000"))), typed("CASE WHEN id = 3 THEN k ELSE k * w END"))
    assertEquals((d(37, 8), Seq(dec("1.25000000"), dec("6.25000000"), dec("0.10000000"))), typed("COALESCE(k, w * w)"))
    assertEquals((d(28, 6), Seq(dec("1.250000"), null, null)), typed("IF(id = 1, k, k * w)"))
    assertEquals((d(28, 6), Seq(dec("0.154250"), null, dec("0.100000"))), typed("IF(id = 1, k * w, k)"))
    assertEquals((d(22, 4), Seq(dec("12.3400"), dec("250.0000"), dec("0.1000"))), typed("GREATEST(k, w * 100)"))
    assertEquals((d(18, 4), Seq(dec("0.1234"), dec("2.5000"), dec("0.1000"))), typed("LEAST(k, w)"))
    assertEquals((d(19, 4), Seq(dec("1.2500"), null, dec("0.1000"), dec("1.5625"), null, dec("0.0100"))),
      typedColumn("SELECT id, k AS v FROM t UNION ALL SELECT id + 10, k * k FROM t ORDER BY id", cat))
    assertEquals((DataType.DoubleType, Seq(1.0, 2.5, 2.5)), typed("CASE WHEN id = 1 THEN 1 ELSE 2.5 END"))
    assertEquals((DataType.DoubleType, Seq(1.0, 2.0, 3.0)), typed("COALESCE(i, d)"))
    // An INT or BIGINT is the DECIMAL its every value fits, and a number
    // written in the query, or a constant of them, the decimal it is, as in
    // arithmetic: `COALESCE(k, 0)` keeps `k`'s type.
    assertEquals((d(12, 2), Seq(dec("1.25"), dec("2.00"), dec("0.10"))), typed("COALESCE(k, i)"))
    assertEquals((d(9, 2), Seq(dec("1.25"), dec("0.00"), dec("0.10"))), typed("COALESCE(k, 0)"))
    assertEquals((d(10, 3), Seq(dec("1.250"), dec("-0.125"), dec("0.100"))), typed("COALESCE(k, -0.125)"))
    assertEquals((d(9, 2), Seq(dec("1.25"), dec("1.05"), dec("0.10"))), typed("COALESCE(k, 1 + 0.05)"))
    // A string literal is read as the type the others meet as.
    assertEquals((DataType.IntType, Seq(1, 7, 7)), typed("CASE WHEN id = 1 THEN i ELSE '7' END"))
    assertEquals((DataType.DateType, Seq("2026-01-01", "2026-01-02", "2026-03-01").map(java.time.LocalDate.parse)),
      typed("COALESCE(dt, '2026-03-01')"))
  }

  /** Values of kinds that do not meet as one type are a bind error naming
    * the CAST, as two such operands of a comparison are. Each took the first
    * value's type: text turned a number into text, `IF(p, TRUE, 0)` and
    * `COALESCE(dt, ts)` failed while running, and a UNION of an INT arm and a
    * STRING arm declared an INT column that held strings. A DECIMAL beside a
    * DOUBLE that is not written in the query is an error, as in arithmetic. */
  @Test def valuesOfKindsThatDoNotMeetAreABindError(): Unit = {
    val cat = branchCatalog()
    def rejected(sql: String): String = bindRejection(sql, cat)
    val text = "only a string literal is read as an INT, so CAST the STRING to INT, or the INT to STRING"
    assertEquals(s"CASE cannot mix INT and STRING; $text",
      rejected("SELECT CASE WHEN id = 1 THEN s ELSE i END AS v FROM t"))
    assertEquals(s"COALESCE cannot mix INT and STRING; $text", rejected("SELECT COALESCE(s, 1) AS v FROM t"))
    assertEquals(s"UNION column 1 (v) cannot mix INT and STRING; $text",
      rejected("SELECT i AS v FROM t UNION ALL SELECT s AS v FROM t"))
    assertEquals("Cannot cast 'yes' to int", rejected("SELECT CASE WHEN id = 1 THEN 'yes' ELSE 0 END AS v FROM t"))
    assertEquals("Cannot cast 'x' to int", rejected("SELECT i AS v FROM t UNION ALL SELECT 'x' AS v FROM t"))
    assertEquals("IF cannot mix BOOLEAN and INT; CAST the BOOLEAN to INT for 1 and 0",
      rejected("SELECT IF(id = 1, TRUE, 0) AS v FROM t"))
    val temporal = "CAST one: a DATE as a TIMESTAMP is its midnight, a TIMESTAMP as a DATE its date in UTC"
    assertEquals(s"COALESCE cannot mix DATE and TIMESTAMP; $temporal", rejected("SELECT COALESCE(dt, ts) AS v FROM t"))
    assertEquals(s"GREATEST cannot mix DATE and TIMESTAMP; $temporal", rejected("SELECT GREATEST(dt, ts) AS v FROM t"))
    val double = "a DOUBLE has no scale for a DECIMAL result to keep; CAST the DECIMAL to DOUBLE to return a DOUBLE"
    assertEquals(s"COALESCE cannot mix DECIMAL(9,2) and DOUBLE: $double", rejected("SELECT COALESCE(k, d) AS v FROM t"))
    assertEquals(s"CASE cannot mix DECIMAL(9,2) and DOUBLE: $double",
      rejected("SELECT CASE WHEN id = 1 THEN d ELSE k END AS v FROM t"))
    assertEquals((DataType.DoubleType, Seq(1.25, 2.5, 0.1)),
      typedColumn("SELECT id, COALESCE(CAST(k AS DOUBLE), d) AS v FROM t ORDER BY id", cat))
  }

  /** Each column of a UNION takes one type across its arms, whatever each arm
    * ends in. The union took its first arm's types and the other arms' values
    * as they were, so an INT column held doubles, and a UNION's dedup kept 1
    * and 1.0 apart. */
  @Test def aUnionColumnTakesOneTypeAcrossItsArms(): Unit = {
    val cat = branchCatalog()
    assertEquals((DataType.DoubleType, Seq(1.0, 1.5, 2.0, 2.5, 3.0, null)),
      typedColumn("SELECT i AS v FROM t UNION ALL SELECT d AS v FROM t ORDER BY v NULLS LAST", cat))
    assertEquals((DataType.DoubleType, Seq(1.0, 2.0, 3.0)),
      typedColumn("SELECT i AS v FROM t UNION SELECT 1.0 AS v FROM t ORDER BY v", cat))
    assertEquals((DataType.DoubleType, Seq(1.0, 1.0, 2.5)),
      typedColumn("SELECT i AS v FROM t WHERE id = 1 UNION ALL SELECT CAST(i AS BIGINT) FROM t WHERE id = 1 " +
        "UNION ALL SELECT 2.5 FROM t WHERE id = 1 ORDER BY v", cat))
    assertEquals((DataType.IntType, Seq(null, 1)),
      typedColumn("SELECT NULL AS v FROM t WHERE id = 1 UNION ALL SELECT 1 FROM t WHERE id = 1 ORDER BY v", cat))
    // An arm that ends in DISTINCT is cast after it.
    assertEquals((DataType.DecimalType(18, 4), Seq(dec("0.1000"), dec("0.1234"), dec("1.2500"), dec("2.5000"))),
      typedColumn("SELECT k AS v FROM t WHERE k IS NOT NULL UNION ALL SELECT DISTINCT w FROM t WHERE w IS NOT NULL " +
        "ORDER BY v", cat))
    assertEquals((DataType.DateType, Seq("2026-01-01", "2026-03-01").map(java.time.LocalDate.parse)),
      typedColumn("SELECT dt AS v FROM t WHERE id = 1 UNION ALL SELECT '2026-03-01' FROM t WHERE id = 1 ORDER BY v", cat))
  }

  /** LAG's and LEAD's default meets the value it stands in for. It was kept
    * as it was, so `LAG(i, 1, 2.5)` gave the INT 2, a decimal default with
    * more digits sat under the column's type, and a default that was no date
    * failed while running. */
  @Test def lagAndLeadDefaultsMeetTheirValue(): Unit = {
    val cat = branchCatalog()
    def typed(fn: String): (DataType, Seq[Any]) = typedColumn(s"SELECT id, $fn OVER (ORDER BY id) AS v FROM t ORDER BY id", cat)
    assertEquals((DataType.DoubleType, Seq(2.5, 1.0, 2.0)), typed("LAG(i, 1, 2.5)"))
    assertEquals((DataType.DecimalType(10, 3), Seq(null, dec("0.100"), dec("0.125"))), typed("LEAD(k, 1, 0.125)"))
    assertEquals((DataType.DateType, Seq("2025-12-31", "2026-01-01", "2026-01-02").map(java.time.LocalDate.parse)),
      typed("LAG(dt, 1, '2025-12-31')"))
    assertEquals("Cannot cast 'x' to date", bindRejection("SELECT LEAD(dt, 1, 'x') OVER (ORDER BY id) AS v FROM t", cat))
    assertEquals("LAG cannot mix INT and STRING; only a string literal is read as an INT, so CAST the STRING to INT, " +
      "or the INT to STRING", bindRejection("SELECT LAG(s, 1, 0) OVER (ORDER BY id) AS v FROM t", cat))
  }

  /** NULLIF compares its two operands as `=` does and answers with the first
    * as it is. A string literal was compared as text, so `NULLIF(i, '2')` and
    * `NULLIF(dt, '2026-01-01')` never matched. */
  @Test def nullifComparesItsOperandsAsEqualsDoes(): Unit = {
    val cat = branchCatalog()
    def typed(expr: String): (DataType, Seq[Any]) = typedColumn(s"SELECT id, $expr AS v FROM t ORDER BY id", cat)
    assertEquals((DataType.IntType, Seq(1, null, 3)), typed("NULLIF(i, '2')"))
    assertEquals((DataType.DateType, Seq(null, java.time.LocalDate.parse("2026-01-02"), null)),
      typed("NULLIF(dt, '2026-01-01')"))
    assertEquals((DataType.IntType, Seq(null, 2, 3)), typed("NULLIF(i, 1.0)"))
    assertEquals((DataType.IntType, Seq(2, null, 2)), typed("NULLIF('2', i)"))
    assertEquals((DataType.DecimalType(9, 2), Seq(null, null, dec("0.10"))), typed("NULLIF(k, w * 10 + 0.016)"))
    assertEquals("Cannot compare INT with STRING; only a string literal is read as an INT, so CAST the expression " +
      "to INT, or the INT to STRING to compare text", bindRejection("SELECT NULLIF(i, s) AS v FROM t", cat))
  }

  /** Past 38 digits the type that holds two decimals gives way on scale as
    * an arithmetic result's does, so a value is rounded half up to it, and
    * one with more integer digits than it keeps is an error. A comparison of
    * the two reads both exactly, however many digits that takes. */
  @Test def decimalsPastThirtyEightDigitsRoundOrFail(): Unit = {
    val cat = branchCatalog()
    assertEquals((DataType.DecimalType(38, 6),
      Seq(dec("1.000000"), dec("2.000001"), dec("99999999999999999999999999999999.000000"))),
      typedColumn("SELECT id, COALESCE(b, a) AS v FROM t38 ORDER BY id", cat))
    val overflow = try { collectAllRows(SqlEngine.execute("SELECT COALESCE(b, a) AS v FROM t38big", cat)); "" }
      catch { case e: ArithmeticException => e.getMessage }
    assertEquals("Decimal overflow: 100000000000000000000000000000000 does not fit decimal(38,6)", overflow)
    // 1 and 1.0000000001 differ, though no DECIMAL(38,s) holds both.
    assertEquals(Seq(), column("SELECT id FROM t38 WHERE a = b", cat, "id"))
    assertEquals(Seq(1), column("SELECT id FROM t38 WHERE a < b", cat, "id"))
    assertEquals(Seq(), column("SELECT id FROM t38 WHERE b IN (a, 7)", cat, "id"))
  }

  /** A result of these types spills: each query runs with spill forced and
    * matches the run without it. A sort over a UNION of `k` and `k * k`
    * failed with `Cannot write 1.5625 to parquet column '_c0', a
    * decimal(9,2), without rounding it`, and so did a DISTINCT or a partial
    * sum over a CASE, COALESCE or IF of two decimal types. */
  @Test def branchResultsSpill(): Unit = {
    val cat = branchCatalog()
    val queries = Seq(
      "WITH u AS (SELECT k AS v FROM t UNION ALL SELECT k * k AS v FROM t) SELECT v FROM u ORDER BY v",
      "SELECT DISTINCT id, COALESCE(k, w * w) AS v FROM t",
      "SELECT i, SUM(IF(id = 1, k, k * w)) AS s, MAX(CASE WHEN id = 3 THEN k ELSE k * w END) AS m FROM t GROUP BY i",
      "SELECT id, LAG(k, 1, 0.125) OVER (PARTITION BY i ORDER BY id) AS v FROM t")
    try {
      for (sql <- queries) {
        def run(opts: ExecutionOptions): Seq[String] =
          collectAllRows(SqlEngine.execute(sql, cat, opts)).map(_.toSeq.sortBy(_._1).mkString(",")).sorted
        val expected = run(ExecutionOptions.Default)
        assertTrue(s"expected a non-empty result: $sql", expected.nonEmpty)
        assertEquals(sql, expected, run(ExecutionOptions(spillEnabled = true, spillThresholdBytes = Some(1L))))
      }
    } finally assertEquals("spill directories left", Nil, Spill.operatorDirsLeft)
  }

  /** Two BIGINTs compare as longs. They compared as doubles, which cannot
    * tell 2^53 from 2^53 + 1, so `=` matched them while GROUP BY and a hash
    * join (which key exactly) kept them apart. */
  @Test def bigintComparesExactlyPastDoublePrecision(): Unit = {
    val cat = new Catalog
    val schema = Schema(Vector(Field("id", DataType.IntType), Field("a", DataType.LongType),
      Field("b", DataType.LongType)))
    cat.register("tl", memView(schema, Seq(Seq(
      Array[Any](1, 9007199254740993L, 9007199254740992L),
      Array[Any](2, 9007199254740992L, 9007199254740993L),
      Array[Any](3, 9007199254740995L, 9007199254740994L)))))
    def ids(sql: String): Seq[Any] = column(sql, cat, "id")
    // (1)(2), no row, and (1)(2).
    assertEquals(Seq(), ids("SELECT id FROM tl WHERE a = b"))
    assertEquals(Seq(2), ids("SELECT id FROM tl WHERE a < b"))
    assertEquals(Seq(2), ids("SELECT id FROM tl WHERE a = 9007199254740992"))
    assertEquals(Seq(2), ids("SELECT id FROM tl WHERE a IN (9007199254740992, 7)"))
    assertEquals(Seq(2), ids("SELECT id FROM tl WHERE a BETWEEN 9007199254740991 AND 9007199254740992"))
    assertEquals(Seq(9007199254740993L, 9007199254740992L, 9007199254740995L),
      column("SELECT NULLIF(a, b) AS v FROM tl ORDER BY id", cat, "v"))
    assertEquals(Seq(9007199254740993L, 9007199254740993L, 9007199254740995L),
      column("SELECT GREATEST(a, b) AS v FROM tl ORDER BY id", cat, "v"))
    // Scan order, and ranks 1, 1, 3.
    assertEquals(Seq(9007199254740992L, 9007199254740993L, 9007199254740995L),
      column("SELECT a FROM tl ORDER BY a", cat, "a"))
    assertEquals(Seq(2L, 1L, 3L), column("SELECT id, RANK() OVER (ORDER BY a) AS r FROM tl ORDER BY id", cat, "r"))
    // The hash join and the residual predicate agree: two pairs, where the
    // residual predicate found four.
    def pairs(sql: String): Set[(Any, Any)] =
      collectAllRows(SqlEngine.execute(sql, cat)).map(r => (r("x"), r("y"))).toSet
    assertEquals(Set((1, 2), (2, 1)), pairs("SELECT x.id AS x, y.id AS y FROM tl x JOIN tl y ON x.a = y.b"))
    assertEquals(Set((1, 2), (2, 1)),
      pairs("SELECT x.id AS x, y.id AS y FROM tl x JOIN tl y ON x.a <= y.b AND x.a >= y.b"))
  }

  /** A byte array is not text. Each of these read the array's identity hash,
    * `[B@1a96d94c`, a different string on every run; each is now an error
    * before anything runs. */
  @Test def binaryIsNotReadAsText(): Unit = {
    val cat = binaryCatalog()
    def bindError(sql: String): String =
      try { SqlEngine.execute(sql, cat); fail(s"$sql was accepted"); "" }
      catch { case e: IllegalArgumentException => e.getMessage }
    for (sql <- Seq("SELECT CAST(b AS STRING) AS v FROM tb", "SELECT CAST(b AS INT) AS v FROM tb"))
      assertTrue(sql, bindError(sql).contains("Cannot cast BINARY to"))
    assertTrue(bindError("SELECT CASE WHEN id = 1 THEN 'x' ELSE b END AS v FROM tb")
      .contains("CASE cannot mix BINARY and STRING"))
    // These filtered every row out as false, and counted nothing.
    for (sql <- Seq("SELECT id FROM tb WHERE b", "SELECT COUNT_IF(b) AS n FROM tb"))
      assertTrue(sql, bindError(sql).contains("takes a BOOLEAN, not BINARY"))
    assertTrue(bindError("SELECT id FROM tb WHERE b LIKE '%B@%'").contains("LIKE on BINARY is not supported"))
    assertTrue(bindError("SELECT id FROM tb WHERE 'x' LIKE b").contains("LIKE on BINARY is not supported"))
    assertTrue(bindError("SELECT b || 'x' AS v FROM tb").contains("|| on BINARY is not supported"))
    assertTrue(bindError("SELECT 'x' || b AS v FROM tb").contains("|| on BINARY is not supported"))
    // LENGTH was 11, the length of the hash text, whatever the bytes.
    for (fn <- Seq("LENGTH(b)", "UPPER(b)", "LOWER(b)", "TRIM(b)", "SUBSTRING(b, 1, 2)", "CONCAT('x', b)"))
      assertTrue(fn, bindError(s"SELECT $fn AS v FROM tb").contains("on BINARY is not supported"))
  }

  /** plans/bugfixes/01 end-to-end repro. `a JOIN b JOIN b` builds an inner
    * result with a duplicate-named schema `[k, v, k, v]`; routing that through
    * the outer join's grace-hash spill used to NPE reading the spilled bucket
    * back (parquet addresses columns by name). Positional spill names fix it.
    * Compares the spilled run against the non-spill baseline. */
  @Test def joinDerivedDuplicateColumnsSpillEndToEnd(): Unit = {
    val schema = Schema(Vector(Field("k", DataType.IntType), Field("v", DataType.LongType)))
    def view(rows: Seq[(Int, Long)]): MaterializedView = {
      val b = new ColumnarBatch(schema, math.max(1, rows.length))
      rows.zipWithIndex.foreach { case ((k, v), i) =>
        b.column(0).setBoxed(i, java.lang.Integer.valueOf(k))
        b.column(1).setBoxed(i, java.lang.Long.valueOf(v))
      }
      b.setNumRows(rows.length)
      new MaterializedView(schema, IndexedSeq(IndexedSeq(b)))
    }
    def catalog(): Catalog = {
      val c = new Catalog
      c.register("a", view(Seq((1, 1L), (2, 2L))))
      c.register("b", view(Seq((1, 9L), (2, 8L), (1, 90L))))
      c
    }
    val sql = "SELECT t2.v FROM a t0 JOIN b t1 ON t0.k = t1.k JOIN b t2 ON t1.k = t2.k"
    def run(opts: ExecutionOptions): Seq[Long] = {
      val q = SqlEngine.execute(sql, catalog(), opts)
      val col = q.schema.fieldNames.head
      collectAllRows(q).map(_(col).asInstanceOf[java.lang.Long].longValue)
    }

    val expected = run(ExecutionOptions.Default).sorted
    // Isolate spill output under a throwaway dir (spill is otherwise unused in
    // this test class, so the lazy Spill.rootDir initializes here).
    try {
      val actual = run(ExecutionOptions(spillEnabled = true, spillThresholdBytes = Some(1L))).sorted
      assertTrue("expected a non-empty result", expected.nonEmpty)
      assertEquals(expected, actual)
    } finally assertEquals("spill directories left", Nil, Spill.operatorDirsLeft)
  }

  /** Every spilling operator writes its working set to parquet and reads it
    * back, so a DECIMAL column could not spill at all while the parquet writer
    * had no decimal mapping. Sort, aggregate (a decimal GROUP BY key), DISTINCT,
    * grace-hash join (a decimal join key) and window (a decimal PARTITION BY)
    * each run here with spill forced and must match the run without it. */
  @Test def decimalColumnsSpillEndToEnd(): Unit = {
    val schema = Schema(Vector(
      Field("k", DataType.IntType), Field("d", DataType.DecimalType(10, 2)), Field("v", DataType.LongType)))
    def part(from: Int, until: Int): ColumnarBatch = {
      val b = new ColumnarBatch(schema, until - from)
      (from until until).zipWithIndex.foreach { case (i, r) =>
        b.column(0).setBoxed(r, java.lang.Integer.valueOf(i))
        // 97 distinct values either side of zero, with a NULL every 50th row.
        if (i % 50 == 0) b.column(1).setNull(r)
        else b.column(1).setBoxed(r, java.math.BigDecimal.valueOf((i % 97 - 48).toLong * 1000003L, 2))
        b.column(2).setBoxed(r, java.lang.Long.valueOf(i.toLong * 7L))
      }
      b.setNumRows(until - from)
      b
    }
    def catalog(): Catalog = catalogWith("t" -> new MaterializedView(schema,
      IndexedSeq(IndexedSeq(part(0, 600)), IndexedSeq(part(600, 1200)))))
    def run(sql: String, opts: ExecutionOptions): Seq[String] = {
      val q = SqlEngine.execute(sql, catalog(), opts)
      collectAllRows(q).map(row => q.schema.fieldNames.map(n => String.valueOf(row(n))).mkString("|"))
    }
    val queries = Seq(
      "SELECT k, d FROM t ORDER BY d, k" -> true,
      "SELECT d, COUNT(*) AS n, SUM(v) AS s FROM t GROUP BY d" -> false,
      "SELECT DISTINCT d FROM t" -> false,
      "SELECT a.k, b.k AS k2, a.d FROM t a JOIN t b ON a.d = b.d" -> false,
      "SELECT k, d, ROW_NUMBER() OVER (PARTITION BY d ORDER BY k) AS rn FROM t" -> false)
    try {
      for ((sql, ordered) <- queries) {
        val expected = run(sql, ExecutionOptions.Default)
        val actual = run(sql, ExecutionOptions(spillEnabled = true, spillThresholdBytes = Some(1L)))
        assertTrue(s"expected a non-empty result: $sql", expected.nonEmpty)
        if (ordered) assertEquals(sql, expected, actual)
        else assertEquals(sql, expected.sorted, actual.sorted)
      }
    } finally assertEquals("spill directories left", Nil, Spill.operatorDirsLeft)
  }

  /** A NULL-typed column spills like any other. It is the type of an untyped
    * `NULL` and of an aggregate over one, and it has no parquet type, so every
    * spilling operator threw `Writing null to Parquet not supported` on one
    * while the same query ran without spill: a sort over `SUM(NULL)`, a
    * `GROUP BY` and a `DISTINCT` with a NULL key, a grace-hash join or a UNION
    * carrying a NULL column. The plan 04 corpus found it at seed 1796 of
    * `mode_differential_fuzz_campaign`: an untyped NULL is the only NULL a
    * DECIMAL or a BINARY has, since the binder reads no CAST target for either.
    * Each query runs with spill forced and must match the run without it. */
  @Test def nullTypedColumnsSpillEndToEnd(): Unit = {
    val schema = Schema(Vector(Field("k", DataType.IntType), Field("g", DataType.IntType)))
    def part(from: Int, until: Int): ColumnarBatch = {
      val b = new ColumnarBatch(schema, until - from)
      (from until until).zipWithIndex.foreach { case (i, r) =>
        b.column(0).setBoxed(r, java.lang.Integer.valueOf(i))
        b.column(1).setBoxed(r, java.lang.Integer.valueOf(i % 7))
      }
      b.setNumRows(until - from)
      b
    }
    def catalog(): Catalog = catalogWith("t" -> new MaterializedView(schema,
      IndexedSeq(IndexedSeq(part(0, 600)), IndexedSeq(part(600, 1200)))))
    def run(sql: String, opts: ExecutionOptions): Seq[String] = {
      val q = SqlEngine.execute(sql, catalog(), opts)
      collectAllRows(q).map(row => q.schema.fieldNames.map(n => String.valueOf(row(n))).mkString("|"))
    }
    val queries = Seq(
      "SELECT k, NULL AS x FROM t ORDER BY k" -> true,
      "SELECT g, SUM(NULL) AS s, MIN(NULL) AS m FROM t GROUP BY g ORDER BY g" -> true,
      // A NULL-typed key that reads a column: `GROUP BY NULL` reads none, and
      // is refused (plans/robustness/23).
      "SELECT g, CASE WHEN g = g THEN NULL END AS x, COUNT(*) AS n FROM t GROUP BY g, CASE WHEN g = g THEN NULL END" ->
        false,
      "SELECT DISTINCT g, NULL AS x FROM t" -> false,
      "WITH a AS (SELECT k, NULL AS x FROM t) SELECT a.k, a.x, b.g FROM a JOIN t b ON a.k = b.k" -> false,
      "WITH a AS (SELECT k, NULL AS x FROM t WHERE g = 0) SELECT b.k, a.x FROM t b LEFT JOIN a ON a.k = b.k" -> false,
      "SELECT g, NULL AS x FROM t UNION SELECT g, NULL AS x FROM t" -> false,
      "SELECT k, NULL AS x, COUNT(*) OVER (PARTITION BY g) AS n FROM t" -> false)
    try {
      for ((sql, ordered) <- queries) {
        val expected = run(sql, ExecutionOptions.Default)
        val actual = run(sql, ExecutionOptions(spillEnabled = true, spillThresholdBytes = Some(1L)))
        assertTrue(s"expected a non-empty result: $sql", expected.nonEmpty)
        if (ordered) assertEquals(sql, expected, actual)
        else assertEquals(sql, expected.sorted, actual.sorted)
      }
    } finally assertEquals("spill directories left", Nil, Spill.operatorDirsLeft)
  }

  // ---- Failures say what the user wrote -------------------------------------
  // plans/robustness/10. Each message below named one of the engine's classes,
  // rendered a node through JSqlParser, or arrived wrapped by the pool; the
  // comment on each test records what it said.

  /** `t` is the frontend fuzzer's reference table, over two partitions, with
    * text no CAST to INT reads; `u` is a second table; `d` holds decimals
    * whose product does not fit DECIMAL(38,6), two in each of two
    * partitions, so an aggregate fans out over them and a sort compares two
    * inside each of its pooled tasks; `flags` holds booleans. */
  private def messageCatalog(): Catalog = {
    val c = new Catalog
    val t = Schema(Vector(Field("a", DataType.IntType), Field("b", DataType.IntType), Field("s", DataType.StringType)))
    c.register("t", memView(t, Seq(
      Seq(Array[Any](1, 10, "x"), Array[Any](2, 20, "7")),
      Seq(Array[Any](2, null, null), Array[Any](3, 40, "7")))))
    val u = Schema(Vector(Field("a", DataType.IntType), Field("b", DataType.IntType)))
    c.register("u", memView(u, Seq(Seq(Array[Any](1, 100), Array[Any](2, 200)))))
    val d = Schema(Vector(Field("b", DataType.DecimalType(38, 18))))
    val big = dec("99999999999999999999.000000000000000000")
    c.register("d", memView(d, Seq(Seq(Array[Any](big), Array[Any](big)), Seq(Array[Any](big), Array[Any](big)))))
    val flags = Schema(Vector(Field("id", DataType.IntType), Field("f", DataType.BooleanType)))
    c.register("flags", memView(flags, Seq(Seq(Array[Any](1, true), Array[Any](2, false), Array[Any](3, null)))))
    c
  }

  /** What running `sql` to its last row throws. */
  private def thrownBy(sql: String, cat: Catalog): Exception =
    try { collectAllRows(SqlEngine.execute(sql, cat)); throw new AssertionError(s"$sql ran") }
    catch { case e: Exception => e }

  /** A parse error says what the parser said, and where, and nothing of the
    * parser's classes: each began `SQL parse error:
    * net.sf.jsqlparser.parser.ParseException: `, a lexical one
    * `...TokenMgrException: `. */
  @Test def aParseErrorSaysWhatTheParserSaid(): Unit = {
    val cat = messageCatalog()
    val unexpected = bindRejection("SELECT a FROM t WHERE a = 1 #", cat)
    assertTrue(unexpected, unexpected.startsWith("SQL parse error: Encountered unexpected token: \"#\""))
    assertTrue(unexpected, unexpected.contains("at line 1, column 29."))
    assertFalse(unexpected, unexpected.contains("jsqlparser"))
    assertEquals("SQL parse error: Lexical error at line 1, column 29.  Encountered: <EOF> after prefix \"`x\"",
      bindRejection("SELECT a FROM t WHERE a = `x", cat))
    // It ended `(got Insert)`.
    assertEquals("Only SELECT statements are supported", bindRejection("INSERT INTO t VALUES (1, 2, 'x')", cat))
  }

  /** A word the parser reads as any name and then looks up among a fixed few
    * is named as the query writes it, and where, when it is none of them: a
    * KSQL window's unit, which the engine refuses whatever the unit. The
    * message was Java's for an enum without the constant, `SQL parse error:
    * No enum constant net.sf.jsqlparser.statement.select.KSQLWindow.TimeUnit.`
    * and the word upper-cased, which the frontend campaign found at seed
    * 20261112010373 (plans/testing/28). */
  @Test def aWordTheParserLooksUpAndFindsNoneOfIsNamedAsWritten(): Unit = {
    val cat = messageCatalog()
    assertEquals("SQL parse error: unknown word 'fortnights' at line 2, column 26",
      bindRejection("SELECT a FROM t\nWINDOW TUMBLING (SIZE 30 fortnights)", cat))
    assertEquals("SQL parse error: unknown word 'Ω' at line 1, column 42",
      bindRejection("SELECT a FROM t WINDOW TUMBLING (SIZE 30 Ω)", cat))
    // Written twice, it is named as the parser reads it, and nowhere.
    assertEquals("SQL parse error: unknown word 'WEEKS'",
      bindRejection("SELECT a AS weeks FROM t WINDOW HOPPING (SIZE 30 SECONDS, ADVANCE BY 5 Weeks)", cat))
    val unit = bindRejection("SELECT a FROM t WINDOW TUMBLING (SIZE 30 SECONDS)", cat)
    assertTrue(unit, unit.startsWith("WINDOW TUMBLING / HOPPING / SESSION or EMIT CHANGES is not supported"))
  }

  /** A construct the binder does not implement is refused by what SQL calls
    * it. Each message named the class JSqlParser parses it as: `Unsupported
    * expression: ExistsExpression: EXISTS (SELECT 1 FROM u)`, `Unsupported
    * FROM item: ParenthesedSelect`, `Unsupported set operation: ExceptOp (only
    * UNION / UNION ALL are supported)`, `IN subqueries not supported (got
    * ParenthesedSelect)`, `Unsupported SELECT shape: Values`, `LIMIT must be
    * an integer literal, got SignedExpression`. */
  @Test def aConstructTheBinderDoesNotImplementIsRefusedByName(): Unit = {
    val cat = messageCatalog()
    val joinIt = "name the subquery in a WITH clause and JOIN it"
    val selectFromIt = "name it in a WITH clause and select from it, or JOIN it"
    val unionOnly = "only UNION and UNION ALL are supported"
    val asSelects = "write each row as a SELECT and combine them with UNION ALL"
    val refusals = Seq(
      "SELECT a FROM t WHERE EXISTS (SELECT 1 FROM u)" -> s"EXISTS is not supported; $joinIt",
      "SELECT a FROM t WHERE a = ANY (SELECT a FROM u)" -> s"ANY (subquery) is not supported; $joinIt",
      // Over a list JSqlParser reads the word as a call: `Unknown function 'ALL(int,int)'` (plans/testing/28).
      "SELECT a FROM t WHERE a > ALL (1, 2)" ->
        "ALL (a list of values) is not supported; compare with each value and join the comparisons with AND",
      "SELECT a FROM t WHERE a = ANY (1, 2)" -> ("ANY (a list of values) is not supported; write IN (...) for = ANY, " +
        "or compare with each value and join the comparisons with OR"),
      "SELECT a FROM t WHERE a <> SOME (1)" -> ("SOME (a list of values) is not supported; write IN (...) for = SOME, " +
        "or compare with each value and join the comparisons with OR"),
      "SELECT a FROM t WHERE a IN (SELECT a FROM u)" -> s"IN with a subquery is not supported; $joinIt",
      "SELECT (SELECT 1) AS x FROM t" -> s"A subquery is not supported; $selectFromIt",
      "SELECT a FROM t WHERE a IN b" -> "IN takes a list of values in parentheses",
      "SELECT a FROM t WHERE a IS DISTINCT FROM b" -> "IS DISTINCT FROM is not supported; compare with = and IS NULL",
      "SELECT a FROM t WHERE a IS NOT DISTINCT FROM b" ->
        "IS NOT DISTINCT FROM is not supported; compare with = and IS NULL",
      "SELECT id FROM flags WHERE f IS TRUE" -> "IS TRUE is not supported",
      "SELECT id FROM flags WHERE f IS NOT FALSE" -> "IS NOT FALSE is not supported",
      "SELECT INTERVAL '1' DAY AS x FROM t" -> "INTERVAL is not supported",
      "SELECT a FROM t WHERE a = ?" -> "A query parameter is not supported; write the value in the query",
      "SELECT a FROM t WHERE a = :x" -> "A query parameter is not supported; write the value in the query",
      "SELECT ARRAY[1, 2] AS x FROM t" -> "An array is not supported",
      "SELECT X'0A' AS x FROM t" -> "A hexadecimal literal is not supported",
      "SELECT a FROM t WHERE (a, b) = (b, a)" -> "A row value (a, b, ...) is not supported",
      "SELECT a DIV b AS x FROM t" -> "The DIV operator is not supported",
      "SELECT ~a AS x FROM t" -> "The ~ operator is not supported",
      "SELECT a FROM t WHERE s ~ 'x'" ->
        "The ~ operator is not supported; the engine has no regular-expression matching",
      "SELECT ABS(*) AS x FROM t" -> "A star (*) is not supported; only COUNT(*) and the SELECT list take one",
      "SELECT * FROM (SELECT a FROM t) x" -> s"A subquery in FROM is not supported; $selectFromIt",
      "SELECT t.a FROM (t JOIN u ON t.a = u.a)" ->
        "A parenthesized join in FROM is not supported; write the joins without the parentheses",
      "SELECT a FROM (t) x" ->
        "A parenthesized table in FROM is not supported; write the table without the parentheses",
      "SELECT * FROM (VALUES (1)) v" -> s"VALUES in FROM is not supported; $asSelects",
      "SELECT * FROM t, LATERAL (SELECT 1) x" -> "LATERAL in FROM is not supported",
      "VALUES (1)" -> s"VALUES is not supported; $asSelects",
      "TABLE t" -> "A TABLE statement is not supported; write SELECT * FROM the table",
      "SELECT a FROM t EXCEPT SELECT a FROM u" -> s"EXCEPT is not supported; $unionOnly",
      "SELECT a FROM t INTERSECT SELECT a FROM u" -> s"INTERSECT is not supported; $unionOnly",
      "SELECT a FROM t MINUS SELECT a FROM u" -> s"MINUS is not supported; $unionOnly",
      "SELECT a FROM t LIMIT -1" -> "LIMIT must be a non-negative integer literal",
      "SELECT a FROM t LIMIT a" -> "LIMIT must be a non-negative integer literal",
      "SELECT a FROM t OFFSET 1.5" -> "OFFSET must be a non-negative integer literal",
      "SELECT a FROM t FETCH FIRST a ROWS ONLY" -> "FETCH FIRST must be a non-negative integer literal")
    refusals.foreach { case (sql, message) => assertEquals(sql, message, bindRejection(sql, cat)) }
  }

  /** A refused node is never rendered with JSqlParser's `toString`, which
    * throws for a ROW-type CAST. Under `IS FALSE`, which the rejection pass
    * does not audit, such a CAST was rendered by the binder's refusal, and
    * by the text it matches GROUP BY keys, aggregates and windows with, so
    * each query below threw a `NullPointerException` naming `ColDataType`. */
  @Test def aRefusedNodeIsNotRenderedThroughTheParser(): Unit = {
    val cat = messageCatalog()
    val row = "CAST(a AS ROW(x INT))"
    Seq(
      s"SELECT a FROM t WHERE $row IS FALSE" -> "IS FALSE",
      s"SELECT $row IS FALSE FROM t" -> "IS FALSE",
      s"SELECT a, COUNT(*) AS c FROM t GROUP BY a HAVING $row IS FALSE" -> "IS FALSE",
      s"SELECT COUNT(*) AS c FROM t GROUP BY $row IS TRUE" -> "IS TRUE",
      s"SELECT a FROM t ORDER BY $row IS TRUE" -> "IS TRUE",
      s"SELECT a, COUNT(*) AS c FROM t GROUP BY a ORDER BY $row IS TRUE" -> "IS TRUE",
      s"SELECT SUM($row IS TRUE) OVER () FROM t" -> "IS TRUE"
    ).foreach { case (sql, construct) => assertEquals(sql, s"$construct is not supported", bindRejection(sql, cat)) }
  }

  /** A failure inside an operator that fans out over the pool reaches the
    * caller as itself. It arrived as the pool's `ExecutionException`, whose
    * message was the chain of class names (`java.lang.IllegalArgumentException:
    * java.lang.IllegalArgumentException: Cannot cast 'x' to int`), and an
    * exception whose class has no constructor taking a cause arrived as a
    * copy with no message at all: the decimal overflow below was
    * `ExecutionException: java.lang.ArithmeticException`. */
  @Test def aFailureInAPooledOperatorReachesTheCallerAsItself(): Unit = {
    val cat = messageCatalog()
    for (sql <- Seq(
        "SELECT SUM(CAST(s AS INT)) AS v FROM t",
        "SELECT DISTINCT CAST(s AS INT) AS v FROM t",
        "SELECT a FROM t ORDER BY CAST(s AS INT)",
        "SELECT t.a FROM t JOIN u ON CAST(t.s AS INT) = u.a")) {
      thrownBy(sql, cat) match {
        case e: IllegalArgumentException => assertEquals(sql, "Cannot cast 'x' to int", e.getMessage)
        case other => throw new AssertionError(s"$sql threw $other", other)
      }
    }
    val overflow = "Decimal overflow: 9999999999999999999800000000000000000001.000000000000000000000000000000000000 " +
      "does not fit decimal(38,6)"
    for (sql <- Seq("SELECT SUM(b * b) AS v FROM d", "SELECT b FROM d ORDER BY b * b")) {
      thrownBy(sql, cat) match {
        case e: ArithmeticException => assertEquals(sql, overflow, e.getMessage)
        case other => throw new AssertionError(s"$sql threw $other", other)
      }
    }
  }

  /** A column outside GROUP BY and every aggregate is refused by the rule it
    * breaks. The message listed the aggregate's output, slot names and all
    * (`Unknown column 'a'. Available: [_agg0]`, or `Available: []` with no
    * aggregate in the SELECT list). A GROUP BY key written another way is
    * that key: `SELECT t.a ... GROUP BY a` was `Unknown column 't.a'.
    * Available: [a, _agg0]`. */
  @Test def anUngroupedColumnIsRefusedByTheRule(): Unit = {
    val cat = messageCatalog()
    def rule(column: String) = s"Column '$column' must appear in GROUP BY or inside an aggregate"
    assertEquals(rule("a"), bindRejection("SELECT a, COUNT(*) AS c FROM t", cat))
    assertEquals(rule("a"), bindRejection("SELECT COUNT(*) AS c FROM t HAVING a > 1", cat))
    assertEquals(rule("a"), bindRejection("SELECT a FROM t WHERE a = 1 HAVING a = 1", cat))
    assertEquals(rule("b"), bindRejection("SELECT a, b FROM t GROUP BY a", cat))
    assertEquals(rule("b"), bindRejection("SELECT a, COUNT(*) AS c FROM t GROUP BY a ORDER BY b", cat))
    assertEquals(rule("b"), bindRejection("SELECT a, RANK() OVER (ORDER BY b) AS r FROM t GROUP BY a", cat))
    assertEquals(rule("u.a"), bindRejection("SELECT u.a, COUNT(*) AS c FROM t JOIN u ON t.a = u.a GROUP BY t.a", cat))
    // A column the input does not have is unknown among the input's columns.
    assertEquals("Unknown column 'x'. Available: [t.a, t.b, t.s]",
      bindRejection("SELECT x, COUNT(*) AS c FROM t GROUP BY a", cat))
    def rows(sql: String): Seq[Seq[Any]] = {
      val q = SqlEngine.execute(sql, cat)
      collectAllRows(q).map(r => q.schema.fieldNames.map(r))
    }
    assertEquals(Seq(Seq(1, 1L), Seq(2, 2L), Seq(3, 1L)),
      rows("SELECT t.a, COUNT(*) AS c FROM t GROUP BY a ORDER BY t.a"))
    assertEquals(Seq(Seq(null, 1L), Seq("7", 2L), Seq("X", 1L)),
      rows("SELECT UPPER(t.s) AS us, COUNT(*) AS c FROM t GROUP BY s ORDER BY 1"))
  }

  /** Two bound expressions are the same expression when they are written
    * alike, a literal the same as another of its type with the same bits,
    * every NaN one (decision 1 of plans/testing/28). They were compared as
    * case classes, a boxed number by `=`: a NaN is not itself there, so
    * `GROUP BY s = 'NaN'` refused its own SELECT item, `GROUP BY 1` too, and
    * -0.0 is 0.0, so a SELECT item read a GROUP BY key it was not, and an
    * aggregate or a window spelled with the other zero read the first's
    * slot and printed its zero. */
  @Test def anExpressionIsTheSameAsOneWrittenAlikeItsNaNsAndZerosIncluded(): Unit = {
    val cat = scalaView(DataType.DoubleType, 1.5, Double.NaN, 2.5, null, -0.0, 0.0)
    def rows(sql: String): Seq[Seq[String]] = {
      val q = SqlEngine.execute(sql, cat)
      collectAllRows(q).map(r => q.schema.fieldNames.map(n => String.valueOf(r(n))))
    }
    val byNaN = Seq(Seq("null", "1"), Seq("false", "4"), Seq("true", "1"))
    assertEquals(byNaN, rows("SELECT s = 'NaN' AS k, COUNT(*) AS n FROM v GROUP BY s = 'NaN' ORDER BY k"))
    assertEquals(byNaN, rows("SELECT s = 'NaN' AS k, COUNT(*) AS n FROM v GROUP BY 1 ORDER BY 1"))
    // Through ORDER BY, HAVING and a window's PARTITION BY.
    assertEquals(byNaN, rows("SELECT s = 'NaN' AS k, COUNT(*) AS n FROM v GROUP BY s = 'NaN' ORDER BY s = 'NaN'"))
    assertEquals(Seq(Seq("true", "1")),
      rows("SELECT s = 'NaN' AS k, COUNT(*) AS n FROM v GROUP BY s = 'NaN' HAVING s = 'NaN'"))
    assertEquals(byNaN, rows("SELECT s = 'NaN' AS k, SUM(COUNT(*)) OVER (PARTITION BY s = 'NaN') AS n FROM v " +
      "GROUP BY s = 'NaN' ORDER BY k"))
    assertEquals(Seq(Seq("NaN", "2")),
      rows("SELECT COALESCE(s, CAST('NaN' AS DOUBLE)) AS k, COUNT(*) AS n FROM v " +
        "GROUP BY COALESCE(s, CAST('NaN' AS DOUBLE)) HAVING COALESCE(s, CAST('NaN' AS DOUBLE)) > 3"))
    // A SELECT item, an ORDER BY key or a window's key with the other zero
    // is another expression, which reads s outside the GROUP BY key.
    val rule = "Column 's' must appear in GROUP BY or inside an aggregate"
    assertEquals(rule, bindRejection(
      "SELECT COALESCE(s, '-0.0') AS k, COUNT(*) AS n FROM v GROUP BY COALESCE(s, '0.0')", cat))
    assertEquals(rule, bindRejection(
      "SELECT COUNT(*) AS n FROM v GROUP BY COALESCE(s, '0.0') ORDER BY COALESCE(s, '-0.0')", cat))
    assertEquals(rule, bindRejection(
      "SELECT SUM(COUNT(*)) OVER (PARTITION BY COALESCE(s, '-0.0')) AS w FROM v GROUP BY COALESCE(s, '0.0')", cat))
    // An aggregate and a window spelled with each zero are two, each with its own value.
    assertEquals(Seq(Seq("-0.0", "0.0")),
      rows("SELECT MAX(COALESCE(s, '-0.0')) AS a, MAX(COALESCE(s, '0.0')) AS b FROM v WHERE s IS NULL"))
    assertEquals(Seq(Seq("-0.0", "0.0")),
      rows("SELECT MAX(COALESCE(s, '-0.0')) OVER () AS a, MAX(COALESCE(s, '0.0')) OVER () AS b FROM v " +
        "WHERE s IS NULL"))
  }

  /** A window function in a grouped query reads the groups' aggregates.
    * `SUM(COUNT(*)) OVER ()` threw `NoSuchElementException: key not found:
    * count(*)` unless the SELECT list held `COUNT(*)` too, and so did an
    * aggregate in a window's ORDER BY: the aggregates were collected from
    * everything but the window. */
  @Test def aWindowInAGroupedQueryReadsTheGroupsAggregates(): Unit = {
    val cat = messageCatalog() // t.a is 1, 2, 2, 3
    def rows(sql: String): Seq[Seq[Any]] = {
      val q = SqlEngine.execute(sql, cat)
      collectAllRows(q).map(r => q.schema.fieldNames.map(r))
    }
    assertEquals(Seq(Seq(1, 4L), Seq(2, 4L), Seq(3, 4L)),
      rows("SELECT a, SUM(COUNT(*)) OVER () AS w FROM t GROUP BY a ORDER BY a"))
    assertEquals(Seq(Seq(1, 2L), Seq(2, 1L), Seq(3, 2L)),
      rows("SELECT a, RANK() OVER (ORDER BY COUNT(*) DESC) AS r FROM t GROUP BY a ORDER BY a"))
  }

  /** CAST of a BOOLEAN to FLOAT or DOUBLE is 1 or 0, as CAST to INT already
    * was. It threw `NumberFormatException: For input string: "true"` on its
    * first row. */
  @Test def aBooleanCastsToANumberAsOneOrZero(): Unit = {
    val cat = messageCatalog()
    assertEquals((DataType.DoubleType, Seq(1.0, 0.0, null)),
      typedColumn("SELECT id, CAST(f AS DOUBLE) AS v FROM flags ORDER BY id", cat))
    assertEquals((DataType.FloatType, Seq(1.0f, 0.0f, null)),
      typedColumn("SELECT id, CAST(f AS FLOAT) AS v FROM flags ORDER BY id", cat))
    assertEquals((DataType.IntType, Seq(1, 0, null)),
      typedColumn("SELECT id, CAST(f AS INT) AS v FROM flags ORDER BY id", cat))
    assertEquals(Seq(1.0), column("SELECT CAST(TRUE AS DOUBLE) AS v FROM flags WHERE id = 1", cat, "v"))
    assertEquals(Seq(0.0f), column("SELECT CAST(FALSE AS FLOAT) AS v FROM flags WHERE id = 1", cat, "v"))
  }

  /** ROLLUP and CUBE in GROUP BY are refused as the groupings they are, with
    * the advice GROUPING SETS gives. JSqlParser parses both as calls, and the
    * message was `Unknown function 'ROLLUP(int)'`. Outside GROUP BY a call to
    * ROLLUP is still an unknown function. */
  @Test def rollupAndCubeAreRefusedAsGroupings(): Unit = {
    val cat = messageCatalog()
    val rollup =
      "GROUP BY ROLLUP (...) is not supported; GROUP BY each level separately and combine the results with UNION ALL"
    assertEquals(rollup, bindRejection("SELECT a, COUNT(*) AS c FROM t GROUP BY ROLLUP(a)", cat))
    assertEquals(rollup, bindRejection("SELECT a, b, COUNT(*) AS c FROM t GROUP BY a, ROLLUP(b)", cat))
    assertEquals("GROUP BY CUBE (...) is not supported; GROUP BY each combination separately and combine the " +
      "results with UNION ALL", bindRejection("SELECT a, b, COUNT(*) AS c FROM t GROUP BY CUBE(a, b)", cat))
    assertEquals("Unknown function 'ROLLUP(int)'", bindRejection("SELECT ROLLUP(a) AS r FROM t", cat))
  }

  // ---------------------------------------------------------------------------
  // Arguments a function or a condition cannot take (plans/robustness/11)
  //
  // Each of these bound over any type, and then failed part-way through the
  // rows or answered wrong. The comment on each test records what it did.
  // ---------------------------------------------------------------------------

  /** `t` holds every kind of value the checks tell apart, its first row a
    * value of each and its second NULL throughout; `u` is a table to join. */
  private def argumentCatalog(): Catalog = {
    val c = new Catalog
    val t = Schema(Vector(Field("id", DataType.IntType), Field("i", DataType.IntType), Field("n", DataType.LongType),
      Field("x", DataType.DoubleType), Field("s", DataType.StringType), Field("f", DataType.BooleanType),
      Field("d", DataType.DateType), Field("ts", DataType.TimestampType), Field("b", DataType.BinaryType),
      Field("k", DataType.DecimalType(9, 2))))
    c.register("t", memView(t, Seq(Seq(
      Array[Any](1, 2, 3000000000L, 2.567, "abc", true, java.time.LocalDate.parse("2024-01-01"),
        java.time.Instant.parse("2024-01-01T05:00:00Z"), bytes(1), dec("1.25")),
      Array[Any](2, null, null, null, null, null, null, null, null, null)))))
    val u = Schema(Vector(Field("id", DataType.IntType), Field("i", DataType.IntType)))
    c.register("u", memView(u, Seq(Seq(Array[Any](1, 10), Array[Any](2, 20)))))
    c
  }

  /** SUM, AVG and the statistics add their values up, so each takes a
    * number, as an aggregate, with DISTINCT and as a window. Over text, a
    * boolean, a date, a timestamp or a byte array each threw a
    * `ClassCastException` on its first row. */
  @Test def anAggregateThatAddsUpTakesANumber(): Unit = {
    val cat = argumentCatalog()
    val text = "CAST it to a number"
    Seq(
      "SELECT SUM(s) AS v FROM t" -> s"SUM on STRING is not supported; $text",
      "SELECT AVG(ts) AS v FROM t" -> "AVG on TIMESTAMP is not supported; a timestamp is not a number",
      "SELECT SUM(b) AS v FROM t" -> "SUM on BINARY is not supported; a byte array is not a number",
      "SELECT SUM(f) AS v FROM t" -> "SUM on BOOLEAN is not supported; CAST it to INT for 1 and 0",
      "SELECT AVG(d) AS v FROM t" -> "AVG on DATE is not supported; a date is not a number",
      "SELECT SUM(DISTINCT s) AS v FROM t" -> s"SUM on STRING is not supported; $text",
      "SELECT AVG(DISTINCT d) AS v FROM t" -> "AVG on DATE is not supported; a date is not a number",
      "SELECT STDDEV(s) AS v FROM t" -> s"STDDEV on STRING is not supported; $text",
      "SELECT VAR_POP(d) AS v FROM t" -> "VAR_POP on DATE is not supported; a date is not a number",
      "SELECT COVAR_SAMP(i, s) AS v FROM t" -> s"COVAR_SAMP on STRING is not supported; $text",
      "SELECT CORR(ts, i) AS v FROM t" -> "CORR on TIMESTAMP is not supported; a timestamp is not a number",
      "SELECT id, SUM(s) OVER () AS v FROM t" -> s"SUM on STRING is not supported; $text",
      "SELECT id, AVG(d) OVER (PARTITION BY id) AS v FROM t" -> "AVG on DATE is not supported; a date is not a number",
      "SELECT id, STDDEV_POP(f) OVER () AS v FROM t" -> "STDDEV_POP on BOOLEAN is not supported; CAST it to INT for 1 and 0"
    ).foreach { case (sql, message) => assertEquals(sql, message, bindRejection(sql, cat)) }
    // A number of every kind adds up, and NULL is no value to add.
    val q = SqlEngine.execute("SELECT SUM(i) AS a, SUM(n) AS b, SUM(x) AS c, SUM(k) AS e, SUM(NULL) AS z FROM t", cat)
    assertEquals(Seq(Map("a" -> 2L, "b" -> 3000000000L, "c" -> 2.567, "e" -> dec("1.25"), "z" -> null)), collectAllRows(q))
    assertEquals(Seq(2.0, 2.0), column("SELECT AVG(i) OVER () AS v FROM t", cat, "v"))
  }

  /** The math functions compute on a number. Over text or a date each threw a
    * `ClassCastException` on its first row, and `ABS`, which keeps its
    * argument's type, answered NULL on every row of a date, a string or a
    * boolean. */
  @Test def aMathFunctionTakesANumber(): Unit = {
    val cat = argumentCatalog()
    val text = "CAST it to a number"
    val date = "a date is not a number"
    Seq(
      "ABS(d)" -> s"ABS on DATE is not supported; $date",
      "ABS(s)" -> s"ABS on STRING is not supported; $text",
      "ABS(f)" -> "ABS on BOOLEAN is not supported; CAST it to INT for 1 and 0",
      "ABS(b)" -> "ABS on BINARY is not supported; a byte array is not a number",
      "ROUND(s)" -> s"ROUND on STRING is not supported; $text",
      "ROUND(ts, 1)" -> "ROUND on TIMESTAMP is not supported; a timestamp is not a number",
      "FLOOR(d)" -> s"FLOOR on DATE is not supported; $date",
      "CEIL(s)" -> s"CEIL on STRING is not supported; $text",
      "TRUNC(s)" -> s"TRUNC on STRING is not supported; $text",
      "SQRT('4')" -> s"SQRT on STRING is not supported; $text",
      "EXP(d)" -> s"EXP on DATE is not supported; $date",
      "LN(f)" -> "LN on BOOLEAN is not supported; CAST it to INT for 1 and 0",
      "LOG(i, s)" -> s"LOG on STRING is not supported; $text",
      "POWER(s, 2)" -> s"POWER on STRING is not supported; $text",
      "ATAN2(i, d)" -> s"ATAN2 on DATE is not supported; $date",
      "SIN(s)" -> s"SIN on STRING is not supported; $text",
      "SIGN(s)" -> s"SIGN on STRING is not supported; $text",
      "DEGREES(d)" -> s"DEGREES on DATE is not supported; $date"
    ).foreach { case (call, message) => assertEquals(call, message, bindRejection(s"SELECT $call AS v FROM t", cat)) }
    // A number of every kind: a DECIMAL keeps its type under ABS, and is a
    // DECIMAL rounded under FLOOR, CEIL, ROUND and TRUNC (plans/robustness/19);
    // the rest read it as a DOUBLE.
    assertEquals((DataType.DecimalType(9, 2), Seq(dec("1.25"), null)), typedColumn("SELECT ABS(-k) AS v FROM t", cat))
    assertEquals(Seq(2.0, null), column("SELECT SQRT(i * 2) AS v FROM t", cat, "v"))
    assertEquals((DataType.DecimalType(8, 0), Seq(dec("1"), null)), typedColumn("SELECT FLOOR(k) AS v FROM t", cat))
  }

  /** A scale, a position, a length or a seed counts, so it is an INT or a
    * BIGINT. A text one threw a `ClassCastException` on the first row, and
    * one with a fraction was cut short without a word: `ROUND(x, 1.5)`
    * rounded to one place. `ROUND` took any number of arguments and ignored
    * all but two. */
  @Test def aScalePositionLengthOrSeedIsAnInteger(): Unit = {
    val cat = argumentCatalog()
    Seq(
      "ROUND(x, 1.5)" -> "ROUND's scale must be an integer, not DOUBLE; CAST it to INT",
      "TRUNC(x, k)" -> "TRUNC's scale must be an integer, not DECIMAL(9,2); CAST it to INT",
      "SUBSTRING(s, 'x')" -> "SUBSTRING's position must be an integer, not STRING; CAST it to INT",
      "SUBSTRING(s, 1.9)" -> "SUBSTRING's position must be an integer, not DOUBLE; CAST it to INT",
      "SUBSTRING(s, 1, d)" -> "SUBSTRING's length must be an integer, not DATE",
      "RAND(s)" -> "RAND's seed must be an integer, not STRING; CAST it to INT",
      "RAND(2.5)" -> "RAND's seed must be an integer, not DOUBLE; CAST it to INT",
      "ROUND(x, 1, 2)" -> "Unknown function 'ROUND(double,int,int)'"
    ).foreach { case (call, message) => assertEquals(call, message, bindRejection(s"SELECT $call AS v FROM t", cat)) }
    // An INT or a BIGINT, written or a column.
    assertEquals(Seq(2.57, null), column("SELECT ROUND(x, i) AS v FROM t", cat, "v"))
    assertEquals(Seq(2.6, null), column("SELECT ROUND(x, CAST(1 AS BIGINT)) AS v FROM t", cat, "v"))
    assertEquals(Seq("bc", null), column("SELECT SUBSTRING(s, i) AS v FROM t", cat, "v"))
  }

  /** A NULL scale, position, length or seed is NULL, as a NULL value is: what
    * SQL answers, and what TRUNC already did. `ROUND`'s and `SUBSTRING`'s
    * threw a `NullPointerException`, a NULL written in the query on every row
    * and a NULL in a column on the rows it was NULL, and so did `RAND`'s. */
  @Test def aNullScalePositionLengthOrSeedIsNull(): Unit = {
    val cat = argumentCatalog()
    def v(call: String): Seq[Any] = column(s"SELECT $call AS v FROM t ORDER BY id", cat, "v")
    assertEquals(Seq(null, null), v("ROUND(x, NULL)"))
    assertEquals(Seq(1.25, null), v("ROUND(1.25, i)"))
    assertEquals(Seq(null, null), v("TRUNC(x, NULL)"))
    assertEquals(Seq(null, null), v("SUBSTRING('abc', NULL)"))
    assertEquals(Seq("bc", null), v("SUBSTRING('abc', i)"))
    assertEquals(Seq("ab", null), v("SUBSTRING('abc', 1, i)"))
    assertEquals(Seq(null, null), v("RAND(NULL)"))
    val seeded = v("RAND(i)")
    assertEquals(new java.util.Random(2).nextDouble(), seeded.head)
    assertNull(seeded(1))
    // As sort keys too, where a NULL sorts first.
    assertEquals(Seq(2, 1), column("SELECT id FROM t ORDER BY ROUND(x, NULL), SUBSTRING(s, i), id", cat, "id"))
  }

  /** A position or a length past an INT's range is the BIGINT it is. It was
    * cut to an INT, which wrapped 3000000000 round to a negative position, so
    * `SUBSTRING` answered the whole string, and 4294967297 to a length of 1. */
  @Test def aPositionOrLengthPastAnIntIsTheBigintItIs(): Unit = {
    val cat = argumentCatalog()
    def v(call: String): Seq[Any] = column(s"SELECT $call AS v FROM t ORDER BY id", cat, "v")
    assertEquals(Seq("", null), v("SUBSTRING(s, 3000000000)"))
    assertEquals(Seq("", null), v("SUBSTRING(s, n)"))
    assertEquals(Seq("abc", null), v("SUBSTRING(s, 1, 4294967297)"))
    assertEquals(Seq("bc", null), v("SUBSTRING(s, 2, n)"))
  }

  /** Every condition is a BOOLEAN, or NULL. A join's ON and IF's condition
    * that was not one threw a `ClassCastException` on the first row; every
    * other condition read its value as one, a number as TRUE where it was not
    * 0, text as `'true'` or `'false'` (and failed on other text while
    * running), a date or a timestamp as FALSE, so `WHERE d` kept no rows. */
  @Test def everyConditionIsABoolean(): Unit = {
    val cat = argumentCatalog()
    val number = "compare it with a value, or CAST it to BOOLEAN for TRUE where it is not 0"
    val value = "compare it with a value"
    Seq(
      "SELECT id FROM t WHERE i" -> s"WHERE takes a BOOLEAN, not INT; $number",
      "SELECT id FROM t WHERE d" -> s"WHERE takes a BOOLEAN, not DATE; $value",
      "SELECT id FROM t WHERE s" ->
        s"WHERE takes a BOOLEAN, not STRING; $value, or CAST it to BOOLEAN to read 'true' and 'false'",
      "SELECT id FROM t WHERE 'true'" -> "WHERE takes a BOOLEAN, not STRING; write TRUE or FALSE",
      "SELECT id FROM t WHERE b" -> s"WHERE takes a BOOLEAN, not BINARY; $value",
      "SELECT i, COUNT(*) AS c FROM t GROUP BY i HAVING COUNT(*)" -> s"HAVING takes a BOOLEAN, not LONG; $number",
      "SELECT t.id FROM t JOIN u ON t.i" -> s"ON takes a BOOLEAN, not INT; $number",
      "SELECT t.id FROM t JOIN u ON t.id = u.id AND t.ts" -> s"AND takes a BOOLEAN, not TIMESTAMP; $value",
      "SELECT IF(s, 1, 0) AS v FROM t" ->
        s"IF takes a BOOLEAN, not STRING; $value, or CAST it to BOOLEAN to read 'true' and 'false'",
      "SELECT CASE WHEN x THEN 1 END AS v FROM t" -> s"CASE WHEN takes a BOOLEAN, not DOUBLE; $number",
      "SELECT COUNT_IF(i) AS v FROM t" -> s"COUNT_IF takes a BOOLEAN, not INT; $number",
      "SELECT id, COUNT_IF(k) OVER () AS v FROM t" -> s"COUNT_IF takes a BOOLEAN, not DECIMAL(9,2); $number",
      "SELECT id FROM t WHERE NOT i" -> s"NOT takes a BOOLEAN, not INT; $number",
      "SELECT id FROM t WHERE f OR n" -> s"OR takes a BOOLEAN, not LONG; $number"
    ).foreach { case (sql, message) => assertEquals(sql, message, bindRejection(sql, cat)) }
    // NULL is the unknown truth value wherever a condition sits. IF's threw a
    // ClassCastException on the vector path.
    assertEquals(Seq(2, 2), column("SELECT IF(NULL, 1, 2) AS v FROM t", cat, "v"))
    assertEquals(Nil, column("SELECT id FROM t WHERE NULL", cat, "id"))
    assertEquals(Nil, column("SELECT t.id FROM t JOIN u ON NULL", cat, "id"))
    assertEquals(Seq(2, 2), column("SELECT CASE WHEN NULL THEN 1 ELSE 2 END AS v FROM t", cat, "v"))
    assertEquals(Seq(0L), column("SELECT COUNT_IF(NULL) AS v FROM t", cat, "v"))
    // A BOOLEAN, and the comparison or CAST a refusal names.
    assertEquals(Seq(1), column("SELECT id FROM t WHERE f", cat, "id"))
    assertEquals(Seq(1), column("SELECT id FROM t WHERE CAST(i AS BOOLEAN)", cat, "id"))
    assertEquals(Seq(1), column("SELECT t.id FROM t JOIN u ON t.id = u.id AND t.f", cat, "id"))
    assertEquals(Seq("y", "n"), column("SELECT IF(i <> 0, 'y', 'n') AS v FROM t ORDER BY id", cat, "v"))
  }

  /** Only text is read as text. `LIKE`, `||`, `CONCAT` and the string
    * functions read any other value as the text Java prints for it:
    * `LENGTH(i)` counted digits, `i LIKE '2%'` matched 2 and 20, and a DOUBLE
    * was read as `1.0E10`. A CAST to STRING says so. */
  @Test def onlyTextIsReadAsText(): Unit = {
    val cat = argumentCatalog()
    val cast = "is not supported; CAST it to STRING"
    Seq(
      "SELECT LENGTH(i) AS v FROM t" -> s"LENGTH on INT $cast",
      "SELECT UPPER(d) AS v FROM t" -> s"UPPER on DATE $cast",
      "SELECT LOWER(f) AS v FROM t" -> s"LOWER on BOOLEAN $cast",
      "SELECT TRIM(x) AS v FROM t" -> s"TRIM on DOUBLE $cast",
      "SELECT SUBSTRING(k, 1) AS v FROM t" -> s"SUBSTRING on DECIMAL(9,2) $cast",
      "SELECT CONCAT('id-', id) AS v FROM t" -> s"CONCAT on INT $cast",
      "SELECT 'id-' || id AS v FROM t" -> s"|| on INT $cast",
      "SELECT ts || 'x' AS v FROM t" -> s"|| on TIMESTAMP $cast",
      "SELECT id FROM t WHERE i LIKE '2%'" -> s"LIKE on INT $cast",
      "SELECT id FROM t WHERE s LIKE i" -> s"LIKE on INT $cast",
      "SELECT id FROM t WHERE d ILIKE '2024%'" -> s"ILIKE on DATE $cast"
    ).foreach { case (sql, message) => assertEquals(sql, message, bindRejection(sql, cat)) }
    // Through the CAST each names; NULL takes any type.
    assertEquals(Seq("id-1", "id-2"), column("SELECT 'id-' || CAST(id AS STRING) AS v FROM t ORDER BY id", cat, "v"))
    assertEquals(Seq(1, null), column("SELECT LENGTH(CAST(i AS STRING)) AS v FROM t ORDER BY id", cat, "v"))
    assertEquals(Seq(1), column("SELECT id FROM t WHERE CAST(i AS STRING) LIKE '2%'", cat, "id"))
    assertEquals(Seq(null, null), column("SELECT NULL || s AS v FROM t", cat, "v"))
    assertEquals(Seq(null, null), column("SELECT UPPER(NULL) AS v FROM t", cat, "v"))
  }

  /** `ROUND` and `TRUNC` answer at the edges of a double. `ROUND` multiplied
    * its value out into a long, which clamps past 2^63, so `ROUND(1e10, 10)`
    * was 922337203.6854776 and an infinity 9.2e18, and it read NaN as 0; a
    * scale past a double's range made `ROUND` 0 and `TRUNC` NaN, and one too
    * negative made both NaN. Ordinary rounding is as it was. */
  @Test def roundAndTruncAnswerAtTheEdges(): Unit = {
    val cat = argumentCatalog()
    def any(call: String): Any = column(s"SELECT $call AS v FROM t WHERE id = 1", cat, "v").head
    def v(call: String): Double = any(call).asInstanceOf[Double]
    assertEquals(1.0e10, v("ROUND(10000000000.0, 10)"), 0.0)
    assertEquals(123456789012.0, v("ROUND(123456789012.0, 8)"), 0.0)
    // An INT keeps its type (plans/robustness/19).
    assertEquals(5, any("ROUND(5, 400)"))
    assertEquals(0, any("ROUND(5, -400)"))
    assertEquals(Double.PositiveInfinity, v("ROUND(CAST('Infinity' AS DOUBLE))"), 0.0)
    assertTrue(v("ROUND(CAST('NaN' AS DOUBLE), 2)").isNaN)
    assertEquals(1.5, v("TRUNC(1.5, 400)"), 0.0)
    assertEquals(0, any("TRUNC(5, -400)"))
    assertEquals(2.567, v("TRUNC(x, n)"), 0.0)
    assertEquals(Double.NegativeInfinity, v("TRUNC(CAST('-Infinity' AS DOUBLE), 2)"), 0.0)
    // Half away from zero for ROUND; toward zero for TRUNC.
    assertEquals(3.0, v("ROUND(2.5)"), 0.0)
    assertEquals(-3.0, v("ROUND(-2.5)"), 0.0)
    assertEquals(2.57, v("ROUND(x, 2)"), 0.0)
    assertEquals(2.56, v("TRUNC(x, 2)"), 0.0)
    assertEquals(-2.56, v("TRUNC(-x, 2)"), 0.0)
  }

  // ---------------------------------------------------------------------------
  // Text the parser accepts and the binder never sees (plans/robustness/12)
  //
  // Each of these bound with part of what the query says missing from the AST
  // the binder walks, and answered a question the text does not ask. The
  // comment on each test records what it did.
  // ---------------------------------------------------------------------------

  /** `t` holds five rows and `u` two, which match two of `t`'s; `flags` a
    * TRUE, a FALSE and a NULL; `pages` has columns named like two clauses. */
  private def textCatalog(): Catalog = {
    val c = new Catalog
    val t = Schema(Vector(Field("a", DataType.IntType), Field("b", DataType.IntType), Field("s", DataType.StringType)))
    c.register("t", memView(t, Seq(Seq(Array[Any](1, 10, "x"), Array[Any](2, 20, "y"), Array[Any](3, 30, "z"),
      Array[Any](4, 40, "w"), Array[Any](5, 50, "v")))))
    val u = Schema(Vector(Field("a", DataType.IntType), Field("b", DataType.IntType)))
    c.register("u", memView(u, Seq(Seq(Array[Any](1, 100), Array[Any](2, 200)))))
    val flags = Schema(Vector(Field("id", DataType.IntType), Field("f", DataType.BooleanType)))
    c.register("flags", memView(flags, Seq(Seq(Array[Any](1, true), Array[Any](2, false), Array[Any](3, null)))))
    val pages = Schema(Vector(Field("limit", DataType.IntType), Field("offset", DataType.IntType)))
    c.register("pages", memView(pages, Seq(Seq(Array[Any](10, 0), Array[Any](10, 10), Array[Any](10, 20)))))
    c
  }

  /** One statement runs. The parser stopped at the first `;` and nothing
    * read the rest: `SELECT a FROM t; SELECT b FROM t` returned `t.a`, and
    * `; DROP TABLE t` and `; garbage` ran too. */
  @Test def onlyOneStatementRuns(): Unit = {
    val cat = textCatalog()
    Seq("SELECT a FROM t; SELECT b FROM t", "SELECT a FROM t; garbage", "SELECT a FROM t; DROP TABLE t",
      "SELECT a FROM t;; SELECT b FROM t", "SELECT a FROM t; 'unclosed").foreach { sql =>
      assertEquals(sql, "Only one statement is supported; remove the text after ';'", bindRejection(sql, cat))
    }
    // A trailing `;`, more of them, a comment after one, and a `;` inside a
    // comment or a string are one statement.
    Seq("SELECT a FROM t ORDER BY a;", "SELECT a FROM t ORDER BY a ;; ", "SELECT a FROM t ORDER BY a; -- the end",
      "SELECT a FROM t /* ; */ ORDER BY a", "SELECT a FROM t ORDER BY a -- ; SELECT b FROM t"
    ).foreach(sql => assertEquals(sql, Seq(1, 2, 3, 4, 5), column(sql, cat, "a")))
    assertEquals(Seq("x;y"), column("SELECT 'x;y' AS v FROM t WHERE a = 1", cat, "v"))
  }

  /** A query's ORDER BY, LIMIT, OFFSET and FETCH each come once. Of two, the
    * parser kept the last: `ORDER BY a DESC ORDER BY a ASC LIMIT 1` returned
    * the smallest `a`, `LIMIT 1 LIMIT 2` two rows, `OFFSET 1 OFFSET 2`
    * skipped two. After the last arm of a UNION it gave the first LIMIT or
    * OFFSET to the arm, so `LIMIT 1 LIMIT 2` there kept one row of `u`. */
  @Test def aTailClauseComesOnce(): Unit = {
    val cat = textCatalog()
    def twice(clause: String) = s"$clause is written twice for one query; keep one"
    Seq(
      "SELECT a FROM t ORDER BY a DESC ORDER BY a ASC LIMIT 1" -> twice("ORDER BY"),
      "SELECT a FROM t ORDER BY a LIMIT 1 LIMIT 2" -> twice("LIMIT"),
      "SELECT a FROM t ORDER BY a LIMIT 1 OFFSET 2 LIMIT 3" -> twice("LIMIT"),
      "SELECT a FROM t ORDER BY a OFFSET 1 OFFSET 2" -> twice("OFFSET"),
      "SELECT a FROM t ORDER BY a FETCH FIRST 1 ROWS ONLY FETCH FIRST 3 ROWS ONLY" -> twice("FETCH"),
      "WITH q AS (SELECT a FROM t ORDER BY a LIMIT 1 LIMIT 2) SELECT * FROM q" -> twice("LIMIT"),
      "SELECT a FROM t UNION ALL SELECT a FROM u ORDER BY a DESC ORDER BY a ASC" -> twice("ORDER BY"),
      "SELECT a FROM t UNION ALL SELECT a FROM u LIMIT 1 LIMIT 2" -> twice("LIMIT"),
      "SELECT a FROM t UNION ALL SELECT a FROM u OFFSET 1 OFFSET 2" -> twice("OFFSET"),
      "(SELECT a FROM t UNION ALL SELECT a FROM u LIMIT 1 LIMIT 2)" -> twice("LIMIT")
    ).foreach { case (sql, message) => assertEquals(sql, message, bindRejection(sql, cat)) }
    // Each once, and columns named like the clauses, which count in neither.
    assertEquals(Seq(2, 3), column("SELECT a FROM t ORDER BY a LIMIT 2 OFFSET 1", cat, "a"))
    assertEquals(Seq(10, 20), column("SELECT offset FROM pages ORDER BY offset LIMIT 2 OFFSET 1", cat, "offset"))
    assertEquals(Seq(10), column("SELECT limit FROM pages WHERE offset = 0 LIMIT 1", cat, "limit"))
    // The parser puts this OFFSET on the last arm and the FETCH on the union:
    // one of each, both the union's.
    assertEquals(Seq(2, 1), column(
      "SELECT a FROM t UNION ALL SELECT a FROM u ORDER BY 1 DESC OFFSET 4 ROWS FETCH NEXT 2 ROWS ONLY", cat, "a"))
  }

  /** One WITH defines a name once. The second definition replaced the first:
    * `WITH q AS (SELECT a FROM t), q AS (SELECT b AS a FROM u) SELECT * FROM
    * q` returned `u.b`. A WITH inside a CTE body may reuse an outer name, as
    * standard SQL allows, and shadows it there. */
  @Test def aWithDefinesANameOnce(): Unit = {
    val cat = textCatalog()
    Seq(
      "WITH q AS (SELECT a FROM t), q AS (SELECT b AS a FROM u) SELECT * FROM q" -> "q",
      "WITH q AS (SELECT a FROM t), Q AS (SELECT b AS a FROM u) SELECT * FROM q" -> "Q",
      "WITH r AS (WITH q AS (SELECT a FROM t), q AS (SELECT a FROM u) SELECT a FROM q) SELECT a FROM r" -> "q"
    ).foreach { case (sql, name) =>
      assertEquals(sql, s"WITH defines '$name' twice; give each query its own name", bindRejection(sql, cat))
    }
    val shadowing = "WITH q AS (SELECT a FROM t), r AS (WITH q AS (SELECT b AS a FROM u) SELECT a FROM q) "
    assertEquals(Seq(100, 200), column(shadowing + "SELECT a FROM r ORDER BY a", cat, "a"))
    assertEquals(Seq(1, 2, 3, 4, 5), column(shadowing + "SELECT a FROM q ORDER BY a", cat, "a"))
  }

  /** A join takes the condition its kind takes: one ON for JOIN, INNER,
    * LEFT, RIGHT and FULL JOIN, none for CROSS JOIN and a table after a
    * comma. `t JOIN u` and `t LEFT JOIN u` each returned all ten pairs, a
    * CROSS JOIN or a comma with an ON ran as an inner join on it, and a
    * second ON was ANDed with the first. */
  @Test def aJoinTakesTheConditionItsKindTakes(): Unit = {
    val cat = textCatalog()
    val cross = "write CROSS JOIN to pair every row"
    val on = "write JOIN ... ON to join on a condition"
    Seq(
      "SELECT t.a FROM t JOIN u" -> s"JOIN needs an ON condition; $cross",
      "SELECT t.a FROM t INNER JOIN u" -> s"INNER JOIN needs an ON condition; $cross",
      "SELECT t.a FROM t JOIN u ON t.a = u.a JOIN u v" -> s"JOIN needs an ON condition; $cross",
      "SELECT t.a FROM t LEFT JOIN u" -> "LEFT JOIN needs an ON condition",
      "SELECT t.a FROM t LEFT OUTER JOIN u" -> "LEFT JOIN needs an ON condition",
      "SELECT t.a FROM t RIGHT JOIN u" -> "RIGHT JOIN needs an ON condition",
      "SELECT t.a FROM t FULL OUTER JOIN u" -> "FULL JOIN needs an ON condition",
      "SELECT t.a FROM t CROSS JOIN u ON t.a = u.a" -> s"CROSS JOIN takes no ON; $on",
      "SELECT t.a FROM t, u ON t.a = u.a" -> s"A table after a comma takes no ON; $on",
      "SELECT t.a FROM t JOIN u ON t.a = u.a ON t.b = u.b" -> "JOIN takes one ON; combine the conditions with AND",
      "SELECT t.a FROM t LEFT JOIN u ON t.a = u.a ON u.b > 100" ->
        "LEFT JOIN takes one ON; combine the conditions with AND",
      "SELECT t.a FROM t JOIN u JOIN u v ON u.a = v.a ON t.a = u.a" ->
        "A nested join (JOIN ... JOIN ... ON ... ON ...) is not supported; give each JOIN its own ON"
    ).foreach { case (sql, message) => assertEquals(sql, message, bindRejection(sql, cat)) }
    // Every pair in either spelling, and each join that takes a condition with one.
    assertEquals(Seq(10L), column("SELECT COUNT(*) AS n FROM t CROSS JOIN u", cat, "n"))
    assertEquals(Seq(10L), column("SELECT COUNT(*) AS n FROM t, u", cat, "n"))
    assertEquals(Seq(1, 2), column("SELECT t.a FROM t JOIN u ON t.a = u.a ORDER BY t.a", cat, "a"))
    assertEquals(Seq(1, 2), column("SELECT t.a FROM t, u WHERE t.a = u.a ORDER BY t.a", cat, "a"))
    assertEquals(Seq(5L), column("SELECT COUNT(*) AS n FROM t LEFT JOIN u ON t.a = u.a AND u.b > 100", cat, "n"))
  }

  /** A NOT negates what follows it as SQL reads it, or is refused. The parser
    * hangs the second NOT of `NOT NOT f IS NULL` on `f` alone, so the query
    * kept the rows where `f` is not NULL; over a number it failed with `NOT
    * takes a BOOLEAN, not INT`, about a NOT on `a` alone that the query never
    * wrote. JSqlParser 5.0 did the same to the only NOT of a one-argument
    * call's argument, `COUNT_IF(NOT f > TRUE)`, which was refused; 5.3 reads
    * it as SQL does. */
  @Test def aNotNegatesWhatFollowsIt(): Unit = {
    val cat = textCatalog()
    Seq("SELECT id FROM flags WHERE NOT NOT f IS NULL",
      "SELECT a FROM t WHERE NOT NOT a = 1",
      "SELECT a FROM t WHERE NOT NOT a + 1 = 2", "SELECT a FROM t WHERE NOT NOT s LIKE 'x'",
      "SELECT a FROM t WHERE NOT NOT a IN (1, 2)", "SELECT a FROM t WHERE NOT NOT a BETWEEN 1 AND 2",
      "SELECT a FROM t WHERE NOT NOT s || 'x' = 'xx'"
    ).foreach { sql =>
      assertEquals(sql, "NOT before the left side of an operator is not supported here; write NOT (...) around " +
        "what it negates", bindRejection(sql, cat))
    }
    // In parentheses a NOT negates what they hold; written before a
    // comparison anywhere else it negates the whole of it; before AND it
    // binds more tightly.
    assertEquals(Seq(3), column("SELECT id FROM flags WHERE NOT NOT (f IS NULL)", cat, "id"))
    assertEquals(Seq(3), column("SELECT id FROM flags WHERE NOT (NOT f IS NULL)", cat, "id"))
    assertEquals(Seq(2L), column("SELECT COUNT_IF(NOT (f > TRUE)) AS n FROM flags", cat, "n"))
    assertEquals(Seq(2L), column("SELECT COUNT_IF(NOT f > TRUE) AS n FROM flags", cat, "n"))
    assertEquals(column("SELECT MAX(NOT (a = 1)) AS m FROM t", cat, "m"), column("SELECT MAX(NOT a = 1) AS m FROM t", cat, "m"))
    assertEquals(Seq(1, 2), column("SELECT id FROM flags WHERE NOT f IS NULL ORDER BY id", cat, "id"))
    assertEquals(Seq(false, true, null), column("SELECT NOT f = TRUE AS g FROM flags ORDER BY id", cat, "g"))
    assertEquals(Seq(1, 1, 0), column("SELECT IF(NOT f IS NULL, 1, 0) AS g FROM flags ORDER BY id", cat, "g"))
    assertEquals(Seq(1), column("SELECT id FROM flags WHERE NOT NOT f", cat, "id"))
    assertEquals(Seq(2), column("SELECT id FROM flags WHERE NOT f AND id > 1", cat, "id"))
  }

  // ---------------------------------------------------------------------------
  // Literals and names are read as written (plans/robustness/13)
  //
  // Each of these read a literal or a name as JSqlParser keeps its text, not
  // as SQL reads it, and answered with that, or threw the JDK's own
  // exception. The comment on each test records what it did.
  // ---------------------------------------------------------------------------

  /** `t` holds strings with quotes and a LIKE wildcard in them; `d` decimals
    * two of which a number rounded to two places matches, beside the
    * smallest BIGINT; `w` columns whose names only quotes can spell. */
  private def literalCatalog(): Catalog = {
    val c = new Catalog
    val t = Schema(Vector(Field("a", DataType.IntType), Field("b", DataType.IntType), Field("s", DataType.StringType)))
    c.register("t", memView(t, Seq(Seq(Array[Any](1, 10, "it's"), Array[Any](2, 20, "O'Brien"),
      Array[Any](3, 30, "x%"), Array[Any](4, 40, "x'%")))))
    val d = Schema(Vector(Field("id", DataType.IntType), Field("k", DataType.DecimalType(9, 2)),
      Field("big", DataType.LongType)))
    c.register("d", memView(d, Seq(Seq(Array[Any](1, dec("0.12"), Long.MinValue), Array[Any](2, dec("0.13"), 5L),
      Array[Any](3, dec("1.50"), 7L)))))
    val w = Schema(Vector(Field("x y", DataType.IntType), Field("Mixed", DataType.IntType),
      Field("a + b", DataType.IntType), Field("a", DataType.IntType), Field("b", DataType.IntType),
      Field("say \"hi\"", DataType.IntType)))
    c.register("w", memView(w, Seq(Seq(Array[Any](7, 8, 100, 1, 2, 9), Array[Any](17, 18, 200, 3, 4, 19)))))
    c
  }

  /** A string literal is its value: each doubled quote in it is one quote,
    * SQL's only way to write one. The binder read the text between the
    * quotes as written, so `LENGTH('it''s')` was 5, `s = 'O''Brien'` matched
    * no `O'Brien`, and `ESCAPE ''''` was two characters, which it refused. */
  @Test def aStringLiteralIsItsValue(): Unit = {
    val cat = literalCatalog()
    assertEquals(Seq(4, 4, 4, 4), column("SELECT LENGTH('it''s') AS n FROM t", cat, "n"))
    assertEquals(Seq("it's"), column("SELECT s FROM t WHERE s = 'it''s'", cat, "s"))
    assertEquals(Seq(2), column("SELECT a FROM t WHERE s = 'O''Brien'", cat, "a"))
    assertEquals(Seq(2), column("SELECT a FROM t WHERE s = N'O''Brien'", cat, "a"))
    assertEquals(Seq(1), column("SELECT a FROM t WHERE s LIKE 'it''%'", cat, "a"))
    assertEquals(Seq("'"), column("SELECT '''' AS q FROM t WHERE a = 1", cat, "q"))
    assertEquals(Seq(2), column("SELECT LENGTH('''''') AS n FROM t WHERE a = 1", cat, "n"))
    // A quote as the escape: `''%` is a percent sign, so `x%` matches and
    // `x'%` does not.
    assertEquals(Seq(3), column("SELECT a FROM t WHERE s LIKE 'x''%' ESCAPE ''''", cat, "a"))
    assertEquals("Cannot cast 'it's' to int", bindRejection("SELECT CAST('it''s' AS INT) AS v FROM t", cat))
  }

  /** A quoted name is the name inside its quotes, double quotes or
    * backquotes, matched without regard to case as every name is. The binder
    * kept the quotes: `SELECT "a" FROM t` was an unknown column `"a"`, and
    * `AS "x y"` named its column `"x y"`, quotes included, which is the
    * header a CSV output got. */
  @Test def aQuotedNameIsTheNameInsideItsQuotes(): Unit = {
    val cat = literalCatalog()
    def names(sql: String): Seq[String] = SqlEngine.execute(sql, cat).schema.fieldNames
    assertEquals(Seq(1, 2, 3, 4), column("SELECT \"a\" FROM t ORDER BY a", cat, "a"))
    assertEquals(Seq(1, 2, 3, 4), column("SELECT `a` FROM `t` ORDER BY \"a\"", cat, "a"))
    assertEquals(Seq(1, 2, 3, 4), column("SELECT \"t\".\"a\" FROM \"t\" ORDER BY t.a", cat, "a"))
    // Case is no part of a name, in quotes or out of them.
    assertEquals(Seq(1, 2, 3, 4), column("SELECT \"A\" FROM \"T\" ORDER BY 1", cat, "A"))
    assertEquals(Seq(8, 18), column("SELECT \"mixed\" FROM w ORDER BY MIXED", cat, "mixed"))
    // Aliases in quotes, of a table, a column and a query, and names only
    // quotes can spell.
    assertEquals(Seq(1, 2, 3, 4), column("SELECT x.a FROM t \"x\" ORDER BY \"x\".a", cat, "a"))
    assertEquals(Seq("x y"), names("SELECT a AS \"x y\" FROM t"))
    assertEquals(Seq("x y"), names("SELECT a AS `x y` FROM t"))
    assertEquals(Seq(7, 17), column("SELECT \"x y\" FROM w ORDER BY \"x y\"", cat, "x y"))
    assertEquals(Seq(100, 200), column("SELECT \"a + b\" AS v FROM w ORDER BY 1", cat, "v"))
    assertEquals(Seq(9, 19), column("SELECT \"say \"\"hi\"\"\" AS v FROM w ORDER BY 1", cat, "v"))
    assertEquals(Seq(1, 2, 3, 4), column("WITH \"q\" AS (SELECT a FROM t) SELECT * FROM q ORDER BY a", cat, "a"))
    assertEquals(Seq(1, 2, 3, 4), column("WITH q(\"x\") AS (SELECT a FROM t) SELECT x FROM q ORDER BY x", cat, "x"))
    assertEquals(Seq("a", "b", "s"), names("SELECT \"t\".* FROM t"))
    // A star names each column as its source does, whatever the name holds.
    assertEquals(Seq("x y", "Mixed", "a + b", "a", "b", "say \"hi\""), names("SELECT * FROM w"))
    assertEquals(Seq(9, 19), column("SELECT * FROM w ORDER BY 1", cat, "say \"hi\""))
    assertEquals("A name in quotes cannot be empty: \"\"", bindRejection("SELECT \"\" FROM t", cat))
    // In quotes, TRUE is a name.
    assertEquals("Unknown column 'true'. Available: [t.a, t.b, t.s]", bindRejection("SELECT \"true\" FROM t", cat))
  }

  /** The binder matches a SELECT item to a GROUP BY key by their text, which
    * it reads as it reads the query: names regardless of quotes and case,
    * string literals as written. It lower-cased the whole text, so `SELECT s
    * || 'a' ... GROUP BY s || 'A'` read the item as the key and returned
    * `it'sA`. A SELECT item with no alias is named by the same text, so
    * `SELECT 'ABC'` named its column `'abc'`. */
  @Test def anExpressionIsMatchedAsTheBinderReadsIt(): Unit = {
    val cat = literalCatalog()
    assertEquals("Column 's' must appear in GROUP BY or inside an aggregate",
      bindRejection("SELECT s || 'a' AS v FROM t GROUP BY s || 'A'", cat))
    assertEquals(Seq("O'BrienA", "it'sA", "x%A", "x'%A"),
      column("SELECT s || 'A' AS v FROM t GROUP BY s || 'A' ORDER BY 1", cat, "v"))
    assertEquals(Seq(11, 21, 31, 41), column("SELECT \"b\" + 1 AS v FROM t GROUP BY b + 1 ORDER BY 1", cat, "v"))
    assertEquals(Seq(11, 21, 31, 41), column("SELECT B + 1 AS v FROM t GROUP BY \"b\" + 1 ORDER BY 1", cat, "v"))
    assertEquals(Seq("IT'S", "O'BRIEN", "X%", "X'%"),
      column("SELECT UPPER(\"S\") AS v FROM t GROUP BY upper(s) ORDER BY 1", cat, "v"))
    assertEquals(Seq("'ABC'"), SqlEngine.execute("SELECT 'ABC' FROM t", cat).schema.fieldNames)
    assertEquals(Seq("upper(s)"), SqlEngine.execute("SELECT UPPER(\"S\") FROM t", cat).schema.fieldNames)
  }

  /** An integer past BIGINT is the DECIMAL of its digits, as Postgres reads
    * one, and `-9223372036854775808` is the smallest BIGINT. Each was the
    * JDK's `NumberFormatException` while binding, and so was a LIMIT, an
    * OFFSET, an ordinal or a LAG offset past BIGINT. */
  @Test def anIntegerPastBigintIsTheDecimalOfItsDigits(): Unit = {
    val cat = literalCatalog()
    def one(expr: String): (DataType, Seq[Any]) = typedColumn(s"SELECT $expr AS v FROM t WHERE a = 1", cat)
    assertEquals((DataType.DecimalType(20, 0), Seq(dec("99999999999999999999"))), one("99999999999999999999"))
    assertEquals((DataType.DecimalType(20, 0), Seq(dec("-99999999999999999999"))), one("-99999999999999999999"))
    assertEquals((DataType.DecimalType(21, 0), Seq(dec("100000000000000000000"))), one("a + 99999999999999999999"))
    assertEquals((DataType.LongType, Seq(Long.MinValue)), one("-9223372036854775808"))
    assertEquals((DataType.LongType, Seq(Long.MaxValue)), one("9223372036854775807"))
    assertEquals(Seq(1), column("SELECT id FROM d WHERE big = -9223372036854775808", cat, "id"))
    assertEquals(Seq.empty, column("SELECT a FROM t WHERE a = 9223372036854775808", cat, "a"))
    // Thirty-nine digits is one more than a DECIMAL holds.
    assertEquals("999999999999999999999999999999999999999 has more digits than a DECIMAL holds (38)",
      bindRejection("SELECT 999999999999999999999999999999999999999 AS v FROM t", cat))
    Seq(
      "SELECT a FROM t LIMIT 99999999999999999999" ->
        "LIMIT 99999999999999999999 is larger than the largest BIGINT, 9223372036854775807",
      "SELECT a FROM t ORDER BY a OFFSET 9223372036854775808 ROWS" ->
        "OFFSET 9223372036854775808 is larger than the largest BIGINT, 9223372036854775807",
      "SELECT a FROM t ORDER BY 99999999999999999999" ->
        "ORDER BY position 99999999999999999999 is not in select list (size 1)",
      "SELECT a FROM t GROUP BY 99999999999999999999" ->
        "GROUP BY position 99999999999999999999 is not in select list (size 1)",
      "SELECT LAG(a, 99999999999999999999) OVER (ORDER BY a) AS v FROM t" ->
        "LAG offset 99999999999999999999 is larger than the largest INT, 2147483647"
    ).foreach { case (sql, message) => assertEquals(sql, message, bindRejection(sql, cat)) }
  }

  /** A number a DOUBLE cannot hold is refused. `1e400` was Infinity, and
    * beside a DECIMAL failed while running (`Cannot cast Infinity to
    * decimal(9,2)`); a non-zero number too small for a DOUBLE was 0. */
  @Test def aNumberADoubleCannotHoldIsRefused(): Unit = {
    val cat = literalCatalog()
    val tooLarge = "The number 1e400 is too large for a DOUBLE, which holds at most 1.7976931348623157E308"
    def tooSmall(shown: String) = s"The number $shown is too small for a DOUBLE, which would read it as 0"
    Seq(
      "SELECT 1e400 AS v FROM t" -> tooLarge,
      "SELECT -1e400 AS v FROM t" -> tooLarge,
      "SELECT k FROM d WHERE k > 1e400" -> tooLarge,
      "SELECT COALESCE(k, 1e400) AS v FROM d" -> tooLarge,
      "SELECT 1E-400 AS v FROM t" -> tooSmall("1E-400"),
      "SELECT 2e-324 AS v FROM t" -> tooSmall("2e-324"),
      ("SELECT 0." + "0" * 400 + "1 AS v FROM t") -> tooSmall("0." + "0" * 18 + "... (403 characters)")
    ).foreach { case (sql, message) => assertEquals(sql.take(60), message, bindRejection(sql, cat)) }
    assertEquals(Seq(4.9e-324), column("SELECT 4.9e-324 AS v FROM t WHERE a = 1", cat, "v"))
    assertEquals(Seq(Double.MaxValue), column("SELECT 1.7976931348623157e308 AS v FROM t WHERE a = 1", cat, "v"))
    assertEquals(Seq(0.0), column("SELECT 0.0e5 AS v FROM t WHERE a = 1", cat, "v"))
  }

  /** A number beside a DECIMAL is the decimal it is written as, its digits
    * and its scale. It was read through a DOUBLE, which keeps about seventeen
    * digits and the shortest scale that prints it: `k *
    * 1.0000000000000000001` was `k * 1.0`, `k + 0.12345678901234567890` lost
    * its last three digits, 1.10 was a DECIMAL(2,1), and `k =
    * 0.120000000000000000001` held for a `k` of 0.12. */
  @Test def aNumberBesideADecimalIsTheDecimalItIsWrittenAs(): Unit = {
    val cat = literalCatalog()
    def typed(expr: String): (DataType, Seq[Any]) = typedColumn(s"SELECT id, $expr AS v FROM d ORDER BY id", cat)
    def d(p: Int, s: Int): DataType = DataType.DecimalType(p, s)
    assertEquals((d(30, 21), Seq(dec("0.120000000000000000012"), dec("0.130000000000000000013"),
      dec("1.500000000000000000150"))), typed("k * 1.0000000000000000001"))
    assertEquals((d(28, 20), Seq(dec("0.24345678901234567890"), dec("0.25345678901234567890"),
      dec("1.62345678901234567890"))), typed("k + 0.12345678901234567890"))
    assertEquals((d(13, 4), Seq(dec("0.1320"), dec("0.1430"), dec("1.6500"))), typed("k * 1.10"))
    assertEquals((d(27, 20), Seq(dec("0.12000000000000000000"), dec("0.13000000000000000000"),
      dec("1.50000000000000000000"))), typed("COALESCE(k, 0.12345678901234567890)"))
    // MOD is %, its constants read the same way: `1 - 0.95` was a DOUBLE.
    assertEquals((d(4, 4), Seq(dec("0.0200"), dec("0.0300"), dec("0.0000"))), typed("k % 0.0500"))
    assertEquals(typed("k % (1 - 0.95)"), typed("MOD(k, 1 - 0.95)"))
    // A comparison compares the number written, all its digits.
    val past = "0.120000000000000000001"
    assertEquals(Seq.empty, column(s"SELECT id FROM d WHERE k = $past", cat, "id"))
    assertEquals(Seq(2), column(s"SELECT id FROM d WHERE k BETWEEN $past AND 0.13 ORDER BY id", cat, "id"))
    assertEquals(Seq(3), column(s"SELECT id FROM d WHERE k IN ($past, 1.5) ORDER BY id", cat, "id"))
    assertEquals(Seq(3), column("SELECT id FROM d WHERE 1.50 = k", cat, "id"))
    assertEquals(Seq(1), column("SELECT id FROM d WHERE k < 0.123", cat, "id"))
    assertEquals(Seq("y", "y", "y"),
      column(s"SELECT CASE k WHEN $past THEN 'x' ELSE 'y' END AS v FROM d ORDER BY id", cat, "v"))
    assertEquals(Seq(dec("0.12"), dec("0.13"), dec("1.50")),
      column(s"SELECT NULLIF(k, $past) AS v FROM d ORDER BY id", cat, "v"))
    // A comparison keeps no value, so a number no DECIMAL holds is the DOUBLE
    // it is, as it was; arithmetic's result would have to hold it.
    assertEquals(Seq(1, 2, 3), column("SELECT id FROM d WHERE k < 1e300 ORDER BY id", cat, "id"))
    assertEquals("1" + "0" * 19 + "... (301 characters) has more digits than a DECIMAL holds (38)",
      bindRejection("SELECT k + 1e300 AS v FROM d", cat))
    // A UNION column holds the number as written.
    assertEquals(d(10, 3), typedColumn("SELECT k AS v FROM d UNION ALL SELECT 1.000 FROM d WHERE id = 1", cat)._1)
  }

  /** An alias is a name; a string literal in its place is refused. It named
    * the column with its quotes, and `SELECT 'a' 'b'` read the second
    * literal as an alias, returning `a` in a column named `'b'`. */
  @Test def aStringIsNoAlias(): Unit = {
    val cat = literalCatalog()
    def advice(name: String, written: String) =
      s"An alias is a name, not a string: write AS $name for $written, and join strings with ||"
    Seq(
      "SELECT 'a' 'b' FROM t" -> advice("\"b\"", "'b'"),
      "SELECT a AS 'x y' FROM t" -> advice("\"x y\"", "'x y'"),
      "SELECT a 'it''s' FROM t" -> advice("\"it's\"", "'it''s'"),
      "SELECT x.a FROM t 'x'" -> advice("\"x\"", "'x'"),
      "SELECT x.a FROM t AS 'x'" -> advice("\"x\"", "'x'")
    ).foreach { case (sql, message) => assertEquals(sql, message, bindRejection(sql, cat)) }
    assertEquals(Seq("ab"), column("SELECT 'a' || 'b' AS v FROM t WHERE a = 1", cat, "v"))
  }

  // ---------------------------------------------------------------------------
  // Deep and unbalanced SQL (plans/robustness/14)
  //
  // Each of these overflowed a stack or ran JSqlParser past its time limit,
  // at a point that moved with the machine. The comment on each test records
  // what it did.
  // ---------------------------------------------------------------------------

  /** A query nests at most 256 levels of the tree JSqlParser parses it into,
    * the same on every machine. Past a few hundred, one walk over the tree
    * overflowed its stack, at a depth that moved with the thread's stack size
    * and with the JIT, and the StackOverflowError reached the caller as
    * itself (in a job it left the run waiting for ever; see DataJobTest). */
  @Test def aQueryNestsAtMostTheLimit(): Unit = {
    val cat = textCatalog()
    def chain(n: Int) = "SELECT a" + " + a" * (n - 1) + " AS v FROM t ORDER BY 1"
    assertEquals(Seq(250, 500, 750, 1000, 1250), column(chain(250), cat, "v"))
    def limit(depth: Int) = s"The query nests $depth levels deep; the limit is 256. Group a long chain of + or || in " +
      "parentheses, or compute part of the expression in a WITH clause"
    assertEquals(limit(302), bindRejection(chain(300), cat))
    assertEquals(limit(2502), bindRejection(chain(2500), cat))
    // Calls, CASEs and arithmetic in parentheses take a level each too.
    Seq("SELECT " + "ABS(" * 200 + "a" + ")" * 200 + " AS v FROM t",
      "SELECT " + "CASE WHEN a > 0 THEN " * 150 + "a" + " END" * 150 + " AS v FROM t",
      "SELECT " + "a + (" * 150 + "a" + ")" * 150 + " AS v FROM t",
      "SELECT a FROM t WHERE " + "NOT (" * 150 + "a = 1" + ")" * 150
    ).foreach { sql =>
      val refused = bindRejection(sql, cat)
      assertTrue(refused, refused.startsWith("The query nests ") && refused.contains("the limit is 256"))
    }
    // The same chain grouped in parentheses nests a few levels a group.
    val grouped = "SELECT " + Seq.fill(3)("(a" + " + a" * 99 + ")").mkString(" + ") + " AS v FROM t ORDER BY 1"
    assertEquals(Seq(300, 600, 900, 1200, 1500), column(grouped, cat, "v"))
  }

  /** An AND or an OR chain binds at any length, regrouped as a balanced tree
    * of the same operator, which answers as the chain does, NULLs included.
    * A query builder's list of conditions, `a = 2 OR a = 4 OR ...`, nested a
    * level a term, and past a few hundred overflowed the binder's stack. */
  @Test def anAndOrAnOrChainBindsAtAnyLength(): Unit = {
    val cat = textCatalog()
    val ors = (1 to 5000).map(i => s"a = ${i * 2}").mkString(" OR ")
    assertEquals(Seq(2, 4), column(s"SELECT a FROM t WHERE $ors ORDER BY a", cat, "a"))
    val ands = (1 to 5000).map(i => s"a <> ${i * 2}").mkString(" AND ")
    assertEquals(Seq(1, 3, 5), column(s"SELECT a FROM t WHERE $ands ORDER BY a", cat, "a"))
    // NULL OR TRUE is TRUE and NULL AND FALSE is FALSE, however grouped.
    def nulls(op: String) = Seq.fill(999)("NULL").mkString(s" $op ")
    assertEquals(Seq(true, null, null), column(s"SELECT ${nulls("OR")} OR f AS v FROM flags ORDER BY id", cat, "v"))
    assertEquals(Seq(null, false, null), column(s"SELECT ${nulls("AND")} AND f AS v FROM flags ORDER BY id", cat, "v"))
    // A chain in the SELECT list matches the same chain as a GROUP BY key.
    val m = (1 to 1000).map(i => s"a = $i").mkString(" OR ")
    assertEquals(Seq(true), column(s"SELECT $m AS m, COUNT(*) AS n FROM t GROUP BY $m", cat, "m"))
  }

  /** Parentheses that do not balance are a parse error naming the one at
    * fault, at once, and parentheses nested past the limit are refused before
    * the parser recurses through them. JSqlParser backtracked on each one left
    * open: `SELECT ((((a +` failed after its time limit with `Time out
    * occurred.`, which named nothing, and `WHERE (((a =` took five seconds. */
  @Test def unbalancedParenthesesAreRefusedAtOnce(): Unit = {
    val cat = textCatalog()
    val start = System.nanoTime()
    assertEquals("SQL parse error: the '(' at line 1, column 11 is never closed", bindRejection("SELECT ((((a +", cat))
    assertEquals("SQL parse error: the '(' at line 1, column 25 is never closed",
      bindRejection("SELECT a FROM t WHERE (((a =", cat))
    assertEquals("SQL parse error: the ')' at line 1, column 28 closes no '('",
      bindRejection("SELECT a FROM t WHERE a = 1)", cat))
    assertEquals("SQL parse error: the '(' at line 2, column 8 is never closed",
      bindRejection("SELECT a\nFROM t (\nWHERE a = 1", cat))
    assertTrue(s"took ${(System.nanoTime() - start) / 1000000} ms", System.nanoTime() - start < 2000000000L)
    // A parenthesis in a string, a quoted name or a comment is none.
    assertEquals(Seq("("), column("SELECT '(' AS p, a AS \"x(\" FROM t /* ( */ WHERE a = 1 -- )", cat, "p"))
    assertEquals("The query nests more than 256 parentheses deep (at line 1, column 264); the limit is 256 levels",
      bindRejection("SELECT " + "(" * 2500 + "a" + ")" * 2500 + " AS v FROM t", cat))
  }

  /** A parse that runs past JSqlParser's time limit says so, and why: 25
    * nested CASTs send it backtracking for longer than it allows, and the
    * error was `SQL parse error: Time out occurred.`. */
  @Test def aParseThatTimesOutSaysWhy(): Unit = {
    val cat = textCatalog()
    assertEquals("SQL parse error: the parser ran past its time limit, which deeply nested CASTs, calls and " +
      "parentheses can make it do; write the expression with less nesting",
      bindRejection("SELECT " + "CAST(" * 25 + "a" + " AS INT)" * 25 + " AS v FROM t", cat))
  }

  /** A UNION of many arms binds as balanced trees, a tree for each run of
    * UNION or UNION ALL, so it nests a few levels whatever its length, and
    * answers as written: the arms in their order, and a run of one kind
    * applying to everything before it. Bound left-deep, 2000 arms took fifteen
    * seconds and 5000 overflowed the optimizer's stack. */
  @Test def aUnionOfManyArmsAnswersAsWritten(): Unit = {
    val cat = textCatalog()
    val start = System.nanoTime()
    val many = (1 to 5000).map(_ => "SELECT a FROM t").mkString(" UNION ALL ")
    assertEquals(Seq(25000L), column(s"WITH q AS ($many) SELECT COUNT(*) AS n FROM q", cat, "n"))
    assertTrue(s"took ${(System.nanoTime() - start) / 1000000} ms", System.nanoTime() - start < 10000000000L)
    assertEquals((1 to 9).toSeq, column((1 to 9).map(i => s"SELECT $i AS x").mkString(" UNION ALL "), cat, "x"))
    // ((t ALL t) UNION u) ALL u: the distinct values of t and u, then u's again.
    assertEquals(Seq(1, 1, 2, 2, 3, 4, 5), column(
      "WITH q AS (SELECT a FROM t UNION ALL SELECT a FROM t UNION SELECT a FROM u UNION ALL SELECT a FROM u) " +
        "SELECT a FROM q ORDER BY a", cat, "a"))
  }

  /** A CASE, an IF, a COALESCE, an IN and AND / OR evaluate an operand only on
    * the rows that need it, so a CAST one of them guards never fails on a row
    * the guard answers another way. The vector path evaluated every operand on
    * every row, and `IF` and `COALESCE` did on the row path too, so each of
    * these failed with `Cannot cast 'x' to int` (plans/robustness/17). */
  @Test def aConditionalEvaluatesOnlyWhatItsAnswerNeeds(): Unit = {
    val c = new Catalog
    val schema = Schema(Vector(Field("id", DataType.IntType), Field("s", DataType.StringType)))
    c.register("n", memView(schema, Seq(Seq(
      Array[Any](1, "12"), Array[Any](2, "x"), Array[Any](3, "-4"), Array[Any](4, null)))))
    def v(expr: String): Seq[Any] = column(s"SELECT id, $expr AS v FROM n ORDER BY id", c, "v")
    assertEquals(Seq(12, 0, -4, 0), v("CASE WHEN s <> 'x' THEN CAST(s AS INT) ELSE 0 END"))
    assertEquals(Seq(0, 0, 0, 0), v("CASE WHEN s = 'q' THEN CAST(s AS INT) ELSE 0 END"))
    assertEquals(Seq(12, -1, -4, null), v("IF(s = 'x', -1, CAST(s AS INT))"))
    assertEquals(Seq(1, 1, 1, 1), v("COALESCE(1, CAST(s AS INT))"))
    assertEquals(Seq(true, false, false, null), v("s <> 'x' AND CAST(s AS INT) > 0"))
    assertEquals(Seq(true, true, false, null), v("s = 'x' OR CAST(s AS INT) > 0"))
    assertEquals(Seq(false, true, false, null), v("id IN (2, CAST(s AS INT))"))
    assertEquals(Seq(1, 3), column("SELECT id FROM n WHERE s <> 'x' AND CAST(s AS INT) <> 0 ORDER BY id", c, "id"))
    // A row the guard lets through still fails, naming its value.
    val e = try { v("CASE WHEN s <> 'q' THEN CAST(s AS INT) END"); fail("the CAST of 'x' did not fail"); null }
    catch { case e: IllegalArgumentException => e }
    assertEquals("Cannot cast 'x' to int", e.getMessage)
  }

  /** An INT or BIGINT result that does not fit its type is an error naming
    * the operation and the type, as a DECIMAL's is; each wrapped round
    * silently, and SUM went negative (plans/robustness/18). A CAST to an
    * integer truncates a fraction toward zero, and one past the type, NaN or
    * an infinity is an error rather than a saturated or zeroed value. */
  @Test def anIntegerThatDoesNotFitItsTypeIsAnError(): Unit = {
    val c = new Catalog
    val schema = Schema(Vector(Field("i", DataType.IntType), Field("b", DataType.LongType),
      Field("d", DataType.DoubleType), Field("dec", DataType.DecimalType(20, 0))))
    c.register("n", memView(schema, Seq(Seq(
      Array[Any](Int.MaxValue, Long.MaxValue, 1e20, new java.math.BigDecimal("99999999999999999999")),
      Array[Any](Int.MinValue, 3000000000L, Double.NaN, new java.math.BigDecimal("-3000000000")),
      Array[Any](100000, 2L, Double.PositiveInfinity, new java.math.BigDecimal("7"))))))
    def failure(sql: String): String =
      try { collectAllRows(SqlEngine.execute(sql, c)); fail(s"$sql gave an answer"); "" }
      catch { case e: ArithmeticException => e.getMessage }
    assertEquals("Integer overflow: 2147483647 + 1 does not fit INT", failure("SELECT 2147483647 + 1 AS x"))
    assertEquals("Integer overflow: 2147483647 * 2 does not fit INT", failure("SELECT 2147483647 * 2 AS x"))
    assertEquals("Integer overflow: 100000 * 100000 does not fit INT", failure("SELECT i * i AS x FROM n WHERE i = 100000"))
    assertEquals("Integer overflow: -(-2147483648) does not fit INT", failure("SELECT -i AS x FROM n WHERE i < 0"))
    assertEquals("Integer overflow: ABS(-2147483648) does not fit INT", failure("SELECT ABS(i) AS x FROM n WHERE i < 0"))
    assertEquals("Integer overflow: -2147483648 / -1 does not fit INT", failure("SELECT i / -1 AS x FROM n WHERE i < 0"))
    assertEquals("Integer overflow: 9223372036854775807 + 1 does not fit BIGINT",
      failure("SELECT 9223372036854775807 + 1 AS x"))
    assertEquals("Integer overflow: 9223372036854775807 + 9223372036854775807 does not fit BIGINT",
      failure("SELECT b + b AS x FROM n WHERE b > 3000000000"))
    // SUM: an error from the true sum, however the rows arrive.
    assertEquals("Integer overflow: the SUM 9223372039854775809 does not fit BIGINT",
      failure("SELECT SUM(b) AS s FROM n"))
    assertEquals("Integer overflow: the SUM 9223372039854775809 does not fit BIGINT",
      failure("SELECT SUM(b) OVER () AS s FROM n"))
    // Narrowing CASTs.
    assertEquals("Integer overflow: 3000000000 does not fit INT", failure("SELECT CAST(b AS INT) AS x FROM n WHERE b = 3000000000"))
    assertEquals("Integer overflow: 1.0E20 does not fit INT", failure("SELECT CAST(d AS INT) AS x FROM n WHERE d > 0 AND d < 1e300"))
    assertEquals("Cannot cast NaN to BIGINT: it has no integer value", failure("SELECT CAST(d AS BIGINT) AS x FROM n WHERE i < 0"))
    assertEquals("Cannot cast Infinity to INT: it has no integer value", failure("SELECT CAST(d AS INT) AS x FROM n WHERE i = 100000"))
    assertEquals("Integer overflow: 99999999999999999999 does not fit BIGINT", failure("SELECT CAST(dec AS BIGINT) AS x FROM n WHERE i > 100000"))
    assertEquals("Integer overflow: -3000000000 does not fit INT", failure("SELECT CAST(dec AS INT) AS x FROM n WHERE i < 0"))
    // What fits is exact, a fraction truncated toward zero.
    assertEquals(Seq(2, -2, 2L, -2L, 7),
      collectAllRows(SqlEngine.execute("SELECT CAST(2.7 AS INT) AS a, CAST(-2.7 AS INT) AS b, " +
        "CAST(2.7 AS BIGINT) AS c, CAST(-2.7 AS BIGINT) AS d, CAST(dec AS INT) AS e FROM n WHERE i = 100000", c))
        .flatMap(r => Seq(r("a"), r("b"), r("c"), r("d"), r("e"))))
    assertEquals(Seq(-2147483648L, 2147483647L), column(
      "SELECT CAST(i AS BIGINT) AS x FROM n WHERE i <> 100000 ORDER BY 1", c, "x"))
    // A sum that passes the range on the way and comes back is the sum.
    val back = new Catalog
    back.register("t", memView(Schema(Vector(Field("x", DataType.LongType))),
      Seq(Seq(Array[Any](Long.MaxValue), Array[Any](1L)), Seq(Array[Any](-5L)))))
    assertEquals(Seq(Long.MaxValue - 4), column("SELECT SUM(x) AS s FROM t", back, "s"))
  }

  /** ROUND, TRUNC, FLOOR and CEIL are exact: a DECIMAL stays a DECIMAL and an
    * INT or BIGINT keeps its type, where each was computed in DOUBLE, so
    * `ROUND(1.005, 2)` over a DECIMAL was 1.0 and FLOOR of a BIGINT past 2^53
    * lost its last digit; ROUND rounds half away from zero for every type
    * (plans/robustness/19). */
  @Test def roundingIsExactAndKeepsItsType(): Unit = {
    val c = new Catalog
    val schema = Schema(Vector(Field("id", DataType.IntType), Field("p", DataType.DecimalType(10, 3)),
      Field("big", DataType.DecimalType(38, 0)), Field("b", DataType.LongType), Field("i", DataType.IntType)))
    c.register("d", memView(schema, Seq(Seq(
      Array[Any](1, dec("1.005"), dec("90071992547409930"), 9007199254740993L, 15),
      Array[Any](2, dec("-2.500"), dec("-90071992547409931"), -9007199254740993L, -15),
      Array[Any](3, dec("2.675"), dec("1"), 1L, 2147483647)))))
    def typed(expr: String): (DataType, Seq[Any]) =
      typedColumn(s"SELECT id, $expr AS v FROM d WHERE id < 3 ORDER BY id", c)
    assertEquals((DataType.DecimalType(10, 2), Seq(dec("1.01"), dec("-2.50"))), typed("ROUND(p, 2)"))
    assertEquals((DataType.DecimalType(8, 0), Seq(dec("1"), dec("-3"))), typed("ROUND(p)"))
    assertEquals((DataType.DecimalType(9, 2), Seq(dec("1.00"), dec("-2.50"))), typed("TRUNC(p, 2)"))
    assertEquals((DataType.DecimalType(8, 0), Seq(dec("1"), dec("-3"))), typed("FLOOR(p)"))
    assertEquals((DataType.DecimalType(8, 0), Seq(dec("2"), dec("-2"))), typed("CEIL(p)"))
    assertEquals((DataType.DecimalType(10, 3), Seq(dec("1.005"), dec("-2.500"))), typed("ROUND(p, 5)"))
    // A scale that is not written as a number keeps the DECIMAL's scale.
    assertEquals((DataType.DecimalType(11, 3), Seq(dec("1.010"), dec("-2.500"))), typed("ROUND(p, 3 - id)"))
    assertEquals((DataType.DecimalType(38, 0), Seq(dec("90071992547409930"), dec("-90071992547409931"))),
      typed("FLOOR(big)"))
    assertEquals((DataType.DecimalType(38, 0), Seq(dec("90071992547409900"), dec("-90071992547409900"))),
      typed("ROUND(big, -2)"))
    // An integer keeps its type and its every digit; a negative scale rounds it.
    assertEquals((DataType.LongType, Seq(9007199254740993L, -9007199254740993L)), typed("ROUND(b)"))
    assertEquals((DataType.LongType, Seq(9007199254740993L, -9007199254740993L)), typed("FLOOR(b)"))
    assertEquals((DataType.LongType, Seq(9007199254741000L, -9007199254741000L)), typed("ROUND(b, -3)"))
    assertEquals((DataType.LongType, Seq(9007199254740000L, -9007199254740000L)), typed("TRUNC(b, -3)"))
    assertEquals((DataType.IntType, Seq(20, -20)), typed("ROUND(i, -1)"))
    assertEquals((DataType.IntType, Seq(10, -10)), typed("TRUNC(i, -1)"))
    assertEquals((DataType.IntType, Seq(15, -15)), typed("CEIL(i)"))
    // Half away from zero, a DOUBLE as the decimal it prints as.
    assertEquals(Seq(-3.0), column("SELECT ROUND(-2.5) AS v", c, "v"))
    assertEquals(Seq(1.01), column("SELECT ROUND(1.005, 2) AS v", c, "v"))
    assertEquals(Seq(-1.0), column("SELECT TRUNC(-1.995, 0) AS v", c, "v"))
    // Past the type is the integer overflow error.
    val e = try { column("SELECT ROUND(i, -1) AS v FROM d WHERE id = 3", c, "v"); fail("no overflow"); null }
    catch { case e: ArithmeticException => e }
    assertEquals("Integer overflow: 2147483650 does not fit INT", e.getMessage)
  }

  /** `w(g, k, x)`: partition a has two ties on k, at 1 and at 3. */
  private def windowCatalog(): Catalog = {
    val c = new Catalog
    val schema = Schema(Vector(Field("g", DataType.StringType), Field("k", DataType.IntType), Field("x", DataType.IntType)))
    c.register("w", memView(schema, Seq(
      Seq(Array[Any]("a", 1, 10), Array[Any]("a", 1, 20), Array[Any]("a", 2, 30)),
      Seq(Array[Any]("a", 3, 40), Array[Any]("a", 3, 50), Array[Any]("b", 1, 1)))))
    c
  }

  /** RANGE frames, the default frame with an ORDER BY among them, take every
    * row the ORDER BY ties with the current one as its peer, and a RANGE
    * offset measures the ORDER BY value. Both ran as ROWS, so tied rows got
    * different running totals, in whatever order they arrived, and `RANGE 1
    * PRECEDING` counted one row (plans/robustness/20). */
  @Test def aRangeFrameTakesPeersAndMeasuresTheOrderByValue(): Unit = {
    val c = windowCatalog()
    def win(over: String, fn: String = "SUM(x)"): Seq[Any] =
      column(s"SELECT x, $fn OVER (PARTITION BY g $over) AS s FROM w ORDER BY 1", c, "s")
    // x: 1 (b), 10, 20, 30, 40, 50 (a).
    assertEquals(Seq(1L, 30L, 30L, 60L, 150L, 150L), win("ORDER BY k"))
    assertEquals(Seq(1L, 30L, 30L, 60L, 150L, 150L), win("ORDER BY k RANGE BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW"))
    assertEquals(Seq(1L, 2L, 2L, 3L, 5L, 5L), win("ORDER BY k", "COUNT(*)"))
    assertEquals(Seq(1L, 60L, 60L, 150L, 120L, 120L), win("ORDER BY k RANGE BETWEEN 1 PRECEDING AND 1 FOLLOWING"))
    assertEquals(Seq(1L, 150L, 150L, 120L, 90L, 90L), win("ORDER BY k RANGE BETWEEN CURRENT ROW AND UNBOUNDED FOLLOWING"))
    assertEquals(Seq(1L, 60L, 60L, 120L, 90L, 90L), win("ORDER BY k RANGE BETWEEN CURRENT ROW AND 1 FOLLOWING"))
    // DESC: 1 PRECEDING is the next larger value.
    assertEquals(Seq(1L, 60L, 60L, 120L, 90L, 90L), win("ORDER BY k DESC RANGE BETWEEN 1 PRECEDING AND CURRENT ROW"))
    // An offset written with a point measures by it.
    assertEquals(Seq(1L, 30L, 30L, 60L, 120L, 120L), win("ORDER BY k RANGE BETWEEN 1.5 PRECEDING AND CURRENT ROW"))
    // ROWS still counts rows, ties broken by the next key.
    assertEquals(Seq(1L, 10L, 30L, 60L, 100L, 150L), win("ORDER BY k, x ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW"))
    assertEquals(Seq(1L, 10L, 30L, 50L, 70L, 90L), win("ORDER BY k, x ROWS 1 PRECEDING"))
    // An offset may be as large as a BIGINT, and neither overflows nor runs
    // past the partition: one past INT was refused, and a row's position plus
    // the largest BIGINT wrapped to a frame that ended before it.
    for (n <- Seq("2147483647", "2147483648", "9223372036854775807")) {
      assertEquals(n, Seq(1L, 150L, 140L, 120L, 90L, 50L), win(s"ORDER BY k, x ROWS BETWEEN CURRENT ROW AND $n FOLLOWING"))
      assertEquals(n, Seq(1L, 150L, 150L, 150L, 150L, 150L),
        win(s"ORDER BY k, x ROWS BETWEEN $n PRECEDING AND $n FOLLOWING"))
      assertEquals(n, Seq(null, null, null, null, null, null),
        win(s"ORDER BY k, x ROWS BETWEEN $n FOLLOWING AND UNBOUNDED FOLLOWING"))
      assertEquals(n, Seq(null, null, null, null, null, null), win(s"ORDER BY k, x ROWS BETWEEN $n FOLLOWING AND 1 FOLLOWING"))
    }
  }

  /** A frame SQL does not allow, and one written on a function that reads no
    * frame, are refused, naming the rule; the first answered NULL on every
    * row and the second was ignored (plans/robustness/20). */
  @Test def aFrameThatCannotSelectByItsKindOrOnAFunctionWithoutOneIsRefused(): Unit = {
    val c = windowCatalog()
    def refused(over: String, fn: String = "SUM(x)"): String =
      bindRejection(s"SELECT $fn OVER (PARTITION BY g $over) AS s FROM w", c)
    assertEquals("A window frame cannot start at 1 FOLLOWING and end at 1 PRECEDING, which comes before it",
      refused("ORDER BY k ROWS BETWEEN 1 FOLLOWING AND 1 PRECEDING"))
    assertEquals("A window frame cannot start at UNBOUNDED FOLLOWING, after every row",
      refused("ORDER BY k ROWS BETWEEN UNBOUNDED FOLLOWING AND UNBOUNDED FOLLOWING"))
    assertEquals("A window frame cannot end at UNBOUNDED PRECEDING, before every row",
      refused("ORDER BY k ROWS BETWEEN UNBOUNDED PRECEDING AND UNBOUNDED PRECEDING"))
    assertEquals("A window frame cannot start at CURRENT ROW and end at 2 PRECEDING, which comes before it",
      refused("ORDER BY k ROWS BETWEEN CURRENT ROW AND 2 PRECEDING"))
    assertEquals("ROW_NUMBER takes no window frame; it reads the partition in its ORDER BY, so leave out the ROWS or RANGE clause",
      refused("ORDER BY k ROWS BETWEEN 1 PRECEDING AND CURRENT ROW", "ROW_NUMBER()"))
    assertEquals("LAG takes no window frame; it reads the partition in its ORDER BY, so leave out the ROWS or RANGE clause",
      refused("ORDER BY k ROWS UNBOUNDED PRECEDING", "LAG(x)"))
    assertEquals("A RANGE frame with an offset (PRECEDING) needs exactly one ORDER BY key, the value it measures; " +
      "this window orders by 2", refused("ORDER BY k, x RANGE BETWEEN 1 PRECEDING AND CURRENT ROW"))
    assertEquals("A RANGE frame with an offset (FOLLOWING) measures a number, and this window orders by a STRING; " +
      "use a ROWS frame", refused("ORDER BY g RANGE BETWEEN CURRENT ROW AND 1 FOLLOWING"))
    // Two offsets on one side are legal, and empty where nothing is that far.
    assertEquals(Seq(null, null, 10L, 30L, 50L, 70L), column(
      "SELECT x, SUM(x) OVER (PARTITION BY g ORDER BY k, x ROWS BETWEEN 2 PRECEDING AND 1 PRECEDING) AS s FROM w ORDER BY 1",
      c, "s"))
  }

  /** Floats have one equality, Postgres's and Spark's: NaN equals NaN and
    * sorts above every number, and -0.0 equals 0.0, for `=`, `IN`, joins,
    * GROUP BY, DISTINCT, COUNT(DISTINCT), PARTITION BY and RANK alike. `=`
    * called NaN unequal to itself while the keys went by bit pattern, so a hash
    * join on `fl.k = fr.k` matched NaN to NaN and missed -0.0 to 0.0, the
    * opposite of the same predicate as a filter (plans/robustness/21). */
  @Test def floatsHaveOneEquality(): Unit = {
    val c = new Catalog
    val oddNaN = java.lang.Double.longBitsToDouble(0x7ff8000000000001L)
    c.register("fl", memView(Schema(Vector(Field("k", DataType.DoubleType), Field("v", DataType.IntType))), Seq(
      Seq(Array[Any](Double.NaN, 1), Array[Any](Double.NaN, 2), Array[Any](-0.0, 3), Array[Any](0.0, 4)),
      Seq(Array[Any](1.0, 5), Array[Any](null, 6), Array[Any](oddNaN, 7), Array[Any](-Double.NaN, 8)))))
    c.register("fr", memView(Schema(Vector(Field("k", DataType.DoubleType), Field("w", DataType.IntType))), Seq(
      Seq(Array[Any](Double.NaN, 10), Array[Any](0.0, 20)),
      Seq(Array[Any](-0.0, 30), Array[Any](1.0, 40), Array[Any](null, 50)))))
    def pairs(sql: String): Seq[String] =
      collectAllRows(SqlEngine.execute(sql, c)).map(r => s"${r("v")}|${r("w")}").sorted
    val expected = Seq("1|10", "2|10", "3|20", "3|30", "4|20", "4|30", "5|40", "7|10", "8|10")
    assertEquals(expected, pairs("SELECT fl.v, fr.w FROM fl JOIN fr ON fl.k = fr.k"))
    assertEquals(expected, pairs("SELECT fl.v, fr.w FROM fl, fr WHERE fl.k = fr.k"))
    assertEquals(expected, pairs("SELECT fl.v, fr.w FROM fl JOIN fr ON fl.k <= fr.k AND fl.k >= fr.k"))
    // One group per value: the NaNs, the zeros (read back as 0.0), 1.0, NULL.
    assertEquals(Seq("0.0|2", "1.0|1", "NaN|4", "null|1"),
      collectAllRows(SqlEngine.execute("SELECT k, COUNT(*) AS n FROM fl GROUP BY k", c))
        .map(r => s"${r("k")}|${r("n")}").sorted)
    assertEquals(Seq(3L), column("SELECT COUNT(DISTINCT k) AS n FROM fl", c, "n"))
    assertEquals(4, column("SELECT k FROM fl UNION SELECT k FROM fr", c, "k").size)
    assertEquals(Seq(true, true, false, true, true), collectAllRows(SqlEngine.execute(
      "SELECT CAST('NaN' AS DOUBLE) = CAST('NaN' AS DOUBLE) AS a, -0.0 = 0.0 AS b, -0.0 < 0.0 AS c, " +
        "CAST('NaN' AS DOUBLE) > CAST('Infinity' AS DOUBLE) AS d, CAST('NaN' AS DOUBLE) IN (1.0, CAST('NaN' AS DOUBLE)) AS e", c))
      .flatMap(r => Seq(r("a"), r("b"), r("c"), r("d"), r("e"))))
    assertEquals(Seq(3, 4), column("SELECT v FROM fl WHERE k IN (0.0) ORDER BY v", c, "v"))
    // RANK: NULL first, the zeros one peer group, then 1.0, then the NaNs.
    assertEquals(Seq("1|5", "2|5", "3|2", "4|2", "5|4", "6|1", "7|5", "8|5"),
      collectAllRows(SqlEngine.execute("SELECT v, RANK() OVER (ORDER BY k) AS r FROM fl", c))
        .map(r => s"${r("v")}|${r("r")}").sorted)
    assertEquals(Seq("1|4", "2|4", "3|2", "4|2", "5|1", "6|1", "7|4", "8|4"),
      collectAllRows(SqlEngine.execute("SELECT v, COUNT(*) OVER (PARTITION BY k) AS n FROM fl", c))
        .map(r => s"${r("v")}|${r("n")}").sorted)
  }

  /** ORDER BY reads a bare name as the output column of that name first, and
    * refuses a name it could read two ways. It read every name in the input,
    * so `ORDER BY b` over `SELECT -b AS b` sorted by the input `b`, and the
    * aliases of an aggregate or an expression were unknown columns
    * (plans/robustness/22). */
  @Test def anOrderByNameReadsTheOutputColumnFirst(): Unit = {
    val p = tmpCsv("t.csv", "a,b,s\n1,30,p\n2,20,q\n3,10,r\n3,5,r\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    def rows(sql: String): Seq[Seq[Any]] = {
      val q = SqlEngine.execute(sql, cat)
      val out = Seq.newBuilder[Seq[Any]]
      q.batches.foreach { b =>
        (0 until b.numRows).foreach { r =>
          out += (0 until b.schema.length).map(i => if (b.column(i).isNull(r)) null else b.column(i).getBoxed(r))
        }
      }
      out.result()
    }
    def bindError(sql: String): String =
      try { SqlEngine.execute(sql, cat); fail(s"$sql was accepted"); "" }
      catch { case e: IllegalArgumentException => e.getMessage }

    // An alias that shadows an input column: the output's values, where these
    // sorted by the input's.
    assertEquals(Seq(-30, -20, -10, -5), rows("SELECT -b AS b FROM t ORDER BY b").map(_.head))
    assertEquals(Seq(-30, -20, -10, -5), rows("SELECT -b AS b FROM t ORDER BY (b)").map(_.head))
    assertEquals(Seq(5, 10, 20, 30), rows("SELECT b AS a FROM t ORDER BY a").map(_.head))
    assertEquals(Seq(Seq(3, 5), Seq(3, 10), Seq(2, 20), Seq(1, 30)), rows("SELECT a AS b, b AS a FROM t ORDER BY a"))
    // Aliases the input does not have, where each was an unknown column or an
    // ungrouped one: a count, a sum, an expression, a window.
    assertEquals(Seq(Seq("r", 2L), Seq("p", 1L), Seq("q", 1L)),
      rows("SELECT s, COUNT(*) AS n FROM t GROUP BY s ORDER BY n DESC, s"))
    assertEquals(Seq(Seq("r", 15L), Seq("q", 20L), Seq("p", 30L)),
      rows("SELECT s, SUM(b) AS a FROM t GROUP BY s ORDER BY a"))
    assertEquals(Seq(8, 13, 22, 31), rows("SELECT a + b AS total FROM t ORDER BY total").map(_.head))
    assertEquals(Seq("p", "q", "r", "r"),
      rows("SELECT s, ROW_NUMBER() OVER (ORDER BY b) AS rn FROM t ORDER BY rn DESC").map(_.head))
    // Inside an expression, an alias the input does not have.
    assertEquals(Seq(31, 22, 13, 8), rows("SELECT a + b AS total FROM t ORDER BY total * -1").map(_.head))
    assertEquals(Seq("r", "p", "q"), rows("SELECT s, COUNT(*) AS n FROM t GROUP BY s ORDER BY -n, s").map(_.head))
    // A position, and a name, sort by the values returned, RAND()'s among
    // them: each sorted by a second draw.
    val many = tmpCsv("many.csv", "x\n" + (1 to 300).mkString("\n") + "\n")
    val manyCat = catalogWith("m" -> CsvReader.fromPath(many.toString, CsvOptions()))
    Seq("SELECT RAND() AS r FROM m ORDER BY r", "SELECT RAND() AS r FROM m ORDER BY 1").foreach { sql =>
      val drawn = collectAllRows(SqlEngine.execute(sql, manyCat)).map(_("r").asInstanceOf[Double])
      assertEquals(sql, drawn.sorted, drawn)
    }
    // A qualified name is the input column; so is a name inside an aggregate,
    // and a name whose output column is that input column.
    assertEquals(Seq(-5, -10, -20, -30), rows("SELECT -b AS b FROM t ORDER BY t.b").map(_.head))
    assertEquals(Seq("r", "q", "p"), rows("SELECT s, SUM(b) AS b FROM t GROUP BY s ORDER BY MAX(b)").map(_.head))
    assertEquals(Seq(30, 20, 10, 5), rows("SELECT b FROM t ORDER BY b * -1").map(_.head))
    assertEquals(Seq(30, 20, 10, 5), rows("SELECT t.b AS b FROM t ORDER BY -b").map(_.head))
    assertEquals(Seq("r", "r", "q", "p"), rows("SELECT s FROM t ORDER BY b").map(_.head))
    assertEquals(Seq("p", "q"), rows("SELECT s FROM t ORDER BY b DESC LIMIT 2").map(_.head))
    // Two output columns that are one column of the scope are one key.
    assertEquals(Seq(3, 3, 2, 1), rows("SELECT a, t.a FROM t ORDER BY a DESC").map(_.head))

    // Two output columns of the name, where this sorted by the input's.
    assertEquals("ORDER BY a is ambiguous: output columns 1 and 2 are each named a; order by the position of " +
      "the one you mean", bindError("SELECT a, b AS a FROM t ORDER BY a"))
    assertTrue(bindError("SELECT a + 1 AS x, b AS x FROM t ORDER BY x * 2").startsWith("ORDER BY x * 2 is ambiguous"))
    // A name that is an input column and an alias of something else, inside
    // an expression: Postgres reads the input, Spark the output.
    assertEquals("ORDER BY b + 0 is ambiguous: b is an input column and also output column 1, -b; write the " +
      "input column with its table (t.b), or -b, in place of b", bindError("SELECT -b AS b FROM t ORDER BY b + 0"))
    assertTrue(bindError("SELECT s, SUM(b) AS b FROM t GROUP BY s ORDER BY b + 0")
      .startsWith("ORDER BY b + 0 is ambiguous: b is an input column and also output column 2, SUM(b)"))
    // A name neither has is unknown, as before.
    assertTrue(bindError("SELECT a AS x FROM t ORDER BY y").contains("Unknown column"))

    // Past a DISTINCT and a UNION only the output is in scope, as before.
    assertEquals(Seq(-30, -20, -10, -5), rows("SELECT DISTINCT -b AS b FROM t ORDER BY b").map(_.head))
    assertEquals(Seq(1, 2, 3, 3, 5, 10, 20, 30),
      rows("SELECT b AS x FROM t UNION ALL SELECT a FROM t ORDER BY x").map(_.head))
  }

  /** A sort, group or partition key that reads no column cannot order, group
    * or partition anything, and `ORDER BY 'b'` is what a query that meant the
    * column "b" says. Each is refused, naming the key, where the sort kept the
    * rows' order and the grouping made one group (plans/robustness/23). */
  @Test def aKeyThatReadsNoColumnIsRefused(): Unit = {
    val p = tmpCsv("t.csv", "a,b\n2,x\n1,y\n3,z\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    def bindError(sql: String): String =
      try { SqlEngine.execute(sql, cat); fail(s"$sql was accepted"); "" }
      catch { case e: IllegalArgumentException => e.getMessage }
    Seq("'b'", "+1", "-1", "1.5", "NULL", "TRUE", "1 + 0", "CAST('1' AS INT)", "CURRENT_DATE", "RAND(7)").foreach { k =>
      // The message names the key as JSqlParser renders it: TRUE as true.
      val shown = if (k == "TRUE") "true" else k
      def refused(sql: String, clause: String): Unit = {
        val m = bindError(sql)
        assertTrue(s"$sql -> $m", m.startsWith(s"$clause $shown reads no column"))
      }
      refused(s"SELECT a, b FROM t ORDER BY $k", "ORDER BY")
      refused(s"SELECT a, b FROM t ORDER BY a, $k", "ORDER BY")
      refused(s"SELECT DISTINCT a FROM t ORDER BY $k", "ORDER BY")
      refused(s"SELECT a FROM t UNION ALL SELECT a FROM t ORDER BY $k", "ORDER BY")
      refused(s"SELECT b, COUNT(*) AS n FROM t GROUP BY b ORDER BY $k", "ORDER BY")
      refused(s"SELECT COUNT(*) AS n FROM t GROUP BY $k", "GROUP BY")
      refused(s"SELECT a, ROW_NUMBER() OVER (PARTITION BY $k ORDER BY a) AS r FROM t", "PARTITION BY")
      refused(s"SELECT a, ROW_NUMBER() OVER (ORDER BY $k) AS r FROM t", "ORDER BY")
    }
    // The advice: a quoted name is in double quotes, and a position is bare.
    assertEquals("ORDER BY 'b' reads no column, so it orders nothing; a column is written as its name (\"b\" in " +
      "quotes), and a position as a bare number (ORDER BY 2)", bindError("SELECT a, b FROM t ORDER BY 'b'"))
    assertEquals("PARTITION BY 'a' reads no column, so it partitions nothing; a column is written as its name " +
      "(\"a\" in quotes)", bindError("SELECT ROW_NUMBER() OVER (PARTITION BY 'a') AS r FROM t"))

    // Keys that read something still sort, group and partition: a position,
    // a quoted name, RAND(), an aggregate, a window, and a name whose output
    // column is a constant.
    assertEquals(Seq(3, 2, 1), column("SELECT a, b FROM t ORDER BY 1 DESC", cat, "a"))
    assertEquals(Seq("z", "y", "x"), column("SELECT a, b FROM t ORDER BY \"b\" DESC", cat, "b"))
    assertEquals(3, column("SELECT a FROM t ORDER BY RAND()", cat, "a").size)
    assertEquals(Seq(1L, 1L, 1L), column("SELECT COUNT(*) AS n FROM t GROUP BY 'x' || b", cat, "n"))
    assertEquals(Seq(1L, 1L, 1L), column("SELECT b, COUNT(*) AS n FROM t GROUP BY b ORDER BY COUNT(*)", cat, "n"))
    assertEquals(Seq(1L, 2L, 3L),
      column("SELECT a, ROW_NUMBER() OVER (ORDER BY a) AS r FROM t ORDER BY ROW_NUMBER() OVER (ORDER BY a)", cat, "r"))
    assertEquals(Set(1, 2, 3), column("SELECT a, 1 AS one FROM t ORDER BY one", cat, "a").toSet)
    assertEquals(Seq(1L, 1L, 1L), column("SELECT 'x' AS label, COUNT(*) AS n FROM t GROUP BY 1, b", cat, "n"))
  }

  /** A LIKE pattern that ends in its escape character escapes nothing, and a
    * negative SUBSTRING length takes nothing: each is an error, at bind time
    * when it is written as a constant and on the row otherwise, where the
    * pattern matched its escape character literally and the length gave ''
    * (plans/robustness/23). */
  @Test def aDanglingEscapeOrANegativeLengthIsAnError(): Unit = {
    val cat = clauseCatalog() // ts.s is 'Ab', NULL, 'xy', 'A_b'
    def bindError(sql: String): String =
      try { SqlEngine.execute(sql, cat); fail(s"$sql was accepted"); "" }
      catch { case e: IllegalArgumentException => e.getMessage }
    def runError(sql: String): String = {
      val q = SqlEngine.execute(sql, cat)
      try { collectAllRows(q); fail(s"$sql ran"); "" }
      catch { case e: IllegalArgumentException => e.getMessage }
    }
    assertEquals("The LIKE pattern 'Ab!' ends in its escape character, !, which escapes nothing; write !! to match one",
      bindError("SELECT id FROM ts WHERE s LIKE 'Ab!' ESCAPE '!'"))
    assertTrue(bindError("SELECT id FROM ts WHERE s ILIKE 'a_' ESCAPE '_'").startsWith("The LIKE pattern 'a_' ends in"))
    assertTrue(runError("SELECT id FROM ts WHERE s LIKE s || '!' ESCAPE '!'")
      .startsWith("The LIKE pattern 'Ab!' ends in its escape character"))
    // An escaped escape is no dangling one, and no escape at all is none.
    assertEquals(Seq(1), column("SELECT id FROM ts WHERE s || '!' LIKE 'Ab!!' ESCAPE '!'", cat, "id"))
    assertEquals(Seq(1), column("SELECT id FROM ts WHERE s || '!' LIKE 'Ab!' ESCAPE ''", cat, "id"))
    assertEquals(Seq(4), column("SELECT id FROM ts WHERE s LIKE 'A__b' ESCAPE '_'", cat, "id"))

    assertEquals("SUBSTRING's length -1 is negative", bindError("SELECT SUBSTRING(s, 2, -1) AS v FROM ts"))
    assertEquals("SUBSTRING's length -1 is negative", runError("SELECT SUBSTRING(s, 2, id - 2) AS v FROM ts"))
    assertEquals(Seq("", null, "", ""), column("SELECT SUBSTRING(s, 2, 0) AS v FROM ts ORDER BY id", cat, "v"))
  }

  /** Text casts to a number by the grammar CSV reads one by, and only to a
    * value the type holds. CAST read Java's: `' 5'` and `'5d'` were 5.0,
    * `'0x1p3'` 8.0, digits of any script an INT, `'1e400'` an infinity and
    * `'1e-400'` 0 (plans/robustness/24). A string literal beside a number is
    * read by the same rule, when the query is bound. */
  @Test def castReadsANumberAsCsvDoes(): Unit = {
    val cat = new Catalog
    cat.register("tn", CsvReader.fromPath(tmpCsv("tn.csv", "d\n1.5\n").toString, CsvOptions()))
    def bindError(sql: String): String =
      try { SqlEngine.execute(sql, cat); fail(s"$sql was accepted"); "" }
      catch { case e: IllegalArgumentException => e.getMessage }
    def one(sql: String): Any = collectAllRows(SqlEngine.execute(sql, cat)).head("v")
    val arabic = s"${0x0661.toChar}${0x0662.toChar}"
    for ((text, target, name) <- Seq(
           (" 5", "DOUBLE", "double"), ("5 ", "DOUBLE", "double"), ("5d", "DOUBLE", "double"),
           ("5f", "FLOAT", "float"), ("0x1p3", "DOUBLE", "double"), (arabic, "INT", "int"),
           (arabic, "BIGINT", "long"), ("1e400", "DOUBLE", "double"), ("-1e400", "DOUBLE", "double"),
           ("1e40", "FLOAT", "float"), ("1e-400", "DOUBLE", "double"), ("1e-50", "FLOAT", "float"),
           ("+NaN", "DOUBLE", "double"), ("Infinity ", "DOUBLE", "double")))
      assertEquals(s"Cannot cast '$text' to $name", bindError(s"SELECT CAST('$text' AS $target) AS v FROM tn"))
    // A string literal beside a number is read as its type by the same rule.
    assertEquals("Cannot cast ' 1e20' to double", bindError("SELECT d FROM tn WHERE d = ' 1e20'"))
    // The grammar's numbers still cast, up to the edges each type holds.
    assertEquals(7, one("SELECT CAST('007' AS INT) AS v"))
    assertEquals(5L, one("SELECT CAST('+5' AS BIGINT) AS v"))
    assertEquals(0.5, one("SELECT CAST('.5' AS DOUBLE) AS v"))
    assertEquals(5.0, one("SELECT CAST('5.' AS DOUBLE) AS v"))
    assertEquals(-1e-5, one("SELECT CAST('-1e-5' AS DOUBLE) AS v"))
    assertEquals(Double.MaxValue, one("SELECT CAST('1.7976931348623157e308' AS DOUBLE) AS v"))
    assertEquals(Double.MinPositiveValue, one("SELECT CAST('4.9e-324' AS DOUBLE) AS v"))
    assertEquals(0.0, one("SELECT CAST('0e400' AS DOUBLE) AS v"))
    assertEquals(1.0e38f, one("SELECT CAST('1e38' AS FLOAT) AS v"))
    assertTrue(one("SELECT CAST('NaN' AS DOUBLE) AS v").asInstanceOf[Double].isNaN)
    assertEquals(Double.NegativeInfinity, one("SELECT CAST('-Infinity' AS DOUBLE) AS v"))
  }

  /** A date or a timestamp past what its column stores is an error naming
    * it. A DATE is an INT of days and a TIMESTAMP a BIGINT of microseconds,
    * and `CAST('+999999999-12-31' AS DATE)` was `+466210-05-14`, wrapped
    * round in the vector while the row path kept the date it read
    * (plans/robustness/25). The first and last of each still cast. */
  @Test def aDateOrTimestampPastItsRangeIsAnError(): Unit = {
    val lastDay = java.time.LocalDate.ofEpochDay(Int.MaxValue)
    val firstDay = java.time.LocalDate.ofEpochDay(Int.MinValue)
    val firstMicro = java.time.Instant.EPOCH.plus(Long.MinValue, java.time.temporal.ChronoUnit.MICROS)
    val lastMicro = java.time.Instant.EPOCH.plus(Long.MaxValue, java.time.temporal.ChronoUnit.MICROS)
    val cat = new Catalog
    cat.register("tt", CsvReader.fromPath(tmpCsv("tt.csv", s"s\n+999999999-12-31\n${lastDay.plusDays(1)}\n").toString,
      CsvOptions()))
    def failure(sql: String): String =
      try { collectAllRows(SqlEngine.execute(sql, cat)); fail(s"$sql ran"); "" }
      catch { case e: IllegalArgumentException => e.getMessage }
    def one(sql: String): Any = collectAllRows(SqlEngine.execute(sql, cat)).head("v")
    assertEquals(lastDay, one(s"SELECT CAST('$lastDay' AS DATE) AS v"))
    assertEquals(firstDay, one(s"SELECT CAST('$firstDay' AS DATE) AS v"))
    assertEquals(firstMicro, one(s"SELECT CAST('$firstMicro' AS TIMESTAMP) AS v"))
    assertEquals(lastMicro, one(s"SELECT CAST('$lastMicro' AS TIMESTAMP) AS v"))
    assertEquals(s"${lastDay.plusDays(1)} is past the range of a DATE, about 5.8 million years either side of 1970",
      failure(s"SELECT CAST('${lastDay.plusDays(1)}' AS DATE) AS v"))
    assertTrue(failure("SELECT CAST('+999999999-12-31' AS DATE) AS v")
      .startsWith("+999999999-12-31 is past the range of a DATE"))
    assertTrue(failure(s"SELECT CAST('${lastMicro.plusNanos(1000)}' AS TIMESTAMP) AS v")
      .startsWith(s"${lastMicro.plusNanos(1000)} is past the range of a TIMESTAMP"))
    assertTrue(failure("SELECT CAST('+100000000-01-01' AS TIMESTAMP) AS v")
      .startsWith("+100000000-01-01T00:00:00Z is past the range of a TIMESTAMP"))
    // A DATE reaches millions of years further than a TIMESTAMP, so a date's
    // midnight may be none.
    assertTrue(failure("SELECT CAST(DATE '+300000-01-01' AS TIMESTAMP) AS v")
      .startsWith("+300000-01-01T00:00:00Z is past the range of a TIMESTAMP"))
    // Text in a column fails as it is read: the first row's.
    assertTrue(failure("SELECT CAST(s AS DATE) AS v FROM tt").startsWith("+999999999-12-31 is past the range of a DATE"))
  }

  // ---------------------------------------------------------------------------
  // The third audit (plans/robustness/30): wrong answers and refusals found by
  // running the engine against SQLite and by probes. Each test's comment
  // records the old answer.
  // ---------------------------------------------------------------------------

  private def auditCatalog(): Catalog = {
    val c = new Catalog
    val t = Schema(Vector(Field("g", DataType.StringType), Field("x", DataType.IntType), Field("a", DataType.IntType)))
    c.register("t", memView(t, Seq(Seq(Array[Any]("p", 10, 1), Array[Any]("p", 20, 2)), Seq(Array[Any]("q", 30, 3)))))
    val named = Schema(Vector(Field("_agg0", DataType.IntType), Field("x", DataType.IntType)))
    c.register("named", memView(named, Seq(Seq(Array[Any](1, 10), Array[Any](1, 20), Array[Any](2, 30)))))
    val ua = Schema(Vector(Field("id", DataType.IntType), Field("a", DataType.IntType)))
    c.register("u", memView(ua, Seq(Seq(Array[Any](1, 5), Array[Any](2, 6)))))
    c.register("v", memView(ua, Seq(Seq(Array[Any](1, 7), Array[Any](2, 8)))))
    c.register("e", memView(Schema(Vector(Field("g", DataType.StringType))), Seq(Seq())))
    val s = Schema(Vector(Field("v", DataType.StringType), Field("d", DataType.DecimalType(10, 9)),
      Field("x", DataType.DoubleType), Field("i", DataType.IntType)))
    c.register("s", memView(s, Seq(Seq(
      Array[Any]("x\uD83D\uDE00", dec("0.000000100"), 1e300, 1),
      Array[Any]("ab", dec("0.000000001"), 1e-50, 2),
      Array[Any]("\uD83D\uDE00\uD83D\uDE00", null, Double.NaN, 3)))))
    val wide = Schema(Vector(Field("i", DataType.IntType), Field("price", DataType.DecimalType(30, 25))))
    c.register("w", memView(wide, Seq(Seq(Array[Any](1, dec("1.5"))))))
    c.register("j", memView(Schema(Vector(Field("j", DataType.IntType))), Seq(Seq(Array[Any](10), Array[Any](20)))))
    c
  }

  private def rowsOf(sql: String, cat: Catalog): Seq[Seq[Any]] = {
    val q = SqlEngine.execute(sql, cat)
    collectAllRows(q).map(r => q.schema.fieldNames.map(r))
  }

  /** The aggregate output named its aggregates `_agg0`, `_agg1`, ... and found
    * each by that name, so a column of the input named `_agg0` was taken for
    * the first: `SUM(x)` over a GROUP BY `_agg0` returned the key, 1 and 2,
    * typed INT, and `HAVING _agg0 > 25` read the hidden SUM on a table with no
    * such column. */
  @Test def aColumnNamedLikeAnInternalSlotIsNoAggregate(): Unit = {
    val cat = auditCatalog()
    assertEquals((DataType.LongType, Seq(30L, 30L)),
      typedColumn("SELECT _agg0, SUM(x) AS s FROM named GROUP BY _agg0 ORDER BY _agg0", cat))
    assertEquals(Seq(Seq(1, 30L), Seq(2, 30L)),
      rowsOf("SELECT _agg0, SUM(x) AS s FROM named GROUP BY _agg0 HAVING SUM(x) > 25 ORDER BY _agg0", cat))
    assertTrue(bindRejection("SELECT g, SUM(x) AS s FROM t GROUP BY g HAVING _agg0 > 25", cat)
      .startsWith("Unknown column '_agg0'"))
  }

  /** A GROUP BY key is the same expression however it is written and wherever
    * it is: inside a larger expression, in HAVING and ORDER BY, in parentheses
    * beside another key, with its table. Each was refused (`Column 'a' must
    * appear in GROUP BY`), since a key was matched by its text, and only as a
    * whole SELECT item. A different expression is still no key. */
  @Test def aGroupByKeyIsReadWhereverItIsWritten(): Unit = {
    val cat = auditCatalog()
    assertEquals(Seq(Seq("P!", 2L), Seq("Q!", 1L)),
      rowsOf("SELECT UPPER(g) || '!' AS k, COUNT(*) AS n FROM t GROUP BY UPPER(g) ORDER BY k", cat))
    assertEquals(Seq(Seq("even", 1L), Seq("odd", 2L)), rowsOf(
      "SELECT CASE WHEN a % 2 = 0 THEN 'even' ELSE 'odd' END AS k, COUNT(*) AS n FROM t GROUP BY a % 2 ORDER BY k",
      cat))
    assertEquals(Seq(Seq(1, 2L)), rowsOf("SELECT a % 2 AS k, COUNT(*) AS n FROM t GROUP BY a % 2 HAVING a % 2 = 1", cat))
    assertEquals(Seq(Seq(1, 40L), Seq(0, 20L)),
      rowsOf("SELECT a % 2 AS k, SUM(x) AS n FROM t GROUP BY a % 2 ORDER BY (a % 2) + 0 DESC", cat))
    assertEquals(Seq(Seq(1, "p", 1L), Seq(0, "p", 1L), Seq(1, "q", 1L)),
      rowsOf("SELECT (a % 2) AS k, g, COUNT(*) AS n FROM t GROUP BY (a % 2), g ORDER BY g, k DESC", cat))
    assertEquals(Seq(Seq(2), Seq(3), Seq(4)), rowsOf("SELECT t.a + 1 AS k FROM t GROUP BY a + 1 ORDER BY k", cat))
    assertEquals("Column 'a' must appear in GROUP BY or inside an aggregate",
      bindRejection("SELECT a + 1 AS k FROM t GROUP BY 1 + a", cat))
  }

  /** `GROUP BY ()` groups by nothing: every row is one group. It was dropped,
    * so `SELECT 1 FROM t GROUP BY ()` returned a row for each of t's. */
  @Test def groupByNothingIsOneGroup(): Unit = {
    val cat = auditCatalog()
    assertEquals(Seq(Seq(1)), rowsOf("SELECT 1 AS one FROM t GROUP BY ()", cat))
    assertEquals(Seq(Seq(0L)), rowsOf("SELECT COUNT(*) AS n FROM e GROUP BY ()", cat))
    assertEquals("Column 'g' must appear in GROUP BY or inside an aggregate",
      bindRejection("SELECT g FROM t GROUP BY ()", cat))
  }

  /** An aggregate inside a window function's argument or in ORDER BY makes
    * the query an aggregate, over one group without a GROUP BY, as in
    * Postgres. Each was refused as an aggregate out of place. */
  @Test def anAggregateInAWindowOrOrderByMakesTheQueryOne(): Unit = {
    val cat = auditCatalog()
    assertEquals(Seq(Seq(3L)), rowsOf("SELECT SUM(COUNT(*)) OVER () AS s FROM t", cat))
    assertEquals(Seq(Seq(1L)), rowsOf("SELECT RANK() OVER (ORDER BY SUM(x)) AS r FROM t", cat))
    assertEquals(Seq(Seq(1)), rowsOf("SELECT 1 AS one FROM t ORDER BY COUNT(*)", cat))
    assertEquals("Column 'a' must appear in GROUP BY or inside an aggregate",
      bindRejection("SELECT a FROM t ORDER BY COUNT(*)", cat))
  }

  /** A star names no column: over a relation with two columns of one name,
    * `SELECT *` returns each as itself, in position, as the relation does,
    * and only a reference by name is ambiguous (decision 2 of
    * plans/testing/28). The star was written out as the names of its columns
    * and bound again, so `WITH c AS (SELECT a AS x, b AS x FROM t) SELECT *
    * FROM c` failed, `Ambiguous column reference 'x' matches 2 columns`, and
    * so did a star over a CTE of a join of two tables that share a name. */
  @Test def aStarOverTwoColumnsOfOneNameReturnsEachAsItself(): Unit = {
    val cat = messageCatalog() // t.a is 1, 2, 2, 3; t.b is 10, 20, NULL, 40
    def rows(sql: String): (Seq[String], Seq[Seq[Any]]) = {
      val q = SqlEngine.execute(sql, cat)
      val names = q.schema.fieldNames
      val all = scala.collection.mutable.ArrayBuffer.empty[Seq[Any]]
      q.batches.foreach(b => (0 until b.numRows).foreach(r =>
        all += names.indices.map(c => if (b.column(c).isNull(r)) null else b.column(c).getBoxed(r))))
      (names, all.toSeq)
    }
    val twice = "WITH c AS (SELECT a AS x, b AS x FROM t WHERE b IS NOT NULL)"
    val each = (Seq("x", "x"), Seq(Seq(1, 10), Seq(2, 20), Seq(3, 40)))
    assertEquals(each, rows(s"$twice SELECT * FROM c ORDER BY 1"))
    assertEquals(each, rows(s"$twice SELECT c.* FROM c ORDER BY 1"))
    assertEquals((Seq("x", "x"), Seq(Seq(3, 40), Seq(2, 20), Seq(1, 10))), rows(s"$twice SELECT * FROM c ORDER BY 2 DESC"))
    assertEquals((Seq("x", "x", "n"), Seq(Seq(1, 10, 1L), Seq(2, 20, 1L), Seq(3, 40, 1L))),
      rows(s"$twice SELECT *, COUNT(*) AS n FROM c GROUP BY 1, 2 ORDER BY 1"))
    assertEquals((Seq("a", "b", "s", "a", "b"), Seq(Seq(1, 10, "x", 1, 100), Seq(2, 20, "7", 2, 200), Seq(2, null, null, 2, 200))),
      rows("WITH j AS (SELECT * FROM t JOIN u ON t.a = u.a) SELECT * FROM j ORDER BY 1, 2 NULLS LAST"))
    // A name two columns have is ambiguous wherever it is written.
    assertEquals("Ambiguous column reference 'x' matches 2 columns", bindRejection(s"$twice SELECT x FROM c", cat))
    assertEquals("ORDER BY x is ambiguous: output columns 1 and 2 are each named x; order by the position of the one you mean",
      bindRejection(s"$twice SELECT * FROM c ORDER BY x", cat))
    assertEquals("Ambiguous column reference 'x' matches 2 columns",
      bindRejection(s"$twice SELECT COUNT(*) AS n FROM c GROUP BY x", cat))
  }

  /** A name two inputs have is ambiguous in a grouped query as it is in WHERE.
    * The SELECT list read it by the GROUP BY key's name, so it took `u.a`. */
  @Test def aNameTwoInputsHaveIsAmbiguousInAGroupedQuery(): Unit = {
    val cat = auditCatalog()
    assertEquals("Ambiguous column reference 'a' matches 2 columns",
      bindRejection("SELECT a FROM u JOIN v ON u.id = v.id GROUP BY u.a", cat))
    assertEquals(Seq(Seq(5), Seq(6)), rowsOf("SELECT u.a FROM u JOIN v ON u.id = v.id GROUP BY u.a ORDER BY 1", cat))
  }

  /** A LIKE pattern reads a character outside the Basic Multilingual Plane, an
    * emoji, as one character, as the string it matches holds it: the pattern
    * split it into halves, which matched nothing, so a pattern holding one
    * matched no string, not even itself. */
  @Test def likeReadsACharacterOutsideTheBasicPlaneWhole(): Unit = {
    val cat = auditCatalog()
    assertEquals(Seq(Seq("x\uD83D\uDE00", true, true, true), Seq("ab", false, false, false),
      Seq("\uD83D\uDE00\uD83D\uDE00", false, true, true)),
      rowsOf("SELECT v, v LIKE 'x\uD83D\uDE00' AS a, v LIKE '%\uD83D\uDE00' AS b, v LIKE '_\uD83D\uDE00' AS c FROM s " +
        "ORDER BY i", cat))
    assertEquals(Seq(Seq(true)), rowsOf("SELECT 'a\uD83D\uDE00' LIKE 'a#\uD83D\uDE00' ESCAPE '#' AS m", cat))
  }

  /** A DECIMAL casts to the digits CSV writes for it: its `toString` was
    * scientific past six zeros after the point, `1.00E-7` and `1E-9`. */
  @Test def aDecimalCastsToItsDigits(): Unit = {
    val cat = auditCatalog()
    assertEquals(Seq(Seq("0.000000100"), Seq("0.000000001"), Seq(null)),
      rowsOf("SELECT CAST(d AS STRING) AS t FROM s ORDER BY i", cat))
  }

  /** `{d '...'}` and `{ts '...'}` are read as `DATE '...'` and `TIMESTAMP
    * '...'` are, strictly. They were read leniently: `{d '2026-02-30'}` was
    * 2026-03-02 and `{ts '2026-02-30 25:61:00'}` 2026-03-03 02:01. */
  @Test def aJdbcEscapeLiteralIsReadAsItsTypedLiteralIs(): Unit = {
    val cat = auditCatalog()
    assertEquals(Seq(Seq(java.time.LocalDate.parse("2026-01-05"), java.time.Instant.parse("2026-01-05T05:30:21Z"))),
      rowsOf("SELECT {d '2026-01-05'} AS x, {ts '2026-01-05 05:30:21'} AS y", cat))
    assertEquals("Cannot cast '2026-02-30' to date", bindRejection("SELECT {d '2026-02-30'} AS x", cat))
    assertEquals("Cannot cast '2026-1-5' to date", bindRejection("SELECT {d '2026-1-5'} AS x", cat))
    assertEquals("Cannot cast '2026-02-30 25:61:00' to timestamp",
      bindRejection("SELECT {ts '2026-02-30 25:61:00'} AS y", cat))
  }

  /** A UNION arm written with `*` reads a number after it as the decimal it
    * is written as beside a DECIMAL arm, as any other arm does: it was read
    * through a DOUBLE, so 0.1000000000000000000001 became 0.1. */
  @Test def aUnionArmWithAStarKeepsALiteralsDigits(): Unit = {
    val cat = auditCatalog()
    for (star <- Seq("*", "j.*"))
      assertEquals(Seq("1.5", "0.1000000000000000000001", "0.1000000000000000000001"),
        typedColumn(s"SELECT i, price FROM w UNION ALL SELECT $star, 0.1000000000000000000001 FROM j ORDER BY 1", cat)._2
          .map(_.asInstanceOf[java.math.BigDecimal].stripTrailingZeros.toPlainString))
  }

  /** A DOUBLE casts to a FLOAT that holds it or is an error, as text does: one
    * past a FLOAT's range was Infinity and one too small for it 0. NaN casts. */
  @Test def aDoubleOutsideAFloatIsNoFloat(): Unit = {
    val cat = auditCatalog()
    assertEquals("Float overflow: 1.0E300 does not fit FLOAT",
      thrownBy("SELECT CAST(x AS FLOAT) AS f FROM s WHERE i = 1", cat).getMessage)
    assertEquals("Float underflow: 1.0E-50 is too small for a FLOAT, which would read it as 0",
      thrownBy("SELECT CAST(x AS FLOAT) AS f FROM s WHERE i = 2", cat).getMessage)
    assertTrue(rowsOf("SELECT CAST(x AS FLOAT) AS f FROM s WHERE i = 3", cat).head.head.asInstanceOf[Float].isNaN)
  }

  /** Of two equal zeros GREATEST gives 0.0 and LEAST -0.0, whatever order
    * they come in, as MAX and MIN do: the first written won. */
  @Test def greatestAndLeastOfTwoZerosDoNotDependOnOrder(): Unit = {
    val row = rowsOf("SELECT GREATEST(-0.0, 0.0) AS a, GREATEST(0.0, -0.0) AS b, LEAST(0.0, -0.0) AS c, " +
      "LEAST(-0.0, 0.0) AS d", auditCatalog()).head
    assertEquals(Seq(0.0, 0.0, -0.0, -0.0).map(java.lang.Double.doubleToRawLongBits),
      row.map(v => java.lang.Double.doubleToRawLongBits(v.asInstanceOf[Double])))
  }

  /** A negative scale written in the query types ROUND of a DECIMAL as a
    * positive one does: `-1` binds as a minus over 1, which the type rule did
    * not read, so `ROUND(d, -1)` kept the DECIMAL(10,9)'s scale. */
  @Test def roundAtANegativeScaleTypesADecimalByIt(): Unit = {
    assertEquals((DataType.DecimalType(2, 0), Seq(dec("0"), dec("0"), null)),
      typedColumn("SELECT i, ROUND(d, -1) AS r FROM s ORDER BY i", auditCatalog()))
  }

  /** A unary plus is arithmetic, on a number, as a minus is: `+'abc'` and
    * `+TRUE` were their operands. SIGN of NaN is an error, as NaN has no sign
    * an INT can say; it was 0. */
  @Test def aUnaryPlusIsArithmeticAndNaNHasNoSign(): Unit = {
    val cat = auditCatalog()
    assertEquals("Arithmetic on STRING is not supported; CAST it to a number, or use || to join text",
      bindRejection("SELECT +'abc' AS p", cat))
    assertEquals("Arithmetic on BOOLEAN is not supported", bindRejection("SELECT +TRUE AS p", cat))
    assertEquals(Seq(Seq(1), Seq(2), Seq(3)), rowsOf("SELECT +i AS p FROM s ORDER BY i", cat))
    assertEquals("SIGN of NaN is not defined; NaN is neither positive, negative nor zero",
      thrownBy("SELECT SIGN(x) AS g FROM s WHERE i = 3", cat).getMessage)
  }

  /** AVG of BIGINTs divides their exact sum once, so its answer is the DOUBLE
    * nearest the mean however the rows are partitioned. They were summed as
    * doubles, which past 2^53 dropped low digits differently in each order:
    * 1.8014398509481985E15 over one partition, 1.8014398509481988E15 over two. */
  @Test def avgOfIntegersIsTheMeanOfTheirExactSum(): Unit = {
    val schema = Schema(Vector(Field("x", DataType.LongType)))
    val values = Seq(9007199254740992L, 1L, 1L, 1L, 1L).map(v => Array[Any](v))
    for (layout <- Seq(Seq(values), Seq(values.take(1), values.drop(1)), values.map(Seq(_)))) {
      val cat = new Catalog
      cat.register("l", memView(schema, layout))
      assertEquals(1.8014398509481992E15, rowsOf("SELECT AVG(x) AS a FROM l", cat).head.head)
      assertEquals(1.8014398509481992E15, rowsOf("SELECT AVG(x) OVER () AS a FROM l", cat).head.head)
    }
  }

  /** A RANGE offset over a FLOAT or DOUBLE key is a DOUBLE, which holds no
    * offset past its range, as it holds no such literal: `1e309 PRECEDING`
    * made an infinite key's frame NaN, missing its own row. */
  @Test def aRangeOffsetNoDoubleHoldsIsRefusedOverAFloatKey(): Unit = {
    val cat = auditCatalog()
    assertEquals("A RANGE frame's PRECEDING offset 1E+309 is too large for a DOUBLE, which holds at most " +
      "1.7976931348623157E308",
      bindRejection("SELECT SUM(i) OVER (ORDER BY x RANGE BETWEEN 1e309 PRECEDING AND CURRENT ROW) AS s FROM s", cat))
    rowsOf("SELECT SUM(i) OVER (ORDER BY i RANGE BETWEEN 1e309 PRECEDING AND CURRENT ROW) AS s FROM s", cat)
  }

  /** Every LIKE keyword but LIKE and ILIKE is refused by name. JSqlParser
    * parses REGEXP_LIKE, MATCH_REGEXP and the MATCH_ keywords as a LIKE with
    * that keyword, and the binder took each for LIKE: `'axb' REGEXP_LIKE
    * 'a.b'` was false and `'axb' MATCH_ANY 'a%'` true (found by
    * plans/testing/28's enum check). */
  @Test def everyLikeKeywordButLikeAndIlikeIsRefusedByName(): Unit = {
    val cat = messageCatalog()
    val regex = "the engine has no regular-expression matching"
    val fullText = "the engine has no full-text search; write LIKE"
    Seq("RLIKE" -> regex, "REGEXP" -> regex, "REGEXP_LIKE" -> regex, "MATCH_REGEXP" -> regex,
      "MATCH_ANY" -> fullText, "MATCH_ALL" -> fullText, "MATCH_PHRASE" -> fullText,
      "MATCH_PHRASE_PREFIX" -> fullText).foreach { case (keyword, advice) =>
      assertEquals(s"$keyword is not supported; $advice", bindRejection(s"SELECT a FROM t WHERE s $keyword 'x'", cat))
      assertEquals(s"$keyword is not supported; $advice", bindRejection(s"SELECT a FROM t WHERE s NOT $keyword 'x'", cat))
    }
    assertEquals(Seq(Seq(1)), rowsOf("SELECT a FROM t WHERE s LIKE 'x' AND s ILIKE 'X'", cat))
  }

  /** A RANGE offset with a sign before it is the number it is, so a negative
    * one is refused as negative: `-1 PRECEDING` was refused as no number
    * written in the query, where a minus over a number is one
    * (plans/testing/28, finding 4). */
  @Test def aNegativeRangeOffsetIsRefusedAsNegative(): Unit = {
    val cat = auditCatalog()
    def frame(f: String) = s"SELECT SUM(i) OVER (ORDER BY i RANGE BETWEEN $f) AS s FROM s"
    assertEquals("A RANGE frame's PRECEDING offset must not be negative, and -1 is",
      bindRejection(frame("-1 PRECEDING AND CURRENT ROW"), cat))
    assertEquals("A RANGE frame's FOLLOWING offset must not be negative, and -2.5 is",
      bindRejection(frame("CURRENT ROW AND -2.5 FOLLOWING"), cat))
    assertEquals("A RANGE frame's PRECEDING offset must be a number written in the query",
      bindRejection(frame("1 + 1 PRECEDING AND CURRENT ROW"), cat))
    assertEquals(rowsOf(frame("1 PRECEDING AND CURRENT ROW"), cat), rowsOf(frame("+1 PRECEDING AND CURRENT ROW"), cat))
  }

  /** A FROM gives each of its tables a name of its own: `x.b` read whichever
    * of `t x JOIN u x` had a column `b`, and `t JOIN t` bound its names the
    * same way. Postgres refuses both. */
  @Test def aNameFromGivesTwoTablesIsRefused(): Unit = {
    val cat = auditCatalog()
    assertEquals("FROM names two tables x; give each its own alias (FROM t a JOIN t b ON ...)",
      bindRejection("SELECT x.id FROM u x JOIN v x ON x.id = x.a", cat))
    assertEquals("FROM names two tables U; give each its own alias (FROM t a JOIN t b ON ...)",
      bindRejection("SELECT u.id FROM u CROSS JOIN U", cat))
    assertEquals(Seq(Seq(1, 1), Seq(2, 2)), rowsOf("SELECT x.id, y.id AS id2 FROM u x JOIN u y ON x.id = y.id ORDER BY 1", cat))
  }

  /** ORDER BY, LIMIT, OFFSET and FETCH before a UNION's last arm belong in
    * the arm's parentheses: SQL gives them no meaning there, and they were
    * applied to that arm alone, where Postgres, MySQL and SQLite refuse. */
  @Test def aTailClauseBeforeTheLastArmOfAUnionIsRefused(): Unit = {
    val cat = auditCatalog()
    for ((sql, clause) <- Seq(
        "SELECT a FROM t LIMIT 1 UNION ALL SELECT a FROM u" -> "LIMIT",
        "SELECT a FROM t ORDER BY a UNION ALL SELECT a FROM u" -> "ORDER BY",
        "SELECT a FROM t UNION ALL SELECT a FROM u ORDER BY a DESC LIMIT 1 UNION ALL SELECT a FROM v" -> "ORDER BY"))
      assertEquals(s"$clause before the last arm of a UNION is not supported; put the arm in parentheses, " +
        s"(SELECT ... $clause ...), to apply it to that arm, or write it after the last arm to apply it to the whole union",
        bindRejection(sql, cat))
    assertEquals(Seq(Seq(3), Seq(5), Seq(6)),
      rowsOf("(SELECT a FROM t ORDER BY a DESC LIMIT 1) UNION ALL SELECT a FROM u ORDER BY 1", cat))
  }

  /** Division and % by zero are NULL for a FLOAT and a DOUBLE as for every
    * other number type (the user's choice, as Spark's): IEEE's answer was an
    * infinity or NaN, `7.0 / 0` was Infinity. An overflow is still IEEE's. */
  @Test def divisionByZeroIsNullForEveryNumberType(): Unit = {
    val cat = auditCatalog()
    assertEquals(Seq(Seq(null, null, null, null, null, null)),
      rowsOf("SELECT 7.0 / 0 AS a, 0.0 / 0.0 AS b, 7.0 % 0 AS c, -1.5 / -0.0 AS d, MOD(2.5, 0.0) AS e, " +
        "CAST(1 AS FLOAT) / 0 AS f", cat))
    assertEquals(Seq(Seq(null, null), Seq(1.0, 0.0)),
      rowsOf("SELECT CAST(i - 1 AS DOUBLE) / CAST(i - 1 AS DOUBLE) AS q, CAST(i AS DOUBLE) % (i - 1) AS r FROM s " +
        "WHERE i < 3 ORDER BY i", cat))
    assertEquals(Double.PositiveInfinity, rowsOf("SELECT 1e308 * 10 AS o", cat).head.head)
  }

  /** TRIM removes the spaces a string starts and ends with, as SQL's does
    * (the user's choice): Java's `trim` took tabs, line breaks and every other
    * character up to U+0020 too. */
  @Test def trimRemovesSpacesOnly(): Unit = {
    val cat = auditCatalog()
    assertEquals(Seq(Seq("a", "\tb\n", "", null)),
      rowsOf("SELECT TRIM('  a  ') AS a, TRIM(' \tb\n ') AS b, TRIM('   ') AS c, TRIM(CAST(NULL AS STRING)) AS d", cat))
    val tabbed = new Catalog
    tabbed.register("tt", memView(Schema(Vector(Field("s", DataType.StringType))), Seq(Seq(Array[Any]("\t x \t")))))
    assertEquals(Seq(Seq("\t x \t")), rowsOf("SELECT TRIM(s) AS t FROM tt", tabbed))
  }

  /** LENGTH and SUBSTRING count characters, Unicode code points, as SQL does
    * (the user's choice): an emoji, two chars in Java, is one. Counted in
    * chars, SUBSTRING cut one in half, and half a character is no text: a
    * spill wrote it as `?`, so `MAX(SUBSTRING(s, 1, 1))` changed with spill. */
  @Test def lengthAndSubstringCountCharacters(): Unit = {
    val cat = auditCatalog()
    assertEquals(Seq(Seq(4, "\uD83D\uDE00", "yz", "\uD83D\uDE00")),
      rowsOf("SELECT LENGTH('x\uD83D\uDE00yz') AS l, SUBSTRING('x\uD83D\uDE00yz', 2, 1) AS a, SUBSTRING('x\uD83D\uDE00yz', 3) AS b, " +
        "SUBSTRING('\uD83D\uDE00\uD83D\uDE00', 2, 5) AS c", cat))
    val grouped = "SELECT i, MAX(SUBSTRING(v, 1, 1)) AS m FROM s GROUP BY i ORDER BY i"
    val spilled = SqlEngine.execute(grouped, cat, ExecutionOptions(spillEnabled = true, spillThresholdBytes = Some(1L)))
    assertEquals(rowsOf(grouped, cat), collectAllRows(spilled).map(r => Seq(r("i"), r("m"))))
    assertEquals(Seq(Seq(1, "x"), Seq(2, "a"), Seq(3, "\uD83D\uDE00")), rowsOf(grouped, cat))
  }

  /** UPPER and LOWER map each character to one character, by Unicode's
    * simple case mapping (plans/testing/15, decision 2): a sharp s stays itself
    * under UPPER, where the full mapping Java's `String.toUpperCase` applies
    * made it `SS`, and a capital I with a dot above lowers to `i`, where it
    * became `i` and a combining dot. A string keeps its length, and over the
    * plan's table `s ILIKE p`, `UPPER(s) LIKE UPPER(p)` and `LOWER(s) LIKE
    * LOWER(p)` give one answer, where they gave three. */
  @Test def upperAndLowerMapOneCharacterToOne(): Unit = {
    def ch(codePoints: Int*): String = new String(codePoints.toArray, 0, codePoints.length)
    val sharpS = ch(0xdf)
    val dottedI = ch(0x130)
    val fi = ch(0xfb01)
    val street = s"stra${sharpS}e"
    val cat = new Catalog
    cat.register("u", memView(Schema(Vector(Field("s", DataType.StringType))),
      Seq(Seq(Array[Any](sharpS), Array[Any](dottedI), Array[Any](street), Array[Any](fi), Array[Any]("ab")))))
    assertEquals(Seq(Seq(sharpS, "i", fi, fi, "I", ch(0xff41), ch(0x41, 0x130), 6, 6)), rowsOf(
      s"SELECT UPPER('$sharpS') AS a, LOWER('$dottedI') AS b, UPPER('$fi') AS c, LOWER('$fi') AS d, " +
        s"UPPER('${ch(0x131)}') AS e, LOWER('${ch(0xff21)}') AS f, UPPER('a$dottedI') AS g, " +
        s"LENGTH(UPPER('$street')) AS h, LENGTH(LOWER('$street')) AS i", cat))
    // The plan's table, each value with ILIKE, UPPER(s) LIKE UPPER(p) and
    // LOWER(s) LIKE LOWER(p) against 'SS' and against '_', and the lengths.
    val table = rowsOf("SELECT s, s ILIKE 'SS' AS i1, UPPER(s) LIKE UPPER('SS') AS u1, LOWER(s) LIKE LOWER('SS') AS l1, " +
      "s ILIKE '_' AS i2, UPPER(s) LIKE UPPER('_') AS u2, LOWER(s) LIKE LOWER('_') AS l2, LENGTH(s) AS n, " +
      "LENGTH(UPPER(s)) AS nu, LENGTH(LOWER(s)) AS nl FROM u", cat)
    def row(v: String, one: Boolean, n: Int) = Seq(v, false, false, false, one, one, one, n, n, n)
    assertEquals(Seq(row(sharpS, one = true, 1), row(dottedI, one = true, 1), row(street, one = false, 6),
      row(fi, one = true, 1), row("ab", one = false, 2)), table)
    // Both paths: the vector path over the column and the row path over a
    // CASE that reads one row at a time.
    assertEquals(Seq(Seq(sharpS, sharpS)), rowsOf(s"SELECT UPPER(s) AS v, CASE WHEN LENGTH(s) = 1 THEN UPPER(s) END " +
      s"AS w FROM u WHERE s = '$sharpS'", cat))
  }

  /** A simple CASE's operand and a BETWEEN's are read once per row, as in
    * Postgres (the user's choice). Read once per WHEN, a RAND() operand met a
    * fresh value at each WHEN, so about 30% of rows matched none of three
    * that cover every value; read twice, `RAND() BETWEEN 0.25 AND 0.75` held
    * on 56% of rows. */
  @Test def aRandomOperandIsReadOnce(): Unit = {
    val schema = Schema(Vector(Field("id", DataType.IntType)))
    val cat = new Catalog
    cat.register("many", memView(schema, (0 until 4).map(p => (0 until 5000).map(r => Array[Any](p * 5000 + r)))))
    assertEquals(Seq(Seq(0L)), rowsOf("SELECT COUNT(*) AS n FROM many WHERE CASE CAST(FLOOR(RAND() * 3) AS INT) " +
      "WHEN 0 THEN 'a' WHEN 1 THEN 'b' WHEN 2 THEN 'c' END IS NULL", cat))
    val inside = rowsOf("SELECT COUNT_IF(RAND() BETWEEN 0.25 AND 0.75) AS n FROM many", cat).head.head.asInstanceOf[Long]
    assertTrue(s"$inside of 20000", inside > 9000 && inside < 11000)
    val outside = rowsOf("SELECT COUNT_IF(RAND() NOT BETWEEN 0.25 AND 0.75) AS n FROM many", cat).head.head.asInstanceOf[Long]
    assertTrue(s"$outside of 20000", outside > 9000 && outside < 11000)
    // An operand that reads no RAND() is still the comparisons it was.
    assertEquals(Seq(Seq(5000L)), rowsOf("SELECT COUNT(*) AS n FROM many WHERE id BETWEEN 5000 AND 9999", cat))
  }

  /** An aggregate with no GROUP BY keys holds one group, so it never spills:
    * it spilled its one state at the threshold like a grouped one, and with
    * no aggregates either, `SELECT 1 FROM t GROUP BY ()`, the state had no
    * columns and every spill failed with parquet's `Cannot write a schema
    * with an empty group`. Found by `slt_test`'s spill mode. */
  @Test def anAggregateWithoutKeysNeverSpills(): Unit = {
    val cat = auditCatalog()
    val spill = ExecutionOptions(spillEnabled = true, spillThresholdBytes = Some(1L))
    def spilled(sql: String): Seq[Seq[Any]] = {
      val q = SqlEngine.execute(sql, cat, spill)
      collectAllRows(q).map(r => q.schema.fieldNames.map(r))
    }
    assertEquals(Seq(Seq(1)), spilled("SELECT 1 AS one FROM t GROUP BY ()"))
    assertEquals(Seq(Seq(3L, 60L)), spilled("SELECT COUNT(*) AS n, SUM(x) AS s FROM t"))
    assertEquals(Seq(Seq("p", 2L), Seq("q", 1L)), spilled("SELECT g, COUNT(*) AS n FROM t GROUP BY g ORDER BY g"))
  }

  /** An IN list needs a value, as in standard SQL and Postgres (the user's
    * choice): the parser read `x IN ()`, and it ran, `1 NOT IN ()` TRUE but
    * `NULL NOT IN ()` NULL, where a list of nothing holds neither. Found by
    * SQLite's sqllogictest corpus, which allows the empty list. */
  @Test def anEmptyInListIsRefused(): Unit = {
    val cat = auditCatalog()
    for ((sql, word) <- Seq("SELECT x FROM t WHERE x IN ()" -> "IN", "SELECT x FROM t WHERE NULL NOT IN ()" -> "NOT IN")) {
      val e = try { SqlEngine.execute(sql, cat); null } catch { case e: IllegalArgumentException => e }
      assertNotNull(sql, e)
      assertEquals(s"$word needs at least one value in its list", e.getMessage)
    }
  }

  /** Two signs in a row are refused naming them: JSqlParser, in every
    * version, cannot read `- -3` as a sign of a signed number, and said
    * `Encountered unexpected token: "SELECT"`. A sign after an operator's,
    * `5 - -3`, is one sign and parses; signs in a string or a comment are
    * text; and a query that fails to parse for another reason says so. */
  @Test def twoSignsInARowAreRefusedNamingThem(): Unit = {
    val cat = auditCatalog()
    def refusal(sql: String): String =
      try { SqlEngine.execute(sql, cat); fail(s"expected a refusal: $sql"); "" }
      catch { case e: IllegalArgumentException => e.getMessage }
    assertEquals("SQL parse error: two signs in a row, '- -' at line 1, column 8, cannot be parsed; put the second " +
      "sign and what it applies to in parentheses, as in -(-3)", refusal("SELECT - -3 AS v"))
    assertTrue(refusal("SELECT x / - + 2 AS v FROM t").contains("two signs in a row, '- +' at line 1, column 12"))
    assertTrue(refusal("SELECT x\n  FROM t WHERE x > + - 2").contains("'+ -' at line 2, column 20"))
    assertEquals(Seq(Seq(8, 3)), rowsOf("SELECT 5 - - 3 AS a, -(-3) AS b", cat))
    assertEquals(Seq(Seq("- -", 1)), rowsOf("SELECT '- -' AS s, 1 -- - - 2\n AS n", cat))
    assertFalse(refusal("SELECT - -3 FROM").contains("two signs"))
  }

  /** JSqlParser 5.3 reads four parentheses deep inside a call, which 5.0
    * refused as a parse error, and TRUE and FALSE as literals in every
    * position: 5.0 parsed them as names, and the binder read a column named
    * `true` first. A column of that name is written in quotes. */
  @Test def theParserReadsNestedParenthesesAndBooleanLiterals(): Unit = {
    val cat = auditCatalog()
    assertEquals(Seq(Seq(false), Seq(true), Seq(true)),
      rowsOf("SELECT COALESCE((((x > 10))), FALSE) AS c FROM t ORDER BY x", cat))
    assertEquals(Seq(Seq(true, false, 3L)), rowsOf("SELECT TRUE AS t, NOT TRUE AS f, COUNT(*) AS n FROM t WHERE TRUE", cat))
    val named = new Catalog
    named.register("b", memView(Schema(Vector(Field("true", DataType.IntType))), Seq(Seq(Array[Any](7)))))
    assertEquals(Seq(Seq(7, true)), rowsOf("SELECT \"true\" AS c, true AS l FROM b", named))
  }

  // ---- ExecutionOptions.stopped ------------------------------------------------

  /** `parts` partitions of 4-row batches without end, counting what it serves. */
  private final class Endless(parts: Int) extends CatalogView {
    val served = new java.util.concurrent.atomic.AtomicInteger
    val schema: Schema = Schema(Vector(Field("k", DataType.IntType), Field("v", DataType.IntType)))
    def numPartitions: Int = parts
    def readPartition(p: Int): Iterator[ColumnarBatch] = Iterator.continually {
      val b = new ColumnarBatch(schema, 4)
      (0 until 4).foreach { r => b.column(0).setBoxed(r, r % 2); b.column(1).setBoxed(r, r) }
      b.setNumRows(4)
      served.incrementAndGet()
      b
    }
  }

  /** Options that stop the query once its scans have asked `after` times. */
  private def stoppingAfter(after: Int): ExecutionOptions = {
    val asked = new java.util.concurrent.atomic.AtomicInteger
    ExecutionOptions(stopped = () => asked.incrementAndGet() > after)
  }

  private def stops(run: => Unit): Unit =
    try { run; fail("the query did not stop") }
    catch {
      case e: Throwable =>
        if (!Iterator.iterate(e)(_.getCause).takeWhile(_ != null).exists(_.isInstanceOf[QueryStoppedException])) throw e
    }

  @Test def aQueryStopsAtTheNextBatchEachScanReadsOnceItsOptionsSaySo(): Unit = {
    val endless = new Endless(parts = 3)
    val cat = catalogWith("t" -> endless)
    // A grouped aggregate reads its partitions on the pool's threads.
    stops(SqlEngine.execute("SELECT k, SUM(v) AS s FROM t GROUP BY k", cat, stoppingAfter(10)).batches.foreach(_ => ()))
    assertTrue(s"served ${endless.served.get}", endless.served.get <= 10)
    // So does a join, on both sides.
    val both = new Endless(parts = 2)
    val cat2 = catalogWith("t" -> both)
    cat2.register("u", new Endless(parts = 2))
    stops(SqlEngine.execute("SELECT t.k FROM t JOIN u ON t.k = u.k", cat2, stoppingAfter(6)).batches.foreach(_ => ()))
    assertTrue(s"served ${both.served.get}", both.served.get <= 6)
  }

  @Test def aStopReachesACteTheQueryMaterializesAsItPlans(): Unit = {
    val p = tmpCsv("a.csv", "x\n1\n2\n")
    val cat = catalogWith("t" -> CsvReader.fromPath(p.toString, CsvOptions()))
    val twice = "WITH q AS (SELECT x FROM t) SELECT a.x FROM q a JOIN q b ON a.x = b.x"
    stops(SqlEngine.execute(twice, cat, ExecutionOptions(stopped = () => true)).batches.foreach(_ => ()))
    // Never stopped, it answers.
    assertEquals(Seq(1, 2), collectAllRows(SqlEngine.execute(twice, cat, ExecutionOptions())).map(_("x").asInstanceOf[Int]).sorted)
  }

  /** A GROUP BY takes a row whose key is the row before it's into that row's
    * group without a lookup: a BIGINT key equal to the last, a column or
    * computed, or a string key that is the very object the last row held, as a
    * reader's dictionary gives it. Neither may carry a group across a NULL
    * (`0, NULL, 0` is two groups) nor keep apart equal strings that are
    * different objects. */
  @Test def aGroupByKeepsRunsOfOneKeyTogetherAndNoMore(): Unit = {
    val schema = Schema(Vector(Field("k", DataType.LongType), Field("s", DataType.StringType),
      Field("v", DataType.DoubleType)))
    val buy = "BUY"
    val otherBuy = new String("BUY".toCharArray)
    val keys: Seq[Any] = Seq(0L, null, 0L, 0L, null, null, 1L, 1L, 0L, null, 2L, 2L)
    val strs: Seq[Any] = Seq(buy, buy, null, null, otherBuy, buy, null, "SELL", "SELL", otherBuy, null, buy)
    val rows = keys.indices.map(i => Array[Any](keys(i), strs(i), (i + 1).toDouble))
    // One batch, and the same rows split across two partitions.
    for (parts <- Seq(Seq(rows), Seq(rows.take(5), rows.drop(5)))) {
      val cat = catalogWith("t" -> memView(schema, parts))
      def grouped(sql: String): Map[Any, (Long, Double)] =
        collectAllRows(SqlEngine.execute(sql, cat)).map(r =>
          r("g") -> (r("n").asInstanceOf[Long], r("total").asInstanceOf[Double])).toMap
      val byKey = keys.zipWithIndex.groupBy(_._1).map { case (k, xs) => k -> (xs.size.toLong, xs.map(_._2 + 1.0).sum) }
      assertEquals(byKey, grouped("SELECT k AS g, COUNT(*) AS n, SUM(v) AS total FROM t GROUP BY k"))
      val byStr = strs.zipWithIndex.groupBy(_._1).map { case (k, xs) => k -> (xs.size.toLong, xs.map(_._2 + 1.0).sum) }
      assertEquals(byStr, grouped("SELECT s AS g, COUNT(*) AS n, SUM(v) AS total FROM t GROUP BY s"))
      // A computed BIGINT key takes the same path, read off its vector.
      val byShifted = byKey.map { case (k, v) => (if (k == null) null else k.asInstanceOf[Long] + 10L) -> v }
      assertEquals(byShifted, grouped("SELECT k + 10 AS g, COUNT(*) AS n, SUM(v) AS total FROM t GROUP BY k + 10"))
    }
  }

  /** A filter under a projection or an aggregate gathers only the columns
    * those read (`PhysicalPlanner.keptBy`), and their references move to
    * where the columns land: a COUNT(*) reads none, a GROUP BY reads columns
    * after the one only the predicate reads, a projection reorders them, and
    * a literal reads none, over two partitions. */
  @Test def aFilterUnderAProjectionOrAnAggregateKeepsOnlyWhatItReads(): Unit = {
    val schema = Schema(Vector(Field("a", DataType.IntType), Field("b", DataType.StringType),
      Field("c", DataType.LongType), Field("d", DataType.DoubleType)))
    val rows = Seq(Array[Any](1, "x", 10L, 0.5), Array[Any](2, "y", 20L, 1.5), Array[Any](3, "x", 30L, 2.5),
      Array[Any](4, "y", 40L, 3.5), Array[Any](5, "x", 50L, 4.5), Array[Any](6, "z", 60L, 5.5))
    val cat = catalogWith("t" -> memView(schema, Seq(rows.take(3), rows.drop(3))))
    assertEquals(Seq(Seq(4L)), rowsOf("SELECT COUNT(*) AS n FROM t WHERE a > 2", cat))
    assertEquals(Seq(Seq("x", 80L, 4.5), Seq("y", 40L, 3.5), Seq("z", 60L, 5.5)),
      rowsOf("SELECT b, SUM(c) AS s, MAX(d) AS m FROM t WHERE a > 2 GROUP BY b ORDER BY b", cat))
    assertEquals(Seq(Seq(1.5, "y"), Seq(3.5, "y"), Seq(5.5, "z")),
      rowsOf("SELECT d, b FROM t WHERE a % 2 = 0 ORDER BY d", cat))
    assertEquals(Seq(Seq(1), Seq(1)), rowsOf("SELECT 1 AS one FROM t WHERE a > 4", cat))
    assertEquals(Seq(Seq(2L, 80L)), rowsOf("SELECT COUNT(*) AS n, SUM(c) AS s FROM t WHERE b = 'x' AND d > 1.0", cat))
  }

  /** A SUM of BIGINTs past a BIGINT's range is an overflow error, its
    * running total carried past 64 bits on the way (three values of 9e18
    * pass 2^64), where no test summed past one. (plans/testing/33, W2) */
  @Test def aBigintSumPastItsRangeIsAnOverflowError(): Unit = {
    val cat = scalaView(DataType.LongType, 9000000000000000000L, 9000000000000000000L, 9000000000000000000L)
    val e = thrownBy("SELECT SUM(s) AS t FROM v", cat)
    assertTrue(e.getMessage, e.getMessage.contains("27000000000000000000") && e.getMessage.contains("BIGINT"))
  }

  /** A column of floating-point values cast to a BIGINT past its range, or
    * a DOUBLE cast to a FLOAT past a FLOAT's, is an overflow error a batch at
    * a time, as a value at a time; a DOUBLE too small for a FLOAT, which it
    * would read as 0, is an underflow error. (plans/testing/33, W2: the
    * batch's casts met no value out of range.) */
  @Test def aColumnCastPastItsTargetsRangeIsAnOverflowError(): Unit = {
    for (cat <- Seq(scalaView(DataType.DoubleType, 1.0, 1e30), scalaView(DataType.FloatType, 1.0f, 1e30f))) {
      val e = thrownBy("SELECT CAST(s AS BIGINT) AS t FROM v", cat)
      assertTrue(e.getMessage, e.getMessage.contains("BIGINT"))
    }
    val e = thrownBy("SELECT CAST(s AS FLOAT) AS t FROM v", scalaView(DataType.DoubleType, 1.0, 1e300))
    assertTrue(e.getMessage, e.getMessage.contains("FLOAT"))
    assertEquals("Float underflow: 1.0E-300 is too small for a FLOAT, which would read it as 0",
      thrownBy("SELECT CAST(s AS FLOAT) AS t FROM v", scalaView(DataType.DoubleType, 1.0, 1e-300)).getMessage)
  }

  /** An outer join with no ON is refused, whichever side it keeps.
    * (plans/testing/33, W2: no test wrote a RIGHT or a FULL one.) */
  @Test def anOuterJoinWithNoOnIsRefused(): Unit = {
    val cat = scalaView(DataType.IntType, 1, 2)
    for (kind <- Seq("LEFT", "RIGHT", "FULL"))
      assertTrue(kind, thrownBy(s"SELECT * FROM v $kind JOIN v AS w", cat).isInstanceOf[IllegalArgumentException])
  }

  /** IGNORE NULLS is refused in either place JSqlParser reads it, and
    * WITHIN GROUP followed by OVER is refused; EXPLAIN passes over a
    * comment before its query. (plans/testing/33, W2: no test wrote the
    * other spellings.) */
  @Test def theOtherSpellingsOfARefusedClauseAreRefused(): Unit = {
    val cat = scalaView(DataType.StringType, "a", null, "b")
    for (sql <- Seq("SELECT FIRST_VALUE(s IGNORE NULLS) OVER (ORDER BY s) AS f FROM v",
        "SELECT FIRST_VALUE(s) IGNORE NULLS OVER (ORDER BY s) AS f FROM v",
        "SELECT LISTAGG(s, ',') WITHIN GROUP (ORDER BY s) OVER () AS l FROM v"))
      assertTrue(sql, thrownBy(sql, cat).isInstanceOf[IllegalArgumentException])
    assertEquals(Seq("plan"), SqlEngine.execute("EXPLAIN -- the plan\nSELECT s FROM v", cat).schema.fieldNames)
  }
}

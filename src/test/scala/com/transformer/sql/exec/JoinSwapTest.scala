package com.transformer.sql.exec

import com.transformer.core._
import com.transformer.sql.plan._
import org.junit.Assert._
import org.junit.Assume.assumeTrue
import org.junit.Test

import scala.collection.mutable

/** Planner-level tests for cardinality-driven join build-side swapping.
  *
  * The implementation is the `buildRight: Boolean` param on [[HashJoinExec]],
  * which [[PhysicalPlanner]] sets based on estimated child cardinalities and
  * join kind:
  *
  *   - Inner:       swap (buildRight=false) when leftEst * 2 <= rightEst.
  *   - Left outer:  never swap (buildRight stays true).
  *   - Right outer: always swap (buildRight=false).
  *   - Full outer:  never swap (buildRight stays true).
  *   - Missing est: default (buildRight=true).
  *
  * Until the impl lands these tests are expected to fail. The whitebox tests
  * read [[HashJoinExec]] via [[scala.Product]] so they survive both the
  * "param doesn't exist" and "param exists" worlds without a compile break.
  */
class JoinSwapTest {

  // ---------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------

  private val LeftSchema: Schema = Schema(Vector(
    Field("lk", DataType.IntType),
    Field("lv", DataType.IntType)
  ))

  private val RightSchema: Schema = Schema(Vector(
    Field("rk", DataType.IntType),
    Field("rv", DataType.IntType)
  ))

  /** A [[CatalogView]] that holds rows in memory but reports any row count it
    * is told to report from [[exactRowCount]]. The planner reads
    * `exactRowCount` to estimate cardinality, but the join still executes
    * over the real (potentially much smaller) row set — so a single test can
    * deterministically force a swap decision without materializing 10k rows.
    */
  private final class FakeCountView(
      val schema: Schema,
      rows: Seq[Array[Any]],
      reportedCount: Option[Long],
      partitions: Int = 1
  ) extends CatalogView {
    def numPartitions: Int = partitions
    def readPartition(p: Int): Iterator[ColumnarBatch] = {
      require(p >= 0 && p < partitions)
      if (p > 0) return Iterator.empty
      if (rows.isEmpty) {
        val b = new ColumnarBatch(schema, 1)
        b.setNumRows(0)
        Iterator.single(b)
      } else {
        val b = new ColumnarBatch(schema, rows.length)
        var r = 0
        while (r < rows.length) {
          val row = rows(r)
          var c = 0
          while (c < schema.length) {
            if (row(c) == null) b.column(c).setNull(r)
            else b.column(c).setBoxed(r, row(c))
            c += 1
          }
          r += 1
        }
        b.setNumRows(rows.length)
        Iterator.single(b)
      }
    }
    override val exactRowCount: Option[Long] = reportedCount
  }

  private def view(schema: Schema, rows: Seq[Array[Any]], reportedCount: Option[Long]): CatalogView =
    new FakeCountView(schema, rows, reportedCount)

  private def emptyView(schema: Schema, reportedCount: Option[Long]): CatalogView =
    new FakeCountView(schema, Nil, reportedCount)

  /** Build a `lk = rk` equi-join condition. ColRef indices are absolute over
    * the combined `left.outputSchema ++ right.outputSchema`. `lk` lives at
    * index 0; `rk` lives at index `leftSchema.length`.
    */
  private def equiCondition(leftSchema: Schema, rightSchema: Schema): Expr =
    BinOpExpr(
      "=",
      ColRefExpr(0, "lk", DataType.IntType),
      ColRefExpr(leftSchema.length, "rk", DataType.IntType),
      DataType.BooleanType
    )

  private def buildJoinPlan(
      leftView: CatalogView,
      rightView: CatalogView,
      kind: JoinKind,
      condition: Option[Expr] = None
  ): LogicalPlan = {
    val left = LogicalScan("l", leftView, Some("l"))
    val right = LogicalScan("r", rightView, Some("r"))
    val cond = condition.getOrElse(equiCondition(leftView.schema, rightView.schema))
    LogicalJoin(left, right, cond, kind)
  }

  /** Locate the [[HashJoinExec]] in the physical plan. The planner may wrap a
    * scan in [[FilterExec]] etc., but at the join level the top-most operator
    * for these tests is the join itself.
    */
  private def findHashJoin(p: PhysicalPlan): HashJoinExec = p match {
    case j: HashJoinExec => j
    // Under `--config=verify` every operator is wrapped in a check.
    case w: PlanWrapper => findHashJoin(w.underlying)
    case other =>
      fail(s"Expected HashJoinExec at top of plan, got ${other.getClass.getSimpleName}")
      throw new IllegalStateException("unreachable")
  }

  /** Read `buildRight` from the join's product representation. Returns
    *   - `Some(true)`  if a Boolean appears in the product and is true,
    *   - `Some(false)` if a Boolean appears and is false,
    *   - `None` if no Boolean product element exists (param not implemented yet).
    *
    * We don't index by position because the surrounding case class shape
    * could change; we look for the single Boolean entry. The current
    * signature is (left, right, leftKeys, rightKeys, extra, kind), all
    * non-Boolean — so any Boolean we find is the new `buildRight`.
    */
  private def buildRightFrom(j: HashJoinExec): Option[Boolean] = {
    val arity = j.productArity
    var i = 0
    var found: Option[Boolean] = None
    while (i < arity) {
      j.productElement(i) match {
        case b: java.lang.Boolean =>
          if (found.isDefined) fail("Multiple Boolean fields on HashJoinExec; cannot identify buildRight")
          found = Some(b.booleanValue)
        case _ =>
      }
      i += 1
    }
    found
  }

  /** Assert the planner picked `buildRight=expected`. If the param doesn't
    * exist yet (no Boolean on the case class), the test fails with a
    * descriptive message — that's the expected pre-implementation state.
    */
  private def assertBuildRight(j: HashJoinExec, expected: Boolean, why: String): Unit = {
    buildRightFrom(j) match {
      case Some(actual) =>
        assertEquals(s"$why: expected buildRight=$expected, got $actual", expected, actual)
      case None =>
        fail(s"$why: HashJoinExec has no Boolean product field — the `buildRight` parameter has not been added yet")
    }
  }

  private def collectAllRows(q: ExecutedQuery): Seq[Map[String, Any]] = {
    val buf = mutable.ArrayBuffer.empty[Map[String, Any]]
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

  private def catalogWith(views: (String, CatalogView)*): Catalog = {
    val c = new Catalog
    views.foreach { case (n, v) => c.register(n, v) }
    c
  }

  private def row(values: Any*): Array[Any] = values.toArray

  // ---------------------------------------------------------------------------
  // Whitebox planner inspection tests
  //
  // Post-implementation expectations are documented inline. Each test
  // forces a cardinality scenario by lying about `exactRowCount` on the
  // scanned views, runs PhysicalPlanner.plan, and checks the resulting
  // HashJoinExec's `buildRight` flag.
  // ---------------------------------------------------------------------------

  /** Post-impl expectation: leftEst=1000, rightEst=10000 → leftEst*2 (=2000) <=
    * rightEst, so the planner picks the smaller (left) as the build side:
    * buildRight=false.
    */
  @Test def innerJoinLeftMuchSmallerSwaps(): Unit = {
    val l = emptyView(LeftSchema, Some(1000L))
    val r = emptyView(RightSchema, Some(10000L))
    val plan = PhysicalPlanner.plan(buildJoinPlan(l, r, JoinKind.Inner))
    assertBuildRight(findHashJoin(plan), expected = false,
      why = "inner join with left << right should swap to build the smaller left side")
  }

  /** Post-impl expectation: rightEst is already the smaller side, so the
    * default (buildRight=true) is kept — no swap.
    */
  @Test def innerJoinRightSmallerDoesNotSwap(): Unit = {
    val l = emptyView(LeftSchema, Some(10000L))
    val r = emptyView(RightSchema, Some(1000L))
    val plan = PhysicalPlanner.plan(buildJoinPlan(l, r, JoinKind.Inner))
    assertBuildRight(findHashJoin(plan), expected = true,
      why = "inner join with right smaller should keep the default (no swap)")
  }

  /** Post-impl expectation: 1500 < 1000*2, so the swap threshold is NOT
    * met — buildRight stays at the default true.
    */
  @Test def innerJoinNearEqualKeepsDefault(): Unit = {
    val l = emptyView(LeftSchema, Some(1000L))
    val r = emptyView(RightSchema, Some(1500L))
    val plan = PhysicalPlanner.plan(buildJoinPlan(l, r, JoinKind.Inner))
    assertBuildRight(findHashJoin(plan), expected = true,
      why = "inner join near-equal sizes should stay below the 2x swap threshold")
  }

  /** Post-impl expectation: 1000*2 == 2000, and 2001 > 2000 — exactly above
    * the threshold, so swap fires: buildRight=false.
    */
  @Test def innerJoinJustAboveThresholdSwaps(): Unit = {
    val l = emptyView(LeftSchema, Some(1000L))
    val r = emptyView(RightSchema, Some(2001L))
    val plan = PhysicalPlanner.plan(buildJoinPlan(l, r, JoinKind.Inner))
    assertBuildRight(findHashJoin(plan), expected = false,
      why = "inner join just above the 2x threshold should swap")
  }

  /** Post-impl expectation: with both estimates missing, the planner has no
    * basis to decide — it keeps the default (buildRight=true).
    */
  @Test def innerJoinNoEstimatesKeepsDefault(): Unit = {
    val l = emptyView(LeftSchema, None)
    val r = emptyView(RightSchema, None)
    val plan = PhysicalPlanner.plan(buildJoinPlan(l, r, JoinKind.Inner))
    assertBuildRight(findHashJoin(plan), expected = true,
      why = "inner join with no cardinality info should keep the default (no swap)")
  }

  /** Post-impl expectation: LEFT OUTER never swaps, even when the left side
    * is much larger than the right — preserving left rows requires probing
    * from the left.
    */
  @Test def leftOuterJoinNeverSwapsEvenWhenLeftHuge(): Unit = {
    val l = emptyView(LeftSchema, Some(1000000L))
    val r = emptyView(RightSchema, Some(100L))
    val plan = PhysicalPlanner.plan(buildJoinPlan(l, r, JoinKind.Left))
    assertBuildRight(findHashJoin(plan), expected = true,
      why = "LEFT OUTER never swaps; build must stay on the right")
  }

  /** Post-impl expectation: RIGHT OUTER always swaps so right-row preservation
    * works the other way around — buildRight=false irrespective of sizes.
    */
  @Test def rightOuterJoinAlwaysSwaps(): Unit = {
    val l = emptyView(LeftSchema, Some(100L))
    val r = emptyView(RightSchema, Some(1000000L))
    val plan = PhysicalPlanner.plan(buildJoinPlan(l, r, JoinKind.Right))
    assertBuildRight(findHashJoin(plan), expected = false,
      why = "RIGHT OUTER always swaps so the right side becomes the probe")
  }

  /** Post-impl expectation: FULL OUTER does not swap; the matched-build
    * tracking only flows the default direction.
    */
  @Test def fullOuterJoinDoesNotSwap(): Unit = {
    val l = emptyView(LeftSchema, Some(1000000L))
    val r = emptyView(RightSchema, Some(100L))
    val plan = PhysicalPlanner.plan(buildJoinPlan(l, r, JoinKind.Full))
    assertBuildRight(findHashJoin(plan), expected = true,
      why = "FULL OUTER stays at the default build side")
  }

  // ---------------------------------------------------------------------------
  // End-to-end correctness tests
  //
  // These set up real data on both sides, lie about `exactRowCount` to force
  // a particular swap decision, run SQL via SqlEngine, and check that the
  // result rows match the un-swapped reference.
  // ---------------------------------------------------------------------------

  private val SmallLeftRows: Seq[Array[Any]] = Seq(
    row(1, 10),
    row(2, 20),
    row(3, 30),
    row(4, 40),
    row(5, 50)
  )

  private val SmallRightRows: Seq[Array[Any]] = Seq(
    row(1, 100),
    row(3, 300),
    row(5, 500),
    row(7, 700),
    row(9, 900)
  )

  /** Post-impl expectation: an inner join produces identical output regardless
    * of which side the planner builds. Force the swap by lying about cardinality
    * in two scenarios and verify both row sets are the same when sorted.
    */
  @Test def innerJoinResultsAreSameUnderSwap(): Unit = {
    val swapped = {
      val l = view(LeftSchema, SmallLeftRows, Some(10L))
      val r = view(RightSchema, SmallRightRows, Some(1000000L))
      val cat = catalogWith("l" -> l, "r" -> r)
      collectAllRows(SqlEngine.execute(
        "SELECT l.lk, l.lv, r.rk, r.rv FROM l JOIN r ON l.lk = r.rk",
        cat))
    }
    val unswapped = {
      val l = view(LeftSchema, SmallLeftRows, Some(1000000L))
      val r = view(RightSchema, SmallRightRows, Some(10L))
      val cat = catalogWith("l" -> l, "r" -> r)
      collectAllRows(SqlEngine.execute(
        "SELECT l.lk, l.lv, r.rk, r.rv FROM l JOIN r ON l.lk = r.rk",
        cat))
    }
    val expected = Seq(
      Map("lk" -> 1, "lv" -> 10, "rk" -> 1, "rv" -> 100),
      Map("lk" -> 3, "lv" -> 30, "rk" -> 3, "rv" -> 300),
      Map("lk" -> 5, "lv" -> 50, "rk" -> 5, "rv" -> 500)
    )
    val key: Map[String, Any] => Int = _("lk").asInstanceOf[Int]
    assertEquals("swapped inner join rows", expected, swapped.sortBy(key))
    assertEquals("unswapped inner join rows", expected, unswapped.sortBy(key))
  }

  /** Post-impl expectation: LEFT OUTER doesn't swap, so the standard
    * probe-from-left path runs. Unmatched left rows must still appear with
    * NULL right columns.
    */
  @Test def leftOuterJoinPreservesUnmatchedLeftRows(): Unit = {
    val l = view(LeftSchema, SmallLeftRows, Some(1000000L))
    val r = view(RightSchema, SmallRightRows, Some(10L))
    val cat = catalogWith("l" -> l, "r" -> r)
    val rows = collectAllRows(SqlEngine.execute(
      "SELECT l.lk, l.lv, r.rk, r.rv FROM l LEFT JOIN r ON l.lk = r.rk",
      cat))
    val sorted = rows.sortBy(_("lk").asInstanceOf[Int])
    assertEquals(5, sorted.size)
    assertEquals(Seq(1, 2, 3, 4, 5), sorted.map(_("lk")))
    assertEquals(Seq(10, 20, 30, 40, 50), sorted.map(_("lv")))
    assertEquals(Seq[Any](1, null, 3, null, 5), sorted.map(_("rk")))
    assertEquals(Seq[Any](100, null, 300, null, 500), sorted.map(_("rv")))
  }

  /** Post-impl expectation: RIGHT OUTER sets buildRight=false. The matched
    * tracking is flipped accordingly so every right row appears in the
    * output, including the unmatched ones with NULL left columns.
    */
  @Test def rightOuterJoinPreservesUnmatchedRightRowsUnderSwap(): Unit = {
    val l = view(LeftSchema, SmallLeftRows, Some(10L))
    val r = view(RightSchema, SmallRightRows, Some(1000000L))
    val cat = catalogWith("l" -> l, "r" -> r)
    val rows = collectAllRows(SqlEngine.execute(
      "SELECT l.lk, l.lv, r.rk, r.rv FROM l RIGHT JOIN r ON l.lk = r.rk",
      cat))
    val sorted = rows.sortBy(_("rk").asInstanceOf[Int])
    assertEquals(5, sorted.size)
    assertEquals(Seq(1, 3, 5, 7, 9), sorted.map(_("rk")))
    assertEquals(Seq(100, 300, 500, 700, 900), sorted.map(_("rv")))
    assertEquals(Seq[Any](1, 3, 5, null, null), sorted.map(_("lk")))
    assertEquals(Seq[Any](10, 30, 50, null, null), sorted.map(_("lv")))
  }

  /** Post-impl expectation: FULL OUTER doesn't swap and emits every row from
    * both sides, with NULL on the non-matching side.
    */
  @Test def fullOuterJoinEmitsBothUnmatchedSides(): Unit = {
    val l = view(LeftSchema, SmallLeftRows, Some(1000L))
    val r = view(RightSchema, SmallRightRows, Some(1000L))
    val cat = catalogWith("l" -> l, "r" -> r)
    val rows = collectAllRows(SqlEngine.execute(
      "SELECT l.lk, l.lv, r.rk, r.rv FROM l FULL JOIN r ON l.lk = r.rk",
      cat))
    val matched = rows.filter(r => r("lk") != null && r("rk") != null)
      .sortBy(_("lk").asInstanceOf[Int])
    val leftOnly = rows.filter(_("rk") == null).sortBy(_("lk").asInstanceOf[Int])
    val rightOnly = rows.filter(_("lk") == null).sortBy(_("rk").asInstanceOf[Int])
    assertEquals(7, rows.size)
    assertEquals(Seq(1, 3, 5), matched.map(_("lk")))
    assertEquals(Seq(1, 3, 5), matched.map(_("rk")))
    assertEquals(Seq(2, 4), leftOnly.map(_("lk")))
    assertEquals(Seq(7, 9), rightOnly.map(_("rk")))
  }

  // ---------------------------------------------------------------------------
  // Nested-loop size guard (no equality conjuncts → degenerate hash plan)
  // ---------------------------------------------------------------------------

  /** Without any equality conjunct the planner produces a degenerate-hash
    * join (everything in a single bucket). That's fine when the inputs are
    * tiny, and the small × small case must keep working — this test pins
    * the under-threshold path with known sizes (5 rows × 5 rows). */
  @Test def nonEquiJoinSmallSidesIsAllowed(): Unit = {
    val l = view(LeftSchema, SmallLeftRows, Some(5L))
    val r = view(RightSchema, SmallRightRows, Some(5L))
    val cat = catalogWith("l" -> l, "r" -> r)
    val rows = collectAllRows(SqlEngine.execute(
      "SELECT l.lk, r.rk FROM l JOIN r ON l.lv < r.rv",
      cat))
    assertEquals(25, rows.size)
  }

  /** When both sides are known to exceed [[PhysicalPlanner.NestedLoopMaxRows]],
    * the planner refuses rather than silently planning an O(N*M) join, with
    * the IllegalArgumentException every other refusal is (it was an
    * UnsupportedOperationException, plans/robustness/10). */
  @Test def nonEquiJoinHugeSidesRefused(): Unit = {
    val l = view(LeftSchema, SmallLeftRows, Some(1_000_000L))
    val r = view(RightSchema, SmallRightRows, Some(1_000_000L))
    val cat = catalogWith("l" -> l, "r" -> r)
    val ex = try {
      SqlEngine.execute("SELECT l.lk FROM l JOIN r ON l.lv < r.rv", cat)
      null
    } catch { case e: IllegalArgumentException => e }
    assertNotNull("expected IllegalArgumentException on large non-equi join", ex)
    assertEquals("A join without an equality between its two sides in ON is refused when both sides hold more " +
      "than 5000 rows (left=1000000, right=1000000); add one to the ON condition", ex.getMessage)
  }

  /** A join with no equality in ON over the output of another such join is
    * refused when the two would pair more than 25 million rows. The guard
    * bounded each side alone, and a join's estimate is its larger side, so a
    * chain of them multiplied past it: three tables of 300 rows paired 27
    * million and ran the fuzz campaign's 1.2 GB heap out
    * (plans/robustness/14). One small side against a large one still runs,
    * as a range join of buckets against a fact table does. */
  @Test def aChainOfJoinsWithoutAnEqualityIsBounded(): Unit = {
    val l = view(LeftSchema, SmallLeftRows, Some(300L))
    val r = view(RightSchema, SmallRightRows, Some(300L))
    val cat = catalogWith("l" -> l, "r" -> r)
    val ex = try {
      SqlEngine.execute("SELECT x.lk FROM l x JOIN r y ON x.lv < y.rv JOIN l z ON x.lv < z.lv", cat)
      null
    } catch { case e: IllegalArgumentException => e }
    assertNotNull("expected the chain refused", ex)
    assertEquals("A join without an equality between its two sides in ON is refused over the output of another " +
      "such join when the two would pair more than 25000000 rows (left=90000, right=300); add an equality to one " +
      "of the ON conditions", ex.getMessage)
    // One such join alone, and a chain with an equality somewhere, run.
    assertEquals(25, collectAllRows(SqlEngine.execute("SELECT x.lk FROM l x JOIN r y ON x.lv < y.rv", cat)).size)
    val bucketed = catalogWith("buckets" -> view(LeftSchema, SmallLeftRows, Some(100L)),
      "facts" -> view(RightSchema, SmallRightRows, Some(1_000_000L)))
    assertEquals(25, collectAllRows(SqlEngine.execute(
      "SELECT b.lk FROM buckets b JOIN facts f ON f.rv >= b.lv", bucketed)).size)
    collectAllRows(SqlEngine.execute(
      "SELECT x.lk FROM l x JOIN r y ON x.lk = y.rk JOIN l z ON x.lv < z.lv", cat))
  }

  /** The bound reaches through a join on an equality, which keeps by its
    * estimate as many rows as its larger side: one over a pairing still holds
    * every pair. Its size was the estimate of its inputs, and a pairing's
    * estimate is its larger side, so a join on an equality between two
    * pairings hid the first: SQLite's select5.test, ten-row tables joined in
    * an unlucky order, ran a 2 GB heap out (plans/testing/04). */
  @Test def aChainIsBoundedThroughAJoinOnAnEquality(): Unit = {
    val l = view(LeftSchema, SmallLeftRows, Some(300L))
    val r = view(RightSchema, SmallRightRows, Some(300L))
    val cat = catalogWith("l" -> l, "r" -> r)
    val ex = try {
      SqlEngine.execute(
        "SELECT x.lk FROM l x JOIN r y ON x.lv < y.rv JOIN l z ON x.lk = z.lk JOIN r w ON x.lv < w.rv", cat)
      null
    } catch { case e: IllegalArgumentException => e }
    assertNotNull("expected the chain refused", ex)
    assertEquals("A join without an equality between its two sides in ON is refused over the output of another " +
      "such join when the two would pair more than 25000000 rows (left=90000, right=300); add an equality to one " +
      "of the ON conditions", ex.getMessage)
    // Joins on an equality over no pairing keep their larger side, and run.
    collectAllRows(SqlEngine.execute(
      "SELECT x.lk FROM l x JOIN r y ON x.lk = y.rk JOIN l z ON x.lk = z.lk JOIN r w ON x.lv < w.rv", cat))
  }

  /** A join on an equality counts, for the guard, no fewer rows as an outer
    * join than as the inner join it holds: its larger side for LEFT and
    * RIGHT, both sides for FULL (decision 3 of plans/testing/16). It counted
    * an outer join by its preserved side, as the estimator sizes one to pick
    * a build side, so `a CROSS JOIN d LEFT JOIN b ON a.k = b.k CROSS JOIN c`
    * over 10, 10, 300000 and 100 rows ran while its INNER JOIN, which pairs
    * no more rows, was refused: a restriction of a query refused where the
    * query ran (found by plan 16's CERT property). */
  @Test def anOuterJoinCountsNoFewerRowsThanTheInnerJoinItHolds(): Unit = {
    val cat = catalogWith(
      "a" -> view(LeftSchema, SmallLeftRows, Some(10L)),
      "d" -> view(LeftSchema, SmallLeftRows, Some(10L)),
      "b" -> view(RightSchema, SmallRightRows, Some(300000L)),
      "c" -> view(LeftSchema, SmallLeftRows, Some(100L)))
    def refusal(kind: String): String =
      try { SqlEngine.execute(s"SELECT a.lk FROM a CROSS JOIN d $kind JOIN b ON a.lk = b.rk CROSS JOIN c", cat); "ran" }
      catch { case e: IllegalArgumentException => e.getMessage }
    val refused = "A join without an equality between its two sides in ON is refused over the output of another " +
      "such join when the two would pair more than 25000000 rows (left=300000, right=100); add an equality to one " +
      "of the ON conditions"
    assertEquals(refused, refusal("LEFT"))
    assertEquals(refused, refusal("RIGHT"))
    assertEquals(refused.replace("left=300000", "left=300100"), refusal("FULL"))
    // The INNER JOIN, which JoinOrder joins on its key first, pairs every row
    // of the three-way product too.
    assertTrue(refusal("INNER"), refusal("INNER").startsWith("A join without an equality between its two sides"))
    // Over a small enough right side all four run.
    val small = catalogWith(
      "a" -> view(LeftSchema, SmallLeftRows, Some(10L)),
      "d" -> view(LeftSchema, SmallLeftRows, Some(10L)),
      "b" -> view(RightSchema, SmallRightRows, Some(1000L)),
      "c" -> view(LeftSchema, SmallLeftRows, Some(100L)))
    Seq("INNER", "LEFT", "RIGHT", "FULL").foreach { kind =>
      collectAllRows(SqlEngine.execute(s"SELECT a.lk FROM a CROSS JOIN d $kind JOIN b ON a.lk = b.rk CROSS JOIN c", small))
    }
    // So is a join under a grouping, which the guard sizes through the
    // estimator: a CTE grouping a LEFT JOIN beneath two CROSS JOINs ran
    // where its INNER JOIN was refused.
    val grouped = catalogWith(
      "u0" -> view(LeftSchema, SmallLeftRows, Some(100L)),
      "u1" -> view(RightSchema, SmallRightRows, Some(100000L)),
      "t1" -> view(LeftSchema, SmallLeftRows, Some(10L)),
      "t2" -> view(LeftSchema, SmallLeftRows, Some(1000000L)))
    Seq("INNER", "LEFT").foreach { kind =>
      val sql = s"WITH x AS (SELECT u0.lk AS k, COUNT(*) AS n FROM u0 $kind JOIN u1 ON u0.lk = u1.rk GROUP BY u0.lk) " +
        "SELECT COUNT(*) AS n FROM x CROSS JOIN t1 CROSS JOIN t2"
      val e = try { SqlEngine.execute(sql, grouped); null } catch { case e: IllegalArgumentException => e }
      assertNotNull(s"$kind: expected refused", e)
      assertTrue(e.getMessage, e.getMessage.contains("(left=10000, right=1000000)"))
    }
  }

  /** The guard refuses on sizes it can prove, never on a filter's guess: a
    * CROSS JOIN of two one-row filters over tables of a million rows runs.
    * It was refused as pairing 100000 rows with 100000, a filter on `=`
    * guessed to keep a tenth of its input. */
  @Test def aFilteredSideIsNoProvenSize(): Unit = {
    val l = view(LeftSchema, SmallLeftRows, Some(1_000_000L))
    val r = view(RightSchema, SmallRightRows, Some(1_000_000L))
    val cat = catalogWith("l" -> l, "r" -> r)
    val rows = collectAllRows(SqlEngine.execute(
      "SELECT l.lk, r.rk FROM l CROSS JOIN r WHERE l.lk = 1 AND r.rk = 1", cat))
    assertEquals(1, rows.size)
  }

  /** A comma join's equality in WHERE is its join key, as `JOIN ... ON` is:
    * the join hashes on it rather than pairing every row and filtering, so
    * two tables past the nested-loop guard join. It was refused, asking for
    * an equality in an ON a comma join cannot have. */
  @Test def aCommaJoinOnAWhereEqualityIsAnEquiJoin(): Unit = {
    val l = view(LeftSchema, SmallLeftRows, Some(1_000_000L))
    val r = view(RightSchema, SmallRightRows, Some(1_000_000L))
    val cat = catalogWith("l" -> l, "r" -> r)
    val sql = "SELECT l.lk, r.rk FROM l, r WHERE l.lk = r.rk"
    val expected = collectAllRows(SqlEngine.execute("SELECT l.lk, r.rk FROM l JOIN r ON l.lk = r.rk", cat))
    assertEquals(expected.sortBy(_("lk").toString), collectAllRows(SqlEngine.execute(sql, cat)).sortBy(_("lk").toString))
    val physical = PhysicalPlanner.plan(LogicalOptimizer.optimize(
      CteResolver.resolve(LogicalBuilder.build(sql, cat), ExecutionOptions.Default)))
    def hashKeys(p: PhysicalPlan): Seq[Int] = p match {
      case j: HashJoinExec => Seq(j.leftKeys.size)
      case ProjectExec(c, _) => hashKeys(c)
      case FilterExec(c, _, _) => hashKeys(c)
      case w: PlanWrapper => hashKeys(w.underlying)
      case _ => Nil
    }
    assertEquals("the WHERE equality is the join's key", Seq(1), hashKeys(physical))
  }

  /** Estimate unknown on either side → the planner can't size the join, so
    * it falls back to the permissive path (matches CSV inputs without
    * `exactRowCount`). */
  @Test def nonEquiJoinUnknownSizesIsAllowed(): Unit = {
    val l = view(LeftSchema, SmallLeftRows, None)
    val r = view(RightSchema, SmallRightRows, Some(1_000_000L))
    val cat = catalogWith("l" -> l, "r" -> r)
    val rows = collectAllRows(SqlEngine.execute(
      "SELECT l.lk FROM l JOIN r ON l.lv < r.rv",
      cat))
    assertEquals(25, rows.size)
  }

  // ---------------------------------------------------------------------------
  // Broadcast-vs-shuffle gate for equi-joins.
  // The planner inserts ExchangeExec on both sides only when the smaller
  // side is above LogicalPlanCardinality.BroadcastBuildThreshold (1M default).
  // Below that, the historic broadcast shape (build small, stream-probe
  // large) is faster than scattering both sides.
  // ---------------------------------------------------------------------------

  /** Both sides below the broadcast threshold → no exchange. The join's
    * `left` and `right` children are the original scans, not exchanges, and
    * it runs in its probe side's partitions (the left side's three). */
  @Test def equiJoinSmallSidesSkipsExchange(): Unit = {
    assumeTrue("needs the default broadcast threshold", LogicalPlanCardinality.BroadcastBuildThreshold > 100L)
    val l = new FakeCountView(LeftSchema, Nil, Some(100L), partitions = 3)
    val r = emptyView(RightSchema, Some(100L))
    val plan = PhysicalPlanner.plan(buildJoinPlan(l, r, JoinKind.Inner))
    val join = findHashJoin(plan)
    assertFalse("left should not be wrapped in ExchangeExec for small × small",
      ExchangeExec.feeds(join.left))
    assertFalse("right should not be wrapped in ExchangeExec for small × small",
      ExchangeExec.feeds(join.right))
    assertEquals("a broadcast join runs in its probe side's partitions", 3, join.numPartitions)
  }

  /** One side small enough to broadcast (under threshold) → still no
    * exchange even though the other side is huge. The historic broadcast
    * shape is the right plan: build the small side, stream the big one. */
  @Test def equiJoinOneSideSmallSkipsExchange(): Unit = {
    assumeTrue("needs the default broadcast threshold", LogicalPlanCardinality.BroadcastBuildThreshold > 100L)
    val l = emptyView(LeftSchema, Some(100L))
    val r = emptyView(RightSchema, Some(10_000_000L))
    val plan = PhysicalPlanner.plan(buildJoinPlan(l, r, JoinKind.Inner))
    val join = findHashJoin(plan)
    assertFalse("broadcast-shaped join must not wrap left in ExchangeExec",
      ExchangeExec.feeds(join.left))
    assertFalse("broadcast-shaped join must not wrap right in ExchangeExec",
      ExchangeExec.feeds(join.right))
  }

  /** Both sides above the broadcast threshold → exchange both sides so the
    * per-shard hash-join can run K builds + probes in parallel. The shared
    * `K = ExchangeExec.defaultNumShards` ensures matching keys collocate. */
  @Test def equiJoinBothSidesLargeShardsBothChildren(): Unit = {
    // Both sides at 2_000_000 (≥ 1M default BroadcastBuildThreshold).
    val l = emptyView(LeftSchema, Some(2_000_000L))
    val r = emptyView(RightSchema, Some(2_000_000L))
    val plan = PhysicalPlanner.plan(buildJoinPlan(l, r, JoinKind.Inner))
    val join = findHashJoin(plan)
    assertTrue("sharded join must wrap left in ExchangeExec",
      ExchangeExec.feeds(join.left))
    assertTrue("sharded join must wrap right in ExchangeExec",
      ExchangeExec.feeds(join.right))
    assertEquals("sharded join numPartitions matches exchange K",
      ExchangeExec.defaultNumShards, join.numPartitions)
  }

  /** Unknown estimate on either side → planner can't prove both sides
    * exceed the broadcast threshold, so falls back to the historic
    * collapsing shape. Conservative: better to broadcast (one possible
    * perf trap) than to shard a potentially-huge unknown side. */
  @Test def equiJoinUnknownSizeFallsBackToCollapsing(): Unit = {
    val l = emptyView(LeftSchema, None)
    val r = emptyView(RightSchema, Some(2_000_000L))
    val plan = PhysicalPlanner.plan(buildJoinPlan(l, r, JoinKind.Inner))
    val join = findHashJoin(plan)
    assertFalse("unknown-size side → no exchange wrap on left",
      ExchangeExec.feeds(join.left))
    assertFalse("unknown-size side → no exchange wrap on right",
      ExchangeExec.feeds(join.right))
  }

  /** Post-impl expectation: a residual non-equi predicate (kept on the join
    * after equality split) must still apply correctly after the swap. The
    * `l.lv < r.rv` filter rules out no rows here (all right values are 10x
    * the matching left values), so we get the full inner match set; an
    * additional filter `l.lv >= r.rv` rules out all of them.
    */
  @Test def innerJoinWithResidualPredicateUnderSwap(): Unit = {
    val l = view(LeftSchema, SmallLeftRows, Some(10L))
    val r = view(RightSchema, SmallRightRows, Some(1000000L))
    val cat = catalogWith("l" -> l, "r" -> r)
    val pass = collectAllRows(SqlEngine.execute(
      "SELECT l.lk, l.lv, r.rv FROM l JOIN r ON l.lk = r.rk AND l.lv < r.rv",
      cat))
    val passSorted = pass.sortBy(_("lk").asInstanceOf[Int])
    assertEquals(3, passSorted.size)
    assertEquals(Seq(1, 3, 5), passSorted.map(_("lk")))
    assertEquals(Seq(100, 300, 500), passSorted.map(_("rv")))

    val none = collectAllRows(SqlEngine.execute(
      "SELECT l.lk FROM l JOIN r ON l.lk = r.rk AND l.lv >= r.rv",
      cat))
    assertEquals(0, none.size)
  }

  /** Each of a join's partitions read past its end refuses `next`, as an
    * iterator must, where the probe's iterator handed back null
    * (plans/testing/33, W5: m017 survived). Every partition is read, since
    * `--config=sharded` plans the join in four, the matching row in one. */
  @Test def aJoinsPartitionReadPastItsEndRefusesNext(): Unit = {
    val l = view(LeftSchema, Seq(Array[Any](1, 10), Array[Any](2, 20)), Some(2L))
    val r = view(RightSchema, Seq(Array[Any](1, 100), Array[Any](3, 300)), Some(2L))
    val plan = PhysicalPlanner.plan(buildJoinPlan(l, r, JoinKind.Inner))
    PhysicalPlanner.preMaterialize(plan)
    val join = findHashJoin(plan)
    var rows = 0
    for (p <- 0 until join.numPartitions) {
      val it = join.execute(p)
      while (it.hasNext) rows += it.next().numRows
      assertThrows(s"partition $p", classOf[NoSuchElementException], () => { val _ = it.next() })
    }
    assertEquals(1, rows)
  }
}

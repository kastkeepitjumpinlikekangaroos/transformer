package com.transformer.bench

import org.junit.Assert._
import org.junit.Test

import java.nio.file.{Files, Paths}

/** `BenchDiff` over the two baselines checked in, the jaffle workload with
  * spill off and on (plans/testing/30, W11): its wall-time diff, and each
  * task's operators' rows, which a baseline held and nothing compared. */
class BenchDiffTest {

  private def read(name: String): String = Files.readString(Paths.get("benchmarks/baseline").resolve(name))
  private val plain = read("jaffle_shop.json")
  private val spill = read("jaffle_shop_spill.json")

  /** A baseline against itself regresses nothing, and every operator
    * returns its rows. */
  @Test def aBaselineAgainstItselfRegressesNothing(): Unit = {
    val rows = BenchDiff.parseBenchJson(plain)
    assertEquals(15, rows.size)
    assertEquals(Vector.empty, BenchDiff.diff(rows, rows, 0.2)._2)
    val ops = BenchDiff.operatorRows(plain)
    assertEquals(rows.map(_.taskName).toSet, ops.keySet)
    assertTrue(ops.values.forall(_.nonEmpty))
    assertEquals(Vector.empty, BenchDiff.rowsOutDiffs(ops, ops))
  }

  /** The two recorded baselines, as their files say they differ: spilling
    * every task costs four of them more than a fifth of their time, and
    * changes no operator's rows. */
  @Test def theTwoRecordedBaselinesDifferAsTheirFilesSay(): Unit = {
    val (rows, regressed) = BenchDiff.diff(BenchDiff.parseBenchJson(plain), BenchDiff.parseBenchJson(spill), 0.2)
    assertEquals(15, rows.size)
    assertEquals(Vector("customers", "order_items", "orders", "stg_order_items"), regressed.map(_.taskName).sorted)
    assertEquals(Vector.empty, BenchDiff.rowsOutDiffs(BenchDiff.operatorRows(plain), BenchDiff.operatorRows(spill)))
  }

  /** An operator that returns other rows than its baseline's, and a plan of
    * other operators, are each reported by task. */
  @Test def anOperatorReturningOtherRowsIsReported(): Unit = {
    val ops = BenchDiff.operatorRows(plain)
    val (task, operators) = ops.toSeq.minBy(_._1)
    val changed = ops.updated(task, operators.updated(0, operators(0)._1 -> (operators(0)._2 + 1)))
    assertEquals(Vector(s"task '$task': operator 0, ${operators(0)._1}, returned ${operators(0)._2 + 1} rows where the " +
      s"baseline's returned ${operators(0)._2}"), BenchDiff.rowsOutDiffs(ops, changed))
    val replanned = ops.updated(task, ("FilterExec" -> 1L) +: operators)
    assertEquals(1, BenchDiff.rowsOutDiffs(ops, replanned).size)
    assertTrue(BenchDiff.rowsOutDiffs(ops, replanned).head.startsWith(s"task '$task': its plan changed, "))
  }
}

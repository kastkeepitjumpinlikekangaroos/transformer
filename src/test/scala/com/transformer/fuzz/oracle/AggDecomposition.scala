package com.transformer.fuzz.oracle

import com.transformer.core.{Catalog, DataType, ExecutionOptions}
import com.transformer.fuzz.MetaQueryGen.{MetaCase, Relation}
import com.transformer.fuzz.RowOracle
import com.transformer.sql.plan.{AggExprSum, ColRefExpr}

/** Aggregate decomposition: aggregating a relation in one shot must equal
  * grouping it by an arbitrary key and re-aggregating the per-group results.
  *
  * {{{
  *   SELECT MIN(v) FROM r
  *     ≡ WITH g AS (SELECT k, MIN(v) AS m FROM r GROUP BY k) SELECT MIN(m) FROM g
  *   SELECT COUNT(*) FROM r
  *     ≡ WITH g AS (SELECT k, COUNT(*) AS c FROM r GROUP BY k) SELECT SUM(c) FROM g
  * }}}
  *
  * Both sides are decided by SQL semantics alone — no reference engine — and the
  * grouping key is arbitrary, so the identity holds for any `k`. What it targets
  * is the aggregate's PARTIAL/FINAL machinery: the one-shot side keeps a single
  * accumulator, while the grouped side builds one accumulator per group, spills
  * and restores them, merges partials across partitions, and feeds the results
  * back through a second aggregate. A state whose update / merge / finish /
  * spill-serde paths disagree about where a value lives shows up here as a plain
  * wrong answer.
  *
  * Run under spill as well as in heap, because the spill round-trip is the step
  * the one-shot side never takes: a global aggregate holds one state and never
  * flushes, so a serde defect is invisible until the grouped side restores it.
  * (That is exactly how `MIN`/`MAX` over a `Boolean` column used to break —
  * `MinMaxState` accumulated into the boxed slot and serialized the long slot,
  * so a spilled group came back NULL.)
  *
  * Aggregates chosen for exactness: `MIN`/`MAX` over every column type,
  * `COUNT(*)` and `COUNT(v)` (re-aggregated with `SUM`, normalizing the
  * empty-relation `SUM` NULL to 0), and `SUM` over INTEGRAL and DECIMAL
  * columns only — a float `SUM` legitimately differs in the last bits when the
  * addition regroups, and this relation reports exact equality. A decimal
  * `SUM` adds exactly, so its grouped side drives `DecimalSumState`'s merge
  * and spill serde against the one-shot answer, over values a DOUBLE would
  * add wrong.
  *
  * Over values at their types' edges a `SUM` can fail on its data. Where the
  * one-shot sum fails, so must the grouped one, whose last sum is the same
  * exact total; where only the grouped one fails, a group's sum passed the
  * type that the total did not, and the pair checks nothing.
  */
object AggDecomposition {

  /** One decomposition to check: the SQL for both sides, the type its scalar
    * result compares as, and whether a NULL result normalizes to 0 (the
    * `SUM`-of-`COUNT`s case over an empty relation). */
  private final case class Pair(label: String, oneShot: String, grouped: String,
      dataType: DataType, nullIsZero: Boolean)

  def check(mc: MetaCase): RelEngine.Verdict = {
    val rel = mc.env.relations.head
    if (rel.keyCols.isEmpty) return RelEngine.Skipped
    val pairs = decompositions(rel)
    if (pairs.isEmpty) return RelEngine.Skipped
    // Both guards above are unreachable for the current generator (every relation
    // gets >= 1 key column and `decompositions` always yields the COUNT(*) pair).
    // `aggDecompositionCoversEveryColumnType` asserts that stays true, so a
    // generator change cannot quietly turn this relation into a no-op.

    val spilling = mc.spillCatalog()
    Seq(("heap", mc.env.catalog(), ExecutionOptions.Default),
      (s"spill at ${mc.spill}", spilling, mc.spillOptions(spilling))).foreach { case (mode, catalog, opts) =>
      pairs.foreach { p =>
        val a =
          try scalar(catalog, p.oneShot, opts, p)
          catch { case e: IllegalArgumentException => return RelEngine.Rejected(RelEngine.rejectReason(e)) }
        val b =
          try scalar(catalog, p.grouped, opts, p)
          catch { case e: IllegalArgumentException => return RelEngine.Rejected(RelEngine.rejectReason(e)) }
        (a, b) match {
          case (Right(x), Right(y)) =>
            if (!RowOracle.scalarEquals(x, y, p.dataType)) {
              throw new AssertionError(
                s"[agg-decomposition] $mode ${p.label} disagrees: one-shot=${RowOracle.describe(x)} " +
                  s"grouped=${RowOracle.describe(y)}\n  one-shot = ${p.oneShot}\n  grouped  = ${p.grouped}")
            }
          case (Left(failure), Right(y)) =>
            throw new AssertionError(
              s"[agg-decomposition] $mode ${p.label}: the one-shot aggregate fails on its data ($failure) where " +
                s"grouping it answers ${RowOracle.describe(y)}\n  one-shot = ${p.oneShot}\n  grouped  = ${p.grouped}")
          case _ => () // both fail, or only a group's sum passed its type
        }
      }
    }
    RelEngine.Held
  }

  /** The one value `sql` answers, or the failure on its data it stops with. */
  private def scalar(catalog: Catalog, sql: String, opts: ExecutionOptions, p: Pair): Either[String, Any] =
    RelEngine.answer(catalog, sql, opts).map { answered =>
      val v = answered.rows.headOption.map(_(0)).orNull
      if (v == null && p.nullIsZero) java.lang.Long.valueOf(0L) else v
    }

  /** The columns `rel`'s decompositions aggregate over: the group key itself and
    * the last field, rather than every column — each pair costs two executions per
    * mode, and the relation's power comes from the variety across seeds, not from
    * re-running the same state machinery over sibling columns of one relation. */
  private def aggColumns(rel: Relation): Seq[Int] =
    Seq(rel.keyCols.head, rel.schema.fields.length - 1).distinct

  /** What `check` would exercise for `mc`, without running a single query: `None`
    * when the relation has nothing to check (the [[RelEngine.Skipped]] path),
    * otherwise the column types its `MIN`/`MAX` decompositions aggregate over.
    *
    * `MIN`/`MAX` is the aggregate whose accumulator slot is chosen from the column
    * type, so a type silently dropping out of the corpus is exactly what would let
    * a slot bug back in — which is how `MIN`/`MAX` over a `Boolean` column stayed
    * broken under spill. The coverage guard in `MetamorphicFuzzTest` reads this. */
  private[fuzz] def coveredTypes(mc: MetaCase): Option[Set[DataType]] = {
    val rel = mc.env.relations.head
    if (rel.keyCols.isEmpty || decompositions(rel).isEmpty) None
    else Some(aggColumns(rel).map(i => rel.schema.fields(i).dataType).toSet)
  }

  /** The columns [[check]] would aggregate for `mc`, each as its type and its
    * cells, without running a query; empty when it has nothing to check. The
    * type coverage guards read the values in them. */
  private[fuzz] def aggregatedColumns(mc: MetaCase): Seq[(DataType, IndexedSeq[Any])] = {
    val rel = mc.env.relations.head
    if (rel.keyCols.isEmpty || decompositions(rel).isEmpty) Seq.empty
    else aggColumns(rel).map(i => (rel.schema.fields(i).dataType, rel.dataset.rows.map(_(i))))
  }

  /** Whether the columns [[check]] aggregates carry IEEE special values on some
    * row. `MinMaxState.merge` — the site row-order-only coverage never reaches —
    * is what the grouped side of this relation drives, so the relation is only
    * as strong as the values `MetaQueryGen` puts in those columns.
    * `MetamorphicFuzzTest.aggDecompositionReachesIeeeSpecialValues` is the guard
    * that keeps them there. `None` when the relation has nothing to check, the
    * same condition [[coveredTypes]] reports. */
  private[fuzz] def specialValueCoverage(mc: MetaCase): Option[SpecialValues] = {
    val rel = mc.env.relations.head
    if (rel.keyCols.isEmpty || decompositions(rel).isEmpty) return None
    val cols = aggColumns(rel)
    def anyCell(p: Double => Boolean): Boolean =
      cols.exists(c => rel.dataset.rows.exists(_(c) match {
        case x: java.lang.Number => p(x.doubleValue)
        case _ => false
      }))
    Some(SpecialValues(
      nan = anyCell(java.lang.Double.isNaN),
      negZero = anyCell(d => d == 0.0 && java.lang.Double.compare(d, 0.0) < 0),
      infinite = anyCell(_.isInfinite)))
  }

  /** Which IEEE special values one case's aggregated columns actually carry. */
  private[fuzz] final case class SpecialValues(nan: Boolean, negZero: Boolean, infinite: Boolean)

  /** The decompositions checked for `rel`, grouped on its first key column. */
  private def decompositions(rel: Relation): Seq[Pair] = {
    val fields = rel.schema.fields
    val keyIdx = rel.keyCols.head
    val aggCols = aggColumns(rel)
    val k = s"t.${fields(keyIdx).name}"
    val r = s"${rel.name} t"

    def pair(label: String, inner: String, outer: String, dt: DataType, nullIsZero: Boolean = false): Pair =
      Pair(label,
        s"SELECT $inner AS a FROM $r",
        s"WITH g AS (SELECT $k AS gk, $inner AS m FROM $r GROUP BY $k) SELECT $outer AS a FROM g",
        dt, nullIsZero)

    val countPairs = Seq(
      pair("COUNT(*)", "COUNT(*)", "SUM(m)", DataType.LongType, nullIsZero = true))

    val perColumn = aggCols.flatMap { i =>
      val c = s"t.${fields(i).name}"
      val dt = fields(i).dataType
      val minMax = Seq(
        pair(s"MIN($c)", s"MIN($c)", "MIN(m)", dt),
        pair(s"MAX($c)", s"MAX($c)", "MAX(m)", dt))
      val counts = Seq(
        pair(s"COUNT($c)", s"COUNT($c)", "SUM(m)", DataType.LongType, nullIsZero = true))
      // SUM only over integral and decimal columns, which add exactly: a float
      // SUM re-associates when the rows are grouped, so the two sides differ in
      // the last bits by design.
      val sums = dt match {
        case DataType.IntType | DataType.LongType | _: DataType.DecimalType =>
          val sumType = AggExprSum(ColRefExpr(i, c, dt)).resultType
          Seq(pair(s"SUM($c)", s"SUM($c)", "SUM(m)", sumType))
        case _ => Seq.empty
      }
      minMax ++ counts ++ sums
    }
    countPairs ++ perColumn
  }
}

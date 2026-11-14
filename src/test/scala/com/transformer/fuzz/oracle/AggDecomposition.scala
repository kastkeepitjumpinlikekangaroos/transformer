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
  * '''States that merge''' (plans/testing/29, W4). The one-shot side runs once,
  * over every relation as one partition of one batch, where no state merges;
  * the grouped side runs there and over the three layouts
  * [[MetaModeDifferential]] uses (batches of three rows, four partitions,
  * partitions left empty between) and under spill at the case's drawn
  * threshold, so a group's states merge across partitions and across runs a
  * spill wrote, each into a state that took no value yet (a partition or a run
  * whose values were all NULL) and into one that did. `AggMerges` counts both
  * for each state's class, which `aggDecompositionMergesEveryAggregateBothWays`
  * guards. Over only one partition of one batch, as this relation ran before,
  * no state merged: spill wrote one run and folded it into an empty map.
  *
  * Aggregates chosen for exactness: `MIN`/`MAX` over every column type,
  * `COUNT(*)`, `COUNT(v)` and `COUNT_IF` (re-aggregated with `SUM`, normalizing
  * the empty-relation `SUM` NULL to 0), and `SUM` over INTEGRAL and DECIMAL
  * columns only — a float `SUM` legitimately differs in the last bits when the
  * addition regroups, and this relation reports exact equality. A decimal
  * `SUM` adds exactly, so its grouped side drives `DecimalSumState`'s merge
  * and spill serde against the one-shot answer, over values a DOUBLE would
  * add wrong. `AVG` of integers and decimals and `VAR_SAMP`, `VAR_POP`,
  * `STDDEV_SAMP` and `STDDEV_POP` of INT, BIGINT and DECIMAL are exact too
  * (`IntegerAvgState`, `DecimalAvgState` and `MomentState` keep exact sums and
  * divide once), but no aggregate of the groups' values gives the whole's, so
  * each is checked a group at a time: `SELECT k, agg(v) ... GROUP BY k` in
  * each mode answers, group for group and bit for bit, as over one partition
  * of one batch, and so does the global `SELECT agg(v)`, whose partitions'
  * states merge.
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

  /** An aggregate no aggregate of its groups' values gives: `perGroup`, its
    * value a group at a time beside the group's key, and `global`, over the
    * whole relation. */
  private final case class Exact(label: String, perGroup: String, global: String)

  /** The modes the grouped side runs in, the first the one-shot side's: one
    * partition of one batch, the three layouts, and spill. */
  private def modes(mc: MetaCase): Seq[(String, Catalog, ExecutionOptions)] = {
    val env = mc.env
    val spilling = mc.spillCatalog()
    Seq(
      ("one partition of one batch", env.catalog(), ExecutionOptions.Default),
      ("layout=1part/tiny-batches", env.catalog(_.singlePartition(batchRows = 3)), ExecutionOptions.Default),
      ("layout=4-partitions", env.catalog(_.evenPartitions(4, batchRows = 5)), ExecutionOptions.Default),
      ("layout=empty-partitions", env.catalog(_.withEmptyPartitions(5, batchRows = 4)), ExecutionOptions.Default),
      (s"spill at ${mc.spill}", spilling, mc.spillOptions(spilling)))
  }

  def check(mc: MetaCase): RelEngine.Verdict = {
    val rel = mc.env.relations.head
    if (rel.keyCols.isEmpty) return RelEngine.Skipped
    val pairs = decompositions(rel)
    if (pairs.isEmpty) return RelEngine.Skipped
    // Both guards above are unreachable for the current generator (every relation
    // gets >= 1 key column and `decompositions` always yields the COUNT(*) pair).
    // `aggDecompositionCoversEveryColumnType` asserts that stays true, so a
    // generator change cannot quietly turn this relation into a no-op.

    val all = modes(mc)
    val (_, reference, _) = all.head
    def reject(e: IllegalArgumentException) = RelEngine.Rejected(RelEngine.rejectReason(e))
    pairs.foreach { p =>
      val a =
        try scalar(reference, p.oneShot, ExecutionOptions.Default, p)
        catch { case e: IllegalArgumentException => return reject(e) }
      all.foreach { case (mode, catalog, opts) =>
        val b =
          try scalar(catalog, p.grouped, opts, p)
          catch { case e: IllegalArgumentException => return reject(e) }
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
    exactAggregates(rel).foreach { e =>
      Seq(e.perGroup, e.global).foreach { sql =>
        val want =
          try RelEngine.answer(reference, sql, ExecutionOptions.Default)
          catch { case x: IllegalArgumentException => return reject(x) }
        all.tail.foreach { case (mode, catalog, opts) =>
          (want, RelEngine.answer(catalog, sql, opts)) match {
            case (Right(w), Right(g)) =>
              val (ws, gs) = (canonical(w.rows), canonical(g.rows))
              val same = ws.length == gs.length && ws.zip(gs).forall { case (x, y) =>
                x._1 == y._1 && RowOracle.scalarEquals(x._2, y._2, w.schema.fields.last.dataType)
              }
              if (!same) throw new AssertionError(
                s"[agg-decomposition] $mode ${e.label} answers otherwise than over one partition of one batch, " +
                  s"where no state merged:\n  sql  = $sql\n  want = ${show(ws)}\n  got  = ${show(gs)}")
            case (Left(_), Left(_)) => ()
            case (w, g) => throw new AssertionError(
              s"[agg-decomposition] $mode ${e.label}: ${g.fold(f => s"fails on its data ($f)", _ => "answers")} where " +
                s"over one partition of one batch it ${w.fold(f => s"fails on its data ($f)", _ => "answers")}\n  sql = $sql")
          }
        }
      }
    }
    RelEngine.Held
  }

  /** Rows of a group's key (or none) and a value, the key as `=` knows it
    * (every NaN one, a zero of either sign one), ordered by it. */
  private def canonical(rows: Vector[Array[Any]]): Vector[(String, Any)] =
    rows.map { r =>
      val key = r.init.map {
        case d: java.lang.Double => if (d.isNaN) "NaN" else if (d == 0.0) "0.0" else d.toString
        case f: java.lang.Float => if (f.isNaN) "NaN" else if (f == 0.0f) "0.0" else f.toString
        case d: java.math.BigDecimal => d.stripTrailingZeros.toPlainString
        case other => RowOracle.show(other)
      }.mkString("|")
      (key, r.last)
    }.sortBy(_._1)

  private def show(rows: Vector[(String, Any)]): String =
    rows.map { case (k, v) => s"($k: ${RowOracle.describe(v)})" }.mkString(" ")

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

  /** Whether a column of `dt` is one whose AVG, VAR and STDDEV are exact. */
  private def exactlyAveraged(dt: DataType): Boolean = dt match {
    case DataType.IntType | DataType.LongType | _: DataType.DecimalType => true
    case _ => false
  }

  /** The condition `COUNT_IF` counts over a column of `dt`: the column itself
    * for a BOOLEAN, a sign for a number, and otherwise whether it is NULL. */
  private def countedIf(c: String, dt: DataType): String = dt match {
    case DataType.BooleanType => c
    case t if DataType.isNumeric(t) => s"$c > 0"
    case _ => s"$c IS NULL"
  }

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
      val counted = countedIf(c, dt)
      val counts = Seq(
        pair(s"COUNT($c)", s"COUNT($c)", "SUM(m)", DataType.LongType, nullIsZero = true),
        pair(s"COUNT_IF($counted)", s"COUNT_IF($counted)", "SUM(m)", DataType.LongType, nullIsZero = true))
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

  /** The exact aggregates no aggregate of groups re-aggregates, each a group
    * at a time and over the whole relation, over the columns of `rel` that
    * [[decompositions]] aggregates whose type keeps them exact. */
  private def exactAggregates(rel: Relation): Seq[Exact] = {
    val fields = rel.schema.fields
    val k = s"t.${fields(rel.keyCols.head).name}"
    val r = s"${rel.name} t"
    aggColumns(rel).filter(i => exactlyAveraged(fields(i).dataType)).flatMap { i =>
      val c = s"t.${fields(i).name}"
      Seq("AVG", "VAR_SAMP", "VAR_POP", "STDDEV_SAMP", "STDDEV_POP").map { f =>
        Exact(s"$f($c)", s"SELECT $k AS gk, $f($c) AS m FROM $r GROUP BY $k", s"SELECT $f($c) AS m FROM $r")
      }
    }
  }

  /** The labels of the exact aggregates [[check]] runs for `mc`, a group at
    * a time: the guard reads them. */
  private[fuzz] def exactLabels(mc: MetaCase): Seq[String] = {
    val rel = mc.env.relations.head
    if (rel.keyCols.isEmpty) Seq.empty else exactAggregates(rel).map(_.label.takeWhile(_ != '('))
  }
}

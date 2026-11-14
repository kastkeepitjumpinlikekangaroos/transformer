package com.transformer.fuzz

import com.transformer.core._
import com.transformer.fuzz.MetaQueryGen.MetaCase
import com.transformer.fuzz.QueryGen.QueryCase
import com.transformer.fuzz.oracle.{BinderForms, LiteralsAsColumns, RelEngine, RowPath}
import com.transformer.sql.plan.{BinOpExpr, ColRefExpr, Expr, Kernels, LikeExpr, LikeSyntax, LitExpr, LogicalBuilder, PlanSql}
import org.junit.Assert._
import org.junit.Test

import scala.collection.mutable

/** One answer for every way a vector can hold the same values
  * (plans/testing/27).
  *
  * '''Scrambled batches''' (W1): `DataGen`'s tables read by a battery of
  * queries whose every operator reads a table's columns as they are, NULL
  * slots and all (a sort, a DISTINCT, a GROUP BY and a global aggregate, a
  * window, an equi-join and a left join, a union, filters on NULL, and
  * arithmetic, a negation, a CAST, an IN and a COALESCE over each column),
  * each answering alike from the table as it is and from its scrambled copy
  * (`DataGen.Dataset.scrambled`: values at their types' edges under every
  * NULL bit and past the rows, NULL bits past the rows in every other
  * batch). The differentials' scrambled layout reaches an operator only where
  * a generated query reads a column bare; this battery reads every column
  * bare at every operator, as `--config=scramble` does for every test.
  *
  * '''A literal as a column''' (W2): every query the three SQL generators write
  * answers as its bound plan with each literal a column of its value
  * ([[LiteralsAsColumns]]), which no kernel takes for a constant: each fast
  * path for a constant against the general path it stands for, and each
  * corpus reaches every kernel family ([[Kernels.Family]]).
  *
  * '''The row evaluator against the vector one''' (W3): `ExprGen`'s trees
  * printed as SQL, read a batch at a time in a SELECT list and a row at a
  * time through `LAG(e, 0)` ([[RowPath]]).
  *
  * '''The generators' new shapes''' (W4): the binder's two forms for an operand
  * read once over the generators' plans ([[BinderForms]]); LIKE's
  * `Segments` against the regex over patterns of several runs; strings,
  * decimals and byte arrays met as one instance and as two equal ones
  * (`DataGen.fresh`); key lists of nine to twelve columns and a key of type
  * NULL, against a pass over the rows.
  */
class VectorFormsFuzzTest {

  import VectorFormsFuzzTest._

  @Test def fuzzScrambledColumnsReachEveryOperator(): Unit =
    Props.forAll[DataGen.Dataset](
      name = "scrambled-columns",
      gen = DataGen.generate,
      shrink = Shrinker.dataset,
      count = Props.seedCountOr(ScrambleSeeds)
    ) { d => scrambledAgrees(d); () }

  /** The battery reads a column holding a NULL row, so an edge value under
    * its bit, at each kind of operator, over a block of datasets. */
  @Test def scrambledColumnsReachEveryOperatorWithANullRow(): Unit = {
    val reached = mutable.Map.empty[String, Int].withDefaultValue(0)
    (0 until ScrambleGuardSeeds).foreach { i =>
      val d = DataGen.generate(new Rng(ScrambleGuardBase + i))
      battery(d.schema).foreach { case (kind, _, reads) =>
        if (reads.exists(c => d.rows.exists(_(c) == null))) reached(kind) += 1
      }
    }
    val report = Kinds.map(k => s"$k ${reached(k)}").mkString(", ")
    println(s"[scrambled-columns] over $ScrambleGuardSeeds datasets, a column holding a NULL read by: $report")
    Kinds.foreach(k => assertTrue(s"$k rarely reads a column holding a NULL: $report", reached(k) >= ScrambleFloor))
  }

  // ---- W2: a literal as a column -----------------------------------------

  @Test def fuzzLiteralsAsColumnsOfSingleTableQueries(): Unit =
    Props.forAll[QueryCase](
      name = "literals-as-columns-query",
      gen = QueryGen.generate,
      shrink = Shrinker.queryCase,
      count = Props.seedCountOr(LiteralSeeds)
    ) { qc => LiteralsAsColumns.check(qc.sql, queryCatalog(qc)); () }

  @Test def fuzzLiteralsAsColumnsOfMultiRelationQueries(): Unit =
    Props.forAll[MetaCase](
      name = "literals-as-columns-meta",
      gen = MetaQueryGen.generate,
      shrink = Shrinker.metaCase,
      count = Props.seedCountOr(LiteralSeeds)
    ) { mc => LiteralsAsColumns.check(mc.bodySql, mc.env.catalog()); () }

  @Test def fuzzLiteralsAsColumnsOfFrontendTexts(): Unit =
    Props.forAll[SqlTextGen.HonouredCase](
      name = "literals-as-columns-honoured",
      gen = SqlTextGen.genHonouredCase,
      shrink = Shrinker.honouredCase,
      count = Props.seedCountOr(LiteralSeeds)
    ) { hc => LiteralsAsColumns.check(hc.contextSql, hc.tables.catalog()); () }

  /** Each of the three generators' corpora reaches every kernel family
    * ([[Kernels.Family]]) through its queries as written, so the property
    * compares each fast path with its general twin: a block of each run as
    * written and with its literals as columns, each family's batches
    * counted. */
  @Test def eachCorpusReachesEveryKernelFamily(): Unit = {
    val reports = KernelCorpora.map { case (name, gen) =>
      val before = Kernels.snapshot()
      var checked, literals = 0
      (0 until Props.probeSeedsOr(KernelGuardSeeds)).foreach { i =>
        gen(KernelGuardBase + i).foreach { case (sql, catalog) =>
          LiteralsAsColumns.check(sql, catalog) match {
            case LiteralsAsColumns.Checked(n) => checked += 1; literals += n
            case _ => ()
          }
        }
      }
      val reached = Kernels.since(before)
      val report = s"$name: $checked queries checked, $literals literals as columns; " +
        Kernels.Family.All.map(f => s"$f ${reached(f)}").mkString(", ")
      println(s"[literals-as-columns] $report")
      (name, reached, checked, report)
    }
    reports.foreach { case (name, reached, checked, report) =>
      assertTrue(s"$name checks too few queries: $report", checked >= KernelGuardSeeds / 2)
      Kernels.Family.All.foreach { f =>
        assertTrue(s"$name rarely reaches $f: $report", reached(f) >= KernelFloors(name)(f))
      }
    }
  }

  // ---- W3: the row evaluator against the vector one ----------------------

  /** `ExprGen`'s trees rendered as SQL, over their batch as a table with a
    * unique key, read a batch at a time in a SELECT list and a row at a
    * time through `LAG(e, 0)` ([[RowPath]]): every value equal, and a failure
    * on the data in both or neither. */
  @Test def fuzzRowPathOfExpressionTrees(): Unit =
    Props.forAll[ExprGen.ExprCase](
      name = "row-path-expr",
      gen = ExprGen.generate,
      shrink = c => Shrinker.expr(c.expr).map(e => new ExprGen.ExprCase(c.batch, e)),
      count = Props.seedCountOr(RowPathSeeds)
    ) { c => rowPath(c); () }

  /** Most trees render as SQL that binds, and most of those return rows to
    * compare: generation, rendering and both queries over a block. */
  @Test def rowPathTreesBindAndReturnRows(): Unit = {
    var held, rejected, unprintable, withRows = 0
    val why = scala.collection.mutable.LinkedHashMap.empty[String, Int].withDefaultValue(0)
    (0 until RowPathGuardSeeds).foreach { i =>
      val c = ExprGen.generate(new Rng(RowPathGuardBase + i))
      rowPath(c) match {
        case RowPathOutcome.Held(rows) => held += 1; if (rows > 0) withRows += 1
        case RowPathOutcome.Rejected(r) => rejected += 1; why(r.take(100)) += 1
        case RowPathOutcome.Unprintable(r) => unprintable += 1; why(r.take(100)) += 1
      }
    }
    val report = s"over $RowPathGuardSeeds trees: $held held ($withRows with rows), $rejected refused, " +
      s"$unprintable unprintable" + why.toSeq.sortBy(-_._2).take(8).map { case (w, n) => s"\n  [$n] $w" }.mkString
    println(s"[row-path] $report")
    // A tree holding a BINARY literal has no SQL (no literal writes one), a
    // tenth or so of them; of the rest, nearly every one binds.
    assertTrue(s"too many trees have no SQL: $report", unprintable <= RowPathGuardSeeds / 6)
    assertTrue(s"too few trees are checked: $report", held >= (RowPathGuardSeeds - unprintable) * 19 / 20)
    assertTrue(s"too few trees return rows: $report", withRows >= held / 2)
  }

  /** The binder's two forms for an operand read once, over deterministic
    * operands in the generators' plans ([[BinderForms]]): each answers as the
    * query, through the optimizer's walks and the planner, and prints as SQL
    * that binds back to its plan. */
  @Test def fuzzBinderFormsOfSingleTableQueries(): Unit =
    Props.forAll[(QueryCase, Long)](
      name = "binder-forms-query",
      gen = rng => (QueryGen.generate(rng.split()), rng.nextLong()),
      shrink = c => Shrinker.queryCase(c._1).map(q => (q, c._2)),
      count = Props.seedCountOr(FormSeeds)
    ) { case (qc, seed) => BinderForms.check(qc.sql, queryCatalog(qc), new Rng(seed)); () }

  @Test def fuzzBinderFormsOfMultiRelationQueries(): Unit =
    Props.forAll[(MetaCase, Long)](
      name = "binder-forms-meta",
      gen = rng => (MetaQueryGen.generate(rng.split()), rng.nextLong()),
      shrink = c => Shrinker.metaCase(c._1).map(m => (m, c._2)),
      count = Props.seedCountOr(FormSeeds)
    ) { case (mc, seed) => BinderForms.check(mc.bodySql, mc.env.catalog(), new Rng(seed)); () }

  /** The forms stand in a filter, a join condition and a projection, where
    * the optimizer's walks read them, and most plans so made are checked. */
  @Test def binderFormsReachTheOptimizersWalks(): Unit = {
    val at = mutable.Map.empty[String, Int].withDefaultValue(0)
    var checked, switches, betweens = 0
    (0 until FormGuardSeeds).foreach { i =>
      val rng = new Rng(FormGuardBase + i)
      val qc = QueryGen.generate(rng.split())
      val mc = MetaQueryGen.generate(rng.split())
      Seq((qc.sql, queryCatalog(qc)), (mc.bodySql, mc.env.catalog())).foreach { case (sql, catalog) =>
        val seed = rng.nextLong()
        try {
          val (_, s, b, positions) = BinderForms.rewrite(LogicalBuilder.build(sql, catalog), new Rng(seed))
          positions.foreach(p => at(p) += 1)
          switches += s
          betweens += b
        } catch { case _: IllegalArgumentException => () }
        BinderForms.check(sql, catalog, new Rng(seed)) match {
          case BinderForms.Checked(_, _) => checked += 1
          case _ => ()
        }
      }
    }
    val report = s"over $FormGuardSeeds seeds of each generator: $checked plans checked, $switches switches, " +
      s"$betweens betweens; at ${at.toSeq.sortBy(_._1).map { case (p, n) => s"$p $n" }.mkString(", ")}"
    println(s"[binder-forms] $report")
    assertTrue(report, checked >= FormGuardSeeds / 2)
    assertTrue(report, switches >= FormFloor && betweens >= FormFloor)
    Seq("filter", "join condition", "projection").foreach(p => assertTrue(s"no form in a $p: $report", at(p) >= FormFloor))
  }

  // ---- W4: the generators' new shapes ------------------------------------

  /** A constant LIKE pattern matched as literal text between `%`s
    * (`LikeExpr.Segments`) matches what its regex matches, over patterns of
    * one to four runs from a two-letter alphabet, so runs repeat and overlap,
    * and texts of up to ten letters. */
  @Test def fuzzLikeSegmentsAgainstTheRegex(): Unit =
    Props.forAll[(String, Vector[String])](
      name = "like-segments",
      gen = genSegmentsCase,
      shrink = c => Shrinker.string(c._1).map(p => (p, c._2)),
      count = Props.seedCountOr(SegmentSeeds)
    ) { case (pattern, texts) =>
      LikeExpr.segments(pattern, LikeSyntax.Default).foreach { seg =>
        val re = LikeExpr.toRegex(pattern)
        texts.foreach { t =>
          if (seg.matches(t) != re.matcher(t).matches()) throw new AssertionError(
            s"[like-segments] '$t' LIKE '$pattern': Segments says ${seg.matches(t)}, the regex ${re.matcher(t).matches()}")
        }
      }
    }

  /** The patterns hold several middle runs, runs that repeat, and texts
    * that hold fewer copies of a run than the pattern asks for. */
  @Test def likeSegmentsReachOverlappingRuns(): Unit = {
    var several, repeated, matched, missed = 0
    (0 until SegmentGuardSeeds).foreach { i =>
      val (p, texts) = genSegmentsCase(new Rng(SegmentGuardBase + i))
      val runs = p.split("%", -1).toSeq.filter(_.nonEmpty)
      if (p.count(_ == '%') >= 2 && runs.size >= 2) several += 1
      if (runs.size > runs.distinct.size) repeated += 1
      LikeExpr.segments(p, LikeSyntax.Default).foreach { seg =>
        texts.foreach(t => if (seg.matches(t)) matched += 1 else missed += 1)
      }
    }
    val report = s"over $SegmentGuardSeeds patterns: several runs $several, a run repeated $repeated; texts matched $matched, missed $missed"
    println(s"[like-segments] $report")
    assertTrue(report, several >= SegmentGuardSeeds / 4)
    assertTrue(report, repeated >= SegmentGuardSeeds / 10)
    assertTrue(report, matched >= SegmentGuardSeeds && missed >= SegmentGuardSeeds)
  }

  /** `ExprGen`'s LIKE patterns of several segments reach `ExprParity` and
    * the row path, as constant patterns of a LIKE in its trees. */
  @Test def exprGenLikePatternsHoldSeveralSegments(): Unit = {
    var several = 0
    (0 until SegmentGuardSeeds).foreach { i =>
      val c = ExprGen.generate(new Rng(SegmentGuardBase + i))
      def walk(e: Expr): Unit = {
        e match {
          case LikeExpr(_, LitExpr(p: String, _), _, syntax) if !syntax.caseInsensitive &&
              p.count(_ == '%') >= 2 && p.split("%", -1).count(_.nonEmpty) >= 2 => several += 1
          case _ => ()
        }
        Shrinker.childrenOf(e).foreach(walk)
      }
      walk(c.expr)
    }
    println(s"[like-segments] ExprGen LIKE patterns of several runs over $SegmentGuardSeeds seeds: $several")
    assertTrue(s"ExprGen draws a LIKE of several runs on $several of $SegmentGuardSeeds seeds", several >= SegmentFloor)
  }

  /** A string, a decimal and a byte array are the pool's own instance in one
    * cell and an equal instance of their own in the next
    * (`DataGen.fresh`): adjacent cells equal and not one instance, and cells
    * sharing one, reach a GROUP BY key and a DISTINCT aggregate's argument
    * (`QueryGen`) and a join's key (`MetaQueryGen`). */
  @Test def freshInstancesReachAGroupByADistinctAggregateAndAJoin(): Unit = {
    val counts = mutable.Map.empty[String, Int].withDefaultValue(0)
    def tally(site: String, cells: Seq[Any]): Unit = {
      val values = cells.filter(c => c != null && (c.isInstanceOf[String] || c.isInstanceOf[java.math.BigDecimal] ||
        c.isInstanceOf[Array[Byte]]))
      def same(a: Any, b: Any): Boolean = (a, b) match {
        case (x: Array[Byte], y: Array[Byte]) => java.util.Arrays.equals(x, y)
        case _ => a == b
      }
      if (cells.sliding(2).exists {
        case Seq(a, b) => a != null && b != null && values.contains(a) && same(a, b) && !(a.asInstanceOf[AnyRef] eq b.asInstanceOf[AnyRef])
        case _ => false
      }) counts(s"$site: adjacent, equal, two instances") += 1
      if (values.indices.exists(i => (i + 1 until values.size).exists(j =>
        values(i).asInstanceOf[AnyRef] eq values(j).asInstanceOf[AnyRef]))) counts(s"$site: one instance shared") += 1
    }
    (0 until FreshGuardSeeds).foreach { i =>
      val qc = QueryGen.generate(new Rng(FreshGuardBase + i))
      def column(c: Int): Seq[Any] = qc.dataset.rows.map(_(c))
      qc.query match {
        case a: QueryGen.AggregateQuery =>
          a.groupKeys.foreach(k => tally("GROUP BY", column(k.index)))
          a.aggregates.foreach {
            case (QueryGen.Count(ColRefExpr(c, _, _), true), _) => tally("DISTINCT aggregate", column(c))
            case (QueryGen.Sum(ColRefExpr(c, _, _), true), _) => tally("DISTINCT aggregate", column(c))
            case (QueryGen.Avg(ColRefExpr(c, _, _), true), _) => tally("DISTINCT aggregate", column(c))
            case _ => ()
          }
        case _ => ()
      }
      val mc = MetaQueryGen.generate(new Rng(FreshGuardBase + i))
      if (mc.bodySql.contains(" JOIN ")) mc.env.relations.foreach { r =>
        r.keyCols.foreach(k => tally("join", r.dataset.rows.map(_(k))))
      }
    }
    val sites = for (site <- Seq("GROUP BY", "DISTINCT aggregate", "join"); kind <- Seq("adjacent, equal, two instances",
      "one instance shared")) yield s"$site: $kind"
    val report = sites.map(s => s"$s ${counts(s)}").mkString("; ")
    println(s"[fresh-instances] over $FreshGuardSeeds seeds: $report")
    sites.foreach(s => assertTrue(s"rarely $s: $report", counts(s) >= FreshFloor))
  }

  // ---- W4: key lists of nine to twelve columns, and a NULL-typed key ------

  /** GROUP BY, DISTINCT and a self-join over nine to twelve key columns (the
    * packed key codec's second byte of NULL bits, `HashKeys`) and over a key
    * of type NULL, each answering as a pass over the rows does: one group a
    * class of rows `=` and NULL make alike, and a join pairing exactly the
    * rows whose keys are all `=` (a NULL key pairs with none). */
  @Test def fuzzWideAndNullTypedKeys(): Unit =
    Props.forAll[WideKeys](
      name = "wide-keys",
      gen = genWideKeys,
      shrink = w => Shrinker.dataset(w.data).map(d => w.copy(data = d)),
      count = Props.seedCountOr(WideKeySeeds)
    ) { w => checkWideKeys(w); () }

  /** The keys reach the second byte of NULL bits with a NULL there, and the
    * NULL-typed key a GROUP BY and a join. */
  @Test def wideKeysReachTheSecondNullByte(): Unit = {
    var wide, nullPast8, nullTyped = 0
    (0 until WideKeyGuardSeeds).foreach { i =>
      val w = genWideKeys(new Rng(WideKeyGuardBase + i))
      if (w.data.schema.length >= 9) wide += 1
      if (w.data.rows.exists(r => (8 until w.data.schema.length).exists(c => r(c) == null))) nullPast8 += 1
      if (w.nullTyped) nullTyped += 1
    }
    val report = s"over $WideKeyGuardSeeds seeds: nine keys or more $wide, a NULL past the eighth $nullPast8, " +
      s"a NULL-typed key $nullTyped"
    println(s"[wide-keys] $report")
    assertTrue(report, wide == WideKeyGuardSeeds)
    assertTrue(report, nullPast8 >= WideKeyGuardSeeds / 3)
    assertTrue(report, nullTyped >= WideKeyGuardSeeds / 4)
  }

}

object VectorFormsFuzzTest {

  val FormSeeds: Int = 150
  val FormGuardSeeds: Int = 400
  val FormGuardBase: Long = 2760000L
  val FormFloor: Int = 20

  val SegmentSeeds: Int = 2000
  val SegmentGuardSeeds: Int = 4000
  val SegmentGuardBase: Long = 2740000L
  /** `ExprGen` draws a LIKE of several runs on 13 of 4,000 seeds (2026-11-13). */
  val SegmentFloor: Int = 4
  val FreshGuardSeeds: Int = 3000
  val FreshGuardBase: Long = 2750000L
  val FreshFloor: Int = 30

  /** A LIKE pattern of one to four runs of `a` and `b` between `%`s, maybe
    * open at either end, and texts of up to ten letters: half drawn alone,
    * half the pattern with each `%` filled in, so some match. */
  def genSegmentsCase(rng: Rng): (String, Vector[String]) = {
    def letters(n: Int): String = (0 until n).map(_ => if (rng.bool()) 'a' else 'b').mkString
    val runs = (0 until rng.between(1, 4)).map(_ => letters(rng.between(0, 3)))
    val pattern = (if (rng.bool()) "%" else "") + runs.mkString("%") + (if (rng.bool()) "%" else "")
    val texts = (0 until 12).map { i =>
      if (i % 2 == 0) letters(rng.between(0, 10))
      else pattern.flatMap(ch => if (ch == '%') letters(rng.between(0, 3)) else ch.toString)
    }.toVector
    (pattern, texts)
  }

  val WideKeySeeds: Int = 200
  val WideKeyGuardSeeds: Int = 1000
  val WideKeyGuardBase: Long = 2730000L

  /** A table of nine to twelve key columns, and whether its queries read a
    * NULL-typed key beside them. */
  final case class WideKeys(data: DataGen.Dataset, nullTyped: Boolean)

  /** The packed codec's fixed-width types, each with two values `=` tells
    * apart and, for a DOUBLE, two it does not (both zeros). */
  private val WideKeyValues: Seq[(DataType, IndexedSeq[Any])] = Seq(
    DataType.IntType -> IndexedSeq[Any](0, 7),
    DataType.LongType -> IndexedSeq[Any](0L, 5000000000L),
    DataType.DoubleType -> IndexedSeq[Any](0.0, -0.0, 2.5, Double.NaN),
    DataType.BooleanType -> IndexedSeq[Any](false, true),
    DataType.DateType -> IndexedSeq[Any](java.time.LocalDate.ofEpochDay(0), java.time.LocalDate.ofEpochDay(19000)))

  /** Nine to twelve key columns, rows drawn from a few templates so groups
    * form, each cell NULL on a share of templates. */
  def genWideKeys(rng: Rng): WideKeys = {
    val n = rng.between(9, 12)
    val columns = (0 until n).map(_ => rng.oneOf(WideKeyValues))
    val fields = columns.indices.map(i => Field(s"k$i", columns(i)._1)).toVector
    val templates = (0 until rng.between(1, 6)).map { _ =>
      Array.tabulate[Any](n)(c => if (rng.bool(0.2)) null else rng.oneOf(columns(c)._2))
    }
    val rows = (0 until rng.between(0, 30)).map(_ => rng.oneOf(templates).clone())
    WideKeys(DataGen.Dataset(Schema(fields), rows), rng.bool(0.5))
  }

  /** A key as `=` and GROUP BY make two alike: a DOUBLE by its bits, both
    * zeros one and every NaN one; NULL its own value. */
  private def keyOf(row: Array[Any]): Vector[Any] = row.toVector.map {
    case d: Double => java.lang.Double.doubleToLongBits(if (d == 0.0) 0.0 else d).toString + "d"
    case other => other
  }

  def checkWideKeys(w: WideKeys): Unit = {
    val d = w.data
    val catalog = new Catalog
    catalog.register("t", d.evenPartitions(2, 3))
    val keys = d.schema.fields.map(f => f.name)
    val source = if (w.nullTyped) s"(SELECT ${keys.mkString(", ")}, NULL AS z FROM t)" else "(SELECT * FROM t)"
    val all = if (w.nullTyped) keys :+ "z" else keys
    val groups = d.rows.groupBy(keyOf).map { case (k, rs) => (k, rs.size) }
    def run(sql: String): Vector[Array[Any]] =
      try RelEngine.runRows(catalog, sql, ExecutionOptions.Default)
      catch { case e: Exception => throw new AssertionError(s"[wide-keys] fails: $e\n  sql = $sql", e) }
    val counted = run(s"WITH s AS $source SELECT ${all.mkString(", ")}, COUNT(*) AS n FROM s GROUP BY ${all.mkString(", ")}")
    val got = counted.map(r => (keyOf(r.take(keys.size)), r.last.asInstanceOf[Number].longValue)).groupBy(_._1)
      .map { case (k, xs) => (k, xs.map(_._2).toList) }
    val want = groups.map { case (k, c) => (k, List(c.toLong)) }
    if (got != want) throw new AssertionError(s"[wide-keys] GROUP BY over ${all.size} keys gives $got, not $want")
    val distinct = run(s"WITH s AS $source SELECT DISTINCT ${all.mkString(", ")} FROM s")
    if (distinct.map(r => keyOf(r.take(keys.size))).sortBy(_.toString) != groups.keys.toVector.sortBy(_.toString))
      throw new AssertionError(s"[wide-keys] DISTINCT over ${all.size} keys gives ${distinct.size} rows, not ${groups.size}")
    val on = all.map(k => s"a.$k = b.$k").mkString(" AND ")
    val pairs = run(s"WITH s AS $source SELECT COUNT(*) AS n FROM s a JOIN s b ON $on").head(0).asInstanceOf[Number].longValue
    val wantPairs =
      if (w.nullTyped) 0L
      else groups.iterator.collect { case (k, c) if !k.contains(null) => c.toLong * c }.sum
    if (pairs != wantPairs) throw new AssertionError(s"[wide-keys] a join on ${all.size} keys pairs $pairs rows, not $wantPairs")
  }


  val RowPathSeeds: Int = 300
  val RowPathGuardSeeds: Int = 600
  val RowPathGuardBase: Long = 2720000L

  /** What became of a tree in the row-path property. */
  sealed trait RowPathOutcome
  object RowPathOutcome {
    /** The two paths agreed, over a table of `rows` rows. */
    final case class Held(rows: Int) extends RowPathOutcome
    /** The tree printed as SQL that does not bind, for `why`. */
    final case class Rejected(why: String) extends RowPathOutcome
    /** No SQL writes the tree (a BINARY literal), or its table. */
    final case class Unprintable(why: String) extends RowPathOutcome
  }

  /** `e` with each `==` and `!=` the `=` and `<>` the binder binds them as,
    * which the printer writes as SQL the parser reads (`ExprGen` draws all
    * four, which `Ops` reads alike). */
  private def asBound(e: Expr): Expr = e match {
    case BinOpExpr("==", l, r, t) => BinOpExpr("=", asBound(l), asBound(r), t)
    case BinOpExpr("!=", l, r, t) => BinOpExpr("<>", asBound(l), asBound(r), t)
    case other => Shrinker.rebuild(other, Shrinker.childrenOf(other).map(asBound))
  }

  /** The key column appended to a tree's batch. */
  private val RowKey = "rowpath_k"

  /** `c`'s tree through SQL ([[RowPath.check]]): its batch as table `t` with
    * a unique key appended, the tree printed over the table's columns. */
  def rowPath(c: ExprGen.ExprCase): RowPathOutcome = {
    val b = c.batch
    val n = b.numRows
    val schema = Schema(b.schema.fields :+ Field(RowKey, DataType.IntType))
    val key = new IntVector(Array.tabulate(math.max(1, n))(identity), new java.util.BitSet(), math.max(1, n))
    val catalog = new Catalog
    try catalog.register("t", new MaterializedView(schema, IndexedSeq(IndexedSeq(
      ColumnarBatch.fromColumns(schema, b.columns :+ key, n)))))
    catch { case e: IllegalArgumentException => return RowPathOutcome.Unprintable(String.valueOf(e.getMessage)) }
    val text =
      try PlanSql.expression(asBound(c.expr), i => PlanSql.identifier(schema.fields(i).name))
      catch { case e: PlanSql.UnprintablePlanException => return RowPathOutcome.Unprintable(e.getMessage) }
    RowPath.check(catalog, "t", RowKey, text) match {
      case RelEngine.Rejected(why) => RowPathOutcome.Rejected(why)
      case _ => RowPathOutcome.Held(n)
    }
  }

  val LiteralSeeds: Int = 200
  val KernelGuardSeeds: Int = 300
  val KernelGuardBase: Long = 2710000L

  /** The three SQL generators' corpora: a seed's queries and their catalog,
    * `SqlTextGen`'s an honoured clause in its context and both spellings of
    * a shape. */
  val KernelCorpora: Seq[(String, Long => Seq[(String, Catalog)])] = Seq(
    "QueryGen" -> { seed => val qc = QueryGen.generate(new Rng(seed)); Seq((qc.sql, queryCatalog(qc))) },
    "MetaQueryGen" -> { seed => val mc = MetaQueryGen.generate(new Rng(seed)); Seq((mc.bodySql, mc.env.catalog())) },
    "SqlTextGen" -> { seed =>
      val hc = SqlTextGen.genHonouredCase(new Rng(seed))
      val sc = SqlTextGen.genSpellingCase(new Rng(seed))
      val spellings = sc.tables.catalog()
      Seq((hc.contextSql, hc.tables.catalog()), (sc.left, spellings), (sc.right, spellings))
    })

  /** The fewest batches each corpus takes through each family over the
    * guard's 300 seeds: a third of each count measured there (2026-11-13),
    * in the order of `Kernels.Family.All`. Over 3,000 seeds
    * (`FUZZ_PROBE_SEEDS=3000`) the thinnest were MetaQueryGen's LIKE
    * `Segments`, 30, and SqlTextGen's `compareWidenedScalar`, 74, the two
    * shapes each first reached by a producer new with this guard (an IN list
    * of a comparison with a literal; a spelling of an INT beside a DOUBLE). */
  val KernelFloors: Map[String, Map[Kernels.Family, Long]] = {
    def floors(counts: Long*): Map[Kernels.Family, Long] =
      Kernels.Family.All.zip(counts).map { case (f, n) => f -> math.max(1L, n / 3) }.toMap
    Map(
      "QueryGen" -> floors(336, 79, 229, 48, 519, 136, 570),
      "MetaQueryGen" -> floors(77, 16, 20, 1, 45, 12, 60),
      "SqlTextGen" -> floors(258, 8, 96, 16, 33, 34, 48))
  }

  def queryCatalog(qc: QueryCase): Catalog = {
    val c = new Catalog
    c.register(QueryGen.ViewName, qc.dataset.evenPartitions(2, 3))
    c
  }

  val ScrambleSeeds: Int = 300
  val ScrambleGuardSeeds: Int = 2000
  val ScrambleGuardBase: Long = 2700000L
  /** About a third of the thinnest count over the guard's block. */
  val ScrambleFloor: Int = 400

  /** The kinds of operator the battery reads columns at. */
  val Kinds: Seq[String] = Seq("sort", "distinct", "group by", "global aggregate", "window", "join", "left join",
    "union", "filter on NULL", "expressions")

  /** The battery's queries over a table of `schema`, each with its kind and
    * the columns it reads bare. */
  def battery(schema: Schema): Seq[(String, String, Seq[Int])] = {
    val cols = schema.fields.indices
    def name(i: Int): String = PlanSql.identifier(schema.fields(i).name)
    def numeric(i: Int): Boolean = DataType.isNumeric(schema.fields(i).dataType)
    val all = cols.map(name).mkString(", ")
    val first = name(0)
    val aggs = cols.flatMap { i =>
      val c = name(i)
      Seq(s"COUNT($c) AS n$i", s"MIN($c) AS lo$i", s"MAX($c) AS hi$i", s"COUNT(DISTINCT $c) AS d$i") ++
        (if (numeric(i)) Seq(s"SUM($c) AS s$i") else Nil)
    }.mkString(", ")
    val windows = cols.flatMap { i =>
      val c = name(i)
      Seq(s"COUNT($c) OVER (PARTITION BY $first) AS wn$i", s"MAX($c) OVER (PARTITION BY $first) AS wh$i") ++
        (if (numeric(i)) Seq(s"SUM($c) OVER (PARTITION BY $first) AS ws$i") else Nil)
    }.mkString(", ")
    val exprs = cols.flatMap { i =>
      val c = name(i)
      val t = schema.fields(i).dataType
      Seq(s"$c IS NULL AS z$i", s"COALESCE($c, $c) AS co$i", s"$c IN ($c) AS in$i") ++
        (if (t != DataType.BinaryType) Seq(s"CAST($c AS VARCHAR) AS cs$i") else Nil) ++
        (if (numeric(i)) Seq(s"$c + $c AS p$i", s"-$c AS m$i", s"$c = $c AS e$i", s"$c < $c AS l$i") else Nil)
    }.mkString(", ")
    val nullFilters = cols.map(i => s"${name(i)} IS NULL").mkString(" OR ")
    Seq(
      ("sort", s"SELECT $all FROM t ORDER BY $all", cols),
      ("distinct", s"SELECT DISTINCT $all FROM t", cols),
      ("group by", s"SELECT $first, $aggs FROM t GROUP BY $first", cols),
      ("global aggregate", s"SELECT $aggs FROM t", cols),
      ("window", s"SELECT $all, $windows FROM t", cols),
      ("join", s"SELECT a.$first, ${cols.map(i => s"b.${name(i)} AS b$i").mkString(", ")} FROM t a JOIN t b ON a.$first = b.$first", cols),
      ("left join", s"SELECT a.$first, ${cols.map(i => s"b.${name(i)} AS b$i").mkString(", ")} FROM t a LEFT JOIN t b ON a.$first = b.$first", cols),
      ("union", s"SELECT $all FROM t UNION SELECT $all FROM t", cols),
      ("filter on NULL", s"SELECT $all FROM t WHERE $nullFilters", cols),
      ("expressions", s"SELECT $exprs FROM t", cols))
  }

  /** Each query of the battery answers from `d`'s scrambled copy as from
    * `d`: alike as multisets, or failing on the data in both. */
  def scrambledAgrees(d: DataGen.Dataset): Unit = {
    val plain = new Catalog
    plain.register("t", d.singlePartition())
    val scrambled = new Catalog
    scrambled.register("t", d.scrambled(2, batchRows = 3))
    battery(d.schema).foreach { case (kind, sql, _) =>
      val want =
        try RelEngine.answer(plain, sql, ExecutionOptions.Default)
        catch { case _: IllegalArgumentException => null }
      if (want != null) {
        val got = RelEngine.answer(scrambled, sql, ExecutionOptions.Default)
        (want, got) match {
          case (Right(a), Right(b)) =>
            RowOracle.multisetEquals(a.schema, a.rows, b.rows).foreach { diff =>
              throw new AssertionError(s"[scrambled-columns] the $kind answers otherwise from the scrambled copy\n  sql = $sql\n$diff")
            }
          case (Left(_), Left(_)) => ()
          case (Left(f), Right(_)) =>
            throw new AssertionError(s"[scrambled-columns] the $kind answers from the scrambled copy where the table fails ($f)\n  sql = $sql")
          case (Right(_), Left(f)) =>
            throw new AssertionError(s"[scrambled-columns] the $kind fails from the scrambled copy ($f) where the table answers\n  sql = $sql")
        }
      }
    }
  }
}

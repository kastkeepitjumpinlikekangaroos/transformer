package com.transformer.fuzz

import com.transformer.core._
import com.transformer.fuzz.MetaQueryGen.MetaCase
import com.transformer.fuzz.QueryGen.QueryCase
import com.transformer.fuzz.oracle.{LiteralsAsColumns, RelEngine, RowPath}
import com.transformer.sql.plan.{BinOpExpr, Expr, Kernels, PlanSql}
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
}

object VectorFormsFuzzTest {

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

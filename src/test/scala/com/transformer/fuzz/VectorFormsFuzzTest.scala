package com.transformer.fuzz

import com.transformer.core._
import com.transformer.fuzz.oracle.RelEngine
import com.transformer.sql.plan.PlanSql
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
}

object VectorFormsFuzzTest {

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

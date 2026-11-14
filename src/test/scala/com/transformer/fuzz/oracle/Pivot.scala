package com.transformer.fuzz.oracle

import com.transformer.core._
import com.transformer.fuzz.{DataGen, ExprGen, MetaQueryGen, Rng, RowOracle, Shrinker}
import com.transformer.read.parquet.ParquetReader
import com.transformer.sql.plan._
import com.transformer.write.parquet.{ParquetWriter => EngineWriter}

import java.nio.file.Files
import scala.collection.mutable
import scala.util.control.NonFatal

/** Pivoted query synthesis (Rigger and Su, OSDI 2020) for filters and joins
  * (plans/testing/29, W1): an exact oracle for a dropped row.
  *
  * TLP, NoREC and the mode relations are metamorphic: a filter or a join
  * that drops the same row on both sides of a relation passes each. Here a
  * row is chosen first, the pivot, and a condition `p` drawn by `ExprGen`
  * over the table is printed, bound and evaluated on the pivot row alone by
  * the row evaluator (`Expr.eval`); then rectified to hold there: `p` where it
  * is TRUE, `NOT p` where FALSE, `p IS NULL` where NULL. `SELECT ... WHERE p'`
  * must return the pivot row, in every layout ([[ModeDifferential.allModes]]:
  * batches of three rows, partitions with empty ones between, scrambled
  * batches, spill, metrics) and from a parquet file the engine wrote, of up
  * to sixteen row groups, where the comparison drawn beside `p'` (the pivot's
  * own value under `=`, `<=`, `>=`, `BETWEEN`, `IN`, `<>` another value, or
  * `IS NULL`) is pushed into the scan and its row groups judged by their
  * statistics (plans/testing/22's ground).
  *
  * For a join, a pivot row of each side and an ON condition rectified for
  * the pair, beside an equality of their keys where `=` holds: the pair must
  * be in the answer of an inner, left, right and full join, and of a cross
  * join with the condition in its WHERE, with the optimizer on and on every
  * path [[ForcedPlans]] spells (the key as written, computed keys, two keys,
  * none, spill on, each with the sides swapped).
  *
  * The row evaluator is the reference, and it shares the kernels with the
  * vector path, so this catches a row a filter, a pushdown, a join or an
  * exchange drops, not a kernel wrong on both paths: the operators' value
  * table (`src/test/semantics/operators.txt`) is for that.
  */
object Pivot {

  /** A comparison drawn beside the rectified condition, true on the pivot
    * row, which a parquet scan's filter can take: `op` over column `col`. */
  final case class Anchor(col: Int, op: String)

  /** A table with a unique `pk` last, a BOOLEAN tree over its other columns,
    * the pivot's row and the anchor, if any. */
  final case class PivotCase(data: DataGen.Dataset, expr: Expr, pivot: Int, anchor: Option[Anchor]) {
    override def toString: String = s"PivotCase(\n  pivot = row $pivot\n  anchor = $anchor\n  expr = $expr\n  data = $data)"
  }

  private val AnchorOps: Seq[String] = Seq("=", "<=", ">=", "BETWEEN", "IN", "<>")

  def generate(rng: Rng): PivotCase = {
    val c = ExprGen.generatePredicate(rng.split())
    val r = rng.split()
    val b = c.batch
    val schema = Schema(b.schema.fields :+ Field("pk", DataType.IntType))
    val rows = (0 until b.numRows).map { i =>
      (b.schema.fields.indices.map(col => if (b.column(col).isNull(i)) null else b.column(col).getBoxed(i)) :+ i).toArray[Any]
    }
    val pivot = if (rows.isEmpty) -1 else r.nextInt(rows.length)
    val anchor = if (r.bool(0.3)) None else Some(Anchor(r.nextInt(b.schema.length), r.oneOf(AnchorOps)))
    PivotCase(DataGen.Dataset(schema, rows), c.expr, pivot, anchor)
  }

  /** Smaller cases: a smaller tree, no anchor, fewer rows other than the
    * pivot's. */
  def shrink(c: PivotCase): Iterator[PivotCase] =
    Shrinker.expr(c.expr).filter(_.dataType == DataType.BooleanType).map(e => c.copy(expr = e)) ++
      c.anchor.iterator.map(_ => c.copy(anchor = None)) ++
      c.data.rows.indices.reverseIterator.filter(_ != c.pivot).map { i =>
        c.copy(data = c.data.copy(rows = c.data.rows.patch(i, Nil, 1)), pivot = if (i < c.pivot) c.pivot - 1 else c.pivot)
      }

  /** What a single-table case checked, for the guard. */
  final case class Report(verdict: String, rectified: String, modes: Int, pushed: Boolean, skipped: Long)

  private def report(verdict: String) = Report(verdict, "", 0, pushed = false, 0L)

  /** `e` with each `==` and `!=` the `=` and `<>` the binder binds them as,
    * which the printer writes as SQL the parser reads (`ExprGen` draws all
    * four, which `Ops` reads alike). */
  def asBound(e: Expr): Expr = e match {
    case BinOpExpr("==", l, r, t) => BinOpExpr("=", asBound(l), asBound(r), t)
    case BinOpExpr("!=", l, r, t) => BinOpExpr("<>", asBound(l), asBound(r), t)
    case other => Shrinker.rebuild(other, Shrinker.childrenOf(other).map(asBound))
  }

  /** `cond`, SQL over `catalog`'s `from`, bound and evaluated on `row`, a
    * batch of one row of the FROM's columns, by the row evaluator: TRUE,
    * FALSE or NULL (Right), or why it has none (Left): the binder refuses
    * it, it fails on the row's data, or it reads `RAND()` or the clock,
    * which the query would read again otherwise. */
  private def valueOn(cond: String, from: String, catalog: Catalog, row: ColumnarBatch): Either[String, Any] = {
    val sql = s"SELECT $cond AS v FROM $from"
    val built =
      try LogicalBuilder.build(sql, catalog)
      catch { case _: IllegalArgumentException => return Left("refused") }
    if (Eet.nondeterministic(sql, built)) return Left("reads RAND() or the clock")
    def projected(p: LogicalPlan): Option[Expr] = p match {
      case LogicalProject(_, Seq((e, _))) => Some(e)
      case other => other.children.iterator.flatMap(projected).nextOption()
    }
    projected(built.main) match {
      case None => Left("refused")
      case Some(e) =>
        try Right(e.eval(row, 0))
        catch { case NonFatal(x) if CleanRejection.isDataError(x) => Left("fails on the pivot") }
    }
  }

  /** `cond` rectified to hold where it is `v`. */
  private def rectified(cond: String, v: Any): String = v match {
    case true => s"($cond)"
    case false => s"NOT ($cond)"
    case _ => s"($cond) IS NULL"
  }

  /** One row of `data` as a batch of one row. */
  private def rowBatch(schema: Schema, row: Array[Any]): ColumnarBatch = {
    val b = new ColumnarBatch(schema, 1)
    row.indices.foreach(i => if (row(i) == null) b.column(i).setNull(0) else b.column(i).setBoxed(0, row(i)))
    b.setNumRows(1)
    b
  }

  /** The anchor's SQL on the pivot's value of its column, or None where it
    * has none (a BINARY, which no literal writes). */
  private def anchorSql(c: PivotCase, a: Anchor): Option[String] = {
    val f = c.data.schema.fields(a.col)
    val name = PlanSql.identifier(f.name)
    val v = c.data.rows(c.pivot)(a.col)
    def lit(x: Any): Option[String] =
      try Some(PlanSql.expression(LitExpr(x, f.dataType), _ => name))
      catch { case _: PlanSql.UnprintablePlanException => None }
    if (v == null) Some(s"$name IS NULL")
    else lit(v).flatMap { x =>
      val other = c.data.rows.iterator.map(_(a.col)).find(o => o != null && !Ops.eq(o, v))
      a.op match {
        case "BETWEEN" => Some(s"$name BETWEEN $x AND $x")
        case "IN" => Some(s"$name IN (${(x +: other.flatMap(lit).toSeq).mkString(", ")})")
        case "<>" => other.flatMap(lit).map(o => s"$name <> $o").orElse(Some(s"$name = $x"))
        case op => Some(s"$name $op $x")
      }
    }
  }

  /** The pivot row must be in `SELECT pk FROM t WHERE p'` in every layout
    * and from a parquet file. An [[AssertionError]] says where it is not. */
  def check(c: PivotCase): Report = {
    if (c.pivot < 0) return report("no rows")
    val schema = c.data.schema
    val names = schema.fields.map(f => PlanSql.identifier(f.name))
    val text =
      try PlanSql.expression(asBound(c.expr), names)
      catch { case _: PlanSql.UnprintablePlanException => return report("unprintable") }
    val held = new Catalog
    held.register("t", c.data.singlePartition())
    val v = valueOn(text, "t", held, rowBatch(schema, c.data.rows(c.pivot))) match {
      case Left(why) => return report(why)
      case Right(x) => x
    }
    val where = (rectified(text, v) +: c.anchor.flatMap(anchorSql(c, _)).toSeq).mkString(" AND ")
    val sql = s"SELECT pk FROM t WHERE $where"
    val pk = c.data.rows(c.pivot).last
    def holds(label: String, answer: Either[String, RelEngine.Answer]): Boolean = answer match {
      case Left(_) => false // fails on another row's data
      case Right(a) =>
        if (!a.rows.exists(_(0) == pk)) throw new AssertionError(
          s"[pivot] $label: the pivot row pk=$pk, on which the condition is ${RowOracle.describe(v)}, is not among " +
            s"the ${a.rows.length} rows of\n  $sql\n$c")
        true
    }
    var modes = 0
    ModeDifferential.allModes(c.data).foreach { case (label, view, opts) =>
      val catalog = new Catalog
      catalog.register("t", view)
      val answer =
        try RelEngine.answer(catalog, sql, opts)
        catch { case e: IllegalArgumentException => return report(s"refused: ${RelEngine.rejectReason(e)}") }
      if (holds(label, answer)) modes += 1
    }
    // From a parquet file of sixteen row groups at most, two rows a group or
    // more, the anchor pushed; each group is opened as it is read.
    val (pushed, skipped) =
      if (schema.fields.exists(_.dataType == DataType.NullType)) (false, 0L)
      else {
        val dir = Files.createTempDirectory("pivot-")
        try {
          val batches = c.data.rows.grouped(math.max(2, (c.data.numRows + 15) / 16)).map(g => rowsBatch(schema, g)).toVector
          EngineWriter.writeAll(dir.resolve("t.parquet"), schema, batches.iterator, Map("parquet_row_group_size" -> "1"))
          val view = ParquetReader.fromPath(dir.toString, ColumnarBatch.DefaultCapacity, 1L)
          val catalog = new Catalog
          catalog.register("t", view)
          var tree: Option[com.transformer.core.metrics.OperatorMetrics] = None
          val answer = RelEngine.answer(catalog, sql, ExecutionOptions(metricsEnabled = true), q => tree = q.metricsSnapshot.map(_.operatorTree))
          if (holds("a parquet file", answer)) modes += 1
          (tree.exists(PushdownDifferential.sum(_, "predicatePushedDownCount") > 0), tree.fold(0L)(PushdownDifferential.sum(_, "rowGroupsSkipped")))
        } finally ParquetDifferential.deleteRecursively(dir)
      }
    Report("checked", if (v == true) "p" else if (v == false) "NOT p" else "p IS NULL", modes, pushed, skipped)
  }

  private def rowsBatch(schema: Schema, rows: Seq[Array[Any]]): ColumnarBatch = {
    val b = new ColumnarBatch(schema, math.max(1, rows.length))
    rows.indices.foreach { r =>
      rows(r).indices.foreach(i => if (rows(r)(i) == null) b.column(i).setNull(r) else b.column(i).setBoxed(r, rows(r)(i)))
    }
    b.setNumRows(rows.length)
    b
  }

  // ---------------------------------------------------------------------------
  // Joins
  // ---------------------------------------------------------------------------

  /** Two relations, each with a unique `rid` last, a pivot row of each, a
    * BOOLEAN tree over their columns (the left's, then the right's), and
    * whether the ON condition carries an equality of their first keys. */
  final case class JoinCase(l: DataGen.Dataset, r: DataGen.Dataset, lKey: Int, rKey: Int, expr: Expr,
      pl: Int, pr: Int) {
    override def toString: String = s"JoinCase(\n  pivots = l row $pl, r row $pr\n  expr = $expr\n  l = $l\n  r = $r)"
  }

  def generateJoin(rng: Rng): JoinCase = {
    val env = MetaQueryGen.genEnv(rng.split())
    val r = rng.split()
    def withId(d: DataGen.Dataset): DataGen.Dataset =
      DataGen.Dataset(Schema(d.schema.fields :+ Field("rid", DataType.IntType)), d.rows.zipWithIndex.map { case (row, i) => row :+ (i: Any) })
    val (a, b) = (env.relations(0), env.relations(1))
    val (l, rr) = (withId(a.dataset), withId(b.dataset))
    val joined = Schema((l.schema.fields.init.map(f => f.copy(name = s"l.${f.name}")) ++
      rr.schema.fields.init.map(f => f.copy(name = s"r.${f.name}"))).toVector)
    val expr = ExprGen.genTyped(r, joined, DataType.BooleanType, r.between(1, 3))
    val pl = if (l.numRows == 0) -1 else r.nextInt(l.numRows)
    // The right pivot meets the left's key on most draws, so an equality of
    // the keys holds for the pair and the join is hashed on it.
    val matching = if (pl < 0) Nil else rr.rows.indices.filter { i =>
      val (x, y) = (l.rows(pl)(a.keyCols.head), rr.rows(i)(b.keyCols.head))
      x != null && y != null && Ops.eq(x, y)
    }
    val pr = if (rr.numRows == 0) -1 else if (matching.nonEmpty && r.bool(0.75)) r.oneOf(matching) else r.nextInt(rr.numRows)
    JoinCase(l, rr, a.keyCols.head, b.keyCols.head, expr, pl, pr)
  }

  def shrinkJoin(c: JoinCase): Iterator[JoinCase] =
    Shrinker.expr(c.expr).filter(_.dataType == DataType.BooleanType).map(e => c.copy(expr = e))

  /** The join kinds that keep a matched pair, as SQL writes them. */
  val Kinds: Seq[String] = Seq("INNER", "LEFT", "RIGHT", "FULL")

  /** What a join case checked: per kind and spelling, how many answers held
    * the pair. */
  final case class JoinReport(verdict: String, keyed: Boolean, checked: Map[String, Int])

  /** The pair must be in every join kind's answer, on every path
    * [[ForcedPlans]] spells; an [[AssertionError]] says where it is not. */
  def checkJoin(c: JoinCase, paths: Option[mutable.Map[String, Int]] = None): JoinReport = {
    if (c.pl < 0 || c.pr < 0) return JoinReport("no rows", keyed = false, Map.empty)
    val ln = c.l.schema.fields.init.map(f => s"l.${PlanSql.identifier(f.name)}")
    val rn = c.r.schema.fields.init.map(f => s"r.${PlanSql.identifier(f.name)}")
    val names = ln ++ rn
    val text =
      try PlanSql.expression(asBound(c.expr), names)
      catch { case _: PlanSql.UnprintablePlanException => return JoinReport("unprintable", keyed = false, Map.empty) }
    val catalog = new Catalog
    catalog.register("l", c.l.evenPartitions(2, 3))
    catalog.register("r", c.r.evenPartitions(2, 3))
    // The pair as one row of the cross join's columns: the left's, then the right's.
    val pairSchema = Schema(c.l.schema.fields ++ c.r.schema.fields)
    val pair = rowBatch(pairSchema, c.l.rows(c.pl) ++ c.r.rows(c.pr))
    val v = valueOn(text, "l, r", catalog, pair) match {
      case Left(why) => return JoinReport(why, keyed = false, Map.empty)
      case Right(x) => x
    }
    val (lk, rk) = (c.l.rows(c.pl)(c.lKey), c.r.rows(c.pr)(c.rKey))
    val keyed = lk != null && rk != null && Ops.eq(lk, rk)
    val on = ((if (keyed) Seq(s"${ln(c.lKey)} = ${rn(c.rKey)}") else Nil) :+ rectified(text, v)).mkString(" AND ")
    val (lid, rid) = (c.l.rows(c.pl).last, c.r.rows(c.pr).last)
    val checked = mutable.Map.empty[String, Int].withDefaultValue(0)
    def holds(label: String, sql: String, answer: Either[String, RelEngine.Answer]): Unit = answer match {
      case Left(_) => () // fails on another pair's data
      case Right(a) =>
        if (!a.rows.exists(x => x(0) == lid && x(1) == rid)) throw new AssertionError(
          s"[pivot-join] $label: the pivot pair (l.rid=$lid, r.rid=$rid), on which the condition is " +
            s"${RowOracle.describe(v)}, is not among the ${a.rows.length} rows of\n  $sql\n$c")
        checked(label.takeWhile(_ != ',')) += 1
    }
    val select = "SELECT l.rid AS a, r.rid AS b"
    val cross = s"$select FROM l AS l CROSS JOIN r AS r WHERE $on"
    try holds("CROSS JOIN", cross, RelEngine.answer(catalog, cross, ExecutionOptions.Default))
    catch { case e: IllegalArgumentException => return JoinReport(s"refused: ${RelEngine.rejectReason(e)}", keyed, Map.empty) }
    Kinds.foreach { kind =>
      val sql = s"$select FROM l AS l $kind JOIN r AS r ON $on"
      val built =
        try LogicalBuilder.build(sql, catalog)
        catch { case e: IllegalArgumentException => return JoinReport(s"refused: ${RelEngine.rejectReason(e)}", keyed, Map.empty) }
      holds(kind, sql, RelEngine.answer(catalog, sql, ExecutionOptions.Default))
      for ((spelling, spill) <- ForcedPlans.Strategies; swapped <- Seq(false, true)) {
        val s = ForcedPlans.Strategy(spelling, spill, swapped)
        val printed =
          try Some(PlanSql.print(ForcedPlans.respelled(built, s), catalog))
          catch { case _: PlanSql.UnprintablePlanException => None }
        printed.foreach { p =>
          paths.foreach { tally =>
            try ForcedPlans.joinPaths(catalog, p, s.options).foreach(j => tally(s"$kind ${j.path}") += 1)
            catch { case NonFatal(e) if CleanRejection.isDataError(e) => () }
          }
          holds(s"$kind, respelled as $s", p, ForcedPlans.answerAsWritten(catalog, p, s.options))
        }
      }
    }
    JoinReport("checked", keyed, checked.toMap)
  }
}

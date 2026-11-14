package com.transformer.fuzz.oracle

import com.transformer.core.{Catalog, Closing, ColumnarBatch, ExecutedQuery, ExecutionOptions}
import com.transformer.core.metrics.OperatorMetrics
import com.transformer.fuzz.{MetaQueryGen, QueryGen, Rng}
import com.transformer.sql.exec._
import com.transformer.sql.plan.{JoinKind, LogicalBuilder, LogicalOptimizer}

import scala.collection.mutable
import scala.util.control.NonFatal

/** A drained query's counters held to its rows (plans/testing/29, W6).
  *
  * The fuzzers took a query's metrics snapshot and dropped it, and an
  * operator's `rowsIn` is its `rowsOut` by construction (`MeteredIterator`
  * counts the batches it hands on, once as each), so nothing held a counter
  * to anything. Here, in every metrics mode, the snapshot of a drained query
  * is walked beside the plan it ran, and each operator's counters are held to
  * the rows:
  *
  *   - the root's `rowsOut` is the number of rows the query returned;
  *   - an operator's `rowsIn` and `rowsOut` are the rows it emitted, its
  *     batches likewise, the rows it read being its children's `rowsOut`;
  *   - a scan's `rowsOut` is the rows its view holds; a filter's at most its
  *     input's; a projection, a sort, a window and an exchange emit what they
  *     read, a sort's `inputRows` and `outputRows` and an exchange's rows
  *     routed say the same, and a UNION the rows of both sides;
  *   - an aggregate's and a DISTINCT's `groupCount` is its `rowsOut`, a
  *     global aggregate's one row; a join's `buildSideRows` is its build
  *     side's `rowsOut`, its `probeSideRows` its probe side's (at most, on the
  *     grace hash path, which leaves a bucket no build row reached unread),
  *     its `matchedRows` at most the rows it probed, no `unmatchedRows` unless
  *     an outer side keeps them, and at least a row out for each;
  *   - a LIMIT emits at most its count and the fewer of that and the rows it
  *     read, an OFFSET the rows past its count.
  *
  * Through the operators that emit what they read, the counts of the join
  * or the aggregate nearest the root are the answer's. Under a LIMIT an
  * operator's output can be read in part, so each equality below one becomes
  * at most, but the root's. Under sharding, spill and a LIMIT that stops
  * early, the same rules hold.
  */
object Counters {

  /** One operator of a drained query: its name as the snapshot gives it, its
    * counters, the operator as planned where the plan was walked beside the
    * snapshot, and its children, in the order the metrics walk lists them. */
  final case class Node(name: String, m: OperatorMetrics, op: Option[PhysicalPlan], children: Vector[Node])

  /** What a run of the counters' checks reached, for the coverage guard: the
    * operators checked by name, the scans held to their views' rows, and the
    * operators read in part under a LIMIT. */
  final class Reach {
    val checked: mutable.Map[String, Int] = mutable.Map.empty[String, Int].withDefaultValue(0)
    /** Scans held to their views' rows, read whole. */
    var scansWhole: Int = 0
    /** Operators a LIMIT read in part: fewer rows out than they would give. */
    var inPart: Int = 0
    /** Joins held to the rows of their build and probe sides. */
    var joinsHeld: Int = 0
    override def toString: String =
      s"operators ${checked.toSeq.sorted.map { case (n, k) => s"$n $k" }.mkString(", ")}; scans read whole " +
        s"$scansWhole; read in part under a LIMIT $inPart; joins held to both sides $joinsHeld"
  }

  /** `sql` run under `opts` with metrics on, step by step as
    * `SqlEngine.execute` runs a measured query, so the plan it ran is at
    * hand: its answer, or the failure on its data it stopped with, as
    * [[RelEngine.answer]] gives them, once the snapshot of its drained
    * operators is held to its rows. A refusal at bind or plan time is
    * thrown, as the `IllegalArgumentException` it is. */
  def answer(catalog: Catalog, sql: String, opts: ExecutionOptions, label: String,
      reach: Reach = new Reach): Either[String, RelEngine.Answer] = {
    val measured = opts.copy(metricsEnabled = true)
    val built = LogicalBuilder.build(sql, catalog)
    try {
      val resolved = CteResolver.resolve(built, measured)
      val (physical, root) = PhysicalPlanner.planWithMetrics(LogicalOptimizer.optimize(resolved), measured)
      PhysicalPlanner.preMaterialize(physical)
      val parts = IndexedSeq.newBuilder[Iterator[ColumnarBatch]]
      try (0 until physical.numPartitions).foreach(p => parts += physical.execute(p))
      catch { case t: Throwable => parts.result().foreach(Closing.close); throw t }
      val q = new ExecutedQuery(physical.outputSchema, parts.result())
      val rows = RelEngine.collectRows(q)
      root.foreach { r =>
        val problems = check(walk(physical, r.snapshot()), rows.size.toLong, reach)
        if (problems.nonEmpty) throw new AssertionError(
          s"[counters] $label: the counters of a drained query are not its rows:\n  " + problems.mkString("\n  ") +
            s"\n  sql = $sql\n  operators:\n${show(walk(physical, r.snapshot()), "    ")}")
      }
      Right(RelEngine.Answer(q.schema, rows))
    } catch { case NonFatal(e) if CleanRejection.isDataError(e) => Left(RelEngine.dataMessage(e)) }
  }

  /** The snapshot `m` of the plan `p` walked together: each operator under
    * its wrappers, its children as the metrics walk lists them. An operator
    * the walk does not reach into keeps no children. */
  def walk(p: PhysicalPlan, m: OperatorMetrics): Node = {
    val op = raw(p)
    val kids = childrenOf(op)
    val children =
      if (kids.length == m.children.length) kids.zip(m.children).map { case (c, cm) => walk(c, cm) }.toVector
      else m.children.map(byName).toVector
    Node(m.name, m, Some(op), children)
  }

  /** A snapshot alone, its operators known by name. */
  def byName(m: OperatorMetrics): Node = Node(m.name, m, None, m.children.map(byName))

  private def raw(p: PhysicalPlan): PhysicalPlan = p match {
    case w: PlanWrapper => raw(w.underlying)
    case other => other
  }

  /** An operator's children, in the order `PhysicalPlanner`'s metrics walk
    * lists them (`wrapChildren`). */
  private def childrenOf(op: PhysicalPlan): Seq[PhysicalPlan] = op match {
    case j: HashJoinExec => Seq(j.left, j.right)
    case u: UnionExec => Seq(u.left, u.right)
    case f: FilterExec => Seq(f.child)
    case p: ProjectExec => Seq(p.child)
    case l: LocalLimitExec => Seq(l.child)
    case l: GlobalLimitExec => Seq(l.child)
    case o: OffsetExec => Seq(o.child)
    case a: HashAggregateExec => Seq(a.child)
    case t: TopNExec => Seq(t.child)
    case s: SortExec => Seq(s.child)
    case d: DistinctExec => Seq(d.child)
    case e: ExchangeExec => Seq(e.child)
    case w: WindowExec => Seq(w.child)
    case _ => Nil
  }

  private def isLimit(n: Node): Boolean = n.name == "LocalLimitExec" || n.name == "GlobalLimitExec"

  /** Every rule the counters of `root`, a query that returned `returned`
    * rows, break, each as a line naming the operator. */
  def check(root: Node, returned: Long, reach: Reach = new Reach): Vector[String] = {
    val problems = Vector.newBuilder[String]
    if (root.m.rowsOut != returned)
      problems += s"the root ${root.name} emitted ${root.m.rowsOut} rows, but the query returned $returned"
    def visit(n: Node, whole: Boolean): Unit = {
      reach.checked(n.name) += 1
      val m = n.m
      def fail(why: String): Unit = problems += s"${n.name} #${m.id}: $why"
      def child(i: Int): OperatorMetrics = n.children(i).m
      /** `got` is `want`, or at most `want` where the output may be read in part. */
      def emits(what: String, got: Long, want: Long): Unit =
        if (whole && got != want) fail(s"$what $got, but $want")
        else if (!whole && got > want) fail(s"$what $got, more than $want")
        else if (!whole && got < want) reach.inPart += 1
      /** A count of the operator's whole output, which it records before it is
        * read: `rowsOut`, or at least `rowsOut` where it may be read in part. */
      def counts(what: String, total: Long): Unit =
        if (whole && total != m.rowsOut) fail(s"$what $total, but rowsOut ${m.rowsOut}")
        else if (!whole && total < m.rowsOut) fail(s"$what $total, fewer than rowsOut ${m.rowsOut}")
      if (m.rowsIn != m.rowsOut) fail(s"rowsIn ${m.rowsIn} is not rowsOut ${m.rowsOut}")
      if (m.batchesIn != m.batchesOut) fail(s"batchesIn ${m.batchesIn} is not batchesOut ${m.batchesOut}")
      if (m.rowsOut < 0 || m.batchesOut < 0) fail("a negative count")
      val one = n.children.length == 1
      n.name match {
        case "ScanExec" =>
          n.op.collect { case s: ScanExec => s.view.exactRowCount }.flatten.foreach { rows =>
            emits("emitted", m.rowsOut, rows)
            if (whole) reach.scansWhole += 1
          }
        case "CountStarMetadataExec" => emits("emitted", m.rowsOut, 1L)
        case "FilterExec" if one =>
          if (m.rowsOut > child(0).rowsOut) fail(s"emitted ${m.rowsOut} rows of the ${child(0).rowsOut} it read")
        case "ProjectExec" | "WindowExec" if one => emits("emitted", m.rowsOut, child(0).rowsOut)
        case "SortExec" if one =>
          emits("emitted", m.rowsOut, child(0).rowsOut)
          if (m.counter("inputRows") != child(0).rowsOut)
            fail(s"inputRows ${m.counter("inputRows")}, but its child emitted ${child(0).rowsOut}")
          if (whole && m.counter("outputRows") != m.rowsOut)
            fail(s"outputRows ${m.counter("outputRows")}, but rowsOut ${m.rowsOut}")
        case "ExchangeExec" if one =>
          val routed = m.counterNames.indices.filter(i => m.counterNames(i).startsWith("rowsRoutedShard")).map(m.counters(_)).sum
          if (routed != child(0).rowsOut) fail(s"routed $routed rows, but its child emitted ${child(0).rowsOut}")
          if (m.counter("keyNullCount") > routed) fail(s"keyNullCount ${m.counter("keyNullCount")} of $routed rows routed")
          emits("emitted", m.rowsOut, routed)
        case "UnionExec" if n.children.length == 2 => emits("emitted", m.rowsOut, child(0).rowsOut + child(1).rowsOut)
        case "DistinctExec" if one =>
          counts("groupCount", m.counter("groupCount"))
          if (m.rowsOut > child(0).rowsOut) fail(s"emitted ${m.rowsOut} rows of the ${child(0).rowsOut} it read")
          if (whole && child(0).rowsOut > 0 && m.rowsOut == 0) fail(s"emitted no row of the ${child(0).rowsOut} it read")
        case "HashAggregateExec" if one =>
          counts("groupCount", m.counter("groupCount"))
          n.op.collect { case a: HashAggregateExec => a }.foreach { a =>
            if (a.groupKeys.isEmpty) emits("a global aggregate emitted", m.rowsOut, a.numPartitions.toLong)
            else if (m.rowsOut > child(0).rowsOut) fail(s"emitted ${m.rowsOut} groups of the ${child(0).rowsOut} rows it read")
          }
        case "LocalLimitExec" if one =>
          // Each partition's count: the rows of all of them, at most.
          val most = n.op.collect { case l: LocalLimitExec => l.n * l.numPartitions }.getOrElse(Long.MaxValue)
          if (m.rowsOut > math.min(most, child(0).rowsOut))
            fail(s"emitted ${m.rowsOut} rows of the ${child(0).rowsOut} it read, past its limit of $most")
        case "GlobalLimitExec" if one =>
          n.op.collect { case l: GlobalLimitExec => l.n }.foreach(k => emits("emitted", m.rowsOut, math.min(k, child(0).rowsOut)))
        case "OffsetExec" if one =>
          n.op.collect { case o: OffsetExec => o.n }.foreach(k => emits("emitted", m.rowsOut, math.max(0L, child(0).rowsOut - k)))
        case "TopNExec" if one =>
          if (m.rowsOut > child(0).rowsOut) fail(s"emitted ${m.rowsOut} rows of the ${child(0).rowsOut} it read")
        case "HashJoinExec" if n.children.length == 2 => n.op.collect { case j: HashJoinExec => j }.foreach { j =>
          val (build, probe) = if (j.buildRight) (child(1), child(0)) else (child(0), child(1))
          val (buildRows, probeRows) = (m.counter("buildSideRows"), m.counter("probeSideRows"))
          val (matched, unmatched) = (m.counter("matchedRows"), m.counter("unmatchedRows"))
          emits("buildSideRows", buildRows, build.rowsOut)
          if (probeRows > probe.rowsOut) fail(s"probeSideRows $probeRows, more than its probe side's ${probe.rowsOut}")
          if (matched > probeRows) fail(s"matchedRows $matched of $probeRows rows probed")
          val keepsProbe = if (j.buildRight) j.kind == JoinKind.Left || j.kind == JoinKind.Full
            else j.kind == JoinKind.Right || j.kind == JoinKind.Full
          val keepsBuild = if (j.buildRight) j.kind == JoinKind.Right || j.kind == JoinKind.Full
            else j.kind == JoinKind.Left || j.kind == JoinKind.Full
          if (!keepsProbe && !keepsBuild && unmatched != 0) fail(s"unmatchedRows $unmatched in an inner join")
          if (whole && m.rowsOut < matched + unmatched)
            fail(s"emitted ${m.rowsOut} rows, fewer than its $matched matched and $unmatched unmatched")
          if (whole && keepsProbe && m.rowsOut < probeRows) fail(s"emitted ${m.rowsOut} rows, fewer than the $probeRows it keeps")
          reach.joinsHeld += 1
        }
        case _ => ()
      }
      n.children.foreach(c => visit(c, whole && !isLimit(n)))
    }
    visit(root, whole = true)
    problems.result()
  }

  /** A LIMIT of a few rows [[underALimit]] draws. */
  private val Limits: Seq[Int] = Seq(0, 1, 2, 3, 7)

  /** The counters under a LIMIT that stops early, at `seed`: a `QueryGen`
    * and a `MetaQueryGen` query, each with a LIMIT drawn around it, over
    * partitions of two-row batches, the second with empty partitions between,
    * with metrics on: held by [[answer]], tallied into `reach`, each returns
    * the fewer of its LIMIT and the query's rows. */
  def underALimit(seed: Long, reach: Reach): Unit = {
    val rng = new Rng(seed)
    val qc = QueryGen.generate(rng.split())
    val mc = MetaQueryGen.generate(rng.split())
    val k = rng.oneOf(Limits)
    val single = new Catalog
    single.register(QueryGen.ViewName, qc.dataset.evenPartitions(3, batchRows = 2))
    val metrics = ExecutionOptions(metricsEnabled = true)
    Seq((single, qc.sql, s"WITH q AS (${qc.sql}) SELECT * FROM q LIMIT $k"),
      (mc.env.catalog(_.withEmptyPartitions(5, batchRows = 2)), mc.bodySql, s"${mc.query.tlpBase} LIMIT $k")).foreach {
      case (catalog, whole, limited) =>
        def run(sql: String, label: String) =
          try answer(catalog, sql, metrics, label, reach)
          catch { case _: IllegalArgumentException => Left("refused") }
        (run(whole, "the query"), run(limited, s"the query under LIMIT $k")) match {
          case (Right(a), Right(b)) if b.rows.length != math.min(k, a.rows.length) => throw new AssertionError(
            s"[counters] `$limited` returned ${b.rows.length} rows, where the query returns ${a.rows.length}")
          case _ => () // refused or failing on its data: the limit may stop before the failing row
        }
    }
  }

  /** `n` as an indented tree of names and counts. */
  def show(n: Node, indent: String): String = {
    val counters = n.m.counterNames.indices.filter(i => n.m.counters(i) != 0)
      .map(i => s", ${n.m.counterNames(i)} ${n.m.counters(i)}").mkString
    val line = s"$indent${n.name} #${n.m.id}: rowsOut ${n.m.rowsOut}, batches ${n.m.batchesOut}$counters"
    (line +: n.children.map(show(_, indent + "  "))).mkString("\n")
  }
}

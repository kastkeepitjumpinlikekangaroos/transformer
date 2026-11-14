package com.transformer.tools.checks

import com.transformer.core.{Catalog, Closing, ExecutionOptions}
import com.transformer.fuzz.{MetaQueryGen, Rng}
import com.transformer.slt.{Dialect, Ledger, Runner}
import com.transformer.sql.exec.{CteResolver, PhysicalPlanner}
import com.transformer.sql.plan._

import java.nio.file.{Path, Paths}
import scala.util.control.NonFatal

/** Each plan node's cardinality estimate beside the rows it produced
  * (plans/testing/29, W7): a report, not a gate.
  *
  * {{{
  *   bazel run //tools/checks:estimates -- [seeds]
  * }}}
  *
  * The estimate (`LogicalPlanCardinality.estimate`) decides the shard and
  * broadcast gates, the join order and the nested-loop guard's refusals, and
  * nothing compared it with the rows that came: `LogicalPlanCardinalityTest`
  * holds constants and CERT monotonicity. Here every node of the optimized
  * plan of each query of the TPC-H script (`src/test/slt/tpch`) and of
  * `MetaQueryGen`'s queries over `seeds` seeds (300 by default) is run alone,
  * its rows counted, beside its estimate; the report prints how far apart
  * they are by kind of node, and the nodes furthest apart. Nothing fails on
  * a ratio. */
object Estimates {

  /** One plan node: where it came from, what it is, its estimate and the
    * rows it gave. */
  final case class Node(source: String, kind: String, detail: String, estimate: Option[Long], rows: Long) {
    /** How far apart the estimate and the rows are, a factor of one or more
      * (one added to each, so that no row and an estimate of none are one). */
    def ratio: Option[Double] =
      estimate.map(e => math.max(e + 1.0, rows + 1.0) / math.min(e + 1.0, rows + 1.0))
  }

  def main(args: Array[String]): Unit = {
    val root = Option(System.getenv("BUILD_WORKSPACE_DIRECTORY")).map(Paths.get(_)).getOrElse(Paths.get("."))
    val seeds = args.headOption.map(_.toInt).getOrElse(300)
    val nodes = tpch(root) ++ generated(seeds)
    report(nodes).foreach(println)
  }

  /** The nodes of every query of the TPC-H script. */
  def tpch(root: Path): Vector[Node] = {
    val name = "tpch/tpch.test"
    val out = Vector.newBuilder[Node]
    new Runner(Dialect.forPath(name), Ledger.load(root.resolve(Ledger.DefaultPath)))
      .eachQuery(name, root.resolve("src/test/slt").resolve(name)) { (line, sql, catalog) =>
        out ++= nodes(s"$name:$line", sql, catalog)
      }
    out.result()
  }

  /** The nodes of `MetaQueryGen`'s queries over `seeds` seeds. */
  def generated(seeds: Int): Vector[Node] =
    (0 until seeds).toVector.flatMap { s =>
      val mc = MetaQueryGen.generate(new Rng(s.toLong))
      nodes(s"MetaQueryGen seed $s", mc.bodySql, mc.env.catalog())
    }

  /** Every node of `sql`'s optimized plan, run alone: its estimate and its
    * rows. A query that does not bind, and a node that fails on its data,
    * give nothing. */
  def nodes(source: String, sql: String, catalog: Catalog): Vector[Node] = {
    val opts = ExecutionOptions.Default
    val plan =
      try LogicalOptimizer.optimize(CteResolver.resolve(LogicalBuilder.build(sql, catalog), opts))
      catch { case NonFatal(_) => return Vector.empty }
    def all(p: LogicalPlan): Vector[LogicalPlan] = p +: p.children.toVector.flatMap(all)
    all(plan).flatMap { node =>
      try {
        val physical = PhysicalPlanner.plan(node, opts)
        PhysicalPlanner.preMaterialize(physical)
        var rows = 0L
        (0 until physical.numPartitions).foreach { p =>
          val it = physical.execute(p)
          try while (it.hasNext) rows += it.next().numRows finally Closing.close(it)
        }
        Some(Node(source, node.getClass.getSimpleName, detail(node), LogicalPlanCardinality.estimate(node), rows))
      } catch { case NonFatal(_) => None }
    }
  }

  private def detail(p: LogicalPlan): String = p match {
    case s: LogicalScan => s.viewName
    case j: LogicalJoin => j.kind.toString
    case _ => ""
  }

  /** The report's lines: how many nodes, how far apart by kind of node, and
    * the nodes furthest apart. */
  def report(nodes: Vector[Node], top: Int = 25): Vector[String] = {
    val rated = nodes.flatMap(n => n.ratio.map(n -> _))
    def share(xs: Vector[Double], within: Double): String =
      if (xs.isEmpty) "-" else f"${100.0 * xs.count(_ <= within) / xs.length}%.0f%%"
    def median(xs: Vector[Double]): String = if (xs.isEmpty) "-" else f"${xs.sorted.apply(xs.length / 2)}%.1f"
    val byKind = rated.groupBy(_._1.kind).toVector.sortBy(_._1).map { case (kind, ns) =>
      val rs = ns.map(_._2)
      f"  $kind%-20s ${ns.length}%6d nodes, median ${median(rs)}%7s, within 2x ${share(rs, 2.0)}%5s, within 10x " +
        f"${share(rs, 10.0)}%5s, largest ${rs.max}%.1f"
    }
    val worst = rated.sortBy(-_._2).take(top).map { case (n, r) =>
      f"  $r%10.1f  estimate ${n.estimate.get}%10d  rows ${n.rows}%8d  ${n.kind}${if (n.detail.isEmpty) "" else s"(${n.detail})"}  ${n.source}"
    }
    Vector(s"[estimates] ${nodes.length} plan nodes, ${rated.length} with an estimate, " +
      s"from ${nodes.map(_.source).distinct.length} queries", "By kind of node:") ++ byKind ++
      Vector(s"The $top nodes whose estimate is furthest from their rows:") ++ worst
  }
}

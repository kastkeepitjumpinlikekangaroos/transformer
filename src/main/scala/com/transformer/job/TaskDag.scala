package com.transformer.job

import com.transformer.sql.parse.{NestingLimitException, SqlParser}
import com.transformer.temporal.{TemplateRenderer, TemporalVariables}

import net.sf.jsqlparser.expression.{AnalyticExpression, Expression, ExpressionVisitor}
import net.sf.jsqlparser.statement.{ParenthesedStatement, StatementVisitor}
import net.sf.jsqlparser.statement.select.{ParenthesedSelect, Select, SetOperationList, WithItem}
import net.sf.jsqlparser.util.TablesNamesFinder

import java.util.Locale

import scala.collection.mutable
import scala.jdk.CollectionConverters._

/** A single node in the SQLTask dependency graph.
  *
  * `deps` is the set of declared-indices of upstream tasks this task reads from (i.e.,
  * other tasks whose `viewName` is referenced in this task's main SQL or any of its
  * validation SQLs). References to *input* views are NOT counted here — they're
  * tracked separately in `inputDeps`.
  *
  * `inputDeps` is the set of lowercased *input* viewNames the task reads from (main
  * SQL + any validation SQL). The unified scheduler gates task eligibility on these:
  * a task runs only once every input it reads has finished loading. Input loads run
  * concurrently with tasks rather than as a pre-task barrier (see
  * `DataJob.runUnifiedDag`), and UIs use these to draw input → task edges without
  * re-parsing the SQL.
  *
  * `mainDeps` and `mainInputDeps` are the parts of `deps` and `inputDeps` the
  * main SQL reads: what the task's rows are made from, which the run records
  * as its lineage. A view only a validation reads is waited for, but the rows
  * do not come from it.
  *
  * Public so external surfaces (e.g. the GUI module) can render the DAG without
  * having to re-implement the analyzer.
  */
final case class TaskDagNode(
    index: Int,
    task: SQLTask,
    renderedMainSql: String,
    renderedValidationSqls: Seq[String],
    deps: Set[Int],
    inputDeps: Set[String] = Set.empty,
    mainDeps: Set[Int] = Set.empty,
    mainInputDeps: Set[String] = Set.empty
)

/** A fully-validated DAG of [[SQLTask]]s ready to be executed by the scheduler.
  *
  * Public for the same reason as [[TaskDagNode]] — see scaladoc there.
  */
final case class TaskDag(
    nodes: Vector[TaskDagNode],
    dependents: Vector[Set[Int]]
)

object TaskDag {

  /** Build a DAG over `tasks`, validating uniqueness/references/cycles upfront.
    *
    * @param tasks          the job's SQLTasks, in declared order
    * @param inputViewNames lowercased viewNames of the job's inputs, used to classify
    *                       table references as input-reads vs task-reads (and to reject
    *                       references to views that are neither)
    * @param vars           temporal variables; SQL is rendered against these so that
    *                       template-injected table names (e.g. `FROM events_{{ today }}`)
    *                       resolve correctly
    *
    * Throws [[IllegalArgumentException]] on any violation. The runner only ever sees a
    * fully-consistent DAG.
    */
  def build(
      tasks: Seq[SQLTask],
      inputViewNames: Set[String],
      vars: TemporalVariables
  ): TaskDag = {
    if (tasks.isEmpty) return TaskDag(Vector.empty, Vector.empty)

    val viewNameToTaskIdx = mutable.LinkedHashMap.empty[String, Int]
    var idx = 0
    while (idx < tasks.size) {
      val t = tasks(idx)
      t.viewName.foreach { vn =>
        val key = vn.toLowerCase(Locale.ROOT)
        if (inputViewNames.contains(key)) {
          throw new IllegalArgumentException(
            s"Task '${t.displayName}' viewName '$vn' collides with an input view of the same name"
          )
        }
        viewNameToTaskIdx.get(key) match {
          case Some(prev) =>
            throw new IllegalArgumentException(
              s"Duplicate task viewName '$vn': index $prev ('${tasks(prev).displayName}') and index $idx ('${t.displayName}')"
            )
          case None => viewNameToTaskIdx(key) = idx
        }
      }
      idx += 1
    }

    val renderedMains = tasks.map(t => TemplateRenderer.render(t.loadSql(), vars))
    val renderedValidations = tasks.map(t =>
      t.validations.map(v => TemplateRenderer.render(v.loadSql(), vars))
    )

    val mainRefs: IndexedSeq[Set[String]] = tasks.indices.map(i => viewsRead(renderedMains(i)))
    val validationRefs: IndexedSeq[Set[String]] =
      tasks.indices.map(i => renderedValidations(i).iterator.flatMap(viewsRead).toSet)

    tasks.indices.foreach { i =>
      val selfView = tasks(i).viewName.map(_.toLowerCase(Locale.ROOT))
      // Self-reference in main SQL is impossible: the task can't read its own output
      // before it has been written. (Self-reference in a validation IS expected — the
      // validation queries the just-materialized view by name.)
      selfView.foreach { sv =>
        if (mainRefs(i).contains(sv)) {
          throw new IllegalArgumentException(
            s"Task '${tasks(i).displayName}' main SQL references its own viewName '$sv' (self-cycle)"
          )
        }
      }
      val allRefs = mainRefs(i) ++ validationRefs(i)
      allRefs.foreach { ref =>
        val known = inputViewNames.contains(ref) || viewNameToTaskIdx.contains(ref)
        if (!known) {
          throw new IllegalArgumentException(
            s"Task '${tasks(i).displayName}' references unknown view '$ref'. " +
              s"Known inputs: [${inputViewNames.toSeq.sorted.mkString(", ")}]; " +
              s"task views: [${viewNameToTaskIdx.keys.toSeq.sorted.mkString(", ")}]"
          )
        }
      }
    }

    val pathToTaskIdx = mutable.LinkedHashMap.empty[String, Int]
    tasks.iterator.zipWithIndex.foreach { case (t, i) =>
      t.outputFile.foreach { ofp =>
        val rendered = TemplateRenderer.render(ofp.path, vars)
        pathToTaskIdx.get(rendered) match {
          case Some(prev) =>
            throw new IllegalArgumentException(
              s"Tasks at index $prev ('${tasks(prev).displayName}') and index $i " +
                s"('${t.displayName}') both write to '$rendered'"
            )
          case None => pathToTaskIdx(rendered) = i
        }
      }
    }

    val deps: IndexedSeq[Set[Int]] = tasks.indices.map { i =>
      val refs = mainRefs(i) ++ validationRefs(i)
      refs.iterator.flatMap(viewNameToTaskIdx.get).filter(_ != i).toSet
    }
    val inputDeps: IndexedSeq[Set[String]] = tasks.indices.map { i =>
      val refs = mainRefs(i) ++ validationRefs(i)
      refs.iterator.filter(inputViewNames.contains).toSet
    }
    val mainDeps: IndexedSeq[Set[Int]] =
      tasks.indices.map(i => mainRefs(i).iterator.flatMap(viewNameToTaskIdx.get).filter(_ != i).toSet)
    val mainInputDeps: IndexedSeq[Set[String]] = tasks.indices.map(i => mainRefs(i).filter(inputViewNames.contains))

    val inDeg = Array.tabulate(tasks.size)(i => deps(i).size)
    val dependentsAdj: IndexedSeq[mutable.Set[Int]] =
      tasks.indices.map(_ => mutable.Set.empty[Int])
    tasks.indices.foreach { i =>
      deps(i).foreach(d => dependentsAdj(d) += i)
    }
    val queue = mutable.Queue.empty[Int]
    tasks.indices.foreach(i => if (inDeg(i) == 0) queue.enqueue(i))
    var peeled = 0
    while (queue.nonEmpty) {
      val i = queue.dequeue()
      peeled += 1
      dependentsAdj(i).foreach { j =>
        inDeg(j) -= 1
        if (inDeg(j) == 0) queue.enqueue(j)
      }
    }
    if (peeled < tasks.size) {
      val remaining = tasks.indices.filter(i => inDeg(i) > 0).toSet
      val cycle = findCycle(remaining, deps)
      val pretty = cycle.map(i => s"$i:${tasks(i).displayName}").mkString(" -> ")
      throw new IllegalArgumentException(s"Cycle detected in SQLTask DAG: $pretty")
    }

    val nodes = tasks.indices.map { i =>
      TaskDagNode(
        index = i,
        task = tasks(i),
        renderedMainSql = renderedMains(i),
        renderedValidationSqls = renderedValidations(i),
        deps = deps(i),
        inputDeps = inputDeps(i),
        mainDeps = mainDeps(i),
        mainInputDeps = mainInputDeps(i)
      )
    }.toVector

    TaskDag(nodes = nodes, dependents = dependentsAdj.map(_.toSet).toVector)
  }

  /** The views `sql` reads, named as the binder resolves them: without
    * quotes, in lower case, leaving out the CTEs it defines; an EXPLAIN's
    * are its query's. A qualified name
    * stays whole (`other.t`). A statement too deep to read is refused when
    * it runs, which fails its task and skips its dependents; here it reads
    * no views, so the rest of the job still runs. Text that does not parse
    * throws, naming why. */
  def viewsRead(sql: String): Set[String] = {
    // An EXPLAIN reads what its query does, without reading any rows of it.
    val query = SqlParser.explained(sql).fold(sql)(_.query)
    val stmt =
      try SqlParser.parse(query)
      catch { case _: NestingLimitException => return Set.empty }
    val ctes = stmt match {
      case s: Select => cteNames(s)
      case _ => Set.empty[String]
    }
    new TableNames().getTables(stmt).asScala.iterator
      .map(name => SqlParser.unquote(name).toLowerCase(Locale.ROOT)).filterNot(ctes).toSet
  }

  /** The statement a CTE names: a query, or one that changes a table. */
  private def statementOf(item: WithItem[_]): ParenthesedStatement =
    item.getParenthesedStatement.asInstanceOf[ParenthesedStatement]

  /** [[TablesNamesFinder]], reading a window's frame as it is written, and a
    * CTE that changes a table. The finder reads every frame as BETWEEN ...
    * AND ..., and threw a NullPointerException on one written as its start
    * alone (`ROWS 1 PRECEDING`), which failed the job naming no task, and a
    * view in `transformer query` or a query in the viewer reading one; and it
    * reads every CTE's statement as a query, and threw a ClassCastException
    * on `WITH c AS (INSERT ...)`, which the binder refuses by name. */
  private final class TableNames extends TablesNamesFinder[Void] {
    private def asExpressionVisitor: ExpressionVisitor[Void] = this
    private def asStatementVisitor: StatementVisitor[Void] = this

    override def visit[S](item: WithItem[_], context: S): Void =
      statementOf(item).accept(asStatementVisitor, context)

    override def visit[S](window: AnalyticExpression, context: S): Void = {
      def visitAll(expressions: Iterable[Expression]): Unit =
        expressions.foreach(e => if (e != null) e.accept(asExpressionVisitor, context))
      visitAll(Seq(window.getExpression, window.getDefaultValue, window.getOffset, window.getFilterExpression))
      Option(window.getKeep).foreach(_.accept(asExpressionVisitor, context))
      Option(window.getPartitionExpressionList).foreach(list =>
        visitAll(list.asScala.map(_.asInstanceOf[Expression])))
      Option(window.getOrderByElements).foreach(list => visitAll(list.asScala.map(_.getExpression)))
      Option(window.getWindowElement).foreach { frame =>
        val offsets = Option(frame.getRange).toSeq.flatMap(r => Seq(r.getStart, r.getEnd)) ++ Option(frame.getOffset)
        visitAll(offsets.flatMap(o => Option(o)).map(_.getExpression))
      }
      null
    }
  }

  /** The names every WITH in `select` defines, nested ones included, as the
    * binder resolves them: without quotes, in lower case. `TablesNamesFinder`
    * leaves out of the tables only a reference spelled as its CTE's name is,
    * so `WITH Q AS (...) SELECT * FROM q` and `WITH "q" AS ...` named `q` as
    * a table, which the job then refused as an unknown view. */
  private def cteNames(select: Select): Set[String] = {
    val own = Option(select.getWithItemsList).map(_.asScala.toSeq).getOrElse(Nil).flatMap { item =>
      // A CTE that changes a table holds no query, and `getSelect` throws
      // ClassCastException on it; the binder refuses it.
      val inner = statementOf(item) match {
        case query: ParenthesedSelect => cteNames(query)
        case _ => Set.empty[String]
      }
      inner + SqlParser.unquote(item.getAlias.getName).toLowerCase(Locale.ROOT)
    }
    val inner = select match {
      case s: SetOperationList => s.getSelects.asScala.flatMap(cteNames)
      case p: ParenthesedSelect => cteNames(p.getSelect)
      case _ => Nil
    }
    own.toSet ++ inner
  }

  private def findCycle(remaining: Set[Int], deps: IndexedSeq[Set[Int]]): Seq[Int] = {
    val color = mutable.Map.empty[Int, Int] // 0=white, 1=gray, 2=black
    val parent = mutable.Map.empty[Int, Int]
    var cycleStart = -1
    var cycleEnd = -1
    def dfs(u: Int): Boolean = {
      color(u) = 1
      val it = deps(u).iterator
      while (it.hasNext) {
        val v = it.next()
        if (remaining.contains(v)) color.getOrElse(v, 0) match {
          case 0 =>
            parent(v) = u
            if (dfs(v)) return true
          case 1 =>
            cycleStart = v
            cycleEnd = u
            return true
          case _ =>
        }
      }
      color(u) = 2
      false
    }
    val start = remaining.min
    val _ = dfs(start)
    if (cycleStart < 0) Seq.empty
    else {
      val path = mutable.ArrayBuffer[Int]()
      var cur = cycleEnd
      path += cur
      while (cur != cycleStart) {
        cur = parent(cur)
        path += cur
      }
      (path.reverse :+ cycleStart).toSeq
    }
  }
}

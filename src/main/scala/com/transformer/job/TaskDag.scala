package com.transformer.job

import com.transformer.sql.parse.{NestingLimitException, SqlParser}
import com.transformer.temporal.{TemplateRenderer, TemporalVariables}

import net.sf.jsqlparser.expression.{AnalyticExpression, Expression, ExpressionVisitor}
import net.sf.jsqlparser.schema.Table
import net.sf.jsqlparser.statement.{ParenthesedStatement, StatementVisitor}
import net.sf.jsqlparser.statement.select.{
  FromItemVisitor, ParenthesedSelect, PlainSelect, Select, SelectItemVisitor, SelectVisitor, SetOperationList, WithItem
}
import net.sf.jsqlparser.util.TablesNamesFinder

import java.util.Locale

import scala.collection.mutable
import scala.jdk.CollectionConverters._
import scala.util.control.NonFatal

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

    // Each task's SQL read, rendered and parsed, its main SQL's and each
    // validation's. One that cannot be is kept with its task and where it
    // is, so the job's refusal names every such task, where a parse error
    // failed the job in the parser's words alone, naming no task
    // (plans/testing/30, decision 3).
    val unreadable = mutable.ArrayBuffer.empty[(Int, String)]
    def read(i: Int, what: String, file: Option[String])(load: => String): (String, Set[String]) =
      try {
        val rendered = TemplateRenderer.render(load, vars)
        rendered -> viewsRead(rendered)
      } catch {
        case NonFatal(e) =>
          val message = e match {
            case missing: java.nio.file.NoSuchFileException => s"no file is at ${missing.getFile}"
            case _ => oneLine(Option(e.getMessage).getOrElse(e.toString))
          }
          val where = file.filterNot(message.contains).fold(what)(f => s"$what, $f")
          unreadable += i -> s"task '${nameOf(tasks, i)}' ($where): $message"
          ("", Set.empty)
      }
    val mains = tasks.indices.map(i => read(i, "its main SQL", tasks(i).sqlFile)(tasks(i).loadSql()))
    val validations = tasks.indices.map(i => tasks(i).validations.map(v =>
      read(i, s"validation '${v.name}'", v.sqlFile)(v.loadSql())))
    if (unreadable.nonEmpty) {
      val n = unreadable.map(_._1).distinct.size
      throw new IllegalArgumentException(
        s"The job did not start: the SQL of ${if (n == 1) "1 task" else s"$n tasks"} cannot be read:\n" +
          unreadable.map("  " + _._2).mkString("\n"))
    }
    val renderedMains = mains.map(_._1)
    val renderedValidations = validations.map(_.map(_._1))

    val mainRefs: IndexedSeq[Set[String]] = mains.map(_._2)
    val validationRefs: IndexedSeq[Set[String]] = validations.map(_.iterator.flatMap(_._2).toSet)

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

    // Two tasks collide when one writes where the other does, or inside it,
    // by the place each writes rather than its text: `a` with `partitionBy:
    // "../b"` wrote into `b`'s directory, and the run's records of the two
    // overwrote each other (plans/testing/30, finding 4).
    val places: IndexedSeq[Option[(String, Vector[String])]] = tasks.map(_.outputFile.flatMap { ofp =>
      val rendered = TemplateRenderer.render(ofp.path, vars)
      OutputPlace.of(rendered).map(rendered -> _)
    }).toIndexedSeq
    for (j <- tasks.indices; (rj, pj) <- places(j); i <- 0 until j; (ri, pi) <- places(i)) {
      def task(k: Int) = s"index $k ('${tasks(k).displayName}')"
      if (pi == pj)
        throw new IllegalArgumentException(
          s"Tasks at ${task(i)} and ${task(j)} both write to '$ri'" +
            (if (ri == rj) "" else s" ('$rj' is the same directory)"))
      val (outer, inner) = if (pj.startsWith(pi)) (i, j) else (j, i)
      if (pi.startsWith(pj) || pj.startsWith(pi))
        throw new IllegalArgumentException(
          s"Task at ${task(inner)} writes to '${if (inner == i) ri else rj}', inside the directory the task at " +
            s"${task(outer)} writes to, '${if (outer == i) ri else rj}': give each task a directory of its own")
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

  /** Task `i`'s name, or its place when even its name cannot be read (a
    * task with neither a name nor a view name is named by its SQL). */
  private def nameOf(tasks: Seq[SQLTask], i: Int): String =
    try tasks(i).displayName catch { case NonFatal(_) => s"at index $i" }

  /** `message` on one line: the parser's position joined to what it found,
    * and the tokens it expected left out, which ran to forty lines. */
  private def oneLine(message: String): String =
    message.split("\n\\s*\n\\s*Was expecting", 2)(0).replaceAll("\\s*\n\\s*", " ").trim

  /** The views `sql` reads, named as the binder resolves them: without
    * quotes, in lower case; an EXPLAIN's are its query's. A name a WITH
    * defines is the CTE's where SQL scopes it, as the binder does
    * ([[ScopedTableNames]]), so `WITH stg AS (SELECT ... FROM stg) SELECT *
    * FROM stg` reads the view `stg`. A qualified name stays whole
    * (`other.t`). A statement too deep to read is refused when it runs,
    * which fails its task and skips its dependents; here it reads no views,
    * so the rest of the job still runs. Text that does not parse throws,
    * naming why. */
  def viewsRead(sql: String): Set[String] = {
    // An EXPLAIN reads what its query does, without reading any rows of it.
    val query = SqlParser.explained(sql).fold(sql)(_.query)
    val stmt =
      try SqlParser.parse(query)
      catch { case _: NestingLimitException => return Set.empty }
    val finder = new ScopedTableNames
    val _ = finder.getTables(stmt)
    finder.read.toSet
  }

  /** The names the WITH that `sql` starts with defines, as the binder
    * resolves them; none when it starts with none. Text that does not parse
    * throws, naming why. */
  def ctesDefined(sql: String): Set[String] = SqlParser.parse(sql) match {
    case select: Select =>
      Option(select.getWithItemsList).fold(Set.empty[String])(_.asScala.iterator
        .map(item => resolvedName(item.getAlias.getName)).toSet)
    case _ => Set.empty
  }

  /** The statement a CTE names: a query, or one that changes a table. */
  private def statementOf(item: WithItem[_]): ParenthesedStatement =
    item.getParenthesedStatement.asInstanceOf[ParenthesedStatement]

  /** The name a table or a CTE written as `written` names, as the binder
    * resolves it: without quotes, in lower case. */
  private def resolvedName(written: String): String = SqlParser.unquote(written).toLowerCase(Locale.ROOT)

  /** [[TablesNamesFinder]]'s walk, which reaches a table wherever SQL names
    * one (FROM, a join, a subquery in any expression), with the names a WITH
    * defines in scope where SQL puts them, as the binder resolves them
    * (`LogicalBuilder.buildAnySelect`): a CTE's name is the CTE in the
    * definitions after it in its WITH and in the query the WITH belongs to,
    * and nowhere else. In its own body, and in the definitions before it,
    * the name is the view of that name: `WITH stg AS (SELECT ... FROM stg)`
    * reads the view `stg`. The finder alone takes a name for a CTE
    * everywhere once it has met the definition, its own body included, so a
    * task whose CTE had the name of the table it read lost the dependency and
    * ran before the table had rows, failing with "View 'stg' is not
    * registered". A WITH RECURSIVE definition has its name in scope in its
    * own body too, as SQL has it, so the binder's refusal of it is the
    * task's error rather than an unknown view. */
  private final class ScopedTableNames extends TablesNamesFinder[Void] {
    /** The views read, in the order met. */
    val read: mutable.LinkedHashSet[String] = mutable.LinkedHashSet.empty
    /** The CTE names in scope where the walk is. */
    private var ctes = Set.empty[String]

    private def asSelectVisitor: SelectVisitor[Void] = this
    private def asFromItemVisitor: FromItemVisitor[Void] = this
    private def asExpressionVisitor: ExpressionVisitor[Void] = this
    private def asSelectItemVisitor: SelectItemVisitor[Void] = this
    private def asStatementVisitor: StatementVisitor[Void] = this

    /** `withItems` in order, each in the scope of the ones before it, then
      * `body`, with all of them in scope; the scope is as it was after. */
    private def scoped(withItems: java.util.List[WithItem[_]])(body: => Unit): Unit = {
      val outer = ctes
      try {
        if (withItems != null) withItems.forEach { item =>
          val name = resolvedName(item.getAlias.getName)
          if (item.isRecursive) ctes += name
          // A query, or a statement that changes a table, which the binder
          // refuses; `getSelect` throws ClassCastException on the latter.
          statementOf(item).accept(asStatementVisitor, null)
          ctes += name
        }
        body
      } finally ctes = outer
    }

    // A CTE the finder meets in a statement that is no query, which the
    // binder refuses: what it names, and no `getSelect` (see `scoped`).
    override def visit[S](item: WithItem[_], context: S): Void = statementOf(item).accept(asStatementVisitor, context)

    // A query met as a statement or as an expression: the finder's own case
    // walks its WITH, and then the query, whose case walks it again; the
    // query's case below does it once, scoped.
    override def visit[S](select: Select, context: S): Void = select.accept(asSelectVisitor, context)

    override def visit[S](select: PlainSelect, context: S): Void = {
      scoped(select.getWithItemsList) {
        Option(select.getSelectItems).foreach(_.forEach(item => item.accept(asSelectItemVisitor, context)))
        Option(select.getFromItem).foreach(_.accept(asFromItemVisitor, context))
        Option(select.getJoins).foreach(_.forEach { join =>
          join.getRightItem.accept(asFromItemVisitor, context)
          Option(join.getOnExpressions).foreach(_.forEach(on => on.accept(asExpressionVisitor, context)))
        })
        Option(select.getWhere).foreach(_.accept(asExpressionVisitor, context))
        Option(select.getHaving).foreach(_.accept(asExpressionVisitor, context))
      }
      null
    }

    override def visit[S](list: SetOperationList, context: S): Void = {
      scoped(list.getWithItemsList)(list.getSelects.forEach(arm => arm.accept(asSelectVisitor, context)))
      null
    }

    override def visit[S](parenthesized: ParenthesedSelect, context: S): Void = {
      scoped(parenthesized.getWithItemsList)(parenthesized.getSelect.accept(asSelectVisitor, context))
      null
    }

    override def visit[S](table: Table, context: S): Void = {
      val name = resolvedName(extractTableName(table))
      if (!ctes(name)) read += name
      null
    }

    // The finder reads a window's frame as BETWEEN ... AND ..., and threw a
    // NullPointerException on one written as its start alone (`ROWS 1
    // PRECEDING`), which failed the job naming no task.
    override def visit[S](window: AnalyticExpression, context: S): Void = {
      def visitAll(expressions: Iterable[Expression]): Unit =
        expressions.foreach(e => if (e != null) e.accept(asExpressionVisitor, context))
      visitAll(Seq(window.getExpression, window.getDefaultValue, window.getOffset, window.getFilterExpression))
      Option(window.getKeep).foreach(_.accept(asExpressionVisitor, context))
      Option(window.getPartitionExpressionList).foreach(list => visitAll(list.asScala.map(_.asInstanceOf[Expression])))
      Option(window.getOrderByElements).foreach(list => visitAll(list.asScala.map(_.getExpression)))
      Option(window.getWindowElement).foreach { frame =>
        val offsets = Option(frame.getRange).toSeq.flatMap(r => Seq(r.getStart, r.getEnd)) ++ Option(frame.getOffset)
        visitAll(offsets.flatMap(o => Option(o)).map(_.getExpression))
      }
      null
    }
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

package com.transformer.job

import com.transformer.temporal.TemporalVariables
import org.junit.Assert._
import org.junit.Test

import java.time.Instant

class TaskDagTest {

  private val vars = TemporalVariables(Instant.parse("2026-01-01T00:00:00Z"))

  private def task(
      sql: String,
      viewName: String,
      validations: Seq[Validation] = Nil,
      name: String = null,
      outputPath: String = null
  ): SQLTask = SQLTask(
    sqlString = Some(sql),
    viewName = Option(viewName),
    validations = validations,
    name = Option(name),
    outputFile = Option(outputPath).map(p => OutputFilePath(p))
  )

  private def assertIae(body: => Any): String = {
    try {
      body
      throw new AssertionError("Expected IllegalArgumentException; call succeeded")
    } catch {
      case e: IllegalArgumentException => e.getMessage
    }
  }

  @Test def tablesNamesFinderSmokeTest(): Unit = {
    val t = task(
      "SELECT a.x FROM Events a JOIN USERS u ON a.uid = u.id",
      viewName = "result"
    )
    val dag = TaskDag.build(Seq(t), Set("events", "users"), vars)
    assertEquals(Set.empty[Int], dag.nodes(0).deps)
  }

  /** A view only a validation reads is a dependency (the validation waits for
    * it) but not where the task's rows come from: `mainDeps` and
    * `mainInputDeps` hold what the main SQL reads, the lineage a run records. */
  @Test def mainDepsLeaveOutWhatOnlyValidationsRead(): Unit = {
    val a = task("SELECT * FROM events", viewName = "a")
    val b = task("SELECT * FROM a", viewName = "b",
      validations = Seq(Validation("v", sqlString = Some("SELECT * FROM users u JOIN c ON u.id = c.id"))))
    val c = task("SELECT * FROM events", viewName = "c")
    val dag = TaskDag.build(Seq(a, b, c), Set("events", "users"), vars)
    val nb = dag.nodes(1)
    assertEquals((Set(0, 2), Set("users")), (nb.deps, nb.inputDeps))
    assertEquals((Set(0), Set.empty[String]), (nb.mainDeps, nb.mainInputDeps))
    assertEquals((Set.empty[Int], Set("events")), (dag.nodes(0).mainDeps, dag.nodes(0).mainInputDeps))
  }

  /** A job whose SQL does not parse does not start, and the refusal names
    * every such task, its file, and the line and column in that file, a
    * validation's too: it was the parser's message alone, naming no task, and
    * its line left out the file's leading blank lines (plans/testing/30,
    * finding 3, decision 3). */
  @Test def everyTaskWhoseSqlDoesNotParseIsNamedWithItsFileAndPlace(): Unit = {
    val dir = java.nio.file.Files.createTempDirectory("dag-unparsed-")
    def file(name: String, text: String): String =
      java.nio.file.Files.writeString(dir.resolve(name), text).toString
    val a = SQLTask(sqlFile = Some(file("a.sql", "SELECT k FROM events")), viewName = Some("a"))
    val b = SQLTask(sqlFile = Some(file("b.sql", "\n\n-- the second table\nSELEC k FROM a")), viewName = Some("b"))
    val c = SQLTask(sqlFile = Some(file("c.sql", "SELECT k FROM a")), viewName = Some("c"),
      validations = Seq(Validation("v", sqlFile = Some(file("v.sql", "SELECT k FROM c WHERE")))))
    val msg = assertIae(TaskDag.build(Seq(a, b, c), Set("events"), vars))
    val lines = msg.split("\n").toSeq
    assertEquals(msg, "The job did not start: the SQL of 2 tasks cannot be read:", lines.head)
    assertEquals(msg, 3, lines.size)
    assertTrue(msg, lines(1).startsWith(s"  task 'b' (its main SQL, ${dir.resolve("b.sql")}): SQL parse error: "))
    assertTrue(msg, lines(1).contains("\"SELEC\""))
    assertTrue(msg, lines(1).endsWith("at line 4, column 1."))
    assertTrue(msg, lines(2).startsWith(s"  task 'c' (validation 'v', ${dir.resolve("v.sql")}): SQL parse error: "))
    assertTrue(msg, lines(2).endsWith("at line 1, column 17."))
  }

  /** A task whose SQL file cannot be read, or whose template does not render,
    * is named the same way, beside one whose SQL does not parse. */
  @Test def aTaskWhoseSqlFileCannotBeReadIsNamedBesideTheOthers(): Unit = {
    val dir = java.nio.file.Files.createTempDirectory("dag-unread-")
    val missing = dir.resolve("missing.sql").toString
    val tasks = Seq(
      SQLTask(sqlFile = Some(missing), viewName = Some("a")),
      task("SELECT '{{ no_such_variable }}' AS k", viewName = "b"),
      task("SELEC 1", viewName = "c"))
    val msg = assertIae(TaskDag.build(tasks, Set.empty, vars))
    val lines = msg.split("\n").toSeq
    assertEquals(msg, "The job did not start: the SQL of 3 tasks cannot be read:", lines.head)
    assertTrue(msg, lines(1).startsWith("  task 'a' (its main SQL") && lines(1).contains(missing))
    assertTrue(msg, lines(2).startsWith("  task 'b' (its main SQL): ") && lines(2).contains("no_such_variable"))
    assertTrue(msg, lines(3).startsWith("  task 'c' (its main SQL): SQL parse error: "))
  }

  /** Two tasks collide by the directory each writes, not by its text: `..`
    * (`out/a/../b` is `out/b`), a link to a directory (`link/t` is `out/t`),
    * and one directory inside the other are refused, where only equal text
    * was (plans/testing/30, finding 4); a name that only starts as another's
    * does (`out/t_x` beside `out/t`) is no collision. */
  @Test def twoTasksCollideByTheDirectoryEachWritesNotItsText(): Unit = {
    val root = java.nio.file.Files.createTempDirectory("dag-places-")
    val out = java.nio.file.Files.createDirectories(root.resolve("out"))
    val link = java.nio.file.Files.createSymbolicLink(root.resolve("link"), out)
    def build(paths: String*): TaskDag =
      TaskDag.build(paths.zipWithIndex.map { case (p, i) => task("SELECT 1 AS k", viewName = s"t$i", outputPath = p) },
        Set.empty, vars)
    assertEquals(s"Tasks at index 0 ('t0') and index 1 ('t1') both write to '$out/a/../b' ('$out/b' is the same " +
      "directory)", assertIae(build(s"$out/a/../b", s"$out/b")))
    assertEquals(s"Tasks at index 0 ('t0') and index 1 ('t1') both write to '$link/t' ('$out/t' is the same directory)",
      assertIae(build(s"$link/t", s"$out/t")))
    assertEquals(s"Task at index 1 ('t1') writes to '$out/a/sub', inside the directory the task at index 0 ('t0') " +
      s"writes to, '$out/a': give each task a directory of its own", assertIae(build(s"$out/a", s"$out/a/sub")))
    assertTrue(assertIae(build(s"$out/a/sub", s"$out/a")).startsWith("Task at index 0 ('t0') writes to"))
    assertEquals(2, build(s"$out/t", s"$out/t_x").nodes.size)
    assertEquals(2, build(s"$out/t", s"$root/elsewhere/t").nodes.size)
  }

  /** On a volume that does not tell case apart, macOS's default, two names
    * that differ only by case are one directory, and two tasks writing them
    * collide. */
  @Test def namesDifferingOnlyByCaseCollideWhereTheVolumeIgnoresCase(): Unit = {
    val root = java.nio.file.Files.createTempDirectory("dag-case-")
    val probe = java.nio.file.Files.createDirectories(root.resolve("Probe"))
    org.junit.Assume.assumeTrue("the volume tells case apart",
      java.nio.file.Files.exists(root.resolve("probe")) && java.nio.file.Files.isSameFile(probe, root.resolve("probe")))
    val msg = assertIae(TaskDag.build(Seq(
      task("SELECT 1 AS k", viewName = "upper", outputPath = s"$root/out/T"),
      task("SELECT 1 AS k", viewName = "lower", outputPath = s"$root/out/t")), Set.empty, vars))
    assertEquals(s"Tasks at index 0 ('upper') and index 1 ('lower') both write to '$root/out/T' ('$root/out/t' is " +
      "the same directory)", msg)
  }

  @Test def independentRoots(): Unit = {
    val a = task("SELECT * FROM events", viewName = "ea")
    val b = task("SELECT * FROM users", viewName = "ub")
    val dag = TaskDag.build(Seq(a, b), Set("events", "users"), vars)
    assertTrue(dag.nodes(0).deps.isEmpty)
    assertTrue(dag.nodes(1).deps.isEmpty)
    assertEquals(Set.empty[Int], dag.dependents(0))
    assertEquals(Set.empty[Int], dag.dependents(1))
  }

  @Test def linearChain(): Unit = {
    val a = task("SELECT * FROM events", viewName = "a")
    val b = task("SELECT * FROM a", viewName = "b")
    val c = task("SELECT * FROM b", viewName = "c")
    val dag = TaskDag.build(Seq(a, b, c), Set("events"), vars)
    assertEquals(Set.empty[Int], dag.nodes(0).deps)
    assertEquals(Set(0), dag.nodes(1).deps)
    assertEquals(Set(1), dag.nodes(2).deps)
    assertEquals(Set(1), dag.dependents(0))
    assertEquals(Set(2), dag.dependents(1))
    assertEquals(Set.empty[Int], dag.dependents(2))
  }

  @Test def diamond(): Unit = {
    val a = task("SELECT * FROM events", viewName = "a")
    val b = task("SELECT * FROM a", viewName = "b")
    val c = task("SELECT * FROM a", viewName = "c")
    val d = task(
      "SELECT b.x, c.y FROM b JOIN c ON b.k = c.k",
      viewName = "d"
    )
    val dag = TaskDag.build(Seq(a, b, c, d), Set("events"), vars)
    assertEquals(Set.empty[Int], dag.nodes(0).deps)
    assertEquals(Set(0), dag.nodes(1).deps)
    assertEquals(Set(0), dag.nodes(2).deps)
    assertEquals(Set(1, 2), dag.nodes(3).deps)
    assertEquals(Set(1, 2), dag.dependents(0))
    assertEquals(Set(3), dag.dependents(1))
    assertEquals(Set(3), dag.dependents(2))
  }

  @Test def cycleDetected(): Unit = {
    val a = task("SELECT * FROM b", viewName = "a", name = "a_task")
    val b = task("SELECT * FROM a", viewName = "b", name = "b_task")
    val msg = assertIae { TaskDag.build(Seq(a, b), Set.empty, vars) }
    assertTrue(msg, msg.contains("Cycle"))
    assertTrue(msg, msg.contains("a_task"))
    assertTrue(msg, msg.contains("b_task"))
  }

  @Test def unknownReferenceThrows(): Unit = {
    val a = task("SELECT * FROM ghost", viewName = "a", name = "a_task")
    val msg = assertIae { TaskDag.build(Seq(a), Set("events"), vars) }
    assertTrue(msg, msg.contains("ghost"))
    assertTrue(msg, msg.contains("a_task"))
  }

  @Test def duplicateViewNameThrows(): Unit = {
    val a = task("SELECT * FROM events", viewName = "x")
    val b = task("SELECT * FROM events", viewName = "x")
    val msg = assertIae { TaskDag.build(Seq(a, b), Set("events"), vars) }
    assertTrue(msg, msg.toLowerCase.contains("duplicate"))
  }

  @Test def viewNameCollidesWithInputThrows(): Unit = {
    val a = task("SELECT * FROM events", viewName = "events")
    val msg = assertIae { TaskDag.build(Seq(a), Set("events"), vars) }
    assertTrue(msg, msg.contains("collides"))
  }

  @Test def mainSqlSelfReferenceThrows(): Unit = {
    val a = task("SELECT * FROM a", viewName = "a", name = "a_task")
    val msg = assertIae { TaskDag.build(Seq(a), Set("events"), vars) }
    assertTrue(msg, msg.toLowerCase.contains("self-cycle"))
  }

  @Test def validationCanReferenceSelfWithoutCycle(): Unit = {
    val a = task(
      "SELECT * FROM events",
      viewName = "a",
      validations = Seq(Validation(
        name = "v",
        sqlString = Some("SELECT * FROM a WHERE x IS NULL")
      ))
    )
    val dag = TaskDag.build(Seq(a), Set("events"), vars)
    assertEquals(Set.empty[Int], dag.nodes(0).deps)
  }

  @Test def validationReferencingPeerCreatesDep(): Unit = {
    val a = task("SELECT * FROM events", viewName = "a")
    val b = task(
      "SELECT * FROM events",
      viewName = "b",
      validations = Seq(Validation(
        name = "v",
        sqlString = Some("SELECT b.* FROM b JOIN a ON b.k = a.k")
      ))
    )
    val dag = TaskDag.build(Seq(a, b), Set("events"), vars)
    assertEquals(Set(0), dag.nodes(1).deps)
    assertEquals(Set(1), dag.dependents(0))
  }

  @Test def duplicateOutputPathThrows(): Unit = {
    val a = task("SELECT * FROM events", viewName = "a", outputPath = "/tmp/x.csv")
    val b = task("SELECT * FROM events", viewName = "b", outputPath = "/tmp/x.csv")
    val msg = assertIae { TaskDag.build(Seq(a, b), Set("events"), vars) }
    assertTrue(msg, msg.contains("/tmp/x.csv"))
  }

  @Test def emptyTasksReturnsEmptyDag(): Unit = {
    val dag = TaskDag.build(Seq.empty, Set.empty, vars)
    assertEquals(0, dag.nodes.size)
    assertEquals(0, dag.dependents.size)
  }

  /** A task's SQL is one statement. The parser stopped at the first `;`, so
    * the DAG was built from that statement alone: a second one's tables were
    * neither a dependency nor checked, and the task ran the first only. */
  @Test def aSecondStatementFailsTheDag(): Unit = {
    val a = task("SELECT * FROM events; SELECT * FROM users", viewName = "result")
    val msg = assertIae { TaskDag.build(Seq(a), Set("events"), vars) }
    assertEquals("The job did not start: the SQL of 1 task cannot be read:\n  task 'result' (its main SQL): " +
      "Only one statement is supported; remove the text after ';'", msg)
    // A trailing `;` ends the one statement.
    val dag = TaskDag.build(Seq(task("SELECT * FROM events;", viewName = "result")), Set("events"), vars)
    assertEquals(Set.empty[Int], dag.nodes(0).deps)
  }

  /** A task's references are the names the binder resolves: without their
    * quotes, regardless of case, and none of them a CTE the SQL defines.
    * `"events"` was a view named with its quotes, and a CTE written `Q` or
    * `"q"` but read as `q` was a table, so each failed the DAG as an unknown
    * view although the task binds. */
  @Test def referencesAreTheNamesTheBinderResolves(): Unit = {
    val a = task("SELECT * FROM \"Events\" JOIN `users` ON 1 = 1", viewName = "a")
    val b = task("WITH Q AS (SELECT * FROM a) SELECT * FROM q", viewName = "b")
    val c = task("WITH \"q\" AS (SELECT * FROM \"B\") SELECT * FROM q UNION ALL (WITH r AS (SELECT * FROM a) " +
      "SELECT * FROM \"R\")", viewName = "c")
    val dag = TaskDag.build(Seq(a, b, c), Set("events", "users"), vars)
    assertEquals(Set("events", "users"), dag.nodes(0).inputDeps)
    assertEquals(Set(0), dag.nodes(1).deps)
    assertEquals(Set(0, 1), dag.nodes(2).deps)
    // A name the SQL defines nowhere is still unknown.
    val unknown = assertIae { TaskDag.build(Seq(task("WITH q AS (SELECT * FROM events) SELECT * FROM \"p\"",
      viewName = "d")), Set("events"), vars) }
    assertTrue(unknown, unknown.startsWith("Task 'd' references unknown view 'p'."))
  }

  /** A CTE's name is the CTE where SQL scopes it, as the binder resolves it:
    * after its definition, in the WITH's later definitions and in its query,
    * and not in its own body, where it is the view of that name. Every name
    * a WITH defined was left out everywhere, so a task whose CTE had the name
    * of the table it read lost the dependency and ran before the table had
    * rows: "View 'stg' is not registered" (plans/testing/28, finding 1). */
  @Test def aCteNamedAsTheViewItReadsReadsThatView(): Unit = {
    def reads(sql: String): Set[String] = TaskDag.viewsRead(sql)
    // A CTE reading the view whose name it takes: a table, an input.
    assertEquals(Set("stg"), reads("WITH stg AS (SELECT k, v * 2 AS v FROM stg WHERE k > 1) SELECT * FROM stg"))
    assertEquals(Set("src"), reads("WITH SRC AS (SELECT * FROM \"src\") SELECT * FROM src"))
    // A definition before the one taking the name reads the view; one after
    // reads the CTE.
    assertEquals(Set("stg"), reads("WITH a AS (SELECT * FROM stg), stg AS (SELECT * FROM a) SELECT * FROM stg"))
    assertEquals(Set("src"), reads("WITH stg AS (SELECT * FROM src), b AS (SELECT * FROM stg) SELECT * FROM b"))
    // A nested WITH shadows inside its own query only: the second CTE's body
    // reads the view its own WITH's CTE is named as, and the outer query the
    // view too.
    assertEquals(Set("stg"),
      reads("WITH x AS (WITH stg AS (SELECT * FROM stg) SELECT * FROM stg) SELECT * FROM x JOIN stg ON 1 = 1"))
    assertEquals(Set("src", "stg"),
      reads("WITH a AS (SELECT * FROM src), b AS (WITH stg AS (SELECT * FROM stg) SELECT * FROM stg) " +
        "SELECT * FROM a JOIN b ON 1 = 1"))
    // A UNION's WITH is in scope in each arm, and an arm's own in that arm.
    assertEquals(Set("stg"),
      reads("WITH stg AS (SELECT * FROM stg) SELECT * FROM stg UNION ALL (WITH s2 AS (SELECT * FROM stg) " +
        "SELECT * FROM s2)"))
    // A recursive CTE reads itself, which the binder refuses when the task runs.
    assertEquals(Set.empty[String], reads("WITH RECURSIVE r AS (SELECT 1 AS n UNION ALL SELECT n + 1 FROM r) " +
      "SELECT * FROM r"))
    // EXPLAIN reads what its query does.
    assertEquals(Set("stg"), reads("EXPLAIN WITH stg AS (SELECT * FROM stg) SELECT * FROM stg"))

    // The job of finding 1, and the same over an input.
    val stg = task("SELECT k, v FROM src", viewName = "stg")
    val mart = task("WITH stg AS (SELECT k, v * 2 AS v FROM stg WHERE k > 1) SELECT * FROM stg", viewName = "mart")
    val shadowsInput = task("WITH src AS (SELECT k FROM src WHERE k > 1) SELECT * FROM src", viewName = "kept")
    val dag = TaskDag.build(Seq(stg, mart, shadowsInput), Set("src"), vars)
    assertEquals((Set(0), Set.empty[String]), (dag.nodes(1).deps, dag.nodes(1).inputDeps))
    assertEquals(Set(0), dag.nodes(1).mainDeps)
    assertEquals((Set.empty[Int], Set("src")), (dag.nodes(2).deps, dag.nodes(2).inputDeps))
    assertEquals(Set("src"), dag.nodes(2).mainInputDeps)
    // A CTE named as the task itself reads what its body does: no self-cycle.
    val self = task("WITH mart AS (SELECT * FROM stg) SELECT * FROM mart", viewName = "mart")
    assertEquals(Set(0), TaskDag.build(Seq(stg, self), Set("src"), vars).nodes(1).deps)
    // Its body reading the task's own view is one.
    val cycle = task("WITH mart AS (SELECT * FROM mart) SELECT * FROM mart", viewName = "mart")
    val msg = assertIae { TaskDag.build(Seq(stg, cycle), Set("src"), vars) }
    assertTrue(msg, msg.contains("references its own viewName 'mart' (self-cycle)"))
  }

  /** A window frame written as its start alone reads as one written with
    * BETWEEN. `TablesNamesFinder` reads every frame as BETWEEN ... AND ...,
    * and threw a NullPointerException on `ROWS 1 PRECEDING`, which failed
    * the job at its start naming no task (found by plans/testing/28's
    * property). */
  @Test def aWindowFrameWrittenAsItsStartAloneReadsItsTables(): Unit = {
    Seq("ROWS 1 PRECEDING", "ROWS UNBOUNDED PRECEDING", "ROWS CURRENT ROW", "RANGE UNBOUNDED PRECEDING",
      "ROWS BETWEEN 1 PRECEDING AND CURRENT ROW").foreach { frame =>
      assertEquals(frame, Set("events"), TaskDag.viewsRead(s"SELECT SUM(x) OVER (ORDER BY id $frame) AS s FROM events"))
    }
    val dag = TaskDag.build(Seq(task("SELECT SUM(x) OVER (ORDER BY id ROWS 1 PRECEDING) AS s FROM events", "w")),
      Set("events"), vars)
    assertEquals(Set("events"), dag.nodes(0).inputDeps)
  }

  /** A CTE that changes a table holds no query. `TablesNamesFinder` took its
    * statement for one and threw a ClassCastException, which failed the job
    * at its start naming no task; it reads the tables the statement names,
    * and the binder refuses it by name when the task runs (found by
    * plans/testing/28's property). */
  @Test def aCteThatChangesATableReadsTheTablesItNames(): Unit = {
    val sql = "WITH c AS (INSERT INTO events VALUES (1) RETURNING id) SELECT id FROM c"
    assertEquals(Set("events"), TaskDag.viewsRead(sql))
    assertEquals(Set("events"), TaskDag.build(Seq(task(sql, "w")), Set("events"), vars).nodes(0).inputDeps)
  }

  /** The names the WITH a statement starts with defines, as the binder
    * resolves them. */
  @Test def theNamesAStatementsWithDefines(): Unit = {
    assertEquals(Set("stg", "q"), TaskDag.ctesDefined("WITH Stg AS (SELECT 1), \"q\" AS (SELECT 2) SELECT 3"))
    assertEquals(Set.empty[String], TaskDag.ctesDefined("SELECT * FROM t"))
    assertEquals(Set.empty[String], TaskDag.ctesDefined("(WITH q AS (SELECT 1) SELECT * FROM q)"))
  }

  /** A task whose SQL nests past the limit reads no tables here, so the DAG
    * still builds and the rest of the job runs; its own run refuses it (see
    * DataJobTest). Finding its tables recursed through the whole expression,
    * which overflowed on one deep enough. */
  @Test def aTaskTooDeepToReadBuildsTheDag(): Unit = {
    val deep = task("SELECT k" + " + k" * 2999 + " AS v FROM events", viewName = "deep")
    val after = task("SELECT * FROM deep", viewName = "after")
    val dag = TaskDag.build(Seq(deep, after), Set("events"), vars)
    assertEquals(Set.empty[String], dag.nodes(0).inputDeps)
    assertEquals(Set(0), dag.nodes(1).deps)
  }

  @Test def templateRenderedBeforeExtraction(): Unit = {
    val a = task("SELECT * FROM events_{{ today }}", viewName = "result")
    val dag = TaskDag.build(Seq(a), Set("events_20260101"), vars)
    assertEquals(Set.empty[Int], dag.nodes(0).deps)
    assertTrue(dag.nodes(0).renderedMainSql.contains("events_20260101"))
    assertFalse(dag.nodes(0).renderedMainSql.contains("{{"))
  }

  /** A cycle whose tasks also read a task outside it is found and named
    * alone: the search passes over the task that ran. (plans/testing/33, W2) */
  @Test def aCycleReadingATaskOutsideItIsNamedAlone(): Unit = {
    val base = task("SELECT 1 AS k", viewName = "base", name = "base_task")
    val c = task("SELECT * FROM base JOIN d ON base.k = d.k", viewName = "c", name = "c_task")
    val d = task("SELECT * FROM c", viewName = "d", name = "d_task")
    val msg = assertIae { TaskDag.build(Seq(base, c, d), Set.empty, vars) }
    assertTrue(msg, msg.contains("Cycle") && msg.contains("c_task") && msg.contains("d_task"))
    assertFalse(msg, msg.contains("base_task"))
  }

  /** A statement that is no query defines no CTE of a query's, and what a
    * WITH inside it reads is read: the binder refuses the statement when it
    * runs, and the DAG orders it by what it names. (plans/testing/33, W2) */
  @Test def aStatementThatIsNoQueryReadsWhatItsWithNames(): Unit = {
    val insert = "INSERT INTO t WITH w AS (SELECT * FROM src) SELECT * FROM w"
    assertEquals(Set.empty, TaskDag.ctesDefined(insert))
    assertTrue(TaskDag.viewsRead(insert).toString, TaskDag.viewsRead(insert).contains("src"))
  }
}

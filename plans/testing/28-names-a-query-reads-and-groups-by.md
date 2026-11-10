# Plan 28: the names a query reads, groups by and outputs

> Status: **not started** · from the 2026-11-09 test survey, category 8 of 11
> (a reference where the engine is compared only with itself, part 1: names)
> · Effort: 4-6 days · Risk: medium (two binder and scheduler fixes; a rule
> for when two expressions are the same) · Depends on: none; run early, it
> fixes a job that fails on valid SQL · Run on: Opus 5.5 at max effort (see
> [Launch prompt](#launch-prompt))

## Why

Three questions about names are answered in more than one place, and the
answers differ: which views a statement reads, whether two expressions are
the same expression, and what a name in scope refers to. Each has cost a
defect the survey could reproduce, and none has a table or a property that
states the rule.

### Findings

From the survey's audits of the job runner and of the planner; 1, 2 and 4
were reproduced again with the built jar.

1. **A CTE named as the table it reads loses the dependency.**
   `TaskDag.viewsRead` (`job/TaskDag.scala:208-220`) takes JSqlParser's table
   finder and removes every CTE name. In SQL a CTE is not in scope in its own
   body, so in

   ```sql
   WITH stg AS (SELECT k, v * 2 AS v FROM stg WHERE k > 1) SELECT * FROM stg
   ```

   the inner `stg` is the outer table. A job with tables `stg` (`SELECT k, v
   FROM src`) and `mart` (the statement above) fails `mart` three runs of
   three with `View 'stg' is not registered. Known views: [src]`, while
   `transformer query` answers the same SQL. Against an input rather than a
   table it is a race: a 3-row `src` succeeded six of six with `"readsInputs":
   []`; a 25 MB `src` failed three of three. `viewsRead` also feeds lineage,
   the viewer's catalog (`viewer/ViewerSession.scala:239`) and
   `transformer query`'s views (`cli/QuerySession.scala:302, 343`). Its tests
   are hand cases (`TaskDagTest.scala:194`), none with a CTE named as what it
   reads.
2. **Two expressions are the same when their case classes are `==`.**
   `LogicalBuilder` matches a SELECT item to a GROUP BY key with `==` on the
   bound expressions (`sql/plan/LogicalBuilder.scala:759`, also `454, 726`),
   and a boxed NaN is not `==` to itself while `0.0 == -0.0`:
   - `SELECT x = 'NaN' AS k, COUNT(*) FROM t GROUP BY x = 'NaN'` is refused,
     `Column 'x' must appear in GROUP BY or inside an aggregate`; so is `GROUP
     BY 1`. With `1.5` it answers.
   - `SELECT COALESCE(x, '-0.0') AS k, COUNT(*) FROM t GROUP BY COALESCE(x,
     '0.0')` is accepted and prints `0.0` for the group the select item says
     is `-0.0`.
3. **`SELECT *` over a CTE with two columns of one name is refused.**
   `WITH c AS (SELECT g AS a, s AS a FROM t) SELECT * FROM c` fails with
   `Ambiguous column reference 'a' matches 2 columns`: the star is expanded
   to names and resolved again (`LogicalBuilder.scala:400-401`).
   plans/robustness/26 decided only task outputs and a reference by name.
   Possibly intended.
4. **Two refusals in the wrong words.** `g > ALL (1, 2)` fails with `Unknown
   function 'ALL(int,int)'`, where the subquery form is refused by name (its
   `ANY` twin is pinned at `SqlEngineTest.scala:3692`). `RANGE BETWEEN -1
   PRECEDING` says the offset "must be a number written in the query".
5. **Name resolution has no table.** It is held by `SqlEngineTest` cases and
   ported scripts (`cockroach/case_sensitive_names`,
   `postgres/select_implicit`, `select/order_by`); `AnalyzerTest` is two
   tests. Held findings from earlier rounds sit in the same place: `GROUP BY`
   an output column's name is refused (plans/testing/11), and `kv.* AS foo`
   drops its alias silently (plans/testing/12, C1).
6. **`UnsupportedClauses` does not see enum constants.** Its walk skips enums
   (`UnsupportedClauses.scala:868`), and `elem.getType match`
   (`LogicalBuilder.scala:1646-1649`) has no default, so a parser upgrade
   that adds a constant to an enum the binder reads fails nothing. It also
   does not cover readers outside `BinderClassPrefixes`
   (`UnsupportedClausesTest.scala:181`).
7. **Refusals whose text no test reads.** A script over `LogicalBuilder`,
   `Analyzer` and `SqlParser` found about 73 message sites. Never run:
   `LogicalBuilder.scala:1700` (unreachable: `-1 PRECEDING` is refused at
   `:1697`), `:1716-1717`, `SqlParser.scala:67`. Run, with their text in no
   test: `LogicalBuilder.scala:1053, 1697, 1759`; `SqlParser.scala:43`.
   `PlanSql`'s refusals at `:327, 335, 348, 530, 667, 695` never run.

## What exists now

- `Analyzer.unify`, the one typing rule (plans/robustness/09 and 11), with
  three coercion tables in `src/test/semantics/`.
- `sql/plan:unsupported_clauses_test`, which derives what the binder reads
  from its bytecode on every run.
- `fuzz/oracle/CleanRejection` and the slt `refused/` scripts (73 records).
- plans/testing/18's class-file reader, which places every string constant in
  its method.

## What to build

### W1. What a statement reads is what its plan scans (finding 1)

One answer, the binder's: the views a statement reads are the views its bound
plan scans, or `viewsRead` scopes a CTE's name as SQL does (not in its own
body, and only from where it is defined). Regressions that fail at c1540f4:
the job above; a CTE shadowing an input; a CTE shadowing a table in a second
CTE's body; `transformer query` and the viewer on the same statements. A
property over `QueryGen`, `MetaQueryGen` and `SqlTextGen`, with CTE names
drawn from the table names on purpose: `viewsRead(sql)` equals the set of
views the bound plan scans, and a guard counts the shadowing cases.

### W2. When two expressions are the same (finding 2, decision 1)

One function says whether two bound expressions are the same expression, and
every `==` between bound expressions in the binder calls it. A literal is the
same as another by decision 1's rule. Regressions: the two statements above,
`GROUP BY 1`, and the same through `ORDER BY` and a window's `PARTITION BY`.
A property: a SELECT item written exactly as its GROUP BY key binds, over
keys holding NaN, both zeros, infinities and every literal type; and one
written with a literal that differs only in a zero's sign does not match.

### W3. A table of names (findings 3 and 5)

`src/test/semantics/names.txt`, in the semantics tables' format, each line a
small statement and what it resolves to or is refused with: a column
qualified, unqualified and ambiguous; an alias shadowing a column in ORDER
BY, GROUP BY and HAVING; ORDER BY a name against an ordinal; a qualified
star, with and without an alias; a CTE shadowing a table, an input and
another CTE; two output columns of one name read by name, by star and by
position; names differing only by case, quoted and not. Decision 2 settles
finding 3, and the two held findings are decided or stay held, each with a
line.

### W4. Refusals are read (findings 4 and 7)

- The two messages of finding 4 say what the user wrote.
- A test lists every message a refusal in `sql/plan` and `sql/parse` can
  raise, from the class files, and requires each to be matched by a test or
  an slt `statement error` that reads its text; a ledger holds the ones that
  cannot be reached, with the reason. Unreachable code found this way
  (`LogicalBuilder.scala:1700`) is removed.

### W5. Enum constants (finding 6)

`unsupported_clauses_test` lists, for each JSqlParser enum whose value the
binder matches on, the constants of the jar on the classpath, and fails on
one the binder neither handles nor refuses. `elem.getType match` gains a
default that refuses by name.

## Decisions for the user

1. **When two literals are the same expression.**
   - (a) Same type and same bits, with every NaN one bit pattern: `'NaN'`
     matches `'NaN'`, and `-0.0` does not match `0.0`, since the two print
     differently **(recommended)**.
   - (b) By the engine's value equality: `-0.0` matches `0.0` as today, and
     the output takes the GROUP BY key's value.
2. **`SELECT *` over a relation with two columns of one name.**
   - (a) It answers, the columns in position, as the relation itself prints
     them; only a reference by name is ambiguous **(recommended)**: the star
     names no column.
   - (b) It is refused, as today, with a message that names the star.
3. **The two held findings W3 touches** (`GROUP BY` an output name;
   `t.* AS foo`). Decide each, or leave it held with its line in the table.

## Decisions already made

- A duplicate column name is refused in a task's output and as a reference by
  name (plans/robustness/26).
- ORDER BY reads output names first (plans/robustness/22).
- Quoted names are case-insensitive (plans/robustness/13).
- A refusal names what the user wrote, never an internal
  (plans/robustness/10); refusals are named through
  `UnsupportedClauses.refusal`.

## Tests

W1's regressions and property; W2's regressions and property;
`names.txt` in `semantics_tables_test`; the message ledger's test (W4); the
enum check (W5). Each fix fails first at its base commit, checked in a
worktree.

## Docs

README.md (SQL features: what a CTE's name shadows; `SELECT *` and duplicate
names; GROUP BY matching); docs/gotchas.md (findings 1 and 2; `viewsRead`
and the binder as one rule); docs/architecture.md (how the DAG learns what a
task reads); docs/testing.md (`names.txt`, the message ledger, the property);
docs/conventions.md (bound expressions are compared through one function; a
refusal's text is read by a test); docs/extending.md (a new refusal: its
line).

## Risks

- Binding every task's SQL to learn what it reads needs the views' schemas,
  which a DAG is built before; the plan may need the scoped parser walk for
  the DAG and the bound plan as its check.
- A stricter "same expression" can refuse a statement that binds today
  (`-0.0` beside `0.0`); the semantics tables and the ported corpora show
  what moves.
- The message ledger can turn into a list nobody reads: each line carries the
  test that reads the text, or the reason none can.

## Launch prompt

Start the session on Opus 5.5 at max effort:

```bash
claude --model claude-opus-5-5 --effort max
```

In a session already open, `/model` to Opus 5.5 and `/effort max` do the same.
Then paste:

```
Read plans/testing/28-names-a-query-reads-and-groups-by.md and implement it
end-to-end.

Run on Opus 5.5 at max effort. Any agent you spawn for this plan runs on
Opus 5.5 at max effort too (the Agent tool's model "opus", effort "max").
Follow CLAUDE.md's required workflow for every commit: bazel test //... green,
the jaffle-shop example 15/15 with every validation passing, and every stale
doc updated in the same commit. One commit per finding fixed (1 and 2 first,
each with a test that fails at its base commit, checked in a worktree), then
the table, the message ledger and the enum check.

Before editing, run ListAgents and git status: if another session has
uncommitted work here, develop in a scratch git worktree outside the repo
(memory note concurrent-sessions-worktree). Reproduce findings 1, 2 and 4 with
the built jar before changing anything.

Stop and ask before: any of the three decisions the user has not taken, a
statement the ported corpora answer today that the change would refuse, or a
change to what ORDER BY or GROUP BY resolves a name to.

Report: each finding before and after, the property's guard counts, the table,
the message ledger's tallies (read by a test, unreachable and removed, held),
and anything the stricter rules now refuse.
```

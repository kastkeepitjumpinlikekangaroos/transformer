# Plan 28: the names a query reads, groups by and outputs

> Status: **done** 2026-11-12 on `testing-round-4`: 6eabbba (found by W1's
> property: a window frame written as its start alone, or a CTE that changes a
> table, failed a job at its start), c16026a W1 (finding 1), 700fae9 W2
> (finding 2), 534943a (finding 3), 01785a6 W3 (`names.txt`, finding 5),
> cb1cc17 (finding 4), 8771208 W4's ledger (finding 7), c6d5753 (found by W5's
> check: six LIKE keywords ran as LIKE), 455c37c W5 (finding 6), d53caaa
> (found by the frontend campaign at the last checks: a word the parser looks
> up was refused in Java's words), and the ledger with this file; see
> [Outcome](#outcome). Decisions 1 and 2 taken as recommended while the user
> was away (2026-11-10), not yet confirmed: 1 (a), 2 (a); decision 3, which
> has no recommendation, the option that changes the least: both findings stay
> held, each with its line. Held: `GROUP BY` an output name, `t.* AS foo` ·
> from the 2026-11-09 test survey, category 8 of 11 (a reference where the
> engine is compared only with itself, part 1: names) · Effort: 4-6 days ·
> Risk: medium (two binder and scheduler fixes; a rule for when two
> expressions are the same) · Depends on: none; run early, it fixes a job that
> fails on valid SQL · Run on: Opus 5.5 at max effort (see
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

1. **When two literals are the same expression.** *Taken as recommended
   while the user was away (2026-11-10), not yet confirmed: (a) (700fae9,
   `LitExpr.equals`, which every `==` between bound expressions reads at its
   literals). It refuses nothing the ported corpora answer: the slt suite,
   every mode, is green with it.*
   - (a) Same type and same bits, with every NaN one bit pattern: `'NaN'`
     matches `'NaN'`, and `-0.0` does not match `0.0`, since the two print
     differently **(recommended)**.
   - (b) By the engine's value equality: `-0.0` matches `0.0` as today, and
     the output takes the GROUP BY key's value.
2. **`SELECT *` over a relation with two columns of one name.** *Taken as
   recommended while the user was away (2026-11-10), not yet confirmed: (a)
   (534943a, `LogicalBuilder.starColumns`).*
   - (a) It answers, the columns in position, as the relation itself prints
     them; only a reference by name is ambiguous **(recommended)**: the star
     names no column.
   - (b) It is refused, as today, with a message that names the star.
3. **The two held findings W3 touches** (`GROUP BY` an output name;
   `t.* AS foo`). Decide each, or leave it held with its line in the table.
   *The plan recommends neither; taken while the user was away (2026-11-10),
   not yet confirmed: the option that changes the least, both stay held, each
   with its line in `names.txt` (01785a6) under a comment saying so, and its
   row in plans/testing/README.md's table. plans/testing/11 recommended
   accepting `GROUP BY` an output name under ORDER BY's rule; that is still
   the user's to decide.*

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

## Outcome

Done on `testing-round-4`, from af3aa00, on 2026-11-11 and 12, while the user
was away: one commit a finding, each with a test that fails at its base
(checked in place, the main code reverse-applied and the tree compared byte
for byte after), then the table, the message ledger and the enum check, each
with `bazel test //...` green and jaffle-shop 15 of 15 at it.

| Commit | Work | What is now true |
|---|---|---|
| 6eabbba | found by W1's property | A window frame written as its start alone (`ROWS 1 PRECEDING`), or a CTE that changes a table, no longer fails a job at its start with a Java exception's message naming no task (`TablesNamesFinder` threw a `NullPointerException` and a `ClassCastException`) |
| c16026a | W1, finding 1 | `TaskDag.viewsRead` scopes a CTE's name as the binder does; `transformer query` defines a statement's views around it when its own WITH names a CTE after one; `fuzz:names_fuzz_test` |
| 700fae9 | W2, finding 2 | Two literals are the same expression when they are of one type with the same bits, every NaN one (`LitExpr.equals`, decision 1 (a)) |
| 534943a | finding 3 | A star over two columns of one name returns each as itself, only a reference by name is ambiguous (`LogicalBuilder.starColumns`, decision 2 (a)) |
| 01785a6 | W3, finding 5 | `src/test/semantics/names.txt`, 160 lines (decision 3: both held findings stay held, each with its line) |
| cb1cc17 | W4, finding 4 | `> ALL (1, 2)` and `RANGE -1 PRECEDING` are refused in the words the query wrote |
| 8771208 | W4, finding 7 | `sql/plan:refusal_messages_test` and `refusals.tsv`: every refusal's text read by a test, or its line saying why none can |
| c6d5753 | found by W5's check | `REGEXP_LIKE`, `MATCH_REGEXP` and the four `MATCH_` keywords are refused by name, where they ran as LIKE |
| 455c37c | W5, finding 6 | `unsupported_clauses_test` holds every constant of an enum the binder matches on; `elem.getType match` refuses a frame type by name |
| d53caaa | found by the frontend campaign | A word the parser looks up among a fixed few and finds none of, a KSQL window's unit, is named as the query writes it, where it was refused in Java's words for an enum, naming the parser's class |
| the last commit | | this file, plans/testing/README.md's rows, README's note on GROUP BY and HAVING names, docs/code-map.md's sizes, the checks ledger |

### The findings, before and after

Reproduced with the deploy jar of af3aa00 before any change, then checked
with the fixed tree's:

1. **A CTE named as the table it reads.** Before: the job of tables `stg`
   (`SELECT k, v FROM src`) and `mart` (`WITH stg AS (SELECT k, v * 2 AS v
   FROM stg WHERE k > 1) SELECT * FROM stg`) failed `mart` three runs of three,
   `View 'stg' is not registered. Known views: [src]`; `transformer query`
   with `stg` a view failed the same way, and answered with `stg` a file.
   After: `Job SUCCEEDED (2 Succeeded)`, `mart` (2, 40) and (3, 60); `transformer
   query` answers with a view too, its definition put around the statement,
   whose own WITH defines the name again (one WITH defines a name once); the
   viewer registers the table. W1's property (`names_fuzz_test`): over
   `QueryGen`, `MetaQueryGen.generateShadowing` and `SqlTextGen`, each query
   as it is and inside three contexts that shadow its tables with CTEs of their
   names, the views `viewsRead` finds are the views binding reads (a catalog
   whose views record each read of their schema). Guard over 200 seeds of each:
   1483 statements bind, 1142 shadow a table, 682 read a table in the body of
   a CTE of its name, and the rule replaced (every CTE's name left out
   everywhere) is wrong on 1011. Probed at 20,000 seeds a property from
   seed 1,000,000, which found the crash 6eabbba fixes at seed 1,004,596, and
   20,000 more from 1,004,597 at 455c37c, green in 1036 s.
2. **Two expressions the same.** Before: `SELECT x = 'NaN' AS k, COUNT(*)
   FROM t GROUP BY x = 'NaN'` and its `GROUP BY 1` refused, `Column 'x' must
   appear in GROUP BY or inside an aggregate`; `SELECT COALESCE(x, '-0.0') AS
   k, COUNT(*) FROM t GROUP BY COALESCE(x, '0.0')` accepted, printing `0.0`;
   `MAX(COALESCE(x, '-0.0'))` beside `MAX(COALESCE(x, '0.0'))`, and two such
   windows, one slot. After (decision 1 (a)): the first two answer, the third
   is refused with that message, and each aggregate and window has its own
   slot and zero. The property (`fuzzASelectItemWrittenAsItsGroupByKeyReadsIt`)
   writes keys of one to three levels over every literal kind and NaN, both
   zeros and both infinities of a FLOAT and a DOUBLE; each binds beside its
   GROUP BY, `GROUP BY 1`, a HAVING and ORDER BY of it and a window's
   PARTITION BY it, and a SELECT item with one of its float zeros of the other
   sign is refused. Guard (200 keys): all 200 bind, the thinnest literal kind
   (`-0.0`) 10, 33 zero flips. At c16026a it fails at its fifth seed. The plan
   round trip's oracle had the same rule of its own (`FloatBits`) and reads
   `LitExpr`'s now. Nothing the ported corpora answer is refused: the slt
   suite, every mode, is green at each commit.
3. **`SELECT *` over two columns of one name.** Before: `WITH c AS (SELECT
   g AS a, s AS a FROM t) SELECT * FROM c` failed, `Ambiguous column
   reference 'a' matches 2 columns`. After (decision 2 (a)): both columns, in
   position, by `*`, `c.*`, `GROUP BY 1, 2` and `ORDER BY 2`, and a star over
   a CTE of a join whose tables share a name; `SELECT a`, `ORDER BY a` and
   `GROUP BY a` stay ambiguous.
4. **Two refusals in the wrong words.** Before: `Unknown function
   'ALL(int,int)'`, and `A RANGE frame's PRECEDING offset must be a number
   written in the query`. After: `ALL (a list of values) is not supported;
   compare with each value and join the comparisons with AND` (and for ANY
   and SOME, `write IN (...) for = ANY`, or OR), and `A RANGE frame's
   PRECEDING offset must not be negative, and -1 is`. The negative-offset
   message, which the plan found unreachable (`LogicalBuilder.scala:1700`), is
   the one that runs now, rather than code removed: it says what the user
   wrote, which is what the plan asks of finding 4.
5. **A table of names**: `names.txt` (above, and in docs/testing.md), each
   statement with the views it reads and its rows or refusal. Its two held
   lines: `GROUP BY` an output name refused as an unknown column, and `u.* AS
   foo` returning `u`'s columns under their own names.
6. **Enum constants.** `unsupported_clauses_test` lists the constants of
   each enum a constant of which anything in `sql/plan` or `sql/parse` reads
   (six enums: a frame's type, a frame bound's type, a NULL ordering, a LIKE
   keyword, an analytic type, IGNORE / RESPECT NULLS), and fails on one the
   binder does not read, no rejection reads and `UnsupportedClauses.UnnamedConstants`
   does not list (LIKE itself; OVER and FILTER_ONLY; RESPECT NULLS). It found
   six LIKE keywords the binder ran as LIKE, fixed before it landed (below).
   `elem.getType match` refuses a frame type by name (5.2 parses `GROUPS` as an
   error, so the line is in the ledger as unreachable). Finding 6's second
   half, readers outside `BinderClassPrefixes`: the enum check reads every
   class of the two packages, so an enum matched outside the binder is held to
   it too; the getter audit still reads `LogicalBuilder` alone, which fails
   safe (a getter read elsewhere is reported as dropped).
7. **Refusals whose text no test reads.** `refusal_messages_test` found 125
   message sites in the class files of `sql/plan` and `sql/parse` at 8771208.
   Before: 105 read by a test. The 13 reachable ones that were not are read
   now: the nine refusals of the plan printer (none had run; plans the Scala
   API can hand it, in `PlanSqlTest`, and the tenth's whole message), `OFFSET
   given twice`, `ALL is not supported in this position` (`SELECT a, ALL`,
   `GROUP BY ALL`), `LAG requires an argument`, `SUM requires an argument`, an
   empty statement (`SqlParser.scala:43`), and `The query nests too deeply to
   parse` (`SqlParser.scala:67`, never run: JSqlParser overflows its own
   thread's stack on 2000 nested CASEs in a third of a second). The ledger
   held 9 then: 6 unreachable (five internal guards and the frame bound
   JSqlParser 5.2 never parses as an expression,
   `LogicalBuilder.bindFrameBound`), 3 whose text is a FunctionCatalog entry's
   refused arity, read where the entry is. At the end there are 127 sites,
   W5's frame type and the frontend campaign's parse error the two new ones:
   117 read by a test and 10 in the ledger, the frame type the seventh
   unreachable. None removed: the "unreachable" negative offset runs now
   (finding 4), and the internal guards end matches that need a case. Held:
   none.

Found on the way, each fixed in its own commit with its regression:

- W1's property found two crashes of `TablesNamesFinder` before the fix it
  was written for: every task, view or viewer query with a window frame
  written as its start alone (`ROWS 1 PRECEDING`) failed at its start with
  `Cannot invoke "WindowRange.getStart()"`, and a CTE that changes a table
  threw a `ClassCastException` where the binder refuses it by name (6eabbba).
- W5's check found `REGEXP_LIKE`, `MATCH_REGEXP`, `MATCH_ANY`, `MATCH_ALL`,
  `MATCH_PHRASE` and `MATCH_PHRASE_PREFIX` parsed as a LIKE with that keyword
  and bound as LIKE: `'axb' REGEXP_LIKE 'a.b'` false and `'axb' MATCH_ANY
  'a%'` true, with no error (c6d5753, refused by name, the strict reading).
- The frontend campaign at the last checks (seed 20261112010373) found a
  refusal naming the parser's class: JSqlParser reads a KSQL window's unit,
  `WINDOW TUMBLING (SIZE 30 fortnights)`, as any name and then as a constant
  of its `TimeUnit` enum, and Java's message for one it does not have was the
  refusal, `SQL parse error: No enum constant
  net.sf.jsqlparser.statement.select.KSQLWindow.TimeUnit.FORTNIGHTS`, at
  af3aa00 as since. It names the word as the query writes it and where now,
  `unknown word 'fortnights' at line 2, column 26` (d53caaa); the seed's line
  left `regressions.seeds` with that commit's named regression.

### Runs

- `bazel test //...` at every commit, as committed: 106 targets at 6eabbba,
  107 from c16026a (`fuzz:names_fuzz_test`), 108 from 8771208
  (`sql/plan:refusal_messages_test`), every one green; jaffle-shop's deploy
  jar 15 of 15, Job SUCCEEDED, at every commit.
- W1's property probed at 30,000 seeds (stopped at the target's 300 s limit,
  the property green until then) and 20,000 seeds from 1,000,000, which found
  the CTE-that-changes-a-table crash at seed 1,004,596 (6eabbba fixes it);
  then 20,000 seeds from 1,004,597 at 455c37c: green in 1036 s (its guards as
  at 200 seeds: 1483 statements bound, 1142 shadowing, 682 reading a table in
  a CTE of its name, the old rule wrong on 1011; 200 group keys bound, `-0.0`
  the thinnest kind at 10, 33 zero flips).
- `tools/checks/checks run` at 455c37c, one at a time, recorded in
  `tools/checks/ledger.tsv`: batch1 363 s, batch2 403 s
  (`metamorphic_fuzz_test` 274 of its 300 s; another project's tests ran on
  the machine during the configurations, load about 45), sharded 293 s, serial
  309 s, zone 369 s, hashzero 433 s, verify 314 s, leaks 302 s, chaos 382 s,
  all nine green. Campaigns at the seed of the day (20261112000000) and their
  nightly counts: plan_roundtrip 30,000 green in 504 s; frontend 150,000 red
  in 220 s at seed 20261112010373, a parse error naming the parser's class,
  the same at af3aa00 (fixed in d53caaa, above), then the 150,000 again at
  d53caaa, green in 486 s; metamorphic 25,000 green in 526 s, dag_scheduler
  24,000 green in 586 s, eet 15,000 green in 508 s and mode_differential
  12,000 green in 528 s, these four recorded `dirty` with the frontend seed's
  line in `regressions.seeds` (its replay is the frontend's alone).
- The findings with the deploy jar of af3aa00 and of 455c37c, above.

### Held for the user

- Decision 3's two: `GROUP BY` an output column's name is refused
  (plans/testing/11 recommended accepting it under ORDER BY's rule), and `t.*
  AS foo` drops its alias (plans/testing/12, C1). Each has its `names.txt`
  line, its row in plans/testing/README.md, and README's note.
- Decisions 1 and 2, taken as recommended, and decision 3's choice, are the
  user's to confirm.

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

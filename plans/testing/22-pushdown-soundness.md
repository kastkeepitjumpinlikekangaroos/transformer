# Plan 22: a pushed predicate answers as the unpushed one

> Status: **not started** · from the 2026-11-09 test survey, category 3 of 11
> (same rows, with and without metadata) · Effort: 4-5 days · Risk: medium
> (two silent wrong answers to fix in the scan every parquet job uses; the fix
> for floats gives up some pruning) · Depends on: none; run early, it fixes the
> survey's two wrong answers · Run on: Opus 5.5 at max effort (see
> [Launch prompt](#launch-prompt))

## Why

A predicate pushed to a parquet file's statistics may only skip row groups
that hold no row it accepts. Two things can make it skip more: statistics
that mean something other than the engine assumes, and a predicate parquet-mr
reads differently from the engine. Both happen today, and both return fewer
rows with no error.

The tests cannot see either. `ParquetDifferential` judges pushdown against
statistics parquet-mr itself wrote (`fuzz/oracle/ParquetDifferential.scala:41-44`).
`parquet_testing_test` reads the 133 files other programs wrote whole, and
never pushes a predicate into one. Every pushdown test builds its predicate by
hand as a `LitExpr` of the column's own type
(`ParquetRoundtripTest.scala:395-398`, `fuzz/ParquetGen.scala:705-711`), so no
test binds one from SQL text, and `ParquetGen` names every column `c0..cN`
(`:506`).

Radar (PVLDB 2024) names the oracle: the same rows, read with and without
their metadata, must answer alike.

### Findings

All four were found by the survey's parquet audit; 1 and 2 were reproduced
again with the built jar.

1. **A pushed `>` or `>=` on a float column drops NaN rows.** The parquet
   format leaves NaN out of a column's min and max, and pyarrow follows it; the
   engine orders NaN above every number. `ordersFloatsAlike`
   (`read/parquet/ParquetFilterTranslator.scala:248`) checks only that the
   literal is neither zero nor NaN, though its own comment says the statistics
   "may ... leave NaN out". So a row group whose max is below the literal is
   skipped, NaN rows and all. On the repo's own fixture:

   ```
   F=src/test/data/parquet-testing/pyarrow/floats.parquet
   transformer query "SELECT \"double\" FROM t WHERE \"double\" > 'Infinity'" --table t=$F      # 0 rows
   transformer query "SELECT \"double\" FROM t WHERE \"double\" + 0 > 'Infinity'" --table t=$F  # NaN
   ```

   With a finite bound: rows 1.0, NaN, 4.0 and a footer of min 1.0, max 4.0;
   `x >= 4.5` returns no row pushed and one unpushed. `<>` drops NaN the same
   way when min equals max (by reading, not probed). plans/robustness/06 cleared
   NaN against parquet-mr's statistics only; plans/perf/16 knows the hazard for
   top-n.
2. **A column whose name holds a dot loses every row under a pushed
   predicate.** `FilterApi.intColumn(name)` and its siblings
   (`ParquetFilterTranslator.scala:142, 170-190, 252-334`) split the name at
   dots into a path; parquet-mr finds no such column and takes it for all
   NULL. On a file the engine wrote:

   ```
   transformer query 'SELECT id AS "a.b", x FROM c' --table c=c.csv --output dot.parquet
   transformer query 'SELECT COUNT(*) FROM d WHERE "a.b" = 1' --table d=dot.parquet            # 0
   transformer query 'SELECT COUNT(*) FROM d WHERE "a.b" + 0 = 1' --table d=dot.parquet        # 1
   transformer query 'SELECT COUNT(*) FROM d WHERE "a.b" IS NOT NULL' --table d=dot.parquet    # 0 of 9
   ```

   `LIKE '1%'`, `> 5.0` and `< 3000000000` fail the same way.
3. **`NOT` and `NOT IN` never prune, and a failure to prune is swallowed.**
   The translator emits `FilterApi.not` (`:100`, `:230`), nothing runs
   parquet-mr's `LogicalInverseRewriter`, the statistics filter throws on it,
   and `ParquetReader.scala:651` catches every `Throwable` as "keep the group".
   So the conjunct order decides what is pruned: on finding 1's file,
   `NOT (x < 4.5) AND x >= 4.5` returns one row and `x >= 4.5 AND NOT (x < 4.5)`
   none. Performance on its own; a second route to finding 1's wrong answer.
4. **A literal the binder cast is never pushed.** The translator matches a
   `LitExpr` only (`:101-106, 222-224`). `bigint_col = 5` binds as `t.big =
   CAST(5 AS BIGINT)`, `double_col > 5` as `> CAST(5 AS DOUBLE)`, and a FLOAT
   column beside a decimal literal as `CAST(t.f AS DOUBLE) > 0.1`: none skips
   a row group. `Expr.constant` (`sql/plan/Expr.scala:80-84`) already folds
   exactly a cast of a literal. Performance; and the reason the wrong answers
   stayed out of sight (`"a.b" < 5` answers right because it is not pushed,
   `"a.b" < 3000000000` answers 0 because it is).

## What exists now

- `ParquetFilterTranslator` and its test; `ParquetDifferential`'s pushdown
  soundness over parquet-mr's own files; string-range and LIKE-prefix
  pushdown with skip counts (`ParquetRoundtripTest`).
- `ExternalParquet.rewriteFooter`, which rewrites a file's footer and can
  rewrite its statistics.
- The 133 vendored files with their manifests
  (`src/test/data/parquet-testing/`), read whole.
- README's Parquet section, which lists what is pushed.

## What to build

### W1. Floats (finding 1, decision 1)

The rule a float comparison is pushed by, written once beside
`ordersFloatsAlike` and stated in README: which operators may use a float
column's min, which its max, given that either may leave NaN out and may hold
either zero. `<` and `<=` are sound against the min; `>`, `>=`, `<>` and
equality with NaN are not sound against a max that may omit NaN. Tests that
fail at c1540f4: the two repros above, `<>` with min equal to max, each over a
file whose statistics are written the Arrow way and the parquet-mr way.

### W2. Names (finding 2, decision 2)

A predicate reaches parquet-mr only under a name it reads as the engine means
it. Tests that fail at c1540f4: every pushed shape over a column named `a.b`,
`a b`, `"q"`, a non-ASCII name and a name differing from another only by
case, on a file the engine wrote and on one parquet-mr wrote.

### W3. The oracle: pushed against unpushed, through SQL

A property, `fuzz:parquet_pushdown_fuzz_test`, and the same check over the
vendored files in `parquet_testing_test`:

- for a file and a column, draw predicates from the column's own values and
  from its statistics' bounds: each comparison with the min, the max, a value
  between, one below and one above; NaN, both zeros, an infinity, NULL;
  `IN`, `NOT IN`, `BETWEEN`, `IS NULL`, `LIKE` with a literal prefix; `NOT` of
  each; conjunctions and disjunctions in both orders;
- bind each from SQL text, so literals take the binder's casts;
- the query over the parquet view must return the rows the same query returns
  over the file's rows held as a `MaterializedView`, which nothing can prune.

`ParquetGen` draws column names with dots, spaces and quotes, and statistics
in four states through `rewriteFooter`: parquet-mr's, the Arrow way (NaN left
out), absent, and a string bound truncated. A guard counts each state and
each predicate kind, and the cases where a row group was skipped: a soundness
check over scans that prune nothing proves nothing.

### W4. What is pushed is pushed (findings 3 and 4)

- `NOT` is translated by the engine, pushed inward to the comparison it
  negates, or left unpushed; `FilterApi.not` no longer reaches the statistics
  filter.
- A failure inside pruning is no longer silent: it fails the read under
  `transformer.verify`, and W3's property runs with it set.
- The translator takes `Expr.constant`, so a cast literal is pushed; a column
  the binder widened is pushed where the widening is exact.
- For each shape README lists as pushed, a test counts the row groups
  skipped through SQL. The same tests are the guard that W1 and W2 gave up no
  pruning they did not have to.

### W5. Our own files

The engine's writer feeds parquet-mr's statistics classes a page at a time
(plans/perf/16). W3 runs over files the engine wrote too, with NaN, both
zeros and dotted names in them, read by the engine and by parquet-mr's own
reader: what the writer puts in a footer must not make either reader drop a
row.

## Decisions for the user

1. **Float comparisons and statistics that may omit NaN.**
   - (a) Never prune `>`, `>=`, `<>` or `= NaN` on a FLOAT or DOUBLE column by
     its max; keep `<` and `<=` by its min **(recommended)**: sound for every
     writer, and the engine's order (NaN greatest, NaN equal to NaN) is
     decided.
   - (b) As (a), but prune by the max when the chunk is wholly
     dictionary-encoded and its dictionary holds no NaN, at the cost of
     reading the dictionary page. plans/perf/16 wants the same bound for
     top-n.
   - Either way, run `benchmarks/duckdb/compare.py` before and after and
     report what pruning was lost.
2. **Column names parquet-mr reads as a path.**
   - (a) A predicate on a column whose name holds a dot is not pushed
     **(recommended for now)**: sound, small, and such names are rare.
   - (b) The engine evaluates pruning itself over the footer's statistics,
     and parquet-mr's `FilterApi` leaves the scan. Larger; it also ends
     findings 3 and 4's dependence on parquet-mr's rewriter, and fits the
     reader the engine now owns.
3. **A pruning step that throws.** (a) Fails the read under
   `transformer.verify` and is counted in the scan's metrics otherwise
   **(recommended)**; (b) fails the read always.

## Decisions already made

- NaN equals NaN, -0.0 equals 0.0 and NaN sorts greatest, everywhere (memory
  note `audit-2026-10-31-decisions`); a pushed predicate obeys the same order.
- Strict SQL semantics: a predicate that cannot be pushed soundly is not
  pushed; it is never approximated.
- No reference reader on the test classpath beyond parquet-mr, which the
  build already has.

## Tests

W1 and W2's regressions, each failing at c1540f4, checked in a worktree;
`fuzz:parquet_pushdown_fuzz_test` with its campaign target and guards, and a
detection proof for each finding (the old `ordersFloatsAlike`, the old column
naming, each must fail it within the default budget); the vendored-file pass
in `parquet_testing_test`; W4's skip counts.

## Docs

README.md (Parquet: what is pushed, the float rule, names with dots, `NOT`);
docs/gotchas.md (the two wrong answers, what statistics other writers leave
out, parquet-mr reading a dotted name as a path); docs/architecture.md (the
pushdown path and where a failure to prune is counted); docs/testing.md (the
property, its guards, the vendored pass); docs/extending.md (adding a pushed
shape: its soundness case and its skip count); site/ if it quotes pushdown
numbers that move.

## Risks

- Decision 1(a) stops pruning for `price > x` on float columns; the
  polymarket job and `compare.py`'s `ob_filter_*` queries show the cost.
- A property that compares with an in-memory copy reads every file twice;
  keep its files small and its default budget modest.
- Statistics rewritten by `rewriteFooter` must still be ones a real writer
  could produce, or the property tests the generator.

## Launch prompt

Start the session on Opus 5.5 at max effort:

```bash
claude --model claude-opus-5-5 --effort max
```

In a session already open, `/model` to Opus 5.5 and `/effort max` do the same.
Then paste:

```
Read plans/testing/22-pushdown-soundness.md and implement it end-to-end.

Run on Opus 5.5 at max effort. Any agent you spawn for this plan runs on
Opus 5.5 at max effort too (the Agent tool's model "opus", effort "max").
Follow CLAUDE.md's required workflow for every commit: bazel test //... green,
the jaffle-shop example 15/15 with every validation passing, and every stale
doc updated in the same commit. One commit per finding (the two wrong answers
first, each with a test that fails at its base commit, checked in a worktree),
then the property, then W4.

Before editing, run ListAgents and git status: if another session has
uncommitted work here, develop in a scratch git worktree outside the repo
(memory note concurrent-sessions-worktree). Reproduce findings 1 and 2 with
the built jar before changing anything, and again after.

Stop and ask before: any of the three decisions the user has not taken,
dropping a pushed shape README documents, replacing parquet-mr's filter with
the engine's own (decision 2b), or a benchmark that slows past its noise.

Report: each finding before and after, the property's guard counts and
detection proofs, the row groups skipped for each documented shape before and
after, and compare.py's table before and after.
```

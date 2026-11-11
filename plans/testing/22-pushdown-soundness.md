# Plan 22: a pushed predicate answers as the unpushed one

> Status: **done** 2026-11-11 on `testing-round-4`: 20f5cef W1 (finding 1),
> a5a0859 W2 (finding 2), 9552beb W4's `NOT` and decision 3 (finding 3),
> 11f6205 W3 and W5, e9bbe1e the rest of W4 (finding 4), and the ledger with
> this file; see [Outcome](#outcome). The three decisions taken as
> recommended while the user was away (2026-11-10), not yet confirmed: 1 (a),
> 2 (a), 3 (a); 2 (b) not taken. Decision 1 cost compare.py's queries and the
> polymarket job no pruning; nothing slowed past its noise. Held: decision 2
> (a)'s cost, no pushdown on a dotted name · from the 2026-11-09 test survey, category 3 of 11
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

1. **Float comparisons and statistics that may omit NaN.** *Taken as
   recommended while the user was away (2026-11-10), not yet confirmed: (a)
   (20f5cef, `ParquetFilterTranslator.floatComparisonPushes`). What it gave up
   is in [Outcome](#outcome): `>` and `>=` on a float column against a literal
   of its own type; on the polymarket job and compare.py's queries, nothing
   they skipped.*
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
2. **Column names parquet-mr reads as a path.** *Taken as recommended while
   the user was away (2026-11-10), not yet confirmed: (a) (a5a0859,
   `ParquetFilterTranslator.reachable`); (b) not taken. parquet-mr 1.14 has no
   `FilterApi` column that takes a path as its parts, so (b), or a later
   parquet-mr, is what would let a dotted name push again.*
   - (a) A predicate on a column whose name holds a dot is not pushed
     **(recommended for now)**: sound, small, and such names are rare.
   - (b) The engine evaluates pruning itself over the footer's statistics,
     and parquet-mr's `FilterApi` leaves the scan. Larger; it also ends
     findings 3 and 4's dependence on parquet-mr's rewriter, and fits the
     reader the engine now owns.
3. **A pruning step that throws.** (a) Fails the read under
   `transformer.verify` and is counted in the scan's metrics otherwise
   **(recommended)**; (b) fails the read always. *Taken as recommended while
   the user was away (2026-11-10), not yet confirmed: (a) (9552beb,
   `ParquetReader.pruningFailuresFail` and the scan's `pruningFailures`
   counter; `fuzz:parquet_pushdown_fuzz_test` runs under it).*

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

## Outcome

Done 2026-11-11 on `testing-round-4`, from 3d8b65d: one commit a finding, the
two wrong answers first, each with `bazel test //...` green and jaffle-shop 15
of 15 at it, each tested as committed (the later work set aside):

| commit | work | what is now true |
|---|---|---|
| 20f5cef | W1, finding 1 | A float column pushes `<`, `<=` and `=` only, never against a zero or NaN (`floatComparisonPushes`, decision 1 (a)) |
| a5a0859 | W2, finding 2 | Nothing is pushed on a column whose name holds a dot (`reachable`, decision 2 (a)) |
| 9552beb | W4: finding 3, decision 3 | The translator takes a `NOT` inward itself and makes no `FilterApi.not`; a row group its statistics cannot judge fails the read under `transformer.verify`, and is read and counted in the scan's `pruningFailures` otherwise |
| 11f6205 | W3, W5 | `fuzz:parquet_pushdown_fuzz_test` and `parquet_pushdown_fuzz_campaign` (20,000 seeds a night); `ParquetGen`'s names and its four statistics states; the pass over the vendored files in `parquet_testing_test` |
| e9bbe1e | W4: finding 4 | A constant the binder made (a CAST of a literal, a negation) and a column it widened without changing a value are pushed; `parquet_pushdown_shapes_test` |
| the last commit | | this file, plans/testing/README.md and the ledger |

The order differs from the launch prompt's (the property, then W4) in one
place. The property's parquet-mr pass over the engine's files failed, before
any of W4 existed, on the translator's `not(...)` of a LIKE's prefix range
(below, finding 3), so W4's `NOT` work, with decision 3, under which the
property runs, landed before the property; the rest of W4 (finding 4), which
pushes more, landed after it, so the property guarded it (10,000 fresh seeds
green with it before it was committed).

### Findings, before and after

Each reproduced with the jar of 3d8b65d before the work and with the jar of
e9bbe1e after it.

1. **A pushed `>` or `>=` on a float column dropped NaN rows.** Before:
   `SELECT "double" FROM t WHERE "double" > 'Infinity'` over pyarrow's
   `floats.parquet` returned no row and `"double" + 0 > 'Infinity'` the NaN;
   over a group of 1.0, NaN, 4.0 with Arrow's bounds 1.0 and 4.0, `x >= 4.5`
   lost the NaN; `x <> 4.0` lost the NaN of a group whose bounds were both
   4.0. After: both queries return the NaN; the regressions
   (`ParquetExternalFormatTest.aPushedFloatComparisonKeepsTheNaNAFilesBoundsLeaveOut`,
   both float types under Arrow's statistics and parquet-mr's;
   `ParquetTestingTest.aPushedComparisonKeepsTheNaNPyarrowsBoundsLeaveOut`; the
   translator's rule) fail at 3d8b65d with the main code reverse-applied.
2. **A dotted column name lost every row.** Before, on a file the engine
   wrote: `"a.b" = 1` 0 rows, `"a.b" + 0 = 1` 1, `"a.b" IS NOT NULL` 0 of 9,
   `"a.b" < 5` 0 of 4. After: 1, 1, 9 and 4. The regressions (every pushed
   shape on `a.b`, `a b`, `"q"`, `été` and `MiXed`, written by the engine and
   by parquet-mr, through SQL against the rows in memory, every name but the
   dotted one still skipping what it rules out; and a name ending in a dot,
   which parquet-mr's split turned into the plain column beside it) fail at
   20f5cef with the main code reverse-applied. `a b`, `"q"`, a non-ASCII name
   and a name in another case than the query's were right before and are
   held to it now.
3. **`NOT` and `NOT IN` never pruned, and a failure to prune was
   swallowed.** Before: `NOT (x < 5)` skipped nothing, and a conjunction
   pruned by the order of its sides (`x >= 5 AND NOT (x < 5)` skipped what
   `NOT (x < 5) AND x >= 5` did not). Found on the way, worse: the
   translator's `not(...)` of a LIKE's prefix range, rewritten by parquet-mr's
   `LogicalInverseRewriter` as parquet-mr's own reader rewrites a filter,
   holds on fewer strings than `NOT LIKE` does: given the engine's filter for
   `NOT (c LIKE '日')` over a file the engine wrote, parquet-mr's reader
   skipped two rows the query keeps (the property's parquet-mr pass, before
   9552beb). The engine's own scan never answered wrong, since its throw was
   taken for "keep". After: the translator takes a `NOT` inward, makes no
   `not`, and pushes no LIKE under one; a pruning failure fails the read
   under verify and is counted otherwise (decision 3). The regressions fail at
   a5a0859 with the translator reverted.
4. **A literal the binder cast was never pushed.** Before and after, in the
   table below; the new translator tests and `parquet_pushdown_shapes_test`
   fail at 11f6205 with the translator reverted.

### Row groups skipped by each documented shape, before and after

`parquet_pushdown_shapes_test`'s file (three row groups: 1 to 4, 5 to 8, two
rows of NULLs; a column of each type the scan pushes on), each WHERE clause
bound from its text, the row groups skipped as the scan's metrics count them,
over the main code of 3d8b65d (before) and e9bbe1e (after). Every answer
matched the rows held in memory both times (the file holds no NaN).

| shape | before | after |
|---|---:|---:|
| `i = 2` | 2 | 2 |
| `i <> 2` | 0 | 0 |
| `i < 3` | 2 | 2 |
| `i <= 4` | 2 | 2 |
| `i > 6` | 2 | 2 |
| `i >= 5` | 2 | 2 |
| `6 < i` | 2 | 2 |
| `i < -1` | 0 | 3 |
| `big = 2` | 0 | 2 |
| `big >= 5` | 0 | 2 |
| `big < 3` | 0 | 2 |
| `'5' <= big` | 2 | 2 |
| `f < '3.5'` | 2 | 2 |
| `f <= 4` | 0 | 2 |
| `f = '6.0'` | 2 | 2 |
| `f < 3.5` | 0 | 2 |
| `d < 3.5` | 2 | 2 |
| `d <= 4` | 0 | 2 |
| `d = 6.0` | 2 | 2 |
| `d = 6` | 0 | 2 |
| `dt < '2020-01-03'` | 2 | 2 |
| `dt >= DATE '2020-02-01'` | 2 | 2 |
| `s = 'b6'` | 2 | 2 |
| `s < 'b'` | 2 | 2 |
| `s >= 'b'` | 2 | 2 |
| `b = TRUE` | 2 | 2 |
| `b <> TRUE` | 1 | 1 |
| `f > '6.0'` | 2 | 0 |
| `d >= 5.0` | 2 | 0 |
| `d <> 6.0` | 0 | 0 |
| `d > 0` | 0 | 0 |
| `i > 4.5` | 0 | 2 |
| `i < 3000000000` | 0 | 0 |
| `i BETWEEN 2 AND 3000000000` | 0 | 1 |
| `i IS NULL` | 2 | 2 |
| `i IS NOT NULL` | 1 | 1 |
| `s IS NULL` | 2 | 2 |
| `i IN (1, 3)` | 2 | 2 |
| `big IN (1, 3)` | 0 | 2 |
| `i NOT IN (1, 3)` | 0 | 0 |
| `i BETWEEN 2 AND 3` | 2 | 2 |
| `s LIKE 'b%'` | 2 | 2 |
| `s LIKE 'a_'` | 2 | 2 |
| `NOT (i < 5)` | 0 | 2 |
| `NOT (i >= 5) AND s LIKE 'a%'` | 0 | 2 |
| `i < 3 OR i > 7` | 1 | 1 |
| `i < 3 AND s LIKE 'a%'` | 2 | 2 |
| `NOT (s LIKE 'a%')` | 0 | 0 |
| `i NOT BETWEEN 1 AND 4` | 0 | 2 |

Gained: every cast literal (`big = 2`, `d = 6`, `f <= 4`), every negative
literal (`i < -1`), every exactly widened column (`i > 4.5`, `f < 3.5`), and
every `NOT` (`NOT (i < 5)`, `i NOT BETWEEN 1 AND 4`, and `NOT (i >= 5) AND s
LIKE 'a%'`, whose LIKE pruned nothing before because the `NOT` beside it threw
first). Lost, by decision 1: a float column's `>` and `>=` against a literal of
its own type (`f > '6.0'`, `d >= 5.0`, 2 groups each before, none now).

### What decision 1 cost, on real data

compare.py's `ob` and `small` suites, the base jar (3d8b65d) against the new
one (e9bbe1e) in one run, three runs each, alternating with DuckDB 2.0.0
(2026-11-11, the 8-core machine, load 8 to 15 at the start); every result
checked against DuckDB's:

| query | DuckDB | base (3d8b65d) | new (e9bbe1e) | new / DuckDB | check |
|---|---:|---:|---:|---:|---|
| `ob_count` | 0.03s+-0.25 0.03G | 0.40s+-0.01 0.16G | 0.42s+-0.01 0.17G | 12.1x | ok |
| `ob_sum_float` | 0.59s+-0.02 0.21G | 1.55s+-0.14 2.21G | 1.49s+-0.03 1.87G | 2.5x | ok |
| `ob_avg_bigint` | 0.78s+-0.01 0.29G | 2.04s+-0.02 3.71G | 2.16s+-0.06 4.08G | 2.8x | ok |
| `ob_filter_num` | 0.63s+-0.03 0.25G | 1.94s+-0.06 3.14G | 1.73s+-0.11 2.70G | 2.7x | ok |
| `ob_filter_str` | 0.29s+-0.01 0.04G | 1.39s+-0.04 0.57G | 1.38s+-0.06 0.63G | 4.8x | ok |
| `ob_like` | 0.06s+-0.01 0.04G | 0.81s+-0.05 0.32G | 0.80s+-0.05 0.33G | 14.0x | ok |
| `ob_case_sum` | 0.97s+-0.02 0.25G | 3.17s+-0.66 3.81G | 3.23s+-0.04 3.73G | 3.3x | ok |
| `ob_gb_side` | 0.85s+-0.01 0.21G | 2.70s+-0.09 1.67G | 2.63s+-0.03 1.50G | 3.1x | ok |
| `ob_gb_hour` | 1.23s+-0.04 0.27G | 2.55s+-0.03 2.60G | 2.55s+-0.04 2.45G | 2.1x | ok |
| `ob_gb_market` | 0.93s+-0.02 0.17G | 2.29s+-0.03 1.62G | 2.23s+-0.05 1.63G | 2.4x | ok |
| `ob_summary` | 3.21s+-0.07 0.64G | 7.14s+-0.43 4.17G | 6.70s+-0.18 4.27G | 2.1x | ok |
| `ob_count_distinct` | 0.30s+-0.05 0.09G | 1.20s+-0.01 0.90G | 1.21s+-0.03 0.93G | 4.0x | ok |
| `ob_topn` | 0.22s+-0.01 0.32G | 2.27s+-0.14 3.98G | 2.39s+-0.08 3.88G | 10.7x | ok |
| `ob_join_mk` | 0.74s+-0.00 0.10G | 2.97s+-0.07 0.95G | 2.92s+-0.08 0.94G | 4.0x | ok |
| `ob_copy_filter` | 2.39s+-0.42 4.27G | 2.69s+-0.02 2.99G | 2.70s+-0.03 3.44G | 1.1x | ok |
| `tr_gb` | 0.05s+-0.01 0.09G | 0.75s+-0.01 0.24G | 0.73s+-0.00 0.25G | 15.2x | ok |
| `tr_window` | 0.39s+-0.00 1.12G | 1.18s+-0.01 0.56G | 1.13s+-0.02 0.55G | 2.9x | ok |
| `tr_sort_copy` | 0.47s+-0.02 1.76G | 1.75s+-0.01 0.90G | 1.76s+-0.08 0.91G | 3.7x | ok |
| `tr_print_csv` | 4.15s+-0.03 1.24G | 2.58s+-0.05 0.22G | 2.52s+-0.11 0.19G | 0.6x | not compared |
| `tr_join_mk` | 0.05s+-0.00 0.09G | 0.83s+-0.03 0.27G | 0.82s+-0.01 0.28G | 15.3x | ok |
| `ft_self_join` | 0.19s+-0.01 0.78G | 1.15s+-0.05 1.17G | 1.14s+-0.05 1.17G | 5.9x | ok |

Each cell is the median wall time, its spread (half the range) and the peak RSS.

Nothing moved past its noise: the two filters that pushed more are faster
(`ob_filter_num`, `ob_summary`), and the two that moved up 0.1 s read no WHERE
clause these changes touch. The row groups each filter skips, from the scan's
metrics (`Skips`, a scratch harness over each jar): on the orderbook day's 324
groups, `change_price > '0.99'` was pushed before and skipped none (every
group spans the prices), and is not pushed now; `change_size < 100` and
`best_bid <= 1` are pushed now and skip none; `market_id LIKE '0xab%'` skips
298 and `'0x1%'` 277, before and after. Polymarket's `stg_orderbook` filter
over the 21 days reads 110 groups and skips 5,441, before and after. So
decision 1 cost these workloads no pruning: none of them pushed a float
column's `>` that skipped anything. The polymarket job, the two jars
interleaved three times each: 18.7, 23.6 and 23.8 s before, 17.3, 19.8 and
20.7 s after, the same 14 Succeeded, 2 ValidationFailed and 1 Skipped tasks
and the same rows in every task. `tools/checks/checks run examples`: polymarket
23 and 14 s at a5a0859, 28 and 19 s at e9bbe1e (the page cache and load
decide; the interleaved runs above are the comparison).

### The property

`fuzz:parquet_pushdown_fuzz_test`, 150 seeds by default under
`-Dtransformer.verify=true`, about 12 s. Guards at e9bbe1e: over 3,000
generated cases the statistics states written 1,000,
Arrow 770, truncated 564 and absent 507 of the parquet-mr cases, the engine's
writer 893 cases; names plain 2,577, with a dot 1,304, ending in one 719 (151
of them the plain column beside it with the dot), with a space 420, a quote
379, past ASCII 372, in capitals 366; comparisons 2,693, IS NULL 1,685, AND
1,362, OR 1,355, BETWEEN 909, NOT 851, IN 769, NOT IN 560, NOT BETWEEN 438,
LIKE 175, NOT LIKE 67; literals at a type's ends 1,836, held 1,411, the maximum
1,018, the minimum 1,001, between 835, below 791, above 772, NULL 638, an
infinity 205, NaN 108, 0.0 106, -0.0 104; finding 1's shape (an Arrow file's
float column holding NaN under `>`, `>=` or `<>`) 45 and finding 2's (a
predicate on a dotted name) 1,078; over 120 real cases, 460 queries, 157 pushed, 66
skipping a row group (written 17, Arrow 17, truncated 16, absent 14 by the
states their globs hold, the engine's files 23), 9 refused by the binder, and
40 to 44 parquet-mr reads of the engine's files (by configuration). Detection, each within the default
150 seeds: with the float rule of 3d8b65d it fails at seed 125 (`0.10000000000000002
<= "c1"` over Arrow's statistics of 0.1 and NaN counts 0 rows, not 1); with
every dotted name pushed, at seed 15 (`"c1."` loses the one row that
matches). Campaign blocks: 2,000 seeds at 1000000 found a name the generator
gave two columns (`c0.` from both column 0 and column 1), fixed before it
landed; 2,000 at 1000000 green after; 10,000 at 2000000 green in 275 s
(27.5 s a thousand, so 20,000 a night); 10,000 at 3000000 green with W4's
widened pushes. The vendored pass: 727 queries over the 84 files that read,
501 pushed, 121 skipping, none refused, about 4 s.

### Runs

- `bazel test //...` at every commit, each as committed: 104 of 104 at
  20f5cef, a5a0859 and 9552beb, 105 at 11f6205 (the new property), 106 at
  e9bbe1e (the shapes test); e9bbe1e's first run was red on bytecode rule R2
  (`narrowed` compared a float with a double raw), fixed before the commit
  with `Ops.floatCompare`. Jaffle-shop's deploy jar 15 of 15, Job SUCCEEDED,
  at every commit.
- `tools/checks/checks run` at e9bbe1e on a clean tree, 12 of 12 green:
  default 330 s, batch1 349, batch2 300, sharded 301, serial 300, zone 275,
  hashzero 365, verify 291, leaks 285, chaos 331, each configuration's worst
  target 40 to 70% of its limit (batch1's `slt_test`); `campaign:parquet`
  15,000 seeds at 20261111000000 in 615 s and `campaign:parquet_pushdown`
  20,000 at 20261111000000 in 556 s. `examples` at a5a0859 twice (polymarket
  23 and 14 s) and at e9bbe1e twice (28 and 19 s). Every run is a line of
  `tools/checks/ledger.tsv`, committed with this file.
- Under `--config=verify` by hand at 9552beb: `parquet_external_format_test`
  and `parquet_filter_translator_test`, decision 3's test taking its verify
  branch.

### Held, and Claude's own calls

- Decision 2 (a)'s cost: no predicate pushes on a dotted name. parquet-mr
  1.14's `FilterApi` takes a column only as dotted text; decision 2 (b), or a
  parquet-mr whose `FilterApi` takes a path's parts, would let one push.
- Calls made without asking, none changing an answer: a negative literal
  (`-5`, which binds as a minus over 5) is a constant to the translator, as a
  CAST of one is, though the plan names only casts; the "string bound
  truncated" state is parquet-mr's own `withStatisticsTruncateLength`, a real
  writer's truncation, rather than a footer rewrite; Arrow's statistics are
  emulated after Arrow's `CleanStatistic` (NaN left out, the zeros widened,
  none for a chunk of NaNs); W4 split around W3, as above.
- Latent, not reached: `ParquetPartitionIterator` built with its default
  `endRowGroup` and a pushed filter reads past the footer's last group (an
  `IndexOutOfBoundsException`); the reader always passes the range, and only
  a test building the iterator by hand meets it.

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

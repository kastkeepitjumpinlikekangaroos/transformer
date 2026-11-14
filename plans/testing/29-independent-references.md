# Plan 29: a reference the engine is not

> Status: **done** 2026-11-14 on `testing-round-4` (85fb969, 32f3971, 9e5e122,
> ef832c9, 127eaa4, 318f23a, 83e4daf, then b702579, df7406d, ac8b2df,
> e60f2c3, a7605cf and the ledger; both decisions taken as recommended while
> the user was away (2026-11-10), not yet confirmed; each oracle proved by a
> defect written in for it; no wrong answer found; the held finding T1 shows
> at two more edges; the eleven configurations, the campaigns at a fresh
> seed, the 20,000-seed probes and the examples green, see Outcome) · from
> the 2026-11-09 test survey, category 8 of 11
> (a reference where the engine is compared only with itself, part 2: values)
> · Effort: 1-2 weeks · Risk: low (test oracles; a defect one finds is fixed
> on its own) · Depends on: [21](21-metamorphic-constants.md) (windows and
> sorts that span chunks); shares the fuzz generators with
> [27](27-vector-representations.md) · Run on: Opus 5.5 at max effort (see
> [Launch prompt](#launch-prompt))

## Why

Most of the suite's oracles compare the engine with itself: one mode with
another, the row path with the vector path, a query with its rewrite. Such a
check is blind to anything both sides share. The survey found six places
where both sides share nearly everything, so that an answer is held to
nothing outside the code that made it.

Rigger and Su's pivoted query synthesis (OSDI 2020) is the standard remedy
for filters and joins: pick a row, build a condition that is true for it by
evaluating the condition on that row alone, and require the row in the
answer. The same idea, a small reference written from the definition, serves
windows, operators and counters.

### Findings

From the survey's audits (2026-11-09):

1. **Operators have no value table.** `comparisons.txt`, `branches.txt` and
   `arithmetic.txt` hold types "read off the bound plan, with no data"
   (`sql/plan/CoercionMatrix.scala:19-21`). Values are tabulated for CAST and
   the catalog's functions only. The values of `= < + - * / ||`, AND, OR,
   NOT, IN, BETWEEN, LIKE, IS NULL and CASE rest on `eval` agreeing with
   `evalVec`, and the two share `Ops.floatCompare`, `stringCompare`,
   `Integers.*`, `Decimals.arith`, `resultType` and `fit`, `Casts.cast`, the
   LIKE regex, and every function body (`Funcs.scala:359-533`).
2. **A window's own sorter has no reference order.** `NameSorter`
   (`sql/exec/SortExec.scala:580-636`), the long-prefix path for integer,
   date, timestamp, boolean and float keys, is named by no test.
   `WindowFrames` checks aggregates over one numeric ORDER BY key against a
   set-based reference (`fuzz/oracle/WindowFrames.scala:67-132`).
   `ROW_NUMBER`, `RANK`, `DENSE_RANK`, `LAG`, `LEAD`, several keys, and
   string, date or boolean keys are compared engine against engine only
   (`WindowCrossCheck.scala:106-128`, tables of 0 to 24 rows, `:45`). No
   window test exceeds 5,000 rows.
3. **`AggDecomposition` never merges.** Its header and `:133` say it drives
   `MinMaxState.merge`; both its sides run on `mc.env.catalog()`
   (`AggDecomposition.scala:96-97`), one partition of one batch
   (`MetaQueryGen.scala:93`, `DataGen.scala:64-65`), in the default target and
   the sharded one. Under spill it writes one run and folds it into an empty
   map, a restore. The default suite never runs COVAR's or CORR's merge into
   an empty state (`AggregateExec.scala:2008, 2062-2063`); a probe of that
   case answered right.
4. **The sharded JVM has no check of key equality from outside.**
   `fuzzKeyEquality` runs only in `ModeDifferentialFuzzTest.scala:121`, with
   the sharding gates closed. `sharded_mode_fuzz_test` runs five relations
   (`ShardedModeFuzzTest.scala:138-183`), each comparing sharded with
   sharded. `exchange_exec_test` co-locates int, string, binary and decimal
   keys, no float zeros or NaN, and its `aBatchsShardsAreTheShardsOfItsRows`
   (`:237`) compares two functions that both go through `floatKeyBits`. By
   reading, dropping the float canonicalisation at
   `HashPartitioner.scala:110, 112, 164, 165` would split a `0.0` and `-0.0`
   group across shards and fail nothing.
5. **Metrics are held to nothing.** The fuzzers take a query's metrics
   snapshot and drop it (`ModeDifferential.scala:85-87`,
   `MetaModeDifferential.scala:50`, `slt/Runner.scala:432`), and `rowsIn`
   equals `rowsOut` by construction (`core/metrics/MeteredIterator.scala:73-74`).
6. **No exact oracle for a dropped row.** TLP, NoREC and the mode relations
   are all metamorphic: a filter or a join that drops the same row on both
   sides of a relation passes each.
7. **`JoinOrder` never runs alone.** The slt modes are no optimizer, filter
   pushdown only, projection pushdown only, and all (`slt/Modes.scala:51-57,
   109-111`). With filter pushdown always first, `JoinOrder`'s remap of a
   `LogicalFilter` (`sql/plan/JoinOrder.scala:91-93`) meets column-reading
   predicates only above outer joins (inferred).
8. **Nothing compares a cardinality estimate with the rows that came.**
   `LogicalPlanCardinalityTest` holds constants and CERT holds monotonicity;
   the estimate decides the nested-loop guard's refusals.

## What exists now

- The semantics tables (`src/test/semantics/`, nine files) and their
  `--update` flow; `ExactIntegers` and `floatCompareIsOneTotalOrder` as
  references outside `Ops`.
- `WindowFrames`' set-based reference; `JoinTruth`'s answers computed outside
  the engine from a split wide table.
- `RowOracle`, the canonical comparison of two answers.
- `KeyEquality`, which holds every keyed operator to `=` in the unsharded JVM.

## What to build

### W1. Pivot rows (finding 6)

`fuzz/oracle/Pivot.scala` and a property in `metamorphic_fuzz_test`:

- draw a table and a pivot row; draw a predicate over the table with
  `ExprGen`; evaluate it on the pivot row alone, by the row evaluator, and
  rectify it to hold (`p`, `NOT p` or `p IS NULL`);
- `SELECT * FROM t WHERE p'` must contain the pivot row, under every layout
  and with the filter pushed into a parquet scan (plan 22's ground);
- for a join, a pivot row from each side and an ON condition rectified for
  the pair: the joined pair must be in the answer of every join kind that
  keeps it, on every join path `ForcedPlans` can spell.

The row evaluator is the reference; it shares kernels with the vector path,
so this catches a row dropped by a filter, a pushdown, a join or an exchange,
not a kernel wrong on both paths. W2 covers that side.

### W2. A value table for operators (finding 1)

`src/test/semantics/operators.txt`: each operator over every pair of operand
kinds its typing table admits, over the cross product of their edge values,
as column and column, column and literal, literal and column. Each cell is
checked three ways, as the other tables are (`eval`, `evalVec` on one row,
`evalVec` on a column), and the file is generated and read by diff. For the
cells where a reference outside `Ops` is cheap, the test computes one and
compares: exact integer and decimal arithmetic through `BigInteger` and
`BigDecimal` under the documented result types, comparison through a total
order written in the test, three-valued logic from its truth table.

### W3. Windows by definition (finding 2)

A reference for `ROW_NUMBER`, `RANK`, `DENSE_RANK`, `LAG` and `LEAD` written
from their definitions over a list of rows sorted by a comparator in the
test, as `WindowFrames` has for aggregates: over `DataGen` tables of every
key type, one to three keys, both directions, NULLS FIRST and LAST, with and
without PARTITION BY, at plan 21's small chunk sizes so partitions cross
chunks and batches. Where ties make an answer one of several (a `ROW_NUMBER`
among peers), the reference checks membership of the legal set, not equality.

### W4. Aggregates that merge (finding 3)

`AggDecomposition`'s grouped side runs over the three layouts
`MetaModeDifferential` uses and under spill at a drawn threshold, so states
merge across partitions, batches and runs; it adds AVG of integers, COUNT_IF,
and VAR and STDDEV of INT and DECIMAL, all exact. A guard counts a merge into
an empty state and a merge of two non-empty ones for each aggregate.

### W5. Key equality where rows move (finding 4)

`fuzzKeyEquality` joins `sharded_mode_fuzz_test`; float keys with both zeros
and NaN join `exchange_exec_test`'s `collocatesEqualKeysInOneShard`. The
detection proof is finding 4's own sabotage: the canonicalisation dropped at
`HashPartitioner.scala:110-112` must fail the sharded target.

### W6. Counters against the rows (finding 5)

In every metrics mode: the root operator's `rowsOut` is the number of rows
returned; a scan's is the rows its view holds; a filter's is at most its
input's; a join's and an aggregate's match a count the test takes from the
answer. Under sharding, spill and a LIMIT that stops early, the same.

### W7. `JoinOrder` alone, and estimates in view (findings 7 and 8)

An slt mode with `JoinOrder` as the only pass, and leave-one-out modes for
the three passes. A report, not a gate, in `tools/checks`: for the TPC-H
scripts and the generated corpus, each plan node's estimate beside the rows
it produced, and the largest ratios.

## Decisions for the user

1. **What `operators.txt` is checked against.**
   - (a) The three-way check, a reference in the test for exact arithmetic,
     comparison and logic, and the diff read by a person for the rest
     **(recommended)**. **Taken as recommended while the user was away
     (2026-11-10), not yet confirmed.** No PostgreSQL or DuckDB run.
   - (b) As (a), and a sample of cells run through PostgreSQL and DuckDB
     offline and kept where the two agree, as the agreed corpus was made.
2. **How large the pivot property is in the default suite.** (a) A budget
   like `fuzzTlp`'s, the rest in its campaign **(recommended)**; (b) larger,
   with `metamorphic_fuzz_test` split first (plan 20, W5). **(a) taken as
   recommended while the user was away (2026-11-10), not yet confirmed.**

## Decisions already made

- No reference database on the test classpath; answers from other engines
  come as data made offline (plans/testing/README.md, "Design decisions").
- Float results are compared with a tolerance only where an order-dependent
  sum is in play; exact types are compared exactly (`RowOracle`).
- The sharding gates are read once a JVM, so sharded checks live in their own
  targets.

## Tests

`fuzzPivot` and `fuzzPivotJoin` with guards (a pivot in a filter that was
pushed, in each join kind and on each join path); `operators.txt`;
`fuzz/oracle/WindowReference` in the window properties; the widened
`AggDecomposition`; the sharded key-equality property; the counter checks in
the metrics modes; the two families of slt modes. A detection proof each: a
filter that drops a row with a NULL operand; a comparison kernel off by one;
a rank that restarts across a chunk; a merge that drops the right side's
count; the canonicalisation dropped; a counter that counts batches.

## Docs

docs/testing.md (each new oracle with what it is independent of and what it
shares; the new table; the new slt modes); docs/architecture.md (the counter
semantics W6 pins); docs/conventions.md (a new operator names the reference
its answers are held to); docs/extending.md (a new window function: its line
in the reference; a new operator: its rows in `operators.txt`);
docs/gotchas.md (what the engine-against-engine checks could not see).

## Risks

- A reference written from the definition can share a misreading with the
  engine; the Postgres ports and the agreed corpus are the outside check on
  the reference itself.
- New slt modes and properties add time to the two targets plan 20 found near
  their limit: split first.
- A value table over a cross product of edges is large; cut it by kind pair,
  not by sampling values at random, so a diff stays readable.

## Launch prompt

Start the session on Opus 5.5 at max effort:

```bash
claude --model claude-opus-5-5 --effort max
```

In a session already open, `/model` to Opus 5.5 and `/effort max` do the same.
Then paste:

```
Read plans/testing/29-independent-references.md and implement it end-to-end.
Plan 21 is better landed first (sorts and windows that span chunks at small
sizes); if it has not, draw larger tables for W3 and say so.

Run on Opus 5.5 at max effort. Any agent you spawn for this plan runs on
Opus 5.5 at max effort too (the Agent tool's model "opus", effort "max").
Follow CLAUDE.md's required workflow for every commit: bazel test //... green,
the jaffle-shop example 15/15 with every validation passing, and every stale
doc updated in the same commit. One commit per oracle, each with its guards
and a detection proof run against the base commit in a worktree; a defect an
oracle finds is fixed in its own commit with a failing-first test.

Before editing, run ListAgents and git status: if another session has
uncommitted work here, develop in a scratch git worktree outside the repo
(memory note concurrent-sessions-worktree). Probe 20000 seeds or more of every
property you add or widen, and re-measure the older guards of each property
you touch.

Stop and ask before: either decision the user has not taken, a defect whose
fix is a choice of semantics, or adding time to a target that is already past
half its timeout.

Report: each oracle's guard counts and detection proof, every defect found
with its seed, the estimate report's largest ratios, and each touched
target's time before and after.
```

## Outcome

Done 2026-11-14 on `testing-round-4`, base d4c3221, in seven commits, one a
workstream, five the last checks called for, and the ledger's: 85fb969 (W5),
32f3971 (W6), 9e5e122 (W4), ef832c9 (W3), 127eaa4 (W1), 318f23a (W2),
83e4daf (W7); b702579 (`AggMerges` counts only while a test turns counting
on), df7406d (the properties tally their cases as they run), ac8b2df and
e60f2c3 (the pivot guard where the sharding gates are open; ac8b2df alone
does not compile, a name it reused, which e60f2c3 renames), a7605cf (the
merge guard stops once its floors are met; `metamorphic_fuzz_test` in ten
shards). Each oracle was proved by a defect written into src/main for it, in
place, the file restored after (`git diff --stat -- src/main` checked each
time). No oracle found a wrong answer of the engine; the decision-1 reading
of `operators.txt` found the held finding T1 of plans/testing/16 at two more
edges, recorded beside it.

**W5, key equality where rows move.** `sharded_mode_fuzz_test` runs
`fuzzKeyEquality` under its open gates (the join shuffles both sides; GROUP
BY, DISTINCT, UNION and PARTITION BY run a shard each);
`keyEqualityMovesEqualKeysOfOtherBits`: 592 of 2,000 cases hold two keys `=`
calls equal whose bits differ (floor 190), and the join and GROUP BY plan
four shards. `collocatesEqualKeysInOneShard` holds DOUBLE and FLOAT keys of
both zeros and three NaN payloads over 3, 5, 8 and 12 shards. Proof:
`HashPartitioner` hashing floats by their raw bits fails the sharded
property at seed 2 (a UNION makes two groups of NaN) and the exchange test at
3 shards; the unsharded property passes it.

**W6, counters against the rows.** `oracle/Counters` runs a metrics mode's
query step by step as `SqlEngine` runs a measured one, walks the snapshot
beside the plan, and holds each operator: the root's `rowsOut` is the rows
returned; a scan's its view's; a filter's at most its input's; a projection,
sort, window and exchange emit what they read; an aggregate's and a
DISTINCT's `groupCount` is its `rowsOut`; a join's build and probe counts
are its sides'; a LIMIT's the fewer of its count and what it read; below a
LIMIT an equality is at most (architecture §2d states it all). Every metrics
mode of `ModeDifferential` and `MetaModeDifferential` (sharded too) answers
through it; the slt `metrics` mode holds the operators by their names.
`fuzzCountersUnderALimit` (both JVMs): the generators' queries under a LIMIT
of 0 to 7 rows. Guards: every operator kind over 400 seeds of each generator
(`GlobalLimitExec` the fewest at 108; scans 2,687, joins 1,475, read in part
108; floors 30); sharded, 985 exchanges over 200 seeds (floor 300). Proof:
counting a batch as one row fails `fuzzModeDifferential` and the LIMIT
property at seed 0 and `fuzzModeAgreement` at seed 2, in both JVMs.
`rowsIn` stays the rows emitted, as before, and is documented so.

**W4, aggregates that merge.** `AggDecomposition`'s grouped side runs over
one partition of one batch, the three layouts `MetaModeDifferential` uses
and spill at the case's threshold; `COUNT_IF` re-aggregates with `SUM`; the
exact `AVG` of integers and decimals and `VAR_SAMP`, `VAR_POP`,
`STDDEV_SAMP` and `STDDEV_POP` of INT, BIGINT and DECIMAL are checked a
group at a time and globally, bit for bit, against one partition of one
batch. `sql/exec/AggMerges` (test-read, as `Kernels`) counts every merge by
state class, into an empty state (`AggState.holdsNone`) and of two:
`aggDecompositionMergesEveryAggregateBothWays` over 400 seeds, into none
from 6 (`DecimalSumState`) to 146 (`CountIfState`), of two from 171 to
4,668, floor 2; it stops drawing once every floor is met (seed 286), since
counts only grow. Proof: an `IntegerAvgState.merge` dropping the right side's
count fails it at seed 1 in both JVMs (and `fuzzModeDifferential` at seed
13).

**W3, windows by definition.** `oracle/WindowReference` holds `ROW_NUMBER`,
`RANK`, `DENSE_RANK`, `LAG` and `LEAD` to their definitions over a
comparator written in the test, every key type, one to three keys, either
direction and NULL placement, with and without PARTITION BY, at
`DataGen.ChunkRows`' chunks, in four layouts and under spill; `ROW_NUMBER`
checked for membership of the legal set, `LAG`/`LEAD` by the query's own
`ROW_NUMBER` over the same window. Guard over 4,000 seeds: every type the
first key on 378 to 433, each function on 522 to 1,016, all 300 cases run.
Proof: a RANK restarting at a chunk's first row fails it at seed 0 (and
`fuzzKeyEquality`'s RANK count), where `fuzzWindowCrossCheck` passes.

**W1, pivot rows.** `oracle/Pivot`: an `ExprGen` condition
(`ExprGen.generatePredicate`, a stream of its own) printed, bound and
evaluated on a chosen row by the row evaluator, rectified to hold, and the
row required from every layout and from a parquet file whose scan takes a
comparison drawn beside the condition; for joins, a pair and a rectified
ON condition, the pair required from inner, left, right, full and cross
joins with the optimizer on and on every `ForcedPlans` path. Decision 2 (a):
`fuzzPivot` 80 seeds and `fuzzPivotJoin` 20 in the default suite, the rest
in the campaign. Guard over 300 and 45 seeds: 276 checked, each
rectification 71 to 104, in a pushed filter 127 with row groups skipped 40,
27 pairs, 18 hashed on keys, each kind 351 times, each path 72 to 144.
Proof: a filter dropping a row with a NULL operand fails `fuzzPivot` at seed
1 (and TLP and NoREC at seed 4).

**W2, a value table for operators.** `src/test/semantics/operators.txt`
(`OperatorTable`, 12,458 lines): `= < + - * / %`, `||`, AND, OR, NOT, IS
NULL, IN, BETWEEN, LIKE and CASE over the pairs of kinds the coercion tables
admit, cut by kind pair, each cell three forms where both operands are
columns, each form three ways. Decision 1 (a): 11,592 cells held to
references in the test (exact integer and decimal arithmetic, IEEE
arithmetic, a total order, three-valued logic, a LIKE matcher); the 814 no
reference reaches read by hand, every one by the documented rules, showing
T1 at two more edges. Proof: the integer kernel for a constant reading `<`
as `<=` fails it in 31 cells.

**W7, JoinOrder alone, and estimates in view.** `slt_passes_test` (four
shards) runs every script under `JoinOrder` alone and each pass left out;
`join/order.test` reaches `JoinOrder`'s filter remap, which the corpus did
not: with the remap dropped, `join-order-only` fails two of its queries and
every mode of `slt_test` passes. `bazel run //tools/checks:estimates`: each
plan node's estimate beside its rows; its first report put 57% of joins
within two times and TPC-H's at line 285 at 3,003 times (6,005 for 1).

**Targets' times.** `metamorphic_fuzz_test` split from two shards to five
before the additions (192 to 203 s of 300 under batch1 in two,
plans/testing/27); in five, in the default suite at loads of 16 to 35, its
slowest shard 66 s before W1 and 97 to 136 s after, and 238 s under
`--config=chaos` at a load of 40 to 48, where each of the merge guard's
hundred queries a case sleeps at its handoffs (the guard 111 s alone at a
load of 3); with the guard stopping once its floors are met, in ten shards
the slowest 99 s under chaos at a load of 3 to 7. `mode_differential_fuzz_test`
from two to four once W6's guard took one of two to 176 s at a load of 23;
under batch1 alone at a load of 6 to 9, 11 to 59 s. `slt_test` unchanged but
for the names-only counter check of its metrics mode; the new modes run in
`slt_passes_test`, 26 to 28 s a shard. `sharded_mode_fuzz_test` 6 to 46 s.
`semantics_tables_test` 5 s alone. Campaigns at 1,000 seeds alone:
metamorphic 32 s (22 before), sharded_mode 29 s (19), so their nightly
counts are 20,000 each (25,000 and 30,000 before); the heavy properties take
a share of a campaign's count (`Props.seedShareOr`).

**The last checks**, one at a time, each time beside the one-minute load at
its start and end, a ledger line each, each at the commit then at HEAD. At
df7406d: the default suite green in 468 s (loads 16 and 21; slowest
`metamorphic_fuzz_test`, 156 s of 300) and jaffle-shop 15 of 15; the
campaigns at seed 20261114290000 at their nightly counts, metamorphic 751 s
(21 and 2), sharded_mode 452 s (2 and 3) and mode_differential 669 s
(3 and 3), green; batch1 474 s (3 and 25), batch2 462 s (25 and 21) and
serial 452 s (24 and 22, `slt_test` 173 s), green; sharded red in 443 s
(21 and 24), the pivot guard expecting a keyed join broadcast where the open
gates run it a shard each (ac8b2df). At ac8b2df, zone (388 s, 22 and 32) and
hashzero (518 s, 32 and 24) red, not building (e60f2c3). At e60f2c3: verify
440 s (24 and 58), leaks 462 s (58 and 27), chaos 488 s (27 and 41,
`metamorphic_fuzz_test` 238 s), metamorphic 436 s (41 and 57), scramble
444 s (57 and 39) and metamorphic at seed 291114 436 s (39 and 31), green,
and the probes and examples below. At a7605cf, after the fixes: the default
suite green in 448 s (6 and 30; slowest `frontend_fuzz_test`, 127 s) and
jaffle-shop 15 of 15; sharded 478 s (28 and 17), zone 452 s (17 and 28),
hashzero 550 s (28 and 8), chaos 489 s (8 and 12), batch1 512 s (12 and 21),
leaks 456 s (21 and 23) and serial 457 s (23 and 24), all green.
`metamorphic_fuzz_test`'s slowest shard took 74 to 133 s (chaos). The
nearest any target came to its timeout was `slt_test`, 180 s under chaos,
179 s under serial and 157 s under batch1, each shard set by one script more
shards cannot split (`agreed/outer_join.test` 112 s under chaos,
`postgres/window.test` 139 s under serial, `tpch/tpch.test` 128 s under
batch1): the finding plans/testing/20 held (fewer test JVMs at once). This
plan changed `slt_test`'s work only by the names-only counter check.

**Probes to 20,000 seeds** at seed 20261114295000 (`FUZZ_SEEDS` times the
property's share), at e60f2c3, all green. `fuzzPivot`, 505 s (loads 31 and 3): 17,597
conditions checked, rectified `p` 6,640, `NOT p` 6,317 and `p IS NULL`
4,640, in a pushed filter 8,993 with row groups skipped 2,875; refused at
bind 638 (3.2%), failing on the pivot 659, holding a BINARY no SQL writes
1,106. `fuzzPivotJoin`, 1,606 s (3 and 3): 12,587 pairs checked, 7,340
hashed on keys, 6,115 with no rows, inner, left, right and full each
holding its pair 163,224 times and cross 12,552; refused 352 (1.8%),
failing on the pivot 359, unprintable 587. `fuzzAggDecomposition`, 491 s
(3 and 3): 20,000 held; merges into none and of two from `DecimalSumState`
269 and 11,258 to `MinMaxState` 5,414 and 223,970. Sharded,
`fuzzAggDecomposition` 521 s (3 and 3) and `fuzzKeyEquality` 763 s (3 and
3): 5,909 cases of equal keys of other bits, 14,091 of keys of one bits
each. `fuzzCountersUnderALimit`, 94 s (3 and 3): every operator kind,
`GlobalLimitExec` 5,971, scans read whole 72,182 and in part under a LIMIT
5,770, joins 53,647. `fuzzModeDifferential` 8,000 more, 104 s (3 and 3):
7,945 agreed, 55 refused at bind, each a CASE, COALESCE, IF, GREATEST or
LEAST over decimals of two scales (plans/testing/09's rule). The examples
twice in a row, polymarket 24 s and 21 s (loads 3 to 13).

**`AggMerges`' cost.** As 9e5e122 landed it counted every merge, a
`ClassValue` lookup and a `LongAdder` add per state. Polymarket,
interleaved with a jar of the commit before at loads of 2 to 20: 16.6,
16.2 and 17.6 s against 22.9, 17.3 and 17.0, within noise; its queries
merge few states. A GROUP BY of 981,823 groups over 4,000,000 rows of eight
CSV files, five aggregates: 1.65 to 1.72 s against 1.44 to 1.52 at a load
of 13, 13% slower. b702579 counts only while a test sets
`AggMerges.counting`, read once a merge site: 1.44 to 1.46 s against 1.46
to 1.48 at a load of 5 (each side's first run, 1.87 and 1.75, left out),
and polymarket 14.2, 17.1 and 15.4 s against 14.8, 15.7 and 17.8 at loads
of 5 to 16. `aggMergesCountOnlyWhileCounting` holds the switch.

**Held for the user.** Nothing new of the engine. T1 (plans/testing/16)
shows at two more edges, in `operators.txt` and docs/gotchas.md: a float
column beside a DECIMAL column fails on NaN and the infinities even where
the DECIMAL is NULL, and a DECIMAL written in the query beside a FLOAT
compares as a DOUBLE, so FLOAT 2.7 and DECIMAL 2.7 are equal as two columns
and not with the decimal written.

**Claude's own calls.** Counters runs the metrics modes' queries step by
step, as `SqlEngine.executeMeasured` does, to pair the snapshot with the
plan, and keeps `rowsIn`'s meaning; `AggMerges` is a counter in src/main,
read only by tests; the exact aggregates are held a group at a time rather
than re-aggregated; W3 and W1 live in `metamorphic_fuzz_test`, split first;
the pivot's condition is re-bound from its printed text and evaluated by
the row evaluator of the bound tree; a pushable comparison is drawn beside
it so a parquet scan takes a filter; `operators.txt` writes each cell in
three forms and requires them to agree only over one type; its STRING edges
are cut to ten texts; `slt_passes_test` and the estimate report are targets
of their own; `join/order.test` was added when the corpus missed the remap;
the metamorphic and sharded campaigns' nightly counts were lowered;
`AggMerges` counts only while a test turns counting on, rather than always;
the merge guard stops once its floors are met; `metamorphic_fuzz_test` in
ten shards.

**Left undone.** Nothing.

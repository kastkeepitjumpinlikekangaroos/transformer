# Plan 29: a reference the engine is not

> Status: **not started** · from the 2026-11-09 test survey, category 8 of 11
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
     **(recommended)**.
   - (b) As (a), and a sample of cells run through PostgreSQL and DuckDB
     offline and kept where the two agree, as the agreed corpus was made.
2. **How large the pivot property is in the default suite.** (a) A budget
   like `fuzzTlp`'s, the rest in its campaign **(recommended)**; (b) larger,
   with `metamorphic_fuzz_test` split first (plan 20, W5).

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

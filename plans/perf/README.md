# Performance plans — index and status

Sixteen plans covering transformer's performance workstream. Each plan is
self-contained: read the file, and if it still has open work, the launch
prompt at the bottom of that file says how to pick it up.

**Most of this workstream has shipped.** Ten of the first twelve plans
are landed — five of them (01, 02, 09, 10, 11) with nothing at all left,
plan 01's optional Phase 3 superseded by plan 15, the other five with one
optional, evidence-gated phase still open. Plan 06 is partial exactly as its
own file describes, and plan 08 is deliberately unstarted pending profiler
evidence. Plans 13-15 were written 2026-11-01, after `transformer query`
over the polymarket files found what a 2 GB heap cannot do and how far it
trails DuckDB. All three landed 2026-11-03 in overnight runs (14 but for one
part held for the user; 15 but for its gated Phase 6, whose gate was not
met). Read the status column
before starting anything here — the standing failure mode for this
directory is a session re-implementing work that already exists and is
covered by tests.

## Status table

Verified against `src/main` on 2026-09-06; rows 01 and 08 rechecked, and
13-15 added, on 2026-11-01; rows 01, 08, 13, 14 and 15 rechecked on
2026-11-03.

| # | Plan | Status | Evidence |
|---|------|--------|----------|
| [01](01-kway-merge-sortexec.md) | K-way merge in SortExec | done; Phase 3 superseded by 15 | `SortExec.mergeEmit` merges the sorted runs, now through plan 15's `LoserTree` rather than this plan's `PriorityQueue` heap |
| [02](02-packed-aggregate-keys.md) | Packed hash-aggregate/distinct/join keys | done | `core/HashKeys.scala` (`KeyCodec`, `PackedBytesCodec`, `ObjectArrayCodec`, `SingleObjectKeyCodec`, `LongHashMap`), consumed by `AggregateExec`, `DistinctExec`, `JoinExec`, `WindowExec`, `HashPartitioner` |
| [03](03-vectorized-expr-eval.md) | Vectorized expression evaluation | done | every `Expr` subtype overrides `evalVec`; `ExprBatchTest` + `expr_parity_fuzz_test` are the parity gate; breakers extract keys batch-at-a-time |
| [04](04-hash-partition-breakers.md) | Hash-partition between breakers | done | `ExchangeExec` + `HashPartitioner`, inserted by `PhysicalPlanner` above aggregate / join / window / union-distinct |
| [05](05-join-planner.md) | Smarter join planner | done | `LogicalPlanCardinality.estimate` drives `PhysicalPlanner`'s build-side swap and `enforceNestedLoopGuard` |
| [06](06-expand-parquet-pushdown.md) | Expand parquet predicate pushdown | partial, by design | `ParquetFilterTranslator` covers IS NULL / IS NOT NULL / IN / BETWEEN; decimal returns `None` at `:133` and `:258` |
| [07](07-push-through-joins.md) | Push predicates/projections through joins | done | `FilterPushdown.scala` + `ColumnProjectionPushdown.scala`, run in order from `LogicalOptimizer.apply` |
| [08](08-stream-emit-breakers.md) | Stream emit from breakers | not started | no producer/consumer queue exists under `sql/`; its HashJoinExec phases are superseded by 13, landed: every hash join streams its output (`JoinExec`), a broadcast join in its probe side's partitions, a FULL join and the pairing in waves (`executeInWaves`) |
| [09](09-spill-to-disk.md) | Spill-to-disk for breakers | done | `core/Spill.scala` + `AggStateSerde`; all five breakers spill, opt-in via `ExecutionOptions.spillEnabled`; `SpillStressTest` |
| [10](10-instrumentation.md) | In-tree instrumentation framework | done | `core/metrics/*`, `_perf.json`, `metrics_collector_test` / `operator_counters_test` / `metrics_plan_wrap_test` |
| [11](11-benchmarking.md) | Microbench + macro bench + regression guard | done | `benchmarks/{micro,macro,baseline}`, `docs/benchmarking.md` |
| [12](12-cte-materialization.md) | Materialize multiply-referenced CTEs once | done | `sql/exec/CteResolver.scala` + `sql/plan/PendingCteView.scala` |
| [13](13-stream-hash-join-output.md) | Stream a hash join's output | done | `JoinExec`'s four paths (broadcast in the probe side's partitions, its build side a `SharedResult` the pass publishes; in waves; per shard; grace hash) all probe through `ProbeCursor` and stream, gathering output a column at a time (`ColumnVector.gather`); `sql/exec/SharedResult.scala` (`SharedOnce`, the claim and latch `ExchangeExec` shares); `PhysicalPlanner.preMaterialize`; `WindowExec` over a whole input reads partitions through `ParallelDrain.eachPartition`; `sql/exec:streaming_join_test`; the 120M-row polymarket join runs in 6.8 s at 0.7 GB in a 2 GB heap |
| [14](14-parallel-result-drain.md) | Read a printed result's partitions in parallel | done, but CSV part files (held) | `core/ParallelDrain.scala` (`eachPartition`, `inOrder`, no queue); `ResultPrinter.print(io, q, ...)` reads a table and markdown through `eachPartition` (`TableSlices`) and every other format, `COPY` and `--output` through `inOrder`; `QueryConsole.runQuery` through `eachPartition`; `COPY ... (FORMAT parquet, PER_PARTITION_OUTPUT true)`; `core:parallel_drain_test`, `parallel_drain_serial_test` |
| [15](15-typed-sort-keys.md) | Sorts compare typed keys, not boxed rows | done, Phases 0-5; Phase 6 left out, its gate not met | `SortKey.order` (`sql/plan/KeyOrder.scala`), `core/IndexSort.scala`, `ColumnVector.copyRange` / `gatherChunks`; `SortExec`'s `SortLayout`, `SortRun` (typed chunks, `heldBytes`), `LoserTree` (a stable merge); `TopNExec`'s typed slots; `fuzz:sort_key_order_test`, `fuzz:sort_parity_fuzz_test`, `core:index_sort_test`, `sql/exec:sort_memory_test` |
| [16](16-close-the-duckdb-gap.md) | Close the gap to DuckDB | in progress (2026-11-08) | `benchmarks/duckdb/compare.py`; `read/parquet/ColumnChunkReader.scala`; `VecOps`' typed kernels and `AggState.updateRows`; `read/csv/CsvByteParser.scala`, `CsvSplit.scala`; `ParquetFilterTranslator.likePrefix`; `write/parquet` `RowGroupEncoder` and `ParquetWriter.writeSliced` |

## What's actually left

**In progress, plan 16** (started 2026-11-08): `transformer query` against
the DuckDB CLI on the polymarket files. Its file has the harness, the numbers
before and after each of its commits, the visible changes made without
asking (a large CSV read as several partitions, more and smaller row groups
in a one-file parquet write), and what is left with the evidence for it:
starting the JVM, a top-n's statistics, the per-row cost of a scan, joins
and windows, and the writer's dictionary hashing.

**Held for the user, from plan 15** (landed 2026-11-03 in an overnight run;
its file's "What landed" has the measurements and every call taken):

- **The five questions** were each taken on their recommended answer, and
  wait for the user to confirm: Q1 (a sort's merge breaks ties by run, so
  rows that tie on every key come in the order read, partition by
  partition) is the visible one, and Q2 (a sort counts what its run holds)
  moves where a spilling sort's runs end.
- **Phase 6, normalized key prefixes,** was built and measured, and left
  out: its gate (KeyOrder above ~30% of the full sort's CPU, or 1.5x in
  `SortExecBench` on every shape with none slower) was not met, the
  prototype gaining 1.03x to 1.35x. The file has its numbers and design;
  the gate stands for any later attempt.
- **Its follow-ups**: `WindowExec` on `KeyOrder` and `IndexSort` (Q4), and
  the one-thread merge, now the largest cost of a spilling sort (plan 04
  Phase 7's range partitioning).

**Held for the user, from plan 13** (landed 2026-11-03 in an overnight run;
its file's "What landed" has the measurements and every call taken):

- **The six questions** were each taken on their recommended answer, and
  wait for the user to confirm: Q1 (a broadcast join runs in its probe
  side's partitions, so a job table over one writes a part file per
  partition) is the visible one.
- **A one-file `COPY` of a join probes mostly the partition it writes**:
  6M joined rows took 21 s, where holding them all took 10 s (and more than
  twice the memory), since plan 14's read-ahead holds one chunk a partition. Deeper
  read-ahead is plan 14's stop-and-ask (b); one file written in parallel is
  plan 14's Q3.
- **Its follow-ups**: building an outer join's smaller side (a RIGHT join
  builds its left side whatever its size), and whether `PairsPerTask`'s
  32768 units suit a FULL join's waves (measure one over the polymarket
  tables first).

**Held for the user, from plan 14** (landed 2026-11-03 in an overnight run;
its file's "What landed" has the measurements and every call taken):

- **CSV part files.** `COPY ... (FORMAT parquet, PER_PARTITION_OUTPUT true)`
  writes a directory of parquet files; the CSV form of Q2 would format CSV
  text on pool threads, which the plan's stop-and-ask (c) reserves, so CSV
  is refused with that option until the user says otherwise.
- **The six questions** were each taken on their recommended answer, and
  wait for the user to confirm.
- **Its follow-ups**: one file written in parallel (Q3), since a one-file
  `COPY` stays bound by the thread that encodes it; and a validation counted
  and sampled through `eachPartition`, which touches `DataJob`
  (stop-and-ask (d)).

**Optional and gated on evidence.** None of the items below is blocking,
and several were written as "only if profiling says so" from the start.
Do not pick one up because it appears on a list — pick it up because a
profile or a workload demands it.

- **08 — stream emit from breakers.** Unstarted; its HashJoinExec phases
  (2 and 3) are superseded by plan 13. Its own launch prompt gates the
  rest: profile a polymarket join + parquet-write task first, and if
  writer wall time is under 10% of total, the complexity is not worth it.
  Report and stop.
- **03 — `DATE_TRUNC` and the other date functions still take the boxed
  row loop.** `Funcs.applyVec` covers the string, numeric and conditional
  hot set but no date function, even though plan 03 Phase 5 named
  `DATE_TRUNC` as jaffle's hot one. The smallest piece of real work left
  in this directory: one `VecFuncs` helper plus an `ExprBatchTest` parity
  case.
- **03 Phase 8 — intermediate vector pooling.** Land only if
  async-profiler puts `ColumnVector.allocate` above ~3% of CPU. Note the
  trap: `ColRefExpr.evalVec` aliases the input column, so pooling a
  vector whose lifetime crosses an operator boundary is a correctness
  bug, not just a leak.
- **04 Phase 7 / Phase 8 — range-partition SortExec, skew salting.** Both
  optional. Skew handling in particular was explicitly deferred out of
  plan 04's scope.
- **05 Phase 4 — tune the selectivity constants.** They sit at the plan's
  defaults on purpose (`LogicalPlanCardinality.Selectivity*`); the plan
  says leave them there unless profiling shows a regression.
- **06 Phase 4 — decimal parquet pushdown.** Explicitly skipped unless a
  workload shows decimal-column filters are a hotspot.
- **07 Phase 5 — union projection pruning.** `ColumnProjectionPushdown`
  returns a `LogicalUnion` untouched with an identity remap; pruning it
  needs identical column sets and identical remaps on both sides.
- **12 Phase 4 — CTE materialization refinements.** Deferred in the
  plan's own status line.

## Required workflow gates (applies to every plan)

From `CLAUDE.md`:

1. `bazel test //...` green.
2. `java -jar bazel-bin/examples/jaffle_shop/jaffle_shop_deploy.jar` exits
   0 with 15/15 tasks Succeeded.
3. `java -jar bazel-bin/examples/polymarket/polymarket_deploy.jar` exits 0
   with the pattern README's polymarket section gives (14 Succeeded,
   2 ValidationFailed, 1 Skipped, 0 Failed on 2026-11-01).
4. Docs (`README.md`, `docs/architecture.md`, `docs/conventions.md`,
   `docs/extending.md`, `docs/gotchas.md`, `docs/testing.md`,
   `docs/code-map.md`) updated where claims are now stale.

Project-wide rules from `CLAUDE.md`:
- Scala 2.13.16, JDK 21, no version bumps without asking.
- No emojis.
- **No new heavy SQL deps.** No Calcite, no DuckDB, no embedded databases.
  JSqlParser is for AST only.
- Prefer editing existing files to creating new ones.
- No backwards-compatibility shims unless asked.

## Launch prompts

**Read the status table first.** Most prompts below launched work that
has since landed; they are kept as a record of how each plan was run, not
as an invitation to run it again. Each is marked. Only 08 is still live
as written, and it is gated on profiling — for the optional
phases listed under "What's actually left", the current prompt lives at
the bottom of that plan's own file.

Each session's prompt is also embedded at the bottom of its own plan
file. The launch prompts are designed for a fresh session with no prior
context — they tell the agent what to read, what gates to honor, what
phases to follow, and what to stop and ask about.

> **Best practice**: open a new terminal and run `claude --effort max`
> (or invoke `/effort max` in the session) before pasting. Each
> workstream is large enough that max effort pays off.

### 01 — K-way merge in SortExec (landed; historical — do not re-run)

```
Read plans/perf/01-kway-merge-sortexec.md and implement it end-to-end.

Use max effort. Honor CLAUDE.md: no new heavy SQL deps, bazel test //... must
pass, jaffle_shop deploy jar must pass with 15/15 Succeeded. Land docs in
the same PR per CLAUDE.md "Required workflow".

Approach: implement the K-way heap merge behind a feature flag first; run
both old + new paths under existing SortExec tests for parity; remove the
flag once green. Profile with async-profiler on a 1M-row sort and a
jaffle ORDER BY path; include before/after comparator counts and wall
times in the PR description.

Spawn parallel sub-agents only for genuinely independent work (e.g. one
agent writing the microbenchmark while the main agent implements). Don't
amend commits — create new commits on hook failures.

Stop and ask before: removing the old code path, changing the comparator
interface, or touching anything outside SortExec.scala and its tests.
```

### 02 — Packed hash-aggregate / distinct keys (landed; historical — do not re-run)

```
Read plans/perf/02-packed-aggregate-keys.md and implement it end-to-end.

Use max effort. Honor CLAUDE.md: no new heavy deps (stdlib + minimal additions
only; do NOT add fastutil or guava), bazel test //... must pass, jaffle_shop
deploy jar must hit 15/15 Succeeded, polymarket deploy jar must hit the
15/1/1 pattern. Land docs in the same PR.

Follow the 6-phase plan in the doc. After each phase, run the full test
suite + the end-to-end examples. If perf numbers from phases 2-5 already
meet the goal, skip Phase 6 (LongHashMap) and leave it as a follow-up.

Spawn parallel sub-agents for: (a) building HashKeysTest in parallel with
the codec implementation, (b) profiling polymarket before and after to
quantify the win.

Stop and ask before: changing the Expr.eval interface, adding any
external dependency, modifying anything outside the operators and core/.
Include in the PR description: HashAggregate wall-time before/after on
Polymarket stg→int tasks.
```

### 03 — Vectorized expression evaluation (landed; historical — do not re-run. Only Phase 8 is open; its prompt is at the bottom of the plan file)

```
Read plans/perf/03-vectorized-expr-eval.md and finish the remaining work.

CONTEXT: Phases 1-4 of this plan are already landed in main — evalVec
exists on the Expr trait with a default boxed-loop fallback, and the
common Expr subtypes (LitExpr, ColRefExpr, CastExpr, UnaryOpExpr,
BinOpExpr, IsNullExpr) override it via VecOps. FilterExec and ProjectExec
use evalVec. Do NOT re-do that work.

WHAT'S REMAINING (in order):
- Phase 0: parity tests (ExprBatchTest). NONE exist today; this is the
  urgent gap. Land before any new override.
- Phase 5: evalVec overrides on FuncExpr, CaseExpr, InListExpr, LikeExpr.
- Phase 7: operator integration in HashAggregateExec, HashJoinExec,
  WindowExec for batch-at-a-time key extraction (and AggState.updateVec
  for primitive aggregate states).

Use max effort. Honor CLAUDE.md: no new heavy deps, no codegen libs,
bazel test //... must pass at every phase, jaffle_shop and polymarket
deploy jars must pass at every phase. Land docs in the same PRs.

CRITICAL ORDER: Phase 0 first. Without parity tests every new override
is a correctness gamble — the codebase has no test that compares
evalVec(b)(i) against eval(b, i). Build the test infrastructure in
Phase 0 and extend it as each later phase adds an override.

COORDINATION:
- Plan 02 (packed keys): the codec must consume Array[ColumnVector]
  from evalVec. If plan 02 has already landed assuming row eval,
  Phase 7 has to refactor it.
- Plan 01 (k-way merge): SortExec comparator vectorization is plan 01
  Phase 3. Do NOT duplicate here.

Phase boundaries:
- Phase 5 lands as one PR (all four remaining Expr overrides + their
  parity cases).
- Phase 7 lands as three PRs: 7a (HashAggregate), 7b (HashJoin),
  7c (WindowExec).

Spawn parallel sub-agents for: (a) building ExprBatchTest while
implementing Phase 5, (b) profiling polymarket between phases to track
cumulative speedup.

Stop and ask before: (a) changing the Expr trait shape beyond what
exists, (b) modifying ColumnarBatch storage layout, (c) adding
vectorization for SortExec comparator (that's plan 01), (d) adding any
caching or pooling for intermediate ColumnVectors (that's Phase 8,
deferred).

Include in each PR description: parity test status, before/after wall
time on the relevant workload (Phase 5 = jaffle_shop with DATE_TRUNC/
COALESCE; Phase 7a = polymarket stg→int aggregate tasks; Phase 7b =
polymarket mart_* join tasks), async-profiler flame graph confirming
the boxed eval call is gone from the relevant hot loop.
```

### 04 — Hash-partition between breakers (landed; historical — do not re-run)

```
Read plans/perf/04-hash-partition-breakers.md and implement it end-to-end.

PREREQUISITE: plans 02 (packed keys) and 03 (vectorized eval) must be
landed first — hashing cost depends on both. If they aren't done, stop
and ask before proceeding.

This is the most invasive change in the perf workstream. Use max effort.
Honor CLAUDE.md: no new heavy deps, bazel test //... must pass after
EVERY phase, jaffle_shop deploy jar must hit 15/15 Succeeded after every
phase, polymarket deploy jar must hit 15/1/1. Land docs in the same PRs.

Follow the 8 phases. Phases 2 (HashAggregate) and 4 (HashJoin) are the
landmark phases — pause after each for a separate PR review and
performance numbers before moving on.

Spawn parallel sub-agents for: (a) property-testing K ∈ {1, 2, 8, 32}
equivalence in parallel with implementation, (b) profiling memory
pressure during the exchange materialization.

Stop and ask before: (a) changing the shape of CatalogView or
PhysicalPlan, (b) adding any skew-handling logic (defer to a separate
plan), (c) range-partitioning SortExec — that's Phase 7 and only after
the rest is stable.

Include in each PR description: before/after wall time on polymarket
end-to-end, K-by-K scaling chart (wall time vs K), async-profiler flame
graph confirming downstream operators are now running parallel.
```

### 05 — Smarter join planner (landed; historical — do not re-run)

```
Read plans/perf/05-join-planner.md and implement it end-to-end.

Use max effort. Honor CLAUDE.md: no new heavy deps, bazel test //... must
pass, jaffle_shop deploy jar must hit 15/15 Succeeded, polymarket deploy
jar must hit 15/1/1. Land docs in the same PR.

Follow the 4-phase plan. Phase 2 (planner integration) is the landmark;
land it in its own PR with side-by-side join timings on jaffle_shop and
polymarket. Selectivity constants in Phase 4 should be left at the
plan's defaults unless profiling shows a regression.

Spawn a parallel sub-agent for: writing the planner-level swap-correctness
tests (forced sizes via in-memory views) while implementing the
estimator.

Stop and ask before: (a) introducing any new statistics-collection
infrastructure (sketches, sampling), (b) changing the JoinKind ADT, (c)
adding a sort-merge join variant — that's plan 09 territory.

Include in PR description: jaffle_shop join task wall times before/
after, polymarket mart_* task wall times before/after, list of joins
where the planner now swaps build side.
```

### 06 — Expand parquet predicate pushdown (Phases 1-3 landed; historical. Phase 4 is decimal-only and deliberately skipped)

```
Read plans/perf/06-expand-parquet-pushdown.md and implement it end-to-end.

Use max effort. Honor CLAUDE.md: no new heavy deps, bazel test //... must
pass, jaffle_shop deploy jar must hit 15/15 Succeeded, polymarket deploy
jar must hit 15/1/1. Land docs in the same PR.

Follow the 4 phases. Land Phase 1 (IS NULL/IS NOT NULL) and Phase 2 (IN)
together; they share a small amount of code. Phase 3 (BETWEEN) is
verification — add a test and update docs if it already works.

Critical correctness gate: for every new translation shape, add a test
that runs the same query both with and without pushdown (use a feature
flag or compare against in-memory results) and asserts identical row
sets. Over-pruning is the silent failure mode.

Skip Phase 4 (decimal) unless polymarket profiling shows decimal-column
filters are a hotspot — they shouldn't be on this dataset.

Stop and ask before: (a) attempting LIKE pushdown, (b) modifying anything
outside ParquetFilterTranslator and its test, (c) removing the FilterExec
above the scan.

Include in PR description: before/after row-group skip count and wall
time on a polymarket task that exercises the new shape.
```

### 07 — Push predicates and projections through joins (landed; historical — do not re-run)

```
Read plans/perf/07-push-through-joins.md and implement it end-to-end.

Use max effort. Honor CLAUDE.md: no new heavy deps, bazel test //... must
pass, jaffle_shop deploy jar must hit 15/15 Succeeded, polymarket deploy
jar must hit 15/1/1. Land docs in the same PR.

Follow the 5 phases. Phase 2 (outer-join filter pushdown) is the
correctness landmine — be conservative. Default to NOT pushing on outer
joins unless the filter is provably null-rejecting on the inner side;
when in doubt, leave the filter above the join.

For Phase 3, the index remap is the hard part. Add a debug-mode
assertion at every rewrite step that the rewritten plan's outputSchema
re-types correctly — catch index errors at plan time, not run time.

Spawn parallel sub-agents for: (a) building the comprehensive outer-join
correctness test matrix in parallel with Phase 2 implementation, (b)
profiling jaffle mart_* tasks before and after to quantify the win.

Stop and ask before: (a) pushing a filter on the null-extended side of
an outer join under any condition, (b) introducing a generic
optimizer-pass framework — keep it simple, two explicit passes called
in order, (c) touching anything outside sql/plan/ except SqlEngine.

Include in PR description: jaffle and polymarket mart task wall times
before/after; bytes decoded from parquet on the joined sides before/
after.
```

### 08 — Stream emit from breakers (still live — but read the profiling gate in the first paragraph)

```
Read plans/perf/08-stream-emit-breakers.md and implement it end-to-end.

Use max effort. Honor CLAUDE.md: no new heavy deps, bazel test //... must
pass, jaffle_shop deploy jar must hit 15/15 Succeeded, polymarket deploy
jar must hit 15/1/1. Land docs in the same PR.

Before starting: profile a polymarket join + parquet-write task with
async-profiler to confirm the writer is genuinely starved by breaker CPU.
If writer wall time is <10% of total, the optimization is not worth the
complexity — stop and report.

Follow the 5 phases. Phase 5 is conditional on plan 04 (hash-partition
breakers) being landed; skip otherwise.

Concurrency correctness is the #1 risk. Use ArrayBlockingQueue; ensure
sentinel push in finally; test with queue size = 1 to flush out
deadlocks; test producer-exception propagation.

Spawn parallel sub-agents for: (a) building the multi-producer
contention tests in parallel with implementation, (b) measuring writer
overlap with async-profiler before/after.

Stop and ask before: (a) introducing a cancellation API on iterators
beyond StreamingResults.close, (b) touching SortExec (out of scope), (c)
modifying anything outside JoinExec, DistinctExec, and the new
StreamingResults file in Phases 1-4.

Include in PR description: latency-to-first-batch on a polymarket join
task before/after; total wall time before/after; flame graph
confirming writer threads now active during breaker CPU.
```

### 09 — Spill-to-disk for breakers (landed; historical — do not re-run)

```
Read plans/perf/09-spill-to-disk.md and implement it end-to-end.

PREREQUISITES: plans 01 (k-way merge) and 04 (hash-partition breakers)
must be landed. If they aren't, stop and ask before starting — phases of
this plan strictly depend on them.

Use max effort. This is a multi-week structural change. Honor CLAUDE.md:
no new heavy deps (use stdlib + existing parquet stack for spill format),
bazel test //... must pass, jaffle_shop deploy jar must hit 15/15
Succeeded, polymarket deploy jar must hit 15/1/1. Land docs in the same
PRs.

Follow the 8 phases. CountDistinct AggState is excluded from spill in
v1 — document the heap limit instead of building serialization for
HashSets.

Critical correctness gate: every spill-capable operator must produce
bit-equal output with spill enabled (low threshold) vs disabled.
Build that parity check into the test suite for every Phase.

Spawn parallel sub-agents for: (a) writing the AggStateSerde tests in
parallel with implementation, (b) writing the stress-test target for
above-heap workloads, (c) verifying temp-file cleanup correctness
across normal and crash exits.

Stop and ask before: (a) attempting CountDistinct spill, (b) introducing
any new spill format beyond parquet, (c) modifying anything outside
core/ and the operator files in scope, (d) changing the spill threshold
default — it must be opt-in initially.

Include in PR description: result-equivalence test results, wall-time
overhead at sub-threshold sizes (must be ≤5%), and at-least-one
above-heap workload completing successfully (eg. polymarket full-day
orderbook).
```

### 10 — In-tree instrumentation framework (landed; historical — do not re-run)

```
Read plans/perf/10-instrumentation.md and implement Sub-plans 1 + 2 in
order.

Use max effort. Honor CLAUDE.md: no new heavy deps, bazel test //... must
pass at every step, jaffle_shop deploy jar must hit 15/15 Succeeded, polymarket
deploy jar must hit 15/1/1. Land docs in the same PR per CLAUDE.md
"Required workflow".

Sub-plan 1 first — minimum surface area, framework wired through Filter /
Project / Scan only. After it lands, run the full test suite + the
jaffle e2e with TRANSFORMER_METRICS_ENABLED=1 and confirm every task
output dir contains a _perf.json.

Then Sub-plan 2 — per-operator custom counter sets across HashAggregate /
HashJoin / Sort / Distinct / Window / Exchange / Scan. Each spillable
operator gets in-memory AND spill counter groups with disjoint index
ranges. Counters are Array[LongAdder] with named Idx* constants — never
a Map. Index-drift asserts in the per-operator test catch
IdxCounterNames length / index constant mismatches.

CRITICAL invariant: disabled-path cost. With opts.metricsEnabled = false
the operator tree must be byte-for-byte the un-wrapped tree. The
DisabledOverheadBench in plan 11 will gate this — but write Sub-plan 1
expecting that gate to fire.

Spawn parallel sub-agents for: (a) writing the OperatorCountersTest in
parallel with the operator counter wiring, (b) writing the
MetricsPlanWrapTest in parallel with the planner-side wrap.

Stop and ask before: (a) changing the PhysicalPlan trait shape, (b)
adding any per-row allocation on the metered hot path, (c) modifying
the AggStateSerde on-disk format, (d) introducing a counter as
Map[String, Long].

Include in PR description: jaffle wall-time before/after (must be
indistinguishable at the disabled-path level), one sample _perf.json
file with populated operator-tree counters, the
IdxCounterNames.length asserts for every operator passing in the
OperatorCountersTest.
```

### 11 — Microbench + macro bench + regression guard (landed; historical — do not re-run)

```
Read plans/perf/11-benchmarking.md and implement Sub-plans 3 + 4 in
order. Plan 10 (in-tree instrumentation framework) must be landed first.

Use max effort. Honor CLAUDE.md: no new heavy deps EXCEPT jmh-core +
jmh-generator-bytecode (Maven artifacts scoped to //benchmarks/micro/),
bazel test //... must pass, jaffle_shop deploy jar must hit 15/15
Succeeded, polymarket deploy jar must hit 15/1/1. Land docs in the same
PR.

Sub-plan 3 first — JMH harness via the programmatic Runner pattern.
START with the toolchain spike: get the SmokeBench building + running
before writing the real ones. If Pattern B (programmatic runner) breaks
on rules_scala 7.0.0, FALL BACK to Pattern A (Java wrapper classes
delegating to Scala). If both fail within a reasonable spike, stop and
ask before going stdlib-only.

CRITICAL: DisabledOverheadBench is the most important benchmark in the
suite. It gates plan 10's disabled-path invariant at < 1%. If it
reports anything above that, plan 10 has a regression that must be
fixed before continuing.

Then Sub-plan 4 — macro bench runner + bench_diff + baselines +
perf-tagged regression test + ALL the docs (this is the bulk of the
work). The --force-spill sysprop is the cleanest pattern for the
spill-on baseline; honor it in DataJob.buildExecutionOptions. The
perf-tagged regression test uses in-process invocation of
DirectoryJobLoader rather than the deploy jar — simpler Bazel wiring,
absorbed by a looser threshold.

Spawn parallel sub-agents for: (a) writing the macro bench BUILD files
in parallel with the runner code, (b) capturing both jaffle baselines
in parallel iterations, (c) drafting the docs.

Stop and ask before: (a) adding non-baseline Maven deps, (b) changing
the schema of _run.json (separate from _perf.json — _run.json is
load-bearing), (c) modifying anything in examples/ (jaffle, polymarket).

Include in PR description: bench_diff self-diff exit 0, regression
test result, macro_bench_runner output snippet on jaffle, the count of
new docs files / lines of doc.
```

### 12 — Materialize multiply-referenced CTEs once (Phases 1-3 landed; historical. Phase 4 refinements deferred)

```
Read plans/perf/12-cte-materialization.md and implement it end-to-end.

Use max effort. Honor CLAUDE.md: no new heavy SQL deps (JSqlParser is AST-only;
reuse MaterializedView, do NOT add an embedded DB), bazel test //... must pass,
jaffle_shop deploy jar must hit 15/15 Succeeded, polymarket deploy jar must hit
15/1/1. Land docs in the same PR per CLAUDE.md "Required workflow".

Follow the 4-phase plan. Phase 1 (structure, inline-only resolver) MUST pass
every existing CTE test byte-identically before you add any materialization —
land it as its own commit. Phase 2 (materialize refs>=2) is the landmark; its
compute-once test (a counting CatalogView asserting the source is read once
under an N-reference CTE) is the proof the feature works.

Reuse MaterializedView.materializeInParallel via a small PhysicalPlanView
adapter. Do NOT add a new sealed LogicalPlan subtype — resolve every CTE
reference to either an inlined body or a LogicalScan over a MaterializedView
before the optimizer/physical-planner run, so their exhaustive matches stay
untouched.

Spawn a parallel sub-agent for: writing the counting-view compute-once and
determinism-fence tests while the main agent implements the resolver.

Stop and ask before: (a) the three "decisions to confirm" in the plan
(nested-WITH scope, size-cap policy, single-ref fence), (b) adding spill-backed
materialization (that's a plan 09 tie-in, defer), (c) changing the public
shape of CatalogView or PhysicalPlan, (d) introducing a generic optimizer-rule
framework — keep withChildren a plain structural primitive.

Include in PR description: the compute-once test result, jaffle + polymarket
e2e status, and wall-time before/after on a 2x- and 4x-referenced aggregate CTE.
```

### 13 — Stream a hash join's output (landed 2026-11-03; historical — do not re-run. Its open questions and follow-ups are in the plan file's "What landed")

```
Read plans/perf/13-stream-hash-join-output.md and implement it in step order,
one commit per step.

Use max effort. Honor CLAUDE.md: bazel test //... green, the jaffle-shop jar
15/15 with every validation passing, the polymarket jar exiting 0, docs in the
same commit. Peer sessions edit this tree: develop in a git worktree. Before
Step 2, confirm the user's answers to the six questions (Q1 decides whether
Step 2 happens); Steps 1, 3 and 4 need none.

Liveness is the first risk. No readiness wait in engine execution: the shared
build side is published by the pre-materialization pass, never a lazy val,
never synchronized, never ForkJoinPool.managedBlock. Keep
exchange_deadlock_stress_test green, and run the metamorphic and sharded
campaigns at FUZZ_SEEDS=20000 before calling Step 2 done.

Stop and ask before: (a) any producer/consumer queue, (b) changing ExchangeExec
beyond moving its CAS claim and latch into the shared helper, (c) changing the
build-side choice, the sharding gates or PairsPerTask, (d) landing Step 6 if it
does not measure faster.

Report: the polymarket query's wall time and peak RSS at -Xmx2g after Step 2
and after Step 6, beside the aggregate-first form's 10 s and 0.55 GB.
```

### 14 — Read a printed result's partitions in parallel (landed 2026-11-03; historical — do not re-run. Its held part, CSV part files, is in the plan file's "What landed")

```
Read plans/perf/14-parallel-result-drain.md and implement it in step order,
one commit per step.

Use max effort. Honor CLAUDE.md: bazel test //... green, the jaffle-shop jar
15/15 with every validation passing, docs in the same commit. Peer sessions
edit this tree: develop in a git worktree (a local .bazelignore with .claude
while an agent worktree lives under it), copy back after comparing against a
base snapshot. Run jars with bazel's remotejdk21; the system java is 17.
Steps 1 and 2 proceed on the recommended answers to Q1 and Q4 unless the user
has said otherwise; confirm Q5 before Step 3 and Q2 before Step 4.

Liveness comes first: nothing in Scheduler.pool waits for the consumer. No
BlockingQueue, SynchronousQueue or Condition on a pool worker (JDK 21's await
calls ForkJoinPool.managedBlock, 02b's regression), no thread of the drain's
own, no monitor held across a pool wait; every wait is Submitted.await. Keep
scheduler_test and exchange_deadlock_stress_test green and run the new targets
under every .bazelrc config. Output comes second:
every format prints byte for byte what it printed (compare the base commit's
jar on the orderbook day). Comments say what the code does, never which step
added it.

Stop and ask before: (a) changing how the engine partitions a result or any
operator, (b) reading ahead more than (K + 1) x chunk batches, (c) formatting
text on pool threads, (d) touching DataJob.

Report: the 326M-row SELECT * at -Xmx2g (wall time, peak RSS) before and after
Step 1, csv to /dev/null and a COPY before and after Step 2, beside today's
57 s and 1.0 GB.
```

### 15 — Sorts compare typed keys, not boxed rows (landed 2026-11-03; historical — do not re-run. Its held Phase 6 and open questions are in the plan file's "What landed")

```
Read plans/perf/15-typed-sort-keys.md and implement it in phase order, one
commit per phase.

Use max effort. Honor CLAUDE.md: bazel test //... green, the jaffle-shop jar
15/15 with every validation passing, the polymarket jar on its README pattern,
docs in the same commit. Peer sessions edit this tree: develop in a git
worktree. Take Phase 0's measurements at the base commit before changing code.
Confirm the user's answers before Phase 4 (Q1), Phase 5 (Q2) and Phase 6 (Q3);
Phases 0-3 need none. WindowExec stays out (Q4) unless the user says otherwise.

Parity is the first risk: land sort_key_order_test and index_sort_test before
any operator change, and keep Phases 2 and 3 row for row equal to today's
operator (BoxedSortExec), ties included. Every type's order comes from Ops:
KeyOrder calls Ops.floatCompare and the new Ops primitives, never a raw < on
floats or String.compareTo outside Ops. No new dependency (no fastutil).

Stop and ask before: (a) changing the spill file beyond appending computed key
columns, (b) changing Spill.estimateBytes for another operator, (c) touching
WindowExec, or the planner beyond topN's RAND() gate, (d) landing Phase 6
without its measured gain, (e) any change to which rows a query returns, or
their order, outside Phase 4.

Report: the three polymarket measurements (wall time, peak RSS) and
SortExecBench before and after each phase, and the JFR hot methods of the full
sort at the base commit and after Phase 5.
```

## Notes on running these in fresh sessions

- Each prompt is self-contained — the sub-agent reads the plan from
  disk and acts. Don't paste the plan body inline; it's already in
  `plans/perf/<file>.md`.
- The "spawn parallel sub-agents" lines tell the launched session it
  may use the Agent tool with sub-agents (eg. `Explore`, `Plan`,
  `general-purpose`) for parallel work — particularly research, test
  scaffolding, and profiling that can happen alongside implementation.
- If a launched session hits a "stop and ask" condition, it will surface
  back to you for a decision rather than guessing.
- Profile numbers belong in PR descriptions, not in this repo's docs.
  Docs describe steady state; PR descriptions justify the change.

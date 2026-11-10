# Plan 21: every size is a draw

> Status: **not started** · from the 2026-11-09 test survey, category 2 of 11
> (sizes no test crosses) · Effort: 4-6 days · Risk: medium (each constant
> becomes a parameter in hot code; no answer may change and no benchmark may
> slow) · Depends on: [20](20-opt-in-checks-run-and-are-recorded.md) for the
> ledger and the green configurations; before
> [25](25-parquet-writer-under-generated-data.md),
> [27](27-vector-representations.md) and [29](29-independent-references.md),
> which use its small sizes · Run on: Opus 5.5 at max effort (see
> [Launch prompt](#launch-prompt))

## Why

The engine holds a few dozen sizes: the rows a batch holds, the bytes a parser
buffers, the bytes a page takes before it is cut, the groups a hash table
holds before it grows. A test crosses one only when its data is larger than
the size, and test data is small. So the code on the far side of each size, the
refill, the second chunk, the fallback, the growth, runs in production and in
no test.

CockroachDB gives each such constant a random value in a legal range in test
builds, logged with a seed ("metamorphic constants"), and runs every operator
test at varied batch sizes. ClickHouse randomizes settings per test. DuckDB
reruns its suite at a vector size of 2. This repo does the last, for one
constant, on demand: `--config=batch1` and `batch2`. Plan
[20](20-opt-in-checks-run-and-are-recorded.md)'s finding 1 is what that
config would have caught, had it run.

### Sizes no test crosses (2026-11-09, four audits' tables)

| Where | Size | What lies past it | Reached by |
|---|---|---|---|
| `read/csv/CsvByteParser.scala:336` `InitialBuffer` | 1 MB, a private val of the companion | every refill (`again()`, `:123-127`), compaction (`:310`), buffer growth (`:313`) | nothing: the largest test input is 160 KB. Coverage: one side of `:157, 178, 197, 205, 208, 221, 232, 261` never taken, 3 of 4 branches of `:310`. Only jaffle (by hand) and `compare.py` cross it |
| `read/csv/CsvSplit.scala:55-56` `BlockBytes` | 1 MB cap | a scan block at the cap | tests reach 64 KB (`CsvByteParserTest.scala:154`) |
| `read/csv/CsvOptions.scala:34` | 64 MB a range | the default itself | tests set 1 byte to 64 KB |
| `sql/exec/SortExec.scala:784` `SortRun.Cap` | the batch capacity, 8,192, a JVM-wide val | a second chunk, so every name `chunk << Shift \| row` with a chunk above 0 | `sort_parity` stops at 6,000 rows (`SortParityFuzzTest.scala:94`); four hand tests cross it, for INT ascending, BIGINT descending and one computed key. The first-key comparators for TIMESTAMP, DATE, DOUBLE, FLOAT, INT DESC and BIGINT ASC (`:865-912`) never index past chunk 0 |
| window chunks | the same | a window over more than one chunk | no window test exceeds 5,000 rows |
| `transformer.batch_capacity` | 8,192 | every batch boundary | no default-suite target sets it |
| `write/parquet/ColumnEncoder.scala:61-63` | page 1 MB less a tenth; 20,000 rows a page; dictionary 1 MB | a page cut by bytes; the fall back from a dictionary to PLAIN for numbers (131,073 distinct longs) | long strings only for the page; strings only for the fallback. `ParquetWriter.Properties` is a private val (`ParquetWriter.scala:262-265`); no option lowers any of the three |
| spill threshold | `ExecutionOptions.spillThresholdBytes` | a flushed map that spans two batches; a tail left in the heap at fold time | 26 of 30 uses are `Some(1L)`: every flush is one batch, the tail always empty. The default formula (`core/Spill.scala:253-258`) is pinned only by `0 < v <= 1 GiB` |
| `transformer.scheduler.shard_count` | twice the cores | a count that is no power of two | always 4 in tests |
| `sql/exec/JoinExec.scala:857`, `WindowExec.scala:114` | 16 buckets, fixed | another count | never varied |
| `sql/exec/JoinExec.scala:297` | cursors a wave: the pool's size | more probe partitions than threads | only under `--config=serial`; the matrix uses 1, 3 and 5 partitions on a pool of 16 |
| `sql/exec/KeyedRows.scala:99,137` | growth past 3/4 of the slots | a join's table growing | windows only |
| `core/HashKeys.scala:387` | eight packed key columns a null byte | the second null byte | unit tests stop at seven (`HashKeysTest.scala:156`); a probe of 10 to 12 keys answered right |
| `core/NumberText.scala:166` | four exponent digits on the fast path | the cap itself | no test writes a longer exponent |
| `write/parquet/ParquetWriter.scala:394-398` `slicesInFlight` | from the heap | another heap | the test JVM's only |

## What exists now

- `core/Settings.scala`: thirteen settings, each a property with an
  environment twin, held to README's table by `core:settings_test`; rule R8
  (`bytecode_rules_test`) holds that nothing else reads a property.
- The layout modes of the fuzzers and of `slt_test`, which vary the batches a
  scan reads, not the sizes inside an operator.
- `ExecutionOptions`, which already carries the spill threshold per query.
- plans/testing/17's `Chaos`, whose generator is seeded per JVM and whose last
  points a thread dump prints: the model for a seeded, logged draw.

## What to build

### W1. A constant a test can lower

Each size in the table becomes a value its code is given, not one it holds:

- a parameter where one object owns it, with the default in the public
  constructor and the small values reachable only from the module's tests:
  the CSV parser's buffer and the scan's block (`private[csv]`), a
  `SortRun`'s chunk capacity, the parquet encoder's page bytes, page rows and
  dictionary bytes, the buckets of a grace join and of a spilling window;
- `ExecutionOptions` where it is already per query (the spill threshold).

No default changes. Done when `git grep` finds each size named once, and the
benchmarks of docs/benchmarking.md that touch the changed loops (`SortExecBench`,
`ParquetDecodeBench`, the CSV row of `compare.py`) are within their noise.

### W2. The existing properties draw them per case

- `sort_parity` and `sort_key_order`: the chunk capacity from {1, 2, 3, 64,
  8,192} per case, so a 300-seed block spans chunks for every key type and
  direction. The window properties (`WindowFrames`, `WindowCrossCheck`) the
  same.
- `CsvByteParserTest`'s differentials (the two parsers against each other on
  18 texts by 4 option sets and 400 random texts) at buffer sizes 1, 2, 3, 7
  and 64, and block sizes beside them: every token then straddles a refill.
  `InferenceRoundTrip` draws `partitionBytes`.
- `ModeDifferential`, `MetaModeDifferential`, `AggDecomposition` and
  `slt/Modes`' spill modes: the threshold from {1 byte, a few batches' worth,
  more than the input} per case.
- `streaming_join_test`'s matrix at a pool of 2, beside the default pool, as
  `parallel_drain_serial_test` does for the drain.

Each draw gets a coverage guard, by the repo's rule that a generator's reach
is asserted: the guard counts cases at each value and the far side reached
(a refill, a second chunk, a two-batch flush, a queued cursor).

### W3. The whole suite under drawn sizes

`--config=metamorphic`: `-Dtransformer.metamorphic=<seed>` draws, once a JVM,
every size W1 exposes within its legal range, and prints the draw at the first
use and in any failure. `tools/checks nightly`
([20](20-opt-in-checks-run-and-are-recorded.md)) runs it at the seed of the
day; a red run's line in the ledger carries the seed. The fixed extremes
(`batch1`, `batch2`) stay.

### W4. The formulas are pinned

Unit tests for what is computed rather than drawn: the default spill threshold
(`min(1 GiB, max(64 MiB, heap / 4 / parallelism))`), `slicesInFlight`, the
default shard count on a machine of 1, 6 and 8 cores, and a non-power-of-two
shard count through `exchange_exec_test`.

### W5. Small refusals

Tests for the limits that are errors: a top-n over more than 131,072
partitions (`SortExec.scala:305`), `SortRun.MaxRows` (`:696`), an exponent of
ten or more digits beside `NumberText`'s cap, more than eight packed key
columns with NULLs.

## Decisions for the user

1. **What a drawn size is.**
   - (a) An internal setting: read through `core/Settings` (rule R8 allows no
     other door), listed in docs/testing.md and left out of README's table,
     which `settings_test` learns to tell apart **(recommended)**: a user has
     no use for a 3-byte CSV buffer, and README's table stays what a user sets.
   - (b) Documented settings like the other thirteen.
   - (c) No property at all: only W1's parameters and W2's per-case draws, and
     no whole-suite config.
2. **Whether the default suite runs a drawn configuration.**
   - (a) W2 only in the default suite, W3 at night **(recommended)**: the
     default stays hermetic, and the properties that matter most draw anyway.
   - (b) Also one fixed metamorphic seed for `sql_engine_test` and `slt_test`
     in the default suite, at the cost of their time again.
3. **Legal ranges.** A size's range is what the code documents as legal; a
   value that needs a refusal first (a buffer of 0, a capacity of 0) is
   refused, with a test. Confirm, or name sizes to leave fixed.

## Decisions already made

- The sharding gates are read once a JVM and are not unfrozen (plans/testing/16,
  decision 2); a per-case draw is for sizes an object can be given.
- A test that needs the default says so with `assumeTrue` and a reason
  (docs/testing.md, "Whole-suite configurations").
- No new dependency; the draw uses `Rng`'s generator.

## Tests

The guards of W2, each with a detection proof recorded the way plans 15 and 16
did: a sabotage on the far side of the size (a refill that drops a byte, a
second chunk's index off by one, a tail not folded) fails the property it now
reaches and passed it before. W4's unit tests. W5's refusals.

## Docs

docs/testing.md (the per-case draws, their guards, `--config=metamorphic`, how
a draw is printed and replayed); docs/architecture.md (each size named once,
and which are parameters); docs/conventions.md (a new size is a parameter with
a guard, never a private literal); docs/extending.md (adding a tunable);
docs/gotchas.md (the sizes tests could not cross before); README.md only under
decision 1(b).

## Risks

- A parameter read in an inner loop costs a field load where a constant
  folded; measure, and hoist it into a local as the loops already do for
  capacities.
- Widening a corpus dilutes older guards: re-measure every guard of each
  property W2 touches and grow its seed block rather than lower a bound.
- A drawn configuration that fails does not replay unless its draw is printed
  where the failure is read; W3's print is part of the definition of done.

## Launch prompt

Start the session on Opus 5.5 at max effort:

```bash
claude --model claude-opus-5-5 --effort max
```

In a session already open, `/model` to Opus 5.5 and `/effort max` do the same.
Then paste:

```
Read plans/testing/21-metamorphic-constants.md and implement it end-to-end.
Plan 20 should have landed first (the ledger, and every configuration green);
if it has not, say so and record runs in your report instead.

Run on Opus 5.5 at max effort. Any agent you spawn for this plan runs on
Opus 5.5 at max effort too (the Agent tool's model "opus", effort "max").
Follow CLAUDE.md's required workflow for every commit: bazel test //... green,
the jaffle-shop example 15/15 with every validation passing, and every stale
doc updated in the same commit. One commit per size family (CSV, sort and
window chunks, parquet pages, spill thresholds, the pool and shards), each with
its guard and a detection proof run against the base commit in a worktree.

Before editing, run ListAgents and git status: if another session has
uncommitted work here, develop in a scratch git worktree outside the repo
(memory note concurrent-sessions-worktree). Probe 20000 seeds or more of every
property whose generator you change, and re-measure its older guards.

Stop and ask before: any of the three decisions the user has not taken, a
default that would change, a benchmark outside its noise, or a defect a newly
crossed size turns up whose fix is a choice of semantics. A defect with one
right answer is fixed in its own commit with a failing-first test.

Report: the table again with what now reaches each size, each guard's counts,
each detection proof, every defect found, and the benchmarks before and after.
```

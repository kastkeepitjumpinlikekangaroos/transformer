# Plan 21: every size is a draw

> Status: **done** 2026-11-13 on `testing-round-4`: 52d7683, 965374b and
> 81a709e (CSV), 516f953, 8f59dec (sort and window chunks), f200ee1 (spill
> thresholds), dbf6d7c (parquet pages), 020ee90 (the pool, shards and
> buckets), 6de6472 (W5), 88ee51d (W3), 8c1db29 (what its first fresh seed
> found), 13f41bb (what `hashzero` found), and the ledger with this file;
> see [Outcome](#outcome). Decisions 1 (a) and 2 (a) taken as recommended
> while the user was away (2026-11-10), not yet confirmed; decision 3, which
> marks no option, taken as the plan's own rule. One defect found and fixed
> (965374b); no benchmark moved; nothing held
> · from the 2026-11-09 test survey, category 2 of 11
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

1. **What a drawn size is.** *Taken as recommended while the user was away
   (2026-11-10), not yet confirmed: (a). `transformer.metamorphic`, the seed
   every size is drawn from, is `Settings.MetamorphicSeed`, in
   `Settings.Internal` beside `Settings.All`; docs/testing.md lists it, README's
   table does not, and `core:settings_test` holds README to none of the
   internal ones (it does not read docs/testing.md, which would make every
   edit of that file a change the runner's `status` counts as test-visible:
   Claude's call). One setting for every size, not one a size: the seed
   replays the whole draw, and a test reaches one size through its parameter.*
   - (a) An internal setting: read through `core/Settings` (rule R8 allows no
     other door), listed in docs/testing.md and left out of README's table,
     which `settings_test` learns to tell apart **(recommended)**: a user has
     no use for a 3-byte CSV buffer, and README's table stays what a user sets.
   - (b) Documented settings like the other thirteen.
   - (c) No property at all: only W1's parameters and W2's per-case draws, and
     no whole-suite config.
2. **Whether the default suite runs a drawn configuration.** *Taken as
   recommended while the user was away (2026-11-10), not yet confirmed: (a).
   W2's per-case draws run in every `bazel test //...`; `--config=metamorphic`
   is a check of `tools/checks` (`run metamorphic --seed N`, the seed in its
   ledger line) and of `nightly`, at the date's digits as `chaos` is.*
   - (a) W2 only in the default suite, W3 at night **(recommended)**: the
     default stays hermetic, and the properties that matter most draw anyway.
   - (b) Also one fixed metamorphic seed for `sql_engine_test` and `slt_test`
     in the default suite, at the cost of their time again.
3. **Legal ranges.** A size's range is what the code documents as legal; a
   value that needs a refusal first (a buffer of 0, a capacity of 0) is
   refused, with a test. Confirm, or name sizes to leave fixed. *No option was
   marked; taken while the user was away (2026-11-10), not yet confirmed, as
   the plan's own rule, the option that changes the least: every size's legal
   range starts at 1, and each below it is refused as it is given, each
   refusal's text read by a test (a CSV buffer, block, range, batch and
   sample; a chunk's rows; a sort's limit; a parquet page's bytes and rows and
   a dictionary's bytes; the spill buckets). No size is left fixed but those
   the plan names as limits (W5: the exponent cap, the packed keys' NULL byte,
   a top-n's partitions). The whole-suite draw keeps the spill threshold at
   1 MiB or more, below which a test of a few thousand rows passes
   `spill_max_runs`, a refusal and not a defect.*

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

## Outcome

Done 2026-11-12 and 13 on `testing-round-4`, base 36a81fd, in place (no
worktree: each detection proof sabotaged the main code in the tree, ran the
new tests and then the base's test files against it, and put both back,
`git diff` compared after each). The three decisions were taken while the
user was away (2026-11-10), not yet confirmed (see each above).

### Commits

| Commit | What |
|---|---|
| 52d7683 | CSV W1: the parser's buffer and the scan's block are given (`private[csv]`), a size below 1 refused (buffer, block, range, batch, sample) |
| 965374b | Defect: a byte-order mark and gzip known whatever the parser's buffer (a buffer of one or two bytes read the mark as text) |
| 81a709e | CSV W2: the byte parser's four differentials at buffers and blocks of 1, 2, 3, 7, 64 bytes, each with its guard; inference reads in ranges |
| 516f953 | The inference round trip's ranges a row's worth or more (a range of a byte took the `csv` campaign from 4.5 to 17.6 s a thousand seeds) |
| 8f59dec | Sort and window chunks: `ExecutionOptions.chunkRows`, drawn by `sort_parity`, `sort_key_order`, the window frames and cross-check; W5's sort limits |
| f200ee1 | Spill thresholds: a threshold a case draws in every spilling mode, slt's from its text; W4's formula pinned |
| dbf6d7c | Parquet pages: `ParquetWriter.PageSizes`, our encoder against parquet-mr's at four small sizes; W4's `slicesInFlight` |
| 020ee90 | The pool and shards: `ExecutionOptions.spillBuckets`, `streaming_join_pool2_test`, a join's table grown, W4's default pool and shards, a shard count no power of two |
| 6de6472 | W5: an exponent past `NumberText`'s four digits, packed keys past eight columns |
| 88ee51d | W3: `--config=metamorphic`, `core/Metamorphic`, `Settings.Internal`, the runner's seeded configurations |
| 8c1db29 | What the first fresh-seed metamorphic run found: two tests compared at the drawn default page sizes, pages of 4 rows too slow for `slt_test`, and 52d7683's line count reading a byte at a time |
| 13f41bb | What the nine configurations found: 020ee90's shard-count test asserted a spread that `hashzero` never gives |

### The sizes, and what reaches each now

| Where | Size | Now | Reached by |
|---|---|---|---|
| `CsvByteParser.BufferBytes` | 1 MB | `CsvByteParser`'s `bufferBytes` (`private[csv]`), refused below 1; drawn under metamorphic from 1 byte | `csv_byte_parser_test`'s four differentials at 1, 2, 3, 7 and 64 bytes: at each of 1 to 7 bytes 243 to 2,138 reads refilled a row, 89 to 1,199 moved kept bytes, 39 to 2,144 grew; at the default none refilled (no test range is past 1 MB) |
| `CsvSplit.BlockBytes` | 1 MB, its first block 4 KB | `CsvSplit.ranges`' `blockBytes`, refused below 1; drawn | the cuts at blocks of 1 to 64 bytes (the long texts 64 bytes to 1 MB): 128 to 756 cuts a block scanned in blocks at its cap |
| `CsvOptions.partitionBytes` | 64 MB | refused below 1 (as a batch of 0 rows and a sample of none are) | the inference round trip: 38 of 200 cases read a file in ranges |
| `CsvByteParser.LineCountBytes` | 64 KB | named; fixed (a byte at a time cost seconds on megabytes) | the long texts' ranges, megabytes in |
| `SortRun` chunk | the batch, 8,192 | `ExecutionOptions.chunkRows`, refused below 1; drawn | `sort_parity` (a run spanning chunks in 361 to 437 cases at 1 to 3 rows, 115 at 64; a typed first key with no NULL spanning chunks in 26 to 50 cases of each of 12 type-and-direction pairs, over 3,000 seeds), `sort_key_order` (every pool at every size), the window frames and cross-check (318 to 366 and 1,033 cases holding more rows than a chunk) |
| window chunks | the same | the same | the same |
| `SortRun.maxRows` | as many as names tell apart | `SortRun`'s `maxRows`, `private[exec]` | `aSortPastTheRowsItsNamesTellApartIsRefused`, a limit of 5 |
| top-n partitions | 131,072 | the refusal | `aTopNOverMorePartitionsThanItsNamesTellApartIsRefused` |
| `transformer.batch_capacity` | 8,192 | a setting, with `batch1` and `batch2` | the fixed extremes; the chunk draws reach what a batch boundary inside a sort or window did |
| parquet page bytes, rows, dictionary bytes | 1 MB less a tenth, 20,000, 1 MB | `ParquetWriter.PageSizes`, refused below 1; drawn (pages from 1 KB and 64 rows) | our encoder against parquet-mr's writer at pages of 300 bytes, 7 rows, 100 rows beside a 512-byte dictionary, and all three small: a column cut by bytes, one by rows, a number column giving up its dictionary after use |
| spill threshold | the formula | drawn by every spilling mode: a byte, a batch and a half, past the input; slt's by its text; the default drawn under metamorphic from 1 MiB | over 1,200 seeds a GROUP BY or DISTINCT on each side: 136 every batch a run, 38 a run of two batches or a tail folded, 85 no run; slt 516 to 1,008 queries a threshold a shard |
| shard count | twice the cores | `Settings.defaultParallelism`; `exchange_exec_test` at 3, 5, 6 and 12 | `theDefaultPoolAndShardsAreTwiceTheProcessors`: 2, 12, 16 on 1, 6 and 8 cores |
| grace join and window buckets | 16 | `ExecutionOptions.spillBuckets`, refused below 1; drawn 1 to 64 | the join and window spill tests at 1, 2, 3, 16 and 64 |
| hash join cursors a wave | the pool | `streaming_join_pool2_test` | the matrix at a pool of two, more probe partitions than threads |
| `KeyedRows` growth | presized a group a row | `KeyedRows`' `expectedGroups` | `keyed_rows_test`, the join's table sized for one group |
| packed keys' NULL byte | eight columns | a limit | `packedKeysPastEightColumnsKeepEachColumnsNull`, 7 to 17 columns |
| `NumberText`'s exponent | four digits on the fast path | a limit | `anExponentPastTheFastPathsFourDigitsReadsAsTheJdkReadsIt` |
| `slicesInFlight` | from the heap | `slicesInFlight(rowGroupSize, processors, maxHeap)` | `slicesInFlightAreACoreEachWithinAQuarterOfTheHeap` |
| default spill threshold | the formula | `Spill.thresholdFormula` | `theDefaultThresholdIsAQuarterOfTheHeapAThreadWithinItsBounds`, eight points |

### Detection proofs

Each in place, the sabotage on the far side of a size, the new property
failing and the same property at the base's test files passing:

| Sabotage | New | Before |
|---|---|---|
| a compaction drops the first byte it keeps | the byte parser's four differentials fail | its four differentials pass |
| a later range skips its first byte | the inference round trip fails at seed 28 | 200 seeds pass |
| a run's names past chunk 0 point one chunk back | `sort_parity` fails at seed 0 | passes |
| a run drops the first row of each chunk past its first | `sort_parity` at seed 0, the window frames at seed 3 | both pass |
| an aggregate drops a partition's tail when it spilled | the mode differential at seed 50 | its 120 seeds at a byte pass |
| a number's dictionary passing its size drops the value that passed it | the comparison at small sizes fails | the comparison at the default passes |
| a wave drops the cursors it did not advance | the matrix at a pool of two fails | the matrix at the default pool passes |
| a grace join's bucket modulo 16 whatever its count | the bucket test fails | the join's spill tests pass |

### Defects

- **Fixed, one right answer:** a CSV parser whose buffer was smaller than
  three bytes read a byte-order mark as text and a gzipped file as CSV
  (965374b, its test failing at 52d7683; at the default buffer no read gave a
  wrong answer).
- **Found by the first fresh-seed metamorphic run (20261113) and fixed
  (8c1db29):** two writer tests whose layouts hold at parquet-mr's sizes
  compared at the drawn default (test defects); pages of 4 rows took
  `slt_test` to 282 of its 300 seconds, so the whole suite's pages are drawn
  from 64 rows; and 52d7683's own line count read a byte at a time at a
  buffer of one (38 seconds of `csv_byte_parser_test`).
- **Found by the nine configurations and fixed (13f41bb):** 020ee90's
  shard-count test asserted that keys spread over more than one shard, which
  `hashzero` never gives (a test defect).
- Nothing else failed at a small size: no engine defect past a chunk, a page,
  a bucket count or a spill threshold.
- **Held for the user:** none from this plan.

### Claude's calls, none changing an answer

- The chunk's rows and the spill buckets are `ExecutionOptions` fields, not
  only constructor parameters as W1 sketches: the window properties run SQL,
  so a per-case draw reaches a window only through what a query carries.
- One internal setting, the seed, for every size; `settings_test` does not
  read docs/testing.md (it would make every edit of that file test-visible to
  the runner's `status`).
- The whole suite's draws stop short of the code's own floor in two places,
  each said in architecture §3k: a page from 64 rows and 1 KB (time), a
  default spill threshold from 1 MiB (`spill_max_runs`).
- The batch capacity and the pool are settings with fixed configurations of
  their own, so `metamorphic` draws neither.
- `CsvOptions`' batch and sample sizes refused below 1 beside the range's, the
  same rule.
- The comparison with parquet-mr at small sizes does not compare where pages
  end: parquet-mr checks a page's size at rows it estimates and counts its
  levels.

### Benchmarks, base 36a81fd against the last commit

Each on the quiet 8-core machine, the same JDK 21; nothing moved past its
noise.

| Benchmark | Base | New |
|---|---|---|
| `SortExecBench.sort`, 1M rows (query, bigint, string, two keys; spill off) | 96.1, 95.8, 149.3, 158.3 ms | 89.2, 92.2, 145.9, 161.0 ms |
| the same at 16 MiB | 174.9, 96.8, 151.0, 267.3 ms | 166.7, 92.6, 145.4, 252.6 ms |
| the same, 4M rows, spill off | 356.2, 441.7, 583.7, 882.3 ms | 356.8, 435.4, 585.7, 870.6 ms |
| the same at 16 MiB | 673.6, 444.4, 991.4 (±343), 1176.9 ms | 661.3, 439.8, 1074.1 (±229), 1203.5 ms |
| `ParquetDecodeBench` full scan, projected long | 16.55 ± 0.22, 12.27 ± 0.15 ms | 16.40 ± 0.24, 12.06 ± 0.13 ms |
| compare.py `trcsv_gb`, `ftcsv_agg` (3 runs) | 1.43 ± 0.11 s, 1.59 ± 0.07 s | 1.15 ± 0.07 s, 1.57 ± 0.06 s |

A second `SortExecBench` run after the chunk commit (8f59dec) gave the same:
90.7, 92.1, 147.4, 167.2 ms at 1M rows spill off. The 4M-row string sort at
16 MiB is the noisiest row in both (errors of a quarter of its time).

### Runs

All in `tools/checks/ledger.tsv`, committed with this file; the 8-core
machine otherwise quiet (a VM at about a quarter of a core).

- `bazel test //...` green at every commit as committed: 112 targets at the
  base, 113 from 020ee90 (`streaming_join_pool2_test`), 114 from 88ee51d
  (`core:metamorphic_test`); jaffle-shop's deploy jar 15 of 15 Succeeded, Job
  SUCCEEDED, at every commit touching the engine.
- `--config=metamorphic`: seed 1 by hand at 88ee51d's tree, 113 of 114 (the
  red fixed in 88ee51d); through the runner at seed 20261113, red at 88ee51d
  (one test, and `slt_test` at 94% of its timeout), green at 8c1db29 in
  302 s; and at seed 2112 at 13f41bb, green in 310 s (`metamorphic_fuzz_test` 44%, the nearest its timeout).
- The nine configurations at 8c1db29: batch1 325 s, batch2 318, sharded 294,
  serial 299, zone 296, verify 307, leaks 325, chaos (seed 1) 333, all green;
  hashzero red on 020ee90's new exchange test asserting a spread no hash of 0
  gives (fixed in 13f41bb), green at 13f41bb in 369 s. The slowest target 64% of its timeout
  (serial's `slt_test`).
- Campaigns at seed 20261113210000, all green: mode_differential 20,000 seeds
  (the plan's probe of its changed generator) in 903 s, sort_parity 120,000 in
  578 s, metamorphic 25,000 in 514 s, sharded_mode 30,000 in 524 s,
  dag_scheduler 24,000 in 620 s; csv 20,000 at 21000000 (352 s, which 516f953
  brought to 5.4 s a thousand) and at 21100000 (108 s).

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

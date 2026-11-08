# Plan 16: Close the gap to DuckDB

> Status: **in progress** (started 2026-11-08; seven commits landed on
> `main`, unpushed, listed under "What landed"). Not a plan written ahead
> like 13-15 but a log kept as the work went: the harness, where each query
> started and where it is, what each change bought and why, the calls taken
> without asking, and what is left with the evidence for it.

## Goal

`transformer query` as close as it can get to the DuckDB CLI's times on the
same SQL over the same files, every answer checked against DuckDB's, without
giving up what the project is: JSqlParser for the AST only, its own planner
and executor, strict SQL semantics (no copied coercions), Scala 2.13 on JDK 21.

Not the goal: beating DuckDB at queries it answers from metadata or by
skipping the scan (a `COUNT(*)` from the footer is 30 ms in DuckDB, and most
of `transformer`'s 0.5 s is the JVM starting), or matching its memory use.

## The harness

[`benchmarks/duckdb/compare.py`](../../benchmarks/duckdb/compare.py), documented
in [docs/benchmarking.md](../../docs/benchmarking.md) §6: each engine a fresh
process per query, wall time and peak RSS from `/usr/bin/time -l`, runs
alternating between the engines, results checked against DuckDB's (rows
sorted, numbers to six significant digits). `profile <query>` runs one query
under JFR and prints the hottest frames, the evidence behind every change
below.

Machine: Apple M4, 8 cores, 16 GB; JDK 21 (bazel's `remotejdk21`), the
launcher's `-XX:MaxRAMPercentage=75.0`; DuckDB v2.0.0 with its defaults. The
machine ran with 9.8 of its 11 GB of swap in use by other processes, so the
numbers move run to run, DuckDB's too (its `ob_copy_filter` took 1.9 s in one
run and 3.6 s in the next): `sn_gb` in particular reads 3.8 GB of files and
ran in 11 s alone and 35 s beside the other suites. Read the medians with
their spreads.

## Where it started, and where it is

3 runs each, medians. `base` is `32d4340`, before this round; `now` is
`4463ae9` for every query but the two COPYs, whose `now` is `a2b729e`
(`ob_copy_filter` 13.65 s and `tr_sort_copy` 4.38 s at `4463ae9`).
Ratio = now / DuckDB.

| Query | DuckDB | base | now | ratio |
|---|---|---|---|---|
| `ob_count` `COUNT(*)` | 0.03 s | 0.48 s | 0.49 s | 15x |
| `ob_sum_float` SUM/MIN/MAX of 3 FLOATs | 0.54 s | 2.84 s | 1.67 s | 3.1x |
| `ob_avg_bigint` AVG of a BIGINT difference | 0.63 s | 3.83 s | 2.20 s | 3.5x |
| `ob_filter_num` 2 FLOAT comparisons, COUNT | 0.54 s | 5.28 s | 2.06 s | 3.8x |
| `ob_filter_str` `change_side = 'BUY'`, COUNT | 0.25 s | 3.39 s | 1.51 s | 6.0x |
| `ob_like` `market_id LIKE '0xab%'`, COUNT | 0.05 s | 5.66 s | 0.92 s | 18x |
| `ob_case_sum` SUM(CASE ...) | 0.90 s | 8.00 s | 3.37 s | 3.7x |
| `ob_gb_side` GROUP BY a 2-value string | 0.76 s | 5.15 s | 2.49 s | 3.3x |
| `ob_gb_hour` GROUP BY `ts - ts % 3600000` | 1.13 s | 6.58 s | 2.33 s | 2.1x |
| `ob_gb_market` GROUP BY `market_id`, top 10 | 0.83 s | 7.92 s | 2.24 s | 2.7x |
| `ob_summary` 16 aggregates, 6-conjunct WHERE | 2.91 s | 26.91 s | 6.69 s | 2.3x |
| `ob_count_distinct` COUNT(DISTINCT token_id) | 0.25 s | 5.39 s | 1.55 s | 6.2x |
| `ob_topn` ORDER BY ... LIMIT 10 | 0.20 s | 7.72 s | 2.49 s | 12x |
| `ob_join_mk` join to 124K markets, GROUP BY | 0.67 s | 7.26 s | 2.69 s | 4.0x |
| `ob_copy_filter` COPY 20M rows to one parquet | 1.93 s | 51.69 s | 3.81 s | 2.0x |
| `tr_gb` GROUP BY over 4.1M trades | 0.04 s | 1.12 s | 0.89 s | 22x |
| `tr_window` ROW_NUMBER() per market | 0.32 s | 2.92 s | 2.40 s | 7.5x |
| `tr_sort_copy` ORDER BY 5 keys, COPY | 0.41 s | 5.06 s | 2.56 s | 6.2x |
| `tr_join_mk` join to markets, GROUP BY | 0.05 s | 1.24 s | 1.01 s | 20x |
| `ft_self_join` 5.6M rows to themselves | 0.19 s | 2.85 s | 2.05 s | 11x |
| `sn_gb` 51M rows of JSON text, GROUP BY | 9.44 s | 21.94 s | ~11 s alone | 1.2x |
| `trcsv_gb` GROUP BY over a 727 MB CSV | 0.26 s | 6.79 s | 1.37 s | 5.3x |
| `ftcsv_agg` 4 aggregates over a 983 MB CSV | 0.37 s | 9.13 s | 1.95 s | 5.3x |

Every result matched DuckDB's, in every run.

## What landed

One commit per workstream, each through `bazel test //...` and jaffle-shop;
each commit message has its own measurements and tests.

1. **`3f8bd6f` read/parquet: pages decoded in bulk.** `ColumnChunkReader`
   decodes a row group's pages straight into the typed vectors: RLE /
   bit-packed levels and dictionary indices a run at a time, PLAIN values a
   range at a time, each dictionary once a chunk with its strings converted on
   first use. parquet-mr still reads, decompresses and checks the pages. Why:
   79% of a three-FLOAT scan's CPU was parquet-mr's `ColumnReader` reading one
   index at a time, and 50-70% of a `GROUP BY market_id` the reader's intern
   map hashing every string.
2. **`7eeab24` core, sql: typed kernels.** Comparisons, casts, arithmetic,
   AND/OR and the filter's gather read primitive arrays with no per-row type
   match or NULL test; a cast of a literal is worked out once; a literal LIKE
   is string searches, not a regex; a GROUP BY updates one aggregate at a time
   over a batch and gives a run of one key its states with no lookup.
3. **`fac5737` read/parquet, sql:** a partition opens its file over the footer
   its view read (40 ms of CPU each of 18 partitions); a GROUP BY of one
   computed key a long holds takes the long-keyed map; a string compared with
   a constant or matched by LIKE answers a run of one `String` instance once.
4. **`b33d411` read/csv, core, job: CSV off its bytes, on several threads.**
   `CsvByteParser` parses a UTF-8 file's bytes (the char reader was 68% of a
   CSV scan); `CsvSplit` cuts a file past 64 MB into ranges where rows start,
   found by scanning each chunk from every parser state in parallel; Clinger's
   fast path reads a decimal of at most 15 digits with one exact operation.
5. **`4463ae9` read/parquet: LIKE prefixes reach the statistics.** `c LIKE
   'p%'` prunes row groups as `c >= 'p' AND c < successor('p')` in unsigned
   byte order, which every engine's string order agrees with on a prefix.
6. **`82e52f0`**: a test, a comment and two docs that still described the
   intern cache commit 1 removed.
7. **`a2b729e` write/parquet, cli: the column writer, one file on several
   threads.** `RowGroupEncoder` drives
   parquet-mr's column writers from the vectors a column at a time, where its
   record API (a call a row and two a cell) took most of a write's CPU; a
   `COPY` to one file (`writeSliced`) cuts its rows into slices, encodes each
   on the pool while the next fills and appends the row groups in order.
   `ob_copy_filter` 13.65 -> 9.45 s on the column writer, 3.81 s sliced;
   `tr_sort_copy` 4.38 -> 3.95 -> 2.56 s. The full orderbook day (326M rows)
   to one file: 72 s at `-Xmx2g`, where one slice is held beside the one
   filling (about 3.5 minutes before), and 37 s at the default heap, 8 slices,
   3.3 GB peak; to 18 part files: 35 s at `-Xmx2g`, about 70 s before.

Every commit kept jaffle-shop at 15/15; the polymarket example (14 Succeeded,
2 ValidationFailed, 1 Skipped, as it should) took 31 s at `a2b729e` where it
took 90 s on 2026-10-30, `stg_orderbook` 77.4 -> 24.8 s and `stg_snapshots`
58.0 -> 20.6 s.

Fuzz campaigns run beyond the suite: `parquet_fuzz_campaign` seeds
300000-319999 (commit 1) and `csv_fuzz_campaign` 540000-579999 (commit 4),
green; the CSV oracle found three defects before commit 4 landed, each pinned
by a test.

## Calls taken without asking

The user asked for speed and named no limits beyond the repo's rules; these
are the visible changes made on the way, for confirmation:

- **A large UTF-8 CSV input is several partitions** (commit 4): a job's table
  that reads one as it is writes a part file per ~64 MB range, as one over a
  large parquet file does; `read_partition_size_bytes` is now a CSV input's
  option too. Rows keep file order.
- **A one-file parquet write has more, smaller row groups** (commit 7): a row
  group ends with its slice (four row groups' worth of rows as the engine
  counts them), so the 20M rows of `ob_copy_filter` are 68 row groups, not 6,
  and the file is 7% larger. Slices of two row groups made it 15% larger and
  no faster; eight, 2.5% and no faster, with more memory. A slice held is
  memory a one-thread write did not use: at most a quarter of the heap, as
  `Spill.estimateBytes` counts it (each string in full); below 1.5 GB of heap
  nothing is held and each batch is encoded as it comes, into the same row
  groups.
- **A NULL in a REQUIRED parquet column fails the write** (commit 7), naming
  the column; the record writer did not check (parquet-mr validates records
  only when asked to). Every schema a query or a job writes makes each column
  nullable, a file's REQUIRED column included (`COPY t TO` of one writes it
  OPTIONAL, as before), so only a caller of the writer that builds a field
  that is not nullable and puts a NULL in it reaches this.
- **Bytecode rule R2's allowlist** (commit 2) names `MinMaxState.offerDouble`
  in place of `updateAt`, `updateBatchAt` and `merge`: the same decided
  `Double.compare` tie-break, now in one place.

## What is left, with the evidence

Largest ratios first; each needs a profile before code, as the ones above had.

- **Starting the JVM.** `SELECT 1` takes ~0.35 s: 4,499 classes load (Hadoop
  450, parquet's shaded Thrift 400, JSqlParser 208), and short queries run
  interpreted. That is most of `ob_count`, `ob_like`, `tr_gb` and
  `tr_join_mk` (15-22x). An AppCDS archive measured 0.10 s for `SELECT 1` and
  0.98 -> 0.70 s for `tr_join_mk`, but bazel's launcher passes `jvm_flags`
  without expanding `$HOME`, so it cannot point at a per-user archive by
  default: document `--jvm_flag=-XX:+AutoCreateSharedArchive
  --jvm_flag=-XX:SharedArchiveFile=<path>` as an opt-in, or ask the user
  whether the launcher may write an archive somewhere fixed.
- **Top-N** (`ob_topn` 12x): DuckDB reads few row groups, its threshold
  pruning them by their statistics as the scan goes. A FLOAT sorted DESC
  cannot trust a file's maximum (writers leave NaN, which sorts above every
  number, out of it, and parquet-mr 1.14 records no NaN count), so this needs
  a rule for when the statistics prove no NaN, or an ASC/integer-only first
  step.
- **Scans per row** (`ob_filter_str` 6x, `ob_filter_num` 3.8x): what is left
  after the decoder and the kernels is 27-40 ns of CPU a row on 8 threads for
  one or two columns; profile first (allocation per batch, the gather after a
  filter that only a COUNT reads, page reading).
- **Joins and windows** (`ft_self_join` 11x, `tr_window` 7.5x, `tr_join_mk`):
  `WindowExec` still sorts through the boxed comparator plan 15 replaced in
  `SortExec` (plan 15 Q4).
- **COUNT(DISTINCT)** (6x) and **the writer's dictionary**: parquet-mr hashes
  every value's bytes (`Binary.hashCode` and `equals`, 41% of a write's CPU,
  and the statistics' byte comparisons 12%); an encoder keyed on the shared
  `String`, whose hash it caches, would skip both.
- **CSV doubles of 16-17 digits** still go to `Double.parseDouble`;
  Eisel-Lemire would take them on the fast path.

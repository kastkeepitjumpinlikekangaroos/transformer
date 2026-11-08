# Plan 16: Close the gap to DuckDB

> Status: **in progress** (started 2026-11-08; twelve commits landed on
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

3 runs each, medians, every suite in one run alternating with DuckDB (whose
own times move a little run to run). `base` is `32d4340`, before this round;
`now` is `511b51e`, after commit 12. Ratio = now / DuckDB. `sn_gb` reads 3.8
GB of files and holds 6 GB beside DuckDB: in the full run, on a machine with
9.8 of its 11 GB of swap in use by other programs, it took 35.9 s, where it
took ~11 s alone at `4463ae9`. Re-running it alone with the launcher's heap
(three quarters of 16 GB) beside DuckDB is when the machine restarted:
measure it at `-Xmx4g` (`--jvm=-Xmx4g`), or leave the `sn` suite out, on a machine
that tight. `tr_print_csv` is faster than DuckDB's CLI at printing.

| Query | DuckDB | base | now | ratio |
|---|---|---|---|---|
| `ob_count` `COUNT(*)` | 0.03 s | 0.48 s | 0.38 s | 12x |
| `ob_sum_float` SUM/MIN/MAX of 3 FLOATs | 0.57 s | 2.84 s | 1.34 s | 2.4x |
| `ob_avg_bigint` AVG of a BIGINT difference | 0.67 s | 3.83 s | 1.76 s | 2.6x |
| `ob_filter_num` 2 FLOAT comparisons, COUNT | 0.55 s | 5.28 s | 1.43 s | 2.6x |
| `ob_filter_str` `change_side = 'BUY'`, COUNT | 0.25 s | 3.39 s | 1.14 s | 4.5x |
| `ob_like` `market_id LIKE '0xab%'`, COUNT | 0.05 s | 5.66 s | 0.74 s | 16x |
| `ob_case_sum` SUM(CASE ...) | 0.82 s | 8.00 s | 2.71 s | 3.3x |
| `ob_gb_side` GROUP BY a 2-value string | 0.76 s | 5.15 s | 2.34 s | 3.1x |
| `ob_gb_hour` GROUP BY `ts - ts % 3600000` | 1.08 s | 6.58 s | 2.15 s | 2.0x |
| `ob_gb_market` GROUP BY `market_id`, top 10 | 0.81 s | 7.92 s | 1.91 s | 2.4x |
| `ob_summary` 16 aggregates, 6-conjunct WHERE | 2.77 s | 26.91 s | 6.00 s | 2.2x |
| `ob_count_distinct` COUNT(DISTINCT token_id) | 0.25 s | 5.39 s | 1.50 s | 6.0x |
| `ob_topn` ORDER BY ... LIMIT 10 | 0.20 s | 7.72 s | 2.31 s | 12x |
| `ob_join_mk` join to 124K markets, GROUP BY | 0.66 s | 7.26 s | 2.64 s | 4.0x |
| `ob_copy_filter` COPY 20M rows to one parquet | 2.20 s | 51.69 s | 3.58 s | 1.6x |
| `tr_gb` GROUP BY over 4.1M trades | 0.04 s | 1.12 s | 0.68 s | 17x |
| `tr_window` ROW_NUMBER() per market | 0.34 s | 2.92 s | 2.30 s | 6.8x |
| `tr_sort_copy` ORDER BY 5 keys, COPY | 0.44 s | 5.06 s | 2.31 s | 5.3x |
| `tr_print_csv` 4.1M trades printed as CSV | 5.87 s | not measured | 3.15 s | 0.5x |
| `tr_join_mk` join to markets, GROUP BY | 0.05 s | 1.24 s | 0.77 s | 15x |
| `ft_self_join` 5.6M rows to themselves | 0.15 s | 2.85 s | 1.50 s | 10x |
| `sn_gb` 51M rows of JSON text, GROUP BY | 8.39 s | 21.94 s | 35.91 s, ~11 s alone | 1.3x alone |
| `trcsv_gb` GROUP BY over a 727 MB CSV | 0.26 s | 6.79 s | 1.58 s | 6.1x |
| `ftcsv_agg` 4 aggregates over a 983 MB CSV | 0.38 s | 9.13 s | 1.68 s | 4.4x |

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
8. **`14fe55f` benchmarks, plans**: `compare.py`, docs/benchmarking.md §6 and
   this file.
9. **`2fb4734` core, sql: a filter gathers only what reads it reads, and
   compares without a branch or a copy a row.** Under a projection or an
   aggregate a filter keeps only the columns that operator reads
   (`PhysicalPlanner.keptBy`, `FilterExec.keep`; a `COUNT(*)` with a WHERE
   gathers none); `Ops.floatCompare`, the kept-row indices and the AND/OR folds
   take no branch on a row's value (the if-chain was 47% of a two-FLOAT
   filter's CPU, mispredicted at half its rows); a binder's `CAST(col AS
   DOUBLE)` compared with a constant reads the column in place; a string
   compared with a constant is answered once for each of the last four
   `String` instances. `ob_filter_num` 2.17 -> 1.67 s, `ob_filter_str` 1.45 ->
   1.32, `ob_case_sum` 3.44 -> 2.89, `ob_summary` 7.21 -> 6.07; polymarket 31
   -> 21 s.
10. **`65cad6d` read/parquet, write/parquet: no wait for a native codec
    library.** zstd-jni and snappy-java load from a temporary copy of
    themselves every run, which macOS checks before loading: 0.17 s before the
    first page of every query over a ZSTD file, every polymarket file.
    `PageCodecs` decodes SNAPPY with aircompressor (in Java, shipped with
    parquet-mr) and ZSTD with aircompressor until zstd-jni has loaded on a
    thread of its own, then with zstd-jni's byte-array call (faster than
    parquet-mr's stream wrapper); the writer compresses SNAPPY with
    aircompressor, always, so a page's bytes do not depend on timing.
    `tr_gb` 0.91 -> 0.80 s, `tr_join_mk` 1.06 -> 0.88, `ob_topn` 2.76 -> 2.36,
    `ob_avg_bigint` 2.48 -> 1.84, `ob_like` 0.93 -> 0.74.
11. **`8dac840` read/parquet: no Hadoop file system.** `FileSystem.get` made
    every file system on the classpath (`ViewFileSystem` logging the user in
    through JAAS) and Hadoop's `Configuration` loaded an XML parser: 1,270
    classes and 0.12 s before a query's first footer. `LocalParquetFile`
    reads through `java.nio` with parquet-mr's plain read options; a
    partition's reader decodes the footer again, filtered to its own row
    groups and checked against the view's footer, since parquet-mr takes a
    footer only through a Hadoop `Path`; a partition opens the file only at
    its first row group the statistics do not rule out. `ob_count` 0.48 ->
    0.36 s, `tr_gb` 0.80 -> 0.67, `tr_join_mk` 0.88 -> 0.76, `ob_summary`
    5.92 -> 5.57.
12. **`511b51e` sql/exec: an exchange routes a batch, not a row.** A batch's
    shards are worked out a key column at a time (`HashPartitioner.shardsOf`,
    the same pinned hash) and each shard's rows gathered a column at a time,
    where a type match a cell and a virtual `copyTo` a cell were a third of a
    sharded join's CPU. `ft_self_join` 1.77 -> 1.48 s.

Every commit kept jaffle-shop at 15/15; the polymarket example (14 Succeeded,
2 ValidationFailed, 1 Skipped, as it should) took 31 s at `a2b729e` where it
took 90 s on 2026-10-30, `stg_orderbook` 77.4 -> 24.8 s and `stg_snapshots`
58.0 -> 20.6 s.

Fuzz campaigns run beyond the suite: `parquet_fuzz_campaign` seeds
300000-319999 (commit 1) and 320000-329999 (commit 11),
`csv_fuzz_campaign` 540000-579999 (commit 4), `expr_parity_fuzz_campaign`
600000-799999 and `mode_differential_fuzz_campaign` 600000-604999 (commit 9),
green; the CSV oracle found three defects before commit 4 landed, each pinned
by a test.

### Found on the way

- **`forced_plan_fuzz_campaign` seed 601791 fails, before this round's work
  too** (reproduced at `14fe55f` in a worktree): `SELECT t1.c1, VAR_SAMP(t1.c0),
  STDDEV_SAMP(t0.c0) FROM r1 t0 JOIN r1 t1 ON ... GROUP BY t1.c1 UNION SELECT
  ...` answers 3 rows where the baseline answers 2 once the first arm's join
  order is forced. `VarianceState` updates by Welford's method, whose rounding
  depends on the order rows arrive in, so a plan that joins the other way
  gives a variance a last bit apart, and UNION's DISTINCT keeps both rows.
  Held for the user: a VAR or STDDEV of integers could sum its rows exactly
  (a count, a sum and a sum of squares, in longs or 128 bits) and divide once
  at the end, the same whatever the order, or the oracle could compare such
  a column within a tolerance, which it does for every other float.
- **G1 grows the heap a scan has no use for.** A scan allocates some 200 KB
  of vectors a batch, which die young; at the launcher's default heap G1
  grew to 3-5 GB on `ob_filter_num` and spent 0.6-2.5 s of system time
  touching new pages, where `-Xmx512m` ran as fast in 0.6 GB. Capping the
  young generation made it worse (the row groups' buffers, which live across
  collections, filled the old generation instead), and an earlier marking
  threshold did not help. Commit 9's in-place comparisons took 128 KB a
  batch off it; the rest is the scan's own vectors.
- **Tried and left out**: reducing a batch to its MIN or MAX before offering
  it, branch-free, made MIN and MAX slower (a new extreme is rare, so the
  per-row branch is predicted); a native library kept between runs in a
  fixed temporary path, which another user could plant a library at.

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

- **Starting the JVM.** `SELECT 1` takes 0.22 s (2,251 classes), opening a
  parquet table 0.09 s more, and a small scan's first run, interpreted while
  the JIT compiles it, 0.1-0.3 s: most of `ob_count`, `ob_like`, `tr_gb` and
  `tr_join_mk` (10-17x). Hadoop's file systems (0.12 s) and the native codec
  libraries' load (0.17 s) are gone (commits 10 and 11). An AppCDS archive
  would take most of the rest, but only a flag at launch makes one
  (`-XX:+AutoCreateSharedArchive -XX:SharedArchiveFile=<path>`), and bazel's
  launcher passes `jvm_flags` without expanding `$HOME`: document it as an
  opt-in, or ask the user whether the launcher may write an archive
  somewhere fixed.
- **Top-N** (`ob_topn` 12x): DuckDB reads few row groups, its threshold
  pruning them by their statistics as the scan goes. A FLOAT sorted DESC
  cannot trust a file's maximum (writers leave NaN, which sorts above every
  number, out of it, and parquet-mr 1.14 records no NaN count), so this needs
  a rule for when the statistics prove no NaN, or an ASC/integer-only first
  step.
- **Scans per row** (`ob_filter_str` 4x, `ob_sum_float` 2.4x): what is left
  is mostly gathering each row's value from its chunk's dictionary
  (`DictionaryValues.floats` and `objects`, a reference store with its GC
  barrier a string) and decompressing pages. DuckDB keeps a dictionary
  column's indices and answers a filter or a GROUP BY on the dictionary's
  entries; a dictionary-encoded `StringVector` would let the string kernels
  do so too, at the cost of every consumer of `StringVector.values`.
- **Joins and windows** (`ft_self_join` 10x, `tr_window` 7x): a join on a
  string and a number keys a `java.util.HashMap` by boxed `Object[]` pairs
  (`ObjectArrayCodec`): `HashMap.getNode`, `ObjectArrayKey.equals`,
  `String.hashCode` and `Long.valueOf` are 45% of the self-join's CPU. A
  table of build-row indices keyed by a row's hash, its keys compared in the
  build side's columns, would allocate nothing a probe. `WindowExec` still
  sorts through the boxed comparator plan 15 replaced in `SortExec` (plan 15
  Q4).
- **COUNT(DISTINCT)** (6x) and **the writer's dictionary**: parquet-mr hashes
  every value's bytes (`Binary.hashCode` and `equals`, 41% of a write's CPU,
  and the statistics' byte comparisons 12%); an encoder keyed on the shared
  `String`, whose hash it caches, would skip both.
- **CSV doubles of 16-17 digits** still go to `Double.parseDouble`;
  Eisel-Lemire would take them on the fast path.

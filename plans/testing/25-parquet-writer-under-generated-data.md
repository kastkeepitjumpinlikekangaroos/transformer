# Plan 25: the engine's parquet writer under generated data

> Status: **done** 2026-11-13 on `testing-round-4` (15b7d41, f8382e4, d9d23e6,
> 48d7436, 8bfb04e, 8dcf968 and the ledger; both decisions taken as recommended
> while the user was away (2026-11-10), not yet confirmed; three writer
> defects found and fixed; held: parquet-mr's own filters skip a NaN row of a
> file whose bounds leave NaN out, as decision 2 (a)'s and pyarrow's do, and
> a zero bound's sign) · from the 2026-11-09 test survey, category 5 of 11
> (our own writer) · Effort: 4-5 days · Risk: low-medium (test work, plus
> small writer fixes it may call for) · Depends on:
> [21](21-metamorphic-constants.md) (page, dictionary and slice sizes a test
> can lower) and [22](22-pushdown-soundness.md) (what statistics must mean) ·
> Run on: Opus 5.5 at max effort (see [Launch prompt](#launch-prompt))

## Why

plans/perf/16 replaced parquet-mr's column writer with the engine's own
(`write/parquet/ColumnEncoder.scala`, 660 lines): dictionary building, the
fall back to PLAIN, page cutting, statistics fed a page at a time, and a file
written on several threads a slice of row groups at a time
(`ParquetWriter.writeSliced`). Every output a job produces goes through it.

The fuzz property for parquet deliberately never uses it: `ParquetGen` has
parquet-mr write every file, so the reader is checked against another writer
(plans/robustness/06). Nothing does the converse. Velox keeps a writer fuzzer
for this: random tables through the writer, read back and compared with a
reference.

### Findings

From the survey's parquet audit and coverage run (2026-11-09):

1. **One seed holds the encoder.** `ourEncoderWritesWhatParquetMrsWriterWrites`
   (`read/parquet/ParquetRoundtripTest.scala:496`) writes one table of 30,000
   rows from one seed and reads it back with parquet-mr only, never with the
   engine's reader. The SQL logic tests' `parquet` mode writes small tables
   through the writer and reads them with the engine's reader only.
2. **The fall back from a dictionary is reached for strings only.** For a
   number it needs more than 1 MB of distinct values in one chunk (131,073
   longs), which no test writes (`ColumnEncoder.scala:229-244, 340-350`;
   coverage: `:240-241` run by hand tests only, `:280-282` never).
3. **No test can cut a page.** The page size, the page's row limit and the
   dictionary size (`ColumnEncoder.scala:61-63`) have no option, and
   `ParquetWriter.Properties` is a private val (`ParquetWriter.scala:262-265`),
   so a page boundary needs 20,000 rows or megabytes of values.
4. **The sliced and partitioned writes are outside every generated test.**
   78 of `ParquetWriter.scala`'s 252 executable lines are run by hand-written
   tests only, the slicing among them. `slicesInFlight` (`:394-398`) is
   computed from the heap and tested at the test JVM's heap alone.
5. **Two range tests cannot fail on a wrong row group.**
   `largeFileSplitsIntoMultiplePartitionsWhenTargetIsSmall` and
   `projectionStillWorksWithRowGroupSplit` (`ParquetRoundtripTest.scala:338,
   411`) write the same rows into every group and check counts and min/max.
   No test asserts that a partition whose groups are all pruned opens no file
   (inferred).
6. **The ZSTD decoder is chosen by timing.** `PageCodecs.scala:76-104` decodes
   in Java until zstd-jni has loaded on a background thread. One test forces
   both decoders, on one-shot frames (`ParquetRoundtripTest.scala:607`); in a
   file read, which one runs depends on when the library finished loading.
7. **A written file's bytes are not the same from run to run.** The perf
   round noted that the footer's set of encodings is a `HashSet` whose order
   varies (memory note `duckdb-gap-round`); the rows are equal, the bytes are
   not.
8. **The library compressor may be untested.** The default suite never runs
   `PageCodecs.scala:54`, which an output with `compression: gzip` should
   take. From coverage; confirm which codecs the writer's tests write.

## What exists now

- `ParquetWriter.writeAll`, `writeSliced`, `writePartitioned`; options
  `compression` (`snappy`, `gzip`, `uncompressed`), `parquet_row_group_size`,
  `parquet_write_parallelism`.
- `read/parquet:external_parquet`: parquet-mr's own reader and writer as a
  test library, with stringifiers for every type.
- `fuzz/DataGen`: tables of all ten types, with NULL densities and values at
  their types' edges.
- `parquet_roundtrip_test`: sliced writes byte-identical on any thread count,
  no file left on failure, statistics and encodings equal to parquet-mr's for
  one table, REQUIRED columns.

## What to build

### W1. The property

`fuzz:parquet_writer_fuzz_test` and its campaign. A case is a `DataGen` table
(every type, NULL densities none, some, half and all, long and short strings,
values repeated and distinct), a write path (`writeAll`, `writeSliced` at 1 to
4 threads, `writePartitioned`), a codec, and plan 21's sizes drawn small: page
bytes, page rows, dictionary bytes, row-group bytes, slice groups. Then:

- parquet-mr's reader reads the file and gives the table's rows, in order;
- the engine's reader gives the same rows, under every partition target;
- the footer's statistics, min, max and null count for each chunk, equal
  what a pass over the rows computes, under plan 22's rule for floats (what
  is written must make no reader drop a NaN or a zero);
- the encodings the footer lists are the ones the pages use;
- a second write of the same table gives the same bytes (finding 7).

Guards, by the repo's rule: a case count for each write path, codec and type;
a page cut by bytes and one by rows; a dictionary that fell back, for a
number and for a string; a chunk with no dictionary; an all-NULL page; a
slice boundary inside a run of equal values; more slices than threads.

### W2. What the hand tests cannot fail on (finding 5)

The two range tests write distinct rows a group and compare contents. A test
counts files opened (the leak audit's register sees every open) for a scan
whose partitions are all pruned: none.

### W3. Both ZSTD decoders, on files (finding 6)

A test hook chooses the decoder, and `parquet_fuzz_test`'s ZSTD files are
read under each; the two must give the same bytes. The switch itself (a page
decoded in Java, the next by the library, mid-file) gets a test of its own.

### W4. Every codec the writer offers (finding 8)

Each of `snappy`, `gzip` and `uncompressed` is written by W1 and read by both
readers. If `gzip` proves unwritten today, say so in the report.

### W5. Defects the property finds

A defect with one right answer is fixed in its own commit, with a test that
fails first. One that is a choice (what a statistic holds for NaN, whether
byte-identical output is promised) goes to the user.

## Decisions for the user

1. **Whether output bytes are promised.** (a) Yes: the same rows, options and
   thread count give the same file, and the property holds it
   **(recommended)**: a rerun that changes no data should change no hash, and
   the sliced write already promises it across thread counts; (b) only the
   rows are promised.
2. **What the writer records for a float column holding NaN.** Follows plan
   22's decision 1: (a) NaN left out of min and max, as the format says and as
   parquet-mr's statistics do, with the engine's own pushdown never trusting a
   max for `>` **(recommended)**; (b) no min or max written for a chunk that
   holds NaN.

### Taken

Each taken as recommended while the user was away (2026-11-10), not yet
confirmed:

1. **(a)**: the same rows, options and thread count give the same file. The
   bytes were not the same from one JVM to the next: parquet-mr's file writer
   gathers a chunk's encodings in a `HashSet`, which iterates the `Encoding`
   enum's constants by identity hashes, and the footer listed them so
   (finding 7). `ParquetWriter.finish` now reads the footer back as the
   format's Thrift record and lists each chunk's encodings in the order of
   their numbers, written where it lies (f8382e4). The property holds a
   second write of every case to the first's bytes, a sliced write on another
   number of threads too, and `theSameRowsAreTheSameBytesInEveryJvm` has three
   other JVMs write the same files under each codec.
2. **(a)**: NaN is left out of a FLOAT's or DOUBLE's minimum and maximum, a
   chunk's and a page's (48d7436). The decision's premise that parquet-mr's
   statistics leave it out holds for parquet-mr's reader, which sets aside a
   bound that is NaN, and not for its writer, whose comparator made NaN the
   maximum of every chunk holding one, as the engine's writer did before. A
   page of NaN and no other number has no bound, and parquet-mr's column
   index would call a page without one a page of NULLs (which a reader
   filtering `IS NOT NULL` by the index skips): such a page is given to
   parquet-mr with no statistics, which, as for any page without them,
   leaves its chunk no statistics and no column index (Claude's call: Arrow
   drops only the chunk's column index, which parquet-mr's page store has no
   way to do). Held for the user, measured: parquet-mr's own statistics
   filter now skips a NaN row of such a file that its record filter keeps
   (`notEq(d, 5.0)` over a row group of `5.0, NaN, 5.0`; `not(gt(d, 5.0))`
   over `7.0, NaN`), as it does in a file pyarrow wrote; option (b) would
   lose no row in any reader (docs/gotchas.md, "What the parquet writer
   property held out").

## Decisions already made

- A decimal off its declared scale or precision is refused by the writer,
  never rounded; a NULL in a REQUIRED column fails the write (plans/perf/16).
- A one-file write of several row groups cuts slices of four groups (the perf
  round's call, unconfirmed by the user: restate it in the report).
- parquet-mr is the only other reader on the classpath; pyarrow, where
  wanted, runs offline and its answers become data.

## Tests

`fuzz:parquet_writer_fuzz_test` with its campaign and guards, each guard
measured over 20,000 seeds before its bound is set; a detection proof for the
property per check (a statistic off by one value, a slice written out of
order, a dictionary index width one bit short, each must fail it within the
default budget); W2's two rewritten tests and the pruned-scan test; W3's
decoder tests.

## Docs

README.md (Parquet output: codecs, what a footer holds, the bytes promise if
decision 1 takes it); docs/testing.md (the property, its guards, how it
differs from `parquet_fuzz_test`); docs/architecture.md (the encoder's page
and dictionary rules as the property states them); docs/gotchas.md (the
`HashSet` order, the decoder chosen by timing); docs/extending.md (adding a
type or an encoding to the writer: its row in the property).

## Risks

- A property that writes files is slow: keep tables small, sizes smaller, and
  the default budget modest; the campaign carries the volume.
- parquet-mr's reader is itself the reference for the engine's writer and
  was the writer the reader was checked against: a rule both get wrong stays
  hidden, which is why W1 also checks statistics against a pass over the rows.
- Byte-identical output can break on a parquet-mr upgrade that changes a
  footer field's order; the property then says so at once, which is the
  point.

## Launch prompt

Start the session on Opus 5.5 at max effort:

```bash
claude --model claude-opus-5-5 --effort max
```

In a session already open, `/model` to Opus 5.5 and `/effort max` do the same.
Then paste:

```
Read plans/testing/25-parquet-writer-under-generated-data.md and implement it
end-to-end. Plans 21 and 22 should have landed first (sizes a test can lower;
what a float statistic must mean); if either has not, say so, and add the
test-only sizes this plan needs in its own first commit.

Run on Opus 5.5 at max effort. Any agent you spawn for this plan runs on
Opus 5.5 at max effort too (the Agent tool's model "opus", effort "max").
Follow CLAUDE.md's required workflow for every commit: bazel test //... green,
the jaffle-shop example 15/15 with every validation passing, and every stale
doc updated in the same commit. One commit for the property and its guards,
one per defect it finds (each with a test that fails at its base commit,
checked in a worktree), one for W2 to W4.

Before editing, run ListAgents and git status: if another session has
uncommitted work here, develop in a scratch git worktree outside the repo
(memory note concurrent-sessions-worktree). Probe 20000 seeds or more before
setting any guard's bound, and check free disk before a campaign.

Stop and ask before: either decision the user has not taken, changing what a
written file holds in a way a reader could see, or a write benchmark (the
polymarket job, compare.py's COPY rows) that slows past its noise.

Report: the guards' counts, each detection proof, every defect found with its
seed, which codecs were written before and after, and the write benchmarks
before and after.
```

## Outcome

Six commits on `testing-round-4` from d5539ce, in the main tree (no
worktree): each defect's regression was run with its commit's main change
reverse-applied in place, failing, then with it, the tree compared with a
saved diff after; each detection proof the same way. The ledger is in the
last commit.

| Commit | What |
|---|---|
| 15b7d41 | Defect 1, found by the property at seed 0: a page under 64 bytes, which `PageSizes` takes, failed every page of definition levels or dictionary numbers (parquet-mr's hybrid encoder refuses a most below its 64-byte first slab); the encoder takes the slab as its most, a hint that changes no byte |
| f8382e4 | Defect 2, finding 7, decision 1 (a), seed 0: each chunk's encodings listed in the footer in the format's order of their numbers, the footer read back after parquet-mr writes it and written where it lies; the same rows, options and threads are the same bytes in every JVM |
| d9d23e6 | Defect 3, seed 1: a partition whose batches hold no rows wrote a header-only part, where `writePartitioned` writes a part a partition with rows; it reads to the first batch with rows now |
| 48d7436 | Decision 2 (a), seed 2: a float's NaN left out of its chunk's and its pages' bounds; a page of NaN and no other number leaves its chunk no statistics and no column index |
| 8bfb04e | W1: `fuzz:parquet_writer_fuzz_test`, its guards and campaign; a sliced write's slice a size a test gives |
| 8dcf968 | W2 to W4 |

**Regressions, each failing at its base.**
`aPageOfFewerBytesThanAHybridEncodersFirstSlabIsWritten` at d5539ce
(`maxCapacityHint can't be less than initialSlabSize 64 1`);
`theSameRowsAreTheSameBytesInEveryJvm` at 15b7d41 (`[s]`'s encodings
`PLAIN_DICTIONARY, PLAIN, BIT_PACKED, RLE`); `aPartitionWhoseBatchesHoldNoRowsWritesNoPart`
at f8382e4 (`part-00001.parquet` written too); `aFloatsNaNIsLeftOutOfItsBounds`
at d9d23e6 (the DOUBLE chunk's bounds `-2.0` and `NaN`).

**Finding 7, before and after.** The same `COPY (SELECT * FROM tr ORDER BY
... LIMIT 300000) TO '...' (FORMAT parquet)` over polymarket's trades, run
three times, each in a JVM of its own: the jar of d5539ce wrote three files of
3,436,813 bytes with three hashes, differing in 22 bytes, every one in the
footer; the jar of 8dcf968 wrote one hash three times, a file that differs
from the first base file in 16 footer bytes, the encodings' order. (In one
program, the order can repeat from run to run: identity hashes follow the
order threads first hash an object, which the test runner's JVM and its
children kept; the regression checks the order itself as well as three
other JVMs' bytes.)

**Decision 2, before and after** (measured with the writer of d9d23e6 and of
48d7436, `ExternalParquet.idsRead`, parquet-mr's statistics, dictionary and
column-index filters, no record filter): over a row group of `5.0, NaN, 5.0`,
`notEq(d, 5.0)` read rows 0, 1, 2 before and none after; over `7.0, NaN`,
`not(gt(d, 5.0))`, `ltEq(d, 5.0)` and `gt(d, 8.0)` read both rows before and
none after. Before, the chunk's maximum was NaN, which parquet-mr's reader
sets aside; after, its bounds are its numbers, as in a pyarrow file. The
first two lose a row parquet-mr's own record filter keeps (`NaN != 5.0` and
`NOT (NaN > 5.0)` hold in its IEEE comparisons): held for the user, with
option (b) as the way to lose none. The engine pushes neither on a float.

**The property** (W1). A case: a table of one to five columns of the ten
types, the batches it comes in, a path, a codec, the sizes drawn small (see
docs/testing.md's row). Checks: the rows returned; a second write's bytes,
and a sliced write's on another number of threads; each footer's schema, row
groups and chunks; each chunk's pages walked in the file (CRCs, the row
limit, levels' and values' encodings, the dictionary), the footer's
encodings exactly the pages' and in order, the encoding statistics, the
offset index; each chunk's statistics against a pass over the rows, and its
column index (bounds, pages of NULLs, NULL counts, boundary order);
parquet-mr's reader; the engine's reader at three partition targets. 150
seeds, 20 s with its guards; 38 s a thousand seeds alone.

Guards, over 20,000 seeds each (bounds three to twenty times below): over
generated cases, each path on 5,534 (writePartitioned) to 8,633
(writeSliced), each codec on 2,188 (`none`) to 4,524 (`gzip`), each type on
5,141 to 5,388, a sliced write of more slices than threads on 2,028, a slice
boundary inside a run of one value on 2,182; over written cases (791 s), a
page cut by bytes 6,184 and by rows 10,791, a number's dictionary given up
after a page used it 1,233 and a string's 501, a chunk with no dictionary
16,819, a page of NULLs 10,249, NaN left out of a chunk's bounds 4,160, a
page of NaN alone 2,142, bounds past what a footer keeps 1,911, a file of
several row groups 7,630, a column index 19,195. A string's dictionary given
up was 1 in the default 200 cases until a producer drew columns whose values
repeat for 10 to 100 rows and then stop (a shape the generator reaches too
rarely gets a producer of its own, as the fuzz generators' gates taught).

Detection, each failing the default 150 seeds: a page's statistics leaving
out its second dictionary entry (seed 0, a chunk whose least value is 1 and
greatest 1,710,054,000,000,001 given a maximum of 1); a sliced write appending
its newest slice first (seed 6, a write on 2 slices in flight other bytes
than on 0); a dictionary index written a bit too narrow (seed 2, parquet-mr
reading -1.0 where -0.0 was written).

**W2.** `largeFileSplitsIntoMultiplePartitionsWhenTargetIsSmall` and
`projectionStillWorksWithRowGroupSplit` write a run of distinct values a
row group and read each partition alone, last first. `aScanWhoseEveryRowGroupIsRuledOutOpensNoFile`
counts opens through the leak audit's register (`LeakAudit.openedSoFar`, on
for `parquet_roundtrip_test`): 0 for a file of eight groups all ruled out, a
partition a group or one for all, 1 for one group kept; opening each
partition's file eagerly gives 8 and fails it.

**W3.** `ParquetReader.zstdDecoder`, a test hook (`PageCodecs` is the
reader's package's), chooses the ZSTD decoder a page at a time.
`parquet_fuzz_test`'s `zstdFilesReadAlikeWhicheverDecoderEachPageTakes`: 58 of
150 cases hold a ZSTD row group, each read every page in Java, every page by
zstd-jni and the two in turn (4,054 pages, 2,027 by zstd-jni), each held to
the differential; `aZstdFileReadsAlikeWhicheverDecoderEachPageTakes` reads a
file of 60 ZSTD pages the three ways.

**W4.** The writer offers `snappy`, `gzip` and `uncompressed` (and `none`).
Before this plan its tests wrote SNAPPY (every hand test), GZIP once
(`LocaleIndependenceTest`'s job, two rows, read back by the engine alone) and
UNCOMPRESSED never. Now the property writes each (over 20,000 seeds the
default on 4,417 cases, `snappy` 2,205, `gzip` 4,524 and `GZIP` 2,220,
`uncompressed` 4,446 and `none` 2,188), read by both readers, and
`theSameRowsAreTheSameBytesInEveryJvm` has three other JVMs write a file
under each, the same bytes.

**Benchmarks, base (d5539ce's writer and reader) against new (8dcf968).**
Polymarket, `-Xmx12g`, in turn: 24.7, 21.8, 23.0 s against 19.6, 22.7, 26.3
s, the expected pattern (14 Succeeded, 2 ValidationFailed, 1 Skipped) each
run. compare.py's COPY rows (`--runs 7`, base, new, base again):
`ob_copy_filter` 2.53, 2.60, 2.60 s; `tr_sort_copy` 1.69, 1.69, 1.64 s (a
first `--runs 3` had `tr_sort_copy` 1.71 against 1.85 s; seven runs put it
within its spread). Nothing moved past its noise.

**Runs.** `bazel test //...` through the runner at every commit: 119 targets
green at 15b7d41 (301 s), f8382e4 (306 s, then with its docs), d9d23e6 (322
s), 48d7436 (its encoder comparison red at first, where `ourEncoderWritesWhatParquetMrsWriterWrites`
held our float bounds to parquet-mr's NaN maximum, fixed before the commit;
then green), 120 at 8bfb04e (349 s) and 8dcf968 (352 s); jaffle-shop 15/15,
Job SUCCEEDED, at every commit. The ten configurations at 8dcf968, one at a time through the runner, all
green: batch1 381 s, batch2 373, sharded 352, serial 353, zone 371, hashzero
422, verify 331, leaks 329, chaos (seed 1) 351, metamorphic (seed 1) 316,
the slowest target 56% of its timeout (`frontend_fuzz_test` under `zone`). `metamorphic` once more at seed 2525, green in 335 s (it drew a page of
133,491 bytes and 108 rows, a dictionary of a byte, slices of 4 groups).
Campaigns at 20261113250000, their nightly counts, all green:
`parquet_writer` 15,000 seeds 581 s (and 3,000 at 25000000, 117 s, to time
it), `parquet_pushdown` 20,000 552 s, `parquet` 15,000 610 s,
`parquet_mutation` 900,000 252 s, `mode_differential` 12,000 644 s and
`sort_parity` 120,000 650 s (spill runs are parquet files the writer
writes), `dag_scheduler` 24,000 644 s (job outputs through
`writePartitioned`). Last, with the docs of the last commit: `default`
120/120 green in 394 s, `examples` green (jaffle 15 of 15, polymarket exit 0
in 25 s). All in tools/checks/ledger.tsv.

**Held for the user.** (1) Decision 2 (a)'s files lead parquet-mr's own
statistics filter to skip a NaN row its record filter keeps (`notEq`, a
`NOT` over a comparison), as pyarrow's files do; decision 2 (b) would not,
at no pruning parquet-mr's reader had before (docs/gotchas.md, "What the
parquet writer property held out"). (2) A zero bound keeps its sign where
the format's rule for writers says `-0.0` and `+0.0`, a statistic beyond
decision 2's rule. (3) Restated, as "Decisions already made" asks: a
one-file write of several row groups cuts slices of four groups' worth (the
perf round's call, unconfirmed by the user).

**Claude's own calls**, none a decision of the plan: a page of NaN and no
other number leaves its chunk no statistics and no column index (Arrow drops
only the column index, which parquet-mr's page store gives no way to do; a
page without bounds would be marked a page of NULLs); the encodings sorted by
the format's numbers rather than by first use; the footer read back and
written in place rather than parquet-mr's writer replaced; defect 3 fixed as
a plain defect against `writePartitioned`'s own contract; the slice's groups
drawn under `--config=metamorphic` from 1 to 4; `LeakAudit.openedSoFar` and
the audit on for `parquet_roundtrip_test`; the ZSTD hook on `ParquetReader`;
the property checks the column index and the offset index too, past the
plan's footer statistics; it draws odd column names now and then.

**Left undone.** Nothing of the plan.

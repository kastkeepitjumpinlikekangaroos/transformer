# Plan 25: the engine's parquet writer under generated data

> Status: **not started** · from the 2026-11-09 test survey, category 5 of 11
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

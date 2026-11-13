# Plan 23: a malformed parquet file ends in a refusal

> Status: **done** 2026-11-13 on `testing-round-4` (f21b4a5, decbd1e, 7b8a488,
> 57dbe80, d498b60, ed9b96b, 734f8f7 and the ledger; the four decisions taken as
> recommended while the user was away (2026-11-10), not yet confirmed; held:
> P1, refused now where pyarrow reads it) · from the 2026-11-09 test survey, category 4 of 11
> (bytes the engine did not write, part 1) · Effort: 5-7 days · Risk: medium
> (bounds added to the page decoder's inner loops; a size ceiling is a new
> refusal) · Depends on: [21](21-metamorphic-constants.md) is better first
> (small page sizes); pairs with [22](22-pushdown-soundness.md) and
> [25](25-parquet-writer-under-generated-data.md), which edit the same reader
> · Run on: Opus 5.5 at max effort (see [Launch prompt](#launch-prompt))

## Why

Since plans/perf/16 the engine decodes parquet pages itself: the RLE and
bit-packed hybrid, dictionary indices, PLAIN values, booleans
(`read/parquet/ColumnChunkReader.scala`, 849 lines), and it walks a footer's
Thrift itself to say why a file is refused (`ParquetFooter.scala`). That code
reads lengths, widths and counts out of the file and acts on them. It was
written in a performance round, after the correctness rounds and after the
mutation campaign.

SQLite keeps a corpus of malformed database files and a fuzzer that mutates
them; Arrow and DuckDB keep the files their fuzzers found. This repo vendors
nine of parquet-testing's `bad_data` files and has three hand-placed byte
edits (`ParquetExternalFormatTest.scala:829, 934, 960`).

### Findings

1. **A lying length is allocated before it is checked.** The survey's parquet
   audit read 4,800 single-site mutants of twelve pyarrow fixtures (0.4 to 12
   KB each) in one JVM at `-Xmx1g`: no hang (slowest 1.5 s), 2,839 clean
   refusals, and one `OutOfMemoryError`:
   `pyarrow/nulls_at_page_edges.parquet` with bytes 6381-6384 set to
   `ff ff ff 7f` dies in parquet-mr's `ConsecutivePartList.readAll` under
   `ParquetReader.scala:669`, and `libraryFailure` (`:268-275`) lets a fatal
   error through. Reads allocated up to 1,825 MB for a 4.8 KB file before
   refusing. The engine's own sites allocate the same way:
   `ColumnChunkReader.scala:708-714` (a dictionary of the size the page
   claims) and `PageCodecs.scala:120, 128` (an array of the uncompressed size
   the header claims). `ParquetFooter.scala:216-218` promises the opposite for
   the footer. Not re-run by the plan's author; the probe programs are
   described under Tests.
2. **None of the page decoder's guards has ever fired.** The default suite,
   under a coverage agent, never takes the failing side of any of
   `ColumnChunkReader.scala:322, 331, 369, 373, 378, 436, 461, 503, 508, 515,
   658, 670, 693, 705`. If one were off by one, or missing, nothing would
   say.
3. **The decoder has no test of its own.** No file under `src/test` or
   `benchmarks` names `RleHybrid`, `PlainValues`, `ChunkDictionary`,
   `DictionaryValues`, `RleBooleans`, `LibraryLevels` or `LibraryValues`. A
   census of the 111 vendored files parquet-mr opens shows what whole files
   reach:
   - definition levels are RLE on all 6,236 v1 pages; `BIT_PACKED` levels on
     none, so the fallback at `:336-344, 577-583` never runs, and parquet-mr
     1.14 never writes them, so no generated file can reach it either;
   - dictionary index widths seen: 0 to 4, 6, 8, 9, 10 and 13 bits. Generated
     files stay near 11 bits or fewer; an RLE run whose value takes 3 or 4
     bytes (`:516-518`, widths 17 to 32) is never decoded;
   - the last bit-packed group cut short by the page's end (`:535-542`) never
     runs (coverage: `:538-541`).
4. **The footer walker's guards never fire either**: `ParquetFooter.scala:232,
   241, 257, 262, 282`, and its Thrift map (`:297-301`) is never read.
5. **Held from plans/testing/13 and worth re-measuring here:** P1, a
   projected column of `nation.dict-malformed.parquet` read wrong values in
   parquet-mr's decoder. The engine's own decoder replaced that path since;
   whether the file now refuses, reads right, or still reads wrong is not
   known.

## What exists now

- `parquet_testing_test`: 133 files, each held to a manifest line (reads, or
  is refused with a text, or refused by design), page CRCs checked, every
  refusal in the reader's words naming the file (plans/testing/13).
- `fuzz:parquet_fuzz_test`: parquet-mr writes every layout, the engine reads
  it, values held to the spec.
- `fuzz/oracle/CleanRejection`: the rule a refusal is held to.
- `ParquetReader.Unreadable`, the refusal the reader raises.

## What to build

### W1. A size is checked against the bytes that exist before it is trusted (finding 1)

Every length, count and width read from a file is compared with what can be
there, the bytes left in the page, the chunk or the file, before anything is
allocated or looped over it: a dictionary's entry count against its page's
bytes, a page's sizes against the chunk and against decision 1's ceiling, a
column chunk's offset and length in the footer against the file's length
before parquet-mr is handed them. `libraryFailure` no longer lets an
`OutOfMemoryError` raised inside a read of a file pass as the reader's own.
Regression: the audit's mutant, and one hand-built file per allocation site.

### W2. The decoder against parquet-mr's, a page at a time (findings 2 and 3)

`read/parquet:page_decoder_test`, in memory, no file: pages encoded by
parquet-mr's own value writers, at every bit width 0 to 32, every run shape
(RLE only, bit-packed only, alternating, a run that ends at the page's end, a
last group cut short, a zero-length run), every physical type, with and
without NULLs, as data pages v1 and v2; `ColumnChunkReader` and parquet-mr's
`ColumnReader` read the same `PageReader` and must agree. Hand-built pages for
what parquet-mr no longer writes: `BIT_PACKED` definition levels. And one
hand-built page for each guard of finding 2, which must refuse in the
reader's words.

### W3. Mutants (findings 1, 2 and 4)

`fuzz:parquet_mutation_fuzz_test` and its campaign: a small valid file (a
vendored one, or one `ParquetGen` draws at plan 21's small page sizes) with
one to four byte sites changed, a length field overwritten with an extreme, or
its tail cut. Every read of a mutant ends one of two ways, rows or a
`ParquetReader.Unreadable` that passes `CleanRejection`, within a time bound
and an allocation bound measured on the reading thread; never a `Throwable`
that is not the reader's, never a hang. A mutant inside a page that carries a
CRC must be refused. A guard counts refusals by the guard that raised them, so
the property is known to reach each of finding 2's lines and finding 4's.

### W4. Other projects' fuzzer finds

Vendored beside parquet-testing, each with its source, commit and licence and
a manifest line (`refused <text>` or `reads <rows>`), as plan 13 did:

- apache/arrow-testing `data/parquet/fuzzing` and `encoding-fuzzing`
  (Apache-2.0; 137 and 6 files);
- DuckDB `data/parquet-testing/broken`, `corrupt`, `afl`, `oob_gzip` and
  `invalid_decimal` (MIT; 34, 20, 8, 8 and 6 files).

Every file must read or be refused cleanly within the bounds of W3.

### W5. The footer walker

Unit tests that mutate a valid footer's bytes so that each `Malformed` guard
of `ParquetFooter`'s compact-Thrift walker fires, and a footer holding a
Thrift map.

### W6. P1 again (finding 5)

Read `nation.dict-malformed.parquet` with a projection at HEAD and compare
with pyarrow's reading, offline, as plan 13 did. Report which of the three
outcomes holds; fix it if the engine's own code is at fault.

## Decisions for the user

1. **A ceiling on what one page may claim.**
   - (a) A page whose header claims more uncompressed bytes than a ceiling is
     refused, naming the file, column, row group and the size; the ceiling
     defaults to a generous multiple of the writer's row-group default and is
     an input option **(recommended)**: the check against the codec's own
     frame (snappy and zstd carry their length) catches a liar, and the
     ceiling catches a codec with no frame.
   - (b) No ceiling: only the checks against the bytes present.
2. **A mutant that reads as different rows.** Without a CRC parquet has no
   integrity check, so a changed value byte reads as another value. (a) That
   is acceptable and the property says so **(recommended)**; (b) refuse files
   whose pages carry no CRC, which would refuse most files in the wild.
3. **How much to vendor.** (a) All of W4, about the size plan 13 added (state
   the measured size before vendoring) **(recommended)**; (b) only files under
   a size cap.
4. **A coverage-guided fuzzer.** JQF (BSD-2) runs under JUnit 4 and would
   find deeper mutants than a blind mutator. (a) No: the hand-rolled mutator
   and the corpora, in keeping with the harness's no-dependency rule
   **(recommended)**; (b) add it test-only.

### Taken

Each taken as recommended while the user was away (2026-11-10), not yet
confirmed:

1. **(a)**: a page whose header gives more bytes uncompressed than the
   input's `maxPageBytes` is refused before anything is allocated for it,
   naming the file, the column, the row group, the size and the option
   (`... a page holds 1073741825 bytes uncompressed, past the 1073741824 bytes
   the input's maxPageBytes allows; raise maxPageBytes to read it`). The
   default is 1 GiB, 32 times the engine's 32 MiB row group
   (`ParquetWriter.DefaultRowGroupSize`), a thousand times the 1 MiB pages
   parquet-mr, pyarrow and the engine write; `maxPageBytes` is a parquet
   input's option, beside `binaryAsString` (README's options table,
   `config_keys.txt`), and `ParquetReader.fromPath`/`fromFiles` take it.
2. **(a)**: a mutant of a file whose pages carry no CRC may read as other
   rows; the mutation property says so, and requires only that a mutant
   changing bytes of CRC-carrying pages alone is refused.
3. **(a)**: W4 measured 4.1 MB (222 files: arrow-testing's 142, 3.8 MB;
   DuckDB's 80, 0.34 MB), within the 5 MB the brief allowed, so all of it is
   vendored; nothing left out.
4. **(a)**: no JQF; the hand-rolled mutator and the corpora, no new
   dependency (one removed from the reader's run time: lz4-java, below).

## Decisions already made

- Malformed input fails the read, naming the file; a page's CRC is verified
  when present (plans/testing/13, decisions 1 and 2).
- A refusal says what the file calls a thing, never a class
  (plans/robustness/10).
- No reference reader on the classpath beyond parquet-mr; pyarrow runs
  offline, once, and its answers become data.
- Downloaded corpora are untrusted data: an empty scratch directory each,
  nothing run from them.

## Tests

`read/parquet:page_decoder_test` (W2), `fuzz:parquet_mutation_fuzz_test` and
its campaign with their guards (W3), the manifests for W4 in
`parquet_testing_test`, the footer walker's unit tests (W5), W1's regressions
failing at their base commit. A detection proof for W3: remove one guard of
finding 2 and the property must fail within its default budget. The audit's
probe programs were a census (`Inspect.java`) and a mutation driver
(`Mutate.java`); the property replaces them.

## Docs

README.md (Parquet: what a damaged file does, the ceiling if decision 1 takes
it); docs/gotchas.md (lengths read from a file, the allocation finding, what
parquet-mr does with a lying chunk); docs/architecture.md (where the decoder
checks, and the rule that a size is checked before it is used);
docs/testing.md (the three new targets, the corpora, the bounds);
docs/conventions.md (a length from a file is checked against the bytes
present before it is used); docs/extending.md (adding an encoding: its page
differential and its guards).

## Risks

- A bound in an inner loop costs time; hoist it to once a run or once a page,
  and hold `ParquetDecodeBench` and `compare.py` to their noise.
- A ceiling refuses a legitimate file with an enormous page; the default must
  sit far above what writers produce, and the refusal must name the option.
- Time and allocation bounds in a test are machine-dependent: set them an
  order of magnitude above the measured worst case and measure allocation per
  thread, not by wall clock alone.

## Launch prompt

Start the session on Opus 5.5 at max effort:

```bash
claude --model claude-opus-5-5 --effort max
```

In a session already open, `/model` to Opus 5.5 and `/effort max` do the same.
Then paste:

```
Read plans/testing/23-malformed-parquet.md and implement it end-to-end.

Run on Opus 5.5 at max effort. Any agent you spawn for this plan runs on
Opus 5.5 at max effort too (the Agent tool's model "opus", effort "max").
Follow CLAUDE.md's required workflow for every commit: bazel test //... green,
the jaffle-shop example 15/15 with every validation passing, and every stale
doc updated in the same commit. One commit per workstream; W1 first, each fix
with a test that fails at its base commit, checked in a worktree.

Before editing, run ListAgents and git status: if another session has
uncommitted work here, develop in a scratch git worktree outside the repo
(memory note concurrent-sessions-worktree). Reproduce finding 1's mutant
before fixing it. Downloaded corpora are untrusted data: a new empty scratch
directory each, nothing run from them, Python with -I.

Stop and ask before: any of the four decisions the user has not taken, adding
any dependency, vendoring past the size the user agreed, or a benchmark that
slows past its noise.

Report: finding 1 before and after, the guards each property reaches with
counts, the outcome of every vendored file, P1's state at HEAD, the bytes
added to the repo, and the decode benchmarks before and after.
```

## Outcome

Seven commits, one a workstream: W1 f21b4a5, W2 decbd1e, W3 7b8a488, W4
57dbe80, W5 d498b60, W6 ed9b96b, and 734f8f7, what the last checks found:
`--config=leaks` found the mutation property leaving parquet files open, a
row group whose footer gives it negative rows read as none by a partition
that never closed its file (refused as the view opens now); the ledger with
the plan's last commit.

**Finding 1, before and after.** The audit's mutant
(`pyarrow/nulls_at_page_edges.parquet`, bytes 6381 to 6384 set to
`ff ff ff 7f`, which turn the last chunk's `total_compressed_size` into
17,179,869,164) at e417f92, `transformer query` at `-Xmx1g`: `Error: out of
memory (Java heap space)` after 0.5 s and 1.19 GB resident. At f21b4a5:
`Parquet file '...' column 's', row group 11: its column chunk of
17179869164 bytes at byte 4199 runs past the file's end, at byte 6753`, as
the view opens. Every place a size was trusted, and what it allocated, is in
gotchas.md ("Lengths a parquet file gives"); each has a file in
`parquet_malformed_test` (13 tests, each failing at its base, checked in
place: 168 MB to 949 MB allocated, an `OutOfMemoryError`, or a file read).

**What W1 checks, and Claude's calls in it** (none a decision of the plan):
every codec's pages are decompressed by `PageCodecs` now (`GZIP` by the JDK,
`LZ4` and `LZ4_RAW` by aircompressor, Hadoop's `LZ4` frame walked by the
reader), each page's size checked against its frame (`SNAPPY`'s length,
`ZSTD`'s content size or its blocks) or against 1,032 or 255 times its bytes,
so `read/parquet` no longer needs lz4-java at run time (the tests keep it to
write `LZ4` fixtures); a delta stream's header is held to the format's rules
and a block of 65,536 values at most (writers write 128 to 2,048); the page
headers of the chunks a read reads are walked in the bytes the read reads,
through the reader's own stream (a walk in the file first, a read at every
page header, cost a cold scan of the 45 polymarket files 26 s of 39); a page
header's 32-bit field past 32 bits is refused (found by W3's campaign); a
read that runs out of heap is refused naming the file, the column and the
row group (`reading it needs more memory than the heap has; give the JVM
more heap with -Xmx`); a GZIP member whose trailer is cut short reads, as
Hadoop's codec read it (DuckDB's `oob_gzip` files); a footer whose union
holds a stray byte after its member, which libthrift reads past, is refused
by the walk (mutants only). Two manifest lines name what the walk finds
(`ARROW-RS-GH-6229-DICTHEADER`: a chunk past the file's end;
`nation.dict-malformed`: its column `name`'s page past its chunk).

**Guards each property reaches.** `page_decoder_test` makes all 20 of the
decoder's checks fire on pages built by hand (`RleHybrid.reset`'s width is
unreachable: checked before it is reached), and holds the decoder to
parquet-mr's reader over 624 chunks (26 pairings of type and encoding,
optional and required, v1 and v2), dictionary indices at every width 0 to 32
in six run shapes, and `BIT_PACKED` levels. The mutation property's 12,000
mutants (2026-11-13) refused by: `library` 2,889, `footer type` 1,527,
`page-header` 1,391, `checksum` 1,374, `footer bytes-end` 524,
`page-past-chunk` 428, `footer count-past-bytes` 361, `levels-length` 187,
`chunk-past-file` 173, `zstd-frame` 117, `page-size-negative` 98,
`page-size-not-its-frames` 91, `delta-header` 78, `binary-length` 66,
`binary-length-converted` 64, `ceiling` 55, `page-levels-past-page` 43,
`chunk-ends-early` 37, `dictionary-index-width` 35, `gzip-past-its-size` 28,
`value out of range` 25, `dictionary-missing` 24, `rle-value` 24, `lz4-frame`
21, `rle-header` 20, `plain-ends` 16, `rle-ends` 16, `delta-prefix` 12,
`footer double-past-bytes` 10, `snappy-length` 10, `length-past-page` 7,
`dictionary-type` 5, `dictionary-size-past-its-bytes` 4, `booleans-length` 3,
`dictionary-size-negative` 3, `page-size-past-its-bytes` 3, `footer
varint-length` 2, `booleans-ends` 1, `dictionary-encoding` 1; 2,227 read.
Every check of finding 2 a page can reach and every one of finding 4 but the
footer's depth (65 nested structs, made by `parquet_footer_test`) is
required; removing the RLE run value's check fails the guard. Slowest read
9 ms, most allocated 12 MB (bounds 15 s and 128 MB). Campaign
`parquet_mutation`: 300,000 seeds at 20261113300000 green in 87 s; its first
block found the 32-bit field (seed 23014992, distilled into
`aPageHeaderFieldPast32BitsIsRefused`) and a drawn source that did not read
(seed 23018670, kept in `regressions.seeds`).

**Every vendored file.** The 133 of plans/testing/13 read or are refused as
before, but the two lines above, which name what the walk finds where they
said "a page does not decode" and "row group 0 cannot be read". The 222 of
W4: 18 read (`reads <rows>`), 204 refused in the reader's words, 40 by a
ledger rule (23 `-annotation`, 7 `-type`, 6 `-nested`, 2
`-timestamp-range`, 1 `-codec`, 1 `-checksum`); at e417f92 one,
`duckdb/broken/crafted_rowgroup_huge_columns.parquet`, ran the heap out, and
`duckdb/corrupt/rle_truncated_literal_run.parquet` read 139,264 rows with
the values a truncated run does not hold as false (refused now, W6, as
pyarrow refuses it). Each line is in `MANIFEST`; slowest 98 ms, most
allocated 20 MB.

**P1 at HEAD.** Before W6, `SELECT name FROM t` over
`nation.dict-malformed.parquet` read rows 8 to 24 as `ALGERIA`, a silent
wrong answer, where pyarrow 26.0.1 (offline, a throwaway venv) reads `INDIA`,
`INDONESIA` and the rest. The cause was half the engine's: parquet-mr's
`WorkaroundChunk` reads the 15 bytes the page runs past its chunk into a
buffer it never flips, so the page holds none of them, and the decoder read
the indices they held as zeros. The decoder reads only the values a page's
bytes hold now: the column alone is refused, as the whole file is
(`theMalformedDictionaryFilesColumnAloneIsRefusedNotMisread`). Held for the
user: pyarrow reads the file; reading past a chunk's stated length as
pyarrow does is P1's other option.

**Bytes added to the repo.** 4.1 MB of corpora (`src/test/data/parquet-testing/arrow-testing/`
and `duckdb/`, with their licences and upstream's two READMEs), 89 KB of new
test sources, the manifest's 222 lines.

**Decode benchmarks, e417f92 against f21b4a5** (W2 to W6 change no hot
path: a guard's order, a 32-bit check, the GZIP trailer, a short run's
values): `ParquetDecodeBench` full scan 16.72, 16.77 against 16.85, 17.08 ms
(± 0.4 to 0.5), projected long 11.94, 11.96 against 11.94, 11.92 ms;
compare.py's `ob` and `small` suites (3 runs each, every result checked
against DuckDB 2.0) within their noise, the largest differences
`ob_avg_bigint` 1.73 ± 0.38 against 1.87 ± 0.24 s and `ob_summary` 6.10
against 5.75 s; a cold scan of every column of the 45 polymarket files (6.2
billion rows) 42.8, 44.1 s against 40.8, 44.7 s; the polymarket job 16 s (the
round's 15 to 24 s).

**Runs** (all in `tools/checks/ledger.tsv`): `bazel test //...` through the
runner at every commit, green (116 targets at f21b4a5 to 119 from d498b60,
303 to 348 s); jaffle-shop 15/15, Job SUCCEEDED, at every commit; examples
at f21b4a5 (polymarket exit 0 in 16 s) and at 734f8f7 (22 s). The ten
configurations at ed9b96b, one at a time: batch1 356 s, batch2 348, sharded
319, serial 318, zone 310, hashzero 404, verify 307, chaos 387, metamorphic
(seed 1) 303 green; leaks red on `parquet_mutation_fuzz_test` (13 files left
open), fixed in 734f8f7 and green there in 323 s. `metamorphic` at seed 2323
green 303 s. Campaigns at 20261113230000, all green: parquet_mutation
900,000 seeds 250 s, parquet 15,000 612 s, parquet_pushdown 20,000 561 s,
dag_scheduler 24,000 628 s; and parquet_mutation's first blocks (30,000 at
23000000, red twice, then green; 300,000 at 20261113300000 green 87 s).


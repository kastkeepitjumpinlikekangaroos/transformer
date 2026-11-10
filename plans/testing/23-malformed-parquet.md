# Plan 23: a malformed parquet file ends in a refusal

> Status: **not started** · from the 2026-11-09 test survey, category 4 of 11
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

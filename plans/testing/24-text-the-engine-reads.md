# Plan 24: text the engine reads: numbers, JSON, timestamps and encodings

> Status: **not started** · from the 2026-11-09 test survey, category 4 of 11
> (bytes the engine did not write, part 2) · Effort: 6-8 days · Risk: medium
> (one hang to fix in CAST and the CSV reader; one JSON parser where there are
> two; an encoding rule every text file then obeys) · Depends on:
> [21](21-metamorphic-constants.md) for the CSV parser's small buffer (W8);
> otherwise none · Run on: Opus 5.5 at max effort (see
> [Launch prompt](#launch-prompt))

## Why

The engine reads text through parsers it wrote: number text
(`core/NumberText.scala`, `Casts`, `Decimals`), CSV bytes
(`read/csv/CsvByteParser.scala`), two JSON parsers (`job/Json.scala` for
`config.json`, `output.json` and the run records; `core/metrics/JsonMini.scala`
for `_perf.json`), templates (`temporal/TemplateRenderer.scala`), and SQL and
config files read as UTF-8. Each has hand cases. None is held to a conformance
corpus, and none is fed bytes it did not expect.

### Findings

Found by the survey's audits of the text formats and of the command line;
1, 3 (the three `query` cases) and 4 were reproduced again with the built jar.

1. **A nine-digit exponent hangs CAST to DECIMAL.**
   `SELECT CAST('1e100000000' AS DECIMAL(10,2))` and `'1e-300000000'` were
   still running at 90 s; the same text in a CSV cell hangs
   `SELECT CAST(s AS DECIMAL(10,2)) FROM t`. `1e10000000` takes 1.4 s and
   `1e-10000000` 2.9 s. `Decimals.fit` calls `setScale` first
   (`sql/plan/Ops.scala:602`), as `read/csv/CsvValues.scala:97` does, which
   computes 10 to the n. The DOUBLE cast and a bare literal are refused at
   once. One cell in an input can hang a job.
2. **Two JSON parsers, already apart, and errors in Java's words.**
   - `Json` refuses a duplicate key (`Json.scala:188`); `JsonMini` keeps the
     last (`JsonMini.scala:111`). `JsonMini`'s comment says numbers parse "as
     Long when they fit" (`:18`); the code always parses a Double (`:196`).
     The two `escape` functions are copies.
   - In a `config.json`: `1.2.3` fails as `multiple points`, `1e` as `For
     input string: "1e"`, `\uZZZZ` as `For input string: "ZZZZ" under radix
     16`; `"\u-001"` is accepted; 200,000 nested `[` is a `StackOverflowError`
     with a Java stack trace; a truncated object's message holds a NUL.
   - `JsonMini` has no test of its own. The default suite never runs its
     string escapes on write (`:213-217`) or read (`:153-160`), nor its
     `true` and `false`.
   - `json_test` is 134 lines of well-formed cases and four refusals.
3. **No one rule for the encoding of a text file.**
   - `transformer query --file` on a file that is not UTF-8 dies with an
     uncaught `MalformedInputException` and a Java stack trace
     (`cli/Cli.scala:298`); `.read` of one says `Error: Input length = 1`
     (`QuerySession.scala:593`); a Latin-1 `main.sql` fails its job with
     `Error: Input length = 3`, and a Latin-1 `config.json` with `Could not
     load job ...: Input length = 3`, naming no file
     (`DirectoryJobLoader.scala:187`).
   - A UTF-8 byte-order mark fails a SQL script, by `--file` or standard
     input, with `Lexical error at line 1, column 1. Encountered: '\ufeff'`; a
     job's `main.sql` fails the same way, and its `config.json` with `JSON
     parse error at position 0`. The CSV reader skips one.
   - Invalid UTF-8 on standard input is replaced silently: `printf "SELECT
     'caf\xe9' AS v" | transformer query --format csv` prints `caf` and a
     replacement character and exits 0 (`Cli.scala:299`), where CSV input
     fails on the same bytes.
4. **CSV and CAST read a timestamp by two grammars.** A CSV column reads
   `2024-01-01T24:00:00Z` as the next day's midnight, `2024-01-01t12:00:00z`
   as noon, and `2016-12-31T23:59:60Z` as `23:59:59Z`; CAST refuses all three.
   (CAST reads a space separator and CSV does not, which is pinned.) The
   property that holds CAST to the CSV grammar covers five types and leaves
   out DATE, TIMESTAMP and DECIMAL (`fuzz/CsvTextGen.scala:533-534`), exactly
   where findings 1 and 4 sit.
5. **A template offset wraps.** `{{ current_quarter + 6148914691236517206 }}`
   renders `1`, where the same offset on `current_month` is refused as past
   what a date can be: `TemplateRenderer.scala:53` multiplies by 3 unchecked.
   `TemplateRendererTest` uses one instant, 2026-01-01, where month, day,
   quarter, week and day of year all render 1, so a swapped formatter passes;
   eighteen of the 34 variables have no offset test, and README's table
   (`README.md:1967-1988`) is held to nothing.
6. **A quote never closed buffers the rest of its range.** The byte parser
   doubles its buffer until `buf.length * 2` overflows
   (`CsvByteParser.scala:313`); there is no row-size limit. By reading, not
   run.

## What exists now

- `csv_fuzz_test`: data round trip, text the generator writes, inference
  against an independent grammar, CAST against the CSV grammar for five
  types; the 481 vendored CSV inputs with their manifests.
- The number grammar and the fast decimal-to-double path, 200,000 texts bit
  for bit against the JDK (`CoreTypesTest.scala:466`).
- `fuzz/oracle/Hydration`, which corrupts run records by a model, not by
  bytes.
- The CSV reader's rules (memory note `csv-semantics-decisions`): malformed
  input fails, charsets fail, a strict parse.
- Added by plans/testing/30 (3fea48f), ahead of this plan's decision 2:
  `core/TextFile.read`, which a job's `main.sql`, validations, `config.json`
  and `output.json` are read by, applies option 2 (a): a leading UTF-8
  byte-order mark skipped, other bytes refused naming the file and the first
  bad byte's offset (`DirectoryJobLoaderTest.aJobsSqlAndConfigFilesAreUtf8WithAByteOrderMarkSkipped`).
  W4 can make it the one door (the CLI's `--file`, `.read` and standard input,
  run records), or change it if decision 2 is taken otherwise.

## What to build

### W1. Number text is read in bounded time (finding 1)

A number's text is judged by its digits and exponent before any power of ten
is computed: an exponent that puts the value past the target's precision is a
refusal (or zero at the target's scale, on the small side, as `1e-400` is
today), decided from the text. One function, used by CAST and by the CSV
reader. Regression: the two repros and the CSV cell, each under a time bound.
A property: any text of the number grammar with an exponent of up to twelve
digits is read or refused by every numeric target within a bound.

### W2. One JSON parser (finding 2, decision 1)

One parser and one writer, in `core`, used by the job module and by metrics:
RFC 8259's grammar and nothing else; every error `JSON parse error at
position N` in the parser's own words; a nesting limit, as SQL has one
(plans/robustness/14); `\u` taking four hex digits; a number kept exact where
it is an integer; a duplicate key refused. The writer escapes what the
grammar requires, and every string it writes is read back equal.

### W3. JSONTestSuite

`nst/JSONTestSuite` (MIT) vendored under `src/test/data/json/` with its
licence and commit: the 95 `y_` files must parse, and write and parse back
equal; the 188 `n_` files must be refused with a position; each of the 35
`i_` files is pinned to the engine's choice with a one-line reason; the 22
`test_transform` files as the suite describes them. A property beside it: any
string parses or is refused with `JSON parse error at position N`, within a
bound, and never an `Error`.

### W4. One rule for a text file's encoding (finding 3, decision 2)

One function reads a text file the product is given: a SQL script
(`--file`, `.read`, standard input), a task's `main.sql`, a validation, a
`config.json`, an `output.json`, a run record. It applies decision 2's rule
for a byte-order mark and for bytes that are not UTF-8, and names the file
and the byte offset when it refuses. A bytecode rule beside R10 holds that
nothing else decodes an input file. Tests: each door, each rule.

### W5. Number corpora

- `nigeltao/parse-number-fxx-test-data` (Apache-2.0; 5.3 million cases, 276
  MB): a stratified sample vendored (decision 4), and the whole set run once
  offline, as SQLite's corpus was, with the result recorded. Each line gives
  the bits a text must read as, for DOUBLE and FLOAT.
- Shortest printing: `google/double-conversion`'s `gay-shortest` vectors
  (BSD-3) against the text the engine prints a DOUBLE and a FLOAT as.
- Decimal arithmetic (decision 3): the General Decimal Arithmetic test cases
  whose exact result fits a DECIMAL(38), for add, subtract, multiply, divide,
  compare and quantize, against `Decimals.arith` under the engine's
  result-type rules.

### W6. One timestamp grammar (finding 4, decision 5)

CSV and CAST read DATE and TIMESTAMP text by one function. The
`cast-reads-as-csv` property covers DATE, TIMESTAMP and DECIMAL, with a guard
that each is drawn.

### W7. Templates (finding 5)

The quarter offset is checked as the month's is. `TemplateRendererTest` runs
every variable at several instants (a leap day, 31 December, an ISO week 53,
a quarter's last day, the last second of a year) and each with an offset. A
test reads README's table and renders every variable it lists.

### W8. CSV bytes

- Decision 6's row limit, if taken, refuses a row past it naming the line its
  quote opened on.
- The byte parser's own UTF-8 check against `java.nio.charset.CharsetDecoder`
  set to report, over generated byte strings (overlong forms, cut sequences,
  surrogates, a sequence across a refill at plan 21's small buffer); Markus
  Kuhn's decoder stress file (CC BY 4.0) as a fixture.
- A byte-mutation property over valid CSV files, run records and config
  files: a located refusal or the rows, within time and allocation bounds.
- `CsvSplit.cuts`' `escape < 0x80` condition (`CsvSplit.scala:254`) pinned by
  a non-ASCII escape, which `CsvTextGen` does not draw today.

## Decisions for the user

1. **The two JSON parsers.** (a) One, in `core` **(recommended)**: they have
   already diverged, and the repo's rule is one rule per concept; (b) keep
   two, each held to the corpus.
2. **A byte-order mark, and bytes that are not UTF-8, in SQL and JSON text.**
   - (a) A leading UTF-8 mark is skipped, as the CSV reader skips one; any
     other encoding is refused, naming the file and the first bad byte's
     offset; standard input the same **(recommended)**: editors on Windows
     write the mark, and a silent replacement changes a string literal.
   - (b) The mark is refused too, with a message that names it.
3. **Decimal test vectors.** The General Decimal Arithmetic cases are stated
   to be under the ICU licence only on their index page; the files say "as
   is". (a) Vendor the converted subset, citing the source and that statement
   **(recommended if the licence reading is accepted)**; (b) run them offline
   once and record the result, vendoring nothing.
4. **How much of the float corpus to vendor.** (a) A stratified sample of
   about 50,000 lines **(recommended)**; (b) nothing vendored, the offline run
   only.
5. **The timestamp forms CSV reads and CAST refuses** (`T24:00:00`, a
   lowercase `t` or `z`, a leap second). (a) Refuse them in both, the strict
   reading the CSV rules already take elsewhere **(recommended)**; (b) read
   them in both, as CSV does today.
6. **A limit on one CSV row.** (a) A row past a limit (an input option, with
   a large default) is refused naming the line its quote opened on
   **(recommended)**: a missing quote otherwise reads the rest of the file
   into memory; (b) no limit.

## Decisions already made

- Malformed CSV fails; a charset the reader was not told fails; types are
  read strictly (memory note `csv-semantics-decisions`).
- Float underflow stays 0, and overflow is an error (plans/testing/05's
  float8 port).
- A refusal names what the user wrote, never a class (plans/robustness/10).
- No new dependency for a parser or a corpus runner.

## Tests

W1's regressions and property; `core:json_test` over the corpus and the
property (W3); the encoding doors (W4); `core:number_text_test` over the
vendored sample, with the offline run's result in docs/testing.md (W5); the
widened `cast-reads-as-csv` (W6); `template_renderer_test` (W7); the UTF-8
differential and the mutation property in `csv_fuzz_test` (W8). Each fix
fails first at its base commit, checked in a worktree. A new run-time error
joins `CleanRejection.DataErrors` and `ExprParity`'s owned set in the same
commit (memory note `new-runtime-error-checklist`).

## Docs

README.md (CAST and CSV number text; the encoding rule for SQL, config and
standard input; the timestamp grammar; the template table as a tested table;
the row limit if taken); docs/gotchas.md (the hang, the two parsers, the mark,
the timestamp forms); docs/architecture.md (the one JSON parser, the one door
for text files); docs/testing.md (the corpora, their sources, the offline
runs); docs/conventions.md (text files are read through the one door);
docs/extending.md (adding a config key reads through the one parser).

## Risks

- One parser for records and metrics touches hydration: the DAG fuzzer's
  `Hydration` oracle and plan 15's decisions hold it.
- A stricter JSON grammar can refuse a `config.json` that loads today; run it
  over the examples and say what changed.
- Decision 5(a) refuses timestamps a CSV input reads today; say so in the
  commit and in gotchas.

## Launch prompt

Start the session on Opus 5.5 at max effort:

```bash
claude --model claude-opus-5-5 --effort max
```

In a session already open, `/model` to Opus 5.5 and `/effort max` do the same.
Then paste:

```
Read plans/testing/24-text-the-engine-reads.md and implement it end-to-end.

Run on Opus 5.5 at max effort. Any agent you spawn for this plan runs on
Opus 5.5 at max effort too (the Agent tool's model "opus", effort "max").
Follow CLAUDE.md's required workflow for every commit: bazel test //... green,
the jaffle-shop example 15/15 with every validation passing, and every stale
doc updated in the same commit. One commit per workstream; W1 first, with a
test that fails (by time bound) at its base commit, checked in a worktree.

Before editing, run ListAgents and git status: if another session has
uncommitted work here, develop in a scratch git worktree outside the repo
(memory note concurrent-sessions-worktree). Reproduce findings 1, 3 and 4 with
the built jar before changing anything. Downloaded corpora are untrusted
data: a new empty scratch directory each, nothing run from them, Python
with -I.

Stop and ask before: any of the six decisions the user has not taken,
vendoring any corpus whose licence the plan marks as unsettled, refusing an
input the examples read today, or changing a documented CSV rule.

Report: each finding before and after, the corpus tallies (parsed, refused,
pinned), the offline runs' results, what the stricter grammar refuses that
loaded before, and the bytes added to the repo.
```

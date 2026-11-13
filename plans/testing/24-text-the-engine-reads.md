# Plan 24: text the engine reads: numbers, JSON, timestamps and encodings

> Status: **done** 2026-11-13 on `testing-round-4`: dbdd159 (W1), 8edf308
> (W6), e53e6b2 (W7), a2ad067 (W2), 6b090fc (W3), d663c63 (W4), c052b87 (W8),
> de7aeab (W5), c08bbe2 (what a fresh metamorphic seed found), and the ledger
> with this file; see [Outcome](#outcome).
> Decisions 1, 2, 4, 5 and 6 taken as recommended (a) while the user was away
> (2026-11-10), not yet confirmed; decision 3, whose recommendation is
> conditional on a licence reading nobody has accepted, taken as (b), the
> option that vendors least. All six findings fixed; one more found and fixed
> (a run record's unreadable reason named no file); no example's input, config
> or record is refused; no benchmark moved
> · from the 2026-11-09 test survey, category 4 of 11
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

1. **The two JSON parsers.** *Taken as recommended while the user was away
   (2026-11-10), not yet confirmed: (a). `core/Json.scala` is the one reader
   and writer for the job module, the metrics and the bench tools
   (a2ad067).* (a) One, in `core` **(recommended)**: they have
   already diverged, and the repo's rule is one rule per concept; (b) keep
   two, each held to the corpus.
2. **A byte-order mark, and bytes that are not UTF-8, in SQL and JSON text.**
   *Taken as recommended while the user was away (2026-11-10), not yet
   confirmed: (a), plan 30's `core/TextFile` rule extended to every door
   (d663c63).*
   - (a) A leading UTF-8 mark is skipped, as the CSV reader skips one; any
     other encoding is refused, naming the file and the first bad byte's
     offset; standard input the same **(recommended)**: editors on Windows
     write the mark, and a silent replacement changes a string literal.
   - (b) The mark is refused too, with a message that names it.
3. **Decimal test vectors.** The General Decimal Arithmetic cases are stated
   to be under the ICU licence only on their index page; the files say "as
   is". (a) Vendor the converted subset, citing the source and that statement
   **(recommended if the licence reading is accepted)**; (b) run them offline
   once and record the result, vendoring nothing. *The recommendation is
   conditional on a licence reading nobody has accepted, so taken while the
   user was away (2026-11-10), not yet confirmed, as (b), the option that
   vendors least: run once offline, the result in [Outcome](#outcome) and
   docs/testing.md, nothing vendored (de7aeab).*
4. **How much of the float corpus to vendor.** (a) A stratified sample of
   about 50,000 lines **(recommended)**; (b) nothing vendored, the offline run
   only. *Taken as recommended while the user was away (2026-11-10), not yet
   confirmed: (a), 50,488 lines, 2.4 MB, and the whole set run once offline
   (de7aeab).*
5. **The timestamp forms CSV reads and CAST refuses** (`T24:00:00`, a
   lowercase `t` or `z`, a leap second). (a) Refuse them in both, the strict
   reading the CSV rules already take elsewhere **(recommended)**; (b) read
   them in both, as CSV does today. *Taken as recommended while the user was
   away (2026-11-10), not yet confirmed: (a), said in the commit (8edf308) and
   in docs/gotchas.md; a CSV input holding one of these forms reads it no
   more.*
6. **A limit on one CSV row.** (a) A row past a limit (an input option, with
   a large default) is refused naming the line its quote opened on
   **(recommended)**: a missing quote otherwise reads the rest of the file
   into memory; (b) no limit. *Taken as recommended while the user was away
   (2026-11-10), not yet confirmed: (a), `maxRowChars`, 64 Mi characters by
   default (c052b87).*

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

## Outcome

Done 2026-11-13 on `testing-round-4`, base ee900ef, one commit a workstream:
dbdd159 (W1), 8edf308 (W6), e53e6b2 (W7), a2ad067 (W2), 6b090fc (W3),
d663c63 (W4), c052b87 (W8), de7aeab (W5), c08bbe2 (a test's skip a fresh
metamorphic seed asked for), and this file with the ledger.
Each regression was checked against its base in place (the commit's main code
reverse-applied, the tree compared byte for byte after), a shim kept where a
test calls an API the fix adds.

### Each finding, before and after

Before is the deploy jar of ee900ef, after the jar of the commit that fixed it.

| # | Repro | Before | After |
|---|---|---|---|
| 1 | `CAST('1e100000000' AS DECIMAL(10,2))`; `'1e-300000000'`; a CSV cell `1e100000000` cast; a wide-integer column whose value past the sample is `1e100000000` | each still running at 30 s (killed); `1e10000000` 1.7 s, `1e-10000000` 3.1 s | `Cannot cast '1e100000000' to decimal(10,2)` in 0.3 s; `0.00` in 0.3 s; the same refusal for the cell; the column's line named, 0.3 s |
| 2 | config.json with `1.2.3`; `1e`; `"\uZZZZ"`; `"\u-001"`; a truncated object; 200,000 nested `[` | `multiple points`; `For input string: "1e"`; `For input string: "ZZZZ" under radix 16`; loaded (U+FFFF); `got '` and a NUL; `StackOverflowError` and a Java stack trace | `JSON parse error at position 3: text follows the value: '.'`; `position 2: a number's exponent is followed by the end of the text, not a digit`; `position 1: a \u escape is not followed by four hex digits` (both); `position 21: the text ends inside an object`; `position 512: the text nests arrays and objects deeper than 512 levels` |
| 3 | `query --file` Latin-1; `.read` of it; `--file` with a byte-order mark; the mark on standard input; Latin-1 on standard input | `MalformedInputException` and a stack trace; `Error: Input length = 3`; `Lexical error at line 1, column 1. Encountered: '\ufeff'` (both); `caf` and U+FFFD, exit 0 | `Error: latin1.sql is not UTF-8 text: the byte at offset 11, 0xE9, is no part of a UTF-8 character; save the file as UTF-8`, exit 1 (both doors); the query runs (both); `Error: standard input is not UTF-8 text: ...`, exit 1 |
| 4 | a CSV column of `2024-01-01T24:00:00Z`, `2024-01-01t12:00:00z`, `2016-12-31T23:59:60Z`, read and cast | CSV: the next day's midnight, noon, `23:59:59`; CAST: each refused | each text to inference (a STRING column), a failure naming it in a TIMESTAMP column; CAST unchanged |
| 5 | `{{ current_quarter + 6148914691236517206 }}` | `1` (the offset wrapped to 2 months) | `'{{ current_quarter + 6148914691236517206 }}' moves the time past what a date can be` |
| 6 | a quote left open, by reading | the rest of the file read into one row (byte parser's buffer doubled, text parser's `StringBuilder`), then `never closed` | refused once the row passes `maxRowChars` (64 Mi), naming the quote's line, in both parsers' one wording |

Found on the way and fixed: a run record that was no JSON, or held a time
that is no instant, was `unreadable: JSON parse error at position 40: ...`,
naming no file (W8's mutation property, its first run, seed 1; c052b87).

### The corpora

- **JSONTestSuite** (MIT, commit 1ef36fa, 354,380 bytes): 93 of the 95 `y_`
  files read and written back equal; the two that write a key twice in one
  object (`y_object_duplicated_key`, `y_object_duplicated_key_and_value`)
  refused by plans/robustness/27's decision, pinned in MANIFEST. All 188 `n_`
  files refused at a position: 176 by the parser, 12 by the encoding rule.
  The 35 `i_` files pinned: 22 read (10 numbers past a DOUBLE or a BIGINT,
  kept as their text; 10 holding half a surrogate pair, which the writer
  escapes a name's into; 500 nested arrays; a byte-order mark before `{}`),
  13 refused as not UTF-8. The 22 `test_transform` files pinned: 16 read,
  each pinned as written back, 3 keys written twice and 3 raw invalid code
  points refused. The property: 3,000 seeds in every run, a tenth read, the
  rest refused at a position; with the old `\u` reading it fails at seed 44.
- **parse-number-fxx-test-data** (Apache-2.0, commit 55d79b1): the sample,
  50,488 lines, 2.4 MB: 48,173 DOUBLEs read, 1,388 refused past the range and
  927 as 0; 29,571 FLOATs read, 11,405 and 9,512 refused. The whole set
  offline, 5,299,993 lines, 276 MB: none wrong; 5,246,562 DOUBLEs read,
  30,700 and 22,731 refused; 1,301,566 FLOATs read, 2,037,613 and 1,960,814
  refused.
- **double-conversion's shortest vectors** (BSD-3-Clause, commit 71b329c):
  10,000 floats and 20,000 of 100,000 doubles vendored, 1.5 MB; all 110,000
  print as Gay's digits by a CAST to STRING and in a CSV file, the doubles
  all run offline: none wrong (JDK 21's `Double.toString` is shortest).
- **General Decimal Arithmetic** (decision 3 (b), nothing vendored): 2,197
  cases of add, subtract, multiply, divide, compare and quantize with an
  exact result and DECIMAL(38) operands; 2,143 agree, none differs, 54 not
  comparable (2 quotients past their type's scale of 6, 52 quantizes to a
  positive exponent). How: docs/testing.md, "Corpora run offline".
- **Markus Kuhn's UTF-8 decoder stress test** (CC BY 4.0, 22,781 bytes): each
  of its 300 lines a quoted field, text exactly where the JDK's decoder set
  to report says (232 lines text, 68 not), at buffers of 1, 3 bytes and the
  default.

Bytes added to the repo: 4,291,719 in `src/test/data/json`, `text` and
`numbers` (the corpora with their licences, READMEs and MANIFEST), no
corpus past 2.5 MB.

### What the stricter rules refuse that loaded before

- **JSON**: anything past RFC 8259 (a leading zero or `+`, `.5`, `1.`,
  `NaN`, a raw tab or line break in a string, a `\u` without four hex digits,
  nesting past 512). Every example's 45 JSON files (configs and
  `output.json`s), every record jaffle-shop, polymarket and the directory
  example write (reopened by `transformer query --job`), and every record
  generation of plan 30's fixtures read as before.
- **Encoding**: a run record, a script by `--file`, `.read` or standard
  input, that is not UTF-8, which `Files.readString` refused in Java's words
  or standard input read with U+FFFD; none in the examples.
- **Timestamps**: a CSV field of `T24:00`, a lowercase `t` or `z`, a leap
  second or an offset with seconds (`+02:00:30`); a zone after a time with no
  seconds and an offset of hours alone, which a CAST read, are now read by a
  CSV column too. jaffle-shop's timestamps (`2024-09-01T15:01:00`) and the
  directory example's (`2026-01-01T05:30:00Z`) are none of these; polymarket's
  inputs are parquet.
- **Rows**: a CSV row past 64 Mi characters; none in the examples.

### Runs

- `bazel test //...` through the runner at every commit as committed, green
  (115 targets from dbdd159, 282-304 s); jaffle-shop's deploy jar 15/15, Job
  SUCCEEDED, at every commit touching the engine or the runner.
- Polymarket, base jar against W6's, three runs interleaved: 19.3, 14.2,
  13.6 s against 13.0, 14.2, 13.6 s, the same 14 Succeeded, 2
  ValidationFailed, 1 Skipped. compare.py's csv suite, base jar against
  W8's (its data made again by `compare.py prepare`: the 2026-11-08 session's
  copy was gone): `trcsv_gb` 1.21 s against 1.14 s, `ftcsv_agg` 1.50 s against
  1.46 s, each answer checked against DuckDB's.
- The ten configurations through the runner at de7aeab, one at a time, on a
  clean tree, all green: batch1 318 s, batch2 305, sharded 314, serial 308,
  zone 306, hashzero 376, verify 304, leaks 321, chaos (seed 1) 344,
  metamorphic (seed 1) 310; the slowest target `chaos`'s
  `metamorphic_fuzz_test` at 47% of its timeout. `metamorphic` at a fresh
  seed, 2424, was red on `sql/exec:sort_memory_test`, whose sort of two
  million rows held millions of chunks of 3 rows past its heap of 256 MB (a
  plan 21 gap, nothing of this plan's): it says with `assumeTrue` that it needs
  chunks of 1,024 rows or more (c08bbe2), and seed 2424 was then
  green in 297 s (`fuzz:frontend_fuzz_test` 122 of 300 s).
- Campaigns at seed 20261113240000, 20,000 seeds each, all green: `csv`
  (W1's, W6's and W8's properties) 131 s, `dag_scheduler` (records through
  the one parser and TextFile, the hydration oracle) 504 s, `frontend` (the
  CAST changes) 87 s, `expr_parity` 12 s.
- At c08bbe2 through the runner: `default` green, 115 of 115 targets, in
  302 s; `examples` green in 24 s (jaffle-shop 15 of 15; polymarket exit 0 in
  22 s, its expected pattern). All in tools/checks/ledger.tsv.

### Held for the user

- **Instants outside CSV and CAST.** `transformer run` and `query`'s
  `--execution-time`, and the run records' times, are still read by the JDK's
  `Instant.parse`, which takes a lowercase `t` or `z`, `T24:00` and a leap
  second. Neither is a CSV field or a CAST, decision 5's scope; a record's
  times are the engine's own `Instant.toString`. One grammar for them too
  (`DateTimeText`, which would also take a date alone and no zone) is the
  user's call.
- **The JSON nesting limit's number.** 512 levels, not SQL's 256: a
  `_perf.json` nests two levels an operator, so a deep plan's record would
  pass 256; one level is one stack frame of the parser and of the writer,
  measured on a 512 KB thread. Jackson's default is 1,000.

### Claude's own calls, none changing an answer a decision settled

- The one timestamp grammar is a CAST's (ISO 8601's extended format): beyond
  decision 5's three forms, a CSV column now reads a zone after a time with no
  seconds (`2024-01-01T12:00Z`) and an offset of hours alone (`+02`), which a
  CAST read and a CSV column refused, and refuses an offset with seconds
  (`+02:00:30`), which ISO 8601 has none of and no CAST read. A CAST's space
  before the time stays its own, pinned. `DateVector` and `TimestampVector`
  read a boxed string by the same grammar.
- `Casts.cast` of text to a DECIMAL, which no query reaches (the analyzer
  refuses a string beside a DECIMAL), reads it as a written CAST does,
  rounded, where it read it exactly; inference counts a wide integer's
  digits without building a `BigDecimal`.
- A JSON number is kept as its text: `JsonValue.stringValue` gives a whole
  number a BIGINT holds as its digits (`1e3` as `1000`, as before) and any
  other as written, where it gave `Double.toString` (`1.0E20`, `1.0E-7`); a
  metrics counter that is no whole number is refused, where it was truncated.
  An object keeps its written order (a `VectorMap`), where more than four keys
  were a `HashMap`'s order whatever its comment said.
- The bench tools (`BenchDiff`, `MacroBenchRunner`) read through the one
  parser too; `tools/mutation`'s reader of Bazel's build events stays its own,
  since that tool links nothing of the engine it mutates.
- JSONTestSuite's two `y_` files that write a key twice are refused, by the
  user's earlier decision (plans/robustness/27), and pinned in MANIFEST.
- `maxRowChars` counts UTF-16 characters, a row's line breaks among them, in
  both parsers, so the two agree to the character; its key is camelCase like
  the CSV options beside it; 64 Mi by default.
- A run record's unreadable reason names its file where its own words do not
  (found by the mutation property).
- Standard input's refusal ends as a file's does, `save the file as UTF-8`.
- R12 bans `Files.readAllBytes` and `InputStream.readAllBytes` too, so a
  `new String` of them cannot bypass the door; TextFile and the CSV reader's
  `open` are its only entries.
- The JSON property lives in `core:json_test` (on the fuzz harness, scaled by
  `FUZZ_SEEDS`), and W8's properties in `csv_fuzz_test`, which the `csv`
  campaign runs; no campaign was added. The UTF-8 differential and Kuhn's
  file are in `csv_byte_parser_test`, the package that can give the parser a
  buffer of a byte.
- The General Decimal Arithmetic runner was a temporary test, not committed;
  docs/testing.md says how to make it again.

### Left undone

Nothing of the plan.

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

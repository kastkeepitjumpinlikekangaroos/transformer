# Plan 32: the product as a process, and the docs as tests

> Status: **not started** · from the 2026-11-09 test survey, category 10 of 11
> (what a user types and what the docs say) · Effort: 5-7 days · Risk: low
> (tests and a doc convention; small CLI fixes they call for) · Depends on:
> [24](24-text-the-engine-reads.md) for the encoding rule its transcripts
> pin; [20](20-opt-in-checks-run-and-are-recorded.md) makes the examples
> tests · Run on: Opus 5.5 at max effort (see
> [Launch prompt](#launch-prompt))

## Why

The command line is tested in-process: `cli_test` calls `Cli.run` and
`Cli.query` and asserts substrings. The program a user starts is never
started by a test: the default suite does not execute one line of
`TransformerMain.main`, which holds the only exit code 2 and the usage text's
path to standard error. PostgreSQL keeps `psql`'s exact output in regress
files and DuckDB keeps shell tests for the same reason: the last layer is
where formatting, exit codes and streams go wrong.

The docs are the other untested surface. README is 153 KB and held by tests
in three places (the function lists, the CAST types and the Settings table).
Everything else it states can drift from the code, and CLAUDE.md asks a
person to notice.

### Findings

From the survey's audit of the command line and docs (2026-11-09):

1. **Nothing runs the product jar as a process.** `TransformerMain.scala` is
   at 0% line coverage. Exit code 2 exists only there (`:12-16`). There are
   no transcripts: no test holds a command line to its exact output, streams
   and exit code.
2. **The shell never meets a terminal.** Tests drive JLine's `DumbTerminal`
   only. Never run: the tab completer (`cli/Shell.scala:128-136`),
   `systemTerminal`, `terminalWidth`, the second Ctrl-C's message (`:88-89`),
   Ctrl-C while typing, the default history path.
3. **`run` is tested at the command line for two outcomes**, Succeeded and
   ValidationFailed. A Failed task's line, a Skipped one's, warnings, a
   job-level error and an instant with an offset have no CLI test.
4. **Output formats are hand-cased.** The audit's probe of 33 awkward strings
   round-tripped through json, jsonl, csv and tsv, so no defect; nothing
   holds that as a property. Table and markdown escape only ISO control
   characters (`cli/ResultPrinter.scala:119`); U+2028, U+2029 and U+202E pass
   raw. The default suite never prints a FLOAT in JSON
   (`ResultPrinter.scala:364-365`); a probe printed it right.
5. **`SqlScript.split` has 13 hand tests**, and the default suite never
   takes its block-comment branch (`cli/SqlScript.scala:366-368`); probes with
   comments holding quotes, parentheses and semicolons answered right.
6. **A SQL argument that begins with `--` is an unknown option.**
   `transformer query "-- note
   SELECT 7"` prints the usage and exits 2. Seen in a probe; arguably right,
   documented nowhere.
7. **README's statements no test holds:**
   - 35 fenced blocks (10 bash, 4 sql, 4 json, 5 scala, 2 python, 10 plain):
     nothing runs, parses or compiles one;
   - "SQL features", 724 lines with about 1,014 inline code spans, about 164
     of them expressions and about 85 followed by a stated answer;
   - 102 table rows of options, exit codes and record fields; every flag and
     dot command of `Cli.Usage` is mentioned, and nothing compares the two.
8. **The site's 21 `<pre>` blocks** are held to nothing. Its two sample
   transcripts matched a run on 2026-11-09 (`Job SUCCEEDED (15 Succeeded)`,
   `rows=61948`, `rows=935`, and the query's `new 6 18.91` / `returning 929
   722.62`).

Encoding failures at the command line (a non-UTF-8 `--file`, a byte-order
mark, invalid UTF-8 on standard input) are plan
[24](24-text-the-engine-reads.md)'s findings; this plan pins their fixed
behaviour in transcripts.

## What exists now

- `cli_test`: views, COPY, dot commands, cancellation and closed pipes,
  in-process.
- The semantics tables' flow: a generated text file, checked in, compared in
  a test, regenerated with `--update` and read by diff.
- `sql/plan:function_catalog_test` and `core:settings_test`, which hold
  README's function lists and Settings table to the code.

## What to build

### W1. Transcripts

`src/test/transcripts/*.txt` and `cli:transcript_test`. A transcript is a
working directory's files, then commands with what each must print on
standard output and standard error and the code it exits with. The test runs
each command as the real program, `TransformerMain.main` in a child JVM
started from the built binary, in a scratch copy of the directory, with a
fixed execution time, width and locale. A paths-and-times filter replaces
what cannot be fixed (durations, the scratch root). `--update` rewrites the
expected text, and the diff is read, as for the semantics tables.

Transcripts to write first:

- usage: no arguments, `help`, an unknown command, an unknown option, a
  missing value: the text, the stream, exit 2;
- `query`: each output format over one table of awkward values (NULL, an
  empty string, a quote, a comma, a tab, a newline, a wide character, an
  astral character, a control character, NaN and the infinities as
  FLOAT and DOUBLE, a DECIMAL(38), a timestamp before 1970); an empty result;
  an error at statement 2 of 3; `--output` and `COPY` to both formats;
  `--max-rows`; `--file`, standard input and an argument; finding 6's case;
- `run`: a job of each outcome (all succeeded, one failed with a skipped
  dependent, a validation failed, an input that fails to load and is read by
  no task, a job-level error), `--output` templated, `--execution-time` with
  an offset; the exit code of each, which README's "Scheduling" section
  promises;
- the encodings of plan 24.

### W2. Print, then read back (finding 4)

A property in the fuzz harness: a `DataGen` table printed in each machine
format and read back, CSV and TSV through the engine's own reader, JSON and
JSONL through its own parser, must give the table's values (text for
formats that carry no types). Table and markdown are checked for alignment
by display width and, under decision 1, for what they do with line and
direction controls.

### W3. Statements split as they parse (finding 5)

A property: every query of the slt corpora splits to itself, `q1; q2` to the
two, and a query with a comment, a string or a quoted name holding `;`, `--`
or `/*` drawn into it still splits where the parser would.

### W4. The shell on a terminal (finding 2)

The shell driven over a pair of piped streams as a terminal JLine treats as
capable, not dumb: completion of table names, keywords and dot commands; a
statement continued over lines; history written to a path the test gives;
Ctrl-C at the prompt, during a query, and twice. If JLine needs a real pty
for a case, that case is a scripted pty run in `tools/checks`, recorded in
the ledger, not a unit test.

### W5. README's blocks run

A test reads README.md and the site's pages:

- a fenced `sql` block is run against the example data it names and must
  succeed; one followed by a result block must print it;
- a fenced `json` block that is a `config.json`, an `output.json` or a run
  record is read by the loader that reads such a file;
- a fenced `bash` block's `transformer ...` lines are run as transcripts
  where their inputs exist in the repo, and otherwise at least parsed by
  `Cli.parse`;
- a fenced `scala` block is compiled against the library (a generated source
  in a `scala_library`);
- the option tables are compared with `Cli.Usage`, both ways;
- the site's transcripts are W1 transcripts, and the page quotes them.

### W6. Stated answers are checked (finding 7, decision 2)

Under decision 2, the expression-and-answer pairs of "SQL features" are
written in a form a test can read, and `function_catalog_test`'s neighbour
evaluates each expression and compares. The 85 are converted first; a pair
that proves wrong is a defect in the doc or the engine, reported, and fixed
or held.

## Decisions for the user

1. **Line separators and direction controls in table and markdown output**
   (U+2028, U+2029, U+202E and their kin).
   - (a) Shown escaped, as ISO controls are **(recommended)**: a value should
     not be able to reflow or reorder the table around it.
   - (b) Passed through.
2. **How README states an answer.**
   - (a) A small convention in "SQL features": an expression and its answer
     written one way on one line (an expression in backticks, the word
     "gives", the answer in backticks), which the test extracts
     **(recommended)**: the prose barely changes, and every stated answer is
     run.
   - (b) Move the stated answers into fenced `sql` blocks with result blocks.
   - (c) Leave the prose free, and hold only the fenced blocks.
3. **A SQL argument beginning with `--`** (finding 6). (a) Document it and
   accept `--` alone as "what follows is SQL", the usual convention
   **(recommended)**; (b) document it only.

## Decisions already made

- `transformer query` exits 0 when every statement runs and 1 at the first
  that fails; `run` exits 0 only when every task succeeds (README, "Command
  line").
- Files are named by flags, never in `FROM` (memory note
  `query-cli-decisions`).
- No emojis in code or docs; a transcript's awkward values use other astral
  characters.

## Tests

`cli:transcript_test` (W1, W5's bash blocks and the site), the print-and-
read-back property with a guard per format and type (W2), the split property
(W3), the terminal-driven shell tests (W4), `docs:readme_blocks_test` (W5)
and the stated-answers test (W6). The transcript test runs under `--config=zone`
unchanged: a transcript fixes its own locale and zone, and the config shows
whether it truly does.

## Docs

README.md (the answer convention; `--`; anything a transcript shows was
wrong); site/ (transcripts quoted from the tested files); docs/testing.md
(transcripts and `--update`; what in README is now held and what is still
prose); docs/conventions.md (a README block is one a test runs; a new flag
lands with its transcript); docs/extending.md (adding a CLI option: usage,
README table, transcript); CLAUDE.md (step 3 names the tests that now hold
README).

## Risks

- A child JVM a transcript costs about half a second; group commands by
  working directory and keep the default suite's share under a minute.
- Exact-output tests are brittle by design: the filter must cover only what
  truly varies, or `--update` becomes a habit and the diff stops being read.
- Running README's blocks ties the docs to example data; a block that needs
  data the repo lacks (polymarket) is parsed, not run, and says so.

## Launch prompt

Start the session on Opus 5.5 at max effort:

```bash
claude --model claude-opus-5-5 --effort max
```

In a session already open, `/model` to Opus 5.5 and `/effort max` do the same.
Then paste:

```
Read plans/testing/32-product-transcripts-and-docs-as-tests.md and implement
it end-to-end. Plan 24 should have landed first (the encoding rule the
transcripts pin); if it has not, write those transcripts to today's behaviour
and mark them as plan 24's to change.

Run on Opus 5.5 at max effort. Any agent you spawn for this plan runs on
Opus 5.5 at max effort too (the Agent tool's model "opus", effort "max").
Follow CLAUDE.md's required workflow for every commit: bazel test //... green,
the jaffle-shop example 15/15 with every validation passing, and every stale
doc updated in the same commit. One commit per workstream; a defect a
transcript or a README block exposes is fixed in its own commit with a
failing-first test.

Before editing, run ListAgents and git status: if another session has
uncommitted work here, develop in a scratch git worktree outside the repo
(memory note concurrent-sessions-worktree). Transcripts run in scratch copies;
never write into examples/.

Stop and ask before: any of the three decisions the user has not taken,
changing an exit code or a stream the README documents, or rewriting README
prose beyond the convention decision 2 allows.

Report: the transcripts written and the test's time, every README block and
stated answer with its outcome (ran, parsed only, wrong and fixed, wrong and
held), the formats' read-back tallies, and coverage of cli/ before and after.
```

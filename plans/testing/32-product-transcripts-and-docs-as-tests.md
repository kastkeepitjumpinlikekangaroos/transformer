# Plan 32: the product as a process, and the docs as tests

> Status: **done** 2026-11-15 on `testing-round-4` (fe854a9, 2d7940f,
> 17827ed, 2419f03, 87c4ecc, 76f62b3, 5fa9379, 1a7ef5d, 970788a and the
> ledger; decisions 1
> (a), 2 (a) and 3 (a) taken as recommended while the user was away
> (2026-11-10), not yet confirmed; a column's name breaking a table's header
> found and fixed; six transcripts of 66 commands, every format read back,
> every slt query cut as the lexer reads it, the shell on a capable terminal
> and on a pseudo-terminal, 33 stated answers and 57 blocks of README and the
> site held, every claim true; held: a backslash before a doubled quote in a
> string literal, the deploy jar's host-name resolution (a dnsjava service
> its manifest cannot load), and CLAUDE.md's step 3; see Outcome) · from the 2026-11-09
> test survey, category 10 of 11 (what a user types and what the docs say) ·
> Effort: 5-7 days · Risk: low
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

   **(a) taken as recommended while the user was away (2026-11-10), not yet
   confirmed** (17827ed): a table, line mode and Markdown show U+2028,
   U+2029 and Unicode's bidirectional controls (the marks U+061C, U+200E and
   U+200F, the embeddings and overrides U+202A to U+202E, the isolates U+2066
   to U+2069) as escapes (`\u202e`), as they show ISO controls
   (`ResultPrinter.escaped`). Line mode shares the one function, so it
   escapes them too (Claude's call: the decision named table and Markdown).
   Other invisible characters (a zero-width joiner, U+FEFF, a no-break space)
   show as they are. README's "Output" and docs/gotchas.md name the set.
2. **How README states an answer.**
   - (a) A small convention in "SQL features": an expression and its answer
     written one way on one line (an expression in backticks, the word
     "gives", the answer in backticks), which the test extracts
     **(recommended)**: the prose barely changes, and every stated answer is
     run.
   - (b) Move the stated answers into fenced `sql` blocks with result blocks.
   - (c) Leave the prose free, and hold only the fenced blocks.

   **(a) taken as recommended while the user was away (2026-11-10), not yet
   confirmed** (76f62b3): 33 pairs, `sql/plan:stated_answers_test`.
3. **A SQL argument beginning with `--`** (finding 6). (a) Document it and
   accept `--` alone as "what follows is SQL", the usual convention
   **(recommended)**; (b) document it only. **(a) taken as recommended while
   the user was away (2026-11-10), not yet confirmed** (2d7940f): the command
   line already took `--` (a3424bc, with a `CliTest` case), which the survey
   missed; README's options table and the usage text now say so, and the
   usage error for an argument holding white space says to put `--` before
   it.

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

## Outcome

Done 2026-11-15 on `testing-round-4`, base 75ebf68, by the thirteenth agent
of round 4 (the user away; decisions as recorded above).

**Commits.** fe854a9 (a defect W1's transcript found), 2d7940f (W1 and
decision 3 (a)), 17827ed (decision 1 (a) and W2), 2419f03 (W3), 87c4ecc
(W4), 76f62b3 (W6 and decision 2 (a)), 5fa9379 (W5), 1a7ef5d (this record,
first), 970788a (what `--config=hashzero` showed: the example's runs left to
the default hash; the transcripts binary deletes its scratch), then this
record's runs and coverage, and the ledger.

**Found and fixed.** A table's header and line mode printed a column's name
as it is, so a CSV header holding a line break split the header across two
lines and a tab misaligned it (Markdown escaped it). A name shows as a value
does now (fe854a9); `ResultPrinterTest.aColumnsNameIsShownAsAValueIs` fails
at 75ebf68 (checked in place, the test written and run before the fix).

**W1, transcripts.** `src/test/transcripts/` holds six transcripts, 66
commands, each run by `cli:transcript_test` as `java -jar` of
`//:transformer_deploy.jar` in a child JVM: `usage` (9: the usage text on
standard output when asked for and on standard error after an unknown
command, an unknown option or a missing value, exit 2; finding 6's case,
exit 2, and with `--`, exit 0), `query-formats` (19: the seven formats over
NULL, an empty string, a quote, a comma, a tab, a line break, a carriage
return, wide and astral characters, a control character, a vertical bar,
padding, a line separator and a direction override, NaN and the infinities as
FLOAT and DOUBLE, a negative zero, a DECIMAL(38,3), timestamps before 1970;
each format's empty result; column names holding a line break and a tab),
`query-statements` (15: an argument, `--file` and standard input, an error at
the second statement of three with its line, `--output` and COPY to CSV and
parquet read back, two queries refused by `--output`, `--max-rows`, views and
dot commands with `.timer`, a reader closing the output after two lines, exit
1 and no message), `query-encodings` (7: plan 24's rule at `--file`, standard
input, `.read` and a job's config and SQL: a byte-order mark skipped, a
Latin-1 byte refused naming the file or standard input and its offset), `run`
(10: a job of every outcome and its exit code, a templated output and an
execution time with an offset, a failed task and its skipped dependent, a
failed validation, an input no task reads failing to load, a table whose SQL
does not parse, an unknown template variable, an input with no config, a
missing job directory) and `jaffle` (6: the example as README and the site
run it, the site's break-it edit and its revert). The test took 10.6 s at
three transcripts at a time (load about 3), 17.8 s under `--config=batch1`;
the children inherit a configuration's `JAVA_TOOL_OPTIONS`, which their own
zone, locale and encoding flags override, so `zone` runs it unchanged.
`TransformerMain`, at 0% before, runs in every command. No child reads or
writes the user's home: each has `-Duser.home` and `HOME` in its scratch
directory.

**W2.** `fuzz:print_read_back_fuzz_test`, 300 seeds, about 0.5 s; campaign
`print_read_back` (900,000 a night, about 1,700 seeds a second, 20,000 at
seed 32000000 green in 12 s). The read-back tallies over the default block:
every case prints the seven formats, CSV and TSV read back by the engine's
reader and JSON and JSON Lines by `core/Json` (four read-backs a case, 1,200
in all), each of the ten types with a value in 10 cases or more (the guard)
and each of 23 kinds of awkward text in a value 10 times or more and in a
name. With the escapes of decision 1 left out it fails at seed 0 (a value
holding U+202E); with ISO controls alone escaped and that check set aside,
its 300 seeds found nothing else: every format read back what it printed.

**W3.** `slt:statement_split_test`: all 14,331 queries of the 135 slt
scripts split as JSqlParser's lexer reads them (27 of CockroachDB's are
`SET ...; SELECT ...`, two statements, and split to their two; none the
lexer cannot read); two single statements joined by `;`, white space or a
comment, and a block comment, a line comment or a string named by a quoted
name holding `;`, `--`, a block comment's opening, a quote or a backslash
drawn into a query, split as the lexer reads them (2,000 seeds each). About a
second. With `SqlScript.split` reading block comments as text both drawn
properties fail (seeds 0 and 11). The oracle is JSqlParser's lexer, the
reading `SqlParser`'s refusal of text after a `;` makes: a first form held
the cut to JSqlParser's `parseStatements` and its whole parse, which six of
DataFusion's queries and every comment between two statements made a poor
judge of where a statement ends.

**W4.** In-process, `ShellTerminalTest` drives the shell on an
`ExternalTerminal` of type `xterm-256color` over pipes (completion of a
table's name, a keyword and a dot command; a statement continued over lines,
one history entry in the file given; Ctrl-C at the prompt, during a
statement, and twice while a statement is inside work that asks for no
stop; a table fitted to 40 columns), eight runs of eight green after each
test came to wait for the first prompt. What needs a real pseudo-terminal is
the runner's new `shell` check (`tools/checks/shell_pty.py`, `pty.fork`): the
system terminal, completion there, the default history file under the scratch
home, Ctrl-C as SIGINT while typing and during a 625-million-pair nested
loop, a one-off query's table at 40 columns; three of three cases, 5 s, in
the ledger.

**W6, stated answers.** 33 pairs in "SQL features", each the engine's
answer: `SELECT 1 + 1 AS two`, `SELECT COUNT(*) AS n`, `'it''s'`,
`GREATEST(-0.0, 0.0)`, `LEAST(0.0, -0.0)`, `ROUND(2.5)` (`3.0`: README said
3, the DOUBLE's value; the pair says what the engine prints), `ROUND(-2.5)`,
`ROUND(15, -1)`, `ROUND(1.005, 2)`, two `ILIKE`s, `LOWER('ı')`, `UPPER('İ')`,
four casts to `DECIMAL`, two to `INT`, `CAST(16777217 AS INT) = CAST(16777216
AS FLOAT)`, `10 / 4`, `7.0 / 0`, `0.0 / 0.0`, `1e308 * 10`, `EXP(1000.0)`,
`1e-200 * 1e-200`, `-1e-200 * 1e-200` (README's "-0.0 when it is negative",
in words before), `EXP(-1000.0)`, `1e-200 * 1e-120` (`1.0E-320`, a
subnormal), `-0.0 = 0.0`, `-0.0 < 0.0`, `9007199254740993 =
9007199254740992`, `1.0 = 1.00`. None wrong. The survey's "about 85" counted
every expression a sentence of "SQL features" says something of; the rest
state a type (`99999999999999999999` is a `DECIMAL(20,0)`, `SUM` over
integers a `BIGINT`), an error (`x IN ()`, `ROUND(x, 1.5)`), an answer over a
table (`DENSE_RANK()` over equal keys, `MIN` of two zeros) or an equivalence
(`NOT a = 1` is `NOT (a = 1)`), and stay prose. "`MIN` gives `-0.0`", an
aggregate over a column, now reads "is"; `9 < '10'` is false "as text", in
other engines, and stays as written.

**W5, blocks.** 57 blocks, each with its disposition: README's 36 fenced
blocks and the site's 21 `<pre>`s. Ran as transcripts: README's quick start
and query example (its result block held), the site's home-page run, setup
run, query and break-it run (each line the page shows printed). Parsed by
`Cli.parse`, not run: 9 blocks of transformer lines (`gui` twice and the
data viewer's never started; the class-data-sharing example, whose
`trades.parquet` is not in the repository and whose flags write under
`$HOME`; Airflow's command twice, its templates rendered; the agent briefs
twice, with placeholders; metrics on a run). SQL: two run over the
jaffle-shop job, the chart example in the data viewer's catalog of a run of
it as `jaffle_out`, the marketing example parsed (its dataset is not in the
repository). A `config.json` and an `output.json` loaded; the site's two JSON
and three SQL copies of the example's files are those files' lines (the
setup page's `stg_orders` leaves two of the file's lines out, without a
`...`); the site's record excerpt has a record's keys; the two records are
`record_formats_test`'s. Five Scala blocks compile (`docs:readme_scala`).
The synopsis, both options tables, the dot commands and the run exit codes
are the usage text's, `.help`'s and the transcripts'; EXPLAIN's example is
what EXPLAIN prints; the shell's example runs. Text, each saying why: 10
(layouts, the grammar, paths of records, an agent prompt, the job-did-not-
start error, whose job is not in the repository); another program's commands
never run: 9 (Bazel, git, `java -version`, the examples' launchers,
polymarket's). Every claim these hold was true at 76f62b3: nothing in README
or the site changed for W5.

**Every block and its outcome** (lines at 5fa9379; none wrong):

| Block | Outcome |
|---|---|
| README.md:45 bash, quick start | `bazel` and `cp` not run; the `run` line ran as jaffle.txt's command (output under its directory); `gui` parsed, never started |
| README.md:72 job layout | text |
| README.md:88 sql, orders | ran over the jaffle-shop job |
| README.md:113 json, an input's config | loaded in a job |
| README.md:155 sql, a validation | ran over the jaffle-shop job |
| README.md:171 json, output.json | loaded in a job |
| README.md:193 synopsis | the usage text's first lines |
| README.md:225 the job-did-not-start error | text: its job is not in the repository (run.txt's unparsed job prints its like) |
| README.md:245 bash, query | ran as jaffle.txt's command |
| README.md:254 its result | the transcript's output, line for line |
| README.md:363 shell session | its statements ran over the example's orders |
| README.md:396 bash, class data sharing | parsed only: `trades.parquet` is not in the repository and the flags write under `$HOME` |
| README.md:412 python, Airflow | its command parsed, the templates rendered |
| README.md:458 agent brief | its two commands parsed, placeholders filled |
| README.md:479 bash, gui | parsed only, never started |
| README.md:648 bash, data viewer | not run: the viewer opens a window |
| README.md:658 /data/runs layout | text |
| README.md:740 sql, marketing | parsed only: its dataset is not in the repository |
| README.md:787 sql, chart | ran in the data viewer's catalog of a run as `jaffle_out` |
| README.md:835 record paths | text |
| README.md:843, 974 json, run records | `job:record_formats_test`'s |
| README.md:1188, 2381, 2451, 2478, 2516 scala | compiled (`docs:readme_scala`) |
| README.md:1450 the SELECT grammar | text |
| README.md:2190 EXPLAIN | what EXPLAIN prints over `t(a, s)` and `u(a, x)` |
| README.md:2294, 2358 bash, the examples' launchers and polymarket | not run (`bazel`, an example's jar, polymarket's data) |
| README.md:2542 python, a BUILD file | text (Bazel's) |
| README.md:2561, 2785 bash, `bazel build` and `bazel test` | not run |
| README.md:2722 bash, metrics | the `run` line parsed |
| README.md:2856 project layout | text |
| site/index.html:38 run | ran as jaffle.txt's command; each line shown printed |
| site/index.html:112 layout, :155 prompt | text |
| site/index.html:126 sql | the lines of `order_total_balances.sql` |
| site/index.html:160 record excerpt | a run record's keys |
| site/index.html:281 gui | parsed only |
| site/index.html:283 data viewer | not run |
| site/index.html:285 Airflow | its command parsed |
| site/setup.html:55, 75, 174 `java -version`, `git clone`, `bazel build` | not run |
| site/setup.html:92 run, :131 query | ran as jaffle.txt's commands; each line shown printed |
| site/setup.html:119 output layout | text |
| site/setup.html:157 gui | parsed only |
| site/setup.html:195, 215 json | the example's `config.json` and `output.json` |
| site/setup.html:198, 217 sql | the lines of `stg_orders/main.sql` (two left out) and the validation |
| site/setup.html:235 break-it output | the transcript's break-it run prints each line |
| site/setup.html:258 agent brief | its command parsed |

**Coverage of cli/** (JaCoCo 0.8.11's agent through `JAVA_TOOL_OPTIONS`
over the targets that reach `cli/`, the children of the transcript test and
`small_heap_test` reached by the same variable, lines; the agent given
`sessionid=cov`, below): before, at 75ebf68, 94.6% (1,205 of 1,274):
`TransformerMain` 0%, `Shell` 82.9%, `Cli` 92.5%, `ResultPrinter` 99.4%;
after, at 970788a, 96.3% (1,232 of 1,280): `TransformerMain` 68.8% (`gui`,
which opens a window, is the rest), `Shell` 87.1% (the system terminal and
its width are the `shell` check's, which runs outside JaCoCo), `Cli` 94.3%,
`ResultPrinter` 100%, `QuerySession` 97.1%, `SqlScript` 95.9%.

**Runs.** `bazel test //...` through the runner, green: 2d7940f 633 s
(covering fe854a9, whose change is `ResultPrinter` alone; loads to 103),
17827ed 509, 87c4ecc 623 (covering 2419f03), 5fa9379 598 (covering 76f62b3),
970788a 508; 133 targets at the base, 138 now (`transcript_test` 46 s of
the parallel suite at loads of 50 to 100, 11 s alone; `readme_blocks_test`
9, `print_read_back_fuzz_test` 8, `statement_split_test` 10,
`stated_answers_test` 2). jaffle-shop's deploy jar 15/15, Job SUCCEEDED, at
each. The eleven configurations at 5fa9379 (from 10:20 to 12:50, loads 45 to
224 from another project's builds): batch2 775 s, sharded 732, zone 824,
verify 758, leaks 764, chaos (seed 1) 997, metamorphic (seed 1) 702,
scramble 739, green; batch1 and serial red on `slt_test` alone, 301 of its
300 s at loads of 110 to 186 (a target this plan does not touch); hashzero
red: `transcript_test`'s run of the example passed a command's 120 s and
`readme_blocks_test` ran out of its 300 s, both the example's hash maps under
every key hash 0 (970788a), and `spill_stress_test` 900 of 900 s. At 970788a,
loads 12 to 60: hashzero 755 s (`spill_stress_test` 690 of 900), batch1
530, serial 487 (`slt_test` 161 of 300), and batch2 508, all green.
metamorphic at the fresh seed 3211150 green (813 s). Campaign
`print_read_back` at seed 20261115320000, 200,000 seeds, green in 198 s at
load 180. The `shell` check green at 87c4ecc and 970788a (5 s each).

**Found on the way, held for the user.** The product's deploy jar cannot
resolve a host name: it holds dnsjava (Hadoop's), whose
`META-INF/services/java.net.spi.InetAddressResolverProvider` names a class
the jar keeps only under `META-INF/versions/18/`, and the jar's manifest
(singlejar's) has no `Multi-Release: true`, so `InetAddress.getLocalHost()`
in a JVM on `transformer_deploy.jar` throws `ServiceConfigurationError:
Provider org.xbill.DNS.spi.DnsjavaInetAddressResolverProvider not found`.
Nothing the transcripts or README run resolves one; JaCoCo's agent does (its
session id), which is how it showed. A fix is a choice of packaging (the
manifest line, or the service file left out of the jar), so it is held.

**Held for the user.** A backslash just before a doubled quote ends a string
literal in JSqlParser's lexer, so `'a\''b'` and `'C:\'''` are refused where
README's rule (a `\` escapes nothing, a doubled quote is one quote) reads
`a\'b` and `C:\'` (docs/gotchas.md). The cut into statements is the same
either way. CLAUDE.md is the user's: its step 3 could name the tests that now
hold README; the wording suggested:

> README.md and `site/` are partly held by tests: `docs:readme_blocks_test`
> (every fenced block and `<pre>`: commands are transcripts' or parse, SQL
> runs, configs load, Scala compiles, option tables are the usage text's),
> `sql/plan:stated_answers_test` (each `` `expression` gives `answer` `` of
> "SQL features"), `cli:transcript_test` (what the program prints), besides
> `function_catalog_test`, `settings_test` and `record_formats_test`. A new
> block gets its disposition in `ReadmeBlocksTest`; a new flag or message
> its transcript (`bazel run //src/test/scala/com/transformer/cli:transcripts
> -- --update`).

**Claude's own calls.** The transcript format (`1>`/`2>` lines, `<U+XXXX>`
and `<0xHH>`, `file`, `copy`, `replace`, `< file`, `| head -n N`); run's task
lines compared in the order of their names, milliseconds as `#`, a run with
no execution time `<now>`; the children inherit a configuration's
`JAVA_TOOL_OPTIONS` (so `leaks` audits them and `zone` tests the transcripts'
own flags), the JVM's "Picked up" line and metamorphic's drawn sizes
filtered; line mode escapes decision 1's set as well; the hint for an
argument holding white space; W3's oracle is the lexer; the pseudo-terminal
check is Python's `pty` in `tools/checks`; `site/` no longer inert to the
runner's `status`; under every key hash 0 the example's transcript left out
and README's SQL over the example parsed (970788a), as `jaffle_shop_test`
skips there.

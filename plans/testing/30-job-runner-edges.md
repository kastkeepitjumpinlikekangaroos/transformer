# Plan 30: the job runner's edges

> Status: **not started** · from the 2026-11-09 test survey, the job-runner
> audit (defects found beside the eleven categories) · Effort: 1-2 weeks ·
> Risk: medium (path and scheme rules a job's config meets; record formats
> read by the GUI and the viewer) · Depends on:
> [28](28-names-a-query-reads-and-groups-by.md) fixes what a task reads;
> [26](26-io-faults-and-small-heaps.md) owns failure messages and the stop
> path; shares `DataJob` with 26 · Run on: Opus 5.5 at max effort (see
> [Launch prompt](#launch-prompt))

## Why

The job runner's state machine is well held: the DAG fuzzer checks status,
ordering, skip reasons, records and manifests over generated DAGs, and plan
06 proved the commit protocol at every fault point. What the fuzzer's model
leaves out is the ground a job stands on: paths, schemes, record formats,
listeners, and what a user is told when one SQL file is wrong.

### Findings

From the survey's audit of the job runner; 1 and 2 were reproduced again
with the built jar.

1. **A path holding `[`, `]`, `{` or `}` matches no file.**
   `examples/directory_app/job` copied under `Projects [work]/` fails both
   inputs, `No CSV files matched '.../Projects [work]/job/data/users.csv'`;
   under `plain/` it succeeds. The pattern is built from the whole path
   (`read/csv/PathGlob.scala:30`). `TaskRunRecord.discover` builds its glob
   the same way (`job/TaskRunRecord.scala:266-272`), and
   `gui/JobSession.scala:530` swallows its failures (inferred). Spaces, `ö`
   and a symlinked data directory work. plans/testing/19 holds a neighbour:
   `discover`'s root for a pattern directly under `/`.
2. **Only lowercase `gs://` and `s3://` count as cloud.** `transformer run job
   --output s3a://bucket/out` prints `Job SUCCEEDED`, exits 0 and writes
   `./s3a:/bucket/out/...`; the audit saw the same for `GS://`, `gcs://`,
   `hdfs://` and `file:///`. The prefix test is written six times
   (`InputFilePath.scala:38`, `OutputFilePath.scala:54`,
   `DirectoryJobLoader.scala:251`, `DataJob.scala:1005`, `JobFiles.scala:369`,
   `viewer/Lineage.scala:146`).
3. **A parse error names no task.** With three tables and one `main.sql`
   holding `SELEC`, the output is `Job FAILED ()` and the parser's message
   with a line and column, and no task line (`job/TaskDag.scala:100-105`,
   `cli/Cli.scala:360-361`).
4. **Output-path collision is compared as text** (`TaskDag.scala:134-147`).
   Table `a` with `{"partitionBy": "../b"}` beside table `b` is not refused;
   three runs gave two outcomes, one of them `out/b/_run.json` naming task
   `a` with `a`'s rows.
5. **A record's version is written and never read.** `schemaVersion` is not
   checked on read (`TaskRunRecord.scala:174`, `JobRunRecord.scala:173`), so
   a version 2 record reads as version 1. The format has grown several times
   at version 1. The one compatibility test (`DataJobTest.scala:2600`) types
   an old `job.json` inline and writes the "old" `_run.json` with today's
   writer. No record file is checked in, and README's two JSON examples
   (`README.md:786-812, 908-919`) are held to the code by no test.
6. **`perfManifest` is relative.** `--output relout` gives
   `"relout/t/_perf.json"` beside an absolute `runFile`
   (`DataJob.scala:968-973`); README says every path is absolute.
7. **The listener protocol is unheld.** The DAG fuzzer runs
   `TaskProgressListener.NoOp` (`fuzz/oracle/DagSchedule.scala:169`). Five
   hand tests check sets of indices; none checks order, exactly-once, the
   calling thread, or a listener that throws. The GUI
   (`gui/ControlsPanel.scala:336`) and the CLI (`Cli.scala:351`) depend on
   it.
8. **The consistency warnings have no test.**
   `consistencyCheckFlagsMissingPartFile` (`DataJobTest.scala:1897-1926`)
   deletes a part file and asserts it is gone; its own comment says it never
   runs the check. `DataJob.scala:1042-1051` (a missing `_run.json`, a
   declared part file missing, a declared validation sample missing) is never
   executed, and `DagSchedule.checkWarnings` only asserts absence.
9. **Config keys have no table.** The strict-key test is fourteen hand cases
   (`DirectoryJobLoaderTest.scala:204-258`). No job-level test names
   `inferSchema`, `lineEnding`, `parquet_write_parallelism` or
   `binaryAsString`. A comment at `DirectoryJobLoader.scala:153-155` says
   parquet output defaults to uncompressed; `ParquetWriter.scala:292` says
   snappy.
10. **No job reads a CSV input in ranges.** `read_partition_size_bytes` on a
    CSV input is only validated (`DirectoryJobLoaderTest.scala:218-222`);
    `InputResolver.scala:19-22` and "a part file per range" are pinned by
    nothing, and `JobDagGen` does not draw it, so the starved and serial DAG
    campaigns never meet `CsvSplit.ranges` submitting to the pool from a pool
    thread (`CsvSplit.scala:74`, inferred).
11. **File-system assumptions with no test.** No job test sets a permission,
    uses a symlink, or a directory with a space or a non-ASCII letter (probes
    of those worked). Two tables whose names differ only by case, on a
    case-insensitive volume such as macOS's default, are untested. On
    Windows, by reading and not run, though the product jar ships JavaFX for
    Windows: `Paths.get` of a string holding `*` throws
    (`TaskRunRecord.scala:271`, `DirectoryJobLoader.scala:253`), and
    `JobFiles.relativizeIfUnder` (`JobFiles.scala:373`) would write
    `data\x.csv` into a `config.json`.
12. **The benchmark's differential exits 0 on a difference.**
    `benchmarks/duckdb/compare.py` compares its rows with DuckDB's for 21 of
    22 queries and prints `DIFF` (`:135-162`), then exits 0. `BenchDiff` and
    `MacroBenchRunner` (818 lines) have no default-run test, and the
    baselines hold a per-operator `rowsOut` nothing compares.

## What exists now

- `fuzz:dag_scheduler_fuzz_test` with its three campaigns and the crash
  campaign; `fuzz/oracle/Hydration` (reopen, corrupt by model, adversarial
  strings); `job:data_job_test` with every fault point thrown and halted.
- `job:directory_job_loader_test`, `job_files_test`, `job_output_layout_test`,
  `task_dag_test`.
- Strict config keys (plans/robustness/27); hydration's decisions
  (plans/robustness/15).

## What to build

### W1. A path is literal unless its author wrote a pattern (finding 1, decision 1)

The directory a relative path resolves under is never read as a pattern; what
the config wrote is a pattern by decision 1's rule. `discover` builds its
pattern the same way, and plans/testing/19's held root case is settled with
it. Tests that fail at c1540f4: a job under a directory holding each glob
character, a data file whose own name holds one, a templated output read
back by the GUI's picker.

### W2. One rule for a scheme (finding 2, decision 2)

One function says what a path's scheme is and whether the engine reads or
writes it; the six copies call it, and a bytecode rule holds that no other
class names a scheme. A table test: every scheme, each letter case, as an
input, an output and a run-record path.

### W3. A SQL file that does not parse names its task (finding 3)

The failure names the task, the file, and the parser's line and column;
under decision 3 the job fails as a whole or the task fails alone. A UTF-8
byte-order mark and a wrong encoding in a SQL or config file follow plan
[24](24-text-the-engine-reads.md)'s rule and name the file.

### W4. Collisions by the place written (finding 4)

Two tasks collide when their resolved, normalized output directories are the
same or one is inside the other, whatever their text. Tests: `..`, a symlink,
names differing by case on a case-insensitive volume.

### W5. Record formats (findings 5 and 6)

- A reader checks `schemaVersion`: an unknown version is refused or warned
  about by plans/robustness/15's rules, never read as version 1.
- One small output tree per format generation the writer has had, checked in
  under `src/test/data/records/`, each read by a test (as Lucene keeps old
  indexes); a golden of today's writer output for a fixed job, so a format
  change shows as a diff.
- README's two JSON examples are parsed by the readers in a test.
- `perfManifest` is absolute, and a test holds README's sentence that every
  path in a record is.

### W6. The listener protocol (finding 7)

A recording listener in `DagSchedule` as a tenth invariant: every task gets
its callbacks exactly once, in the documented order, on the documented
thread; and a run whose listener throws on every callback ends as the same
run with the documented outcome for a listener's failure (decision 4).

### W7. The consistency warnings (finding 8)

A listener deletes a part file, a record and a validation sample as each
task finishes; the run's result carries each of the three warnings, worded
as `DataJob.scala:1042-1051` words them, and `Hydration` shows them.

### W8. A table of config keys (finding 9)

`src/test/semantics/config_keys.txt`, generated from the loader as the
function catalog's tables are: each key of `config.json` and `output.json`,
the format it applies to, its JSON type, accepted values, what is refused and
how. A job-level test for each key, and the stale comment corrected.
README's key tables are held to it.

### W9. The DAG fuzzer's inputs (finding 10)

`JobDagGen` draws `read_partition_size_bytes` on CSV inputs (ranges of a few
hundred bytes), parquet inputs beside CSV, and `partitionBy`; a guard counts
each. The starved and serial campaigns then meet the range reader.

### W10. The file-system matrix (finding 11, decision 5)

Tests under the test's temporary directory: a read-only output directory, an
unreadable input, a symlinked job directory and data directory, long paths,
names with spaces and non-ASCII letters, two tables differing by case. For
Windows, under decision 5: a unit test of every path the job module builds
from a string, through a file-system abstraction that answers as Windows
does, or a line in README's Limitations.

### W11. The benchmark differential (finding 12)

`compare.py` exits non-zero on `DIFF`; `BenchDiff` gets a unit test over two
recorded baselines; the macro runner compares each operator's `rowsOut` with
its baseline's.

## Decisions for the user

1. **How a config says a literal `[`.**
   - (a) The job directory's own prefix is always literal, and in what the
     config wrote, a path that names an existing file is that file before it
     is a pattern **(recommended)**: a job moves between directories without
     its config changing, and a real file's name wins.
   - (b) As (a) for the prefix, and glob characters in the written part are
     always a pattern, escaped with a backslash to be literal.
2. **A scheme the engine does not know** (`s3a://`, `hdfs://`, `abfs://`).
   - (a) Any `scheme://` other than `file` is refused as `gs://` and `s3://`
     are, whatever its case; `file://` is a local path **(recommended)**.
   - (b) Only the listed cloud schemes are refused; others are refused as
     unknown.
3. **A table whose SQL does not parse.** (a) The job does not start, and the
   message names every such table **(recommended)**: the DAG cannot be built
   without its statements; (b) that task fails, its dependents are skipped,
   and the rest run.
4. **A listener that throws.** (a) Its exception is a warning on the run and
   the run goes on **(recommended)**: a display must not fail a job; (b) it
   fails the run.
5. **Windows.** (a) Supported for paths: the job module's path handling is
   tested against Windows' rules without a Windows machine
   **(recommended if the Windows jar is meant to work)**; (b) unsupported,
   said in README, and the Windows JavaFX jars leave the build.

## Decisions already made

- Config keys are strict (plans/robustness/27); a duplicate output column
  name is refused (26); a stale file is not read into an output (29).
- A reopened run with an unusable record warns and falls back as
  plans/robustness/15 says.
- An input that fails to load is a warning, never a failure of the run.
- Two runs in one output directory are not supported; this plan adds no lock.

## Tests

The regressions of W1 to W4, each failing at its base commit; the record
fixtures and golden (W5); `DagSchedule`'s listener invariant with a guard
that a throwing listener is drawn (W6); the warnings test (W7);
`config_keys.txt` in `semantics_tables_test` and a job test per key (W8); the
generator's new guards, each measured over 20,000 seeds (W9); the matrix
(W10); `bench:bench_diff_test` (W11).

## Docs

README.md (inputs: patterns and literal paths; cloud and other schemes; the
record field tables and examples, now tested; the config key tables;
Limitations: Windows, case-insensitive volumes); docs/gotchas.md (findings 1,
2 and 4; record versions); docs/architecture.md (the one scheme rule, the
listener protocol as specified); docs/testing.md (the record fixtures, the
config table, the generator's new draws); docs/extending.md (a new config key:
its line in the table; a new record field: a new fixture generation);
docs/conventions.md (a format change adds a fixture generation).

## Risks

- A path rule that changes what an existing config matches is a silent
  change of inputs: decision 1(a) only adds matches for paths that failed
  before; say so and test that no path that matched before matches
  differently.
- Checked-in record fixtures must be the bytes an old writer produced, not
  what today's writer makes of old fields: take them from `git` history's
  writers where they can be built, and say where they were hand-made.
- The listener invariant runs on every generated DAG; keep the recording
  cheap or the campaigns slow.

## Launch prompt

Start the session on Opus 5.5 at max effort:

```bash
claude --model claude-opus-5-5 --effort max
```

In a session already open, `/model` to Opus 5.5 and `/effort max` do the same.
Then paste:

```
Read plans/testing/30-job-runner-edges.md and implement it end-to-end.

Run on Opus 5.5 at max effort. Any agent you spawn for this plan runs on
Opus 5.5 at max effort too (the Agent tool's model "opus", effort "max").
Follow CLAUDE.md's required workflow for every commit: bazel test //... green,
the jaffle-shop example 15/15 with every validation passing, and every stale
doc updated in the same commit. One commit per finding fixed (1 and 2 first),
each with a test that fails at its base commit, checked in a worktree; then
one per remaining workstream.

Before editing, run ListAgents and git status: if another session has
uncommitted work here, develop in a scratch git worktree outside the repo
(memory note concurrent-sessions-worktree). Reproduce findings 1 and 2 with
the built jar on a copy of examples/directory_app/job under a scratch
directory; never write into examples/ or /tmp/transformer-jaffle-out.

Stop and ask before: any of the five decisions the user has not taken, a
change to what an existing config's path matches, a change to a record's
format, or removing the Windows jars.

Report: each finding before and after, the listener protocol as you specified
it, the record generations you could build fixtures for, the config table,
the generator's new guard counts, and the DAG campaigns' results with the new
draws.
```

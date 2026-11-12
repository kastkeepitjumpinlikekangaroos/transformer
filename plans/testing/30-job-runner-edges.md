# Plan 30: the job runner's edges

> Status: **done** 2026-11-12 on `testing-round-4`: e92aa45 W1 (finding 1),
> 9d5f2a1 W2 (finding 2), 3fea48f W3 (finding 3), 0e7df6e W4 (finding 4),
> 7a64628 W5 (findings 5 and 6), 6f5cf45 W6 (finding 7), 06fbbbe W7 (finding
> 8), 49f6312 W8 (finding 9), fd445bf W9 (finding 10), 145c00f W10 (finding
> 11), c2e3e2b W11 (finding 12), 7838182 (docs), 24f6f8c (found by the DAG
> campaign at the last checks: a partition closed under the reader that had
> just looked at it), and the ledger with this file; see [Outcome](#outcome). Decisions 1 to 4 taken as recommended while
> the user was away (2026-11-10), not yet confirmed: 1 (a), 2 (a), 3 (a),
> 4 (a); decision 5, recommended only if the Windows jar is meant to work,
> taken as (a), which removes nothing: the Windows JavaFX jars stay. Held for
> the user: an absolute glob under a directory whose name holds `[` (and the
> viewer's re-read of such a recorded glob), an input's `"path": ""`, and two
> names differing only in Unicode normalization; see Outcome · from the
> 2026-11-09 test survey, the job-runner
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

1. **How a config says a literal `[`.** *Taken as recommended while the user
   was away (2026-11-10), not yet confirmed: (a) (e92aa45,
   `InputFilePath.baseDir`, `PathGlob.expand`). Read as written: the whole
   path the config wrote names a file or a directory that exists, or it is a
   pattern; a leading directory that exists is not literal on its own when
   the rest is a pattern (the per-directory reading would change what
   `data/[ab]/x.csv` matches beside a directory named `[ab]`, and is held).*
   - (a) The job directory's own prefix is always literal, and in what the
     config wrote, a path that names an existing file is that file before it
     is a pattern **(recommended)**: a job moves between directories without
     its config changing, and a real file's name wins.
   - (b) As (a) for the prefix, and glob characters in the written part are
     always a pattern, escaped with a backslash to be literal.
2. **A scheme the engine does not know** (`s3a://`, `hdfs://`, `abfs://`).
   *Taken as recommended while the user was away (2026-11-10), not yet
   confirmed: (a) (9d5f2a1, `core/PathScheme`, with the messages `gs://`
   always had; a scheme is two characters or more, so `C://` is a drive).*
   - (a) Any `scheme://` other than `file` is refused as `gs://` and `s3://`
     are, whatever its case; `file://` is a local path **(recommended)**.
   - (b) Only the listed cloud schemes are refused; others are refused as
     unknown.
3. **A table whose SQL does not parse.** *Taken as recommended while the user
   was away (2026-11-10), not yet confirmed: (a) (3fea48f).* (a) The job does
   not start, and the message names every such table **(recommended)**: the
   DAG cannot be built without its statements; (b) that task fails, its
   dependents are skipped, and the rest run.
4. **A listener that throws.** *Taken as recommended while the user was away
   (2026-11-10), not yet confirmed: (a) (6f5cf45, one warning a run, counting
   the calls that threw and naming the first).* (a) Its exception is a warning
   on the run and the run goes on **(recommended)**: a display must not fail a
   job; (b) it fails the run.
5. **Windows.** *Recommended only if the Windows jar is meant to work, which
   is unsettled; taken while the user was away (2026-11-10), not yet
   confirmed, as the option that removes nothing: (a) (145c00f), on a Jimfs
   file system answering as Windows does (jimfs 1.2, a test-only Maven
   dependency, Apache-2.0, adding no other artifact: its Guava is the 32.0.1
   the build had; 1.3.0 would have moved every target to Guava 32.1.1). The
   Windows JavaFX jars stay.* (a) Supported for paths: the job module's path
   handling is tested against Windows' rules without a Windows machine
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

## Outcome

Fourteen commits on `testing-round-4`: eleven, one a workstream, each with
its tests, docs and a green `bazel test //...` and jaffle-shop run (15/15
Succeeded) where it touched the engine or the runner; 7838182, the module
map's and the code map's docs; 24f6f8c, the race the DAG campaign found at the
last checks ([below](#found-at-the-last-checks)); and this file's, with the
ledger. The suite went from 108 targets to 112 (`read/csv:path_glob_test`,
`job:job_paths_test`, `job:record_formats_test`, `bench:bench_diff_test`).

### Each finding, before and after

Before is the deploy jar of 42f9bef, after the jar of c2e3e2b, on copies of
`examples/directory_app/job` under the scratchpad.

| # | Before | After |
|---|---|---|
| 1 | The job under `Projects [work]/`: both inputs `No CSV files matched '.../Projects [work]/job/data/users.csv'`, `Job FAILED (2 Skipped)` | `Job SUCCEEDED (2 Succeeded)`; a glob under `star*dir/` reads none of `starXdir/`'s files; the GUI's picker lists the runs |
| 2 | `--output s3a://bucket/out`: exit 0, `Job SUCCEEDED`, `./s3a:/bucket/out/...` written; the same for `GS://`, `gcs://`, `hdfs://`, `file:///` | exit 1, `Cloud output paths not yet implemented (v1.1). Got: 's3a://bucket/out/enriched_events'`, nothing written; `file:///` writes the local path |
| 3 | `SELEC` in one of three tables: `Job FAILED ()` and forty lines of the parser's expected tokens, no task; a file's leading blank lines left out of the line | `Job FAILED (did not start)`, `task 'third' (its main SQL, <file>): SQL parse error: ... at line 1, column 1.`, every such task named, the line the file's own |
| 4 | `a` with `{"partitionBy": "../b"}` beside `b`: ran, `Job FAILED (1 Failed, 1 Succeeded)` with `out/b/_run.json` naming `b` (other runs `a`) | the job does not start: `Tasks at index 0 ('a') and index 1 ('b') both write to '.../out/a/../b' ('.../out/b' is the same directory)` |
| 5 | a `_run.json` of `"schemaVersion": 2`: `transformer query --table` read it as version 1 | `... whose _run.json is unreadable: _run.json at ... is of schema version 2, which this build does not read; it reads version 1`; the GUI reopens the task from `job.json`, saying the version |
| 6 | `--output relout` with metrics: `perfManifest` `"relout-base/enriched_events/_perf.json"` | absolute |
| 7 | a listener's throw swallowed, said nowhere; the fuzzer ran `NoOp` | a warning counting the calls that threw; the protocol held over every generated run |
| 8 | the consistency check never run by a test | each of its three warnings tested as worded, and shown by a reopened run |
| 9 | fourteen hand cases; four keys no job test named | `config_keys.txt`, 158 lines; a job test a key; `inferSchema: false` refused as the job loads |
| 10 | no job read a CSV input in ranges, the fuzzer drew none | a job test, and the generator's draws |
| 11 | no permission, link, long or non-ASCII path, or Windows rule tested | the matrix, and Windows' rules on Jimfs; a glob under a linked directory, which matched nothing, now reads it |
| 12 | `compare.py` exit 0 on `DIFF`; `BenchDiff` untested; `rowsOut` compared by nothing | exit 1; `bench_diff_test`; `bench_diff` and `macro_bench_runner --baseline` fail on an operator's rows |

### What landed

- **W1, a path is literal unless written a pattern** (e92aa45).
  `InputFilePath.baseDir` (the job directory, never a pattern),
  `PathGlob.expand(base, path)`: a path that names a file or directory that
  exists is it; only one that names nothing is a glob, matched below its
  literal leading directories. `TaskRunRecord.discover` reads every
  character outside a `{{ ... }}` as itself, segment by segment, and walks a
  pattern right under the root from the root (plans/testing/19's m235,
  shown on an in-memory file system written at its root). The viewer's
  lineage reads an existing path holding `[` as itself.
  `path_glob_test` holds every other path of a fixture tree to the old rule
  (copied from 42f9bef): only three paths read differently, two patterns that
  also name an existing file (decision 1's "a real file's name wins") and one
  that matched nothing.
- **W2, one rule for a scheme** (9d5f2a1). `core/PathScheme` (`of`,
  `isRemote`, `local`, `refused`); the six copies call it, and `transformer
  query`'s `--table`, `.read` and `COPY` too. Bytecode rule R11: no class but
  `PathScheme` holds a `://` constant, but parquet-mr's Hadoop configuration.
  The table test: twelve schemes in three letter cases as an input, an output
  and a run record, `file://` in three cases and with `localhost`.
- **W3, a SQL file that does not parse names its task** (3fea48f).
  `TaskDag.build` reads, renders and parses every main SQL and validation,
  naming each task that cannot be read with its file and the parser's line
  and column, the expected tokens left out; `SqlParser.parse` keeps leading
  blank lines so a position is the text's own. `core/TextFile`: a job's SQL
  and config files as UTF-8, a byte-order mark skipped, other bytes refused
  naming the file and offset, by plans/testing/24's rule (its decision 2 (a),
  not yet taken there; plan 24's W4 can make it the one door).
- **W4, collisions by place** (0e7df6e). `OutputPlace`: absolute, normalized,
  links resolved in the part that exists, lower case on a volume that ignores
  case (asked of the volume, read-only); the same directory or one inside the
  other refused.
- **W5, record formats** (7a64628). `load` on both records refuses another
  schema version, naming it; the GUI words it, `transformer query` refuses
  the directory (a damaged record's too). Five fixture trees under
  `src/test/data/records/`, one a generation, each written by its own
  engine: `tools/records/gen_fixtures.sh` compiled each commit's engine
  (`git archive`) with scalac 2.13.16 against JSqlParser 5.0, which those
  commits pinned, and ran one fixed job through it; none hand-made. The
  generations: d3c7234 (the first), b23364e (`enqueuedAt`), 4010927
  (`perfManifest`), 9612506 (`job.json` entries' timestamps and failed
  validations, a failed task's `runFile`), de45124 (`options`, `schema`,
  `sql`; lineage). Today's writer (5c2c5bc on) is the golden. README's
  `job.json` example was not JSON (`...`); it is a whole record, and both
  examples are read by the readers. `perfManifest` is absolute.
- **W6, the listener protocol** (6f5cf45), as `TaskProgressListener`'s
  scaladoc now specifies it: an input's `onInputStart` then `onInputFinish`,
  once each, on the pool thread loading it; a task that runs gets
  `onTaskEnqueued` on the thread that called `run`, then `onTaskStart` and
  `onTaskFinish` on the pool thread running it; a skipped task one
  `onTaskFinish` on the calling thread (one queued before a stop and picked
  up after: `onTaskEnqueued`, then that `onTaskFinish` on the pool thread);
  a task's first callback after the last of every task and input it reads;
  the result passed the one returned; `run` returns after every callback; a
  callback that throws, an `Error` too, is counted, and the run's last
  warning says how many and what the first threw (decision 4). `DagSchedule`'s
  tenth invariant holds every generated run to it with a recording listener,
  and 15% of cases draw a listener throwing on every call
  (`generatorCoversThrowingListeners`: 3,084 of 20,000 seeds).
- **W7, the consistency warnings** (06fbbbe): a listener deletes a part file,
  a failed validation's sample and a record as each task finishes; the three
  warnings, as `DataJob` words them, are in the result and `job.json`, and a
  reopened session shows them. No engine change.
- **W8, the config table** (49f6312): `src/test/semantics/config_keys.txt`,
  158 lines, generated by `ConfigKeyTable` from the loader's own key lists:
  every key of `config.json` and `output.json` under each format, given
  values of each JSON type, with what the loader loads each as or its
  refusal. `semantics_tables_test` holds that a job test names each key and
  that README's options table and strict paragraph name them;
  `DirectoryJobLoaderTest.eachConfigKeyDoesWhatItSays` reads the four keys
  none did. The stale comment (parquet "default uncompressed") corrected.
- **W9, the DAG fuzzer's inputs** (fd445bf): a quarter of the inputs parquet
  files, a third of the rest CSV files read in ranges of 100 to 400 bytes,
  padded so each is cut, from a stream of their own. Over 20,000 seeds: 9,269
  parquet and 9,356 ranged inputs a task reads, 23,034 partitioned outputs
  (`generatorCoversInputFormats`, which also reads a ranged input as 4
  partitions). A job test reads a CSV input in ranges, a part file a range.
- **W10, the file-system matrix** (145c00f): a linked job directory and a
  glob walking a linked directory (which matched nothing, now fixed), a path
  past 500 characters, names with spaces and letters past ASCII, an
  unwritable output and an unreadable input, two tables differing by case;
  and Windows' rules on Jimfs for every path the job module builds from text
  (a relative glob's recorded path stayed relative there, and `JobFiles`
  wrote `data\x.csv`; both fixed).
- **W11, the benchmark differential** (c2e3e2b): `compare.py run` exits 1 on
  a `DIFF` or a failed run (shown with a stubbed run); `BenchDiff` compares
  each task's operators' rows with the baseline's, and so does
  `macro_bench_runner --baseline`; `bench:bench_diff_test` holds it to the two
  checked-in baselines (four jaffle tasks over a fifth slower spilling, no
  operator's rows changed).

### Regressions, each failing at its base

Checked in place, the commit's `src/main` reverse-applied (a new file left,
unused, and a temporary shim where a test calls API the fix adds), the tree
compared byte for byte after: W1's five job tests (`DirectoryJobLoaderTest`
x2, `JobSessionTest`, `JobPathsTest` x2, the root case through a shim of the
old `discover` on the in-memory file system) and the lineage test; W2's three
`JobPathsTest` and one `CliTest`; W3's two `TaskDagTest`, one
`DirectoryJobLoaderTest` and one `CliTest`; W4's two `TaskDagTest` and one
`DirectoryJobLoaderTest`; W5's two `RecordFormatsTest` (with `load` shimmed),
one `JobSessionTest` and one `QuerySessionTest`; W6's `DataJobTest` and the
fuzz property, with five guards that run real cases; W8's key test and the
table; W10's two `JobPathsTest`. W7, W9 and W11 change no engine code.

### Found at the last checks

The DAG campaign at seed 20261112300000 went red on its 7,430th case
(20261112307429): a `FailsWhileWriting` task failed `CsvPartitionIterator
exhausted` where its integer overflow was due. When one partition's read
failed, `ExecutedQuery` closed every partition no reader had begun, deciding
by a flag the failing thread set before closing each and a reader set as it
looked; a reader that looked between the two saw a batch and read the source
closed under it, and the writer reported its error first. About one replay in
a hundred failed; with the fix (24f6f8c: a partition's state moves from
unread in one step, by its reader or the failure) 240 replays pass, and
`ParallelDrainTest.aPartitionAnotherFailureClosesIsNeverReadUnderItsClose`,
which holds the close open while the reader looks, fails at the base. Not one
of this plan's changes: the race is the engine's, and the campaign's new
draws and the listener's timing met it.

### Claude's own calls, none changing an answer the plan settled

- Decision 1 read as written, the whole path (above); the per-directory
  reading held.
- A scheme is two characters or more, so a Windows drive is none;
  `file://` takes an absolute path or `localhost`, and another host is
  remote; the refusal texts are the ones `gs://` had.
- W3's per-task line leaves out the parser's list of expected tokens, so
  several tasks read one a line; `SqlParser.parse` keeps leading blank lines
  (every refusal's line is now the text's own; no test depended on the
  other).
- W5: `transformer query` refuses a damaged record too, where it read the
  directory's files without it.
- W6: one warning a run, counting the calls and naming the first.
- W8: `inferSchema: false` refused as the job loads, by the strict rule
  (it always failed the input's load, `CsvOptions.columns must be set`).
- The fixtures' recorded paths are where they were written,
  `/private/tmp/claude-501/transformer-record-fixtures/<commit>/`.

### Held for the user

- **An absolute glob under a directory whose name holds `[`, `{`, `*` or
  `?`** still matches nothing (README, Limitations), and so does the data
  viewer's re-read of a glob a job recorded under such a directory, as the
  record does not say where the job directory ends. Either the per-directory
  reading of decision 1 or a recorded base would read them; each changes what
  an existing config or record matches.
- **An input's `"path": ""`** loads as the job directory itself and reads
  its files, where `JobFiles` refuses an empty path (`config_keys.txt`).
  Refusing it changes what a config reads.
- **Two output names differing only in Unicode normalization**, which macOS's
  volume takes for one, are not compared so by `OutputPlace`.
- A failed file operation's message is still only its path
  (plans/testing/26's).

### Runs

Every run through `tools/checks/checks` is a line of `tools/checks/ledger.tsv`,
committed with this file.

- `bazel test //...` green at every commit as committed: 108 targets at the
  base, 110 from e92aa45, 111 from 7a64628, 112 from c2e3e2b. jaffle-shop
  15/15 Succeeded, every validation passing, at every commit touching the
  engine or the runner.
- At 7838182, the nine configurations one at a time, all green: batch1 340 s,
  batch2 303, sharded 293, serial 310, zone 305, hashzero 375, verify 290,
  leaks 301, chaos (seed 1) 364. Then `campaign:dag_scheduler` at seed
  20261112300000, red in 193 s at 20261112307429 ([Found at the last
  checks](#found-at-the-last-checks)); the other campaigns were not run on
  that tree.
- The red seed replayed with the built launcher (`FUZZ_SEED`): about one
  replay in a hundred failed at 7838182; 240 of 240 passed with the fix.
- At 24f6f8c, the nine configurations again, all green: batch1 343 s, batch2
  327, sharded 321, serial 307, zone 301, hashzero 398, verify 302, leaks 309,
  chaos (seed 1) 367; the slowest target 70% of its timeout (`slt_test` under
  batch1). The campaigns covering the changes, at seed 20261112300000 and
  their nightly counts, all green: `dag_scheduler` 24,000 seeds in 621 s,
  `sharded_dag_scheduler` 24,000 in 619 s, `starved_dag_scheduler` 24,000 in
  569 s, `dag_crash` 1,300 in 663 s, `frontend` 150,000 in 553 s, and, for
  the partition fix in `core`, `mode_differential` 12,000 in 540 s and
  `sharded_mode` 30,000 in 553 s. `default`: 112 of 112 in 279 s;
  `examples`: jaffle-shop exit 0, 15 of 15 tasks Succeeded, and polymarket
  exit 0 in 24 s.
- The generator guards over 20,000 seeds are in What landed (W6, W9); the
  findings' before and after, with the deploy jars of 42f9bef and c2e3e2b, in
  the table above.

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

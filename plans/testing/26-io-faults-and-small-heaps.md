# Plan 26: a failure at every I/O call, and a heap too small

> Status: **done** 2026-11-14 on `testing-round-4` (2d316e8, 421d3d8, 4a8034e,
> 0a68b09, 95c2033, 5df4f99, 270157f, a9e9235, 9818efe, 19fd7fb, 9cde7d4,
> 0c5f00e, 8590175, 5071ee1, cf6028b, 0842ea7 and the ledger; decision 3 (a)
> taken as recommended while the user was away (2026-11-10), not yet
> confirmed; decisions 1 (a) and 2 (a) taken as recommended and held, not
> landed: the sync cost jaffle-shop 11 to 16%, past the 10% its condition
> allowed, and the bounded fold is a perf plan's work; finding 2 and five
> defects the loop found fixed; see Outcome) · from the 2026-11-09 test
> survey, category 6 of 11 (what a run does when the machine fails it) ·
> Effort: 1-2 weeks · Risk: medium-high (one door for file I/O through the
> engine; two decisions change what the product promises) · Depends on:
> [20](20-opt-in-checks-run-and-are-recorded.md) (the ledger; campaigns at
> night) · Run on: Opus 5.5 at max effort (see
> [Launch prompt](#launch-prompt))

## Why

plans/testing/06 made a failed run leave no partial output, and proved it with
ten fault points and a crash campaign. All ten points sit on one path, a
job's output commit. SQLite's method is wider and needs no points: fail the
Nth I/O operation, rerun, and increase N until the operation completes, for
allocation and for I/O alike. LevelDB's fault-injection environment adds the
other half, dropping bytes that were written and never synced.

### Findings

From the survey's audits of the operators, the hashing operators and the job
runner (2026-11-09):

1. **I/O with no fault point** (`core/Faults.scala:29-51` lists the ten that
   exist: `running-record`, `clear-delete`, `first-batch`, `commit`,
   `validation-sample`, `perf-record`, `final-record`, `failed-record`,
   `skipped-record`, `job-record`):
   - spill: a directory made (`core/Spill.scala:109-120`), a sort run written
     (`sql/exec/SortExec.scala:126-132`), a window's buckets written
     (`WindowExec.scala:199-203`), a run or a bucket read back
     (`SortExec.scala:1046-1071`, `WindowExec.scala:163`), a directory
     deleted; the aggregate, DISTINCT and join spill files the same;
   - every read: CSV, parquet footers and pages, a glob listed, a job's
     configuration;
   - a staged file's batches after the first, and its close or footer;
   - `JobFiles` (28 call sites) and `transformer query`'s COPY.

   Read-side and spill-side I/O failure is tested nowhere. `ClosingTest`
   (`:116-212`) covers a failing or stopped input and a LIMIT, with no spill
   failure and no window on any path.
2. **A window that fails leaves its spill directory.** Under `--config=batch1`
   at c1540f4, `spill_stress_test` reported `spill directories left` in seven
   tests after a window threw
   ([20](20-opt-in-checks-run-and-are-recorded.md), finding 8). Seen in the
   log; not isolated. A collapsing window's stop or failure through
   `eachPartition` (`WindowExec.scala:136-140`) is tested nowhere.
3. **Nothing is synced.** No code in `src/main` calls `force` or `sync`; the
   seven commits are `ATOMIC_MOVE` renames. `Faults.Action.Halt` is
   `Runtime.halt`, which keeps the page cache, while its comment says "as a
   kill or a power cut would" (`Faults.scala:17-18`). After a power cut a
   renamed `Succeeded` record can name part files whose bytes never reached
   the disk. No doc records this as a decision.
4. **A file-system failure's message is only a path.** A read-only task
   directory fails with the message `relout/t/_run.json.tmp`; an unreadable
   input gives `failed to load input 'src': /.../a.csv`; an unreadable
   `main.sql` gives `Job FAILED ()` and the path. The cause is `getMessage` of
   the JDK's file exceptions at `job/DataJob.scala:208, 369`. The fault
   harness cannot see it, because its `Throw` raises `IOException("Injected
   fault at ...")` (`Faults.scala:110`), whose message reads well.
5. **Memory exhaustion is only simulated.** `sort_memory_test`,
   `top_n_memory_test` (`-Xmx256m`) and `spill_stress_test` (`-Xmx512m`) prove
   a query fits. An `OutOfMemoryError` is always synthetic
   (`SchedulerTest.scala:90`, `ParallelDrainTest.scala:337`,
   `DataJobTest.scala:875-895`). No child JVM runs a query too large for a
   small heap and demands a prompt exit, the message, and no half-written
   output. Aggregate and DISTINCT have no bounded-heap test at all.
6. **`--spill` does not bound a GROUP BY or a DISTINCT.** Every spilled run is
   folded back into one heap map before the first row is emitted
   (`AggregateExec.scala:150, 157, 200, 245`; `DistinctExec.scala:97, 130`).
   The audit's probe, 25 million groups from a 5,000-row table cross-joined
   with itself:

   | heap | with `--spill` | without |
   |---|---|---|
   | `-Xmx1g` | out of memory | out of memory |
   | `-Xmx1400m` | out of memory, 74 s | out of memory, 28 s |
   | `-Xmx2g` | 35 s, 2.06 GB resident | 27 s, 1.54 GB resident |
   | `-Xmx3g` | 46 s | 11 s |

   It is plans/perf/09's design (step 3), but README offers spill as the
   remedy for a GROUP BY or DISTINCT that runs the heap out (`README.md:247`,
   Limitations `:2296-2300`), and gotchas' spill caveats (`:3264-3283`) do not
   list it. DISTINCT by reading, not probed.
7. **The stop path is outside the DAG fuzzer's model.** `DagSchedule` asserts
   `result.error.isEmpty` (`fuzz/oracle/DagSchedule.scala:207, 296`), so no
   generated run stops. `DataJob.scala:225-226, 259-264, 273-275` rest on one
   timing-based hand test (`DataJobTest.scala:875`); the default suite never
   runs `:261-264` (a task recorded as skipped, "not run"), and nothing makes
   a cached input run out of memory (the `oomHint` branch, `:208`).
8. **Only a kill is tested.** A run stopped by SIGTERM, whose shutdown hooks
   run, is tested nowhere.

## What exists now

- `core/Faults.scala`: an armed point fires `throw`, `enospc` or `halt` at
  its nth reach; `data_job_test` runs every point thrown and halted in a child
  JVM in the default suite; `fuzz:dag_crash_fuzz_campaign` draws halts.
- `core/Closing.scala` and `LeakAudit`: the close protocol and the audit that
  holds it (`--config=leaks`).
- plans/testing/18's class-file reader, which places every call in its
  method.

## What to build

### W1. One door for file I/O

An inventory first: the class-file reader lists every call into
`java.nio.file.Files`, `FileChannel`, the `java.io` streams, `RandomAccessFile`
and Hadoop's file system from `src/main`'s classes, by module. Then one
module-level door (`core`), which every such call goes through and which
counts operations; a bytecode rule beside R1-R10 holds that nothing else
opens, lists, renames or deletes a file, with an allowlist and reasons for
what cannot move (parquet-mr's own writer, if it still writes through
Hadoop).

### W2. The Nth-operation loop

`transformer.fault` gains a counted form: fail the Nth I/O operation of the
JVM with a real exception of the kind that operation raises
(`NoSuchFileException`, `AccessDeniedException`, `FileSystemException` with
"No space left on device", a short read), or halt there. A test job small
enough to loop over (CSV and parquet inputs; a join, a GROUP BY, a sort and a
window, each spilling at a low threshold; parquet and CSV outputs, a
validation, a metrics record) runs once to count its operations, then once
for each N:

- thrown: the run fails or the task fails, the message names the operation
  and the file (W3), plan 06's invariants hold (no part file without its
  record), every spill directory is gone and nothing is left open (the leak
  audit), and a rerun with no fault succeeds with no cleanup;
- halted, in a child JVM: the same invariants at the next start.

The thrown loop runs in the default suite if it fits a minute, else a sample
does and the loop is a campaign in plan 20's nightly. Findings 1 and 2 are
what it is expected to turn up; each defect is fixed in its own commit.

### W3. A file-system failure says what was being done (finding 4)

A failure of a file operation is reported as the operation, the path and the
reason: reading input `src` from `a.csv`: permission denied. Tests use real
conditions the harness cannot fake: a read-only output directory, an
unreadable input, an unreadable `main.sql`, a path that is a directory.

### W4. Durability (finding 3, decision 1)

Under decision 1(a): part files, records and their directories are synced
before the rename that commits them, and a fault action drops what was
written and not synced at a halt, so the crash campaign models a power cut.
Under 1(b): README and gotchas say that a committed run survives a killed
process and not a power cut, and `Faults.scala`'s comment says what `halt`
models.

### W5. A heap too small (findings 5 and 6)

Child-JVM tests at a small `-Xmx`: a sort, a join's build side, a GROUP BY, a
DISTINCT and a whole-input window, each over more rows than the heap holds.
Each must exit non-zero within a bound, print the out-of-memory message with
its hint (`DataJob.oomHint`), leave no part file without a record and no
spill directory, and rerun clean. With spill on, each operator that the
README says spill bounds must complete. Decision 2 settles what that list is
for GROUP BY and DISTINCT.

### W6. The stop path in the DAG fuzzer (finding 7)

A fault action that throws `OutOfMemoryError`, and a `JobDagGen` outcome in
which a task or an input stops the run: `DagSchedule` then asserts what a
stopped run leaves, which tasks are `Skipped` with "not run", and that a
rerun completes.

### W7. SIGTERM (finding 8)

A child JVM running a job is sent TERM mid-task: it exits, its spill
directory is gone, a `Running` record is what plan 06 says a killed run
leaves, and the rerun succeeds.

## Decisions for the user

1. **What a committed run survives.**
   - (a) A power cut: sync before each committing rename
     **(recommended)**: a `Succeeded` record that names bytes the disk never
     got is the failure plan 06 set out to end; measure the cost on jaffle and
     polymarket and report it. **Taken as recommended while the user was away
     (2026-11-10), not yet confirmed, with the orchestrator's condition: land
     it unless jaffle-shop or polymarket slows by more than about 10%. Built
     and measured, then held by that condition** (jaffle-shop 16%, 11% with
     the directory synced only before a commit; see Outcome): README and
     `Faults` say a committed run survives a killed process, not a power
     cut, which is (b)'s text.
   - (b) A killed process only, documented.
2. **GROUP BY and DISTINCT under spill.**
   - (a) Bound them: fold spilled runs a hash partition at a time, as the
     grace join does, so memory is bounded by a partition's groups
     **(recommended)**: README already promises it. **Taken as recommended
     while the user was away (2026-11-10), not yet confirmed, and held: not
     landed** (the orchestrator's condition: land it whole, green and within
     the benchmarks' noise, or not at all). It is engine work on a perf
     plan's scale, five execute paths of two operators, and this session
     spent its time on the other workstreams; README and gotchas say what
     spill bounds today, and `job:small_heap_test` holds it (see Outcome).
   - (b) Keep the fold and correct README and gotchas: spill does not help a
     GROUP BY or DISTINCT with more groups than the heap holds.
3. **Where the Nth-operation loop runs.** (a) A sample in the default suite,
   the whole loop at night **(recommended)**; (b) the whole loop in the
   default suite, whatever its time. **(a) taken as recommended while the
   user was away (2026-11-10), not yet confirmed**: 200 thrown seeds and three
   halts in the default suite (about 20 s), the whole loop both ways and a
   halt at every operation in `io_fault_loop_fuzz_campaign`, nightly.

## Decisions already made

- A failed run leaves no partial output and its rerun needs no cleanup; the
  commit is a record written last (plans/testing/06, option (c)).
- A final record that cannot be written fails the task.
- An input that fails to load is a warning; a warning never fails a run
  (memory note `input-failure-warnings`).
- Two runs in one output directory are not supported.

## Tests

`core:io_door_test` and the bytecode rule (W1); `job:io_fault_loop_test` with
its campaign (W2); the real-condition tests of W3; the sync and dropped-bytes
tests (W4, under 1(a)); `job:small_heap_test`, child JVMs (W5); the DAG
fuzzer's stopped outcome with a guard that it is drawn (W6); a SIGTERM test
(W7). Each defect the loop finds lands with a test that fails first.

## Docs

README.md (Limitations: what spill bounds; what a committed run survives;
the out-of-memory message); docs/architecture.md (the I/O door, the close
protocol on spill failures, the commit protocol with or without sync);
docs/gotchas.md (findings 2 to 4 and 6); docs/testing.md (the counted fault
form, the loop, the small-heap tests, what the default suite runs of each);
docs/conventions.md (file I/O goes through the door; a file failure names
its operation); docs/extending.md (a new operator that spills: its place in
the loop).

## Risks

- The I/O door touches every reader and writer the perf rounds tuned: route
  the open, not the bytes, so no read or write gains a call; hold
  `compare.py` and the micro benchmarks to their noise.
- Sync costs time on every commit; a job of many small tasks pays most.
- Small-heap tests are slow and machine-dependent: bounds an order of
  magnitude above the measured time, and never run beside another build.
- A bounded fold for GROUP BY (decision 2a) is engine work on the scale of a
  perf plan; if taken it may deserve its own plan under `plans/perf`.

## Launch prompt

Start the session on Opus 5.5 at max effort:

```bash
claude --model claude-opus-5-5 --effort max
```

In a session already open, `/model` to Opus 5.5 and `/effort max` do the same.
Then paste:

```
Read plans/testing/26-io-faults-and-small-heaps.md and implement it
end-to-end. Plan 20 should have landed first (the ledger and the nightly
runner); if it has not, say so and run the campaigns by hand.

Run on Opus 5.5 at max effort. Any agent you spawn for this plan runs on
Opus 5.5 at max effort too (the Agent tool's model "opus", effort "max").
Follow CLAUDE.md's required workflow for every commit: bazel test //... green,
the jaffle-shop example 15/15 with every validation passing, and every stale
doc updated in the same commit. One commit per workstream, and one per defect
the loop finds, each with a test that fails at its base commit, checked in a
worktree.

Before editing, run ListAgents and git status: if another session has
uncommitted work here, develop in a scratch git worktree outside the repo
(memory note concurrent-sessions-worktree). Child-JVM and small-heap tests run
alone, with nothing else building, and free disk checked first.

Stop and ask before: any of the three decisions the user has not taken
(durability and the GROUP BY fold change what the product promises), a
benchmark that slows past its noise, or moving parquet-mr's own writes behind
the door if that needs a change to how files are written.

Report: the inventory of I/O call sites by module, the loop's operation count
and every N at which an invariant failed before its fix, findings 2, 4 and 6
before and after, the cost of sync on jaffle and polymarket if taken, and the
small-heap table again at HEAD.
```

## Outcome

Done 2026-11-14 on `testing-round-4`, base 6a3da36, by the eleventh agent of
round 4 (the user away; decisions as recorded above).

**Commits.** 2d316e8 (finding 2), 421d3d8 (W1), 4a8034e (W3), 0a68b09
(W2's fault form), 95c2033, 5df4f99, 270157f and a9e9235 (the four defects
the loop found, each with a test that fails at the commit before), 9818efe
(W2's loop and campaign), 19fd7fb (W4, the sync held), 9cde7d4 (W6),
0c5f00e (W7), 8590175 (W5, decision 2 (a) held), 5071ee1 (this record),
cf6028b (the loop's children on a serial pool, after the first campaign
block), 0842ea7 (the fifth defect the loop found, by its campaign, with a
test that fails at the commit before), then the last checks and the ledger.

**Finding 2, a failing window's spill directory**, isolated: no consumer of
a query leaves one, as a failed read of a query's partition closes it, but
the window tests read the operator directly and their drain closes nothing,
so the first spilled window that threw left its directory for every later
test to report. `OperatorSpillDir.closeOnDrain` deletes the directory as a
read fails now, as `ExecutedQuery.partition` does
(`WindowExecSpillTest.aSpilledWindowThatFailsDeletesItsDirectoryAsTheFailureGoesBy`,
which fails at the base exactly as plan 20's finding 8 read: the next
tests' checks report the directory). `ClosingTest` holds a window over every
row whose input fails or is stopped, through `eachPartition`.

**W1, the inventory** (calls in src/main's classes that open, list, make,
rename or delete a file, before the door): core 12, read/csv 8,
read/parquet 3 (and parquet-mr's reads through `LocalParquetFile`, ours),
write/csv 7, write/parquet 6 and parquet-mr's `LocalOutputFile`, job 34, cli
2, viewer/model 1, sql/exec none (its spill files go through the writers
and readers), the gui modules none (only questions about files). Every one
goes through `core/IoDoor` now; parquet-mr's file writer writes through
`ParquetWriter.StagedFile`, the stream `LocalOutputFile` makes over a
channel the door opened (no change to the bytes or the calls, so no
allowlist entry), and bytecode rule R13 holds the rest, with a sabotage
check (`Files.list` in `Spill.operatorDirsLeft` fails it naming the line).

**Finding 4 before and after** (`job:file_failure_test`, each a real
condition): a read-only task directory failed its task with
`.../t/_run.json.tmp`, now `cannot write .../t/_run.json.tmp: permission
denied`; an unreadable input warned `failed to load input 'src':
/.../a.csv`, now `... cannot read /.../a.csv: permission denied`; an
unreadable `main.sql` failed the job with `task 't' (its main SQL):
/.../main.sql`, now `... cannot read /.../main.sql: permission denied`; an
output path that is a file said the path alone, now `cannot create the
directory <path>: a file of that name is there already`.

**W2, the loop.** `IoLoopJob` makes 1,236 file operations over an earlier
run's output (723 reads, 110 writes, 135 opens, 97 creates, 56 renames, 54
directories made, 50 deletes, 11 listings), a child JVM 1,239 from its
start. Every N at which an invariant failed before its fix, at the loop's
first runs: N = 6 (a read of `orders` as its input loaded: `Input/output
error`, naming no file; 95c2033), N = 1219 (the open of `joined/_run.json`
as the run's closing checks read it: warned `missing _run.json`; 5df4f99),
N = 988 (a write of a spilled window's bucket: parquet-mr's `can not write
PageHeader(...)`, naming no file; 270157f), and N = 1234 (the create of
`job.json.tmp`: the run said nothing; a9e9235, with `_perf.json`, a sample
and a `Failed` or `Skipped` record, each silent the same way). N = 949, a
listing of an aggregate's spill directory as it was deleted, left the
directory: no defect, the deletion is all there is to do, and the JVM's
exit deletes it; the loop allows a spill directory whose own deletion
failed. At the fixes the whole thrown loop, 2,472 seeds (every operation
thrown and short), and 150 halts in child JVMs are green. A short read
broke nothing the loop reaches; `ParquetFooter.readTail` reads a file's
last 8 bytes in one call and would mislabel a refusal on a short read, a
path the loop does not reach (error paths only), left as it is.

**W4, the cost of sync** (decision 1 (a), held). Built: each staged part
synced as it is finished and its directory once the parts are renamed,
each record's temp file synced before its rename and its directory after,
and the halt cutting every file the door wrote back to its last sync under
a lock (the door's `durability`). With the syncs, `data_job_test`'s halt
matrix and the loop's halts held; without them, the halt matrix failed at
`clear-delete` (a `Running` record cut to nothing beside the earlier run's
parts) and the loop's halt at its 131st operation. A file sync here is
`F_FULLFSYNC`, 3.4 ms, a directory's 3 ms. Interleaved against 9818efe:
jaffle-shop 1.31 to 1.35 s before, 1.51 to 1.59 after (16%, six rounds each
at a load of 6); syncing directories only before a commit, 1.37 to 1.47
against 1.54 to 1.60 (11%, load 8); polymarket 24.8, 21.2, 19.0 s against
24.1, 22.9, 20.3 (8% at the medians, loads 4 to 12). Past the 10% the
decision's condition allowed, so not landed: README, architecture, gotchas
and testing say a committed run survives a killed process and not a power
cut, and `Faults` says its halt is a killed process. To land it later: the
change is about 140 lines (`IoDoor.sync`, `syncDirectory`, `replace` and
the two `writePartitioned` syncing, `OutputDirectory.mark` syncing the
directory after the `Running` record, `Faults.halt` dropping unsynced bytes
under the door's lock).

**W5, the small-heap table at HEAD** (finding 6's probe, 25 million groups
from a 5,000-row table crossed with itself, `transformer query` counting
them, loads 3 to 6):

| heap | with `--spill` | without |
|---|---|---|
| `-Xmx1g` | out of memory, 6.7 s | out of memory, 2.2 s |
| `-Xmx1400m` | out of memory, 7.8 s | out of memory, 3.3 s |
| `-Xmx2g` | 7.5 s, 2.21 GB resident | 3.6 s, 2.18 GB resident |
| `-Xmx3g` | 7.6 s, 2.98 GB resident | 3.4 s, 2.66 GB resident |

(The audit's times were for a query that returned its groups.) Decision 2
(a) is held, so spill still does not bound a GROUP BY or a DISTINCT with
more groups than the heap holds; README's Limitations say so.
`job:small_heap_test` at a million rows: a sort runs out at 64 MB and
completes with spill there; a join runs out at 128 MB and completes with
spill; a window over every row, a GROUP BY and a DISTINCT run out at 64 MB
with spill as without; a partitioned window runs out at 96 MB with spill as
without, since its sixteen bucket writers hold their pages (row groups of
up to 32 MB, a page and a dictionary of up to 1 MB a column) until each
bucket closes. That last is held for the user: small row groups for spill
buckets would bound it, and trade the buckets' encoding for heap.

**W6.** The DAG fuzzer draws a run stopped out of memory in 124 of 2,000
seeds; 3,000 seeds of the plain and the starved properties green.
`job:out_of_memory_test` reaches the runner's skip of a task queued before
the stop and `DataJob.oomHint`. Nothing wrong found.

**W7.** A child JVM held mid-task 0.6 s after its start (load 29), sent
TERM: exit 143, its spill directory gone, its task `Running` with no
committed part, the rerun clean. Nothing wrong found.

**Held for the user.** Decision 1 (a)'s sync (its cost, above); decision 2
(a)'s bounded fold; a spilling join or window's bucket writers' pages;
`ParquetFooter.readTail`'s single read of a file's last 8 bytes (a
mislabelled refusal on a short read, on an error path). Outside this plan:
the DAG oracle holds a task's `finishedAt` at or after its `startedAt`, two
`Instant.now()` readings of the wall clock, which macOS's `timed` steps
(below); a step back records a task finishing before it started.

**Claude's own calls.** The door routes opens, listings, directories made,
renames and deletes, not questions about files; reads and writes on its
channels are their callers', each failure said through `IoDoor.failed`, a
handler and no call; `ParquetWriter.StagedFile` in place of parquet-mr's
`LocalOutputFile`, the same stream, rather than an allowlist entry;
`closeOnDrain` releasing on a failure rather than the window tests closing
their drains; the loop's job, its 8 KB spill threshold and its serial pool;
a seed a case (`Props.forEachSeed`), thrown and short by turns; a spill
directory whose own deletion failed allowed in the loop; the five silent
writes made warnings by plans/robustness/08's rule rather than failing a
task or the run; the stop drawn in a tenth of the cases with no fault, from
a stream of its own; the stop's executor failing every task of its text;
the SIGTERM and small-heap children run at the default configuration;
per-operator heaps in the small-heap test, `exclusive`; the fifth defect
fixed in the writer, its footer written back in order or not, rather than
allowed for in the loop.

**Last checks** (at 5071ee1, through the runner, one at a time): the eleven
configurations green (batch1 649 s, batch2 537, sharded 609, serial 600,
zone 539, hashzero 542, verify 482, leaks 472, chaos 529, metamorphic 471,
scramble 484; loads 12 to 116 from a peer project), metamorphic at the fresh
seed 2611140 green (480 s), and the campaigns at seed 26111400:
dag_scheduler, starved and sharded at 6,000 seeds (173, 157, 173 s),
dag_crash 300 (159 s), csv 30,000 (198 s), parquet_writer 3,000 (132 s),
parquet 3,000 (122 s), green. `io_fault_loop` at 2,500 failed at seed
26111553: a halted child ran to its end after 1,198 operations where the
counting child made 1,239. cf6028b ran the children on a serial pool, as the
loop's JVM is (right for its own reason: on a pool, the operations of
partitions run at once come in the order the threads reach them), but the
campaign at seed 26111410 failed the same way at seed 26111534, and a block
at seed 26111420 at seed 26111477, where the children's counts by kind
agreed in every kind but writes (110 against 98). Four child JVMs recording
their file writes with JFR named the files: in the one that made 1,198
operations, each of the 41 parquet files (spill files among them) took one
write fewer, its footer not written back, and was as long as the others'
(the `joined` part compared whole: the same bytes). The footer, read back to
list each chunk's encodings in the format's order (plans/testing/25), was
written back only when parquet-mr's `HashSet`, ordered by identity hashes,
had listed them out of it. 0842ea7 writes it back in order or not, the fifth
defect the loop found
(`ParquetRoundtripTest.theFooterIsWrittenBackInOrderOrNot`, failing at
cf6028b), and `theLoopReachesEveryKindOfOperation` holds a child JVM's count
of each kind to its own JVM's; eight child JVMs then made 1,239 operations
each. At 0842ea7: the default suite red once, then green (476 s, loads 11 to
25): `dag_scheduler_fuzz_test`'s `generatorCoversFaultPoints` failed on a
task whose `finishedAt` was 49.6 ms before its `startedAt`, two
`Instant.now()` readings, as macOS's `timed` stepped the wall clock back
51.6 ms (its `settimeofday` at that moment in the system log; held, above);
jaffle-shop 15/15, Job SUCCEEDED; the campaigns covering the change at the
fresh seed 26111450, parquet_writer 3,000 green (136 s) and io_fault_loop
2,500 green (952 s, loads 4 to 21). The other configurations ran at 5071ee1;
the commits since change a test's pool and add one write to a footer pass
every configuration runs.

**Left undone.** Decisions 1 (a) and 2 (a), held as above.


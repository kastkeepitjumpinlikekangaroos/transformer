# Plan 26: a failure at every I/O call, and a heap too small

> Status: **not started** · from the 2026-11-09 test survey, category 6 of 11
> (what a run does when the machine fails it) · Effort: 1-2 weeks · Risk:
> medium-high (one door for file I/O through the engine; two decisions change
> what the product promises) · Depends on:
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
     polymarket and report it.
   - (b) A killed process only, documented.
2. **GROUP BY and DISTINCT under spill.**
   - (a) Bound them: fold spilled runs a hash partition at a time, as the
     grace join does, so memory is bounded by a partition's groups
     **(recommended)**: README already promises it.
   - (b) Keep the fold and correct README and gotchas: spill does not help a
     GROUP BY or DISTINCT with more groups than the heap holds.
3. **Where the Nth-operation loop runs.** (a) A sample in the default suite,
   the whole loop at night **(recommended)**; (b) the whole loop in the
   default suite, whatever its time.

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

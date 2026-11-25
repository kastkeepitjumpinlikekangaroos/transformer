# Testing

The repo's safety net is split between unit tests (one `scala_junit_test`
per leaf directory) and the jaffle-shop end-to-end example, which exercises
the whole stack at realistic scale. Every change should pass both.

## Required workflow for every change

**1. Unit tests must pass.**

```bash
bazel test //...
```

Every module change should land with a test added or updated under the
corresponding `src/test/scala/...` target. New behaviour without a test is
not done — find the relevant target in the [test inventory](#test-inventory)
below.

The default `bazel test //...` excludes the perf-tagged regression tests
under `//src/test/scala/com/transformer/bench` via the
`--test_tag_filters=-perf` line in `.bazelrc`. Opt in via
`bazel test //... --test_tag_filters=perf` after changes that intentionally
affect engine performance — see [Performance regression guard](#performance-regression-guard)
below.

**2. Run the jaffle-shop end-to-end example.** It's the largest realistic
job in the repo (15-task DAG, ~150k rows, full DBT data_test suite) — the
fastest way to find regressions that unit tests miss (planner edge cases,
runner orchestration, GUI hydration when the GUI is changed). Since
plans/testing/20 the default suite runs it as a test too,
`//examples/jaffle_shop:jaffle_shop_test`, which asserts what this step reads
by eye (15 of 15 tasks Succeeded, so every one of the 26 validations found no
row) and each table's rows, under every whole-suite configuration but
`hashzero`, where every hash map is a scan and the job takes minutes; the run
by hand stays for the deploy jar a user runs. Run it after any non-trivial change
to SQL, the runner, or the directory loader:

```bash
bazel build //examples/jaffle_shop:jaffle_shop_deploy.jar
java -jar bazel-bin/examples/jaffle_shop/jaffle_shop_deploy.jar
# Should exit 0, write to /tmp/transformer-jaffle-out/, and report
# 15/15 tasks Succeeded with all validations passing.
```

**3. Update the relevant docs.** After landing a change, find every doc in
this repo whose claims are now stale and update them in the same commit:

- [`README.md`](../README.md) — user-visible features, limitations, SQL surface,
  file format support, templating variables.
- [`docs/architecture.md`](architecture.md) — module map (new files),
  cross-cutting patterns (new operators, hooks, batching invariants).
- [`docs/conventions.md`](conventions.md) — new patterns established by the
  change.
- [`docs/extending.md`](extending.md) — new extension points or revised recipes.
- [`docs/gotchas.md`](gotchas.md) — new pitfalls discovered, or features moved
  from "not done" to "done".
- [`docs/testing.md`](testing.md) — new test targets and what they cover.
- [`docs/code-map.md`](code-map.md) — when a file grows past or shrinks below
  a hot spot.

A change that adds a feature without updating user docs is not done.

## Build / test commands

```bash
bazel build //...                     # build everything
bazel test  //...                     # run every junit target
bazel test  //src/test/scala/com/transformer/sql/...   # just the SQL tests
bazel build //src/main/scala/com/transformer/<module>:<name>   # one module

# The product jar: `run <jobDir>` headless, `gui [jobDir]` desktop.
bazel build //:transformer_deploy.jar
java -Xmx2g -jar bazel-bin/transformer_deploy.jar run examples/jaffle_shop/job \
    --output /tmp/transformer-jaffle-out --execution-time 2026-01-01T00:00:00Z

# Build the example deploy jars.
bazel build //examples/scala_app:example_job_deploy.jar
java -jar bazel-bin/examples/scala_app/example_job_deploy.jar \
    examples/scala_app/data/input /tmp/transformer-example-out

bazel build //examples/directory_app:directory_example_deploy.jar
java -jar bazel-bin/examples/directory_app/directory_example_deploy.jar \
    examples/directory_app/job /tmp/transformer-directory-out [executionTime]
# `executionTime` is an optional ISO instant (e.g. 2026-01-02T00:00:00Z) —
# useful for producing several partitioned outputs from one job to demo the
# GUI's historical-run picker.

bazel build //examples/jaffle_shop:jaffle_shop_deploy.jar
java -jar bazel-bin/examples/jaffle_shop/jaffle_shop_deploy.jar \
    [examples/jaffle_shop/job] [/tmp/transformer-jaffle-out] [executionTime]
# Port of dbt-labs/jaffle-shop — 15-task DAG over the full DBT seed dataset.

bazel build //examples/polymarket:polymarket_deploy.jar
java -Xmx12g -jar bazel-bin/examples/polymarket/polymarket_deploy.jar \
    [examples/polymarket/job] [/tmp/transformer-polymarket-out] [executionTime]
# 17-task pipeline over the Polymarket tick-level orderbook Kaggle dataset
# (~166M rows staged from 5 parquet inputs, ~21 s on an 8-core M4). Two branches
# are expected to ValidationFail, one blocking its downstream — launcher exits 0 iff that exact
# pattern holds. Needs `~/Downloads/archive/` dataset checkout.

# Build + launch the JavaFX GUI. Prefer the wrapper script over the deploy_jar
# — it bakes in `-XX:MaxRAMPercentage=75.0` (the deploy_jar doesn't, since
# `java -jar` ignores `jvm_flags`). With JVM-default heap a non-trivial parquet
# workload will OOM or thrash on macOS / inside containers; with the percentage
# flag the GUI scales to ~75% of the box's RAM (e.g. ~12GB on a 16GB Mac).
bazel build //examples/gui_app:gui_app
bazel-bin/examples/gui_app/gui_app [job-dir]
# (or `java -XX:MaxRAMPercentage=75.0 -jar bazel-bin/examples/gui_app/gui_app_deploy.jar [job-dir]`)

# Inspect a parquet file or glob — schema, partition count, footer-derived
# row count, and a few decoded rows. Reader-only; no SQL engine pulled in.
bazel build //tools/parquet_peek:parquet_peek_deploy.jar
java -jar bazel-bin/tools/parquet_peek/parquet_peek_deploy.jar \
    'path/or/glob/*.parquet' [--rows N]

# Every warning scalac can give, each with its category, and every BUILD
# dependency a target's sources do not use, none of them fatal: what a
# stricter toolchain than the build's would refuse (docs/conventions.md,
# "The compiler's warnings are errors"). It recompiles every target, and so
# does the next build without it.
bazel build //... --keep_going --extra_toolchains=//:scala_toolchain_all_warnings
```

A warning prints once per target that compiles a source, so a fuzz source
shared by a `*_fuzz_test` and its `*_fuzz_campaign` prints twice; count
sites. On 2026-11-01 (plans/testing/07) it gave 2,159 sites before the build
refused any, and 2,023 after: none in a category the build refuses, three
quarters of the rest `-Wtostring-interpolated`, the unused-value check in
tests and `-Wnumeric-widen`. A quicker count, outside Bazel, runs the output
base's scalac 2.13.16 over a `git archive` of the sources with the maven jars
on its classpath and the same options; the tests take two runs, since
`SortExecTest` and `ExchangeExecTest` each define a private top-level
`InMemoryPartitionedPlan` in one package, which Bazel compiles as separate
targets.

Tests are JUnit 4 via `scala_junit_test`. Each leaf test directory has a
`BUILD.bazel` with one target per test class. When you add a new test, make
sure the test class name ends with `Test` (matches the `suffixes = ["Test"]`
discovery rule).

## Memory and disk

The suite runs on a 16 GB, 8-core machine that does other work at the same
time: a virtual machine of 6 to 8 GB, other sessions' builds, fseventsd. From
2026-11-22 to 24 macOS ran out of memory there four times and killed
processes (its `JetsamEvent` reports, `vm-compressor-space-shortage`), swap
reaching 20 GB on the one volume the data is on: eight test JVMs of one run
held 2.9 to 3.5 GB each 40 s in, 24 GB together beside the virtual machine's
7.9 GB; polymarket's run at `-Xmx12g` in the examples check held 8.3 GB;
Bazel's compiler workers held 1.8 GB idle for six and a half hours; and
fseventsd, which takes in every file event, reached 22 GB. A run is held to a
budget:

- **the JVMs one `bazel test //...` starts hold under 6 GB resident
  together**: Bazel's server, its compiler workers, the test JVMs and the
  JVMs they start;
- **a test JVM holds about 1 GB at most**, unless its target gives it more
  and says why ([conventions.md](conventions.md)).

`.bazelrc` sets it:

| setting | what it does |
|---|---|
| `test --local_test_jobs=4` | four test JVMs at once, where Bazel's default is one a core: eight at once share the cores, each collection takes longer, and each JVM grows its heap toward the JVM's default maximum, a quarter of the machine's memory |
| `build "--test_env=JVM_FLAGS=-Xmx768m -XX:+UseSerialGC"` | every test JVM's heap at most 768 MB, and the serial collector |

`JVM_FLAGS` reaches every test JVM through the launcher Bazel writes for a
`scala_junit_test` (rules_scala's `java_stub_template`), which puts it on
java's command line ahead of the target's own `jvm_flags`, so a target's own
`-Xmx` comes later and wins (the spill and streaming tests' `-Xmx256m` and
`-Xmx512m`), and a target that needs another collector turns the serial one
off first: `spill_stress_test` runs G1, under which its DISTINCT under
`--config=hashzero` took 119 s alone against 235 s under the serial
collector ([gotchas.md](gotchas.md#what-the-memory-and-disk-measures-found-2026-11-24)).
It is not `JAVA_TOOL_OPTIONS`, which each whole-suite
configuration sets whole, so a default there would be dropped under every
configuration, and for which the JVM prints a line, as it does for
`JDK_JAVA_OPTIONS`. It is set on `build`, which reads it for no target, so a
`bazel build //...` and a `bazel test //...` after it keep one analysis. A
JVM a test starts with `java` itself reads none of it; each names its own
heap where it needs one (the transcripts' `-Xmx256m`, `small_heap_test`'s
`-Xmx64m`), and the others held under 0.5 GB. The heap a JVM has decides how
much the engine does at once: at 768 MB `ParallelDrain` reads 3 partitions at
once where it read 8 at 4 GB, a partitioned parquet write writes 3 files at
once where it wrote 8, and a sliced write encodes on the calling thread where
it had 3 slices in flight; the tests of those paths also pass their own counts
(`writeSliced`'s slices in flight, `parquet_write_parallelism`).

**Measured** on that machine, the whole suite uncached
(`--nocache_test_results`), every JVM Bazel's server started sampled every
3 s (`ps`), and every test JVM's heap from `-Xlog:gc`; the seconds are the
first test's start to the last's end, and other work ran beside each run:

| run | test JVMs at once | test JVM heap | seconds | summed test seconds | the JVMs' peak together | a test JVM's peak: median, p90, largest |
|---|---:|---|---:|---:|---:|---|
| 2026-11-22 07:58 (the jetsam report) | 8 | the JVM's default, 4 GB at most | - | - | 25.6 GB of `java` (memory exhausted) | eight at 2.9 to 3.5 GB |
| 2026-11-24, at c868af0 | 2 | the same | 830 | 1,623 | 2.5 GB | 352, 744, 1,260 MB (`csv_fuzz_test`) |
| 2026-11-24, at c868af0 | 4 | the same | 580 | 2,214 | 2.7 GB | 252, 679, 1,553 MB (`csv_fuzz_test`) |
| 2026-11-24, at c868af0 | 4 | `-Xmx768m` (G1, the JVM's default collector here) | 653 | 2,498 | 2.2 GB | 199, 467, 892 MB (`csv_fuzz_test`) |
| 2026-11-24, at c868af0 | 4 | `-Xmx768m -XX:+UseSerialGC` | 494 | 1,877 | 2.4 GB | 242, 379, 569 MB (an `slt_test` shard) |

Four at once cost no time: at eight the suite took 274 s on the quiet
machine (b01ff36), and plans/testing/20 measured 268 s at four, where each
target took about half its time at eight; beside other work (a load of 33) a
run at eight took 887 s, its slowest target 240 s of its 300 (2026-11-24, at
5d43a3f), and at four the slowest took 88 to 105 s.

A test JVM holds little: the most any kept after a collection was 269 MB (an
`slt_test` shard), the median 15 MB. With no `-Xmx` and G1, a JVM grows its
heap to keep its collections a small share of its time, whatever it holds:
at four test JVMs at once `csv_byte_parser_test` committed 2.0 GB for 9 MB
live and `csv_fuzz_test` 2.0 GB for 17 MB, and when the cores are shared
every collection takes longer and every heap grows. The serial collector
grows a heap as what it holds grows: under it the largest test JVM held
569 MB, against 892 MB under G1 at the same cap, its collections paused for
26 s summed over the run as G1's did (27 s), and no target was slower (the
run under G1 had another session's build beside it) but `spill_stress_test`
under `hashzero` (above). That run's peak of 2.4 GB together counts Bazel's
server (0.8 GB) and its four Scala compiler workers, idle, which macOS had
compressed to 0.14 GB. A build leaves those workers resident: 1.3 GB between them at rest
after a build of everything (four of 305 to 337 MB), 1.5 GB while compiling,
which keeps a run under the budget beside four test JVMs, so their settings
are Bazel's own; on a smaller machine `--worker_quit_after_build` ends them
with each command, at the cost of a cold compiler the next time (a rebuild
of everything took 60 s with new workers, 41 s with warm ones).

Under these settings, through `tools/checks/checks run` at 5e2ab97 and
9eece3b (2026-11-24, beside other sessions' work): the default suite green in
479 s, its slowest target `mode_differential_fuzz_test` 79 s of its 300 (at
eight test JVMs at once beside other work, 887 s and 240 s of 300); `batch1`
green in 558 s, `slt_test` 123 s of 300 (at eight it ran out its 300);
`hashzero` green in 681 s, `spill_stress_test` 487 s of its 900 under the
serial collector (at eight, 900 twice), which G1 brings to 123 s alone;
`sharded` green in 498 s, `mode_differential_fuzz_test` 91 s of 300; the
examples check ran jaffle-shop, 15 of 15, and skipped polymarket; and the
coverage check found two lines of `unreached.tsv` stale, the parquet writer's
branches for partitions never submitted, which three writes at once now
reach (taken out since, its report then clean). In each the JVMs together
peaked at 2.5 GB at most, a test JVM at 892 MB, and swap did not grow.

**On a bigger machine**, run more at once, and give each more heap, on the
command line:

```bash
bazel test //... --local_test_jobs=8 "--test_env=JVM_FLAGS=-Xmx2g -XX:+UseSerialGC"
```

A command line's `--test_env=JVM_FLAGS=...` replaces `.bazelrc`'s whole, so
it names every flag it wants.

**Disk.** A test's files are under its `TEST_TMPDIR`, in its sandbox under
the output base, and Bazel deletes them with the sandbox. A run of the suite
makes about 600,000 file events there, two thirds of them spill files
([gotchas.md](gotchas.md#what-the-memory-and-disk-measures-found-2026-11-24));
fseventsd takes in every one, and four test JVMs at once leave it the cores
to keep up. Nothing a run writes outlives it but the test logs (a few MB);
the output base takes about 2 GB, and a worktree's (the mutation campaign's,
an agent's) as much again: `bazel --output_base=<dir> clean --expunge`
removes one. On macOS a JVM's `java.io.tmpdir` is the user's temp directory
whatever `TMPDIR` says, so a tool run outside a test (a genrule's, `bazel
run`) deletes its scratch directory itself.

## Test inventory

| Test target | Coverage |
|---|---|
| `core/core_types_test` | DataType, Schema, ColumnarBatch null/select, Catalog, Date/Timestamp box; **`ColumnVector.gather`**, which a hash join gathers its output with, writes the selected rows of every type (NULLs, `NullType`, `DECIMAL`, `BINARY`), NULL for a negative index, at its offset, leaving every other row, and copies a source of another class cell by cell (`gatherWritesTheSelectedRowsOfEveryType`); **`copyRange` and `gatherChunks`**, which a sort copies its rows into chunks with and gathers them out by, write a run of rows and the rows a set of chunks names (chunk in an index's high bits, row in its low ones) of every type the same way, NULL bits cleared where the source has none, past a byte and a word of the mask, and a source of another class cell by cell (`copyRangeWritesARunOfRowsOfEveryType`, `gatherChunksWritesTheSelectedRowsOfEveryType`, plans/perf/15); **two numbers meet as the wider type, but an INT or BIGINT beside a FLOAT as a DOUBLE** (`widerNumericPicksWiderRank`, plans/testing/10's decision 2); **a vector refuses a date or an instant past its range** (`aVectorRefusesADateOrInstantPastItsRange`: the first and last day an INT counts and the first and last microsecond a BIGINT does read back, the earliest one included, and one past each is an error naming it, where it wrapped round, plans/robustness/25); **a column's type reads back from the name a run record writes it by** (`dataTypeNamesReadBack`: every type, a decimal's precision and scale included, and none for a name no type has); **a date and a timestamp are read by one strict grammar** (`aDateAndATimestampAreReadByOneStrictGrammar`: `DateTimeText` reads ISO 8601's extended format, a zone after a time with no seconds and an offset of hours alone, and refuses `T24:00`, lowercase letters, a leap second, an offset with seconds, a fraction of ten digits and a zone on a date; a space for the `T` only where the caller says so, as a CAST's text may write one; plans/testing/24, W6) |
| `core/number_text_test` | `NumberText`, the one grammar a CSV field and a CAST from text read a number by: **a decimal reads as the JDK reads it on either path** (`aDecimalReadsAsTheJdkReadsItOnEitherPath`: 200,000 decimals of 1 to 18 digits around Clinger's fast path in `NumberText`, a point anywhere, powers of ten to 30 either way, either sign, and the classic edges, each the very double `Double.parseDouble` gives and the very float `Float.parseFloat` gives, bit for bit, or refused where those overflow or underflow; letting the fast path take 10^23, which no double holds, fails it a ULP off); **an exponent past the fast path's four digits reads as the JDK reads it** (`anExponentPastTheFastPathsFourDigitsReadsAsTheJdkReadsIt`: `1e0022` and `1e00022`, exponents of ten and twenty digits, the same double and float as the JDK's, an exponent of ten digits that overflows or underflows refused, and a DECIMAL's by the digits it puts before the point or after it, plans/testing/21 W5); **a DECIMAL's text reads as `BigDecimal` set to the type's scale reads it** (`aDecimalsTextReadsAsBigDecimalSetToTheScaleReadsIt`: 20,000 texts of up to 25 digits either side of the point, leading and trailing zeros and exponents to 60 either way, each read as a DECIMAL of a drawn precision and scale, rounded half up as a CAST reads it and exactly as a CSV column reads it, the same value as `new BigDecimal(text).setScale(s, mode)` or refused where that rounds, throws or passes the precision, a carry included; and every text no number refused); **a DECIMAL's text is read in time linear in its length** (`aDecimalsTextIsReadInTimeLinearInItsLength`: `1e100000000` refused and `1e-300000000` 0.00 at once, exponents of twelve digits, and a million digits either side of the point, each within 10 s; the old reading set a `BigDecimal`'s scale, which computes 10 to the exponent first, plans/testing/24 finding 1); **every line of the float corpus reads as its bits say** (`everyLineOfTheFloatCorpusReadsAsItsBitsSay`: `src/test/data/numbers/parse-number-fxx/sample.txt`, 50,488 lines of nigeltao/parse-number-fxx-test-data, each text read by `NumberText.double` and `float` as its line's DOUBLE and FLOAT bits, or refused where they are an infinity or a zero for text with a nonzero digit: 48,173 DOUBLEs read, 1,388 refused past the range and 927 as 0; 29,571 FLOATs read, 11,405 and 9,512 refused; with `NUMBER_CORPUS` naming the corpus's `data/`, every line, the offline run below; plans/testing/24 W5) |
| `core/index_sort_test` | `IndexSort`, the stable sort of the `Int`s naming a sort's rows (plans/perf/15): its permutation is the one `Arrays.sort` of boxed indices gives under the same comparator, ties included, for 0 to 100,000 elements around the insertion sort's cutoff, keys of 1 to 2^32 values, input in order, reversed and shuffled, keys ascending, descending and sawtooth; it sorts the prefix it is told and refuses more; a range sorted through a shared auxiliary array (`sortRange`, as a window sorts each partition) is ordered as a sort of it alone, the elements outside it untouched, and bad bounds or a short auxiliary array are refused; a comparator that ties everything leaves the input as it was |
| `core/metamorphic_test` | `Metamorphic`'s draw (plans/testing/21, W3): one value a seed and a size's name, within the size's range; the default about a quarter of the time and every bit length of the range about as often over 20,000 seeds, so a byte is drawn now and then; a range of one value that value; off, the default and nothing drawn |
| `core/settings_test` | `Settings` (plans/testing/18, decision 3): each of the thirteen settings is read from its `transformer.*` property, else its `TRANSFORMER_*` environment twin (the property's name upper-cased, dots as underscores), the property winning, a value trimmed and a blank one unset; each has its default (8192 rows, twice the processors, the parallelism, never, 1000000, false, `<java.io.tmpdir>/transformer-spill`, off, none); each value parses as its reader parsed it (a whole number that does not read is the default, a capacity below 1 too, at least one thread and one shard, a flag on at `true` or `1` in any case, a chaos seed that does not read fails naming the property); and README's "Settings" table has a row for each, in order, with its twin and its default, and none for an internal setting (`transformer.metamorphic`, `Settings.Internal`, read and parsed alike, plans/testing/21 decision 1); **the default pool and shards are twice the processors** (`theDefaultPoolAndShardsAreTwiceTheProcessors`: 2, 12 and 16 on one, six and eight cores, plans/testing/21 W4) |
| `core/execution_options_test` | `ExecutionOptions.Default` disables spill, `fromOutputOptions` parses `spill`/`spill_threshold_bytes`/`spill_max_runs`/`metrics` strictly, a boolean `true` or `false` in any case and a size or count a whole number of 1 or more, each other value an error naming the key where it fell back to a default (plans/robustness/27), while writer-config keys riding along are left to `OutputFilePath` |
| `core/spill_test` | `Spill.openOperatorDir` creates a per-operator subdir under the override root, `close()` wipes it (idempotent), `newSpillFile` after close throws, operator tags are sanitized, `estimateBytes` scales with row count and handles all-null columns, `effectiveThresholdBytes` honors override and derives a positive ≤1 GiB default, `positionalSchema` stores a NULL-typed column as an all-null BOOLEAN (parquet has no NULL type); each JVM spills in a `jvm-<pid>-…` directory of its own under the base, and the stale sweep deletes only a dead JVM's directories in the base — never a running JVM's, another name's, or anything beside the base (it deleted `transformer-jaffle-out` from the temp directory) |
| `core/scheduler_test` | Work-helping mechanism guard (plans/bugfixes/02a H4 promoted to CI by 02d) in its own `parallelism=2` JVM: a depth-5/fan-4 nested `Scheduler.submitAndAwaitAll` fan-out (1364 tasks, 1024 leaves) **completes** on the 2-thread pool because `ForkJoinTask.get()` work-helps, while the identical shape awaited through a non-helping `CountDownLatch.await()` **wedges** it (asserted as a timeout, then force-drained so the suite's shared pool stays live). Pins the tree-shaped helping mechanism nested materialization rests on, so a refactor that swaps `submitAndAwaitAll` off `.get()` (or onto `managedBlock` — the reverted 02b regression) fails here instead of wedging production. It is NOT a blanket liveness proof — helpJoin's non-descendant inlining deadlocks K>1 lazily-nested exchanges, which is why engine plans pre-materialize exchanges bottom-up before consumers run (see [gotchas.md](gotchas.md), plans/bugfixes/02e + 02f). `parallelismPinnedTo2ByJvmFlags` asserts the BUILD `jvm_flags` actually arrived. **A failed task reaches its waiter as the task's own exception** (`aFailedTaskRethrowsItsOwnException`: an `IllegalArgumentException`, an `ArithmeticException`, whose class has no constructor taking a cause, and a checked `IOException`, waited for from outside the pool and from a worker two fan-outs deep, the waiter's stack kept as a suppressed exception), where `ForkJoinTask.get` throws an `ExecutionException` around a copy whose message is the chain of class names; **a fatal error stays wrapped** in an `ExecutionException` whose cause it is, so a `NonFatal` catch still sees it (`aFatalErrorStaysWrapped`) |
| `core/parallel_drain_test`, `core/parallel_drain_serial_test` | `ParallelDrain` (plans/perf/14), each in a JVM of its own on a pool of two threads and of one (`parallelismIsPinnedByJvmFlags` checks the BUILD flags arrived), over synthetic partitions that record each pull, the thread that made it and any two pulls of one partition at once. **Order**: `inOrder` returns the very batches `batches` does, in order, for 0 to 100 partitions of 0, 1, chunk - 1, chunk, chunk + 1 and many batches, windows and chunks of 1, 2 and 8; a partition's fills move between the pool's threads without two of its pulls overlapping; `eachPartition` gives each partition's result in partition order and closes each partition it read. **Bounded**: a consumer that stops taking leaves at most readAhead + 1 chunks read and not taken and holds no pool thread (a task submitted then runs, on one thread too); `eachPartition` reads at most `inFlight` partitions at once. **Stops**: the stop ends the iterator with `QueryStoppedException`, and `eachPartition` at its next batch; after an early or a late close nothing is pulled (two samples 200 ms apart) and the pool goes quiet; nothing is read before the first `hasNext`. **Failures**: a partition failing at its third batch reaches the consumer as itself, the waiter's stack suppressed, and the other partitions, without end, stop; of two failures the lower-numbered is thrown though it failed second (forced by latches, the higher failing only once the lower is being read; on two threads only); a stop recorded below a failure never replaces it; an `Error` arrives wrapped in an `ExecutionException`; a failure of `eachPartition`'s function stops the rest. **Liveness**: partitions whose every pull fans out on the pool and waits drain with a window wider than the pool, from outside it and from a pool task; **a partition another partition's failure closes as its reader begins is never read under its close** (the close held open while the reader looks: it holds no batch; plans/testing/30's DAG campaign found the race, a writer reporting `CsvPartitionIterator exhausted` for an overflow) |
| `sql/exec/agg_state_serde_test` | Round-trip for every spillable `AggState` subtype (Count, CountIf, LongSum, DoubleSum, DecimalSum, Avg, DecimalAvg, MinMax over Long/String/Boolean/Binary/Decimal, Variance/Stddev, Covar, Corr), including null-only inputs, empty MinMax, and a partial → spill → restore → merge flow proving the spilled state combines correctly with subsequent in-memory partials. The Binary and Decimal cases ride the boxed slot and assert the true extremum on both sides of the round-trip (unsigned byte order, so `0x80` is the largest; decimals one apart past double's mantissa; the decimal spelled at its declared scale), which `Ops.cmp` got wrong before plan 02. A decimal `SUM` and `AVG` restore their running sum exactly, past double's mantissa, and finish at the result type's scale. CountDistinct is gated out via `isSpillable`; **an exact variance is the same whatever order its rows come** (`anExactVarianceIsTheSameWhateverOrderItsRowsCome`: VAR and STDDEV, sample and population, over INTs, BIGINTs at the edges of 64 bits whose squares and sums carry through every word, and DECIMALs, in six orders split into partial states at random cuts, half of them spilled and read back, merged in random order, each the double an exact computation written out in the test gives; dropping the sum's carry or reading a BIGINT through Welford fails it) |
| `sql/exec/sort_exec_spill_test` | Plan 09 Phase 3 parity: 5000 unique-keyed rows over 4 partitions produce identical sorted output with spill on (1-byte threshold) vs off; **ties come back row for row with and without spill** (`tiedKeysComeBackRowForRowWithAndWithoutSpill`: keys of ten values over 5,000 rows, a run a batch of 100, ASC and DESC, each key's rows in the order read, plans/perf/15); **a run counts what it holds** (`aRunCountsWhatItHolds`: a chunk's arrays, one string object counted once over a thousand rows and a thousand objects a thousand times, eight bytes a row, nothing when the sort cannot spill); 100k rows × 1-byte threshold remain strictly sorted; empty input → empty output; single-tiny-batch never spills mid-stream; `spill_max_runs` aborts a runaway partition with a clear error; a duplicate-named child schema (`[k, k]`) round-trips through spill and the emitted batches keep the logical names (positional spill names — plans/bugfixes/01); explicit NULL placement under spill: ASC NULLS LAST and DESC NULLS FIRST over 4000 rows with ~10% NULL keys and a unique tie-break, spilled output equal to the unspilled output row for row and every NULL at the named end. **A run longer than a batch reads back whole** (`aRunLongerThanABatchReadsBackWhole`: a threshold at what a run of every row counts makes one run of a batch and 100 rows, written a batch at a time, the last short); **the merge of spilled runs has nothing after its end or its close** (`theMergeHasNothingAfterItsEndOrItsClose`: `next` past the end, or after the reader closed it with rows left, is a `NoSuchElementException`). **A sort past the rows its names tell apart is refused** (`aSortPastTheRowsItsNamesTellApartIsRefused`: a run of chunks of two rows given a limit of five refuses its sixth, the limit at chunks of 1, 3 and 8,192 rows, a limit past the names refused, a chunk of 0 rows refused, plans/testing/21 W5); **a top-n over more partitions than its names tell apart is refused** (`aTopNOverMorePartitionsThanItsNamesTellApartIsRefused`: 131,073 partitions, before any is read). Three survivors of the 2026-11-02 mutation campaign (plans/testing/19) |
| `sql/exec/hash_aggregate_spill_test` | Plan 09 Phase 4 parity: LongHashMap path matches non-spill exactly across 20k random rows × 4 partitions including NULL-key buckets; codec multi-key path matches within floating-point tolerance on SUM/AVG; empty input matches; `spill_max_runs` trips on a runaway partition; CountDistinct silently disables spill rather than erroring; name-colliding GROUP BY keys (two keys aliased to the same name → `[k, k, _agg*]`) round-trip through spill (positional `_k*` key names — plans/bugfixes/01); `MIN`/`MAX` over a Boolean column under spill (the accumulator-slot bug); and five `NaN`/`-0.0` regressions pinning that `MIN`/`MAX` over a float column follows the total order whatever the row order (`updateAt`), the batch shape (`updateBatchAt`), the partition split (`merge`) or the spill flush order — all five fail against the raw-IEEE comparison they replaced. A whole-row multiset compare cannot be used for those: Scala's `==` on a boxed `NaN` is primitive `NaN == NaN`, so two identical NaN-carrying rows never match; they compare cells with `java.lang.Double.equals`, which is bit-exact; `SUM` / `AVG(DISTINCT v)` over four partitions whose value ranges overlap only partly, so losing a partial or double-counting an overlap both change the answer, with spill requested (it falls back to the heap path) and without; and three plan-02 regressions over `MIN`/`MAX` of a decimal column (values one apart past double's mantissa, one spelled at two scales) and a byte-array column (`0x80` among values a signed comparison would order differently) across row order (`updateAt` and `updateBatchAt`), partition split (`merge`) and spill, each asserting the true extremum, the decimal at its declared scale. The spill-and-metrics case also holds the fold to recording the runs it read back and their decode time (`spillRunsRead`, `serdeReadNanos`), which a mutant that skipped them survived (plans/testing/19) |
| `sql/exec/distinct_exec_spill_test` | Plan 09 Phase 5 parity: fixed-width and variable-width key schemas match across spill on/off, NULLs survive as a distinct bucket, empty input is empty, `spill_max_runs` aborts a runaway partition, a duplicate-named child schema (`[a, a]`) round-trips through spill with the logical names preserved on emit (positional spill names — plans/bugfixes/01) |
| `sql/exec/hash_join_spill_test` | Plan 09 Phase 6 parity for grace hash: inner / LEFT outer / RIGHT outer / FULL outer all multiset-equal under spill vs no-spill on the long-key fast path, codec multi-key path matches, NULL join keys never match (3VL) but still surface in outer-join unmatched emission, empty-left + empty-right edge cases for inner + LEFT outer; a join-derived (duplicate-named `[k, v, k, v]`) input on the probe side AND on the build side round-trips through grace-hash spill — the plans/bugfixes/01 repro that captured the original NPE; a `BINARY`-keyed inner join keeps every match under grace hash, where the bucket hash used the array's identity and split equal keys across buckets; **every bucket count answers as the join in memory** (`everyBucketCountAnswersAsTheJoinInMemory`: 1, 2, 3, 16 and 64 buckets, every kind, the metrics naming the count, a count of 0 refused; plans/testing/21) |
| `sql/exec/window_exec_spill_test` | Plan 09 Phase 7 parity for window bucketed spill: ROW_NUMBER over PARTITION BY + ORDER BY is 1..|partition| in each partition multiset, whole-partition SUM broadcasts the same value to every row in a partition, LAG-with-default agrees after sorting by ORDER BY within each partition, NULL partition keys group together as a single partition with correct aggregates, empty input emits empty output, empty PARTITION BY silently falls back to in-memory (canSpill gate); a duplicate-named child schema (`[k, k]`) round-trips through bucketed spill with the logical output names preserved on emit (positional spill names — plans/bugfixes/01). Also the **`RANK`/`DENSE_RANK` peer regressions** (heap and spill, plan 06): a partition whose ORDER BY key is `NaN` on every row is one peer group so every row ranks 1; a mixed partition ranks the tied `NaN` rows last and equally (and DESC first and equally); `-0.0` and `0.0` are peers and share a rank, as their GROUP BY group and `=` do (plans/robustness/21; followups/06 had ranked them 1 and 2). The NaN cases fail against the `Ops.eq` peer test that shipped before — the ranks must follow the same total order the sort did; NULL ORDER BY keys rank as one peer group where the placement puts them — default (first under ASC), ASC NULLS LAST, DESC NULLS FIRST — on the heap and spill paths; `BINARY` PARTITION BY keys stay one partition under bucketed spill (the bucket hash used the array's identity, so one partition's rows were windowed in pieces). **A ROWS frame that ends at UNBOUNDED PRECEDING is empty** (`aFrameEndingAtUnboundedPrecedingIsEmpty`, a plan built in code, since the binder refuses the frame: SUM NULL and COUNT 0 on every row; a survivor of the 2026-11-02 mutation campaign, plans/testing/19); **a window holds as many chunks as its row names tell apart** (`aWindowHoldsAsManyChunksAsItsNamesTellApart`: `WindowExec.maxChunks` at shifts 0, 1 and 13, `SortRun.shiftOf` and `maxRows` at batch capacities 1, 2, 3 and 8192, and a top-n's slot names, plans/testing/20); **every bucket count answers as the window in memory** (`everyBucketCountAnswersAsTheWindowInMemory`: 1, 2, 3, 16 and 64 buckets, plans/testing/21); **a spilled window that fails deletes its directory as the failure goes by** (`aSpilledWindowThatFailsDeletesItsDirectoryAsTheFailureGoesBy`: a LAG over a BIGINT that overflows, read by this file's drain, which closes nothing; before, the directory stayed and every later test's check reported it, plans/testing/26 finding 2) |
| `sql/exec/window_exec_batch1_test` | `WindowExecSpillTest` again at `transformer.batch_capacity=1`, read once a JVM (its `jvm_flags`), so every window chunk holds one row and a row's name is its chunk's number: every window failed so from b0f1742 to plans/testing/20 (`a window holds at most -2147483648 chunks of rows a partition`, the limit `1 << (31 - shift)` at a shift of 0), which only `--config=batch1` would have shown, and it ran at none of the commits between |
| `sql/exec/spill_stress_test` | Plan 09 Phase 8 above-heap behavior at smaller scale (~100k–200k rows per operator, 1-byte threshold). HashAggregate: closed-form per-group SUM matches across many spill rounds; row-count conservation holds; unique-keys path stresses the maximum-distinct case. Sort: 200k-row external merge produces strictly increasing output. Distinct: 200k unique rows survive intact through many spill rounds. HashJoin: cross-product of group-counts equals expected match count (65,217,392 joined rows through grace hash, read bucket by bucket as they are pulled, in the target's 512 MB heap, `-Xmx512m`, which holding them would run out). Window: ROW_NUMBER per partition is contiguous 1..count and totals to N |
| `core/hash_keys_test` | `KeyCodec.forColumns` selection (packed for fixed-width, object-array for variable-width, empty codec for zero keys, length-mismatch rejection), `EmptyKeyCodec` collapses every encode to the same sentinel, `BytesKey`/`ObjectArrayKey` structural equality + cached hashCode + `Array[Byte]` element handling + nulls, `PackedBytesCodec` round-trip across every supported primitive type + NULL bits + skip-if-any-null + boxed/scratch agreement (a row keyed as an operator keys it: a scratch key filled, then owned) + column-order distinguished, `ObjectArrayCodec` round-trip across String/Binary/Decimal + different-instance Strings hash identically + skip-if-any-null + column-order distinguished, both codecs work as `java.util.HashMap` keys; **LongHashMap: basic put/get, the NULL key by `putNull` and `getNull` apart from the key 0, insertion-order preserved across put+overwrite+null-insert, resize survives 200 entries (forces 4 doublings) with insertion order preserved, negative + Long.MaxValue + Long.MinValue keys, allocation-free `forEach` matches `iterator` results, `KeyCodec.isLongFittable` covers Int/Long/Bool/Date/Timestamp + rejects Float/Double/String/Binary/Decimal, `readAsLong` ↔ `writeLongTo` round-trip across every long-fittable type**; **decimal keys are values, not spellings (plan 02): every scale of one value — trailing zeros, exponents, `-0.000` — encodes to one key with one hash through `SingleObjectKeyCodec` and `ObjectArrayCodec`, by the boxed and scratch paths, decodes at the column's declared scale (an over-scale value without its trailing zeros), and distinct values stay apart**; from the 2026-11-02 mutation campaign (plans/testing/19): **a scratch key refuses a width other than its codec's** (`bytesKeyScratchRefusesAnotherWidth`), and **keys of other widths differ under one hash**, as every key hashes to 0 under `transformer.hash_zero` (`objectArrayKeysOfOtherWidthsDifferUnderOneHash`); **packed keys past eight columns keep each column's NULL** (`packedKeysPastEightColumnsKeepEachColumnsNull`: 7 to 17 INT columns, a NULL in each in turn, the second and third NULL bytes each column's bit, read back NULL and every key apart, plans/testing/21 W5) |
| `temporal/template_renderer_test` | Every templated variable + arithmetic edge cases; **an expression the grammar does not read is an error** (`anExpressionTheGrammarDoesNotReadIsAnError`: `{{ today - 1d }}`, `* 2`, `| ds`, `{{}}`, an unclosed `{{ today`, `{{ today 5 }}` and a sign without a number, each naming the expression and the grammar where it was left in the text or read as `+ 5`; an offset past a BIGINT or past what a date can be a clean error, where the first threw `NumberFormatException`; and nested JSON ending in `}}` still text, plans/robustness/28); **every variable shows its definition at every instant and offset** (`everyVariableShowsItsDefinitionAtEveryInstantAndOffset`: each of the renderer's variables, at README's reference, a leap day, a quarter's last day, the last second of a year with an ISO week 53, the Sunday that ends it and the epoch with milliseconds, and with offsets of 1, 13 and 400 either way, against a definition stated in the test; one instant, where the month, day, quarter, week and day of the year are all 1, let a swapped formatter pass); **a quarter's offset is checked as a month's is** (`aQuartersOffsetIsCheckedAsAMonthsIs`: `{{ current_quarter + 6148914691236517206 }}` wrapped round and rendered `1`, plans/testing/24 finding 5; fails at 8edf308 with the fix reverse-applied); **README's table is what the renderer gives** (`readmesTableOfVariablesIsWhatTheRendererGives`: each template's result at the table's reference time, each alias as the variable it names, each row's unit as what `+ 1` and `- 1` move the time by, and every variable the renderer reads listed) |
| `read/csv/csv_row_parser_test` | State-machine edge cases (quotes, CRLF, escapes, blanks), and plan 06's regressions, each commenting the old behaviour: a blank line is a row of one empty field that says it is blank (`blank`), where it was skipped and a one-column file lost every NULL row; an unquoted null string is NULL and a quoted field is text (`""` the empty string, `"NULL"` the word), where every empty field was NULL; a byte-order mark before the first row is not text; an unclosed quote fails naming the line it opens on, where it took the rest of the file into one field; bytes that are no text in the charset fail; each row knows the line it starts on (`line`), line breaks inside quotes and lone `\r`s counted; an escape of its own escapes itself. **A NUL is a character wherever the parser reads one** (`aNulIsACharacterWhereverItIs`): after an escape, after a closing quote, after a carriage return outside quotes and in them, and as a NUL quote doubled in a quoted field, each read with `>= 0` where a mutant's `> 0` took the NUL for the end of the input (survivors of the smoke mutation campaign, plans/testing/19); **before its first row a parser is on line 1 and has read no blank line** |
| `read/csv/csv_corpus_test` | **CSV inputs other programs wrote, each held to its line of a manifest.** `src/test/data/csv/` vendors DuckDB's `data/csv` inputs at `71f47d4` (MIT: all of `afl/`, 244 AFL crash inputs, and `fuzzing/`, 40, `unescaped_quotes/`, `headers/`, `null/`, and the small files of `comments/`, `error/` and `encodings/`), PapaParse's test cases at `1fcb83c` (MIT: 46 core parser, 55 parse and 24 writer cases whose options the reader or writer has, converted once from `tests/test-cases.js` by the `read_test_cases.py` and `write_cases.py` beside them; `left-out.json` lists the rest and why) and csv-spectrum's 12 pairs (BSD-2-Clause). `MANIFEST` gives each input one line: a DuckDB file `reads <rows> <expect>` (its CSV text frozen) or is `refused` cleanly, naming the file, with the message's text or a ledger rule's (`refused-csv-ragged`, `-unclosed-quote`, `-header-name`, `-charset`, `-compressed`); a case read with its options `agrees` with the other parser's rows, value for value, `differs by-design <id> <expect>` (`csv-empty-null`, `csv-blank-line`, `csv-text-after-quote`, `csv-line-ends`, `csv-inference`; it must still differ, and its text is frozen) or is refused by design; a writer case `writes agrees` (the engine's writer writes PapaParse's text). 481 inputs: 69 agree, 24 differ by design, 69 read, 257 refused (the AFL and fuzzing inputs, each clean), 38 refused by design, 24 writer cases agree; one case is held as finding C1 of [gotchas.md](gotchas.md#what-the-external-file-fixtures-held-out-2026-11-02-held-for-the-user). Each read ends within 60 s; green under every whole-suite configuration. `--test_env=CSV_CORPUS_REPORT=1 --test_filter=reportWhatTheEngineDoes` prints what the engine does with every input, from which a line is remade (the directory's README.md). ~0.6 s (plans/testing/13, W5) |
| `read/csv/csv_reader_test` | **An empty or gzip-compressed file is refused naming it** (`anEmptyOrCompressedFileIsRefusedNamingIt`: the empty file's message named its path unquoted, and a gzipped CSV was refused as text that is not UTF-8, or read as garbage under ISO-8859-1; plans/testing/13, finding 6). **Inference samples the glob's files in order** (`inferenceSamplesTheGlobsFilesInOrder`: a header-only first part file, as a sharded GROUP BY writes, no longer types every column STRING, a later file's values widen the type while the sample lasts, and a sample the first file fills reads nothing after it); **a later file is read by its header's names** (`aLaterFileIsReadByItsHeadersNames`: columns in another order and case read into their own, other names fail naming both headers, declared columns skip every header); Inference, null handling, explicit schema, glob, bare dir, batch splitting, and plan 06's regressions, each commenting the old answer: a one-column file keeps its NULL rows, declared or inferred, while a wider one still skips blank lines; `""` is the empty string in a STRING column and NULL in any other, and a custom null string is NULL only unquoted; a BINARY column reads back from Base64 (it threw `Cannot set BinaryVector from java.lang.String`), `""` the empty byte string; a row with an extra or a missing field fails naming the file, line and both counts (they were dropped or padded with NULL), a line of spaces included; a byte-order mark is not part of the first column's name; bytes that are no UTF-8 fail naming their line, 20000 lines in too, past the decoder's read-ahead, and read under ISO-8859-1; a value that does not read as its column's type fails naming the file, line, column and text (a bare `NumberFormatException` before), a later file's `yes` in an inferred BOOLEAN column included (read as false before), with where the inferred type came from; a declared DECIMAL reads at its scale (`1.5` as `1.50`, `1e5` exactly) or fails (`1.555`, too many digits, `1d`, `NaN`); inference joins only types that read each other's values (`1.5` with `true` is a STRING, where it was a BOOLEAN that read 1.5 as false; `1` with a date a STRING, where the read threw; a date beside a timestamp that day's midnight); only plain numbers infer as numbers (`1d`, `1f`, `0x1p3`, ` 1`, `1_000` and Arabic-Indic digits are STRING; `+5`, `-0`, `007`, `.5`, `5.`, `NaN` and the infinities are numbers); an integer past BIGINT infers an exact DECIMAL(38,0), and past 38 digits or beside a fraction a DOUBLE; and **a number the type cannot hold is no value of it** (`aNumberTheTypeCannotHoldIsNoValueOfIt`: `1e400`, `1e-400` and an integer of 400 digits infer as STRING, where they were a DOUBLE of an infinity or 0, and fail a declared DOUBLE or FLOAT column, `1e40` and `1e-50` a FLOAT one, by name; the largest DOUBLE, the smallest one and `0e400` still read, plans/robustness/24); and **a date or a timestamp past its range is no value of it** (`aDateOrTimestampPastItsRangeIsNoValueOfIt`: text to inference, a failure by name in a declared column, and the earliest microsecond, which failed, reads back, plans/robustness/25); **a header that repeats or leaves out a name fails** (`aHeaderThatRepeatsOrLeavesOutANameFails`: `a,a,,B,b` and names repeated in another case fail naming the file and the columns, where they loaded and a query then failed; a header beside declared columns names nothing and is not checked, plans/robustness/26); and **a DECIMAL field with a huge exponent fails at once** (`aDecimalFieldWithAHugeExponentFailsAtOnce`: `1e100000000` past the sample of a column of wide integers, and `1e-300000000` in a declared DECIMAL, each fail naming its line within 10 s, where each did not return, and a million zeros after the point read; plans/testing/24 finding 1); **a timestamp is read by the grammar a CAST reads** (`aTimestampIsReadByTheGrammarACastReads`: `T24:00:00Z`, lowercase `t` and `z`, a leap second, an offset with seconds and a space for the `T` are text to inference and a failure naming them in a declared column, each but the last two read as a timestamp before; a zone after a time with no seconds and an offset of hours alone, which a CSV column refused, are read; plans/testing/24, decision 5); **an escape past ASCII is never cut** (`anEscapePastAsciiIsNeverCut`: a UTF-8 file whose escape is U+00E9 (two bytes in UTF-8, neither the escape), read in ranges of 16 bytes, is one partition and reads its escaped quotes; with `CsvSplit.cuts`' `escape < 0x80` removed it is 40 and the property's text case at seed 41 fails, plans/testing/24 W8); **a read that fails names the file** (`aReadThatFailsNamesTheFile`: every operation of a 3,000-row file's inference and read fails in turn, `transformer.fault=io`, and each failed read says `cannot read <file>: input/output error`; the inference's read through its decoded text said `Input/output error` alone, plans/testing/26) |
| `read/csv/csv_reader_seeded_test` | `csv_reader_test`'s tests in a JVM given `-Dtransformer.metamorphic=33` (plans/testing/33, W5): the reader's sizes drawn, each checked against its range as it is first read (`Metamorphic.long`), which no other JVM of the default suite does; the campaign's survivor that topped the CSV buffer's range with `1 >> 20` fails it |
| `read/csv/csv_byte_parser_test` | `CsvByteParser`, which reads a UTF-8 file's bytes, against `CsvRowParser`, which reads decoded text, and `CsvSplit`'s ranges against the file read whole: the same rows, fields, NULLs, blank flags and line numbers, and the same failures (`theByteParserReadsWhatTheTextParserReads`, 18 texts with quoted delimiters and line breaks, doubled quotes, escapes, text after a closing quote, a quote in an unquoted field, blank lines, every line ending, a byte-order mark, characters past ASCII, under four option sets, each read with a buffer of 1, 2, 3, 7 and 64 bytes and the default, so every token straddles a refill, and each cut below scanned and read at sizes drawn from those and the same blocks: [Sizes drawn small](#sizes-drawn-small)); **every cut of a file reads its rows once, on their lines** (`everyCutOfAFileReadsItsRowsOnceOnTheirLines`: each of those texts cut every 1 to its length + 1 bytes; a split that scanned a byte-order mark as text read the quote after it as a character, found by `randomTextsReadAlikeWholeAndCut`'s 400 random texts and pinned); **long texts cut across the scan's blocks** (`longTextsCutAcrossTheScansBlocksReadAlike`: quoted fields of thousands of characters, chunks past the scan's first 4 KB block, where a scan that merged before finding a row once took the row its leader's later leader found, which `csv_fuzz_test` found at seed 35); **the header and the blank lines before it stay in the first range** (`theHeaderAndTheBlankLinesBeforeItStayInTheFirstRange`: one-column files whose header follows blank lines, read in ranges of every size; a later range read the blank lines and the header as rows, which `csv_fuzz_campaign` found at seeds 500106 and 520352); bytes that are no UTF-8 fail as the text parser fails, and a gzipped file is refused and never cut, and both are known whatever the parser's buffer (`aByteOrderMarkAndGzipAreKnownWhateverTheBuffer`: a buffer of one or two bytes read the mark as text, gotchas.md "Defects the small sizes found"); **a size below 1 is refused** (`aSizeBelowOneIsRefused`: a parser's buffer, a scan's block, a range, a batch or a sample, each refused as it is given, architecture §3k); **a row past the limit is refused alike by both parsers** (`aRowPastTheLimitIsRefusedAlikeByBothParsers`: each text and 150 drawn ones under three option sets read with every `maxRowChars` from 1 past its length, the byte parser at a drawn buffer and in drawn cuts against the text parser, the same rows or the same words, over a thousand refusals and a hundred in a quoted field; plans/testing/24, decision 6); **a quote left open is refused naming the line it opens on** (`aQuoteLeftOpenIsRefusedNamingTheLineItOpensOn`: at buffers of 1, 7 and the default, a long unquoted row naming its own line, a row of the limit's very characters read); **a field is UTF-8 exactly where the JDK's decoder says so** (`aFieldIsUtf8ExactlyWhereTheJdksDecoderSaysSo`: 600 fields of correct sequences of one to four bytes, overlong forms, a surrogate's encoding, past U+10FFFF, lone continuation bytes, cut sequences and bytes no UTF-8 holds, quoted and bare, read at buffers of 1, 2, 3, 5 bytes and the default, so a sequence is cut across every refill, each the decoder's text or refused); **every line of Kuhn's stress test is text exactly where the decoder says so** (`everyLineOfKuhnsStressTestIsTextExactlyWhereTheDecoderSaysSo`: `src/test/data/text/UTF-8-test.txt`, Markus Kuhn's decoder stress test, CC BY 4.0, 22,781 bytes, each line a quoted field at buffers of 1, 3 and the default) |
| `read/csv/path_glob_test` | **What a path names** (plans/testing/30, decision 1): a file or a directory whose name holds `[`, `]`, `{`, `}`, `*` or `?` is read as itself, by its whole path or by a path relative to a base; the base a path resolves under is never a pattern, so `star*dir/data/*.csv` reads none of `starXdir`'s files; whether a path is absolute is asked of its part before any pattern character; and **every path of a tree with no pattern character above it names what the rule before it named** (`OldRule`, copied from 42f9bef), but for the three that the decision changes: two patterns that also name an existing file, which read the file, and one that matched nothing |
| `write/csv/csv_writer_test` | Quoting, nulls, roundtrip with reader, abort cleanup, and plan 06's regressions, read back through `CsvOptions.forWrittenFile` the way a job re-reads a task's output: a string equal to the null string is quoted, so an empty string comes back apart from NULL, under a custom null string too; a one-column table keeps its NULL rows; a BINARY column round-trips through Base64; the escape is escaped (`a\b,c` lost its backslash, and a quoted value ending in the escape ran into the next field); any character can be the delimiter or the quote (past ASCII the writer threw `ArrayIndexOutOfBoundsException`); a character the charset cannot encode fails naming its row and column (it was written as `?`), and so does half of a surrogate pair; a value starting with a byte-order mark is quoted; no partitions write one header-only part file (none was written, so the directory could not be read back); **a partition that fails leaves no part file, staged or committed** (`aPartitionThatFailsLeavesNoPartFile`: each part was renamed the moment its partition ended, so `part-00000.csv` stayed beside the failure, plans/testing/06), and a write names the parts it committed, in partition order, with no staged file left; and separators that could not be read back are refused (a delimiter equal to the quote or escape, a null string holding the delimiter or starting with the quote, a `lineEnding` that is no line break); **reader and writer options are read strictly** (`csvOptionsAreReadStrictly`: a boolean is true or false in any case, where both took yes, no, 1 and 0, and an unknown charset is an error naming the option, plans/robustness/27) |
| `read/parquet/parquet_roundtrip_test` | All-primitive write+read, end-to-end DataJob with parquet I/O, **small files pack into one partition each at the default 256MB target**, **a multi-row-group file splits into multiple partitions when `targetBytesPerPartition` is small** (a partition a row group, each read on its own, last first, holding exactly its group's run of distinct values, plans/testing/25, W2: the same rows in every group let a partition reading the wrong group pass), **column projection still works for partitions that don't start at row group 0** (each partition's keys its groups' run of distinct keys, read last first); **a scan whose every row group is ruled out opens no file** (`aScanWhoseEveryRowGroupIsRuledOutOpensNoFile`, W2: the leak audit's register, on for this target, counts each file a scan opens; ruling out every group of a file of eight or more, a partition a group or one for all, opens none, and keeping one opens its partition's file once); **a ZSTD file reads alike whichever decoder each page takes** (`aZstdFileReadsAlikeWhicheverDecoderEachPageTakes`, W3: pages of a hundred rows in Java, by zstd-jni and in turn, page by page, through `ParquetReader.zstdDecoder`); a NULL-typed column is refused before any partition runs, naming the column and the CAST, for an empty result too; **a string column past what a dictionary holds reads every value back** (one row group of ~7 MB of distinct text with repeats and NULLs, past the 1 MB at which the writer gives up its dictionary for PLAIN pages); **a partition that fails leaves no part file** (`aPartitionThatFailsLeavesNoPartFile`, plans/testing/06), an empty partition writes no part and an all-empty result one header-only part, and the write names the parts it committed; **a sliced write is the same file on any number of threads** (`aSlicedWriteIsTheSameFileOnAnyNumberOfThreads`: 20,000 rows in row groups of 8 KB, encoded as each batch comes, a slice at a time on the pool, three at a time and as many as the heap allows, are the same bytes and read back in order), and **a sliced write that fails leaves no file** (a value its DECIMAL cannot hold, in a slice while others encode, and an input that throws partway, each failing with its own error); **`binaryAsString` is a parquet input's option** (`binaryAsStringIsAParquetInputsOption`: a job reads the input's `BINARY` column as text under it, a value other than true or false is refused, and a CSV input refuses the option, plans/testing/13, decision 3); **a page decodes to the same bytes whichever decoder reads it** (`aPageDecodesToTheSameBytesWhicheverDecoderReadsIt`: ZSTD frames zstd-jni made at three levels through aircompressor and through zstd-jni, SNAPPY blocks snappy-java made through aircompressor, empty to 300 KB, random and repetitive; a header size the page does not decompress to fails naming its codec), and **our SNAPPY pages read as parquet-mr reads them** (`ourSnappyPagesReadAsParquetMrReadsThem`: 30,000 rows of repeating and unique text, numbers and NULLs over several row groups, written by the writer's Java SNAPPY and read back through snappy-java); **a string is written as its UTF-8, each content once in the dictionary** (`aStringIsWrittenAsItsUtf8EachContentOnceInTheDictionary`: equal text in a fresh instance a row, past ASCII and U+FFFF, an unpaired surrogate as `?`, an empty string and NULLs read back as written, every page dictionary-encoded, the dictionary page holding each content once, as parquet-mr reads it); **our column encoder writes what parquet-mr's writer writes** (`ourEncoderWritesWhatParquetMrsWriterWrites`: 30,000 rows of every type, NULLs at several rates and an all-NULL column, floats with NaN, -0.0 and the infinities, written into one row group by `ColumnEncoder` and by parquet-mr's record writer, read back alike by parquet-mr, each column chunk with the same statistics, value count, encodings and dictionary page, but the FLOAT column's bounds, which hold NaN: parquet-mr's writer makes NaN its maximum and ours leaves it out (plans/testing/25, decision 2 (a)), so its bounds are the infinities it holds; a repeating column has a dictionary, a unique one none, and long strings repeated twice fall back to plain partway; skipping the statistics of dictionary values or keeping a dictionary the first page does not pay for fails it; each column also read back by our reader as written); **and at page sizes a test's rows cross** (`ourEncoderWritesWhatParquetMrsWriterWritesAtSmallPageSizes`, plans/testing/21: 3,000 rows at pages of 300 bytes, of 7 rows, of 100 rows with a dictionary of 512 bytes, and of 100 bytes, 3 rows and a 100-byte dictionary, both writers at the same sizes, read back alike and with the same statistics and value counts, where a page ends not compared; the guard requires a column cut into pages by bytes and one by rows, and a number column giving up its dictionary after its first pages used it, which at the default sizes needs 131,073 distinct values); **a page size below 1 is refused**; **slices in flight are a core each within a quarter of the heap** (`slicesInFlightAreACoreEachWithinAQuarterOfTheHeap`, W4: at 16 GiB 8 and 15 on 8 and 16 cores, at 2 GiB 1, at 1 GiB none); **a REQUIRED column has no levels and refuses a NULL** (`aRequiredColumnHasNoLevelsAndRefusesANull`: a column that is not nullable is written REQUIRED, reads back through parquet-mr and our reader, and a NULL in it fails the write naming the column, leaving no file); four regressions `fuzz/parquet_writer_fuzz_test` found (plans/testing/25): **a page of any size from a byte is written** (`aPageOfFewerBytesThanAHybridEncodersFirstSlabIsWritten`: pages of 1 to 1,000 bytes of a nullable column and a dictionary, where one under 64 bytes failed in parquet-mr's hybrid encoder), **the same rows are the same bytes in every JVM** (`theSameRowsAreTheSameBytesInEveryJvm`: each chunk's encodings listed in the format's order, and three other JVMs, `WriteEveryEncoding`, writing the same files byte for byte, one under each codec the writer offers (W4), where a `HashSet`'s order had them differ), **a footer is written back in order or not** (`theFooterIsWrittenBackInOrderOrNot`, plans/testing/26: a write of no row group, whose footer lists no encodings, and one of rows each end with the footer's write and the commit, so a write makes the same file operations in every JVM; it was written back only out of order, and a child JVM made 41 writes fewer in the Nth-operation loop's job), **a partition whose batches hold no rows writes no part** (`aPartitionWhoseBatchesHoldNoRowsWritesNoPart`), and **a float's NaN is left out of its bounds** (`aFloatsNaNIsLeftOutOfItsBounds`: a FLOAT and a DOUBLE chunk holding NaN bounded by their numbers in the footer and the column index, decision 2 (a), and pages of two rows, one of them NaN and NULL, leaving the chunk no statistics and no column index); **a write that fails names the staged file** (`aWriteThatFailsNamesTheStagedFile`: every write of 2,000 rows of three columns in row groups of 1 KB fails in turn, `transformer.fault=io`, each saying `cannot write <staged file>: no space left on device` where parquet-mr's own words were `can not write ColumnIndex(...)` or `PageHeader(...)`, and no file is left, plans/testing/26) |
| `read/parquet/parquet_filter_translator_test` | **A float column pushes `<`, `<=` and `=` only, never against a zero or NaN literal** (`aFloatComparisonPushesOnlyWhereNoBoundCanLeaveOutARowItHoldsFor`, the swapped forms too: a file's statistics may leave NaN out of a column's bounds, which the engine orders above every number, so `>`, `>=` and `<>`, judged by the maximum, are not pushed, decision 1 of plans/testing/22; and they order -0.0 below the 0.0 the engine calls equal, plans/robustness/21); Translator-level shape coverage for every pushable form, plus temporal literals (a `LocalDate` pushes as the same epoch-day predicate an INT literal makes, with its own brute-force gate over three month-disjoint files; and a comparison on a timestamp column is never pushed, compared or in an IN list, whether the literal is an `Instant` or a count, since its statistics are in the unit its file stores): `IS NULL` / `IS NOT NULL` across all supported primitive types, `IS NULL` on a decimal column and on a computed expression are correctly residual, `IN` over int and string literal lists, `NOT IN`, `IN` with a NULL literal or non-literal item or empty list correctly bails (3VL), `BETWEEN`-shaped AND of `>=` / `<=` translates, mixed AND-chain of comparators + IS NOT NULL + IN. Plus an end-to-end correctness gate against a 3-row-group fixture (one no-null group, one all-null group, one mixed) that runs each new shape both with and without pushdown and asserts identical row sets, the pushed reader's raw row count is strictly less than the unfiltered scan (so we know stats-level skipping actually fired), and an IN over values outside every row group's range drops all groups (0 rows surface); a range on a string column translates only against a literal below the surrogates, where UTF-8 and UTF-16 order every string alike, while equality, `<>` and IN translate on any literal (`translatesAStringRangeOnlyWhereBothOrdersAgree`); **a constant the binder made is pushed as its value** (`aConstantTheBinderMadeIsPushedAsItsValue`: a CAST of a literal to the column's type, a negation, a string CAST to an INT, IN items cast; a negation of the least INT and a constant of another type than the column's are not, plans/testing/22, finding 4); **a column the binder widened exactly is pushed in its own type** (`aColumnTheBinderWidenedExactlyIsPushedInItsOwnType`: an INT read as a BIGINT or a DOUBLE against whole and fractional bounds, negative ones and the ends of its range, a FLOAT read as a DOUBLE against the least float above and the greatest below, the swapped form and NOT; not a bound an INT cannot hold, a fraction for `=` and `<>`, NaN or an infinity against an INT, a FLOAT's `>`, a BIGINT read as a DOUBLE or an INT as a FLOAT); **a `NOT` is taken inward to what it negates** (`aNotIsTakenInwardToWhatItNegates`: each comparison's inverse, swapped forms, `NOT NOT`, IS NULL, IN and NOT IN as `<>`s, De Morgan with the untranslatable side kept out of a conjunction and failing a disjunction, `NOT (s NOT LIKE p)` as the `LIKE`, the float rule after the negation, and no `not(` in any translated predicate, which parquet-mr's statistics filter throws on; `NOT` of a `LIKE` pushes nothing, plans/testing/22, finding 3); U+D7FF is the last character a range's literal may hold and U+D800 the first it may not (`aStringRangeStopsPushingAtTheFirstSurrogate`, a survivor of the 2026-11-02 mutation campaign, plans/testing/19) |
| `read/parquet/parquet_pushdown_shapes_test` | **Each shape README's Parquet section lists as pushed skips what its statistics rule out, through SQL** (plans/testing/22, W4): 49 WHERE clauses over a parquet-mr file of three row groups (1 to 4, 5 to 8, NULLs) and a column of each type the scan pushes on, each bound from its text as a user's query is, the row groups it skips counted by the scan's metrics and its rows held to the same rows in memory; the table it prints is the before and after of a translator change, run over an earlier commit's main code (it uses no newer API): over 3d8b65d a cast literal, a negative one, a widened column and every `NOT` skipped nothing, and a float column's `>` skipped what decision 1 gives up. About 1 s |
| `read/parquet/parquet_testing_test` | **Parquet files other programs wrote, each held to its line of a manifest** (355 files since plans/testing/23: 133 below, and 222 fuzzers' finds, arrow-testing's `data/parquet/fuzzing` and `encoding-fuzzing` at `5a26d35` (Apache-2.0) and DuckDB's `broken`, `corrupt`, `afl`, `oob_gzip` and `invalid_decimal` at `8d84c77` (MIT), 4.1 MB, each `reads <rows>` (18, `COUNT(*)` as many, values held to no other reader) or refused in the reader's words (204, 40 of them by a ledger rule), within the mutation property's bounds, 15 s and 128 MB allocated on every thread; one, `crafted_rowgroup_huge_columns.parquet`, ran the heap out before W1). `src/test/data/parquet-testing/` vendors 107 files of [apache/parquet-testing](https://github.com/apache/parquet-testing) at `eedfad3` (Apache-2.0; parquet-cpp, Arrow, parquet-mr, parquet-rs, Impala and Spark wrote them; `bad_data/` once crashed a reader) and 26 more pyarrow 26 wrote for the README's type table row by row (`pyarrow/`, made by its `make_files.py`: every codec, pages v1 and v2, dictionary or none, the delta and byte-stream-split encodings, every integer width, NaN, infinities, -0.0 and subnormals, decimals as `INT32`, `INT64` and `FIXED_LEN_BYTE_ARRAY`, timestamps in every unit marked UTC and local and as `INT96`, text past the BMP, NULLs at pages' edges, no rows), and its `MANIFEST` gives each one line: `reads <rows> <expect file>` (84: `SELECT *` reads that many rows, `COUNT(*)` counts as many, and the engine's CSV text is the expect file's, under `expect/`, gzipped past 8 KB, or its values those of upstream's four `*_expect.csv`, whose headers are not compared), `refused by-design <id>` (28: refused under a ledger rule of `docs/gotchas.md`, `refused-parquet-nested`, `-type`, `-annotation`, `-checksum`, `-codec` or `-timestamp-range`, the message holding the rule's refusal text) or `refused <text>` (21: encrypted, a corrupt footer or page, a column chunk the schema lacks, the ALP encoding, and two "held" files pyarrow reads, findings P1 and P2 of [gotchas.md](gotchas.md#what-the-external-file-fixtures-held-out-2026-11-02-held-for-the-user)). Every refusal must be the reader's own (`fuzz/oracle/ParquetRefusal`): an `IllegalArgumentException`, or an `ArithmeticException` for a value past the engine's range, naming the file first, with none of `org.apache`, `java.`, `Exception`, `Cannot invoke`, `Struct:`, a bare `null` or the clean-rejection rule's internal markers outside the names it quotes. A file that reads where its line says refused fails, so a held refusal cannot outlive its fix; every file under the directory needs exactly one line. Each file is read within 60 s, at the run's batch capacity, so `--config=batch1` reads each a row at a time. How the lines were made, and remade, is the directory's README.md: the engine's reading compared with pyarrow 26's value by value, outside the repo, before an expect file is written. **A pushed predicate answers as each file's rows do** (`aPushedPredicateAnswersAsEachFilesRowsDo`, plans/testing/22, W3: over every file that reads, up to twelve predicates `fuzz/PushdownSql` draws from its columns' values and its footer's bounds as parquet-mr reads them, each with its mirror, run over the file's parquet view, a partition a row group, against its rows held in memory, `oracle/PushdownDifferential`; 727 queries, 501 pushed, 121 skipping row groups, none refused, about 4 s; before plans/testing/22 no predicate was pushed into one of these files). **The malformed dictionary file's column alone is refused, not misread** (`theMalformedDictionaryFilesColumnAloneIsRefusedNotMisread`, plans/testing/23, W6: `SELECT name FROM t` over `nation.dict-malformed.parquet` read rows 8 to 24 as `ALGERIA`, P1, and is refused; its key columns read as pyarrow reads them). **A pushed comparison keeps the NaN pyarrow's bounds leave out** (`aPushedComparisonKeepsTheNaNPyarrowsBoundsLeaveOut`: `floats.parquet`'s float columns have a maximum of Infinity beside a NaN, so a pushed `"double" > 'Infinity'` skipped the only row group and returned nothing, plans/testing/22, finding 1). ~1.5 s (plans/testing/13, W3) |
| `read/parquet/parquet_external_format_test` | Our reader against files **parquet-mr wrote**, never our own writer: a writer and reader that share an assumption agree with each other however wrong it is, so `parquet_roundtrip_test` cannot see a misread of the format. The fixtures come from `read/parquet:external_parquet` (`ExternalParquet`), a testonly library that writes any `MessageType` (given in the footer's own text form, `message m { optional int96 ts; }`) with parquet-mr's example writer and reads files back with parquet-mr's reader, rendering each value with parquet-mr's own stringifier for its declared type; expected values are written by hand or computed with `java.time`. Covers: a `TIMESTAMP` in each unit (`MILLIS` used to read 1000x too small, `NANOS` 1000x too large) and as `INT96`, all four encodings of one instant in one file reading alike, `NANOS` truncated to the microsecond the way a nine-digit `TIMESTAMP` literal is (the earlier one before 1970, and the same as `INT96`), a `MILLIS` value, and an `INT96` day, past the microsecond range failing the read by name (the `INT96` one wrapped round to another instant, plans/robustness/25), a local (`isAdjustedToUTC = false`) timestamp keeping its wall clock, a glob mixing units, and a filter through the planner over every unit; an `INT96` timestamp read whole and through a projected scan (projection used to decode it as `INT64`), a projected `FIXED_LEN_BYTE_ARRAY` column (used to throw), a glob whose files order two same-typed columns differently (used to swap their values silently) and allow NULLs the first file does not, a glob file that lacks a column or stores it as another type (fails when the view opens, naming the file and column); and `DECIMAL` in all four layouts (`INT32`, `INT64`, `FIXED_LEN_BYTE_ARRAY`, `BINARY`, each with negatives, zero and NULL, compared with `BigDecimal.equals` so the scale counts too, sign extension spelled out byte by byte, an empty `BINARY` failing the read), a projected decimal column, our writer's layout per precision as parquet-mr reads the footer, our writer round-tripping every layout as parquet-mr's own stringifier reads it, a value written at the declared scale when exact and refused when it would round or overflow the precision, and one cycle of parquet-mr write, our read, our write, parquet-mr read; and every other annotation as decided: an unsigned `INT32` widening to `BIGINT` and an unsigned `INT64` to `DECIMAL(20,0)` (their upper halves used to read negative), narrow signed and unsigned integers as `INT`, `JSON` and `ENUM` as `STRING`, `BSON` and `UUID` as `BINARY`, `FLOAT16` widening to `FLOAT` exactly (subnormal, `-0.0`, infinity and NaN included), `TIME`, `INTERVAL` and `REPEATED` columns failing by name, and no comparison pushed to the statistics of a column whose stored bits are not its engine values (an unsigned `INT32`, a `FLOAT16`) while `IS NULL` still is. The helper is testonly and public, exports parquet-mr's `MessageType` (and the `WriterVersion` and `CompressionCodecName` a `Layout` names), and carries its own Hadoop runtime jars, so any test package can write fixtures with it; `writeRowGroups` cuts row groups exactly (each written alone, then joined by parquet-mr's `appendFile`) and lays each out its own way (`Layout`: dictionary or plain, a dictionary page small enough to overflow, page size and row limit, data pages v1 or v2, byte-stream-split floats, any codec), and `rowGroupSizes` reads them back; `rewriteFooter` edits a file's footer through the format's own Thrift record, as a writer that got a field wrong wrote it. **A row group is read whatever bytes its footer gives it** (`aRowGroupIsReadWhateverBytesItsFooterGivesIt`: groups whose `total_byte_size` is 0, alone, first, last and after a full partition, each read once and in order, and `COUNT(*)` counting them, where a file of one such group, parquet-testing's `nation.dict-malformed.parquet`, read as empty; `everyRowGroupPacksIntoExactlyOnePartition` packs groups of no bytes, a negative count and more than the target, each into one partition, plans/testing/13). **A refusal of a parquet file is the reader's, naming the file** (`refusalOf`: an `IllegalArgumentException` whose message starts `Parquet file '<path>'` and holds no `org.apache`, `java.`, `Exception`, `Cannot invoke`, `Struct:` or bare `null`): a footer that is not parquet's Thrift, a file that is not parquet, an encrypted footer, a logical type newer than parquet-mr (`GEOMETRY`, `GEOGRAPHY` and an id of 2000, written into the footer's bytes with `rewriteFooterBytes`, named with the column), an annotation the format does not allow on its type (`UUID` on an `INT32`), a codec the classpath lacks (`BROTLI`, `LZO`, refused as the view opens; `aHadoopLz4FileReads`: Hadoop's `LZ4`, pages v1 and v2, with and without a dictionary, which failed with `NoClassDefFoundError` before lz4-java was a runtime dependency, decision 4), a page header that does not decode (named with its column and row group), a row group its footer places elsewhere read once (`aRowGroupItsFooterPlacesElsewhereIsReadOnce`: every chunk's dictionary page offset rewritten to 0, which parquet-mr's range filter takes as each group's start, so a partition's reader would hold the wrong groups; every row read once, in order, a group a partition or all in one; trusting the filtered reader loses rows 100 to 599), a page that does not match its CRC (`aPageThatDoesNotMatchItsChecksumFailsTheRead`: a byte of a data page and of a dictionary page changed after parquet-mr wrote them, which read as another value, decision 2), a value `binaryAsString` reads that is not UTF-8 (`binaryAsStringReadsUnannotatedBinaryAsText`: an unannotated `BINARY` reads as a `STRING` under the option, which string functions take and no pushed comparison judges, `BSON`, fixed-length and annotated columns keeping their types, decision 3), and `TIME`, `INTERVAL`, repeated and nested columns (a nested one named by what its group is, no longer its whole schema text), each of which was parquet-mr's text or an `UnsupportedOperationException` naming no file (plans/testing/13, W2). **A LIKE prefix skips the row groups it cannot match** (`aLikePrefixSkipsTheRowGroupsItCannotMatch`: one group a range of strings, ASCII, two-byte characters whose last byte the successor bound raises, characters past the BMP, prefixes ending in each and with an escaped `%` and `_`, every match kept and the other groups skipped, counted through the metrics recorder; a leading wildcard, NOT LIKE and ILIKE push nothing; keeping the escape in the prefix fails it). **Every layout reads every value at every batch size** (`everyLayoutReadsEveryValueAtEveryBatchSize`: every flat physical type, a quarter of each optional column NULL and half its values from a dictionary's few, written in eight layouts (dictionary, a dictionary that overflows to plain pages part way, pages of 37 or 101 rows, the latter SNAPPY, pages v2 with and without a dictionary, byte-stream-split floats, ZSTD pages of 300 rows) and read at batches of 1 to 4096 rows, against the values written: the reader decodes pages in bulk, a batch spanning pages and a page spanning batches, and a NULL spread wrong or a bit-packed run unpacked wrong fails it). **A `NOT` prunes as what it negates does, in either order** (`aNotPrunesAsWhatItNegatesDoesInEitherOrder`: through SQL, `NOT (x < 5)`, both orders of `NOT (x < 5) AND x >= 5`, `NOT (x < 5 OR x > 8)`, `NOT (x IN (...))`, `NOT (NOT ...)` each skip the group they rule out, counted by the scan's metrics, and `NOT` of a `LIKE` skips none; with the translator of a5a0859 a `NOT` skipped nothing, finding 3). **A row group its statistics cannot judge fails under verify and is counted otherwise** (`aRowGroupItsStatisticsCannotJudgeFailsUnderVerifyAndIsCountedOtherwise`: a `not` handed to the iterator, which parquet-mr's statistics filter throws on, fails the read naming the file and row group under `transformer.verify`, and is read and counted in `pruningFailures` without it; decision 3). **A pushed float comparison keeps the NaN a file's bounds leave out** (`aPushedFloatComparisonKeepsTheNaNAFilesBoundsLeaveOut`: a FLOAT and a DOUBLE column of groups 1.0, NaN, 4.0 / 4.0, NaN / 10.0, 20.0, under parquet-mr's statistics, which keep NaN as the maximum, and Arrow's, which leave it out (`ExternalParquet.rewriteStatistics` with `arrowFloatStatistics`): `x >= 4.5`, `x > 4.0`, `x > 'Infinity'` and `x <> 4.0` keep every NaN, and `<` and `=` still skip the groups they rule out, plans/testing/22, finding 1). **A predicate on a column of any name answers as its rows do** (`aPredicateOnAColumnOfAnyNameAnswersAsItsRowsDo`: eighteen pushed shapes, comparisons, the swapped form, IN, NOT IN, BETWEEN, IS NULL, LIKE, NOT, AND and OR, on columns named `a.b`, `a b`, `"q"`, `été` and `MiXed`, spelled `mixed`, over a file the engine wrote and one parquet-mr wrote, against the same rows held in memory, through SQL, with the row groups each skips counted by the scan's metrics: none for the dotted name, which reached parquet-mr as the path of a nested column and lost every row, plans/testing/22, finding 2; `aPredicateOnANameEndingInADotIsNotJudgedByAnotherColumn`: `n.` split to `n`, whose statistics judged it). Two pushdown regressions `fuzz/parquet_fuzz_test` found: a string range is judged in the engine's order (`aStringRangeIsJudgedInTheEnginesOrderNotTheFilesOrder`: statistics order strings by UTF-8 bytes and the engine by UTF-16 code unit, so `s < '\uFFFD'` skipped a group holding an emoji the engine orders below it), and an unsigned 8- or 16-bit integer is compared signed (`anUnsignedNarrowIntegerIsComparedSigned`: its file orders it unsigned, so `u8 > '-1'` skipped every group) |
| `read/parquet/parquet_malformed_test` | **A size a parquet file gives is checked against the bytes that can hold it before anything is allocated for it** (plans/testing/23, W1). Each test hands the reader a file that lies about one size where a size was trusted, written by parquet-mr and edited with `ExternalParquet.rewritePages` (a page's header, as its Thrift's bytes, and its bytes, every footer offset past it moved with it) or `rewriteFooter`, and holds the read to the reader's refusal naming the file, the column and the row group, with under 16 MB allocated on every thread (`ThreadMXBean.getThreadAllocatedBytes`); each lie claims hundreds of megabytes: the audit's mutant (`pyarrow/nulls_at_page_edges.parquet`, bytes 6381 to 6384 set to `ff ff ff 7f`, a chunk of 17 GB, which ran a 1 GB heap out), a column chunk past the file's end or of a negative size or start (refused as the view opens), a page past its chunk (the last chunk's to the file's end, parquet-mr's `WorkaroundChunk`; another's to its chunk's end), a page's size uncompressed past what its codec makes of its bytes (`SNAPPY`, `ZSTD`, `GZIP`, `LZ4`, `LZ4_RAW`), past the input's `maxPageBytes` (refused naming the option, read when it is raised) and past the default 1 GiB, a dictionary of more values than its bytes, a `DELTA_BINARY_PACKED` stream of more values than its page, a `DELTA_BYTE_ARRAY` prefix past the value before it, Hadoop's `LZ4` frame giving a chunk past its page, a footer list longer than the footer, and a page header's byte string longer than its page; each allocated 90 MB to 950 MB at e417f92, or ran out of heap, or read. A row group whose footer gives it -1 rows is refused as the view opens (`aRowGroupOfNegativeRowsIsRefusedAsTheViewOpens`: it read as none, and its partition left the file open, which `--config=leaks` found through the mutation property). And a read that runs out of heap, a page of 80 MB read in a child JVM of 64 MB, is refused naming the file, the column and the row group (`reading it needs more memory than the heap has`), where the JVM's error went out naming none. ~3 s |
| `read/parquet/page_decoder_test` | **The page decoder against parquet-mr's, a page at a time, in memory** (plans/testing/23, W2): `ColumnChunkReader` decodes definition levels, dictionary indices, PLAIN values and RLE booleans itself, and no test had named it; whole files never held a run of 3- or 4-byte values, a bit-packed group its page cuts short, a zero-length run or `BIT_PACKED` levels. Pages parquet-mr's own value writers encode, of every physical type (`BOOLEAN`, `INT32`, `INT64`, `INT96`, `FLOAT`, `DOUBLE`, `BINARY`, `FIXED_LEN_BYTE_ARRAY`) in every encoding the decoder reads (`PLAIN`, `RLE_DICTIONARY` with a `PLAIN` or `PLAIN_DICTIONARY` dictionary page, `RLE` booleans, the three delta encodings, `BYTE_STREAM_SPLIT`), optional and required, as data pages v1 and v2, cut into one to four pages, NULLs scattered, in runs, all and none, the hybrid streams shaped on purpose (RLE runs, bit-packed runs, both in turn, an RLE run that ends the page, a last bit-packed group cut short, zero-length runs first), are read by the decoder at batches of 1, 7, 64 and 4,096 rows and by parquet-mr's `ColumnReaderImpl`, which must agree value for value and NULL for NULL (624 chunks); dictionary indices at every bit width from 0 to 32, wider than they need; `BIT_PACKED` definition levels, which parquet-mr 1.14 no longer writes, hand-built with its old big-endian packer. parquet-mr's hybrid decoder reads a zero-length RLE run's value as every value after it (its count goes below zero), so a page that starts with zero-length runs is held to the same page without them. Then each of the decoder's checks (20 of them: a chunk that ends early, levels or booleans longer than their page, a length the page ends inside, an RLE run's header or value past its data, PLAIN values and booleans past it, a byte array past it, a dictionary-encoded page with no dictionary, indices of 33 bits, a dictionary of a negative count or more values than its bytes, encoded `RLE` or of `BOOLEAN`s, a delta stream's header, a delta prefix past the value before it, a `FLOAT16` of 3 bytes) fires on a page made by hand to make it, its refusal in the reader's words (`a page does not decode: <what>`, none of the library's); `RleHybrid.reset`'s width is unreachable from a page, checked before it is reached. Sabotaging an RLE run's value to two bytes fails both differentials. **A bit-packed run past its page reads only the values it holds** (`aBitPackedRunPastItsPageReadsOnlyTheValuesItHolds`, W6: four groups of 5-bit indices of which the page holds the first group's bytes read their first 8 values and fail at the ninth, where the bits past the page read as zeros). ~1.5 s |
| `read/parquet/parquet_footer_test` | **The footer's compact-Thrift walker** (`CompactThrift`, plans/testing/23, W5), which the reader runs over every footer before parquet-mr's Thrift reads it, and whose guards no test had made fire (finding 4). Every compact type (booleans in a field's header and in a list, a byte, i16, i32, i64 at `Long.MinValue`, a double, a byte string, a list, a set of booleans, a map of i32 keys to byte strings, a nested struct, a field written long, a list of twenty) read by `struct` as its value and walked by `check` to the same end, and by `structAt` from bytes where a read put them, a byte string skipped; each guard made to fire by changing a footer parquet-mr wrote (the bytes ending inside a value, a varint of eleven bytes, a count past the bytes left of a byte string, a list and a map, structs nested 70 deep, a double past the bytes left, a value of type 13), in `struct` and `check` alike, the reader refusing each such file as one whose footer is not valid parquet metadata with the guard kept on the refusal; a footer holding a Thrift map (field 30, which no parquet footer holds and a newer writer could add) walked, read as its pairs, and the file reading as before, parquet-mr skipping the field; and `struct` and `check` refusing exactly the same of 3,000 footers with one to four bytes changed or cut. Writing the walk's byte-string skip as `pos += count(varint())`, which adds the length to where the length began, fails three of the four. ~0.6 s |
| `sql/exec/hash_zero_test` | Every key hash 0 (`-Dtransformer.hash_zero=true`, `KeyHash`) and every breaker sharded four ways, in every run: GROUP BY over one INT, one BIGINT, a string and a number, a DECIMAL, a BINARY, and two fixed-width keys packed into one byte array; `SELECT DISTINCT`, `COUNT(DISTINCT)` and `UNION`; inner and LEFT joins, one on two packed keys; a window partitioned by a string; each with and without spill at a one-byte threshold, and each held to an answer computed in Scala. A `BytesKey` that took equal hashes for equal keys fails three of its tests |
| `sql/exec/scramble_test` | `--config=scramble`'s copy and walk, under `-Dtransformer.scramble=true` with every breaker sharded (plans/testing/27, W1): a copy holds its batch's rows, each NULL still NULL, an edge value under each NULL bit and in the slots past the rows, a capacity of the rows and three, and with stale bits every slot past the rows NULL, the batch it copies left as it was; queries that build every operator class the planner has answer as the engine does unscrambled, and every operator class and the query's consumer read scrambled batches (`Scramble.readers`) |
| `sql/exec/verify_test` | `--config=verify`'s checks, under `-Dtransformer.verify=true` with every breaker sharded: each invariant fails a hand-built batch with its message (a DECIMAL past its precision or its scale, one at a smaller scale allowed, a vector of another type or a DECIMAL of another scale, a batch of another width or with more rows than a vector holds, half a surrogate pair high or low, a batch naming another column); queries build every operator class the exec jar holds (found by reflection), each wrapped in a `VerifiedPlan` and answering, so the walk has a branch for each; the walk refuses an operator it has no branch for; a DECIMAL(4,1) holding 12.34 in a view built in Scala fails at the scan, named by its line of the plan with the plan shown |
| `sql/exec/closing_test` | The close protocol (plans/testing/17, decision 4), under the leak audit in every run: a LIMIT over a parquet file of 50 batches, over a glob of three CSV files and over a sort spilled to runs (a LIMIT past `TopNExec.MaxRows`, so the planner sorts) closes what it stops reading; a GROUP BY over a scan that fails, a top-n whose key overflows part way through a partition and a sorted scan that is stopped close every input, and the breaker its spill directory; a query that fails or is stopped as it is read, or is read in part, releases everything on `ExecutedQuery.close()`, and a second close does nothing. Each runs twice, the second held to the JVM's count of open file descriptors and to leaving no spill directory (the first five fail at the code before), and the audit counts nothing open after. A LIMIT over a broadcast join closes the probe partition it stops in (`aLimitOverAJoinClosesItsProbeSide`); a grace-hash join, which buckets both sides on its first pull and joins bucket by bucket as it is read, deletes its directory when drained (`aSpilledHashJoinDrainedDeletesItsDirectory`) and when a LIMIT stops it or its query is closed part way (`aSpilledHashJoinReadInPartIsReleased`). **A spilled hash join whose input fails discards its buckets** (`aSpilledHashJoinWhoseInputFailsDiscardsItsBuckets`: 9000 rows of one key fill a bucket and open its spill file before a value that is no INT fails the read; not aborting the bucket writers left the file open, a survivor of the 2026-11-02 mutation campaign, plans/testing/19). A window over every row, which reads its input's partitions at once (`ParallelDrain.eachPartition`), closes every input when one fails and when it is stopped, and a spilled window whose LAG overflows on a bucket releases its buckets and directory (plans/testing/26, finding 2) |
| `core/chaos_test` | `--config=chaos`'s points, under `-Dtransformer.chaos=42`: the seed is read once; 30,000 draws are nothing, a yield and a sleep a third each (within 5%), a sleep 0 to 2 ms long and spread over the range; a thread keeps the last eight points it passed, oldest first, and a thread that passed none has none |
| `job/chaos_job_test` | Under chaos and the sharding gates: a job that reads a CSV glob, spills a sharded GROUP BY to parquet output and hands it to a task after it answers as it does without chaos, and passes every chaos point |
| `fuzz/dag_watchdog_test` | Under chaos, the DAG fuzzer's watchdog (`DagSchedule.watched`) reports a pool wedged on purpose (every worker blocked) within its three seconds, with a thread dump naming every worker and its last chaos points, and the seed |
| `sql/exec/streaming_join_test` | Every hash join streams its output (plans/perf/13), in a 256 MB heap (`-Xmx256m`). **The equivalence matrix** (`everyPathAnswersAsANestedLoop`, 4800 joins): every kind × both build sides × five key paths (one long key, packed keys, one string key, object keys, a computed key `l.k0 + 1 = r.k0`) × with and without a residual `l.v < r.v` × five shapes (NULL keys on both sides, an empty build side, an empty probe side, a probe side of no partitions, empty partitions between the others) × 1, 3 and 5 partitions × four paths built directly (broadcast or in waves as the kind and build side give, per shard over exchanges of four shards, grace hash, grace hash per shard), each against a nested loop over the two sides, a broadcast join also in its probe order, with each path's partition count; the same tables through the planner as SQL. Under `--config=batch1` and `batch2` every output batch boundary falls mid-match, and under `hashzero` every key collides. **The shared build side**: `SqlEngine.execute` reads each build partition once and no probe partition, and the join runs in the probe side's four; a diamond `UnionExec(j, j)` builds once, in the pass, and answers twice; the pass reaches a join beneath its metrics wrapper; of 32 threads racing a plan run without the pass, one builds; a failed build reaches every caller as itself and is not retried. A window over a join of five probe partitions keeps its ties in partition order (`aWindowOverAJoinKeepsItsTiesInPartitionOrder`, the window reading them at once). **Bounded memory** (each skipped below a batch capacity of 1024): an INNER join under an aggregate (2 million probe rows on 100 keys against 4000 build rows, 80 million joined rows), a LEFT join with unmatched keys, an INNER join read flat through `batches` and a FULL join in waves (72 to 80 million rows each), a join per shard over exchanges and a grace-hash join (50 million rows each), every one several GB boxed, which the code before held whole; and the pairings: INNER, LEFT, RIGHT and FULL on `l.x < r.x` over 300-row tables with NULLs in several partitions, each probe partition taking several waves, answer as a nested loop does, with an empty side too, and 25 million pairs (5000 rows a side, the most the nested-loop guard lets two sides hold) are counted. `sql/exec/streaming_join_pool2_test` runs it all again at a pool of two threads (plans/testing/21), where the matrix's three and five probe partitions are more than the threads, so a join's cursors wait for a later wave, which only `--config=serial` reached; the matrix asserts it met such a case there |
| `sql/exec/explain_test` | `EXPLAIN` returns one STRING column, `plan`: the optimized plan as a tree and as SQL, pinned line by line; `EXPLAIN VERBOSE` adds the bound plan (tree and SQL) and the physical operators with their partitions, a broadcast join in its probe side's (`[3 partitions]` over a table of three); a CTE read twice shows as a scan and its own plan, materialized; nothing is run, over views that fail when read; `SqlEngine.explain` returns the same lines; a filter under a `COUNT(*)`, a projection or a GROUP BY says the columns it keeps (`aFilterKeepsOnlyTheColumnsItsConsumerReads`: none, `s`, `s`, and a consumer of every column none at all); `ANALYZE`, `FORMAT`, `COSTS` and an option after `VERBOSE` are refused naming it; a query the binder refuses is refused in its words; the job runner reads an EXPLAIN's views from its query |
| `sql/exec/sql_engine_test` | **What `--config=verify` found, and half a surrogate pair** (plans/testing/17: `aUnionAllsBatchesCarryItsNamesAndWriteAsCsv`, a `UNION ALL` whose sides name their columns apart writes as CSV and reads back, its every batch named as the union is; `absOfNullIsANullColumn`; `aStringLiteralHoldingHalfASurrogatePairIsRefused`, in a SELECT and as a LIKE's ESCAPE, a whole pair kept; `aViewBuiltInScalaHoldingHalfASurrogatePairIsRefused`, a `MaterializedView` when built and a view of one's own when scanned, naming the column and row; each fails at the code before); **`UPPER` and `LOWER` map one character to one** (`upperAndLowerMapOneCharacterToOne`: a sharp s and the ligature fi stay as they are under `UPPER` and a dotted capital I lowers to `i`, so `LENGTH(UPPER(s))` is `LENGTH(s)`, and over plans/testing/15's table `s ILIKE p`, `UPPER(s) LIKE UPPER(p)` and `LOWER(s) LIKE LOWER(p)` give one answer; at the code before, `UPPER` wrote `SS` and `FI` and `LENGTH(UPPER('stra' || sharp s || 'e'))` was 7, plans/testing/15 decision 2); **A math function outside its domain is NULL** (`aMathFunctionOutsideItsDomainIsNull`: `SQRT` of less than zero, `LN`, `LOG10`, `LOG2` and `LOG` of zero or less, `LOG` to a base of zero or less or of 1, `ASIN` and `ACOS` past -1 or 1, `SIN`, `COS` and `TAN` of an infinity, `POWER` of zero to a negative power and of a negative number to a finite power not whole, over an INT, a BIGINT, a DECIMAL and a DOUBLE, as a division by zero is, where they were NaN or an infinity; NaN stays NaN, -0.0 is zero, and otherwise `POWER` is C's `pow`, 1 to any power and -1 to an infinite one 1, where Java's gave NaN, plans/testing/05); **An aggregate without GROUP BY keys never spills** (`anAggregateWithoutKeysNeverSpills`: `SELECT 1 FROM t GROUP BY ()` under a one-byte spill threshold, where every spill failed with parquet's `Cannot write a schema with an empty group`, and a global SUM and a grouped COUNT beside it); **an empty IN list is refused** (`anEmptyInListIsRefused`: `x IN ()` and `NULL NOT IN ()`, which ran, the second NULL beside `1 NOT IN ()` TRUE); **two signs in a row are refused naming them** (`twoSignsInARowAreRefusedNamingThem`: `- -3` and `- +` after an operator, with their line and column, where the parser said `unexpected token "SELECT"`; `5 - -3`, signs in a string and in a comment still read); **JSqlParser 5.2 reads four parentheses deep in a call and TRUE / FALSE as literals** (`theParserReadsNestedParenthesesAndBooleanLiterals`; a column named `true` is read in quotes); **A date or a timestamp past its range is an error** (`aDateOrTimestampPastItsRangeIsAnError`: the first and last DATE and TIMESTAMP cast, one past each and `'+999999999-12-31'` fail naming the value, where the vector wrapped it, as do a DATE whose midnight no TIMESTAMP holds and a string column's text, plans/robustness/25); **Text casts to a number by CSV's grammar** (`castReadsANumberAsCsvDoes`: ` 5`, `5 `, `5d`, `5f`, `0x1p3`, Arabic-Indic digits, `+NaN`, `Infinity ` and the numbers past or below a DOUBLE's or a FLOAT's range are bind errors naming the text, as is such a literal beside a DOUBLE column, where CAST read Java's grammar; `007`, `+5`, `.5`, `5.`, `-1e-5`, the largest and smallest DOUBLE, `0e400`, NaN and the infinities still cast, plans/robustness/24); **A key that reads no column is refused** (`aKeyThatReadsNoColumnIsRefused`: a string literal, a signed number, a decimal, NULL, TRUE, arithmetic on constants, a CAST of one, the clock and a seeded RAND as an ORDER BY key, plain, second, past a DISTINCT, a UNION and a GROUP BY, as a GROUP BY key and as a window's PARTITION BY and ORDER BY, naming the key and the spellings of a column and a position, where the sort kept the rows' order and the grouping made one group; a position, a quoted name, RAND(), an aggregate, a window and an output column holding a constant still sort and group), and **a LIKE pattern ending in its escape and a negative SUBSTRING length are errors** (`aDanglingEscapeOrANegativeLengthIsAnError`: at bind time when constant, on the row when computed, an escaped escape and ESCAPE '' still matching, a length of 0 the empty string, plans/robustness/23); **A name in ORDER BY is an output column first** (`anOrderByNameReadsTheOutputColumnFirst`: an alias that shadows an input column sorts by the output, bare and in parentheses, and the aliases of a count, a sum, an expression and a window sort, where each sorted by the input or was unknown; an alias the input lacks inside an expression; a name and a position over `RAND()` sorted by the values returned; a qualified name, a name in an aggregate and a name whose output is that input column read the input; two output columns of one name, and a name that is an input column and another column's alias inside an expression, refused as ambiguous; DISTINCT and UNION unchanged, plans/robustness/22); **Floats have one equality** (`floatsHaveOneEquality`: a hash join, the same predicate as a filter and as `<=` AND `>=` pair the same rows, NaN with NaN under every payload and -0.0 with 0.0; GROUP BY, COUNT(DISTINCT), UNION, IN, RANK and PARTITION BY agree, plans/robustness/21); **A RANGE frame takes peers and measures the ORDER BY value** (`aRangeFrameTakesPeersAndMeasuresTheOrderByValue`: the default frame with an ORDER BY gives tied rows one running total, offsets by value under ASC and DESC and written with a point, ROWS still counts rows, and a ROWS offset may be as large as a BIGINT, neither overflowing nor running past the partition, where one past INT was refused and the largest BIGINT wrapped), and **a frame SQL does not allow, or one on a function that reads none, is refused** (plans/robustness/20); **`ROUND`, `TRUNC`, `FLOOR` and `CEIL` are exact and keep their type** (`roundingIsExactAndKeepsItsType`: a DECIMAL rounds to the scale written, half away from zero, and stays a DECIMAL; an INT or BIGINT keeps every digit and its type, a negative scale rounding it and an answer past the type failing; a DOUBLE rounds as the decimal it prints as, plans/robustness/19); SELECT/WHERE/projection arithmetic, CASE, GROUP BY + COUNT/SUM/AVG/MIN/MAX, COUNT DISTINCT, INNER/LEFT JOIN, ORDER BY DESC + LIMIT, DISTINCT, HAVING, LIKE, IS NULL, scalar fns, empty-input aggregation; **COUNT_IF: no GROUP BY, grouped + NULL predicate ignored, empty input → 0, as window aggregate**; **window functions: ROW_NUMBER, RANK + DENSE_RANK ties, LAG/LEAD with default, running SUM over ORDER BY, aggregates over PARTITION BY, window without PARTITION BY, ROWS BETWEEN sliding frame, ORDER BY referencing a window expression, window function inside arithmetic, window after GROUP BY referencing the aggregate, window function in WHERE rejected**; **column projection push-down: drops unused columns, threads through aggregate, all-columns-used skips rewrite, narrowest-column projection when consumer references zero columns (primitive beats string regardless of declared order), narrowest pick for `SELECT <literal> FROM t LIMIT n`**; **math scalar functions: LN/LOG(x)/LOG(b,x)/LOG10/LOG2/EXP, SQRT/CBRT/SIGN, full trig + ATAN2 + DEGREES/RADIANS + PI()/E(), TRUNC(x[,n]), GREATEST/LEAST skipping NULLs, NULL inputs return NULL, RAND() in [0,1) + seeded determinism**; **statistical aggregates: STDDEV_SAMP/POP and VAR_SAMP/POP on a known dataset, GROUP BY partials → Chan merge, NULL inputs skipped + n<2 → NULL for sample stddev, COVAR_SAMP/COVAR_POP/CORR on y=2x, CORR with zero-variance series → NULL, STDDEV_POP as window aggregate**; **optimizer end-to-end: INNER JOIN with left/right/cross-side WHERE all return the right rows after FilterPushdown; LEFT JOIN preserves null-extended-side semantics — `WHERE r.x > N` filters out unmatched rows correctly without pushing into the right child, and the `r.k IS NULL` anti-join shape still surfaces only the unmatched-left rows; self-join with colliding column names returns the right values for both `a.x` and `b.x`**; **KeyCodec / LongHashMap coverage: GROUP BY single-Long (LongHashMap fast path) / 3×Long packed path / mixed Long+String object-array path, NULL keys grouped together on every path (codec packed-bits + object-array + LongHashMap sidecar slot), DISTINCT over 5-column mixed schema + fixed-width-only schema, JOIN on multi-column key with NULL-skip semantics, JOIN on two-Long packed-codec fast path, JOIN on single-Long key takes LongHashMap fast path (inner + LEFT outer preserves unmatched probe rows including NULL-key probe rows), single-Long GROUP BY with mixed NULL + non-null keys collapses NULLs into one bucket**; **plan 04 collapsing-path correctness (Phase 6's default conservative gates leave aggregates/distinct on the historic merge path; equi-joins broadcast unless both sides are above [[LogicalPlanCardinality.BroadcastBuildThreshold]]): GROUP BY over CSV emits one partition (no exchange inserted); GROUP BY over empty input emits 0 rows; 200 distinct keys all surface exactly once with correct aggregates; GROUP BY → ORDER BY DESC → LIMIT correctly top-Ns; equi-JOIN over small CSV emits one partition (broadcast path); per-side outer-join correctness — LEFT preserves unmatched-left, RIGHT preserves unmatched-build, FULL preserves both, including NULL-key probe rows; 200 distinct join keys all match correctly. The sharded paths themselves are exercised via [[ExchangeExecTest]] (operator-level) and end-to-end when the planner's cardinality gates fire**; **CTEs (`WITH`): simple CTE, outer filter on a column the CTE carries but the outer SELECT drops, a CTE chain where one CTE reads from an earlier one, two CTEs joined, a CTE joined to a real catalog table, the same CTE referenced twice (acts like a self-join), aggregation inside a CTE filtered outside, explicit column-alias list `WITH c(a, b)`, a CTE feeding both arms of a `UNION ALL`, case-insensitive CTE names, a CTE shadowing a like-named catalog view, and the two reject paths — `WITH RECURSIVE` and a column-alias-arity mismatch** (these exercise CTE binding + result correctness; the materialize-on-2+-references behaviour lives in `cte_materialization_test`)**; **spill end-to-end: the plans/bugfixes/01 repro `a JOIN b JOIN b` (whose inner result has a duplicate-named `[k, v, k, v]` schema) returns the same rows under spill (1-byte threshold) as without, exercising grace-hash spill of a join-derived schema through `SqlEngine`****; **`ORDER BY <ordinal>`: sorts by SELECT-list position over a plain SELECT, mixed with a named key and per-key ASC/DESC, over a GROUP BY pointing at an aggregate and at a group key, over DISTINCT (bare column and computed column), over UNION ALL, over a window column and over a window nested in arithmetic, reaching an alias as its name does (`ORDER BY s` and `ORDER BY 1` both sort), plus the reject paths — out-of-range and zero positions error, and a signed `+9` is no ordinal but a constant, and refused as one**; **grouping parentheses, one case per AST walk that has to see through them: nested inside arithmetic (`(a + b) * c`, the paren node is the Multiplication's left operand) and proved to actually group by differing from the paren-free `a + b * c`; at the top of a select item (`SELECT (a)`, which also pins the output column name as `a`, not `(a)`); doubly nested `((a + b))`; in WHERE and in a JOIN ON; around a bare aggregate `(SUM(x))`, an aggregate inside arithmetic `(a + SUM(b))`, a window function, and a HAVING predicate (the four shapes that reach `childExpressions` — each fails with a *misleading* "non-aggregating position" / "non-window position" error if only the binder learns parens); around a group-key expression (`SELECT (a + b) ... GROUP BY a + b`, the post-aggregation rebinder); a parenthesized ORDER BY ordinal (`ORDER BY (2)` is position 2, `(5)` is out of range); and the negative — a two-element list is a row-value constructor and stays refused, as a row value**; **`TRIM`: single-argument form end-to-end, composed with UPPER/LENGTH/a paren and used in WHERE, over an aggregate output (`TRIM(MAX(name))`, which needs TRIM's operand reported by `childExpressions`), and all six extended forms rejected with one clear message — `BOTH/LEADING/TRAILING ... FROM`, bare `'x' FROM`, `BOTH x`, and MySQL's `TRIM(x, 'a')`, the last three of which set neither the FROM keyword nor a specification**; **clauses the binder does not implement (plans/robustness/01), rejected end-to-end on the plan's own data, each case commenting the wrong answer it used to give: `JOIN ... USING`, `NATURAL`, `LEFT SEMI`, a bare `OUTER JOIN` and Oracle `(+)` (cartesian products and outer-as-inner joins), `agg FILTER (WHERE ...)` (which also stopped collapsing), `QUALIFY`, `DISTINCT ON`, `IGNORE NULLS`, `WITH ROLLUP`, `SELECT ... INTO`, a named `WINDOW`, `NOTNULL`, `RLIKE`, ORDER BY / LIMIT after a parenthesized query, `PIVOT`, `* EXCEPT`, `CONNECT BY`, `COUNT(UNIQUE x)`, `WITHIN GROUP`, `ROW_NUMBER(a)`, `SUM(a, 2) OVER`, `CAST(x AS INT[])`, array subscripts and schema-qualified tables; `GROUPING SETS` rejected without leaking `_agg0`. The clauses the plan's second half honours assert their answers in the entries that follow instead**; **`OFFSET`: the plan's page (`ORDER BY a LIMIT 2 OFFSET 1` = (2)(2)), OFFSET without LIMIT, `OFFSET n ROWS`, MySQL's `LIMIT offset, count`, past-the-end and zero, after DISTINCT, after GROUP BY, inside a CTE body; global across a 4-partition x 3-batch view (a per-partition skip would leave 32 rows, not 53) with the ordered skip starting mid-batch; applied to a whole UNION when JSqlParser parks it on the last arm (with and without LIMIT and ORDER BY), the arm's own inside parentheses, and still rejected after a parenthesized query**; **`NULLS FIRST` / `NULLS LAST`: the default placement pinned unchanged (first under ASC, last under DESC), all four explicit combinations, every sort site (plain, above DISTINCT, above a UNION, past a GROUP BY, an ordinal key), the page moving with the NULL under LIMIT/OFFSET, placement per key within ties of the first key, and inside OVER (ROW_NUMBER default vs NULLS LAST, RANK under DESC NULLS FIRST)**; **`SUM` / `AVG` / `MIN` / `MAX(DISTINCT x)`: the plan's case (`SUM(DISTINCT a)` over 1,2,2,3 is 6, not 8), AVG, the extremes unchanged, NULLs skipped, empty input NULL, beside the plain form and `COUNT(DISTINCT)` in one query, per group, in HAVING and in ORDER BY; `STDDEV` / `COUNT_IF(DISTINCT ...)` still rejected**; **an aggregate named only in ORDER BY (`SELECT g ... GROUP BY g ORDER BY SUM(a)`, `COUNT(*)` tied with a second key, mixed with a SELECT-list aggregate) is collected and sorts correctly instead of dying with an internal `NoSuchElementException`, and above a DISTINCT it stays a clean bind error**; **a `HAVING` with no `GROUP BY` aggregates the whole input as one group, where it used to be dropped unless the SELECT list held an aggregate: a count failing it and passing it (four unfiltered rows before), a SUM in it, the one group over an empty input and over a FROM-less row, the SELECT-aggregate form unchanged, and a column outside an aggregate a clean error**; **`COUNT(ALL a)` is `COUNT(a)` (4 over a column with one NULL, where it used to count the NULL), `COUNT(*)` still 5, `SUM(ALL a)` unchanged, and both again under `OVER ()`**; **`ILIKE`: the plan's case (`s ILIKE 'ab'` finds `'Ab'`), a wildcard pattern, `NOT ILIKE` dropping the NULL row, a computed pattern on the per-row path, and `LIKE` still case-sensitive**; **`LIKE ... ESCAPE`: the plan's case (`'A!_b' ESCAPE '!'` finds `'A_b'`), the backslash default unchanged, `ESCAPE ''` turning escaping off, the escape escaping itself and `%`, a trailing escape standing for itself, a letter escape under ILIKE, and the clean errors for a multi-character or non-literal ESCAPE**; **`SELECT` with no `FROM` reads one row, where it used to die with an internal NullPointerException: literals and arithmetic evaluate once, `COUNT(*)` is 1 and `SUM(2)` is 2, a false WHERE or an OFFSET empties it, it works as UNION ALL arms under an ORDER BY and as a CTE body, and a column name and `SELECT *` are clean errors**; **`FETCH FIRST` and `TOP` mean `LIMIT`: the plan's two cases (both returned all four rows), `TOP (n)`, `FETCH NEXT ... ROW`, a count left out meaning one, `TOP 0`, the standard `OFFSET ... FETCH` page, both counting after DISTINCT, FETCH limiting a whole UNION (sorted, and split by JSqlParser across the last arm and the list: 6 rows, skip 5, keep 1), TOP limiting its own arm (parenthesized or the bare last one) and a CTE body; `PERCENT`, `WITH TIES` and FETCH after a parenthesized query rejected; two counts, or TOP with OFFSET, a clean error; a non-literal count a clean error**; **`CURRENT_DATE` and `CURRENT_TIMESTAMP` read one instant per statement: 20,000 rows over 4 partitions x 50 batches carry a single timestamp (a per-row or per-batch clock read would leave many), it lies between the instants read before and after, its UTC date is `CURRENT_DATE`, every spelling (`current_date`, `CURRENT_DATE()`, `CURRENT DATE`, and `CURRENT_DATE ()`, which parses as a call) reads the same instant, an inlined CTE body agrees with the outer query, both compare with stored dates and timestamps, `CAST` to STRING gives the ISO date, and `CURRENT_TIME` is rejected**; **CAST to TIMESTAMP and the TIMESTAMP literal: SQL's space, ISO's `T`, `Z`, an offset and `{ts '...'}` are one instant, a date alone is midnight, a fraction keeps microseconds, CAST between DATE and TIMESTAMP both ways, a timestamp string reaching DATE through TIMESTAMP, `CAST(CURRENT_TIMESTAMP AS DATE) = CURRENT_DATE`, a typed literal comparing correctly within the day, DATE against TIMESTAMP through an explicit CAST, and bind-time errors naming the text for a bad TIMESTAMP literal (even under `WHERE 1 = 0`), a non-ISO DATE literal, and timestamp text cast straight to DATE**; **a DATE or TIMESTAMP meets another type only as a string literal: the within-the-day cases text comparison got wrong (`<`, `>` and `BETWEEN` against SQL-style literals), a date-only literal beside a timestamp as midnight, a CASE switch and IN lists of literals; and bind-time errors for a literal that is no date or timestamp, a string column on either side or in an IN list, DATE beside TIMESTAMP in a comparison, an IN list and a BETWEEN, a number in a comparison and in a CAST either way, and arithmetic on either type, unary minus included**; **numbers and booleans meet a string the way a date does: the cases text comparison got wrong (`i < '10'` and `'10' > i`, a BIGINT past ten digits, `d = '1'` for a 1.0, `b = 'TRUE'`, `HAVING SUM(i) > '9'`, `BETWEEN '1' AND '10'`, `b <> 'False'`, a CASE switch), IN lists taking the widest type among their operands (`i IN (9.5)` and `i IN (4294967305)` both matched a 9), a string literal in arithmetic, and the CAST to STRING that compares text on purpose; and bind-time errors for a literal that is no INT, DOUBLE or BOOLEAN (even under `WHERE 1 = 0`, and `'9.5'` for an INT), a string column beside a number in a comparison either way round, an IN list either way round, a BETWEEN, a CASE switch and a JOIN ON, a string column beside a boolean, a boolean beside a number (and the `CAST(b AS INT)` its error names), and arithmetic or unary minus on text or a boolean**; **CAST reads numbers and booleans strictly: a string literal under a CAST is read at bind time (even under `WHERE 1 = 0`), BOOLEAN reads `true` and `false` in any case and nothing else, and a string column that holds no INT, BIGINT, DOUBLE or BOOLEAN fails while draining with an `IllegalArgumentException` naming the text, where it threw `NumberFormatException` or read `false`**; **BINARY compares by content and DECIMAL by value (plan 02), each case commenting the old answer: `=`, `<>`, `IN`, `BETWEEN` and `NULLIF` over equal bytes in distinct arrays, the same join as a hash key and as a residual predicate, `ORDER BY` (unsigned, a prefix first, the empty array first), `MIN`/`MAX` within one partition and through merge, `GREATEST`/`LEAST` and `RANK` peers; decimals one apart past double's mantissa under `=`, `<`, `IN`, `NULLIF`, `GREATEST`, `ORDER BY`, `RANK` and `MIN`/`MAX` in both row orders and across partitions, and four scales of one value as peers; a number widening to a DECIMAL (an INT column and literal, a DOUBLE column and literal including `0.1`, an IN list, BETWEEN, a CASE switch, GREATEST, a BIGINT literal past double's precision) where each threw `CAST to decimal not implemented`, and a NaN meeting a decimal as an error naming it; and GROUP BY, COUNT(DISTINCT), DISTINCT, UNION, PARTITION BY and equi-join agreeing with `=` for both types, decimal keys and MIN/MAX read back at the declared scale**; **two BIGINTs past 2^53 compare as longs: `=`, `<`, a literal, an IN list, BETWEEN, NULLIF, GREATEST, ORDER BY and RANK, and the hash join and the residual join agree**; **a BINARY is not read as text: CAST from it, a CASE result and WHERE / COUNT_IF that would cast it, LIKE on either side, `\|\|` on either side and the string functions are bind errors**; a `DECIMAL` column spills through sort, aggregate (decimal key), DISTINCT, grace-hash join (decimal key) and window (decimal `PARTITION BY`) and matches the run without spill (each threw before the parquet writer could write decimals); **`ABS` of a decimal** is exact at its own scale and `MIN` / `MAX` over it is not NULL (`absOfADecimalIsExact`: it computed in `DOUBLE`, read back as a `Double` in a `DECIMAL` column, and `MAX(ABS(k))` finished from an empty slot); **a NULL-typed column spills** (`nullTypedColumnsSpillEndToEnd`: a sort over `SUM(NULL)`, a NULL `GROUP BY` and `DISTINCT` key, a grace-hash join and a `UNION` carrying a NULL column, and a window, each with spill forced against the run without; all but the window threw `Writing null to Parquet not supported`); **`DECIMAL` arithmetic, `SUM` and `AVG` are exact and typed** (`decimalSumAndAvgAreExact`, `decimalArithmeticIsExactAndTyped`, `decimalOverflowIsAnError`, `decimalResultsSpill`): `SUM` and `AVG` per group, over values past double's mantissa, `DISTINCT` and as windows, with their `DECIMAL(38,s)` and `DECIMAL(p+4,s+4)` types (`SUM` added in DOUBLE and kept its input's type, `AVG` was a DOUBLE); `+ - * / %`, `MOD` and unary minus, each with its declared type, beside an INT, a BIGINT, a literal (negated too) and NULL, a quotient rounding half up, division by zero NULL, a sort key on the row path (each threw `IllegalStateException`); a constant beside a DECIMAL computed in DECIMAL (`a * (1 + 0.05)`, `a + 1.5 * 2.5`) with integer arithmetic in one keeping its integer answer (`10 / 4` is 2); a DOUBLE column, an explicit CAST to DOUBLE and an INT column plus a number beside a DECIMAL each a bind error naming the CAST; overflow of `b + 1` and of `SUM(b)` past 38 digits an error naming the value; and a decimal aggregate and arithmetic result spilling through an aggregate and a sort to match the run without; **arithmetic on NULL alone is NULL** (`arithmeticOnNullAloneIsNull`: `NULL + NULL`, `- NULL`, a WHERE over `NULL / NULL` and a SUM of `NULL % NULL`, each of which threw `IllegalStateException`); **values that become one result take a type that holds each** (`valuesThatBecomeOneResultTakeATypeThatHoldsEach`, plans/robustness/09): a CASE, COALESCE, IF, GREATEST, LEAST and UNION over two DECIMAL types each declared as the DECIMAL holding both, with `IF` the same type in either argument order, `THEN 1 ELSE 2.5` the DOUBLE 2.5, an INT beside a DECIMAL as its DECIMAL(10,0), a number or a constant written beside one as the decimal it is, and a string literal read as the others' type; **kinds that do not meet are a bind error naming the CAST** (`valuesOfKindsThatDoNotMeetAreABindError`): text with a number, a BOOLEAN with an INT, a DATE with a TIMESTAMP, a STRING UNION arm under an INT arm, and a DECIMAL with a DOUBLE column; **a UNION column takes one type across its arms** (an INT and a DOUBLE arm, three arms, a NULL arm, an arm that ends in DISTINCT, a string literal arm read as a DATE, and UNION's dedup of 1 and 1.0); **LAG and LEAD defaults meet their value** (`LAG(i, 1, 2.5)` was 2); **NULLIF compares as `=` does** (`NULLIF(i, '2')` never matched); **past 38 digits** the holding type rounds a value half up and fails one with too many integer digits, while a comparison of the two decimals stays exact; and **those results spill** (`branchResultsSpill`: a sort over a UNION of `k` and `k * k`, a DISTINCT, a partial SUM and MAX over a branch list, a LAG default, each with spill forced against the run without); **failures say what the user wrote** (plans/robustness/10, each case failing at the commit before it): a parse error says what the parser said, with no class name (`aParseErrorSaysWhatTheParserSaid`); a construct the binder does not implement is refused by its SQL name and the advice for it — `EXISTS`, `ANY`, a subquery in a value, in `IN` and in `FROM`, `IS [NOT] DISTINCT FROM`, `IS TRUE`, `INTERVAL`, parameters, arrays, row values, `DIV`, `~`, a star argument, a parenthesized join or table, `VALUES`, `TABLE`, `LATERAL`, `EXCEPT` / `INTERSECT` / `MINUS` and non-literal row counts (`aConstructTheBinderDoesNotImplementIsRefusedByName`), where each message named a JSqlParser class; a ROW-type CAST under `IS FALSE` in WHERE, the SELECT list, HAVING, GROUP BY, ORDER BY and a window is refused by name, where each threw a `NullPointerException` (`aRefusedNodeIsNotRenderedThroughTheParser`); a CAST failure inside an aggregate, a DISTINCT, a sort and a join, and a decimal overflow inside an aggregate and a sort's pooled tasks, reach the caller as themselves (`aFailureInAPooledOperatorReachesTheCallerAsItself`); an ungrouped column is refused by the rule, a column the input lacks is unknown among the input's columns, and a GROUP BY key written another way reads as the key (`anUngroupedColumnIsRefusedByTheRule`); a window in a grouped query reads the groups' aggregates, which threw `NoSuchElementException` (`aWindowInAGroupedQueryReadsTheGroupsAggregates`); `CAST(boolean AS DOUBLE)` and `AS FLOAT` are 1 or 0 on both paths (`aBooleanCastsToANumberAsOneOrZero`); and `ROLLUP` / `CUBE` in GROUP BY are refused as groupings (`rollupAndCubeAreRefusedAsGroupings`); **functions and conditions take the arguments they compute on** (plans/robustness/11, each case failing at the commit before it): `SUM`, `AVG` and the statistics, with `DISTINCT` and as windows, over text, a boolean, a date, a timestamp or a byte array are bind errors, where each threw `ClassCastException` on its first row (`anAggregateThatAddsUpTakesANumber`); so are the math functions over one, `ABS` of a date having answered NULL (`aMathFunctionTakesANumber`); and a scale, position, length or seed that is no INT or BIGINT (`ROUND(x, 1.5)` rounded to one place), and a third `ROUND` argument, which was ignored (`aScalePositionLengthOrSeedIsAnInteger`); a NULL one is NULL, as a value and as a sort key, where `ROUND`'s, `SUBSTRING`'s and `RAND`'s threw `NullPointerException` (`aNullScalePositionLengthOrSeedIsNull`); a BIGINT position or length past an INT is the number it is, where it wrapped (`aPositionOrLengthPastAnIntIsTheBigintItIs`); every condition (WHERE, HAVING, ON, AND, OR, NOT, IF, CASE WHEN, COUNT_IF as an aggregate and as a window) refuses a number, text, a string literal, a date, a timestamp and a byte array, where ON and IF threw and the rest read a number as TRUE where not 0 and a date as FALSE, and NULL is the unknown truth value in each (`everyConditionIsABoolean`); `LIKE`, `ILIKE`, `\|\|`, `CONCAT` and the string functions take only a STRING, and the CAST each refusal names (`onlyTextIsReadAsText`); and `ROUND` and `TRUNC` at a double's edges: NaN, the infinities, `1e10` at scale 10, scales of 400 and -400 and a BIGINT scale (`roundAndTruncAnswerAtTheEdges`); **text the parser accepts and the binder never saw is refused** (plans/robustness/12, each case failing at the commit before it): a second statement, `; garbage`, `; DROP TABLE t` and an unclosed string after the `;`, where the first statement ran, while a trailing `;`, more of them and a `;` in a comment or a string are one statement (`onlyOneStatementRuns`); `ORDER BY`, `LIMIT`, `OFFSET` and `FETCH` written twice, around an OFFSET, in a CTE body, after a UNION's last arm (where the parser splits a LIMIT or OFFSET between the arm and the union) and inside parentheses, where the last won, while columns named `limit` and `offset` and the arm-OFFSET-union-FETCH split still run (`aTailClauseComesOnce`); a WITH naming a query twice, in two cases and inside a CTE body, where the second won, and a nested WITH shadowing an outer name (`aWithDefinesANameOnce`); `JOIN`, `INNER`, `LEFT`, `LEFT OUTER`, `RIGHT` and `FULL OUTER JOIN` with no `ON`, which returned every pair, an `ON` after `CROSS JOIN` or a comma, two `ON`s on an inner and an outer join, and the nested join, against `CROSS JOIN`, a comma and one `ON` each (`aJoinTakesTheConditionItsKindTakes`); and a `NOT` hung on the left side of `IS NULL`, `>`, `=`, `+`, `LIKE`, `IN`, `BETWEEN` and `\|\|`, where `NOT NOT f IS NULL` kept the non-NULL rows and `COUNT_IF(NOT f > TRUE)` counted none, against the parenthesized forms, a single NOT in a clause and in a two-argument call, and NOT before AND (`aNotNegatesWhatFollowsIt`); **literals and names are read as written** (plans/robustness/13, each test failing at the commit before it): a doubled quote in a string literal is one quote, in `=`, `LIKE`, `ESCAPE ''''`, `N'...'` and a CAST's message, where `LENGTH('it''s')` was 5 (`aStringLiteralIsItsValue`); a name in double quotes or backquotes is the name inside them, in any case, as a column, a table, a qualifier, a table, column or CTE alias, a CTE's column list and `"t".*`, names only quotes spell (`"x y"`, `"a + b"`, a doubled quote) included, a star naming each column as its source does, `""` refused and `"true"` a name, where each quote stayed part of the name (`aQuotedNameIsTheNameInsideItsQuotes`); a SELECT item matched to a GROUP BY key with names unquoted and literals as written, where `GROUP BY s || 'A'` was the key of `SELECT s || 'a'`, and an unaliased item named with its literals' case (`anExpressionIsMatchedAsTheBinderReadsIt`); an integer past BIGINT the DECIMAL of its digits and `-9223372036854775808` the smallest BIGINT, a LIMIT, OFFSET, ordinal or LAG offset past range refused by name, where each threw `NumberFormatException` (`anIntegerPastBigintIsTheDecimalOfItsDigits`); `1e400`, `1E-400`, `2e-324` and a 403-character zero refused, where they were Infinity and 0 (`aNumberADoubleCannotHoldIsRefused`); a number beside a DECIMAL in arithmetic, `MOD`, a comparison, `BETWEEN`, `IN`, a CASE switch, `NULLIF`, `COALESCE` and a UNION column read as written, digits and scale, where it was read through a DOUBLE (`aNumberBesideADecimalIsTheDecimalItIsWrittenAs`); and a string literal as a column or table alias refused, `'a' 'b'` among them (`aStringIsNoAlias`); **deep and unbalanced SQL** (plans/robustness/14, each test failing at the commit before it): a query nests at most 256 levels, a `+` chain of 250 terms running and of 300 and 2500 refused naming its depth, and nested calls, CASEs, parenthesized arithmetic and NOTs refused, where each overflowed a stack, while the chain grouped in parentheses runs (`aQueryNestsAtMostTheLimit`); an OR and an AND chain of 5000 terms, NULLs among 1000, and a 1000-term chain as a GROUP BY key matching its SELECT item (`anAndOrAnOrChainBindsAtAnyLength`); unbalanced parentheses refused naming the one at fault in under two seconds, where they ran JSqlParser into its time limit, a parenthesis in a string, a quoted name or a comment not counted, and 2500 nested ones refused before the parser (`unbalancedParenthesesAreRefusedAtOnce`); a parse past the time limit saying why (`aParseThatTimesOutSaysWhy`); and a UNION ALL of 5000 arms in under ten seconds, where 2000 took fifteen and 5000 overflowed, its arms in order and runs of UNION and UNION ALL answering as written (`aUnionOfManyArmsAnswersAsWritten`); the third audit's fixes (plans/robustness/30): a column named `_agg0` is no aggregate, a GROUP BY key is read wherever and however it is written, `GROUP BY ()` is one group, an aggregate in a window or ORDER BY makes the query an aggregate, an ambiguous name is ambiguous in a grouped query, LIKE reads an emoji whole, a DECIMAL casts to its digits, `{d}`/`{ts}` literals read strictly, a UNION arm with `*` keeps a literal's digits, a DOUBLE outside a FLOAT is an error, GREATEST/LEAST of zeros and ROUND at a negative DECIMAL scale, a unary `+` is arithmetic and SIGN(NaN) an error, AVG of integers from the exact sum on three partition layouts, a RANGE offset no DOUBLE holds, a FROM naming two tables alike, a tail clause before a UNION's last arm, division by zero NULL for every number type, TRIM of spaces only, LENGTH and SUBSTRING in characters (equal with spill), and a RAND() operand of a simple CASE or BETWEEN read once. **A query stops when its options say so** (`ExecutionOptions.stopped`): a grouped aggregate and a join over endless views stop with `QueryStoppedException` once their scans have asked a set number of times, having read no batch past it, and so does a CTE the query materializes as it plans; **a GROUP BY's run of one key takes the last row's group, and no more** (`aGroupByKeepsRunsOfOneKeyTogetherAndNoMore`: a BIGINT key, computed (`k + 10`) and not, and a string key whose equal values are one object in some rows and two in others, NULLs between, in one partition and two; with a key after a NULL taking the NULL row's group it fails); **a filter under a projection or an aggregate keeps only what it reads** (`aFilterUnderAProjectionOrAnAggregateKeepsOnlyWhatItReads`: a `COUNT(*)`, a GROUP BY of columns after the one only the predicate reads, a projection that reorders them and a literal, over two partitions, each with its references moved to where the kept columns land; an identity remap fails it); **a DISTINCT aggregate of strings counts each content once** (`aDistinctAggregateOfStringsCountsEachContentOnce`: COUNT(DISTINCT) and MIN(DISTINCT) a batch at a time over one instance a text again and again, a fresh instance a row, texts of one hash and NULLs, the same as a row at a time; skipping a string because its slot is taken fails it); **an expression is the same as one written alike, its NaNs and zeros included** (`anExpressionIsTheSameAsOneWrittenAlikeItsNaNsAndZerosIncluded`, plans/testing/28: `GROUP BY s = 'NaN'` and `GROUP BY 1` read their SELECT item, through ORDER BY, HAVING and a window's PARTITION BY, and a key with the other zero is refused in each; `MAX` and a window over `COALESCE(s, '-0.0')` and `COALESCE(s, '0.0')` are two, each printing its own zero); **a star over two columns of one name returns each as itself** (`aStarOverTwoColumnsOfOneNameReturnsEachAsItself`, plans/testing/28 decision 2: `*`, `c.*`, `ORDER BY 2`, `GROUP BY 1, 2` and a CTE of a join answer, and the name alone is ambiguous in a SELECT list, an ORDER BY and a GROUP BY); **a negative RANGE offset is refused as negative** (`aNegativeRangeOffsetIsRefusedAsNegative`, plans/testing/28 finding 4: `-1 PRECEDING` and `-2.5 FOLLOWING`, where a minus over a number was taken for no number, and `+1` is 1); **every LIKE keyword but LIKE and ILIKE is refused by name** (`everyLikeKeywordButLikeAndIlikeIsRefusedByName`, found by plans/testing/28's enum check: `REGEXP_LIKE`, `MATCH_REGEXP` and the four `MATCH_` keywords ran as LIKE, each refused now with `NOT` too); **a word the parser looks up and finds none of is named as the query writes it** (`aWordTheParserLooksUpAndFindsNoneOfIsNamedAsWritten`, found by the frontend campaign at plans/testing/28's last checks: a KSQL window's unit it does not know, `SIZE 30 fortnights`, was refused `No enum constant net.sf.jsqlparser.statement.select.KSQLWindow.TimeUnit.FORTNIGHTS`; now `unknown word 'fortnights' at line 2, column 26`, and the word as the parser read it where the query writes it twice); **text cast to a DECIMAL is judged before a power of ten is computed** (`textCastToADecimalIsJudgedBeforeAPowerOfTenIsComputed`: `CAST('1e100000000' AS DECIMAL(10,2))` refused as it binds and `'1e-300000000'` 0.00, and the same two as CSV cells, each within 10 s; they did not return in 90 s, plans/testing/24 finding 1); **a DOUBLE and a FLOAT print as the shortest digits that read back as them** (`aDoubleAndAFloatPrintAsTheShortestDigitsThatReadBackAsThem`: google/double-conversion's Gay `dtoa` vectors, all 10,000 floats and 20,000 of the 100,000 doubles vendored, each printed by a CAST to STRING and as a CSV file holds it, its digits and decimal point the entry's; with `SHORTEST_VECTORS` naming a file of every double entry, all 100,000, the offline run below; plans/testing/24 W5) |
| `slt/statement_split_test` | `transformer query` cuts a script into statements where JSqlParser's lexer finds a `;` outside its quotes and comments with a token after it (plans/testing/32, W3; finding 5): every query of the slt corpora (14,331 of 135 scripts, 27 of them CockroachDB's `SET ...; SELECT ...`, which split to their two) splits as the lexer reads it; two single statements joined by a `;`, white space or a comment split to the two (2,000 seeds); and a query with a block comment, a line comment, or a string named by a quoted name, holding `;`, `--`, a block comment's opening, a quote or a backslash, drawn in at a boundary between its words, splits as the lexer reads it (2,000 seeds, nine in ten read by the lexer or the test fails). With `SqlScript.split`'s block comments read as text, both drawn properties fail at once (seeds 0 and 11). The lexer's place for a token is `absoluteBegin`, counted from 1 in UTF-16 units |
| `slt/slt_passes_test` | Every script under `src/test/slt` under the baseline and the logical optimizer's passes run otherwise than together (`Modes.Passes`, plans/testing/29, W7): `join-order-only` (`JoinOrder` alone, whose remap of a `LogicalFilter` meets, with filter pushdown always before it, only a predicate above an outer join), and `no-filter-pushdown`, `no-join-order` and `no-projection-pushdown`, the three passes with each left out in turn, each run printing what the baseline printed (a refusal by the nested-loop guard of a join a partial optimizer left as written is no failure, as in `slt_test`'s partial modes); a target of its own, as `slt_test` was past half its timeout under load; four shards (26 to 28 s a shard at a load of 15, 134 scripts); with `JoinOrder` leaving a `LogicalFilter`'s columns where they were when it moves the tables under it, `join/order.test` (a cross product written first, under a WHERE reading the table it moves; plans/testing/29) fails `join-order-only` on two queries, where `slt_test`'s modes pass it, filter pushdown having moved the WHERE into the joins first; without the script the corpus passes that defect in every mode |
| `slt/kernel_reach_test` | The slt corpus reaches every kernel family of `sql/plan/Kernels` (plans/testing/27, W2): the agreed scripts and this repo's own scripts of types, NULLs and conditionals (13 scripts) run in the baseline and the `literals-as-columns` mode alone, each passing, and each family's batches counted, the thinnest the hoisted IN set at 145 (floor 10); `slt_test` runs its scripts a shard at a time, whose scripts need not reach every family |
| `slt/slt_test` | Every sqllogictest script under `src/test/slt` (but `duckdb/` and `spark/postgresql/`, which `slt_duckdb_test` and `slt_spark_postgresql_test` run) as a JUnit case ([SQL logic tests](#sql-logic-tests)), each query run under the baseline and seventeen verification modes (one-row batches, four partitions, empty partitions between, batches holding values at their types' edges under their NULL bits and past their rows with NULL bits past the rows in every other batch (`scrambled`, plans/testing/27), spill alone and over three partitions, metrics (each query's drained operators held to its rows by their names, `oracle/Counters`, plans/testing/29, W6), parquet files read back through pushdown (row groups of about 1 KB, but about eight a file for a table as large as tenk1, whose thousand row groups cost a second a query: plans/testing/34), each table's columns reversed with NULL columns between, the logical optimizer off, each of its two pushdown passes alone (and in `slt_passes_test` `JoinOrder` alone and each of the three passes left out, plans/testing/29, W7), the query's plan printed as SQL by `PlanSql` and run in its place, which must bind back to the same plan, the optimized plan printed and run with the optimizer off, the plan with up to three subexpressions rewritten in forms that cannot change their values, printed and run, its rows compared as a multiset, and the plan with each literal a column of its value, `CASE WHEN TRUE THEN lit END`, which no kernel takes for a constant, run as it is (`literals-as-columns`, plans/testing/27, W2), its rows compared as a multiset, and the plan with each expression of a SELECT list that is no column or literal read a row at a time through a window's `LAG` at offset 0, which `WindowExec` evaluates with `Expr.eval`, run as it is (`row-path`, W3), its rows compared as a multiset) and held to the script's result: this repo's own scripts, one per area of SQL semantics (three-valued logic, integer overflow, float equality, decimals, ORDER BY, GROUP BY, window frames, CASE typing, joins, UNION, CTEs, and the binder's refusals with their words), golden plans under `plan/` (`EXPLAIN` records, run in the baseline alone), ports of PostgreSQL's `window`, `numeric`, `float8`, `case`, `boolean`, `select_having`, `select_implicit`, `int4`, `int8`, `numerology`, `expressions`, `select`, `float4`, `strings`, `date`, `limit`, `select_distinct`, `aggregates` and `union` regression tests under `postgres/` with Postgres's answers, each block of which is also derived again from Postgres's output beside it (`PgExpected`) and fails its script where it differs, Spark's SQL query tests under `spark/` with Spark's ANSI answers, CockroachDB's logic tests under `cockroach/` and DataFusion's sqllogictest files under `datafusion/` with each engine's answers, read in its format and dialect, eleven TPC-H queries under `tpch/` with RisingWave's answers, queries the fuzz generators drew under `agreed/` with the answers PostgreSQL and DuckDB agree on, and slices of SQLite's corpus under `sqlite/`. A record the engine answers otherwise by design carries `skipif transformer <id>`, the id of its rule in the [ledger](gotchas.md#answers-that-differ-from-other-engines-by-design), and still runs once, in the baseline, failing its script when it no longer diverges as the rule says; a skip whose rule is no refusal is followed by its twin, the engine's own answer under `onlyif transformer <id>`. Set `SLT_FILTER` to run some scripts. It found `GROUP BY ()` failing every spill. |
| `slt/slt_duckdb_test` | DuckDB's own scripts under `src/test/slt/duckdb/` ([SQL logic tests](#sql-logic-tests), "DuckDB's own scripts"; plans/testing/34, W2), each a JUnit case run as `slt_test` runs its scripts, under the baseline and every verification mode, in DuckDB's format and dialect: 202 files of `types/decimal`, `overflow`, `function/numeric`, `function/string`, `aggregate` and `window`, each record run with DuckDB's answer, skipped by a ledger rule with its twin, or held for DuckDB by what it needs or as a finding. A target of its own (`SltTest.OwnTargets`, the system property `slt.only`), as `slt_test`'s shards are past half their timeout under `serial`; two shards, 27 and 32 s in the slt package's parallel run at a load of 3 to 11. `slt_test` and `slt_passes_test` leave `duckdb/` to it. |
| `slt/slt_spark_postgresql_test` | Spark's ports of PostgreSQL's regression tests under `src/test/slt/spark/postgresql/` ([SQL logic tests](#sql-logic-tests), Spark's SQL query tests; plans/testing/34, W1), each a JUnit case run as `slt_test` runs its scripts: 21 scripts of the converter's, over the tables Spark's suite makes (onek and tenk1 loaded from `postgres/data/`, aggtest). A target of its own (`SltTest.OwnTargets`), so its scripts leave `slt_test`'s split between shards as it was; two shards, 29 s at the slowest in the whole suite under `serial` at a load of 42 to 51 (85 s summed). `slt_test` and `slt_passes_test` leave `spark/postgresql/` to it. |
| `slt/agreed_corpus_test` | The agreed corpus keeps its quotas ([SQL logic tests](#sql-logic-tests), "The agreed corpus"): each feature of `fuzz/AgreedGen.Feature` has scripts under `src/test/slt/agreed/`, named by the `# feature:` line each carries, holding at least its quota of records the engine runs with the references' answer (a query, or an error all three raise; not a skip, its twin or a statement that makes a table), and each script's header gives its seeds, the tool's commit, both references' versions and the normalization rules in force. A script cut to 218 of `window`'s 600 records fails it. ~0.7 s (plans/testing/14, W6) |
| `slt/ledger_test` | The ledger of the engine's answers that differ from other engines' by design, the table under "Answers that differ from other engines by design" in `docs/gotchas.md`, which `slt_test` reads: a row it cannot read (a cell too many or too few, an id that is not lower-case words joined by `-`, a `refused-` rule with no refusal text or another rule with one, an id given twice) fails naming its line; against every script, each rule is cited by a skip or pinned, each row's pin script is one of this repo's own holding an `onlyif transformer <id>` record that is no twin, or, for a rule about files (`refused-parquet-...`, `csv-...`), a fixture manifest under `src/test/data` holding a file read or refused `by-design <id>`, and a port (`sqlite/`, `postgres/`, `spark/`, `cockroach/`, `datafusion/`, `tpch/`) holds the engine's answers only as the twins of its skips. Prints each script's skips by rule. |
| `slt/pg_expected_test` | The checker that holds each Postgres port to Postgres's output (`PgExpected`, [SQL logic tests](#sql-logic-tests)): a copy of `postgres/boolean.test` with one answer edited fails naming the record's line, its source line and both values; one with a query made a `statement error` fails as an error Postgres never raised, one with a `statement error` made a query as a query Postgres refused, one with a row dropped from a rowsort block as a row count; a `.sql` file is cut as psql cuts it (two statements on a line, a `;` in a string, a dollar quote, an E string's `\'`, parentheses, a meta-command, `COPY ... FROM stdin` rows, `standard_conforming_strings` off) with the lines psql echoes; psql's aligned output is read (a cell over two lines, a last column's `+` that is a value's, `NOTICE`, `ERROR`, `\pset null`); and each value prints as each kind of column prints it. |
| `slt/runner_test` | The runner over scripts written inline: a skip with no id, or with one the ledger does not have, is a parse error naming the line and the nearest id; a skip's conditions on other engines stay beside it; a record takes one condition on transformer; a skip whose rule is no refusal needs its twin, of the same SQL. Then the stale check: a value skip that still diverges is skipped as its rule, and its twin runs and is checked; a skipped query the engine now answers, a skipped statement error the engine now refuses, a refusal skip refused for another reason and one the engine now runs each fail as stale; a skipped record that would change a table fails; the corpus audit tallies skips by rule and keeps stale ones. Then CockroachDB's and DataFusion's formats: each directive read or set aside, and an unknown one (`let`, `system`, `kvtrace`, a letter) refused by name; an `include` read; CockroachDB's tables with an `INTERVAL` and an array column left out, `INDEX` and `FAMILY` skipped, fewer values filled by their `DEFAULT`, `INT` and `::INT` 64 bits, `·` the empty string; words compared one by one, a float to 15 digits whatever its form; DataFusion's VALUES table, its float and timestamp text and a setting set aside; an error in the other engine's words passing for the same reason only; a held record skipped unless it now passes; a statement the runner cannot carry out failing; a view reading rows inserted after it; an RE2 pattern read as Java reads it; a result no ORDER BY orders compared as a multiset, and an unsigned 64-bit column read as a DECIMAL(20,0) an `I` column takes; a held record whose LIMIT no ORDER BY fixes left unrun. Then DuckDB's format (plans/testing/34, W2): `statement ok`, `error` and `maybe` with a connection's name, an error's message read and never compared, a sort mode or a connection and a label after a query's letters, a hashed block, `mode skip` and `unskip`, `restart` and `set`, and `load` and a letter it does not have refused by name; `loop` and `foreach` unrolled, nested, over two variables and over `<numeric>`, each copy keeping its line, and a loop never closed or a list it does not know refused; an error passing on any clean refusal and `statement maybe` either way; a DECIMAL compared as the written value cast to its type, a value a line and a row a line, `(empty)`, a boolean as `1`, a float within 1%, a hash of DuckDB's printing, a label's results; `require` and `mode skip` leaving their records unrun; a column of `TINYINT` left out, an unconstrained `DECIMAL` DuckDB's `DECIMAL(18,3)`, text and numbers stored as DuckDB casts them, a setting that changes no answer set aside; and a held error record and a record a loop repeated left unrun. |
| `sql/exec/cte_materialization_test` | CTE materialization policy + the compute-once proof. **compute-once**: a counting `CatalogView` under a 3-reference CTE (`c x JOIN c y JOIN c z`) is read exactly once per partition (not 3×) and the result equals the inline self-join; **empty CTE referenced twice** still reads the source once; **dependent CTEs** (`b` reads `a`, both ≥ 2 refs) read the source once (`b` sees materialized `a`); **UNION arms sharing a CTE** read the source once; **determinism fence**: a `RAND()` body referenced twice agrees on every row (`x.r = y.r`), which inlining would not; **planner controls**: a single-ref CTE introduces no `MaterializedView` scan and never executes the body during resolve, a two-ref CTE introduces the shared MV scan; **COUNT(\*) fast-path**: `SELECT COUNT(*)` over a materialized CTE collapses to `CountStarMetadataExec` (MV `exactRowCount`, no scan); a CTE only unused CTEs read is never materialized or run; **a CTE body's join builds once** (`aCteBodysJoinBuildsOnce`: its build side published by the pass the body's materialization runs, each build and probe partition read once) |
| `sql/plan/expr_batch_test` | Parity gate for every `Expr.evalVec` override; **INT and BIGINT `+ - * /`, negation and `ABS` past their type, and a CAST to an integer from a BIGINT, a DOUBLE (NaN, past the range) or a DECIMAL past it, fail on both paths with the same `Integer overflow` message, while a fraction truncates toward zero and a remainder never overflows** (plans/robustness/18); **a conditional evaluates an operand only on the rows that need it**, on both paths: a `CASE`'s `THEN`, later `WHEN` and `ELSE`, `IF`'s two values, a `COALESCE` argument after one that is not NULL, `AND` / `OR`'s right side and an `IN` item after a match never read a CAST that would fail on a row they skip, and a row that needs it still fails with the CAST's message (plans/robustness/17); plus a strict one for CAST to DATE / TIMESTAMP (from SQL-style text with NULLs, and between the two types), which also requires `eval` to return the very `LocalDate` / `Instant` the vector boxes to, because `normalize` maps dates to epoch days and hid an `Int`. Builds 64-row batches with no-null / every-other-null / all-null placements and asserts `eval(batch, row) == evalVec(batch).getBoxed(row)` (after normalizing to the declared `dataType`) for every row. Covers: `LitExpr` per primitive type + NULL literal; `ColRefExpr` per column type; `CastExpr` between representative numeric/string pairs; `UnaryOpExpr` (`+`, `-`, `NOT`); `BinOpExpr` AND/OR 3VL truth table, comparisons (`= == <> != < <= > >=`), arithmetic (`+ - * / %`) including divide-by-zero and both-sides-null, `\|\|` string concat with NULLs, cross-numeric Int-vs-Long comparison; `IsNullExpr` over mixed / no-null / all-null inputs and over a computed expression; `FuncExpr` for the entire `Funcs.applyVec` fast-path list (`COALESCE` 2-arg / literal fallback / all-null / string, `LENGTH`, `UPPER`/`LOWER`, `TRIM`, `CONCAT` null-propagating + 3-arg, `SUBSTRING` 2-arg + 3-arg, `ABS` int + double, `FLOOR`/`CEIL`/`CEILING`, `ROUND` 1-arg + 2-arg, `TRUNC` with null-scale propagation, `IF`, `NULLIF`) plus a `SQRT` case that exercises the unknown-function fallback; `CaseExpr` 2-branch + ELSE, no-ELSE NULL default, every-row-claimed short-circuit, NULL value in branch, column-expr value; `InListExpr` literal lists per type, NULL-in-items 3VL, cross-numeric literals (Int col against Long literals via the typed HashSet path), column items (general path); `LikeExpr` literal `%` suffix / `_` single-char / `%` in middle / NULL pattern → NULL / column pattern; one nested composite (`(a + b) > 0 AND NOT(c IS NULL)`) to verify overrides compose; **a nested-FloatType regression (`(a*b)+c` and `ABS(a*b)-c`) proving `eval` narrows float arithmetic per node, found by the parity fuzzer**. Any new `evalVec` override MUST extend this suite before merging; ILIKE parity on the literal fast path (including a non-ASCII `Föö` / `FÖÖ` pair, which needs Unicode case folding) and on the column-pattern path, plus a check that ILIKE and LIKE differ on `'FOO0'` against `'foo%'`; a custom escape character on the literal and column-pattern paths, and escaping turned off; **decimal and binary comparisons, pinned to the right answer as well as to parity, since both paths once agreed on a wrong one**: decimals past double's mantissa and at four scales, a decimal against an uncast BIGINT and DOUBLE (NaN above every decimal, the infinities at the ends), unsigned byte order with prefixes and the empty array, decimal literals in an IN list (which skip the hoisted set of doubles that held `...002` for `...001`) and a BIGINT probe against decimal items; **`ABS` of a decimal**, exact at the value's own scale on both paths (`funcAbsDecimal`; both computed in `DOUBLE` and the vector path returned a `DoubleVector` under the `DECIMAL` type, the widened parity fuzzer's first finding); `ABS` of a value that is not a number, which only a binder's mistake passes it, is an `IllegalStateException` naming the value, where it was a bare `MatchError` (`funcAbsOfANonNumberNamesIt`, plans/testing/07); **two integers compared as longs past 2^53** on both paths, an INT beside a BIGINT, and the IN list's hoisted set keyed on `longValue`; **decimal arithmetic** (`binOpArithDecimal*`, `unaryMinusDecimal`): `+ - * / %` over a DECIMAL(5,2) and a DECIMAL(10,4) with each declared type pinned, every exact answer at that type's scale and a quotient rounded half up; a DECIMAL(38,18) product rounding half up where its type gives way to six fractional digits; overflow an `ArithmeticException` on both paths; and negation; **arithmetic and negation on NULL alone** (`arithOnNullAloneIsNull`), NULL on both paths where the vector path threw; **a CAST between DECIMALs fits the target** (`castBetweenDecimalsFitsTheTarget`): rounded half up to its scale on both paths, an `ArithmeticException` past its integer digits, and an integer cast to a DECIMAL read exactly at the target's scale; **a NULL scale, position or length** is NULL on both paths, from a column and from a literal, where both threw `NullPointerException` (`funcRoundWithNullScalePropagates`, `funcSubstringWithNullPositionOrLengthPropagates`); **a BIGINT position or length** is read as itself on both paths, against a reference computed in BigInt, and a negative length is the same error on both (`funcSubstringReadsAPositionOrLengthAsABigint`); and **`ROUND` and `TRUNC` at a double's edges** are pinned on both paths, NaN, the infinities, values whose digits at the scale reach 2^52, scales past a double's range either way and `Long.MinValue` / `Long.MaxValue` among them, beside the ordinary half-up and toward-zero rows (`funcRoundAndTruncAtTheEdges`); and **the vector path's fast kernels against the row path**: a literal LIKE pattern matched by string searches (`likeLiteralSegmentsMatchAsTheirRegexDoes`: every pattern shape, a prefix and suffix that overlap, middle runs found only inside the suffix, escaped `%` and `_`, an escape that is `%`, characters past the BMP and line breaks; dropping the check that a run ends before the suffix fails it), a comparison with a literal or a cast of one on either side (`comparisonWithAConstantOnEitherSide`: every operator over INT, BIGINT, FLOAT and DOUBLE with NaN and the zeros, STRING and DATE, NULLs in each column; leaving `<` unflipped when the literal is on the left fails it), every numeric cast kernel, and a narrowing past its type failing both paths with one message (`numericCastKernelsAgreeWithTheRowPath`), and a cast of a literal worked out once, one that fails still failing only where a row reads it (`aCastOfALiteralIsWorkedOutOnce`); and a run of one `String` instance answering as its first row did, in a comparison with a constant and in LIKE, NULLs and equal strings of other instances between (`aRunOfOneStringAnswersAsItsFirstRowDid`; reusing the last answer when the instance changes fails it); **`Ops.floatCompare` is one total order**, held against ranks written out (`floatCompareIsOneTotalOrder`: the infinities, the extremes, subnormals, the two zeros equal, NaN of any bits above all and equal to itself; dropping its NaN term fails it); **a widened column compares as its cast does** (`aWidenedColumnComparesAsItsCastDoes`: `CAST` of an INT, a BIGINT past 2^53 and a FLOAT to DOUBLE against eight constants, NaN and the zeros among them, on either side); **strings interleaved past four instances answer as the row path does** (`stringsInterleavedPastFourInstancesAnswerAsTheRowPathDoes`: six values, two of them equal text in distinct instances, compared and matched by LIKE, negated too; reusing another slot's answer fails it); **a simple CASE and a BETWEEN read once read a WHEN and a bound on a NULL operand's row as their searched forms do** (`aFormReadOnceReadsItsWhenAndBoundOnANullOperandsRowAsItsSearchedFormDoes`: a WHEN and a low bound that fail fail both paths, where the row path answered the ELSE or NULL; plans/testing/27, found by `expr_parity_fuzz_campaign`) |
| `fuzz/props_test` | The property runner's replay of `regressions.seeds` (plans/testing/20, W4): a property's listed seeds run before its fixed block, in the file's order, and a property with no line runs its block unchanged; a replayed seed that fails names itself and the file; the file reads strictly (blank lines and `#` comments skipped, a line that is not a name and a whole number refused, naming its line), and the file the `fuzz` library carries as a resource reads. Seen end to end on 2026-11-10 with a defect planted in the sort's first-key comparator: `checks run campaign:sort_parity` failed at seed 20261110000003 and added it, and `sort_parity_fuzz_test` then failed first at that seed, "a seed of regressions.seeds, replayed before the block" |
| `fuzz/row_oracle_test` | `RowOracle`, the comparator every fuzz property ends in, checked on its own: a comparator that is too loose makes a property vacuous and one too strict makes it red on a correct engine, and a failing property cannot say which. Pins each type's equality: a byte array by **content** (two arrays with one content are equal; a prefix, a high-bit pair and the empty array against NULL are not), a decimal by **value, not scale** (`1.0` = `1.00`, `100` = `1E+2`, while `1.000000000000000001` and `...002`, one double, stay two values, and a DOUBLE where a decimal belongs is a mismatch), and a DATE / TIMESTAMP as the `LocalDate` / `Instant` the engine boxes (an epoch-day `Int` or epoch-micros `Long` is a mismatch). `agreesWithOpsEqOnEveryNonFloatType` holds `scalarEquals` to `Ops.eq` over a pool per type (BIGINTs past 2^53, decimals at several scales, equal-content byte arrays, a leap day, instants a microsecond apart); FLOAT and DOUBLE are left out because the oracle departs from `Ops.eq` there on purpose (`NaN` agrees with `NaN`). Also the whole-row `multisetEquals` checks: order-insensitive, tolerant on floating-point columns only, multiplicity and NULL count, byte-array and decimal rows grouped by the engine's equality, and a diff that renders bytes in hex. Run against the comparator as it stood before plan 04, 6 of its 10 tests fail |
| `fuzz/sort_key_order_test` | The typed order a sort compares keys by, `SortKey.order` (a `KeyOrder`), against `SortKey.compare` over the same values boxed (plans/perf/15): one sign for every pair of each type's pool and 20 batches of random pairs a type, ASC and DESC, NULLS FIRST and LAST, every type (DECIMAL at two declared types, NULL). The pools hold what an order gets wrong: NaNs of four bit patterns (tied, above +Infinity), -0.0 and 0.0 (tied), the infinities and extremes, 2^53 and 2^53 + 1, `1`, `1.0`, `1.00` and `1E+2` against `1.000000000000000001`, `01` against `81` and prefixes, `""` and prefixes, U+E000, U+FFFD and U+FFFF against U+1F600 (UTF-16 order), lone surrogates, dates and timestamps before 1970 and at their storable extremes, and `ExprGen`'s and `DataGen`'s pools; again over each pool spilled as a sort writes a run and read back, against itself and against the vector it came from. **The order holds across chunks of every size** (`theOrderHoldsAcrossChunksOfEverySize`: each pool with and without its NULLs, three times over in two partitions, sorted by `SortExec` with its rows in chunks of 1, 2, 3, 64 and 8,192 rows, against the stable sort by `compare`: the comparisons from the chunks' arrays read names past the first chunk for every type and direction, plans/testing/21). A `Double.compare` swapped into the DOUBLE order fails it |
| `fuzz/sort_parity_fuzz_test` | A sort returns the stable sort of its input read partition by partition, row for row, ties included (plans/perf/15): `SortExec` over `DataGen` datasets of every type (narrow domains, special doubles; a fifth drawn again to 4,095 to 6,000 rows), 1 to 3 keys in every direction and NULL placement, 70% columns and 30% `ExprGen` trees, in six layouts (one partition at the default batch or small batches, 3, 4 and 8 partitions, empty ones between), spill off and at a one-byte threshold; `TopNExec` returns that sort's first `n`. Each row's keys are evaluated on it and the boxed values sorted stably by `SortKey.compare`; a float compares by its bits (each row keeps its own zero) but any NaN matches any NaN, a decimal by value (a spilled run reads one back at its declared scale). A case whose key fails on a row is skipped. `theCorpusReachesEveryTypeAndPath` holds the corpus to keys of every type, column and computed, past a few thousand rows, spill, several partitions, rows tied on every key and top-n. Each case's rows are held in chunks of 1, 2, 3, 64 or 8,192 rows (plans/testing/21), and `runsSpanChunksForEveryTypedFirstKey` requires, over 3,000 seeds, every size drawn, a run spanning chunks at each size up to 64, and a first key the sort compares from the chunks' arrays (INT, BIGINT, DATE, TIMESTAMP, FLOAT, DOUBLE, no NULL) spanning chunks in each direction. A merge that breaks a tie toward the later run fails it in the default budget. Campaign: `sort_parity_fuzz_campaign` |
| `fuzz/expr_parity_fuzz_test` | **The binder's forms for an operand read once** (plans/testing/27, W4): `ExprGen` draws a tree inside a `SwitchCaseExpr` or a `BetweenExpr` over deterministic operands on 15% of its unguarded seeds (`genBinderForm`, from a stream of its own, so the tree inside is the one the seed drew), which no query binds; `binderFormsAndAFloatModuloByZeroReachExprParity` (6,000 seeds: switches 362, a NULL operand 92, read as a wider type 15; betweens 332, a NULL bound 122; a FLOAT `%` meeting a zero divisor 9). With `BetweenExpr`'s row path leaving out its high bound, `fuzzExprParity` fails at seed 226, and passes with the forms off. **`fuzzExactIntegerArithmetic`: INT and BIGINT trees (`+ - * / %`, unary minus, `ABS`, `ROUND` / `TRUNC` at a negative scale and `FLOOR` / `CEIL`, CASTs from BIGINT, DOUBLE and DECIMAL) over values at the edges arithmetic overflows past are their exact answer, worked out in `BigInt` by `oracle/ExactIntegers`, or an `ArithmeticException` on the rows where that answer does not fit at some node, on both paths** — the one property here that holds the engine to meaning rather than to itself, since integer arithmetic once wrapped alike on both paths; `exactIntegerArithmeticReachesBothSidesOfTheEdge` asserts a row overflows on ~41% of seeds and a value past half its range fits on ~34% (plans/robustness/18; at the code before, seed 0 failed). Property-based generalization of `expr_batch_test`. Generates random type-correct `Expr` trees over random `ColumnarBatch`es (varied null masks incl. all-null / no-null, the 8192 capacity boundary + 1-row, capacity-pad tails), over all ten of the engine's value types (DECIMAL at three declared types, one per parquet layout), and asserts `eval` and `evalVec` agree per row — same normalized value, both NULL, or both throw the same exception class, or both fail on a value (two value errors on different rows reach the two paths in different orders) — via `oracle/ExprParity`. **A tree the generator built is total, so neither path may throw on it** (`ExprParity.checkTotal`), but where its own values fail (a CAST that can fail on its input, which the generator draws on purpose since plans/testing/15 W7, is one of them) (an integer past its type, a DOUBLE past a FLOAT's range, SIGN of NaN, a negative SUBSTRING length, a LIKE pattern ending in its escape character): its one partial shape, on 30% of batches, is a CAST of a guard column `g` (text an INT reads on some rows) under a `CASE` (`THEN`, a later `WHEN`, `ELSE`), `IF`, `COALESCE`, `AND`, `OR` or `IN` whose guard `ok` keeps the CAST off the rows it fails on, so a throw means a conditional evaluated an operand its answer did not need (plans/robustness/17; against the code before, seed 21 failed), and `guardedConditionalsReachRowsTheyMustSkip` asserts the shape (~19% of seeds) and a row it must skip (~17%) are drawn. Also: shrinker minimizes to a single failing node, same-seed reproducibility, the generator's own type invariant, and an **IEEE special-value coverage guard** (`generatorReachesIeeeSpecialValues` — over 13000 seeds, a float/double operand must reach an ordering comparison (~3.5% of seeds) and an `IN` list (~1%), and `NaN` and `-0.0` must each actually reach both (~0.45% and ~0.27%); those two shapes and those values were all gated OUT of the generator while the row and vector paths disagreed on them, so the guard is what stops any of the three exclusions returning unnoticed — un-gating the shapes alone would leave the property green over a corpus that cannot break them), and one **type coverage guard per type the corpus drew none of before plan 04** (`datesReachComparisonsAndInLists`, `timestampsReachComparisonsUnderAMillisecondApart`, `binaryReachesComparisonsWithEqualContentAndHighBitPairs`, `decimalsReachComparisonsAtTwoScalesAndOfOneDouble`), each asserting the shape half (the type reaches a comparison and an `IN` list) and the value half (on some row a comparison or `IN` meets two distinct byte arrays of one content, two one high bit apart, one decimal at two scales, two decimals of one double, two instants under a millisecond apart). They share one tally of `ExprGen.typeCoverage`, which names the pairs with `DataGen.ValueTag`, over 60000 seeds, because the value chains are thin: measured, each type is compared on 499-769 seeds and reaches an `IN` on 295-331, and the values meet on 163 (one content), 121 (high bit), 89 (two scales), 37 (one double) and 229 (sub-millisecond) seeds; bounds sit at least 4x below. The widened corpus found `ABS` of a decimal computing in `DOUBLE` at seed 98 (see `expr_batch_test`). **Decimal arithmetic** (`decimalArithmeticRoundsAndMeetsZeroDivisors`): each of `+ - * / %` over DECIMALs on 539-594 of 72000 seeds and negation on 360 (the shape), and answers that had to round to their declared scale on 211 and zero divisors on 130 (the value), read off every row by `ExprGen.decimalArithCoverage`; bounds ~3x below. The block was 20000 seeds until a CAST between DECIMALs began to fit its target, since sides drawn for a narrower target made rounding about half as common, and 40000 until the generator drew the catalog's every function. **Every function the catalog binds as a call** (`FunctionCatalog`'s scalar and flow entries) is drawn: `ExprGen` draws its functions from the catalog by what each takes and returns (a flow function for any type, `IF` twice as often since its condition is where comparisons come from; the functions that return a DOUBLE, an INT or a STRING whatever they are given; `ABS`; the rounding functions), each argument by its parameter, so a function added to the catalog is fuzzed the day it lands, and `everyCatalogFunctionIsDrawn` asserts each is drawn on more than 10 of 46000 seeds (the rarest, the two dozen that return a DOUBLE, on 30-65). Default run is a small fixed-seed batch (`Props.DefaultSeeds`); see [Property-based testing](#property-based-testing-fuzz) for long campaigns. Exercises the full `evalVec`-override surface + the `Funcs.applyVec` fast-path list; `ExprGen` makes 30% of its LIKE nodes ILIKE, so case-insensitive matching is held to eval/evalVec parity on both pattern paths; LIKE nodes also draw their escape character (backslash, `!`, or none) over a pattern pool that now includes `!` escapes; **a `ROUND` / `TRUNC` scale and a `SUBSTRING` position or length** reach both paths NULL beside a value and past an edge, 16 places either way or past an INT's range (`integerArgumentsReachNullAndTheEdges`, from `ExprGen.integerArgCoverage` over 20000 seeds: the shape on 702, NULL beside a value on 198, an edge on 37; bounds ~3x below), since NULL ones were held out of the generator while they threw (plans/robustness/11); **a query's `CAST(x AS DECIMAL(p,s))`** (`DecimalCastExpr`, one of the shapes a DECIMAL is drawn as, from an INT, a BIGINT, a BOOLEAN or any DECIMAL) rounds a value on both paths and passes its target's digits, an overflow both must raise alike (`writtenDecimalCastsRoundAndOverflow`, from `ExprGen.writtenDecimalCastCoverage` over 100000 seeds: the shape on 1043, a rounding on 35, an overflow on 84; bounds ~3x below; plans/testing/10); **`fuzzCatalogNulls`** (plans/testing/15 W3): every catalog call in a generated tree answers NULL on a row exactly where its entry's NULL rule or domain explains it (`oracle/CatalogNulls`), which parity, comparing the two paths with each other, cannot see; **CASTs that can fail** (plans/testing/15 W7): `ExprGen` draws text read as any type but INT and STRING, a FLOAT or DOUBLE read as an integer or as a DECIMAL the query writes, and DATE and TIMESTAMP values at the ends of their range and in year 1 and before on 10% of draws, which a CAST of a DATE to a TIMESTAMP fails past; both paths must fail alike, and `failingCastsAreDrawnAndFail` asserts each kind is drawn and fails on a row (over 40000 seeds text drawn 3331, failing 2729; a float to an integer 984 and 204; to a DECIMAL 218 and 38; a DATE to a TIMESTAMP 468 and 73; bounds ~3x below); a CAST of text to INT stays the guarded shapes' alone, so its failure still means a guard did not keep its rows off |
| `fuzz/mode_differential_fuzz_test` | **`fuzzKeyEquality`: every operator that matches, groups or ranks keys agrees with `=`** (`oracle/KeyEquality`): over string (strings of one `hashCode`, `ab` and `bC`, `abab`, `bCbC`, `abbC` and `bCab`, so a hash table meets equal hashes and tags of unequal keys, plans/testing/27, W4; with a join's table taking equal tags for equal keys it fails at seed 10, and passes over the other pairs), float, decimal and integer key pairs carrying NaN under three payloads, both zeros, the infinities and one decimal at several scales, an inner join, the same predicate over a cross join and a left join pair exactly the keys `=` pairs, and GROUP BY, DISTINCT, COUNT(DISTINCT), UNION, PARTITION BY and RANK make one group per class of `=` with its size, in every layout, spill and grace hash included (plans/robustness/21; at the code before, seed 1 failed). **`fuzzWindowFrames`: a window aggregate (`SUM`, `COUNT`, `MIN`, `MAX`, `AVG`) under a random `ROWS` or `RANGE` frame, or the default one, over keys with ties, NULLs and (for a DOUBLE) NaN and the infinities, is the aggregate over the frame SQL defines, which `oracle/WindowFrames` works out as a set rather than by search, in every layout, spill included**; `windowFramesReachWhatRowsGetsWrong` asserts a RANGE frame whose frames by value differ from what its offsets select by position on ~36% of seeds (plans/robustness/20; at the code before, seed 2 failed). **`fuzzExactIntegerSums`: `SUM` over BIGINT edge values, global, grouped, `DISTINCT` and as a window, is the exact sum in every layout, or an `ArithmeticException` in every layout when a sum does not fit** (`oracle/ExactIntegers.checkSums`); `exactIntegerSumsReachBothSidesOfTheEdge` asserts a sum overflows on ~48% of datasets and fits only because a later value brings a running sum back on ~18%, which a SUM that checked its partial sums would refuse in some layouts (plans/robustness/18).  Property-based generalization of the `*SpillTest` parity checks. Generates an in-memory dataset (`DataGen` — narrow value domains so GROUP BY / DISTINCT keys collide, tunable NULL density, 0-row / 1-row boundaries) and a single-table `SELECT` (`QueryGen` — projection / WHERE / GROUP BY / HAVING / aggregates incl. COUNT[DISTINCT] / MIN[MAX] over any column type / DISTINCT / ORDER BY / `LIMIT` over a total ORDER BY, which reaches `LocalLimitExec` + `GlobalLimitExec`), then runs the SAME `(data, query)` under spill on/off (at a threshold each case draws: a byte, a batch and a half's worth read in four-row batches, or past the input, plans/testing/21; `spillThresholdsReachEachSide` holds each to its side over 1,200 seeds), metrics on/off, and several partition/batch layouts (1 big batch, tiny batches, many partitions, empty partitions, scrambled batches: the same rows with values at their types' edges under every NULL bit and in slots past the rows, and NULL bits past the rows in every other batch, `DataGen.Dataset.scrambled`, plans/testing/27, W1) and asserts the result MULTISETS match via `RowOracle.multisetEquals` (exact on every column except `Double`, which compares with a tolerance because order-dependent aggregates accumulate in `double`). ORDER BY queries additionally assert each run is sorted. Also: a bind-reject-rate guard, a **corpus shape-coverage guard** (`generatedCorpusCoversTheInterestingShapes` — LIMIT reached, `MIN`/`MAX` over a Boolean column reached (~3.5% of seeds; the shape this fuzzer found broken under spill and that was then gated OUT of the generator until the engine was fixed, so the assertion is what stops the exclusion returning unnoticed), and columns spread across the no-NULL / some-NULL / all-NULL densities, with all-NULL asserted to stay a minority; a mis-mapped weight table once collapsed ~48% of columns to all-NULL, which grouped and deduped to nothing and quietly gutted the corpus), an **IEEE special-value coverage guard** (`generatorReachesMinMaxOverIeeeSpecialValues` — over 11000 seeds, `MIN`/`MAX` over a float column must be generated (~4% of seeds) and that column must actually CARRY a `NaN`, a `-0.0` and an infinity (~0.35-0.55% each; the block grew from 2000 when columns widened from six types to ten and the infinity count fell to 3); the shape half was always there, the value half was missing for as long as `MIN`/`MAX` over a `NaN` was order-dependent, so this property was the right one over a corpus that could not produce the input), same-seed reproducibility, and hand-written regressions (GROUP BY / DISTINCT / ORDER BY-with-ties / empty-input global aggregate / COUNT(*) metadata fast path / float-aggregate tolerance) plus a top-n regression (`LIMIT` over a total order with the cutoff between two identical rows); the `multisetEquals` unit checks live in `row_oracle_test`. Default budget is small (the engine runs ~8× per case); see [Property-based testing](#property-based-testing-fuzz) for campaigns; **`OFFSET`**: `QueryGen` emits it on top-n shapes (with and without `LIMIT`); `generatedCorpusCoversTheInterestingShapes` asserts it is generated and `offsetIsGeneratedAndObservable` runs each OFFSET query without its tail and asserts enough skips land strictly inside the result (0 and past-the-end test nothing); `regressionTopNOffsetOverTotalOrder` pins a cutoff between identical rows; **`NULLS FIRST` / `NULLS LAST`**: `QueryGen` gives ORDER BY keys an explicit placement half the time, and the oracle's sortedness check now asserts where the primary key's NULLs land (the default included), not only that its non-NULL values are monotonic; `nullPlacementIsGeneratedAndObservable` counts placed primary keys whose result holds both NULL and non-NULL values, the only results where placement is visible; `regressionExplicitNullPlacementAcrossModes` covers all four direction x placement combinations; **`SUM` / `AVG(DISTINCT)`**: `QueryGen` marks some SUM / AVG aggregates DISTINCT (drawn last); `distinctAggregatesAreGeneratedAndObservable` re-runs each such query with DISTINCT dropped over 2000 seeds and counts the answers that change; `regressionDistinctSumAvgAcrossModes` pins duplicates within and across partitions; **every column type**: `DataGen` draws DATE, TIMESTAMP, BINARY and DECIMAL columns and `QueryGen` compares them and puts them in IN lists, and one guard per type (`datesReachComparisonsOrderByGroupByAndMinMax`, `timestampsReachComparisonsOrderByGroupByAndMinMaxUnderAMillisecondApart`, `binaryReachesComparisonsOrderByGroupByAndMinMaxWithEqualContentAndHighBitPairs`, `decimalsReachComparisonsOrderByGroupByMinMaxAndSumAtTwoScalesAndOfOneDouble`) asserts the type reaches a comparison, an IN list, an ORDER BY key, a GROUP BY key and a `MIN`/`MAX` argument (and a decimal `SUM`/`AVG`), and that the column it reads there holds the type's breaking pairs (`DataGen.valueTags`); they share two generation-only tallies over 15000 seeds (10000 until plans/testing/15 widened the corpus), where each type reaches each site on 278-1069 seeds and the thinnest value chain, an `IN` over two decimals of one double, on 32; bounds sit ~3x below, with the full table in the test's comment. Decimal arithmetic reaches a projection or filter on 884 seeds, 260 of them over decimals a double adds wrong (`decimalArithmeticReachesDecimalsADoubleAddsWrong`), and a decimal `SUM`/`AVG` holds such values on 157. The widened corpus found a NULL-typed column failing every spill at seed 1796 (see `sql_engine_test`). **Decimal arithmetic in a branch list** (`decimalArithmeticReachesBranches`): over 7500 seeds the binder builds a CASE, COALESCE or IF with decimal arithmetic beside a value of another DECIMAL type on 102 seeds, and one that answers on some row with more fractional digits than its first value's type keeps on 16, read by evaluating the bound list over the dataset (`BoundPlan.decimalArithmeticBeside`, `BoundPlan.outgrows`); bounds ~3x below. The shape was gated out of the generators until plans/robustness/09 landed; run against that plan's base, the property fails within its first 1300 seeds on `SELECT DISTINCT CASE WHEN FALSE THEN c1 ELSE c1 / 0.3333 END`, whose spill could not write the quotient; **a `ROUND` scale or a `SUBSTRING` position or length that is NULL beside a value** reaches the modes (`nullScalesAndPositionsReachTheirFunctions`, read off the bound plan and evaluated over the dataset: the shape on 453 of 11000 seeds, the value on 111; bounds ~3x below), since `QueryGen` drew only non-null integer literals there while a NULL one threw (plans/robustness/11); a CAST of a FLOAT or DOUBLE to an integer is guarded to the values in range (`CAST(CASE WHEN ABS(x) < 1e9 THEN x END AS BIGINT)`), since NaN and the infinities, which a quarter of float columns carry, have no integer value (plans/robustness/18; a 2500-seed campaign block met it at seed 503831); **`TRIM`** (`trimReachesValuesWithSpacesAtAnEnd`: the shape on 709 of 14000 seeds, over a value with a space at an end on 120, read off the bound plan) and **`IN` over a FLOAT or DOUBLE column** (`floatInListsReachNaNAndNegativeZero`: 327 of 9000 seeds, meeting NaN on 117 and -0.0 on 100, as a row or an item), both kept out of `QueryGen` until plans/testing/15; bounds ~3x below; **text past ASCII** (`TextPool`, plans/testing/15 W2): a share of string columns, literals and LIKE patterns draw it, `QueryGen` writes `ILIKE` beside `LIKE`, and `textReachesEveryStringSite` asserts each of its eight classes reaches `LENGTH`, `SUBSTRING`, `UPPER`, `LOWER`, `LIKE`, `ILIKE`, an ORDER BY and a GROUP BY key and `MIN`/`MAX` (over 130000 seeds, generation only; the thinnest cell, `LENGTH` over a combining mark, is 32, the floor 9); **the catalog's functions** (plans/testing/15 W3): `QueryGen` draws every function `FunctionCatalog` binds as a call, the DOUBLE ones at their domains' edges, and `everyCatalogFunctionIsDrawn` fails when the registry has one it does not draw (over 57000 seeds the rarest, `PI`, is 81, the floor 24; it found `TRUNC` never drawn); `fuzzCatalogNulls` binds each query and holds every call it makes over its table to `oracle/CatalogNulls`; with `SQRT` of a negative made NaN again it fails at seed 59 (`SELECT SQRT(c0)` over -1), where 5000 seeds of the corpus before pass and the layout, TLP and round-trip properties pass too; **negation and NOT** (plans/testing/15 W6): `SqlRender` writes a unary minus `-(x)` and a `NOT` over anything but a leaf `NOT (...)`, and `negationsAndNotsOverCompoundsAreDrawnAndBind` asserts `QueryGen` draws a negation of a computed value (221 of 7000 seeds) and a `NOT` over an AND or an OR (181), none refused as text; a 20000-seed probe refused 115 queries, every one a branch list mixing a DECIMAL and a DOUBLE; **values at the edges and CASTs that can fail** (plans/testing/15 W7): on 40% of datasets (`DataGen.Edges`) each INT, BIGINT, DECIMAL, DATE and TIMESTAMP column draws its type's edges on 70%, and on any dataset 12% of string columns hold text a CAST reads as some types and not others; a float's CAST to an integer is unguarded on 30% of draws, and `QueryGen` reads a column's text as every other type, under an IN, in a comparison and in a SUM, MIN or MAX; every mode must agree on whether the query fails on its data and on its answer, but where a WHERE condition that can fail is there to move (`GenQuery.movableFailure`, decision 1); `failingCastsReachAnInAComparisonAndAnAggregate` asserts the shapes and their failures (over 4000 seeds under an IN on 373, failing on 135; in a comparison 134 and 49; in an aggregate 497 and 205); a 20000-seed probe refused 141 queries, every one a branch list mixing a DECIMAL and a DOUBLE; with `IntegerAvgState.merge` adding the low words alone, `fuzzModeDifferential` fails at seed 2261 (`AVG` of two smallest BIGINTs over four partitions), where 4000 seeds of the corpus before pass; **four shards**, Bazel's split of the class's methods between JVMs, since in the parallel suite the class took 164 to 165 s of its 300 (plans/testing/20, W5) and, in two, one shard took 176 s at a load of 23 once the counter checks came (four under `--config=batch1` alone at a load of 6 to 9: 11 to 59 s); **the counters of every metrics mode** (`oracle/Counters`, plans/testing/29, W6): the metrics-on and spill+metrics modes run their query step by step as `SqlEngine` runs a measured one, so the plan is at hand, and hold its drained operators to its rows (the root's `rowsOut` the rows returned, a scan's its view's, a filter's at most its input's, an aggregate's `groupCount` its `rowsOut`, a join's build and probe counts its sides', the rest in architecture §2d); `fuzzCountersUnderALimit` holds them under a LIMIT of 0 to 7 rows around `QueryGen`'s and `MetaQueryGen`'s queries over partitions of two-row batches, where operators are read in part; it shares nothing with the operators but the snapshot it reads; `countersReachEveryOperatorAndALimitThatStopsEarly` (400 seeds of each generator: every operator kind checked, the fewest a `GlobalLimitExec`'s 108, scans held to their views' rows 2687, joins to both sides 1475, an operator read in part 108; floors 30); counting batches for rows fails `fuzzModeDifferential` and the LIMIT property at seed 0 |
| `fuzz/metamorphic_fuzz_test` | Property-based **metamorphic** gate over multi-relation SQL — finds SEMANTIC bugs (wrong answers every execution mode agrees on, which mode-differential is blind to). `MetaQueryGen` builds a `RelEnv` of 2–6 base relations sharing one narrow join-key domain (of any of the ten types, a FLOAT or DOUBLE key holding NaN and both zeros; payload columns of all ten) plus a scope-/type-correct, paren-free `MetaQuery` (left-deep joins of every kind incl. self-joins, WHERE, a projection or GROUP BY core, an optional `UNION`/`UNION ALL` arm, optional CTEs incl. referenced-twice, an optional window, and an optional **top-n** `ORDER BY`-over-every-output-column `LIMIT`). Five relations, each decided by SQL semantics alone (no reference engine): **TLP** — `Q ≡ (Q WHERE p) ⊎ (Q WHERE NOT p) ⊎ (Q WHERE p IS NULL)` as multisets, partitioning `Q`'s OUTPUT via a CTE wrapper so it is sound for joins / aggregates / windows / unions / CTEs with no aggregate decomposition (partition key any type-reliable output column, FLOAT and DOUBLE included); **NoREC** — `COUNT(*) WHERE p == SUM(CASE WHEN p THEN 1 ELSE 0 END)` over a single-relation predicate (empty-relation NULL→0 normalized); **multi-relation mode agreement** — the join extension of `mode_differential` (same result multiset across partition/batch layouts, scrambled batches among them, metrics on/off, and spill); **join commutativity** — `A <kind> JOIN B ON p` ≡ `B <flipped kind> JOIN A ON p` with the SELECT list, WHERE and GROUP BY reused verbatim (sound because every reference is alias-qualified), the only relation that varies which side of a join is the BUILD side; **aggregate decomposition** — one-shot aggregation ≡ group-then-re-aggregate (`MIN`→`MIN`, `MAX`→`MAX`, `COUNT` and `COUNT_IF`→`SUM`, integral `SUM`→`SUM`), its grouped side over one partition of one batch, the three layouts and spill (plans/testing/29, W4), which drives the partial/final merge and spill-serde paths a global aggregate never reaches, and the exact `AVG`, `VAR` and `STDDEV` of integers and decimals checked a group at a time against one partition of one batch; `aggDecompositionMergesEveryAggregateBothWays` turns `sql/exec/AggMerges.counting` on and counts the merges it sees by state class, over 400 seeds into a state that took none from 6 (`DecimalSumState`) to 146 (`CountIfState`), of two from 171 to 4668, floor 2, and each exact aggregate a group at a time on 240, and stops drawing once every floor is met (at seed 286; counts only grow, so it fails where the whole block would); an `IntegerAvgState.merge` that drops the right side's count fails `fuzzAggDecomposition` at seed 1 in both JVMs (and `fuzzModeDifferential` at seed 13) — the relation that generalizes the `MinMaxState` Boolean-slot bug; the spill mode runs for join queries too (it used to be gated off around the grace-hash join spill NPE, now fixed via positional spill names — see [gotchas.md](gotchas.md) and plans/bugfixes/01). Plus a bind-reject-rate guard (≈0 over 500 seeds), a shape-coverage guard (joins / unions / CTEs / windows / aggregates / top-n LIMIT / MIN-MAX-over-Boolean all reached), a non-vacuity guard for join commutativity (it must actually run, not skip, on >1/5 of seeds — it has nothing to check for a join-free query and skips a windowed one), a coverage guard for aggregate decomposition (`aggDecompositionCoversEveryColumnType` — it must never skip, and every payload column type must reach its `MIN`/`MAX` decompositions, since `MIN`/`MAX` picks its accumulator slot from the type; reads `AggDecomposition.coveredTypes`, so it costs no query), an IEEE special-value coverage guard for the same relation (`aggDecompositionReachesIeeeSpecialValues` — over 10000 seeds the aggregated columns must carry a `NaN`, a `-0.0` and an infinity; this is the relation that drives `MinMaxState.merge`, and it is the one that would have caught `MIN`/`MAX` over a `NaN`-carrying column had `MetaQueryGen`'s payload pool not been all-finite), a `RANK`/`DENSE_RANK` order-key coverage guard (`rankWindowsReachIeeeSpecialOrderKeys` — the peer test those two apply is a float-comparison site, and it is the thinnest chain in the corpus: over 100000 seeds a rank window lands on 2045, one ORDERED BY a float column on 301, one whose float key carries a `NaN` on 38 and a `-0.0` on 27; the block is 100000 rather than 2000 because at 2000 the `NaN` count is about 1 and cannot tell rare from gone (it was 20000 until relations widened from six column types to ten and the `-0.0` count over those seeds fell to 3), and it also asserts every ordered window fills in `WinItem.orderCols`, without which a shape would drop out of the tally silently), shrinker termination + reduction, same-seed reproducibility, and hand-written regressions (LEFT/FULL join null-extension, aggregate-output partition, `NOT IN` with NULL, `UNION`/`UNION ALL`, CTE-referenced-twice, window-column partition, self-join mode agreement, LEFT-becomes-RIGHT join commutativity, Boolean `MIN`/`MAX` decomposition, a top-n `LIMIT` whose cutoff splits two identical rows, and the shape checks proving a `LIMIT` drops out once the order stops being total). Default budget is small (each case runs the engine several times); campaign via `metamorphic_fuzz_campaign`; **`OFFSET`** on the top-n shape: counted by `generatorCoversShapes`, made observable by `offsetIsGeneratedAndObservable` (same value-half check over 2000 seeds), and pinned by `regressionTopNOffsetAcrossTiedRows` under TLP and mode agreement; **`NULLS FIRST` / `NULLS LAST`** on the top-n ORDER BY: counted by `generatorCoversShapes`, and `nullPlacementIsGeneratedAndObservable` re-runs each placed query with the opposite placement and counts the ones whose answer changes; `regressionTopNNullPlacement` pins a LIMIT cutoff among NULL keys under TLP and mode agreement; **every column type**: one guard per type (`datesReachJoinsComparisonsOrderByGroupByMinMaxAndTlp`, `timestampsReachEverySiteUnderAMillisecondApart`, `binaryReachesEverySiteWithEqualContentAndHighBitPairs`, `decimalsReachEverySiteAtTwoScalesAndOfOneDouble`) asserts the type is a join key, reaches a comparison, an ORDER BY (a window's or a top-n's), a GROUP BY key, the aggregate-decomposition relation's `MIN`/`MAX` and a TLP partition key, and that the base-relation column it reads at each site but the TLP key holds the type's breaking pairs; one generation-only tally over 30000 seeds (about a second and a half; 20000 until plans/testing/15 widened the corpus), where each type reaches each site on 450 (a BINARY TLP key, which partitions only against another BINARY column) to 5727 seeds and the thinnest value chain, a GROUP BY over two decimals of one double, on 90; bounds sit ~3x below, with the full table in the test's comment; **where a decimal is added up** (`decimalsAreAddedUpOverValuesADoubleAddsWrong`): arithmetic on 1872 seeds, a SUM or AVG on 894 and the decomposition's decimal `SUM` on 5614, over columns holding decimals a double adds wrong on 383, 148 and 1119; and `generatorCoversShapes` reads 4000 seeds, where `MIN`/`MAX` over a Boolean column, its narrowest shape, is 67 against a bound of 12; the gates plans/testing/15 removed: TLP partitions a float column (`tlpPartitionsFloatColumnsHoldingNaNAndNegativeZero`: 664 of 3000 seeds, whose rows, read by running the TLP base, hold NaN on 96 and -0.0 on 45, the partition comparing with NaN, -0.0 or an infinity on 159), and joins and groups on FLOAT, DOUBLE and BOOLEAN keys (`floatAndBooleanKeysJoinAndGroupOverNaNAndBothZeros`: over 6000 seeds a join on a float key on 762, NaN on both sides on 223, -0.0 beside 0.0 on 293, a boolean join key on 362, a float GROUP BY key on 321 holding NaN on 79 and both zeros on 40); with IEEE's comparisons put back for floats (NaN neither above nor below 2.0), `fuzzTlp` fails at seed 36 on a NaN group key, which 2000 seeds of the corpus before missed; **text past ASCII** (`TextPool`, plans/testing/15 W2): string keys and payloads draw it on 35% of columns, `MetaQueryGen` writes `LENGTH`, `SUBSTRING`, `UPPER`, `LOWER`, `TRIM` and `CONCAT` (`genText`) and a predicate that runs a string column through them into a comparison, a LIKE or an ILIKE (`genTextAtom`), and `textReachesEveryStringSite` asserts each class at each string site, any arm, window and decomposition included (over 150000 seeds; the thinnest cell, `UPPER` over U+E000 or U+FFFD beside a character past U+FFFF, is 23, the floor 7); **the catalog's functions** (plans/testing/15 W3): `MetaQueryGen` draws each (`everyCatalogFunctionIsDrawn`: over 40000 seeds the rarest, `E`, `PI` and `RAND`, 66 to 71, the floor 22; it found `NULLIF` and the rounding functions never drawn), and a math function of a column is an output column TLP partitions on and a GROUP BY key (`domainNullsReachATlpPartitionAndAGroupByKey`: over 20000 seeds a TLP partition over one on 437, over a row its domain answers NULL on 125, a GROUP BY key on 803 and 206); **joins, windows, CTEs and unions** (plans/testing/15 W4): `joinsReachJoinOrderAndThePairingPath` reads the bound plan (over 3000 seeds a comma list on 534, `CROSS JOIN` on 262, four tables or more on 174, a run of three or more inner tables `JoinOrder` reorders on 190, a join on the pairing path on 446, an outer one on 198); `windowsReachEveryFrameKind` (over 12000 seeds a RANGE frame with offsets on 139, 107 of them layout-invariant, a ROWS frame on 140, `LAG`/`LEAD` with a default on 161, an expression argument on 167 and key on 474); `ctesReadCtesAndUnionArmsTakeAnyCore` (over 4000 seeds a CTE over a CTE on 507, a UNION arm with a join on 395, an aggregate on 239, a window on 63, a computed item on 89); with `JoinOrder` re-indexing the third table's columns off by one, `fuzzTlp` fails at seed 12 and `fuzzJoinCommutativity` at seed 1 on a comma list whose second table has no equality with the first, where 2000 seeds of the corpus before pass; **values at the edges** (plans/testing/15 W7): on 40% of environments (`DataGen.Edges`) each INT, BIGINT, DECIMAL, DATE and TIMESTAMP column, key or payload, draws its type's edges on 70%, and `MetaQueryGen` reads a column through a call that fails at them (`c + 1` or `ABS(c)` of an integer, a CAST of a DECIMAL to one integer digit fewer, of a DATE to a TIMESTAMP) on both sides of a join's equality, as a projection, an aggregate's argument, a GROUP BY key and a window's key or argument; every relation holds the decision 1 rule (`RelEngine.answer`: layouts agree on whether a query fails on its data and on its answer, but where a WHERE or ON condition that can fail is there to move, `MetaQuery.movableFailure`; TLP checks nothing when the base fails; a one-shot aggregate that fails where grouping it answers is a finding), and `dataFailuresReachAJoinAWindowAnAggregateAndSpill` runs each case that holds an edge value with spill on and reads the operator off the failure's stack (over 15000 seeds, 4854 at the edges, 556 failing; an integer overflow reaches a join on 155, a window on 42, an aggregate on 140 and a spill on 69, a decimal past its precision 100, 29, 72 and 56, a date past a TIMESTAMP's range 105, 29, 81 and 33; bounds ~3x below; skipped with the sharding gates open, where most of these failures are raised as an exchange is materialized, which is none of its sites, 199 seeds failing: it failed under `--config=sharded` before plans/perf/13 as after); with `IntegerAvgState.merge` adding the low words alone, `fuzzModeAgreement` fails at seed 1521 (`AVG` over a BIGINT holding 2 and the largest but one, over four partitions), where 4000 seeds of the corpus before pass **Three small relations from the literature** (plans/testing/16 W4): **TypeCheck** (`fuzzTypeCheck`, `oracle/TypeCheck`) — the INT columns stored as BIGINT and as DECIMAL(10,0) answer as the INT form does, as numbers, an INT overflow free to become an answer, never the reverse; a query with `/` is not run as DECIMAL and one with AVG or a statistic not at all (both differ by design); `typeCheckReachesEverySiteInEachWiderForm` (2000 seeds of MetaQueryGen and of fuzzTypeCheckTargeted's queries aimed at each site, INT values at the type's edges: the BIGINT form held on 2651 cases and the DECIMAL on 2629, an INT overflow answered as BIGINT on 200; each site reached in the cases it held on, the thinnest COUNT on 213 and MIN on 230; a DECIMAL comparison reading a float that is NaN, finding T1 in gotchas.md, on 2); **pivot rows** (`fuzzPivot`, `fuzzPivotJoin`, `oracle/Pivot`, plans/testing/29, W1; Rigger and Su's pivoted query synthesis) — an exact oracle for a dropped row, which TLP, NoREC and the mode relations, all metamorphic, cannot be: a row of an `ExprGen` table is chosen first, a BOOLEAN `ExprGen` tree over the table (`ExprGen.generatePredicate`, a generator of its own) is printed, bound and evaluated on that row alone by the row evaluator, and rectified to hold there (`p`, `NOT p` or `p IS NULL`); `SELECT pk ... WHERE p'` must return the row in every layout of `ModeDifferential.allModes` and from a parquet file the engine wrote a row group every two rows, where a comparison drawn beside `p'` that holds on the row (its value under `=`, `<=`, `>=`, `BETWEEN`, `IN`, `<>` another, or `IS NULL`) is pushed into the scan; for a join, a row of each of two `MetaQueryGen` relations and an ON condition rectified for the pair, beside an equality of their keys where `=` holds, and the pair must be in an inner, left, right and full join's answer and a cross join's with the condition in its WHERE, with the optimizer on and on every path `ForcedPlans` spells (the key, computed keys, two keys, none, spill, each with the sides swapped); the row evaluator is the reference and shares the kernels, so this catches a row a filter, a pushdown, a join or an exchange drops, not a kernel wrong on both paths; a budget like `fuzzTlp`'s (decision 2 (a)); `pivotsReachAPushedFilterEveryJoinKindAndPath` (over 300 seeds, 12 s at a load of 5: 276 conditions checked, 5 failing on the pivot, 8 refused, 11 holding a BINARY literal no SQL writes; rectified `p` 104, `NOT p` 101, `p IS NULL` 71; in a filter pushed into the parquet scan 127, with row groups its statistics skipped 40; over 45 join seeds 27 pairs checked, 18 hashed on their keys, each join kind holding its pair 351 times, the paths from grace hash 72 to pairing 144; floors a third below); a `FilterExec` that drops a row one of whose read columns is NULL fails `fuzzPivot` at seed 1 (`(CAST(c0 AS BIGINT) <> CAST('0.0' AS FLOAT)) IS NULL`), and TLP and NoREC at seed 4; **windows by definition** (`fuzzWindowReference`, `oracle/WindowReference`, plans/testing/29, W3) — `ROW_NUMBER`, `RANK`, `DENSE_RANK`, `LAG` and `LEAD` over a `DataGen` table of any column types with a unique `wid`, one to three ORDER BY keys of any type in either direction and NULL placement, with and without a PARTITION BY of one or two columns, in one partition, three of two-row batches, five with empty ones between and under spill at a byte, at the chunk sizes of `DataGen.ChunkRows`, held to their definitions over rows a comparator written in the test orders by the documented order (NULL the smallest unless a key says otherwise, NaN above every number, `-0.0` the peer of `0.0`, text by UTF-16 unit, bytes unsigned); `ROW_NUMBER`, which ties leave one of several, numbers each partition 1 to n within its peers' ranks, and `LAG` and `LEAD` read the row their offset away in the order the query's own `ROW_NUMBER` over the same window gave; it shares nothing with the engine but the window's answer; `windowReferenceReachesEveryKeyTypeAndFunction` (4000 seeds: every type the first key on 378 to 433, each function on 522 to 1016, one, two and three keys, a partition past a chunk on 1611, ties on 2676; every one of 300 cases run); a RANK that restarts at a chunk's first row fails it at seed 0 (and `fuzzKeyEquality`'s RANK count at seed 0, where `fuzzWindowCrossCheck` passes); **window cross_check** (`fuzzWindowCrossCheck`, `oracle/WindowCrossCheck`) — two windows of different PARTITION BY or ORDER BY in one SELECT answer as each alone joined on a unique `id`, in one partition and in three, over windows no tie decides; `windowCrossCheckDrawsEveryKindOfWindow` (2000 seeds: each of seven kinds, ROW_NUMBER, a rank, LAG or LEAD and a ROWS frame ordered by id, the whole partition, the default frame, a RANGE frame, on 522 to 607; two orders over one partitioning on 297, two partitionings on 1703; every case run); **CERT** (`fuzzCertOverJoinShapes`, `fuzzCertOverGeneratedQueries`, `oracle/Cert`) — a restriction (a WHERE conjunct, a LIMIT, an outer join made INNER, a FULL join made LEFT or RIGHT) of a plan over tables that report a size and are never read gets no larger estimate on the bound plan (but an outer join made INNER, which decision 3 keeps) and is not refused by the nested-loop guard in the query's own join order where the query is not; `certReachesEveryRestrictionAndTheGuard` (3000 seeds of join shapes, with a CTE grouping, unioning or de-duplicating a join now and then, and of MetaQueryGen over sizes drawn across the guard's thresholds: a FULL join made LEFT 984 times and RIGHT 1000, a LEFT join made INNER 3031, a RIGHT one 1984, a LIMIT and a conjunct 6000 each, the query refused in 3279; counted for the user, findings E1 and G1, a restriction estimated larger once optimized in 5 and refused only in the order the optimizer chose for it in 11). Detection: with Ops comparing two BIGINTs with < as <= (row and vector paths) fuzzTypeCheckTargeted fails at seed 275, and with WindowExec sorting a second spec by the first spec's ORDER BY values fuzzWindowCrossCheck at seed 7, where TLP, NoREC, mode agreement, join commutativity and aggregate decomposition pass their default budgets; without decision 3 fuzzCertOverJoinShapes fails at seed 2; **ten shards**, Bazel's split of the class's methods between JVMs (round-robin in the order of their names), since in the parallel suite the class took 164 to 165 s of its 300 in two (plans/testing/20, W5), and plans/testing/29 added the merges, the window reference and the pivots: in five the slowest shard took 238 s under `--config=chaos` at a load of 40 to 48, the merge guard's hundred queries a case each sleeping at their handoffs; in ten, with that guard stopping once its floors are met, 99 s under chaos at a load of 3 to 7 |
| `fuzz/sharded_mode_fuzz_test` | The metamorphic gate (TLP / NoREC / multi-relation mode agreement / join commutativity / aggregate decomposition — same generators + oracles + shrinker as `metamorphic_fuzz_test`) re-run in a **separate JVM under sharded planning**. Since `MetaQueryGen` emits top-n queries, this is also where `GlobalLimitExec` over a sharded child is exercised. The sharding levers `LogicalPlanCardinality.{MinShardableSize, BroadcastBuildThreshold}` are `val`s frozen at class load, so this target sets both to `1` via `jvm_flags`, forcing every query onto the shuffle-join + sharded-aggregate/distinct paths the default gate never reaches. It also pins `shard_count=4`, so every breaker fans out to four shards and the target exercises real nested multi-shard plans; the default seed budget is deterministic, so this stays green in seconds. The K>1 campaign-volume hard-deadlock (the helpJoin cycle, reproduced at `FUZZ_SEEDS=20000` — plans/bugfixes/02e) is FIXED by bottom-up exchange pre-materialization (plans/bugfixes/02f): the same 20000-seed campaign now completes (still run campaigns under `--test_timeout` as basic hygiene). The old exchange-monitor serialisation cliff is also gone (`ExchangeExec`'s direct-use fallback materializes via CAS-claim + latch since plans/bugfixes/02d; tree-shaped work-helping pinned by `core/scheduler_test`; a `ForkJoinPool.managedBlock` compensation variant tried in 02b wedged the pool even faster and was reverted); multi-shard routing is also covered operator-level by `exchange_exec_test`, and the wedge topology itself by `sql/exec/exchange_deadlock_stress_test`. `shardingGateIsActive` asserts the flags actually arrived (else the target would silently re-run the default gate), and `metricsLeaveAShardedPlanSharded` that a sharded join, aggregate, DISTINCT and window run on as many partitions with metrics on (they ran on one, telling the exchange under them by its class, until plans/testing/16). Scope is narrow — do the metamorphic relations still hold under sharding? — so bind-reject / coverage are NOT duplicated here. Campaign via `sharded_mode_fuzz_campaign` (same `jvm_flags`); a GROUP BY or PARTITION BY key that reads RAND() makes one group or partition per value under forced sharding (it was read again in each shard); **the counters under a LIMIT that stops early, every breaker a shard each** (`fuzzCountersUnderALimit`, `oracle/Counters`, plans/testing/29, W6; `countersReachTheExchanges`: 985 exchanges over 200 seeds, floor 300; with batches counted for rows `fuzzModeAgreement` fails at seed 2); **`fuzzKeyEquality` (`oracle/KeyEquality`, plans/testing/29, W5): the unsharded JVM's key-equality property where rows move**: under these gates the join shuffles both sides and the GROUP BY, DISTINCT, UNION and PARTITION BY run a shard each, so two keys `=` calls equal must reach one shard; `keyEqualityMovesEqualKeysOfOtherBits` asserts 592 of 2000 cases hold two such keys of other bits (a zero of each sign, NaN under two payloads; floor 190) and that the join and GROUP BY plan four shards. With `HashPartitioner` hashing a float's raw bits it fails at seed 2 (a UNION makes two groups of NaN), where `mode_differential_fuzz_test`'s property, which moves no row, passes |
| `fuzz/io_fault_loop_fuzz_test` | **The Nth file operation fails, for every N** (plans/testing/26, W2), SQLite's I/O-error loop: `IoLoopJob`, a job small enough to loop over (a CSV input its scan reads, a parquet-cached one, a join to parquet, a GROUP BY to CSV with its metrics and a validation, a window to parquet, a sort and a DISTINCT to CSV, each spilling at 8 KB, and `job.json`), runs once over an earlier run's output with every operation of the file door counted (`transformer.fault=io`: 1,236 operations, 723 of them reads), then once for each N with the Nth failing as that operation fails (`throw`) or, a read or a write, coming back short (`short`). After each the run ends; it answers as a clean run does or fails a task, or an input as a warning, with a message naming the file, and the tasks after are skipped; a thrown failure is said somewhere, but a spill directory's own deletion; every directory says what it holds; no spill directory is left but one whose own deletion failed, which the JVM's exit deletes; the leak audit finds nothing open; and a rerun with nothing armed answers as a clean run, its directories holding the record, the parts it names and its metrics alone, with no cleanup. **Halted**, a child JVM runs the job armed `io:<n>:halt` (1,239 operations from its start, its own spill directory), and the same holds at the next start. A seed is a case, not a draw (`Props.forEachSeed`): seed `s` fails operation `1 + ((s / 2) * 1000003) mod 1236`, thrown at an even seed and short at an odd, so 2,472 consecutive seeds are the whole thrown loop; under the leak audit and a serial pool, the children's too, so the Nth operation is one operation (two counts agree, `theLoopReachesEveryKindOfOperation`). A child JVM's run makes the operations of each kind the loop's own JVM's makes, and its spill directory's (two directories made, a listing), so the Nth is the same operation in every JVM (`theLoopReachesEveryKindOfOperation`); a child that does not halt prints its operations by kind beside the counting child's. The default suite runs 200 thrown seeds and three halts; `io_fault_loop_fuzz_campaign`, nightly, the whole loop both ways. The loop found five defects, each fixed (gotchas.md, plans/testing/26), the fifth by the campaign: a parquet file's footer written back only when parquet-mr listed its encodings out of order, so a child JVM made 41 writes fewer where its identity hashes listed them in order, and halts near the end never came (seeds 26111553 and 26111534, kept in `regressions.seeds`) |
| `fuzz/dag_scheduler_fuzz_test` | Property-based gate over the **job-level DAG scheduler** (`DataJob.runUnifiedDag`) — the layer above SQL execution. `JobDagGen` builds a whole `DataJob`: 1–3 CSV inputs (some pointed at a path matching no file, so their load fails), in a quarter of cases one more that no task reads (broken half the time), and up to ten `SQLTask`s whose FROM clauses reference only inputs and EARLIER tasks (acyclic by construction), each rigged to succeed, to fail in the worker (it selects a column that does not exist, so the statement still parses and `TaskDag` still recovers the same edges), or to fail a validation; two thirds of the failing tasks with an output directory and no injected message instead **fail after they start writing it** (plans/testing/06): `FailsWhileWriting` doubles `v` of the `poison` input, two part files whose second ends past INT, in a last arm, so a later partition overflows while the parts are written, and `FailsInValidation` carries a validation whose SQL overflows INT on every row, after the output is written; `DagSchedule` holds each to fail on its overflow. Task bodies are row-monotone `UNION ALL`s of unfiltered scans, so the injected outcome is exact. Per-task writer format, spill and metrics knobs are drawn too, so concurrent tasks hit the CSV and parquet writers, the shared spill directory and the metrics snapshot at once, and a share of tasks acquire a dependency through a VALIDATION's FROM rather than the main SQL (a separate edge source in `TaskDag.build`). `oracle/DagSchedule` then decides the run against what the DAG alone implies, with no reference implementation: per-task status (a task with any unhealthy upstream is `Skipped` and nothing else — transitively), results complete and in declared order, dependency ordering by timestamp (`enqueuedAt >= upstream.finishedAt` on every edge), `enqueuedAt <= startedAt <= finishedAt` with a `Skipped` task doing no work at all, skip reasons that name a real upstream, `JobResult.succeeded` iff every task succeeded, whatever the warnings say, and exactly one warning per input that failed to load (in declared order, saying whether a task reads it) and no other but, in a run a fault stopped where it failed no task, one saying the write it failed was not written (plans/testing/26), in `job.json` as in the result, a `_run.json` on disk whose status matches the in-memory result for every terminal status, **directories that say what they hold** after every run (each task's directory absent or holding a record; a `Failed` or `Skipped` one with no part or staged file; a finished one with exactly the parts its record names), and **liveness** — the job runs on a watchdog thread and a run that stops making progress fails with a thread dump instead of hanging. Coverage guards assert every terminal status is reached, that DAGs get deep enough for a transitive skip, that validation-induced edges occur, and that independent tasks really do overlap in wall-clock time. **Then it reopens the finished runs the way the GUI does** (`oracle/Hydration`): the same job written as a job directory through `JobFiles`, opened in a `JobSession` with the case's output directory and an execution time (and, before that, the last run fed to a session through `RunFlow`'s listener as the GUI's Run feeds it, its callbacks in the order they came, then held to a fresh reopen field by field, as `JobSessionLiveTest` does: `checkLive`, every case without an adversarial task name), and every task the session rebuilds held to the `TaskResult` its run returned — status with its reason or its failed validations and their sample rows, rows, `enqueuedAt` / `startedAt` / `finishedAt`, and an output path only where the run wrote output — together with the session's `job.json` (verdict, warnings, execution time, one entry per task with its `runFile`), its run picker (every run directory on disk, newest first) and each task's partition picker (every directory the task's templated path rendered to, newest first). For that a case may write under a templated run directory, append a templated partition one to three segments deep to a task's output, and run twice (an hour later, a day later, or a day earlier as a backfill); the session is opened at the latest run's time, then through the run picker at every other run, then fresh at each earlier time. Only a record that names a task is that task's. A task `job.json` names comes from the record its `runFile` points at; if that is missing, unreadable or another task's, from the task's own record of the same run under its output path; else from its `job.json` entry, which must equal the run's result but for the failed validations' sample rows, with `JobSession.summaryReasonFor` saying what became of the record and a run-log line per such task (the rules the user chose in [plans/robustness/15](../plans/robustness/15-what-a-reopened-run-shows-without-its-record.md)); a memory-only task has only its entry, with no warning. **Last, each case damages the latest run's files one way** (`JobDagGen.Corruption`: a `_run.json` deleted, cut short inside its object, or followed by garbage; `job.json` deleted, or pointing a `runFile` at a path that does not exist; two records swapped) and reopens the tree under the same rules: the job loads, nothing throws, every task is what its surviving source carries or `Pending` when nothing on disk names it, and the session warns of a run directory with no readable `job.json`. **Half the cases draw adversarial text** (`JobDagGen.AdversarialStrings`: quotes, backslashes, newlines, tabs, every control character, text past the Basic Multilingual Plane, halves of a surrogate pair, invisible characters, text shaped like the JSON around it or like a template, the empty string, and a 100KB stack trace) for half their task names (`SQLTask.name`, the view kept as the identifier), for the message nearly every `Fails` task throws (injected through `JobCase.executor`, which `DagSchedule` holds the recorded reason to verbatim, and which throws every other one as a `LinkageError`, an `Error` the runner must turn into the task's failure as well: before plans/robustness/14 the run waited for ever on it, which the liveness watchdog reports), and for the names of failing validations, sometimes two whose sample files would share a name; the property is that hydration reproduces each string. A directory job names a task after its directory, so a session cannot match an adversarial name to the job it opened: those tasks reopen from their records on disk, and their names come back through the session's `job.json` and partition pickers. A second guard asserts the corpus reaches record-backed and memory-only tasks of every status, templated run directories, partitions of every depth, tasks with two partitions, two-run layouts, rewrites in place and backfills, and that real sessions rebuild tasks from both sources, list two runs and two partitions, and are opened all three ways; a third that every corruption is drawn and, over real runs, applied and reopened, and that damaged sessions reach every rule: a task rebuilt from its entry because its record is missing, unreadable or another task's, a task's own record found after its pointer failed, a record found on disk with the warning that `job.json` is gone, and an unknown task; a fourth that every adversarial string is drawn as a name, a message and a validation name, that pairs sharing a sample file name are drawn, and that over real runs every path back (a name through `job.json` and a record, a message through both, a validation name through a record) is taken and every string returns; and a fifth that the corpus declares inputs no task reads, broken and healthy, that some case's tasks all succeed beside a broken one (the one shape where a warning meets a succeeded run), and that some task reads two broken inputs. **Three tenths of the cases stop one run with a fault first** (`JobDagGen.FaultPlan`, plans/testing/06): a random point of `core.Faults`, at its first, second or third reach, armed to throw as a failed write or a full disk does, over a fresh directory or the run's own clean output; the stopped attempt must fail at most the task the fault hit (its message is the fault's) with the tasks after it skipped, leave each record its run's own with its status, `Running` for a task that failed or was skipped, or, where the fault kept the run from writing one, the record that was there before; its directories must say what they hold; and a session reopening it must show a task whose record says `Running` as `UiTaskState.Unfinished`, never as succeeded (`Hydration.checkUnfinished`). Then the run reruns clean and must pass every check above: the rerun a failed run gets needs no cleanup. **A tenth of the cases with no fault stop one run as a JVM out of memory stops it** (`JobDagGen.StopPlan`, plans/testing/26 W6, finding 7): the task's query throws `OutOfMemoryError` (`JobCase.executor`, which finds the query by its text, a text no validation may share: a check with it took the stop meant for another task at seeds 126 and 31111775, in `regressions.seeds`), and `DagSchedule` holds the stopped run to it: that task failed `out of memory (...)` with what to do, the run's error says it stopped after it, every task that had not started is skipped `not run: <why>` and did no work (one queued in the pool before the stop and picked up after keeps its `enqueuedAt`, and gets `onTaskEnqueued` and `onTaskFinish`, the listener protocol's case), the tasks after a skipped one are skipped too, and every record, `job.json` (its error too) and directory say so; then the run reruns clean. `generatorCoversStops` holds that stops are drawn and, over real runs, fire and skip a task `not run`. Two more guards: `generatorCoversWriteFailures` (both new outcomes drawn where they run, over 2000 seeds, and failing for real on their overflow) and `generatorCoversFaultPoints` (every point drawn over 2000 seeds, and every point reached by some stopped run, one of which leaves a task a session reopens unfinished; all ten within about sixty stopped runs at the default seed). The guards that need real runs reopen generated cases from the base seed until they have seen what they assert, up to a cap (`sessionsUntil`), so a rare shape is sought rather than hoped for in a fixed sample: a fixed sixteen-case sample missed a rebuilt `Failed` task at two of the campaigns' base seeds. Found two real runner defects — the memory-only-feeder run-time failure and the
manifest that could not reach a Failed or Skipped task's `_run.json` — and, reading those runs back, three in the GUI's hydration (a dropped `enqueuedAt`, an output path for a task that wrote none, newest-first orders cut to the millisecond) and two in the records (half a surrogate pair failed the write of every record holding it, and a validation's sample file name could collide or run past 255 bytes) (see
[gotchas.md](gotchas.md)). Campaigns: `dag_scheduler_fuzz_campaign`, `sharded_dag_scheduler_fuzz_campaign` (sharding gates on, so task bodies build exchanges while the scheduler fans out tasks) and `starved_dag_scheduler_fuzz_campaign` (the same, with `scheduler.parallelism=2` — up to ten tasks each fanning nested work onto a two-thread pool, the pool-starvation shape). The `Hydration` oracle also holds `job.json` to the run's lineage: its `inputs` list every generated input by name and path, a broken or unread one too, and each entry's `readsInputs` and `readsTasks` are the FROM sources the generator drew for the task, never the task its validation reads; **the listener protocol** (plans/testing/30, W6), its tenth invariant: every run is made with a recording listener, and every input gets `onInputStart` then `onInputFinish` on one pool thread, every task that ran `onTaskEnqueued` on the calling thread then `onTaskStart` and `onTaskFinish` on one pool thread, every skipped task one `onTaskFinish` on the calling thread, each task's first callback after the last of everything it reads, and the result passed the one returned; 15% of cases draw a listener that throws on every call, an exception or an `Error` by turns, and such a run is the same run with one more warning, last, counting the calls (`generatorCoversThrowingListeners`: 314 of 2,000 seeds draw one, 3,084 of 20,000); **the inputs' formats** (W9): a quarter of the inputs are parquet files the engine writes, a third of the rest CSV files read in ranges of 100 to 400 bytes and padded so each is cut, so an input's load submits `CsvSplit`'s range scans to the pool from a pool thread (`generatorCoversInputFormats`, over 20,000 seeds: 9,269 parquet and 9,356 ranged inputs a task reads, 23,034 partitioned outputs; a ranged input read as 4 partitions) |
| `fuzz/frontend_fuzz_test` | Property-based gate over the SQL **frontend**: what the engine does with text it is not already expected to handle, where every other SQL fuzzer renders its own typed AST and so can only write the supported grammar. `SqlTextGen` writes text over `t(a, b, s)` / `u(a, b)`, the catalog `UnsupportedClauses`' examples are written against. **`CleanRejection`** (mutated queries from every generator, the clause table spliced everywhere, typing queries over all ten column types (every function, aggregate and CAST type the catalog has, read from `FunctionCatalog`, conditions in each position, the text operators), casts of text through every pooled operator): a text binds and runs, or fails with an `IllegalArgumentException` naming what the user wrote, or fails while running on a value (a cast, a decimal or integer overflow, a `NaN` widened to a decimal or cast to an integer, a computed LIKE pattern ending in its escape or a negative SUBSTRING length, a date or timestamp past its range); never an internal exception class, an internal marker in the message (a slot name, a JVM local, a qualified or CamelCase class name, an identity hash, an invariant's text), or a rejection that waited for the data. A known defect is recognized from what was thrown, with its plan in `plans/robustness/` and a repro `everyKnownDefectStillReproduces` runs, so a fix fails the suite until its entry goes; none is known today, and the last three come out clean on their repros (`literalsAndDeepTextAreRefusedCleanly`): plan 13's number outside its type's range, and plan 14's expression nested past the stack and unclosed parentheses that ran the parser into its time limit, refused now at once; the three plan 11 fixed (a function, an aggregate or a condition over a type it cannot take, a NULL scale or position) come out clean on their repros and on the text operators beside them (`argumentsOfTheWrongTypeAreRefusedCleanly`); the six plan 10 fixed (a parse error naming the parser's class, a refusal naming a JSqlParser class, a refused node rendered through a `toString` that throws, a pooled failure wrapped in `ExecutionException`, aggregate slots in an ungrouped column's error, `CAST(boolean AS DOUBLE)` a `NumberFormatException`) are findings again if they return, which `cleanRejectionClassifiesFailures` checks on throwables made to order; the corpus guard asserts the mix of outcomes and that every mutation gets past the parser. **`NoSilentDrop`**: every entry of `UnsupportedClauses.audits` with an example, in each of eight contexts and, for an expression-level entry, its fragment at every one of 15 value, 12 predicate or 4 star positions (4848 cases, enumerated, not sampled) is refused at bind time, and the guard requires each to fire its own rejection nearly everywhere a supported query binds (`everySpliceSiteIsAValidHost`); 55 honoured clauses at their positions (OFFSET, LIMIT, FETCH FIRST, TOP, NULL placement, DISTINCT aggregates, ILIKE, ESCAPE, HAVING, joins, frames) keep their meaning in six contexts, with a guard that each is observable (the query with it and without it differ) on a share of seeds; 38 constructs beyond the table's reach (a statement after `;`, a repeated tail clause on a query and after a UNION's last arm, a CTE named twice, a JOIN without the ON its kind takes or with one it does not, a NOT hung on an operator's left side, string literals side by side and a string literal as a column or a table alias, an ORDER BY name two output columns have or that an alias shadows inside an expression, a sort, group or partition key that reads no column, a LIKE pattern ending in its escape and a negative SUBSTRING length) must each be refused cleanly in every context it sits in. **`SyntaxEquivalence`**: 53 shapes of two or more spellings agree on column types and rows (BETWEEN, negation, IN, parentheses, five join spellings, the row-count spellings, NULL placement as a sort key, every inert spelling of the audit, an ORDER BY output name or an aggregate's alias against its position and its expression), each observable against a query that drops its subject, a name in double quotes, backquotes, another case and a quoted alias and a doubled quote in a literal among them (plan 13 fixed both, which were known disagreements). Plus the oracles' sensitivity checks (each reports a drop or a disagreement it is shown) and a lexer that renders every text back exactly. Campaign: `frontend_fuzz_campaign`; **text past ASCII** (plans/testing/15 W2): `t.s` holds a slice of `TextPool` on two tables in five, `{p}` and `{pat}` take its patterns, nine spelling shapes read `s` at each string site, `textReachesEveryStringSite` asserts each class at each of them over 140000 spelling and honoured cases (the thinnest cell, `SUBSTRING` over U+E000 or U+FFFD beside a character past U+FFFF, is 39, the floor 12), and `theIlikeDisagreementIsKnownOnlyOverAnUnpairedLetter` holds finding F1, the ILIKE shape over a dotless i or a dotted capital I, to its own values; with Java's full case mapping put back, `fuzzSyntaxEquivalence` fails at seed 1488 (`LENGTH(LOWER(s))` 2 over a dotted capital I), where 6000 seeds of the corpus before pass; **every type in the catalog** (plans/testing/15 W5): `t` holds a DECIMAL(9,2) `d` at several scales, a DOUBLE `f` holding NaN, both zeros and the infinities, a DATE `dt`, a TIMESTAMP `ts` and a BINARY `bn`, and eight spelling shapes read them (`BETWEEN` over `d` and over `dt`, its bounds as DATE literals or as text, `IN` and `NOT IN` over `f` with NaN and -0.0 items, `COALESCE`, `CASE` and `IF` over `d` beside the INT `a`, `NULLS LAST` over `ts`, GROUP BY `bn` against PARTITION BY, DISTINCT `f` against GROUP BY) and six honoured clauses; `everyTypeOfTheCatalogMeetsItsValues` asserts each meets its breaking values (over 40000 seeds the thinnest, DISTINCT over `f` holding NaN and -0.0, on 95), and a 20000-seed probe of the two non-vacuity guards (`FUZZ_PROBE_SEEDS`) refused no spelling and no honoured clause |
| `fuzz/plan_roundtrip_fuzz_test` | Plans as SQL over every query generator: each query `QueryGen`, `MetaQueryGen` and `SqlTextGen` (texts and both spellings) write that binds prints (`PlanSql`) as SQL that binds back to its own plan once names are set aside (`PlanRoundTrip`; the binder folds a negated number into the number itself, plans/testing/27) and, held for the user, the cast a NULLIF's second argument takes beside a DOUBLE literal first (docs/gotchas.md, "What the plan round trip held out"), prints again to the same text, answers as the query does, and its optimized plan, printed and run with the optimizer off, answers so too. The guard holds the corpus to every plan node, join kind, both unions and every expression but the two the binder makes only for an operand that reads `RAND()`, and the printer to all but 1% of the plans that bind; `plan_roundtrip_fuzz_campaign` is its `fuzz`-tagged campaign |
| `fuzz/names_fuzz_test` | The names a statement reads (plans/testing/28, W1): the views `TaskDag.viewsRead` finds, which a job waits for, `transformer query` and the viewer register and a run records as lineage, are the views binding the statement reads (a catalog whose views record a read of their schema), over every `QueryGen` and `SqlTextGen` query as it is and in three contexts that shadow its tables with CTEs of their names (a CTE whose body is the query, the table copied into a CTE and a CTE of its name over the copy, the first inside another CTE's body), and over `MetaQueryGen.generateShadowing`, whose CTEs take its relations' names on seven draws in ten and read the relation they are named after on half of those. The guard (200 seeds of each) holds the corpus to at least 800 statements that bind (1483), 400 that shadow a table (1142) and 200 that read a table in the body of a CTE of its name (682), and shows the rule `viewsRead` had before, every CTE's name left out everywhere, failing on at least 100 (1011). The property found two crashes of `TablesNamesFinder` before the fix it was written for: a window frame written as its start alone and a CTE that changes a table. W2: **a SELECT item written as its GROUP BY key reads it** (`fuzzASelectItemWrittenAsItsGroupByKeyReadsIt`): a key over `SqlTextGen`'s reference table, one to three levels of COALESCE, NULLIF, CASE, arithmetic, comparisons and IN over a column, its literals of every type and NaN, both zeros and both infinities of a FLOAT and a DOUBLE (`genGroupKey`), binds as the SELECT item beside `GROUP BY` the key, `GROUP BY 1`, a HAVING and ORDER BY of it and a window's PARTITION BY it, and a SELECT item with one of the key's FLOAT or DOUBLE zeros of the other sign does not; the guard (200 keys) holds every key to bind (200 do) and each literal kind to a share (the thinnest, `-0.0`, 10) and the zero flips to 16 (33). It fails at seed 5 with the case-class equality it replaced |
| `fuzz/vector_forms_fuzz_test` | **One answer for every way a vector can hold the same values** (plans/testing/27). **Scrambled columns** (`fuzzScrambledColumnsReachEveryOperator`, W1): each `DataGen` table read by a battery of queries whose every operator reads its columns bare (a sort, a DISTINCT, a GROUP BY and a global aggregate of COUNT, MIN, MAX, COUNT(DISTINCT) and SUM over each column, a window, an equi-join and a left join, a union, a filter on NULL, and IS NULL, COALESCE, IN, a CAST, arithmetic, a negation and comparisons over each), answering alike from the table and from its scrambled copy (`DataGen.Dataset.scrambled`), or failing on the data in both: the differentials' scrambled layout reaches an operator only where a generated query reads a column bare, and a projection, a cast or a gather makes new vectors whose NULL slots hold the zero `setNull` writes; `scrambledColumnsReachEveryOperatorWithANullRow` (2,000 datasets: each kind of operator reads a column holding a NULL on 1,302, the floor 400). Detection: a SUM that adds an INT's NULL slot into its total (`LongSumState`'s batch and grouped loops), invisible while `setNull` writes zero under the bit, fails it at seed 39, `slt_test`'s `scrambled` mode in two of its eight shards (the three layout modes before it agree) and `sql/exec/scramble_test` under `--config=scramble`, where `mode_differential_fuzz_test` and `metamorphic_fuzz_test`, their scrambled layouts included, pass their default blocks. Default 300 seeds, a few seconds. **A literal as a column** (`oracle/LiteralsAsColumns`, plans/testing/27, W2): every query `QueryGen`, `MetaQueryGen` and `SqlTextGen`'s honoured clauses write answers as its bound plan with each literal a column of its value does (`CASE WHEN TRUE THEN lit END`, which no kernel takes for a constant), run as it is, never printed (SQL would bind `CASE WHEN TRUE THEN 1.5 END` a DOUBLE where the plan holds a DECIMAL), as a multiset, or both fail on their data but where a condition that can fail is there to move: each fast path the perf rounds wrote for a constant against the general path it stands for. A cross join's TRUE and a `RAND(seed)`'s seed are kept; a query reading RAND() or the clock is not checked. `eachCorpusReachesEveryKernelFamily` counts, per corpus, the batches each family of `sql/plan/Kernels` took (`compareScalar`, `compareWidenedScalar`, `answerByInstance`, LIKE `Segments`, a folded CAST, a hoisted IN set, a no-NULL arithmetic loop: a `LongAdder` a batch, read only by tests) and requires each at a third of its count over the guard's 300 seeds; `QueryGen` reached every family before it, `MetaQueryGen`'s IN lists of a literal (`asInList`, a comparison `x = lit` or `x <> lit` written as `x IN (lit)` or `x NOT IN (lit)`, from a stream of its own) and `SqlTextGen`'s spelling of an INT beside a DOUBLE are new with it. **The row evaluator against the vector one** (`oracle/RowPath`, W3): each `ExprGen` tree printed as SQL over its batch as a table with a unique key `k` (`==` and `!=` as the `=` and `<>` the binder makes of them), `SELECT k, e` (a batch at a time, `Expr.evalVec`) and `SELECT k, LAG(e, 0) OVER (ORDER BY k)` (a row at a time, `Expr.eval`, as a window reads a LAG's value) give every `k` the same value (`RowOracle.scalarEquals`: NaN one value, `-0.0` not `0.0`) and fail on their data alike, with no hook in the engine: the row path is every parity test's reference and production's for a window's arguments, LAG, LEAD and a conditional's fallback, and no corpus ran through it as SQL. `rowPathTreesBindAndReturnRows` (600 trees: 528 checked, 1 refused by the binder, 71 holding a BINARY literal, which no SQL writes) requires nineteen in twenty of the printable trees checked. No tree answered otherwise a row at a time. Detection: `IF`'s row path reading both its values, as the vector path's guard never does, fails `fuzzRowPathOfExpressionTrees` at seed 44 (a guarded CAST of `'2147483648'` to INT). **The generators' new shapes** (W4). The binder's two forms for an operand read once, over deterministic operands in the generators' plans (`oracle/BinderForms`, `fuzzBinderFormsOf*`): up to three expressions of a QueryGen or MetaQueryGen plan become `CASE e WHEN e THEN e ELSE e END` as a `SwitchCaseExpr`, and conditions `CASE WHEN c BETWEEN c AND c THEN p ELSE p END` as a `BetweenExpr` over a column `c` the condition reads, both of `e`'s and `p`'s value on every row; the plan runs as it is, through the optimizer's walks of both nodes (`ColumnProjectionPushdown`, `JoinSideAnalysis`, `PlanValidator`), and answers as the query, and printed it binds back to its own plan, each form read as the searched CASE or the two comparisons its text binds to (`PlanRoundTrip.normalize`); `binderFormsReachTheOptimizersWalks` (400 seeds of each: 583 plans checked, 1,104 switches, 189 betweens, in a filter 308 times, a join condition 172, a projection 512, a GROUP BY key 94, a HAVING 49, a window's keys and argument 37; a form wraps an expression of twelve nodes or fewer, and a printed plan JSqlParser backtracks over to its time limit is not bound back). LIKE's `Segments` against the regex (`fuzzLikeSegmentsAgainstTheRegex`) over patterns of one to four runs of `a` and `b` between `%`s and texts of up to ten letters, half the pattern with its `%`s filled in (`likeSegmentsReachOverlappingRuns`, 4,000 patterns: 2,209 of several runs, 497 repeating a run, 29,836 texts matched and 18,164 not); `exprGenLikePatternsHoldSeveralSegments` (13 of 4,000 `ExprGen` trees hold a constant LIKE of several runs, floor 4). Strings, decimals and byte arrays met as one instance and as two (`freshInstancesReachAGroupByADistinctAggregateAndAJoin`, 3,000 seeds: adjacent cells equal and two instances in a GROUP BY key on 325, a DISTINCT aggregate's argument on 54, a join key on 1,146; one instance shared by two cells on 323, 55 and 989). Key lists of nine to twelve columns of the packed codec's types and a key of type NULL (`fuzzWideAndNullTypedKeys`: GROUP BY, DISTINCT and a self-join against a pass over the rows; `wideKeysReachTheSecondNullByte`, 1,000 seeds: a NULL past the eighth key on 684, a NULL-typed key on 489). Detection: a ninth key's NULL bit written into the first byte fails the wide keys at seed 3; an identity cache that takes two equal instances for two keys (a GROUP BY's adjacent rows) fails the scrambled-columns battery at seed 9 and passes it over the instances `DataGen` drew before; a `Segments` match that lets a middle run overlap the suffix fails at seed 22 (`'babba' LIKE '%ab%a%bba'`). `vector_forms_fuzz_campaign` is its campaign |
| `fuzz/eet_fuzz_test` | Value-preserving rewrites, EET's relation (plans/testing/16 W1, `oracle/Eet`): every query `QueryGen`, `MetaQueryGen` and `SqlTextGen` write (the honoured clauses in their contexts and both spellings of a shape), its bound plan with up to three subexpressions each wrapped in a form that cannot change its value, printed and run twice a case, answers as the query does, as a multiset, or both fail on their data, but where a WHERE or ON condition that can fail is there to move. `rewritesReachEveryPositionAndForm` (generation and binding, 3000 seeds of each generator) holds every position to a share, the thinnest a window's argument at 115 of 14980 queries, every form, the thinnest the repeated IN item at 138, and failing branches planted at 4784; `rewrittenQueriesReturnRowsAndTheirTextBinds` holds two thirds of the queries rewritten to return rows (1033 of 1497) and every rewrite to bind (none refused, unparsed or unprintable at 300 seeds; `FUZZ_PROBE_SEEDS=4000` bound all 38185). With `CaseExpr.evalVec` evaluating every THEN over the whole batch (plans/robustness/17's defect) all four properties fail within 25 seeds, and with `FilterPushdown` dropping a conjunct under a CASE `fuzzMultiRelationQueries` fails at seed 22 and `fuzzSpellings` at 108. Its first finding was the printer's: a CAST of a condition printed without the parentheses JSqlParser needs (found by the `rewritten` slt mode). `eet_fuzz_campaign` is its `fuzz`-tagged campaign |
| `fuzz/forced_plan_fuzz_test` | Forced plans, DQP's relation (plans/testing/16 W2, `oracle/ForcedPlans`; decision 2 taken overnight as recommended, orders written into the text and run with the optimizer off and on): every plan the engine can be made to choose for one `MetaQueryGen` query gives one multiset. `fuzzJoinOrders` writes the leading run of inner joins in every order of four tables or fewer and 24 of a run of five or six, each condition on the first join that has its tables, and runs each with the optimizer off (the written order, cross products first where they come first) and on (`JoinOrder` choosing from it); `fuzzStrategies` respells every join of the optimized plan six ways (on its key, on computed keys `COALESCE(k, k)`, on two keys, on no key `CASE WHEN p THEN TRUE ELSE FALSE END`, the first two again with spill on), the sides swapped at every join on a coin, printed and run as written. Guards: `joinOrdersReachRunsOfThreeOrMore` (3000 seeds: a leading run of three tables checked on 414, four on 22, five or six on 28), `joinOrdersRunAndHold` (600 seeds: 1036 orders held with the optimizer off, 1037 on, 258 cases in another order than written), `strategiesReachEveryPathAndCodec` (600 seeds: the broadcast path 1854 joins, in waves 240 (a FULL join; its floor held under the default gates only, since with them open a FULL join over sides of known sizes is sharded, 36), grace hash 1396, pairing 1358; the long codec 468, packed 2017, single object 748, object 257, read off the physical plan and the metrics node). With `JoinOrder` re-indexing the third table's columns off by one both properties fail (orders at seed 7, strategies at 72), with the pairing path dropping its last wave at seeds 22 and 12, and with grace hash sending the probe side's STRING keys to the next bucket `fuzzStrategies` fails at seed 210. Reading a join's path off its plan found that metrics unsharded a sharded plan (fixed). `forced_plan_fuzz_campaign` is its campaign; **a failure on its data as the plan is made is the query's own** (`regressionAFailureOnItsDataAsThePlanIsMadeIsTheQuerysOwn`: a CTE read twice is computed as `joinPaths` plans the respelled query, and its overflow left the property; found by the first nightly `forced_plan` campaign at seed 20261110027679, the case that seed draws, plans/testing/20); **each case leaves no spill directory** (`leavingNoSpillDirectory`, checked after every case of both properties, so a failure names the seed, where the class's `@After` saw what a whole property left and named no seed; a directory left is deleted as it is named); **a partition executed before one that fails is closed** (`aPartitionExecutedBeforeOneThatFailsIsClosed`: a UNION ALL whose arms each spill a window, which reads its input as its partition is executed, the second arm's input overflowing; the run as written executed every partition and left the first arm's window, and its spill directory, open, one for each strategy with spill on; found by the closing nightly's campaign, 2026-11-24, at seed 20261124024813. Every test that runs a plan it made now executes it through `RelEngine.executed`, which closes those as `SqlEngine` does) |
| `fuzz/sharded_forced_plan_fuzz_test` | The strategy half of `forced_plan_fuzz_test` in a JVM whose `jvm_flags` open the sharding gates, as `sharded_mode_fuzz_test`'s do: every join on a key runs per shard and the spelling with no key pairs row by row unsharded, so one join is held sharded against unsharded in one JVM, which the class-load gates otherwise rule out; `strategiesReachThePerShardAndPairingPaths` (600 seeds: per-shard 1455 joins, pairing 1358, grace hash 1396) and `shardingGateIsActive`; with the pairing path dropping its last wave it fails at seed 12, with grace hash misrouting a STRING key at 210 |
| `fuzz/join_truth_fuzz_test` | Known join answers, TQS's relation (plans/testing/16 W3, `oracle/JoinTruth`): a wide table split along its keys into a fact table and dimension tables, and about five queries over each split walking the keys (every join kind, a WHERE of comparisons with literals, a projection or COUNT(*), COUNT, SUM, MIN and MAX grouped by a column), each held to the answer `JoinTruth.expected` works out from the tables without the engine, as a multiset. `queriesReachEveryKindAndBothUnmatchedSides` (1500 seeds, 7550 queries, 5306 answers holding rows): an INNER join on 2290, LEFT 2252, RIGHT 1443, FULL 1511, a left row padded on 2573, a right row on 1984, three tables or more on 2108, a NULL key on 3162, a WHERE on 4468, a GROUP BY on 3751; `theEvaluatorKnowsEachJoinsAnswer` pins the evaluator on a split written out by hand. With a padded row losing its preserved side's first value in `HashJoinExec`, on every path, it fails at seed 2, where TLP, NoREC, mode agreement, aggregate decomposition, EET and forced plans pass their default budgets and join commutativity fails at 135. `join_truth_fuzz_campaign` is its campaign |
| `fuzz/parquet_fuzz_test` | Property-based gate over the parquet reader against files it did not write (plan 06). `ParquetGen` writes a glob of one to three files with parquet-mr (`read/parquet:external_parquet`), never our writer: each column of the view has an engine type and each file stores it in one of the layouts parquet allows for it (33 in all: every timestamp unit and `INT96`, every decimal layout, plain, narrow and unsigned integers, `FLOAT16`, the text and byte annotations), so one glob can store a column several ways; a later file may reorder the columns, carry one the first lacks, or allow NULLs the first does not. Values are drawn as stored bits from pools that put each type's edges side by side; row groups are cut exactly (one row, several, an empty file, NULLs either side of a boundary) and each laid out its own way (dictionary, dictionary overflow, pages of one row, v1 or v2 pages, byte-stream-split floats, every codec the reader decodes: SNAPPY, GZIP, ZSTD, LZ4_RAW, and Hadoop's LZ4); the view is read at every batch size and partition target, through a projection and a pushed-down predicate. `oracle/ParquetDifferential` checks, in order: parquet-mr reads each file as the generator says (its row groups, and every value as parquet-mr's own stringifier prints it, against `ParquetGen.Kind.rendered`, which reads the stored bits by the spec with `java.time` and `java.math`); the view's schema; every row in order, each cell `RowOracle.identical` to `Kind.expected`, or the read fails naming the column for a MILLIS value past a long of microseconds; `exactRowCount`; partitions as whole runs of row groups (one per group at a one-byte target, one per file at the default), read in reverse too; a projection, through partitions past the first group; and pushdown soundness, the rows the predicate keeps from the pushed scan against the whole one. Found two wrong answers, both fixed (see `parquet_external_format_test`): a string range pushed against statistics in UTF-8 order (seed 1203) and a negative bound on an unsigned 8- or 16-bit column (seeds 9494 and 18048). Guards: every layout, the row-group, glob, page, encoding and codec shapes, the values each type is misread on, the shapes of both pushdown defects (`generatorReachesEveryLayoutShapeAndValue`, 4000 generated seeds, bounds 3-60x below the counts over 20000), real reads that project past the first group, push, skip groups and fail as the format requires (`readsReachLaterGroupsSkippedGroupsAndFailures`), and the oracle reporting a misread value (`theOracleReportsAMisreadValue`). Since plans/testing/22 a column's name may hold what a path into the file could misread (a dot, a dot at its end, which parquet-mr's split drops and so may name the plain column before it, a space, a double quote, a character past ASCII, capitals; the file's schema is built under the real names, `PqFile.messageType`, since parquet-mr's schema text cannot spell a space), and each file's footer says what one of four writers' statistics say (`ParquetGen.Stats`: parquet-mr's, Arrow's with NaN left out of a float's bounds and zeros widened through `ExternalParquet.rewriteStatistics`, none, or a string's bounds cut short by parquet-mr's own `withStatisticsTruncateLength`), so the pushdown check here is judged against them too; with a dotted name and a float's `>` no longer pushed, 85 of 400 read cases push and 36 skip (re-measured 2026-11-11). Since plans/testing/25 (W3), `zstdFilesReadAlikeWhicheverDecoderEachPageTakes` reads each of 150 seeds' cases that hold a ZSTD row group three times, every page in Java, every page by zstd-jni and the two in turn page by page (`ParquetReader.zstdDecoder`), each held to the differential: 58 of the 150 cases hold a ZSTD row group, 4,054 of their pages read in turn, 2,027 by zstd-jni, about 6 s. Campaign: `parquet_fuzz_campaign` |
| `fuzz/parquet_pushdown_fuzz_test` | **A pushed predicate answers as the unpushed one, through SQL** (plans/testing/22, W3 and W5; Radar, PVLDB 2024: the same rows, with and without their metadata). A case is `ParquetGen`'s glob, written by parquet-mr under one of its four statistics states or by the engine's own writer (`PushdownGen.writeWithEngine`, a row group a group, a `__row` column numbering the rows), and two to four queries whose WHERE clauses `PushdownSql` draws from each column's values and bounds (each row group's least and greatest value, a float's with and without NaN, a string's cut short): a comparison either way round with the minimum, the maximum, a value between, one below and one above, a value held, NaN, both zeros, an infinity, NULL, a type's ends; IN, NOT IN, BETWEEN, NOT BETWEEN, IS NULL, LIKE and NOT LIKE with a literal prefix, NOT of any, AND and OR; each spelled as a user writes it (a literal of the type, a string the binder reads as the type, a CAST, a wider literal that widens the column, a negation), so the binder casts what it casts, and each run with its mirror (every AND and OR the other way round). `oracle/PushdownDifferential` holds each query over the parquet view, a partition a row group or a file, to the same query over the view's rows held in a `MaterializedView`, which nothing can skip: the same rows in the same order, or the same failure; over the engine's files, parquet-mr's own reader, given the filter the engine pushes and trusting the footer the engine wrote (statistics, dictionaries, column indexes; no row filtered, `ExternalParquet.idsRead`), must read every row the query keeps. The target runs under `-Dtransformer.verify=true`, so a row group whose statistics cannot judge a pushed filter fails the case (decision 3). Detection: with the float rule of 3d8b65d it fails at seed 125 (`0.10000000000000002 <= "c1"` over Arrow's statistics of 0.1 and NaN counts 0 rows, not 1), and with every dotted name pushed at seed 15 (`"c1."` returned no row where one matches), both within the default 150 seeds; its parquet-mr pass found that parquet-mr's rewriter negates a LIKE's prefix range unsoundly (finding 3). Guards: each statistics state, both writers, each kind of name (a dot, a trailing dot naming the column before, a space, a quote, past ASCII, capitals), each predicate and literal kind, and both wrong answers' shapes (`generatorReachesEveryStateNameAndPredicate`, 3000 generated seeds); over 120 real cases, a third of 460 queries push and one in seven skip a row group, under each state and over the engine's files, which parquet-mr reads too, and the binder refuses one in fifty (`queriesPushAndSkipUnderEveryStateAndRarelyFailToBind`); the oracle reporting a lost row (`theOracleReportsARowAScanLost`). About 12 s. Campaign: `parquet_pushdown_fuzz_campaign` |
| `fuzz/parquet_mutation_fuzz_test` | **A malformed parquet file ends in a refusal** (plans/testing/23, W3; SQLite's malformed-file tests, Arrow's and DuckDB's fuzzers). `ParquetMutants` takes a small valid file (one of the vendored files that read, under 20 KB, or the first file of a case `ParquetGen` draws at its small page sizes, with or without page CRCs, one that reads) and changes it: one to four of a byte set anywhere, an integer field of its footer or a page header written as an extreme varint (the footer's length kept true), four bytes as an extreme little-endian int, a byte of a page's first sixteen (where its own lengths, run headers and widths are), bytes cut out. `oracle/ParquetMutation` reads each mutant whole on a thread of its own: it must end in rows or in the reader's refusal (`oracle/ParquetRefusal`, the rule `parquet_testing_test` holds every refusal to), within 15 s (ten times the survey audit's slowest, 1.5 s) and with every thread allocating under 128 MB (ten times the most measured, 12 MB over 12,000 mutants; a read allocated 17 GB before W1), never another throwable; a mutant whose every changed byte lies in pages that carry a CRC must be refused, and one that changed nothing must read (decision 2: without a CRC a mutant may read as other rows); a changed byte is one where the mutant differs from its source, so a byte one edit sets and a later one puts back is none (`aByteAnEditPutsBackIsNoChange`: counted as changed, a mutant equal to its source, which read, failed the CRC rule; found by the closing nightly's campaign, 2026-11-24, at seed 20261124873418). `mutantsReachEveryCheck` counts the refusals of 12,000 mutants by the check that raised each (`ParquetReader.Malformed`'s guard, the footer walk's, the ceiling, a CRC, parquet-mr's own) and requires each of the page decoder's checks (finding 2: `RleHybrid.reset`'s width excepted, no page reaches it), each of the footer walk's but its depth (finding 4: 65 nested structs no byte mutant makes; `read/parquet:parquet_footer_test` makes it fire) and W1's size checks to be reached (1 to 1,527 times each); removing the RLE run value's check fails it ("checks no mutant reached in 12000: rle-value"). Its first campaign block found the walk reading a page header's 32-bit field as the 64-bit varint written there, where parquet-mr reads some other 32-bit number: a v2 page's levels' length of `Long.MaxValue` added to the repetition levels' went negative, and parquet-mr ran the chunk on past its end by 2 GB, three times (fixed, `ParquetMalformedTest.aPageHeaderFieldPast32BitsIsRefused`). Default 2,000 mutants, ~10 s with the guard. Campaign: `parquet_mutation_fuzz_campaign` |
| `fuzz/parquet_writer_fuzz_test` | **The engine's parquet writer under generated data** (plans/testing/25, W1; Velox's writer fuzzer). The converse of `parquet_fuzz_test`, where parquet-mr writes every file and the engine's reader is held to it: here the engine's own writer writes every file, and parquet-mr's reader, the engine's reader and a pass over the rows are held to it. `ParquetWriterGen` draws a table of one to five columns of the ten types (each NULL on none, some, half or all of its rows, REQUIRED on some cases with none, a name with a dot, a space, a capital or a character past ASCII now and then; its values from a narrow pool, so they repeat, drawn a row at a time, so they do not, or repeating for 10 to 100 rows and then not, so a dictionary a page used is given up; strings and byte arrays short or of thousands of bytes, half a surrogate pair among the strings; NaN, a NaN of another payload, both zeros and the infinities among the floats; each type's edges), the batches it reaches the writer in (one size or many, empty ones among them), a write path (`writeAll`; `writeSliced` at 0 to 4 slices in flight, a slice 1 to 4 row groups' worth; `writePartitioned` of 1 to 4 partitions, each a run of the batches, none to all of them empty, its `parquet_write_parallelism` given or not), a codec (none given, `snappy`, `gzip`, `uncompressed`, `none`, `GZIP`) and the sizes drawn small (a page from a byte and from a row, a dictionary from a byte, a row group from a byte). `oracle/ParquetWriterDifferential` checks, in order: the rows the writer returns, and a second write of the same rows the same bytes, file for file (decision 1), a sliced write on another number of threads too; each file's footer, its schema `ParquetSchema`'s, its row groups each holding rows and together the file's in order, each chunk of the codec asked for and holding its group's values; each chunk's pages walked in the file's bytes, a dictionary page first if any, data pages v1 each with the CRC of its bytes and no more rows than the page row limit, their levels' encodings what the column's repetition says, their values `PLAIN` or the dictionary's, a dictionary only for a type that has one and only one a page uses; the encodings the footer lists exactly those the pages use, in the format's order of their numbers; the encoding statistics the pages' counts; the offset index each data page's place, size and first row; each chunk's statistics against a pass over its group's rows (the NULLs counted, the least and greatest value by the column's order: signed for the integers, dates, timestamps and decimals, a float's total order with NaN left out, a string's or bytes' unsigned bytes, a fixed-length decimal's two's complement; none for a chunk with a page of NaN and no other number; none past the 4,096 bytes parquet-mr's footer keeps a chunk's bounds within), and its column index, where one is written, bounding every page's values (never by NaN), marking exactly the pages of NULLs, counting each page's NULLs and ordering its pages as it says; parquet-mr's reader reads each file's rows in order, each cell as its stringifier prints the value written (`ParquetGen.Kind.rendered`); the engine's reader reads them in order, each cell `RowOracle.identical` to the value written (a string as its UTF-8, a decimal at its column's scale), at a partition a row group, a few groups a partition and a file a partition, each partition whole row groups. Its first seeds found three defects and decision 2's change (gotchas.md, "Defects the parquet writer property found"): a page under 64 bytes failed (seed 0), a chunk's encodings in a `HashSet`'s order (seed 0), a partition of empty batches writing a part (seed 1), NaN as a float chunk's maximum (seed 2). Guards, each measured over 20,000 seeds: each write path, codec and type over generated cases, a sliced write of more slices than threads and a slice boundary inside a run of one value (`generatorReachesEveryPathCodecTypeAndSlice`, 4,000 seeds; over 20,000, each path on 5,534 to 8,633, each codec on 2,188 to 4,524, each type on 5,141 to 5,388, the two slice shapes on 2,028 and 2,182); and over real writes, pages cut by bytes and by rows, a number's and a string's dictionary given up after a page used it, a chunk with no dictionary, a page of NULLs, NaN left out of a chunk's bounds and a page of NaN alone leaving it none, bounds past what a footer keeps, files of several row groups and column indexes (`writesReachEveryPageDictionaryAndStatisticShape`, 200 cases; over 20,000, from 501, a string's dictionary given up, to 19,195, a column index), each bound three to twenty times below its count; the oracle reporting a statistic changed in a footer and encodings listed out of order (`theOracleReportsAStatisticOffAndEncodingsOutOfOrder`). Detection, each failing the default block: a page's statistics leaving out its second dictionary entry fails at seed 0, a sliced write appending its newest slice first at seed 6 (a write on another number of threads is other bytes), a dictionary index written a bit too narrow at seed 2 (parquet-mr reads -1.0 where -0.0 was written). Default 150 seeds, about 20 s. Campaign: `parquet_writer_fuzz_campaign` |
| `fuzz/csv_fuzz_test` | Property-based gate over the CSV reader and writer (plan 06), which every other fuzzer reaches only through in-memory views. `CsvTextGen` draws a `Format` (an option bag as a job passes one: delimiter, quote and escape past ASCII and apart, a null string that is empty or a word, every line ending, UTF-8, UTF-16 and ISO-8859-1) and three kinds of case. **Data** (`oracle/CsvRoundTrip.checkData`): every type, with strings that hold the delimiter, quote, escape (and end in it), a line break, the null string's own text, a leading byte-order mark, characters past the charset and half a surrogate pair, and the other types' edges, written by `CsvWriter.writePartitioned` across 0 to 4 part files and read back with `CsvOptions.forWrittenFile`: each value comes back `RowOracle.identical` (a decimal at its declared scale), or the write fails naming the row and column. **Text** (`checkText`): CSV text written here from fields whose values and quoting the case records (doubled and escaped quotes, escaped escapes, quoted line breaks, text after a closing quote, a quote inside a bare field, blank lines in one-column and wider files and before a header, a byte-order mark, mixed line endings, a last line with no break, fields past 8192 characters), read through `CsvRowParser` (records, blank flags and start lines) and through `CsvReader` with a schema of strings, whole and cut into ranges of about a sixth of the file each (`CsvSplit`), each with the same rows; a malformed case (an unclosed quote, an extra or missing field, bytes that are no text) must fail naming the file and the line, computed from the rendered text. **Inference** (`oracle/InferenceRoundTrip`): columns of every type and of text that looks like another type (13 categories, the Java-only number spellings and numbers no DOUBLE holds among them), across 1 to 3 files with a sample of 1000 rows or of 1 to 5, half of a glob's later files writing the columns in another order and some their header's names in upper case (`CsvTextGen.Layout`): the first read's types must be the join `InferenceRoundTrip.classify` and `join` compute over the sample, every value what its text says under that type in the column its header names, and a value past the sample that does not fit a failed read naming its file, column, text and type; the second and third reads must then agree; each read but the text one cuts a file into ranges of the bytes the case draws, the default or a row's worth to a few dozen rows' (plans/testing/21), and the guard requires a tenth of its cases to read a file in ranges. A reader that took a later file's fields by position again fails it with values in the wrong columns (plans/testing/05; the guard requires each layout in a twentieth of its cases). **Cast** (`fuzzCastReadsTextAsCsvDoes`): text from the number, boolean, date and timestamp lookalikes, numbers composed of a sign, digits of ASCII and another script, a point, an exponent at or past either float's edges, a type suffix, a hexadecimal float and spaces, and timestamps composed of a year of four digits or signed past them, days past the month's, a `T` in either case or a space, an hour of 24, a minute or second of 60, a fraction of up to ten digits and a zone in either case of hours, hours and minutes or hours, minutes and seconds, read as an INT, BIGINT, FLOAT, DOUBLE, BOOLEAN, DECIMAL of a drawn precision and scale, DATE or TIMESTAMP by a CAST (`Casts.cast`, `Casts.toWrittenDecimal`) and by `CsvValues.parseInto`: both read it as the same value or both refuse it, but where the rule parts them, a CAST's space for the `T` (which a CSV field may not write: the CAST must read its `T` form as CSV does) and a DECIMAL a CAST rounds half up where CSV, reading exactly, refuses (the CAST must give `BigDecimal`'s rounding of a value with digits past the scale) (plans/robustness/24; plans/testing/24, W6: against the code before, seed 0 failed, `0x1p-5` a FLOAT to the CAST and nothing to CSV, and seed 12, `2057-07-02 13:18+01:45`, a timestamp to the CAST and its `T` form nothing to CSV), and `castCorpusReachesBothGrammars` requires each of numbers, DECIMALs, DATEs and TIMESTAMPs read by both and refused by both in a sixtieth of 3000 seeds, numbers Java's grammar alone reads, DECIMALs a CAST rounds and timestamps with a space read by a CAST in a three-hundredth, and each form only the JDK's lenient grammar reads (`T24:00`, lowercase, a leap second) in a six-hundredth. **Mutated files** (`fuzzMutatedFilesAreReadOrRefusedWhereTheyAre`, plans/testing/24 W8): a text case's CSV file under its format's options and a drawn `maxRowChars` and range size, the record fixtures' golden `_run.json` and `job.json`, and an input's `config.json`, each with one to three edits (a byte changed, bytes put in from a set past UTF-8 and the formats' separators, a run deleted or repeated, the file cut), read on a worker thread within 5 s and 256 MB allocated: the CSV file's rows or a refusal naming it, the record or why it is unreadable naming it, the job or a refusal naming the input and its file; its first run found a record that is no JSON unreadable naming no file (seed 1), now fixed; the guard `mutatedFilesReachEveryKindOfRefusal` requires each kind refused, a CSV and a config read, a CSV past its row limit and not UTF-8, and a record and a config not JSON and not UTF-8, in two of 400 seeds each. The formats draw an escape past ASCII (U+00B6), which no property drew, so a file `CsvSplit.cuts` must not cut is read in ranges. **Bounded** (`fuzzNumberTextIsReadInBoundedTime`): text of the number grammar with up to 45 digits either side of the point and an exponent of one to twelve digits, read by a CAST and by a CSV column as an INT, BIGINT, FLOAT, DOUBLE and a DECIMAL of a drawn precision and scale, every read done or refused in its own words within 5 s (plans/testing/24, W1; against the code before, seed 6, `30538859604669481734E-94651598` as a DECIMAL(13,5), did not return), and `boundedNumberCorpusReachesEveryExponentLength` requires each exponent length in a fortieth of 3000 seeds and a tenth of the DECIMALs read and a tenth refused. The run prints which written types come back as which (the table in the README). Found before it landed, each now a regression: a one-column table's NULL rows lost, empty strings read as NULL, BINARY unreadable, the escape not escaped, a delimiter past ASCII throwing, and a CSV output of no partitions writing no file (seed 32). Guards over 4000 generated seeds for data and text, and over 200 real inference cases, with bounds about 3x below their counts over 20000; plus the oracles' own checks (a re-read without the writer's escape must change a value; the inference grammar is the agreed one). Campaign: `csv_fuzz_campaign` |
| `fuzz/print_read_back_fuzz_test` | What `transformer query` prints, read back (plans/testing/32, W2): a `DataGen` table whose strings and names are some of them swapped for awkward text (a quote, a comma, a tab, a line break, a carriage return alone, a vertical bar, a backslash, BEL, NUL, NEL, U+2028, U+2029, U+202E, U+202A, U+2066, U+200F, U+061C, a byte-order mark, a no-break space, wide and astral characters, a combining mark, a space at the end), over one to three partitions in batches of 1 to 64 rows, printed in every format as the CLI prints it: CSV and TSV read back by the engine's CSV reader, every column a STRING, give the names and then each value's text as the CSV writer writes it, a NULL as NULL; JSON and JSON Lines read back by `core/Json` give an object a row, the names in order, an integer and a decimal as the number of its digits, a FLOAT or DOUBLE as the number of its bits (NaN and the infinities by name), a boolean, a string itself, any other value its text; a table (every row, and at a drawn terminal width) and Markdown are one display width a line and a cell a column, line mode a line a value, and none of the three holds a control character, a line or paragraph separator or a bidirectional control raw (decision 1 (a)). 300 seeds; `theDefaultBlockReachesEveryTypeAndEveryAwkwardText` holds that each of the ten types has a value in 10 cases or more, and each awkward text is in a value 10 times and in a name. Campaign `print_read_back` (900,000 seeds a night, about 1,700 a second). With the escapes of decision 1 left out it fails at seed 0 on a value holding U+202E |
| `sql/plan/logical_plan_cardinality_test` | `LogicalPlanCardinality.estimate` for every plan node: scan / project / filter selectivity (per shape: `=` / range / `IS NULL` / `LIKE` / `NOT` inversion / default), AND multiplies / OR widens, limit caps both ways, distinct shrinks, aggregate without group keys collapses to 1, aggregate with group keys stays bounded by input, joins per kind (Inner=max / Left=left / Right=right / Full=sum) + None propagates when either side unknown, union sums and propagates unknown, sort / window pass through, `filterSelectivity` constants pinned to named `private[plan] val`s; `LogicalOffset` subtracts from its child's estimate, bottoms out at zero, propagates `None`, and composes under a `LogicalLimit` |
| `sql/plan/filter_pushdown_test` | `FilterPushdown` over every join kind: inner pushes left-only / right-only conjuncts into the matching child and re-indexes right-side ColRefs; inner with cross-side or mixed conjuncts splits correctly; stacked Filter(Filter(Join)) flattens before pushing; LEFT outer pushes left-only conjuncts and refuses right-only (including the `r.x IS NULL` anti-join shape); RIGHT outer is symmetric; FULL outer never pushes; cascaded inner joins push all the way to the relevant leaf scan with the right per-side shifts; filter above an aggregate is not pushed across; idempotent when re-run; a conjunct touching both sides of an inner join joins its condition, and a comma join (`TRUE`) takes a WHERE equality as its condition |
| `sql/plan/analyzer_test` | The Analyzer's typing helpers called directly, for what no query reaches through the binder, each of whose callers refuses the case first or hands the helper its operands in another form: **an implicit cast of a BINARY to another type is refused** (`Cannot cast BINARY to ...`), a BINARY to a BINARY is no cast and a NULL casts to one; **a number beside a DECIMAL is the decimal it is written as** (`COALESCE(price, 1)` and `COALESCE(price, -1.5)` keep `price`'s DECIMAL(5,2) when `branches` is given the INT and the negated DOUBLE the binder would bind alone). Two survivors of the 2026-11-02 mutation campaign (plans/testing/19) |
| `sql/plan/column_projection_pushdown_test` | Join pruning: parent + join-key columns survive on each side, columns referenced by neither are dropped; `SELECT *` leaves the join unchanged; self-join keeps colliding names on both sides (correctness over optimality); cross-side filter above a join still allows both sides to prune to the union of (parent + filter + join-key) refs; **a join condition keeps the columns of its CASE** (`aJoinConditionKeepsTheColumnsOfItsCase`: its WHEN and THEN, which dropping the walk of a CASE's branches pruned); **a scan whose parent reads no column keeps the narrowest, the first of those as narrow** (`aScanThatFeedsNoColumnKeepsTheNarrowestFirst`: a BOOLEAN or a NULL column, a byte each; three survivors of the 2026-11-02 mutation campaign, plans/testing/19) |
| `sql/plan/join_order_test` | `JoinOrder`: a table with no equality to the tables joined so far waits for the first later one that has one (`FROM a, b, c WHERE a.k = c.k AND b.j = c.j` joins a, c, b, both joins keyed); a written order that keys every join it can, one where no later table connects to the first, and a cross join with no equality are kept; the columns keep their written order; an outer join is a barrier whose sides' runs are ordered on their own; a run whose conditions read `RAND()` keeps its order; the answers are the same; three 6000-row tables written with the unkeyed pair first, which the nested-loop guard refused, run; and **a run nested on the right keeps its answer** (`aJoinNestedOnTheRightKeepsItsAnswer`, a plan built in code, since the binder builds no such tree: the nested join's condition is read at its tables' place in the run, which the 2026-11-02 mutation campaign showed no test held). Plans run as the engine runs them, the pre-materialization pass first |
| `sql/plan/plan_validator_test` | `PlanValidator` refuses each malformed plan it checks for, naming the stage and the node's path from the root: a column reference past its input's columns or read as another type (in a projection, a filter, a join condition over both sides, and a window's PARTITION BY, which the projection pass's own check skipped), a condition that is no BOOLEAN (a filter, an AND operand, a CASE WHEN), a comparison of two types, union arms of other column types, a CTE scan left unresolved, and a pass that changes the plan's output; plans the binder and the optimizer make from SQL pass every stage |
| `sql/plan/plan_sql_test` | `PlanSql` prints every construct the binder binds (each literal type and sign, casts (a CAST of a condition in the parentheses JSqlParser reads it in, which it printed without, found by the `rewritten` slt mode), each operator, function, aggregate and window with frames, GROUP BY expressions and `()`, ORDER BY over output positions and computed keys, DISTINCT, LIMIT / OFFSET, every join kind, unions balanced and nested, CTEs read once and twice, nested WITH, column alias lists, quoted names, a SELECT with no FROM) as SQL that binds back to the same plan (`PlanRoundTrip.check`) and answers as the query does, and the optimized plan printed and run with the optimizer off answers so too; the text's forms are pinned (one SELECT per stack, a CTE for a filter pushed under a join, qualified columns, explicit casts but to DECIMAL, literals of their own type); a materialized CTE's scan is unprintable with the reason; two spellings of one aggregate or one window function are computed once (`SUM(a)` and `SUM(t.a)` were two slots, found by the round-trip campaign); **the negation of the DECIMAL 9223372036854775808 keeps its operand in parentheses** (`theNegationOfTheSmallestBigintsMagnitudeStaysADecimal`: the binder takes a minus written right before that number into it as the smallest BIGINT, so the printer's bare `-9223372036854775808` bound again as the BIGINT, the DECIMAL literal of that value too; found by the first nightly `plan_roundtrip` campaign, plans/testing/20); **every plan the printer cannot write is refused in its words** (`everyPlanThePrinterCannotWriteIsRefusedInItsWords`, plans/testing/28 W4: a BINARY literal, a text holding a backslash and a quote, a CAST to NULL, no columns, a join with a FROM-less row, an undefined CTE, a pruned view's unknown column, a source repeating a name, ORDER BY of a name two union outputs have, each a plan the Scala API can hand it and none of which had run); **a DOUBLE in a CAST to a DECIMAL stays a DOUBLE** (`aDoubleInACastToADecimalStaysADouble`: the binder folds `'2.5'::DOUBLE` into a DOUBLE literal, which printed bare in the cast bound again as the DECIMAL of its digits; found by DuckDB's `decimal_try_cast.test` under the `reprinted` mode, plans/testing/34); **an IN list of nothing but NULLs keeps its type** (`anInListOfNothingButNullsKeepsItsType`: the binder folds an IN list's NULLs into NULLs of the list's type, and `CAST(NULL AS FLOAT) IN (CAST(NULL AS FLOAT))` printed as `NULL IN (NULL)`, a list of no type; its left side prints as the cast now; found by the closing nightly's `plan_roundtrip` campaign, 2026-11-24) |
| `sql/plan/stated_answers_test` | README's stated answers (plans/testing/32, W6; decision 2 (a)): "SQL features" states an answer one way, on one line, `` `expression` gives `answer` ``, and each such pair runs, the expression as a query's one column over no table (a `SELECT` or `WITH` as written), its one value printed as `transformer query --format csv` prints it, `NULL` for NULL, and must be the answer: 33 pairs (rounding, casts to `DECIMAL` and `INT`, float overflow and underflow and the subnormal kept, division by zero, the zeros' order, exact comparisons, `ILIKE` and the case maps of the dotless and dotted i, a quote doubled). `everyGivesAfterACodeSpanIsAPairOnOneLine` holds the convention: a code span the word "gives" follows has a code span for its answer on its line, so an answer in words or across a line break does not go unchecked. With `ROUND(2.5)` stated as `3` it fails naming the line and the engine's `3.0` |
| `sql/plan/function_catalog_test` | `FunctionCatalog` against what it must agree with: README.md's **Scalar functions:**, **Aggregates:** and **Window functions:** lists, read by their bold labels (never by line), name every entry's every name and alias, every upper-case name in their code spans is an entry's (but SQL's own words and types), and every name they say there is none of (`No FIRST_VALUE`/..., `no LTRIM`/`RTRIM`) is none; the **Types in CAST:** list's first sentence names exactly the catalog's CAST type names; every name of every entry binds at each arity it declares, outside OVER, as a window function or both as its kind says, and is refused at every other with the message the catalog gives (`Unknown function`, `Unsupported aggregate`, `requires an argument`, `Unsupported window function`, an entry's own such as one-argument `LOG`'s and `COUNT()`'s) or by the rejection pass; an aggregate where none can be is refused; an alias binds and answers as its name; every rule an entry cites is a row of the ledger in `docs/gotchas.md`; and `Funcs.applyVec` has a path for exactly the entries that say so. Prints the catalog's size by kind. Dropping `CBRT` from the README fails it (`CBRT (scalar) is not in README's **Scalar functions:** list`) |
| `sql/plan/refusal_messages_test` | Every message a refusal in `sql/plan` and `sql/parse` can raise is read by a test (plans/testing/28 W4). `RefusalMessages` reads the class files of both: each construction of an `IllegalArgumentException`, a subclass of it, or PlanSql's `UnprintablePlanException`, with the text built into its argument (the string constants between the `new` and the constructor, and a String-returning helper's of the packages, a concatenation's recipe split where values go) as a template. A site is read when a test source, an slt script (but a record another engine alone runs, or this one skips, which holds that engine's words) or a semantics table holds its longest fragment, a fragment of 24 characters or more, the first or last 24 of one, or its fragments in order; one that is not has its line in `refusals.tsv` with the reason (`unreachable:`, `held:`, or how it is read another way), and a line whose site is gone or now read fails. 127 sites: 117 read, 7 unreachable (five internal guards, a frame bound JSqlParser 5.2 never parses as an expression, and a frame type it never parses), 3 data-driven (a FunctionCatalog entry's refused arity). `theRefusalsNoOtherTestReadSayWhatTheQueryWrote` reads the six reachable ones no test read: `OFFSET given twice`, `ALL is not supported in this position` (`SELECT a, ALL`, `GROUP BY ALL`), `LAG requires an argument`, `SUM requires an argument`, an empty statement, and 10000 nested CASEs, which overflow JSqlParser's own stack. Removing a ledger line fails it, naming the site |
| `sql/plan/semantics_tables_test` | The [semantics tables](#semantics-tables) under `src/test/semantics/`, each generated in memory by `SemanticsTables` and held to its file line for line (a difference fails with its unified diff); the row path and the vector path agree on every cell, on the row alone and across a batch of every value of the operand; and every error a cell shows is clean by `CleanRejection`'s rule. `casts.txt` (1003 lines): every CAST of 15 kinds of operand at their edge values to 10 targets. `comparisons.txt` (314), `branches.txt` (309), `arithmetic.txt` (253): every ordered pair of the 15 kinds in each construct of a family, with the families' properties (one cell per family, either order, differences between families only by a listed rule or a held finding). `functions-text.txt` (853), `functions-math.txt` (3404), `functions-flow.txt` (1116), `aggregates.txt` (782), `windows.txt` (1626): every function, aggregate and window function over every kind and data set, each NULL explained and each error declared by its `FunctionCatalog` entry. `names.txt` (160): the names a query reads, groups by and outputs (`NameTable`, plans/testing/28 W3), each statement over two fixed tables with the views `TaskDag.viewsRead` says it reads and its columns and rows or its refusal, each refusal clean by `CleanRejection`'s rule. `config_keys.txt` (158): every key of a job's `config.json` and `output.json`, given values of each JSON type, and what the loader loads each as or its refusal (plans/testing/30, W8); each key named by a job test, every option key by README's options table. `calcite.txt` (1520): Apache Calcite's operator checks as data (plans/testing/34, W4), each expression with Calcite's type and value and the engine's answer and verdict (`CalciteChecks`). The whole run takes about 6 s. Making text cast to `BOOLEAN` from `'1'` fails it with a diff of exactly the cells that rule reaches; narrowing `SQRT`'s domain fails it naming 11 unexplained NULLs, and dropping `SIGN`'s declared error naming the 2 cells that raise it |
| `sql/plan/unsupported_clauses_test` | The rejection pass's audit (`UnsupportedClauses`) held against the two things it can drift from. It reads `LogicalBuilder`'s compiled class files (their constant pools, through the class-file reader the bytecode rules share, `bytecode:classfile`) to learn which JSqlParser classes the binder matches on and which getters it calls, then asserts: every public getter **and public field** of every audited class is read by the binder, rejected, or inert, exactly once (a partial rejection must be on a getter the binder reads, a total one on a getter it never reads); every concrete class the binder names or receives from a getter it calls is audited (`Distinct` arrives that way and is never matched on); every JSqlParser subclass of an audited class is audited or listed in `UnsupportedClauses.unreachable` with the reason; every rejection's example SQL reaches *that* rejection through `LogicalBuilder.build`; a corpus of supported SQL, including every spelling the audit calls inert and every clause plan 01's second half honours, passes the walk untouched (the negative control for presence tests like `Table.getDBLinkName`'s, and for a partial rejection's test widening back over what the binder now honours); no rejection leaks an internal slot name such as `_agg0`; and every JSqlParser expression, FROM item and set operation the audit does not cover, which the binder refuses by name, has a name in SQL's words in `UnsupportedClauses.refusal`'s table (`everyConstructTheBinderRefusesHasAName`; the binder named the class, plans/robustness/10). Each failure message says what to do. A JSqlParser upgrade that adds a getter fails it until the getter is classified; and **every constant of each JSqlParser enum the binder or the rejection pass matches on** (read anywhere in `sql/plan` and `sql/parse`: a frame's and a frame bound's type, a NULL ordering, a LIKE keyword, an analytic type, IGNORE / RESPECT NULLS) is read by `LogicalBuilder`, read by a rejection, or listed in `UnsupportedClauses.UnnamedConstants` with why it needs no case (`everyConstantOfAnEnumTheBinderMatchesOnIsReadRefusedOrListed`, plans/testing/28 W5), so an upgrade that adds a constant fails it too; it found six LIKE keywords the binder ran as LIKE |
| `sql/exec/join_swap_test` | `PhysicalPlanner.shouldBuildRight` decision matrix — inner left-smaller swaps, right-smaller stays, near-equal stays below 2× threshold, just-above-threshold swaps, no-estimates stays default, LEFT outer never swaps, RIGHT outer always swaps, FULL outer never swaps. End-to-end: inner-join row identity under both swap directions, LEFT outer preserves unmatched-left, RIGHT outer preserves unmatched-right under swap, FULL outer emits both unmatched sides, residual non-equi predicate under swap. Nested-loop size guard: small × small allowed, large × large refused with an `IllegalArgumentException` and its message (it was an `UnsupportedOperationException`, plans/robustness/10), unknown-size fall-through allowed, and a chain of two such joins over 300-row tables refused at 27 million pairs while one such join, a 100-row side against a million-row one, and a chain with an equality somewhere run (`aChainOfJoinsWithoutAnEqualityIsBounded`, plans/robustness/14), and the bound holds through a join on an equality between two such joins (`aChainIsBoundedThroughAJoinOnAnEquality`, plans/testing/04), and counts an outer join on an equality no fewer rows than the inner join it holds, directly and under a grouping (`anOuterJoinCountsNoFewerRowsThanTheInnerJoinItHolds`, decision 3 of plans/testing/16: a LEFT JOIN over a chain ran where its INNER JOIN was refused). **Plan 04 Phase 6 broadcast-vs-shuffle gate: equi-join with both sides small (< `BroadcastBuildThreshold`) does NOT wrap either child in `ExchangeExec` and runs in its probe side's partitions (broadcast path, three over a probe of three); equi-join with one side small still skips exchange even when the other side is huge (small-side broadcast wins); equi-join with both sides above threshold wraps BOTH children in `ExchangeExec` and `numPartitions == defaultNumShards` (sharded build + probe); unknown estimate on either side falls back to the broadcast path**; the guard's first rule reads proven row counts, so a CROSS JOIN of two one-row filters over million-row views runs, and a comma join's WHERE equality is its hash key |
| `sql/exec/sort_exec_test` | Direct `SortExec` coverage. Every path returns the stable sort of its input read partition by partition, so assertions check the output row for row against that, ties included, as well as sortedness under a local oracle comparator, which implements NULL placement itself rather than calling `SortKey.compare`, and multiset equality. Cases: overlapping-range multi-partition merge, multi-key ASC/DESC, NULLs-first under ASC and NULLs-last under DESC, empty partitions mixed with full, all-empty input, single-partition shortcut, a few rows over three partitions, 7200-row random-key cross-partition merge, a default-capacity batch-shape check confirming the lazy emit streams `ColumnarBatch.DefaultCapacity`-sized batches, and a 4096-row monotone smoke matching the jaffle-shop sort regression target; explicit NULL placement against direction (ASC NULLS LAST, DESC NULLS FIRST, the two the default never produces), and a 6000-row two-key case with NULLs in both keys through the merge; **rows that tie come in the order read** (`tiedRowsComeInTheOrderTheyWereRead`: one run, a few rows over several runs, 5,600 rows over 8 partitions, and 5,003 over two, ASC and DESC NULLS FIRST, spill on and off the same rows in the same order); **a key that reads `RAND()` is read once a row** (`aKeyThatReadsRandIsReadOnceARow`, skipped under `--config=hashzero`, where its DISTINCTs are scans: `SELECT DISTINCT k ... ORDER BY RAND() < 0.5, k`, a `UNION` and a `LIMIT` of 9,000 over 50,000 distinct rows, at most one descent in `k`, where a sort reading the key at each comparison returned thousands or TimSort refused its comparator; plans/perf/15) |
| `sql/exec/top_n_exec_test` | `TopNExec`, the `ORDER BY ... LIMIT` top-n: over 40 random partitionings and seven key lists (ascending, descending, NULLs first and last, NaN, -0.0, infinity, text, several keys), and limits from 1 to past the input, it returns exactly the first rows of a stable sort of every row, checked row by row against its own comparator; rows that sort alike come in the order read, partition by partition; over a total order it keeps the multiset `SortExec` and a limit keep; the planner plans a `LIMIT` over a sort as one, with an `OFFSET` above it keeping `n + m` rows, through a projection, for `TOP` and `FETCH FIRST`, and over a key that reads `RAND()` (`SELECT DISTINCT k ... ORDER BY RAND() LIMIT 3`, which both read once a row), and plans `LIMIT 0`, a limit past `TopNExec.MaxRows` (with its offset), an `OFFSET` alone and a sort alone as before; and queries answer as they do without it |
| `sql/exec/top_n_memory_test` | A top-n holds its rows, not its input: `ORDER BY v DESC, i LIMIT 5` over 20 million rows generated as they are read returns the five a walk of every row finds, in a 256 MB heap (`-Xmx256m`), where a sort of them, typed, would hold about 400 MB as it sorted them |
| `sql/exec/sort_memory_test` | A sort holds its rows typed: `ORDER BY v DESC, i` over 4 million rows of an INT and a BIGINT, generated as they are read, returns every row in order (each pair after the one before it, the count and both columns' sums) in a 256 MB heap (`-Xmx256m`), where the boxed rows a sort held before plans/perf/15 (an array, an `Integer` and a `Long` each) ran out of it. Assumes batches of 1024 rows or more |
| `sql/exec/exchange_exec_test` | Direct `ExchangeExec` + `HashPartitioner` coverage. Asserts the three contracts every downstream operator depends on (no implementation-specific shard numbers asserted — only the equivalence-class structure of the routing): **permutation** (total rows in == total rows out across every Int / multi-column / String / NULL-key shape, with K ∈ {1, 4, 8, 16}); **co-location** (every row with the same key value lands in exactly one shard, including under `LowCardinality keys < K` where most shards stay empty); **NULL routing** under both `NullsToLast` and `NullsToZero` policies, with multi-column NULL detection (any NULL key column routes the row). Also: output schema matches child, out-of-range / negative partition index throws, zero-shards is rejected at construction, repeated `execute(s)` calls produce identical shard contents (lazy materialization happens once), independent ExchangeExec instances over the same input route identically (partitioner is pinned), concurrent multi-thread `execute(s)` reads via `Scheduler.submitAndAwaitAll` preserve row counts + collocation, and 4096 random Int keys spread to every shard at K=8 (catches a regression where `Int.hashCode % K` clusters contiguous small keys — fixed by `HashPartitioner.fmix32`). Materialization is lazy and exactly-once under the CAS-claim + latch (plans/bugfixes/02d): 32 external threads racing `execute(s)` on one exchange drive the child's `execute(p)` exactly `numPartitions` times with all same-shard readers agreeing on the rows, and a throwing child's own exception reaches every concurrent caller (one exception, its message intact rather than behind a wrapper; the failing partition executed once — a failed materialization is never retried, later callers get the same failure). Publication is exactly-once; on the rare winner-stack-reentrancy path (a helpJoin guest, unreachable from external callers) computation can duplicate without publication — see [gotchas.md](gotchas.md). **The 02f engine pass (`PhysicalPlanner.preMaterializeExchanges`): a diamond-shared exchange (one instance, two parents via `UnionExec`) publishes exactly once with both parents reading it, and the pass sees through `MeteredPlan` wrappers (metrics-wrapped exchange published before consumption)**; **byte-array keys co-locate by content and decimal keys across scales (`1`, `1.0` ... `1.0000`, and a decimal past double's mantissa), and the grace-hash / window spill bucket hash (`HashJoinExec.columnHashCode`) agrees with equality for both (plan 02)**; **a batch's shards are the shards of its rows** (`aBatchsShardsAreTheShardsOfItsRows`: `shardsOf`, a key column at a time, against `RowWiseShards`, a reference in the test that works a row at a time, over every vector type a key can be, NaN and both zeros, NULLs in any key, one key and three, both NULL policies, 2, 3 and 7 shards; hashing a BIGINT another way fails it); **a shard count that is no power of two collocates every key** (`aShardCountThatIsNoPowerOfTwoCollocatesEveryKey`: 3, 5, 6 and 12 shards, as twice six cores makes by default, plans/testing/21 W4); **float keys `=` calls equal collocate whatever their bits** (`collocatesEqualKeysInOneShard`: DOUBLE and FLOAT keys holding a zero of each sign and NaN under three payloads, over 3, 5, 8 and 12 shards; with the partitioner hashing raw bits it fails at 3 shards, plans/testing/29 W5) |
| `sql/exec/keyed_rows_test` | **A hash join keys its build rows as every key codec does** (`twoRowsAreOneKeyExactlyWhenTheKeyCodecSaysSo`: 40 random keys of one to three columns over every type, from pools of few values with both zeros, NaN of two payloads, decimals at several scales and strings and byte arrays of one content in distinct instances, NULLs among them: `JoinKeys.same` holds exactly when `KeyCodec`'s keys are equal, equal keys hash alike, `KeyedRows` puts every row with a key in one group of rows of that key, in order, and finds each row's group and none for a key no row holds; also under `--config=hashzero`, where every hash collides; comparing floats by raw bits or decimals with their scale fails it); **and a window's partitions as the codecs group them** (`partitionsGroupRowsAsTheKeyCodecDoesANullWithANull`: the same keys over rows held in chunks of 1 to 16 rows, NULL bits set past each chunk's rows and NULL slots holding stray values: `JoinKeys.sameGroup` holds exactly when the codecs' keys, which group NULLs, are equal, equal keys hash alike, `KeyedRows.partitions` puts every row in the one group of its key, in order); the join's keyed rows checked again with their table sized for one group, so it grows past three quarters of its slots as a window's does (plans/testing/21) |
| `sql/exec/exchange_deadlock_stress_test` | Regression stress for the K>1 sharded-execution deadlock family (plans/bugfixes/02e diagnosed, 02f fixed). Rebuilds the campaign-captured wedge topology from real exec classes — K pool-task drivers over `ExchangeExec` over a pairing `HashJoinExec` whose probe side is a second `ExchangeExec` over a union of broadcast joins with multi-partition build fan-outs — and loops it (2 groups x 3000 fresh-instance iterations) under heavy steal churn with the 02f pre-materialization pass applied per iteration, exactly as the engine drain paths do, publishing each broadcast join's build side as well as each exchange. Must stay green (~2s; parallelism pinned to 16 in `jvm_flags` — the wedge's steal races need idle workers, and at 8 the lazy-mode hit rate collapses). `STRESS_LAZY=1` skips the pass and drains the same graphs lazily from pool tasks: that mode reproduced the 02e wedge in 5-15s in 7/7 pre-fix trials (~1/150 per-iteration hit rate, median ~130 iterations), and after plans/perf/13, whose joins there build through the same claim, in 4 of 5 runs (iterations 10 to 874, `SharedOnce.get` and `helpJoin` frames), and remains the on-demand red instrument — probabilistic, so it is documentation-by-demonstration, not a CI assertion. On any stall the test dumps all transformer/ForkJoinPool stacks and classifies whether the 02e shape (`SharedOnce.get` + `helpJoin` frames) is present. Budget knobs via `STRESS_*` env vars |
| `job/data_job_test` | **A failed run leaves no partial output, and its rerun needs no cleanup** (plans/testing/06; each case runs, then reruns with the cause fixed, and the rerun must succeed with a clean run's rows, its directory holding its record and the parts it names): a later partition overflowing INT (`aTaskThatFailsWhileWritingLeavesNoPartFile`), a validation whose SQL overflows (`aTaskWhoseValidationFailsToRunLeavesNoPartFile`), each leaving only a `Failed` record where the first part stayed with no record and the rerun was refused; a final record that cannot be written, a directory standing where its temp file goes (`aTaskWhoseRecordCannotBeWrittenFailsAndLeavesNoPartFile`: the task fails naming `_run.json`, where it reported `Succeeded` with no record); a run killed after its parts were committed, the directory copied while its validation runs (`aRunKilledAfterItsPartsWereWrittenIsClearedByTheNextRun`: the copy held parts and no record); a task that fails before it writes replaces the earlier run's record and then its parts; a `Running` record reads back without `finishedAt`, which any other status needs, and `outputView` refuses it; `TaskRunRecord.clear` deletes every file a run writes beside the record, staged parts too, and leaves the record; **every fault point leaves directories that say what they hold** (plans/testing/06 W2, [fault points](#fault-points-transformerfault)): `FaultJob`'s job (two input partitions; a parquet task with metrics and a passing validation, one reading it, one whose validation fails, one that fails before writing and one skipped after it; and a variant where the first task fails before writing over its earlier parts) reaches every point in one run over an earlier run's output, and each point armed at its first reach — to throw in this JVM (`everyFaultPointLeavesDirectoriesThatSayWhatTheyHold`, a full disk at the final record too) and to halt a child JVM running `FaultJob`'s main (`aJvmHaltedAtEveryFaultPointLeavesWhatTheNextRunClears`, the second commit too) — must be reached, fail at most the task it hit with the tasks after it skipped, leave each directory absent or holding a record, a Failed or Skipped one with no part or staged file and a finished one with exactly the parts it names, and give a rerun with nothing armed a clean run's statuses, rows and `job.json`, with nothing of the stopped run left; at the base commit, with its fault points ported, 10 of 15 throw cases and 11 of 15 halt cases left part files or a directory with no record; a full disk at the final record fails its task as `Could not write .../_run.json, which records the run: No space left on device` (`aFullDiskAtTheFinalRecordFailsTheTaskNamingTheWrite`); **Only the part files a run wrote are its output** (`onlyThePartFilesARunWroteAreItsOutput`: a stray `part-00007.csv` with no record fails the task before it writes, naming it, where the downstream count read its row, and leaves it untouched and unmarked; a README beside the output is neither read nor deleted across a re-run; a parquet output of no rows reads back as none, plans/robustness/29); **A malformed template fails the job before it runs** (`aMalformedTemplateFailsTheJobBeforeItRuns`: `{{ today - 1d }}` in a task's SQL and in an output path, where the task Succeeded with 0 rows and the path made a directory of it, plans/robustness/28); **A result or a header that repeats a column name fails** (`aResultOrAHeaderThatRepeatsAColumnNameFails`: a task returning `a`, `a` and `A` fails before writing, in CSV and parquet, naming itself and the columns, where it Succeeded and its reader failed naming neither, while a CTE inside a task may repeat a name; and a CSV input whose header repeats a name or leaves one empty fails its load, naming the file, plans/robustness/26); End-to-end CSV → SQL → CSV; templated output path; templated SQL; validation failure path persists per-validation `_validation-<slug>.csv` sample files; multi-task pipeline with view chaining; diamond DAG ordering; failed-task skip propagation with independent sibling success; validation-failure skip propagation; empty `sql`; setup error reporting; concurrent sibling execution; multi-partition input → multiple part files; `maxPartitions` coalesce / no-op / single-file; downstream task reads all upstream part files; **`buildDag` returns nodes/deps without I/O**; **`TaskProgressListener` fires onStart+onFinish for executed tasks and only onFinish (Skipped) for upstream-failed downstreams**; **`_run.json` written on every termination (Succeeded / ValidationFailed / Failed) with the right `status` field and validation list**; **`TaskRunRecord.discover` finds multi-partition layouts newest-first (partitions written inside one millisecond included: the sort reads the whole `writtenAt`), exact path with no template, empty when no records, sibling-task isolation**; **`job.json` written when `jobRunOutput` is configured, with per-task summaries + runFile pointers + failure messages**; **consistency-check detects declared part files missing on disk**; **`onInputStart`/`onInputFinish` fire for every input load** (success and failure paths); **input-load failure skips every dependent SQL task without firing `onTaskStart`**; **an input no task reads that fails to load leaves the run succeeded, with one warning naming it that `job.json` keeps**; **a cloud `jobRunOutput` is the run's one warning, naming the path, and prints nothing to standard error** (`aCloudJobRunOutputIsAWarningAndPrintsNothing`, plans/testing/18, decision 4: it printed `Cloud job-run paths not supported in v1` and gave no warning); **a task reading two inputs that fail to load is skipped naming one, and the warnings name both, in declared order**; **`enqueuedAt` is populated for every task and never exceeds `startedAt`**; **independent branches start before all inputs have finished loading** (proves Phase 1 is no longer a barrier); **a downstream task reads an upstream CSV output as it was written**: the re-read keeps the output's `escape` option (it was dropped, so an escaped value read back changed) and a one-column output's NULL rows (skipped as blank lines before); **a CSV output of no partitions** (a query over a parquet file with no row groups) writes a header-only part file, where it wrote none and the upstream task itself failed with `No CSV files matched`; **a task named with half a surrogate pair still writes its `_run.json` and `job.json`**; **each failed validation's sample rows read back from a file of their own**: a 400-character name keeps its sample (its file name was past 255 bytes), and names that reduce to one file name (`id is set`, `id.is.set`, the empty name) get one each; **a COALESCE of two DECIMAL types writes to parquet** as the type that holds both and reads back so downstream, where the writer refused `6.25050001` under the first value's DECIMAL(9,2) and the task failed; **a task that fails while it runs records its failure's own message** in its result and its `_run.json` (`Cannot cast 'x' to int` from inside the SUM's pooled fan-out, which recorded `java.lang.IllegalArgumentException: Cannot cast 'x' to int`, plans/robustness/10); **an `Error` in a task never leaves the run waiting** (plans/robustness/14, each on a 60-second timeout and each hanging at the commit before it): a `StackOverflowError` or a `NoClassDefFoundError` fails its task with its message, skips its dependent and lets the rest run (`anErrorInATaskFailsItAndTheRunGoesOn`); an `OutOfMemoryError` stops the run, so its dependent and a task not yet started are Skipped saying so, and `JobResult.error` and `job.json` name it (`runningOutOfMemoryStopsTheRun`); and a task nested past the limit fails alone with the nesting refusal (`aTaskNestedPastTheLimitFailsAlone`); **`job.json` records the run's lineage** (`jobRunRecordRecordsLineage`: each input with its path rendered and absolute, its format and options, an unread one too; what each task's main SQL reads, a view only a validation reads left out; the record's directory with its template unrendered; absolute `runFile`s); **a task's `_run.json` reads its output back as written** (`taskRunRecordReadsTheOutputBackAsWritten`: a `|`-delimited CSV keeps its column types through `TaskRunRecord.outputView`, a STRING `007` staying text, and the record keeps the writer's options and the rendered SQL); **records from before lineage still read** (`recordsFromBeforeLineageStillRead`: no inputs, template, reads, options, schema or SQL, and an old CSV output reads with inferred types); from the 2026-11-02 mutation campaign (plans/testing/19): **a run's `_run.json` says its format is version 1**, as README shows (`aRunRecordSaysItsFormatIsVersionOne`), **a cloud output path fails its task**, naming it (`aCloudOutputPathFailsItsTask`), **`maxPartitions` coalesces contiguous chunks**, two of four sources in each of two parts, and **a cloud input keeps its written path in `job.json`** (`jobRunRecordKeepsACloudInputsPathAsWritten`); and from plans/testing/28, **a task whose CTE has the name of the table it reads waits for that table** (`aTaskWhoseCteHasTheNameOfTheTableItReadsWaitsForIt`, the table's statement held back 300 ms, where the task ran beside it and failed `View 'stg' is not registered`); **a progress listener that throws on every call** (an exception or an `Error`) fails nothing: the tasks end as without it, and the run's last warning counts the 8 calls that threw and names the first (plans/testing/30, decision 4); **each consistency check warns as worded**: a listener deletes, as each task finishes, a part file, a failed validation's sample and a record, and the run's warnings and `job.json` hold the three (finding 8); **a write beside the outputs that fails is a warning** (`aWriteBesideTheOutputsThatFailsIsAWarning`: a fault at each of `perf-record`, `validation-sample`, `failed-record`, `skipped-record` and `job-record` leaves every status as a clean run's and one warning, `<what> was not written: Injected fault at <point>`, each failing silently before, plans/testing/26) |
| `job/task_dag_test` | Pure dependency analyzer + DAG builder: table-name extraction, independent roots, linear chain, diamond, cycle detection, unknown reference, duplicate viewName, viewName/input collision, main-SQL self-reference, validation self-reference allowed, validation peer reference, duplicate output path, empty input, template rendering before extraction, a second statement after `;` failing the DAG (whose tables it never saw) where a trailing `;` does not, and references read as the binder resolves names: a quoted or backquoted table, and a CTE written `Q` or `"q"` but referenced as `q`, where each failed the DAG as an unknown view (`referencesAreTheNamesTheBinderResolves`); a CTE's name in scope as the binder scopes it (`aCteNamedAsTheViewItReadsReadsThatView`): a CTE reading the table or input whose name it takes, a definition before the one taking a name reading the table and one after reading the CTE, a nested WITH shadowing inside its body only, a UNION's WITH and an arm's own, a recursive CTE, an EXPLAIN, the job of plans/testing/28's finding 1 and its input twin, a CTE named as its own task, and its body reading the task (a self-cycle); `ctesDefined` (`theNamesAStatementsWithDefines`); and a task nested past the limit reads no tables, so the DAG builds (`aTaskTooDeepToReadBuildsTheDag`); a window frame written as its start alone (`ROWS 1 PRECEDING`) reads its tables, where `TablesNamesFinder` threw a `NullPointerException` that failed the job at its start (`aWindowFrameWrittenAsItsStartAloneReadsItsTables`), and a CTE that changes a table reads the tables it names, where the finder threw a `ClassCastException` (`aCteThatChangesATableReadsTheTablesItNames`); `mainDeps` / `mainInputDeps` hold what the main SQL reads, leaving out a table and an input only a validation reads; **a job whose SQL cannot be read does not start, naming every such task** (plans/testing/30, decision 3): two tasks, a main SQL with `SELEC` after leading blank lines and a comment and a validation ending in `WHERE`, each named with its file and the parser's line and column in it (line 4, where the parser counted from the first word), and a missing file, a template naming no variable and a parse error named together; **two tasks collide by the directory each writes** (finding 4): `out/a/../b` beside `out/b`, a link to `out` beside `out`, and a directory inside another's are refused, `out/t_x` beside `out/t` is not, and two names differing only by case collide on a volume that ignores case (skipped where it tells case apart) |
| `job/file_failure_test` | A failed file operation says what was being done, to which file, and why (plans/testing/26, W3; finding 4), each case the real condition, not a fault the harness throws: a read-only task directory fails its task with `cannot write <dir>/_run.json.tmp: permission denied`; an output path that is a file fails it with `cannot create the directory <path>: a file of that name is there already`; an unreadable input is the warning `failed to load input 'src': cannot read <file>: permission denied`, and its task is skipped with it; an unreadable `main.sql` fails the job with `task 't' (its main SQL): cannot read <file>: permission denied`. The permission cases skip where permissions stop nothing (a root user). All four failed at the code before, whose messages were the path alone. **A record the run's closing checks cannot read is said unreadable** (`aRecordTheClosingChecksCannotReadIsSaidUnreadable`: made unreadable once its task finished, it is warned `its _run.json in <dir> is unreadable: cannot read <file>: permission denied`, not `missing _run.json`, plans/testing/26's loop) |
| `job/out_of_memory_test` | Out of memory where a test can make it happen (plans/testing/26, W6; finding 7), the error injected as the heap running out throws it, on a serial pool (`jvm_flags`): a task whose query runs out of memory fails `out of memory (java.lang.OutOfMemoryError: ...); give the JVM more heap with -Xmx, or let the task spill to disk`, the run's error says it stopped after it, the task queued behind it is skipped `not run: <why>` by the pool thread that picks it up after the stop (DataJob's path no test reached), the task after it is skipped for its upstream, each record and `job.json` say so, and a rerun is clean; a cached input whose load runs out of memory (`transformer.fault=io:1:oom`) is the warning `failed to load input 'src': ...` with `DataJob.oomHint`'s advice to stop caching it, which no test reached, and its task is skipped with it. `job:small_heap_test` runs the heap out for real |
| `job/sigterm_test` | A run stopped by SIGTERM, whose shutdown hooks run (plans/testing/26, W7; finding 8): a child JVM runs `TermJob`, a sort spilling every 64 KB to CSV, held once its writer has the first batch (its `Running` record written, its part staged, the sort's runs in its spill directory), and is sent TERM by the test, the only process it signals: it exits 143 within a minute, its spill directory is gone (its own shutdown hook), the task's directory holds its `Running` record and no committed part, and a rerun succeeds with no cleanup. The child runs at the default configuration, `JAVA_TOOL_OPTIONS` out of its environment |
| `job/small_heap_test` | A heap too small for the rows (plans/testing/26, W5; findings 5 and 6): each operator that holds rows runs in a child JVM, `transformer run` over a directory job reading a million rows from disk, at a small `-Xmx`. Without spill each runs out: exit 1 within a bound (180 s; each took about 1 s at a load of 7), the task's `out of memory (...)` failure with what to do, its directory holding its `Failed` record alone, and no spill directory. With spill a sort completes at 64 MB and a join at 128 MB, each over the failed run's directory (the rerun needs no cleanup); a window over every row, a GROUP BY and a DISTINCT (which fold every spilled run into one map, decision 2 (a) held) run out at 64 MB with spill as without, and a partitioned window at 96 MB (its sixteen bucket writers hold their pages), and each reruns clean at 512 MB. `exclusive`, so nothing of the suite runs beside it; the children run at the default configuration |
| `job/locale_independence_test` | Runs under tr-TR (`jvm_flags`), where `"I".toLowerCase()` is a dotless i: view, column, function (`min`, `sin`, `if`, `count_if`), CAST-type and CTE names resolve whatever their case, `UPPER` / `LOWER` / `ILIKE` fold as anywhere else, `{{ ISO_DATE }}` renders, and a directory job with a mixed-case input, a task read under another case and a parquet `"compression": "gzip"` output runs; under a Thai-numeral format locale, template values and part file names keep ASCII digits. Six of its tests failed at the code before plans/robustness/16. Rule R1 of `bytecode/bytecode_rules_test` holds the same rule over the compiled classes |
| `bytecode/classfile_test` | The class-file reader every test over compiled classes shares (`bytecode:classfile`, `ClassFile.scala`: hand-written from JVMS chapter 4, no bytecode library). In a fixture compiled with the test, a `Double.compare` call, a raw `<` between two doubles, a comparison with `0.0` on either side and with an Int constant widened by `i2d` (`x > 3`), a string `match` (a switch on `hashCode`), a field read, a string constant and a `new` are each found in the method that holds them, with its source line, and a call in a lambda in the lambda's `$anonfun$` method, its handle in the method that makes it; hand-assembled code decodes `tableswitch` and `lookupswitch` at each of the four paddings and `wide` before a load and an `iinc`; every method of the Scala library and of `java.base` decodes to its last byte, and every reference their pools hold is found in some method |
| `core/io_door_test` | The file door (`core/IoDoor`, plans/testing/26 W1): each operation does what the `Files` call it stands for did and is counted under its kind (a directory made, a file created, opened three ways, written in place, listed, walked a directory before what it holds, renamed, replaced, deleted); a file created new refuses one that is there and one replaced is emptied first; `replace` writes the whole text in UTF-8 through its temp file, which it leaves nowhere, and text UTF-8 cannot hold throws as `Files.writeString` did, the target left as it was; `deleteTree` deletes a link in a tree, never what the link names; a failed operation says its operation, its file and why (`cannot list <dir>: no such file or directory`, `cannot rename <a> to <b>: ...`, `cannot create the directory <d>: not a directory`, a directory read as text `cannot read <dir>: is a directory`, a full disk's `cannot write <f>: no space left on device`), the JDK's exception its cause, a walk's unchecked failure too, and an interruption stays as it is (W3); `transformer.fault=io:<n>:<action>` (W2) counts every operation and, armed, each read and write on the door's channels, fails the `n`th as that operation fails through the door's words, makes a read or a write come back half what it had room for, parses `io:7:short` and refuses `short` at a named point, and unarmed the door hands back the JDK's own `FileChannelImpl`. Rule R13 of `bytecode/bytecode_rules_test` holds that nothing else makes these calls |
| `bytecode/bytecode_rules_test` | The rules of `BytecodeRules.scala` (plans/testing/18), held under tr-TR over the compiled classes of every module a job runs (core, sql, read, write, job, temporal, cli, gui:session) and of the desktop GUI and the data viewer (gui:vim, gui:chart, gui:components, gui, viewer:model, viewer, read at run time through `runtime_deps`). **R1**: no module a job runs calls a default-locale `toLowerCase()`, `toUpperCase()`, `String.format`, `formatted`, `f"..."`, `DateTimeFormatter.ofPattern(p)` or `NumberFormat.getInstance()`, and no desktop module folds case in the default locale (their display text may format a number in the user's locale, plans/testing/04). In the engine (core, sql, read, write, job, temporal): **R2**, no `Double.compare`, `Float.compare`, boxed `compareTo` or `equals`, and no raw float comparison between two values (`dcmpg` and the rest, neither side a constant), but in `Ops.floatCompare`, `MinMaxState`'s and `pickByOrdering`'s decided tie-breaks and five comparisons of no SQL value; **R3**, no float's raw bits (`doubleToLongBits` and the rest) but in `KeyCodec`'s key bits, `HashPartitioner.decimalHash` and the parquet `ColumnEncoder`'s dictionary, which stores values (-0.0 apart from 0.0); **R4**, no string ordering (`String.compareTo`, `<` on strings) but in `Ops.stringCompare`, which `Ops.cmp` and a sort's typed order call; **R9**, no `toEpochDay`, `getEpochSecond`, `getNano` or `ChronoUnit.between` but in `DateVector.epochDay` and `TimestampVector.epochMicros`. In every module a job runs: **R5**, no wall-clock read (`System.currentTimeMillis`, a `java.time` `now()`, `Clock.system*`) but `CURRENT_DATE`'s statement start, the default execution time (`TemporalVariables`, the CLI's, the GUI session's) and a run's record stamps (`DataJob`); **R6**, no random source (`Random`, `ThreadLocalRandom`, `SplittableRandom`, `Math.random`, `UUID.randomUUID`) but `RAND()`'s, the chaos points' held for the user. In the engine again: **R8**, no `System.getProperty`, `System.getenv`, `Boolean.getBoolean`, `sys.props` or `sys.env`, and no `transformer.*` or `TRANSFORMER_*` name, but in `core/Settings` (decision 3); **R7**, no printing, exiting or sleeping (`System.out`, `System.err`, `println`, `printStackTrace`, `System.exit`, `Runtime.halt`, `Thread.sleep`) but the fault hook's armed halt, the leak audit's exit report held for the user. In every module, the desktop's too: **R10**, no default charset or zone (`String.getBytes()`, `new String(bytes)`, a reader, writer or `PrintStream` without a charset, `Charset.defaultCharset`, `TimeZone.getDefault`, `ZoneId.systemDefault`, `Clock.systemDefaultZone`); **R11**, no string constant holding `://` but in `core/PathScheme`, the one rule for a path's scheme, and parquet-mr's Hadoop configuration (`file:///`) in `ParquetWriter.baseConf` (plans/testing/30, decision 2); **R12**, no `Files.readString`, `readAllLines`, `lines`, `newBufferedReader` or `readAllBytes`, `InputStream.readAllBytes`, `InputStreamReader`, `FileReader` or `scala.io.Source` but in `core/TextFile`, the one door a text file is read by, and the CSV reader's charset decoder (plans/testing/24, W4; with `--file` read by `Files.readString` again it fails naming `Cli.query`); **R13**, no `Files` call that opens, lists, makes, renames or deletes a file, no `FileChannel.open`, `java.io` file stream, `File.delete`, `mkdirs` or `renameTo`, no `FileSystemProvider` operation and no Hadoop file system or parquet-mr `LocalOutputFile`, `LocalInputFile` or Hadoop file but in `core/IoDoor`, the file door (plans/testing/26, W1; with `Spill.operatorDirsLeft` listing by `Files.list` again it fails naming the method and line). **R14** (plans/testing/33, W3; the plan's R11, a number the scheme rule had taken), over every module and the CLI's entry point (`cli:main`): every method has a caller in `src/main` (a call or a method handle, through its class, a class that inherits it or a supertype it overrides; one overriding a library type's method is the framework's), but a `main(String[])` and the methods its allowlist names, each with why: the library's surface README documents (`DataJob.run`, `DirectoryJobLoader.load`, `SqlEngine.explain`, `Catalog`'s `isEmpty` and `remove`, the JSON writer) and the hooks a test drives, arms or reads (the fault points, the chaos points, the leak audit, the vim engine's state, the function catalog's account of NULL, ...); what scalac writes is not counted (bridges, static forwarders, a case class's members, a val's accessor, a `final val` literal's, a default argument's getter, a local object's). Its sabotage check: a private method and a public one nothing calls, added to a fixture, are found, and one a lambda calls, one an override of `Object`'s and one called through its trait are not (`anUncalledMethodBreaksR14`). A failure names the rule, each site with its source line and what to write instead, and the rule's advice; an allowlist entry whose method no longer does what its rule bans fails as stale. Also: each module is a jar of its own; every `com.transformer` class a scanned class names is in a scanned module, so a new module cannot go unread; every reference a pool holds is found in a method; an entry covers its method's lambdas, and `*` its class |
| `//tools/mutation:mutator_test` | The [mutation tool](#mutation-testing)'s lexer and mutator over fixtures under `tools/mutation/testdata/`: a string (an escaped quote, a triple-quoted one with quotes before its end, an interpolation with braces and strings of its own and one inside another), a character literal such as `'<'`, a nested block comment and a backquoted name are each one token and hold no site; numbers; an unclosed string fails naming its line; each of the thirteen operators finds the sites of its fixture and none of the look-alikes beside them (`<-`, `=>`, `<:`, `<<`, a `*` of repeated parameters, a `+` beside a string, a sign after an `if` header, a call that continues on the next line or is a block's value; a shift's amount that is a call, `<:` and a type's `]]`; `&&`, `||`, a `case`'s `|` and a mask of 1; a constructor's or a companion's lone argument, a dotted argument and a bound that is no name; two equal arguments, a name beside a literal, named arguments and a call over two lines; `clone()`); every mutant is its source with its site's tokens replaced and nothing else, a token operator's site one token; a sample deals each file's quota an operator at a time and is fixed by its seed; the ledger leaves out an equivalent mutant by its line's text, wherever the line moved, and an entry whose line went is stale; the repository's `equivalent.tsv` reads, each entry naming an operator and its reason, one entry per change and line |
| `//tools/mutation:runner_test` | The mutation runner's decisions over a scripted executor and a file held in memory: a target that fails only on the mutant kills it at its stage, after a rerun on the unmutated file without the cache, and the later stages do not run; a target that fails on the unmutated file too kills nothing; one that fails at random over 400 mutants kills one only when its rerun passes; a timeout, a mutant that does not compile (no test runs) and a test target that does not build with it; the file put back when a test run throws, and by `restore` mid-mutant (a stopped campaign's shutdown hook); a mutant whose site the file no longer holds refused; the build event protocol read for each target's worst shard, its longest attempt, a target that did not build, each target's timeout and each attempt's log, and a `test.xml`'s failed tests |
| `//tools/checks:checks_test` | [The opt-in checks](#the-opt-in-checks)' runner without Bazel: a recorded build event file (three targets of a default run, `slt_test`'s four shards among them) green, its slowest shard named with its share of its timeout, and edited red (a failed shard, a timeout, a target that did not build, one never reported, and a command that failed with no target to blame); a ledger line read back as written (a coverage run's with its `lines`), a scratch ledger appended to under one header, and every malformed line refused, naming it; `status` over a history of three commits (green at HEAD, green before a `src/main` change, a green run on a dirty tree that counts for nothing, a commit on no ancestor of HEAD); a campaign's failing seeds read from `Props`'s message and added to a scratch replay file once; the seed of the day, and every nightly count below a day's block; the configurations held to `.bazelrc`'s nine and the campaigns to the fuzz package's `*_fuzz_campaign` targets and their classes |
| `//tools/coverage:coverage_test` | [Coverage](#coverage)'s analysis over a recorded run: a fixture jar (`tools/coverage/testdata/fixture.jar`, from `Fixture.scala.txt`) and its execution data recorded under the agent twice as two tiers; the recorded data matches the jar's classes; a line is run when either tier ran it; a hand-written conditional is an `if`, a `while`, a `&&` or a `||` in code (not in a comment or a string) or a line going on from one; `which == "a"`'s null test scalac wrote is a raw branch, no side never taken; an item is a run of one method's lines never run or with a side never taken (a condition and the throw it guards one item, two methods never called two); the figures (lines, run, each tier alone, raw branches, sides never taken); a method that returns `Nothing` named, with its line; a disposition covers the items whose first line has its text, and one that covers none is stale; the report and `items.tsv`, and the ledger's figures by package; a configuration's options read from `.bazelrc` and a pass's flags; and every line of `unreached.tsv` names a line of its file in the engine's sources |
| `//examples/jaffle_shop:jaffle_shop_test` | The jaffle-shop job as CLAUDE.md's second step runs it by hand (plans/testing/20, W6), in the default suite and so under every whole-suite configuration: the job directory run in-process into the test's temporary directory, its 15 tables and 26 validations loaded, every task Succeeded (so every validation found no row), and each table's rows those the deploy jar made on 2026-11-10 (935 customers, 61,948 orders, 90,900 order items and the rest), since a validation passes over a table that came out empty too. Skipped under `--config=hashzero`, where every key hash 0 makes its hash maps of up to 90,900 keys a scan per lookup on one core (286 s of its 300 there, 2 s under every other configuration), with `assumeTrue` and that reason |
| `//examples/directory_app:directory_app_test` | The directory example as its deploy jar runs it (plans/testing/20, W6), in the default suite and so under every configuration: both tasks Succeeded, its validation passing, 11 enriched events and the 2 tiers that bought, each table's directory under the output templated `day={{ today }}` at the execution time's day (`day=20260101`) |
| `core/json_test` | `core/Json`, the one JSON reader and writer (plans/testing/24, W2): scalars, escapes (`\/`, `\b`, hex digits in either case), containers keeping the written order of an object's keys, a config's fields and the option map's scalars as text (`1e3` as `1000`, `2.50` as written); **`Json.escape` writes any string as JSON text UTF-8 holds and `parse` reads back unchanged**: every control character, a surrogate pair as itself, and half of one or a reversed pair as `\u` escapes (written raw, half a pair failed the whole file's write); **a whole number reads back as the integer written** (`aWholeNumberReadsBackAsTheIntegerWritten`: past 2^53, at either end of BIGINT, `1.0` and `1.2e1`, and none for a fraction, a number past BIGINT or an exponent of twelve digits, read at once; both parsers read every number as a DOUBLE); **every refusal is a position in the parser's own words** (`everyRefusalIsAPositionInTheParsersOwnWords`: 28 texts, `1.2.3`, `1e`, `01`, `.5`, `+1`, `NaN`, `\uZZZZ`, `\u-001`, a raw tab in a string, an unclosed string, object and array, a trailing comma, a NUL, text after the value and a key written twice, each with its position and words, where they were Java's, `\u-001` was read as U+FFFF and a truncated object's message held a NUL; plans/robustness/27's key written twice in a nested object too); **nesting past the limit is refused and the limit is read** (`nestingPastTheLimitIsRefusedAndTheLimitIsRead`: 513 and 200,000 levels refused at the bracket that passes 512, where 200,000 overflowed the stack, and 512 levels of arrays and of objects read, written and read back on a thread of 512 KB); written values read back equal; **JSONTestSuite** (`JsonTestSuiteTest`; plans/testing/24, W3): `src/test/data/json/` vendors nst/JSONTestSuite's `test_parsing/` and `test_transform/` at commit `1ef36fa` (MIT, 0.35 MB), each file read through `TextFile.decode` (the one door: a byte-order mark skipped, bytes that are not UTF-8 refused at their offset) and `Json.parse`: 93 of the 95 `y_` files read and written back equal, the two that write a key twice refused by plans/robustness/27's decision, each a line of the directory's `MANIFEST`; all 188 `n_` files refused at a position (176 by the parser, 12 by the encoding rule); the 35 `i_` files (22 read: numbers past a DOUBLE or a BIGINT, kept as their text, half a surrogate pair, 500 nested arrays, a byte-order mark; 13 refused as not UTF-8) and the 22 `test_transform` files (16 read, the value pinned as `Json.write` writes it back; 3 keys written twice and 3 raw invalid code points refused) each as its `MANIFEST` line says, with its reason; **any text is read or refused at a position** (`anyTextIsReadOrRefusedAtAPosition`, 3,000 seeds, `FUZZ_SEEDS` scales it: a corpus file's text, a generated document, a run of the grammar's own characters or nesting about the limit, each cut or mutated a character at a time, read on a 1 MB thread within 5 s, written back equal or refused as `JSON parse error at position N` with N within the text and no control character in the message; against the parser with the old `\u` reading, seed 44 failed, refused in Java's words), its guard `jsonTextReachesEveryKindOfRefusal` (a tenth of the seeds read and a tenth refused, and a refusal nested past the limit, at a string, a number, a literal and a container in a hundredth each) |
| `job/job_files_test` | The GUI's job-directory writes (`JobFiles`): names, collisions, minimal and full configs, relative and cloud paths, updates, deletes, JSON that parses back, and **what the loader would refuse is refused before writing** (`addInput_rejectsWhatTheLoaderWould`: an unknown option, a value its option cannot take and a format that is none, for an input and a table, leave nothing on disk, plans/robustness/27) |
| `job/directory_job_loader_test` | End-to-end `DirectoryJobLoader.load(...)`: basic run, relative vs absolute input paths, validations dir (success + failure), templated input paths + outputDir, alphabetical chaining, default outputDir, JSON scalar→option-map coercion, error cases (no/multiple `.json`, missing `main.sql`, missing jobDir), **per-table `output.json` `partitionBy` extends output path, absent leaves path unchanged, malformed throws**, **default `jobRunOutput` lands at `<outputDir>/job.json`**; **a key, option or value the loader cannot read fails the load** (`aKeyOrValueTheLoaderCannotReadFailsTheLoad`: each row of plan 27's table, an unknown input key, a misspelt CSV option, `"header": "yes"`, an unknown format, a key written twice, a misspelt `output.json` key, `"spill": "yes"`, a size with a unit, an option of the other format and an unknown compression, each naming the file, the key and what it takes, while a config of every accepted key loads, plans/robustness/27); a CSV input takes `read_partition_size_bytes` too, a whole number of 1 or more; **a job under a directory whose name holds a pattern character runs on its own inputs**, a literal one and a glob, under `Projects [work]`, `a]b`, `Projects {work}`, `a}b`, `a{b,c}`, `star*dir` and `what?dir`, the last three beside a sibling directory the old reading matched, and **an input whose file name holds one reads that file** (`data/users[1].csv`, `data/a{b}.csv`, and `data/c*.csv` beside `cX.csv`; plans/testing/30, finding 1); **a job's SQL and config files are UTF-8 with a byte-order mark skipped**: a `config.json`, `output.json`, `main.sql` and validation each starting with one run, a Latin-1 `main.sql` stops the job naming the task, the file and the byte's offset, and a Latin-1 `config.json` fails the load naming the input, the file and the offset (plans/testing/30, W3); **a table whose `partitionBy` leads into another table's directory does not start the job**, naming both and writing nothing (finding 4); **each config key no job test named does what it says** (finding 9): `inferSchema` true reads typed columns and false is refused as the job loads, `binaryAsString` reads a parquet `BINARY` as text (and without it `UPPER` refuses the column), `lineEnding` `\r\n` ends every line written, `parquet_write_parallelism` 1 writes every part file; **a CSV input read in ranges is a partition a range**, a part file each, every row once (finding 10); **an input's `maxRowChars` refuses a row past it** (`anInputsMaxRowCharsRefusesARowPastIt`: a quote left open past 40 characters fails the input naming the line it opens on, and rows within the limit read) |
| `job/job_output_layout_test` | `JobOutputLayout.detect`: SingleRun when `<dir>/job.json` is a direct child, MultiRun when `<dir>/<sub>/job.json` is present (sorted newest-first by `finishedAt`), Empty for dirs lacking either, skips subdirs without job.json, ignores malformed manifests, **runs finished inside one millisecond still list newest first** (the sort reads the whole `finishedAt`, so a tie is not left to the directory listing's order) |
| `job/job_paths_test` | The paths a job builds from text (plans/testing/30). `TaskRunRecord.discover`, the GUI's partition picker: every character of a templated output path outside its placeholders is itself (an output under `Projects [work]` and five other such names, three beside a decoy sibling), each templated segment matches its own text around its placeholders, and a pattern whose first templated segment sits right under the root is walked from the root, on an in-memory Jimfs file system written at its root (plans/testing/19's held m235); and **a path's scheme** (`core/PathScheme`, decision 2): what a scheme is (two characters or more before `://`, so `C://` is none), twelve schemes other than `file` in lower case, upper case and capitalized each refused as an input (the load fails, its reader skipped), an output (its task fails) and a run record (a warning), nothing written under the working directory, where all but a lowercase `gs://` and `s3://` were written there as relative paths; `file://`, in each case and as `file://localhost`, read, written and recorded as its local path; and a directory job's input with a scheme never joined to the job directory; and **the file-system matrix** (W10): a job directory reached through a link, and a pattern whose walk starts at a link to a directory (which matched nothing); a job under a path past 500 characters and under names with spaces and letters past ASCII, its record naming its inputs as written; an output directory the run cannot write fails its task naming it, and an unreadable input its load, with its warning (skipped when the test may write anywhere); two tasks whose names differ only by case refused; and **every path the job module builds from text by Windows' rules**, on a Jimfs file system answering as Windows does: what is absolute, a pattern's absolute form, a glob under `Projects [work]` with either separator and in any case, the loader's join and base, `JobFiles` writing `/`, the partition picker, two outputs differing only by case, and `file:///C:/` (decision 5) |
| `job/record_formats_test` | **The run records as every writer the project has had wrote them** (plans/testing/30, W5): `src/test/data/records/` holds one output tree per generation of the format (2026-05-18 d3c7234 to 2026-11-01 de45124, five, MANIFEST), each written by that generation's own engine, compiled from git history by `tools/records/gen_fixtures.sh`, running one fixed job (a task of each terminal status, a metered one, a parquet one); each reads back with today's readers, its fields as written and the later ones absent, its outputs as rows, its failed validation's sample. **Today's writer is held to a golden** (`records/golden/`, instants and paths as placeholders): a difference is saved among the test's outputs and is a new generation. README's two record examples read with the readers. **A record of another schema version is never read as version 1** (`2`, `0`, `1.5`, `"1"`: unreadable, naming the version), one with none reads as 1. **Every path a `job.json` holds is absolute**, a relative output's `perfManifest` too (finding 6); **a record is read as UTF-8, its byte-order mark skipped** (`aRecordIsReadAsUtf8ItsByteOrderMarkSkipped`: `_run.json`, `job.json` and `_perf.json` with the mark read, and with a Latin-1 byte unreadable naming the file and the offset; at the code before, the mark made each unreadable, plans/testing/24 W4); **an unreadable record names its file** (`anUnreadableRecordNamesItsFile`: a `_run.json` cut short or with a time that is no instant, and a `job.json` cut short, each unreadable naming the file; at the code before, `unreadable: JSON parse error at position 38: ...`, found by `csv_fuzz_test`'s mutation property) |
| `docs/readme_blocks_test` | README's fenced blocks and the site's `<pre>` blocks (plans/testing/32, W5; see [README and the site as tests](#readme-and-the-site-as-tests)): 57 blocks, each with its disposition in `ReadmeBlocksTest.Dispositions` or the test fails, and a disposition no block matches fails it too; `transformer run` and `query` lines a transcript's command (README's quick start and query, the site's run, query and break-it run) and the result blocks and the site's lines what those commands print; other transformer lines parsed (`gui`, placeholders, Airflow's command with its templates rendered, `trades.parquet`); SQL over the jaffle-shop job (`--job`) and in the data viewer's catalog of a run of it as `jaffle_out`; a `config.json` and an `output.json` loaded in a job; the site's copies of the example's SQL and JSON files its files' lines; the site's run record excerpt's keys a record's; the run and query options tables the usage text's flags both ways, the dot commands `.help`'s, the synopsis the usage's, the run exit codes those the transcripts show; EXPLAIN's example what EXPLAIN prints over `t(a, s)` and `u(a, x)`; the shell's example run over the example's orders; one object of `docs:readme_scala` a `scala` block. With the Philadelphia row's count changed or the `--` row gone, it fails naming the block or the flag |
| `docs/readme_scala` | Not a test: README's `scala` blocks, each an object extending `ReadmeNames` (the names a block leaves to its reader), made by the genrule `:readme_scala_src` from README and compiled against the library, so a block that no longer compiles fails `bazel test //...`'s build |
| `cli/cli_test` | The `transformer` command line without JavaFX. Parsing: no args / `help` / `-h`, and `--help` or `-h` after `run` or `query`, print help; `run` defaults `--output` to none and the execution time to now truncated to whole seconds; flags in any order; missing value, repeated flag, unknown option, a second job dir and a non-ISO instant are usage errors with their message; `gui` takes at most one dir; an unknown command is refused. Running: a passing job exits 0, prints `Job SUCCEEDED (1 Succeeded)` and writes `job.json` and `_run.json` under the templated `--output`; a failing validation exits 1 and names the validation and its row count; a missing job dir and an unloadable job (an input dir with no `.json`) exit 1 with the reason on stderr. **`query`** (`CliTest`): its flags (`--table` with `--option` keys and `format`, `--job` with `--job-output` and a default execution time of now, `--format`, `--max-rows`, `--output`, `--`) and each usage error with its message; a query over a CSV prints a table; statements from `--file` and standard input; `--output` writes a parquet file that reads back; `--job` reads a run's tables and inputs by name, a table's output directory reads as `--table`, a name the job has is refused, and a job with no run warns and offers its inputs; a failing statement exits 1 with its line. `SqlScriptTest`: statements cut at `;` outside quotes and comments, each piece's line, dot commands only where a statement starts, when an input is whole; `CREATE VIEW` (`OR REPLACE`, `TEMP`, a column list, quoted names), `DROP VIEW`, `COPY` (a query with nested parentheses or a name, `WITH`, options as strings, words and numbers) and what each refuses; dot command words with quotes; definitions put in a query's own WITH, after `RECURSIVE`, or in a WITH of their own, ahead of the query or around it in parentheses. `ResultPrinterTest`: a table's header, types, right-aligned numbers and NULL; no rows; the first and last rows past `--max-rows`, found across batches; a value cut at 40 columns; middle columns giving way to a width; a wide character's two columns; box-drawing characters where the stream encodes them, ASCII else; control characters escaped, in a column's name too (`aColumnsNameIsShownAsAValueIs`: a CSV header's line break and tab, which the table's header and line mode printed as they are, breaking the header's line, plans/testing/32), and the line and paragraph separators and the bidirectional controls with them, a zero-width joiner and a no-break space as they are (`aLineOrDirectionControlShowsAsAnEscape`, decision 1 (a)); CSV and TSV as the writer writes them; JSON and JSON Lines (numbers, NaN, dates, escapes, two columns of one name refused); Markdown; line mode. `QuerySessionTest`: views read in a statement, its own WITH, a join and `EXPLAIN`, with a column list and a WITH of their own, reading the files as they are now, a view and a statement reading one with a window frame written as its start alone (finding their views threw), a statement whose CTE has the name of a view it reads in the CTE's body or in a definition before it (`aCteNamedAsAViewItReadsReadsTheView`: the view defined around the statement, where it went undefined), and each refusal (exists, name taken, reads itself directly or through another view, repeated column, unknown column or table); `DROP VIEW`; `COPY` with CSV and parquet options and `FORMAT`, and each refusal; `.tables`, `.schema`, `.table` with options, a directory of parquet files and its refusals, `.mode`, `.maxrows`, `.timer`, `.read` (nested, stopping where it fails, a script reading itself), `.quit`; the first failing statement stopping the script with its line; `--output`'s one query; and a cancelled statement: nothing printed, no file written, and the engine's scans stopping at their next batch; and a statement printing into an output that closes (a stream that fails after 200 bytes, as `head` leaves) stops, an endless table read no further. `--spill` and `.spill on|off` reach the options each statement runs with (`optionsFor`). `ShellTest` (a JLine `DumbTerminal` over streams): a statement over two lines is one input and one history entry, a backslash and `!=` reach SQL, an error is said and the shell reads on, and Ctrl-C (`Terminal.raise`) stops a statement over an endless table, an aggregate and a table reading both its partitions at once, prints `Cancelled`, and the shell runs the next statement. `ShellTerminalTest` (plans/testing/32, W4: an `ExternalTerminal` of type `xterm-256color` over pipes, which JLine treats as capable, its line discipline a pseudo-terminal's, keys typed as a person types them): Tab completes a table's name, a keyword and a dot command, Enter in a statement without its `;` gives the continuation prompt, the statement over lines is one history entry in the file given; Ctrl-C (byte 3, the INT signal) at the prompt drops the line, during a statement over an endless table stops it and prints `Cancelled`, and twice, while a statement is inside work that asks for no stop, returns to the prompt saying the statement finishes in the background; a table fits the terminal's 40 columns. What only a real terminal gives is the runner's `shell` check (`tools/checks/shell_pty.py`). **A result of several partitions, read on the pool** (plans/perf/14): `ResultPrinterTest` holds every format to print byte for byte what it prints from the batches in order, over partitions of 0, 1, H - 1, H, H + 1 and many rows (H the first rows a table shows), some empty, a row or seven a batch, `maxRows` 0, 1, 2, 3, 40 and past the total, a table also at a width and in ASCII; results of no partition, of one and of several empty ones; and a slow first partition before 10,000 of a row each leaving at most 400 rows held (`TableSlices.mostRowsHeld`). `QuerySessionTest`: cancelling stops a table and CSV over four partitions read at once, the batches served bounded; a closing output stops CSV over four; a partition failing at its third batch fails the statement with its message in table, CSV and markdown, the others stop, and nothing reads after the script returns; a table after an output that closed reads nothing; a `LIMIT` reads a batch or two; a `LIMIT` over a join of an endless table returns after one output batch's worth of probe batches, where the join probed its whole probe side first and never returned, and cancelling stops a join's probe, read on the pool under an aggregate, at its next batch; `COPY` and `--output` of three files' partitions write the one-thread write's text, in partition order, and parquet that reads back in it; `COPY ... (FORMAT parquet, PER_PARTITION_OUTPUT true)` writes a parquet file a partition with rows, which reads back in partition order, and says how many, one file for an aggregate; it refuses a directory that holds files, a file, CSV, a value neither true nor false, and `parquet_write_parallelism` without it; and a failed or stopped one leaves no part file, nor a directory it made. `run --output` with a scheme other than `file` (`s3a://`, `GS://`, `hdfs://`) fails the job, naming the path, where `s3a://` exited 0 having written `./s3a:` (plans/testing/30, finding 2). A table whose SQL does not parse: `Job FAILED (did not start)`, and the error names the table, its file and the line and column, without the parser's forty expected tokens (finding 3). A job's output whose `_run.json` is of another schema version, or damaged, is refused by `.table`, saying why (finding 5).; **a script is UTF-8 by every door, its byte-order mark skipped** (`aScriptIsUtf8ByEveryDoorItsByteOrderMarkSkipped`: `--file` and standard input with the mark read it, and a Latin-1 one by `--file`, standard input or `.read` is refused, exit 1, naming the file or standard input and the byte's offset, no stack trace; at the code before, `--file` threw `MalformedInputException` and standard input answered `caf` and U+FFFD, plans/testing/24 finding 3) |
| `cli/transcript_test` | The program as a user starts it (plans/testing/32, W1): every transcript under `src/test/transcripts/` run command by command as `java -jar` of `//:transformer_deploy.jar` in a child JVM, in a scratch copy of the transcript's files, its standard output, standard error and exit code the transcript's line for line (see [Transcripts](#transcripts)): `usage` (the usage text on standard output when asked for and on standard error after a usage error, exit 2, and a SQL argument that begins with `--` read as an option until `--` says what follows is the SQL); `query-formats` (the seven formats over NULL, an empty string, a quote, a comma, a tab, a line break, a carriage return, wide and astral characters, a control character, a vertical bar, NaN and the infinities as FLOAT and DOUBLE, a negative zero, a `DECIMAL(38,3)`, timestamps before 1970; each format's empty result; column names holding a line break and a tab); `query-statements` (an argument, `--file` and standard input, an error at the second statement of three with its line, `--output` and `COPY` to CSV and parquet read back, `--max-rows`, views and dot commands, a reader that closes the output after two lines, exit 1 and no message); `query-encodings` (plans/testing/24's rule at every door: a byte-order mark skipped, a Latin-1 byte refused naming the file or standard input and its offset); `run` (a job of each outcome and its exit code: all succeeded with a templated `--output` and an execution time with an offset, a failed task with a skipped dependent, a failed validation, an input that fails to load and that no task reads, a table whose SQL does not parse, an unknown template variable, an input with no config, a missing job directory); `jaffle` (the jaffle-shop example as README and the site run it). The format reads back every byte it writes, and a command's words are a shell's. The children inherit a whole-suite configuration's `JAVA_TOOL_OPTIONS` and override its zone and locale with their own flags, so the test runs under `--config=zone` unchanged |
| `gui/sql_highlighter_test` | The pure-Scala SQL tokenizer in `gui/SqlHighlighter.scala` — null/empty input, case-insensitive keywords, a word is a function when `(` follows it (a column named `count` and an alias `e` stay identifiers, a keyword before `(` stays a keyword, `CURRENT_DATE` is a function without one), type names only where a type is written (after a CAST's `AS`, before `(`, before a typed literal's string; `date` as a column or alias stays an identifier), identifier classification, integer/decimal/scientific numerics, single-quoted strings with `''` escape + unterminated, line / block / unclosed-block comments, top-level `{{ template }}` tokens, template inside a string stays a string, punctuation tagging, full SELECT query round-trips losslessly, window-function keywords and RANK as a function, and the style class each kind takes |
| `gui/vim_engine_test` | The vim engine held to Neovim's recorded answers ([The vim corpus](#the-vim-corpus), `VimCorpusTest`): 2,000 generated cases and the inputs of 938 of VSCodeVim's tests replayed through the engine, the text, the cursor, the mode, the bell and each named register held to Neovim's, each case the engine answers otherwise citing a row of the vim ledger in docs/gotchas.md, a citation failing once the engine agrees; and the generator's guard. Then the hand cases (`VimEngineTest`), over a plain string (`gui:vim` alone, no JavaFX): each case is the text with `\|` at the caret, the keys in vim notation, and the text and caret after, as Neovim leaves them with its defaults and `shiftwidth=2 expandtab` (the cases were run through `nvim --clean --headless` and agree). Key notation round-trips; word, line, find, bracket, paragraph and screen motions; delete / change / yank / put / join / replace / case / shift / increment with motions and counts, vim's exclusive-motion rules and `cw`; word, quote, bracket (multi-line inner blocks linewise) and paragraph objects, and every bracket and quote object failing at the end of the text; visual and visual-line operators, `p` over a selection swapping the register, `gv`; insert commands, autoindent and its removal on an empty line, insert-mode keys, counts, replace mode; the mode line; undo / redo (an insert one step, a move inside it a new one) and `.`; named, appending, black-hole, numbered, small-delete and clipboard registers, and a count before a register, after it or both; search with vim regex, wrap messages, search under an operator and in visual mode; ex ranges, `:s` with groups, `&`, flags and visual ranges, `:d :y :j :>`, `:w` / `:q` / `:q!` / `ZZ` through the host; macros, and a failing command stopping one; read-only text; where the cursor lands after each kind of change and after undo (nvim's `nostartofline`, tabs as 8 columns); and what the host's own actions (a click, a paste, an edit, select all) do to the engine. `EditorBufferTest`: the buffer the SQL editor gives the engine over its text area with no JavaFX (selecting shows the caret, every line on screen until the area is laid out, the clipboard's line breaks `\n`, `:w` and `:q` the host's) and the status line's mode and message |
| `gui/vim_key_events_test` | How the SQL editor reads JavaFX key events (`VimKeyEvents`): keys that type nothing go to the engine, printable keys wait for KEY_TYPED; on macOS every Ctrl chord is vim's and Cmd+R / Cmd+Enter are the window's while Cmd+Z / C / X / V / A are the platform's; elsewhere Ctrl+C / V / Z are the platform's, other Ctrl chords vim's and Ctrl+Enter the window's; typed characters, control characters, chords, and AltGr / Option characters |
| `gui/result_persister_test` | Interactive-SQL persist path: one part file per source partition with `_run.json` record stamping status=Succeeded + the right row count + format + file list, `csvHeader=false` toggle, `maxPartitions=Some(1)` coalesces multiple partitions into a single part file, unknown format rejected; **it writes as a job's task does** (plans/testing/06): a directory of stray part files no record names is refused and left as it was (it wrote over them and named all four in its record), a save that fails part way (half a surrogate pair in its second partition, now a fault at the second partition's first batch) leaves only a `Failed` record, and the record names exactly the parts the save wrote |
| `gui/dag_layout_test` | `DagLayout.compute` with no JavaFX on the classpath (`gui:session` alone): an empty DAG, tasks only (the layering the canvas always used), inputs laid out as layer zero beside the tasks that read them, input names matched case-insensitively, and the `TaskDagNode` input deps the layout reads, including those a validation's SQL adds |
| `gui/chart_test` | What a query's chart draws, with no JavaFX on the classpath (`gui:chart` alone), over batches built from rows. `ChartDataTest`: the spec a result suggests (a line along its first date, bars along text, numbers alone, nothing without a column of numbers to draw along another) and what a spec keeps for the next result (columns by name in any case, the type while X stays; a column along X is not also up Y); rows sharing an X combined as each aggregate does, NULLs left out and COUNT 0 where there are none, Y titled `SUM(amount)` only when rows combined; bands of text in the order they came and of numbers and dates sorted, NULL last, -0.0 one band with 0.0; a line along dates, timestamps and numbers, a NULL X left out in a note; a series per Y column or per split value, past eight the seven largest and Other, which combines its own rows (its AVG is not an average of averages); a pie's slices folded past seven, its zeros unlisted and its negatives refused; a scatter's rows uncombined, its first 10,000 only; bars stopping at 500; no rows, no values, no Y; NaN and infinity left out in a note. `ChartScaleTest`: round ticks holding a range, in decimal (0.3, not 0.30000000000000004), a one-value range widened, never more than asked for; labels in full with commas below 10,000 and compact (`2.5K`, `-20K`, `1.5M`) on an axis reaching it; values and shares as a tooltip writes them; calendar ticks by month, day, Monday, round years and hours, a date axis a day apart at least. `ChartFileTest`: a chart's file is named after what it draws, what a file name cannot hold one underscore; the PNG holds the pixels it was given |
| `gui/scene_smoke_test` | The job GUI built on Monocle's headless platform in a JVM of its own and used as a person uses it ([The scene smoke tests](#the-scene-smoke-tests)): a job opened, run, its rows previewed, queried, charted and persisted from the console, opened again over a second run, and vim keys typed into an editor; every check on the scene graph |
| `viewer/scene_smoke_test` | The data viewer built the same way over a folder of two jobs: its list, a query across both, a table inspected, its lineage |
| `gui/rows_test` | What a grid of rows shows, with no JavaFX (`gui:rows` alone, `RowSampleTest`): a view's first rows read a partition at a time and no partition past them, a sample truncated only when rows are left out; `append` up to its max; a cell's text (a decimal in full, bytes by their count); NULL first then values by their own order, bytes unsigned, mixed types by their text; a column as wide as its header and its first values, between 70 and 360 pixels; a copy tab-separated with its header and NULL as nothing |
| `gui/job_session_test` | What a `JobSession` reads back from disk, with no JavaFX on the classpath (it depends on `gui:session` alone). `readOutputAsView` routes an ext-less output directory by its `_run.json` format (a parquet directory is not read as CSV), lets the record's format override a `.parquet` path substring, and falls back to the substring for a bare CSV file with no record. **Reopening a finished run** of a directory job with one task per terminal status (succeeded, failed, validation-failed, skipped): every task's three timestamps and queue wait are the ones the run reported, a Failed or Skipped task has no output path (the run reported none, and the details panel must not say "Wrote to"), and a record written without an enqueue time reopens with no queue wait; **reopening without a task's record** (the rules of plans/robustness/15): a deleted record reopens from the task's `job.json` entry with its failed validations' names and row counts, timestamps and output, and one run-log line; two swapped records each reopen from their own entry, neither in the other's partition picker; a `runFile` that resolves nowhere falls back to the task's own record of the same run, silently; a deleted `job.json` leaves every task restored from its record and one warning; a `job.json` from before entries carried timestamps and failed validations still reads, its task's duration and failed validations unknown; and **a task whose `_run.json` says `Running`** (its run stopped while writing the directory) **reopens as `UiTaskState.Unfinished`**, with no output path and no preview, though `job.json` says it succeeded (plans/testing/06); **the partition picker lists both runs of a templated output under `Projects [work]/`** (plans/testing/30, finding 1); **a task whose record is of another schema version reopens from its `job.json` entry**, the run log naming the version (plans/testing/30, finding 5); **a reopened run shows its consistency warnings** from `job.json`, the task whose record went reopened from its entry (finding 8). **A session fed from its own run** (`JobSessionLiveTest`, plans/testing/31, W4): a directory job with a task of each outcome and an input that fails, run through `RunFlow` as the GUI's Run does, each callback's update drained from a queue as the FX thread would: after each, no task's or input's state moves back, a finished task's output and record are the run's and an unfinished one has none, and the session is running and cannot run again; at the end every task is `Done` with the run's result, the failed input `Failed`, and every task's state, output, record, partition picker and reason, `job.json`, the run picker and the warnings equal a fresh reopen's. A run whose executor throws ends failed with its message |
| `viewer/model_test` | The data viewer's model with no JavaFX on the classpath (`viewer:model` alone), over real jobs run into a temporary folder (`Fixtures`: a shop reading a CSV outside the folder, marketing reading the shop's table, a report reading marketing's through a glob). `RunFolderTest`: every job output under the folder is a dataset with its tables and their directories; the runs of a templated output are one dataset, newest first, named without the templated part, whether it comes after the job's name or before it; a folder that is one run is named after itself, and SQL names are identifiers, unique regardless of case; a `job.json` from before records carried a template is a dataset of its own, and an unreadable one a warning; a folder moved since its runs still finds its tables; a table whose `_run.json` says `Running` is unfinished, with no rows and no SQL name, whatever its `job.json` entry says (plans/testing/06). `LineageTest`: edges within a job (input → table, table → table) and across jobs (a table directory, a glob of part files), the whole lineage of a table both ways, the datasets each reads and is read by; an input reading a file in a table, or the table through a symbolic link, is that table's; an input reading an older run joins the table and says it is not the run shown; the layout puts datasets in columns by what they read and nodes inside their box, inputs first, none overlapping, and hit-tests a node and a box; one table's lineage (`aTablesLineageAlone`) lays out only what it is made from and what is made from it, a box only for the datasets those are in, still in columns, and a dataset's lineage is every node of it and theirs. `QueryCatalogTest`: one `<dataset>__<table>` name per table and outside input; a query joining tables of three jobs, an outside input, and a CTE named in another case; a query with a window frame written as its start alone, whose tables went unregistered; a CTE named as the table it reads, in its body and in a definition after another's (`aCteNamedAsTheTableItReadsReadsTheTable`); `shop.customers` and an unknown name refused with the name to write; a failed table has no rows, and no SQL name, and the catalog says why for the inspector's Data; showing another run reads its tables and keeps the selection; reading the folder again keeps the selection on the same table though a dataset added before it moves its index, finds an input and a dataset again, and drops what is gone. `InspectorHistoryTest`: Back and Forward through an inspector's subjects, each with its view, and a new step from the middle dropping what Forward would reach; updating the steps moves each to where the session finds it and drops the rest, or refuses when the subject shown is gone; which views a table, an outside input, an input reading another dataset's table and a dataset each have; an input recorded under a folder whose name holds `[` joins the table it names (plans/testing/30, decision 1) |
| `core/metrics/metrics_collector_test` | Sub-plan 1 of the instrumentation work — disabled-path identity (planner returns un-wrapped operators given default `ExecutionOptions`), enabled-path shape (`OperatorMetrics` tree for a Scan→Filter→Project query), `TaskMetricsRecord` round-trip including the operator tree + per-task CPU / allocation / GC fields, partial-counts survival on a failed task. Also covers `MetricsCollector.parseBool` semantics + `globalDefault` resolution + ThreadMXBean `isInstanceOf` guard; **a `_perf.json` round-trips a task name holding half a surrogate pair** (it was never written) |
| `core/metrics/operator_counters_test` | Sub-plan 2 — per-operator custom counters across HashAggregate / HashJoin / Sort / Distinct / Window / Scan / Exchange. Index-drift asserts (`IdxCounterNames.length == highest Idx + 1`) for each operator catch counter-array vs index-constant mismatches; per-operator populated-counter tests build a small fixture, drain through a `MetricsNode`, assert `groupCount` / `buildSideRows` / `comparatorCalls` / `partitionCount` / `bytesRead` / `rowsRoutedShard*` populate to the expected values. Covers the spill-on path for HashAggregate too — a tiny-threshold spill fixture asserts non-zero `spillEvents` + `bytesSpilled`. From the 2026-11-02 mutation campaign (plans/testing/19): **a hash join built without saying which side builds its right one** (`hashJoinExecBuildsItsRightSideByDefault`); its `buildNanos` is a duration within the run, not a reading of the clock; and **an aggregate over no rows buffers no bytes** under spill on the codec path (`hashAggregateExecOverNoRowsBuffersNoBytes`); **`AggMerges` counts a merge only while a test turns counting on** (`aggMergesCountOnlyWhileCounting`: a GROUP BY over four partitions that share every key counts nothing with it off and counts with it on; counted always, the merges cost a GROUP BY of a million groups over eight files 13% of its time, plans/testing/29) |
| `sql/exec/metrics_plan_wrap_test` | `PhysicalPlanner.plan` wrap path — confirms that when `opts.metricsEnabled = true` every operator in the returned tree carries a `metricsNode`, ids are pre-order indices, and the wrapped tree's `execute(p)` chains through `MeteredIterator`. When `metricsEnabled = false` the planner returns the un-wrapped tree byte-for-byte (object-identity gate on the operator references). |
| `bench/bench_diff_test` | `BenchDiff` over the two baselines checked in (plans/testing/30, W11), in the default suite: a baseline against itself regresses nothing and every operator returns its rows; the spill-off and spill-on jaffle baselines differ as their files say (four tasks over a fifth slower spilling, no operator's rows changed); and an operator returning other rows, or a plan of other operators, is reported by task |
| `bench/jaffle_regression_test`, `bench/jaffle_spill_regression_test` | **Perf-tagged.** Opt-in via `bazel test //... --test_tag_filters=perf`. One target a mode, each JVM started with its own `transformer.macro.force_spill` and metrics setting, both read once a JVM (plans/testing/20, finding 7: one target that set them inside each test method ran its spill-on mode with spill off). Each runs jaffle in-process, parses each iteration's `_perf.json` files, asserts no task's median wall time regressed by more than 20% (spill-off) or 25% (spill-on) against `benchmarks/baseline/jaffle_shop{,_spill}.json` (both captured again on 2026-11-10), and the spill-on one that every iteration spilled (a `bytesSpilled` counter above zero). Excluded from the default `bazel test //...` invocation via `.bazelrc`'s `--test_tag_filters=-perf` because the baselines are machine-dependent — see [Performance regression guard](#performance-regression-guard) |

`JobSession` is not thin UI: it opens a job directory and rebuilds a finished run
from its records, and `gui/job_session_test` plus the `Hydration` oracle in
`fuzz/dag_scheduler_fuzz_test` cover it, a session fed live from a run too.
It builds with `DagLayout` and `RunFlow` as
`//src/main/scala/com/transformer/gui:session`, which has no JavaFX dependency,
so both tests (and `gui/dag_layout_test`) run without the toolkit's jars. What
a panel works out is in a class with no JavaFX and a test of its own
(`RowSample`, `ChartFile`, `EditorBuffer`, `VimStatus`, `RunFlow`); the data
viewer's model is `viewer/model_test`'s (the inspector's views and history
included), and the chart both apps' SQL consoles have is `gui:chart`'s
(`gui/chart_test`).

### The scene smoke tests

`gui/scene_smoke_test` and `viewer/scene_smoke_test` (plans/testing/31, W6)
build the windows themselves on Monocle, JavaFX's headless platform
(`org.testfx:openjfx-monocle`, test-only), each in a JVM of its own whose
flags choose it, so no window opens on a screen. `GuiApp.show` and
`ViewerApp.show` build a window over a session the test holds, and `Fx`
(`gui:scene_kit`) runs work on the FX thread, waits for a condition of the
scene graph a pulse at a time with a bound (never a sleep), finds nodes by
type, and writes a picture of the last scene to the test's undeclared outputs
(`job-gui.png`, `viewer.png`) for a person to look at; no test compares it.
They read the scene graph, never pixels.

The job GUI over a job of three tasks written to the test's temporary
directory: opened, the header and the DAG's counts name the tasks and a
task's SQL is in its details' editor; run with the Run button, every task
ends as the run says, the DAG counts each outcome and the details show the
rows; a task's rows previewed in a grid; a console query's rows, its chart,
and its rows persisted through the Persist dialog to a directory; opened
again over a second run, the task's record and both runs in its output
picker; vim keys fired at the console's editor, its text and mode line
following the engine. The viewer over a folder of two jobs, the second
reading the first's table: its list, a query across both, a table inspected,
its lineage drawn.

Each test prints how long each step waited (a `[scene]` line in its log,
each step well under a second); a step's bound is 60 s, a run's 120 s.
`Fx.start` holds Java's preferences in memory (`MemoryPreferences`), so
neither test reads or writes the user's (the editor's vim setting, the
viewer's last folder). Both run under `--config=leaks` too, where a scene
that left a file or an engine thread open fails. The pitfalls a headless
scene met are in [gotchas.md](gotchas.md).

What they leave to a person: how a window looks (fonts, colours, spacing),
mouse work on the canvases (a click on a DAG card, a drag in the lineage),
the native file choosers (Monocle has none), and the macOS menu bar. Look at
the pictures, or run the apps: `java -jar bazel-bin/transformer_deploy.jar
gui <job-dir>` and `java -jar bazel-bin/transformer_viewer_deploy.jar
<folder>` after `bazel build //:transformer_deploy.jar
//:transformer_viewer_deploy.jar` (never over `examples/`: Run writes beside
the job). To drive a deploy jar headless by hand, put Monocle's jar
(`@maven//:org_testfx_openjfx_monocle`) on its classpath and pass the flags
the smoke tests' targets give. Monocle's headless fonts draw italic text
upright, so check a style such as the viewer's preview tab by reading the
label's `getFont` (`System Italic`), not the picture. A `MouseEvent` made
without a source takes scene coordinates: pass it `node.localToScene(x, y)`,
or a chart's pointer reading lands off the chart. Save PNG… opens a native
file chooser, which Monocle has none of; save the same image with
`ChartCanvas.image(2.0)` and `ChartFile.writePng`.

### Fault points (`transformer.fault`)

Every place a run changes the disk calls `core.Faults.at(point)` first: a
partition's staged file after its first batch (`first-batch`), each rename
that commits a part (`commit`), each record written (`running-record`,
`final-record`, `failed-record`, `skipped-record`), each file deleted while a
directory is cleared (`clear-delete`), the validation samples
(`validation-sample`), `_perf.json` (`perf-record`) and `job.json`
(`job-record`). Unarmed, a call is one volatile read; the calls are per file,
never per row. Armed, the `n`th reach of the point acts once: `throw` (an
`IOException` naming the point), `enospc` (an `IOException` reading `No space
left on device`) or `halt` (`Runtime.halt`, exit status 113, so no `finally`
block runs; a killed process, not a power cut: what the run wrote stays in
the page cache, and nothing is synced, plans/testing/26 decision 1). A test arms it in its own JVM with `Faults.arm(Faults.Arming(point,
n, action))` and `Faults.disarm()`, and reads whether it acted with
`Faults.fired`; a child JVM is armed with
`-Dtransformer.fault=<point>:<n>:<action>` (or `TRANSFORMER_FAULT`), read once
when `Faults` loads, as `transformer.hash_zero` is. A halt only ever runs in a child: `job/data_job_test`
launches `java -cp <java.class.path> -Dtransformer.fault=... com.transformer.job.FaultJob
<in> <out>` and checks and reruns in its own JVM. A full disk is the `enospc`
action; a real one needs a mounted size-limited volume, which stays a manual
check.

One more point, `io`, is no place but a count (plans/testing/26, W2): every
operation of the file door (`core/IoDoor`: an open, a create, a listing, a
directory made, a rename, a delete) and, while it is armed, each read and
write on a channel the door opened, so `io:<n>:<action>` fails the `n`th
operation of the JVM, whatever it is. `throw` fails it as that operation
fails (an open finds no file, a create, a directory made or a write finds the
disk full, a listing, a rename or a delete is denied, a read meets an I/O
error), `enospc` as a full disk whatever the operation, `halt` halts there,
and `short` makes a read or a write the `n`th is come back with half what it
had room for, as a channel's may. `oom` throws an `OutOfMemoryError`, at
`io` or at a named point (plans/testing/26, W6). Armed with `n` past every operation it
counts: `Faults.reached` is how many there were, `Faults.ioKinds` how many of
each kind, and `Faults.ioHit` the operation it acted at. Unarmed, the door
passes it with one volatile read and hands back the JDK's own channels.

## Whole-suite configurations

Some settings are read once per JVM, so no test can vary them within its run:
the batch capacity every reader and operator emits, the sharding gates, the
pool's parallelism and whether every key hash is 0. DuckDB reruns its whole
test suite at a vector size of 2, with parallelism forced and with every hash
0 (`HASH_ZERO`); this repo reruns its whole suite under each of
these, with one `.bazelrc` config apiece that sets `JAVA_TOOL_OPTIONS` for
every test JVM (a target's own `jvm_flags` still win):

```bash
bazel test //... --config=batch1    # every batch 1 row
bazel test //... --config=batch2    # every batch 2 rows
bazel test //... --config=sharded   # every aggregate, join and distinct sharded, 4 shards
bazel test //... --config=serial    # a one-thread pool
bazel test //... --config=zone      # TZ America/St_Johns (UTC-3:30), locale tr-TR
bazel test //... --config=hashzero  # every key hash 0
bazel test //... --config=verify    # every batch every operator emits checked
bazel test //... --config=leaks     # what a test JVM leaves open fails its target
bazel test //... --config=chaos     # every handoff between threads perturbed, seed 1
bazel test //... --test_env=JAVA_TOOL_OPTIONS=-Dtransformer.chaos=2   # another seed
bazel test //... --config=metamorphic   # every size the engine holds drawn, seed 1
bazel test //... --test_env=JAVA_TOOL_OPTIONS=-Dtransformer.metamorphic=2   # another seed
bazel test //... --config=scramble  # every operator's input copied, its free slots scrambled
```

| config | setting | what it exercises |
|---|---|---|
| `batch1`, `batch2` | `transformer.batch_capacity=1` / `2` | every batch boundary inside an operator, where a full output batch is emitted and a new one begun, a probe batch ends mid-match, a window partition or a sort run crosses batches, on a test's few rows, where the default 8192 is never reached; the layout modes of the fuzzers and of `slt_test` vary only the batches a scan *reads* |
| `sharded` | `shard_min_size=1`, `broadcast_threshold=1`, `shard_count=4` | the exchange paths for every test's queries, not only the fuzzers' |
| `serial` | `transformer.scheduler.parallelism=1` | liveness when every nested submission shares one thread |
| `zone` | `user.timezone=America/St_Johns`, `user.language=tr`, `user.country=TR` | a negative half-hour offset and the dotless-i locale for every test, where `job/locale_independence_test` covers the locale for its own cases |
| `hashzero` | `transformer.hash_zero=true` | every key hash the engine computes is 0 (`KeyHash`): every GROUP BY, DISTINCT and join hash map meets only collisions, every exchange routes every row to one shard and every spill bucket is one bucket, so an operator that took two keys of one hash for one key answers wrong; `sql/exec/hash_zero_test` runs a set of such queries under it in every run |
| `verify` | `transformer.verify=true` | every batch every operator the planner builds emits, checked against the schema it declares (`BatchInvariants`, plans/testing/17): a vector per column of the declared type, a DECIMAL's precision and scale included, the rows within each vector, a DECIMAL value that fits its type (a smaller scale allowed), a STRING holding no half of a surrogate pair, and the batch's own names and types the operator's, so a value its type cannot hold fails at the operator that made it, naming the operator by its line of the plan, the column, the row and the value, rather than at a writer downstream; the plan walk that wraps each operator (`PhysicalPlanner`'s `Walk`, metrics' too) refuses an operator it has no branch for; and a parquet row group whose statistics cannot judge the filter pushed to it fails the read, naming the file and the row group, where the default reads it and counts it in the scan's `pruningFailures` (decision 3 of plans/testing/22) |
| `leaks` | `transformer.audit_leaks=true` | what each test JVM leaves open at its exit (`LeakAudit`, plans/testing/17): every file a CSV or parquet reader reads and a writer writes, spill runs included, and every operator spill directory registers when it opens, with the stack that opened it, and leaves when it closes; at exit the audit waits for the pool to go quiet, then reports each still open with its stack, each directory left in the JVM's spill directory, and each thread the engine started (`transformer-*`, not the pool's) still alive, and ends the JVM with status 117, so Bazel fails the target. The close protocol it holds the engine to (architecture §3h) releases what a query opened however its consumer stops: a LIMIT, a failure, a stop |
| `metamorphic` | `transformer.metamorphic=<seed>` | every size the engine holds (architecture §3k: a CSV parser's buffer and a scan's block, a sort's and a window's chunk, a parquet page's bytes and rows and a dictionary's bytes, a sliced parquet write's slice, the spill buckets, a query's default spill threshold) drawn from its legal range by the seed in place of its default (`Metamorphic`, plans/testing/21, W3): CockroachDB's metamorphic constants, where the per-case draws ([Sizes drawn small](#sizes-drawn-small)) reach only the properties that draw them. Every JVM given a seed draws the same sizes; each size drawn is printed to the test's log at its first use (`transformer.metamorphic=<seed>: <name> = <value> (default <default>)`), a fuzz property's failure lists them all with the seed in its repro line, and the ledger's line records the seed. Replay a red run with `--test_env=JAVA_TOOL_OPTIONS=-Dtransformer.metamorphic=<seed>` on its target. At night only, at the seed of the day (decision 2 (a)) |
| `scramble` | `transformer.scramble=true` | every operator the planner builds handed each batch of its input as a copy (`Scramble`, plans/testing/27, W1; DuckDB's `verify_vectors`): the same rows, and under every NULL bit and in three slots past the rows a value at its type's edge (`Int.MinValue`, `Int.MaxValue`, `0x5A5A5A5A`, -1 and their 64-bit forms; NaN, an infinity, `-1e308` and the smallest positive value; `true`; past the rows, a string, bytes or a decimal no column holds), so a capacity above the row count, and in every other batch, by the operator's place in the plan, the partition and the batch's place in it, NULL bits set past the rows too, so a column with no NULL row takes the paths for one with some. A NULL slot's value is unspecified and stale bits past the rows are allowed (decisions 2 (a) and 3 (a), architecture §2): an operator that reads a NULL slot's value into its answer, or a vector's arrays or NULL bits past its rows, answers otherwise, where the default layouts, whose NULL slots hold the zero `setNull` writes and whose vectors end at their rows, cannot tell. The walk that `verify` uses does it (`PhysicalPlanner`'s `Walk`, `ScrambledPlan`), the copy made after the check, so the two run together; `sql/exec/scramble_test` holds that every operator class reads scrambled batches. It doubles a query's allocation |
| `chaos` | `transformer.chaos=<seed>` | interleavings on purpose (`Chaos`, plans/testing/17): at each handoff between threads, a pool task about to run and a wait for one, a shared result's claim and publish (an exchange's shards, a broadcast join's build side), the job runner's event queue and task submissions, a partitioned writer's commit, a spill directory made and a task's output read back, the passing thread does nothing, yields or sleeps 0 to 2 ms, a third each, by a generator of its own seeded from the seed and the thread; an interleaving does not replay from its seed, so each thread keeps the last points it passed, which the DAG fuzzer's watchdog prints in its thread dump. On demand only, at several seeds |

Each configuration's last measured run, uncached on the quiet 8-core machine
through `tools/checks/checks run` (the ledger keeps every run; the whole suite
in parallel, so a target's time is what eight test JVMs at once gave it, four
since 2026-11-24, [Memory and disk](#memory-and-disk); see the time limits
under [The opt-in checks](#the-opt-in-checks)):

| configuration | at b01ff36 | seconds | the target nearest its timeout |
|---|---|---:|---|
| `default` | green | 274 | fuzz:mode_differential_fuzz_test 135/300s 45% |
| `batch1` | green | 323 | slt:slt_test 207/300s 69% |
| `batch2` | green | 284 | slt:slt_test 125/300s 42% |
| `sharded` | green | 300 | fuzz:mode_differential_fuzz_test 156/300s 52% |
| `serial` | green | 283 | slt:slt_test 174/300s 58% |
| `zone` | green | 279 | fuzz:metamorphic_fuzz_test 146/300s 49% |
| `hashzero` | green | 364 | fuzz:mode_differential_fuzz_test 121/300s 40% |
| `verify` | green | 277 | fuzz:frontend_fuzz_test 134/300s 45% |
| `leaks` | green | 279 | fuzz:mode_differential_fuzz_test 134/300s 45% |
| `chaos (seed 1)` | green | 315 | fuzz:metamorphic_fuzz_test 180/300s 60% |
| `examples` | green | 22 | polymarket 19/1800s 1% |

`metamorphic`, added after that table (plans/testing/21), first ran at seed 1
(113 of 114 targets green, chunks of 6 rows, a dictionary of 10,881 bytes; the
red was a test comparing at the drawn default) and at seed 20261113 (pages of
4 rows and a 1,659-byte dictionary: one red test of the same kind, and
`slt_test` at 282 of its 300 s, which the whole suite's draw now keeps from:
pages are drawn from 64 rows); after the fixes, at 8c1db29, seed 20261113,
green in 302 s, the target nearest its timeout
`fuzz:mode_differential_fuzz_test` at 134 of 300 s, 45%, and at 13f41bb, seed
2112, green in 310 s (`fuzz:metamorphic_fuzz_test` 132 of 300 s, 44%). At
de7aeab (plans/testing/24) seed 1 was green in 310 s, and seed 2424 drew a
sort's chunk of 3 rows, under which `sql/exec:sort_memory_test`'s sort of two
million rows held millions of chunks past its heap of 256 MB: it says with
`assumeTrue` that it needs chunks of 1,024 rows or more, as it needed batches
of that size, and the sort properties draw the chunk over smaller inputs.

Each config sets settings of README's [Settings](../README.md#settings)
table, which `core/Settings` reads, each also from its environment twin:
`--test_env=TRANSFORMER_HASH_ZERO=true` does what `--config=hashzero` does;
`metamorphic` and `scramble` set the internal ones below, which README's table leaves out
(`Settings.Internal`, decision 1 (a) of plans/testing/21; `core:settings_test`
holds README to none of them):

| internal setting | environment twin | default | what it sets |
|---|---|---|---|
| `transformer.metamorphic` | `TRANSFORMER_METAMORPHIC` | off | the seed every size of architecture §3k is drawn from (`Metamorphic`), a whole number |
| `transformer.scramble` | `TRANSFORMER_SCRAMBLE` | false | every operator's input handed to it as a scrambled copy (`Scramble`, `--config=scramble`) |

Each must be green. A test that genuinely depends on the default (one that
asserts batch counts at 8192 rows, a plan shape the default gates choose, two
threads at once, or that spills thousands of rows at a one-byte threshold,
which writes a run per batch) says so with `assumeTrue` and a reason, and is
skipped there, never left red. The runs of 2026-11-01 found no defect at
either batch capacity or under `serial`; under `sharded` the data viewer's
three-job fixture failed, which was the CSV inference defect, and under `zone`
the desktop GUI's SQL highlighter, which folded keywords in the default locale,
and two tests that did (all in
[gotchas.md](gotchas.md#defects-the-sql-logic-tests-found-2026-11-01-all-fixed)).
Under `hashzero` (plans/testing/05) no answer changed; the one test that
failed asserted that hashes spread random keys over shards, and says so now.
After that round every configuration ran green but for two tests asking what
only the default gives: `hash_zero_test`'s spill half writes a run a batch,
past `spill_max_runs` at a batch capacity of 1, and the DAG scheduler's guard
that two tasks overlap in time needs two threads; each now runs its part
where it holds. No configuration ran again until the 2026-11-09 survey, whose
`batch1` run failed seventeen targets on one defect: every window query
failed at a capacity of 1, since b0f1742 two days before
([gotchas.md](gotchas.md#defects-the-opt-in-checks-found-2026-11-10)), and
`sql/exec:window_exec_batch1_test` now runs the window tests at that capacity
in every run. Two tests skip `hashzero` since plans/testing/20, each with
`assumeTrue` and its reason, their time being the default hash's:
`jaffle_shop_test`, whose hash maps of up to 90,900 keys took 286 s of its 300
there, and `SortExecTest.aKeyThatReadsRandIsReadOnceARow`, whose DISTINCTs of
50,000 keys took 167 s of 300, about a second under every other configuration.
Since plans/testing/32 the example's runs are left out there in two more:
`cli:transcript_test` leaves out the transcript that copies the example (a run
of it passed a command's 120 s in a child JVM), and `docs:readme_blocks_test`
parses README's SQL over the example rather than running it (the target ran
out of its 300 s).
Each takes a few minutes, `batch1` the longest; `hashzero` about as long, its
hash maps a scan per lookup: `spill_stress_test` takes two minutes alone, its
DISTINCT of 200,000 distinct rows nearly all of it, and from three and a half
to past five beside the rest of the suite, so its timeout is long (it timed
out at five twice in plans/perf/13's runs).

The first `verify` run (plans/testing/17) found two defects, both fixed: a
`UNION ALL` passed its right side's batches through under the right side's
column names, so `CsvWriter`, which checks a batch's names against the
output's, refused `SELECT a AS x FROM t UNION ALL SELECT k FROM u`
("Batch schema Schema(k:int?) does not match writer schema Schema(x:int?)");
and `ABS(NULL)` was a `DOUBLE` vector under a column declared `NULL`. The tests
that read a physical plan's shape see through the wrappers the walk puts
around each operator (`PlanWrapper`, as `ExchangeExec.feeds` does), and
`gui/result_persister_test` fails a save with a fault rather than with half a
surrogate pair, which a view built in Scala now refuses (decision 2). A DATE
or TIMESTAMP past its type's range is not checked: the vectors store an `Int`
of days and a `Long` of microseconds, which are those ranges exactly
(plans/robustness/25), so no batch can hold one.

The first `leaks` run failed six targets (eight test JVMs, three of them
`slt_test` shards), which had left from 4 to 66 files open each: CSV and
parquet files a test or an oracle read in part, or whose read failed, and the
staged file of a CSV writer whose header the charset could not encode, a
defect, now fixed (gotchas.md). The close protocol releases what a failed or
stopped read leaves (a reader whose read fails closes its file, and a query
whose read fails closes every partition not yet read), and one test that read
the first batch of a partition and dropped it closes it now. The spill
directory is read once per JVM, so the fourteen test classes that set
`transformer.spill.dir` before each test moved nothing after the first; Bazel
sets `java.io.tmpdir` to the target's own `TEST_TMPDIR`, under which the
default spill directory lies, so they set nothing now, and each checks after
every test that no operator's spill directory is left.

`chaos` ran the whole suite green at seeds 1 to 5 (83 targets, 258 to 296
seconds a seed, against about 250 without it), and the sharded and starved
DAG-scheduler campaigns at their 2000-seed block under seed 11 (about two
minutes each). It found no race and no hang, and no test asserted a timing it
upset. A failure under it does not replay exactly from its seed, as the
threads that reach a point and their order are the run's: the DAG fuzzer's
thread dump names the last chaos points each thread passed.

## Sizes drawn small

Each size the engine holds is a value its code is given (architecture §3k,
plans/testing/21), and the properties that cover the code past a size draw it
small, each draw with a guard counting the cases at each value and the far
side reached, so a size that stops being crossed fails its guard:

| Property | Size drawn | Values | The guard counts |
|---|---|---|---|
| `read/csv/csv_byte_parser_test`'s four differentials | the parser's buffer; a cut's scan block | 1, 2, 3, 7, 64 bytes and the default (the long texts, of megabytes: buffers of 1, 64, 4,096 bytes and 1 MB, blocks of 64, 4,096 and 1 MB) | at each buffer, the reads that read a row again after a refill, moved the bytes they kept and grew the buffer; at each block, the cuts scanned in blocks at its cap |
| `fuzz/csv_fuzz_test`'s inference round trip | a range's bytes (`CsvOptions.partitionBytes`) | the default, 16 to 128, 129 to 1,024 (a range of a few bytes is the byte parser test's) | the cases that read a file in ranges |
| `fuzz/sort_parity_fuzz_test` | the rows a chunk of a sort's rows holds (`ExecutionOptions.chunkRows`) | 1, 2, 3, 64, 8,192 (`DataGen.ChunkRows`) | cases at each size; a run spanning chunks at each size to 64; a typed first key with no NULL spanning chunks, each type and direction (`runsSpanChunksForEveryTypedFirstKey`) |
| `fuzz/sort_key_order_test` | the same | every size, for every pool, type and direction | (every combination runs) |
| `fuzz/mode_differential_fuzz_test`'s window frames, `fuzz/metamorphic_fuzz_test`'s window cross-check | the rows a chunk of a window's rows holds | the same | cases at each size; cases with more rows than a chunk (`windowFramesSpanChunks`, `windowCrossCheckDrawsEveryKindOfWindow`) |
| `fuzz/mode_differential_fuzz_test`'s mode differential | the spill threshold (`ExecutionOptions.spillThresholdBytes`) of its two spilling modes | a byte; a batch and a half's worth, the first spilling mode then reading four-row batches; past the input (`DataGen.SpillThreshold`) | cases at each; a GROUP BY or DISTINCT on its side in the spill+metrics mode, from the operators' counters: every batch a run at a byte, a run but fewer than batches at a batch and a half (a run of two batches, or rows left in the heap when the runs are folded), no run past the input (`spillThresholdsReachEachSide`: 136, 38 and 85 over 1,200 seeds) |
| `fuzz/metamorphic_fuzz_test`'s meta mode differential and aggregate decomposition | the same | the same | cases at each (`metaCasesDrawEverySpillThreshold`) |
| `slt/slt_test`'s `spill` and `spill/3-partitions` modes | the same | a byte, 512 bytes, past any table, drawn from a query's text | the spilling queries at each threshold, a fifth at least a shard (`SltTest.everySpillThresholdRan`) |
| `sql/exec/hash_join_spill_test`, `sql/exec/window_exec_spill_test` | the buckets a grace join and a spilling window route to (`ExecutionOptions.spillBuckets`) | 1, 2, 3, 16, 64 | every count runs (a hand test, each count its own case) |
| `sql/exec/streaming_join_pool2_test` | the pool's threads (`transformer.scheduler.parallelism`, read once a JVM) | 2, beside the default target's twice the cores | a matrix case with more probe partitions than threads |
| `sql/exec/keyed_rows_test` | the groups a join's key table is first sized for | a row's worth, and 1 | (both run) |
| `read/parquet/parquet_roundtrip_test`'s comparison with parquet-mr's writer | a page's bytes and rows and a dictionary's bytes (`ParquetWriter.PageSizes`) | pages of 300 bytes; of 7 rows; of 100 rows beside a 512-byte dictionary; all three small at once | a column cut by bytes, one by rows, and a number's dictionary given up after use (each case's own assertion) |
| `fuzz/parquet_writer_fuzz_test` | the same, a row group's bytes (`parquet_row_group_size`) and a slice's row groups (`writeSliced`'s `sliceGroups`) | a page from 1 byte (1 to 64, 65 to 4,096, 1 MB) and from 1 row (1 to 3, 4 to 100, 20,000), a dictionary from 1 byte (1 to 64, 65 to 4,096, 1 MB), a row group from 1 byte (1 to 512, 513 to 65,536, 32 MB), a slice of 1 to 4 groups | pages cut by bytes and by rows, a number's and a string's dictionary given up after a page used it, a chunk with no dictionary, files of several row groups, a sliced write of more slices than threads and a slice boundary inside a run of one value (`writesReachEveryPageDictionaryAndStatisticShape`, `generatorReachesEveryPathCodecTypeAndSlice`) |

The counts are the measures of 2026-11-12. At the default sizes none of these
tests crosses what the guard counts: no test range passes the parser's 1 MB
buffer, so no read before refilled a row. Each draw was proved by a sabotage
past its size that the property now reaches and passed before:

- a compaction that drops the first byte it keeps fails all four of the byte
  parser's differentials, where the four at their old sizes pass;
- a later range that skips its first byte fails the inference round trip at
  seed 28, where 200 seeds at the old ranges pass;
- a run whose chunks name a row of the second chunk by the first's names
  fails the sort property at seed 0, and a run that drops the first row of
  every chunk past its first fails it at seed 0 and the window frames at seed
  3, where both pass at the old sizes (a window over several partitions spans
  chunks at any size, one a partition, so only a run's own second chunk is
  past the size);
- an aggregate that drops a partition's rows still in the heap when the
  partition spilled fails the mode differential at seed 50, where its 120
  seeds at a byte pass: at a byte nothing is left in the heap to drop;
- a number column whose dictionary passes its size dropping the value that
  passed it fails the comparison with parquet-mr's writer at small sizes,
  where the comparison at the default sizes passes;
- a wave that drops the cursors it did not advance fails the streaming join's
  matrix at a pool of two and passes it at the default pool; a grace join's
  bucket taken modulo 16 whatever its count fails the bucket test, where the
  join's other spill tests, all at 16, pass.

A range of a byte, drawn by the inference round trip at first, took the `csv`
campaign from 4.5 to 17.6 seconds a thousand seeds (a scan task a byte of each
file, three reads a case); at a row's worth or more it takes 5.4.

## The opt-in checks

`bazel test //...` leaves out the checks that cost the most: the eleven
whole-suite configurations (above), the `fuzz`-tagged campaigns
([below](#property-based-testing-fuzz)) and the examples' deploy jars.
`//tools/checks` runs them, one Bazel command at a time, and records every run
in `tools/checks/ledger.tsv` (plans/testing/20):

```bash
tools/checks/checks list                        # every check and what it runs
tools/checks/checks run batch1 verify           # the suite under each configuration named
tools/checks/checks run campaign:metamorphic    # a campaign at the seed of the day and its nightly count
tools/checks/checks run campaign:sort_parity --seed 910000 --seeds 20000
tools/checks/checks run examples                # jaffle-shop's deploy jar; polymarket's when its data is here
                                                # and the machine holds 24 GB
tools/checks/checks run coverage                # the suite under JaCoCo's agent (below, "Coverage")
tools/checks/checks run default --alone         # one test at a time: each target's time is its own
tools/checks/checks run all                     # what a night runs
tools/checks/checks nightly                     # default, every configuration, examples, shell, coverage,
                                                # every campaign
tools/checks/checks status [--since <ref>]      # each check's last green commit; src/main commits with no test
```

`tools/checks/checks` builds `//tools/checks:checks_deploy.jar`, copies it out
of `bazel-bin` (a check rebuilds the tree it runs in) and runs it from the
repo's root with the output base's JDK 21. Nothing else may build in the tree
while it runs, and the machine should be quiet: the 2026-11-09 survey's
timeouts were slow targets beside another project's build, not defects.

**A run** builds its targets, then tests them uncached
(`--nocache_test_results`), so a green line means the tests ran at that
commit and the tests' time is their own. Bazel's results are read from its
build event protocol (`//tools/mutation:build_events`, which the mutation
runner reads too), never from the console. Each run's consoles, build events
and `targets.tsv` (each target's status, seconds and timeout) go to a
directory of their own under `--logs`, by default `<tmp>/transformer-checks`,
kept 14 days: each command of the runner first deletes the run directories
begun earlier (`Runner.prune`; a night writes about 37 of them, a coverage
run's 10 MB), and nothing else there.
A configuration is `bazel test //... --config=<name>`, read from `.bazelrc`'s
`test:<name>` lines, so a new configuration is a check with no code; `chaos`
and `metamorphic` take `--seed` (`Catalog.Seeded`), recorded in the run's
ledger line, and a night runs each at the date's digits. `--ledger <file>` records in another file, to try the runner.

**A campaign** runs its `*_fuzz_campaign` target filtered to its class's
`fuzz*` methods, the properties (a coverage guard would read the campaign's
seed count too), at a base seed and a count: by default the seed of the day,
the date's digits and six zeros (`20261110000000` on 2026-11-10), so no two
days draw the same block, and the campaign's nightly count
(`Catalog.Campaigns`, below a million), set so the campaign takes about ten
minutes alone (the table below).

| campaign | the properties of | seconds a 1,000 seeds alone | a night's seeds |
|---|---|---:|---:|
| `expr_parity` | `ExprParityFuzzTest` | 0.5 | 900,000 |
| `sort_parity` | `SortParityFuzzTest` | 4.9 | 120,000 |
| `mode_differential` | `ModeDifferentialFuzzTest` | 44 (`fuzzKeyEquality` 23 of it) | 12,000 |
| `plan_roundtrip` | `PlanRoundTripFuzzTest` | 19 | 30,000 |
| `eet` | `EetFuzzTest` | 39 | 15,000 |
| `vector_forms` | `VectorFormsFuzzTest` (plans/testing/27; measured 2026-11-13 at seed 27000000, 1,000 seeds) | 38 | 15,000 |
| `forced_plan` | `ForcedPlanFuzzTest` | 15 | 40,000 |
| `join_truth` | `JoinTruthFuzzTest` | 1.6 | 360,000 |
| `metamorphic` | `MetamorphicFuzzTest` (32 since plans/testing/29's pivots, merges and window reference, measured 2026-11-14 at seed 29000000, 1,000 seeds, the heavy properties at a share of the count, `Props.seedShareOr`) | 32 | 20,000 |
| `sharded_mode` | `ShardedModeFuzzTest`, the sharding gates on (29 since plans/testing/29's key equality and counters, measured as `metamorphic`) | 29 | 20,000 |
| `frontend` | `FrontendFuzzTest` | 3.7 | 150,000 |
| `parquet` | `ParquetFuzzTest` | 39 | 15,000 |
| `parquet_pushdown` | `ParquetPushdownFuzzTest`, under `transformer.verify` | 28 | 20,000 |
| `parquet_mutation` | `ParquetMutationFuzzTest` | 0.29 | 900,000 |
| `parquet_writer` | `ParquetWriterFuzzTest` | 38 | 15,000 |
| `csv` | `CsvFuzzTest` | 4.5 (5.4 since plans/testing/21's ranges) | 120,000 |
| `dag_scheduler` | `DagSchedulerFuzzTest` | 24 | 24,000 |
| `sharded_dag_scheduler` | `DagSchedulerFuzzTest`, the sharding gates on | 24 | 24,000 |
| `starved_dag_scheduler` | `DagSchedulerFuzzTest`, two threads | 24 | 24,000 |
| `dag_crash` | `DagCrashFuzzTest`, a child JVM a case | 450 | 1,300 |
| `io_fault_loop` | `IoFaultLoopFuzzTest` (plans/testing/26): the thrown loop at the count, every operation of its job both ways at 2,472, and a child JVM halted at half the count, every operation at 1,239 (measured 2026-11-14) | 64 thrown, 650 a halt | 2,500 |
| `print_read_back` | `PrintReadBackFuzzTest` (plans/testing/32; measured 2026-11-15 at seed 32000000, 20,000 seeds, load 4) | 0.6 | 900,000 |

The seconds were measured on 2026-11-10 on the 8-core machine with nothing
else running, each from one block of a tenth of the night's count or so at
seed 20261109000000, all seventeen green (`fuzzKeyEquality` timed alone, at
300 seeds); a property's seconds a seed hardly change with the block's size,
since seeds are independent. The first night (2026-11-10, at 4bb3d89) took
3 h 14 min: the suite, its nine configurations and the examples 50 min, the
sixteen campaigns 2 h 24 min (425 to 607 s each), and two of them found a
defect each (gotchas.md, "Defects the opt-in checks found"). A property that fails has its seed added to the replay file
([below](#property-based-testing-fuzz)).

**`examples`** runs jaffle-shop's deploy jar, as CLAUDE.md's second step
does by hand (exit 0, every task Succeeded, as many as the job has tables),
and polymarket's when the data its inputs read is under
`~/Downloads/archive/` and the machine holds twice its `-Xmx12g`, 24 GB or
more (exit 0, which its launcher gives only on its expected pattern), each
with the runner's own JDK 21 and a wall limit (600 s and 1,800 s), its output
deleted afterwards. On the 16 GB machine, beside a virtual machine of 6 to
8 GB, polymarket's run reached 8.3 GB resident and macOS killed processes for
want of memory (2026-11-24), so there the check says `polymarket: skipped, its
-Xmx12g wants a machine of 24 GB or more, and this one has 16 GB` and runs
jaffle-shop alone ([Memory and disk](#memory-and-disk)); README's command
runs polymarket by hand, with nothing else running.

**`shell`** runs `tools/checks/shell_pty.py` (plans/testing/32, W4) over the
product's deploy jar: the `transformer query` shell on a pseudo-terminal of its
own (Python's `pty.fork`, so the child leads a session whose controlling
terminal it is and Ctrl-C reaches it, and only it, as SIGINT), what JLine needs
a real terminal for and `cli_test`'s `ShellTerminalTest`, over pipes, cannot
give it: the system terminal the shell opens on, Tab completing a table's name
and a dot command there, the default history file `~/.transformer_history`
(`-Duser.home` and `HOME` are a scratch directory, so the user's home is never
read or written), Ctrl-C as the kernel's signal while typing and during a
statement (a 625-million-pair nested loop), and a one-off query's table
fitted to a 40-column terminal. It needs `python3` on the PATH, takes about
5 s, and deletes its scratch directory.

**The ledger**, a line a run, is written only by the runner: `utc` (when the
run ended), `commit`, `tree` (`dirty` when the tree held a change other than
the ledger's, so what ran was not the commit), `check`, `seed` and `seeds` (a
campaign's base seed and count, or `chaos`'s seed), `jobs` (`1` under
`--alone`), `outcome` (`green`, or `red` and each target that was not,
`<label>=<status>`), `seconds` (the tests') and `slowest`, the target that
took the largest share of its timeout: its seconds over its timeout, and the
share; and `lines`, a coverage run's share of lines run in the engine and in
each package (`engine=96.9,cli=96.3,...`, [Coverage](#coverage)), `-` for
every other check. It is committed with the commits it records
(docs/conventions.md).

**`status`** prints each check's line: whether it is green at HEAD (since its
last green run on a clean tree nothing has changed but `plans/`, the ledger
and Markdown no test reads, every `*.md` but README.md and docs/gotchas.md,
which the root BUILD file exports as test data, as it does `site/`'s two
pages), its last
green commit, how many commits touching `src/main` have landed since, and its
last run. Then,
as a report and not a gate, the commits since `--since` (by default `main`)
that touch `src/main` and no file under `src/test`: CLAUDE.md asks a test of
every change, and 4b779af and 276a0e3 changed 305 lines of the sort and the
window with none (`status --since b0f1742` lists exactly those two).

**Time limits.** A target whose time passes half its timeout is split, never
given a longer one (plans/testing/20, decision 4, taken as recommended while
the user was away, 2026-11-10, not yet confirmed): a long timeout hides a hang
for fifteen minutes. The ledger's `slowest` column keeps the measure in view,
and `--alone` measures each target on its own. Alone, on the quiet 8-core
machine, no target comes near: at 392d062 the suite took 482 s one test at a
time in the default configuration, 487 s under `verify` and 532 s under
`serial`, its slowest target `mode_differential_fuzz_test` at 61 s of 300 (60 s
under `verify`) and under `serial` `slt_test`'s slowest shard at 65 s, 22%; at
9888829, 490, 500 and 543 s, every target at most 22% (the ledger's first six
lines). The 2026-11-09 survey's slow targets alone (145 s, 257 s) were measured
beside another project's build. The parallel suite is where targets near their
limit: eight test JVMs at once (four since 2026-11-24), each with a pool of
twice the cores, so a test whose queries use every core alone gets about one,
and takes three to five and a half times its time alone, by what runs beside
it. Uncached on the same
machine (each row one run but where two are given):

| shards (metamorphic, mode_differential, slt, eet, frontend) | first test to last | the slowest targets |
|---|---:|---|
| 1, 1, 4, 1, 1 (as at 93b537d) | 238 s, 241 s | metamorphic 165 s and 173 s, mode_differential 164 s and 144 s, slt 123 s and 138 s |
| 2, 2, 4, 1, 1 (9888829) | 246 s, 255 s | metamorphic and mode_differential 117 s; then slt 173 s, 58% |
| 2, 2, 8, 1, 1 | 271 s, 272 s | metamorphic 159 s and 142 s, mode_differential 133 s and 116 s, frontend 130 s, slt 116 s and 106 s |
| 3, 4, 8, 2, 2 | 283 s, 321 s | slt 120 s and 133 s, metamorphic 122 s and 104 s, frontend 120 s |
| 8, 6, 8, 2, 3 | 306 s | slt 123 s, metamorphic 73 s, frontend 72 s |

Each shard is a JVM that starts and warms the engine's JIT again (summed test
time 1,677 s unsharded, 2,348 s in the last row), and adds a heavy JVM beside
every other, so cutting finer lowers the worst target only slowly and costs
every run of the suite: no setting tried kept every target under 40% in every
run. The suite runs at `2, 2, 8, 1, 1`: the two classes past half their limit
in every run before, each two shards (Bazel's split of a class's methods
between JVMs, which leaves every seed block, and so every guard's bound, as it
was; their coverage guards do run queries, where the survey read that they ran
none), and `slt_test` eight, whose slowest shard reached 173 s at four; since
then `10, 4, 12, 1, 1`, each target's BUILD comment says why. Fewer test JVMs
at once is the other lever, and the stronger: at `2, 2, 8, 1, 1` with
`--local_test_jobs=4` the suite took 268 s from first test to last, as at
eight, its summed test time halved (1,081 s), and every target stayed under 30%
of its limit (`mode_differential_fuzz_test` 87 s, `metamorphic_fuzz_test` 73 s,
`slt_test` 66 s). It was left out then, for the user (plans/testing/20,
Outcome); `.bazelrc` sets it since 2026-11-24, when eight at once ran the
machine out of memory ([Memory and disk](#memory-and-disk)).

**The schedule** is this machine's (plans/testing/20, decision 1, taken as
recommended while the user was away, 2026-11-10, not yet confirmed): the
campaigns and `batch1` want the eight cores, and polymarket its data.
`tools/checks/nightly.plist` is a launchd agent that runs
`tools/checks/checks nightly` at 01:30 under `caffeinate -i`; nothing in the
repo installs it. To install it for the user who owns the checkout:

```bash
sed -e "s|@REPO@|$PWD|g" -e "s|@HOME@|$HOME|g" tools/checks/nightly.plist \
  > ~/Library/LaunchAgents/com.transformer.checks.nightly.plist
launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/com.transformer.checks.nightly.plist
# Its output: ~/Library/Logs/transformer-checks.log. To remove it:
launchctl bootout gui/$(id -u)/com.transformer.checks.nightly
rm ~/Library/LaunchAgents/com.transformer.checks.nightly.plist
```

On Linux, a crontab line does the same:
`30 1 * * * cd <repo> && tools/checks/checks nightly >> $HOME/transformer-checks.log 2>&1`.
A night holds the tree's Bazel server for its whole run, so a session working
in the tree then waits for it; `nightly` refuses to start beside another
(`<logs>/nightly.lock`). Its rows stay uncommitted in the ledger until a commit
takes them, with the round they record.

### The estimate report

`bazel run //tools/checks:estimates -- [seeds]` prints each plan node's
cardinality estimate (`LogicalPlanCardinality.estimate`) beside the rows it
produced, run alone, for every query of the TPC-H script and of
`MetaQueryGen`'s queries over `seeds` seeds (300 by default): how far apart
they are by kind of node (the median factor, the share within two and ten
times) and the nodes furthest apart (plans/testing/29, W7). The estimate
decides the shard and broadcast gates, the join order and the nested-loop
guard's refusals, and `LogicalPlanCardinalityTest` holds constants and CERT
monotonicity, but nothing compared it with the rows that came. A report,
not a gate: no check of the runner, and nothing fails on a ratio.
Measured on 2026-11-14 at 318f23a over 300 seeds (311 queries, 2505 plan nodes, all with an estimate; 7 s): scans are exact; a projection's median factor 1.0, an aggregate's and a filter's 1.5, a join's, a sort's and a window's 2.0; within two times 100% of scans, 86% of aggregates, 71% of filters and 57% of joins, within ten times 92% of joins and every DISTINCT. The furthest apart are TPC-H's joins: at line 285 an estimate of 6,005 rows for 1 (3,003 times), at line 112 6,005 for 5 and for 28, at line 212 1,500 for 22, at line 75 1,801 for 47; then a `MetaQueryGen` join (seed 81) estimated at 22 that gives 2,222, an aggregate at TPC-H line 326 estimated at 1 that gives 150, and filters estimated at none that give 69 (line 380) and 26.

## SQL logic tests

`src/test/scala/com/transformer/slt/` runs **sqllogictest** scripts, SQLite's
test format as DuckDB extends it, from `src/test/slt/`. A script is a list of
records separated by blank lines:

```
statement ok
CREATE TABLE t (a INT, d DECIMAL(9,2))

statement ok
INSERT INTO t VALUES (1, 19.99), (2, NULL)

query INT,DECIMAL(13,4) rowsort
SELECT a, d * 1.10 FROM t
----
1	21.9890
2	NULL

statement error
SELECT a, COUNT(*) FROM t
----
must appear in GROUP BY
```

`statement ok` and `statement error` run a statement that must succeed or fail
(an error record may give text its message must contain). `query` runs a query
and compares its printed result: the header names each column, as one of
SQLite's letters (`I` an integer, `R` a real printed `%.3f`, `T` text) or as an
exact type the column must have (`INT`, `BIGINT`, `DECIMAL(p,s)`, `STRING`,
...), which prints the value exactly; `rowsort` and `valuesort` sort the rows
or the values before comparing, and `nosort` compares them as returned, so a
`nosort` query needs an ORDER BY that fixes the order. A result is one row per
line with tabs between its values, SQLite's one value per line, or `N values
hashing to <md5>`. `skipif` / `onlyif <engine>` before a record says which
engines run it; this one is `transformer`, and a condition on it names a rule
of the ledger (below). The engine has no DDL, so the runner
carries out `CREATE TABLE`, `INSERT`, `UPDATE`, `DELETE`, `CREATE VIEW` and
`DROP` itself and holds the tables as rows (`Database`), and every query reads
them through a catalog built for its mode. `COPY t FROM 'file'` fills a table
from a file beside the script in Postgres's text format (a row a line, tabs
between its values, `\N` for NULL), as Postgres's suite loads its data files.

**Every query runs under every verification mode** (`Modes.Verification`),
DuckDB's query verification and Spark's configuration dimensions in one list,
and each run must print what the baseline printed: one-row batches; four
partitions; seven partitions with empty ones leading, between and trailing;
spill, alone and over three partitions, with no limit on an operator's runs,
at a threshold each query draws from its text (`Modes.spillThreshold`: a byte,
each batch a run; 512 bytes, a few of a script's batches; or past any table,
nothing spilled; plans/testing/21), and each threshold must run a fifth of a
shard's spilling queries (`SltTest.everySpillThresholdRan`); metrics; each
table written as three parquet files and read back through the reader's column
pruning and pushdown; each table's columns reversed with a column of NULLs
before each, DuckDB's `verification_projection`, so a column read by its
position rather than its name reads the wrong one (a query that selects `*`
skips this one); the logical optimizer off, or with only filter pushdown, or
only column pruning (and, in `slt_passes_test`, a target of its own, with
`JoinOrder` alone and with each of the three passes left out in turn,
`Modes.Passes`, plans/testing/29, W7: with filter pushdown always first,
`JoinOrder`'s remap of a filter above the run it reorders met only a
predicate above an outer join, and `join/order.test` reaches it); and the query as SQL the engine wrote, DuckDB's re-parse
verification: `reprinted` prints the query's plan (`PlanSql`), which must bind
back to the same plan (`PlanRoundTrip.check`), and runs the printed text in its
place, and `optimized-reprinted` prints the plan the optimizer made of it and
runs that with the optimizer off, so each pass's rewrite is read afresh by the
binder. `rewritten` holds the query to EET's relation (`oracle/Eet`, plans/testing/16):
up to three subexpressions of its bound plan, drawn under a seed its text
fixes, each in a form that cannot change its value (`CASE WHEN FALSE THEN r
ELSE e END` with `r` NULL, a column or a value that fails on every row it
reads, `IF(TRUE, e, r)`, `CASE WHEN q THEN e ELSE e END`, `COALESCE(e, e)`,
`CASE WHEN e IS NULL THEN NULL ELSE e END`, a condition ANDed with a
tautology, ORed with FALSE, under two NOTs or as the CASE of itself, an IN
list with an item twice), printed and run in its place; a rewrite may change
the order of rows an ORDER BY leaves tied, so it compares the rows as a
multiset and leaves their order to the baseline. A query reading RAND() or the
clock runs as written, and so does one whose parentheses nest five deep, where
JSqlParser backtracks over a rewrite's CASE, IF or NOT for seconds (SQLite's
`index/` scripts' 204 such queries cost the mode a hundred seconds), and one
whose rewritten text JSqlParser does not read or nests past the parser's
limit; one whose rewritten condition the nested-loop guard refuses is
rewritten again with every WHERE and ON condition kept. Over the corpus it
rewrites 6,278 queries, 1,793 of them with a branch planted that would fail
on every row it reads, and runs 1,820 with nothing to rewrite (no
expression reading a column) as written. A query that must fail must fail in every mode, with the baseline's
exception and the record's text. So a script written once checks each answer in
fifteen executions, and the
[whole-suite configurations](#whole-suite-configurations) run them again at a
batch capacity of 1 and under sharding. `slt_test` runs each script as one
JUnit case; set `SLT_FILTER` to a substring of a script's path to run only
those, and `SLT_TRACE` to see where each error came from.

**PostgreSQL's regression tests** (`src/test/slt/postgres/`, as Spark ported
33 of them) are ported with Postgres's own answers, from its
`src/test/regress/expected/*.out` at the commit each header names, under the
PostgreSQL License (`postgres/COPYRIGHT`): `window.test` (97 of window.sql's
400 statements, over tenk1's 10,000 rows, loaded by `COPY` from Postgres's
`postgres/data/tenk.data`), `numeric.test` (497 of numeric.sql's 1,058, the part a
DECIMAL of 38 digits can run), `float8.test` (127 of float8.sql's 184, the
DOUBLE at its edges: the text a CAST reads, the infinities and NaN in
arithmetic, `POWER`'s special cases, rounding, the hyperbolic functions and
casts at the ends of the integer types), and for NULL and three-valued logic
`case.test` and `boolean.test`; and from
[plans/testing/11](../plans/testing/11-postgres-ports-round-two.md),
`select_having.test` (all 23 of select_having.sql's statements: HAVING with
and without GROUP BY, which makes the table one group), `select_implicit.test`
(all 44 of select_implicit.sql's: GROUP BY and ORDER BY on what the SELECT
list does not name, by reference number, and a self-join's ambiguous names),
`int4.test` (76 of int4.sql's 94: INT at its limits, overflow an error in both
engines, INT_MIN divided by -1, casts from DOUBLE and DECIMAL, and the text
Postgres reads as an integer, its `0x`, `0o` and `0b` prefixes and `_` between
digits skipped as `int-text`), `int8.test` (123 of int8.sql's 174: the same for
BIGINT and BIGINT beside INT, INT64_MIN negated, made absolute and divided by
-1, casts to INT, FLOAT and DOUBLE), `numerology.test` (34 of
numerology.sql's 89: conversions and grouping across INT and DOUBLE, and of its
numeric literals the hexadecimal ones, which the engine refuses; the other 51,
which the engine reads otherwise and no decision covers, are held out as
findings), `expressions.test` (15 of expressions.sql's 81: NULL in `IN` and
`NOT IN` lists of ten values, a one-row table standing in for its PL/pgSQL
identity function), `select.test` (48 of select.sql's 87, over onek, loaded by
`COPY` from Postgres's `postgres/data/onek.data`: ORDER BY in each direction,
VALUES joined in and as a query, and where a NULL sorts, nine records skipped
as `nulls-sort-low`), `float4.test` (63 of float4.sql's 100: the FLOAT at its
edges, as `float8.test` holds the DOUBLE), `strings.test` (68 of strings.sql's
507: its SUBSTRING, LIKE and ILIKE sections, an ESCAPE that is itself `%` or
`_` included, and since plans/testing/34 three concatenations of untyped,
text and varchar literals and `length()`) and `date.test` (126 of date.sql's 271: ISO dates compared, and
the text Postgres reads as a date under each DateStyle, 84 records skipped as
`date-text-iso`); and from [plans/testing/34](../plans/testing/34-more-outside-corpora.md),
`limit.test` (10 of limit.sql's 85: LIMIT and OFFSET over onek, each past the
rows a WHERE keeps, in each order, and FETCH FIRST n ROWS ONLY; its cursors,
`WITH TIES` and sequences left out) and `select_distinct.test` (9 of
select_distinct.sql's 101: DISTINCT over onek and tenk1 on one key and three,
a key written twice, constants beside a key, a WHERE that keeps one value or
none; `IS DISTINCT FROM`, which the engine refuses, and the planner's
settings left out) and `aggregates.test` (32 of aggregates.sql's 556: the
aggregates the engine has over onek, tenk1 and aggtest, `aggtest` loaded by
`COPY` from Postgres's `postgres/data/agg.data`, the statistics compared as
`T` since the file prints a float8 to 15 digits, and an aggregate inside
another, which both refuse; `FILTER`, `WITHIN GROUP`, an aggregate's `ORDER
BY`, the aggregates the engine has not and the planner's tests left out, and
`sum` of a float4 held, finding P1) and `union.test` (20 of union.sql's 198:
UNION and UNION ALL of constants, of an integer beside a number with a point,
of three queries and nested in parentheses, under ORDER BY, and over
FLOAT8_TBL and INT4_TBL with a WHERE in each arm; INTERSECT and EXCEPT, which
the engine refuses, a subquery in FROM, CHAR_TBL's char(n) and the planner's
tests left out). A statement is as Postgres wrote it but where a
rewrite cannot change what it means, which its record says (`x::type` as a
CAST, a named WINDOW inlined, a subquery in FROM as a WITH, a VALUES list as a
table, the operators `|/`, `||/`, `@` and `^` as `SQRT`, `CBRT`, `ABS` and
`POWER`); a value whose type differs by design is written as the engine's
type prints it. A DOUBLE Postgres prints in full is compared exactly, as Java
prints it; one it prints to 15 significant digits (float8.sql sets
`extra_float_digits` to 0 around its functions) as SQLite's `T`, which prints
a DOUBLE to the same 15; and a DOUBLE statistic, or a function Postgres
computes over numerics or takes from C's math library, whose last digits Java
need not share, to three places, as SQLite's `R`. A record the engine answers
otherwise by a documented decision is `skipif transformer <id>`, with a comment
saying the particular case, and is followed by its twin (58 of them, below).
What each header leaves out it
counts by kind. The port found four answers no decision covered (`COUNT()`, a
ROWS offset past INT, a logarithm or square root outside its domain,
one-argument `LOG`), held out of the scripts until each was decided
([plans/testing/05](../plans/testing/05-plans-as-sql.md)); their records are
in the scripts now. float8.sql's port found a fifth, a DOUBLE result too small
to hold, which Postgres refuses (`value out of range: underflow`): it stays 0,
the counterpart of an infinity past the range, and its two records are
skipped as `double-range`.

**Every answer of a Postgres port is checked against Postgres's output**, not
copied by hand and trusted: `postgres/sql/` and `postgres/expected/` hold each
ported file's source and the output psql printed for it in Postgres's own run
(`<name>.sql`, `<name>.out`, as Postgres has them at the header's commit), and
`PgExpected` derives every expected block of the port again from the output.
It cuts the `.sql` file into statements as psql does (quotes, dollar quotes,
comments, parentheses, meta-commands, `COPY ... FROM stdin` rows), finds each
statement's echo in the `.out` file and reads what follows it (an aligned
table, a cell over several lines, `ERROR:` with its `LINE` and `DETAIL`,
`\pset null`), places each record at the statement its comment names
(`# int4.sql:42`; a record with no comment follows its predecessor's, and one
under a comment that cites no line, a table the port makes for a VALUES list,
is the port's own),
prints each of Postgres's values as the record's column prints it (a float8
through Java's `Double.toString`, a numeric at the column's scale, `t` as
`true`, a `MM-DD-YYYY` date in ISO, `R` to three places of the decimal text,
`T` as text or as SQLite prints a double), sorts the rows as the record's mode
says, and reports every block that says otherwise, every `statement error`
whose statement Postgres ran and every query Postgres refused. A twin is the
engine's answer and is passed over; a skipped record keeps Postgres's and is
checked. `slt_test` runs the check over every port, so a block edited by hand
fails its script: `postgres/case.test:90 (case.sql:42): row 1, column 2: the
record has [4] where Postgres printed [3]`. All seventeen ports check whole:
of their 930 records with Postgres's answers every one is placed and none
differs (the five first 371, boolean 64, case 22, float8 119, numeric 76 and
window 90; plans/testing/11's ten 540; plans/testing/34's two 19). With
`--fill` the same binary writes Postgres's values into a new port's blocks,
and with `--list` it prints each statement of the source as psql cuts it,
marked where a record holds it, which is what a header counts:

```bash
bazel run //src/test/scala/com/transformer/slt:pg_expected -- src/test/slt/postgres/<name>.test
bazel run //src/test/scala/com/transformer/slt:pg_expected -- --fill src/test/slt/postgres/<name>.test
bazel run //src/test/scala/com/transformer/slt:pg_expected -- --list src/test/slt/postgres/<name>.test
```

**Spark's SQL query tests** (`src/test/slt/spark/`) are ported with Spark's
own answers under ANSI mode, from the golden files of `SQLQueryTestSuite`
(`sql/core/src/test/resources/sql-tests/results/*.sql.out`) at the commit each
header names, under the Apache License 2.0 (`spark/LICENSE`, `spark/NOTICE`).
A converter writes them, `SparkImport` (`slt:spark_import`; see
[extending.md](extending.md), "Importing a Spark test file"), so a script is
changed by changing it and regenerating. Its rewrites cannot change what a
record means: a temporary view of literals is a one-row table, `USING parquet`
is dropped, a timestamp's text cast to DATE is the DATE literal of its date,
and a decimal literal is the `CAST` of its text to the `DECIMAL(p,s)` Spark
types it as. A column is the engine's type of the name Spark's schema gives it,
a result is rowsort unless its query ends in ORDER BY (Spark sorts every
result its plan does not), and an ANSI error is a `statement error` with
Spark's error class in its comment and the engine's words for the same reason
after `----`. `decimal_arithmetic.test` holds 26 of
decimalArithmeticOperations.sql's 55 statements: division and remainder by
zero (NULL here, `div-zero-null`), two `DECIMAL(38,18)` columns under `+ - *
/` and beside an integer constant, constant expressions whose result types
give way on their scale past 38 digits, overflows that are errors in both
engines, and a `UNION ALL` of decimal casts; `2.35E10 * 1.0` is a `DECIMAL`
here (`double-literal`). The half under
`spark.sql.decimalOperations.allowPrecisionLoss=false` (26 statements) is left
out, since the engine gives way on the scale as Spark does by default, and so
are `pmod` and `div`. The twelve scripts under `spark/type_coercion/` hold the
files of `typeCoercion/native` with a record the engine can run, each a matrix
of the types' pairs over one construct: `binary_comparison` (121 of its 265
statements), `boolean_equality` (37 of 97), `case_when` (82 of 145),
`decimal_precision` (673 of 1,145, every operator of a value of each type
beside a `DECIMAL` at four precisions), `division` (82 of 145), `if` (82 of
145), `implicit_casts` (27 of 47), `in` (156 of 289), `promote_strings` (198 of
316), `string_cast` (8 of 32), `union` (82 of 145) and `window_frame` (16 of
25); `arrayJoin`, `concat`, `dateTimeOperations`, `elt`, `mapconcat` and
`mapZipWith` have none. Of the
1,590 statements the thirteen Spark scripts hold, 619 queries answer as Spark
does, type and value; 492 are errors both engines raise for one reason (the
types do not meet, text is no value of its type, a value is past its type); 28
build tables; and 464 are skipped by 14 rules of the ledger (below), each
followed by its twin but under a refusal.
1,317 statements are left out by what they need: `BINARY` and `X''` literals
(306), `TINYINT` (306), `SMALLINT` (296), a function Spark has and the engine
does not (183), the operator `<=>` (117), `INTERVAL` (37), a view over arrays,
maps or Spark's `VALUES` (33), the `allowPrecisionLoss=false` half (26), and a
few `TIME`s, Spark's `SET`s and literal suffixes. 45 more are held out
([plans/testing/10](../plans/testing/10-spark-typing-ports.md), Outcome): 42
both engines refuse, for different reasons, which is no agreement, and 3 whose
outcome changes under the `zone` configuration, since a lowercase `like` does
not parse under a Turkish default locale. The converter runs every record in
the `zone` configuration's locale and time zone as well as in the default, so
a script it writes passes under both.

[plans/testing/34](../plans/testing/34-more-outside-corpora.md) (W1) ported
sixteen more of the files at the same commit, the ones the 2026-11-09 survey
found fit best, eleven of them with a record the engine runs:
`string_functions`, `cast`, `math`, `date`, `predicate_functions`,
`operators`, `group_by`, `cte`, `null_handling`, `group_by_ordinal` and
`order_by_nulls_ordering` (`having`, `window`, `like_all`, `like_any` and
`limit` keep none). For them the converter learned a temporary view of a
`VALUES` list, made a table of the types Spark gives its columns (each the
wider of its values' types: an integer an INT, past it a BIGINT, a number with
a point the DECIMAL of its digits, with an exponent a DOUBLE) holding its
rows; a record the engine refuses for what it lacks (a function its catalog
has not, syntax the parser does not read, a type in a CAST, a construct it
refuses by name, Spark's double-quoted text) is left out by that need rather
than held; a record the engine answers as Spark does is run under every
verification mode before it is written, and held where a mode answers
otherwise; RAND's numbers are left out as each engine's own, and the order
Spark gives the rows an ORDER BY leaves tied too; and seven more rules
(`int-text`, `double-text`, `date-text-iso`, `division-keeps-type` for an
integer quotient, `div-zero-null` beside other values, and
`rounding-keeps-type`, a rule new to the ledger for the user's decision of
2026-10-31 that the rounding functions keep their operand's type). Of the
sixteen files' 1,383 statements 282 are in the scripts: 251 answered as Spark
answers them or errors both raise, or tables they read, and 31 skipped by a
rule (`refused-text-comparison` 11, `rounding-keeps-type` 5, `bool-text` 3,
`double-text` 3, `division-keeps-type` 3, `int-text` 2, `div-zero-null` 2,
`date-text-iso` 1, `refused-implicit-number` 1), each skip whose rule is no
refusal followed by its twin. 1,088 are left out by what they need, most a
function the engine has not (385), Spark's types and literals (`TIME`,
`INTERVAL`, `BINARY`, the `L`, `Y` and `S` suffixes, `TINYINT`, `SMALLINT`),
and a construct it refuses (70). 13 are held for the user
([gotchas](gotchas.md#what-sparks-golden-files-held-out-2026-11-15-held-for-the-user)).
The eleven scripts are 59 KB and run in `slt_test` as the others do.

It then converted Spark's `postgreSQL/` (its ports of 33 of PostgreSQL's
regression files, under the PostgreSQL License too) into `spark/postgresql/`,
21 scripts of 173 KB with a record the engine runs, in a target of their own,
`slt_spark_postgresql_test`. Before a file's records, a script makes the
tables Spark's suite makes before the file runs and the file reads (onek and
tenk1 loaded with `COPY` from `postgres/data/`, which holds Spark's
`test-data/postgresql/` files byte for byte, and aggtest's four rows). A
statement the runner cannot carry out (`TRUNCATE`, `ALTER TABLE`, an `INSERT`
of a value its `DECIMAL` column holds only rounded, or of a function the
engine has not) is left out, and with it every statement and query after it
that reads its table; a record the engine answers with an integral quotient
is skipped as `division-keeps-type` where the query with each `/` dividing
`DOUBLE`s (`a * 1.0 / b`) answers as Spark does; a statistic over `FLOAT`s
whose last digits follow the layout is left out; and an error both engines
raise for one reason counts the nested aggregate, the ambiguous name, a window
function where none may be and a `RANGE` frame's offset with no `ORDER BY`. Of
the 33 files' 2,344 statements 786 are in the scripts: 260 queries answered
as Spark answers them, 23 errors both raise, 19 skipped by five rules
(`division-keeps-type` 10, `date-text-iso` 4, `refused-implicit-text` 3,
`refused-text-branch` and `window-constant-key` 1 each) and the statements that
make their tables. 1,536 are left out by what they need: a table a statement
left out makes (722), a function the engine has not (299, and 191 of Spark's
own, `double()`, `range()`, `bigint()`, ...), a construct it refuses (157), a
statement the runner does not carry out (52), and `INTERVAL`, `TINYINT` and
the rest. 22 are held for the user
([gotchas](gotchas.md#what-sparks-golden-files-held-out-2026-11-15-held-for-the-user),
S8 to S13).

**Golden plans** (Spark's PlanStabilitySuite, DuckDB's `EXPLAIN` records) are
scripts under `src/test/slt/plan/` whose records are `EXPLAIN <query>`, the
plan the optimizer makes as a tree and as SQL: a comma join's equality
becoming its key, filters pushed into each side of an inner join and kept above
an outer join's padded side, nothing crossing an aggregate, a CTE read once
inlined and one read twice materialized, and the order inner joins run in. An `EXPLAIN` runs in the baseline
alone (each verification mode makes another plan, and the reprinting modes
have no plan of an EXPLAIN to print), and its sections are logical, which no
JVM-wide setting changes, so they hold under every whole-suite configuration.

Scripts under `src/test/slt/sqlite/` are slices of **SQLite's sqllogictest
corpus** (from `https://www.sqlite.org/sqllogictest`, mirrored at
`https://github.com/gregrahn/sqllogictest`), whose expected results SQLite,
Postgres, MySQL, SQL Server and Oracle agreed on. They are read in SQLite's
dialect: `INTEGER` is a BIGINT, `REAL` and `FLOAT` a DOUBLE, and each run of
signs, such as `- - 3`, is written as the sign it amounts to, since the parser
cannot read two in a row and the corpus writes them in most queries. A record
the engine answers otherwise by design carries `skipif transformer <id>`: in
the slices each is a refusal (below), and the rest of the corpus also meets
`int-is-int`, an integer overflowing INT where SQLite has 64-bit integers, and
`branch-double`, a `CASE` or `COALESCE` with a DOUBLE branch making the rest
DOUBLE where SQLite keeps each value's own type. Every other script is this
repo's own, one per area of SQL semantics, its expected results checked by
hand, against SQLite where the two agree and against the semantics
`plans/robustness/` decided where they do not.

**CockroachDB's and sqllogictest-rs's scripts** are read as their own
runners read them, in the dialect of their directory (`Dialect.forPath`):
`cockroach/` in CockroachDB's format (`Script.Format.Cockroach`), `datafusion/`
and `tpch/` in sqllogictest-rs's, as DataFusion and RisingWave write it. An
expected error is a regular expression on the record's own line (`statement
error <regex>`, `query error <regex>`, CockroachDB's `pgcode <code>` read and
set aside), read with RE2's syntax as both runners read it, and it passes when
it finds a match in the engine's message or when the engine refuses for the
same reason in its own words: `Runner.SameReasons` pairs each such reason's
words in the other engine's message with the engine's (a column outside
`GROUP BY`, an unknown or ambiguous name, an integer or a decimal past its
type, text that is no value of its type, text that does not parse, and the
rest it lists), and a refusal for any other reason fails. A result is a row a
line, its values separated by spaces, each printed as that engine prints a
value of its type (`Values.upstream`: CockroachDB's `·` for the empty string,
Go's float text and `2006-01-02 15:04:05 +0000 +0000` for a DATE or
TIMESTAMP; DataFusion's `(empty)`, floats rounded to 12 places,
`2006-01-02T15:04:05`), and compared as its runner compares: CockroachDB's
word by word, `colnames` putting the column names first and `partialsort(c)`
sorting rows only within runs that agree on column `c`; sqllogictest-rs's line
by line. A result no `ORDER BY` orders compares as a multiset, since its rows
come in the order the plan leaves them in, and so does each verification
mode's with the baseline's, the record's order checked in the baseline alone:
rows an `ORDER BY` leaves tied come in the order the layout gives them, and a
vendored file cannot add the key that would break the tie. A number in a CockroachDB `F` or `R` column or a DataFusion `R` column
is compared at the precision the expected value is written to: a FLOAT or
DOUBLE to 15 significant digits (CockroachDB's own rule for its floats), or as
DataFusion prints a float; an exact number equal, or rounded half up to the
places the expected value shows where it has more. Each letter also checks its
column's type (`I` an integer, `R` and `F` a number, `B` a boolean, `D` a
date, `P` a timestamp) unless every value is NULL, and a float in a result
the verification modes compare is printed to the same 15 digits, since a
statistic's last digits follow the order its partial results merge in. Lines
the runner does not know fail the parse, naming them; `subtest`, `# LogicTest:`,
`# configMatrix:`, `statement count` and `statement notice` are read and set
aside, a condition on one of CockroachDB's configurations leaves the record
out (`onlyif config x`) or in (`skipif config x`), and `include <file>` reads a
DataFusion `.slt.part` beside the script.

Their tables are made as that engine makes them: a statement record may hold
several statements separated by `;`; `INDEX`, `FAMILY` and `STORING` clauses
are skipped; an `INSERT` with fewer values than columns gives the rest their
literal `DEFAULT` or NULL; a column of a type the engine has not (`INTERVAL`,
`TIMESTAMPTZ`, `TIME`, `BYTES`, `UUID`, `JSONB`, an array) is left out of its
table, and a record that reads it skipped under its `no-<type>` rule
([plans/testing/12](../plans/testing/12-cockroachdb-and-datafusion-corpora.md),
decision 2); an unconstrained `DECIMAL` is the type the script's header names
(`# transformer: an unconstrained DECIMAL is DECIMAL(38,10)`); CockroachDB's
`INT` is a BIGINT and its `FLOAT` a DOUBLE, in a column and in a cast
(`::INT` reads as `::BIGINT`); DataFusion's `CREATE TABLE ... AS VALUES`
types a whole number a BIGINT and a number with a point a DOUBLE, and `CREATE
EXTERNAL TABLE ... STORED AS CSV` reads a file of `data/` beside the script
with the engine's CSV reader; settings that change no answer (how CockroachDB
plans, the time zone, which no table it keeps reads; DataFusion's execution
and optimizer settings) are set aside. A view reads its tables as they are
when a query reads it, so rows inserted after it was made are in it. A
statement the runner cannot carry out fails there, rather than ending the
script as in SQLite's corpus. A record such a script leaves to its own engine
is `onlyif cockroachdb` (or `datafusion`, `risingwave`), with a comment saying
what it needs (`# needs EXTRACT`) or which finding it is held for (`# held:
finding C1, ...`): it runs once, in the baseline, where it is a query the
parser can read whose rows are fixed (not a `LIMIT` with no `ORDER BY`), and
must still not pass, or it fails its script as stale, as a skip does; a
statement that would change a table is held unrun. The corpus
binary reads them with `--dialect cockroach|datafusion|risingwave`, and with
`--keep-going --problems <file>` runs past a statement that fails and writes
each record that did not pass, with the engine's own answer, a JSON line each,
which is how a vendored file's conditions are written
([extending.md](extending.md#add-a-sqllogictest-script), "Vendoring a file of
CockroachDB's or DataFusion's").

**DuckDB's own scripts** are read in DuckDB's format (`Script.Format.DuckDb`,
plans/testing/34, W2), SQLite's as DuckDB's runner extends it
(`test/sqlite/sqllogic_parser.cpp`), and in the DuckDB dialect
(`Dialect.DuckDb`, by the directory `duckdb/`). `statement ok`, `statement
error` and `statement maybe` may name a connection, which changes nothing here;
an error's `----` block is DuckDB's message, which is read and never compared
(decision 2): an expected error passes when the engine refuses too, cleanly
(the clean-error rule above), in its own words, and `statement maybe` whether
the statement runs or fails cleanly. A query's letters (`T`, `I`, `R`) count
its columns, as DuckDB's runner counts them, and check no type; the word after
them is a sort mode (`nosort`, `rowsort` or `sort`, `valuesort`) or names a
connection, and the next a label, whose queries must give one result and of
which DuckDB compares nothing else. A block is a row a line with its values
between tabs or a value a line, told apart as DuckDB's runner tells them (a
row a line where the query has more than one column and the block a line a
row, or every line holds a tab), or `N values hashing to <md5>` of the values
as DuckDB prints them (`Values.duckDbHash`: a float as Python's `repr`, `1e+20`,
`nan`, a DECIMAL at its scale, `true`, `(empty)`). A value matches as
DuckDB's runner matches it (`Values.checkDuckDb`): printed as written, or as
the written value of the result column's type, a DECIMAL as the written number
cast to the column's type (rounded half away from zero to its scale), a FLOAT or
DOUBLE within 1% of the engine's value, DuckDB's own rule, since its answers
hold no more (`round(42.1235::DOUBLE, 1000)` is written `42.12345`), a BOOLEAN
as `true`, `false`, `1` or `0`; and an integer as the written number exactly,
where DuckDB would round `3.5` to the engine's `4`. A result no `ORDER BY`
orders, and every `rowsort` and `valuesort`, compares as a multiset, each
value placed by the number it is, since the engine prints a number otherwise
than DuckDB. `loop <var> <from> <to>` and `foreach <var> <value>...` up to
`endloop` repeat the records between for each value, `{var}` and `${var}`
replaced, nested, a `foreach a,b 1,2 3,4` setting two, a value `<signed>`,
`<unsigned>`, `<integral>` or `<numeric>` DuckDB's list of those types; each
copy keeps the line it came from. `require <what>` leaves every record after it
unrun unless the engine is what it asks for (a 64-bit build not on Windows,
DuckDB's core functions; an extension such as `tpch` or `parquet`, a vector
size, memory or a build option it is not), and `mode skip` the records up to
`mode unskip`; `restart` and `reconnect` change nothing, the tables being in
memory, and `set` (the runner's seed or a variable) is set aside. `load`,
`unzip`, `include`, `test-env` and a `foreach` list the runner does not know
fail the parse by name. A column of a type the engine has not (`TINYINT`,
`SMALLINT`, `HUGEINT` and the unsigned integers, whose ranges are not the
engine's, `INTERVAL`, `TIME`, `TIMESTAMPTZ`, `BLOB`, `UUID`, `BIT`, a list, a
struct or a map) is left out of its table; an unconstrained `DECIMAL` is
DuckDB's `DECIMAL(18,3)`, in a column and in a cast, and DuckDB's other names
for the engine's types (`INT4`, `FLOAT8`, `BPCHAR`, `DATETIME`) are the
engine's in a cast; a lowercase `like` or `ilike` is written upper-case, which
cannot change what it means and which JSqlParser reads under the `zone`
configuration's Turkish locale, where it refuses the lowercase word
(plans/testing/10's finding; Calcite's table does the same,
`Dialect.upperLikes`); text and numbers stored in a column are cast as DuckDB
casts them (text read as the column's type, a number rounded half away from
zero to an integer or a DECIMAL's scale, a DOUBLE half to even); and a setting
that changes no answer (threads, memory, the optimizer, verification, external
sorting, a window's algorithm) and `CHECKPOINT` are set aside, where one that
does (`default_null_order`) is no statement the runner carries out. A record
such a script holds for DuckDB (`onlyif duckdb # needs ...`) runs once to check
its hold as the other engines' do, but an error record, which passes on any
refusal and would read as stale where the engine refuses for what it lacks,
and a record a loop repeated, whose copies may differ, are held unrun.

**CockroachDB's logic tests** (`src/test/slt/cockroach/`) are thirty files of
`pkg/sql/logictest/testdata/logic_test/` at CockroachDB's tag v23.2.0, whose
Business Source License turned into the Apache License 2.0 on its Change Date,
2026-10-01 (`cockroach/LICENSE`, `cockroach/NOTICE`; `postgresjoin`, from
Postgres's join.sql, also under the PostgreSQL License), vendored as they are
with the lines that say what the engine does with each record, under a header
counting them by kind
([plans/testing/12](../plans/testing/12-cockroachdb-and-datafusion-corpora.md)):
`aggregate`, `window`, `datetime`, `cast`, `select`, `join`, `with`,
`timestamp`, `distsql_agg`, `postgresjoin`, `union`, `order_by`, `decimal`,
`case_sensitive_names`, `typing`, `limit`, `float`, `distinct`,
`vectorize_window`, `int_size`, `edge`, `inner-join`, `where`, `zero`,
`vectorize_agg`, `overflow`, `values`, `conditional`, `sqllite` and `and_or`.
Of their 3,464 records, 1,195 run with CockroachDB's answers under every mode;
217 are skipped by 19 rules of the ledger, each followed by its twin but under a
refusal (51 twins); 2,023 are held for CockroachDB by what they need (a clause
or construct the engine refuses 716, what a held statement makes 346, a
statement the runner does not carry out 332, a function the engine has not 266,
syntax the parser does not read 165, a type the engine has not 100, a value or
type the dialect reads otherwise 75, an error the runner does not raise, a
constraint's, 23); and 29 are held as findings for the user
([gotchas](gotchas.md#what-cockroachdbs-logic-tests-held-out-2026-11-02-held-for-the-user)).
`cross_join`, whose three records the engine runs none of, is left out. An
unconstrained `DECIMAL` is `DECIMAL(38,10)` in every file.

**Apache DataFusion's sqllogictest files** (`src/test/slt/datafusion/`) are 27
files of `datafusion/sqllogictest/test_files/` at commit `934691e` under the
Apache License 2.0 (`datafusion/LICENSE`, `datafusion/NOTICE`), with their ASF
headers kept and the CSV files they read in `datafusion/data/`
(`aggregate_test_100.csv` from arrow-testing, the rest from DataFusion's
`core/tests/data`), vendored the same way: the seven of `pg_compat/`, whose
answers Postgres gives too, and `aggregate`, `window`, `joins`, `group_by`,
`expr`, `scalar`, `select`, `order`, `math`, `decimal`, `join_part` (the
`join.slt.part` that `join_only.slt` includes), `predicates`, `limit`, `case`,
`union`, `in_list`, `coalesce`, `strings`, `nullif` and `negative_zero`. Of
their 6,494 records, 2,470 run with DataFusion's answers under every mode;
393 are skipped by 15 rules of the ledger (48 twins), most of them a subquery
(313), and the rest DataFusion's NULL order, its division by zero and math
outside a function's domain, its decimal result types and its quoted names;
3,578 are held for DataFusion by what they need (a clause or construct the
engine refuses 1,201, what a held statement makes 769, a function 714,
DataFusion's own plan in an `EXPLAIN` 517, a statement 134, syntax 127, a type
87, a value the dialect reads otherwise 18, the rows its plan reaches first
under a `LIMIT` with no `ORDER BY` 9, an error the runner does not raise 2);
and 35
are held as findings
([gotchas](gotchas.md#what-datafusions-sqllogictest-files-held-out-2026-11-02-held-for-the-user)).
DataFusion reads an unconstrained `DECIMAL` as `DECIMAL(38,10)`, which each
header says too, and an unsigned 64-bit column as the `DECIMAL(20,0)` that
holds each of its values.

**DuckDB's own scripts** (`src/test/slt/duckdb/`,
[plans/testing/34](../plans/testing/34-more-outside-corpora.md), W2) are files
of DuckDB's `test/sql/` at tag v2.0.0, commit `d54cbbe`, under the MIT License
(`duckdb/LICENSE`, `duckdb/NOTICE`), from the six directories decision 1 (a)
names, in their own directories here, a slow test of DuckDB's
(`<name>.test_slow`) as `<name>_slow.test`, vendored as CockroachDB's are: as
they are, with the lines that say what the engine does with each record, under
a header counting them by kind. Read in DuckDB's format (above), they run in a
target of their own, `slt_duckdb_test`, under every mode. Of the 456 files of
the six directories the runner reads (30 more hold `load`, `unzip`,
`include`, `test-env` or a `foreach` list it does not know, and are left out),
202 hold at least one record the engine runs with DuckDB's answer or skips by
a rule, and are here, 0.95 MB of the 1 MB the plan allowed; the 254 others hold
only records held for DuckDB (1.6 MB in all, measured before vendoring). Of
the 202 files' 3,841 records, counted as written (a loop's record once, a twin
not at all):

| directory | files | records | queries run | errors both raise | statements run | skipped by a rule | held for DuckDB | findings |
|---|---|---|---|---|---|---|---|---|
| `types/decimal` | 21 | 444 | 170 | 116 | 17 | 6 (1.4%) | 132 | 3 |
| `overflow` | 6 | 156 | 31 | 29 | 17 | 2 (1.3%) | 76 | 1 |
| `function/numeric` | 16 | 338 | 100 | 19 | 39 | 50 (14.8%) | 130 | 0 |
| `function/string` | 22 | 508 | 212 | 16 | 45 | 5 (1.0%) | 223 | 7 |
| `aggregate` | 90 | 1,513 | 201 | 63 | 313 | 81 (5.4%) | 854 | 1 |
| `window` | 47 | 882 | 86 | 33 | 188 | 49 (5.6%) | 526 | 0 |

The 193 skips are by nine rules the user decided (`refused-subquery` 134,
`cast-truncates` 28, DuckDB rounding a fraction it casts to an integer,
`math-domain-null` 17, where DuckDB raises an error or gives NaN or an
infinity, `decimal-result-type` 5, a DECIMAL overflow DuckDB raises where the
engine's result type gives way on its scale, `div-zero-null` 2,
`double-literal` 2, `nulls-sort-low` 2, `refused-implicit-text` 2,
`refused-except-intersect` 1), each skip whose rule is no refusal followed by
its twin (56). The held records need, in all: a clause or construct the engine
refuses 707 (a table function such as `range()`, `QUALIFY`, a subquery in
`FROM`, `VALUES` in `FROM`, `FILTER`, a named `WINDOW`, `DISTINCT ON`, an
array, a struct), syntax the parser does not read 353 (DuckDB's `::` after a
parenthesis, `GROUPS` and `EXCLUDE` frames, its lambdas and its `//`), a
function the engine has not 390, what a held statement makes 158, a type the
engine has not 193 (`TINYINT`, `SMALLINT`, `HUGEINT`, the unsigned integers,
`INTERVAL`, `BLOB`), a statement the runner does not carry out 55 (`PRAGMA`,
`SET` of a setting that changes an answer, `CREATE MACRO`, `CREATE SEQUENCE`,
`PREPARE`), and DuckDB's `EXPLAIN` or the order its plan gives rows a window
does not order 79; 6 more differ by a rule but sit in a loop whose copies each
answer their own way. An error DuckDB raises passes on any clean refusal of the
engine's (decision 2 (a)), so an error the engine refuses only for what it lacks
(a function, a construct, syntax, a type) is held as needing it, not counted as
one both raise. 12 records are held as findings for the user
([gotchas](gotchas.md#what-duckdbs-scripts-held-out-2026-11-15-held-for-the-user)).
The files run in 9 s on four threads, every mode, at a low load, and
`slt_duckdb_test`'s two shards take 27 and 32 s in the package's parallel run. Their audit found three defects of the engine's,
each fixed in a commit of its own (`COUNT(t.*)` read as `COUNT(*)`, `//` read as
a comment, a DOUBLE in a CAST to a DECIMAL printed as a DECIMAL; gotchas,
"What the outside corpora of 2026-11-15 found").

**TPC-H with answers** (`src/test/slt/tpch/`): RisingWave's tiny TPC-H tables
(`create_tables.slt.part` and eight `insert_*.slt.part` files of its
`e2e_test/tpch/`, about scale factor 0.001, 1.2 MB, included as they are) and,
in `tpch.test`, the eleven of the 22 queries the engine runs with RisingWave's
answers (`tpch/LICENSE`, `tpch/NOTICE`; the queries are the TPC's, as
RisingWave's Apache-2.0 files hold them): Q1, Q3, Q5, Q6, Q10, Q12, Q14 and Q19
with each constant date expression folded to its value, Q13 with its subquery in
FROM as a WITH, and Q11 and Q15 with their uncorrelated one-row scalar subquery
joined as a one-row WITH. The money and quantity columns, unconstrained
`NUMERIC`s there, are TPC-H's `DECIMAL(15,2)`. Ten answer as RisingWave does
under every mode; Q14 is skipped as `decimal-result-type`, since its quotient of
two DECIMAL sums keeps six places, and its twin pins the engine's 15.230213.
Q7, Q8 and Q9 need `EXTRACT`, and the other eight a correlated, `IN` or
`EXISTS` subquery. `plan/tpch.test` holds the eleven queries' golden plans over
the same tables with no rows, pinning the order `JoinOrder` joins them in (Q5's
six tables, Q10's four); Q19's join condition, an OR of three conjunctions each
holding `p_partkey = l_partkey`, is no equality the planner hashes on, so its
join is a nested loop.

**The agreed corpus** (`src/test/slt/agreed/`,
[plans/testing/14](../plans/testing/14-multi-engine-generated-corpus.md)) is
queries the fuzz generators drew, each run in PostgreSQL, in DuckDB and in the
engine, and kept where the two references give one answer and the engine gives
it too, in every mode. SQLite's corpus predates window functions and CTEs and
has no DECIMAL, DATE or TIMESTAMP, and the Postgres ports are a few hundred
records written by hand; this one reaches what they do not, a script per
feature of `fuzz/AgreedGen.Feature`: `window` (frames, ROWS and RANGE with
numeric offsets, peers, `ROW_NUMBER`, `RANK`, `DENSE_RANK`, `LAG` and `LEAD`
with defaults), `decimal` (arithmetic, comparison, `SUM`, `AVG`, `MIN`, `MAX`,
`ROUND` and `TRUNC`), `outer_join`, `string` (`LENGTH`, `UPPER`, `LOWER`,
`TRIM`, `SUBSTRING`, `CONCAT`, `||`, `LIKE`), `datetime` (comparison,
`BETWEEN`, ordering, grouping, joins, casts to and from text),
`cte_union_distinct` and `order_limit` (a top-n over every type).
`//src/test/scala/com/transformer/slt:agreed_corpus` writes them (`AgreedCorpus`):
`AgreedGen` draws a feature's cases, tables of at most 32 rows and eight
queries each, from `QueryGen` and `MetaQueryGen` where those reach the feature
and from their pools and node types where they do not; `fuzz/PortableSql`
prints each query as one text the three read alike (every type spelled as all
three read it, every operand that is an operator in parentheses, a literal's
type written as a CAST, NULL placement on every `ORDER BY` key, `ESCAPE '\'`
on every `LIKE`, `IF` as a `CASE`, a divisor `NULLIF(<divisor>, 0)`), and
refuses a query outside what they share by their rules (arithmetic on a
`FLOAT`, `ROUND` of a `DOUBLE`, a CAST of a fraction to an integer, a float's
text, `MIN` of a `BOOLEAN`), counting why. The tool runs `psql` and `duckdb`
from `PATH` as subprocesses, a Postgres session a case with its tables `TEMP`,
a DuckDB process a query with `SET integer_division = true`, so neither
reference is on any classpath, and the engine in process. Both answers are read
into the engine's result types and compared by named rules, each listed in
every script's header (`AgreedCorpus.Normalize`): NULL, booleans and integers
by value; a DECIMAL by value at the engine's scale, kept where that is the
references' value or, for a quotient or an average at the top of a column, the
exact quotient rounded half away from zero, with DuckDB's quotients, which it
computes in DOUBLE, agreeing to 15 significant digits and Postgres's digits
written; a DOUBLE exactly when both give the same shortest value, else to 15
significant digits as `T`, else not at all; text, dates, timestamps and bytes
exactly. A query lands in one of: kept; by design, where the engine differs by
a rule of the ledger (refused in the rule's words; `decimal-result-type`, where
Postgres, given the query with each DECIMAL the engine computes rounded to the
type the engine gives it, gives the engine's answer; `double-precision`, a
statistic whose last digits the engine's DOUBLE arithmetic moves), written
`skipif transformer <id>` with its twin; held, a finding already reported
whose rule Postgres confirms the same way (`PortableSql.HeldRules`), not
written; a finding, reported with its case and repro, not written; references
disagree, dropped and counted; both error, written `statement error` where the
engine refuses cleanly too. Every written record is run through the runner
under every mode before it is written, so a record the engine answers in one
mode and not another is a finding, not a script that fails. A feature takes
its cases in seed order until it keeps its quota, so two runs over one checkout
write the same bytes, whatever the threads. Regenerating needs a Postgres
cluster (Homebrew's `postgresql@17`) and DuckDB:

```bash
initdb -D <scratch>/pg --locale=C --encoding=UTF8 -U postgres
pg_ctl -D <scratch>/pg -o "-p 54329 -c listen_addresses=127.0.0.1 -c unix_socket_directories='' -c TimeZone=UTC" \
    -l <scratch>/pg.log start
bazel run //src/test/scala/com/transformer/slt:agreed_corpus -- --seeds 0:2000 --pg-port 54329 \
    --psql "$(brew --prefix postgresql@17)/bin/psql" --report <scratch>/agreed-report.txt
pg_ctl -D <scratch>/pg stop
```

(`--out` names another directory, `--features` some features, `--dry-run`
writes nothing but the report.) Regeneration is deliberate, never in CI; a
script is regenerated in place to re-triage after a decision changes, and its
diff shows every record the decision moved, and another major version of
either reference is a full re-triage, which the headers' versions show.

The corpus was written on 2026-11-02 at `98e672e`, against PostgreSQL 17.11
and DuckDB 2.0.0, from seeds 0 to 2000 (each feature took its first 47 to 84
cases): 3,014 records kept and 52 by design, 1.05 MB. Of the 3,453 queries
drawn, `window` kept 604 of 604; `decimal` 500 of 602 (48 by design,
`decimal-result-type`); `outer_join` 406 of 499 (one `double-precision`);
`string` 400 of 525 (36 held); `datetime` 303 of 341 (9 held);
`cte_union_distinct` 401 of 465 (one `decimal-result-type`); and `order_limit`
400 of 417 (two `decimal-result-type`). 330 were outside what the three share
(arithmetic on a FLOAT 169, `MIN` or `MAX` of a BOOLEAN or BINARY 58, a window
`MetaQueryGen` orders by no unique key 40, `%` of a DOUBLE 24, a float's text
11, a CAST of a fraction to an integer 9, a BOOLEAN cast to a number 9, a
BIGINT position or scale 6, `ROUND` of a DOUBLE 4); the references disagreed on
11; 45 are held under the findings in
[gotchas.md](gotchas.md#what-the-agreed-corpus-held-out-2026-11-02-held-for-the-user);
and one, a `STDDEV_SAMP` whose 15th digit moved under spill, the order its
partial results merge in (`double-precision`), was not written. No query both
references refused. The scripts pass under every whole-suite configuration.
Their records' 14 executions take 117 s of `slt_test`'s shards' 265 s, and
its longest shard went from 60.2 s to 74.4 s.

It was regenerated on 2026-11-15 at `51bd587`
([plans/testing/34](../plans/testing/34-more-outside-corpora.md), W5), with
the generators plans/testing/15 to 29 widened, against the same PostgreSQL
17.11 and DuckDB 2.0.0, from seeds 0 to 2000: each feature's quota still holds
(window 604 of 600, decimal 501 of 500, outer_join 400, string 400, datetime
305 of 300, cte_union_distinct 404, order_limit 400, each counting the
queries kept and the errors all three raise), from 55 to 88 cases a feature,
1.0 MB. Today's generators draw what the pipeline had not met: a DATE or
TIMESTAMP past year 9999 (the engine's last instant is in year 294247), which
Postgres and DuckDB do not hold as the engine does, is now outside what the
three share (`PortableSql.pastTheReferencesYears`, 262 queries), and an
overflow the engine raises while planning a query that binds counts as one
while it runs, as the runner counts it. Of the 3,766 queries drawn 2,879 are
kept, 135 are errors all three raise, 54 differ by a rule
(`decimal-result-type` 52 and two more), 45 are held under the findings above,
541 are outside, the references disagree on 86, and 26 are findings, reported
and not written: 20 errors the engine raises on rows the references never
evaluate (a CAST in one conjunct of a WHERE whose other conjunct removes the
row first, an aggregate a HAVING or `LIMIT 0` leaves unread, which SQL leaves
to each engine's order), 3 answers whose last digit of a math function's
DOUBLE or a zero's sign differs, and 3 the engine answers where neither
reference has the function or the overload. `slt/agreed_corpus_test` (W6)
holds each feature to its quota, counting from the `# feature:` line each
script carries the records the engine runs with the references' answer, not a
skip, a twin or a statement that makes a table, so a regeneration that
silently drops a feature's records, as a generator gate or a normalization
rule could, fails it, as the fuzzers' coverage guards fail on a corpus that
stopped reaching a shape; and it holds each header to its seeds, commit,
references and normalization rules.

**A skip cites the rule it follows, and fails once the rule no longer holds.**
Each rule by which the engine answers otherwise than another engine is a row
of the ledger, the table under ["Answers that differ from other engines by
design"](gotchas.md#answers-that-differ-from-other-engines-by-design) in
`docs/gotchas.md`, which `slt_test` reads (`Ledger`): an id, the rule, where
the docs state it, where it was decided, and the script of this repo's own
that pins the engine's own answer under it. A record the engine does not give
another engine's answer to is

```
skipif transformer div-zero-null # an integer divided by zero is NULL
statement error
SELECT 0 / 0

onlyif transformer div-zero-null
query INT
SELECT 0 / 0
----
NULL
```

A condition on `transformer` with no id, or with one the ledger does not have,
is a parse error naming the file, the line and the nearest id, and so is a
second condition on `transformer` for one record; conditions on other engines
keep their free form (`skipif mysql # not compatible`). A rule whose id starts
`refused-` is a construct the engine refuses, and gives the text its refusal
must contain. Any other rule says the engine answers otherwise, so its skip is
followed by its twin, or the script does not parse: the same SQL under `onlyif
transformer <id>` with the engine's own answer, checked under every mode like
any record, so a NULL that became another wrong number fails though it still
differs. A rule's pin is the same condition before a record in a script of
this repo's own.

Every skipped record still runs, once, in the baseline alone, and must still
diverge as its rule says: under a `refused-` rule the engine refuses it
cleanly, with the rule's text in the message; under any other rule a query
does not return the record's answer and a `statement error` runs, the engine
answering where the other engine refused. One that no longer does fails its
script, as `FrontendFuzzTest`'s known defects fail it once they stop
reproducing: `line 58: skipped as bool-text, but the engine now gives the
record's answer, compared as BOOLEAN; remove the skip`. The corpus binary runs
the same check and reports stale skips in a section of their own, and its
report tallies the skips by rule. The scripts hold 1,944 skips:

| rule | skips | where |
|---|---|---|
| `refused-subquery` | 789 | `sqlite/`: `select1` 85, `evidence/in1` 74, `index/between_10_0` 40, `index/commute_10_0` 20, `index/in_10_0` 15, `index/view_10_1` 13, `evidence/in2` 1; `cockroach/`: `aggregate` 15, `inner-join` 14, `union` 11, `window` 11, `join` 10, `select` 8, `limit` 5, `distsql_agg` 4, `order_by` 4, `distinct` 3, `typing` 3, `postgresjoin` 2, and 1 each in `case_sensitive_names`, `sqllite`, `where` and `with`; `datafusion/` 313; `duckdb/` 134 |
| `refused-text-comparison` | 177 | `spark/type_coercion/`: `binary_comparison` 72, `in` 31, `decimal_precision` 24, `promote_strings` 22, `implicit_casts` 8, `boolean_equality` 4; `cockroach/`: `decimal` 3, `aggregate` 1; `datafusion/` 1; `spark/` (plans/testing/34) 11 |
| `refused-except-intersect` | 169 | `sqlite/select4` 114, `cockroach/union` 33; `datafusion/` 21; `duckdb/` 1 |
| `refused-decimal-beside-float` | 98 | `spark/type_coercion/`: `decimal_precision` 80, `case_when`, `division`, `if` and `union` 4 each; `cockroach/aggregate` 2 |
| `date-text-iso` | 85 | `postgres/date`; `spark/` (plans/testing/34) 1 |
| `decimal-result-type` | 60 | `agreed/`: `decimal` 48, `order_limit` 2, `cte_union_distinct` 1; `postgres/numeric` 1, `tpch/tpch` 1; `datafusion/` 2; `duckdb/` 5 |
| `math-domain-null` | 52 | `postgres/`: `numeric` 18, `float8` 4; `datafusion/` 13; `duckdb/` 17 |
| `refused-text-branch` | 51 | `spark/type_coercion/`: `case_when`, `if` and `union` 16 each; `cockroach/window` 2; `datafusion/` 1 |
| `refused-text-arithmetic` | 48 | `sqlite/index/random_10_0` 15; `spark/type_coercion/`: `decimal_precision` 20, `division` 10, `promote_strings` 2; `datafusion/` 1 |
| `cast-truncates` | 39 | `postgres/`: `numeric` 3, `float8` 2, `int4` 2, `int8` 2, `numerology` 2; `duckdb/` 28 |
| `bigint-decimal` | 35 | `spark/type_coercion/`: `decimal_precision` 27, `case_when`, `division`, `if` and `union` 2 each |
| `div-zero-null` | 34 | `postgres/`: `int8` 4, `float8` 2, `numeric` 2, `case` 1, `float4` 1; `spark/decimal_arithmetic` 2; `datafusion/` 18; `duckdb/` 2; `spark/` (plans/testing/34) 2 |
| `int-text` | 30 | `postgres/`: `int4` 14, `int8` 14; `spark/` (plans/testing/34) 2 |
| `bool-text` | 29 | `postgres/boolean` 12; `spark/type_coercion/`: `promote_strings` 12, `in` 2; `spark/` (plans/testing/34) 3 |
| `refused-date-beside-timestamp` | 24 | `spark/type_coercion/`: `in` 4, `case_when`, `if` and `union` 2 each; `cockroach/`: `datetime` 11, `timestamp` 3 |
| `nulls-sort-low` | 24 | `postgres/select`; `datafusion/` 13; `duckdb/` 2 |
| `no-timestamptz` | 20 | `cockroach/datetime`; `datafusion/` 1 |
| `text-literal-typed` | 19 | `spark/type_coercion/`: `promote_strings` 16, `implicit_casts` 3 |
| `division-keeps-type` | 18 | `spark/type_coercion/`: `promote_strings` 6, `division` 5, `implicit_casts` 1; `cockroach/typing` 3; `spark/` (plans/testing/34) 3 |
| `window-constant-key` | 16 | `spark/type_coercion/window_frame` 15, `postgres/window` 1 |
| `refused-implicit-text` | 16 | `spark/type_coercion/implicit_casts`; `datafusion/` 2; `duckdb/` 2 |
| `refused-implicit-number` | 16 | `spark/type_coercion/promote_strings` 7, `cockroach/aggregate` 5; `datafusion/` 3; `spark/` (plans/testing/34) 1 |
| `refused-parenthesized-join` | 15 | `cockroach/`: `join` 10, `postgresjoin` 2; `sqlite/random/aggregates_0` 1; `datafusion/` 2 |
| `double-text` | 13 | `postgres/`: `float4` 6, `float8` 4; `spark/` (plans/testing/34) 3 |
| `refused-hex-literal` | 11 | `postgres/numerology` 9, `sqlite/evidence/in1` 2 |
| `no-interval` | 10 | `cockroach/`: `datetime` 6, `aggregate` 2, `typing` 1, `window` 1 |
| `refused-empty-in` | 9 | `sqlite/evidence/in2`; `datafusion/` 1 |
| `names-ignore-case` | 5 | `cockroach/case_sensitive_names`; `datafusion/` 1 |
| `no-bytes` | 5 | `cockroach/`: `vectorize_agg` 3, `aggregate` 2 |
| `double-literal` | 5 | `postgres/numeric` 2, `spark/decimal_arithmetic` 1; `duckdb/` 2 |
| `rounding-keeps-type` | 5 | `spark/`: `operators` 4, `math` 1 |
| `double-range` | 4 | `postgres/`: `float8` 3, `numeric` 1 |
| `double-precision` | 3 | `postgres/numeric` 2, `agreed/outer_join` 1 |
| `no-time` | 3 | `cockroach/datetime` |
| `avg-sum-int` | 2 | `cockroach/window` |
| `no-array` | 2 | `cockroach/aggregate` |
| `branch-double` | 1 | `cockroach/typing` |
| `no-json` | 1 | `cockroach/aggregate` |
| `no-uuid` | 1 | `cockroach/select` |

`int-is-int` is cited by no skip yet, only pinned. The nine rules
plans/testing/10 added for Spark's answers (`refused-text-comparison`,
`refused-text-branch`, `refused-date-beside-timestamp`,
`refused-decimal-beside-float`, `refused-implicit-text`,
`refused-implicit-number`, `division-keeps-type`, `text-literal-typed` and
`bigint-decimal`) are pinned in `refused/messages.test` and `types/` and cited
by the Spark scripts' skips. plans/testing/12 added nine for CockroachDB's: the
seven `no-<type>` rules of the types a table there leaves out (`no-interval`,
`no-timestamptz`, `no-time`, `no-bytes`, `no-json`, `no-uuid`, `no-array`),
pinned in `refused/messages.test`, and `avg-sum-int` and `names-ignore-case`,
pinned in `aggregate/group_by.test` and `select/order_by.test`. The check adds
no time `slt_test` shows: its four shards took 21.5 to 26.9 s before it and
21.8 to 26.4 s after.

To write a script, write its records with empty `----` blocks and let the
engine fill them, then check every value by hand, since the engine wrote them:

```bash
bazel run //src/test/scala/com/transformer/slt:corpus -- \
    --dialect transformer --complete src/test/slt/<area>/<name>.test
```

The same binary audits a directory of scripts and reports what the engine did
with every record, refusals tallied by message (`--list-refusals` lists each),
failures and divergences in full with their SQL:

```bash
bazel run //src/test/scala/com/transformer/slt:corpus -- \
    <corpus>/test --modes none --threads 4 --report /tmp/slt-report.txt
```

`--modes none` runs the baseline alone; with every mode a query cost about 35
ms, most of it the parquet and spill files, each file 12 ms of setup before
plans/testing/05 cut that to half a millisecond, so a run of the whole corpus
is baseline-only and the modes go to slices.

The run of 2026-11-01 over the corpus's `select1` to `select4`, `evidence` and
`random` scripts (407 files, 5,304,916 records, 14 minutes on three threads)
found no wrong answer: 3,870,639 records passed; 9,201 were refused, most for a
subquery, a parenthesized join, `EXCEPT` or `INTERSECT`, a column outside
`GROUP BY` that SQLite allows, and 869 by the nested-loop guard; 95 failed, all
by design (82 a DOUBLE branch of a `CASE`, `COALESCE` or `NULLIF` before a
division, 13 an INT product past INT on the data); none diverged; and
1,424,981 were another engine's. Four scripts stop early, at `CREATE TRIGGER`,
`INSERT OR REPLACE` and a `halt`. `select5.test`, joins of 4 to 64 ten-row
tables each written in three orders, ran on its own while the planner joined
in written order: in 155 s, 209 of its 732 queries passed, the guard refused
521, and two ran a 2 GB heap out
([plans/testing/04](../plans/testing/04-sql-logic-tests-and-whole-suite-configurations.md)).
Since joins are ordered by their equalities
([plans/testing/05](../plans/testing/05-plans-as-sql.md)) all 732 pass, in
5.7 s, and its joins of four and of eight tables are vendored as
`sqlite/select5.test`. A mode that leaves the optimizer off (or runs one pass
of it) joins the tables as written, so the nested-loop guard refuses there
what the ordered baseline runs; the runner takes that refusal
(`NestedLoopGuardException`) in such a mode as no divergence, and holds the
`optimized-reprinted` mode, which runs the ordered plan's SQL, to the
baseline's answer.

**What their held records need** ([plans/testing/34](../plans/testing/34-more-outside-corpora.md),
W6). The 5,665 records the two corpora hold for their engines, `onlyif
cockroachdb` or `onlyif datafusion` with a comment, sorted by what each needs:

| need | records | CockroachDB | DataFusion | the most |
|---|---|---|---|---|
| a clause or construct the engine refuses | 2,000 | 780 | 1,220 | `VALUES` in `FROM` 366, `WITHIN GROUP` 169, `ORDER BY` in a call 140, `JOIN ... USING` 62, `FILTER` 61, a named `WINDOW` 60, `NTH_VALUE` of two arguments 47, `SIMILAR TO` 45, `IGNORE NULLS` 45, a row value 40 |
| what a held statement makes | 1,101 | 334 | 767 | the table or rows of a statement held above |
| a function the engine has not | 980 | 266 | 714 | `arrow_cast` 213, `arrow_typeof` 138, `ntile` 33, `digest` 27, `first_value` 20, `last_value` 19, `bit_and` 18, `now` 17, `gcd` 17, `lcm` 16, `median` 14 |
| the other engine's own plan, an `EXPLAIN` | 518 | 1 | 517 | |
| a statement the runner does not carry out | 383 | 304 | 79 | `EXECUTE` 61, `RESET` 49, `SET` 46, `PREPARE` 45, `SHOW` 28, `UPSERT` 24, `ALTER` 22 |
| syntax the parser does not read | 292 | 165 | 127 | `GROUPS` 31, `::` after a parenthesis 25, `COPY` 23, `RETURNING` 10 |
| a type the engine has not | 284 | 141 | 143 | a cast to `TIMESTAMPTZ` 93, `INTERVAL` 53, an array 45, `B'...'` 12, `AT TIME ZONE` 8 |
| a finding held for the user | 64 | 29 | 35 | D7 27, C7 15, C2 5 (plans/testing/12) |
| an error the runner does not raise | 25 | 23 | 2 | a constraint's |
| rows in an order the engine need not give | 13 | 4 | 9 | a `LIMIT` with no `ORDER BY` |
| a value or type the dialect reads otherwise | 5 | 5 | 0 | |

None needs nothing the engine lacks. Every held query the parser reads, with
rows fixed, already runs once to check its hold (`Runner.checkHeld`), so one
that came to pass would fail its script as stale; and run with every hold
dropped (the corpus binary over copies of the files, `--keep-going`), two held
records pass, each kept: a `CREATE TABLE` CockroachDB's file reaches after a
`DROP` held with the statement that made the table, and a DataFusion `LIMIT`
whose rows no `ORDER BY` fixes.

CockroachDB's and DataFusion's whole trees were audited the same way on
2026-11-02 ([plans/testing/12](../plans/testing/12-cockroachdb-and-datafusion-corpora.md),
W6), each file as its upstream holds it, in the baseline alone, an unconstrained
`DECIMAL` read as `DECIMAL(38,10)`:

```bash
bazel run //src/test/scala/com/transformer/slt:corpus -- <cockroach>/pkg/sql/logictest/testdata/logic_test \
    --decimal 38,10 --dialect cockroach --modes none --threads 6 --report /tmp/cockroach-report.txt
bazel run //src/test/scala/com/transformer/slt:corpus -- <datafusion>/datafusion/sqllogictest/test_files \
    --decimal 38,10 --dialect datafusion --modes none --threads 6 --report /tmp/datafusion-report.txt
```

(a copy of DataFusion's tree with its CSV files in a `data/` beside each
script). CockroachDB's 430 files, 3,268 records in 6 s: 963 passed, 1,577 were
refused (most for a function the engine has not, 162; syntax the parser does
not read, such as `::` after a parenthesis and `FROM` in `EXTRACT`, 178; a table
function, a subquery or a row value in FROM; `EXISTS`; `SHOW` and the other
statements that are no query), 726 failed (242 errors raised for another reason
or in words no shared reason covers, 209 statements the runner cannot carry out,
127 other answers, most after such a statement, 43 answers where CockroachDB
raises an error), none was an internal error, and 375 files stopped early: 171
at a line the reader does not know (`user`, `let`, `repeat`, `copy`, and query
options such as `kvtrace`), 204 at a statement the runner cannot carry out,
most a `SET` or an `ALTER`. DataFusion's 546 files, 7,585 records in 3 s: 2,187
passed, 4,329 were refused (2,208 for a function the engine has not, 351 for
`VALUES` in FROM, 213 for an array), 1,057 failed (385 errors raised for another
reason, 202 results of another width, most a `SELECT *` over a table whose
column the dialect left out, 185 statements the runner cannot carry out, 82
other answers, 54 answers where DataFusion raises an error), none was an
internal error, and 256 files stopped early, most at a setting that changes an
answer, a function, `VALUES` in FROM or a parquet table. The vendored files
are the part of each tree read record by record; the rest of each report is
not.

## Corpora run offline

Three corpora too large to vendor whole were run once against the engine
outside the default suite (plans/testing/24, W5, decisions 3 and 4); a sample
of the first two is vendored and runs in every suite.

- **nigeltao/parse-number-fxx-test-data** (Apache-2.0, commit `55d79b1`,
  5,299,993 lines in 14 files, 276 MB): every line's text read by
  `NumberText.double` and `float` as its DOUBLE and FLOAT bits, or refused
  where they are an infinity or a zero for text with a nonzero digit. Run on
  2026-11-13 at c052b87's engine: none wrong; 5,246,562 DOUBLEs read, 30,700
  refused past the range and 22,731 as 0; 1,301,566 FLOATs read, 2,037,613
  and 1,960,814 refused. To run it again: fetch the repository's `data/`,
  then `bazel test //src/test/scala/com/transformer/core:number_text_test
  --test_env=NUMBER_CORPUS=<its data directory> --test_filter=com.transformer.core.NumberTextTest#everyLineOfTheFloatCorpusReadsAsItsBitsSay`.
- **google/double-conversion's shortest vectors** (BSD-3-Clause, commit
  `71b329c`): all 100,000 doubles of `gay-shortest.cc` print as Gay's `dtoa`
  digits and point by a CAST to STRING and in a CSV file, none wrong. To run
  it again: write each `{value, "digits", point}` entry as `value digits
  point`, a line each, and give the file to `sql/exec:sql_engine_test` as
  `--test_env=SHORTEST_VECTORS=<it>`.
- **The General Decimal Arithmetic test cases** (Mike Cowlishaw's, version
  2.62, `speleotrove.com/decimal/dectest.zip`, as-is; decision 3 (b): run
  offline, nothing of them vendored). Of `add`, `subtract`, `multiply`,
  `divide`, `compare` and `quantize`, the 2,197 cases with finite operands and
  result, no condition but a quantize's `Rounded` (an exact result), and
  operands that are DECIMAL literals of at most 38 digits: each operand read
  as `Decimals.literal` reads a number written in a query, the result type
  `Decimals.resultType`'s, the value `Decimals.arith`'s (`Ops.cmp`'s sign for
  `compare`, `Decimals.fit` at the target's scale for `quantize`), held to the
  case's result where that result is a value of the engine's type. Run on
  2026-11-13 at c052b87's engine: 2,143 agree, none differs (add 756, subtract
  324, multiply 146, divide 276, compare 462, quantize 179); 54 not compared,
  2 divisions whose exact quotient has more digits than their type's scale
  of 6 and 52 quantizes to a positive exponent, which no DECIMAL's scale is.

## Transcripts

The program's last layer, where formatting, exit codes and streams go wrong, is
held as PostgreSQL holds `psql`'s output in its regress files and DuckDB its
shell's: a transcript under `src/test/transcripts/` is a working directory's
files, then commands, each followed by what it printed on standard output
(`1>` lines) and standard error (`2>` lines) and its exit code
(plans/testing/32, W1). `cli:transcript_test` runs every command as the deploy
jar in a child JVM (`Transcript.Runner`), the transcripts three at a time and
each one's commands in order, in a scratch copy of its files:

```
# A comment.
file data/t.csv
| k,s
| 1,x
copy examples/jaffle_shop/job job
replace job/tables/customers/main.sql "'returning'" "'repeat'"
$ transformer query --table t=data/t.csv --format csv "SELECT * FROM t"
1> k,s
1> 1,x
exit 0
```

- **Items.** `file` writes its `|` lines; `copy` copies a file or directory
  the test names as data (the jaffle-shop job); `replace` changes the one
  place a file holds a text, as a person edits a file between two runs; `$`
  runs a command, `transformer` standing for `java -jar` of the jar. A
  command is a shell's words (quotes, a backslash, a line continued after one
  or inside a quote); `< file` gives it standard input, which is otherwise
  empty, and a last `| head -n N` closes its standard output after N lines.
  Standard output's lines come before standard error's.
- **What a line may hold.** A character a reader cannot see (a control or
  format character, a line or paragraph separator, a space other than U+0020,
  a line's last space) is written `<U+XXXX>`, a byte that is no part of a
  UTF-8 character `<0xHH>`, and a text that does not end with a line break
  ends with `\ no newline at the end`; a `file` reads the same escapes, so a
  transcript can give a Latin-1 byte or a byte-order mark.
- **What is fixed, and what is filtered.** Each child gets
  `-Duser.timezone=UTC -Duser.language=en -Duser.country=US`, UTF-8 for
  `file.encoding`, `stdout.encoding` and `stderr.encoding`, `-Xmx256m`, a home
  directory and a temporary directory of its own (`-Duser.home`, `HOME` and
  `-Djava.io.tmpdir`), so nothing reads or writes the user's home. Those flags
  come after a whole-suite configuration's `JAVA_TOOL_OPTIONS`, which the
  children inherit, so `--config=zone` shows whether a transcript fixes its
  own zone and locale. What cannot be fixed is replaced before the
  comparison: the scratch, home and temporary directories (`$SCRATCH`,
  `$HOME`, `$TMP`), a task's milliseconds (`# ms`) and `.timer`'s seconds,
  the execution time of a run that names none (`<now>`), the order of `run`'s
  task lines, which come as the tasks finish (a task's line and the lines
  under it, ordered by the task's name), and the lines a configuration adds to
  standard error (the JVM's `Picked up JAVA_TOOL_OPTIONS`, `metamorphic`'s
  drawn sizes). The filter covers only these: an `--update` that rewrites
  anything else is a change in what the program prints.
- **Time.** A child JVM costs about a quarter of a second; the six
  transcripts' 66 commands take about 11 s at three at a time (2026-11-15).

**Updating.** A commit that changes what the program prints writes the
transcripts again in the same commit, and the diff is the review:

```bash
bazel run //src/test/scala/com/transformer/cli:transcripts -- --update [name...]
# Without --update it prints each transcript's differences.
```

A new transcript is written as its files and commands alone, with no result
lines; `--update` fills them in, and they are read before they are committed.

## README and the site as tests

README and the site make claims a person would otherwise have to notice going
stale (plans/testing/32). What a test now holds them to:

- **Lists and tables.** The function lists and the CAST types
  (`sql/plan:function_catalog_test`), the Settings table
  (`core:settings_test`), the templating variables
  (`temporal:template_renderer_test`), the config keys of the options table and
  of the paragraph on strict config files (`sql/plan:semantics_tables_test`),
  the examples of run records (`job:record_formats_test`).
- **Stated answers.** "SQL features" states an answer one way, on one line:
  `` `ROUND(1.005, 2)` gives `1.01` ``, the expression in backticks, the word
  "gives", the answer in backticks as `transformer query --format csv` prints
  it (`NULL` for NULL). `sql/plan:stated_answers_test` runs each pair, the
  expression as a query's one column over no table, and holds the convention:
  a code span "gives" follows has its answer as a code span on its line
  (decision 2 (a)). 33 pairs when it came in; a type, an error, an answer over
  a table, or an equivalence (`NOT a = 1` is `NOT (a = 1)`) is still prose.
- **Blocks.** `docs:readme_blocks_test` gives every fenced block of README and
  every `<pre>` of `site/index.html` and `site/setup.html` a disposition, by
  its file and its first line, and fails on a block with none and on a
  disposition no block matches. A `transformer run` or `transformer query`
  line whose files are in the repository is a command of a transcript (an
  output under `/tmp` written under the transcript's directory), and the
  result block after it, or the site's output lines, are what that command
  prints (a run's task lines in any order, its milliseconds `#`); a
  transformer line with a placeholder, data the repository lacks (polymarket,
  `trades.parquet`) or `gui` is parsed by `Cli.parse` and not run; a `sql`
  block runs over the jaffle-shop job (`--job`, or the data viewer's catalog of
  a run of it as the dataset `jaffle_out`), else is parsed; a `config.json` and
  an `output.json` load in a job; the run records are `record_formats_test`'s,
  and the site's excerpt of one holds only a record's keys; the `scala` blocks
  compile as objects of `docs:readme_scala`, which a genrule makes from README
  (`ReadmeNames` gives the names a block leaves to its reader); the option
  tables are the usage text's flags both ways, the dot commands `.help`'s, the
  synopsis the usage's first lines, the exit codes those the run transcripts
  show; `EXPLAIN`'s example is what `EXPLAIN` prints over `t(a, s)` and
  `u(a, x)`; the shell's example runs over the example's orders; the site's
  copies of the example's SQL and JSON files are lines of those files. A layout,
  a grammar, a prompt for an agent, and Bazel's, git's and the examples'
  launchers' commands are text, each saying so; nothing runs `bazel`,
  `java -jar` of an example, `brew`, `curl`, `git`, `crontab`, `launchctl`,
  `pip` or `python`, and the GUI and the data viewer are never started.
- **Still prose.** Everything else: what a rule means (the semantics tables
  and the engine's own tests hold its every case, not the sentence), README's
  measurements and the site's benchmark, the GUI's and the data viewer's
  descriptions, and the error the job-did-not-start example shows, whose job
  is not in the repository (the run transcript's unparsed job prints its like).

A README or site change that adds a block gives it a disposition in
`ReadmeBlocksTest.Dispositions` in the same commit (docs/conventions.md).

## The vim corpus

The SQL editor's vim engine takes Neovim, with its defaults and
`shiftwidth=2 expandtab`, as its reference (docs/conventions.md). Hand cases
check what a person thought to check; the corpus checks what Neovim does with
what a generator draws ([plans/testing/31](../plans/testing/31-gui-under-test.md),
W2), as IdeaVim replays its tests in Neovim:

- **The generator** (`fuzz/VimKeyGen`, a seed a case): a text of one to six
  short lines (words, numbers, brackets, quotes, indents of spaces and tabs,
  blank lines, a last line break or not), a cursor, and one to four commands
  as a user types them, drawn from the keys README's vim section lists: a
  motion, an operator with a motion, a text object or itself doubled, a
  command of its own, an insert with keys typed in it, a visual selection and
  what is done with it, an undo, a redo or a `.`, a macro recorded and
  played, a search with vim's regex, or an ex command with a range. Counts
  come before a command, after an operator, before a register, after it or
  both; registers from every kind README lists. Most cases end in normal
  mode, a few in an insert or a selection. It never draws what leaves the
  editor (`:w`, `:q`, `ZZ`, `ZQ`), which `writeAndQuit` holds through the
  host.
- **The guard** (`generatorDrawsEveryListedKey`): over the corpus's seeds,
  every key README lists (but those), every count and register form and
  every text object is drawn in three cases or more; the test prints each
  count. `theCorpusIsTheGeneratorsCases` holds each recorded case to what
  the generator draws for its seed now.
- **The recorder** (`bazel run //src/test/scala/com/transformer/gui:vim_corpus
  -- generated`, by hand: it needs `nvim` on `PATH`): each case in a fresh
  `nvim --clean --headless -u NONE -n -i NONE`, so nothing of the user's
  Neovim is read or written and no state is carried between cases, its keys
  fed as typed keys; it reads back the text, the cursor, the mode (and a
  selection's other end), whether the bell rang (a command that failed, an
  error message), and each register the keys name.
  `src/test/data/vim/README.md` says how and when to record again; 2,000
  cases take about 30 seconds.
- **The replay** (`neovimsAnswersToGeneratedKeys`): each case typed into the
  engine over a string whose window follows the cursor, 22 lines as
  Neovim's headless window shows, and held to Neovim's answer. A case the
  engine answers otherwise on purpose cites a row of the vim ledger
  (docs/gotchas.md, "Keys the vim engine answers otherwise than Neovim") in
  its decision field; the test fails a citation of no row, and a citing case
  the engine now answers as Neovim does. Every difference is written to the
  test's undeclared outputs (`neovim-differences.txt`) as well as the first
  sixty to its failure.
- **VSCodeVim's tests** (decision 2 (a); `neovimsAnswersToVscodevimsTests`):
  the inputs of 938 of VSCodeVim's tests (MIT, vendored with its licence
  under `src/test/data/vim/vscodevim/`, converted once by the `convert.py`
  beside them from the `newTest` calls of its 22 test files about keys
  README lists; what was dropped and why is the directory's README), written
  by people for the keys people use. `vim_corpus -- vscodevim` records
  Neovim's answers to them into `vscodevim.txt` as it records the generated
  cases, VSCodeVim's own answer kept beside each, and the replay holds the
  engine to Neovim's (`vscodevim-differences.txt`). VSCodeVim answers as
  Neovim does on 758 of them.

Recorded first with NVIM v0.11.4: 666 of the 2,000 cases differed. W3
matched Neovim on 511 of them (docs/gotchas.md, "Defects in the vim
engine"); 155 cite the ledger's `vim-held` row, held for the user. With the
two defects of W1 reverse-applied the replay fails 53 cases (23 throw
`StringIndexOutOfBoundsException`, 30 read the `"` after a count as no
command), so it would have found both. The hand cases follow Neovim too,
`neovimsAnswersTheEngineMissed` one of each kind W3 matched. Of VSCodeVim's
938, recorded after W3, the engine answers 720 as Neovim does; 135 use a
command README does not list (sentence and tag objects, `[(`, marks, `]p`,
`gq`, search offsets and others), which cite the ledger's `vim-unlisted` row,
the engine's choice of what it covers; 83 with keys README lists cite
`vim-held`, held for the user (a visual selection reaching a line's break,
counts before `v` and a visual put, `<C-a>` on hex numbers and others; the
row lists them).

## Semantics tables

The engine's typing rules and functions are also tables, under
`src/test/semantics/`: every case of a rule, one stable line each, generated by
`SemanticsTables` (`src/test/scala/com/transformer/sql/plan/`) and held by
`sql/plan:semantics_tables_test`, which builds each table in memory and fails
with a unified diff where it differs from its file. The README links them as the
complete reference, the prose explaining the rules and the tables giving their
every case (plans/testing/09).

- `casts.txt`: `CAST(x AS T)` for every kind of operand `x` (a column of each of
  the ten types, `DECIMAL` at (5,2) and (38,10), the untyped `NULL`, a text, an
  integer and a decimal literal) at each kind's edge values (`Semantics.edges`:
  NULL, the zeros, NaN, the infinities, 2.7, -2.7 and 2.5, each integer type's
  limits, 16777217 and 2^53 + 1, a `DECIMAL(38,0)`'s largest and a
  `DECIMAL(38,38)`'s smallest, the first and last `DATE` and `TIMESTAMP`, a few
  bytes, the empty string and text that is almost a value), to each of the eight
  types a CAST takes by name, to `DECIMAL(10,2)`, and to `BINARY`, which it
  does not take.
- `comparisons.txt`, `branches.txt`, `arithmetic.txt`: the coercion tables,
  one per family of the rules that decide where two types meet, read off the
  plan `LogicalBuilder.build` binds over one-column tables, with no data. A row
  is an ordered pair of the same 15 kinds of operand (a text literal is one
  the other operand's type reads, so the cell shows the type rule) and a
  column a construct: `=`, `<`, `BETWEEN` (each operand once as the operand and
  once as a bound), `IN`, `NULLIF` and a `CASE` switch, whose cell is the type
  the operands meet as (`Analyzer.unify`); a `CASE`'s `THEN` and `ELSE`,
  `COALESCE`, `IF`, `GREATEST`, `LEAST`, `LAG`'s value and default and a
  `UNION` column, whose cell is the result's type (`Analyzer.branches`); and
  `+ - * / %` and `MOD`, the result's type (`Analyzer.arithmetic`). A refusal
  is a code (the first hex digits of its message's digest, so a code does not
  move when another rule changes) listed once under its table, with the
  construct's own name written `<construct>`, so one rule is one code in every
  column. `semantics_tables_test` holds the families' properties: every construct of a
  family gives one cell per pair (arithmetic's operators but on a `DECIMAL`,
  whose type each declares as its own); a pair gives the same cell in either
  order, `THEN a ELSE b` as `THEN b ELSE a`; and two families give a pair the
  same cell but where a listed rule says otherwise, each with its decision (a
  `DECIMAL` beside a `FLOAT` or `DOUBLE` column compares but is refused in a
  branch and in arithmetic; arithmetic declares `Decimals.resultType` where a
  branch takes `Decimals.holding`; arithmetic is on numbers alone), or a held
  finding shows (`KnownFindings`: a comparison types an `INT` or `BIGINT`
  beside a `DECIMAL` as that `DECIMAL`, a branch as the `DECIMAL` that holds
  both), which fails the test once it no longer shows.
- `operators.txt`: the operators' value table (`OperatorTable`,
  plans/testing/29, W2). `= < + - * / %`, `||`, AND, OR, NOT, IS NULL, IN,
  BETWEEN (two shapes), LIKE and CASE over pairs of operand kinds the coercion
  tables admit (each type with itself, the numeric pairs that meet as another
  type, a column beside an integer, decimal, text and NULL literal), over the
  cross product of their edge values (a STRING's cut to ten texts, LIKE's
  patterns to fifteen): a table cut by kind pair, not by sampling values, so
  its diff stays readable. Where both operands are columns, each cell is
  written three ways, two columns, a column and a literal of the other's
  value, a literal and a column (the constant kernels beside the general
  ones), each checked three ways as the other tables are; forms the binder
  types alike must answer alike, and where it types a literal otherwise
  (beside a DECIMAL) the line gives each form's answer. Each answer is held,
  where a reference outside `Ops` is cheap, to one written in the test:
  exact integer and decimal arithmetic through `BigInteger` and `BigDecimal`
  under the result type the bound expression declares, IEEE arithmetic for a
  FLOAT and a DOUBLE, comparison through a total order, three-valued logic
  from its truth tables, a LIKE matcher. 12,458 lines: 11,592 cells held to a reference; 814 no reference reaches, which were read by hand when the table was made.
  `theOperatorTableHoldsMostCellsToAReference` holds the counts; the cells no
  reference reaches (a BIGINT or a FLOAT beside a DOUBLE, a DOUBLE beside a
  DECIMAL, a decimal literal beside a DOUBLE) were read by a person
  (decision 1 (a)). With the INT and BIGINT kernel for a column compared with a constant reading `<` as `<=`, it fails in 31 cells, where the column-and-literal form's two paths disagree; a kernel wrong on both paths meets the reference.
- `functions-text.txt`, `functions-math.txt`, `functions-flow.txt`: the
  function sweep (`FunctionSweep`). Every function `FunctionCatalog` binds as a
  call, at each arity it takes (a variadic one at one, two and three
  arguments, and with none where it takes none), each argument run over the 15
  kinds at their edge values (a text function also over a sharp s, a dotted
  capital I and a character outside the Basic Multilingual Plane; a flow
  function over the first five of each kind), the others at a typical value;
  and the two-argument numeric functions (`POWER`, `ATAN2`, `LOG`, `MOD`,
  `ROUND` and `TRUNC` at a scale, `SUBSTRING`'s position and length) over every
  pair of a small edge set. A NULL that no NULL argument explains must be
  explained by the entry's NULL rule or its domain, which the cell names (`DOUBLE
  NULL (a number below zero)`), and a run-time error must be one the entry
  declares, in `ExprParity`'s owned set and `CleanRejection.DataErrors`;
  either failing fails the test. A DOUBLE of an exponential, a logarithm, a power
  or a trigonometric function is shown to 15 significant digits, marked `~`,
  since Java's `Math` may round its last bit otherwise on another platform.
- `names.txt`: the table of names (`NameTable`, plans/testing/28). Small
  statements over `t(a, b, s, f)` and `u(a, c)`, whose every value is one
  column's alone, so a row shows which column each name read; each with the
  views it reads (`TaskDag.viewsRead`) and its columns and rows, sorted unless
  it orders them, or its refusal. Groups: a column unqualified, qualified by its
  table or alias, ambiguous and unknown; names that differ only by case, quoted
  and not; an output name in ORDER BY (the output column first) and in GROUP BY
  and HAVING (the input's); ORDER BY a name against a position; a star,
  qualified, with an alias, over a join; a CTE's name, the table of that name in
  its own body and before it, a nested WITH's, a name defined twice, a
  recursive CTE; two columns of one name, ambiguous by name and each itself by
  star and position; and the expressions a GROUP BY key matches, NaN and the
  zeros included. Two lines are findings held for the user, each under a
  comment saying so: GROUP BY an output name (plans/testing/11) and an alias
  after a qualified star, which is dropped (plans/testing/12, C1).
- `config_keys.txt`: every key a directory job's config files take
  (`ConfigKeyTable`, plans/testing/30 W8), from the loader's own lists
  (`InputFilePath.ConfigKeys` and `optionKeys`, `OutputFilePath.ConfigKeys`
  and `optionKeys`), under `config.json`, a CSV and a parquet input's
  options, `output.json`, and a CSV and a parquet output's options: each key
  given values of each JSON type (a string, a number, a boolean, out of range,
  of the wrong type), and what `DirectoryJobLoader` loads each as or its
  refusal in its words; a key of the other format is refused too. A key the
  lists hold and `ConfigKeyTable.Probes` gives no values fails the generation.
  `semantics_tables_test` also holds that a job test names each key in quotes
  (`DirectoryJobLoaderTest.eachConfigKeyDoesWhatItSays` reads the four none
  named: `inferSchema`, `binaryAsString`, `lineEnding`,
  `parquet_write_parallelism`), that README's options table names every
  option key, and that its paragraph on strict config files names every
  config key.
- `calcite.txt`: Apache Calcite's operator checks as data (`CalciteChecks`,
  [plans/testing/34](../plans/testing/34-more-outside-corpora.md), W4,
  decision 3 (a)), a second source for the sweep's cells written outside the
  engine. Each check of `SqlOperatorTest` (tag calcite-1.42.0, Apache License
  2.0, `calcite/LICENSE` and `calcite/NOTICE`) that a test method on Calcite's
  standard fixture writes with literal arguments (`checkScalar`,
  `checkScalarExact`, `checkScalarApprox`, `checkString`, `checkBoolean`,
  `checkNull`) was extracted once, offline, from the Java source read as text
  by a script that never compiled or ran it (1,904 of them; 2,135 checks of
  another library, conformance or parser and 162 with an argument no literal
  left out), and kept where its expression parses under the engine's grammar
  and reads neither RAND nor the clock (1,520; 365 do not parse). A line is the
  expression, Calcite's type and value, the engine's answer to `SELECT
  <expression>` on both paths, and the verdict: `same` 406, `same value` 23
  (Calcite's value in the engine's type, a number with a point a DOUBLE here),
  `refused` 1,081 (most a function the engine has not), `fails` 2 and
  `differs` 8, each cited by the check's line and method. Of the ten, two
  differ by a rule of the ledger (`sqrt(-1)` NULL, `math-domain-null`; text
  with spaces around `true`, `bool-text`) and eight are held for the user
  ([gotchas](gotchas.md#what-calcites-operator-checks-held-out-2026-11-15-held-for-the-user)).
  The table is regenerated from its own lines, so an answer of the engine's
  that moves shows in the diff; `bazel run //src/test/scala/com/transformer/sql/plan:calcite_checks
  -- <checks.tsv>` writes it from an extraction anew.
- `aggregates.txt`, `windows.txt`: the aggregate sweep (`AggregateSweep`). Every
  aggregate over a column of each type at each data set that decides its answer
  (none, all NULL, one value, duplicates beside a NULL, NaN among numbers, both
  zeros, sums past a `BIGINT`'s and a `DECIMAL(38,s)`'s range and back), with
  `DISTINCT` where it takes it (one refusal line where it does not), and where
  the catalog says it runs as a window function over the whole partition, a
  `ROWS` frame and a `RANGE` frame; the ranking and offset functions over the
  same data. Each query runs through `SqlEngine` over one partition and over one
  row per partition in batches of one, which must agree (a statistic's DOUBLE to
  twelve significant digits, since it merges its partial sums in the order the
  layout gives); each NULL is explained by its entry over the rows that reach
  it, and each error declared.

A line is the expression, the operand's kind and value, and after `->` the
cell: the result's type and value as an slt exact column prints it (a `STRING`
quoted, so its spaces show), `bind error:` and the message where the query is
refused before it runs, or `run error:` and the message where it fails on the
value. `(any)` stands for every value of a kind where the refusal does not
depend on the value. A column's cell is the same from `Expr.eval` on a row, from
`Expr.evalVec` on a batch of that row and from `evalVec` on a batch of every
value of the column at once; where they differ the cell says the paths disagree
and the test fails. Every error a cell shows must be clean by `CleanRejection`'s
rule, a bind error naming what the SQL says and a run error one of its
`DataErrors`, so a cell that exposes a run-time error the oracles do not know
fails the test (the cast matrix's first generation found the DATE cast's advice
missing from `DataErrors`). The tables read no layout, zone or locale, so they
are the same under every whole-suite configuration.

**Updating.** A commit that changes a rule regenerates its tables in the same
commit, and the diff is the review: every cell the rule reaches, and no other.

```bash
bazel run //src/test/scala/com/transformer/sql/plan:semantics_tables -- --update
# Without --update it prints each table's diff against its file.
```

The first generation of each table is reviewed cell by cell against the README
and the ledger, never accepted wholesale. Hand-picked cells of each table also
run as sqllogictest records under `src/test/slt/semantics/` (`casts.test`,
`coercions.test`, whose column types are the coercion tables' cells,
`functions.test` and `aggregates.test`), so
the same answers hold through the whole engine, under every verification mode
and through the plan's round trip as SQL.

## Property-based testing (fuzz)

`src/test/scala/com/transformer/fuzz/` holds a small hand-rolled property-based
testing harness (no new dependency — PBT by hand is the point, same as the SQL
engine). Every property carries a **coverage guard** alongside it — a test that
asserts the generator still reaches the shapes the property targets, and that the
oracle still has something to check. A green property over a corpus that stopped
generating the interesting case is the failure mode these guard against, and it
has happened here three times: a mis-mapped weight table gutted the null-density
distribution (`generatedCorpusCoversTheInterestingShapes`); `MIN`/`MAX` over a
Boolean column was gated out of the generator around an engine bug and had to be
asserted back in; and the float value pools were all-finite, so the
layout-differential properties could not produce the `NaN` that made `MIN`/`MAX`
order-, fan-out- and flush-order-dependent — the shape was generated all along,
the value never was. The third is the one to remember when a property "already
covers" something: covering the SHAPE is not covering the VALUE, and a guard on
either half alone can pass over a corpus that tests nothing. The recipe for writing one is in
[extending.md](extending.md#add-a-metamorphic-relation). It is a `testonly`
`scala_library` named `fuzz` plus the
`expr_parity_fuzz_test`, `mode_differential_fuzz_test`, `metamorphic_fuzz_test`,
`sharded_mode_fuzz_test`, `dag_scheduler_fuzz_test`, `frontend_fuzz_test`,
`plan_roundtrip_fuzz_test`, `eet_fuzz_test`, `names_fuzz_test`, `forced_plan_fuzz_test`, `sharded_forced_plan_fuzz_test`,
`join_truth_fuzz_test`, `parquet_fuzz_test`, `parquet_pushdown_fuzz_test`, `parquet_writer_fuzz_test`, `csv_fuzz_test` and
`sort_parity_fuzz_test` targets, `row_oracle_test` for the comparator they
share, `sort_key_order_test` for the typed order a sort compares by, and
`props_test` for the runner's replay of failing seeds. The pieces:

- `Rng` — seeded, splittable random source over `java.util.SplittableRandom`.
  The top-level seed is the repro key; iteration `i` uses seed `base + i`.
- `Props.forAll` — the property runner. Loops a seed budget (overridable
  per-property via the `count` argument / `Props.seedCountOr`, or
  `Props.seedShareOr`, which gives a property whose case runs the engine
  about `share` times as often as its class's cheap ones that share of a
  campaign's count, so each takes about the same time: plans/testing/29's
  merges, pivots and sharded key equality; each of plans/testing/29's
  properties, and `fuzzModeDifferential` and both `fuzzModeAgreement`s,
  counts its cases in a `CaseTally` printed when it ends, pass or fail, as
  `[<name>] tally: ...`: held, refused by the reason's first words, nothing
  to check, and the shapes it reached, so a campaign's or a probe's log
  gives at its own count what a guard gives at its block), generates a
  value, runs the property, and on the first failure greedily **shrinks** to a
  minimal counterexample before failing the JUnit test with the seed. Before
  the block it replays the property's lines of **`regressions.seeds`**
  (`src/test/scala/com/transformer/fuzz/`, a resource of the `fuzz`
  library): a seed a campaign found failing, its property's name as `forAll`
  names it and the seed, which `tools/checks/checks` appends when a campaign
  fails ([The opt-in checks](#the-opt-in-checks)). So a defect a night found
  fails every run, the default suite's included, until it is fixed; the
  commit that distils the seed into a named regression test removes its line
  (docs/conventions.md). A failure at a replayed seed says it came from the
  file; a line that is not a name and a whole number fails every property
  (`fuzz/props_test`).
- `Shrinker` — integrated, strictly-decreasing shrink combinators plus the
  `Expr`-tree shrinker (collapse to a child, replace with a literal / NULL,
  drop CASE branches / IN items / variadic args, recurse into children) and the
  `QueryCase` shrinker (drop dataset rows, drop a trailing unreferenced column,
  strip query clauses, drop a projection / aggregate / GROUP BY key, simplify a
  contained expression).
- `RowOracle` — the scalar `normalize` / `scalarEquals` lifted from
  `ExprBatchTest` (NaN-aware so two NaNs count as agreement), plus
  `multisetEquals` for whole-row, order-insensitive comparison with a tolerance
  on `Double` columns only (see [gotchas.md](gotchas.md)). Equality is the
  engine's `=`, not the JVM's: a byte array compares and hashes by content
  (Scala's `==` on arrays is identity), a decimal by value whatever its scale
  (`compareTo`, matching plan 02's `Ops.eq`; spill and the GROUP BY read-back
  legitimately respell `1.5` as `1.50`), and a DATE or TIMESTAMP as the
  `LocalDate` / `Instant` both paths box, with no conversion from an epoch
  count. `row_oracle_test` pins each and holds `scalarEquals` to `Ops.eq` on
  every non-float type. `identical` is the stricter equality the file-format
  oracles use, since a file read back must give each value as it was written:
  a decimal by value and scale, a float by `compare`, bytes by content, and a
  box of the same class.
- `ExprGen` — generates a random `ColumnarBatch` + a typed `Expr`, **type-correct
  and total by construction but where its own values fail** (asserts its own
  `dataType` invariant; excludes `RAND()`; a tree fails only where a value
  does, an `ArithmeticException` or one of `CleanRejection.DataErrors`, which
  `ExprParity.owned` lets through). Since plans/testing/15 W7 it draws the
  CASTs that can fail on purpose (`genFailingCast`): text read as any type but
  INT and STRING, a FLOAT or DOUBLE read as an integer or as a DECIMAL the
  query writes, and a DATE read as a TIMESTAMP over the dates past its range,
  which DATE and TIMESTAMP values take on 10% of draws with the ends of their
  ranges and years 1 and before (`DataGen.DateEdges`, `TimestampEdges`); a
  CAST of text to INT stays the guarded shapes' alone. A `ROUND` / `TRUNC` scale and a `SUBSTRING` position
  or length is a small literal, a NULL or any INT or BIGINT subtree
  (`integerArg`), so a NULL one, which answers NULL, and one past a string's
  end or a double's digits both reach the two paths; NULL ones were excluded
  while they threw a `NullPointerException`
  ([plans/robustness/11](../plans/robustness/11-functions-bind-over-arguments-they-cannot-take.md)).
  Columns and
  expressions take all ten of the engine's value types (`GenTypes`, DECIMAL at
  `DECIMAL(9,2)`, `(18,4)` and `(38,18)`, one per parquet layout, drawn as one
  type with `pick`). A type takes part in what the engine gives it: a DATE or
  TIMESTAMP meets only its own type, only a STRING is read as text (`||`,
  `CONCAT` and the string functions take strings, which every other type but a
  BINARY reaches through a CAST to STRING), and there is no arithmetic on a
  DATE, TIMESTAMP or BINARY; comparisons, `IN`, `IS
  NULL`, the conditional functions and the total CASTs take all four. A DECIMAL
  also takes `ABS`, negation and arithmetic (`genDecimalArith`), built as the
  binder builds it: each side a decimal leaf, an INT or BIGINT leaf under a CAST
  to the DECIMAL its every value fits, or a number as the decimal of its digits,
  the node declared as `Decimals.resultType` says, and sides drawn for the
  operator so that type holds every answer they can give (`holdsEveryAnswer`),
  and so does the narrower `target` an answer is then cast to (a CAST between
  DECIMALs rounds and fails past the target's integer digits), so no answer
  overflows; sides that do not fit are drawn
  again, and then are two small numbers. A CAST into a DECIMAL draws only the
  sources whose integer part the target holds. Their pools hold the values each
  type's comparison gets wrong: two empty arrays and two `01 02`s (every draw is
  a fresh array, so equal content never shares an object), byte pairs one high
  bit apart, one decimal at several scales and pairs of one double, dates
  either side of the epoch and around a leap day and the 2024 DST changes, and
  instants a microsecond apart. `typeCoverage` reports what a case feeds a
  comparison of each, for the per-type guards.
  Float and double leaves draw `NaN`, `±Infinity` and `-0.0` a quarter of the
  time, and those operands reach ordering comparisons and `IN` lists like any
  other — all three were held out while `eval` and `evalVec` disagreed on them
  (see [gotchas.md](gotchas.md)), and `specialValueCoverage` now reports what a
  generated case actually feeds to each so the guard can assert the shapes AND
  the values are reached.
- `TextPool` — the text past ASCII every SQL corpus draws (plans/testing/15,
  W2), one pool shared by `DataGen`, `MetaQueryGen`, `ExprGen` and
  `SqlTextGen`'s catalog, written as code points: an e acute and a u umlaut
  (two UTF-8 bytes), a sharp s, a dotted capital I and the ligature fi (whose
  full case maps are two characters), a dotless i beside `I` and `i`, `e` with a
  combining acute accent, a no-break space, a tab and an em space (spaces
  `TRIM` keeps), U+E000 and U+FFFD beside characters past U+FFFF (where UTF-16
  and code point order part), and fullwidth `A` and `a`, each class beside the
  ASCII neighbours it is easy to confuse with (`TextClass`, `Values`), and LIKE
  patterns over them (`Patterns`). No half surrogate pair, which spill and
  `CsvWriter` cannot write. A string column takes a slice of it on 35% of
  `DataGen` and `MetaQueryGen` columns and two tables in five of the frontend
  catalog; a string literal or pattern draws from it a quarter to a third of
  the time. `Tally` counts each class at each string site (`LENGTH`,
  `SUBSTRING`, `UPPER`, `LOWER`, `LIKE`, `ILIKE`, ORDER BY, GROUP BY,
  `MIN`/`MAX`) for the three `textReachesEveryStringSite` guards.
- `oracle/ExprParity.check` — the eval-vs-`evalVec` property (same normalized
  value, both NULL, or both throw the same exception class, or both fail on a
  value the tree's own data causes, which the two paths may meet in different
  orders).
- `DataGen` — generates an in-memory `Dataset` (narrow value domains so GROUP BY
  / DISTINCT keys collide; tunable NULL density; 0-row / 1-row boundaries) plus
  `reshape` / `singlePartition` / `evenPartitions` / `withEmptyPartitions` that
  rebuild the same logical rows as a `MaterializedView` under a chosen
  partition/batch layout. A quarter of `Float`/`Double` columns additionally draw
  from `SpecialDoubles` — `NaN`, `-0.0`, `±Infinity`, a prefix of the pool so
  `NaN` is always present when specials are on at all. That widening is what
  makes the layout-differential properties able to see `MIN`/`MAX` over a
  `NaN`-carrying column, which was order-, fan-out- and flush-order-dependent
  while the corpus was all-finite (see [gotchas.md](gotchas.md)).
  `withSpecialDoubles` is shared with `MetaQueryGen.payloadDomain`: the
  metamorphic and sharded fuzzers build their relations from their own value
  pool and never call `DataGen.generate`, so widening this one alone would have
  left the aggregate-decomposition relation on finite inputs. Columns take all
  ten value types (`ColumnTypes` is `ExprGen.GenTypes`, drawn with `pick`):
  DATE, TIMESTAMP and BINARY columns take slices of `ExprGen`'s pools, so the
  pairs that sit side by side there (bytes of one content, bytes one high bit
  apart, instants under a millisecond apart) collide as keys, and every BINARY
  cell is its own array (`fresh`). A DECIMAL column draws from
  `DecimalPools`, which holds one value at several scales, at
  `DECIMAL(38,18)` two values of one double, and side by side values a DOUBLE
  adds wrong (`0.1`, `0.2`), so a `SUM`, `AVG` or arithmetic computed through
  `doubleValue` would be off and would move with the layout. All of them are
  small. A dataset at the edges (`Edges`, 40% of them, drawn from a stream of
  its own so the rest are the datasets they were; plans/testing/15 W7) adds
  each INT, BIGINT, DECIMAL, DATE and TIMESTAMP column's edges on 70% of its
  columns: an integer at and one inside its limits, a decimal's largest value
  and its negation, the first and last DATE and TIMESTAMP and years 1 and
  1900, where arithmetic, a SUM, a CAST and a spill fail on the data; and on
  any dataset 12% of string columns hold `Edges.CastText`, text a CAST reads
  as some types and not others. Floats take no edges: a float SUM near the
  end of its range differs with row order. `valueTags` names the value pairs
  a column holds (`ValueTag`), the vocabulary every type guard asserts with.
- `QueryGen` — generates a single-table `SELECT` (projection, WHERE, GROUP BY +
  aggregates, HAVING, DISTINCT, ORDER BY, LIMIT, OFFSET) as a structured `GenQuery`
  rendered to SQL by `SqlRender`. A query that binds also runs, but where its
  data makes it fail: a dataset at the edges, a float read as an integer
  unguarded (30% of those CASTs; the rest stay `CASE WHEN ABS(x) < 1e9`), and
  a column's text read as another type under an IN, in a comparison and in a
  SUM, MIN or MAX (`genTextCast`, `genCastIn`; never of a literal, which the
  binder would fold and fail at bind time); `GenQuery.movableFailure` says
  whether its WHERE can fail (`QueryGen.mayFail`), the one place decision 1
  lets the modes part on whether it fails. It is **paren-free** — expressions
  rely on operator precedence. That was
  forced when the SQL frontend rejected grouping parentheses; the binder accepts
  them now, so emitting them is an open widening opportunity rather than a
  constraint (see [gotchas.md](gotchas.md)). Decimal arithmetic already takes
  the parentheses its shape needs, so its text reparses to exactly its tree (a
  regrouped reparse could join an integer column and a number into a DOUBLE,
  which the binder refuses beside a DECIMAL), and so do a unary minus, written
  `-(x)` since two signs in a row do not parse, and a `NOT` over anything but
  a leaf, written `NOT (...)` since the parser hangs a second `NOT` on a
  comparison's left side; `QueryGen` and `MetaQueryGen` draw both, a negation
  of any value and a `NOT` over an AND or an OR (plans/testing/15 W6).
  Excludes `RAND()` and the clock functions, and draws every other function
  `FunctionCatalog` binds as a call (`CalledFunctions`, plans/testing/15 W3):
  the functions of numbers that answer a DOUBLE (the math functions, `POWER`,
  two-argument `LOG`, `ATAN2`, `PI`, `E` and `RAND` with a literal seed,
  `genMathCall`), each number argument at its domain's edges (0, 1, -1, 2, -2, a
  fraction either way of zero, -0.0, NaN, the infinities: `MathEdges`) as
  often as a subtree, so the arguments `SQRT`, `LN`, `LOG`, `ASIN`, `ACOS` and
  `POWER` answer NULL over reach every layout; `SIGN` over an integer or
  decimal leaf or a float guarded to its finite values (its NaN is an error);
  `MOD` written as a call; `TRUNC` beside `ROUND`; and `GREATEST` and `LEAST`
  over every value type. A `ROUND` scale or a `SUBSTRING`
  position or length is a small literal, a NULL or an INT or BIGINT leaf
  (`integerArg`; a leaf, since a computed node's type is a hint), and `||` and
  `CONCAT` join strings. `TRIM` is drawn beside `UPPER` and `LOWER`, over a pool
  that holds `a` with a space at either end and a lone space. An `IN` list
  takes a column of any type but BOOLEAN, FLOAT and DOUBLE included, whose items
  are now and then NaN, -0.0 or an infinity (`CAST('NaN' AS DOUBLE)`, `-0.0`)
  or another column of the type. `LIMIT` and `OFFSET` are emitted
  only over a **total** ORDER BY (every output column an order key, so rows tied
  at a cutoff are identical rows and the kept slice is layout-independent); the
  soundness condition is checked in `render`, so a shrink that drops an order key
  drops the `LIMIT` and `OFFSET` with it rather than manufacturing a false
  counterexample. A top-n shape gets an `OFFSET` half the time (beside its
  `LIMIT`, or alone), weighted to the small skips that land inside the small
  generated results; the draw comes after every other draw for the query, so
  non-top-n seeds are the queries they always were. Every ORDER BY key gets an
  explicit `NULLS FIRST` / `NULLS LAST` half the time, drawn last of all for the
  same reason. Over the four types `DataGen` added, its existing shapes reach
  them as they come (ORDER BY and GROUP BY keys, `MIN`/`MAX`, `COUNT`,
  decimal `SUM`/`AVG`, top-n); literals render as `DATE '...'`,
  `TIMESTAMP '... .ffffff'` and, for a decimal, the number itself, which the
  analyzer widens to the decimal it meets, so only a value a double holds
  exactly is drawn (`SqlRender.writesExactly`). A BINARY has no literal at all
  and no CAST, so its NULL is the untyped `NULL`, as a DECIMAL's is (the
  generators' decimal shapes expect a NULL that takes the type it meets), and
  a HAVING never compares a BINARY key. A decimal-valued argument takes
  `COALESCE` / `IF` / `NULLIF` / `CASE` / `ABS` and arithmetic, which reaches a
  projection, a filter (compared with a decimal) and a `SUM`/`AVG` argument.
  Decimal arithmetic is anchored on a DECIMAL column (`genDecimalArith`): one
  side is a DECIMAL column or arithmetic over one, the other that, a number, an
  integer leaf or NULL, because SQL reads a number as a DOUBLE until it meets a
  DECIMAL, so `ABS(1.0)` beside one is a DOUBLE the binder refuses (in a
  branch list too: a numbers-only `COALESCE(0.1)` beside a DECIMAL, which the
  generator does not avoid, is the binder's refusal of 0.11% of the corpus's
  queries over 20000 seeds).
  Decimal arithmetic also sits beside a value of another DECIMAL type in a
  `COALESCE`, `IF` or `CASE` (`genDecimalBranches`, also a `SUM`/`AVG`
  argument), the shape that was gated out of every branch until
  [plans/robustness/09](../plans/robustness/09-branch-result-types.md) landed:
  a product or a quotient beside the narrowest decimal column, half the time a
  column by a number whose digits do not cancel (`QueryGen.UnevenNumbers`)
  under a condition that takes it wherever the column has a value, since
  conditionals drawn independently answer with their first value and a
  `COALESCE(c, c * x)` reaches its product only where `c`, and so the
  product, is NULL. Predicates
  and projected values take the four types too: a DATE or TIMESTAMP is compared
  with its own type (the literal side is now and then the quoted ISO string a
  user writes, `d = '2024-02-29'`, which the binder reads as the type it meets),
  a DECIMAL with a decimal expression or an integer column or literal (never
  anything that can be a FLOAT or DOUBLE, whose `NaN` the widening CAST refuses
  by design, so not an integer EXPRESSION either, whose type is only a hint
  here), and a BINARY with a BINARY; IN lists over each (a BINARY's items are
  BINARY columns); `IS NULL` and projected items over every type, with a text
  CAST or CONCAT never reading a BINARY.
- `oracle/ModeDifferential.check` — the mode-differential property: one
  `(data, query)` must produce the same result multiset under spill on/off,
  metrics on/off, and every partition/batch layout, and stay sorted when the
  query has ORDER BY — the primary key's non-NULL values monotonic and its
  NULLs together at the end the key places them. A query that fails on its
  data (`CleanRejection.isDataError`, whether planning met it, a global
  aggregate running as it is planned, or the drain did: `RelEngine.answer`)
  must fail in every mode, and one that answers must answer alike, but where
  a WHERE condition that can fail is there to move (decision 1 of
  plans/testing/15); which failure each mode reports is not compared.
- `MetaQueryGen` — the multi-relation generator (the metamorphic fuzzers' query
  source). A `RelEnv` of 2–6 base relations sharing one narrow join-key
  type/domain (four or more hold ten rows at most), plus a `MetaQuery` AST: a
  left-deep `FromClause` of up to three tables, or six over small relations
  (joins of every kind incl. self-joins), a WHERE, a `QueryCore` that is a
  `ProjectCore` or an `AggCore`, an optional `setOp` `UNION`/`UNION ALL` arm,
  optional `ctes` (incl. the referenced-twice/materialized shape), and optional
  window items. The FROM is written three ways (`JoinStyle`): `JOIN ... ON`,
  most on an equality with a table before, now and then two, and at most one
  join on no equality at all (`genPairingOn`, which the engine pairs row by
  row); or a comma list or `CROSS JOIN`s, inner joins whose equalities make a
  random spanning tree over the tables and sit in the WHERE beside the query's
  own predicate (in parentheses), so a table's equalities may all be with
  tables after it and `JoinOrder` reorders the run. A join is not added once
  the rows the FROM pairs would pass about 2000. A CTE may read a CTE defined
  before it, and a UNION's arms are either two bare key columns or any core
  over any FROM beside the same core with a WHERE of its own. Windows take
  ROWS frames with offsets either side and RANGE frames with offsets over a
  single number key (`QueryGen.genFrame`; a RANGE frame's frames are sets of
  values, so it stays tie-insensitive and reaches the mode-agreement oracle),
  `LAG` and `LEAD` with an offset and a default, `ABS` or `UPPER` of a column
  as an argument, and an expression of a column (`ABS`, `+ 1`, `UPPER`,
  `LENGTH`) as a PARTITION BY or ORDER BY key. An environment at the edges
  (`DataGen.Edges`, plans/testing/15 W7) gives its key and payload columns
  their types' edges, and an `EdgeCall` (`c + 1` or `ABS(c)` of an integer, a
  CAST of a DECIMAL to one integer digit fewer, of a DATE to a TIMESTAMP)
  reads a column on both sides of a join's equality, as a projection, as an
  aggregate's argument and a GROUP BY key, and as a window's key or argument,
  so a failure on the data is raised inside each; `MetaQuery.movableFailure`
  says whether a WHERE or ON condition of any arm or CTE can fail. Emits
  scope-/type-correct, paren-free (same widening opportunity as `QueryGen`
  above, and the same parentheses on decimal arithmetic) SQL (the table
  qualifier rides in
  `ColRefExpr.name`; reuses `QueryGen.AggSpec` + `SqlRender`). Also `NoRecCase`
  (a single relation + a predicate). Derived-table subqueries in FROM are
  unsupported by the binder, so the generator never emits them — the TLP CTE
  wrapper supplies output-level partitioning without them. Relations take all
  ten value types as payload (`PayloadTypes`) and as the join key (`KeyTypes`):
  a DATE or TIMESTAMP key reaches the `LongHashMap` fast path INT and BIGINT
  take, a BINARY or DECIMAL key the object codecs, grace-hash spill buckets and
  shard routing that plan 02 made agree with `=`, a FLOAT or DOUBLE key draws
  from `FloatKeyPool`, whose neighbours are NaN, -0.0 and 0.0, so a hash join
  and a GROUP BY meet the keys `=` calls equal and their bits do not, and a
  BOOLEAN key has its two values. Group keys are bare columns of any type,
  floats included. The four types' domains are 2-4 neighbours of `ExprGen`'s
  pools (`DataGen.DecimalPools` for a decimal), every BINARY cell its own array.
  Predicates compare them as `QueryGen`'s do (a DATE / TIMESTAMP / BINARY with
  its own type, a DECIMAL with decimals and integer leaves, and decimal
  arithmetic anchored and gated as `QueryGen`'s is), and they are TLP partition
  keys: compared with a literal, or for a BINARY, which has none, with another
  BINARY output column. A SUM or AVG of a DECIMAL is typed as the engine types
  it (`AggExprSum` / `AggExprAvg.resultType`), so it is a TLP key too. A FLOAT
  or DOUBLE output column is a TLP key like any other, compared now and then
  with `CAST('NaN' AS DOUBLE)`, `-0.0` or an infinity (`floatSpecialLiteral`).
- `MetaQueryGen` draws the catalog's functions too (plans/testing/15 W3): the
  DOUBLE functions at their domains' edges, `SIGN`, `MOD`, `GREATEST`, `LEAST`,
  `NULLIF`, `IF` and the rounding functions in values, and a math function of
  a numeric column (`genDomainCall`) as a projected column and as a GROUP BY
  key. A call of a catalog function whose result is one type whatever its
  arguments (`Result.Fixed`) binds to that type, so it is type-reliable and a
  TLP partition key: the rows its domain answers NULL over land in `p IS NULL`'s
  partition and in a group of their own.
- `oracle/CatalogNulls.check` — every call of a catalog function, evaluated on
  every row, answers NULL where and only where its entry's NULL rule or domain
  explains a NULL (`FunctionCatalog.Entry.explainsNull`), read off the registry
  rather than the engine, so a function that answers NaN where its domain says
  NULL, in every layout alike, fails it where no relation can. A row where an
  argument or the call fails is skipped. Run over `ExprGen`'s trees and over
  `QueryGen`'s queries, bound and evaluated over their data.
- `oracle/RelEngine` — shared engine-run helpers for the metamorphic oracles
  (run a SQL string against a catalog, collect rows, scalar reads) plus the
  `Verdict` ADT (`Held` / `Skipped` / `Rejected`). A bind/plan rejection of the
  generator's own SQL is counted toward the bind-reject rate, never a finding.
- `oracle/Tlp.check` — output-level TLP: `WITH [cte defs,] q AS (<body>) SELECT *
  FROM q [WHERE <partition>]`, run for all four partition variants
  (`p` / `NOT p` / `p IS NULL` / none) on ONE fixed single-partition layout, then
  asserting the three partition multisets reassemble the unpartitioned whole.
  Partitioning the OUTPUT keeps it sound for joins / aggregates / windows /
  unions / CTEs with no aggregate decomposition; the partition key is any
  type-reliable output column (a bare column, a group key, an aggregate, a
  window), FLOAT and DOUBLE included: a comparison of two non-NULL floats is TRUE
  or FALSE, so a `NaN` row lands in one partition. A partition that does not
  bind (a shrink dropped the column it reads) is `Rejected`, never a failure.
  A base that fails on its data checks nothing, since a partition's filter may
  skip the rows it fails on; where the base answers, a partition that fails is
  a finding unless a WHERE or ON condition that can fail is there to move
  (decision 1 of plans/testing/15).
  See [extending.md](extending.md#add-a-metamorphic-relation).
- `oracle/NoRec.check` — `COUNT(*) WHERE p == SUM(CASE WHEN p THEN 1 ELSE 0 END)`
  over a single relation, normalizing the empty-relation `SUM` NULL to 0.
  Where either side fails on its data it checks nothing: `p` is a WHERE
  condition on one side, which the optimizer may split and reorder.
- `MetaQueryGen` also emits a **top-n** shape: a bare, type-reliable
  projection with `ORDER BY` over every one of its columns plus a `LIMIT`, an
  `OFFSET`, or both (the `OFFSET` draw is `QueryGen.withOffset`, shared), and
  half the time an explicit `NULLS FIRST` / `NULLS LAST` on every key, so rows
  tied at a cutoff are identical rows (or -0.0 beside 0.0 in a float key, which
  `RowOracle` compares as equal) and the kept multiset survives every
  layout, build-side swap, and each of TLP's four executions. The keys are DERIVED
  (`MetaQuery.totalOrderKeys`), not stored, so a shrink that drops a projection
  item shrinks the order with it and a shrink that breaks totality drops the
  `LIMIT` instead of manufacturing a false counterexample. `ORDER BY` names the
  SOURCE columns, not the output aliases — see the binding rules in
  [gotchas.md](gotchas.md) — which is also why `DISTINCT`, windowed, aggregate and
  `UNION` shapes get no `LIMIT` or `OFFSET`.
- `oracle/JoinCommutativity.check` — `A <kind> JOIN B ON p` ≡
  `B <flipped kind> JOIN A ON p` (INNER/FULL unchanged, LEFT↔RIGHT). Rewrites
  only the FROM clause's first join and reuses the SELECT list / WHERE /
  GROUP BY verbatim, which is sound because every generated reference is
  alias-qualified and aliases travel with their leaves. The only relation that
  varies which side of a join the planner builds. Skipped for a join-free or
  windowed query. A comma list or `CROSS JOIN`s keep their style, so the
  swapped query meets `JoinOrder` in another written order. Both must fail on
  their data or neither, but where a WHERE or ON condition that can fail is
  there to move.
- `oracle/AggDecomposition.check` — one-shot aggregation ≡ group-then-
  re-aggregate (`SELECT MIN(v) FROM r` ≡
  `WITH g AS (SELECT k, MIN(v) AS m FROM r GROUP BY k) SELECT MIN(m) FROM g`),
  for `MIN`/`MAX` over any type, `COUNT(*)`/`COUNT(v)` re-aggregated with `SUM`,
  and `SUM` over integral and DECIMAL columns, which add exactly (a float `SUM`
  legitimately re-associates); the decimal one drives `DecimalSumState`'s merge
  and spill serde against the one-shot answer.
  Run in heap AND under spill: a global aggregate holds one state and never
  flushes, so an `AggState` serde defect is invisible until a grouped query
  spills and restores — exactly the shape of the `MinMaxState` Boolean-slot bug.
  Its grouped side runs over one partition of one batch, the three layouts
  `MetaModeDifferential` uses and spill at the case's threshold, so states
  merge across partitions and runs, into a state that took no value and of
  two that did (plans/testing/29, W4: over one partition of one batch alone,
  as before, no state merged, and spill folded one run into an empty map).
  `COUNT_IF` re-aggregates with `SUM`; `AVG` of integers and decimals and
  `VAR_SAMP`, `VAR_POP`, `STDDEV_SAMP` and `STDDEV_POP` of INT, BIGINT and
  DECIMAL, which keep exact sums and divide once, are checked a group at a
  time and over the whole relation, bit for bit, against one partition of
  one batch. It shares the aggregate states with what it checks, and holds
  their merges to the states that took the same rows in one piece.
  Over values at their types' edges a `SUM` can fail on its data: where the
  one-shot sum fails, so must the grouped one, whose last sum is the same exact
  total; where only the grouped one fails, a group's sum passed the type that
  the total did not, and the pair checks nothing.
- `oracle/MetaModeDifferential.check` — the multi-relation extension of
  `ModeDifferential` (the join paths: exchange insertion, build-side swap). Same
  result multiset across partition/batch layouts, metrics on/off, and spill;
  comparison tolerates `Double` columns only. Only multiset-stable shapes are
  checked: a TIE-SENSITIVE window (`ROW_NUMBER`, `LAG`/`LEAD`, a running
  aggregate) is layout-dependent and left to `Tlp` on a fixed layout, while
  `RANK`/`DENSE_RANK` and no-`ORDER BY` aggregate windows are layout-invariant
  and run here like any other shape — which is how `WindowExec`, and the sharded
  window path beneath it, get cross-layout coverage at all (see
  [gotchas.md](gotchas.md)). The spill mode runs for join queries too — it used to be
  skipped around the grace-hash join spill NPE, now fixed via positional spill
  column names (see [gotchas.md](gotchas.md) and plans/bugfixes/01). A query
  that fails on its data must fail in every mode, as `ModeDifferential`'s
  must, but where a WHERE or ON condition of any arm or CTE that can fail is
  there to move (`MetaQuery.movableFailure`).
- `JobDagGen` — generates a whole `DataJob` for the scheduler property: inputs
  (some unloadable, and in a quarter of cases one more that no task reads,
  unloadable half the time) plus an acyclic DAG of tasks, each rigged to succeed, fail in
  the worker, or fail a validation (or, for a share of the failing tasks with
  an output directory, fail while writing it or in a validation that overflows,
  `FailsWhileWriting` / `FailsInValidation`, reading the `poison` input), with per-task writer/spill/metrics knobs and
  optional validation-induced dependency edges. A `RunLayout` says where its runs
  land and when they run: a templated run directory (`runs/{{ iso_date }}` and
  two more), a templated partition per task output one to three segments deep,
  and one or two execution times — the second an hour later, a day later, or a
  day earlier (a backfill, written last but older). A `Corruption` names one
  way to damage the latest run's files, drawn among those the case can take.
  Half the cases draw `AdversarialStrings` for task names (each with its view
  embedded at the middle code point, so it is unique and both ends stay as
  drawn), for the message a `Fails` task throws through `JobCase.executor`, and
  for failing validations' names, a second one sometimes the first plus `!`.
  Those draws, the input no task reads, which failing tasks fail after they
  start writing, and the `FaultPlan` (three tenths of the cases: a run, a
  `Faults` arming and whether it stops the run over its own clean output) come
  from their own streams after the DAG's, so a seed's DAG is the one it always
  was. `generateCrash` gives every case a halting plan, for the crash campaign. Rendered
  to disk under a scratch root by `JobCase.build` at an execution time, and as a
  job directory by `JobCase.writeDirectoryJob`, through `JobFiles`, for the GUI
  to open. `Shrinker.jobCase` peels the task tail, drops a last input no task
  reads, drops edges, heals injected failures, shrinks input rows, and drops the second run, the templated run
  directory, each partition, the corruption and each adversarial string, then
  the fault, or makes it act over a fresh directory or at an earlier reach.
- `oracle/DagSchedule.check` — runs each of the generated job's runs on a
  watchdog thread and decides it against the DAG alone: per-task status (skip
  propagation is transitive and total), result completeness and order,
  dependency ordering by timestamp, `Skipped` tasks doing no work, skip reasons
  naming a real upstream, an injected failure recorded as its exact message,
  the job verdict (the tasks' alone, whatever the warnings say), the warnings
  (one per input that failed to load, in declared order, saying whether a task
  reads it, and no other), the on-disk `_run.json` (where the
  run's templated path renders) matching the in-memory status, the `job.json`
  manifest agreeing with the run, warnings included, and pointing at this
  run's record of every task, every task directory saying what it holds, and
  termination. A hung run fails with a thread dump — the
  pool-starvation detector. A run a `FaultPlan` names is first stopped by its
  fault (`verifyStopped`; in this JVM, or a child's halt with `crash`), then
  rerun clean and checked in full. `DagSchedule.run` hands the runs and their scratch
  directory to a follow-on check before deleting it.
- `oracle/Hydration.check` — reopens those runs as the GUI does, in a
  `JobSession` on the job directory, and holds what it rebuilds to the
  `JobResult`s, never to a second reading of the files. `view` decides from the
  case and the runs alone what a session at an execution time must show: which
  run (the picked one, else its own, else the newest on disk), and where each
  task comes from (`Source`: the record `job.json` points at, `job.json`'s entry
  when there is no record behind it, the newest record on disk when `job.json`
  does not name the task, or nothing), counting only records that name the
  task. A task rebuilt from a record must equal the `TaskResult` its writer
  returned; one rebuilt from the entry must equal it but for its failed
  validations' sample rows, with a reason and a run-log line when a record was
  expected; and the warnings must name each such task and a run directory
  missing its `job.json`. `checkRecordsRead` reads every record back through
  `TaskRunRecord.read` too, which is how an adversarial task name, which no
  directory job can carry, is held to its run. Then it applies the case's corruption and reopens the
  damaged tree, deciding what the sessions must show from a model of the damage
  (`corrupted`): a deleted record is gone and one cut short or with a tail is
  unreadable, a lost `job.json` drops its run, a repointed `runFile` names
  nothing, and swapped records trade writers while each directory keeps its
  own validation samples. The
  `Report` counts each adversarial string read back as written, by the path it
  took, for the guards.
- `SqlTextGen` — the frontend generator: SQL TEXT, where every generator
  above renders a typed AST and so can only write the grammar it knows. Its
  catalog is `t(a, b, s)` and `u(a, b)`, the one `UnsupportedClauses`' examples
  are written against, `t` with a column of each other type besides (`d`
  DECIMAL(9,2), `f` DOUBLE, `dt` DATE, `ts` TIMESTAMP, `bn` BINARY,
  plans/testing/15 W5), with small narrow-pool data that makes a clause change an
  answer (values repeat, NULLs sit beside values, strings differ only in case or
  hold `_` and its `!`-escaped spelling, rows of `t` miss `u`, and on two
  tables in five `s` also holds a slice of `TextPool`), plus fixed
  `ReferenceTables` for deterministic checks. Four modes: the clause table
  (`AllClauseCases`: every entry of `UnsupportedClauses.audits` with an example,
  read from `src/main` so the corpus cannot drift from the rejection pass, in
  every `Context` a query can sit in, and an expression-level entry's fragment —
  cut from its example by `fragmentOf` — at every `Position` an expression can
  sit in); honoured clauses (`HonouredTemplates`, each with its clause-free
  twin); equivalent spellings (`SpellingShapes`, each with a degenerate query
  that drops its subject); and mutation, which applies one of ten mutations
  (drop a token, duplicate a clause, swap a keyword, truncate, unbalance a
  parenthesis, a unicode identifier, a 10k-character literal, inject a token, a
  boundary literal, deep nesting) to a query from `QueryGen`, `MetaQueryGen`, the
  other modes, a typing query (a function, aggregate, CAST, UNION, branch list,
  condition in each place one sits, or `||` or `LIKE` over a column of any
  type, which `QueryGen` never writes) or
  a cast of text through each pooled operator. `Lexer` cuts text into tokens
  that render back exactly, for the mutations and `Shrinker.textCase`; it is not
  a parser, and nothing here depends on one.
- `oracle/CleanRejection.check` — the clean-rejection property: a text binds and
  runs to the last row, or fails at bind time with an `IllegalArgumentException`
  whose message names something the SQL says, or fails while running on a value
  (`DataErrors`). Anything else — an internal exception class, an internal
  marker in the message, a run-time failure that is not about a value — is a
  finding. Known defects (`CleanRejection.Defect`) are recognized from the
  throwable, never from the generator's intent. Every entry names its plan and
  carries a repro.
- `oracle/NoSilentDrop` — a clause the parser accepts is refused or changes the
  outcome. `checkEntry`: a clause-table splice must be refused at bind time,
  which reads no data, so the table is enumerated rather than sampled.
  `checkHonoured`: an honoured clause keeps its meaning in a context (the
  context answers the query's own top-level answer, through its effect on rows:
  the same, each twice, or the count), and a context that answers the clause-free
  query's answer is reported as dropping it; `observable` records whether the
  clause changed the answer at top level, which the guard requires on a share of
  seeds. `checkBeyond`: text the clause table cannot list must be refused, and
  as cleanly as `CleanRejection` requires of any rejection.
- `oracle/SyntaxEquivalence.check` — two spellings agree on column types and
  rows (`RowOracle.multisetEquals`); refusing one spelling and running the
  other is a disagreement. A case is observable when its answer differs from
  the shape's degenerate query, or, for a shape of spelling alone, holds two
  distinct rows. Known disagreements (`KnownDefects`) carry plans and repros,
  and one that holds only over some values names them (`onlyWhere`): the
  ILIKE shape over a letter whose capital and small forms are not one pair, a
  dotless i or a dotted capital I (plans/testing/15, finding F1). The shapes
  over `s` the pool reaches: `LENGTH` of `s`, of `UPPER(s)` and of `LOWER(s)`
  (a string keeps its length, decision 2), `SUBSTRING` parting `s` and
  joining it back, `SUBSTRING` to the end, LIKE `_` and `__` against a length
  of one and two, `MIN` and `MAX` against a window's `RANK` over `ORDER BY s`,
  GROUP BY against PARTITION BY, and ORDER BY a string with a `LIMIT`.
- `oracle/Eet` — value-preserving rewrites, EET's relation (OSDI 2024,
  plans/testing/16 W1), over a bound plan rather than any generator's AST, so
  it reaches every position the binder makes, for every generator and every
  slt script: `rewrite` draws up to three subexpressions (in a filter, a
  HAVING, a projection, a join condition, an aggregate's argument, a GROUP BY
  key, a window's argument, partition key or order key, or a CASE branch
  inside any of them) and wraps each in one of ten forms (`Eet.Forms`), whose
  unused branch is NULL, a column or literal of exactly the type, or a value
  that fails on every row it reads; `check` prints the plan (`PlanSql`), runs
  it and compares its rows with the query's. Never wrapped: a constant, which
  the binder reads where it stands (a ROUND's scale fixes its type, a number
  beside a DECIMAL is the decimal of its digits), and anything below an
  operator whose answer depends on the order its rows arrive in, a window two
  tied rows can get different values from or a LIMIT whose ORDER BY does not
  cover every output column (`frozen`); a query reading RAND() or the clock is
  not rewritten at all.
- `oracle/ForcedPlans` — forced plans, DQP's relation (SIGMOD 2024, plans/testing/16
  W2), with the two levers decision 2 chose, neither a seam in the optimizer:
  `permuted` writes the leading run of inner joins of a `MetaQuery`'s FROM (up
  to its first outer join, which stays as a barrier) in another order, each of
  the run's conditions on the first join that has every table it reads and `ON
  TRUE` where none does, every column keeping its alias, and `checkOrders` runs
  each order with the optimizer off and on; `respelled` rewrites every join of
  the optimized plan (`Spelling`: its key, `COALESCE(k, k)` on each side, each
  equality twice, or `CASE WHEN p THEN TRUE ELSE FALSE END`, which hides every
  key), its sides swapped and the columns put back above when a strategy says,
  and `checkStrategies` prints it and runs it as printed, spill on or off.
  `joinPaths` reads where each join runs off the physical plan (broadcast, in
  waves for a join that keeps unmatched build rows, per-shard, pairing, grace
  hash) and its codec off the metrics node the planner stamps
  (`HashJoinExec.IdxKeyCodecPath`).
- `oracle/JoinTruth` — known join answers, TQS's relation (SIGMOD 2023,
  plans/testing/16 W3): `genSplit` draws a wide table's split along its keys,
  a fact table `f(id, m, t, k1..)` and one to three dimensions `dj(kj, aj, sj,
  ..)`, a dimension keyed by the fact or by the dimension before it (a
  snowflake), with NULL keys, keys no dimension row has and dimension rows no
  fact keys; `genQuery` walks the keys from any table, each join INNER, LEFT,
  RIGHT or FULL, with a WHERE of comparisons of a column with a literal, IS
  NULL, AND, OR and NOT, and a projection or COUNT(*), COUNT, SUM, MIN and MAX
  grouped by a column. `expected` works each answer out from the tables
  alone, joins along keys by nested loops, padding a preserved side's
  unmatched rows with NULLs, the WHERE in three-valued logic, SUM in
  `BigInt`; kept to that much, as a second implementation of join semantics.
- `oracle/TypeCheck`, `oracle/WindowCrossCheck`, `oracle/Cert` — plans/testing/16
  W4's three small relations, folded into `metamorphic_fuzz_test`: the INT
  columns of a `MetaQueryGen` environment stored again as BIGINT and as
  DECIMAL(10,0) (`widened`), the wider answer read in the INT answer's types
  (TypeCheck); two windows of `t(id, g, h, k, d, x, s)` that no tie decides in
  one SELECT, against each alone joined on the unique `id` (cross_check); and
  restrictions of a bound plan over `SizedView`s that report a row count and
  are never read, its estimate and the nested-loop guard compared, nothing
  run (CERT).
- `ParquetGen` — parquet files written by parquet-mr, for the external-format
  differential. A `Kind` is one way a file stores a column: its footer type, the
  stored values it draws, `expected` (the engine value those bits are, by the
  spec, computed with `java.time` and `java.math`: a NANOS value floored to its
  microsecond, a Julian day through `JulianFields`, a half-precision float from
  its sign, exponent and mantissa bits) and `rendered` (how parquet-mr's
  stringifier prints the same value, so a reading of the spec this file and the
  reader shared would still disagree with parquet-mr). A `ParquetCase` is the
  files (columns, row groups and each group's `Layout`) and a `ReadSpec` (batch
  size, partition target, projection, pushdown `Pred`, partitions read in
  reverse). Predicates are bound the way the planner binds a same-type
  comparison, the only kind it leaves unwrapped for pushdown: a mixed-type
  comparison reaches the scan under a CAST, which nothing pushes.
- `oracle/ParquetDifferential.check` — the parquet property (see the test
  inventory). Writes the case to a scratch directory, checks parquet-mr's
  reading against `rendered` and then the reader's against `expected`, and
  returns a `Report` (rows, groups, partitions, whether it failed as required,
  projected past the first group, pushed, skipped rows) for the guards.
- `CsvTextGen` — the CSV generators: a `Format` (the option bag), a `DataCase`
  (a schema, rows of adversarial values and a part-file count), a `TextCase`
  (lines of `TextField`s whose quoting is recorded, rendered by `layout`, which
  also says where each line, an unclosed quote and an invalid byte begin, so
  the oracle computes line numbers from the text, not from the parser) and an
  `InferenceCase` (typed columns and `Lookalikes`, text of 12 categories that
  looks like another type).
- `oracle/CsvRoundTrip.checkData` / `checkText` — the CSV data and text
  properties (see the test inventory); `oracle/InferenceRoundTrip.check` — the
  inference property, with its own restatement of the grammar (`denote`, what
  a text reads as in a column of a type; `classify` and `join`, what inference
  infers), so it does not take the reader's word for the rules it checks.

The default `bazel test //...` runs each property over a **small fixed-seed
batch**, so it is deterministic and fast (the `*_fuzz_test` targets; the
mode-differential default is smaller still since it runs the engine ~7× per
case), after the replay file's seeds. The block stays at base 0 in every run
(plans/testing/20, decision 2, taken as recommended while the user was away,
2026-11-10, not yet confirmed): a gate that cannot be rerun to the same state
is not a gate, so fresh seeds come from the nightly campaigns, each at the
seed of the day, and what they find joins the replay file. Run a longer
campaign against the `fuzz`-tagged `*_fuzz_campaign` targets, through
`tools/checks/checks run campaign:<name>` (which records it), or by hand:
Two flags matter: `--test_tag_filters=` clears the default `-perf,-fuzz` filter
(otherwise the tagged campaign is excluded even when named explicitly), and the
`--test_env` (env-var) budget reliably re-runs the action, whereas `--jvmopt`
may hit the cached test result:

```bash
bazel test //src/test/scala/com/transformer/fuzz:mode_differential_fuzz_campaign \
    --test_tag_filters= --test_env=FUZZ_SEEDS=50000 \
    --nocache_test_results --test_timeout=3600
```

Both `fuzz.seeds` / `fuzz.seed` (system properties) and `FUZZ_SEEDS` / `FUZZ_SEED`
(env vars) are read. A failure prints the exact seed and the minimized
counterexample; reproduce a single case with `FUZZ_SEED=<seed> FUZZ_SEEDS=1`.
When the fuzzer finds a real divergence, distill it into a named regression here
(and, for an `eval`/`evalVec` gap, into `ExprBatchTest`; for an operator parity
gap, into the matching `*SpillTest`) and keep the generator general so it stays
guarded.

Note the `--test_env=` prefix on each variable: a bare `FUZZ_SEEDS=N bazel test`
sets it in the client process only, never in the sandboxed test action, so the
run silently uses the default budget. That cost one wasted "it reproduces /
it doesn't" cycle on plan 06, whose repro line was missing it.

The two `bindRejectRateIsLow` guards read `FUZZ_PROBE_SEEDS` (or
`fuzz.probe_seeds`) for their block, 500 seeds by default. A rejection is
counted, never failed, so a generator change that touches typing or rendering
is probed at 20000 seeds and its tally of reasons read:

```bash
bazel test //src/test/scala/com/transformer/fuzz:mode_differential_fuzz_test \
    //src/test/scala/com/transformer/fuzz:metamorphic_fuzz_test \
    --test_filter='.*#bindRejectRateIsLow' --test_env=FUZZ_PROBE_SEEDS=20000
```

`metamorphic_fuzz_campaign` and `sharded_mode_fuzz_campaign` were both red at
seed 16502 through plan 05 and are green now: it was `WindowExec.sameKey`
comparing `RANK`/`DENSE_RANK` ORDER BY peers with `Ops.eq` while the sort used
`Ops.cmp` — a pre-existing wrong answer that only became reachable when `DataGen`
/ `MetaQueryGen` started drawing `NaN`. It was left failing rather than gated out
of the generator until [plan 06](../plans/followups/06-window-rank-peer-total-order.md)
fixed the comparison; see [gotchas.md](gotchas.md).

A campaign that big may not fit in one process on a memory-constrained machine.
The seed budget and the base seed are independent (`FUZZ_SEEDS` / `FUZZ_SEED`,
and `Props.forAll` uses `seed = base + i`), so N seeds can be covered as
disjoint blocks — `FUZZ_SEED=0,2500,5000,…` at `FUZZ_SEEDS=2500` covers exactly
the same corpus as one `FUZZ_SEEDS=20000` run, in processes that each start and
exit. Cap the test JVM with `--jvmopt=-Xmx3g` if the machine is shared.

`.bazelrc` excludes the `fuzz` tag from the default run (`-perf,-fuzz`), so the
small `*_fuzz_test` targets (now including `metamorphic_fuzz_test` and
`sharded_mode_fuzz_test`) are part of `bazel test //...` while the campaigns are
opt-in. `sharded_mode_fuzz_test` / `sharded_mode_fuzz_campaign` additionally
carry `jvm_flags` that set
`transformer.scheduler.{shard_min_size,broadcast_threshold}=1`: those gates are
`val`s read at class load, so forcing the sharded shuffle-join +
sharded-aggregate/distinct paths needs a separate JVM, not an in-test toggle (see
[gotchas.md](gotchas.md)). They also set `shard_count=4` so every breaker fans out
to four shards, exercising real nested multi-shard plans. The default budgets are
deterministic and green in seconds, and since bottom-up exchange
pre-materialization landed (plans/bugfixes/02f) the 20000-seed sharded campaign
completes too — the K>1 campaign-volume hard-deadlock it used to hit is fixed
for engine execution (see [gotchas.md](gotchas.md)); still pass `--test_timeout`
on long campaigns as basic hygiene. Its
`shardingGateIsActive` test asserts the gate flags arrived.

`dag_crash_fuzz_campaign` (`fuzz`-tagged, `DagCrashFuzzTest`) is the fault mode
with a halt (plans/testing/06): every case (`JobDagGen.generateCrash`) has one
run stopped by `Runtime.halt` at a fault point in a child JVM, `DagCrashChild`,
which reads the case serialized to a file and runs that run armed with
`-Dtransformer.fault=<point>:<n>:halt`; this JVM then checks the directories the
halt left, reopens them (`Hydration.checkUnfinished`), reruns the run clean
with every `DagSchedule` invariant and `Hydration` over the finished tree. Its
guard runs cases until every point has halted a child (all ten within about
115 cases) and a halt has left a task reopened unfinished. Each case starts a
JVM: its default budget is 20 seeds; a 300-seed block took about three
minutes in one JVM, beside a 2000-seed block of `dag_scheduler_fuzz_campaign`
with the fault mode, which took about a minute.
A halt in another thread can land as a task creates its fresh directory for
its first record, which leaves the directory with no record and nothing but
`_run.json.tmp`; the directory invariant allows exactly that.

The DAG-scheduler property has three `fuzz`-tagged campaigns beyond its default
target: `dag_scheduler_fuzz_campaign` (plain),
`sharded_dag_scheduler_fuzz_campaign` (the sharding `jvm_flags`, so a task body
builds exchanges while the DAG scheduler is fanning out tasks) and
`starved_dag_scheduler_fuzz_campaign` (the same plus
`transformer.scheduler.parallelism=2`). The starved variant is the liveness
hunter: up to ten tasks, each fanning its own scan / writer / shuffle work onto a
two-thread pool, is the nested-submission shape this pool has wedged on before.
Every engine await is a work-helping `ForkJoinTask.get()`, so it must still
terminate; if it ever does not, the failure carries a thread dump rather than
hanging the run. All three run the hydration oracle on every case too: reopening
a run reads a few small files, so it adds little to the run each case already
performs (2000 seeds of the property take about a minute in one JVM). A
5000-seed block of the whole class, guards included, takes about four minutes
beside two others for any of the three variants, so 20000 seeds of all three is
twelve blocks and about twenty minutes at three JVMs; all three were green there
on 2026-10-15.

The frontend property has one campaign, `frontend_fuzz_campaign`, which scales
the clean-rejection, honoured-clause and spelling properties together (the
clause table is enumerated whatever the budget). A 60000-seed block of all three
takes about seven minutes beside two others (four and a half since plan 14
refuses unbalanced parentheses before the parser backtracks on them; three
blocks of 30000 seeds took 266 to 277 seconds each). 180000 seeds of each property
were green on 2026-10-04 once every finding had its entry, and 100000 on
2026-10-17 once plan 10 had fixed six of them and seed 54624's NULL `IF`
condition had joined plan 11's entry. A failure the campaign finds is distilled into its plan and a
`CleanRejection.Defect` (or a `SyntaxEquivalence` known disagreement) with a
repro; its `SqlEngineTest` regression lands with the fix, since a regression
that asserts the right answer cannot land before it.

The file-format properties have one campaign each. `parquet_fuzz_campaign`
writes and reads real files for every case: a 10000-seed block of the property
alone takes about fifteen minutes beside two others, and 30000 seeds were green
on 2026-10-14 once both pushdown fixes landed (the blocks before them found the
second). `parquet_pushdown_fuzz_campaign` holds pushed queries to the rows in
memory (plans/testing/22): 27.5 seconds a thousand seeds alone, under its own
`transformer.verify` (10,000 seeds at 2000000 green in 275 s on 2026-11-11, and
the runner's first night's count, 20,000 at 20261111000000, in 556 s); 2,000
seeds at 1000000 had found a name the generator gave two columns, fixed before
it landed. `parquet_mutation_fuzz_campaign` reads byte mutants of small files
(plans/testing/23, W3): 300,000 seeds at 20261113300000 green in 87 s on
2026-11-13; its first block, 30,000 at 23000000, found a page header's 32-bit
field read as the 64-bit varint written there (fixed with the property), and
a drawn source that held a value no engine value holds (the generator now
draws on to one that reads); the closing nightly's, 900,000 at 20261124000000
on 2026-11-24, a mutant whose second edit put back the byte its first had
set, which the property took for a change (fixed in the property).
`parquet_writer_fuzz_campaign` writes each case's files two or three times
and reads them four (plans/testing/25):
38 seconds a thousand seeds alone, 3,000 seeds at 25000000 green in 117 s on
2026-11-13. `csv_fuzz_campaign` is cheaper, about 2.7 minutes for a 20000-seed
block of all three properties, and was green at 60000 seeds of each. Run either
from a snapshot of its launcher with `TESTBRIDGE_TEST_ONLY` set to the property
(`com.transformer.fuzz.ParquetFuzzTest#fuzzExternalParquet`, or
`com.transformer.fuzz.CsvFuzzTest#fuzz.*`), or the guards read the campaign's
seed budget too.

The sort property has one campaign, `sort_parity_fuzz_campaign`: a 10000-seed
block of `com.transformer.fuzz.SortParityFuzzTest#fuzzSortParity` takes 75 to
115 seconds beside two other JVMs, and 20000 seeds were green on 2026-11-03
(plans/perf/15), beside 20000 of `metamorphic_fuzz_campaign`.

Add a new generator /
property by following the recipe in
[extending.md](extending.md#add-a-property--generator), or a new metamorphic
relation via [extending.md](extending.md#add-a-metamorphic-relation).

## Coverage

What the tests run, line by line. `//tools/coverage` (plans/testing/33, W1)
runs the suite with JaCoCo's agent in every test JVM, then reads each source
of `src/main` against what ran:

```bash
tools/coverage/coverage take [--config <name>] [--out <dir>]   # the suite under the agent, then the report
tools/coverage/coverage report [--out <dir>]                   # the report again from <dir>
tools/checks/checks run coverage                               # the same run, recorded in the checks' ledger
tools/checks/checks run coverage:verify                        # under a configuration of .bazelrc
```

**How it is taken.** Two passes of `bazel test`, a tier each: the
hand-written tests (`//...` but `fuzz/` and `slt/`) and the generated ones
(the fuzz properties and SQL logic tests at their default budgets; the
campaigns stay out, as in `bazel test //...`). Each test JVM takes the agent
through `JAVA_TOOL_OPTIONS` (`--test_env`, after a configuration's own
options), appending to the tier's execution data, `hand-written.exec` or
`generated.exec`; `--sandbox_writable_path` lets it write there and
`--nocache_test_results` runs every test, since a cached result runs
nothing. The variable reaches child JVMs too (the transcripts', the crash
tests'), so their code counts. The agent's session id is given
(`sessionid=coverage`): it otherwise resolves the host's name, which a JVM on
the product's deploy jar cannot (plans/testing/32, held for the user). Every
target stays green under it. A coverage run replaces Bazel's cached test
results, so the next plain `bazel test //...` runs everything again.

**Where JaCoCo comes from** (decision 1 (a), taken as recommended while the
user was away, 2026-11-10, not yet confirmed): the agent is
`jacocoagent-<version>.jar` in Bazel's own Java tools under the output base
(`external/rules_java~~toolchains~remote_java_tools/java_tools/third_party/java/jacoco/`),
found at run time, and the analysis links the same JaCoCo (0.8.11) inside
Bazel's coverage runner, `@bazel_tools//tools/jdk:JacocoCoverage`; the build
gains no artifact and MODULE.bazel is unchanged. The two must be one version,
as each lays its probes out its own way: `Take.agent` looks for the agent of
the version the analysis links. The run keeps the class jars it measured
(`<dir>/classes/`), since a class rebuilt with other bytes no longer matches
its execution data (the report counts such classes as never run and says so).

**What it reports**, in `<dir>/report.md` and `<dir>/items.tsv`:

- a line is **run** when any instruction compiled from it ran (JaCoCo's line
  counter);
- **raw branches** are every conditional jump the compiler wrote, a
  `match`'s type tests, a `lazy val`'s check and the null test scalac adds to
  a `==` between references included;
- a **side never taken** is a hand-written conditional's (an `if`, a
  `while`, a `&&` or a `||` in code, or a line that goes on from one ending
  in `&&` or `||`) whose one side no test took, counted among the jumps
  someone wrote only: `OwnBranches` (in JaCoCo's internal package, where its
  instruction builder is) reads the probes an instruction at a time and
  leaves out `x == y`'s null test (`dup; ifnonnull` and its null path), a
  pattern's type test (a jump after `instanceof`) and a `match`'s switch, so
  nobody chases code no line shows (the plan's Risks). Some of scalac's own
  jumps it still counts, each named in `unreached.tsv` as scalac's: the flag
  a `case` keeps when it reuses the list test of the case before it (`iload;
  ifeq`), the `equals` after a string `match`'s hash switch, the null test of
  a tuple taken apart or of a caught throwable (`aload; ifnull`), a lazy
  val's check inside its computation, `Seq()`'s extractor, a partial
  function's `isDefinedAt` that `collect` never calls, and the copy of a
  `finally` block for an exception its `try` never throws;
- an **item** is a run of one method's lines with code, each never run or
  with a side never taken, no other line of code between them. Each of the
  engine's items has a disposition (below);
- a **method that never returns** (it returns `Nothing`) is named: JaCoCo
  counts a line run when a probe after it runs, and none after a call of such
  a method does, so the line that calls it reads as never run though a test
  runs it. The engine has none: a helper that makes an exception returns it,
  and its caller throws it (docs/conventions.md; plans/testing/33 changed the
  ten there were, `Json`'s parser's `error` among them, whose refusals
  JSONTestSuite runs and the report had read as never run).

A `try` whose value is used inside a larger expression is lifted by scalac
into a synthetic method (`liftedTreeN$M`), which JaCoCo leaves out: its lines
count as no code in every figure (18 in the engine, docs/gotchas.md, "What
the unrun lines hid").

Each is given for the engine (everything but `gui/` and `viewer/`), for
`gui/` and `viewer/`, for each package and each file, with the lines each
tier ran and ran alone. A JVM that halts dumps nothing: code run only in a
child that `Faults`' `halt` ends, that `job:sigterm_test` kills or that runs
out of memory, and the leak audit's exit under `--config=leaks`, shows as
never run though the suite runs it.

**At the plan's start** (68bfe9d, 2026-11-15, the default suite, 140
targets, 10.5 minutes at loads of 3 to 103):

| scope | lines | run | hand-written tests | generated tests | hand-written alone | generated alone | raw branches taken | sides never taken | lines never run | items |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| the engine | 19,530 | 18,920 (96.9%) | 18,641 | 16,975 | 1,945 | 279 | 66.6% | 555 | 610 | 826 |
| `gui/` | 6,731 | 5,262 (78.2%) | 5,252 | 381 | 4,881 | 10 | 49.8% | 337 | 1,469 | 543 |
| `viewer/` | 1,838 | 1,258 (68.4%) | 1,258 | 0 | 1,258 | 0 | 27.9% | 92 | 580 | 200 |

By package: `cli` 96.3%, `core` 94.1%, `core/metrics` 99.1%, `job` 98.6%,
`read/csv` 99.1%, `read/parquet` 95.7%, `sql/exec` 96.7%, `sql/parse` 98.0%,
`sql/plan` 97.7%, `temporal` 100%, `write/csv` 97.6%, `write/parquet` 98.6%.
The lines hand-written tests alone run are the CLI's (`QuerySession` 372 of
383, `Cli` 217 of 230, `SqlScript` 190 of 245, `ResultPrinter` 165 of 336),
`ParallelDrain` (87 of 130), `Explain` (75 of 106) and `JobFiles` (67 of
142). The lines never run were most in `AggregateExec` (102), `Ops` (69),
`ColumnarBatch` (59), `PageCodecs` (33) and `HashKeys` (32). The 2026-11-09
survey's figures (96.0%, 736 lines never run, 580 conditionals) were taken
by hand at c1540f4 with a coarser count of conditionals.

**After W2** (2026-11-23, the same suite at loads of 2 to 33): the engine
runs 18,943 of its 19,277 lines (98.3%), 334 never run and 411 sides never
taken, in 546 items, each with a disposition; `gui/` 78.3% and `viewer/`
68.6%, which need none. By package: `cli` 98.1%, `core` 98.7%, `core/metrics`
99.6%, `job` 99.1%, `read/csv` 99.7%, `read/parquet` 96.1%, `sql/exec` 97.9%,
`sql/parse` 98.0%, `sql/plan` 98.5%, `temporal` 100%, `write/csv` 100%,
`write/parquet` 98.7%. W2 took the 826 items of the start to there: W3's
deletions and the ten helpers that never returned took 64, W2's 47 tests
(in the targets of the code each covers) took most of the rest, and thirteen
deletions went with them (docs/gotchas.md, "What the unrun lines hid");
`unreached.tsv` holds 512 lines for the 546: 230 that no test can reach (a
guard against a state the code before it rules out, an exhaustive match's
fallthrough, a refusal the binder or the parser makes first), 50 jumps or
lines that are scalac's or JaCoCo's (above), 14 met only under a
configuration the run does not take (verify, leaks, metamorphic, sharded, a
perf test), 12 that are the JVM's, the terminal's or the volume's, and 206
`Untested:`, which a test could reach and none does yet (most in
`read/parquet`'s page and footer checks, the plan printer, the spill and
merge corners of the operators, and the refusals' other spellings).

**At the plan's end** (5d43a3f, 2026-11-24, after the campaign's tests, at
a load near 33): the engine runs 18,951 of its 19,277 lines (98.3%) in 540
items; `gui/` 78.2%, `viewer/` 68.6%. Three of the items a race takes in
some runs and not others (a task skipped between its submission and its
start, a parallel write's failure read after the stop it caused), each
stale in one run and wanting in the next, have `Flaky:` lines since
94141f9; `unreached.tsv` holds 511 lines, 196 of them `Untested:`. A
coverage run at 94141f9 was stopped part way, the machine short of memory,
so no whole run has checked those three lines yet.

**Dispositions.** `tools/coverage/unreached.tsv` holds a line an item no
test reaches: its file under `src/main/scala/com/transformer/`, the text of
the item's first line (not its number, so the line survives edits elsewhere;
one line covers every item of its file whose first line has that text) and
the reason, such as an exhaustive match's fallthrough or a guard against a
state another rule forbids. A reason that starts `Untested:` names an item a
test could reach but none does yet (a parquet page built to fail a check the
byte mutants have not drawn, a refusal's other spelling): a test for it is
work still to do, and its line goes when the test comes, as a stale line
must. A reason that starts `Flaky:` names an item a race takes in some
runs and not others (a task skipped between its submission and its start,
a parallel write's failure met after the stop it caused): such a line is
never stale, though its text must still be on a line of its file. Every
other item of the engine gets a test or is deleted. A line that covers no
item of a run is stale and makes the run red, as a stale skip does;
`//tools/coverage:coverage_test` holds without a run that each line's text
is on a line of its file. Coverage gates nothing
else (decision 2 (a), taken as recommended while the user was away,
2026-11-10, not yet confirmed): the checks' ledger keeps the figures, and a
round does not close while the engine has an item with no disposition.

**In the checks' ledger** the `coverage` check (`tools/checks/checks run
coverage`, in `all` and the nightly run) records the engine's and each
package's share of lines run in its line's `lines` column, and is red when a
test is, when the engine has an item with no disposition
(`coverage=UNDISPOSED_<n>`) or when `unreached.tsv` has a stale line
(`unreached.tsv=STALE_<n>`). Its report is in the run's directory under
`--logs`.

## Mutation testing

Every other number this page gives counts what the tests ran. A mutation
campaign measures what they would catch: a mutant is a small deliberate
defect in a source (`<` for `<=`, `&&` for `||`, a dropped `!`, a deleted
cleanup call), and a suite that passes with a mutant in place has a blind spot
exactly there. `//tools/mutation` (package `com.transformer.tools.mutation`)
makes the mutants, runs each through Bazel as the suite runs, and keeps the
ledger of mutants that change no behaviour. It links nothing of the engine,
and needs nothing from outside the repo.

### The operators

`Mutator` reads a source with a lexer of its own (`Lexer`), which knows string
literals (triple-quoted and interpolated ones, an interpolation's `${...}`
with nested braces and strings counted as part of its string), character
literals such as `'<'`, line comments and nested block comments, and
backquoted names. Nothing inside a string, a character literal, a comment or
a backquoted name changes, nor inside `[...]` (in Scala that is always a
type), an annotation's arguments, or an `import` or `package` line.

| operator | mutation | what it asks of the tests |
|---|---|---|
| `relational` | `<` and `<=`, `>` and `>=`, `==` and `!=` swapped (never `<-`, `=>`, `<:`, `>:`, `<<`, `>>`) | a boundary row |
| `logical` | `&&` and `\|\|` swapped; a prefix `!` dropped | each half of a condition |
| `arithmetic` | binary `+` and `-`, `*` and `/` swapped (not a `+` beside a string literal); `+ 1` to `+ 0` and `- 1` to `- 0`, after `+=` and `-=` too | an off-by-one |
| `constant` | `0` and `1` swapped (`0L` and `1L` too), `true` and `false` swapped | a flag or a starting value |
| `extremum` | `math.max` and `math.min` swapped (`Math`'s too) | a clamp |
| `checked` | `Math.addExact(a, b)` to `(a + b)`, and each other `*Exact` to its plain operation | an overflow |
| `statement` | a call that is a statement of its own line deleted (`spillDir.foreach(_.close())`, `w.abort()`) | cleanup and resource release |
| `refusal` | a `throw` that is the body of an `if` with no `else`, to `()` | a refusal's own test |
| `shift` | `<<` to `>>`, `>>` to `>>>`, `>>>` to `>>`; a shift's amount, a number or a name, one more | a bit position |
| `bitwise` | `&` and `\|` swapped, `^` to `\|` (not a `\|` between a `case`'s alternatives); a mask beside one of them, a number past 1, its highest set bit cleared (`0xFF` to `0x7F`) | a mask |
| `index` | a lone name in a call's parentheses after a lower-case name (`a(i)`, an array's index or a one-argument call), and a loop's bound (the right side of a `while` header's `<`, `<=`, `>` or `>=` when it is a name or a dotted path, an `until`'s or a `to`'s), each `+ 1` and `- 1` | an index or a bound off by one |
| `argument` | two adjacent arguments of one kind (dotted names, or literals of one kind) swapped, their texts unequal, in a call on one line | an argument's place |
| `copy` | `System.arraycopy`'s offsets and length, `Arrays.copyOfRange`'s bounds and `Arrays.copyOf`'s length, each `+ 1` and `- 1` | a copy's span |

The last five (plans/testing/33, W4) make the mistakes perf code makes, which
the first eight could not: a shift or a mask off by a bit, an index or a bound
off by one, two arguments in each other's places, a copy one element short or
long. They know no types, so a site whose change does not type-check (an index
`+ 1` on a call that takes a string, two arguments of different types
swapped) is a mutant that does not compile, stillborn and cheap.

An operator is binary only with an operand on each side and the left one on
its own line (a `-` that starts a line starts a statement in Scala 2), and
the `)` of an `if`, `while` or `for` header ends no operand, so the `-` of
`if (a) -1 else 1` is a sign, not a subtraction. A `statement` is a dotted
path with at least one argument list, the whole of its line, where the line
before ends a statement of the same block or opens the block and the line
after does not continue it; a bare constructor or `apply` (`Some(x)`) is a
value, not a call made for what it does. The last statement of a block is one
only where the block's value goes nowhere (the body of a `while` or a `for`,
of an `if` with no `else`, of a `finally`, of a `foreach`, of a method
declared `: Unit`): elsewhere it is the block's value, and deleting it would
not compile. `//tools/mutation:mutator_test` holds each operator to a fixture
under `tools/mutation/testdata/`.

### Running a campaign

The tool is built once in the repo and run from outside it, with the output
base's JDK 21 (the system `java` may be older). Mutants run in a git worktree
outside the repo, at a clean commit, with an output base and a disk cache of
their own: the runner refuses a worktree with changes, so a peer's uncommitted
edits never reach a mutant's baseline, and the repo's own `bazel test //...`
never sees a worktree (one under `.claude/worktrees` breaks it unless a
`.bazelignore` names it). Check `df` first: the output base takes about 2 GB.

```bash
bazel build //tools/mutation:mutate_deploy.jar
S=<scratch directory>
cp bazel-bin/tools/mutation/mutate_deploy.jar $S/mutate.jar
JAVA="$(bazel info output_base)/external/rules_java~~toolchains~remotejdk21_macos_aarch64/bin/java"
git worktree add --detach $S/mwt HEAD
cp MODULE.bazel.lock $S/mwt/            # untracked; spares the worktree a module resolution

# Every site of every operator in a file, with the line it is on.
$JAVA -jar $S/mutate.jar sites src/main/scala/com/transformer/read/csv/CsvRowParser.scala
# The mutants to run: every site, or a sample stratified by operator
# (--per-file N): each file's quota dealt out an operator at a time. The seed
# fixes the draw; the ledger's mutants are left out.
cd $S/mwt && $JAVA -jar $S/mutate.jar sample --per-file 15 --seed 19 <file>... > $S/mutants.tsv
# Run them. Each result is appended to $S/out/results.tsv as it is decided. A
# run stopped by SIGTERM or Ctrl-C puts its mutant's file back and stops its
# Bazel command; started again, it skips what results.tsv holds.
$JAVA -jar $S/mutate.jar run --repo $S/mwt --output-base $S/ob --disk-cache $S/dc \
    --out $S/out --mutants $S/mutants.tsv [--sharded 'ExchangeExec|Scheduler']
# The tables, killed / timed out / survived / stillborn per file and operator.
$JAVA -jar $S/mutate.jar report $S/out/results.tsv
# One mutant written into its file, to see a new test kill it; then put it back.
$JAVA -jar $S/mutate.jar apply --repo $S/mwt --mutants $S/mutants.tsv --id m012
git -C $S/mwt checkout -- <file>
# Afterwards.
cd $S/mwt && bazel --output_base=$S/ob clean --expunge && cd - && git worktree remove $S/mwt
```

**The stages.** For each file, `bazel query` finds its label, the targets
that compile it (`rdeps` at depth 1) and every test that depends on it, less
those tagged `manual`, `fuzz` or `perf` (the default suite's filter;
`--exclude-tags` changes it). They run in stages, and a mutant is killed at
the first stage in which a test fails; the later stages do not run:

1. the tests of the file's own package (the package it is in, or its twin
   under `src/test`);
2. `sql/exec:sql_engine_test`, `slt:slt_test` and the `job` tests;
3. every other test that depends on the file, the default-budget fuzz tests
   among them;
4. for the files `--sharded` matches, stages 1 and 2 again under
   `--config=sharded`, since a defect in an exchange shows only when rows
   move between shards.

**The run.** The runner first runs every stage's targets once, uncached, on
the unmutated tree: the baseline must be green, and each target's longest
attempt there sets its stage's timeout, three times the stage's slowest
target (at least 60 s), passed to Bazel as `--test_timeout` (a mutated loop
condition can loop forever). Then, for each mutant, it writes the mutated
file, builds the targets that compile it (a mutant that does not compile is
**stillborn**, and the compiler's first error is its note; the build's warnings
are errors, so a mutant that leaves a value unused is stillborn too), runs the
stages, and puts the file back whatever happened. A target that fails a stage
is run once more on the unmutated file without Bazel's cached result: one
that fails there too is flaky, kills nothing (the note names it), and the
stages go on. After each mutant, what the disk cache gained is deleted; what
the unmutated tree built stays, so putting a file back puts every action back
on the cache.

**Outcomes.** `results.tsv` holds a line a mutant: its id, file, line, column,
operator, the original and mutated text, the outcome (`killed`, `timeout`,
`survived` or `stillborn`), the stage that killed it, every target that did
(those that failed before those that ran past their time) and the JUnit tests
that failed, its seconds and a note. `mutate report` counts, besides the
tables, how many mutants each target killed. Bazel's results are read from its build event protocol
(`--build_event_json_file`) and each failed target's `test.xml`, never from
the console: JUnit prints its `Time:` line in the JVM's locale, so
`job:locale_independence_test`'s log under tr-TR says `Time: 0,688`, which a
parser reading `,` as a thousands separator takes for 688 seconds. Each Bazel
invocation's console is kept under `out/logs/`, and the run's progress in
`out/progress.log`.

**The flaky-kill check.** `//tools/mutation:runner_test` drives the runner
with a target that fails at random over 400 mutants: it kills a mutant only
when its rerun on the unmutated file passes. The same check through Bazel
runs on a fixture, `tools/mutation/testdata/flaky`, whose `flaky_test`
(tagged `manual`) fails half its runs whatever its source says. A test that
fails at random has no green baseline, so its out directory starts with a
`baseline.tsv` written by hand:

```bash
cd $S/mwt && $JAVA -jar $S/mutate.jar sample --repo . tools/mutation/testdata/flaky/Flaky.scala > $S/flaky.tsv
mkdir -p $S/flaky && printf '|//tools/mutation/testdata/flaky:flaky_test\t1000\n' > $S/flaky/baseline.tsv
$JAVA -jar $S/mutate.jar run --repo $S/mwt --output-base $S/ob --disk-cache $S/dc \
    --out $S/flaky --mutants $S/flaky.tsv --exclude-tags 'fuzz|perf'
```

Run five times over the fixture's ten mutants on 2026-11-02, the test passed
31 times, and the mutant survived. Of the 19 failures, 12 failed again on the
unmutated file and killed nothing; 7 passed there and counted as kills. One
rerun refuses a flaky failure only when the rerun fails too, so with the
test's own chance of failing: a target that fails half its runs still kills
about a quarter of the mutants it meets.

### Survivors and the ledger

Each survivor gets one of two outcomes (docs/conventions.md, "A surviving
mutant gets a test or a ledger line"):

- **A test** that kills it, in the target nearest the code: a unit test, or
  an slt record for SQL semantics. The test passes at HEAD and fails with the
  mutant applied (`mutate apply`), the base-commit practice turned around.
- **A line in `tools/mutation/equivalent.tsv`**, for a mutant that changes no
  behaviour, such as `<` to `<=` where the two sides cannot be equal: its
  file, operator, original and mutated text, the text of its line (not the
  line's number, so the entry survives edits elsewhere) and the reason. An
  entry covers every such site on a line of that text, and sampling leaves it
  out; `mutate sample` names on standard error each entry for a file it
  samples that covers no site there, a stale one whose line changed.

A survivor that reveals a defect is written up in docs/gotchas.md with a
minimized repro, and its test waits for the fix.

### The 2026-11-02 campaign

The first campaign ([plans/testing/19](../plans/testing/19-mutation-testing.md))
ran 248 mutants over sixteen files where a wrong answer is silent, on 8
cores: every site of `read/csv/CsvRowParser.scala` (the smoke campaign, 88
mutants at 7bd5dd0), then 11 a file, stratified by operator with seed 19,
over the other fifteen (`FilterPushdown.scala` 7 and
`ParquetFilterTranslator.scala` 10, every site they have): 160 mutants at
1757963. No file is an exchange or a scheduler, so no stage ran under
`--config=sharded`. The mutants took 1.3 and 4.1 hours of machine time, each
campaign after a baseline of about 4 minutes. A killed mutant cost 11 seconds
in the CSV parser and 40 elsewhere; a survivor about 4.3 minutes, stage 2
waiting on `slt_test`'s shards (about 95 s) and stage 3 on the longest
default-budget fuzz test (about 175 s).

| file | mutants | killed | timed out | survived | stillborn | killed or timed out, of those that compiled |
|---|---:|---:|---:|---:|---:|---:|
| `core/HashKeys.scala` | 11 | 6 | 1 | 4 | 0 | 64% |
| `job/DataJob.scala` | 11 | 2 | 0 | 9 | 0 | 18% |
| `job/TaskRunRecord.scala` | 11 | 7 | 0 | 4 | 0 | 64% |
| `read/csv/CsvRowParser.scala` | 88 | 71 | 3 | 14 | 0 | 84% |
| `read/csv/CsvValues.scala` | 11 | 9 | 0 | 2 | 0 | 82% |
| `read/parquet/ParquetFilterTranslator.scala` | 10 | 9 | 0 | 1 | 0 | 90% |
| `sql/exec/AggregateExec.scala` | 11 | 8 | 0 | 2 | 1 | 80% |
| `sql/exec/JoinExec.scala` | 11 | 7 | 0 | 4 | 0 | 64% |
| `sql/exec/SortExec.scala` | 11 | 6 | 1 | 3 | 1 | 70% |
| `sql/exec/WindowExec.scala` | 11 | 8 | 1 | 2 | 0 | 82% |
| `sql/plan/Analyzer.scala` | 11 | 9 | 0 | 2 | 0 | 82% |
| `sql/plan/ColumnProjectionPushdown.scala` | 11 | 7 | 0 | 4 | 0 | 64% |
| `sql/plan/FilterPushdown.scala` | 7 | 7 | 0 | 0 | 0 | 100% |
| `sql/plan/Funcs.scala` | 11 | 9 | 1 | 1 | 0 | 91% |
| `sql/plan/JoinOrder.scala` | 11 | 10 | 0 | 1 | 0 | 91% |
| `sql/plan/Ops.scala` | 11 | 9 | 2 | 0 | 0 | 100% |
| **all** | 248 | 184 | 9 | 53 | 2 | 78% |

| operator | mutants | killed | timed out | survived | stillborn | killed or timed out, of those that compiled |
|---|---:|---:|---:|---:|---:|---:|
| `arithmetic` | 27 | 16 | 5 | 6 | 0 | 78% |
| `checked` | 1 | 1 | 0 | 0 | 0 | 100% |
| `constant` | 61 | 43 | 1 | 17 | 0 | 72% |
| `extremum` | 11 | 10 | 0 | 1 | 0 | 91% |
| `logical` | 39 | 31 | 1 | 7 | 0 | 82% |
| `refusal` | 11 | 8 | 0 | 3 | 0 | 73% |
| `relational` | 64 | 47 | 2 | 15 | 0 | 77% |
| `statement` | 34 | 28 | 0 | 4 | 2 | 88% |
| **all** | 248 | 184 | 9 | 53 | 2 | 78% |

176 mutants died at stage 1, in their own package's tests; 11 at stage 2,
every one to `slt_test`; 6 at stage 3, each to a fuzz test
(`csv_fuzz_test`: a CRLF after a quoted field, a line break counted inside
quotes, a timestamp's fraction written to CSV; `dag_scheduler_fuzz_test`: the
depth `discover` walks, a skipped task's rows). The CSV parser's corpus test
(`read/csv:csv_corpus_test`, the inputs DuckDB, PapaParse and csv-spectrum
wrote) caught 69 of its 74 caught mutants, `csv_row_parser_test` 56 and
`csv_reader_test` 47 (the smoke campaign named one target per kill; these
counts are rebuilt from its logs). No
target failed on an unmutated file, so no kill was refused as flaky.

Of the 53 survivors, 35 now have a test that fails with the mutant applied
(each checked in the campaign's worktree), 8 are in the ledger, 9 stay open,
believed equivalent but held by the rule that no more than a quarter of a
file's survivors go to the ledger, and one shows a latent defect, held for
the user ([gotchas.md](gotchas.md#what-the-mutation-campaign-held-out-2026-11-02-held-for-the-user)):

| mutant | where | operator | the line | mutated | what became of it |
|---|---|---|---|---|---|
| m002 | `read/csv/CsvRowParser.scala:37` | constant | `private var rowLine: Long = 1L` | `private var rowLine: Long = 0L` | test: `CsvRowParserTest.beforeItsFirstRowAParserIsOnLineOne` |
| m003 | `read/csv/CsvRowParser.scala:38` | constant | `private var rowBlank: Boolean = false` | `private var rowBlank: Boolean = true` | test: `CsvRowParserTest.beforeItsFirstRowAParserIsOnLineOne` |
| m013 | `read/csv/CsvRowParser.scala:70` | constant | `var quoteOpenedOn = 0L` | `var quoteOpenedOn = 1L` | ledger |
| m051 | `read/csv/CsvRowParser.scala:131` | relational | `if (n >= 0) { cur.append(n.toChar); countLine(n) }` | `if (n > 0) { cur.append(n.toChar); countLine(n) }` | test: `CsvRowParserTest.aNulIsACharacterWhereverItIs` |
| m052 | `read/csv/CsvRowParser.scala:131` | constant | `if (n >= 0) { cur.append(n.toChar); countLine(n) }` | `if (n >= 1) { cur.append(n.toChar); countLine(n) }` | test: `CsvRowParserTest.aNulIsACharacterWhereverItIs` |
| m054 | `read/csv/CsvRowParser.scala:135` | relational | `if (n >= 0 && n.toChar == quote) {` | `if (n > 0 && n.toChar == quote) {` | test: `CsvRowParserTest.aNulIsACharacterWhereverItIs` |
| m055 | `read/csv/CsvRowParser.scala:135` | constant | `if (n >= 0 && n.toChar == quote) {` | `if (n >= 1 && n.toChar == quote) {` | test: `CsvRowParserTest.aNulIsACharacterWhereverItIs` |
| m058 | `read/csv/CsvRowParser.scala:138` | relational | `if (n >= 0) reader.unread(n)` | `if (n > 0) reader.unread(n)` | test: `CsvRowParserTest.aNulIsACharacterWhereverItIs` |
| m059 | `read/csv/CsvRowParser.scala:138` | constant | `if (n >= 0) reader.unread(n)` | `if (n >= 1) reader.unread(n)` | test: `CsvRowParserTest.aNulIsACharacterWhereverItIs` |
| m071 | `read/csv/CsvRowParser.scala:173` | constant | `private var quotedField: Boolean = false` | `private var quotedField: Boolean = true` | ledger |
| m078 | `read/csv/CsvRowParser.scala:185` | relational | `if (n >= 0 && n.toChar != '\n') reader.unread(n)` | `if (n > 0 && n.toChar != '\n') reader.unread(n)` | test: `CsvRowParserTest.aNulIsACharacterWhereverItIs` |
| m079 | `read/csv/CsvRowParser.scala:185` | constant | `if (n >= 0 && n.toChar != '\n') reader.unread(n)` | `if (n >= 1 && n.toChar != '\n') reader.unread(n)` | test: `CsvRowParserTest.aNulIsACharacterWhereverItIs` |
| m085 | `read/csv/CsvRowParser.scala:195` | relational | `if (n >= 0) reader.unread(n)` | `if (n > 0) reader.unread(n)` | test: `CsvRowParserTest.aNulIsACharacterWhereverItIs` |
| m086 | `read/csv/CsvRowParser.scala:195` | constant | `if (n >= 0) reader.unread(n)` | `if (n >= 1) reader.unread(n)` | test: `CsvRowParserTest.aNulIsACharacterWhereverItIs` |
| m104 | `sql/plan/Funcs.scala:217` | relational | `if (start >= characters \|\| length <= 0) ""` | `if (start >= characters \|\| length < 0) ""` | open, believed equivalent |
| m112 | `sql/plan/Analyzer.scala:71` | statement | `checkBinaryCast(e.dataType, to)` | `(deleted)` | test: `AnalyzerTest.anImplicitCastOfABinaryToAnotherTypeIsRefused` |
| m117 | `sql/plan/Analyzer.scala:185` | logical | `case LitExpr(n: Number, t) if !isDecimal(t) => Some(Decimals.literal(n))` | `case LitExpr(n: Number, t) if isDecimal(t) => Some(Decimals.literal(n))` | test: `AnalyzerTest.aNumberBesideADecimalIsTheDecimalItIsWrittenAs` |
| m123 | `sql/plan/JoinOrder.scala:133` | arithmetic | `flatten(r, offset + l.outputSchema.length)` | `flatten(r, offset - l.outputSchema.length)` | test: `JoinOrderTest.aJoinNestedOnTheRightKeepsItsAnswer` |
| m141 | `sql/plan/ColumnProjectionPushdown.scala:169` | relational | `while (i < n) { b += (i -> i); i += 1 }` | `while (i <= n) { b += (i -> i); i += 1 }` | ledger |
| m142 | `sql/plan/ColumnProjectionPushdown.scala:252` | constant | `case DataType.BooleanType => 1` | `case DataType.BooleanType => 0` | test: `ColumnProjectionPushdownTest.aScanThatFeedsNoColumnKeepsTheNarrowestFirst` |
| m143 | `sql/plan/ColumnProjectionPushdown.scala:253` | constant | `case DataType.NullType => 1` | `case DataType.NullType => 0` | test: `ColumnProjectionPushdownTest.aScanThatFeedsNoColumnKeepsTheNarrowestFirst` |
| m145 | `sql/plan/ColumnProjectionPushdown.scala:277` | statement | `branches.foreach { case (a, c) => go(a); go(c) }` | `(deleted)` | test: `ColumnProjectionPushdownTest.aJoinConditionKeepsTheColumnsOfItsCase` |
| m155 | `sql/exec/WindowExec.scala:617` | constant | `case FrameBound.UnboundedPreceding => if (isStart) 0 else -1` | `case FrameBound.UnboundedPreceding => if (isStart) 1 else -1` | open, believed equivalent |
| m156 | `sql/exec/WindowExec.scala:617` | constant | `case FrameBound.UnboundedPreceding => if (isStart) 0 else -1` | `case FrameBound.UnboundedPreceding => if (isStart) 0 else -0` | test: `WindowExecSpillTest.aFrameEndingAtUnboundedPrecedingIsEmpty` |
| m163 | `sql/exec/AggregateExec.scala:297` | relational | `if (stats != null) {` | `if (stats == null) {` | test: `HashAggregateSpillTest.spillAndMetricsComposeReportingNonZeroSpillCounters` |
| m164 | `sql/exec/AggregateExec.scala:388` | constant | `var peakBytes: Long = 0L` | `var peakBytes: Long = 1L` | test: `OperatorCountersTest.hashAggregateExecOverNoRowsBuffersNoBytes` |
| m175 | `sql/exec/SortExec.scala:165` | arithmetic | `val take = math.min(capacity, totalRows - produced)` | `val take = math.min(capacity, totalRows + produced)` | test: `SortExecSpillTest.aRunLongerThanABatchReadsBackWhole` |
| m176 | `sql/exec/SortExec.scala:277` | logical | `if (done \|\| heap.isEmpty)` | `if (done && heap.isEmpty)` | test: `SortExecSpillTest.theMergeHasNothingAfterItsEndOrItsClose` |
| m177 | `sql/exec/SortExec.scala:278` | refusal | `throw new NoSuchElementException("SortExec merge exhausted")` | `()` | test: `SortExecSpillTest.theMergeHasNothingAfterItsEndOrItsClose` |
| m184 | `sql/exec/JoinExec.scala:67` | constant | `buildRight: Boolean = true,` | `buildRight: Boolean = false,` | test: `OperatorCountersTest.hashJoinExecBuildsItsRightSideByDefault` |
| m185 | `sql/exec/JoinExec.scala:220` | relational | `val tBuild = if (metricsNode != null) System.nanoTime() else 0L` | `val tBuild = if (metricsNode == null) System.nanoTime() else 0L` | test: `OperatorCountersTest.hashJoinExecPopulatesInMemoryCounters` |
| m190 | `sql/exec/JoinExec.scala:795` | relational | `val sideName = if (side == HashJoinExec.SideBuild) "build" else "probe"` | `val sideName = if (side != HashJoinExec.SideBuild) "build" else "probe"` | ledger |
| m191 | `sql/exec/JoinExec.scala:833` | statement | `writers.foreach(w => if (w != null) w.abort())` | `(deleted)` | test: `ClosingTest.aSpilledHashJoinWhoseInputFailsDiscardsItsBuckets` |
| m196 | `core/HashKeys.scala:279` | refusal | `throw new IllegalStateException(` | `() ...` | test: `HashKeysTest.bytesKeyScratchRefusesAnotherWidth` |
| m197 | `core/HashKeys.scala:310` | logical | `if (k.hash != hash \|\| k.values.length != values.length) return false` | `if (k.hash != hash && k.values.length != values.length) return false` | test: `HashKeysTest.objectArrayKeysOfOtherWidthsDifferUnderOneHash` |
| m202 | `core/HashKeys.scala:616` | extremum | `private var threshold: Int = math.max(1, (capacity * loadFactor).toInt)` | `private var threshold: Int = math.min(1, (capacity * loadFactor).toInt)` | open, believed equivalent |
| m203 | `core/HashKeys.scala:659` | relational | `if (_size > threshold) resize()` | `if (_size >= threshold) resize()` | ledger |
| m215 | `read/parquet/ParquetFilterTranslator.scala:318` | relational | `private def ordersAlike(literal: String): Boolean = literal.forall(_ < Character.MIN_SURROGATE)` | `private def ordersAlike(literal: String): Boolean = literal.forall(_ <= Character.MIN_SURROGATE)` | test: `ParquetFilterTranslatorTest.aStringRangeStopsPushingAtTheFirstSurrogate` |
| m221 | `read/csv/CsvValues.scala:151` | arithmetic | `val digits = s.length - (if (s.charAt(0) == '+' \|\| s.charAt(0) == '-') 1 else 0)` | `val digits = s.length + (if (s.charAt(0) == '+' \|\| s.charAt(0) == '-') 1 else 0)` | open, believed equivalent |
| m222 | `read/csv/CsvValues.scala:151` | logical | `val digits = s.length - (if (s.charAt(0) == '+' \|\| s.charAt(0) == '-') 1 else 0)` | `val digits = s.length - (if (s.charAt(0) == '+' && s.charAt(0) == '-') 1 else 0)` | open, believed equivalent |
| m227 | `job/TaskRunRecord.scala:68` | logical | `def expectsDataFiles: Boolean = TaskRunStatus.wroteOutput(status) && outputFiles.nonEmpty` | `def expectsDataFiles: Boolean = TaskRunStatus.wroteOutput(status) \|\| outputFiles.nonEmpty` | test: `DataJobTest.aRecordExpectsDataFilesOnlyWhenItsStatusWroteThem`; the method and its test deleted by plans/testing/33 (nothing in src/main called it) |
| m228 | `job/TaskRunRecord.scala:124` | constant | `val SchemaVersion: Int = 1` | `val SchemaVersion: Int = 0` | test: `DataJobTest.aRunRecordSaysItsFormatIsVersionOne` |
| m235 | `job/TaskRunRecord.scala:402` | relational | `if (lastSep < 0) (".", pattern)` | `if (lastSep <= 0) (".", pattern)` | **shows a latent defect, held for the user** |
| m236 | `job/TaskRunRecord.scala:403` | arithmetic | `else (before.substring(0, lastSep), pattern.substring(lastSep + 1))` | `else (before.substring(0, lastSep), pattern.substring(lastSep - 1))` | ledger |
| m238 | `job/DataJob.scala:327` | statement | `Chaos.at(Chaos.JobEvent)` | `(deleted)` | open, believed equivalent |
| m239 | `job/DataJob.scala:334` | arithmetic | `remainingTasks -= 1` | `remainingTasks -= 0` | ledger |
| m240 | `job/DataJob.scala:436` | refusal | `if (ofp.isCloud) throw new UnsupportedOperationException(` | `if (ofp.isCloud) () ...` | test: `DataJobTest.aCloudOutputPathFailsItsTask` |
| m241 | `job/DataJob.scala:562` | relational | `val allocDelta = if (alloc0 < 0L \|\| alloc1 < 0L) -1L else alloc1 - alloc0` | `val allocDelta = if (alloc0 <= 0L \|\| alloc1 < 0L) -1L else alloc1 - alloc0` | open, believed equivalent |
| m242 | `job/DataJob.scala:562` | logical | `val allocDelta = if (alloc0 < 0L \|\| alloc1 < 0L) -1L else alloc1 - alloc0` | `val allocDelta = if (alloc0 < 0L && alloc1 < 0L) -1L else alloc1 - alloc0` | ledger |
| m243 | `job/DataJob.scala:562` | relational | `val allocDelta = if (alloc0 < 0L \|\| alloc1 < 0L) -1L else alloc1 - alloc0` | `val allocDelta = if (alloc0 < 0L \|\| alloc1 <= 0L) -1L else alloc1 - alloc0` | open, believed equivalent |
| m244 | `job/DataJob.scala:562` | constant | `val allocDelta = if (alloc0 < 0L \|\| alloc1 < 0L) -1L else alloc1 - alloc0` | `val allocDelta = if (alloc0 < 0L \|\| alloc1 < 1L) -1L else alloc1 - alloc0` | open, believed equivalent |
| m247 | `job/DataJob.scala:820` | arithmetic | `val from = g * perGroup` | `val from = g / perGroup` | test: `DataJobTest.maxPartitionsCoalescesPartsBelowSourcePartitions` |
| m248 | `job/DataJob.scala:1005` | logical | `if (path.startsWith("gs://") \|\| path.startsWith("s3://")) path` | `if (path.startsWith("gs://") && path.startsWith("s3://")) path` | test: `DataJobTest.jobRunRecordKeepsACloudInputsPathAsWritten` |

### The 2026-11-23 campaign

The second campaign ([plans/testing/33](../plans/testing/33-coverage-and-mutation-again.md),
W5) ran 330 mutants, 11 a file stratified by operator with seed 33, all
thirteen operators (W4's five new), over thirty files: the five plan 19's
survivors had rewritten (`SortExec`, `JoinExec`, `Ops`, `AggregateExec`,
`WindowExec`), the ten files written since (`ColumnChunkReader`,
`ColumnEncoder`, `KeyedRows`, `CsvByteParser`, `ParallelDrain`, `CsvSplit`,
`KeyOrder`, `PageCodecs`, `SharedResult`, `IndexSort`), eight plan 19 named
again (`LogicalBuilder`, `Expr`, `ColumnarBatch`, `PhysicalPlanner`,
`ParquetReader`, `ParquetWriter`, `TaskDag`, `DataJob`), five round 4 changed
(`Json`, `ParquetFilterTranslator`, `IoDoor`, `ParquetFooter`, `PathGlob`),
and the exchange's two (`ExchangeExec`, `HashPartitioner`), whose stage 4 ran
under `--config=sharded` with `SharedResult`'s. At fe9a62f, on the shared
machine from 2026-11-23 14:38 to 2026-11-24 06:08 UTC (15.5 hours; other
sessions' builds held the one-minute load at a median of 27, past 50 a tenth
of the time, between 2 and 195), after baselines of 136 targets and of 40
under the sharded configuration (14 minutes). A killed mutant cost 102 s, a
survivor 12 minutes.

| file | mutants | killed | timed out | survived | stillborn | killed or timed out, of those that compiled |
|---|---:|---:|---:|---:|---:|---:|
| `core/ColumnarBatch.scala` | 11 | 10 | 0 | 0 | 1 | 100% |
| `core/IndexSort.scala` | 11 | 10 | 0 | 1 | 0 | 91% |
| `core/IoDoor.scala` | 11 | 6 | 0 | 1 | 4 | 86% |
| `core/Json.scala` | 11 | 9 | 0 | 0 | 2 | 100% |
| `core/ParallelDrain.scala` | 11 | 6 | 2 | 2 | 1 | 80% |
| `job/DataJob.scala` | 11 | 5 | 2 | 2 | 2 | 78% |
| `job/TaskDag.scala` | 11 | 10 | 0 | 0 | 1 | 100% |
| `read/csv/CsvByteParser.scala` | 11 | 8 | 0 | 2 | 1 | 80% |
| `read/csv/CsvSplit.scala` | 11 | 8 | 1 | 1 | 1 | 90% |
| `read/csv/PathGlob.scala` | 11 | 8 | 0 | 1 | 2 | 89% |
| `read/parquet/ColumnChunkReader.scala` | 11 | 9 | 0 | 1 | 1 | 90% |
| `read/parquet/PageCodecs.scala` | 11 | 8 | 0 | 1 | 2 | 89% |
| `read/parquet/ParquetFilterTranslator.scala` | 11 | 10 | 0 | 0 | 1 | 100% |
| `read/parquet/ParquetFooter.scala` | 11 | 6 | 1 | 2 | 2 | 78% |
| `read/parquet/ParquetReader.scala` | 11 | 10 | 0 | 1 | 0 | 91% |
| `sql/exec/AggregateExec.scala` | 11 | 10 | 0 | 0 | 1 | 100% |
| `sql/exec/ExchangeExec.scala` | 11 | 8 | 1 | 1 | 1 | 90% |
| `sql/exec/HashPartitioner.scala` | 11 | 8 | 0 | 3 | 0 | 73% |
| `sql/exec/JoinExec.scala` | 11 | 5 | 1 | 3 | 2 | 67% |
| `sql/exec/KeyedRows.scala` | 11 | 8 | 0 | 2 | 1 | 80% |
| `sql/exec/PhysicalPlanner.scala` | 11 | 8 | 0 | 1 | 2 | 89% |
| `sql/exec/SharedResult.scala` | 11 | 7 | 1 | 0 | 3 | 100% |
| `sql/exec/SortExec.scala` | 11 | 10 | 0 | 1 | 0 | 91% |
| `sql/exec/WindowExec.scala` | 11 | 7 | 0 | 3 | 1 | 70% |
| `sql/plan/Expr.scala` | 11 | 10 | 0 | 0 | 1 | 100% |
| `sql/plan/KeyOrder.scala` | 11 | 10 | 0 | 1 | 0 | 91% |
| `sql/plan/LogicalBuilder.scala` | 11 | 8 | 0 | 0 | 3 | 100% |
| `sql/plan/Ops.scala` | 11 | 9 | 0 | 1 | 1 | 90% |
| `write/parquet/ColumnEncoder.scala` | 11 | 6 | 0 | 5 | 0 | 55% |
| `write/parquet/ParquetWriter.scala` | 11 | 8 | 0 | 1 | 2 | 89% |
| **all** | 330 | 245 | 9 | 37 | 39 | 87% |

| operator | mutants | killed | timed out | survived | stillborn | killed or timed out, of those that compiled |
|---|---:|---:|---:|---:|---:|---:|
| `argument` | 27 | 6 | 0 | 2 | 19 | 75% |
| `arithmetic` | 34 | 27 | 3 | 2 | 2 | 94% |
| `bitwise` | 18 | 12 | 0 | 4 | 2 | 75% |
| `checked` | 4 | 3 | 0 | 1 | 0 | 75% |
| `constant` | 35 | 27 | 1 | 7 | 0 | 80% |
| `copy` | 5 | 3 | 0 | 2 | 0 | 60% |
| `extremum` | 19 | 16 | 0 | 3 | 0 | 84% |
| `index` | 32 | 20 | 0 | 1 | 11 | 95% |
| `logical` | 40 | 39 | 1 | 0 | 0 | 100% |
| `refusal` | 21 | 16 | 2 | 2 | 1 | 90% |
| `relational` | 48 | 42 | 1 | 5 | 0 | 90% |
| `shift` | 16 | 8 | 1 | 7 | 0 | 56% |
| `statement` | 31 | 26 | 0 | 1 | 4 | 96% |
| **all** | 330 | 245 | 9 | 37 | 39 | 87% |

213 mutants died at stage 1, 23 at stage 2, 18 at stage 3; no kill was
refused as flaky. Each of the nine that ran past their stage's timeout loops
or waits for ever (a loop's step `+ 1` made `+ 0` in `JoinExec`'s and
`ExchangeExec`'s cuts, `ParallelDrain`'s stop refused or its `!` dropped, a
CSV scan's block shifted to none, `SharedResult` claimed as its own waiter,
`DataJob`'s event loop counting past its tasks, a footer walk that never
meets its end), and the load as each ended was under 50, so none was run
again. Of the 39 stillborn, 19 are `argument`'s, whose swap of two
arguments of one kind mostly swaps two of different types (it knows no
types), and 11 `index`'s.

Of the 37 survivors, 17 now have a test that fails with the mutant applied
(each checked in the campaign's worktree, 14 tests), one is in the ledger,
and 19 stay open: 15 believed equivalent but held by the quarter rule (a
mutant no answer shows: a counter's start, a shift where the value is never
negative, a symmetric function's arguments swapped, a cache's or an array's
growth), and four out of a test's reach (a window of more than 2^31 rows'
chunks, a scramble that records no kinds, a metamorphic draw's lower bound,
a file parquet-mr reads in pieces)
([gotchas.md](gotchas.md#what-the-2026-11-23-mutation-campaign-held-out-held-for-the-user)):

| mutant | where | operator | the line | mutated | what became of it |
|---|---|---|---|---|---|
| m010 | `sql/exec/SortExec.scala:1136` | constant | `tree(0) = if (k == 1) 0 else winners(1)` | `tree(0) = if (k == 0) 0 else winners(1)` | open, believed equivalent |
| m017 | `sql/exec/JoinExec.scala:783` | refusal | `if (!hasNext) throw new NoSuchElementException("no batch left")` | `if (!hasNext) ()` | test: `JoinSwapTest.aJoinsPartitionReadPastItsEndRefusesNext` |
| m020 | `sql/exec/JoinExec.scala:1174` | shift | `h ^= (h >>> 16)` | `h ^= (h >>> 17)` | test: `ExchangeExecTest.theJoinsBucketHashIsMurmursFinalizerAndALongsHashCode` |
| m021 | `sql/exec/JoinExec.scala:1198` | bitwise | `val v = tv.values(row); (v ^ (v >>> 32)).toInt` | `val v = tv.values(row); (v \| (v >>> 32)).toInt` | test: `ExchangeExecTest.theJoinsBucketHashIsMurmursFinalizerAndALongsHashCode` |
| m030 | `sql/plan/Ops.scala:922` | bitwise | `next = (next + 1) & 3` | `next = (next + 1) \| 3` | test: `ExprBatchTest.aTextKernelAsksOnceForEachOfFourInstances` |
| m046 | `sql/exec/WindowExec.scala:189` | constant | `var peakBuffered: Long = 0L` | `var peakBuffered: Long = 1L` | open, believed equivalent |
| m048 | `sql/exec/WindowExec.scala:309` | refusal | `throw new IllegalStateException(s"a window holds at most $most chunks of rows a partition")` | `()` | open, out of a test's reach |
| m055 | `sql/exec/WindowExec.scala:649` | shift | `out(name >>> shift).asInstanceOf[LongVector].set(name & mask, v)` | `out(name >> shift).asInstanceOf[LongVector].set(name & mask, v)` | open, believed equivalent |
| m061 | `read/parquet/ColumnChunkReader.scala:455` | bitwise | `(a(at) & 0xff) \| (a(at + 1) & 0xff) << 8 \| (a(at + 2) & 0xff) << 16 \| (a(at + 3) & 0xff) << 24` | `(a(at) & 0xff) \| (a(at + 1) & 0x7F) << 8 \| (a(at + 2) & 0xff) << 16 \| (a(at + 3) & 0xff) << 24` | test: `PageDecoderTest.aPagesLengthReadsWholeWithEveryHighBitSet` |
| m070 | `write/parquet/ColumnEncoder.scala:269` | arithmetic | `plainSize += 4L + b.length` | `plainSize += 4L - b.length` | test: `ParquetRoundtripTest.aPlainPageEndsOnceItsBytesReachNineTenthsOfThePageSize` |
| m072 | `write/parquet/ColumnEncoder.scala:325` | extremum | `if (id >= entryPage.length) entryPage = java.util.Arrays.copyOf(entryPage, math.max(id + 1, entryPage.length * 2))` | `if (id >= entryPage.length) entryPage = java.util.Arrays.copyOf(entryPage, math.min(id + 1, entryPage.length * 2))` | open, believed equivalent |
| m073 | `write/parquet/ColumnEncoder.scala:329` | relational | `if (plainSize >= pageBytes \|\| rows >= pageRowLimit) writePage()` | `if (plainSize > pageBytes \|\| rows >= pageRowLimit) writePage()` | test: `ParquetRoundtripTest.aPlainPageEndsOnceItsBytesReachNineTenthsOfThePageSize` |
| m075 | `write/parquet/ColumnEncoder.scala:399` | checked | `BytesInput.concat(BytesInput.fromInt(Math.toIntExact(levels.size)), levels, values)` | `BytesInput.concat(BytesInput.fromInt((levels.size).toInt), levels, values)` | open, believed equivalent |
| m076 | `write/parquet/ColumnEncoder.scala:659` | shift | `while (i < 8) { buf(len + i) = (v >>> (8 * i)).toByte; i += 1 }` | `while (i < 8) { buf(len + i) = (v >> (8 * i)).toByte; i += 1 }` | ledger |
| m083 | `sql/exec/KeyedRows.scala:133` | copy | `firstRow = java.util.Arrays.copyOf(firstRow, groups * 2)` | `firstRow = java.util.Arrays.copyOf(firstRow, (groups * 2) - 1)` | open, believed equivalent |
| m084 | `sql/exec/KeyedRows.scala:235` | constant | `out(r) = if (KeyHash.zero) 0L else mix(out(r))` | `out(r) = if (KeyHash.zero) 1L else mix(out(r))` | open, believed equivalent |
| m089 | `read/csv/CsvByteParser.scala:90` | constant | `private[csv] var refills, compactions, growths = 0` | `private[csv] var refills, compactions, growths = 1` | test: `CsvByteParserTest.aFileTheBufferHoldsIsReadWithNoRefill` |
| m099 | `read/csv/CsvByteParser.scala:420` | shift | `val BufferBytes: Int = Metamorphic.int("csv_buffer_bytes", 1 << 20, 1, 1 << 20)` | `val BufferBytes: Int = Metamorphic.int("csv_buffer_bytes", 1 << 20, 1, 1 >> 20)` | test: `read/csv:csv_reader_seeded_test` (`CsvReaderTest` under a metamorphic seed) |
| m100 | `core/ParallelDrain.scala:123` | extremum | `val tasks = Vector.fill(math.max(1, math.min(inFlight, n)))(Scheduler.submit(new Callable[Unit] {` | `val tasks = Vector.fill(math.min(1, math.min(inFlight, n)))(Scheduler.submit(new Callable[Unit] {` | test: `ParallelDrainTest.partitionsAreReadAsManyAtOnceAsInFlightAllows` |
| m101 | `core/ParallelDrain.scala:123` | argument | `val tasks = Vector.fill(math.max(1, math.min(inFlight, n)))(Scheduler.submit(new Callable[Unit] {` | `val tasks = Vector.fill(math.max(1, math.min(n, inFlight)))(Scheduler.submit(new Callable[Unit] {` | open, believed equivalent |
| m113 | `read/csv/CsvSplit.scala:79` | arithmetic | `val n = ((size - dataStart + target - 1) / target).toInt` | `val n = ((size - dataStart + target + 1) / target).toInt` | test: `CsvByteParserTest.aFileOfTwoRangesBytesIsCutInTwo` |
| m131 | `sql/plan/KeyOrder.scala:169` | argument | `private final class NullOrder(asc: Boolean, nullsFirst: Boolean) extends KeyOrder(asc, nullsFirst) {` | `private final class NullOrder(asc: Boolean, nullsFirst: Boolean) extends KeyOrder(nullsFirst, asc) {` | open, believed equivalent |
| m142 | `read/parquet/PageCodecs.scala:353` | shift | `(header >>> 1) & 3 match {` | `(header >> 1) & 3 match {` | open, believed equivalent |
| m162 | `core/IndexSort.scala:67` | copy | `System.arraycopy(src, lo, dst, lo, len)` | `System.arraycopy(src, lo, dst, lo, len - 1)` | test: `IndexSortTest.aRangeWhoseHalvesComeOutInOrderIsCopiedWhole` |
| m208 | `sql/exec/PhysicalPlanner.scala:757` | bitwise | `val staleBits = ((id + partition + ordinal) & 1) == 1` | `val staleBits = ((id + partition + ordinal) \| 1) == 1` | open, out of a test's reach |
| m213 | `read/parquet/ParquetReader.scala:581` | relational | `require(maxPageBytes >= 1, s"a parquet page may hold 1 byte or more, not $maxPageBytes")` | `require(maxPageBytes > 1, s"a parquet page may hold 1 byte or more, not $maxPageBytes")` | test: `ParquetRoundtripTest.aReaderTakesAPageCeilingOfOneByte` |
| m222 | `write/parquet/ParquetWriter.scala:301` | shift | `Metamorphic.int("parquet_page_bytes", DEFAULT_PAGE_SIZE, 1 << 10, DEFAULT_PAGE_SIZE),` | `Metamorphic.int("parquet_page_bytes", DEFAULT_PAGE_SIZE, 1 << 11, DEFAULT_PAGE_SIZE),` | open, out of a test's reach |
| m245 | `job/DataJob.scala:329` | constant | `while (remainingInputs > 0 \|\| remainingTasks > 0) {` | `while (remainingInputs > 1 \|\| remainingTasks > 0) {` | test: `DataJobTest.aJobOfNoTableWaitsForItsInputAndWarnsOfIt` |
| m253 | `job/DataJob.scala:893` | relational | `while (r < b.numRows && emitted < maxRows) {` | `while (r < b.numRows && emitted <= maxRows) {` | test: `DataJobTest.aFailingValidationsSampleKeepsTenRows` |
| m283 | `core/IoDoor.scala:160` | constant | `while ({ n = try channel.read(buf) catch { case e: IOException => throw failed(Op.Read, path, e) }; n >= 0 }) {` | `while ({ n = try channel.read(buf) catch { case e: IOException => throw failed(Op.Read, path, e) }; n >= 1 }) {` | open, believed equivalent |
| m293 | `read/parquet/ParquetFooter.scala:329` | extremum | `block.limit(math.min(block.capacity.toLong, until - pos).toInt)` | `block.limit(math.max(block.capacity.toLong, until - pos).toInt)` | open, out of a test's reach |
| m296 | `read/parquet/ParquetFooter.scala:425` | shift | `val delta = h >>> 4` | `val delta = h >> 4` | open, believed equivalent |
| m306 | `read/csv/PathGlob.scala:89` | relational | `if (firstGlob < 0) path` | `if (firstGlob <= 0) path` | open, believed equivalent |
| m313 | `sql/exec/ExchangeExec.scala:177` | relational | `if (nullKeyRowsHere > 0L) metricsNode.counters(ExchangeExec.IdxKeyNullCount).add(nullKeyRowsHere)` | `if (nullKeyRowsHere >= 0L) metricsNode.counters(ExchangeExec.IdxKeyNullCount).add(nullKeyRowsHere)` | open, believed equivalent |
| m320 | `sql/exec/HashPartitioner.scala:51` | statement | `java.util.Arrays.fill(out, 0, n, 0)` | `(deleted)` | test: `ExchangeExecTest.aPartitionerOfNoKeySendsEveryRowToShardZero` |
| m321 | `sql/exec/HashPartitioner.scala:51` | constant | `java.util.Arrays.fill(out, 0, n, 0)` | `java.util.Arrays.fill(out, 0, n, 1)` | test: `ExchangeExecTest.aPartitionerOfNoKeySendsEveryRowToShardZero` |
| m326 | `sql/exec/HashPartitioner.scala:119` | index | `while (r < n) {` | `while (r < n + 1) {` | open, believed equivalent |

## Performance regression guard

[`docs/benchmarking.md`](benchmarking.md) is the full reference for the
instrumentation framework, microbench harness, macro bench runner, and
the perf-tagged regression test. Short summary:

- `_perf.json` per task with the operator tree + per-task CPU / allocation /
  GC deltas. Enable via per-task `options.metrics = "true"`, sysprop
  `transformer.metrics.enabled`, or env var `TRANSFORMER_METRICS_ENABLED`.
- Microbenches under `//benchmarks/micro/` (JMH via the programmatic
  Runner pattern). The most important is `DisabledOverheadBench` which
  gates the disabled-path overhead at < 1%.
- Macro bench under `//benchmarks/macro/`: drives the deploy jar N times,
  aggregates per-task wall-time statistics, diffs against a checked-in
  baseline. Checked-in baselines: `benchmarks/baseline/jaffle_shop.json`
  (spill-off) and `benchmarks/baseline/jaffle_shop_spill.json` (spill-on).
  Polymarket is dev-local (`benchmarks/baseline/local.polymarket.json`,
  gitignored).
- `jaffle_regression_test` and `jaffle_spill_regression_test` are the
  perf-tagged JUnit guards, one a mode. Opt-in via `--test_tag_filters=perf`. Re-capture baselines after intentional perf
  changes — see the procedure in
  [`docs/benchmarking.md` §5](benchmarking.md#5-regression-guard).
- `bench/spill_file_cost_test`, also perf-tagged, holds one small spill file's
  write and read back under 2 ms, warm (it was 12 ms, almost none of it data;
  about half a millisecond since plans/testing/05): a bound far above what it
  costs, so it fails only on a regression to setup that costs per file.

# Code map

Where the bulk of the code lives, and the external reference material that's
useful when a request is ambiguous. Keep this list trimmed to the actually-
biggest files (or the ones that disproportionately attract changes) — it's a
navigation hint, not a comprehensive directory listing.

## File-size hot spots

- `sql/plan/LogicalBuilder.scala` (~2000 LOC) — largest file in `sql/plan`.
  Pattern matches every JSqlParser expression node, dispatches SELECT shapes,
  and (for
  outermost-scope `WITH` CTEs) emits placeholder `PendingCteView` scans +
  collects `CteDef`s into a `BuiltQuery`, which `sql/exec/CteResolver.scala`
  later inlines or materializes (see [architecture §6b](architecture.md#6b-cte-resolution-inline-vs-materialize)).
  If you're adding a syntax feature, this is probably where it lands.
- `sql/plan/UnsupportedClauses.scala` (~920 LOC) — the rejection pass that runs
  before binding, and its audit: for each of the ~60 JSqlParser classes the
  binder reaches, every getter the binder does not read, as a rejection (clause,
  advice, example SQL) or inert (with the reason). Most of the length is that
  table, and the second table, `Constructs`: what SQL calls each construct the
  binder refuses by name, which `refusal` turns into its message, and a third,
  `UnnamedConstants`: the constants of an enum the binder matches on that it
  needs no case for. Teaching
  `LogicalBuilder` a clause means deleting its entry here;
  `sql/plan:unsupported_clauses_test` enforces it (see
  [architecture §10](architecture.md#10-nothing-the-parser-accepts-is-silently-dropped)).
- `gui/JobSession.scala` (~900 LOC) — mutable FX-thread state for the GUI;
  also tracks per-input UI state (Pending/Loading/Loaded/Failed) now that
  inputs flow through the unified scheduler. `hydrateRunRecords` is the part
  that rebuilds a finished run from `job.json` and the `_run.json` records —
  which record is a task's, what to fall back to, and what to warn about; the
  `Hydration` oracle in `fuzz/dag_scheduler_fuzz_test` checks it on every
  generated run. Builds without JavaFX as `gui:session`.
- `sql/exec/AggregateExec.scala` (~1900 LOC) — biggest file. Every `AggState` subclass
  plus the codec / LongHashMap GROUP BY paths. Primitive states
  (`CountStarState`, `CountState`, `CountIfState`, `LongSumState`,
  `DoubleSumState`, `AvgState`, `MinMaxState`) override `updateBatchAt` to
  read typed `ColumnVector`s directly for the no-GROUP-BY fast path.
  Each spillable state additionally implements `writeSelf` / `readSelf`;
  the `AggSpiller` helper at the bottom of the file
  handles per-partition parquet flush + fold-back at emit time.
- `sql/exec/SortExec.scala` (~1180 LOC) — `SortExec` and `TopNExec`, and what
  both build on: `SortLayout` (where each key is read: a column in place, any
  other computed once a batch), `SortRun` (a partition's rows in typed chunks,
  what they hold, their sort by `IndexSort` and their gather; `comparator`,
  the order of named rows, a first key with no NULL read from its arrays;
  `NameSorter`, ranges of rows sorted with the first key gathered into longs,
  which a window sorts each partition with), the cursors a
  merge reads runs through (in memory, or a spilled run's parquet file), and
  `LoserTree`, the stable merge; see
  [architecture §2e](architecture.md#2e-sorts-typed-runs-a-stable-merge-and-top-n).
- `sql/exec/AggStateSerde.scala` (~110 LOC) — dispatcher that pairs
  `AggExpr` types with the right `AggState` subtype for round-trip
  serialization. `isSpillable` gates the operator-level switch (false for
  the DISTINCT aggregates, `CountDistinctState` and `DistinctState`).
- `core/Spill.scala` (~300 LOC) — temp-dir lifecycle, per-operator subdir
  allocation (`OperatorSpillDir`, whose `closeOnDrain` wipes the subdir
  when an operator's output iterator drains or is closed), `ColumnarBatch`
  byte estimator, and the `effectiveThresholdBytes` helper that turns
  `ExecutionOptions` into a concrete flush threshold (`thresholdFormula`, a
  default `--config=metamorphic` draws below, architecture §3k). `core/Closing.scala`
  holds the close protocol's helpers (architecture §3h) and
  `core/LeakAudit.scala` the `--config=leaks` audit.
- `core/ExecutionOptions.scala` (~190 LOC) — per-query knobs threaded from
  `DataJob.runOneTask` to spill-capable operators, and the sizes a query
  carries to them (`chunkRows`, `spillBuckets`, plans/testing/21). `fromOutputOptions`
  parses the `output.json` `options` map with tolerance for typos.
- `job/DataJob.scala` (~1090 LOC) — runner orchestration: unified input + task
  DAG scheduler (`runUnifiedDag`), writeOutput, validation re-read, per-status
  `_run.json` writes + per-failure `_validation-<slug>.csv` sample writes +
  per-job `job.json` write + the run's warnings (inputs that failed to load,
  consistency checks, a progress listener that threw). The order a task's directory is written in, and what a
  failure leaves there, is `job/OutputDirectory.scala`'s, which `DataJob` and
  the GUI's `ResultPersister` both call.
- `sql/plan/Expr.scala` (~930 LOC) — `Expr` ADT plus `eval` and `evalVec`
  per subtype (`CastExpr` the binder's casts, `DecimalCastExpr` a query's
  `CAST(x AS DECIMAL(p,s))`). `FuncExpr`, `CaseExpr`, `InListExpr`, `LikeExpr` each carry
  an `evalVec` override; the rest of the hot subtypes delegate to `VecOps`.
  `SwitchCaseExpr` and `BetweenExpr` read a `RAND()` operand once, and the
  `Expr` companion's `readsRandom` says which expressions read RAND().
- `sql/plan/Ops.scala` (~1300 LOC) — `Ops` (row-at-a-time binary ops, and
  `eq` / `cmp`, the engine's one equality and total order, with the
  primitives each type orders by, which a sort's `KeyOrder` calls too), `Casts` (the
  binder's casts, and `toWrittenDecimal`, a query's cast to DECIMAL),
  `Decimals` (the declared type of each decimal result, the type that holds
  two decimals, and the one function both paths compute and fit a value
  with), and `VecOps` (one specialized loop per (op,
  output type) pair, which is most of the length). The comparison contract
  both `Expr` paths follow — integers as longs (`asLongs`), a pair with a
  float in it as doubles (`doublesCompare`, whose doc holds the `NaN` /
  `-0.0` rules), two strings, dates or timestamps by their own arrays,
  anything else through `Ops` (`genericCompare`) — is chosen in
  `VecOps.compare`, and with a constant on one side in `compareScalar`; see
  [architecture §5a](architecture.md#5a-vectorized-expression-evaluation-evalvec).
- `sql/plan/FunctionCatalog.scala` (~590 LOC) — every function a query can
  call, one `Entry` each (name, aliases, kind, arities, parameters, result
  rule, NULL rule, domain, run-time errors, vector path, window and
  `DISTINCT` use, ledger ids), the builders of what an aggregate, a window
  function or a clock keyword binds to, and the CAST target names, a
  DECIMAL's read with its precision and scale. The binder
  binds by it and matches no name itself.
- `sql/plan/Funcs.scala` (~620 LOC) — the scalar functions' implementations.
  `Funcs.signature` is the catalog's lookup of a call's parameters and return
  type; `Funcs.apply` is the row-form dispatcher; `Funcs.applyVec` +
  the `VecFuncs` object carry the vectorized implementations for the hot
  subset (COALESCE, string ops, ABS/FLOOR/CEIL/ROUND/TRUNC, IF, NULLIF,
  SUBSTRING), sharing `substring`, `length` and `trim` (code points, spaces)
  and `Rounding` with the row form.
- `gui/ResultsTabPane.scala` (~540 LOC) — partition picker + background
  output loader + validation cards + run-log rendering; its rows are a
  `DataGrid`.
- `gui/VimEngine.scala` (~2050 LOC) — the SQL editor's vim mode: the
  `VimBuffer` host trait, then the engine in sections (key dispatch, running a
  command, motions, ranges and vim's exclusive-motion rules, operators,
  registers, simple changes, visual mode, insert mode, repeat and macros, the
  command line and ex commands, undo). Its grammar is `VimCommand.scala`
  (~430 LOC: the command ADT and `VimParser`) and its text arithmetic
  `VimText.scala` (~790 LOC: words, paragraphs, objects with vim's
  current_word and current_par ported, vim regex). A new
  command is an `Action` there and a case in `execute` here; see
  [extending.md](extending.md#extend-the-gui).
- `read/parquet/ParquetReader.scala` (~1,090 LOC) — `ParquetReader` (the
  footer pass that packs row groups into partitions and checks every file of
  a glob against the first and every column chunk against the file's end,
  the reader's own exceptions and what of parquet-mr's it wraps, and
  `PageCheck`, which walks a row group's page headers in the bytes its read
  reads before parquet-mr parses them), `ParquetPartitionIterator`, which reads a
  partition's row groups and refuses what does not read, and
  `LocalParquetFile`, the `java.nio` `InputFile` parquet-mr reads through.
  Its pages are decoded by `ColumnChunkReader.scala` (~970 LOC): a page's
  definition levels and values in bulk (`RleHybrid`, `PlainValues`,
  `DictionaryValues` over a `ChunkDictionary`, `DeltaStrings`, parquet-mr's
  own readers for the rare encodings, their delta streams walked first by
  `Deltas`), and `decodeValues`, one case per `ParquetColumns.Decoding`.
  Reading a new kind of parquet column is a `Decoding` case in
  `ParquetColumns.scala` plus its case in `decodeValues`. Why a footer
  parquet-mr refused does not read is `ParquetFooter.scala` (~430 LOC), with
  `CompactThrift`, the Thrift walker that holds every length to the bytes
  left, over a footer or over a page header in the file. `PageCodecs.scala`
  (~440 LOC) decompresses every codec's pages, each size checked against its
  frame or its codec's expansion and the ceiling first, without waiting for
  a native library.
- `write/parquet/ParquetWriter.scala` (~730 LOC) — `ParquetWriter` (one file,
  staged under a temp name and committed: `write` encodes on the calling
  thread, `writeSliced` a slice of rows at a time on the pool, appended in
  order, `finish` lists each chunk's encodings in the footer in the format's
  order, `orderEncodings`), `writePartitioned` (part files written at once,
  committed together), `PageSizes` (where a page ends and a dictionary falls
  back, given to each), and `RowGroupEncoder`, a row group's `ColumnEncoder`s
  over parquet-mr's page store.
- `write/parquet/ColumnEncoder.scala` (~690 LOC) — one column chunk's pages
  from the vectors, as parquet-mr's v1 column writer encodes them (levels,
  dictionary with its fallbacks, page ends, statistics, a float's NaN left
  out). Writing a new `DataType` is a case in its `write` and in
  `ParquetSchema.toMessageType`, a row in
  `ourEncoderWritesWhatParquetMrsWriterWrites`, and its column in
  `fuzz/parquet_writer_fuzz_test` (extending.md, "Write a new parquet type or
  encoding").
- `sql/exec/KeyedRows.scala` (~370 LOC): a hash join's build rows grouped
  by a key a long does not hold, and a window's rows by partition (a NULL
  equal to a NULL, rows held in chunks), and `JoinKeys`, the key hash a
  column at a time and the key equality, one case a type. A new `DataType` a join can
  key on needs a case in `JoinKeys` and a place among `keyed_rows_test`'s
  types, which holds `JoinKeys` to `KeyCodec`.
- `core/ColumnarBatch.scala` (~860 LOC) — defines ten `ColumnVector`
  subclasses, each with its typed copies (`copyTo` a cell, `copyRange` a run
  of rows, `gather` by a selection and `gatherChunks` from a sort's chunks),
  which are most of the length. Adding a new `DataType` requires a new vector
  + companion case in `ColumnVector.allocate`, and a `KeyOrder` case.
- `gui/GraphCanvas.scala` (~345 LOC) — the canvas both GUIs draw graphs on:
  pan/zoom, the dot grid, cards, edges, fitting text, and `GraphOverlay` (the
  zoom controls). `gui/DagCanvas.scala` (~270 LOC) draws the job's DAG on it
  (per-input load state beside per-task status, `DagOverlay`'s status counts),
  and `viewer/LineageCanvas.scala` (~450 LOC) a table's lineage, or the
  whole folder's (cards that show their names alone, wrapped, when zoomed
  out; `LineageOverlay`, the switch between the two and the counts).
- `gui/ChartCanvas.scala` (~720 LOC) — a query's chart on a plain canvas:
  the layout (legend, Y's ticks, X's labels flat or aslant and thinned), a
  paint method per kind (bars, lines and areas, dots, the pie and its list),
  the pointer's reading (`hit`, `tip`, `paintTip`) and `image`, the paint
  again at a scale for a PNG. What it paints comes from `gui:chart`:
  `gui/ChartData.scala` (~470 LOC: `ChartSpec` and `fit`, then `Builder`,
  one pass into accumulators per X and series, then the series in order,
  folded into Other) and `gui/ChartScale.scala` (~190 LOC: ticks and labels).
  `gui/ChartPane.scala` (~350 LOC) is the Chart tab around it.
- `viewer/InspectorPane.scala` (~550 LOC) — the data viewer's inspector tab:
  its header (status, dataset and run, the SQL name, Query, a dataset's run
  picker), its views built as each is first turned to, Back and Forward, and
  the grid views (`SamplePane`, `ColumnsPane`, `TablesPane`). The Details view
  is `viewer/DetailsPanel.scala` (~340 LOC); the tabs around them are
  `viewer/ViewerTabs.scala` (~270 LOC: query tabs, the preview tab).
- `sql/exec/JoinExec.scala` (~1280 LOC) — the hash join's four paths
  (broadcast in the probe side's partitions, in waves, per shard, grace
  hash), each streaming its output, with build/probe role mirroring, the
  LongHashMap fast path, and per-batch `evalVec` key extraction for computed
  join keys on both sides. `ProbeCursor` is the one probe body every path
  shares: it stops after any row or candidate pair and goes on later, and
  writes selection vectors from which `Output` gathers each column of a
  batch; a residual condition is evaluated over a chunk of candidate pairs.
  The build side is one compacted batch (`BuildSide`, `IntList` row lists).
  Grace hash buckets both sides into K=16 disk parquet files via
  `fmix32(hash(joinKeys)) % K` on its first pull and joins the bucket pairs
  one after another as its output is pulled; per-bucket unmatched-build
  tracking preserves outer-join semantics. `SharedResult.scala` holds the
  trait and the publication (`SharedOnce`) a broadcast join's build side
  shares with an exchange's shards.
- `sql/exec/WindowExec.scala` (~720 LOC) — rows held in `SortRun` chunks
  with each spec's partition and order keys beside them (over a whole input
  the child's partitions read in parallel, `ParallelDrain.eachPartition`, one
  run each, in partition order); each spec's partitions grouped by
  `KeyedRows.partitions`, sorted by a `NameSorter`, and every window's
  values written into a vector a chunk (`Partition`, a sorted partition's
  rows by position; `RowArgs`, an aggregate's arguments at one row). Bucketed
  spill routes child rows into K=16 disk parquet buckets by
  `fmix32(hash(partitionKey)) % K` and processes each bucket through the same
  in-memory pipeline — every row sharing a partition key collocates in one
  bucket so LAG/LEAD/frame correctness is preserved.
- `core/HashKeys.scala` (~955 LOC) — `KeyCodec` (`PackedBytesCodec`,
  `ObjectArrayCodec`, `SingleObjectKeyCodec`, `EmptyKeyCodec`, and
  `decimalKey`, the one spelling a decimal key is stored in) + `BytesKey` /
  `ObjectArrayKey` / `SingleObjectKey` wrappers + `LongHashMap[V]`
  (open-addressing primitive-long-keyed map for the single-Long fast path in
  HashAggregate / HashJoin). Used by every
  pipeline-breaking operator that keys into a HashMap (HashAggregate /
  Distinct; a join and a window's partitions group rows by `KeyedRows`). See
  [architecture.md §2a](architecture.md#2a-keycodec--packed-keys-for-pipeline-breakers).
- `core/Scheduler.scala` (~160 LOC) — the shared `ForkJoinPool` every parallel
  call site funnels through. Daemon threads, default size `2 × availableProcessors`
  (override via `transformer.scheduler.parallelism` system property or
  `TRANSFORMER_SCHEDULER_PARALLELISM` env var). `Submitted.await` rethrows a
  failed task's own exception on the waiting thread.
- `core/metrics/` — in-tree instrumentation framework. `MetricsCollector.scala`
  (global default + ThreadMXBean helpers + GC sample), `MeteredIterator.scala`
  (the `final class` wrapper applied to operator iterators at planner time),
  `MetricsNode.scala` (`Array[LongAdder]` counter container, one per
  operator), `OperatorMetrics.scala` + `QueryMetrics.scala` (immutable
  snapshots + hand-rolled serializers), `TaskMetricsRecord.scala` (the
  `_perf.json` on-disk record, read by `core/Json.scala`, the one JSON
  reader, which sits in `core/` so the metrics and the `job/` module both
  reach it). See [docs/benchmarking.md](benchmarking.md)
  for the consumer-facing surface and [architecture.md §2d](architecture.md#2d-per-operator-instrumentation-opt-in)
  for the planner-wrap pattern.
- `benchmarks/micro/` — JMH microbench harness (Pattern B / programmatic
  Runner). 10 benchmarks covering hot kernels (`KeyCodec`, `ExprEval`,
  `SortComparator`, `ParquetDecode`, `ColumnarBatch`, `AggStateSerde`,
  `SpillEstimate`, `ExternalSortMerge`) plus `DisabledOverheadBench`
  which gates the disabled-path overhead at < 1% and `SmokeBench` for
  "is JMH wiring alive". JMH artifacts are scoped to this package — no
  production / example deploy_jar pulls them in.
- `benchmarks/macro/` — macro-bench runner + diff tool. `MacroBenchRunner`
  invokes a deploy jar N times via ProcessBuilder with
  `TRANSFORMER_METRICS_ENABLED=1`, aggregates per-task wall-time stats
  (median / p95 / stddev) and emits a single result JSON. `BenchDiff`
  compares two of those JSONs and exits non-zero on regression. Driven
  by the perf-tagged regression tests under
  `//src/test/scala/com/transformer/bench/` and by the manual baseline
  regeneration procedure documented in `docs/benchmarking.md`.
- `benchmarks/baseline/` — checked-in macro-bench baselines.
  `jaffle_shop.json` (spill-off) and `jaffle_shop_spill.json` (spill-on)
  are the regression-guard baselines for the jaffle workload;
  `polymarket.json.example` is a template (the real polymarket baseline
  is gitignored — `local.polymarket.json`). Re-capture by running the
  macro bench runner; see `docs/benchmarking.md` for the procedure.

### Test suites

- `src/test/scala/com/transformer/sql/plan/ExprBatchTest.scala` (~2000 LOC)
  — the parity gate for every `Expr.evalVec` override. New overrides extend
  this first; see [testing.md](testing.md) for the coverage matrix.
- `src/test/scala/com/transformer/slt/Database.scala` (~1200 LOC) — the
  tables an slt script builds, held as rows, and the `Dialect`s that read
  them: this repo's own, SQLite's, CockroachDB's, DataFusion's (with its VALUES
  and CSV-backed external tables), RisingWave's TPC-H and DuckDB's (its casts
  where a value is stored, its settings set aside); a column of a type the
  engine has not left out, a view recomputed when its tables change.
- `src/test/scala/com/transformer/slt/Script.scala` (~760 LOC) — the reader
  of every script format: SQLite's as DuckDB extends it, CockroachDB's,
  sqllogictest-rs's and DuckDB's own, whose loops it unrolls (`unroll`) and
  whose `require` and `mode skip` it reads.
- `src/test/scala/com/transformer/slt/SparkImport.scala` (~1330 LOC) — the
  converter that writes `src/test/slt/spark/` from Spark's golden files (the
  files of `Sources`, `postgreSQL/`'s among them, with the tables Spark's
  suite makes for those, `SuiteTables`): their parse, the rewrites (a
  temporary view of a VALUES list made a table of Spark's types for it) and
  what the engine lacks (`Rewrite`), a statement the runner cannot carry out
  left out with what reads its table (`statement`), the run of each record on
  the engine under the baseline and every mode (`Engine.divergence`, which
  holds a record a mode answers otherwise or fails on), and the rules that put
  a difference down to the ledger (`Rules`, `divideDoubles`); see
  [extending.md](extending.md), "Importing a Spark test file".
- `src/test/scala/com/transformer/slt/AgreedCorpus.scala` (~870 LOC) — the
  tool that writes `src/test/slt/agreed/`: each case through `psql`, `duckdb`
  and the engine, the normalization rules (`Normalize`), the triage
  (`triage`, `decimalByDesign`, `doublePrecision`), each record run under every
  mode before it is written, and the scripts and the report; see
  [testing.md](testing.md#sql-logic-tests), "The agreed corpus".
- `src/test/scala/com/transformer/fuzz/` (~28600 LOC) — the hand-rolled
  property-based testing harness (`Rng`, `Props`, `Shrinker`, `RowOracle`), the
  generators (`ExprGen`, `DataGen`, `QueryGen`, `MetaQueryGen` for SQL,
  `SqlTextGen` for SQL text, `JobDagGen` for whole jobs, `ParquetGen` (~730 LOC)
  for parquet files parquet-mr writes, `ParquetWriterGen` for tables the
  engine's writer writes, `CsvTextGen` for CSV data and text),
  `PortableSql` (~700 LOC), which prints the generators' queries as SQL the
  engine, Postgres and DuckDB read alike, `AgreedGen`, the agreed corpus's
  cases per feature, and the oracles under `oracle/` (`ExprParity`, `ModeDifferential`,
  `MetaModeDifferential`, `Tlp`, `NoRec`, `JoinCommutativity`,
  `AggDecomposition`; `CleanRejection`, `NoSilentDrop` and `SyntaxEquivalence`
  for the frontend; `DagSchedule` for the job-level DAG scheduler; and
  `ParquetDifferential`, `ParquetWriterDifferential` (~620 LOC), `CsvRoundTrip`
  and `InferenceRoundTrip` for the file formats). `SqlTextGen.scala` (~1150 LOC) is the largest:
  most of it is data, the honoured-clause templates, the spelling shapes and the
  mutation vocabulary. See
  [testing.md §Property-based testing](testing.md#property-based-testing-fuzz)
  and the recipes in [extending.md](extending.md#add-a-property--generator).

## Useful pointers

- **The brief:** [`INIT.md`](../INIT.md) at the repo root. Read it if a
  request is unclear about intended behavior.
- **The reference project:** `~/grid-game` — Bazel + rules_scala setup,
  BUILD file conventions, and JavaFX-on-Bazel wiring (platform classifier
  jars, Canvas + GraphicsContext rendering, mutable-state-with-manual-
  refresh UI pattern) match this repo's GUI module directly.
- **JSqlParser docs:** search `net.sf.jsqlparser` on Maven Central / GitHub.
  The jar at
  `/private/var/tmp/_bazel_owenchristie/.../jsqlparser-5.2.jar` can be `unzip
  -l`'d to inspect available classes — useful when guessing class names.

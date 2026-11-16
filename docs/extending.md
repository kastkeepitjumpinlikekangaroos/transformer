# Extending the project

Step-by-step recipes for the common "add a thing" tasks. Each recipe assumes
you've skimmed [architecture.md](architecture.md) so you know where the
relevant module lives, and that you'll follow the workflow in
[testing.md](testing.md) (unit test, jaffle end-to-end, update docs).

## Add a scalar SQL function

1. Add an entry to `FunctionCatalog.Entries` in `sql/plan/FunctionCatalog.scala`:
   its name and aliases, its kind (`Scalar`, or `Flow` for one that answers with
   one of its arguments), the arities it takes, what each argument must be
   (`Param.Number`, `Param.Integer` for a count such as a scale or a position,
   `Param.Text`, `Param.Branch` for a value it may answer with, `Param.Compared`
   for one it compares, `Param.Condition` for a truth value), the rule its
   result's type follows (`Result.Fixed`, `FirstArgument`, `Branches`,
   `Rounded`, which reads a scale written as a number), what a NULL argument
   does, the arguments outside its domain that answer NULL, the errors it can
   raise while running (each also in `CleanRejection.DataErrors` and
   `ExprParity`'s owned set, [testing.md](testing.md)), whether it has a vector
   path, and the ids of the ledger's rows its rules follow (`docs/gotchas.md`,
   "Answers that differ from other engines by design"). That entry is the whole
   of its binding: `LogicalBuilder` binds every call by its entry, checks every
   argument against its `Param` (`Analyzer.checkArgument`), so the function
   never meets a value it cannot take while running, and refuses every other
   arity; a kind none of these say is a new `Param` and a new case in
   `bindArguments` or `checkArgument`, not an argument left unchecked. No name
   is matched as a string in the binder. `ExprGen` and `SqlTextGen` draw the new
   function from the catalog by its parameters, so it is fuzzed the day it
   lands (`expr_parity_fuzz_test`'s `everyCatalogFunctionIsDrawn` fails if the
   generator cannot type it), and `oracle/CatalogNulls` holds every call of it
   to answer NULL exactly where its NULL rule or domain says. The SQL
   generators, `QueryGen` and `MetaQueryGen`, list the catalog's called
   functions too (`QueryGen.CalledFunctions`), and their own
   `everyCatalogFunctionIsDrawn` guards (mode-differential, metamorphic) fail
   until a producer draws the new one: a function of numbers that answers a
   DOUBLE is drawn already (`genMathCall`, at its domain's edges); any other
   needs a producer of its own.
2. Add an `apply` case in `sql/plan/Funcs.scala` with the runtime semantics, under
   each of its names. A NULL
   argument answers NULL, a scale or a position included, unless the function
   is a flow function that says otherwise. An argument outside the function's
   domain, which no number answers, answers NULL too, as a division by zero
   does: `SQRT` of less than zero, a logarithm of zero or less, `ASIN` past
   -1 or 1 (`Funcs.inDomain`), never the `NaN` or the infinity Java gives.
3. **For hot functions, also add a `Funcs.applyVec` case and a `VecFuncs`
   helper.** The vectorized path eliminates per-row Expr dispatch in
   `ProjectExec` / `FilterExec` and per-row key eval in
   `HashAggregateExec` / `HashJoinExec` / `WindowExec` for `GROUP BY f(...)`
   shapes. "Hot" = appears in jaffle / polymarket SELECT lists or WHERE
   predicates over millions of rows. Unknown / unsupported names fall
   through to the default boxed loop — correct, just slow.
4. **Add a `FuncExpr` parity case to `ExprBatchTest`** when you add a
   vectorized path. Cover no-null / mixed-null / all-null inputs and any
   special branches (variadic args, null arg propagation rules).
5. Add an end-to-end test in `src/test/scala/com/transformer/sql/exec/SqlEngineTest.scala`.
6. Add each of its names to [`README.md`'s **Scalar functions:** list](../README.md#sql-features):
   `function_catalog_test` fails until every name the catalog has is there,
   and every name there is the catalog's.
7. Regenerate the [semantics tables](testing.md#semantics-tables) (`bazel run
   //src/test/scala/com/transformer/sql/plan:semantics_tables -- --update`),
   whose function sweep runs the new entry over every kind of argument, and
   review every cell it adds, as you would review a test: each NULL its entry
   does not explain and each error it does not declare fails the test, so the
   entry's domain and errors are written down before the sweep passes.

A function that returns a `DECIMAL` computes in `BigDecimal` and fits its answer
to the type it declares with `Decimals.fit`, the way `ABS` keeps a decimal exact
(see the decimal entry in [conventions.md](conventions.md)); one that reads a
decimal's `doubleValue` declares a `DOUBLE`, as `ROUND` and `SQRT` do. A function
that is an operator by another name binds as the operator, the way
`MOD(a, b)`'s entry is of kind `Operator` and binds as `a % b` through
`Analyzer.arithmetic`, so the two cannot be typed differently. A function that
answers with one of its arguments, as `COALESCE`, `IF`, `GREATEST` and `LEAST`
do, declares those arguments `Param.Branch`, and `LogicalBuilder.bindArguments`
gives them one type through `bindBranches` (`Analyzer.branches`), which
`Result.Branches` then reads; one that compares two arguments, as `NULLIF` does,
declares them `Param.Compared`, typed with `Analyzer.unify`; and one that reads
a truth value, as `IF`'s first argument is, declares it `Param.Condition`, bound
through `Analyzer.condition`, as every condition is.

A function whose value must hold still for a whole query, as the clock keywords'
must, does not belong in `Funcs`, which evaluates per row. Give it an entry of
kind `Clock` whose `clock` builds the literal, the way `CURRENT_DATE` and
`CURRENT_TIMESTAMP` bind to the instant `build` captured for the statement
(`LogicalBuilder.clockLiteral`).

## Add an aggregate function

1. New `AggExpr*` case class in `sql/plan/Expr.scala`. Set `resultType`.
2. New `AggState` subclass in `sql/exec/AggregateExec.scala` implementing
   `updateAt`/`merge`/`finish`/`holdsNone`: `updateAt(argVecs, row)` reads the
   row's arguments off vectors its caller evaluated (a batch's, or a window's
   one row's); `holdsNone` says it has taken no value, which `AggMerges`
   counts a merge into apart (architecture §5c).
3. **For primitive aggregates, override `AggState.updateBatchAt`** (and
   `updateRows`) to walk the argument's vector with the column-type pattern
   match hoisted outside the row loop. The default loops `updateAt` a row at
   a time (correct, slower); the override is what wins on the no-GROUP-BY
   fast path in `HashAggregateExec`. See `LongSumState.updateBatchAt` for the
   canonical shape (pattern match on `LongVector` / `IntVector` / generic
   fallback).
4. **If the state ORDERS its input**, compare through the engine's total order,
   not raw IEEE `<` / `>`. On a primitive `double` slot that is
   `java.lang.Double.compare` (`Ops.cmp`'s order, no boxing); on a boxed slot it
   is `Ops.cmp` itself. Every comparison against `NaN` is false in both
   directions, so a raw `<` makes the answer depend on row order, partition
   fan-out and spill flush order — which is exactly what `MinMaxState` did (see
   [gotchas.md](gotchas.md)). The corpus half matters as much as the code half:
   `DataGen` and `MetaQueryGen.payloadDomain` draw `NaN` / `-0.0` / `±Infinity`
   into float columns, and a new ordering state wants a coverage guard asserting
   they reach it.
   **If it de-duplicates its input**, key the set the way GROUP BY keys a
   value: `DistinctElement.of(v, type)` wraps a byte array to compare by content
   and spells a decimal as its `KeyCodec.decimalKey`, where a raw `HashSet`
   would compare arrays by identity and decimals by scale.
   **If it returns a `DECIMAL`**, follow `DecimalSumState`: declare the type
   through `Decimals` in `resultType`, accumulate `BigDecimal`s, merge them
   exactly, and fit the answer with `Decimals.fit` in `finish`, so it cannot
   depend on row order, merge order or spill.
5. Wire it in `AggState.init` (`AggregateExec.scala`), `PlanSql`'s
   `aggregateCall` if its `name` and `args` are not how it is written, and give
   it an entry of kind `Aggregate` in `FunctionCatalog` whose `aggregate`
   builds the `AggExpr`: its parameters say how each argument is checked
   (`Param.Number` for one it adds up, `Param.Condition` for a truth value, as
   `COUNT_IF`'s, `Param.AnyValue` for any), `window = true` makes it a window
   function by name, and `distinct` and `windowDistinct` say whether
   `AGG(DISTINCT x)` binds. A one-argument aggregate honours `DISTINCT` by
   wrapping itself in `AggExprDistinct` when its builder is asked to
   (`DistinctState` replays the distinct values into the aggregate's own
   state); until its entry says `DistinctUse.Honoured`, `AGG(DISTINCT x)` is
   rejected by `UnsupportedClauses`, never bound as plain `AGG(x)`.
6. Test it. If its answer is exact, give it its pair in
   `fuzz/oracle/AggDecomposition` (one re-aggregated through its groups, or
   one checked a group at a time against one partition of one batch) and its
   state's class to `MetamorphicFuzzTest.AggMergedStates`, whose guard
   requires a merge into a state that took none and of two that took values
   (plans/testing/29, W4).
7. Add each of its names to [`README.md`'s **Aggregates:** list](../README.md#sql-features),
   and to the **Window functions:** list if it runs as one (`function_catalog_test`
   holds both lists to the catalog), and (if the change affects window
   behaviour) the window-fn note in
   [architecture.md §6](architecture.md#6-window-functions-two-stage-logical-binding).
   Regenerate the semantics tables, whose aggregate sweep runs it over each
   type at each data set, and review its cells.

Any new `AggExpr` can run as a window aggregate too, because
`WindowExec.computeAgg` calls `AggState.init(agg)` and hands it each of the
frame's rows through `updateAt`, the arguments evaluated at that row
(`RowArgs`); its entry's `window` flag is what exposes it by name.

## Add a window function

Non-aggregate window functions (ROW_NUMBER, RANK, DENSE_RANK, LAG, LEAD) live
as their own `WindowFn` ADT cases in `sql/plan/Window.scala`. To add one:

1. New `WindowFn*` case in `sql/plan/Window.scala`. Set `name`, `resultType`,
   and `respectsFrame` (false for ranking/offset functions; true only if the
   function's value changes with the frame).
2. Add an entry to `FunctionCatalog`, of kind `Ranking` with a `ranking` that
   builds the new `WindowFn`, or `Offset` with an `offset` builder (an offset
   function's value and default meet as a CASE's values, and its offset is a
   constant); `LogicalBuilder.bindAnalytic` binds it by its kind, and
   `UnsupportedClauses` reads the kind to refuse an argument to a ranking
   function or a second one to any but an offset function. Add a case in
   `PlanSql.windowCall` that writes it back.
3. Add a `case` in `WindowExec.computeFunction`, which gets the sorted
   partition (`Partition`: its rows by position, `eval` of an expression at a
   position's row, `put` / `putLong` of a value into the output) and the
   output's vectors, one a chunk. **If it has a notion of ORDER BY peers** (a
   ranking function, `PERCENT_RANK`, `CUME_DIST`, `NTILE`'s tie rule), decide
   ties with `Partition.peers`, which compares through the comparator the
   partition was sorted with — never with `Ops.eq`, which once tied `-0.0`
   with `0.0` and split two `NaN`s the sort had tied (see
   [gotchas.md](gotchas.md)).
4. Test it in `SqlEngineTest`, and give it its line in
   `fuzz/oracle/WindowReference`: a `Fn` drawn by `generate` and its value
   written from its definition in `check`, over the rows the reference's
   comparator sorts (a ranking function from the peers' positions; a
   function a tie leaves one of several, as `ROW_NUMBER`, checked for
   membership of the legal set), so `fuzzWindowReference` holds it in every
   layout, at chunks of one to three rows and under spill
   (plans/testing/29, W3).
5. Update the supported list in [`README.md`'s "SQL features"](../README.md#sql-features)
   and the omissions block in [`docs/gotchas.md`](gotchas.md#whats-intentionally-not-done).

Aggregate window functions (SUM/AVG/MIN/MAX/COUNT/COUNT_IF and the univariate
stats STDDEV*/VAR*) reuse the existing `AggExpr` and `AggState` machinery via
`WindowFnAgg(agg)` — see the previous section. An aggregate whose catalog entry
says `window = true` binds in a window by the same entry it binds by in a
group. Multi-arg aggregates (e.g. `COVAR`, `CORR`) store all their operand
expressions on `AggExpr.args: Seq[Expr]` so column-projection pushdown reaches
every referenced column; they are no window functions (`window = false`), since
a window function takes one argument but an offset function's.

## Add a new file format (e.g., JSON)

1. `read/json/` module with a `JsonReader extends CatalogView` and BUILD file.
2. `write/json/` with a `JsonWriter` that stages and commits, as `CsvWriter`
   does: it writes under a hidden temp name (`.<part>.<nanos>.tmp`, a name
   starting with `.`, which a clear deletes and readers skip), `finish()`
   closes it without renaming, `commit()` renames it to its part name, and
   `abort()` deletes it, staged or committed. Its `writePartitioned` finishes
   every partition, then commits them in partition order, aborts every part
   when any partition or rename fails, and returns the names it committed
   (`core.WrittenParts`): no part may appear before the whole write has
   succeeded (conventions.md).
3. Add `read/json` + `write/json` to `job/BUILD.bazel`'s deps and extend
   `InputResolver.resolve`, `OutputDirectory.write`, and
   `DataJob.materializeIfNeeded` with the new case (same pattern as parquet).
   `OutputDirectory` runs the rest of the protocol — the `Running` mark, the
   clear, the final record — for every format alike.
4. Update `InputFilePath.detectedFormat` and `OutputFilePath.detectedFormat`
   to recognize the extension.
5. Update [`README.md`'s "Supported file formats"](../README.md#supported-file-formats)
   and the module map in [`docs/architecture.md`](architecture.md#module-map).
6. Test the reader against files **some other tool wrote**, not only against
   your own writer's output. A writer and reader that share an assumption
   agree with each other however wrong it is: the parquet reader read every
   `MILLIS` timestamp 1000x too small, and no test noticed, because every
   fixture came from `ParquetWriter`, which writes `MICROS`. For parquet,
   `read/parquet:external_parquet` writes any schema with parquet-mr itself
   (see [testing.md](testing.md#test-inventory)); give a new format the same.
7. Give it two properties, with coverage guards, the way plan 06 gave CSV and
   parquet theirs (`fuzz/csv_fuzz_test`, `fuzz/parquet_fuzz_test`):
   - a **round trip**: generated data of every type, edge values included,
     written by your writer and read back by your reader with the writer's
     schema (the way `DataJob.materializeIfNeeded` re-reads a task's output),
     must come back `RowOracle.identical`; this is what found a CSV NULL row
     vanishing and a BINARY that could not be read back;
   - a **differential against something that is not your code**: an external
     writer (parquet-mr for parquet) or text the generator writes itself (for
     CSV), read by your reader and held to what the format says the bytes
     mean. A round trip alone cannot catch a misreading the writer and reader
     share. Where an external reader exists too, check that it reads the
     generated files as the generator says (`ParquetGen.Kind.rendered`
     against parquet-mr's stringifier), so the generator's reading of the spec
     is not trusted either.
   If the reader pushes predicates down, add pushdown soundness to the
   differential: the rows a predicate keeps must not change when the reader
   skips parts of the file by their statistics. Two parquet defects were in
   the order the statistics are kept in. Judge it through SQL text, as a
   user's query binds (a literal the binder cast reaches the reader otherwise
   than one built by hand), against the same rows held in memory, and over
   statistics as every writer leaves them, not only the one the test writes
   with: Arrow leaves a float's NaN out of its bounds, which parquet-mr keeps,
   and two wrong answers hid behind statistics parquet-mr wrote and
   predicates built as literals of the column's own type
   (`fuzz/parquet_pushdown_fuzz_test`, plans/testing/22).
8. Check every length, count, width and offset the reader takes out of a
   file against the bytes that can hold it before allocating for it or
   looping over it (conventions.md), and give each check a file that makes
   it fire: a lying size was a 17 GB allocation for a 4.8 KB parquet file
   (`read/parquet:parquet_malformed_test`, plans/testing/23).

## Read a new parquet encoding or codec

The reader decodes a page's values itself (`ColumnChunkReader.valuesOf`) and
decompresses every codec itself (`PageCodecs`), and each takes sizes out of
the file. A new one:

1. **An encoding**: a `Values` of its own in `ColumnChunkReader`, or
   parquet-mr's `ValuesReader` for it behind `LibraryValues` if it is rare.
   Every length its bytes give (a run's count, a value's length, a header's
   count) is checked against the bytes left in the page before it is used,
   and a check that fails throws `ParquetReader.Malformed(guard, what)`, a
   name for the check and what the page gives, which the refusal says. A
   library reader that allocates what a header says before reading (the
   delta readers do) gets its header walked first, as `Deltas.end` walks a
   delta stream.
2. **A codec**: a `Pages` of its own in `PageCodecs`, whose `frame` says what
   the page's bytes can decompress to: the length its frame gives (`exact`,
   as `SNAPPY`'s block and `ZSTD`'s content size do), or the most its
   codec's most compact encoding makes of them (`most`, 1,032 to 1 for
   deflate, 255 to 1 for LZ4). The header's size is checked against both and
   against the input's `maxPageBytes` before the page's array is made, and a
   frame's own lengths are checked against the bytes left as they are read.
   Add it to `PageCodecs.decodes`.
3. A file that lies about each new size, in
   `read/parquet:parquet_malformed_test`: refused naming the file, the column
   and the row group, with under 16 MB allocated.
4. For an encoding, its page differential in `read/parquet:page_decoder_test`:
   add it to `encodingsOf` with parquet-mr's writer for it (`Values.writer`),
   so its pages, of each type it takes, optional and required, v1 and v2, are
   read by the decoder and by parquet-mr's `ColumnReaderImpl` alike; and a
   page made by hand for each check it adds, whose guard joins
   `Guards.Decoder`; and, when byte mutants reach the check, its guard in
   `ParquetMutationFuzzTest.Required`, so the mutation property is known to
   reach it.

## Write a new parquet type or encoding

The writer encodes a column itself (`write/parquet/ColumnEncoder`) and hands
parquet-mr's page store each page, its statistics and its encodings;
`fuzz:parquet_writer_fuzz_test` holds every file it writes to its pages, its
footer, a pass over its rows and two readers that are not it
(plans/testing/25). A new type or encoding:

1. **A type**: its layout in `ParquetSchema.toMessageType`, its vector's
   values in `ColumnEncoder.write` (a dictionary keyed on the value itself, as
   the `LongIds` and `BinaryIds` are, or plain), and each value fed to the
   page's statistics once a page. A value the layout cannot hold fails the
   write naming the value and the column, never rounded (plans/perf/16).
2. **Its row in the property**: `ParquetWriterDifferential.Col` says what the
   file stores (`physical`, and `stored`, the value as the file holds it), how
   parquet-mr's stringifier prints it (`ParquetGen.Kind`, whose `rendered` is
   held to parquet-mr by `parquet_fuzz_test`), the bytes a statistic holds
   (`statBytes`), the column's order (`compare`, parquet-mr's comparator for
   the type) and the value the engine reads back (`engine`); and
   `ParquetWriterGen` draws it, a narrow pool that repeats (`narrowPool`) and
   values that do not (`wide`), its edges among them. `ExprGen.GenTypes`
   lists the types every generator draws.
3. **An encoding**: a page's values in `ColumnEncoder.writePage`, labelled
   with its `Encoding` as parquet-mr's own writer would label it. Teach the
   oracle's page walk the encoding (`checkChunk` names the encodings a data
   page and a dictionary page may carry, and which types may have a
   dictionary), and add a guard to `writesReachEveryPageDictionaryAndStatisticShape`
   counting the chunks that use it, measured over 20,000 seeds before its
   bound is set. The reader must decode it too (§ "Read a new parquet
   encoding or codec"), and `read/parquet:page_decoder_test` holds its pages
   to parquet-mr's reader.
4. A statistic the format gives a rule for (as it does NaN and zeros in a
   float's bounds) is checked against a pass over the rows in
   `ParquetWriterDifferential.checkChunk`; a rule the writer does not follow
   is a decision for the user (plans/testing/25, decision 2), and a reader
   that the file could mislead is named in docs/gotchas.md.

## Add a pushed parquet shape

A shape `ParquetFilterTranslator` pushes lets a parquet scan skip a row group
by its footer's statistics, and a shape pushed wrongly drops rows with no
error: a float's `>` lost every `NaN` an Arrow file's bounds leave out, and a
dotted name lost every row ([plans/testing/22](../plans/testing/22-pushdown-soundness.md)).
To push a new one:

1. Translate it in `translateOne` to a predicate that holds on every row the
   shape holds on. A superset is sound, the residual `FilterExec` deciding
   each row; a subset is a wrong answer. A `LIKE` pushes the range of strings
   that start with its prefix, which holds on more strings than the `LIKE`.
2. Say what it is under a `NOT`, which the translator takes inward itself
   (`negated`), or push nothing there: the negation of a superset is a subset,
   so a `LIKE` under a `NOT` is not pushed. parquet-mr's own `not` must never
   reach its statistics filter, which throws on it.
3. Ask which bound judges it, and whether every writer's statistics hold
   what that needs: a float's maximum may leave `NaN` out (Arrow), a string's
   bounds may be cut short (parquet-mr's statistics truncate length), a
   column's stored bits may not be the engine's values
   (`Decoding.pushesComparisons`), its order may be another (an unsigned
   integer, UTF-8 against UTF-16), and its name may not be parquet-mr's path
   to it (`reachable`). Read the constant the binder made, not a literal only
   (`constant`: a `CAST` of a literal, a negation), and the column as the
   binder read it (`operand`: a widening that changes no value).
4. Hold it to the rows in memory, through SQL: a regression in
   `ParquetExternalFormatTest` over files written by parquet-mr and the
   engine, with each writer's statistics (`ExternalParquet.rewriteStatistics`,
   `arrowFloatStatistics`, `Layout.statisticsTruncateLength`), and a way for
   `fuzz/PushdownSql` to draw it, so `fuzz/parquet_pushdown_fuzz_test` and
   `parquet_testing_test`'s pass over the vendored files hold it too.
5. Add its row to `ParquetPushdownShapesTest`, the row groups it skips
   through SQL, and the shape to README's Parquet section.

## Add an external fixture

Files another program wrote, vendored so the reader is held to more than its
own writer and parquet-mr (plans/testing/13): `src/test/data/parquet-testing/`
is the pattern.

1. Check the licence lets the files be copied (Apache-2.0, MIT, BSD) and copy
   them as they are into a directory of their own under `src/test/data/`,
   with the upstream licence beside them and a `README.md` giving the
   repository, the commit, what was taken and what left out, the size budget
   and how each expectation was made. Never vendor past the budget the plan
   sets; raise it in the plan first. Files another program writes for this
   repo go in a subdirectory of their own beside the script that wrote them,
   run once outside the build (`pyarrow/make_files.py`), never by a test.
2. Read each file twice, outside the repo: with the engine (`transformer
   query --table t=<file> --format jsonl ...`) and with another reader
   (pyarrow for parquet), and compare value by value, by type. Only a file
   both read alike gets a `reads` line and an expect file, the engine's CSV
   text (`--format csv`), gzipped past 8 KB.
3. Give every file one line of the directory's `MANIFEST`: `reads <rows>
   <expect>`, `refused by-design <id>` when a rule of the ledger in
   `docs/gotchas.md` refuses it (add the rule first, pinned by this manifest,
   if none fits), or `refused <text>`. A file another reader reads that the
   engine refuses with no rule behind it is a finding: keep it `refused`,
   mark it `# held: ...`, and list it in gotchas.md for the user.
4. The test (`read/parquet:parquet_testing_test`, `read/csv:csv_corpus_test`)
   reads every file under the directory, so a file with no line fails; add
   the directory's filegroup to its `data`, and the manifest to
   `slt:ledger_test`'s if a rule cites it. A case with another parser's
   reading beside it (`papaparse/NNN.json`) is `agrees`, or `differs
   by-design <id> <expect>` when a ledger rule makes the engine's reading its
   own; `csv_corpus_test`'s report mode prints the engine's reading of every
   input to make the line from.

## Add a fault point

A run that gains a new write or deletion in an output directory (a new
sidecar file, a second record) gets a fault point, so the fault matrices
reach it:

1. Name it in `core/Faults.scala` beside the others, and add it to
   `Faults.Points` in the order a run reaches it.
2. Call `Faults.at(Faults.YourPoint)` just before the change, once per file,
   never per row. Where the write is best effort (its failure is swallowed),
   put the call inside the `try`, so the fault takes the same path a failed
   write does.
3. Make `job/FaultJob.scala`'s job reach it in one run over an earlier run's
   output; `job/data_job_test`'s matrices then arm it to throw and to halt a
   child JVM, and assert it was reached. The DAG fuzzer's fault mode and its
   crash campaign draw from `Faults.Points` too, and their guard
   (`generatorCoversFaultPoints`) fails until some generated run reaches it.
4. Document it in [testing.md's "Fault points"](testing.md#fault-points-transformerfault)
   and architecture.md §3a.

## Add a config field to the directory loader

`DirectoryJobLoader` (in `job/`) is a thin DBT-style layer over the programmatic
`DataJob` API. It walks `<jobDir>/inputs/<viewName>/*.json` and
`<jobDir>/tables/<viewName>/{main.sql,validations/*.sql,output.json}` and emits
regular `InputFilePath` / `SQLTask` values — there's no separate runtime. The
JSON parser itself is `core/Json.scala` (stdlib only — no Jackson, no circe),
the one every JSON file the product reads goes through, beside `Json.escape`,
which every JSON file it writes goes through: a new key is read from the
`JsonObject` it gives (RFC 8259's grammar, a key written twice refused), never
from a parser of its own, and its file through `core/TextFile`.

To accept a new field in an input JSON config:
1. Add the field to `InputFilePath` (if it isn't there already).
2. Read it via the `JsonObject` accessors (`requiredString`, `optString`,
   `optBool`, `optStringMap`) inside `loadInputs` in `DirectoryJobLoader.scala`.
3. Test it in `DirectoryJobLoaderTest`.
4. Update the schema in [`README.md`'s "Defining a pipeline"](../README.md#defining-a-pipeline).

For per-table config there's an optional `tables/<viewName>/output.json`
(`loadOutputConfig` reads it). Supported fields:

```json
{
  "partitionBy": "day={{today}}",
  "format": "parquet",
  "maxPartitions": 4,
  "options": {
    "compression": "snappy",
    "parquet_row_group_size": "67108864",
    "parquet_write_parallelism": "16"
  }
}
```

`partitionBy` is appended to the task's output path; the resulting templated
path goes through `TemplateRenderer` at run time, so the output lands under
`<outputDir>/<viewName>/day=YYYYMMDD/`. `format` selects the writer (`csv`
or `parquet`; defaults to `csv` when omitted). `maxPartitions` caps the
number of part files. `options` is a flat string-keyed map forwarded to the
writer — for parquet the recognized keys are `compression` (`SNAPPY` /
`GZIP` / `UNCOMPRESSED`, default `SNAPPY`), `parquet_row_group_size`
(bytes), and `parquet_write_parallelism`. CSV writer options are read by
`CsvWriteOptions.fromMap`.

To add another field, extend `loadOutputConfig` to read it and adjust the
`SQLTask` / `OutputFilePath` construction in `loadTables`. Cover both
presence and absence in `DirectoryJobLoaderTest`.

Every key, a config file's or an option's, is a line of
`src/test/semantics/config_keys.txt`. A new one: give it values in
`ConfigKeyTable.Probes` (the generation fails on a key the loader lists with
none), regenerate the tables
(`bazel run //src/test/scala/com/transformer/sql/plan:semantics_tables -- --update`),
name it in quotes in a job test that reads what it does, and give an option
a row of README's options table (`semantics_tables_test` holds the last two).

Conventions baked into the loader:
- View name comes from the directory name, never from JSON. JSON `viewName` is
  silently ignored (we don't fail to keep the loader lenient).
- Tables are listed in **alphabetical order of directory name**. This only
  determines task *declared index* (and any synthetic `__task_N` viewName for
  tasks without an explicit one) — `DataJob` builds a DAG from each task's SQL
  and parallelizes independent branches, so listing order does NOT constrain
  execution order. Numeric prefixes are still useful as documentation, not as
  a scheduling hint.
- Relative input paths are joined to the job directory, which is kept as
  `InputFilePath.baseDir` so `PathGlob` never reads its name as a pattern;
  paths with a scheme (`core/PathScheme`) and absolute paths are passed
  through.
- Default `outputDir` is `<jobDir>/output`; both `outputDir` and JSON `path`
  strings flow through `TemplateRenderer` at run time, so they may contain
  `{{ today }}` etc.

## Extend the GUI

`gui/` is a JavaFX library; `examples/gui_app/` is the launcher that bundles
it with sql/exec. Parquet support is built into `gui/` directly via the same
modules `job/` uses. The data viewer (`viewer/`, below) is the second GUI, and
what the two share is `gui:components`. Pattern recap:

1. **Mutable session, not Property-bound.** `JobSession` holds the truth;
   panels register a `() => Unit` listener and call `session.…` mutators on
   the FX thread. All cross-panel coordination flows through the session.
2. **Worker-thread → FX thread marshalling.** The runner thread for Run and
   the background loader for output preview both round-trip back to the FX
   thread via `FxHelpers.onFx`. Listeners passed into `DataJob.run` fire
   from runner workers — never touch FX state without marshalling.
3. **Canvas is plain `Canvas` + GraphicsContext.** No scene-graph nodes per
   DAG node; we render the whole graph in `render()` and call it imperatively
   whenever state changes. No AnimationTimer — DAG visualizers don't need
   60fps. Both graphs extend `GraphCanvas`, which owns the pan, zoom, dot grid,
   cards and edges: a subclass gives its size, paints in world coordinates and
   handles a click, so a new graph looks and moves like the others.
4. **Layout and session state are pure code.** `DagLayout` and `JobSession`
   have no JavaFX dep and build as `gui:session`, so they are testable without
   the toolkit — `gui/job_session_test`, `gui/dag_layout_test` and the fuzz
   harness's `Hydration` oracle depend on that target alone. Session state you
   add must keep it that way. World coords are zoom=1 pixels; screen coords are
   `world * zoom + pan`.
5. **The look is the theme plus `transformer.css`.** `Theme.install` makes
   AtlantaFX's Primer Dark the user-agent stylesheet, so every standard control
   is styled; the GUI's own pieces take style classes defined in
   `transformer.css` in the theme's looked-up colours (`-color-fg-muted`,
   `-color-success-subtle`, ...), and the canvas paints with `Theme.Palette`.
   A new scene, dialog or alert goes through `Theme.style`.

To add a new panel: write a JavaFX `Region` subclass that takes `JobSession`
in its ctor, registers a listener, and reads accessors. Wire it into
`GuiApp.show` (BorderPane has free slots; or nest in the SplitPane). Don't
add new state to JobSession unless multiple panels need it. Style it with
classes: AtlantaFX's (`Styles.ACCENT`, `Styles.SMALL`, `Tweaks.EDGE_TO_EDGE`)
for standard controls, and a class added to `transformer.css` for anything of
its own (`.card`, `.chip`, `.pill` and `.section-label` are there already).
SQL anywhere in it is a `SqlEditor` (or a `SqlView`, read-only with a Copy
button), never a `TextArea`, and rows are a `DataGrid` (`RowSample.of`
reads a view's first rows), never a bare `TableView`. A piece the data viewer
could use too goes into `gui:components` (add its file to `COMPONENTS` in
`gui/BUILD.bazel`), public and taking its inputs as arguments rather than a
`JobSession`.

To wire a new `DataJob` event into the GUI: extend `TaskProgressListener`
(non-breaking — defaulted to `NoOp`) and have `ControlsPanel`'s listener
forward to a new `JobSession.markXxx` method.

To extend SQL syntax highlighting: `SqlHighlighter.scala` is a pure-Scala,
single-pass tokenizer with no JavaFX deps. Add keywords and type names to the
sets at the top; a function needs no entry, since a word followed by `(` is
one (only functions written without parentheses, like `CURRENT_DATE`, are
listed). Cover the change in `gui/sql_highlighter_test`. Each kind's style
class comes from `SqlHighlighter.styleClass`, and its colour is a `-sql-*`
looked-up colour in `transformer.css` (GitHub's dark palette).

A new panel: keep what it works out (formatting, naming, sorting, what an
action does to the session) in a class with no JavaFX import and a test
(docs/conventions.md), and give it a line in its app's scene smoke test
(`gui/scene_smoke_test` or `viewer/scene_smoke_test`): build it through
`GuiApp.show` or `ViewerApp.show`, wait with `Fx.waitFor` for what it shows
in the scene graph, and never sleep.

To add a vim command: give it an `Action` (or a `Motion`) in
`VimCommand.scala`, read its keys in `VimParser` (`normalCommand`,
`visualCommand` or `motion`, which operators share), and carry it out in
`VimEngine.execute` (`evalMotion` for a motion: say whether it is exclusive,
inclusive or linewise, and an operator gets it for free). A command that
changes the text is listed in `VimEngine.changes`, which makes it one undo
step and what `.` repeats. Add cases to `gui/vim_engine_test` whose expected
text and cursor are what `nvim --clean` (with `shiftwidth=2 expandtab`) does
from the same start, and list the command in README's vim section and
`ShortcutsDialog`. Then let `fuzz/VimKeyGen` draw it (and name it in
`VimKeyGen.Features`, so the guard expects it), and record the corpus again
(`src/test/data/vim/README.md`): Neovim's answers to the new keys then hold
the engine, and a difference kept on purpose is a row of the vim ledger in
docs/gotchas.md that its cases cite.

To extend the interactive SQL console (`SqlConsolePanel`, the view chips over
a `QueryConsole`): the catalog comes
from `JobSession.buildInteractiveCatalog` — inputs are resolved via
`InputResolver.resolve`, task outputs are read by `JobSession.readOutputAsView`
under each task's `viewName`. Add a new view source by extending that method
(format dispatch already covers CSV + Parquet directly).
Results are materialized into a `MaterializedView` after each Run so Persist
can replay the same partitions into `ResultPersister.persist` — which routes
to `CsvWriter.writePartitioned` or `ParquetWriter.writePartitioned`, honouring
`OutputFilePath.maxPartitions` semantics. To add a new persist format,
extend the format switch in `ResultPersister` and the dropdown in
`PersistDialog`.

Every `QueryConsole` (the job GUI's SQL console, the viewer's query tabs) has
a Chart tab beside its rows, a `ChartPane` over a `ChartCanvas` in
`gui:components`, drawing what `gui:chart` works out:

- **A new kind of chart**: a case of `ChartType`; in `ChartData.build`,
  whether it combines rows per X (`combined`) or draws them as they are
  (`scatter`), and whether it runs along an axis (`Builder.alongAxis`); in
  `ChartCanvas`, a paint method beside `paintBars` and `paintLines`, a
  `Hover` and its case in `hit` and `tip`, and a legend swatch in
  `paintLegend`; an icon in `Icons` and its case in `ChartPane.icon`. Cover
  what it draws in `gui/chart_test` and list it in README's Charts section.
- **A new way to combine rows**: a case of `Aggregation` and of `Acc.value`
  (an `Acc` merges, so what it needs from the rows must merge too: Other is
  made by merging), and a case in `ChartDataTest.eachAggregationAsSqlHasIt`.

### Extend the data viewer

The viewer reads only run records, so what it shows about a run is what
`job.json` and `_run.json` hold. To show something new: record it in
`DataJob.writeJobRecord` (job-level, or a field of `JobTaskSummary`) or in the
`TaskRunRecord` the four `write*Record` methods stamp, read it back in
`JobRunRecord.read` / `TaskRunRecord.read` as absent for an older record, and
check it in `DataJobTest` and, for `job.json`, the `Hydration` oracle (which
builds every entry it expects, field for field). Then read it in
`viewer:model` and show it in `DetailsPanel` (an inspector's Details view) or
in the inspector's header (`InspectorPane.renderHeader`).

- **A new kind of lineage**: `Lineage.build` makes the nodes and edges. An
  edge into an input comes from `TableIndex.sourceOf`, which matches the
  input's recorded path against every table's directory; a new way for a path
  to name a table (a partition directory above a table, say) is a case there
  and a test in `viewer/LineageTest`.
- **A new view of a table**: a case of `InspectorView` (in `viewer:model`,
  with the subjects that have it in `InspectorView.of` and a case in
  `InspectorHistoryTest.theViewsOfEachSubject`), and a case in
  `InspectorPane.fill` that builds its node for one subject from the session
  as it is. The pane is built when the view is first turned to and again on
  a new subject or run, so it needs no listener of its own.
- **A new kind of tab**: `ViewerTabs` holds every tab, and is the one
  listener on `ViewerSession` for them. Selection goes through
  `ViewerTabs.inspect`, which picks the tab and sets
  `ViewerSession.select`, so the list follows the tab in front.
- **Query names**: `QueryCatalog.apply` names each table and outside input
  (`<dataset>__<table>`); `catalogFor` registers what a query reads.

## Extend `transformer query`

The command line lives in `src/main/scala/com/transformer/cli/` (architecture
§11). Each addition below lands with a case in `cli_test`, a line in
`Cli.Usage` or `QuerySession.Help` where it is a flag or a command, the
README's [Querying files](../README.md#querying-files-transformer-query) (a
row of its options table for a flag), and a command in a transcript under
`src/test/transcripts/` that runs it as the program, its output written by
`bazel run //src/test/scala/com/transformer/cli:transcripts -- --update` and
read before it is committed (docs/testing.md, "Transcripts").
`docs:readme_blocks_test` holds README's options table to `Cli.Usage` both
ways, its dot commands to `QuerySession.DotCommands`, and every command README
and the site show to a transcript or to `Cli.parse`.

- **An output format**: a case object of `OutputFormat` (its `name`, and
  `setApart` when a result after another wants a blank line), in
  `OutputFormat.All`, which `--format`, `.mode` and their messages read, and a
  case in `ResultPrinter.print`. Pull the batches as they come rather than
  holding them, as every format but `markdown` does, and write a value's text
  as `CsvValues.format` does, so every format agrees on what a value is. The
  query-level `ResultPrinter.print` picks how its partitions are read
  (architecture §3): a format that prints its rows in order prints from
  `ParallelDrain.inOrder`'s iterator, closed in a `finally`, and needs nothing
  more; one that prints only once it has read every row can read each
  partition on its own through `eachPartition`, as a table and markdown do,
  keeping values, not text, and making the text on the statement's thread
  once all are read, so its output is byte for byte what it prints from the
  batches in order (`ResultPrinterTest` compares the two).
- **A dot command**: a case in `QuerySession.dot` and an entry in
  `QuerySession.DotCommands` (its syntax and what it does), which `.help`, its
  usage error and the shell's completion all read. A command that lists
  something prints a result (`ResultPrinter.strings`), so `.mode` formats it
  like any other.
- **A statement of the CLI's own**: a case of `SqlScript.Statement`, read off
  the front of the statement in `SqlScript.sqlStatement` with its `Lexer`
  (keep the query inside as its written text, a substring between two tokens,
  never JSqlParser's rendering), and a case in `QuerySession.execute`. Run any
  query in it through `withViews`, so it reads views, and with a stop of its
  own, `io.cancel.child()`, in `optionsFor(stop)`, so Ctrl-C stops it,
  `.spill` applies and a failing partition stops the rest; read its partitions
  through a drain (`ParallelDrain.inOrder` with `stop.drainStop`, closed in a
  `finally` before the query is closed), and wrap the batches it pulls in
  `io.cancel.watch`. The engine's dialect stays as it is: what the CLI reads is
  only what wraps a query.
- **A flag**: a case in `Cli.parseQuery` (`QueryFlags` for one that takes a
  value), a field of `Command.Query`, and its use in `Cli.query`. A flag that
  names something to read registers it in the session before the script runs,
  so an error in it exits 1 before any statement does.

## Add a SQL operator (e.g., subqueries)

1. AST handling in `LogicalBuilder.fromItem` (which today handles plain
   `Table` and CTE-name references resolved from `cteScope`). For subqueries
   you'd add a case for `net.sf.jsqlparser.statement.select.PlainSelect` /
   `ParenthesedSelect` and recurse into `buildAnySelect`, then either inline
   the returned `LogicalPlan` directly or share its result. CTEs already do
   both (see [architecture §6b](architecture.md#6b-cte-resolution-inline-vs-materialize)):
   a single-use CTE is inlined, while a multiply-referenced one is run once
   into a `MaterializedView` and referenced via a `LogicalScan` over it — the
   same `MaterializedView` + `PhysicalPlanView` machinery (`CteResolver`) is
   the shared-result option to reach for, and it needs no new `LogicalPlan`
   node. Inlining a plan subtree needs no planner or optimizer changes; a new
   `LogicalPlan` node does (every exhaustive match over the sealed trait must
   learn the case, `PlanValidator` and `PlanSql` among them: the printer
   prints a node as a slot of a SELECT or as a CTE the SELECT reads, and the
   round trip in `plan_roundtrip_fuzz_test` and the slt `reprinted` mode holds
   it to binding back as itself).
2. Logical → physical mapping in `PhysicalPlanner.plan`.
3. Optionally a new physical operator (one file in `sql/exec/`). Give it a
   branch in the plan walk's `wrapChildren` in `PhysicalPlanner`, which
   rebuilds it over its metered and verified children, and in `childrenOf`
   (the pre-materialization pass), and a line in `Explain.describe`; a reader
   of a plan's shape sees through a `PlanWrapper`. Under `--config=verify` the
   walk refuses an operator it has no branch for, and
   `sql/exec:verify_test` finds the operator classes by reflection and fails
   until one of its queries builds yours.
   An operator holding a result computed once and read by every partition
   that runs it (an exchange's shards, a broadcast join's build side) extends
   `SharedResult` (`sql/exec/SharedResult.scala`): it keeps the result in a
   `SharedOnce`, takes it in `execute(p)` with `get()`, and computes it in
   `materializeNow`, which `PhysicalPlanner.preMaterialize` calls children
   first before any partition runs, so no pool task waits for it
   (docs/conventions.md, "Never let a pool task wait on a lazily-shared
   breaker result"). Never a `lazy val` or `synchronized`; `SharedOnce`'s
   claim and latch are the fallback for a plan run without the pass.
   Its spill files go through the file door, as the writers and readers it
   spills with already do (`ParquetWriter`, `ParquetReader`, `Spill`), so
   `fuzz:io_fault_loop_fuzz_test` fails each of their operations in turn:
   give `IoLoopJob` a task the operator runs in, spilling, and the loop holds
   it to failing cleanly, leaving no spill directory and rerunning clean
   (plans/testing/26).
   The operator follows the close protocol (architecture §3h): its output
   closes its inputs (`Closing.over`), a pool task of it drains an input in
   `Closing.draining`, and a spill directory it opens is released when its
   output is drained or closed, or when it fails.
4. Test against `SqlEngineTest`, and run the suite under `--config=verify`,
   which checks every batch the operator emits against the schema it declares,
   and `--config=leaks`, which fails a target that leaves a file or a spill
   directory open. Give the operator its line in `fuzz/oracle/Counters`: its
   children in the order `wrapChildren` lists them, and what its `rowsOut`
   and custom counters must say beside its children's and the rows it emits
   (architecture §2d), whole and read in part under a LIMIT; every metrics
   mode then holds it there.
5. Move the feature from "intentionally NOT done" in
   [`docs/gotchas.md`](gotchas.md#whats-intentionally-not-done) to the
   supported list in [`README.md`'s "SQL features"](../README.md#sql-features).
6. **Decide whether to contribute a `LogicalPlanCardinality.estimate` case.**
   If the operator changes row count (filter / aggregate / limit / join /
   distinct) add a case that returns the new estimate. If it preserves row
   count (project / sort / window) return `estimate(child)` directly. The
   default — falling through to the pattern match — will throw a
   `MatchError`, which is the right failure mode (load-bearing planner
   decisions silently treating a new operator as `None` would be worse).
   Pin tests in `LogicalPlanCardinalityTest` to the new shape.

**Teaching the binder a new JSqlParser *expression* node is a different, and
smaller, job — but it takes two edits, not one.** Add the case to
`LogicalBuilder.bindExprWithAggs`, and add the node's operands to
`LogicalBuilder.childExpressions`. The second is easy to miss because its
catch-all is `case _ => Nil`, which fails silently: `childExpressions` drives
`containsAggregate`, the aggregate `collect`, `collectWindows` and the names
`OrderScope` checks in an `ORDER BY` expression, so a node missing from it hides
any aggregate or window function nested inside it and the query dies with
"Aggregate 'SUM' used in non-aggregating position" — an error that points at the
wrong thing entirely — and hides an ambiguous name under it from the check. Three more walks care about node shape
and may need the case too: `buildAggregation`'s `rebind` (matches a projection
to a group key by canonical text), `deriveAlias` (names the output column), and
`selectListOrdinal` (decides what counts as an `ORDER BY` / `GROUP BY`
position). Grouping parentheses needed all five; see
[gotchas.md](gotchas.md). If the node wraps a function the runtime doesn't
fully implement, reject the unsupported forms explicitly rather than binding
the operand you *can* reach — `TrimFunction` is the cautionary case there. If
the node compares or combines values, type its operands with `Analyzer.unify`
instead of casting them by hand: IN lists once had a rule of their own that cast
every item to the left side's type, and `i IN (9.5)` matched a 9. If its answer
is one of several values, type them with `Analyzer.branches`: `CASE` once took
its first value's type, so `THEN 1 ELSE 2.5` was 2.
A test enforces one more edit: the node's class needs an audit in
`UnsupportedClauses`, which `sql/plan:unsupported_clauses_test` asks for by name
as soon as `LogicalBuilder` matches on the class (see the next section). Then
delete the class's entry from `UnsupportedClauses.Constructs`, the name the
binder refused the node by, unless the binder still refuses it in some position
(a `ParenthesedSelect` is a query at the top and a refused subquery in a value).
A node the binder refuses keeps its entry, and a new JSqlParser class the binder
cannot bind needs one: the test fails until every expression, FROM item and set
operation without an audit has a name in SQL's words there, so its refusal never
names the class or renders the node.

## Honor a clause the binder rejects

`UnsupportedClauses` rejects every clause JSqlParser parses that `LogicalBuilder`
does not implement, keyed by the AST getter that carries it. To implement one:

1. Teach `LogicalBuilder` to read the getter and bind what it means. Mind every
   position the node can occur in: an `OrderByElement` is read at three sort
   sites and inside every `OVER (...)`, and the walk in `UnsupportedClauses`
   checks all of them, so a rejection you delete must be honoured in all of them.
2. Delete the getter's rejection from `UnsupportedClauses`. If the binder now
   honours only some uses — one function, one position — keep the entry, mark it
   `partial = true`, and narrow its test to the uses still unsupported (the
   `DISTINCT` entry on `Function`, which lets `COUNT` through, is the model).
   `unsupported_clauses_test` holds you to the choice: a getter `LogicalBuilder`
   reads may not carry a total rejection, and a partial rejection must sit on a
   getter it reads. It learns what the binder reads from the compiled
   `LogicalBuilder` class files, so there is no list to update by hand — but if
   binding moves into another object, add that object to the test's
   `BinderClassPrefixes`. A call counts for the class it is made through and
   every subclass of it, so read a getter `Select` declares (`getOffset`,
   `getFetch`) through a `PlainSelect` or `SetOperationList` reference. Called
   through `Select`, it would count as read on `ParenthesedSelect` too, where
   the clause stays rejected, and the test fails on the contradiction.
3. Replace the clause's rejection regression in `SqlEngineTest` with one that
   asserts the answer, and move the clause in `README.md` from the "rejected,
   not ignored" list into the supported grammar.
4. Add the clause to `SqlTextGen.HonouredTemplates`, once per position it can
   sit in, each with its clause-free twin. `oracle/NoSilentDrop` then checks it
   keeps its meaning in every context a query can sit in (a CTE body, a
   materialized CTE, a UNION arm, a counted CTE), which is where a clause read in
   one place and dropped in another shows; the guard requires the generated data
   to make it change the answer on a share of seeds, so pick positions where it
   can. Deleting the entry from `UnsupportedClauses` removes it from the
   frontend fuzzer's clause splices by itself.

A new entry in `UnsupportedClauses` becomes frontend-fuzz coverage with no change
to the fuzzer: its example is spliced into every context, and an entry on an
expression class has its fragment spliced into every position. That needs the
example written in one of the two shapes `SqlTextGen.fragmentOf` cuts — `SELECT
<one item> FROM t` or `SELECT <items> FROM t [, u] WHERE <predicate>` — and
`FrontendFuzzTest.noSilentDropRefusesEveryEntryEverywhere` fails, saying so,
when an expression-level example is in neither.

A new refusal, any `IllegalArgumentException` (or subclass of it) the binder,
the parser or the plan printer raises, needs its text read: a test that asserts
its message, or an slt `statement error` that matches it, and where neither can
reach it, a line in `src/test/scala/com/transformer/sql/plan/refusals.tsv`
saying why (`unreachable: ...`, `held: ...`, or how it is read another way).
`sql/plan:refusal_messages_test` reads every refusal's text off the class files
and names each site that has neither, with the line to write.

When `unsupported_clauses_test` fails after a JSqlParser upgrade, the message
names the new getter (or subclass). Decide whether it can change what a query
means: if it can, add a rejection with an example that reaches it; if it cannot
(a spelling, a structural accessor, another view of a value the binder reads),
list it as inert with the reason. Check the reason against real parser output —
`Table.getDBLinkName` looks like a clause and returns the table's own name on
every plain table. When it names a constant of an enum the binder matches on
(`everyConstantOfAnEnumTheBinderMatchesOnIsReadRefusedOrListed`), decide what
the constant means: give it a case in the binder, refuse it with a rejection
that reads it, or list it in `UnsupportedClauses.UnnamedConstants` with why the
binder's default answers it. A `match` on such an enum ends in a case that
refuses what it does not name (`elem.getType match`'s refuses a frame type by
name), so an unclassified constant is an error, never a `MatchError`.

**If the operator hashes per-row keys (group-by, set semantics), use
`core/HashKeys.scala`'s `KeyCodec` rather than
building a `Seq[Any]` per row.** Construct it via
`KeyCodec.forColumns(indices, types)` with the column indices and types of
the key columns; for keys that are pure `ColRefExpr` fill a scratch key with
`encodeIntoScratch` and own it with `ownFromScratch` when it is new (skips
per-row boxing on fixed-width columns), for computed expressions
eval into a reusable `Array[Any]` and call `encodeBoxed`. The codec exposes
`decode` for re-materializing keys into output columns (used by
`HashAggregateExec`'s emit path). A join's keys and a window's partition
keys go through `sql/exec/KeyedRows.scala`'s `JoinKeys` instead (hashed a key
column at a time, no key object; a NULL join key in no group, a NULL partition
key equal to a NULL), which keys every type as the codecs do; a type the codecs key a new way needs the same case there and a
place among `keyed_rows_test`'s types, which holds the two to one answer. See
[architecture.md §2a](architecture.md#2a-keycodec--packed-keys-for-pipeline-breakers).
A hash outside a codec — a route to a shard or a spill bucket, a `java.util`
set of values — has to call the same values equal the codec does: a byte array
by content (`Arrays.hashCode`, never the array's own `hashCode`), a decimal by
value (`HashPartitioner.decimalHash` for a route, `KeyCodec.decimalKey` for a
stored value, never `BigDecimal.hashCode`, which includes the scale).
`HashPartitioner.shardsOf` and `HashJoinExec.columnHashCode` are the routing
models, `DistinctElement` the set one.

## Add an expression node

A bound expression is the sealed `Expr` trait in `sql/plan/Expr.scala`, and
several passes walk every kind of it, so a new node (as `SwitchCaseExpr` and
`BetweenExpr` were) is a case in each, or a pass meets it and fails:

1. The node itself: `dataType`, `eval(batch, row)`, and `evalVec(batch)` when
   the default per-row loop is too slow. The two must agree on every value and
   error (`fuzz/expr_parity_fuzz_test` holds them to it), and an operand needed
   on only some rows goes through `Operand.evalVec`, as `CaseExpr`'s do. A node
   that compares an operand it reads once can append that operand's vector to
   the batch (`Expr.withColumn`) and reuse an existing node over a reference to
   it.
2. The walks over bound expressions: `Expr.readsRandom`,
   `LogicalBuilder.isConstant`, `JoinSideAnalysis.sideOf` and `shiftToRight`,
   `ColumnProjectionPushdown`'s four (`colRefNames`, `rewriteExpr`,
   `joinCondNamesPerSide`, `remapJoinCondition`), `PlanValidator.checkExpr`,
   and `PlanSql.expr`, which prints it as the SQL the binder binds it from (an
   operand in parentheses where the parser would otherwise read another tree).
   A walk that only looks for a shape it can use, such as
   `ParquetFilterTranslator`, need not know the node.
3. The test harness's walks: `oracle/CleanRejection.children`,
   `ExprGen.render`, `Shrinker`'s `childrenOf` and its rebuild, `QueryGen.expr`,
   `ColumnProjectionPushdownTest`'s index check, and `oracle/PlanRoundTrip`'s
   `erase` and `PlanRoundTripFuzzTest`'s `kinds` and `children`, with the
   node's name added to `RequiredKinds` if the generators write it (else a
   case in `PlanSqlTest`'s queries). A node the binder makes only for some
   operands, as these two are made only for one that reads RAND(), is drawn
   by `ExprGen` over the rest too (`genBinderForm`), made of a generated
   plan's expressions by `oracle/BinderForms`, and read by
   `PlanRoundTrip.normalize` as the form its text binds to.
4. Its rows in `src/test/semantics/operators.txt`: an `Op` of
   `sql/plan/OperatorTable` over the pairs of kinds its typing admits, with a
   reference written from its definition where one is cheap (exact
   arithmetic, an order, a truth table, a matcher), and the table
   regenerated; the cells no reference reaches are read in the commit that
   adds them (plans/testing/29, W2).

## Add an expression kernel

A kernel that does less than the general path where its input lets it (a
constant on one side, a column with no NULL in the batch, a `String` it has
answered before) is a fast path, right only where it answers as the general
path does. Each has three parts (plans/testing/27, W2):

1. **Its counter.** A family of `sql/plan/Kernels` (`Kernels.Family`, its
   name and a `LongAdder`), and `Kernels.reached(family)` once a batch where
   the kernel does a batch's work, never a row. Tests alone read it.
2. **Its guard.** `fuzz/vector_forms_fuzz_test`'s
   `eachCorpusReachesEveryKernelFamily` asserts each of the three SQL
   generators' corpora reaches every family, and `slt/kernel_reach_test` the
   slt scripts it runs; a family no corpus reaches
   needs a producer in a generator first, with its own guard
   ([Add a property / generator](#add-a-property--generator)).
3. **Its twin.** The form of the input the kernel does not take, run beside
   it: a literal as a column (`oracle/LiteralsAsColumns`) for a constant's
   kernel, a scrambled batch (`DataGen.Dataset.scrambled`,
   `--config=scramble`) for one that skips its per-row test where the NULL
   bits are empty, a string re-instantiated (`DataGen.fresh`) for one keyed
   by a `String` instance. A new kind of fast path whose twin none of these
   gives adds its form to that oracle.

The kernel reads no NULL slot and nothing past the batch's rows
(docs/conventions.md), and `ExprBatchTest` gets its hand table first.

## Add a sqllogictest script

For SQL whose answer is known: a semantics decision, a regression, a function's
edge values. Scripts live in `src/test/slt/<area>/<name>.test`; the format is in
[testing.md](testing.md#sql-logic-tests).

1. Write the setup as `statement ok` records (`CREATE TABLE`, `INSERT ...
   VALUES`, or `COPY t FROM 'file'` for a table too large to write out, the
   file a `.data` file beside the script in Postgres's text format; the runner
   carries them out, the engine has no DDL) and each query
   as a `query` record whose header names every column's exact type
   (`INT,DECIMAL(13,4)`) and a sort mode, `rowsort` unless the query's ORDER BY
   fixes the order, with an empty `----` block. A query that must fail is a
   `statement error` record with the words its message must contain after
   `----`.
2. Fill the blocks from the engine:
   `bazel run //src/test/scala/com/transformer/slt:corpus -- --dialect transformer --complete src/test/slt/<area>/<name>.test`.
   It writes each result, and lists every query that failed or whose types
   differ from the header.
3. Check every value by hand: the engine wrote them, so a wrong answer is
   now in the script. Where SQLite shares the semantics, comparing with it is
   a quick second opinion; where the repo decided otherwise, the decision in
   `plans/robustness/` is the reference.
4. `bazel test //src/test/scala/com/transformer/slt:slt_test` runs it under every
   verification mode. A `nosort` query whose ORDER BY leaves ties diverges
   across layouts: add a key that breaks them.

The scripts are picked up by glob, so no BUILD change is needed. A slice of
SQLite's corpus goes under `src/test/slt/sqlite/`, cut at a record boundary with
a header naming its source. A port of another engine's tests
(`src/test/slt/postgres/`, `src/test/slt/spark/`) keeps that engine's answers,
never the engine's own: its header names the source file and commit and counts
what it leaves out by kind, and each record names its source line and any
rewrite (only one that cannot change the meaning). Its directory holds the
source's license text and notice (`postgres/COPYRIGHT`, `spark/LICENSE` and
`spark/NOTICE`). A port's new directory joins `LedgerTest.Ports`, which holds
a port to the engine's answers in twins alone.

**Porting a Postgres test file.** Fetch Postgres at the commit the other ports
name (`postgres/COPYRIGHT`), shallow and sparse, into a scratch directory as
data, and copy the file's `src/test/regress/sql/<name>.sql` and
`expected/<name>.out` to `postgres/sql/` and `postgres/expected/` unchanged.
Write the port's header (the source, the commit, what it leaves out by kind),
then its records in the file's order, each query's header naming the engine's
types of its columns and its sort mode (`rowsort` unless the ORDER BY fixes
the order), with an empty `----` block, and each record under a comment that
starts `# <name>.sql:<line>`, the line of the statement it ports (a record of
the port's own, a table it makes for a VALUES list, takes a comment that cites
no line, as `# For int4.sql:130: ...` does). Then

```bash
bazel run //src/test/scala/com/transformer/slt:pg_expected -- --fill src/test/slt/postgres/<name>.test
```

writes Postgres's values into every block, as each column prints them, and
lists what it could not fill: a query Postgres refused, which is a `statement
error`, and a cell psql prints alike for NULL and the empty string. Without
`--fill` the binary reports every block that says other than Postgres printed,
as `slt_test` does for every port, and with `--list` it prints each of the
source's statements as psql cuts it, marked where a record holds it, which
the header's count of what is left out is made from. Where the engine answers
otherwise, the record is a skip with its twin, or held out as a finding, as
above.

Mark each record the engine answers otherwise by design with `skipif
transformer <id>` on the line before it, the id of the rule it follows in the
[ledger](gotchas.md#answers-that-differ-from-other-engines-by-design), and
after a `#` what the particular case is, where the rule does not say it. A rule
whose id starts `refused-` is a construct the engine refuses, and needs nothing
more. Any other rule says the engine answers otherwise, so follow the skip with
its twin: the same SQL under `onlyif transformer <id>`, with the engine's own
answer, which `--complete` fills and you check by hand against the rule
(compare a DOUBLE whose last digit Java need not share, from `EXP`, `LN` or a
statistic, as SQLite's `T`). `slt_test` runs every skipped record once, in the
baseline, and fails a script whose skip no longer diverges as its rule says:
then the engine has changed, and the skip (and its twin) goes, or the rule
changes with a decision. A record the engine answers otherwise with no rule in
the ledger stays out of the script as a finding until a decision settles it;
the commit that decides it adds the rule's row (for a `refused-` rule, with
the text its refusal must contain) and its pin, a record of the engine's
answer under `onlyif transformer <id>` in a script of this repo's own, then
the skips that cite it. A DOUBLE the other engine printed in full is
compared exactly; one it printed to fewer digits (Postgres's float8 under
`extra_float_digits = 0`, 15 significant digits) as SQLite's `T`, which prints
a DOUBLE to 15, since `R` prints every integer digit of a large one; and one
from a C math library function, whose last digit Java's need not share, as
`R`, to three places.

**Vendoring a file of CockroachDB's or DataFusion's.** These come in as they
are (plans/testing/12, decision 1), read through their dialect at load time,
so a later re-sync is a copy and the diff against upstream shows every line
added. Fetch the source at the tag or commit the directory's other files name
(`cockroach/NOTICE`, `datafusion/NOTICE`), shallow and sparse, into a scratch
directory as data, and never run anything in it; never take CockroachDB's
master or anything under `pkg/ccl/`. Copy the file to
`src/test/slt/<cockroach|datafusion>/<name>.test` under a header naming its
source path and commit and, where its tables have unconstrained `DECIMAL`s,
the line `# transformer: an unconstrained DECIMAL is DECIMAL(p,s)` with the
scale its values need. Then run it, carrying on past a statement that fails,
and write what did not pass:

```bash
bazel run //src/test/scala/com/transformer/slt:corpus -- src/test/slt/cockroach/<name>.test \
    --dialect cockroach --modes none --keep-going --problems /tmp/<name>.jsonl
```

Each line is a record that did not pass, with the engine's own answer. Mark
each with a condition line above its directive, and run again until none is
left, since a record held now changes what later ones read:

- a construct the engine refuses by a rule of the ledger: `skipif transformer
  <id>`, and for a rule that is no refusal (`div-zero-null`,
  `division-keeps-type`, `no-interval`, ...) the twin after the record, the same
  SQL under `onlyif transformer <id>` with the engine's answer, written as the
  format writes a result;
- what the engine or the runner lacks (a function, a clause, a type in a cast,
  a statement such as `ALTER` or `SET`, a constraint's error, the rows or the
  table a held statement makes): `onlyif cockroachdb # needs <what>`;
- an answer no rule covers, or an error both engines raise for different
  reasons: `onlyif cockroachdb # held: finding <id>, <what>`, listed in the
  plan's findings for the user until a decision settles it.

`slt_test` then runs the file under every mode; a hold or a skip that no
longer diverges fails it as stale. Count what each file runs, skips by rule and
holds by kind in its header.

**Vendoring a file of DuckDB's.** The same way, at the tag `duckdb/NOTICE`
names, into the directory of `src/test/slt/duckdb/` that mirrors its place under
DuckDB's `test/sql/` (a `.test_slow` file as `<name>_slow.test`), and with
`--dialect duckdb`. Two things differ. An error DuckDB raises passes on any
clean refusal of the engine's (plans/testing/34, decision 2), so `--problems`
also writes each such error that passed, with the engine's refusal: one the
engine refuses only for what it lacks (`Unknown function`, a construct it does
not support, syntax the parser does not read, a type, a table a held statement
would have made) is held as needing that, `onlyif duckdb # needs ...`, not
counted as an error both raise; and a held error record is not run to check its
hold. A record inside a `loop` or `foreach` is one record for every copy, so it
is held rather than skipped where a rule explains it (`onlyif duckdb # by
design, <rule>: a loop repeats it`), its copies answering each their own way.
A DuckDB float compares within 1%, as DuckDB's own runner compares it, so a
block written loosely (`42.12345` for 42.1235) is DuckDB's answer, not a
finding. Vendor a file only where it runs at least one of DuckDB's answers or
skips one by a rule, and count it in the header as
`types/decimal/test_decimal_ops.test`'s is.

**Importing a Spark test file.** Spark's `SQLQueryTestSuite` files are ported
by a converter rather than by hand, since one file can hold over a thousand
records: `SparkImport` (`//src/test/scala/com/transformer/slt:spark_import`)
reads each source's input (`inputs/<name>.sql`, for line numbers) and golden
file (`results/<name>.sql.out`, every statement's schema and output under ANSI
mode) and writes the scripts under `src/test/slt/spark/`. To add a file, add
its `Source` to `SparkImport.Sources` (the script it goes to and the sentence
its header describes it by), then run the converter over a checkout of Spark's
`sql/core/src/test/resources/sql-tests` at the commit the scripts name:

```bash
bazel run //src/test/scala/com/transformer/slt:spark_import -- \
    --sql-tests <spark>/sql/core/src/test/resources/sql-tests \
    --commit <sha> --report /tmp/spark-report.txt
```

Clone Spark into a scratch directory as data, shallow and sparse (the
`sql-tests` directories you need, `LICENSE` and `NOTICE`), and never run
anything in it. The converter runs each record on the engine in the baseline:
a record the engine answers as Spark does is kept; one it answers otherwise by
a rule of the ledger (`SparkImport.Rules`, each reading both the SQL and both
answers) is skipped under that rule, with its twin; one needing a type, a
literal or a function the engine lacks is left out and counted
(`Rewrite.lacks`); and one no rule explains, or that both engines refuse for
different reasons, is held out and listed in the report, a finding for the
user rather than a skip. A record the engine refuses for what it lacks (a
function its catalog has not, syntax, a type in a CAST, a construct it refuses
by name) is left out by that need, not held; a temporary view of a `VALUES`
list becomes a table of the types Spark gives its columns; and a record kept
as Spark's answer is run under every verification mode first, and held where
a mode answers otherwise, so the script passes `slt_test`. The scripts are
vendored, so read the report and the diff: each held record is a question,
and each new skip should read as its rule. A new kind of divergence gets a rule only from a decision, with its
ledger row and pin. Changing the converter regenerates every script; the
commit carries the new scripts with it. A file's records keep Spark's answers,
`slt_test` runs them under every mode, and a rewrite the converter does not
already make (`SparkImport.Rewrite`) is a change to the converter, named in
each record it touches and in the script's header.

A file of Spark's `postgreSQL/` (its ports of PostgreSQL's regression tests)
reads tables Spark's suite makes before the file runs; `SparkImport.SuiteTables`
makes the ones a file names, at the top of its script (onek and tenk1 loaded
with `COPY` from `postgres/data/`, which holds Spark's `test-data/postgresql/`
files byte for byte, and aggtest's four rows as an `INSERT`), and its script
goes under `spark/postgresql/`, which `slt_spark_postgresql_test` runs. A
statement the runner cannot carry out (`TRUNCATE`, `ALTER TABLE`, an `INSERT`
of a value its `DECIMAL` column holds only rounded, a function in its values
the engine has not) is left out with its table, and so is every statement and
query after it that reads that table, until a statement makes it again. A
record the engine answers with an integral quotient is put down to
`division-keeps-type` only where the query with each `/` dividing `DOUBLE`s
(`SparkImport.divideDoubles`) answers as Spark does, and a statistic over
`FLOAT`s that a mode answers in other last digits only is left out, since an
exact column cannot compare it. A script is written where a query or an error
is kept, not only the statements that make its tables.

A **golden plan** pins the plan a query gets, where a planner change could
keep its answer and lose what makes it fast (a join that stops hashing, a
filter that stops reaching its scan): a `query T nosort` record of `EXPLAIN
<query>` under `src/test/slt/plan/`, filled by `--complete` like any other and
checked by hand against what the optimizer should do. It runs in the baseline
alone, since each mode makes another plan, and plain `EXPLAIN`'s sections are
logical, so the plan holds under every whole-suite configuration; `EXPLAIN
VERBOSE`'s physical section depends on the sharding settings and is no golden
plan.

**The agreed corpus** (`src/test/slt/agreed/`, written by
`//src/test/scala/com/transformer/slt:agreed_corpus`, testing.md's "The agreed
corpus") is regenerated, never edited by hand. Each change below regenerates
under review, its diff showing every record it moved:

- **A feature, or a feature's quota**: a `Feature` in
  `fuzz/AgreedGen.scala`, its id the script's name and its quota the records
  the tool keeps for it, which `slt/agreed_corpus_test` holds the script to,
  and a producer in `AgreedGen.draw`.
  Draw from `QueryGen` and `MetaQueryGen` where they reach the shape (filtered
  by what the query reaches, as `readsDecimal` does); build it from their pools
  and node types where they do not, as `window`, `decimal`, `text`, `temporal`
  and `topN` do; a shape both generators should draw belongs in them (plans/testing/15).
- **A normalization rule** (what counts as the references' one answer): a
  named entry of `AgreedCorpus.Normalize.Rules`, which every script's header
  lists and the guard checks, and its use in `Normalize.read` or
  `AgreedCorpus.agree`. A looser rule turns a real difference into agreement,
  so say in its text exactly what it lets through.
- **A construct the three do not share**: an `Outside` in `fuzz/PortableSql`
  naming why (Postgres has no such function, or the engines compute it each
  their own way), which the report counts; never one the references agree on
  and the engine answers otherwise, which is a finding or a ledger rule.
- **A finding held for the user**: its id in `PortableSql.HeldRules`, and how
  the engine-typed variant writes the engine's rule in Postgres's SQL (as
  `concat-null` writes `CONCAT` as `||`), so the tool holds exactly the records
  that rule explains and reports any other difference as new. Once the user
  decides, the rule becomes a ledger row (the tool's by-design classification
  then cites it, with its twin) or the engine changes; either way the held id
  goes.
- **A ledger rule the tool cites**: a refusal is found by its text; a value
  rule needs a check that confirms it, as `decimalByDesign` asks Postgres for
  the query with the engine's DECIMAL types written in, and `doublePrecision`
  holds a statistic to 15 digits.

## Add a property / generator

The property-based testing harness lives in `src/test/scala/com/transformer/fuzz/`
(a `testonly` `scala_library` named `fuzz`). `Rng`, `Props`, `Shrinker`, and
`RowOracle` are the reusable core; `ExprGen` + `oracle/ExprParity` are the first
property (eval-vs-`evalVec` parity). See
[testing.md](testing.md#property-based-testing-fuzz) for how it runs.

**To add a new property** over an existing generator:

1. Write a `*Test` class (so `suffixes = ["Test"]` discovers it) that depends on
   `:fuzz`. Call `Props.forAll(name, gen, shrink)(prop)`. `gen: Rng => A` builds
   the value, `shrink: A => Iterator[A]` yields strictly-smaller candidates
   (compose `Shrinker.{int,long,string,list}` or write your own), and `prop`
   throws on a counterexample (a plain `AssertionError` is fine — `Props`
   catches it, minimizes, and prints the seed).
2. Draw randomness only through `Rng` (`oneOf` / `weighted` / `between` / `bool`
   / `split`). Determinism is the contract: same seed must reproduce exactly, so
   never reach for wall-clock time or `Math.random` in a generator.

**To teach `ExprGen` a new `Expr` node** (do this whenever you add one to the
engine — the parity fuzzer then guards its `evalVec` override automatically):

1. Add a producer to the matching target dispatch — `genBoolean`, `genNumeric`,
   or `genString` (or a new branch in `genTyped` for a new result category).
   A producer is a `() => Expr` thunk that builds the node to the requested
   target `DataType` and recurses for children via the local `sub(t)`.
2. Hold the two invariants `ExprGen` documents: **type-correct** (the node's
   `dataType` must equal the requested target — `generate` asserts this) and
   **total but on its values** (a tree may fail only where a value does, with
   an `ArithmeticException` or one of `CleanRejection.DataErrors`, which
   `ExprParity.owned` lets through and both paths must raise alike; the CASTs
   that can fail are drawn on purpose by `genFailingCast`, but text to INT,
   the guarded shapes' CAST, whose failure means a conditional evaluated an
   operand it did not need). If your node fails some other way, extend
   `oracle/ExprParity` rather than letting the generator throw. Totality is
   the *only* reason to exclude a shape: a shape held out because the engine diverges on it needs an engine
   fix plus a coverage guard on the way back in, not a permanent gate — see
   `generatorReachesIeeeSpecialValues` and the `NaN`/`-0.0` entry in
   [gotchas.md](gotchas.md).
3. Also add the deterministic case to
   `src/test/scala/com/transformer/sql/plan/ExprBatchTest.scala` — that suite is
   the per-override gate; the fuzzer is the generative net over it.

**To add a new `DataType` to the fuzz corpora** — do this whenever the engine
gains a type, and in this order. The four generators draw from separate pools,
so widening one is not widening the others; a type that reaches three of them
leaves the fourth's oracles blind to it, and that is how four of the ten types
went unfuzzed until plan 04.

1. **`RowOracle` first.** The oracle compares with the engine's `=`, which for
   a byte array (content) and a decimal (value, not scale) is not the JVM's
   `equals`, and a comparator that gets a type wrong makes every property over
   it vacuous or falsely red with no way to tell which. Give `normalize` the
   type's equality and `hashCode`, and add a pool for it to `row_oracle_test`'s
   `agreesWithOpsEqOnEveryNonFloatType`, which holds the oracle to `Ops.eq`.
   A sort orders it twice over, boxed (`SortKey.compare`, through `Ops.cmp`)
   and typed (`SortKey.order`): give `KeyOrder.apply` its case, comparing its
   vector's values through the primitive `Ops.cmp` calls for it (the build
   says so, since the match is over a sealed type), and add its pool,
   with the values its order is easy to get wrong on, to
   `sort_key_order_test`, which holds the two forms to one sign.
2. **`ExprGen`.** Add it to `GenTypes` (draw from that list with `pick`, not
   `oneOf`, so a type with several declared variants such as DECIMAL is drawn
   as one type), give it `genValue` and `sentinel` cases, and route it in
   `genTyped`. Let it reach every producer the engine answers for over it and
   none it does not — the binder's rules, not convenience, decide (see the
   object comment for the four that arrived together: a DATE meets only a
   DATE, a BINARY is never text, a DECIMAL's arithmetic is built as the binder
   builds it and only where its type holds every answer). Its pool should hold
   the values its comparison is easy to get wrong on, and for a number the
   values a DOUBLE computes wrong.
3. **`DataGen` and `QueryGen`.** `DataGen.ColumnTypes` is `ExprGen.GenTypes`,
   so the type arrives with it; give it a `genDomain` case (a narrow slice, so
   keys collide, of values that cannot fail a spill the in-memory run passes)
   and a `fresh` case if its values are mutable. `QueryGen` then reaches it at
   every site that takes any column, so teach `SqlRender` its literal, its NULL
   (`CAST(NULL AS t)`, or the untyped `NULL` when the binder reads no type name
   for it), and `genLitValue` / `litSqlOfType`; where SQL cannot write a
   literal of it, keep it out of the sites that need one, as a BINARY is kept
   out of HAVING. Give `genAtom` a comparison for it (against what the binder
   allows it to meet, built from expressions whose type is exactly that:
   `QueryGen`'s target type is only a hint, so `c + 0` asked for as an INT can
   be a FLOAT), `genInList` items, and a `genValue` branch so a projected item
   can be one.
4. **`MetaQueryGen`.** Add it to `PayloadTypes` (which is `GenTypes`) and, if
   it can key a join, to `KeyTypes`, with a `payloadDomain` /
   `sharedKeyDomain` case and a `genLit` case; give `genAtom` its comparison,
   and decide whether TLP may partition on it (`isPartitionable`, every type
   today: a comparison of two non-NULL values of it must be TRUE or FALSE, as a
   float's is since `NaN` sorts above every number) and with what
   (`hasLiteral`).
5. **The guards assert the values, not just the shape.** Name the type's
   breaking pairs as a `DataGen.ValueTag` (`valueTags` reads them off a
   column, `pairTags` off two values) and extend the per-type guards in
   `ExprParityFuzzTest`, `ModeDifferentialFuzzTest` and `MetamorphicFuzzTest`:
   each asserts the type reaches every site its corpus has (a comparison, an
   `IN`, an ORDER BY and GROUP BY key, `MIN`/`MAX`, a join key, a TLP key) AND
   that the column there holds those pairs, with the measured counts in the
   comment. Then re-measure every other guard, since the new type took draws
   from the old ones.
6. **Campaign before landing.** A widened corpus finds what the narrow one
   could not reach — plan 04's found `ABS` of a decimal computing in DOUBLE and
   a NULL-typed column failing every spill — so run the metamorphic, sharded
   and mode-differential campaigns at `FUZZ_SEEDS=20000` and treat each
   finding the plan-02 way: a deterministic regression, the engine fix, and
   then the guard. Never gate the shape back out of the generator to get green.

**To add a value class to a pool** (a kind of character to `TextPool`, a kind
of edge value to a type's domain): put its values beside the neighbours they
are easy to confuse with, since every generator draws a contiguous slice of a
pool and a class only tests anything where it meets them; write text as code
points (`TextPool.text(0x131)`), never as a backslash-u escape, which the
editing tools decode into the raw character. A `TextPool.TextClass` names its
code points, and the three `textReachesEveryStringSite` guards (mode-differential,
metamorphic, frontend) tally every class at every string site by
`TextClass.All`, so a new class is measured the day it lands: read the tallies,
grow a block whose thinnest cell is under about 3x its floor, and never lower
the floor. A class that can make a query fail on its data (a value at a type's
edge) is the new-runtime-error checklist's: its message joins
`CleanRejection.DataErrors` and `ExprParity.owned`, and the layout and
metamorphic oracles take it by their failure rule. A class over which two
spellings the frontend holds equal part by a rule no decision covers is a
finding: record it as a `SyntaxEquivalence.Known` with `onlyWhere`, recognizing
the case by what it holds (as the ILIKE shape over a letter whose capital and
small forms are not one pair is), never by gating the class out of the pool.

**To add a SQL shape to `QueryGen`** (the mode-differential fuzzer's query
generator): add it to the structured `GenQuery` (a new `AggSpec` for an
aggregate, a new producer in `genValue` / `genPredicate` for a scalar shape, or a
new clause field), render it in the matching `render` / `SqlRender` branch, and
extend the `Shrinker.queryCase` moves so it still minimizes. Two invariants keep
the reject rate near zero and the property sound:

- **Fails only on its data** — a query that binds must run in every mode, or
  fail on a value of its data with one of `CleanRejection.DataErrors` (an
  overflow, a decimal past its precision, a date past its range, text a CAST
  cannot read), which every mode must then do alike (decision 1 of
  plans/testing/15). A new node kind that can fail on a value joins
  `QueryGen.mayFail`, so a WHERE or ON condition holding it is one the
  optimizer may move; a new failure is the new-runtime-error checklist's (its
  message in `DataErrors` and `ExprParity.owned`). Never cast a literal that
  can fail: the binder folds it, and the query fails before it reads a row.
- **Paren-free-safe** — `SqlRender` emits no grouping parentheses and relies on
  precedence. (The binder rejected them historically; it accepts them now, so
  teaching `SqlRender` to emit them is an open widening opportunity — but until
  it does, the rule below still binds.) Only generate
  trees that stay type-correct under a precedence-only reparse: arithmetic
  operands numeric, `||` operands string, comparisons same-category (never a
  boolean operand). Decimal arithmetic is the exception: its type depends on
  what each side is, so `SqlRender.decimalSide` gives it the parentheses
  precedence needs (only those: JSqlParser rejects some statements with three
  stacked). A unary minus renders `-(x)` and a `NOT` over anything but a
  column or a literal `NOT (...)`, since two signs in a row do not parse and
  the parser hangs a second `NOT` on a comparison's left side. Confirm with the `bindRejectRateIsLow` guard before
  merging, and over a large block when the change is to a type rule or to
  rendering: 500 seeds missed a reject that 20000 found. `FUZZ_PROBE_SEEDS=20000`
  (or `-Dfuzz.probe_seeds`) sets both guards' block without an edit, e.g.
  `bazel test //src/test/scala/com/transformer/fuzz:mode_differential_fuzz_test
  --test_filter='.*#bindRejectRateIsLow' --test_env=FUZZ_PROBE_SEEDS=20000`,
  and the tally of reasons it prints is what to read.

Exclude anything non-deterministic (`RAND()`, the clock functions) or
mode-unstable (`LIMIT` and `OFFSET` without a total order — a cutoff among tied
rows keeps a different row subset depending on merge order). If a new shape needs a comparison tolerance, add it to
`RowOracle.multisetEquals` (today only `Double` columns are tolerant). A new
column type needs its equality there first; see the recipe for a new
`DataType` above.

**To add a mode to `ModeDifferential`**: add an entry to the `modes` sequence — a
`(label, MaterializedView, ExecutionOptions)` triple. Layout modes come from
`Dataset` (`singlePartition` / `evenPartitions` / `withEmptyPartitions`); option
modes flip `ExecutionOptions` flags. Keep the count modest (each entry is one
extra engine run per case) and remember the gate that is NOT a mode here:
sharded-vs-collapsing aggregation and broadcast-vs-shuffle joins are frozen at
class load (`LogicalPlanCardinality.{MinShardableSize, BroadcastBuildThreshold}`),
so they cannot be toggled within a JVM — the `sharded_mode_fuzz_test` target
exercises the sharded path instead, in a separate JVM via `jvm_flags` (see
[testing.md](testing.md#property-based-testing-fuzz)).

**To add a shape to `JobDagGen`** (the DAG-scheduler fuzzer's job generator):
the generated job is not a SQL corpus — its bodies are deliberately trivial
row-monotone `UNION ALL`s — so a new shape belongs there only if it changes what
the SCHEDULER has to decide: a new way to acquire a dependency, a new terminal
status, a new per-task config that changes which code path a worker takes. Three
invariants keep `oracle/DagSchedule` an exact oracle, and a new shape must hold
all three:

- **Acyclic by construction** — a task references only inputs and tasks with a
  lower index, so `TaskDag.build` never rejects the job and the expected status
  is one forward pass.
- **The expected outcome must be forced, not hoped for** — a `ValidationFails`
  task's check must return rows on every seed, which is why bodies never filter
  and inputs are never empty. A shape whose outcome depends on the data makes
  the oracle unsound, not merely noisy.
- **Injected failures must reach the WORKER** — `Fails` selects a column that
  does not exist, so the statement still parses and `TaskDag` recovers the same
  edges. A failure that instead trips `TaskDag.build` aborts the whole job and
  tests nothing about propagation.
- **An injected failure's statement must be its task's alone** —
  `JobCase.executor` finds the task to fail or stop by its statement's text,
  so no validation may share that text. `SELECT k, v FROM t3` is the whole
  statement of a task reading `t3` alone, and a `ValidationFails` check with
  that text took the stop meant for that task (seeds 126 and 31111775); the
  check selects `v, k` now, and `executor` refuses a job where a validation
  has an injected statement's text.

Then teach three places about it together: `DagSchedule.expectedStatuses` (if it
affects status) or `DagSchedule.expectedWarnings` (if it affects the run's
warnings, as an input no task reads does), `Shrinker.jobCase` (a
strictly-reducing move that removes it), and `generatorCoversScheduleShapes` (a
tally plus an assertion that it is reached; a shape too rare for that guard's
60 seeds gets a guard of its own over more, as `generatorCoversInputFailures`
does). The measure in `shrinkerTerminatesAndReduces` must count the new field
too, or the shrinker will appear to stall on it. A draw that is not part of
the DAG comes from its own `rng.split()` after the existing ones, so every
existing seed keeps the case it had.

**To record a frontend finding** — a failure `oracle/CleanRejection` or
`oracle/SyntaxEquivalence` reports, or text the parser drops — write its plan in
`plans/robustness/` first, then name it where the property will recognize it:
a `CleanRejection.Defect` with a recognizer that reads the throwable (a
run-time failure that can only be told by its plan wants the bound plan passed
to `CleanRejection.classify` again, which `BoundPlan` walks), never the
generator's intent; a
`SyntaxEquivalence.Known` for a shape; or a `knownPlan` on an entry of
`SqlTextGen.BeyondTheTable`. A `Known` that holds only over some values gives
`onlyWhere`, a test of what the case holds, and the shape stays held to its
observability guard. Each carries a repro over
`SqlTextGen.ReferenceTables`, and the matching `FrontendFuzzTest` check fails
when the repro stops showing the defect, so the entry is removed with the fix,
the same contract as removing a generator gate. Excuse no more than the defect:
recognize it only where it is the cause, so a failure that merely resembles it
is still checked in full. Do not match on a `ClassCastException`'s or
`NullPointerException`'s message: HotSpot throws a hot implicit exception
preallocated, with none.

## Add a metamorphic relation

The metamorphic fuzzers (`metamorphic_fuzz_test`, and its sharded re-run
`sharded_mode_fuzz_test`) check multi-relation SQL against invariants decided by
SQL semantics alone — no reference engine, so they catch SEMANTIC bugs every
execution mode agrees on. `MetaQueryGen` is the generator;
`oracle/{Tlp, NoRec, MetaModeDifferential, JoinCommutativity, AggDecomposition}`
are the five live relations. See
[testing.md](testing.md#property-based-testing-fuzz).

**To add a new metamorphic relation** (a new semantic invariant over a generated
`MetaQuery`):

1. Add an `oracle/*.scala` with `check(mc: MetaCase): RelEngine.Verdict`. Run the
   query (or its variants) via `RelEngine.execute` / `collectRows`, compare with
   `RowOracle.multisetEquals`, and return `Held` / `Skipped` / `Rejected`. Return
   `Rejected(RelEngine.rejectReason(e))` for a bind/plan `IllegalArgumentException`
   so it counts toward the bind-reject rate rather than reading as a finding;
   throw `AssertionError` only on a genuine semantic violation (`Props` minimizes
   it via `Shrinker.metaCase`).
2. Add a `@Test` to `MetamorphicFuzzTest` — and, if the relation should also hold
   under sharded planning, the same `@Test` to `ShardedModeFuzzTest` — calling
   `Props.forAll(MetaQueryGen.generate, Shrinker.metaCase)`. Keep the default
   budget small (each case runs the engine several times); the campaign scales it.
3. Add a **coverage guard** next to it. A relation that silently skips every case
   — or that stops reaching the shape it was written for — is green and worthless,
   and nothing else notices. Two models, pick by cost:
   - `joinCommutativityIsNotVacuous` runs `check` over a fixed block of seeds and
     asserts a healthy `Held` share. Use it when the relation is cheap (two
     executions per case).
   - `aggDecompositionCoversEveryColumnType` asserts over the GENERATED CORPUS
     instead, via a `private[fuzz]` helper on the oracle
     (`AggDecomposition.coveredTypes`) that reports what `check` *would* exercise
     without running a query. Use it when the relation is expensive — and whenever
     the thing at risk is which VALUES or TYPES the relation reaches, not merely
     whether it ran. `MIN`/`MAX` picks its accumulator slot from the column type,
     so "every payload type still reaches a `MIN`/`MAX` decomposition" is the
     assertion that keeps a slot bug from hiding again.

   Then size the seed block from the MEASURED rate, not from what the guard
   beside it uses. A corpus-reading guard costs nothing per seed, and the chain
   it asserts can be very thin: `rankWindowsReachIeeeSpecialOrderKeys` needs a
   rank window AND a float ORDER BY key AND a `NaN` in it, which is 0.04% of
   seeds — over the 2000 its siblings read, the count is about 1 and no bound
   distinguishes rare from gone, so it reads 100000. A corpus that widens moves
   these rates too: when the column types went from six to ten, a float column
   lost draws, and that guard, which had read 20000, sat one seed over its
   bound. Re-measure every guard over the widened corpus, not only the new
   ones.

   Set the bound to separate "rare" from "gone", not to pin the current number:
   the corpus is a fixed seed block, so counts are stable, but a bound sitting one
   or two seeds under the observed rate turns any generator tweak into a failure.

**A relation over syntax** rather than execution — two spellings of one query
that must agree — is a shape in `SqlTextGen.SpellingShapes`, not a new oracle:
list the spellings (two or more; a case draws two), with `{x}` / `{y}` / `{n}` /
`{m}` / `{p}` for the parameters `spellingParams` draws, and a degenerate query
that drops what the pair is about (the filter, the limit, the NULL placement),
or `None` for a shape of spelling alone. `oracle/SyntaxEquivalence` compares the
two on column types and rows, and `syntaxEquivalenceIsNotVacuous` requires every
shape to be observable against its degenerate query on a share of seeds. A shape
that disagrees today is a defect: record it in `SyntaxEquivalence.KnownDefects`
with its plan and a repro, never by leaving the shape out.

**A value-preserving form** (EET, `oracle/Eet`) is a case of `Eet.wrap` and its
name in `Eet.Forms`, which `rewritesReachEveryPositionAndForm` then holds to a
share of the corpus. A form must keep its expression's type exactly (the
binder's one rule for branches, `Analyzer.branches`, refuses a DECIMAL beside a
DOUBLE no query wrote), must never evaluate what the unwrapped expression would
not on a row that needs it (a branch it plants that fails must stay unused),
and must print as text JSqlParser reads: probe a new shape in a CAST, under IS
NULL and deep in an AND/OR chain, where it reads fewest. A position the binder
reads a constant at (a ROUND's scale, a number beside a DECIMAL) is no position
for a form, which is why `eligible` skips every expression that reads no
column.

**A TQS split** (`oracle/JoinTruth`) grows by a table or a key in `genSplit`, an
`Edge` naming the column that keys it, and a query shape in `genQuery` that
`expected` can answer: keep the evaluator to joins along keys, comparisons
of a column with a literal and the four aggregates, since it is a second
implementation of join semantics and a richer one would share the engine's
mistakes. A new shape gets a tally in `queriesReachEveryKindAndBothUnmatchedSides`
and, where the evaluator learns something new, a case written out by hand in
`theEvaluatorKnowsEachJoinsAnswer`.

**A forced strategy** (DQP, `oracle/ForcedPlans`) is a `Spelling` case and a
branch of `ForcedPlans.spell`, which rewrites one join's bound condition into
another that keeps the same pairs, plus its entry in `ForcedPlans.Strategies`
with the spill setting it runs under. Read where it lands off the physical
plan, as `joinPaths` does, and add the path or codec it reaches to the
assertions of `strategiesReachEveryPathAndCodec`, so a spelling the planner
stops honouring fails the guard. A strategy that needs a JVM-wide setting (a
sharding gate, the batch capacity) goes in a target with `jvm_flags`, as
`sharded_forced_plan_fuzz_test`, never behind a seam in the planner.

**Three rules keep generated SQL sound and bindable** — hold them in any new
relation or generator extension:

- **Qualifier-in-name, scope-correct.** Every column reference carries its table
  qualifier inside `ColRefExpr.name` (e.g. `"t0.c0"`), and the generator only
  references columns in scope for the clause it builds (a join ON sees both
  sides; a `UNION` arm sees only its own FROM). Stay paren-free — `SqlRender`
  emits none but for decimal arithmetic, so every other generated tree must
  stay type-correct under a precedence-only reparse (see
  [gotchas.md](gotchas.md)).
- **TLP partition keys must be type-reliable.** `QueryCore.tlpCandidates`
  restricts the partition column to output columns whose runtime type survives
  a precedence-only reparse: a bare column, a group key, an aggregate or a
  window. A computed `Int`-labelled column can reparse to `Double` (e.g. `-1.0 %
  c`), so a literal of its declared type may not be what it compares with. Every
  type partitions, FLOAT and DOUBLE included: a comparison of two non-NULL
  floats is TRUE or FALSE (`NaN` equals `NaN` and sorts above every number), so
  a `NaN` row lands in exactly one of `p` / `NOT p` / `p IS NULL`.
- **TLP partitions the OUTPUT, not the input.** The base is a CTE wrapper,
  `WITH [cte defs,] q AS (<body>) SELECT * FROM q [WHERE <partition>]`
  (`MetaQuery.tlpBase`), so the relation holds for aggregates, windows, unions,
  and joins with no aggregate-level decomposition (which is unsound for
  non-distributive aggregates). Derived-table subqueries in FROM are unsupported
  by the binder, so the CTE wrapper is how output-level partitioning is expressed.

## Add spill to an existing operator

`SortExec`, `HashAggregateExec`, `DistinctExec`, and `HashJoinExec` are
spill-capable. To add spill to another breaker (e.g., a future
`WindowExec` spill in v1.1):

1. **Accept `opts: ExecutionOptions = ExecutionOptions.Default`** as the
   last field on the operator's `case class`. Update
   `PhysicalPlanner.plan(...)` to pass through `opts` when constructing
   the operator.
2. **Compute `spillEnabled` once** — `opts.spillEnabled` plus any
   operator-specific capability gate (e.g.,
   `AggStateSerde.allSpillable(aggs)` in `HashAggregateExec`).
3. **Compute the threshold lazily** via
   `Spill.effectiveThresholdBytes(opts, Scheduler.parallelism)`.
4. **Use `Spill.openOperatorDir("op-name")`** to allocate the per-call
   temp directory. Wrap the emit iterator with a wrapper that calls
   `OperatorSpillDir.close()` when exhausted; the JVM shutdown hook in
   `Spill` catches abandoned iterators.
5. **Accumulate `Spill.estimateBytes(batch)`** per input batch; flush
   the current state to a parquet file under `spillDir` when over
   threshold, then reset the in-memory state. Cap total runs at
   `opts.spillMaxRuns` with a clear error message. An operator that holds
   what it reads in typed arrays of its own can count those instead, as
   `SortExec` counts its run (`SortRun.heldBytes`: arrays by capacity, each
   shared object once), which an estimate of each batch overcounts several
   times for strings a reader shares and undercounts for boxed values.
6. **Fold spill files back at emit time.** The pattern from
   `AggSpiller.foldCodecSpillFiles` works for any in-memory map:
   `ParquetReader.fromPath(file.toString)`, iterate batches, decode
   each row, merge into the live state.
7. **Add a `*SpillTest`** asserting bit-equal output between
   `spillEnabled=false` and `spillEnabled=true` with a 1-byte
   threshold. Cover empty inputs, single-row inputs, and a
   `spill_max_runs` overflow.

For state with novel encoding (think `WindowExec`'s per-partition
buffered rows), follow the `AggStateSerde` pattern: add a `writeSelf` /
`readSelf` pair to whatever serializable state the operator carries,
then a thin dispatcher object that knows how to read it back given the
operator's plan-time metadata.

Operators that *can't* meaningfully spill (state doesn't round-trip
through a typed schema, or partitioning logic is incompatible) should
silently fall back to the in-memory path when spill is requested
rather than throwing — exposes the limitation to documentation, not
to users at run time. See `HashAggregateExec.spillEnabled`'s
`AggStateSerde.allSpillable` guard for the pattern.

## Add a counter to an operator

Per-operator counters surface in `_perf.json` and are read by the macro
bench, the perf-tagged regression test, and (eventually) the GUI. Adding
one is mechanical but every step matters — a counter that allocates on
the hot loop or drifts the names array out of sync will trip
`DisabledOverheadBench` or `OperatorCountersTest`. Procedure:

1. **Declare the constant.** In the operator's companion object, add
   `final val IdxYourCounter: Int = <highest existing Idx + 1>`. The
   constant is `final val` so the JIT can const-fold the array offset
   in the inner loop.
2. **Extend the names array.** Add `"yourCounter"` to the operator's
   `IdxCounterNames: Array[String]` (or, for `ExchangeExec`, the
   `counterNamesFor(numShards)` helper) at the position matching the
   index. The name lands verbatim as a JSON key in `_perf.json`.
3. **Increment in the operator.** Use the existing pattern:
   ```scala
   if (metricsNode != null) metricsNode.counters(IdxYourCounter).add(delta)
   ```
   Allocation-free, one branch, one `LongAdder.add` call. Don't read
   strings or build collections on the per-row hot path.
4. **Extend the index-drift test.** In
   `src/test/scala/com/transformer/core/metrics/OperatorCountersTest.scala`,
   bump the corresponding `IdxCounterNames.length must equal highest
   Idx + 1` assertion's right-hand side to point at your new constant.
   This catches the case where someone bumps the index but forgets the
   names array (or vice versa).
5. **Add a populated-counter test case.** Either extend an existing
   `<operatorName>ExecPopulatesInMemoryCounters` test or add a new
   `@Test` method. Build a small fixture, drain the operator with a
   freshly-constructed `MetricsNode`, snapshot, assert the counter
   incremented to the expected value.
6. **Update the counter inventory in `docs/benchmarking.md` §2.** Add a
   one-line description of the new counter so consumers know what it
   measures.
7. **Hold it to the rows.** Where the counter says something about the rows
   (a count of groups, of rows read or routed), add its rule to the
   operator's line in `fuzz/oracle/Counters` and to architecture §2d: every
   metrics mode of the fuzz harness then holds it, read whole and in part
   under a LIMIT (plans/testing/29, W6).

If the counter is on the spill code path only (zero when spill never
fires), document that explicitly — readers of `_perf.json` need to know
whether "0" means "the path didn't trigger" vs "the path triggered but
nothing happened".

## Add a logical-plan optimizer pass

`LogicalOptimizer.optimize` (in `sql/plan/`) runs each pass once in a fixed
order — `FilterPushdown`, `JoinOrder`, then `ColumnProjectionPushdown` today.
`JoinOrder` is the model for a pass that moves columns: it returns where each
column went and re-indexes the expressions above up to the node that makes new
columns. To add a new pass:

1. New file `sql/plan/<MyPass>.scala` exposing a single
   `def apply(plan: LogicalPlan): LogicalPlan`. The body is a recursive
   `rewrite` matching every `LogicalPlan` case — a missed case is a compile
   error ("match may not be exhaustive"), as every compiler warning is
   ([conventions](conventions.md)). Pass-through nodes (Project, Sort, Limit,
   Distinct, Union, Window, …) just recurse on their children; the
   interesting work happens on the shape your pass targets.
2. **Don't drift `ColRefExpr` indices without remapping.** Any rewrite
   that prunes columns, reorders output, or inserts a new producer must
   update every ancestor's `ColRefExpr` indices accordingly. Use the
   `(plan, remap)` pattern that `ColumnProjectionPushdown` uses — the
   caller composes the child's remap with its own. For join-level
   helpers (`sideOf`, `shiftToRight`), pull from `JoinSideAnalysis.scala`
   so you're not duplicating the recursive Expr traversal. To join
   conjuncts back into one predicate use `JoinSideAnalysis.conjunction`, a
   balanced tree: a left fold would rebuild a long AND chain the parser
   regrouped, a level a conjunct, past the depth every walk is safe at (see
   `SqlParser.MaxNesting` in [gotchas.md](gotchas.md)).
3. **Wire into `LogicalOptimizer`** with a method that runs the pass and
   hands its output to `PlanValidator.afterPass(name, before, after)`, and
   a call in `optimize`. The validator checks every `ColRefExpr`'s
   `(index, dataType)` against the relevant child schema, conditions,
   operand types and union arms, and that the pass kept the plan's output,
   so an index/remap bug fails at plan time naming your pass. Order
   matters; place your pass where its preconditions hold and document
   *why* it must run before/after existing passes in the optimize body.
   Don't introduce a generic rule engine — explicit calls keep the
   ordering inspectable.
4. **Test the new pass directly.** Add `src/test/scala/com/transformer/sql/plan/<MyPass>Test.scala`
   with a `scala_junit_test` entry — pattern-match on the rewritten plan
   shape so the test fails loudly when an index-remap regresses, and
   include at least one round-trip through `SqlEngineTest` to confirm
   end-to-end query correctness is unchanged.
5. Update [`docs/architecture.md`'s "Logical plan optimization"](architecture.md#9-logical-plan-optimization)
   to describe the new pass and where it sits in the order.
6. **Run it otherwise than together.** Give it a mode of `slt/Modes.Passes`
   alone and one with it left out, as `JoinOrder` and the three passes have
   (`slt_passes_test`, plans/testing/29, W7): a pass that only ever runs
   after another meets only the plans that one leaves it, and a script that
   reaches what it rewrites on its own (`join/order.test` for `JoinOrder`'s
   filter above a run it reorders).

## Add a setting

A knob the engine reads from outside the program, for the whole JVM, is an
entry of `src/main/scala/com/transformer/core/Settings.scala`:

1. Add a `Setting[T]` beside the others: its property, `transformer.<name>`
   (the environment twin, `TRANSFORMER_<NAME>`, follows from it), its default
   as README writes it, and how its value parses, giving the default for none;
   add it to `Settings.All`.
2. Read it where it is used, once: `val x: T = Settings.YourSetting.get` in an
   object, read when the object first loads. Never `System.getProperty` or
   `System.getenv`: rule R8 of `bytecode:bytecode_rules_test` fails any other
   engine class that reads a property or the environment, or names a setting.
3. Add its row to README's "Settings" table, in `All`'s order;
   `core:settings_test` fails until the property, the twin and the default
   match.
4. A test that varies it runs in a JVM of its own: a target's `jvm_flags`, or
   a `.bazelrc` config for the whole suite ([testing.md](testing.md#whole-suite-configurations)).

A setting only the test configurations set (a seed of `--config=metamorphic`)
goes in `Settings.Internal` instead of `All`: README's table leaves it out,
which `core:settings_test` holds, and docs/testing.md's list of internal
settings has its row.

## Add a tunable size

A size the engine's code holds (a buffer's bytes, a chunk's rows, a page's
bytes, a count of buckets) is a value its code is given (plans/testing/21,
architecture §3k):

1. Name its default once, in its owner's companion, and read it there through
   `Metamorphic.int(name, default, min, max)` (or `long`): its default, or
   under `--config=metamorphic` a draw from its legal range, `min` the smallest
   value the code takes, 1 for every size so far.
2. Give it to the code as a parameter whose default is that value: a
   constructor's, private to the module when only its tests give it another
   (`CsvByteParser`'s `bufferBytes`); an `ExecutionOptions` field when a query
   carries it to an operator a property runs through SQL (`chunkRows`,
   `spillBuckets`). Refuse a value below `min` as it is given, with a test
   that reads the message. Read it into a local before an inner loop, as the
   loops do for a capacity.
3. Draw it small in the property that covers the code past it, from a stream
   of the generator's own drawn after everything else, so every seed's case
   is the one it drew before; add a coverage guard counting the cases at each
   value and the far side reached (a refill, a second chunk, a fallback), and
   prove it: a sabotage past the size fails the property and passes it at the
   old sizes. Add its rows to architecture §3k and testing.md's "Sizes drawn
   small".
4. Run the whole suite under `--config=metamorphic` at a few seeds: a test
   that holds only at the default says so with `assumeTrue` and the reason.

## Add a bytecode rule

A convention a compiled class can show (a call no module makes, a call one
place alone makes, a raw float comparison) is a rule in
`src/test/scala/com/transformer/bytecode/BytecodeRules.scala`, which
`bytecode:bytecode_rules_test` holds over every module a job runs and the
desktop's:

1. Measure first: write the rule with no allowlist and run the target. Its
   failure lists every site the rule bans, each with its source line.
2. Write the `Rule`: an id and a title; its scope (`Engine`, `JobModules`,
   `Desktop` or `AllModules`); its bans, `member(owner, name, descriptor)` for
   a call or a field access (any descriptor when none is given), each with
   `instead` when one call replaces it; `anyMember(owner)`, `anyOwner(name)`;
   `stringConstant(regex, what)`; `RawFloatComparison`, a raw float or double
   comparison between two values; or a `Ban` of your own over the reader's
   `Use`s; and the advice its failure prints, which points at the convention
   in conventions.md.
3. Give each site that a decision allows an `Allow(cls, method, reason)` in
   `allowed`: the binary class name (`com.transformer.core.Ops$` for an
   object), the method as written (it covers its lambdas, local defs, default
   arguments and specialized copies; `*` a whole class) and the decision. A
   site no decision covers is a finding: fix it if it is a defect, or put it
   in `held` with why, for the user to decide. An allowlist past about ten
   entries says the convention is not one rule; leave such a rule out.
4. Add the rule to `BytecodeRules.All`, and sabotage it once: a violating call
   in some module fails the test, naming the rule and its advice.
5. Say in the convention's bullet in conventions.md that the rule holds it,
   and add it to `bytecode_rules_test`'s row in testing.md.

Rule R14, that every method of `src/main` has a caller there, bans no use and
is held another way (`BytecodeRules.uncalled` over `Callers`). A method a
change leaves uncalled goes, its tests with it; a reference a test compares
the engine with moves into the test tree. One the library's users call
(README's "Embedding in Scala"), or a hook a test drives, arms or reads, is an
entry in `R14Callers.allowed` naming the README section or the test: that list
grows with the library's surface and its hooks, so the ten-entry limit above
is not its.

A new module joins the scan as a `Module` in `BytecodeRules.scala` and a
`runtime_deps` entry of the target; `everyTransformerClassAModuleNamesIsInAModuleTheRulesRead`
fails until it does. A kind of use the reader does not yet find (an opcode
other than the float comparisons) is a case in `ClassFile.uses`, with a
method in `ClassFileFixture` that `bytecode:classfile_test` finds it in.

## Add a mutation operator

An operator of the mutation tool (docs/testing.md, "Mutation testing") is a
kind of small defect `tools/mutation/Mutator.scala` plants:

1. Add its name to `Mutator.Operators`; its place there is its turn when a
   sample deals out a file's quota.
2. Find its sites from the lexer's tokens, never the source's characters, so
   nothing inside a string, a character literal or a comment can change: a
   one-token change is a case in `Sites.at`, and a construct of several
   tokens a method of its own, as `checked`, `statement`, `refusal`, `index`,
   `argument` and `copy` are.
   `skipped(i)` marks the tokens no operator touches (types, annotation
   arguments, imports). A mutant that does not compile costs a build and
   tells nothing, so leave out the sites where it would not, as `statement`
   leaves out a block's value.
3. Add a fixture, `tools/mutation/testdata/<operator>.scala.txt`, holding its
   sites and the look-alikes it must not take; add it to `MutatorTest`'s
   `fixtures` and a test listing the sites it finds.
   `eachMutantDiffersFromItsSourceInItsSiteAlone` then holds every mutant to
   its site (a site over several tokens, or a replacement of several, names
   its operator in that test's set), and `eachOperatorHasAFixture` fails until
   the fixture is listed.
4. Add its row to docs/testing.md's operator table.

## Run mutation testing on a new module

A campaign takes any Scala source under a Bazel package; what it needs is
in the BUILD files:

- The library that compiles the source lists it in `srcs`, and its tests
  depend on that library. The stages come from `bazel query` over those
  dependencies, so a test that reaches the module only through a deploy jar or
  a data file never runs against its mutants.
- Stage 1 is the source's own package and its twin under `src/test`; a
  module whose unit tests live elsewhere runs them at stage 3, after the
  slower suites.
- Code whose defects show only under a whole-suite configuration gets
  `--sharded <regex of its paths>`, which adds a stage under
  `--config=sharded`.
- Run its files with `mutate sites` first: a file with no sites of an
  operator gets none in a sample, and a file of many sites of one operator is
  a reason to raise `--per-file` for it alone.

Then sample, run and triage as docs/testing.md says, and add the file to the
next campaign's list there.

## Add a check to the runner

`//tools/checks` (docs/testing.md, "The opt-in checks") runs what `bazel test
//...` leaves out and records each run in its ledger; a new kind of opt-in
check joins it, so it runs at night and `status` shows where it last passed:

- **A whole-suite configuration** is a `test:<name>` line in `.bazelrc`,
  which the runner reads: it is a check as soon as it is there. Add its row to
  testing.md's table of configurations and its name to
  `ChecksTest.theConfigurationsAreTheBazelrcs`, which holds the runner's list
  to the file.
- **A fuzz campaign** is a `*_fuzz_campaign` target in
  `src/test/scala/com/transformer/fuzz/BUILD.bazel` and an entry of
  `Catalog.Campaigns` (`tools/checks/Checks.scala`): its name, its class, the
  property methods it runs (`fuzz.*`, its properties; one that costs far more
  a seed than the rest can be an entry of its own over the same target) and
  its nightly count, set so the campaign takes about ten minutes alone (`run
  campaign:<name> --seeds <n>` and the ledger's seconds), and its row in
  testing.md's table of campaigns. `ChecksTest.everyCampaignTargetIsACheckAndRunsItsOwnClassesProperties`
  fails until the target and the entry agree.
- **Anything else** (another example, a perf guard, `shell`'s script on a
  pseudo-terminal) is a case of `Check`, a method of `Runner` that runs it and
  returns the `Entry` it appends, and its name in `Main`'s list of every
  check. A run reads Bazel's outcome from the
  build event protocol (`Outcome.of`), never the console, and names a target
  that is not green by its label and status.

## Add a field to a run record

`_run.json` (`TaskRunRecord`) and `job.json` (`JobRunRecord`) are read by the
GUI, the data viewer, `transformer query` and the next run, from records any
earlier writer wrote. A new field:

1. Write it in the record's `serialize`, and read it in `load` as optional,
   so a record from before it reads (with the field absent, not a made-up
   value): every field since the first was added under `schemaVersion` 1.
   A change a reader of today could not read is a new `SchemaVersion`, which
   today's readers then refuse as unreadable, saying the version.
2. The golden in `src/test/data/records/golden/` now differs:
   `job:record_formats_test` saves today's records among its outputs. Before
   copying them over the golden, add the golden's tree as the writer before
   the change wrote it as a new generation under `src/test/data/records/`
   (`tools/records/gen_fixtures.sh` builds it from the commit before the
   change), with its line in that directory's MANIFEST and its row in
   `RecordFormatsTest.Generations` saying which fields it has.
3. README's two record examples are read by the same test; add the field to
   them where it shows, and to the field descriptions beside them.

## Add cloud support (v1.1 work)

The interfaces are already in place:

- `core/PathScheme` is the one rule for a path's scheme: `isRemote` is any
  scheme but `file://`, in any case, and `InputFilePath.isCloud` /
  `OutputFilePath.isCloud` ask it. Bytecode rule R11 keeps every other class
  from naming a scheme.
- `InputResolver.resolve` raises `UnsupportedOperationException` for cloud
  paths today. Replace this with a download-into-cache step that writes to
  `./.transformer-cache/<sha1(path)>/` and then delegates to the local
  resolver.
- Same for `DataJob.writeOutput` on the output side: upload the locally-
  written file after successful close.
- Add `read/cloud/` with GCS + S3 helpers, and list it in `job/BUILD.bazel`'s
  deps so the resolver can call into it directly (same pattern as parquet).

Don't pull in `google-cloud-storage` or `aws-sdk-v2` in modules that don't
need them. Cloud is opt-in.

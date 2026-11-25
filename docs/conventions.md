# Conventions

Repo-wide rules that aren't enforced by the compiler but bite if you miss
them. Paired with [gotchas.md](gotchas.md) for the language-/library-/JVM-
specific traps.

- **Scala 2.13.16.** rules_scala pins this. Match the version in the reference
  project `~/grid-game`.
- **JDK 21** via `.bazelrc` for the build toolchain. The deploy jar runs on
  JDK 21 or newer — tested through JDK 25. Don't downgrade hadoop-common
  below 3.4.3 without restoring a JDK-23 runtime ceiling (see
  [gotchas.md](gotchas.md)).
- **`sealed trait` lives in the same file as its case classes/objects.** Scala
  enforces this; if you split, you'll get the "illegal inheritance from sealed
  trait" error. The original `PhysicalPlan` was `sealed`; it's now an open
  trait because the operator implementations are in separate files
  (`PhysicalPlan.scala`, `AggregateExec.scala`, etc.).
- **`ColumnarBatch` is `final`** — don't subclass it.
- **No emojis** in code or docs unless explicitly requested.
- **Source files are plain text.** Spell a control character in code (`0.toChar`,
  or an escape inside a string literal), never as the raw character: the
  JSON parser (`job/Json.scala` then) once held a raw NUL in a char literal,
  which made git, `file` and editing tools treat the whole file as binary.
  Build test text past ASCII
  from code points (`new String(Character.toChars(0x1F600))`,
  `TextPool.text(0xdf)`) for the same reason, and never as a backslash-u
  escape: the editing tools decode one into the raw character as they write
  the file. Scan a diff for what slipped through with
  `git diff -U0 | grep '^+' | perl -ne 'print if /[^\x00-\x7F]/'` (macOS
  `grep` has no `-P`).
- **A rule a compiled class can show is held in bytecode.**
  `bytecode:bytecode_rules_test` reads every compiled class of the modules a
  job runs and of the desktop GUI and the data viewer through one hand-written
  class-file reader (`bytecode/ClassFile.scala`: the constant pool, and each
  method's code decoded an instruction at a time, no bytecode library), and
  holds each rule of `bytecode/BytecodeRules.scala` over them: what it bans, in
  which modules, and the advice its failure prints with each site's source
  line. A rule's exceptions are its allowlist, each a class, a method and the
  reason: an entry covers the lambdas written in its method
  (`$anonfun$<method>$1`), its local defs, default arguments and specialized
  copies, and `*` covers a whole class. Add one only for an exception a
  decision made, and name the decision; an entry whose method no longer does
  what its rule bans fails the test, so an exception cannot outlive its reason.
  A site no decision covers goes in the rule's `held` list, with why, until the
  user decides. Each bullet here that a rule holds says which one;
  [extending.md](extending.md#add-a-bytecode-rule) says how to add a rule.
- **Every method of `src/main` has a caller in `src/main`.** A method
  nothing in the product calls is code no run reaches: delete it. A
  reference a test compares the engine with lives in the test tree, beside
  the test (plans/testing/33, decision 3 (a): the exchange's row-wise shards,
  `RowWiseShards`, are `exchange_exec_test`'s; a key made a row at a time is
  the scratch path a test calls). Rule R14 of `bytecode_rules_test` holds it;
  its allowlist names, with why, the library's surface README documents and
  the hooks a test drives, arms or reads, and nothing else.
- **Case folding and formatting name `Locale.ROOT`.** `toLowerCase` and
  `toUpperCase` with no argument, `String.format`, an `f"..."` interpolator and
  `DateTimeFormatter.ofPattern(pattern)` read the JVM's default locale, under
  which a Turkish machine folds `I` to a dotless i (so `min`, a view called
  `Items` and `CAST(x AS int)` stop matching) and some locales print digits that
  are not ASCII (a part file named in Thai numerals). Every such call in a module
  a job runs names `Locale.ROOT`: `name.toLowerCase(Locale.ROOT)`,
  `"part-%05d.csv".formatLocal(Locale.ROOT, i)`.
  `job:locale_independence_test` runs under tr-TR, and rule R1 of
  `bytecode:bytecode_rules_test` fails on any compiled call of the
  default-locale forms in a module a job runs. The desktop GUI and the data
  viewer fold names, keywords and keys the same way, and R1 (desktop) holds
  their jars to no `toLowerCase()` or `toUpperCase()`; their display text may
  format a number in the user's locale, but text something parses, such as
  CSS, names `Locale.ROOT` too.
- **No `*/` inside Scaladoc** — the Scala lexer closes the comment at the first
  `*/`. Glob examples like `data/*.csv` inside a `/** */` block are a footgun;
  use `'*'.csv` or move the example to plain prose. We hit this twice.
- **Don't pre-declare `private val`s used by class-body initializers below
  them.** Scala initializes vals in source order. Put lookup tables above the
  code that reads them (`CsvWriter` writes its header in its class body, so
  its encoders are declared above that block).
- **A file format's text for each type lives in one place, for both
  directions.** `read/csv/CsvValues` holds what the CSV writer prints for a
  value of each type, what the reader parses (strictly, and the same for a
  declared column as for an inferred one), and what inference recognizes, so a
  value the writer prints is one the reader reads back; the writer depends on
  `read/csv` for it. A type a format gains gets its print, its parse and its
  inference there together, and `fuzz/csv_fuzz_test` checks they compose.
- **Prefer dependencies on direct uses.** rules_scala compiles a target
  against its direct dependencies alone (the toolchain's `dependency_mode`,
  `"direct"`, under which its strict-deps check is off): if you call into a
  type that lives in `core`, you must list `//src/main/scala/com/transformer/core`
  even when an indirect dep already brings it in. The error message is "Symbol
  'term com.transformer.core' is missing from the classpath." The other way
  round, a dependency none of the target's sources uses fails its build (the
  toolchain's unused-dependency checker, `"error"`): "Target ... is specified
  as a dependency to ... but isn't used, please remove it from the deps". A
  jar something loads only as it runs (Hadoop's mapreduce classes, slf4j's
  binding, a launcher's JavaFX natives) goes in `runtime_deps`, with a
  comment saying what needs it.
- **The compiler's warnings are errors.** The Scala toolchain in the root
  `BUILD.bazel`, which every target compiles with, fails the build on a
  deprecation; an unused import, private member, local, pattern variable or
  implicit parameter, and an `@nowarn` that silences nothing; a match that
  may not be exhaustive, over a sealed type or, with no catch-all, over one
  that is not; a string literal holding `$name` or `${...}` with no
  interpolator; a pattern variable named as a term already in scope; and, in
  main code, a statement whose value nothing reads (`-Wnonunit-statement`):
  drop one on purpose with `val _ = ...`, or in a class body with `: Unit`, as
  `val _` there makes a field. `-Werror` makes any other warning scalac gives
  (an unchecked type pattern, a feature) an error too, so a build never
  prints one: Bazel prints a warning only when its target compiles, which a
  cached target never does again. To keep one deliberate warning, annotate
  the site `@nowarn("cat=<category>")` (`scala.annotation.nowarn`) with a
  comment saying why; the error's "Applicable -Wconf / @nowarn filters" line
  names the category. Off: unused explicit parameters (one is often part of a
  call shape, `Ops.apply`'s), and the checks that say nothing about this code
  — `-Wtostring-interpolated` (numbers in messages), `-Wnumeric-widen`,
  `-Wvalue-discard`, `-Wperformance` (a `var` a closure captures),
  `-Xlint:infer-any` (JUnit's `assertEquals(Object, Object)`) and
  `-Xlint:nonlocal-return` (`getOrElse(return)` in GUI handlers). Tests may
  drop a value: a fixture made for what making it writes, a drained iterator.
  `bazel build //... --extra_toolchains=//:scala_toolchain_all_warnings`
  prints every warning, none fatal ([testing.md](testing.md)).
- **The GUI's session state builds without JavaFX.** `JobSession` and
  `DagLayout` are their own target, `//src/main/scala/com/transformer/gui:session`,
  with no JavaFX dependency; `gui` exports it, so a panel sees it as before. Keep
  every `javafx.*` import out of both files: the session tests and the fuzz
  harness depend on `gui:session` precisely so they run without the toolkit, and
  a fuzz target never takes a JavaFX dependency. State a panel needs from a
  toolkit type stays in the panel.
- **The vim engine builds without JavaFX too.** `VimKey`, `VimCommand`,
  `VimText` and `VimEngine` are `//src/main/scala/com/transformer/gui:vim`, with
  no dependency; the SQL editor implements `VimBuffer` over its text area, and
  `VimKeyEvents` turns JavaFX key events into `VimKey`s. Keep JavaFX out of the
  four files, so `gui/vim_engine_test` drives the engine with strings. A case
  there states what Neovim (with its defaults and `shiftwidth=2 expandtab`)
  leaves from the same text and keys: check a new one against `nvim --clean`
  rather than memory of vim, which is how its cursor rules were settled. The
  corpus in `src/test/data/vim` holds Neovim's recorded answers to generated
  keys ([testing.md](testing.md#the-vim-corpus)); where the engine answers
  otherwise on purpose, the rule is a row of the vim ledger in
  [gotchas.md](gotchas.md) and its cases cite it.
- **What a chart draws builds without JavaFX.** `ChartData` (what to draw and
  the series a result's rows make) and `ChartScale` (ticks and labels) are
  `//src/main/scala/com/transformer/gui:chart`, and `gui/chart_test` drives
  them with batches. `ChartPane` and `ChartCanvas` lay out, paint and ask; a
  rule about what a chart draws (how rows combine, the order of bands, what
  folds into Other) goes into `ChartData`, with a test, not into the canvas.
- **GUI colours and spacing live in `gui/transformer.css`, in the theme's
  looked-up colours.** A control takes style classes (AtlantaFX's `Styles` and
  `Tweaks` constants, or the GUI's own classes), never `setStyle` with literal
  colours; the canvas paints with `Theme.Palette`, which holds the same
  colours. A chart's series take `ChartCanvas.SeriesColors`: eight hues in a
  fixed order, checked as a set for colour-blind separation and for 3:1
  against the background, and apart from the status colours. A ninth series
  is never a ninth colour; it joins Other, in grey. Every `Scene`, `Dialog`
  and `Alert` the GUI makes goes through `Theme.style`: the theme reaches it
  as the user-agent stylesheet, the GUI's own classes only through that call. The data viewer's classes are in the
  same file, under their own heading.
- **A panel holds no logic a test cannot reach without a scene.** What a
  node shows, how it formats, sorts or names something, and what an action
  does to the session go into a class with no JavaFX import, with a test:
  `RowSample` beside `DataGrid`, `ChartFile` beside `ChartPane`, `RunFlow`
  beside `ControlsPanel`'s Run, `EditorBuffer` and `VimStatus` beside
  `SqlEditor`. The node keeps layout and wiring, which the scene smoke tests
  reach ([testing.md](testing.md)).
- **What both GUIs show alike is one component, in `gui:components`.** The job
  GUI and the data viewer share the theme, the SQL editor (its highlighting
  and vim keys), the SQL console (`QueryConsole`, with its chart,
  `ChartPane`), the grid rows show in (`DataGrid`) and the canvas graphs are
  drawn on (`GraphCanvas`). A piece one
  app needs from the other moves there, public, rather than being copied, and
  it takes what it needs from the app as arguments (a catalog builder, a
  default directory, the window's shortcuts), never an app's session. What
  only one app does stays in `gui` or in `viewer`.
- **The data viewer's model builds without JavaFX.** `RunFolder`, `Lineage`,
  `LineageLayout` and `ViewerSession` are `//src/main/scala/com/transformer/viewer:model`,
  so `viewer/model_test` runs real jobs into a folder and reads them back with
  no toolkit; keep `javafx.*` imports out of those four files, as out of
  `gui:session`. The viewer reads only what runs record, never a job
  directory: what it needs to know about a run goes into `job.json` or
  `_run.json`.
- **The CLI's logic stays out of the entry point.** `cli/Cli.scala` (parsing,
  the headless run, exit codes) has no JavaFX dependency, and `cli_test`
  drives it with captured streams. `TransformerMain` only dispatches: `gui` to
  `GuiApp`, everything else to `Cli`, then calls `System.exit`. A new
  subcommand goes into `Cli.parse` and gets its own test, not a branch in
  `main`.
- **What the program prints is held by a transcript.** A new flag, command,
  output format or message lands with a command in a transcript under
  `src/test/transcripts/` that shows it, written by `--update` and read before
  it is committed (docs/testing.md, "Transcripts"); a change to what the
  program prints changes its transcripts in the same commit.
- **`site/` is user documentation.** Its commands, CLI output samples and
  benchmark numbers make the same claims as README. Update both together, and
  quote output and timings from a real run (with machine and date) rather than
  writing them by hand: a command's output from its transcript
  (`src/test/transcripts/jaffle.txt`), which `docs:readme_blocks_test` holds
  the page's lines to.
- **Never use Calcite, DuckDB, or any other embedded SQL engine.** JSqlParser
  is the only SQL dep, and only as an AST source. The whole point of the
  project is that the planner + executor are hand-built — see the opening
  paragraph of [CLAUDE.md](../CLAUDE.md). If a feature looks impossible
  without one, stop and ask the user.
- **A rewrite that rebuilds an `Expr` with new children uses `copy`.**
  `l.copy(child = ..., pattern = ...)`, never `LikeExpr(newChild, newPattern,
  l.negated)`: rebuilding from listed parts silently resets any field the
  rewrite did not name to its default, which is how an ILIKE would turn back
  into a LIKE inside `ColumnProjectionPushdown`. The pushdown, `JoinSideAnalysis`
  and the fuzz `Shrinker` all rebuild `LikeExpr` this way.
- **Every JSqlParser getter the binder does not read is accounted for, and a
  clause the engine cannot honour is rejected, never half-bound.**
  `LogicalBuilder` reads the AST through getters, so an unread getter is a
  clause that silently vanishes. `sql/plan/UnsupportedClauses.scala` lists each
  one as a rejection (with an example that reaches it) or as inert (with the
  reason), and `sql/plan:unsupported_clauses_test` derives what the binder reads
  from its bytecode and fails on any getter in neither list or in both. When a
  node carries something the runtime does not implement, reject it with a message
  naming the clause rather than binding the part you understand —
  `TrimFunction`'s extended forms and `COUNT(ALL x)` are the cautionary cases.
  See [extending.md](extending.md#honor-a-clause-the-binder-rejects).
- **Text JSqlParser accepts and leaves out of the AST is refused where it
  shows.** The audit sees getters, not text the parser never turns into one: a
  second statement, the first of a repeated clause, a NOT hung on the wrong
  operand. Refuse such a shape in `SqlParser` when only the text shows it, or
  in the binder when the AST carries a shape no faithful parse produces, and
  add it to `SqlTextGen.BeyondTheTable`, which requires the refusal in every
  context. To find text the AST lacks, compare the text with what the
  statement renders back rather than scanning the text for keywords:
  JSqlParser takes `limit`, `offset` and `order` as column names.
- **Prefer a bind-time error to another engine's permissive coercion.** When
  SQL could mean more than one thing, or means something only by an engine's
  implicit conversion (a number or a timestamp compared as text, a date
  promoted to a midnight, an integer read as an epoch, text read as false),
  make it an error that names the CAST or typed literal to write, rather than
  copying whichever engine is most lenient. A literal whose reading is
  unambiguous is read at bind time, so a bad one fails before the query runs.
  `Analyzer.unify` holds the rule for values that meet, `Analyzer.branches`
  the same rule for values that become one result (whose type must hold each
  of them), and `Analyzer.checkCast` and `Casts` the rules for CAST; follow
  them when adding a type, or a construct whose answer is one of its values.
  A construct that reads a truth value takes a BOOLEAN through
  `Analyzer.condition`, never an implicit cast to one, and a function declares
  what each of its arguments must be beside its arity (its `FunctionCatalog`
  entry), so nothing is read as the type a function wanted.
- **A README block is one a test runs, or says why not.** Every fenced block
  of README and every `<pre>` of `site/` has a disposition in
  `docs/ReadmeBlocksTest.Dispositions`, by its file and its first line: a
  `transformer` command a transcript runs, or one `Cli.parse` reads; SQL run
  over the jaffle-shop example or parsed; a config file a loader reads; Scala
  `docs:readme_scala` compiles; an option table held to the usage text; or text,
  with why. A new block gets its disposition in the same commit, and a command
  a user would run over the repository's files a transcript (docs/testing.md,
  "README and the site as tests").
- **README states an answer one way.** In "SQL features" an answer is
  `` `expression` gives `answer` `` on one line, the answer as `transformer
  query --format csv` prints it (`NULL` for NULL), and
  `sql/plan:stated_answers_test` runs it; an answer written in words, or across
  a line break, goes unchecked, and the test refuses a "gives" after a code span
  that is no such pair (decision 2 (a) of plans/testing/32).
- **A rule change regenerates its semantics tables in the same commit.** The
  tables under `src/test/semantics/` ([testing.md](testing.md#semantics-tables))
  list every case of the typing rules and functions; a commit that changes one
  runs `bazel run //src/test/scala/com/transformer/sql/plan:semantics_tables --
  --update` and commits the diff with the change, so the review sees every cell
  the rule reaches and no other. A table's first generation is reviewed cell
  by cell, never accepted wholesale.
- **A function is one entry of `FunctionCatalog`, and the binder matches no
  function's name.** `LogicalBuilder`, `UnsupportedClauses`, `Analyzer` and
  `PlanValidator` look a call up by name and act on what its entry says (its
  kind, parameters, arities, result rule, `DISTINCT`, window and random
  flags), so a function added, renamed or given an alias changes one entry,
  the README's lists (`function_catalog_test`), and nothing else. A second
  list of names, in the binder or a generator, is the bug this rule exists to
  prevent.
- **A failure the user caused is an `IllegalArgumentException` in SQL's words,
  raised at bind time unless a value causes it.** Never an internal exception
  class (`UnsupportedOperationException`, `IllegalStateException`, a
  `ClassCastException` from a type the binder let through), never a JSqlParser
  class name or a node's `toString` in the message (it can throw, and it names
  the parser's classes), never an internal slot name such as `_agg0`. A failure
  that waits for the rows is right only when a value causes it — a string a CAST
  cannot read, a decimal that overflows its type; anything the binder could know
  is refused before the first row, so a job task fails at its start and not
  part-way through. Refuse a construct the binder has no case for with
  `UnsupportedClauses.refusal`, which names it in SQL's words, and let a failure
  on the pool reach the caller as itself: wait for pool work with
  `Scheduler.Submitted.await` or `submitAndAwaitAll`, never `ForkJoinTask.get`,
  whose `ExecutionException` carries a chain of class names for a message.
  `oracle/CleanRejection` (`fuzz/frontend_fuzz_test`) holds every failure to
  this; its known defects are where the engine does not yet
  ([plans/robustness/14](../plans/robustness/14-pathological-nesting.md)).
- **The engine is a library: it does not print, exit or sleep.** What a run
  meets that does not fail it is a warning in its result and its `job.json`
  (`JobResult.warnings`; a warning never fails a run, plans/robustness/08), and
  what fails it is an exception or a task's status: never a line on standard
  output or error, which a program embedding the engine can neither see nor
  silence. A cloud `jobRunOutput`, which v1 does not write, is such a warning.
  The engine never ends the JVM and never sleeps to wait for something. Rule
  R7 of `bytecode:bytecode_rules_test` holds the engine to no `System.out` or
  `err`, `println`, `printStackTrace`, `System.exit`, `Runtime.halt` or
  `Thread.sleep`; the fault hook's armed halt (`Faults.fire`, plans/testing/06)
  is its decided exception, and the leak audit's exit report is held for the
  user. The CLI and the examples print and exit.
- **A reader of a file format refuses in its own words, naming the file.**
  A library's exception never reaches the caller as itself: the reader
  catches what its library throws, says what is wrong with the file in the
  file's terms (its column, row group, encoding, codec), names the file
  first (`Parquet file 'x.parquet' ...`, as `CSV file 'x.csv' line 2 ...`),
  and keeps the library's exception as the cause, never in the message. Its
  own refusals are a class of its own (`ParquetReader.Unreadable`, an
  `IllegalArgumentException`), so a wrapper never wraps them again; a value
  past what the engine holds stays an `ArithmeticException`
  (`ParquetReader.OutOfRange`), a failure on the data.
- **A length a file gives is checked against the bytes present before it is
  used.** A count, length, width or offset read out of a file a reader did
  not write is compared with what can be there (the bytes left in the page,
  the chunk or the file, what a codec can make of them, an input's ceiling)
  before anything is allocated for it or a loop runs over it, and a library
  that would allocate it is handed the bytes only after the check: a 4.8 KB
  parquet file once had the reader allocate 17 GB (plans/testing/23). A check
  that fails throws the reader's own `Malformed` with a name for the guard and
  what the file gives, which the refusal says, and each guard has a file or a
  page that makes it fire (`read/parquet:parquet_malformed_test`).
- **Vendored data says where it came from and how its expectations were
  made.** A directory of another project's files (`src/test/slt/postgres/`,
  `src/test/data/parquet-testing/`) carries the upstream licence, and a
  README or COPYRIGHT naming the repository and the commit, what was taken
  and what was left out, and how each expected answer was made: copied from
  the other project, or the engine's own frozen after another reader agreed
  with it. Nothing in it is edited; what the engine does with each file is
  said beside it (a script's conditions, a fixture's manifest line), never by
  changing the file.
- **A literal is its value and a name is what it names, read from what was
  written, never from a getter that lost part of it.** JSqlParser keeps both as
  text: a string literal with each quote doubled (`StringValue.getValue`; the
  value is `getNotExcapedValue`), an identifier with its quotes, an integer as a
  `long` that throws past BIGINT (`LongValue.getValue`; `getBigIntegerValue`
  holds every one), a number with a point as the DOUBLE it rounds to
  (`DoubleValue.getValue`; the digits are its `toString`). Match every name the
  binder resolves (a column, a table, an alias, a CTE, a job's table reference
  in `TaskDag`) through `SqlParser.unquote`, build a name that must read back
  exactly with `SqlParser.quote`, and read a number beside a DECIMAL as the
  decimal it is written as, through `LogicalBuilder.besideDecimals`, wherever
  values meet. A text the binder compares two expressions by
  (`LogicalBuilder.canonicalSql`) folds only what SQL folds: names, never a
  literal. Where two spellings must be one expression, a GROUP BY key and the
  SELECT item that reads it, compare the bound expressions, which see through
  parentheses, qualifiers and case, rather than the text.
- **Two bound expressions are the same expression when they are `==`, and
  only then.** Every bound node is a case class, equal to another field by
  field, and a literal is equal to another of its type with the same bits,
  every NaN one (`LitExpr.equals`, decision 1 of plans/testing/28), so a NaN
  key is itself and `-0.0` is not `0.0`. That is the one function the binder
  asks wherever it matches a SELECT item, a HAVING or ORDER BY key or a
  window's key to a GROUP BY key, or finds an aggregate or a window spelled
  twice; compare bound expressions with it, never by a value comparison
  (`Ops.eq`, which calls the two zeros equal) or by a printed form.
- **A refusal's text is read by a test.** A message no test reads can say the
  wrong thing, or name an internal, and nothing fails: `g > ALL (1, 2)` said
  `Unknown function 'ALL(int,int)'` and `RANGE -1 PRECEDING` that the offset was
  no number, and the message written for a negative offset could never run.
  `sql/plan:refusal_messages_test` holds every message `sql/plan` and
  `sql/parse` can raise to a test or a script that reads it, or to its line in
  `refusals.tsv` with the reason none can (plans/testing/28, W4).
- **A slot the binder makes is addressed by its position, never by a name.**
  A name the binder invents (`_agg0`, `_win0`, `_order0`) is one a query can
  write too, so a lookup by name finds the user's column first; resolve a
  user's name against the input, as WHERE does, and reach an aggregate, a
  window or a sort key through the index the binder put it at.
- **An operator that reads an expression twice must not be given one that
  reads `RAND()`** (`Expr.readsRandom`): an exchange or a spill bucket that
  reads a key to route a row, and the breaker that reads it again, see two
  different values. Keep such a key on a path that reads it once, and bind a
  construct that reads an operand more than once (a simple CASE, BETWEEN) to
  a node that reads it once when it reads `RAND()`. `RAND()` is the engine's
  one random source, and rule R6 of `bytecode:bytecode_rules_test` holds it so:
  no `Random`, `ThreadLocalRandom`, `SplittableRandom`, `Math.random` or
  `UUID.randomUUID` in a module a job runs but in `Funcs`' `RAND()`, since a
  second source would not be kept off those paths.
- **A query's answer does not read the wall clock.** `CURRENT_DATE` and
  `CURRENT_TIMESTAMP` read the statement's start once, as it binds
  (`LogicalBuilder.build`), a job's templates read its execution time
  (`TemporalVariables`, now unless given), and a run's records stamp when
  things happened (`DataJob`). A clock read anywhere else, inside an operator
  or a function, would make an answer move with the time it runs; rule R5 of
  `bytecode_rules_test` holds the modules a job runs to no
  `System.currentTimeMillis`, `java.time` `now()` or `Clock.system*` but in
  those places, the CLI's default execution time and the GUI session's.
  `System.nanoTime`, for a duration, is not a clock read.
- **Text names its charset, and a time its zone.** A file is read and written
  in a charset the code names (UTF-8 almost everywhere), and a time is placed
  in a zone the code names (UTC: every template variable is), never the JVM's
  default, which is the machine's. Rule R10 of `bytecode_rules_test` holds
  every module, the desktop's too, to no `String.getBytes()`, `new
  String(bytes)`, reader, writer or `PrintStream` made without a charset,
  `Charset.defaultCharset`, `TimeZone.getDefault`, `ZoneId.systemDefault` or
  `Clock.systemDefaultZone`; `--config=zone` holds the zone only where a test
  reaches.
- **A text file is read through `core/TextFile`.** A SQL script, a task's
  SQL, a config file, a run record and standard input are read by
  `TextFile.read`, `readStream` or `decode`, the one rule for their encoding:
  UTF-8, a leading byte-order mark skipped, a byte that is not UTF-8 refused
  naming the file and its offset. `Files.readString` named no file and threw
  in Java's words, and `new String(bytes, UTF_8)` replaced a bad byte with
  U+FFFD unsaid. Rule R12 of `bytecode_rules_test` holds every module to no
  `Files.readString`, `readAllLines`, `lines`, `newBufferedReader` or
  `readAllBytes`, `InputStream.readAllBytes`, `InputStreamReader`,
  `FileReader` or `scala.io.Source` but there, and in the CSV reader, which
  decodes an input in the charset its options name.
- **A file is opened, listed, made, renamed or deleted through
  `core/IoDoor`.** Every such operation of the product goes through the door,
  which counts it: `openRead`, `inputStream` and `readAllBytes` to read;
  `create`, `outputStream` and `openForUpdate` to write; `replace` for a file
  written whole in one rename (a run record, a job's own files);
  `createDirectories`, `list`, `walk`, `rename`, `renameReplacing`,
  `deleteIfExists` and `deleteTree`. The door routes the open, not the bytes:
  it hands back the channel or the stream, and the reads and writes are the
  caller's. parquet-mr's file writer writes through `ParquetWriter.StagedFile`,
  whose stream the door opens. Asking about a file (`exists`, `isDirectory`,
  `size`) is no operation and goes straight to `Files`. Rule R13 of
  `bytecode_rules_test` holds every module to no `Files` call that opens,
  lists, makes, renames or deletes, no `FileChannel.open`, no `java.io` file
  stream, `File.delete` or `mkdirs`, no `FileSystemProvider` operation and no
  Hadoop file system or parquet-mr local or Hadoop file but in the door
  (plans/testing/26, W1).
- **A file failure says its operation, its file and why.** The door throws
  `IoDoor.FileFailure`, `cannot <read|write|list|rename|delete|create the
  directory> <path>: <reason>`, the JDK's exception its cause, whose own
  message is often the path alone. A read or a write on a channel the door
  opened is the caller's call, which says its failure the same way: `try
  channel.read(buf, at) catch { case e: IOException => throw
  IoDoor.failed(IoDoor.Op.Read, path, e) }`, a handler and no call on the
  path that succeeds. An interruption, a channel another thread closed and
  text a charset cannot hold stay as they are (plans/testing/26, W3).
- **A change of a run record's format adds a fixture generation.** Every
  writer the project has had left records a reader of today may meet, so
  `src/test/data/records/` keeps one output tree per generation of the
  format, each as its own writer wrote it (taken from git history's writer,
  never what today's writer makes of old fields), and `record_formats_test`
  reads each; today's writer is held to a golden. A change to `serialize`
  shows as a diff of the golden: the tree before it becomes a generation
  (docs/extending.md, "Add a field to a run record").
- **A path's scheme is asked of `PathScheme`.** Whether a path is remote,
  and a `file://` path's local one, are `PathScheme.isRemote` and
  `PathScheme.local`; no other class tests a prefix (`startsWith("gs://")`).
  Six copies of that test once counted only `gs://` and a lowercase `s3://`,
  so `s3a://` was written as a relative path. Rule R11 of
  `bytecode_rules_test` holds every module to no `://` constant outside it.
- **A column's type is shown as `DataType.sqlName` spells it** (`BIGINT`,
  `DECIMAL(10,2)`), in every grid, listing and table header: the job GUI's, the
  data viewer's and `transformer query`'s. `DataType.name` (`long`) is the
  spelling a run record stores, not one to show.
- **Text is counted in characters, Unicode code points**, as SQL counts it
  (`Funcs.length`, `Funcs.substring`), never in Java's UTF-16 chars, and a
  pattern is read a code point at a time: half a surrogate pair is no text,
  and a spill or a file writes it as `?`.
- **Selectivity / cardinality constants live as named `private[plan] val`s**
  in `LogicalPlanCardinality.scala` (`SelectivityEq`, `SelectivityRange`,
  `SelectivityIsNull`, …). New shapes added to `filterSelectivity` should
  follow the same pattern — name the constant, document the source ("from
  Spark's defaults" / "from profiling jaffle_shop"), and pin tests to the
  named constant rather than the literal value so the test stays meaningful
  when the constant moves. The same convention applies to the planner's
  `JoinSwapRatio` / `NestedLoopMaxRows` thresholds.
- **Logical-plan rewrites are explicit passes called in order, not a rule
  engine.** `LogicalOptimizer.optimize` calls each pass by name (`FilterPushdown`,
  `JoinOrder`, `ColumnProjectionPushdown`) in a fixed order, each through a method of
  `LogicalOptimizer` that hands its output to `PlanValidator.afterPass` —
  adding a new pass is one more method and line. Don't introduce a generic
  optimizer-pass framework. A rewrite that touches `ColRefExpr` indices must
  do its own remap on every affected expression; the validator then checks
  every `ColRefExpr` against its input's schema by index range and
  `dataType`, and that the pass kept the plan's output. Shared helpers around
  join-level expressions (`sideOf`, `shiftToRight`) live in
  `JoinSideAnalysis.scala` so the planner and any new pass can reuse them
  without duplicating the recursive Expr traversal.
- **A bound plan prints as SQL that binds back to it.** `PlanSql` is
  binding's inverse, and the round trip (`plan_sql_test`,
  `plan_roundtrip_fuzz_test`, the slt `reprinted` mode) holds every plan the
  binder makes to it. A change to what the binder makes for some SQL, or a new
  node, keeps the two in step in the same commit: the printer writes the new
  shape as the SQL that binds to it, and the binder binds a construct by what
  it means rather than how it is spelled (each aggregate and window function is
  computed once, whatever spelling reads it), since the printer writes one
  spelling of each.
- **A walk over the parsed tree or the bound plan stays within
  `SqlParser.MaxNesting`'s margin, and a rewrite rebuilds a long list
  balanced.** Every walk recurses about a level at a time, and the limit (256
  levels) is half the depth the shallowest walk overflowed at on a 1 MB
  thread stack, before the JIT. A walk that recurses several frames a level,
  or a big frame, eats that margin: measure it at `-Xss1m`. A pass that
  splits a predicate into its conjuncts and joins what it keeps uses
  `JoinSideAnalysis.conjunction`, a balanced tree, never a left fold, which
  turns a regrouped 5000-term WHERE back into a 5000-level chain; the same
  for any list a rewrite turns into nested binary nodes (`balancedUnion`
  does it for a UNION's arms). See [gotchas.md](gotchas.md).
- **Every key hash goes through `KeyHash`.** A new hash site (a map keyed by
  row values, a shard or a spill bucket chosen by a hash) wraps its hash in
  `KeyHash(h)`, so `--config=hashzero` makes it 0 with every other one, and the
  whole suite under that config shows whether the site tells keys of one hash
  apart. A test that asserts hashes spread keys says so with
  `assumeFalse(KeyHash.zero)`.
- **A breaker that holds rows to sort them holds them typed and sorts
  `Int`s.** `SortExec` and `TopNExec` copy rows into typed chunks
  (`ColumnVector.copyRange`), name each row by an `Int`, sort those with
  `IndexSort` through an `IntComparator` over the keys' `KeyOrder`s, and
  gather rows out by them (`gatherChunks`): never an `Array[Any]` a row, an
  `Array[Integer]` sorted by a boxed comparator, or a key evaluated at each
  comparison. A key that is not a column is evaluated once a batch
  (`SortLayout`). `WindowExec` still sorts boxed rows, a follow-up
  (plans/perf/15, Q4).
- **Pipeline-breaking operators that key into a HashMap go through
  `core/HashKeys.scala`'s `KeyCodec`, not raw `Seq[Any]`.** That's the
  shared abstraction `HashAggregateExec`, `HashJoinExec`, `DistinctExec`,
  and `WindowExec` use to skip per-row Seq allocation + boxed-element walk
  hashing. New per-row hashing in the engine should land on the same path —
  `KeyCodec.forColumns` picks the packed-bytes or object-array
  representation from key types; the ColRefExpr fast path
  (`encodeIntoScratch`, then `ownFromScratch` for a new key) is the
  boxing-free fast path. See
  [architecture.md §2a](architecture.md#2a-keycodec--packed-keys-for-pipeline-breakers).
- **Hot `Expr` subtypes override `evalVec`; everything else inherits the
  default boxed loop.** The rule of thumb: anything that shows up in a
  pipeline operator's per-row inner loop (Filter predicate, Project
  expression, GROUP BY / JOIN / WINDOW key) is hot enough to override.
  Every new override extends `ExprBatchTest` first with NULL-handling
  parity, divide-by-zero parity, and per-type result-shape parity — never
  the other way around. On floating-point operands, `NaN` / `-0.0` parity
  too: equality and ordering both go through `Ops.floatCompare`, in both
  paths, so a vectorized helper may not reach for the raw `<` or `==` just
  because the operands are `double` (rule R2, below). Two integers
  compare as longs and a decimal exactly, in both paths, so neither may be
  read as a double (`asDoubles`). The
  property-based `ExprParityFuzzTest` is the generative net over that gate;
  keep `ExprGen` in sync when you add an `Expr` node (see
  [extending.md](extending.md#add-a-property--generator)).
  See
  [architecture.md §5a](architecture.md#5a-vectorized-expression-evaluation-evalvec).
  The same pattern applies to `AggState.updateBatchAt` and `updateRows`
  (a GROUP BY's batch, one aggregate at a time): primitive states override;
  everything else loops the default per-row `updateAt`. See
  [architecture.md §5c](architecture.md#5c-vectorized-aggregate-state-updates-no-group-by-fast-path).
- **A reader reads no NULL slot and nothing past a batch's rows.** A NULL
  row's value slot holds anything, and a vector's arrays and NULL bits past
  its batch's rows hold anything (architecture §2; decisions 2 (a) and 3 (a)
  of plans/testing/27): read a value only at a row that is not NULL, or where
  what the slot holds cannot change the answer (a comparison computed over
  every row and made false at its NULL rows afterwards), and stop every loop
  over an array and every reading of a bitset at the row count. A bitset's
  `cardinality`, `length` and `isEmpty` count bits past the rows: a loop may
  skip its per-row test when the bits are empty, but a count is taken of the
  rows' bits alone (`HashPartitioner.shardsOf` counted stale bits as NULL
  keys). `--config=scramble` and the scrambled layout of the differentials
  and of `slt_test` hold every operator to it, with values at their types'
  edges in those slots.
- **A fast path has a form that feeds its general twin.** A kernel that
  answers a constant, or a column of no NULL, or a run of one `String`,
  without the general path's work is right only where it answers as the
  general path would, and a test sees a difference only if it feeds both:
  each is a family of `sql/plan/Kernels`, counted a batch, and the slt
  `literals-as-columns` mode and `fuzz/vector_forms_fuzz_test` run every
  query again with its literals as columns, which no kernel takes for a
  constant (plans/testing/27, W2; docs/extending.md, "Add an expression
  kernel").
- **An answer is held to a reference the engine is not.** An oracle that
  compares the engine with itself (one mode with another, the row path with
  the vector path, a query with its rewrite) is blind to whatever both sides
  share. A new operator, window function or aggregate names the reference
  its answers are held to, written in the test from the definition:
  its rows in `src/test/semantics/operators.txt` with a reference in
  `OperatorTable` where one is cheap, its line in `fuzz/oracle/WindowReference`,
  its pair in `fuzz/oracle/AggDecomposition`, its counters' rule in
  `fuzz/oracle/Counters`; and a filter or a join keeps the pivot rows of
  `fuzz/oracle/Pivot`. Where the reference and the engine disagree, the
  reference is checked against the Postgres ports and the agreed corpus
  before the engine is called wrong (plans/testing/29).
- **Anything that ORDERS values compares through the one total order,
  wherever it lives.** Boxed: `Ops.cmp`. Primitive `double` slot:
  `Ops.floatCompare`, the same order without the boxing (`MinMaxState` keeps
  `java.lang.Double.compare`, finer only in ordering `-0.0` below the `0.0` it
  equals, so that of two equal zeros its answer does not move with row order). The
  rule is not confined to `evalVec` — a sort key's order (`SortKey`, which is
  also where NULL placement lives — never re-implement a null-aware comparison
  at a new sort site), `Funcs.pickByOrdering` and `MinMaxState`'s accumulator
  are all ordering sites. `SortKey` gives the one rule in two forms:
  `compare` over two boxed values (`WindowExec`'s partition sort and frames)
  and `order`, a `KeyOrder` over two typed vectors (`SortExec`, `TopNExec`),
  whose every type orders through the primitive `Ops.cmp` calls for it
  (`Ops.floatCompare`, `stringCompare`, `binaryCompare`, `decimalCompare`, or
  `compare` on the int or long a vector stores), so each type's order is
  written once; `fuzz:sort_key_order_test` holds the two forms to one sign on
  every type, and a new type adds its `KeyOrder` case and its pool there.
  and `MinMaxState`'s was the one that reached for the raw `<` because its slot
  was a primitive. Rule R2 of `bytecode:bytecode_rules_test` holds the float
  half in the engine: no `Double.compare`, `Float.compare`, `compareTo` or
  `equals` on a boxed float, and no raw `<`, `<=`, `>`, `>=`, `==` or `!=`
  between two float or double values (one against a constant, `x > 0.0`, is
  allowed), but in `Ops.floatCompare` and the decided exceptions in its
  allowlist: `MinMaxState`'s and `pickByOrdering`'s tie-break, and comparisons
  of no SQL value (an exponent's integrality, two row estimates, JSON
  numbers). Rule R4 holds the string half: no `String.compareTo` or `<` on
  strings in the engine but in `Ops.stringCompare`. Every comparison against `NaN` is false in both directions,
  so a raw `<` silently makes the answer depend on the order values arrive in.
  An accumulator makes that worse than an expression does: it also depends on
  partition fan-out and spill flush order, which no `eval`/`evalVec` parity gate
  can see.

  **A TIE test is an ordering site too**, and it is the one this rule has been
  broken at three times now: `evalVec`'s comparisons, `MinMaxState`'s
  accumulator, and `WindowExec.sameKey`, the `RANK`/`DENSE_RANK` peer test, which
  asked `Ops.eq` whether two rows tied while the sort beside it asked `Ops.cmp`.
  Where a tie decides an answer, compare with the comparison that produced the
  order, `cmp(a, b) == 0`. Since plans/robustness/21 `eq` is the same test (it
  differed on `NaN` and `-0.0` / `0.0`, and the bug hid until the corpus
  carried those values), but the sort's own comparison is the one that cannot
  drift from it. See [gotchas.md](gotchas.md).

  **Anything that HASHES, GROUPS or DE-DUPLICATES values agrees with `Ops.eq`**,
  and that is the fourth time the family has bitten: GROUP BY collapsed byte
  arrays `=` called different and split `1.0` from `1.00`, which `=` called
  equal. The JDK's own equality is not SQL's for three types the engine carries: a
  byte array's `equals` and `hashCode` are its identity, a `BigDecimal`'s
  include its scale, and a `double` cannot hold every `long` past 2^53. So
  compare and hash a byte array by content (`Arrays.equals`, `Arrays.hashCode`,
  `Arrays.compareUnsigned`), a decimal by value (`compareTo`; turn it into a key
  with `KeyCodec.decimalKey`, and route it with `HashPartitioner.decimalHash`),
  and two integers as longs, never through `doubleValue`. Every hash site has to
  answer the same question as `=`, including the ones that only route rows: a
  shard (`HashPartitioner.shardsOf`) or a spill bucket
  (`HashJoinExec.columnHashCode`) that separates two equal keys loses the match
  as surely as a hash map would. A float keys and hashes as
  `KeyCodec.floatKeyBits` / `floatKeyValue`, `-0.0` as `0.0`
  ([architecture.md §2a](architecture.md#2a-keycodec--packed-keys-for-pipeline-breakers));
  its raw bits and `Double.equals` separate two values `=` calls equal. Rule R3
  of `bytecode_rules_test` holds that half: no `doubleToLongBits`,
  `floatToIntBits` or their raw forms in the engine but in
  `KeyCodec.floatKeyBits` / `doubleKeyBits`, `HashPartitioner.decimalHash`
  (a decimal's double, which equal decimals share) and `ColumnEncoder.write`,
  whose parquet dictionary stores values rather than compares them: `-0.0`
  stays `-0.0`.
- **Integer arithmetic goes through `Integers`.** An INT or BIGINT result
  past its type is an error naming the operation (`Integers` in `Ops.scala`),
  on the row path, in `VecOps`' loops, in `ABS` and in every CAST to an
  integer; plain `+`, `*` or `Number.intValue` wraps or saturates silently. An
  aggregate that adds integers keeps the exact sum and checks it once, at the
  end, so whether it fails does not depend on row order or partitions
  (`LongSumState`'s 128-bit sum).
- **A date or a timestamp enters a vector through `DateVector.epochDay` and
  `TimestampVector.epochMicros`.** They give the INT of days or the BIGINT of
  microseconds a value is stored as, and an error naming one past it; plain
  `toEpochDay.toInt` and `getEpochSecond * 1000000L` wrap it round to another
  date. A CAST checks its result the same way (`Casts.storable`), since on the
  row path the value stays a `LocalDate` or an `Instant`, which reach further
  than the column it lands in. Rule R9 of `bytecode_rules_test` holds the way
  in: no `toEpochDay`, `getEpochSecond`, `getNano` or `ChronoUnit.between` in
  the engine but in those two. The way out (`LocalDate.ofEpochDay` for a
  value's text) and a duration (`toEpochMilli`) are not banned.
- **A decimal result is computed exactly and fitted to its declared type,
  once.** An operation or aggregate that produces a `DECIMAL` declares its type
  through `Decimals` (`resultType`, `sumType`, `avgType`, or a rule of the same
  shape), computes in `BigDecimal`, which does not round, and fits the answer
  with `Decimals.fit` (rounded half up to the scale, an `ArithmeticException`
  past the precision) as late as it can: an aggregate accumulates exactly and
  fits in `finish`, so its answer cannot move with row order, merge order or
  spill. Two mistakes this rules out, both made before: computing through
  `doubleValue` while declaring a `DECIMAL` (`SUM` and `ABS` did), and storing a
  value its declared type does not hold, which the parquet writer refuses rather
  than rounds, so the query fails only when it spills.
- **Spill-capable operators thread `ExecutionOptions` through their
  constructor.** `SortExec`, `HashAggregateExec`, and `DistinctExec`
  follow the pattern: an `opts: ExecutionOptions` field, an `spillEnabled`
  guard derived from `opts.spillEnabled` (plus operator-specific
  capability checks like `AggStateSerde.allSpillable`), a lazy
  `spillThresholdBytes` from `Spill.effectiveThresholdBytes`, and an
  output iterator wrapped by `OperatorSpillDir.closeOnDrain` (each
  operator's `wrapWithSpillCleanup` delegates to it). The same
  per-batch input-byte accumulator drives the flush decision; flushed
  state lives in temp parquet files under a per-operator
  `OperatorSpillDir` and is folded back at emit time. New operators
  considering spill MUST add a `*SpillTest` proving bit-equal output
  against the non-spill path at a 1-byte threshold. See
  [architecture.md §2c](architecture.md#2c-spill-to-disk-for-breakers-opt-in)
  and `plans/perf/09-spill-to-disk.md`.
- **Prefer work-helping over managed blocking for nested pool waits.**
  `Scheduler.submitAndAwaitAll` awaits its child tasks with `ForkJoinTask.get()`,
  which from a pool worker work-*helps* — it steals and runs the very sub-tasks it
  awaits, so a deep nested fan-out (breaker over exchange over breaker ...)
  materialises on one worker's stack without starving the pool. Do NOT wrap these
  pool-task waits in `ForkJoinPool.managedBlock` as "insurance": under deep fan-out
  its compensation spawns unbounded spare threads and can wedge the pool —
  plans/bugfixes/02b tried exactly that and was reverted (see gotchas.md). Never
  hold a JVM monitor across a pool-blocking call either (a monitor is invisible to
  work-stealing); the in-tree exemplar of the compliant pattern is
  `SharedOnce.get` (`sql/exec/SharedResult.scala`, which an exchange's shards and
  a broadcast join's build side are kept in) — a CAS claim + published
  `CountDownLatch`, so no monitor is held across the pool-driven computation and
  the loser-wait stays a plain (uncompensated) `await()`. The helping mechanism itself is pinned
  by `//src/test/scala/com/transformer/core:scheduler_test`. Know its limit:
  helping is a tree-shape guarantee only — helpJoin can inline non-descendant
  tasks under a worker's stack, and combined with an exactly-once readiness gate
  that deadlocks K>1 sharded plans (see gotchas.md). See
  [architecture.md §3](architecture.md#3-parallel-execution) and
  [gotchas.md](gotchas.md).
- **No pool task waits for a consumer, and no pool worker waits on a queue or
  a condition.** A reader of a result on the pool hands its batches back as a
  task's result, never by a producer that waits for room: `ParallelDrain`'s
  fills each read a bounded chunk and return, and the consumer submits the next
  as it takes one, so a slow consumer (a terminal, a pipe into `less`) leaves
  nothing running. A `BlockingQueue`'s `put` or `take`, a `SynchronousQueue`, or
  a `Condition`'s `await` on a pool worker is a `ForkJoinPool.managedBlock` in
  JDK 21, which compensates it with a spare thread: 02b's regression again. Nor
  does the drain start threads of its own, outside the one pool and its
  `transformer.scheduler.parallelism`. Every wait is `Submitted.await`, on the
  waiter's own descendants; `core:parallel_drain_test` holds a stalled consumer
  to a bounded read-ahead and no worker held.
- **A worker posts what its scheduler waits for in a `finally`, and turns
  every `Throwable` into its work's failure.** `DataJob.runUnifiedDag` waits
  for one event per input and per task; a worker that catches `NonFatal`
  alone lets an `Error` (a stack overflow, a `LinkageError`, running out of
  memory) end it without one, and the run waits for ever. Whether a failure
  stops the run is a separate decision (`stopsTheJob`: the JVM's own failures
  but a stack overflow), made where the failure is caught.
- **Never let a pool task wait on a lazily-shared breaker result — publish it
  first.** Engine plans pre-materialize every shared result bottom-up via
  `PhysicalPlanner.preMaterialize` before consumers exist (both `SqlEngine`
  execute paths + `CteResolver.materialize` call it right after planning): each
  `ExchangeExec`'s shards and each broadcast `HashJoinExec`'s build side, so no
  worker ever parks on one being ready — the K>1 liveness fix
  (plans/bugfixes/02f). Three obligations follow: (a) a new physical operator
  with children needs a `PhysicalPlanner.childrenOf` branch (a missed branch
  silently exempts its subtree's shared results from the pass), and every new
  operator a branch in the plan walk's `wrapChildren`, which rebuilds it over
  its metered and verified children (under `--config=verify` an operator with
  none fails the walk, and `sql/exec:verify_test` fails until a query there
  builds it); (b) a new once-computed result that multiple pool tasks might
  wait on is a shared result: its operator extends `SharedResult`, keeps the
  result in a `SharedOnce` and computes it in `materializeNow`, which the pass
  calls — or the result is published eagerly before pool tasks can reach it
  (CTE materialization is the in-tree exemplar); (c) never a Scala `lazy val`,
  a `synchronized` block or `ForkJoinPool.managedBlock` for one: the first two
  hold the operator's monitor across the computation's pool fan-out
  (plans/bugfixes/02d), the third wedged the pool (02b). An operator with no
  pass to rely on (a plan built in code) takes its shared result in
  `execute(p)`, on the calling thread, never on the first pull, where its
  consumer's pool tasks would race for it. Draining lazily-nested shared
  results from pool tasks without the pass reproduces the 02e wedge
  (`sql/exec:exchange_deadlock_stress_test` with `STRESS_LAZY=1` demonstrates
  it on demand).

- **Whatever a query opens it releases, however its reader stops** (the close
  protocol, architecture §3h). A new resource (a file a reader or writer
  opens, a directory) registers with `LeakAudit` when it opens and leaves when
  it closes, and its holder is `AutoCloseable`. A new operator's output closes
  its inputs (`Closing.over`), an operator that stops reading an input early
  closes it, a pool task that drains an input does so inside
  `Closing.draining` or a `try ... finally Closing.close(it)`, and a breaker
  that fails releases its spill directory. A consumer of an `ExecutedQuery`
  closes it in a `finally`. A test that runs a physical plan it made runs it
  through `RelEngine.executed` (`fuzz/oracle`), as `SqlEngine` runs a query's:
  the shared results published, then every partition executed, those
  executed before one that fails closed. `--config=leaks` fails a target
  whose JVM leaves anything open. A new handoff between threads (a queue, a
  latch, a submission, a publish) gets a chaos point (`Chaos.at`, architecture
  §3i), so `--config=chaos` perturbs it.

- **A setting is read through `Settings`.** Everything the engine reads from
  outside the program, for the whole JVM, is an entry of `core/Settings.scala`:
  a system property `transformer.<name>` and its environment twin
  `TRANSFORMER_<NAME>`, the property winning, with its default and how its
  value parses (a whole number that does not read is the default, a flag is
  on at `true` or `1`). Its owner reads it once, `Settings.X.get` in an
  object's `val`, and README's "Settings" table has its row
  (`core:settings_test` holds the table to `Settings.All`). Rule R8 of
  `bytecode:bytecode_rules_test` holds the engine to no other
  `System.getProperty`, `System.getenv`, `Boolean.getBoolean`, `sys.props` or
  `sys.env`, and no `transformer.*` or `TRANSFORMER_*` name outside
  `Settings`; [extending.md](extending.md#add-a-setting) has the recipe.
- **A size is a value its code is given, named once.** A buffer's bytes, a
  scan's block, the rows a chunk holds: the code past one (a refill, a second
  chunk, a fallback) runs only on data larger than it, and test data is small.
  So a size is one named default (`CsvByteParser.BufferBytes`), read through
  `Metamorphic`, which draws it under `--config=metamorphic`, and handed to its
  code as a parameter whose default the public constructor takes, private to
  its module when only its tests give it another, never a private literal in
  the loop that reads it; a value below its legal range, 1 for every size so
  far, is refused as it is given, with a test. A property that covers the code
  past it draws it small, with a guard counting the far side reached (a
  refill, a second chunk), by the rule that a generator's reach is asserted.
  Architecture §3k lists them; testing.md, "Sizes drawn small", the draws;
  extending.md, "Add a tunable size", the recipe.
- **A test that depends on a JVM-wide default says so.** The whole suite also
  runs at a batch capacity of 1 and 2 rows, sharded, on one thread and in
  another time zone and locale (`--config=batch1` and the rest,
  [testing.md](testing.md#whole-suite-configurations)). A test that asserts
  something only the default makes true (a batch of 8192 rows, a plan shape the
  default gates choose, two threads at once) starts with `assumeTrue` and the
  reason, or reads its expectation from the setting (`ColumnarBatch.DefaultCapacity`);
  one that merely read the first batch of a scan reads them all.
- **A test JVM's heap is the suite's unless its target says why.** `.bazelrc`
  gives every test JVM `-Xmx768m` and the serial collector through
  `JVM_FLAGS`, which the launcher of a `scala_junit_test` puts on java's
  command line ahead of the target's `jvm_flags`, and runs four at once
  ([testing.md](testing.md#memory-and-disk)). A target that needs a larger
  heap passes its own `-Xmx` in `jvm_flags`, which comes later and wins, with
  a comment giving the resident peak measured and why; one that holds its
  rows in a small heap on purpose (the spill and streaming tests at
  `-Xmx256m`) says so the same way, as does one that needs another collector
  (`spill_stress_test`'s `-XX:-UseSerialGC -XX:+UseG1GC`: two collectors named
  at once fail the JVM, so it turns the suite's off first). A JVM a test
  starts with `java` reads no `JVM_FLAGS`, so its command line names any heap
  it needs.
- **A semantics decision lands with a sqllogictest script.** Write the queries
  it decides, with their expected results checked by hand, in
  `src/test/slt/<area>/`, so every mode is held to them (`slt/slt_test`);
  `--complete` fills a new script's results from the engine, for checking.
- **Every skip cites a rule of the ledger.** A record of another engine's
  answer that the engine does not give is `skipif transformer <id>`, the id of
  its rule in the ledger in gotchas.md ("Answers that differ from other engines
  by design"), never a reason in free text, and one whose rule is no refusal is
  followed by its twin, the engine's own answer. A rule no decision covers gets
  no id: its records stay out of the script as a finding. The commit that
  decides a new rule adds its row and its pin, `onlyif transformer <id>` before
  a record of the engine's answer in a script of this repo's own. A skip that
  no longer diverges fails `slt_test`, so it goes when the engine changes.
- **Vendored tests carry their license and provenance.** A port of another
  project's tests (`src/test/slt/postgres/`, `src/test/slt/spark/`) keeps the
  project's license text and notice in its directory (`COPYRIGHT`; `LICENSE`
  and `NOTICE`), and each script's header names the source file, the commit it
  was taken at, and that every answer is the other engine's. A script a
  converter writes (`spark/`, by `slt:spark_import`) says so in its header and
  is changed by changing the converter and regenerating, never by hand.
- **Every file of a glob is read by its own column names.** A parquet file by
  its footer's, a CSV file by its header's, matched to the first file's names
  regardless of case; a file that names other columns is refused, naming both.
  Reading by position read one column's values into another wherever two
  files ordered them differently.
- **A writer never publishes a part file before its task commits.** A part is
  staged under a hidden name and renamed only once every partition of the
  write has succeeded, and only after a `Running` record marks the directory
  (`job/OutputDirectory.scala`, architecture.md §3a). A new writer of an output
  directory goes through `OutputDirectory`, never straight to
  `writePartitioned`, and a new output format's writer stages and commits as
  `CsvWriter` does (extending.md).
- **A record is replaced before any file it names is deleted.** Every record a
  run writes replaces the one before it in one rename (`TaskRunRecord.write`),
  and the files go after: `TaskRunRecord.clear` leaves the record. So a run
  stopped at any point leaves a record that says what the directory holds, or
  `Running`, which says to trust none of it, and never a part file that no
  record names. A final record that cannot be written fails its task; it is
  the commit. A run that ends without output marks the directory `Running`
  before it deletes anything there, as one that writes does
  (`OutputDirectory.settle`).
- **Every disk change a run makes is a fault point.** A new write or deletion
  in an output directory calls `Faults.at` first, per file, and joins
  `Faults.Points` (extending.md "Add a fault point"), so the fault matrices and
  the DAG fuzzer stop a run there.
- **An engine line no test runs has a disposition.** Each item a coverage run
  reports in the engine (testing.md, "Coverage": a run of a method's lines
  never run, or with a hand-written conditional's side never taken) gets a
  test, in the target of the code it covers; or a deletion; or a line in
  `tools/coverage/unreached.tsv` with the reason no test can reach it (an
  exhaustive match's fallthrough, a guard against a state another rule
  forbids, a line only a halting JVM or a real terminal runs). A share of
  lines gates nothing (plans/testing/33, decision 2 (a)); a round does not
  close while the engine has an item with no disposition, which the
  `coverage` check reports.
- **A helper that makes an exception returns it; its caller throws.** A
  method that throws and returns `Nothing` (`def error(msg): Nothing`) hides
  the line that calls it from coverage: JaCoCo counts a line run when a probe
  after it runs, and none after such a call does, so a refusal its test runs
  reads as never run. Write `def error(msg): IllegalArgumentException` and
  `throw error(...)`, as `IoDoor.failed` and `ParquetFooter.refusal` do; the
  coverage report names any method that never returns.
- **A surviving mutant gets a test or a ledger line.** A mutant a campaign
  runs (testing.md, "Mutation testing") that no test kills gets a test that
  kills it, in the target nearest the code (a unit test, or an slt record for
  SQL semantics), which passes at HEAD and fails with the mutant applied; or,
  when it changes no behaviour, a line in `tools/mutation/equivalent.tsv` with
  the reason. A survivor is never killed by changing `src/main`: one that
  reveals a defect is written up with a repro, for a decision, before any
  test that would fail on it lands. No more than a quarter of a file's
  survivors go to the ledger; a file that seems to need more is a sign the
  reasons are wrong.
- **A round closes on a green `status`.** The checks `bazel test //...`
  leaves out (each whole-suite configuration, every fuzz campaign, the
  examples' deploy jars) run through `tools/checks/checks`, which records each
  run in `tools/checks/ledger.tsv`; nothing else writes the ledger, and its
  rows are committed with the commits they record. A round of work does not
  close until `tools/checks/checks status` shows every check green at the
  round's last commit (since its green run nothing changed but `plans/`, the
  ledger and Markdown no test reads), testing.md "The opt-in checks".
- **A failing seed is kept until a regression test distils it.** A seed a
  campaign finds failing goes into `src/test/scala/com/transformer/fuzz/regressions.seeds`
  (the runner adds it), and `Props.forAll` replays it before its property's
  block in every run, so the default suite fails until the defect is fixed.
  Its line leaves only with the commit that adds the named regression test
  reproducing it, which lands with the fix; a line is a failing case every run
  repeats, so the file stays short.

## Counter discipline

Per-operator counters wired into the instrumentation framework (see
[architecture.md §2d](architecture.md#2d-per-operator-instrumentation-opt-in))
must follow these rules. Deviations get caught by `OperatorCountersTest`
or by the `DisabledOverheadBench` perf gate; either way it's faster to
land it right than fix it later.

- **Counters are `Array[LongAdder]`, never `Map[String, Long]`.** Storage
  is sized at `MetricsNode` construction from the operator's
  `IdxCounterNames` array. Hash-map storage would re-allocate on every
  insert and box the names; the array layout keeps inserts allocation-free
  and the JIT can const-fold the index constants. See
  `core/metrics/MetricsNode.scala`.
- **`Idx<Name>: Int` constants live in the operator's companion object,
  named identically to the JSON key.** Counter constants are
  `final val IdxName: Int = N` so the JIT can const-fold the array
  offset; the parallel `IdxCounterNames: Array[String]` ships the names
  used as keys in `_perf.json`'s counter map. Per-operator unit tests
  in `OperatorCountersTest` assert
  `IdxCounterNames.length == highest Idx<Name> + 1` — adding a new
  counter without bumping the names array trips the test immediately.
- **No allocation on the per-row hot path.** Counter writes are
  `if (metricsNode != null) metricsNode.counters(IdxX).add(d)` — one
  branch, one array load, one `LongAdder.add` (allocation-free in
  steady state). Don't read `getClass.getSimpleName` or build a
  formatted string on the hot loop; do that work in
  `PhysicalPlanner.plan` when the `MetricsNode` is constructed and
  ship the result via the counter-names array.
- **`AggStateSerde`'s on-disk format must never change for
  instrumentation.** Spill files written by a metered run must be
  binary-compatible with an unmetered restore. Timing instrumentation
  goes through the additive `SerdeStats` overload that
  `AggStateSerde.serializeBytes(state, stats)` /
  `deserializeBytes(agg, bytes, stats)` accept — never inside the encoded bytes.
- **Disabled-path cost is the most important invariant.** When
  `opts.metricsEnabled = false`, the operator tree returned by
  `PhysicalPlanner.plan` must be byte-for-byte the un-wrapped tree
  it was before this work; the only added cost is one branch +
  load in `PhysicalPlanner.plan`. The
  `DisabledOverheadBench` microbench under `benchmarks/micro/` gates
  this at < 1%.

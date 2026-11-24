# Testing plans — index and launch prompts

A hand-rolled property-based testing (PBT) harness for the SQL engine, so
we can fuzz orders of magnitude more cases than we can write by hand, built
bottom-up in plans 01-03. Plans 04 and 05 added answers from outside the
engine and plans as SQL. Plans 06-19 are the round the 2026-11-01 survey
proposed ([below](#plans-06-19-the-2026-11-01-survey)), and plans 20-34 the
round the 2026-11-09 survey proposed
([below](#plans-20-34-the-2026-11-09-survey)), not started. Each file is
self-contained: read it, paste the launch prompt at its bottom into a fresh
Claude session, and the agent has what it needs. Plans 20-34 are written to
run on Opus 5.5 at max effort ([Launch prompts](#launch-prompts)).

## Design decisions (locked)

- **Hand-rolled generators + shrinkers.** No ScalaCheck, no Hedgehog, no new
  Maven dependency. Matches the project's build-it-ourselves philosophy
  (own JSON parser, own CSV state machine, own everything) and the
  no-heavy-deps rule. The harness is test-only Scala under
  `src/test/scala/com/transformer/fuzz/`.
- **Metamorphic + mode-differential oracles.** No external reference DB
  (SQLite/DuckDB/H2 are out — they conflict with the CLAUDE.md
  no-embedded-DB rule and bring SQL-dialect-mismatch noise). Correctness is
  decided by relations that must hold *within* the engine:
  - **Mode-differential** — a fixed `(data, query)` must produce the same
    result multiset across spill on/off, metrics on/off, partition/batch
    layout, and (cross-JVM) sharded-vs-collapsing. This is the generated
    generalization of the existing `*SpillTest` bit-equal parity checks.
  - **Metamorphic** — TLP (`WHERE p` ⊎ `WHERE NOT p` ⊎ `WHERE p IS NULL`
    == unfiltered) and optimizer-equivalence (NoREC-style) relations that
    need no oracle at all.

  Expected answers written outside the engine came later, as data rather
  than as an engine on the test classpath: [04](04-sql-logic-tests-and-whole-suite-configurations.md)'s
  sqllogictest scripts, this repo's own and slices of SQLite's corpus,
  whose answers five engines agreed on.

These two strategies target precisely the engine's novel, highest-risk
surfaces: three-valued NULL logic, the optimizer passes (FilterPushdown,
column pruning, CTE materialization, the sharding/broadcast gates), and the
parallel exchange / spill machinery.

## Priority and dependency table

| # | Plan | Effort | Risk | Depends on |
|---|------|--------|------|------------|
| [01](01-expr-parity-fuzzer.md) | Expr parity fuzzer (`eval` vs `evalVec`) | ~1 day | low | — |
| [02](02-data-gen-mode-differential.md) | DataGen + mode-differential over single-table SQL | 3-5 days | medium | 01 (shared harness) |
| [03](03-query-gen-metamorphic.md) | Multi-relation query gen + metamorphic (TLP) + shrinking | 1-2 weeks | medium-high | 01, 02 |
| [04](04-sql-logic-tests-and-whole-suite-configurations.md) | sqllogictest scripts under eleven verification modes, SQLite's corpus, the whole suite at batch capacity 1 / 2, sharded, serial, in another zone (**done** 2026-11-01) | 1 day | low | — |
| [05](05-plans-as-sql.md) | Plans as SQL: plan validation after every pass, a printer the binder reads back, the round trip as an slt mode and a fuzz property, EXPLAIN and golden plans; then plan 04's next round (join order, a streaming pairing, hash zero, CSV column order, spill cost, Postgres ports) (**done** 2026-11-01, the Postgres ports' five findings decided and landed) | several days | low-medium | 04 |
| [06](06-a-failed-run-leaves-no-partial-output.md) | A failed run leaves no partial output, and its rerun needs no cleanup: the defect the survey found, with the commit protocol the user chose, fault points at every write and a crash campaign (**done** 2026-11-01 overnight on `testing-round-3`: 5c2c5bc, 261d510, 0857a0e; one finding held out, a halt as a directory is created leaves it with no record) | 2-3 days | medium | none |
| [07](07-compiler-warnings.md) | The compiler warns, and a warning fails the build (**done** 2026-11-02 overnight on `testing-round-3`: d4cf5a1, 7519079, 0eff1a9, 029c683, 1c885d5, b8ede39, 9991420, b0cb011, ab3dba2; every decision taken as recommended, unconfirmed; one finding held out, VimEngine's `:join` on the last line runs a macro on where Neovim stops it) | 2-3 days | low | none; land early |
| [08](08-skips-cite-decisions.md) | Every skip names its decision, and a stale skip fails (**done** 2026-11-02 overnight on `testing-round-3`: 8f51068, 333fcda, c05ecaf, 140ebbb; every decision taken as recommended, unconfirmed; 19 rules in gotchas.md's ledger, 446 skips cite them, none was stale) | 1-2 days | low | none; before 10-14 |
| [09](09-semantics-tables.md) | The engine's rules as tables: one function catalog, the cast matrix, the coercion tables, a function sweep (**done** 2026-11-02 overnight on `testing-round-3`: 20254f4, 876c6ea, 5012f9d, 909ec92, cd291f5; both decisions taken as recommended, unconfirmed; 61 catalog entries, 9 tables of 9557 lines; 14 findings held for the user, none changed) | 4-6 days | medium (W1) | 08; pairs with 10 |
| [10](10-spark-typing-ports.md) | Spark's decimal and type-coercion tests, with Spark's ANSI answers (**done** 2026-11-02 overnight on `testing-round-3`: 64b7fa9, d1bf116, d5ff49c, b01cee5, fdf580d, 368c631; the three decisions taken as recommended, unconfirmed: `CAST(x AS DECIMAL(p,s))`, an INT or BIGINT beside a FLOAT a DOUBLE, BIGINT's decimal kept at 19 digits; 1,590 of 2,953 statements in 13 scripts, 619 answering as Spark does, 492 errors both raise, 464 skips by 14 rules; 45 held for the user, 3 of them a lowercase `like` no Turkish locale parses) | 3-5 days, +1-2 for CAST to DECIMAL | medium | 08; pairs with 09 |
| [11](11-postgres-ports-round-two.md) | PostgreSQL's integer, text, date and SELECT regression tests (**done** 2026-11-02 overnight on `testing-round-3`: 8f122ce, 6db2cd3, c3643a8, 911a797, 9a1f36d, d6b6769, bbb4fa9, 7ddbcf7, 77c4fc6, 7a41251, cbff308; the five decisions taken as recommended, unconfirmed; a checker holds all fifteen Postgres ports to Postgres's output, 911 records, none differs; ten new ports hold 616 of 1,470 statements, 393 answering as Postgres does, 147 skipped by seven rules, `int-text` and `date-text-iso` new; 94 held for the user: numerology's literals and GROUP BY an output name (51), and 43 both engines refuse for different reasons; an alias `minus`, which does not parse, is written quoted and reported) | 3-5 days | low | 08 |
| [12](12-cockroachdb-and-datafusion-corpora.md) | CockroachDB's and DataFusion's logic tests, and TPC-H with answers (**done** 2026-11-02 overnight on `testing-round-3`: 2f716e6, 7a841a6, 2fa4dd8, 6f1c821, 585200c; the five decisions taken as recommended, unconfirmed; 30 CockroachDB files (1,196 of 3,464 records run with its answers), 27 DataFusion files (2,470 of 6,494), eleven TPC-H queries with RisingWave's answers (ten as they are, Q14 by `decimal-result-type`); 611 skips by the ledger's rules, nine rows new; every other record held by what it needs; 64 findings held for the user, C1-C7 and D1-D7, C1 a silently dropped alias on `t.*`; the whole trees audited, no internal error) | 1-2 weeks | medium (the runner) | 08; 11 first is better |
| [13](13-external-file-fixtures.md) | Parquet and CSV files other programs wrote (**done** 2026-11-02 overnight on `testing-round-3`: 7f53028, e4d87d8, fc32cdd, 48c3447, 9d89d5f, 0767eca, 177b54f, 86e6bc7; the five decisions taken as recommended, unconfirmed, lz4-java as `at.yawk.lz4` 1.12.1; a zero-byte row group read, every parquet refusal in the reader's words naming the file, page CRCs checked, `binaryAsString`, Hadoop's LZ4 read; 133 parquet files (107 of parquet-testing, 26 pyarrow wrote) and 481 CSV inputs (DuckDB's, PapaParse's, csv-spectrum's) each held to a manifest line, 3.0 MB; 16 ledger rules pinned by the manifests; findings P1-P3 and C1 held, P1 a silent wrong answer in parquet-mr) | 3-4 days | low-medium | 08 |
| [14](14-multi-engine-generated-corpus.md) | A generated corpus whose answers Postgres and DuckDB agree on (**done** 2026-11-02 overnight on `testing-round-3`: febca22, 98e672e, a6c67ac; the five decisions taken as recommended, unconfirmed; `src/test/slt/agreed/`, 3,014 queries the fuzz generators drew, kept where PostgreSQL 17.11 and DuckDB 2.0.0 agree and the engine does too under every mode, seven features each held to its quota by `agreed_corpus_test`, 1.05 MB; 52 by design under `decimal-result-type` and `double-precision`, confirmed by Postgres computing the engine's types; one engine defect fixed, a `BETWEEN` over two DECIMAL types whose plan did not bind back; 45 records held, A1 new (a `SUBSTRING` position before the first character) and plans/testing/12's D3 and C3) | 4-6 days | low-medium | 08; gains from 15 |
| [15](15-generator-gates.md) | The fuzz generators draw what they leave out today (**done** 2026-11-02 overnight on `testing-round-3`: 3c8ee89, 394b70e, 96ca67f, 2ba017f, 7606c78, 8065a8d, 50e67c3, 49b1760; both decisions taken as recommended, unconfirmed: layouts agree on a failure on the data but where a WHERE or ON condition can move, and UPPER and LOWER map one character to one; every gate open but G7 (floats at the ends of their range, by its reason) and G16 (plan 06's): text past ASCII, every catalog function, joins of up to six tables in three styles, RANGE offsets, CTEs over CTEs, every type in the frontend catalog, negation and NOT, values at the edges and CASTs that can fail, each with its guard and a detection proof; one finding held, F1, ILIKE's fold parting from LOWER and UPPER over a dotless i and a dotted capital I) | 3-5 days | low-medium | none |
| [16](16-literature-oracles.md) | Oracles from the literature: rewrites, forced plans and known join answers (**done** 2026-11-02 overnight on `testing-round-3`: 33aa329, 5436b38, 7ace602, 65107cc, 1aa55dc, cf8dfbd, c87d7be; the three decisions taken as recommended, unconfirmed, decision 3 after W4's CERT property confirmed the inversion; EET's value-preserving rewrites of any subexpression of a bound plan over every generator and as the slt `rewritten` mode (6,278 script queries), every join order written into the text with the optimizer off and on and every join respelled onto each path and key codec, sharded and not, known answers for multi-way and outer joins from a split wide table, and TypeCheck, window cross_check and CERT, each with its guard and detection proof; three defects fixed: a CAST of a condition printed as SQL that does not parse, metrics running a sharded plan unsharded, and the guard's outer-join inversion; three findings held: T1 a DECIMAL compared with a float failing on NaN, G1 the guard's bound following the optimizer's join order, E1 an optimized restriction estimated larger) | 1-2 weeks | low | 15 (its W4), PlanSql |
| [17](17-whole-suite-runtime-checks.md) | Whole-suite runtime checks: batch invariants, leaks and chaos scheduling (**done** 2026-11-02 overnight on `testing-round-3`: ee326f9 W1, 0ab531f W2, f520f05 W3; the five decisions taken as recommended, unconfirmed; `--config=verify` checks every batch every operator emits against its schema (found a UNION ALL's right side named as itself, which CSV output refused, and ABS(NULL) a DOUBLE vector, both fixed; a STRING holds no half of a surrogate pair, refused where one can come in), `--config=leaks` audits what each test JVM leaves open, with the close protocol releasing what a LIMIT, a failure or a stop leaves (found a CSV writer's staged file left open when its header could not be written, fixed), `--config=chaos` perturbs every thread handoff by a seed (green at five seeds and over both DAG campaigns, nothing found); suite 83/83 under each, jaffle 15/15, polymarket 97 s; TopNExec on main needs a walk branch on merge) | about a week | low-medium | none; W3 after 06 |
| [18](18-one-rule-per-concept-in-bytecode.md) | One rule per concept, held in bytecode (**done** 2026-11-02 overnight on `testing-round-3`: 3721860, 15439bd, 608df77, 3f7831e, a620a3a; the four decisions taken as recommended, unconfirmed; a hand-written class-file reader places each call, field access, string constant and float comparison in its method, and `bytecode_rules_test` holds R1-R10 over every module's classes, each with its allowlist of methods and reasons and a sabotage check: locale, float order and equality, float key bits, string order, the clock, randomness, no printing, exiting or sleeping, settings, one door into a date vector, the default charset and zone; a cloud `jobRunOutput` is a run warning; `core/Settings` reads all thirteen settings and their environment twins, in one README table; three sites held for the user, none a defect: `FunctionCatalog`'s copy of POWER's integrality test (R2), the chaos points' generator (R6), the leak audit's exit report (R7)) | 2-3 days | low | none |
| [19](19-mutation-testing.md) | Mutation testing measures the net (**done** 2026-11-02 overnight on `testing-round-3`: 3f78452, a2455f1, 1757963, 0dd493b, 15ddd6a, 06b60fd, a2744ff; the four decisions taken as recommended, unconfirmed; `//tools/mutation`, a hand-rolled mutator of eight operators and a runner that takes each mutant through Bazel's stages in a worktree outside the repo, with the ledger `equivalent.tsv`; 248 mutants over the sixteen files (every site of `CsvRowParser.scala`, 11 a file elsewhere), 184 killed, 9 timed out, 2 stillborn, 53 survived: 35 now killed by a new test, 8 in the ledger, 9 held open as believed equivalent by the quarter rule, 1 a latent defect held for the user, `TaskRunRecord.discover`'s root for a pattern right under `/`) | 3-4 days | low | last, after 06-18 |
| [20](20-opt-in-checks-run-and-are-recorded.md) | The opt-in checks run, and leave a record: every window query fails at a batch capacity of 1 and `--config=batch1` is red; a runner, a ledger, rotating seeds with a replay file, targets off their time limits, the examples as tests (**done** 2026-11-10 on `testing-round-4`: 2d6c88c, c0b853b, bd16778, 0a4718c, 392d062, db0f95b, 9888829, 4bb3d89, 397f49e, 673fef0, b01ff36 and the ledger; the four decisions taken as recommended while the user was away (2026-11-10), not yet confirmed: the schedule a launchd template in the repo that nothing installs, the default block fixed, the ledger in the repo, a target split and no timeout raised; `tools/checks/checks` and its ledger, the replay file `fuzz/regressions.seeds`, the examples as tests, the jaffle perf guard a target a mode, the two slowest fuzz targets two shards and `slt_test` eight; the first nightly found two defects, fixed and distilled: the printer's `-(9223372036854775808)` and the forced-plan oracle's failure at plan time; W8 not done; CLAUDE.md's step 2 and round rule, and fewer test JVMs at once, left for the user) | 3-4 days | low | none; land first |
| [21](21-metamorphic-constants.md) | Every size is a draw: the CSV buffer, sort and window chunks, parquet pages and dictionaries, spill thresholds, shards and buckets as parameters the properties draw per case, and a whole-suite `metamorphic` config (**done** 2026-11-13 on `testing-round-4`: 52d7683, 965374b, 81a709e, 516f953, 8f59dec, f200ee1, dbf6d7c, 020ee90, 6de6472, 88ee51d, 8c1db29, 13f41bb and the ledger; decisions 1 (a) and 2 (a) taken as recommended while the user was away (2026-11-10), not yet confirmed, and decision 3, which marks no option, taken as the plan's own rule: every size's range starts at 1 and a smaller value is refused with a test, no size left fixed but the plan's own limits; every size a value its code is given (the CSV parser's buffer and block `private[csv]`, `ExecutionOptions.chunkRows` and `spillBuckets`, `ParquetWriter.PageSizes`), drawn per case by the properties that cover the code past it, each draw with a coverage guard and a detection proof run in place; `--config=metamorphic` draws every size from a seed for the whole suite, a check of the runner and of `nightly` at the date's seed; W4's formulas and W5's limits pinned; found and fixed: a CSV parser whose buffer was under three bytes read a byte-order mark as text, and what the first fresh-seed metamorphic run found, two tests comparing at the drawn default, pages of 4 rows too slow for `slt_test` and the parser's own line count reading a byte at a time, and a new test `hashzero` refuted; the nine configurations, `metamorphic` at two fresh seeds and five campaigns green at the last commits; no benchmark moved past its noise; nothing held) | 4-6 days | medium | 20; before 25, 27, 29 |
| [22](22-pushdown-soundness.md) | A pushed predicate answers as the unpushed one: NaN rows dropped by a pushed `>`, a dotted column name losing every row, `NOT` and cast literals never pruning; pushed against unpushed over every fixture, through SQL (**done** 2026-11-11 on `testing-round-4`: 20f5cef, a5a0859, 9552beb, 11f6205, e9bbe1e and the ledger; the three decisions taken as recommended while the user was away (2026-11-10), not yet confirmed: a float column pushes `<`, `<=` and `=` only, nothing pushes on a dotted name (2 (b) not taken), a pruning step that throws fails under verify and is counted otherwise; the two wrong answers fixed, `NOT` taken inward by the engine (parquet-mr's own rewriter negated a LIKE's range unsoundly), cast and negative literals and exactly widened columns pushed; `fuzz:parquet_pushdown_fuzz_test` under four writers' statistics and the engine's files, with parquet-mr's reader over the latter, and the same oracle over every vendored file; decision 1 cost compare.py's queries and polymarket no pruning, nothing slower past its noise; held: no pushdown on a dotted name) | 4-5 days | medium | none; run early |
| [23](23-malformed-parquet.md) | A malformed parquet file ends in a refusal: lengths checked before they are trusted, the page decoder against parquet-mr's a page at a time, byte mutants under time and allocation bounds, other projects' fuzzer finds (**done** 2026-11-13 on `testing-round-4`: f21b4a5, decbd1e, 7b8a488, 57dbe80, d498b60, ed9b96b, 734f8f7 and the ledger; the four decisions taken as recommended while the user was away (2026-11-10), not yet confirmed: a page past the input's `maxPageBytes` (1 GiB by default) refused naming the option, a mutant of a file with no CRC may read as other rows, all of W4 vendored (4.1 MB, within the 5 MB allowed), no JQF and no new dependency; finding 1's mutant, which ran a 1 GB heap out at e417f92, is refused as the view opens, and every place a size was trusted is checked against the bytes that can hold it first (the footer walked before parquet-mr's Thrift, chunks against the file, page headers walked in the bytes the read reads, a page's size against its codec's frame or expansion, a dictionary's and a delta stream's counts, a read out of heap refused naming what it read), each with a file in `parquet_malformed_test` that fails at its base; `page_decoder_test` holds the decoder to parquet-mr's reader over 624 chunks and every index width and run shape, and makes its 20 checks fire; `parquet_mutation_fuzz_test` and its campaign read byte mutants within 15 s and 128 MB and reach every check of findings 2 and 4 a byte reaches (its first block found a page header's 32-bit field read as 64 bits, fixed); `parquet_footer_test` fires every guard of the footer walk; 222 files of arrow-testing's and DuckDB's fuzzers vendored, 18 reading and 204 refused cleanly; P1 measured again: still a silent wrong answer, half the engine's (parquet-mr's `WorkaroundChunk` drops the bytes it reads past a chunk, and the decoder read the missing bits as zeros), now refused; read/parquet no longer needs lz4-java at run time; no benchmark moved past its noise; held: P1, refused where pyarrow reads it) | 5-7 days | medium | 21 better first; pairs with 22, 25 |
| [24](24-text-the-engine-reads.md) | Text the engine reads: a CAST that hangs on a nine-digit exponent, one JSON parser held to JSONTestSuite, one rule for a text file's encoding, one timestamp grammar, number-text corpora, templates (**done** 2026-11-13 on `testing-round-4`: dbdd159, 8edf308, e53e6b2, a2ad067, 6b090fc, d663c63, c052b87, de7aeab, c08bbe2 and the ledger; decisions 1, 2, 4, 5 and 6 taken as recommended while the user was away (2026-11-10), not yet confirmed: one JSON parser in `core`, a byte-order mark skipped and other bytes refused by every door, a stratified 50,488-line sample of the float corpus, `T24:00`, lowercase letters and a leap second refused by CSV and CAST alike, a CSV row limit; decision 3, recommended only if a licence reading is accepted, taken as (b), the option that vendors least: the General Decimal Arithmetic cases run once offline, 2,143 agree, none differs; a DECIMAL's text judged by its digits and exponent before any power of ten (`1e100000000` refused at once), `core/Json` (RFC 8259, every refusal at a position, 512 levels, exact numbers) for configs, records, `_perf.json` and the bench tools, `core/TextFile` for `--file`, `.read`, standard input, records and the GUI's dialogs with bytecode rule R12, `core/DateTimeText` for CSV and CAST, the quarter offset checked and README's template table tested, `maxRowChars` (64 Mi) naming an open quote's line; JSONTestSuite (93 `y_` read but the two duplicate-key files the decision refuses, all 188 `n_` refused at a position, every `i_` and `test_transform` file pinned), the float corpus's whole 5.3 million lines and double-conversion's 100,000 shortest doubles run offline with none wrong, Markus Kuhn's stress file and a UTF-8 differential at a one-byte buffer, a byte-mutation property over CSV files, records and configs; found and fixed on the way: a run record's unreadable reason named no file; no example's input, config or record refused, no benchmark moved; held: `--execution-time` and the records still read instants by `Instant.parse`) | 6-8 days | medium | 21 for W8 |
| [25](25-parquet-writer-under-generated-data.md) | The engine's parquet writer under generated data: every write path at small sizes, read by parquet-mr and by the engine, statistics against a pass over the rows, the same bytes twice (**done** 2026-11-13 on `testing-round-4`: 15b7d41, f8382e4, d9d23e6, 48d7436, 8bfb04e, 8dcf968 and the ledger; both decisions taken as recommended while the user was away (2026-11-10), not yet confirmed: output bytes promised, the same rows, options and threads giving the same file, and a float's NaN left out of its bounds; `fuzz:parquet_writer_fuzz_test` and campaign `parquet_writer`: tables of every type down `writeAll`, `writeSliced` (0 to 4 slices in flight, slices of 1 to 4 groups, now a given size) and `writePartitioned`, under SNAPPY, GZIP and no codec, at pages, dictionaries and row groups from a byte, held to a second write's bytes, to their pages, encodings, offset and column indexes, to statistics a pass over the rows computes, and to parquet-mr's reader and the engine's, its guards measured over 20,000 seeds and three detection proofs; its first seeds found three defects, each fixed with a regression failing at its base: a page under 64 bytes failed, a footer listed a chunk's encodings in a `HashSet`'s order so the same rows wrote other bytes in another JVM (finding 7), a partition of empty batches wrote a part; the range tests write rows of their own a group, a scan of groups all ruled out opens no file (counted by the leak audit), both ZSTD decoders read every generated ZSTD file alike, chosen a page at a time by a test hook; GZIP had been written by one test and UNCOMPRESSED by none; no benchmark moved past its noise; held: parquet-mr's own filters skip a NaN row of a file whose bounds leave NaN out, as decision 2 (a)'s and pyarrow's do (option (b) would not), and a zero bound's sign) | 4-5 days | low-medium | 21, 22 |
| [26](26-io-faults-and-small-heaps.md) | A failure at every I/O call, and a heap too small: one door for file I/O, the Nth-operation loop over reads, spill and writes, what a commit survives, child JVMs at a small heap, the stop path in the DAG fuzzer (**done** 2026-11-14 on `testing-round-4`: 2d316e8, 421d3d8, 4a8034e, 0a68b09, 95c2033, 5df4f99, 270157f, a9e9235, 9818efe, 19fd7fb, 9cde7d4, 0c5f00e, 8590175, 5071ee1, cf6028b, 0842ea7 and the ledger; decision 3 (a) taken as recommended while the user was away (2026-11-10), not yet confirmed: a sample of the loop in the default suite, the whole loop a nightly campaign; decisions 1 (a) and 2 (a) taken as recommended while the user was away (2026-11-10), not yet confirmed, and held, not landed: syncing each commit cost jaffle-shop 11 to 16% (polymarket 8%), past the 10% allowed, so README says a commit survives a killed process and not a power cut, and the bounded GROUP BY and DISTINCT fold is a perf plan's work, so README says spill does not bound their groups; `core/IoDoor` and rule R13 (every file operation through one door, which says a failure as `cannot <do> <path>: <reason>`), `transformer.fault=io:<n>:<action>` and `fuzz:io_fault_loop_fuzz_test` with its campaign (1,236 operations, every one thrown and short, halts in child JVMs), `job:small_heap_test`, `job:sigterm_test`, `job:out_of_memory_test`, a stop out of memory in the DAG fuzzer; finding 2 isolated and fixed and five defects the loop found fixed, the fifth by its campaign (a parquet footer written back only out of order, so a JVM made 41 writes fewer); held: a spilling join or window's bucket writers hold their pages, `ParquetFooter.readTail`'s one read) | 1-2 weeks | medium-high | 20 |
| [27](27-vector-representations.md) | One answer for every way a vector can hold the same values: values under NULL bits and past the rows, a literal as a column, the row evaluator under an oracle, generators for the shapes no corpus draws (**done** 2026-11-13 on `testing-round-4`: 045267a, d8cf83d, 2f9ed1d, 0cfc603, 4d95185, 52ffa0e, 2b2df03, c220a65, b84e678 and the ledger; the three decisions taken as recommended while the user was away (2026-11-10), not yet confirmed: the binder folds a negated literal and an IN list's cast literals, but a cast to a DECIMAL, into literals (no golden plan or `EXPLAIN` text changed), a NULL slot's value is unspecified and `--config=scramble` holds every operator to it, stale NULL bits past a batch's rows are allowed and every reader of a bitset stops at the row count (finding 8 fixed: the exchange counted them as NULL keys); `core/Scramble` and `--config=scramble` (the eleventh configuration), the scrambled layout of both differentials and of `slt_test`, `sql/exec/scramble_test`; `oracle/LiteralsAsColumns` as an slt mode and three properties, `sql/plan/Kernels`' seven families and a guard for each corpus (`slt/kernel_reach_test`); `oracle/RowPath`, `LAG(e, 0)` against `e`, as a property over `ExprGen`'s trees and the slt mode `row-path`; `ExprGen`'s and `oracle/BinderForms`' `SwitchCaseExpr` and `BetweenExpr` over deterministic operands, LIKE patterns of several runs and `Segments` against the regex, strings, decimals and byte arrays as one instance and two, strings of one `hashCode`, keys of nine to twelve columns and of type NULL; `fuzz:vector_forms_fuzz_test` and campaign `vector_forms`; each check proved by a defect written in for it; no wrong answer found by the new checks' default blocks; the first campaigns at a fresh seed found the row path of the binder's two forms answering where the vector path failed and the fold's DECIMAL items printing as DOUBLEs, both fixed, and a NULLIF whose printed plan binds another comparison type, held for the user; `slt_test` ten shards) | 5-7 days | low-medium | 21 better first |
| [28](28-names-a-query-reads-and-groups-by.md) | The names a query reads, groups by and outputs: a CTE named as the table it reads loses the dependency, `GROUP BY x = 'NaN'` is refused; one answer for what a statement reads, one for when two expressions are the same, a table of names (**done** 2026-11-12 on `testing-round-4`: 6eabbba, c16026a, 700fae9, 534943a, 01785a6, cb1cc17, 8771208, c6d5753, 455c37c, d53caaa and the ledger; decisions 1 (a) and 2 (a) taken as recommended while the user was away (2026-11-10), not yet confirmed, and decision 3, with no recommendation, the option that changes the least: both held findings stay held, each with its line in `names.txt`; `viewsRead` scopes a CTE's name as the binder does and `names_fuzz_test` holds it to binding; two literals are the same expression with one type and the same bits; a star over two columns of one name answers; `names.txt`; every refusal's text read by a test or in `refusals.tsv` (127 sites: 117 read, 7 unreachable, 3 read where their FunctionCatalog entry is); every constant of an enum the binder matches on classified; found on the way and fixed: a window frame written as its start alone and a CTE that changes a table failed a job at its start, six LIKE keywords ran as LIKE, and a KSQL window's unit the parser does not know was refused naming the parser's class; held: `GROUP BY` an output name, `t.* AS foo`) | 4-6 days | medium | none; run early |
| [29](29-independent-references.md) | A reference the engine is not: pivot rows, a value table for operators, windows by definition, aggregates that merge, key equality where rows move, counters against the rows (**done** 2026-11-14 on `testing-round-4`: 85fb969 (W5), 32f3971 (W6), 9e5e122 (W4), ef832c9 (W3), 127eaa4 (W1), 318f23a (W2), 83e4daf (W7), then b702579 (`AggMerges` counts only while a test turns counting on: it had made a GROUP BY of 981,823 groups 13% slower), df7406d, ac8b2df and e60f2c3 (the pivot guard under the open sharding gates), a7605cf (the merge guard stops once its floors are met) and the ledger; decisions 1 (a) (`operators.txt` held to references written in the test, the 814 cells none reaches read by hand) and 2 (a) (the pivots' default budget like `fuzzTlp`'s) taken as recommended while the user was away (2026-11-10), not yet confirmed; each oracle proved by a defect written in for it; no wrong answer found; held: finding T1 of plans/testing/16 shows at two more edges; new: `oracle/Counters`, `oracle/WindowReference`, `oracle/Pivot`, `sql/exec/AggMerges`, `operators.txt`, `slt_passes_test`, `//tools/checks:estimates`, `Props.seedShareOr`; `metamorphic_fuzz_test` in ten shards, `mode_differential_fuzz_test` in four, the metamorphic and sharded campaigns' nightly counts 20,000; the eleven configurations, the three campaigns at a fresh seed, the 20,000-seed probes and the examples green, times and loads in the Outcome; left: nothing) | 1-2 weeks | low | 21; shares generators with 27 |
| [30](30-job-runner-edges.md) | The job runner's edges: paths holding `[ ]`, schemes other than `gs://` and `s3://`, a parse error that names no task, record versions never read, the listener protocol, a table of config keys (**done** 2026-11-12 on `testing-round-4`: e92aa45, 9d5f2a1, 3fea48f, 0e7df6e, 7a64628, 6f5cf45, 06fbbbe, 49f6312, fd445bf, 145c00f, c2e3e2b, 7838182, 24f6f8c and the ledger; decisions 1 to 4 taken as recommended while the user was away (2026-11-10), not yet confirmed: a path is literal unless written a pattern and the job directory never is, any scheme but `file://` refused, a job whose SQL cannot be read does not start naming every task, a listener's throw a warning; decision 5, recommended only if the Windows jar is meant to work, taken as (a), which removes nothing: Windows' rules tested on Jimfs (jimfs 1.2, test-only), the Windows JavaFX jars kept; `PathScheme` and bytecode rule R11, `TextFile` (plan 24's rule (a) for a job's SQL and config files), `OutputPlace`, record versions read and five record generations as fixtures from their own writers built from git history, the listener protocol as `DagSchedule`'s tenth invariant, `config_keys.txt`, parquet and ranged CSV inputs in `JobDagGen`, the file-system matrix, `compare.py` failing on `DIFF`; found and fixed on the way: a glob under a linked directory matched nothing, `inferSchema: false` always failed its input (now refused at load), README's `job.json` example was not JSON, and (the DAG campaign, at the last checks) a partition closed under the reader that had just looked at it, so a writer reported `CsvPartitionIterator exhausted` for an overflow; held: an absolute glob under a bracketed directory, an input's `"path": ""`, names differing by Unicode normalization) | 1-2 weeks | medium | 28; shares `DataJob` with 26 |
| [31](31-gui-under-test.md) | The GUI under test: two vim defects and seven departures from Neovim, Neovim's answers as a corpus, the live half of `JobSession`, a headless scene smoke test (**done** 2026-11-14 on `testing-round-4`: 958a273, e18b126, 63545a6, fe7f01b, 03a1639, 81e1b1a, f801853, 525cbf7, b599f0f and the ledger; decisions 1 (a), 2 (a) and 3 (a) taken as recommended while the user was away (2026-11-10), not yet confirmed; the bracket object at the text's end and the count before a register fixed; `fuzz/VimKeyGen` and Neovim 0.11.4's answers to 2,000 of its cases (`vim_corpus`, a fresh `nvim --clean --headless` a case), 511 of the 666 differences matched to Neovim (the seven, `:join`, decision 3's failures, Neovim's default mappings, vim's word and paragraph objects, autoindent and smarttab, and others), 155 held as `vim-held`; the inputs of 938 of VSCodeVim's tests (MIT) with Neovim's answers, 720 agreeing, 135 using commands the engine does not have (`vim-unlisted`, the engine's choice) and 83 held; `JobSessionLiveTest` and the DAG fuzzer's `checkLive` (found a failed or skipped task's record missing from the live session, fixed); `RowSample`, `ChartFile`, `EditorBuffer`, `VimStatus` and `RunFlow` out of the nodes; `gui:scene_smoke_test` and `viewer:scene_smoke_test` on Monocle (`org.testfx:openjfx-monocle`, test-only), gui/ coverage 42% to 78% and viewer/ 23% to 68%; the DAG campaigns found plan 26's stop landing on a check with the stopped task's text (seeds 126 and 31111775), fixed in the generator (b599f0f); held: the 238 `vim-held` cases and the 135 `vim-unlisted`) | 1-2 weeks | medium | none |
| [32](32-product-transcripts-and-docs-as-tests.md) | The product as a process, and the docs as tests: transcripts of the real program with streams and exit codes, print-then-read-back for every format, README's blocks and stated answers run (**done** 2026-11-15 on `testing-round-4`: fe854a9, 2d7940f, 17827ed, 2419f03, 87c4ecc, 76f62b3, 5fa9379, 1a7ef5d, 970788a and the ledger; decisions 1 (a), 2 (a) and 3 (a) taken as recommended while the user was away (2026-11-10), not yet confirmed: a table, line mode and Markdown show U+2028, U+2029 and the bidirectional controls (U+061C, U+200E, U+200F, U+202A to U+202E, U+2066 to U+2069) as escapes; "SQL features" states an answer `` `expression` gives `answer` ``, 33 pairs, every one the engine's; README and the usage text say a SQL argument that begins with `--` reads as an option and `--` alone says what follows is the SQL, which the command line already took; a column's name breaking a table's header fixed (fe854a9); six transcripts, 66 commands, each the deploy jar in a child JVM (`TransformerMain` at 0% before), 46 s of the parallel suite; every format printed and read back over generated tables, campaign `print_read_back`; every query of the slt corpora cut as JSqlParser's lexer reads it; the shell driven on a terminal JLine treats as capable, in-process, and on a real pseudo-terminal, the runner's new `shell` check; README's 36 fenced blocks and the site's 21 each with a disposition (run as transcripts, parsed, run as SQL, loaded, compiled, held to the usage text, or text saying why), every claim they hold true; under every key hash 0 the example's transcript left out and README's SQL over it parsed (970788a); cli/ line coverage 94.6% to 96.3%; held: a backslash just before a doubled quote ends a string literal in JSqlParser's lexer, the deploy jar cannot resolve a host name (dnsjava's resolver service names a class its manifest, with no `Multi-Release: true`, cannot load; found by JaCoCo's agent), and CLAUDE.md's step 3, wording suggested) | 5-7 days | low | 24 |
| [33](33-coverage-and-mutation-again.md) | Measure the net again: coverage as a tool and a kept figure, a disposition for every unrun line, dead code out and a rule against it, new mutation operators and a campaign over what changed (**done** 2026-11-24 on `testing-round-4`: d2ebae4, 43bc0d3, f3c44fd, ad38fb7, fe9a62f, 0e194a3, c273e3d, 6caddfa, 79ffcd6, f2a75d7, 952f541, a10f766, c9dc4b0, e529b43, 4bf4087, ba08813, 88bc014, 5d43a3f, d4f9184, 94141f9 and the ledger; decisions 1 (a), 2 (a) and 3 (a) taken as recommended while the user was away (2026-11-10), not yet confirmed: JaCoCo's agent from Bazel's own Java tools, found at run time, coverage gating nothing (the ledger's new `lines` column keeps the figures), and the tests' references in the test tree; `tools/checks/checks run coverage` runs the suite under the agent a pass a tier and reports each file's lines, its hand-written sides never taken and its items, red only for an item with no disposition or a stale line; the engine's lines run went from 96.9% to 98.3% (`gui/` 78%, `viewer/` 69%), every unrun item given a test (63 in all, each in the target of the code it covers), a deletion (13) or a line of `tools/coverage/unreached.tsv` saying why (196 of them `Untested:`, which a test could reach, left undone, and 3 `Flaky:`, a race's); ten helpers that returned `Nothing` return their exception, so coverage sees their callers' lines; R14 (the plan's R11): every method of src/main has a caller there, and two dozen uncalled methods of the engine and the GUI's and the viewer's are deleted; five mutation operators (shift, bitwise, index, argument, copy); the second campaign, 330 mutants over thirty files at a median load of 27, 87% killed or timed out, 17 survivors killed by 14 tests, one in the equivalents' ledger, 19 held, none a defect; held: a job of no tables prints `Job SUCCEEDED ()`, the 19 survivors, the `argument` operator's swap of a symmetric function's arguments, and a CLAUDE.md step, wording suggested; the last runs were stopped at the user's request, the machine short of memory: `slt_test` under batch1 and `spill_stress_test` under hashzero had timed out beside the suite at a load near 33 and passed alone (183 of 300 s, 119 of 900 s), and a whole coverage run at 94141f9, the sharded, batch1 and hashzero configurations whole, metamorphic at a fresh seed and the campaigns over the plan's changes were not run) | 5-7 days | low | last; W1 anytime |
| [34](34-more-outside-corpora.md) | More answers from outside: Spark's golden files, DuckDB's scripts with the runner reading their forms, PostgreSQL's remaining files, Calcite's operator checks as data, the generated corpora again (**done** 2026-11-15 on `testing-round-4`: f92bbdb, 8f8123f, 3f06a4a, 5789273, c559b24, a32b4fb, cc191d6, fdc77e8, 378c862, a54b471, 51bd587, 0e6a0d5, 9b3ec00, a4d5366, 71b6936, 7b108a5, 5a6cab8, and resumed 5db680c, 9838e58, 6030bcf, 3b18f44, 6a61df0, 1e42a09 and the ledger; the four decisions taken as recommended while the user was away (2026-11-10), not yet confirmed: DuckDB's six directories to 1 MB (0.95 MB, 202 files), a DuckDB error held only as "the engine refuses too" (one the engine refuses for what it lacks held as needing it), Calcite's checks as data extracted from its source read as text, every difference with no rule held; the runner reads DuckDB's format (errors, loops, `require`, `mode skip`, labels, its comparison) and DuckDB's scripts run in `slt_duckdb_test`: of 3,841 records 800 queries and 276 errors answer as DuckDB's, 193 skipped by nine rules, 1,941 held by need, 12 held as findings; Spark's sixteen best-fitting files, eleven scripts, 282 of 1,383 statements (the converter learned VALUES views, a run under every mode, and `rounding-keeps-type`, a ledger rule for the user's decision of 2026-10-31); Postgres's `limit` and `select_distinct` ported and checked whole; Calcite's 1,520 operator checks in `semantics/calcite.txt` (406 same, 23 the same value, 1,081 refused, 10 otherwise, 8 held); the agreed corpus regenerated with today's generators, each quota held; the 5,665 held CockroachDB and DataFusion records sorted by need, none needing nothing; three defects the corpora found fixed: `COUNT(t.*)` and `COUNT(DISTINCT *)` read as `COUNT(*)`, `//` read as a comment, a DOUBLE in a CAST to a DECIMAL printed as a DECIMAL; the whole-suite configurations then had the runner write a lowercase LIKE of DuckDB's and Calcite's upper-case under `zone` (plans/testing/10's parser finding still held) and `slt_test` run in twelve shards, after which every one was green, as were `plan_roundtrip` and `frontend` at a fresh seed; resumed: Spark's `postgreSQL/` converted (21 scripts, `slt_spark_postgresql_test`), Postgres's `aggregates` (32 statements) and `union` (20) ported and `strings` four statements more, and the parquet mode's row groups capped at about eight a file, which brought `slt_test` under `serial` to 118 s of 300; held: 56 records (DuckDB's K1-K5, Spark's S1-S13, Calcite's L1-L3, Postgres's P1, and D3 and A1 again), and a cancellation test that saw a scan read past the stop once under `verify` at a load of 68 to 100; left: `numeric_big` (0.72 MB for 30 SELECTs), SQLStorm) | 1-2 weeks | low | none |

## Recommended sequence

Plans 01-03 strictly in order. Phase 01 builds the shared core (`Rng`, `Shrinker`,
`Props`, `RowOracle`) against an oracle we already trust (`ExprBatchTest`),
so the plumbing is proven before it carries a harder property. Phase 02 adds
the data generator and the mode-differential runner. Phase 03 grows the
query generator to joins/window/CTE/union and adds the metamorphic oracles
plus full AST+data shrinking — the bulk of the work. Plans 06-19 and plans
20-34 each have their own order, below.

## Plans 06-19: the 2026-11-01 survey

After plan 05 the user asked what more the engine could borrow from other
projects' testing, and how to keep making things consistent. A survey read
the whole test suite against nine kinds of check other engines use, and
checked outside corpora's licenses at their sources. The user took all nine;
each plan is one of them, or one source of outside answers:

| # | Survey category | Plans |
|---|---|---|
| 1 | What a run leaves when it fails | 06 |
| 2 | More answers from outside the engine | 10 (Spark), 11 (Postgres), 12 (CockroachDB, DataFusion, TPC-H), 13 (parquet and CSV files), 14 (a generated corpus Postgres and DuckDB agree on) |
| 3 | Oracles from the literature | 16 |
| 4 | Runtime checks over the whole suite | 17 |
| 5 | What the generators leave out | 15 |
| 6 | The engine's rules as tables | 09 |
| 7 | One rule per concept, in bytecode | 18 |
| 8 | Skips tied to decisions | 08 |
| 9 | Hygiene: compiler warnings, mutation testing | 07, 19 |

**Order.** 06 first: it fixes a confirmed defect in the part of the product
nothing else tests. 07 next, so later code is held to its warnings, then 08,
so every skip the ports add cites a decision from its first record. Then
09 with 10, one round on typing: the same rules, held once to their own
tables and once to Spark's answers. Then 11, 12, 13 and 14, the outside
answers; 15, then 16, which builds on 15's shapes; 17 and 18; 19 last, to
measure the net the others built. 07, 13, 15, 17 and 18 depend on no other
plan and can move earlier.

Two sessions should not run plans that edit the same files at once. The slt
runner is shared by 08, 10, 11, 12 and 14. The fuzz generators are shared by
15, 16 and 14's renderer. The output writers and `DataJob` are shared by 06
and 17's W3. And every plan edits `docs/testing.md`.

**Decisions.** Each plan lists its open decisions, each with a recommended
option. Plan 06's are settled: the user chose option (c) for the commit
protocol, and that a final record that cannot be written fails the task.

**Defects found while writing the plans**, each in the plan that fixes it:

| Defect | Status | Plan |
|---|---|---|
| A task that fails after its parts are committed (a later partition, a validation that throws, a record that cannot be written, a crash) leaves part files and no record, and the next run refuses the task until someone deletes them | fixed (5c2c5bc) | 06 |
| The GUI's `ResultPersister` writes into a directory of stray part files and records every `part-*` there as its output | fixed (5c2c5bc, before 07's warnings could) | 06 |
| An INT or BIGINT beside a FLOAT is typed FLOAT: `CAST(16777217 AS INT) = CAST(16777216 AS FLOAT)` is TRUE, and `COALESCE(CAST(NULL AS FLOAT), 2147483647)` is 2.1474836E9 | fixed (d1bf116, decision 2 taken overnight as recommended) | 10, decision 2 |
| A lowercase `like` (and `ilike`, `similar to`, `rlike`) is a parse error under a Turkish default locale: JSqlParser 5.2 upper-cases the keyword with the JVM's locale, `LİKE`, and the message names the parser's class | confirmed with the parser alone, held for the user | 10, W5 |
| A parquet row group whose footer reports 0 bytes is never read: 25 rows read as none (`ParquetReader.packRowGroups`) | confirmed against pyarrow | 13, W1 |
| Parquet refusals in parquet-mr's, Thrift's or the JVM's words: a NullPointerException's message for an unknown logical type, a missing LZ4 class | confirmed | 13, W2 |
| UPPER and LOWER map case in full while ILIKE folds a character at a time: `'ß' ILIKE 'SS'` is false, `UPPER('ß') LIKE UPPER('SS')` true | confirmed | 15, decision 2 |
| `SELECT 0.0e` answers `0.0` in a column `e`; `1_000_000` is refused as an unknown column | confirmed against Postgres's output, held for the user with numerology.sql's other literals (51 records) | 11, W4 |
| `GROUP BY` an output column's name is refused as an unknown column, where Postgres groups by it | confirmed, held for the user | 11, W4 |
| An alias named `minus` is a parse error in the parser's words: JSqlParser reserves `MINUS` | confirmed, held for the user | 11, W4 |
| The plan round trip folded one negation of a literal, so `-(CAST('-9223372036854775807' AS BIGINT))` failed the `reprinted` mode with a right answer | fixed in the test oracle (9a1f36d) | 11, W3 |
| Gates gone stale: TLP never partitions on a float column, QueryGen never draws TRIM, the expression fuzzer never draws 23 of the 40 scalar functions | the 23 functions drawn (20254f4); the rest open | 15, 09 |
| An alias after a qualified star is dropped silently: `SELECT kv.* AS foo FROM kv` answers `kv`'s columns under their own names | confirmed against CockroachDB's answer, held for the user | 12, C1 |
| An abandoned query (a LIMIT, an error) keeps its files open until garbage collection and its spill directories until the JVM exits | suspected from the code | 17, decision 4 |
| The nested-loop guard sizes an outer join smaller than the inner join it contains, so a restriction of an accepted query can be refused | confirmed by CERT and fixed (cf8dfbd, decision 3 taken overnight as recommended); a restriction the optimizer orders anew can still be refused, held as G1 | 16, decision 3 |
| Parquet and spill write half a surrogate pair as `?` where `CsvWriter` refuses it, and gotchas.md says otherwise | read in the code | 17, decision 2 |
| The plan of a CAST of a condition prints as SQL JSqlParser does not parse (`CAST(t.a = t.b AS VARCHAR)`), so `EXPLAIN` and the `reprinted` modes break on it | fixed (33aa329) | 16, W1 |
| With metrics on, a sharded join, aggregate, DISTINCT and window run on one partition, each telling its exchange child by its class | fixed (7ace602) | 16, W2 |
| A DECIMAL compared with a FLOAT or DOUBLE column fails on NaN while running, where INT and BIGINT compare as a DOUBLE and arithmetic refuses the pair as it binds | confirmed, held for the user (T1) | 16, W4 |
| A coverage guard's failure message prints `${entry.example.get}` (a missing `s`), `MODULE.bazel` names a file rules_scala 7 does not have, conventions.md misnames the direct-deps check | fixed (029c683, 9991420) | 07 |
| `Row.getInt` and its siblings, and the row path's `ABS`, throw a bare `MatchError` on a value they have no case for | fixed (0eff1a9) | 07 |
| VimEngine's `:join` on the last line ignores the failure, so a macro runs on where Neovim stops it | confirmed against Neovim 0.11.4, held for the user | 07 |
| Nine `transformer.*` properties and seven `TRANSFORMER_*` variables are read in eight classes, three of them documented nowhere | fixed (a620a3a, decision 3 taken overnight as recommended): thirteen settings by then, each read by `core/Settings` with its twin, in README's table | 18, decision 3 |
| `TaskRunRecord.discover`, the GUI's partition picker, walks the working directory for a pattern whose first templated segment sits right under `/` (`splitAtFirstWildcard("/day=*")` gives the root `""`), so a record there is never found | shown by a surviving mutant (`lastSep <= 0`, the same directory); fixed by plans/testing/30's W1 (e92aa45), tested on an in-memory file system written at its root | 19, 30 |

## Plans 20-34: the 2026-11-09 survey

After the perf rounds (plans/perf/13-16) the user asked what more the engine
could borrow from other database projects' testing, and where the tests'
coverage ends. The survey measured line coverage for the first time, ran
every whole-suite configuration at HEAD (c1540f4), read the main code
against its tests one subsystem at a time (nine audits, each probing the
built jar), and checked outside corpora and techniques at their sources. It
proposed eleven kinds of check and found about twenty defects on the way.
The user asked for plans for all of it:

| # | Survey category | Borrowed from | Plans |
|---|---|---|---|
| 1 | The opt-in checks run on a schedule and leave a record | every project's nightly runs; SQLite's release checklist | 20 |
| 2 | Every size is a draw | CockroachDB's metamorphic constants; ClickHouse's randomized settings | 21 |
| 3 | The same rows, with and without their metadata | Radar (PVLDB 2024) | 22 |
| 4 | Bytes the engine did not write, mutated | SQLite's malformed-file tests; Arrow's and DuckDB's fuzzer finds; JSONTestSuite | 23 (parquet), 24 (text) |
| 5 | The engine's own writer under generated data | Velox's writer fuzzer | 25 |
| 6 | A failure at every I/O call, and a heap too small | SQLite's I/O-error and out-of-memory loops; LevelDB's fault-injection environment | 26 |
| 7 | Every way a vector can hold the same values | DuckDB's `verify_vectors`; CockroachDB's `colexec` test harness; Velox's encodings | 27 |
| 8 | A reference where the engine is compared only with itself | pivoted query synthesis (OSDI 2020) | 28 (names), 29 (values) |
| 9 | The GUI | IdeaVim replaying its tests in Neovim | 31 |
| 10 | The product as a process, and the docs as tests | psql's regress output; DuckDB's shell tests | 32 |
| 11 | Coverage, dead code and mutation again | SQLite's coverage discipline | 33 |
| | The job runner's audit (defects beside the categories) | | 30 |
| | Answers from outside, continued from plans 10-14 | | 34 |

**What the survey measured.** The default suite runs 96.0% of the engine's
lines (everything but `gui/` and `viewer/`), 42% of `gui/` and 23% of
`viewer/`, with all 29 JavaFX classes at 0% (plan
[33](33-coverage-and-mutation-again.md) has the table and how it was taken).
Of the nine configurations, `leaks`, `sharded` and `batch2` were green,
`batch1` failed seventeen targets on one defect, and `verify`, `serial`,
`zone`, `hashzero` and `chaos` had timeouts and no assertion failure on a busy
machine (plan [20](20-opt-in-checks-run-and-are-recorded.md) has the table,
the reruns alone and two fresh-seed campaign blocks, both green). A
prototype of category 7, adversarial values under NULL bits and past a
batch's rows over the existing query generators, agreed on 40,596
comparisons (plan [27](27-vector-representations.md)).

**Order.** 20 first: it fixes the red configuration and gives every later
plan a ledger to record its runs in. Then what answers wrong or fails on
valid input: 22 (two silent wrong answers), 28 (a job that fails on valid
SQL), 24's W1 (a hang), 30's W1 and W2. Then 21, which 23, 25, 27 and 29
build on. 26, 31, 32 and 34 depend on little and fit any gap. 33 last, to
measure the net the others built; its W1, the coverage tool, can land at any
time.

Two sessions should not run plans that edit the same files at once. The
parquet reader is shared by 22, 23 and 25. The fuzz generators are shared by
21, 27 and 29. The SQL logic test runner is shared by 27, 29 and 34.
`DataJob` is shared by 26 and 30, and `LogicalBuilder` by 27 (its decision 1)
and 28. Every plan edits `docs/testing.md`.

**Decisions.** Each plan lists its open decisions, each with a recommended
option. None is taken: unlike the 2026-11-01 round, there is no standing
instruction to take the recommended options, so a session stops and asks.

**Defects the survey found**, each in the plan that fixes it. "Reproduced" is
by the survey's author with the built jar; "audit" is an audit's own probe,
not run again; "read" is by reading the code.

| Defect | How known | Plan |
|---|---|---|
| Every window query fails at `transformer.batch_capacity=1` (`WindowExec.MaxChunks` is `1 << 31`), since b0f1742; `--config=batch1` fails seventeen targets | reproduced; fixed (2d6c88c) | 20 |
| The `perf`-tagged spill-on jaffle guard runs unspilled: `DataJob.forceSpill` is read once a JVM | read, then reproduced by printing it; fixed (392d062), both baselines captured again | 20 |
| The plan printer writes the negation of the DECIMAL 9223372036854775808 bare, which binds again as the BIGINT | found by the first nightly campaign of `plan_roundtrip`; fixed (673fef0) | 20 |
| A pushed `>` or `>=` on a float column drops NaN rows when the file's statistics leave NaN out, as pyarrow's do | fixed (20f5cef, decision 1 (a)) | 22 |
| A parquet column whose name holds a dot returns no rows under any pushed predicate | fixed (a5a0859, decision 2 (a)): such a predicate is not pushed | 22 |
| `NOT` and `NOT IN` never prune, a pruning failure is swallowed, and a literal the binder cast is never pushed | fixed (9552beb, decision 3 (a); e9bbe1e) | 22 |
| The translator's `not(...)` of a LIKE's prefix range, as parquet-mr's own reader rewrites it, holds on fewer strings than `NOT LIKE` does: parquet-mr's reader skipped rows the query keeps | found by plan 22's property over the engine's files; fixed (9552beb), a LIKE under a `NOT` is not pushed | 22 |
| One mutated 4.8 KB parquet file ends in `OutOfMemoryError`: a length is allocated before it is checked | audit (4,800 mutants); reproduced at e417f92, fixed (f21b4a5, decision 1 (a)) | 23 |
| A page header's 32-bit field written past 32 bits passed the page walk, and parquet-mr ran a chunk 2 GB past its end three times | found by plan 23's mutation campaign (seed 23014992); fixed (7b8a488) | 23 |
| A row group whose footer gives it negative rows read as none, and its partition left the file open | found by `--config=leaks` through plan 23's mutation property; fixed (734f8f7) | 23 |
| plans/testing/13's P1 still read `nation.dict-malformed.parquet`'s column `name` alone wrong: parquet-mr's `WorkaroundChunk` drops the bytes it reads past a chunk, and the decoder read the missing bits as zeros | measured again by plan 23 (W6); the column is refused (ed9b96b); held: pyarrow reads the file | 23 |
| `CAST('1e100000000' AS DECIMAL(10,2))` does not return, from a CSV cell too | reproduced; fixed (dbdd159) | 24 |
| Two JSON parsers that have diverged; `config.json` errors in Java's words; 200,000 nested `[` overflow the stack | audit, reproduced with the jar; fixed (a2ad067, decision 1 (a)) | 24 |
| A non-UTF-8 `--file` dies with a Java stack trace; a byte-order mark fails a SQL file and a `config.json`; invalid UTF-8 on standard input is replaced silently | reproduced; fixed (d663c63, decision 2 (a)) | 24 |
| A CSV column reads `T24:00:00Z` and a leap second where CAST refuses them | reproduced; fixed (8edf308, decision 5 (a)): both refuse them | 24 |
| A template's quarter offset wraps where a month's is refused | audit; fixed (e53e6b2) | 24 |
| A quote never closed buffers the rest of a CSV range | read; fixed (c052b87, decision 6 (a)): `maxRowChars` | 24 |
| A run record that is no JSON, or holds a time that is no instant, is unreadable naming no file | found by plan 24's mutation property; fixed (c052b87) | 24 |
| `--execution-time` and the run records read instants by `Instant.parse`, which takes `T24:00`, lowercase letters and a leap second | read; held for the user (plan 24, Outcome): neither is a CSV field or a CAST | 24 |
| `sort_memory_test` runs out of its heap under `--config=metamorphic` at seed 2424, which draws a sort's chunk of 3 rows | found by plan 24's fresh-seed run; the test skips chunks under 1,024 rows (c08bbe2) | 24 |
| A failed file operation's message is only a path | audit; reproduced with real conditions, fixed (4a8034e) | 26 |
| `--spill` does not bound a GROUP BY or a DISTINCT: runs are folded back into one heap map, where README offers spill as the remedy | audit; reproduced at HEAD (25 million groups run out at `-Xmx1g` and `-Xmx1400m` with spill as without); decision 2 (a) held, README corrected (8590175) | 26 |
| Nothing is synced before a committing rename, so a `halt` models a killed process and not a power cut | read; decision 1 (a) built and held for its cost (jaffle-shop 11 to 16%), README and `Faults` say what a commit survives (19fd7fb) | 26 |
| A window that fails leaves its spill directory | isolated: the window tests' drains, which close nothing; fixed (2d316e8): a spilling operator's output releases its directory as a read fails | 26 |
| A read of a CSV file's text (the inference's, a whole-file read) that fails says `Input/output error`, naming no file | found by plan 26's Nth-operation loop; fixed (95c2033) | 26 |
| A record the run's closing checks cannot read is warned `missing _run.json` | found by the loop; fixed (5df4f99) | 26 |
| A parquet write that fails says parquet-mr's `can not write PageHeader(...)`, naming no file | found by the loop; fixed (270157f) | 26 |
| `job.json`, `_perf.json`, a sample and a `Failed` or `Skipped` record that cannot be written fail with no word anywhere | found by the loop; fixed (a9e9235): each a warning | 26 |
| A spilling join or partitioned window's sixteen bucket writers hold their pages until each bucket closes, so its spill needs that heap besides (a million-row window runs out at 96 MB with spill as without) | found by `job:small_heap_test`; held for the user | 26 |
| A parquet write wrote its footer back only when parquet-mr listed a chunk's encodings out of order, an order of identity hashes, so the same job made 41 writes fewer in some JVMs (the bytes the same) and the loop's halts near the end never came | found by plan 26's `io_fault_loop` campaign (seeds 26111553 and 26111534); fixed (0842ea7): written back in order or not | 26 |
| A sharded exchange counted a key's NULL bits past a batch's rows as NULL keys in its `keyNullCount` | read (plan 27's finding 8); fixed (045267a, decision 3 (a)) | 27 |
| A simple CASE and a BETWEEN that read their operand once (one reading `RAND()`) skipped, a row at a time, a WHEN and a bound on a NULL operand's row, so the row path answered where the vector path failed | found by plan 27's fresh-seed `expr_parity` campaign (seed 20261113272232); fixed (2b2df03) | 27 |
| Plan 27's fold of an IN list's casts made a list that meets as a DECIMAL print as DOUBLEs: `9223372036854775808 IN (10.0)` as `9223372036854775808.0 IN (10.0)` | found by plan 27's fresh-seed `plan_roundtrip` campaign (seed 20261113281712); fixed (c220a65): a cast to a DECIMAL is not folded | 27 |
| `NULLIF(1.0000, 0.10 - c2)` keeps the DOUBLE 1.0 but compares by the DECIMAL(5,4) of its digits; printed as `NULLIF(1.0, ...)`, it binds the comparison as another DECIMAL | found by plan 27's fresh-seed `plan_roundtrip` campaign (seed 20261113279279); held for the user (plan 27, Outcome) | 27 |
| A task whose CTE has the name of the table it reads loses the dependency: `View 'stg' is not registered` | reproduced, three runs of three; fixed (c16026a) | 28 |
| `GROUP BY x = 'NaN'` with the same select item is refused; `COALESCE(x,'-0.0') ... GROUP BY COALESCE(x,'0.0')` is accepted and prints `0.0` | reproduced; fixed (700fae9, decision 1 (a)) | 28 |
| `> ALL (1, 2)` fails as `Unknown function 'ALL(int,int)'` | reproduced; fixed (cb1cc17), and `RANGE -1 PRECEDING` with it | 28 |
| A window frame written as its start alone (`ROWS 1 PRECEDING`), or a CTE that changes a table, fails a job at its start with a Java exception's message, naming no task | found by plan 28's W1 property; fixed (6eabbba) | 28 |
| `SELECT *` over a relation with two columns of one name is refused as ambiguous | read; fixed (534943a, decision 2 (a)) | 28 |
| `s REGEXP_LIKE 'a.b'`, `MATCH_REGEXP` and the four `MATCH_` keywords run as `LIKE` | found by plan 28's enum check; fixed (c6d5753) | 28 |
| A KSQL window's unit the parser does not know, `WINDOW TUMBLING (SIZE 30 fortnights)`, is refused in Java's words for an enum, `No enum constant net.sf.jsqlparser.statement.select.KSQLWindow.TimeUnit.FORTNIGHTS` | found by the frontend campaign at plan 28's last checks; fixed (d53caaa) | 28 |
| `GROUP BY` an output column's name is refused (plans/testing/11's finding) | held for the user (plan 28, decision 3): its line in `names.txt` | 28 |
| `u.* AS foo` drops its alias silently (plans/testing/12's C1) | held for the user (plan 28, decision 3): its line in `names.txt` | 28 |
| A CSV parser whose buffer is smaller than three bytes reads a byte-order mark as text, and a gzipped file as CSV (no default buffer is that small) | found by plan 21's small buffers; fixed (965374b) | 21 |
| A parquet page under 64 bytes, which `PageSizes` takes, fails every page of levels or dictionary numbers (parquet-mr's hybrid encoder) | found by plan 25's writer property at seed 0; fixed (15b7d41) | 25 |
| The same rows, options and threads write other bytes in another JVM: a footer lists each chunk's encodings in a `HashSet`'s identity-hash order (the base jar's same COPY three times, three files differing in 22 footer bytes) | found by plan 25's writer property at seed 0 (finding 7); fixed (f8382e4, decision 1 (a)) | 25 |
| `writePartitioned` writes a header-only part for a partition whose batches are all empty | found by plan 25's writer property at seed 1; fixed (d9d23e6) | 25 |
| A float chunk's maximum is NaN wherever it holds one, against the format's rule for writers, and its column index is dropped | found by plan 25's writer property at seed 2; changed (48d7436, decision 2 (a)): NaN left out of every bound, a page of NaN alone leaving its chunk no statistics | 25 |
| parquet-mr's own statistics filter skips a NaN row its record filter keeps (`notEq`, a `NOT` over a comparison) of a file whose bounds leave NaN out, as decision 2 (a)'s and pyarrow's do | measured by plan 25; held for the user: decision 2 (b) would lose no row | 25 |
| A path holding `[`, `]`, `{` or `}` matches no file | reproduced; fixed (e92aa45, decision 1 (a)) | 30 |
| `--output s3a://...` (and `GS://`, `hdfs://`, `file:///`) is taken for a local path and the job reports success | reproduced for `s3a://`; fixed (9d5f2a1, decision 2 (a)) | 30 |
| A parse error in one table fails the job and names no task; output-path collision is compared as text; a record's `schemaVersion` is never read; `perfManifest` is relative | audit; reproduced with the jar and fixed (3fea48f decision 3 (a), 0e7df6e, 7a64628) | 30 |
| A glob whose walk starts at a link to a directory matches nothing (`Files.walk` follows no link, not the one it starts at) | found by plan 30's file-system matrix; fixed (145c00f) | 30 |
| `inferSchema: false` in an input loads, then always fails the input (`CsvOptions.columns must be set`), as nothing an input holds declares the columns | found writing `config_keys.txt`; refused as the job loads (49f6312), by the strict rule | 30 |
| When one partition's read fails, a partition another reader had just looked at could be closed under it: a job's writer reported `CsvPartitionIterator exhausted` in place of the overflow | found by the DAG campaign at plan 30's last checks (seed 20261112307429); fixed (24f6f8c) | 30 |
| An absolute glob under a directory whose name holds `[` matches nothing, and so does the viewer's re-read of such a recorded glob; an input's `"path": ""` reads the job directory itself | held for the user (plan 30, Outcome) | 30 |
| Vim mode: a bracket text object at the end of the text throws; a count before a register is typed into the buffer; seven departures from Neovim | audit (2,000 key sequences against Neovim 0.11.4); the two defects fixed (958a273, e18b126), the seven matched to Neovim, with 511 of the 666 cases of plan 31's corpus that differed (fe7f01b), 155 held | 31 |
| A failed or skipped task showed no record in the session that ran it: `JobSession.markTaskFinished` read the record from the output path only a task that wrote output has | found by plan 31's `JobSessionLiveTest`; fixed (81e1b1a) | 31 |
| The vim engine answers 83 of the inputs of VSCodeVim's tests with listed keys otherwise than Neovim (a visual selection reaching a line's break, counts before `v` and a visual put, `<C-a>` on hex numbers, `:y` with a count, and others) | plan 31's VSCodeVim corpus; held for the user (`vim-held`) | 31 |
| DAG fuzzer seeds 126 and 31111775: plan 26's stop injects its out-of-memory error by the stopped task's statement text, and a failing check of another task had that text, so the wrong task stopped | found by plan 31's sweep with `checkLive` (126, failing at ea14b06 too) and its DAG campaigns (31111775); fixed in the generator (b599f0f), both seeds in `regressions.seeds` | 31 |
| Table and Markdown escape only ISO control characters; U+2028, U+2029 and U+202E pass raw (finding 4) | read; changed (17827ed, decision 1 (a)): the line and paragraph separators and every bidirectional control shown as escapes | 32 |
| A table's header and line mode print a column's name raw, so a CSV header holding a line break splits the header across two lines | found by plan 32's transcript of the formats; fixed (fe854a9) | 32 |
| A SQL argument that begins with `--` is an unknown option (finding 6) | reproduced; decision 3 (a): documented, `--` (taken since a3424bc) named in README and the usage text, and the usage error says to put it first (2d7940f) | 32 |
| A backslash just before a doubled quote ends a string literal in JSqlParser's lexer: `'a\''b'` and `'C:\'''` are refused where README's rule reads `a\'b` and `C:\'` | found probing plan 32's W3; held for the user (docs/gotchas.md) | 32 |
| The deploy jar cannot resolve a host name: dnsjava's `java.net.spi.InetAddressResolverProvider` service names a class kept only under `META-INF/versions/18/`, and singlejar's manifest has no `Multi-Release: true`, so `InetAddress.getLocalHost()` throws `ServiceConfigurationError` | found by plan 32's coverage run (JaCoCo's agent resolves its host); held for the user, a choice of packaging | 32 |
| A dozen methods nothing calls (`VecOps.and` and `or`, `KeyCodec.boxedToLong`, four spill overloads and others) | coverage, confirmed by search; deleted with the rest nothing calls (43bc0d3), and R14 of `bytecode_rules_test` fails a method of src/main nothing there calls | 33 |
| A job of inputs and no tables runs no task and prints `Job SUCCEEDED ()`, the parentheses empty | found by plan 33's coverage (W2); pinned by `CliTest.aJobWithNoTablesRunsNoTask`, held for the user | 33 |
| `COUNT(t.*)` counted an outer join's padded rows and took a table the query does not have, and `COUNT(DISTINCT *)` dropped its DISTINCT: both read as `COUNT(*)` | found by DuckDB's `count_qualified_star.test` (plan 34); fixed (8f8123f): both refused | 34 |
| `SELECT 7 // 2 AS a` answered 7 under the name `7`: JSqlParser's lexer reads `//` as a comment | found by DuckDB's `sparse_clustered_aggregation.test` through the statement-split test (plan 34); fixed (5789273): `//` refused | 34 |
| A DOUBLE in a CAST to a DECIMAL printed bare, which binds back as the DECIMAL of its digits, so the `reprinted` mode failed | found by DuckDB's `decimal_try_cast.test` under the modes (plan 34); fixed (3f06a4a) | 34 |
| A GROUP BY position naming a constant binds where the constant written as the key is refused, and the plan printed back does not bind (Spark's group-by.sql:22) | found by plan 34's converter run under the modes; held for the user (S1) | 34 |

**Considered and left out.** Replayable interleavings at the chaos points (a
PCT scheduler, or Fray, which is Apache-2.0 but wired through build plugins):
`chaos` found no race at five seeds and no audit found a concurrency defect,
and plan 17 declined jcstress, Lincheck and a bytecode agent. Trino's operator
tests and GoogleSQL's compliance files, which need converters of their own
(plan [34](34-more-outside-corpora.md)). A coverage-guided fuzzer, which is a
decision inside plan [23](23-malformed-parquet.md).

## Shared module (introduced in 01, extended in 02/03)

```
src/test/scala/com/transformer/fuzz/
  BUILD.bazel              # testonly scala_library `fuzz` + one scala_junit_test per property
  Rng.scala                # SplittableRandom wrapper; the seed is the repro key
  Props.scala              # property runner: N seeds -> on failure, shrink + print repro
  Shrinker.scala           # generic shrink combinators + data/AST shrinkers
  RowOracle.scala          # canonical row normalization + multiset compare (float tol, NULLs)
  DataGen.scala            # (02) Schema + MaterializedView: cols/types/rows/NULL density/partitions
  ExprGen.scala            # (01) typed random Expr trees over a schema
  QueryGen.scala           # (02 single-table, 03 multi-relation) typed random SELECT
  oracle/
    ExprParity.scala       # (01) eval vs evalVec, reusing ExprBatchTest's normalize/compare
    ModeDifferential.scala # (02) same (data,sql) across modes -> multiset-equal
    Tlp.scala              # (03) ternary-logic-partitioning metamorphic relation
```

## Required workflow gates (applies to every plan)

From `CLAUDE.md`. The harness is test-only code, so the e2e gates are
unaffected but must stay green:

1. `bazel test //...` green (the new property targets run a small fixed-seed
   batch here — see each plan's tagging note).
2. `java -jar bazel-bin/examples/jaffle_shop/jaffle_shop_deploy.jar` exits 0,
   15/15 Succeeded.
3. `java -jar bazel-bin/examples/polymarket/polymarket_deploy.jar` matches
   its pattern, 14 Succeeded / 2 ValidationFailed / 1 Skipped (the launcher
   exits 0 only then; it needs the dataset in `~/Downloads/archive/`).
4. Docs updated where claims are now stale — primarily `docs/testing.md`
   (new targets) and `docs/extending.md` (a "add a generator / property"
   recipe); `docs/gotchas.md` for the cross-JVM class-load-frozen sysprop
   constraint.

Project-wide rules from `CLAUDE.md`:
- Scala 2.13.16, JDK 21; no version bumps without asking.
- No emojis.
- **No new dependencies** — the whole point of the hand-rolled decision.
- Prefer editing existing files to creating new ones (the harness is
  genuinely new, so new files are justified; docs are edits).
- No backwards-compatibility shims unless asked.
- Per the repo's readability rule: describe current behavior in comments;
  do not leave stale "Phase N" scaffolding comments in the landed code.

## Tagging

Default `bazel test //...` runs each property at a small fixed seed count so
regressions surface in the normal gate. Long fuzz campaigns are opt-in via a
`fuzz` tag, excluded by default exactly like `-perf` — add `,-fuzz` to the
`--test_tag_filters` line in `.bazelrc` and run campaigns with
`bazel test //src/test/scala/com/transformer/fuzz/... --test_tag_filters=fuzz`.

## Launch prompts

Each prompt is embedded at the bottom of its own plan file. Open a fresh
session, prefer `--effort max`, and paste the prompt — the agent reads the
plan from disk and acts.

Plans 20-34 run on Opus 5.5 at max effort, at the user's instruction
(2026-11-09). Start the session with

```bash
claude --model claude-opus-5-5 --effort max
```

or, in a session already open, `/model` to Opus 5.5 and `/effort max`. Each
of their prompts says so again, and says that any agent the session spawns
for the plan runs on Opus 5.5 at max effort too (the Agent tool's model
`opus` and effort `max`).

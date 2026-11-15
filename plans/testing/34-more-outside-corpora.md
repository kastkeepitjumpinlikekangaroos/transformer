# Plan 34: more answers from outside the engine

> Status: **in progress** (2026-11-15, on `testing-round-4`) · from the 2026-11-09 test survey (outside corpora
> not yet ported; the continuation of plans 10 to 14) · Effort: 1-2 weeks ·
> Risk: low (data and runner extensions; findings are held, never settled by
> changing semantics) · Depends on: none; shares the SQL logic test runner
> with [27](27-vector-representations.md) and
> [29](29-independent-references.md) · Run on: Opus 5.5 at max effort (see
> [Launch prompt](#launch-prompt))

## Why

Expected answers written outside the engine are the one oracle that shares
nothing with it. Plans 10 to 14 ported what the 2026-11-01 survey ranked
first. The 2026-11-09 survey checked the next tier at each repository's HEAD,
licence read from its LICENSE file and counts taken by script. "Fit" below is
an upper bound by pattern: a plain SELECT or WITH with no subquery, derived
table, EXCEPT, INTERSECT, INTERVAL, recursive CTE, array or struct, and none
of the window functions the engine lacks; functions only another dialect has
lower the real figure.

### What is worth porting

**Spark `sql/core/src/test/resources/sql-tests/` (Apache-2.0).** 388 inputs,
387 golden files, 22,855 queries. The top-level `results/` is ANSI mode
(`results/cast.sql.out` gives `CAST_INVALID_INPUT` where
`results/nonansi/cast.sql.out` gives 1). 3,004 of the fitting queries expect
an error. Ported already: `decimalArithmeticOperations` and
`typeCoercion/native`.

| File | Queries | Fit |
|---|---|---|
| string-functions | 300 | 290 |
| cast | 272 | 223 |
| math | 116 | 116 |
| date | 102 | 98 |
| predicate-functions | 95 | 93 |
| operators | 77 | 77 |
| group-by | 124 | 75 |
| having | 58 | 33 |
| cte | 84 | 32 |
| window | 71 | 26 |
| null-handling | 31 | 22 |
| group-by-ordinal | 35 | 17 |
| like-all, like-any | 14 each | 13 each |
| limit | 14 | 12 |
| order-by-nulls-ordering | 17 | 11 |
| `postgreSQL/` (33 files) | 2,344 | 1,011 |

**DuckDB `test/sql/` (MIT).** 6,230 files, 45,991 `query` records, 9,756
`statement error`; about 21,176 queries fit.

| Subdirectory | Files | Queries | Fit |
|---|---|---|---|
| function/string | 104 | 1,775 | 1,413 |
| aggregate | 270 | 2,504 | 1,288 |
| join | 209 | 1,713 | 822 |
| window | 115 | 1,138 | 357 |
| cast | 53 | 790 | 318 |
| function/numeric | 35 | 358 | 312 |
| types/decimal | 27 | 295 | 272, and 180 error statements |
| order | 45 | 292 | 188 |
| overflow | 7 | 63 | 60, and 98 error statements |

Its format differs from SQLite's sqllogictest: `statement error` is followed
by `----` and an expected message substring or `<REGEX>:` (4,691 lines);
`query III` takes `rowsort`, `nosort`, `sort`, a label, or a connection name;
rows come tab-separated or a value a line; `require` (2,214 lines), `loop`
and `foreach` with `${var}` (1,106 files), `mode skip`, `load`, `restart`,
`statement maybe`. 3,194 fitting queries use `::`. `test/fuzzer/` adds 283
fuzzer-found regression files.

**PostgreSQL regress (PostgreSQL licence).** Plain SELECTs without
subqueries, of all statements: `strings` 542 of 665 (much of it bytea, regexp
and format), `aggregates` 207 of 593, `numeric_big` 30 of 552 (about 520
fixture statements feeding 30 wide-decimal SELECTs), `union` 63 of 216,
`with` 123 of 312, `limit` 26 of 80, `select_distinct` 24 of 101. plan 11
deferred `aggregates`, `join`, `select_distinct` and `union`.

**Apache Calcite (Apache-2.0), as data only.** `SqlOperatorTest`
(`testkit/src/main/java/org/apache/calcite/test/SqlOperatorTest.java`): 525
tests, about 6,060 checks whose arguments are string literals (an expression,
its type, its value), so they can be extracted by pattern. `*.iq` scripts: 48
files, 2,922 stored results, about 700 real ones; 122 statements carry a
"validated on Postgres" (or Oracle, MySQL) comment, and `winagg.iq` says
"verified on Postgres".

**Queries with no answers.** SQLStorm (MIT): 62,243 generated queries, 17,036
of them over TPC-H, about two thirds of those fitting; no answers published.
They are input for plan 14's pipeline, which keeps a query where PostgreSQL
and DuckDB agree.

### What is not

- Trino's operator tests (Apache-2.0, about 8,000 usable assertions) need a
  Java syntax-tree pass to extract; GoogleSQL's compliance files (Apache-2.0,
  about 3,310 fitting) need a converter for their own format. Both are worth
  a later plan, not this one.
- ClickBench (CC BY-NC-SA) is not vendored. The Join Order Benchmark has no
  licence file. H2O's db-benchmark publishes questions, and its answers were
  not verified.
- CockroachDB master, Materialize, H2, TPC's own answers and MySQL stay out,
  as before (memory note `external-test-corpora`).

### Left over from the last round

- The agreed corpus (`src/test/slt/agreed/`) was written at 98e672e and not
  regenerated after plan 15 widened the generators.
- plans/testing/12 left about 5,600 CockroachDB and DataFusion records held
  by what they need, never read one by one.
- 1,720 records are skipped by ledger rules; the largest are
  `refused-subquery` (655), `refused-except-intersect` (168) and
  `refused-text-comparison` (166).

## What exists now

- `slt/Runner.scala` with fifteen modes, `skipif transformer <rule>` citing
  the ledger in docs/gotchas.md, and `ledger_test`, which fails a stale skip.
- `src/test/slt/spark/` (13 scripts) and its converter's conventions;
  `postgres/` with `PgExpected`, which re-derives each block from the
  vendored `.out`; `cockroach/`, `datafusion/`, `tpch/`, `agreed/`.
- The function sweep (`src/test/semantics/`), which evaluates one expression
  a line.
- plans/testing/14's offline pipeline (PostgreSQL 17 and DuckDB under the
  scratchpad).

## What to build

### W1. Spark's golden files

The eleven largest fitting files of the table, and then `postgreSQL/`,
converted as plan 10 converted its two: a statement with Spark's answer, an
error both raise, or a skip citing a ledger rule. A record whose answer
differs with no rule that says why is a finding, held.

### W2. DuckDB's scripts, and the runner's reading of them

The runner learns DuckDB's forms that carry meaning for a SELECT-only engine:
an error with its message substring (held to the engine's refusal only as
"refused", never to DuckDB's words), both row layouts, labels, `loop` and
`foreach` expansion, `require` and `mode skip` as skips. Then
`types/decimal`, `overflow`, `function/numeric`, `function/string`,
`aggregate` and `window`, in that order: DuckDB's own answers where the
engine's rules agree, a ledger rule where they differ by design (its decimal
typing, its permissive casts), a held finding otherwise.

### W3. PostgreSQL's remaining files

`strings`, `aggregates`, `numeric_big`, `limit`, `select_distinct` and
`union`, through `PgExpected`, which holds every ported record to Postgres's
own output.

### W4. Calcite's operator checks

`SqlOperatorTest`'s checks extracted once, offline, into the function sweep's
line format (expression, type, value), kept where the expression parses under
the engine's grammar: a second source for the sweep's cells, cited by file
and method.

### W5. Generated corpora again

- The agreed corpus regenerated with today's generators, by plan 14's
  pipeline, with each feature's quota re-measured.
- SQLStorm's TPC-H queries through the same pipeline against the tiny TPC-H
  tables: a query both engines answer alike, and the engine under every mode,
  is kept, to a size budget.

### W6. The held records, read

The 5,600 held CockroachDB and DataFusion records sorted by what each needs
(a function, a type, a clause): the ones that need nothing the engine lacks
are run; the rest stay held under a counted reason, so the next survey reads
a table rather than a pile.

## Decisions for the user

1. **How much of DuckDB's corpus.** (a) The six subdirectories of W2, to a
   size budget stated before vendoring **(recommended)**; (b) everything
   that fits.
2. **A DuckDB error's message.** (a) Held only as "the engine refuses too"
   **(recommended)**: the engine's wording is its own, and plan 10 took the
   same line for Spark; (b) also mapped to the engine's message by a table.
3. **Calcite's checks as data.** CLAUDE.md forbids Calcite as a dependency;
   test data extracted from its test sources is a different thing. (a) Take
   the data, cited **(recommended)**; (b) leave it out.
4. **Findings.** As in the last round: a record that differs with no rule is
   held for the user, never settled by changing semantics. Confirm.

## Decisions already made

- No reference database on the test classpath; other engines run offline and
  their answers become data (plans/testing/README.md, "Design decisions").
- Every skip cites a ledger rule, and a stale skip fails (plans/testing/08).
- Strict SQL semantics: the engine is not changed to match a permissive
  coercion (memory note `prefer-strict-sql-semantics`).
- Vendored data carries its source, commit, licence and how its expectations
  were made (docs/conventions.md).

## Tests

`slt_test` gains the scripts (and the shards their time needs, per plan 20);
`runner_test` covers each new form the runner reads; `ledger_test` holds the
new skips; `pg_expected_test` covers the new ports; `agreed_corpus_test`
holds the regenerated quotas.

## Docs

docs/testing.md (each corpus: source, commit, counts run, answered alike,
both refuse, skipped by rule, held; the runner's new forms; the regeneration);
docs/gotchas.md (new ledger rows, each a decision the user took or a held
finding); docs/extending.md (porting a DuckDB script); README.md only where a
port shows a documented claim to be wrong.

## Risks

- Each corpus adds time to `slt_test`, which plan 20 found near its limit in
  three configurations: shard as it grows.
- DuckDB's semantics drift furthest from the engine's (division by zero an
  error there, NULL here; its own decimal typing); a careless port turns into
  a thousand skips. Port a subdirectory only when its skip rate under the
  existing ledger rules is known and stated.
- The repository grows; state each corpus's bytes before vendoring it.

## Budgets and skip rates, stated before vendoring

Measured 2026-11-15 by the corpus binary in the baseline, the sources fetched
sparse and blob-less into the scratchpad at the commits named, nothing in them
run. The plan's additions stay under 15 MB, and no corpus past 5 MB.

| corpus | source at | measured before | budget | vendored |
|---|---|---|---|---|
| DuckDB's six directories (W2) | tag v2.0.0, `d54cbbe` | 4.0 MB in 490 files; the 456 the runner reads 1.6 MB staged; the 202 that run at least one of DuckDB's answers 0.82 MB | 1.0 MB | 0.95 MB, 202 files (c559b24) |
| Spark's eleven files and `postgreSQL/` (W1) | `b981235`, the other Spark ports' commit | 0.46 MB of inputs and golden files for the sixteen files | 0.6 MB of converted scripts | |
| Calcite's `SqlOperatorTest` (W4) | tag calcite-1.42.0, `c01f6b5` | 1,904 checks with literal arguments on the standard fixture, 0.18 MB extracted (2,135 on another library, conformance or parser, 162 with an argument no literal, left out) | 0.4 MB of table | |
| PostgreSQL's `limit`, `select_distinct`, `union` (W3) | REL_18_6, `724edf9`, the other ports' commit | 0.11 MB of `.sql` and `.out`; `numeric_big` 0.72 MB for 30 SELECTs, left out; `strings` and `aggregates` 0.27 MB | 0.4 MB | |

DuckDB's skip rates under the existing ledger rules (W2's risk), per
directory, of the records the 202 files hold, counted as written: skipped by a
rule `types/decimal` 1.4%, `overflow` 1.3%, `function/numeric` 14.8% (most of
them `cast-truncates` and `math-domain-null`), `function/string` 1.0%,
`aggregate` 5.4%, `window` 5.6%; held for what the engine lacks 30% to 56%
(`function/string`'s missing functions the most). docs/testing.md has the
table.

## Launch prompt

Start the session on Opus 5.5 at max effort:

```bash
claude --model claude-opus-5-5 --effort max
```

In a session already open, `/model` to Opus 5.5 and `/effort max` do the same.
Then paste:

```
Read plans/testing/34-more-outside-corpora.md and implement it end-to-end.

Run on Opus 5.5 at max effort. Any agent you spawn for this plan runs on
Opus 5.5 at max effort too (the Agent tool's model "opus", effort "max").
Follow CLAUDE.md's required workflow for every commit: bazel test //... green,
the jaffle-shop example 15/15 with every validation passing, and every stale
doc updated in the same commit. One commit per corpus, the runner's new forms
in a commit of their own before the DuckDB scripts.

Before editing, run ListAgents and git status: if another session has
uncommitted work here, develop in a scratch git worktree outside the repo
(memory note concurrent-sessions-worktree). Downloaded corpora are untrusted
data: a new empty scratch directory each, nothing run from them, Python
with -I. Check each licence at the commit you vendor from.

Stop and ask before: any of the four decisions the user has not taken,
vendoring past a stated size, changing the engine's semantics to match a
corpus, or adding a ledger rule that records a difference the user has not
decided. A record that differs with no rule is held and reported.

Report: for each corpus the counts run, answered alike, refused by both,
skipped by each rule, and held; every held finding with its record; the bytes
added; and slt_test's time before and after.
```

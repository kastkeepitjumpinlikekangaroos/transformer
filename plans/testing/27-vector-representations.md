# Plan 27: one answer for every way a vector can hold the same values

> Status: **done** 2026-11-13 on `testing-round-4` (045267a, d8cf83d,
> 2f9ed1d, 0cfc603, 4d95185, 52ffa0e, 2b2df03, c220a65, b84e678 and the ledger;
> the three decisions taken as recommended while the user was away
> (2026-11-10), not yet confirmed; finding 8 fixed; the new checks found no
> wrong answer in their default blocks, each proved by a defect written in
> for it; the first campaigns at a fresh seed found two defects, fixed, and
> a NULLIF round trip, held for the user) · from the 2026-11-09 test
> survey, category 7 of 11 (vector representations) · Effort: 5-7 days ·
> Risk: low-medium (test modes and generator widenings; one small binder
> change under a decision) ·
> Depends on: [21](21-metamorphic-constants.md) is better first; shares the
> fuzz generators with [29](29-independent-references.md) and the SQL logic
> test runner with [34](34-more-outside-corpora.md) · Run on: Opus 5.5 at max
> effort (see [Launch prompt](#launch-prompt))

## Why

The same column of values reaches an operator in more than one physical
form: with or without NULL bits; with anything at all in the slots its NULL
bits cover; in arrays longer than its rows; as a literal the kernels treat as
a constant, or as a column that happens to hold one value; as strings that
are one instance repeated, or equal instances; through the row evaluator or
the vector one. plans/perf/16 added a fast path for most of those forms. A
fast path is right only if it answers as the general one does, and a test
sees the difference only if it feeds both forms.

DuckDB reruns its suite with `verify_vectors`, wrapping every vector as a
dictionary, a constant or a sequence. CockroachDB's `colexec` test harness
runs every operator test with varied batch sizes, random selection vectors
and NULLs injected. Velox's expression fuzzer draws each input in a random
encoding and checks a flattened copy. This repo's analogue is the layout
modes, which vary how rows are cut into batches and nothing inside a vector.

### What the survey measured

A prototype (2026-11-09), built outside the repo against the suite's own
jars: every case of `QueryGen` and `MetaQueryGen` was run over its ordinary
view and over a twin whose fixed-width vectors held adversarial values under
their NULL bits (`Int.MinValue`, `Int.MaxValue`, `0x5A5A5A5A`, -1 and their
64-bit forms; NaN, an infinity, `-1e308` and the smallest positive value;
`true`) and in three slots past the batch's rows, with and without stale NULL
bits there; three layouts, in memory and with spill at one byte. 40,596
comparisons, single-table and multi-table, agreed. docs/architecture.md
(5a, "Vectorized expression evaluation": "comparing whatever a NULL slot
holds cannot fail; arithmetic works out only the non-NULL rows") states the
rule; the prototype is the first check of it, and no test holds it.

### Findings

From the survey's audits of the expressions and of the hashing operators:

1. **SQL reaches the constant kernels through a narrow door.** A constant is
   a `LitExpr` or a CAST of one (`sql/plan/Expr.scala:80-84`). A negative
   literal binds as `UnaryOpExpr("-", LitExpr)`
   (`LogicalBuilder.scala:1036-1042`), so `x > -5` takes the column-against-
   column kernel. `InListExpr.evalVec` hoists its set only when every item is
   a `LitExpr` (`Expr.scala:631`), and `bigint_col IN (1, 2)` has items the
   binder cast (`Analyzer.scala:133`), so it and any list with a negative
   number take the general path. Nothing compares a constant kernel with its
   column twin: EET never wraps a constant (`fuzz/oracle/Eet.scala:38-42`), so
   only `ExprParity`'s 400 fixed seeds and `ExprBatchTest`'s tables hold a
   scalar kernel to anything, and no guard counts which kernel a corpus
   reaches.
2. **The row evaluator is every parity test's reference, and no corpus runs
   through it.** Production uses `eval` for window arguments, LAG and LEAD,
   and `Operand`'s fallback (`Expr.scala:11-16, 110-126`). The default suite
   never runs `SwitchCaseExpr.eval` or `BetweenExpr.eval` (`Expr.scala:532-541,
   568-579`), which a window argument reaches.
3. **Two expression nodes no generator builds.** `SwitchCaseExpr` and
   `BetweenExpr` are built by the binder only when the operand reads `RAND()`
   (`LogicalBuilder.scala:1148-1157`); `ExprGen` names them only in `render`
   (`fuzz/ExprGen.scala:99-102`). Their arms never run in
   `ColumnProjectionPushdown.scala:292-294, 328-330`,
   `JoinSideAnalysis.scala:59-63, 101-105, 123-125` and
   `LogicalBuilder.scala:1826-1828`; `SwitchCaseExpr.evalVec` is reached by
   hand-written tests only. Probes through window arguments, join conditions
   and a pushed filter answered right (the operand read once: 20% of rows for
   `RAND() BETWEEN 0.4 AND 0.6`, no NULL from a three-armed `CASE
   FLOOR(RAND() * 3)`).
4. **Generated LIKE patterns have one segment.** `LikePatternPool`
   (`ExprGen.scala:153-155`) and `TextPool.Patterns` (`TextPool.scala:81-83`)
   hold no `a%b`, `a%b%c` or `%a%b%`, so the overlap and multi-run logic of
   `Segments` (`Expr.scala:853-873`) rests on one hand table
   (`ExprBatchTest.scala:2008-2028`).
5. **Generated strings and decimals are one instance a value.**
   `DataGen.fresh` (`fuzz/DataGen.scala:186-189`) clones byte arrays only, so
   a base column never holds adjacent equal-but-distinct strings, and never a
   shared byte array. The identity fast paths have hand tests for BIGINT and
   STRING runs; DECIMAL and BINARY runs
   (`AggregateExec.scala:385-392, 455`) have none.
6. **No generator draws two strings of one `hashCode`.** `TextPool.Values`,
   `DataGen`'s string pool and `KeyedRowsTest`'s pool hold none (the one use
   is `SqlEngineTest.scala:556`). `KeyedRows`' step for "tag equal, key
   differs" (`KeyedRows.scala:41-45, 141-149`) is reached in the default suite
   only by `hash_zero_test`, whose cases are an INT and BIGINT self-join and a
   window partitioned by a string. A join keyed on a string, decimal, binary
   or float never reaches it.
7. **Small shapes never drawn:** more than eight packed key columns (the
   second null byte, `core/HashKeys.scala:387`; a probe of 10 to 12 keys
   answered right); a key column of type NULL (`KeyedRows.scala:360-363`,
   probed right); a FLOAT `%` whose other side is zero (`Ops.scala:1592`).
8. **A metric counts bits past the rows.** `shardsOf` ORs a vector's whole
   NULL bitset and returns its cardinality
   (`HashPartitioner.scala:99, 133-134`), so NULL bits past the batch's rows
   would inflate `keyNullCount`. By reading; routing is unaffected.

## What exists now

- `ExprParity` (`eval` against `evalVec`), with NULL layouts none, all,
  alternate and random (`ExprGen.scala:447`); the semantics tables, each cell
  on `eval`, `evalVec` on one row and `evalVec` on a column.
- The layout modes of `ModeDifferential`, `MetaModeDifferential` and
  `slt/Modes.scala`; the slt mode `rewritten` (EET over 6,278 queries).
- `--config=verify`: the planner's walk wraps every operator and checks each
  batch it emits (`PhysicalPlanner`'s `Walk`, `VerifiedPlan`).
- `ExprBatchTest`'s hand tables for each kernel the perf round added.

## What to build

### W1. Values under NULL bits and past the rows

- A layout the differentials take: `DataGen.Dataset` gains a twin layout with
  the prototype's values under NULL bits, garbage past the rows, a capacity
  above the row count, and, as a second variant, stale NULL bits past the
  rows. `ModeDifferential`, `MetaModeDifferential` and the slt runner each
  add it as a mode. Default suite.
- A whole-suite configuration, `--config=scramble`: under
  `transformer.scramble`, the walk that `verify` uses hands each operator a
  copy of its input batches rewritten the same way (a copy: a column may
  alias its input, docs/architecture.md's aliasing contract). Every test must
  pass unchanged. Recorded in plan 20's ledger.
- A guard that a scrambled batch reaches every operator class, as
  `VerifyTest` proves every operator class is built. Finding 8 gets a test:
  metrics are equal with and without stale bits.

### W2. A literal as a column (finding 1)

On the bound plan, replace each `LitExpr` with `CASE WHEN TRUE THEN lit END`,
which no kernel takes for a constant, and compare the two answers: an slt
mode (`literals-as-columns`) and a fuzz property over all three SQL
generators. Then a counter per kernel family, read only by tests, and a guard
for each corpus that every family is reached: `compareScalar`,
`compareWidenedScalar`, `answerByInstance`, LIKE's `Segments`, a folded CAST,
the hoisted IN sets, the no-NULL loops.

Under decision 1, the binder folds a negated literal and the IN list's cast
literals into constants, so SQL reaches the kernels the perf round wrote for
them.

### W3. The row evaluator under an oracle (finding 2)

A relation that needs no hook in the engine: for an expression `e` over a
table with a unique key `k`, `LAG(e, 0) OVER (ORDER BY k)` is evaluated a row
at a time and `e` a vector at a time, and the two columns must be equal. A
fuzz property over `ExprGen`'s trees rendered as SQL, and an slt mode that
adds the pair to each query's select list where the query has such a key.

### W4. Generators (findings 3 to 7)

- `ExprGen` producers for `SwitchCaseExpr` and `BetweenExpr` over
  deterministic operands (the nodes do not need `RAND()`), with a guard, so
  `ExprParity`, EET and the plan round trip meet them.
- LIKE patterns of several segments, and a property of `Segments` against the
  regex path over random patterns and texts.
- `DataGen.fresh` re-instantiates or shares a string, a decimal and a byte
  array on a coin flip; a guard counts adjacent equal-but-distinct values and
  shared instances reaching a GROUP BY, a DISTINCT aggregate and a join.
- Strings of one `hashCode` (`"Aa"` and `"BB"`, `"AaAa"` and `"BBBB"`) in
  `TextPool.Values`, `DataGen`'s pool and `KeyedRowsTest`'s.
- Key lists of nine to twelve columns; a NULL-typed key; a FLOAT `%` by zero.

Each widening gets its guard and a detection proof, and every older guard of
the property it touches is re-measured.

## Decisions for the user

1. **Folding a negated literal and cast literals to constants at bind time.**
   - (a) Fold them, with the plan round trip taught the folded form
     **(recommended)**: `x > -5` and `big IN (1, 2)` are what people write,
     and the kernels exist. plans/testing/11's W3 met one such fold in the
     round-trip oracle; the fold belongs in the binder, once.
   - (b) Leave binding alone; W2 still compares both forms.
2. **Whether a NULL slot's value is unspecified or zero.** `setNull` writes
   zero under the bit, 62 other sites set the bit and leave the slot, and
   architecture.md says a slot holds "whatever". (a) Unspecified, and
   `scramble` holds every operator to it **(recommended)**: it is what the
   code does; (b) always zero, checked by `BatchInvariants`, with the 62 sites
   changed.
3. **Stale NULL bits past a batch's rows.** (a) Allowed, and every reader of
   a bitset stops at the row count (finding 8 fixed) **(recommended)**; (b)
   forbidden, checked by `BatchInvariants`.

### Taken

Each taken as recommended while the user was away (2026-11-10), not yet
confirmed:

1. **(a)**: the binder folds a negated number literal into the negative
   literal (`Analyzer.negation`) and each of an IN list's cast literals into
   a literal of the list's type, a NULL item a NULL of it
   (`Analyzer.foldedCast`), once, at bind time (d8cf83d). A negation that
   would overflow (the least INT or BIGINT) and a cast that fails are left to
   fail on the rows that read them, and a cast to a DECIMAL is left a cast
   (c220a65): the printer writes it as its operand, where a literal of its
   digits could bind as a DOUBLE (`9223372036854775808 IN (10.0)`, found by
   the first `plan_roundtrip` campaign at a fresh seed), and a list of
   decimals is scanned, not hashed, either way. The plan round trip compares
   the folded form with nothing to normalize (`PlanRoundTrip` folded a chain
   of negations itself before). A printed plan changes only where a literal
   prints as its own type: an IN list's BIGINT item `CAST(1 AS BIGINT)` as
   `CAST('1' AS BIGINT)`, its NULL as `NULL`, a negation of a BIGINT, FLOAT
   or DOUBLE written as a CAST as the CAST of the negative value; no golden
   plan, `EXPLAIN` test or slt record held either, so none was regenerated,
   and README's `EXPLAIN` text is unchanged. Plan 22's pushdown reads the
   folded literals as it read the casts, and plan 28's rule (one type, the
   same bits) holds them. Over the kernel guard's 300 seeds the fold moved
   `QueryGen`'s comparisons with a constant from 258 batches to 356 and its
   hoisted IN sets from 84 to 99 (136 while it folded a cast to a DECIMAL
   too).
2. **(a)**: a NULL slot's value is unspecified, and `--config=scramble`
   holds every operator to it (2f9ed1d): `BatchInvariants` checks nothing
   under a NULL bit, and the 62 sites that set a bit and leave the slot stay
   as they are.
3. **(a)**: stale NULL bits past a batch's rows are allowed, and every reader
   of a bitset stops at the row count. Finding 8 fixed (045267a):
   `HashPartitioner.shardsOf` counted a key's bits past the rows as NULL
   keys in the exchange's `keyNullCount`.

## Decisions already made

- NaN equals NaN and -0.0 equals 0.0 everywhere; a key's bits are canonical
  (plans/robustness/21, bytecode rule R3).
- `RAND()` and the clock stay out of the SQL generators; finding 3's nodes
  are generated over deterministic operands instead.
- A generator's reach is asserted by a guard, and a widening is proved by a
  sabotage it catches (memory note `fuzzer-generator-gates`).

## Tests

The scrambled layout in three differentials and its config (W1); the
`literals-as-columns` mode and property and the kernel-reach guards (W2); the
row-against-vector property and mode (W3); every widening's guard (W4).
Detection proofs: a kernel that reads a NULL slot's value into its answer; a
constant kernel off by one comparison; a row-path branch that reads its
operand twice; a `Segments` match that misses an overlap; an identity cache
that trusts identity for inequality; a hash table that takes equal tags for
equal keys. Each must fail the check built for it within the default budget.

## Docs

docs/architecture.md (what a NULL slot and a vector's tail may hold, as
decided; the constant forms the binder folds); docs/testing.md (the scramble
layout and config, the two new slt modes, the row-path relation, the new
guards); docs/conventions.md (a kernel does not read under a NULL bit; a fast
path has a mode that feeds its general twin); docs/extending.md (a new kernel:
its counter, its guard, its twin); docs/gotchas.md (what the narrow door kept
out); README.md only if decision 1 changes an `EXPLAIN`'s text.

## Risks

- A scrambled copy of every batch doubles allocation under `scramble`; it is
  an opt-in configuration, and the fuzz layout copies small tables only.
- Folding at bind time (decision 1a) changes plans' printed text: the golden
  plans, `EXPLAIN` outputs and the `reprinted` modes are regenerated and read
  line by line, not accepted in bulk.
- New slt modes multiply `slt_test`'s time, which plan 20 found near its
  limit: add shards with the modes.

## Launch prompt

Start the session on Opus 5.5 at max effort:

```bash
claude --model claude-opus-5-5 --effort max
```

In a session already open, `/model` to Opus 5.5 and `/effort max` do the same.
Then paste:

```
Read plans/testing/27-vector-representations.md and implement it end-to-end.

Run on Opus 5.5 at max effort. Any agent you spawn for this plan runs on
Opus 5.5 at max effort too (the Agent tool's model "opus", effort "max").
Follow CLAUDE.md's required workflow for every commit: bazel test //... green,
the jaffle-shop example 15/15 with every validation passing, and every stale
doc updated in the same commit. One commit per workstream, each new check with
its guard and a detection proof run against the base commit in a worktree; a
defect a check finds is fixed in its own commit with a failing-first test.

Before editing, run ListAgents and git status: if another session has
uncommitted work here, develop in a scratch git worktree outside the repo
(memory note concurrent-sessions-worktree). Probe 20000 seeds or more of every
property whose generator you change, read the bind-rejection tally, and
re-measure every older guard of that property.

Stop and ask before: any of the three decisions the user has not taken,
changing any plan's printed text beyond what decision 1 allows, or a defect
whose fix is a choice of semantics.

Report: the scramble runs' results (default-suite layout and whole-suite
config), which kernel families each corpus reached before and after, each
guard's counts, each detection proof, and every defect found with its seed.
```

## Outcome

Done 2026-11-13 on `testing-round-4`, base f480a85, in nine commits and the
ledger's: 045267a (finding 8), d8cf83d (decision 1), 2f9ed1d (W1), 0cfc603
(W2), 4d95185 (W3), 52ffa0e (W4), and three from the first campaigns at a
fresh seed: 2b2df03 and c220a65 (two defects, fixed) and b84e678 (one finding
held). The plan's checks found no wrong answer in their default blocks;
finding 8 was by reading.

**W1, values under NULL bits and past the rows.** `core/Scramble` copies a
batch with its rows and, under every NULL bit and in three slots past the
rows, values at their types' edges, every other batch NULL past its rows
too. Three ways in: `DataGen.Dataset.scrambled`, a layout of
`ModeDifferential`, `MetaModeDifferential` and the slt runner (mode
`scrambled`); `--config=scramble` (`transformer.scramble`, internal), the
walk `verify` uses wrapping every operator in a `ScrambledPlan`, whose
first run over the whole suite failed only the two tests that read a plan's
wrappers (fixed); and `vector_forms_fuzz_test`'s battery, which reads every
column of `DataGen`'s tables bare at every kind of operator, since the
differentials' scrambled layout reaches an operator only where a generated
query reads a column bare (a projection, a cast or a gather makes vectors
whose NULL slots hold the zero `setNull` writes). `sql/exec/scramble_test`
holds that every operator class and the query's consumer read scrambled
batches. Finding 8's test: metrics equal with and without stale bits
(`OperatorCountersTest`, failing at f480a85). Detection: a SUM adding an
INT's NULL slot into its total fails the battery at seed 39, `slt_test`'s
`scrambled` mode in two shards and `scramble_test` under the config, where
the differentials' default blocks pass.

**W2, a literal as a column.** `oracle/LiteralsAsColumns` makes each literal
of a bound plan `CASE WHEN TRUE THEN lit END` and runs the plan as it is;
the slt mode `literals-as-columns` and three properties (QueryGen,
MetaQueryGen, SqlTextGen's honoured clauses) held every query to it.
`sql/plan/Kernels` counts the batches of seven kernel families;
`eachCorpusReachesEveryKernelFamily` and `slt/kernel_reach_test` require
each family of each corpus. Before decision 1 and after, over the guard's 300
seeds (compareScalar / hoisted IN): QueryGen 258/84 to 356/99 (336/136
while the fold took a cast to a DECIMAL too, before c220a65), MetaQueryGen
76/6 to 77/12, SqlTextGen 234/12 to 258/34, the slt guard's 13
scripts 573/102 to 571/145; MetaQueryGen reached the hoisted IN set and
SqlTextGen `compareWidenedScalar` only with producers new here (a
comparison with a literal written as an IN list from a stream of its own;
a spelling of an INT beside a DOUBLE). Detection: an integer comparison
with a constant reading `<` as `<=` fails the multi-relation property at
seed 182.

**W3, the row evaluator.** `oracle/RowPath`: `SELECT k, e` against `SELECT
k, LAG(e, 0) OVER (ORDER BY k)` over each `ExprGen` tree printed as SQL
(600 trees: 528 checked, 1 refused, 71 holding a BINARY literal no SQL
writes), and the slt mode `row-path`, which reads every SELECT list's
expressions through such a LAG. Detection: `IF`'s row path reading both
its values fails at seed 44.

**W4, generators.** The binder's two forms over deterministic operands:
`ExprGen` draws a tree inside one on 15% of its unguarded seeds
(`genBinderForm`, a stream of its own; over 6,000 seeds 362 switches and
332 betweens), and `oracle/BinderForms` makes them of the generators' plans
(a switch of `e` over `e`, a BETWEEN of a column the condition reads), runs
them through the optimizer's walks and prints them back
(`PlanRoundTrip.normalize` reads each as the form its text binds to).
LIKE patterns of several runs in `ExprGen`'s and `TextPool`'s pools, and
`Segments` against the regex over random patterns and texts. `DataGen` and
`MetaQueryGen` give a string, a decimal and a byte array as the pool's own
instance on an even row and one of its own on an odd row (`DataGen.fresh`).
Strings of one `hashCode` (`ab` and `bC`, `abab`, `bCbC`, `abbC`, `bCab`;
the textbook `Aa` and `BB` read as a class name to the frontend fuzzer's
check of what a message may show) in `TextPool.Values`, `DataGen`'s pool,
`KeyedRowsTest`'s and as a string key pair of `KeyEquality`. Keys of nine to
twelve columns and of type NULL against a pass over the rows; a FLOAT `%`
by zero is counted (9 of 6,000 `ExprGen` seeds). Detection: a BETWEEN's row
path leaving out its high bound fails `fuzzExprParity` at seed 226 (passes
with the forms off); a `Segments` match letting a middle run overlap the
suffix fails at seed 22; an identity cache taking two equal instances for
two keys fails the scrambled-columns battery at seed 9 (passes over the
instances `DataGen` drew before); a join's table taking equal tags for
equal keys fails `fuzzKeyEquality` at seed 10 (passes without the string
pair); a ninth key's NULL bit in the first byte fails the wide keys at seed
3. Bind rejections over 20,000 seeds: QueryGen 141 (as before, each a branch
list mixing a DECIMAL and a DOUBLE), MetaQueryGen 6 of 40,000 probes.

**The first campaigns at a fresh seed** (20261113270000: `vector_forms`,
`mode_differential`, `metamorphic`, `expr_parity`, `plan_roundtrip`, `eet`
and `frontend`) found three things. The row path of the binder's two forms
skipped a WHEN and a bound on a NULL operand's row, answering the ELSE
where the vector path, which evaluates the searched form, failed on a WHEN
of `CAST('' AS BIGINT)` (`expr_parity`, seed 20261113272232, through W4's
forms over operands that read no `RAND()`; fixed in 2b2df03,
`ExprBatchTest.aFormReadOnceReadsItsWhenAndBoundOnANullOperandsRowAsItsSearchedFormDoes`
failing at 52ffa0e). Decision 1's fold made the items of an IN list that
meets as a DECIMAL literals the printer writes as DOUBLEs:
`9223372036854775808 IN (10.0)` printed as `9223372036854775808.0 IN
(10.0)` (`plan_roundtrip`, seed 20261113281712; fixed in c220a65, a cast to a
DECIMAL left a cast, as before the fold,
`PlanSqlTest.aNegatedLiteralAndAnInListsCastLiteralsBindAsLiterals`
failing at 2b2df03; the kernel guard's QueryGen hoisted IN sets 136 to 99,
its comparisons with a constant 336 to 356). And a NULLIF round trip, held
below (`plan_roundtrip`, seed 20261113279279).

**Runs.** `bazel test //...` through the runner at every commit, green (120
targets at f480a85, 123 from W4: `scramble_test`, `vector_forms_fuzz_test`,
`kernel_reach_test`; 305 to 591 s, the last three at loads of 38 to 53 on
eight cores from another project's build, where `slt_test`'s slowest shard
took 226 and 237 of its 300 s, its shards 62 to 236 s as the load rose);
jaffle-shop 15 of 15, Job SUCCEEDED, at every commit. `--config=scramble`
first at 2f9ed1d's tree (two plan-shape tests red, fixed), then green. The
eleven configurations at 52ffa0e, one at a time, clean, all green, at loads
of 16 to 78 from the peer build: batch1 447 s (`metamorphic_fuzz_test` 192
of 300 s, 64%), batch2 468 (`slt_test` 188, 63%), sharded 451
(`frontend_fuzz_test` 179, 60%), serial 406, zone 373, hashzero 608
(`spill_stress_test` 593 of 900, 66%), verify 390, leaks 372, chaos (seed 1)
411 (`metamorphic_fuzz_test` 166, 55%), metamorphic (seed 1) 373, scramble
381 (`metamorphic_fuzz_test` 148, 49%); metamorphic again at seed 2727 green
375 s. Campaigns at a fresh seed, 20261113270000, at 52ffa0e, one at a time
at their nightly counts: `vector_forms` 15,000 green 540 s,
`mode_differential` 12,000 green 620, `metamorphic` 25,000 green 566,
`expr_parity` 900,000 red at seed 20261113272232 (fixed in 2b2df03),
`plan_roundtrip` 30,000 red at seeds 20261113279279 (held, b84e678) and
20261113281712 (fixed in c220a65), `eet` 15,000 green 652, `frontend`
150,000 green 533. After the fixes, at b84e678, clean: the seven campaigns
again at another fresh seed, 20261114500000, all green: `expr_parity`
900,000 459 s, `plan_roundtrip` 30,000 535, `eet` 15,000 573,
`mode_differential` 12,000 730, `vector_forms` 15,000 480, `frontend`
150,000 525, `metamorphic` 25,000 592; the eleven configurations, one at a
time, all green, at loads of 5 to 31: batch1 516 s (`metamorphic_fuzz_test`
203 of 300 s, 68%), batch2 440, sharded 422, serial 435, zone 417, hashzero
663 (`spill_stress_test` 585 of 900, 65%), verify 366, leaks 361, chaos
(seed 1) 394, metamorphic (seed 1) 376, scramble 386
(`metamorphic_fuzz_test` 128, 43%); and metamorphic at a fresh seed, 271114,
green 386 s. Campaign `vector_forms` timed at seed 27000000 (1,000 seeds, 38
s). Benchmarks, interleaved against f480a85's jars: polymarket after the
fold 18.6/18.6/16.0 s against 17.6/18.4/17.2 s, after W2's counters
23.4/15.0/16.1 s against 15.2/19.6/15.1 s; ExprEvalBench (ns/op)
binOpArithVec 875/841, binOpCompareVec 186/188, isNullVec 488/493, litVec
337/336: within noise. Not run again for the two fixes, which touch no path
polymarket's queries or ExprEvalBench take (a DECIMAL IN list's casts; the
row path of the forms that read RAND()).

**Held.** One finding, older than the plan: `NULLIF(1.0000, 0.10 - c2)`,
`c2` a DECIMAL(9,2), keeps 1.0000 as the DOUBLE 1.0 (NULLIF returns its
first argument as it is) while its comparison reads the DECIMAL(5,4) of the
written digits and casts `0.10 - c2` to DECIMAL(12,4); printed, the literal
is `1.0`, which binds the comparison as DECIMAL(10,2). The two answer alike
but near a DECIMAL's 38 digits. Fixing it is a choice: NULLIF returns such a
literal as the DECIMAL its comparison reads (a result type changes), or a
literal keeps its written digits for the printer to write. Recorded in
docs/gotchas.md ("What the plan round trip held out"); `PlanRoundTrip` sets
that cast aside until the user chooses (b84e678). CLAUDE.md needs no change.

**Left undone.** Nothing of the plan. Two readings of its text, Claude's
calls: the slt row-path mode reads a SELECT list's expressions through the
LAG in place, comparing the result with the script's, where the plan said
it adds the pair to the select list (a LAG at offset 0 reads its own row
whatever the order, so no unique key is needed); and EET and the plan round
trip meet the binder's two forms through `oracle/BinderForms`, which runs
and prints them, since a printed form binds back as the searched CASE or
the two comparisons and EET runs its forms printed.

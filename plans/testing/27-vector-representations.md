# Plan 27: one answer for every way a vector can hold the same values

> Status: **not started** · from the 2026-11-09 test survey, category 7 of 11
> (vector representations) · Effort: 5-7 days · Risk: low-medium (test modes
> and generator widenings; one small binder change under a decision) ·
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

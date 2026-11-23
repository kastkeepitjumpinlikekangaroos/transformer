# Plan 33: measure the net again: coverage, dead code and mutants

> Status: **not started** · from the 2026-11-09 test survey, category 11 of 11
> (what the tests run, and what they would catch) · Effort: 5-7 days, a day or
> two of it machine time · Risk: low (a tool, a rule, deletions of code
> nothing calls, and ordinary tests for survivors) · Depends on: runs last,
> after [20](20-opt-in-checks-run-and-are-recorded.md) to
> [32](32-product-transcripts-and-docs-as-tests.md) have grown the suites; W1
> depends on nothing and can land first · Run on: Opus 5.5 at max effort (see
> [Launch prompt](#launch-prompt))

## Why

plans/testing/19 measured what the tests would catch, by mutation, over
sixteen files on 2026-11-02. Two things have happened since. The perf rounds
rewrote much of what it measured and added ten files it never saw. And the
survey measured, for the first time, what the tests run at all.

SQLite treats both as kept numbers: full branch coverage as a standing
requirement, and mutation testing as the check on the coverage. This repo has
the mutation tool and no coverage tool.

### What the survey measured (2026-11-09, HEAD c1540f4)

Line coverage of `bazel test //...`, taken with JaCoCo's agent from the Java
tools Bazel already downloads, attached through `JAVA_TOOL_OPTIONS`, with no
rebuild; every target stayed green under it:

| Scope | Lines run | Branches (raw) |
|---|---|---|
| The engine: everything but `gui/` and `viewer/` | 96.0% (17,508 of 18,244) | 64.2% |
| `gui/` | 42.0% | 34.9% |
| `viewer/` | 22.9% | 15.1% |

- Hand-written tests alone run 94.6% of the engine's lines; the fuzz
  properties and SQL logic tests together 82.2%. 927 engine lines are reached
  by hand-written tests only: `ParquetFooter` (155 of 165), `ParallelDrain`
  (94 of 130), `ParquetWriter` (78 of 252), `Explain` (75 of 106).
- 736 engine lines are never run, and 580 hand-written conditionals have a
  side no test takes. The clusters: malformed-input guards in the hand-written
  decoders (plan [23](23-malformed-parquet.md)), the CSV parser's refills
  (plan [21](21-metamorphic-constants.md)), refusals, and option checks in
  the CLI.
- A JVM that halts dumps nothing, so code run only in the crash tests'
  children (`Faults.Arming.parse`, the `Halt` action) shows as unrun though
  the default suite runs it.

### Findings

1. **Code nothing calls.** Found by coverage and confirmed by search:
   - `VecOps.and`, `VecOps.or` and `readDouble` (`sql/plan/Ops.scala:1044,
     1136, 1413`), superseded by `andInto` and `orInto`;
   - `Funcs.apply`'s COALESCE and IF arms (`Funcs.scala:75-79`);
     `Analyzer.resolveColumn` (`Analyzer.scala:11-15`);
   - `KeyCodec.boxedToLong` (`core/HashKeys.scala:215-221`), whose comment
     cites a join path f175995 removed;
   - in `AggregateExec.scala`: the `LongVector` and `IntVector` cases of the
     double AVG and SUM states (`:1359-1442`, `:1135-1179`), since integers
     go to `IntegerAvgState` and `LongSumState`; `:1842-1844`; the four spill
     overloads at `:2140, 2193, 2258, 2301`;
   - `CsvSplit.scala:229` (`else Quoted`), which its caller rules out;
   - `LongHashMap.getOrInsert` (`HashKeys.scala:631-642`), `encodeFromBatch`,
     `HashPartitioner.shardIdx`, `hashRow` and `hashCell`: called by tests and
     benchmarks only, as references;
   - `putNull`'s replace branch (`HashKeys.scala:659-661`), which no caller
     can reach;
   - `KeyedRows.sameBoxed` and `boxedKey` (`KeyedRows.scala:267-291,
     380-390`): reachable only by a key vector whose class disagrees with its
     type, which `ExprParity` rules out, and whose hash disagrees with the
     typed paths (inferred).
2. **The mutation campaign describes code that is gone.** Against its tree
   (1757963), `src/main` is +8,820 and -2,735 lines in 46 files.
   - Campaign files rewritten since: `SortExec` (+919, -278), `JoinExec`
     (+713, -646), `Ops` (+653, -280), `AggregateExec` (+490, -141),
     `WindowExec` (+301, -368).
   - New since, never sampled: `ColumnChunkReader` (849 lines),
     `ColumnEncoder` (660), `KeyedRows` (403), `CsvByteParser` (373),
     `ParallelDrain` (350), `CsvSplit` (271), `KeyOrder` (172), `PageCodecs`
     (140), `SharedResult` (107), `IndexSort` (85).
   - Older, never sampled: `LogicalBuilder`, `Expr`, `ColumnarBatch` (+555
     since), `UnsupportedClauses`, `ParquetReader`, `PhysicalPlanner`,
     `PlanSql`, `ParquetWriter`, `OutputDirectory`, `TaskDag`, `JobRunRecord`,
     `JobFiles`, `DirectoryJobLoader`, and all of `gui`, `viewer` and `cli`.
   - `DataJob` had the lowest kill rate of the sixteen (2 of 11).
   - No stage ran under `--config=sharded`, since no file was an exchange or
     a scheduler.
3. **The mutator cannot make the perf code's mistakes.** Its eight operators
   (`tools/mutation/Mutator.scala:48-57`) hold no shift or bitwise operator,
   no constant but 0, 1, `true` and `false`, and no swapped argument or
   index. Lines with a shift, a mask or an `arraycopy`, by search: `SortExec`
   36, `ColumnarBatch` 31, `HashKeys` 28, `ColumnEncoder` 14,
   `ColumnChunkReader` 13, `KeyedRows` 10.
4. **A comment names a test that does not exist.**
   `sql/exec/PhysicalPlanner.scala:624` cites `sql/exec:plan_walk_test`; the
   check is `verify_test`.

## What exists now

- `//tools/mutation`: the mutator, the runner (each mutant through Bazel's
  stages in a worktree outside the repo), the ledger `equivalent.tsv`, and
  docs/testing.md's "Mutation testing".
- plans/testing/18's class-file reader and rules R1 to R10, each with an
  allowlist of methods and reasons and a sabotage check.
- The repo's convention that a generator's reach is asserted by a coverage
  guard.

## What to build

### W1. Coverage, as a tool

`//tools/coverage`: runs the default suite (and, on request, a
configuration) under the agent, writes per-file line and branch counts, the
lines never run and the conditionals with a side never taken, each with its
source text, and the same split by tier (hand-written tests; fuzz and SQL
logic tests). The agent and the report classes come from Bazel's own Java
tools, so the build gains no dependency (decision 1). `tools/checks`
(plan [20](20-opt-in-checks-run-and-are-recorded.md)) runs it and writes the
engine's and each package's line figure to the ledger.

### W2. Every unrun line has a disposition

For the engine's unrun lines and never-taken conditionals at this plan's
start (fewer than the 736 and 580 above, if plans 21 to 32 landed): each gets
a test, a deletion, or a line in `tools/coverage/unreached.tsv` giving the
reason no test can reach it (an exhaustive match's fallthrough, a guard
against a state another rule forbids), as the bytecode rules' allowlists do.
A stale line in that file fails, as a stale skip does. From then the nightly
run reports any new unrun line in a changed file.

### W3. Dead code goes (finding 1)

- Each method of finding 1 is deleted, or kept and named in the rule's
  allowlist with the reason (a reference a test compares the engine with
  moves into the test tree).
- A bytecode rule, R11: no method of `src/main` without a caller in
  `src/main`, with an allowlist for entry points, the public library surface
  README documents, and methods a framework calls. Its sabotage check: an
  uncalled private method added to a class fails it.
- Finding 4's comment is corrected.

### W4. The mutator's new operators (finding 3)

- shift: `<<`, `>>` and `>>>` swapped among themselves; a shift's amount off
  by one;
- bitwise: `&` and `|` swapped; `^` to `|`; a mask constant off by one bit;
- index: an array index or a loop bound `+ 1` or `- 1`;
- argument: two adjacent arguments of one type swapped, in a call on one
  line;
- copy: an `arraycopy` or `copyOfRange` length or offset off by one.

Each with fixture sources in `tools/mutation/testdata`, as the eight have.

### W5. The campaign (finding 2)

Over the five rewritten campaign files, the ten new files, and
`LogicalBuilder`, `Expr`, `ColumnarBatch`, `PhysicalPlanner`, `ParquetReader`,
`ParquetWriter`, `TaskDag` and `DataJob` again: the quota a file plan 19 used,
dealt an operator at a time, with a fourth stage under `--config=sharded` for
`ExchangeExec`, `HashPartitioner` and `SharedResult`. Each survivor gets a
test that kills it, a line in `equivalent.tsv`, or an open entry, by plan
19's rules; a survivor that shows a defect is reported and fixed or held.

## Decisions for the user

1. **Where the coverage agent comes from.**
   - (a) The JaCoCo jars inside Bazel's Java tools, found at run time; no
     Maven artifact **(recommended)**: nothing is added to the build, and the
     survey ran this way.
   - (b) `org.jacoco` as a test-only Maven dependency, pinned.
2. **Whether coverage gates anything.**
   - (a) No gate: the ledger keeps the figures, and a round does not close
     while a changed file has an unrun line with no disposition
     **(recommended)**: a percentage invites tests written to move it.
   - (b) A floor per package in the nightly run.
3. **Tests' reference implementations in `src/main`** (`shardIdx`, `hashRow`,
   `encodeFromBatch`, `LongHashMap.getOrInsert`). (a) Move them to the test
   tree, where their only callers are **(recommended)**; (b) keep them, on
   R11's allowlist.

## Decisions taken

Each taken as recommended while the user was away (2026-11-10), not yet
confirmed:

1. **(a)** The coverage agent is the JaCoCo inside Bazel's own Java tools,
   found at run time: `Take.agent` looks for `jacocoagent-<version>.jar` under
   the output base's `remote_java_tools`, of the version the analysis links.
   The analysis links the same JaCoCo (0.8.11) inside Bazel's coverage runner,
   `@bazel_tools//tools/jdk:JacocoCoverage`, which every Bazel has (Claude's
   call within (a): a build edge to Bazel's own tools, no Maven artifact, and
   MODULE.bazel unchanged; reflection would have done the same at run time
   and made the tool's test depend on the output base).
2. **(a)** Coverage gates nothing: the checks' ledger keeps the engine's and
   each package's share in a new `lines` column, and the `coverage` check is
   red only for an item of the engine with no disposition or a stale line of
   `unreached.tsv`, which a round does not close with.
3. **(a)** The tests' references move to the test tree: the row-wise shards
   (`shardIdx`, `hashRow`, `hashCell`) are `exchange_exec_test`'s
   `RowWiseShards`; `encodeFromBatch` goes, a test keying a row by the scratch
   path the operators use (`rowKey` in `hash_keys_test` and
   `keyed_rows_test`); `LongHashMap.getOrInsert` and `getOrInsertNull` go, the
   tests and `KeyCodecBench` getting, then putting. Every benchmark target
   builds (`bazel build //benchmarks/...`).

## Decisions already made

- The mutation tool is hand-rolled; PIT was declined (plan 19, decision 1).
- No kill floor in any gate; a campaign runs at the end of each round (plan
  19, decision 3).
- A survivor believed equivalent is held open by the quarter rule (plan 19).

## Tests

`//tools/coverage:coverage_test` over a recorded execution file and a small
fixture jar; the stale check on `unreached.tsv`; R11 with its sabotage check
in `bytecode_rules_test`; `mutator_test` for the new operators; the tests the
survivors ask for.

## Docs

docs/testing.md (coverage: how it is taken, the figures, the tiers, the halt
caveat, `unreached.tsv`; the campaign's new tables); docs/conventions.md
(R11; an unrun line has a disposition; a reference a test compares against
lives in the test tree); docs/code-map.md (files that shrank); docs/gotchas.md
(what the unrun lines turned out to hide); docs/extending.md (a new mutation
operator: its fixture).

## Risks

- Scala compiles a pattern match, a `lazy val` and a case class into branches
  and methods no source line shows; the report keeps raw branch counts beside
  the hand-written conditionals so nobody chases generated code.
- R11 can flag a method reached only by reflection or by a string name;
  the allowlist says why, and the sabotage check keeps the rule honest.
- A campaign is a day of machine time and needs the machine quiet: run it
  through `tools/checks`, alone, with free disk checked first.

## Launch prompt

Start the session on Opus 5.5 at max effort:

```bash
claude --model claude-opus-5-5 --effort max
```

In a session already open, `/model` to Opus 5.5 and `/effort max` do the same.
Then paste:

```
Read plans/testing/33-coverage-and-mutation-again.md and implement it
end-to-end. It is the round's last plan: W1 may land early, W2 to W5 after the
others.

Run on Opus 5.5 at max effort. Any agent you spawn for this plan runs on
Opus 5.5 at max effort too (the Agent tool's model "opus", effort "max").
Follow CLAUDE.md's required workflow for every commit: bazel test //... green,
the jaffle-shop example 15/15 with every validation passing, and every stale
doc updated in the same commit. One commit per workstream, and one a file for
W5's survivors, as plan 19 did.

Before editing, run ListAgents and git status: if another session has
uncommitted work here, develop in a scratch git worktree outside the repo
(memory note concurrent-sessions-worktree). The campaign runs in a worktree
outside the repo with its own output base: check free disk first, run nothing
else, and expunge the output base when done.

Stop and ask before: any of the three decisions the user has not taken,
deleting a method that anything outside src/main documents as public, a
survivor that shows a defect whose fix is a choice of semantics, or adding
any dependency.

Report: the coverage table at the start and end, the count of lines given a
test, deleted, and listed as unreachable, R11's allowlist, and the campaign's
tables per file and per operator with every survivor's disposition.
```

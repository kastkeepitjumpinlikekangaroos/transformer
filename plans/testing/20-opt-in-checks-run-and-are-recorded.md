# Plan 20: the opt-in checks run, and leave a record

> Status: **not started** · from the 2026-11-09 test survey, category 1 of 11
> (what runs, and when) · Effort: 3-4 days · Risk: low (one small engine fix; the
> rest is a tool, a ledger and BUILD changes) · Depends on: none; land first,
> every later plan records its runs in this plan's ledger · Run on: Opus 5.5 at
> max effort (see [Launch prompt](#launch-prompt))

## Why

The repo's strongest checks are the ones `bazel test //...` leaves out: nine
whole-suite configurations, eighteen campaign targets, the mutation tool and
the perf guards. Each runs when someone remembers it. Nothing records that one
ran, at which commit, or with which seeds, and there is no CI configuration
(`.github` does not exist; `origin` is on GitHub).

### What the survey measured (2026-11-09, HEAD c1540f4)

Every configuration was run once over the whole suite, one Bazel command at a
time, on the 8-core machine while another project's build ran beside it (load
average 75 to 128):

| config | result |
|---|---|
| `leaks`, `sharded`, `batch2` | 99 of 99 |
| `batch1` | 82 of 99: seventeen targets fail, every one on finding 1 (its message 1,697 times in the log) |
| `verify` | 98 of 99: `metamorphic_fuzz_test` timed out at 300 s, still printing its guards |
| `serial` | 98 of 99: two of `slt_test`'s four shards timed out at 300 s; `metamorphic_fuzz_test` passed in 290 s |
| `zone` | 96 of 99: `metamorphic_fuzz_test`, `mode_differential_fuzz_test` and one `slt_test` shard timed out |
| `hashzero` | 97 of 99: `metamorphic_fuzz_test` timed out at 300 s, and `spill_stress_test` at its 900 s limit |
| `chaos` (seed 1) | 97 of 99: `metamorphic_fuzz_test` and one `slt_test` shard timed out at 300 s |
| default, run last | 99 of 99, with `metamorphic_fuzz_test` at 291 s, `slt_test` at 253 s and `mode_differential_fuzz_test` at 242 s of their 300 s |

No timeout was an assertion failure. Two were rerun alone, still beside the
other project's build: `metamorphic_fuzz_test` under `verify` passed in 145 s,
and `slt_test` under `serial` in 257 s, its slowest shard within 43 s of the
limit with nothing of this repo's beside it. So the timeouts are slow targets
on a busy machine, and the default suite itself came within 9 s of one.
`spill_stress_test` under `hashzero` ran past its fifteen minutes beside the
suite and passed alone in 370 s, where docs/testing.md gives it two minutes
alone and five beside the suite. Whether that is the other build's load or a
slowdown since plans/perf/16 rewrote the join's and the window's key tables
is not settled; W1 measures it on a quiet machine.

Two campaign blocks at fresh seeds, each filtered to its properties, were
green at c1540f4: `sort_parity`, seeds 910000 to 929999 (245 s), and
`metamorphic`'s ten properties, seeds 910000 to 911499 (196 s).

### Findings

1. **Every window query fails at a batch capacity of 1.**
   `WindowExec.MaxChunks` is `1 << (31 - SortRun.Shift)`
   (`sql/exec/WindowExec.scala:675`). `SortRun.Shift` is the bits a row's index
   takes in a chunk of `transformer.batch_capacity` rows
   (`sql/exec/SortExec.scala:784-787`), 0 when the capacity is 1, so the limit
   is `1 << 31`, `Int.MinValue`, and the check at `WindowExec.scala:309` throws
   for any input: `a window holds at most -2147483648 chunks of rows a
   partition`. Capacities 2 and 3 and the default answer. Introduced by b0f1742
   (2026-11-08), which lists the default suite, jaffle and polymarket in its
   message and no configuration. Reproduced with the built jar:

   ```
   java -Dtransformer.batch_capacity=1 -jar bazel-bin/transformer_deploy.jar query \
     "SELECT id, ROW_NUMBER() OVER (ORDER BY id) AS rn FROM c" --table c=c.csv
   ```

   `Settings` accepts the value, README's Settings table documents it, and
   `--config=batch1` exists to run it.
2. **Two engine commits landed with no test.** 4b779af (a top-n's first-key
   pass, `SortRun.notAfter`) and 276a0e3 (a sort's `firstKey`) changed 305
   lines of `SortExec.scala` and `WindowExec.scala` and no file under
   `src/test`. No `sort_parity` campaign was recorded after either until the
   survey's block above. CLAUDE.md's rule that a change lands with a test is
   held by nothing.
3. **The default seeds never change.** `Props.DefaultBaseSeed` is 0
   (`fuzz/Props.scala:34`), so every default run draws the seeds the last one
   drew. A seed a campaign finds is distilled by hand into a regression; no
   file of failing seeds is replayed.
4. **Campaign and configuration runs live in prose.** plans/perf/16 records
   campaigns for four of its twenty commits and names no whole-suite
   configuration. Since the round-3 merge there is no recorded run of
   `verify`, `leaks`, `chaos`, `zone`, `serial` or `batch2`, no `metamorphic`,
   `eet`, `join_truth`, `plan_roundtrip`, `sort_parity` or DAG campaign at
   perf 16's commits, and no mutation campaign, which plan 19's decision 3
   says runs at the end of each round.
5. **Three targets sit near their time limit** (the table above), so a
   whole-suite configuration that slows every query, or a busy machine, turns
   them red for a reason that is not a defect.
6. **No example runs under `bazel test //...`.** The jaffle-shop job, the
   largest realistic one, runs only in the `perf`-tagged
   `bench:jaffle_regression_test` and by hand, so it never meets `batch1`,
   `sharded`, `hashzero`, `verify`, `leaks` or `chaos`.
7. **The spill-on performance guard does not spill.** `DataJob.forceSpill` is a
   `val` read when the object loads (`job/DataJob.scala:1094`).
   `JaffleRegressionTest` sets the property inside each test method
   (`bench/JaffleRegressionTest.scala:89`), and JUnit runs
   `jaffleRegressionGuardSpillOff` first, so `...SpillOn` runs unspilled and is
   compared with the spill baseline, which an unspilled run beats. Read in the
   code, not run.
8. **A window that fails leaves its spill directory.** Under `batch1`,
   `spill_stress_test` reported `spill directories left` in seven tests after
   its window test threw finding 1's error. Seen in the log, not isolated;
   plan [26](26-io-faults-and-small-heaps.md) owns the failure paths and
   fixes it there.

## What exists now

- `.bazelrc`: `batch1`, `batch2`, `sharded`, `serial`, `zone`, `hashzero`,
  `verify`, `leaks`, `chaos`, each a `JAVA_TOOL_OPTIONS` for every test JVM.
- `fuzz/BUILD.bazel`: a `*_fuzz_test` at a default budget and a `fuzz`-tagged
  `*_fuzz_campaign` per property, read through `FUZZ_SEED` / `FUZZ_SEEDS`
  (`Props.baseSeed`, `Props.seedCount`).
- `//tools/mutation`: the mutator, its runner, and `BuildEvents.scala`, which
  reads a Bazel run's per-target outcomes from its build event file.
- docs/testing.md "Whole-suite configurations" and "Property-based testing":
  the commands, and the rule that each configuration must be green, with a
  test that needs the default saying so through `assumeTrue`.

## What to build

### W1. Every configuration green at HEAD (findings 1 and 5)

- `WindowExec.MaxChunks` holds for every legal capacity: computed so that a
  shift of 0 gives the largest count an `Int` name can tell apart, not a
  negative one. Check the same arithmetic in `SortRun.MaxRows` and
  `TopNExec.SlotShift` at capacities 1, 2 and 3. Unit test: the limit at shifts
  0, 1 and 13.
- The window tests run at capacity 1 in the default suite: a target of the
  existing window test classes with `jvm_flags =
  ["-Dtransformer.batch_capacity=1"]`, as the `sharded_*` targets carry their
  gates, since the capacity is read once a JVM. It fails at c1540f4.
- Then run all nine configurations, one at a time, with nothing else building.
  A red target is fixed, or says with `assumeTrue` and a reason what only the
  default gives it, per docs/testing.md's rule. Record each run in W3's ledger.

Done when the nine are green at one commit on a quiet machine, and the default
suite fails if finding 1 returns.

### W2. One command runs the opt-in checks

`//tools/checks`, a `scala_binary` beside `//tools/mutation`, reusing its
`BuildEvents` reader for per-target outcomes and times rather than parsing the
terminal. Subcommands:

- `run <check>...`: `default`, a configuration's name, `campaign:<property>`,
  `examples` (jaffle, and polymarket when its data is present), `all`. One
  Bazel command at a time; nothing else may build in the tree meanwhile.
- `nightly`: `default`, every configuration, every campaign at W4's seed of
  the day and a budget that fits the night, `examples`.
- `status`: for each check, the last commit it ran green at, and how many
  commits touching `src/main` have landed since; and the commits since a given
  ref that touch `src/main` and no file under `src/test` (finding 2), as a
  report, not a gate.

### W3. The ledger

`tools/checks/ledger.tsv`, appended by W2 and committed: the UTC time, the
commit, whether the tree was dirty, the check, the base seed and seed count for
a campaign, the outcome (green, or the red targets), the seconds, and the
slowest target with its share of its timeout. docs/conventions.md gains the
rule: a round does not close until `tools/checks status` shows every check
green at the round's last commit.

### W4. Seeds rotate at night, and a failing seed is replayed

- `nightly` passes each campaign a base seed made from the date, recorded in
  the ledger, so no two nights draw the same block.
- A property that fails in a campaign has its seed appended to
  `src/test/scala/com/transformer/fuzz/regressions.seeds` (property name and
  seed). `Props.forAll` replays its property's seeds from that file before its
  fixed block, in every run. A seed is removed only with the commit that
  distils it into a named regression test.
- The default run's own block stays fixed (decision 2).

### W5. No target near its limit (finding 5)

Measure every target alone, in the default configuration and under `verify`
and `serial`. A target over half its timeout is split: the coverage guards of
`metamorphic_fuzz_test` and `mode_differential_fuzz_test`, which generate
4,000 to 20,000 seeds each and run no query, move to a `*_guards_test`
beside the properties; `slt_test` takes more shards or one target a corpus.
The ledger's last column keeps the measure in view.

### W6. The examples are tests (finding 6)

`//examples/jaffle_shop:jaffle_shop_test` runs the job directory into the
test's temporary directory and asserts what CLAUDE.md's gate reads by eye:
15 of 15 tasks Succeeded, every validation passing. It runs in the default
suite, so under every configuration. `examples/directory_app` gets the same.
CLAUDE.md's step 2 then names the test, and the by-hand run stays for the
deploy jar.

### W7. The spill-on guard spills (finding 7)

`jaffle_regression_test` becomes two targets, each JVM started with its own
`transformer.macro.force_spill`, and the spill-on one asserts that an operator
spilled (a spill counter above zero), so it cannot compare an unspilled run
again.

### W8. A remote gate (decision 1)

If taken: `.github/workflows/test.yml` runs `bazel test //...` and the three
cheapest configurations on a push.

## Decisions for the user

1. **Where the schedule lives.**
   - (a) On this machine: a documented `launchd` or `cron` entry runs
     `tools/checks nightly`, and the ledger is committed with a round's last
     commit **(recommended)**: the campaigns and `batch1` want the 8 cores, and
     polymarket wants its data.
   - (b) GitHub Actions for `bazel test //...` and the cheap configurations on
     every push, the heavy checks still local.
   - (c) Both.
2. **Fresh seeds in the default run.**
   - (a) No: the default block stays fixed, the night rotates, and a failing
     seed joins the replay file **(recommended)**: a gate that cannot be rerun
     to the same state is not a gate.
   - (b) Yes: every `bazel test //...` draws a fresh block, printing its base.
3. **Where the ledger is kept.** (a) In the repo, `tools/checks/ledger.tsv`
   **(recommended)**: a reviewer sees what ran before a commit; (b) outside it.
4. **A target near its limit.** (a) Split it **(recommended)**; (b) give it
   `timeout = "long"`, which hides a hang for fifteen minutes.

## Decisions already made

- `chaos` stays out of the default suite (plan 17, decision 5), and a mutation
  kill floor stays out of any gate (plan 19, decision 3).
- A configuration is green or a test says why it needs the default
  (docs/testing.md, "Whole-suite configurations").
- Campaign blocks on this machine run a few JVMs at a time with nothing else
  building; disk is checked first (docs/testing.md, "Property-based testing").

## Tests

The window target at capacity 1 and the limit's unit test (W1);
`//tools/checks:checks_test` over a recorded build event file and a scratch
ledger (W2, W3); a `Props` test that a seed in the replay file runs before the
fixed block and that a property with no line runs unchanged (W4);
`jaffle_shop_test` and `directory_app_test` (W6); the two perf targets (W7,
still `perf`-tagged). Each engine fix lands with a test that fails at its base
commit, checked in a worktree.

## Docs

CLAUDE.md (step 2 names the jaffle test; the round-closing rule);
docs/testing.md (the runner, the ledger, the replay file, the split targets,
each configuration's last measured time, the examples as tests);
docs/conventions.md (a round closes on a green `status`; a failing seed is
kept until distilled); docs/gotchas.md (finding 1 and what `batch1` would have
said; the perf guard); docs/extending.md (adding a check to the runner);
README.md only if the Settings table's wording on `batch_capacity` changes.

## Risks

- A ledger that is appended by hand rots; only the runner writes it.
- The replay file grows: each line is a failing case rerun in every default
  run, so a seed is distilled and removed, not kept for ever.
- Splitting a fuzz target changes what a seed budget means for its guards;
  re-measure each guard's bound after the split (memory note
  `fuzzer-generator-gates`).
- A remote gate on smaller runners will hit the same three time limits first.

## Launch prompt

Start the session on Opus 5.5 at max effort:

```bash
claude --model claude-opus-5-5 --effort max
```

In a session already open, `/model` to Opus 5.5 and `/effort max` do the same.
Then paste:

```
Read plans/testing/20-opt-in-checks-run-and-are-recorded.md and implement it
end-to-end.

Run on Opus 5.5 at max effort. Any agent you spawn for this plan runs on
Opus 5.5 at max effort too (the Agent tool's model "opus", effort "max").
Follow CLAUDE.md's required workflow for every commit: bazel test //... green,
the jaffle-shop example 15/15 with every validation passing, and every stale
doc updated in the same commit. One commit per workstream; W1's engine fix
lands first, with a test that fails at its base commit, checked in a worktree.

Before editing, run ListAgents and git status: if another session has
uncommitted work here, develop in a scratch git worktree outside the repo
(memory note concurrent-sessions-worktree) and copy back after comparing
against a base snapshot. Run every whole-suite configuration alone, with
nothing else building, and check free disk first.

Stop and ask before: any of the four decisions the user has not taken, adding
a CI workflow or a scheduled job on this machine, changing what a documented
setting accepts, or raising a timeout rather than splitting a target.

Report: each configuration's result and time at the final commit, each
target's time alone before and after W5, the ledger's first lines, and every
finding before and after.
```

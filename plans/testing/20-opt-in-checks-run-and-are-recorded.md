# Plan 20: the opt-in checks run, and leave a record

> Status: **done** 2026-11-10 on `testing-round-4`: 2d6c88c W1, c0b853b W2
> and W3, bd16778 W4, 0a4718c W6, 392d062 W7, db0f95b a W2 fix, 9888829,
> 4bb3d89 and 397f49e W5, 673fef0 and b01ff36 the two defects the first night
> found, and the ledger with this file; see [Outcome](#outcome). The four
> decisions taken as recommended while the user was away (2026-11-10), not yet
> confirmed; W8 not done (decision 1 (a)); every configuration and the
> examples green at b01ff36, and at 4bb3d89 under `tools/checks/checks
> nightly` with all sixteen campaigns, two of which found the defects;
> CLAUDE.md's two edits and fewer test JVMs at once left for the user · from
> the 2026-11-09 test survey, category 1 of 11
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

1. **Where the schedule lives.** *Taken as recommended while the user was
   away (2026-11-10), not yet confirmed: (a). `tools/checks/nightly.plist` is a
   launchd template and docs/testing.md gives the crontab line; neither is
   installed on this machine, and W8 is not done.*
   - (a) On this machine: a documented `launchd` or `cron` entry runs
     `tools/checks nightly`, and the ledger is committed with a round's last
     commit **(recommended)**: the campaigns and `batch1` want the 8 cores, and
     polymarket wants its data.
   - (b) GitHub Actions for `bazel test //...` and the cheap configurations on
     every push, the heavy checks still local.
   - (c) Both.
2. **Fresh seeds in the default run.** *Taken as recommended while the user
   was away (2026-11-10), not yet confirmed: (a).*
   - (a) No: the default block stays fixed, the night rotates, and a failing
     seed joins the replay file **(recommended)**: a gate that cannot be rerun
     to the same state is not a gate.
   - (b) Yes: every `bazel test //...` draws a fresh block, printing its base.
3. **Where the ledger is kept.** (a) In the repo, `tools/checks/ledger.tsv`
   **(recommended)**: a reviewer sees what ran before a commit; (b) outside it.
   *Taken as recommended while the user was away (2026-11-10), not yet
   confirmed: (a).*
4. **A target near its limit.** (a) Split it **(recommended)**; (b) give it
   `timeout = "long"`, which hides a hang for fifteen minutes. *Taken as
   recommended while the user was away (2026-11-10), not yet confirmed: (a);
   no timeout was raised.*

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

## Outcome

Done 2026-11-10 on `testing-round-4`, from 93b537d, one commit a workstream,
each with `bazel test //...` green and jaffle-shop 15 of 15 at it (each tested
as committed, the later workstreams' changes stashed):

| commit | workstream | what is now true |
|---|---|---|
| 2d6c88c | W1 | A window holds its rows at a batch capacity of 1 (`WindowExec.maxChunks`: the largest `Int` at a shift of 0), and `sql/exec:window_exec_batch1_test` runs the window tests at that capacity in the default suite; it failed 14 of 14 tests at the base, checked in place before the fix was written |
| c0b853b | W2, W3 | `tools/checks/checks run`, `nightly`, `status` and `list`, and the ledger `tools/checks/ledger.tsv` the runner alone appends to; `//tools/mutation:build_events` shared; `nightly.plist`, a launchd template nothing installs |
| bd16778 | W4 | `fuzz/regressions.seeds`, replayed by `Props.forAll` before each property's block in every run; the runner adds what a failing campaign reports |
| 0a4718c | W6 | `//examples/jaffle_shop:jaffle_shop_test` and `//examples/directory_app:directory_app_test` in the default suite |
| 392d062 | W7 | `bench:jaffle_regression_test` and `bench:jaffle_spill_regression_test`, each JVM with its own settings, the spill-on one failing an unspilled iteration; both baselines captured again; the macro bench's `bazel run` capture fixed |
| db0f95b | W2 | A configuration's build step leaves `--config=` out, which `bazel build` refused |
| 9888829 | W5 | `metamorphic_fuzz_test` and `mode_differential_fuzz_test` two shards each |
| 4bb3d89 | W5 | `slt_test` eight shards; docs/testing.md's every shard setting measured |
| 397f49e | W5 | `SortExecTest.aKeyThatReadsRandIsReadOnceARow` skips `hashzero` (`assumeTrue`), 167 s of its target's 300 there |
| 673fef0 | the first night | the printer keeps `-(9223372036854775808)` a DECIMAL (`plan-roundtrip-text`, seed 20261110026533, distilled) |
| b01ff36 | the first night | the forced-plan oracle takes a failure on the data as the plan is made for the query's own (`forced-strategies`, seed 20261110027679, distilled) |

### Findings, before and after

1. **Every window failed at a batch capacity of 1.** Before: reproduced with
   the jar (`ROW_NUMBER() OVER (ORDER BY id)` at capacity 1), and the new
   `window_exec_batch1_test` failed all 14 of its tests at the base. After:
   fixed (2d6c88c); the jar answers at capacities 1, 2 and 3; `batch1` green.
   Seventeen targets had failed on it under `batch1`; with the fix the whole
   suite passed there (100 of 100, 4 min 42 s, before the runner existed).
2. **Engine commits with no test.** `tools/checks/checks status --since
   b0f1742` lists exactly 4b779af and 276a0e3 (a report, not a gate).
3. **The default seeds never change.** Unchanged on purpose (decision 2): the
   default block stays at base 0; a night draws its own block (the seed of the
   day), and a failing seed joins `fuzz/regressions.seeds`, which every run
   replays first. Seen end to end with a planted defect.
4. **Runs lived in prose.** Every run since c0b853b is a line of
   `tools/checks/ledger.tsv`; the nightly at 4bb3d89 recorded every
   configuration, the examples and every campaign.
5. **Targets near their limit.** Alone (W5's measure), none: at most 22% of
   the timeout before and after W5, the survey's alone numbers having been
   taken beside another build. The parallel suite is where they near it: eight
   test JVMs at once, so a test whose queries use every core alone gets about
   one and takes three to five and a half times its time alone, by what runs
   beside it. Unsharded, `metamorphic_fuzz_test` and
   `mode_differential_fuzz_test` took 55% of their limit in the default
   configuration on a quiet machine; two shards each brought them to 39-45%,
   and `slt_test` eight shards (from four, its worst shard at 58% in the
   night's default run). Finer shards cost more than they save (each JVM warms
   the JIT again: four settings up to nineteen JVMs, 271 to 321 s against
   238, the worst target still 40-58%). At b01ff36 the worst target of each
   configuration ran at 40 to 69% of its limit, every configuration green: a
   single vendored script sets `slt_test`'s worst shard under `batch1`
   (`tpch/tpch.test`, 151 s of the shard's 207) and under `serial`
   (`postgres/window.test`, 160 s at 4bb3d89), which no shard splits, and
   `metamorphic_fuzz_test`'s heavy shard ran 60% under `chaos`. Two tests that
   depend on the default hash for their time skip `hashzero` with
   `assumeTrue` (`jaffle_shop_test`, and `sort_exec_test`'s RAND()-key test,
   397f49e). Four test JVMs at once (`--local_test_jobs=4`) kept every target
   under 30% in the default configuration at the same wall time (268 s):
   held for the user, as it is not one of decision 4's options and changes
   every run of the suite.
6. **No example ran under `bazel test //...`.** `//examples/jaffle_shop:jaffle_shop_test`
   and `//examples/directory_app:directory_app_test` (0a4718c), green under
   every configuration; jaffle skips `hashzero` with `assumeTrue` (286 s of its
   300 there, every hash map a scan per lookup on one core).
7. **The spill-on guard ran unspilled.** Reproduced by running: the old test's
   spill-on iterations printed the property `true` and `DataJob.forceSpill`
   `false`; the May spill baseline had every spill counter at 0. After: two
   targets, the spill-on one failing an unspilled iteration (jaffle's hash
   joins spill with spill on); both baselines captured again (392d062).
8. **A failing window leaves its spill directory.** Isolated at the base in
   `window_exec_batch1_test`: the first spilling window that threw left its
   directory, which every later test's check reported (7 of the 21 failures).
   Left to plans/testing/26, which owns the failure paths.

Found on the way, fixed: the macro bench's documented `bazel run` capture failed
in the runner's runfiles directory (`Unable to access jarfile
bazel-bin/examples/jaffle_shop/jaffle_shop_deploy.jar`; it resolves its paths
against `BUILD_WORKING_DIRECTORY` now, 392d062); the runner's own build step
refused `--config=<name>`, which `.bazelrc` defines for `bazel test` alone
(db0f95b).

### Each configuration at the final commit (b01ff36)

`tools/checks/checks run default batch1 batch2 sharded serial zone hashzero
verify leaks chaos examples campaign:plan_roundtrip campaign:forced_plan`, on the
quiet 8-core machine, every check its own Bazel command, uncached:

| check | tree | outcome | seconds | the target nearest its timeout |
|---|---|---|---:|---|
| `default` | clean | green | 274 | fuzz:mode_differential_fuzz_test 135/300s 45% |
| `batch1` | clean | green | 323 | slt:slt_test 207/300s 69% |
| `batch2` | clean | green | 284 | slt:slt_test 125/300s 42% |
| `sharded` | clean | green | 300 | fuzz:mode_differential_fuzz_test 156/300s 52% |
| `serial` | clean | green | 283 | slt:slt_test 174/300s 58% |
| `zone` | clean | green | 279 | fuzz:metamorphic_fuzz_test 146/300s 49% |
| `hashzero` | clean | green | 364 | fuzz:mode_differential_fuzz_test 121/300s 40% |
| `verify` | clean | green | 277 | fuzz:frontend_fuzz_test 134/300s 45% |
| `leaks` | clean | green | 279 | fuzz:mode_differential_fuzz_test 134/300s 45% |
| `chaos (seed 1)` | clean | green | 315 | fuzz:metamorphic_fuzz_test 180/300s 60% |
| `examples` | clean | green | 22 | polymarket 19/1800s 1% |
| `campaign:plan_roundtrip (seed 20261110000000, 30,000 seeds)` | clean | green | 501 | fuzz:plan_roundtrip_fuzz_campaign 501/3600s 14% |
| `campaign:forced_plan (seed 20261110000000, 40,000 seeds)` | clean | green | 566 | fuzz:forced_plan_fuzz_campaign 567/3600s 16% |

### The first night (`tools/checks/checks nightly`, at 4bb3d89)

The suite, every configuration (chaos at the date's seed), the examples, and
every campaign at seed 20261110000000 with its nightly count, 3 h 14 min. A
campaign's failing seed went into the replay file as the runner says, so the
rows after the first failure are a dirty tree's:

| check | tree | outcome | seconds | the target nearest its timeout |
|---|---|---|---:|---|
| `default` | clean | green | 268 | fuzz:mode_differential_fuzz_test 123/300s 41% |
| `batch1` | clean | green | 326 | slt:slt_test 191/300s 64% |
| `batch2` | clean | green | 293 | slt:slt_test 137/300s 46% |
| `sharded` | clean | green | 278 | fuzz:mode_differential_fuzz_test 129/300s 43% |
| `serial` | clean | green | 297 | slt:slt_test 220/300s 73% |
| `zone` | clean | green | 287 | fuzz:metamorphic_fuzz_test 163/300s 54% |
| `hashzero` | clean | green | 370 | sql/exec:sort_exec_test 169/300s 56% |
| `verify` | clean | green | 272 | fuzz:metamorphic_fuzz_test 145/300s 48% |
| `leaks` | clean | green | 283 | fuzz:mode_differential_fuzz_test 139/300s 46% |
| `chaos (seed 20261110)` | clean | green | 311 | slt:slt_test 155/300s 52% |
| `examples` | clean | green | 21 | polymarket 17/1800s 1% |
| `campaign:expr_parity (seed 20261110000000, 900,000 seeds)` | clean | green | 425 | fuzz:expr_parity_fuzz_campaign 426/3600s 12% |
| `campaign:sort_parity (seed 20261110000000, 120,000 seeds)` | clean | green | 547 | fuzz:sort_parity_fuzz_campaign 548/3600s 15% |
| `campaign:mode_differential (seed 20261110000000, 12,000 seeds)` | clean | green | 546 | fuzz:mode_differential_fuzz_campaign 546/3600s 15% |
| `campaign:plan_roundtrip (seed 20261110000000, 30,000 seeds)` | clean | red fuzz:plan_roundtrip_fuzz_campaign=FAILED | 483 | fuzz:plan_roundtrip_fuzz_campaign 484/3600s 13% |
| `campaign:eet (seed 20261110000000, 15,000 seeds)` | dirty | green | 529 | fuzz:eet_fuzz_campaign 529/3600s 15% |
| `campaign:forced_plan (seed 20261110000000, 40,000 seeds)` | dirty | red fuzz:forced_plan_fuzz_campaign=FAILED | 437 | fuzz:forced_plan_fuzz_campaign 437/3600s 12% |
| `campaign:join_truth (seed 20261110000000, 360,000 seeds)` | dirty | green | 588 | fuzz:join_truth_fuzz_campaign 589/3600s 16% |
| `campaign:metamorphic (seed 20261110000000, 25,000 seeds)` | dirty | green | 531 | fuzz:metamorphic_fuzz_campaign 531/3600s 15% |
| `campaign:sharded_mode (seed 20261110000000, 30,000 seeds)` | dirty | green | 553 | fuzz:sharded_mode_fuzz_campaign 554/3600s 15% |
| `campaign:frontend (seed 20261110000000, 150,000 seeds)` | dirty | green | 545 | fuzz:frontend_fuzz_campaign 545/3600s 15% |
| `campaign:parquet (seed 20261110000000, 15,000 seeds)` | dirty | green | 607 | fuzz:parquet_fuzz_campaign 607/3600s 17% |
| `campaign:csv (seed 20261110000000, 120,000 seeds)` | dirty | green | 562 | fuzz:csv_fuzz_campaign 562/3600s 16% |
| `campaign:dag_scheduler (seed 20261110000000, 24,000 seeds)` | dirty | green | 561 | fuzz:dag_scheduler_fuzz_campaign 561/3600s 16% |
| `campaign:sharded_dag_scheduler (seed 20261110000000, 24,000 seeds)` | dirty | green | 568 | fuzz:sharded_dag_scheduler_fuzz_campaign 569/3600s 16% |
| `campaign:starved_dag_scheduler (seed 20261110000000, 24,000 seeds)` | dirty | green | 558 | fuzz:starved_dag_scheduler_fuzz_campaign 558/3600s 16% |
| `campaign:dag_crash (seed 20261110000000, 1,300 seeds)` | dirty | green | 598 | fuzz:dag_crash_fuzz_campaign 599/3600s 17% |

### Each target alone, before and after W5

`tools/checks/checks run default verify serial --alone`, one test at a time,
at 392d062 (before) and 9888829 (after W5's first commit; `slt_test` was still
four shards there, and is eight since 4bb3d89, not measured alone). Seconds,
a sharded target's slowest shard; every other target took at most 13 s alone
in every configuration, and none passed 22% of its timeout:

| target | default before | after | verify before | after | serial before | after |
|---|---:|---:|---:|---:|---:|---:|
| `fuzz:mode_differential_fuzz_test` | 61 | 40 | 60 | 41 | 60 | 39 |
| `slt:slt_test` | 40 | 41 | 41 | 41 | 65 | 66 |
| `fuzz:metamorphic_fuzz_test` | 37 | 30 | 38 | 30 | 37 | 30 |
| `fuzz:eet_fuzz_test` | 29 | 29 | 30 | 30 | 30 | 30 |
| `fuzz:frontend_fuzz_test` | 23 | 23 | 22 | 23 | 22 | 22 |
| `fuzz:expr_parity_fuzz_test` | 16 | 16 | 16 | 17 | 17 | 16 |
| `fuzz:forced_plan_fuzz_test` | 15 | 14 | 14 | 14 | 15 | 14 |
| `fuzz:parquet_fuzz_test` | 15 | 15 | 15 | 15 | 15 | 15 |
| `sql/exec:streaming_join_test` | 12 | 12 | 12 | 12 | 13 | 12 |
| `sql/exec:sql_engine_test` | 11 | 11 | 11 | 11 | 11 | 11 |
| `fuzz:plan_roundtrip_fuzz_test` | 11 | 10 | 11 | 11 | 11 | 11 |
| `fuzz:sharded_forced_plan_fuzz_test` | 10 | 10 | 10 | 10 | 11 | 11 |

### The ledger's first lines

```
utc	commit	tree	check	seed	seeds	jobs	outcome	seconds	slowest
2026-11-10T14:05:02Z	392d062f3555b868116f6792c08c2a19c85b8ece	clean	default	-	-	1	green	482	//src/test/scala/com/transformer/fuzz:mode_differential_fuzz_test 61/300s 20%
2026-11-10T14:13:10Z	392d062f3555b868116f6792c08c2a19c85b8ece	clean	verify	-	-	1	green	487	//src/test/scala/com/transformer/fuzz:mode_differential_fuzz_test 60/300s 20%
2026-11-10T14:22:02Z	392d062f3555b868116f6792c08c2a19c85b8ece	clean	serial	-	-	1	green	532	//src/test/scala/com/transformer/slt:slt_test 65/300s 22%
2026-11-10T15:01:49Z	988882929410a6597d87c4d5e20a2f246e293ce2	clean	default	-	-	1	green	490	//src/test/scala/com/transformer/slt:slt_test 41/300s 14%
```

### Calls made here, not the plan's

- **The split is by shards, not a `*_guards_test`.** The plan read the two
  classes' coverage guards as running no query; the costly ones do, and alone
  the classes take 37 and 61 s, far under half their limit. What nears it is
  the parallel suite, where a guard whose queries use every core alone gets
  about one. Bazel's `shard_count` splits a class's methods between JVMs with no
  code moved and every seed block, so every guard's bound, unchanged; moving
  the guards into a class of their own would have left the guards' JVM with
  most of the work.
- **`status`'s "green at HEAD"**: nothing changed since the check's green run
  but `plans/`, `site/`, the ledger and Markdown no test reads (every `*.md`
  but README.md and docs/gotchas.md, which the root BUILD exports as test
  data; `checks_test` holds the list to the exports). So a round's last commit
  can carry the ledger, the plan and the docs' numbers.
- **The ledger's columns** add `jobs` (`1` under `--alone`) to the plan's, and
  `slowest` is the target with the largest share of its timeout, not the
  longest.
- **Two tests skip `hashzero`** with `assumeTrue` and the reason, their time
  being the default hash's: `jaffle_shop_test` (286 s of 300 there) and
  `SortExecTest.aKeyThatReadsRandIsReadOnceARow` (167 s of 300), which
  docs/testing.md's rule for a configuration asks.
- **The first night's two defects were fixed here**, not held: the printer's
  is no choice of semantics (the binder's reading stays; the printer now
  writes what binds back to it), and the oracle's is a test's.
- **One campaign a target** (16): `fuzzKeyEquality`, which costs about what the
  class's other properties do a seed now, needs no campaign of its own.
- **The spill-on guard has no threshold of its own**: with spill on, jaffle's
  hash joins spill today, so the plan's assertion holds at the default
  threshold, and the macro bench needs no new flag. (The May baseline spilled
  nothing because the engine then did not.)
- **CLAUDE.md is not edited.** The plan's Docs list two CLAUDE.md changes, and
  a subagent does not edit CLAUDE.md on an agent's instruction. Left for the
  user, suggested: in step 2, after the deploy-jar commands, "The default suite
  runs the same job as `//examples/jaffle_shop:jaffle_shop_test` (15/15
  Succeeded, every validation passing, each table's rows); the run by hand
  stays for the deploy jar." and, under "Required workflow", "A round of work
  closes only when `tools/checks/checks status` shows every check green at the
  round's last commit (docs/conventions.md)." docs/testing.md's copy of the
  workflow names the test already.

### Left undone

- W8, a remote gate: decision 1 (a) puts the schedule on this machine.
- The launchd entry is written (`tools/checks/nightly.plist`) and documented,
  not installed.
- Fewer test JVMs at once (`--local_test_jobs=4` in `.bazelrc`), which kept
  every target under 30% of its limit at the same wall time: held for the
  user. Without it the parallel suite runs its worst target at 40 to 69% of the
  limit under the configurations (finding 5), green on a quiet machine, and a
  busy machine can still turn one red for no defect.
- Finding 8, a failing window's spill directory: plans/testing/26.

### How a later plan records its runs

`tools/checks/checks run <check>...` (for example `tools/checks/checks run
batch1 campaign:metamorphic`, or `run all`) appends a line a check to
`tools/checks/ledger.tsv`, which the plan commits with its own commits.
`tools/checks/checks status [--since <ref>]` prints, for each of the 27 checks
(default, nine configurations, examples, sixteen campaigns), whether it is
green at HEAD, its last green commit on a clean tree, the commits touching
`src/main` since and its last run, then the commits since `<ref>` that touch
`src/main` and no file under `src/test`.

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

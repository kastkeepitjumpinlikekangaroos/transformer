# Plan 31: the GUI under test

> Status: **done** 2026-11-14 on `testing-round-4` (958a273, e18b126,
> 63545a6, fe7f01b, 03a1639, 81e1b1a, f801853, 525cbf7, b599f0f and the
> ledger; decisions 1 (a), 2 (a) and 3 (a) taken as recommended while the
> user was away (2026-11-10), not yet confirmed; both vim defects fixed, 511
> of the 666 cases where the engine and Neovim differed matched to Neovim,
> the other 155 held, and of VSCodeVim's 938 inputs 135 using commands the
> engine does not have and 83 held; a failed or skipped task's record found
> missing from a live session and fixed, and an oracle collision in plan
> 26's stop; see Outcome) · from the 2026-11-09 test survey, category 9 of
> 11 (the half of the product no test builds) · Effort: 1-2 weeks · Risk: medium
> (a test-only dependency under a decision; vim behaviour changes a user can
> feel) · Depends on: none; [20](20-opt-in-checks-run-and-are-recorded.md)'s
> ledger records the headless runs · Run on: Opus 5.5 at max effort (see
> [Launch prompt](#launch-prompt))

## Why

`gui/` and `viewer/` are 44 files and about 14,000 lines, a quarter of the
product. The models beside them are well tested (`gui:session`, `gui:vim`,
`gui:chart`, `viewer:model`). The JavaFX half is not tested at all, and the
vim engine, 1,782 lines that emulate another program, is held to that
program by hand.

### What the survey measured (2026-11-09)

Line coverage of the default suite, by a coverage agent:

| Files | Lines run |
|---|---|
| 29 JavaFX classes: every dialog, panel and canvas, `GuiApp`, `ViewerApp`, `QueryConsole`, `SqlEditor`, `DataGrid`, `ChartCanvas`, `ChartPane`, `ResultsTabPane`, `TaskDetailsPanel`, `ControlsPanel`, `InspectorPane`, `DatasetTree`, `LineageCanvas`, `ViewerTabs`, `DetailsPanel` | 0% (`PersistDialog` 6%) |
| `JobSession` | 68% |
| `VimEngine`, `VimText`, `VimCommand`, `VimKey` | 93.5%, 95%, 90%, 88% |
| `ChartData`, `ChartScale`, `DagLayout`, `SqlHighlighter`, the viewer's models | 89% to 99% |

A differential the audit generated: 2,000 key sequences over small buffers,
run through `VimEngine` (1.4 s) and through one fresh `nvim --clean
--headless` (0.11.4) a case (3.5 minutes), comparing buffer, cursor and
registers.

### Findings

1. **No test builds a scene.** There is no Monocle or TestFX target; the
   headless recipe at `docs/testing.md:262-279` is done by hand, and has
   already been skipped once (`plans/perf/13-stream-hash-join-output.md:590`:
   "no Monocle jar left beside it, so no headless check ... was run").
2. **The live-run half of `JobSession` is never driven.** `beginRun`,
   `markTaskQueued`, `markTaskRunning`, `markTaskFinished`,
   `markInputLoading`, `markInputFinished`, `endRun`, `canRun` and
   `isRunning` (`gui/JobSession.scala:639-775`) have no reference in
   `src/test`; their one caller is `ControlsPanel.onRun`. No JavaFX is needed
   to test them.
3. **Logic stranded inside JavaFX classes:** `DataGrid.format`, `sample` and
   `append` (`DataGrid.scala:117-143`), `ChartPane.fileName` and `writePng`
   (`ChartPane.scala:311-333`), the Run flow of `ControlsPanel.scala:332-367`,
   and `SqlEditor`'s `VimBuffer` adapter (`SqlEditor.scala:50-69`).
4. **A bracket text object at the end of the text throws.** `di(`, `ci{`,
   `yib` or `vab` in an empty editor, or on the empty last line after a
   trailing newline, raises `StringIndexOutOfBoundsException` at
   `gui/VimText.scala:327` through `:345`: 13 of the 2,000 cases.
5. **A count before a register is typed into the buffer.** `"ayiw`, `w`,
   `2"ap` on `foo bar` gives `foo b|par`; Neovim gives `foo bfoofo|oar`. The
   parser reads only `["x][count]` (`gui/VimCommand.scala:5`).
6. **Seven places the engine parts from Neovim**, which
   `docs/conventions.md:123` names as the reference:
   - `VawU` uppercases the whole line; Neovim switches to characterwise.
   - `di(` on `|x (y) z` does nothing; Neovim searches forward, across lines.
   - `2dd` on the last line deletes it; Neovim fails. The same for `2gUU`.
   - `2{` with no blank line above jumps to the top; Neovim fails. `"ad3{`
     deleted text where Neovim changed nothing.
   - `3daw` with fewer than three words left deletes; Neovim fails.
   - Insert-mode Enter keeps the white space that would lead the new line;
     Neovim drops it under autoindent.
   - `d2e` from an empty line leaves a line Neovim removes.

   plans/testing/07 holds an eighth: `:join` on the last line.
7. **README-listed keys in no test's key string:** `gi`, `gE`, `<C-f>`,
   `<C-b>`, `i<`, `` i` ``, `iB`, `aW`, `gP`, `"1`, `"*`, `:<`, `\{n,m}`.

Findings 4 to 6 come from the audit's differential and were not re-run by
this plan's author; 572 of the 2,000 cases differed before filtering, part of
it the harness's own state carried between cases (`.`, `;`, `,`; registers
emptied rather than unset).

## What exists now

- `gui:vim_engine_test`, 299 hand cases; `vim_key_events_test`;
  `job_session_test` and the DAG fuzzer's `Hydration` oracle for a reopened
  run; `chart_test`, `dag_layout_test`, `sql_highlighter_test`,
  `result_persister_test`; `viewer:model_test`.
- The by-hand recipe: a small Java driver compiled against the deploy jar and
  `openjfx-monocle-21.0.2.jar`, which starts `GuiApp.main` or `ViewerMain.main`
  on a thread, finds the window and saves `Scene.snapshot` (memory note
  `jdk21-for-running-jars`).
- Neovim 0.11.4 on this machine.

## What to build

### W1. The two vim defects (findings 4 and 5)

A text object at the end of the text finds nothing and fails as Vim does,
without an exception, for every bracket and quote object. The command parser
reads a count before a register, after it, and both. Regressions from the
audit's cases, failing at c1540f4.

### W2. Neovim's answers as a corpus (findings 6 and 7)

- A generator of cases in the fuzz harness's style (`Rng`, a seed a case):
  a small buffer, a cursor, a key sequence drawn from the keys README lists,
  weighted so every listed key, count form, register form and text object is
  drawn, with a guard that says so.
- An offline recorder, run by hand as the agreed corpus's is: each case
  through one fresh `nvim --clean --headless -u NONE` (state never carried
  between cases), recording buffer, cursor, mode, the registers a case names,
  and whether Neovim rang its bell.
- The recorded cases checked in under `src/test/data/vim/` with Neovim's
  version, and replayed by `vim_engine_test` in the default suite. A case
  where the engine differs by decision carries the decision's ledger id, as
  an slt skip does.
- Under decision 2, VSCodeVim's test cases (MIT; about 1,790, each a start
  text, keys and an end text) converted once into the same format.

### W3. Each divergence decided (finding 6)

The seven, and plan 07's `:join`: each is made to match Neovim, or recorded
as the engine's choice in docs/gotchas.md's ledger with its corpus cases
citing it.

### W4. `JobSession` live (finding 2)

A test feeds a session from a real run's listener (a small job, each
outcome: succeeded, failed, validation failed, skipped, an input that fails)
and checks, at each callback, the state the panels read; at the end the
session equals a fresh reopen of that run's output, which `Hydration`
already defines. The DAG fuzzer gains the same comparison over generated
DAGs.

### W5. Logic out of the nodes (finding 3)

`DataGrid`'s formatting and sampling, `ChartPane`'s file naming and PNG
writing, the Run flow's sequencing and `SqlEditor`'s buffer adapter move into
classes with no JavaFX import, each with a test; the nodes keep layout and
wiring.

### W6. A scene, headless (finding 1, decision 1)

`gui:scene_smoke_test` and `viewer:scene_smoke_test`, each in a JVM of its
own on a headless JavaFX platform. They assert on the scene graph, not on
pixels:

- open a job directory: the DAG shows every task; the SQL of a selected task
  is in the editor;
- run it: every task reaches its terminal state and its row count shows;
- select a task and preview its rows: the grid holds them;
- a console query: its rows, then a chart of them, then a save through
  `ResultPersister`;
- reopen a finished run: the picker lists it and the panels show its record;
- the viewer on a folder of two jobs: the tree, a query across both, an
  inspector tab, the lineage view;
- vim keys typed into `SqlEditor`: the buffer and mode line follow the
  engine.

A PNG of each final scene is written to the test's undeclared outputs, for a
person to look at; no test compares it.

## Decisions for the user

1. **A headless JavaFX platform.**
   - (a) `org.testfx:openjfx-monocle`, test-only, the jar the by-hand recipe
     already uses **(recommended)**: nothing in the product depends on it,
     and 29 classes have no other way to run in a test.
   - (b) No dependency: W4 and W5 only, and the scene stays a by-hand check
     that `tools/checks` reminds about.

   **(a) taken as recommended while the user was away (2026-11-10), not yet
   confirmed**: `org.testfx:openjfx-monocle:21.0.2`, test-only, which only
   the two scene smoke tests depend on (MODULE.bazel says why).
2. **VSCodeVim's cases.** (a) Convert and vendor them with their licence, as
   a second corpus beside Neovim's own answers **(recommended)**: they were
   written by people for the keys people use; (b) Neovim's recorded answers
   only. **(a) taken as recommended while the user was away (2026-11-10), not
   yet confirmed**: the inputs of 938 of its tests vendored with its licence
   and the converter, Neovim's answers to them recorded beside (0.24 MB in
   all, under the 2 MB the orchestrator set).
3. **Where Neovim fails and the engine acts** (five of finding 6's seven:
   `2dd` on the last line, `2{` at the top, `3daw`, and their kin). (a)
   Match Neovim: fail, and stop a macro **(recommended)**: a `.` or a macro
   that runs on after a failed motion edits text the user did not mean; (b)
   keep the forgiving behaviour, recorded. **(a) taken as recommended while
   the user was away (2026-11-10), not yet confirmed** (W3): a count of lines
   from the last line, a count of paragraphs past the first or last, too few
   words or paragraphs for an object, `:join` on the last line, `u` and
   `<C-r>` with nothing to do, `w` from the last character and a visual put
   with nothing to put fail, ring the bell and stop a macro.

## Decisions already made

- Neovim is the vim engine's reference (docs/conventions.md).
- The GUI and viewer hold no engine logic; panels read `JobSession` and
  `ViewerSession` (docs/architecture.md).
- Locale-independent rendering in the GUI and viewer (plans/robustness/16).

## Tests

`vim_engine_test` over the corpus, with the generator's guard and a
detection proof (the two defects of W1 must fail it before their fix);
`job_session_test`'s live half and the DAG fuzzer's comparison (W4); a test
per extracted class (W5); the two scene smoke tests (W6), run under
`--config=leaks` too, since a scene that leaves a thread or a file open fails
there.

## Docs

README.md (the vim table, each key now tested; any behaviour W3 changes);
docs/testing.md (the corpus, how it is recorded and when to record again; the
scene tests replacing the by-hand recipe; what still wants eyes);
docs/gotchas.md (findings 4 to 6; JavaFX headless pitfalls met on the way);
docs/conventions.md (a panel holds no logic a test cannot reach without a
scene); docs/extending.md (a new panel: its line in the smoke test; a new vim
command: its cases recorded from Neovim); MODULE.bazel's comment for the new
test-only jar.

## Risks

- Headless JavaFX differs from a real screen (fonts, focus, timing): the
  smoke tests wait on scene-graph conditions with a bound, never sleep, and
  assert no pixels.
- A recorded corpus pins Neovim's version; recording again with a newer one
  can move answers, which is then a diff to read, not a failure to explain.
- Matching Neovim where it fails changes what a user's keys do today; each
  change is named in gotchas and in the commit.

## Launch prompt

Start the session on Opus 5.5 at max effort:

```bash
claude --model claude-opus-5-5 --effort max
```

In a session already open, `/model` to Opus 5.5 and `/effort max` do the same.
Then paste:

```
Read plans/testing/31-gui-under-test.md and implement it end-to-end.

Run on Opus 5.5 at max effort. Any agent you spawn for this plan runs on
Opus 5.5 at max effort too (the Agent tool's model "opus", effort "max").
Follow CLAUDE.md's required workflow for every commit: bazel test //... green,
the jaffle-shop example 15/15 with every validation passing, and every stale
doc updated in the same commit. One commit per workstream; W1's two fixes
first, each with a test that fails at its base commit, checked in a worktree.

Before editing, run ListAgents and git status: if another session has
uncommitted work here, develop in a scratch git worktree outside the repo
(memory note concurrent-sessions-worktree). Never start the GUI over
examples/: copy a job directory to scratch first, since Run writes to
<jobDir>/output. Record Neovim's answers with one fresh process a case.

Stop and ask before: any of the three decisions the user has not taken,
adding any dependency (decision 1), changing what a documented key does
(W3), or vendoring another project's test cases (decision 2).

Report: the corpus's size and the generator's guard counts, every case where
the engine and Neovim differ after W1 with its disposition, the scene tests'
flows and times, and coverage of gui/ and viewer/ before and after.
```

## Outcome

Done 2026-11-14 on `testing-round-4`, base ea14b06, by the twelfth agent of
round 4 (the user away; decisions as recorded above).

**Commits.** 958a273 (W1, finding 4), e18b126 (W1, finding 5), 63545a6
(W2, the corpus), fe7f01b (W3), 03a1639 (W5), 81e1b1a (W4), f801853 (W6),
525cbf7 (decision 2 (a), VSCodeVim's cases), b599f0f (an oracle collision
in plan 26's stop, which the campaigns found), then this record, code-map's
sizes and the ledger.

**W1.** A bracket object at the end of the text began its search one
character past it and threw (`VimText.bracketObject`); the parser read
`["x][count]` only, so the `"` after a count was no command and the register's
name began an insert. Both fixed, each with a test that fails at the commit
before (checked in place: the src/main change reverse-applied, the test seen
failing, the change re-applied): `anObjectAtTheEndOfTheTextFindsNothing`
(every bracket and quote object under d, y, c and v, in an empty editor and
on the last empty line) and `aCountAroundARegister` (counts before, after and
around a register multiply; of two registers the last).

**W2, the corpus.** `fuzz/VimKeyGen` (a seed a case, every listed key, count
form, register form and text object; never `:w`, `:q`, `ZZ`, `ZQ`); its guard
over the corpus's 2,000 seeds: 167 features (every key README lists but
`:w`, `:q`, `ZZ` and `ZQ`, 24 text objects, five count forms, eight register
forms, an insert and a selection left open), each drawn in five cases or
more, the fewest `gv` 5, `a"` 11, `guu` 12, `ib` 14 and `gUU` 16; a count
before a command in 845 cases, after an operator 180, before a register 66,
after it 61, around it 24; registers named 119, appended to 59, numbered 54,
black hole 36, `+` 23, `*` 19, small delete 17, unnamed 17.
`gui:vim_corpus` records each case in a fresh `nvim --clean --headless -u
NONE -n -i NONE` with `vim_record.lua` (the keys typed on the main loop; a
timer, not a key of its
own, ends a case, since a key after an `f` that failed was lost; the bell is
`debug=beep`'s `Beep!` or `v:errmsg`, `errorbells` left off since it made
Neovim wait a second after each error; `showmode` off, since Neovim waited
before drawing a mode over a message; a clipboard provider of its own; an
empty clipboard read as empty). 2,000 cases in 28 s; recorded twice with the
bell settings on and off over 400 cases and `showmode` on and off over all
2,000, every text, cursor, mode and register the same. 207 KB. With W1's
fixes reverse-applied the replay fails 53 cases (23 throw, 30 read the
register after a count as no command).

**W3, each divergence decided.** First recorded, 666 of the 2,000 cases
differed. Matched to Neovim, 511 of them (the list is in docs/gotchas.md,
"Defects in the vim engine", and the commit; `neovimsAnswersTheEngineMissed`
holds one of each): the seven of finding 6 and plan 07's `:join`, decision
3 (a)'s failures (a count of lines from the last line, a count of paragraphs
past the first or last, too few words or paragraphs for an object, `:join`
on the last line, `u` and `<C-r>` with nothing to do, `w` from the last
character, a visual put with nothing to put, which still deletes the
selection), Neovim's default mappings (`Y` is `y$`, `&` is `:&&`, visual `*`
and `#` search for the selection), vim's current_word and current_par
ported, the forward bracket search, autoindent (blanks dropped after Enter,
indent in spaces, a line of autoindent alone dropped through `<C-t>`, `<C-d>`,
`<BS>` and Enter), smarttab, replace mode's `<C-w>`, `<C-u>` and Tab, `2O`,
`.` after `gi`, vim's op_delete making a delete from an indent to a line's end
linewise, `h` and `l` under an operator at an edge, an empty delete writing no
register, line counts clamping, `gp` at the end, `<C-f>` and `<C-b>` by vim's
onepage, and the column `j` and `k` aim for after every command but a motion.
The other 155 cite the vim ledger's `vim-held` row, **held for the user**:
`%` as vim's own where Neovim's default matchit plugin rings no bell and moves
an operator otherwise (20 of the 155 hold a `%`); keys README does not list
(a sentence motion, a normal-mode `U`) that a failed command left to run as
commands; a buffer every line was deleted from (vim marks it empty and a
delete there yanks nothing); page scrolling after another move (Neovim
0.11's page scroll keeps the cursor's place on the screen); replace mode's
`<C-t>` and `<C-d>`; visual `*` and `#` over a selection ending on a line
break; and kinds not yet examined. A scratch minimizer (keys and lines
dropped while the same fields differ) and a scratch runner of the engine
found the kinds; neither is in the repo.

**W4.** `JobSessionLiveTest` and the DAG fuzzer's `checkLive`. They found
that `markTaskFinished` read a failed or skipped task's record from its
result's output path, which such a task has none of (fixed; the live test
fails without it). 1,500 seeds of the fuzzer with the comparison: green but
seed 126, which failed at ea14b06 too: plan 26's stop plan injects its
out-of-memory error by the stopped task's statement text
(`JobCase.executor`), and a `ValidationFails` task's second check, `SELECT
k, v FROM t3`, is the whole statement of a task reading `t3` alone, so the
check took the stop and the run stopped after the wrong task. First held as
an oracle collision; the DAG campaigns at a fresh seed then found it again
(31111775), so b599f0f gives the check the text `SELECT v, k` and makes the
executor refuse a job where a validation has an injected statement's text
(the old text fails seed 31111775 on that refusal); both seeds are in
`regressions.seeds`.

**W5.** `RowSample` (gui:rows), `ChartFile` (gui:chart), `EditorBuffer` and
`VimStatus` (gui:vim), `RunFlow` (gui:session), each with a test;
`BytecodeRules` reads gui:rows.

**W6.** Decision 1 (a): `org.testfx:openjfx-monocle:21.0.2`, test-only.
`GuiApp.show` and `ViewerApp.show` build a window over a session the test
holds; `gui:scene_kit` (`Fx`, `MemoryPreferences`); `gui:scene_smoke_test`
and `viewer:scene_smoke_test`, each in a JVM of its own on Monocle. The job
GUI's flow: a job of three tasks (one succeeding into a partition a day, one
failing, one failing a validation) opened, run with the Run button, a task's
rows previewed, a console query's rows charted and persisted through the
Persist dialog, the job run again a day later and reopened (the task's
record, both runs in its output picker), and vim keys typed into the
console's editor. The viewer's: a folder of two jobs, the second reading the
first's table, listed, queried across both, a table inspected, its lineage
drawn. Alone, at loads 1.7 to 2.8, the job GUI's test took 1.4 s, its steps
5 to 281 ms (the run the longest), and the viewer's 1.1 s, 1 to 175 ms (the
query); in the default suite at load about 20, 8.0 s and 4.1 s, the longest
step 560 ms. A step's bound is 60 s, a run's 120 s. Both green under
`--config=leaks`. On the way, `FileSystemPreferencesFactory` threw
`UnsatisfiedLinkError` on macOS, which `NonFatal` does not match, so the
first run lost the error on the FX thread and waited out its bound: the
tests hold Java's preferences in memory, and `Fx.onFx` hands back whatever
its task threw (docs/gotchas.md). W5 had left `DataGrid.sample` named in
four docs after it became `RowSample.of`; W6's commit corrects them.

**Decision 2 (a), VSCodeVim.** VSCodeVim at
`28f027545526363b1c0c577b71a3e175c3285123` (MIT), fetched into an empty
directory and read as data by a converter kept outside it: of the 1,172
`newTest` calls in its 22 test files about listed keys (1,792 in all), the
938 whose fields are a start, keys, an end and an end mode, with ASCII text,
one cursor and keys the engine reads, vendored with the licence and the
converter (85 KB), and Neovim's answers to them recorded beside, VSCodeVim's
own kept in each case (141 KB, 938 cases in 9 s); 0.24 MB in all. VSCodeVim
answers as Neovim does on 758 of them. The engine answers 720 as Neovim
does. 135 use a command README's vim section does not list and cite a new
ledger row, `vim-unlisted`, the engine's choice of what it covers, held:
`[(` `])` `[{` `]}` 22, tag objects 20, marks 13, `]p` `[p` 12, sentence
objects 11, `gq` 10, search offsets 8, `gj` `gk` 6, insert mode's `<C-a>`
6, `U` 6, `g;` `g,` 4, visual `<C-a>` and `g<C-a>` 4, `:c` 4, `|` 2, `go`
2, `<Del>` 2, `\%V` 2, `:co` 1; README's "Not covered" names them. 83 with
listed keys cite `vim-held`, **held for the user**: `<C-a>` and `<C-x>` on
hex, zero-padded and signed numbers 16, a count before a visual put 10, a
visual selection reaching a line's break or made by a count before `v` 7,
`:d` and `:y` with a count and `:ya` 7, `.` (after an insert that read a
register, through the numbered registers) 5, `%` on `<` (matchit) 5, a
bracket object repeated in visual mode 4, `i{` from an indent and a visual
bracket object's register 4, quotes escaped with a backslash 4, `2i"` 3, a
change of nothing writing a register 3, undo and redo 3, `n` after `/$` and
`\?` in a `?` search 2, `@@` after `@:` and `:d/` 2, a count before
`<C-u>` and `<C-d>` 2, replace mode's `<BS>` 2, `f<Tab>`, a recorded macro
pasted, `2v` with a visual `#`, a visual `Y` then a put. Nothing in the
engine changed for them.

**Coverage of gui/ and viewer/** (JaCoCo 0.8.11's agent over every test JVM
of the default suite, lines, as plans/testing/33 measures): gui/ 42.0%
(2,693 of 6,410) at ea14b06, 78.1% (5,255 of 6,731) at 525cbf7; viewer/
22.8% (419 of 1,837), 68.4% (1,257 of 1,838). Files no test reached: 28
before (`PersistDialog` 5.9%), 6 after, all dialogs no flow opens
(`AddInputDialog`, `AddTableDialog`, `AddValidationDialog`,
`NewProjectDialog`, `ShortcutsDialog`, `SqlErrorDialog`). The least reached
of the rest: the viewer's `DetailsPanel` 3.2%, `FxHelpers` 35%, `ChartCanvas`
42%, `InspectorPane` 50%, `SqlView` 50%, `ResultsTabPane` 57%,
`TaskDetailsPanel` 61%. The vim engine's files rose too (`VimEngine` 93.5%
to 97.3%, `VimCommand` 89.6% to 96.8%), from the corpus.

**Runs.** `bazel test //...` through the runner at every commit, green:
958a273 482 s, e18b126 480, 63545a6 479, fe7f01b 527, 03a1639 472 (its first
form, ac9239f, red: `bytecode_rules_test` did not read the new module
`gui:rows`; amended), 81e1b1a 474, f801853 485, 525cbf7 475, b599f0f 578
(loads 2 to 46); 130 targets at the base, 133 now (`gui/rows_test`,
`gui/scene_smoke_test`, `viewer/scene_smoke_test`). jaffle-shop's deploy jar
15/15, Job SUCCEEDED, at every commit. The eleven configurations through the
runner at 525cbf7, one at a time, all green (loads 7 to 42): batch1 545 s,
batch2 508, sharded 490, serial 492 (`slt_test` 180 of its 300 s), zone 482,
hashzero 575, verify 505, leaks 485 (the scene tests under the leak audit),
chaos (seed 1) 546, metamorphic (seed 1) 480, scramble 516; metamorphic at
the fresh seed 3111140 green (519 s). The DAG campaigns at the fresh seed
31111400, 6,000 seeds each: at 525cbf7 dag_scheduler red at 31111775 (W4,
above) and the sharded and starved ones red on that seed, replayed first;
at b599f0f dag_scheduler, sharded and starved green (201, 210, 196 s) and
dag_crash 300 seeds green (189 s; 177 s before the fix). b599f0f, a
generator's text, came after the eleven configurations; the default suite
and the four campaigns ran after it. JaCoCo's two runs of the whole suite:
130 of 130 green at ea14b06, 133 of 133 at 525cbf7.

**Held for the user.** The 238 `vim-held` cases, 155 generated and 83 of
VSCodeVim's, and their kinds (above); the 135 `vim-unlisted` cases, commands
the engine does not have (above).

**Claude's own calls.** The bell as a command's failure (`debug=beep` and
`v:errmsg`, not 'errorbells'); Neovim's default mappings and its default
matchit plugin counted as Neovim's defaults (the recorder keeps them; the
engine matches the mappings and holds matchit); the first cursor after a
failed word object where vim's search stopped; `<C-f>` and `<C-b>` by vim's
onepage over the lines the host shows; one `vim-held` row for the residue
rather than a row a kind, since the kinds were not each decided; the replay's
window of 22 lines following the cursor, as Neovim's headless window; the
DAG fuzzer's live comparison only on the last run of each case, the one a
reopen of the disk can be compared with; `GuiApp.show` and `ViewerApp.show`
added for the scene tests; Java's preferences held in memory in the scene
tests' JVMs (`MemoryPreferences`); `Fx.nodes` reading children alone, as a
shown window's controls have their skins (walking tabs' contents and split
panes' items apart changed nothing); a ledger row of its own for commands
README does not list (`vim-unlisted`), apart from `vim-held`, and README's
"Not covered" naming those VSCodeVim's tests reach; the VSCodeVim residue
held by kind rather than fixed in this plan; the stop plan's collision fixed
in the generator (a check's text) once it made the DAG campaigns red, rather
than held.

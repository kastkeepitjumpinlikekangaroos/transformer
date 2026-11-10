# Plan 31: the GUI under test

> Status: **not started** · from the 2026-11-09 test survey, category 9 of 11
> (the half of the product no test builds) · Effort: 1-2 weeks · Risk: medium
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
2. **VSCodeVim's cases.** (a) Convert and vendor them with their licence, as
   a second corpus beside Neovim's own answers **(recommended)**: they were
   written by people for the keys people use; (b) Neovim's recorded answers
   only.
3. **Where Neovim fails and the engine acts** (five of finding 6's seven:
   `2dd` on the last line, `2{` at the top, `3daw`, and their kin). (a)
   Match Neovim: fail, and stop a macro **(recommended)**: a `.` or a macro
   that runs on after a failed motion edits text the user did not mean; (b)
   keep the forgiving behaviour, recorded.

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

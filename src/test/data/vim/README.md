# Neovim's answers for the vim engine

The SQL editor's vim mode (`//src/main/scala/com/transformer/gui:vim`) takes
Neovim with its defaults and `shiftwidth=2 expandtab` as its reference
(docs/conventions.md). These files hold what Neovim did, case by case, so
`gui:vim_engine_test` (`VimCorpusTest`) can hold the engine to it in the
default suite with no Neovim on the machine
([plans/testing/31](../../../../plans/testing/31-gui-under-test.md), W2).

- `neovim.txt`: the cases `fuzz/VimKeyGen` draws for seeds 0 to 1999, each
  a small text, a cursor and a few commands drawn from the keys README's vim
  section lists, with Neovim's answer.
- `vscodevim/cases.txt`: VSCodeVim's tests (github.com/VSCodeVim/Vim, MIT,
  `vscodevim/LICENSE`) at commit `28f027545526363b1c0c577b71a3e175c3285123`,
  converted once by `vscodevim/convert.py` (plans/testing/31, decision
  2 (a)): of the 1,172 `newTest` calls in the 22 of its test files about
  keys README lists (1,792 in all its tests), the 938 whose only fields are
  a title, a start, keys, an end and an end mode, with ASCII text, one cursor
  and keys the engine reads; each a start, the keys in vim's notation,
  VSCodeVim's end and its end mode. Dropped, by `convert.py`'s count: 56 that
  build their keys in code, 25 that change VSCodeVim's configuration, 49
  that type a key README does not list (`<C-v>`, `<C-o>`, `<C-e>`, `<C-y>`,
  `<C-g>`, a leader key), 32 with more than one cursor, 32 with other fields
  (registers set beforehand, editor options, the status bar) and 40 written
  in forms the converter does not read.
- `vscodevim.txt`: Neovim's answers to `vscodevim/cases.txt`'s inputs, each
  with the answer VSCodeVim's own test gives beside it (`vscodevim=`,
  `vscodevim-mode=`): people wrote those tests for the keys people use, and
  the engine is held to Neovim's answer to them, not to VSCodeVim's (which
  is Neovim's on 758 of the 938). The engine answers 720 as Neovim does; 218
  cite a row of the vim ledger, 135 `vim-unlisted` (a command README does not
  list) and 83 `vim-held`.

A corpus file is one case a line, its fields separated by tabs, after a
header of `#` lines that says which Neovim answered (`VimCases` describes the
fields): the id, the text before with `|` at the cursor, the keys in vim's
notation, the text after with `|` at the cursor, the mode after (`n`, `no`,
`i`, `R`, `c`, or `v:<anchor>` and `V:<anchor>` with the selection's other
end), `bell` when Neovim rang its bell, `-` or the id of the row of the vim
ledger in docs/gotchas.md by which the engine answers otherwise, then each
register the keys name (`a=` empty, `a=v:<text>` characters, `a=V:<text>`
lines). Text is escaped: `\\`, `\|`, `\n`, `\t`, and `\x{hh}` for any other
character outside printable ASCII.

## How the answers are recorded

```bash
bazel run //src/test/scala/com/transformer/gui:vim_corpus -- generated
```

`VimCorpus` runs each case through a fresh `nvim --clean --headless -u NONE
-n -i NONE`, which reads no configuration and writes no swap or shada file,
with `src/test/scala/com/transformer/gui/vim_record.lua` as its script: the
text, the cursor, `shiftwidth=2 expandtab`, the keys fed as typed keys on the
main loop (so a command that fails leaves the keys after it to run, as a
user's would); once Neovim has read every key, a timer writes what it shows
(a key of the script's own after the case's, mapped to do that, was lost
after an `f` or `t` that failed). Neovim keeps its default mappings (`Y` is
`y$`, `&` is `:&&`). The bell is a command's failure made visible, as the engine counts it:
`debug=beep` writes `Beep!` to the message history each time Neovim would
ring it, and an error message is left in `v:errmsg`; `showmode` is off, since
Neovim waits a second before drawing a mode over a message. None changes
what a key does: recorded with `debug` and `errorbells` on and off over 400
cases, and with `showmode` on and off over all 2,000, every text, cursor,
mode and register was the same. A clipboard provider of the script's own
stands for the system's, one store for `"+` and `"*` as on macOS; an empty
one is recorded as empty whatever type Neovim gives it, since the engine's
clipboard holds text or nothing. Registers recorded into by `q` are not read back: Neovim and the
engine write a macro's keys down differently, and what playing one does is
held instead.

`bazel run //src/test/scala/com/transformer/gui:vim_corpus -- vscodevim`
records `vscodevim.txt` the same way. To convert VSCodeVim's tests again (a
newer commit), fetch its archive into an empty directory, run `python3 -I
src/test/data/vim/vscodevim/convert.py <its extracted directory> <commit> >
src/test/data/vim/vscodevim/cases.txt` from the repo (never from inside the
download), and record again; nothing of VSCodeVim is run.

Record again after changing `VimKeyGen` (`theCorpusIsTheGeneratorsCases`
fails until then) and after a new Neovim; a newer Neovim can move answers,
which is a diff to read, not a failure to explain. Recording keeps the
decision a case cites when the case's text and keys are the same.
`neovim.txt` takes about 30 seconds for 2,000 cases, `vscodevim.txt` about
10 for 938.

Budget: 1 MB (0.45 MB now; VSCodeVim's part, its cases, Neovim's answers to
them, the converter and the licence, 0.24 MB).

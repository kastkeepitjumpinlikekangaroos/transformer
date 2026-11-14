-- One case of the vim engine's corpus through Neovim (plans/testing/31, W2),
-- run by VimCorpus in a fresh `nvim --clean --headless -u NONE -n -i NONE`, so
-- no configuration, swap file or shada is read or written and no state is
-- carried between cases.
--
-- VIM_CASE names a JSON file: the buffer's lines, the cursor (row from 1,
-- byte column from 0), the keys in vim's notation and the registers to read
-- back. VIM_OUT names the JSON file written once the keys have run.
--
-- Neovim runs with its defaults (default mappings included, so `Y` is `y$`)
-- and the indent the repo's SQL uses, `shiftwidth=2 expandtab`. The keys go
-- in as typed keys on the main loop, as a user's would: a command that fails
-- leaves the keys after it to run. The bell is a command's failure made
-- visible, as the engine counts it: 'debug' "beep" writes "Beep!" to the
-- message history each time Neovim would ring it ('belloff' silences the
-- sound, not the call), and v:errmsg holds the last error message, cleared
-- before the keys. ('errorbells' would ring it for an error too, but then an
-- error shows two messages, and Neovim waits a second after them.) A
-- clipboard provider of the script's own stands for the system's, one store
-- for "+ and "*, as on macOS. Once every key has been read, the script writes
-- what Neovim shows and quits. (A key of its own after the case's, mapped to
-- do that, was lost after an `f` or `t` that failed last, so a timer waits for
-- the keys to be read instead.) The buffer's text is set with undo off, so `u`
-- finds no change before the case's own.

local case = vim.json.decode(table.concat(vim.fn.readfile(os.getenv('VIM_CASE')), '\n'))

local clip = { lines = {}, regtype = 'v' }
local function copy(lines, regtype) clip = { lines = lines, regtype = regtype } end
local function paste() return { clip.lines, clip.regtype } end
vim.g.clipboard = {
  name = 'corpus',
  copy = { ['+'] = copy, ['*'] = copy },
  paste = { ['+'] = paste, ['*'] = paste },
  cache_enabled = 0,
}

vim.o.shiftwidth = 2
vim.o.expandtab = true
vim.o.debug = 'beep'
-- The mode is read from nvim_get_mode, not the screen; with 'showmode' on,
-- Neovim waits a second and more before drawing a mode over a message
-- ("Beep!" among them) in visual and insert mode.
vim.o.showmode = false

vim.bo.undolevels = -1
vim.api.nvim_buf_set_lines(0, 0, -1, false, case.lines)
vim.bo.undolevels = -123456
vim.api.nvim_win_set_cursor(0, { case.row, case.col })

local function dump()
  local mode = vim.api.nvim_get_mode().mode
  local cur = vim.api.nvim_win_get_cursor(0)
  local v = vim.fn.getpos('v')
  local history = vim.api.nvim_exec2('messages', { output = true }).output
  local beeps = 0
  for _ in history:gmatch('Beep!') do beeps = beeps + 1 end
  local regs = {}
  for _, r in ipairs(case.registers) do
    regs[r] = { text = vim.fn.getreg(r), type = vim.fn.getregtype(r) }
  end
  local out = {
    mode = mode,
    row = cur[1],
    col = cur[2],
    vrow = v[2],
    vcol = v[3] - 1,
    lines = vim.api.nvim_buf_get_lines(0, 0, -1, false),
    beeps = beeps,
    error = vim.v.errmsg,
    registers = regs,
    window = { top = vim.fn.line('w0'), bottom = vim.fn.line('w$'), height = vim.api.nvim_win_get_height(0) },
    version = vim.version().major .. '.' .. vim.version().minor .. '.' .. vim.version().patch,
  }
  local f = assert(io.open(os.getenv('VIM_OUT'), 'w'))
  f:write(vim.json.encode(out))
  f:close()
  vim.cmd('qall!')
end

vim.cmd('messages clear')
vim.v.errmsg = ''
local keys = vim.api.nvim_replace_termcodes(case.keys, true, true, true)
-- Once the keys are fed, a timer looks every 20 ms; its callback runs only
-- when Neovim waits for input, so all the keys have been read, and it writes
-- the answer once no key is left waiting.
vim.schedule(function()
  vim.api.nvim_feedkeys(keys, 't', false)
  local timer = vim.uv.new_timer()
  timer:start(20, 20, vim.schedule_wrap(function()
    if vim.fn.getchar(1) == 0 then
      timer:stop()
      dump()
    end
  end))
end)

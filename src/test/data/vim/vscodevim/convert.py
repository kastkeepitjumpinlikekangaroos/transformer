"""Converts VSCodeVim's tests into the vim corpus's input format, once.

    python3 -I convert.py <VSCodeVim's checkout or archive, extracted> <its commit> > cases.txt

Reads the `newTest({...})` calls of the test files listed below (the ones
about keys README's vim section lists) as data: each call's object literal is
parsed, never run. Keeps a test whose fields are only `title`, `start`,
`keysPressed`, `end` and `endMode`, whose text is ASCII and holds one cursor,
and whose keys name no key outside what the engine reads (a key VSCodeVim
writes in its own notation is written in vim's). Writes one line a test,
tab-separated: `vscodevim:<file>:<n>` (the n-th newTest of the file), the
start text with `|` at the cursor, the keys in vim's notation, VSCodeVim's
end text with `|` at the cursor, and its end mode. Prints to standard error
what it dropped and why.
"""

import os
import re
import sys

FILES = [
    "test/mode/modeNormal.test.ts",
    "test/mode/modeInsert.test.ts",
    "test/mode/modeReplace.test.ts",
    "test/mode/modeVisual.test.ts",
    "test/mode/modeVisualLine.test.ts",
    "test/mode/normalModeTests/commands.test.ts",
    "test/mode/normalModeTests/dot.test.ts",
    "test/mode/normalModeTests/matchingBracket.test.ts",
    "test/mode/normalModeTests/motionMatchpairs.test.ts",
    "test/mode/normalModeTests/motions.test.ts",
    "test/mode/normalModeTests/undo.test.ts",
    "test/operator/put.test.ts",
    "test/operator/shift.test.ts",
    "test/register/register.test.ts",
    "test/register/repeatableMovement.test.ts",
    "test/search/search.test.ts",
    "test/number/incrementDecrement.test.ts",
    "test/macro.test.ts",
    "test/cmd_line/substitute.test.ts",
    "test/cmd_line/delete.test.ts",
    "test/cmd_line/yank.test.ts",
    "test/cmd_line/change.test.ts",
]

FIELDS = {"title", "start", "keysPressed", "end", "endMode"}

# VSCodeVim's names for the keys that type nothing, and vim's.
NAMED = {
    "esc": "<Esc>", "cr": "<CR>", "enter": "<CR>", "bs": "<BS>", "del": "<Del>", "tab": "<Tab>",
    "left": "<Left>", "right": "<Right>", "up": "<Up>", "down": "<Down>", "home": "<Home>", "end": "<End>",
    "space": " ",
}
# Control chords the engine reads in some mode; any other drops the test.
CTRL = set("adfbrwutxh[")
# Keys whose commands README's vim section does not list: a test that types
# one is about something the engine does not have.
UNLISTED = [
    "<C-v>", "<C-o>", "<C-g>", "<C-e>", "<C-y>", "<C-i>", "<C-l>", "<leader>", "<D-", "<C-alt", "<Insert>",
]


class Fail(Exception):
    pass


class Reader:
    """A JavaScript object literal read as data: strings, numbers, arrays,
    objects and dotted names; anything else fails."""

    def __init__(self, s, i):
        self.s = s
        self.i = i

    def ws(self):
        s = self.s
        while self.i < len(s):
            if s[self.i] in " \t\r\n":
                self.i += 1
            elif s.startswith("//", self.i):
                self.i = s.index("\n", self.i)
            elif s.startswith("/*", self.i):
                self.i = s.index("*/", self.i) + 2
            else:
                break

    def peek(self):
        self.ws()
        return self.s[self.i] if self.i < len(self.s) else ""

    def expect(self, c):
        if self.peek() != c:
            raise Fail("expected %r at %d, got %r" % (c, self.i, self.s[self.i:self.i + 20]))
        self.i += 1

    def value(self):
        c = self.peek()
        if c in "'\"`":
            v = self.string()
            while self.peek() == "+":
                self.i += 1
                w = self.value()
                if not isinstance(w, str):
                    raise Fail("a string added to no string")
                v += w
            return v
        if c == "[":
            self.i += 1
            out = []
            while self.peek() != "]":
                out.append(self.value())
                if self.peek() == ",":
                    self.i += 1
            self.i += 1
            return out
        if c == "{":
            return self.obj()
        m = re.compile(r"-?[0-9]+").match(self.s, self.i)
        if m:
            self.i = m.end()
            return int(m.group())
        m = re.compile(r"[A-Za-z_][A-Za-z0-9_.]*").match(self.s, self.i)
        if m:
            self.i = m.end()
            if self.peek() in "([":
                raise Fail("a call or an index: " + m.group())
            return ("name", m.group())
        raise Fail("no value at %d: %r" % (self.i, self.s[self.i:self.i + 20]))

    def string(self):
        q = self.s[self.i]
        self.i += 1
        out = []
        s = self.s
        while True:
            c = s[self.i]
            if c == q:
                self.i += 1
                return "".join(out)
            if c == "\\":
                d = s[self.i + 1]
                self.i += 2
                if d == "n":
                    out.append("\n")
                elif d == "t":
                    out.append("\t")
                elif d == "r":
                    out.append("\r")
                elif d in "\\'\"`":
                    out.append(d)
                elif d == "u":
                    out.append(chr(int(s[self.i:self.i + 4], 16)))
                    self.i += 4
                else:
                    raise Fail("an escape \\" + d)
            elif q == "`" and s.startswith("${", self.i):
                raise Fail("a template with a value in it")
            else:
                out.append(c)
                self.i += 1

    def obj(self):
        self.expect("{")
        out = {}
        while self.peek() != "}":
            m = re.compile(r"[A-Za-z_][A-Za-z0-9_]*").match(self.s, self.i)
            if m:
                key = m.group()
                self.i = m.end()
            elif self.peek() in "'\"":
                key = self.string()
            else:
                raise Fail("no key at %d" % self.i)
            if self.peek() == ",":  # shorthand {name}
                raise Fail("a shorthand property")
            self.expect(":")
            out[key] = self.value()
            if self.peek() == ",":
                self.i += 1
        self.i += 1
        return out


def escape(s):
    out = []
    for c in s:
        if c == "\\":
            out.append("\\\\")
        elif c == "|":
            out.append("\\|")
        elif c == "\n":
            out.append("\\n")
        elif c == "\t":
            out.append("\\t")
        elif ord(c) < 0x20 or ord(c) > 0x7E:
            out.append("\\x{%x}" % ord(c))
        else:
            out.append(c)
    return "".join(out)


def marked(lines):
    """The text of `lines` with its one cursor, escaped with `|` at it."""
    text = "\n".join(lines)
    if text.count("|") != 1:
        raise Fail("%d cursors" % text.count("|"))
    at = text.index("|")
    plain = text.replace("|", "")
    return escape(plain[:at]) + "|" + escape(plain[at:]), plain


def keys_of(pressed):
    """VSCodeVim's keys in vim's notation, as the engine's VimKey.parse and
    Neovim's nvim_replace_termcodes both read them."""
    for u in UNLISTED:
        if u.lower() in pressed.lower():
            raise Fail("unlisted key " + u)
    out = []
    i = 0
    while i < len(pressed):
        c = pressed[i]
        if c == "<":
            close = pressed.find(">", i + 1)
            name = pressed[i + 1:close] if close > i + 1 else ""
            low = name.lower()
            if close > 0 and low in NAMED:
                out.append(NAMED[low])
                i = close + 1
                continue
            if close > 0 and len(name) == 3 and low.startswith("c-"):
                k = low[2]
                if k not in CTRL:
                    raise Fail("unlisted key <C-%s>" % k)
                out.append("<C-%s>" % k)
                i = close + 1
                continue
            if close > 0 and re.fullmatch(r"[A-Za-z0-9-]+", name) and name:
                raise Fail("an unknown key <%s>" % name)
            out.append("<lt>")
            i += 1
        elif c == "\n":
            out.append("<CR>")
            i += 1
        elif c == "\t":
            out.append("<Tab>")
            i += 1
        elif c == "\r":
            raise Fail("a carriage return")
        elif ord(c) < 0x20 or ord(c) > 0x7E:
            raise Fail("a key outside ASCII")
        else:
            out.append(c)
            i += 1
    return "".join(out)


MODES = {
    "Mode.Normal": "n", "Mode.Insert": "i", "Mode.Visual": "v", "Mode.VisualLine": "V", "Mode.Replace": "R",
    "Mode.CommandlineInProgress": "c", "Mode.SearchInProgressMode": "c", "Mode.OperatorPendingMode": "no",
}


HEADER = """# VSCodeVim's tests (github.com/VSCodeVim/Vim, MIT, LICENSE beside this file) at commit {commit},
# converted once by convert.py: the inputs of the newTest calls of the test files it lists, whose fields are
# only title, start, keysPressed, end and endMode, with ASCII text, one cursor and keys the engine reads.
# Fields: id (vscodevim:<file>:<n>, the n-th newTest of the file), start with | at the cursor, keys in vim's
# notation, VSCodeVim's end with | at the cursor, its end mode. The corpus holds the engine to Neovim's answers
# to these inputs (../vscodevim.txt), VSCodeVim's own kept beside them."""


def main(root, commit):
    print(HEADER.format(commit=commit))
    kept = 0
    dropped = {}
    for rel in FILES:
        path = os.path.join(root, rel)
        src = open(path, encoding="utf-8").read()
        n = 0
        for m in re.finditer(r"\bnewTest\(", src):
            n += 1
            ident = "vscodevim:%s:%d" % (rel[len("test/"):], n)
            try:
                r = Reader(src, m.end())
                o = r.obj()
                extra = set(o) - FIELDS
                if extra:
                    raise Fail("fields " + ",".join(sorted(extra)))
                if not all(isinstance(x, str) for x in o["start"] + o["end"]):
                    raise Fail("text that is no string")
                start, plain = marked(o["start"])
                end, _ = marked(o["end"])
                if any(ord(c) > 0x7E for c in plain):
                    raise Fail("text outside ASCII")
                keys = keys_of(o["keysPressed"])
                mode = o.get("endMode", ("name", "Mode.Normal"))
                if not (isinstance(mode, tuple) and mode[1] in MODES):
                    raise Fail("end mode %r" % (mode,))
                print("\t".join([ident, start, keys, end, MODES[mode[1]]]))
                kept += 1
            except (Fail, KeyError, ValueError, IndexError) as e:
                why = str(e).split(" at ")[0] if isinstance(e, Fail) else type(e).__name__ + " " + str(e)
                dropped[why] = dropped.get(why, 0) + 1
    print("kept %d" % kept, file=sys.stderr)
    for why, k in sorted(dropped.items(), key=lambda x: -x[1]):
        print("dropped %4d  %s" % (k, why), file=sys.stderr)


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])

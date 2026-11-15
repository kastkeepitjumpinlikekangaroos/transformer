#!/usr/bin/env python3
"""The `transformer query` shell on a real terminal (plans/testing/32, W4).

What JLine needs a pseudo-terminal for, which cli:cli_test's
ShellTerminalTest (an ExternalTerminal over pipes) cannot give it: the system
terminal the shell opens on, its width, the default history file under the
home directory, and Ctrl-C as the kernel's SIGINT. `tools/checks/checks run
shell` builds the deploy jar and runs this; by hand:

    python3 -I tools/checks/shell_pty.py <java> <deploy jar> <scratch dir>

Each case starts `java -jar <jar> query ...` on a pseudo-terminal of its own
(pty.fork: the child leads a session whose controlling terminal the
pseudo-terminal is, so Ctrl-C reaches it, and only it, as SIGINT), in the
scratch directory, with `-Duser.home` and HOME there too, so no case reads or
writes a file of the user's home. It types as a person would and reads what
the terminal shows. Every process it starts it waits for, and kills at the
end if one is still running. Exits 0 when every case holds, 1 otherwise.
"""
import fcntl
import os
import pty
import re
import select
import signal
import struct
import sys
import termios
import time

TIMEOUT = 60.0
ESCAPES = re.compile(r'\x1b\[[0-9;?$]*[A-Za-z]|\x1b[=>]')
CTRL_C = '\x03'


class Session:
    """A child on a pseudo-terminal of `cols` columns: keys in, screen text out."""

    def __init__(self, argv, cwd, home, cols=120, rows=24):
        self.argv = argv
        pid, fd = pty.fork()
        if pid == 0:
            try:
                fcntl.ioctl(0, termios.TIOCSWINSZ, struct.pack('HHHH', rows, cols, 0, 0))
                os.chdir(cwd)
                env = {'HOME': home, 'TERM': 'xterm-256color', 'LANG': 'en_US.UTF-8', 'PATH': os.environ.get('PATH', '')}
                os.execve(argv[0], argv, env)
            finally:
                os._exit(127)
        self.pid, self.fd = pid, fd
        self.out = b''
        self.status = None

    def type(self, keys):
        os.write(self.fd, keys.encode('utf-8'))

    def text(self):
        return ESCAPES.sub('', self.out.decode('utf-8', 'replace')).replace('\r', '')

    def read_some(self, wait):
        ready, _, _ = select.select([self.fd], [], [], wait)
        if ready:
            try:
                chunk = os.read(self.fd, 65536)
            except OSError:
                chunk = b''
            self.out += chunk
            return bool(chunk)
        return False

    def expect(self, what, times=1):
        deadline = time.time() + TIMEOUT
        while self.text().count(what) < times:
            if time.time() > deadline:
                raise AssertionError('never showed %r; the terminal showed:\n%s' % (what, self.text()))
            self.read_some(0.2)

    def wait(self):
        deadline = time.time() + TIMEOUT
        while self.status is None:
            self.read_some(0.1)
            pid, status = os.waitpid(self.pid, os.WNOHANG)
            if pid:
                self.status = os.waitstatus_to_exitcode(status)
            elif time.time() > deadline:
                raise AssertionError('did not end; the terminal showed:\n' + self.text())
        while self.read_some(0.05):
            pass
        return self.status

    def kill(self):
        if self.status is None:
            try:
                os.kill(self.pid, signal.SIGKILL)
                os.waitpid(self.pid, 0)
            except OSError:
                pass
            self.status = -9
        try:
            os.close(self.fd)
        except OSError:
            pass


def main():
    if len(sys.argv) != 4:
        print(__doc__)
        return 2
    java, jar, scratch = sys.argv[1], os.path.abspath(sys.argv[2]), os.path.abspath(sys.argv[3])
    work = os.path.join(scratch, 'work')
    home = os.path.join(scratch, 'home')
    os.makedirs(work, exist_ok=True)
    os.makedirs(home, exist_ok=True)
    with open(os.path.join(work, 'stores.csv'), 'w') as f:
        f.write('id,name\n1,Brooklyn\n2,Philadelphia\n')
    with open(os.path.join(work, 'pairs.csv'), 'w') as f:
        f.write('k\n' + ''.join('%d\n' % i for i in range(25000)))
    query = [java, '-Duser.home=' + home, '-Xmx512m', '-jar', jar, 'query']
    sessions = []

    def start(args, cols=120):
        s = Session(query + args, work, home, cols)
        sessions.append(s)
        return s

    def shell_history_and_completion():
        """The shell opens on the system terminal, Tab completes a table's
        name and a dot command, a statement goes over two lines, and the
        history goes to ~/.transformer_history, the home directory given."""
        s = start(['--table', 'stores=stores.csv'])
        s.expect('transformer> ')
        s.type('SELECT name FROM sto\t')
        s.expect('stores')
        # A completed word takes a space after it.
        s.type('WHERE id\r')
        s.expect('...>')
        s.type('= 2;\r')
        s.expect('Philadelphia')
        s.type('.sch\tstores\r')
        s.expect('column_name')
        s.type('.quit\r')
        status = s.wait()
        assert status == 0, 'exit %s' % status
        history = os.path.join(home, '.transformer_history')
        assert os.path.isfile(history), 'no history at ' + history
        with open(history) as f:
            entries = [l.split(':', 1)[1] for l in f.read().splitlines()]
        want = ['SELECT name FROM stores WHERE id\\n= 2;', '.schema stores', '.quit']
        assert entries == want, 'history %r, not %r' % (entries, want)

    def ctrl_c():
        """Ctrl-C while typing drops the line; Ctrl-C during a statement,
        the kernel's SIGINT, stops it and the shell reads on; Ctrl-D leaves."""
        s = start(['--table', 'pairs=pairs.csv'])
        s.expect('transformer> ')
        s.type("SELECT 'dropped' AS x")
        s.expect('dropped')
        s.type(CTRL_C)
        s.expect('transformer> ', times=2)
        # 625 million pairs a nested loop compares: far longer than the
        # second and a half before Ctrl-C.
        s.type('SELECT COUNT(*) AS n FROM pairs a, pairs b WHERE a.k + b.k = -1;\r')
        time.sleep(1.5)
        s.type(CTRL_C)
        s.expect('Cancelled')
        s.type("SELECT 'next' AS z;\r")
        s.expect('next')
        s.type('\x04')
        status = s.wait()
        assert status == 0, 'exit %s' % status
        assert '1 row' in s.text(), 'the statement after the stop printed no row:\n' + s.text()

    def width():
        """A query given on the command line, on a terminal 40 columns wide,
        prints a table the terminal's width fits: the columns in the middle
        give way."""
        s = start(["SELECT 'aaaaaaaaaa' AS a, 'bbbbbbbbbb' AS b, 'cccccccccc' AS c, 'dddddddddd' AS d"], cols=40)
        s.expect('4 columns (2 shown)')
        status = s.wait()
        assert status == 0, 'exit %s' % status

    cases = [shell_history_and_completion, ctrl_c, width]
    failed = 0
    for case in cases:
        started = time.time()
        try:
            case()
            print('ok      %-32s %.1f s' % (case.__name__, time.time() - started))
        except AssertionError as e:
            failed += 1
            print('FAILED  %-32s %.1f s\n%s' % (case.__name__, time.time() - started, e))
        finally:
            for s in sessions:
                s.kill()
            sessions.clear()
    print('%d of %d cases hold' % (len(cases) - failed, len(cases)))
    return 1 if failed else 0


if __name__ == '__main__':
    sys.exit(main())

#!/usr/bin/env python3
"""std_excl.py, through the command line std.sh uses: the pinned failure
passes however its times, addresses and directories differ; a new way of
failing, a pass and a vanished test are planted and must be reported; and the
tracked std.txt is well formed."""
import contextlib
import io
import tempfile
import unittest
from pathlib import Path

import std_excl

HERE = Path(__file__).resolve().parent
FAILURE = """=== RUN   TestX
=== RUN   TestX/0
    x_test.go:12: mmap failed: function not implemented
    x_test.go:13: at 0xc000012000 in {tmp}/work
    x_test.go:14: open {tmp}/gotmp/TestX{random}: no such file or directory
--- FAIL: TestX (0.00s)
    --- FAIL: TestX/0 (0.00s)
panic: boom [recovered]

goroutine 7 [running]:
testing.tRunner()
\t{goroot}/src/testing/testing.go:1 +0x1d
exit status 2
FAIL\tx\t0.123s
FAIL
"""


class StdExclTest(unittest.TestCase):
    def setUp(self):
        d = tempfile.TemporaryDirectory()
        self.addCleanup(d.cleanup)
        self.dir = Path(d.name)
        first = FAILURE.format(tmp='/tmp/a.1', goroot='/opt/go', random=175540514)
        pin = std_excl.signature(1, first, {'/tmp/a.1': '$TMP', '/opt/go': '$GOROOT'})
        self.list = self.dir / 'std.txt'
        self.list.write_text(f'# c\nx\nx TestX {pin} the reason\n')

    def run_main(self, *args):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            try:
                status = std_excl.main(['std_excl.py', *args])
            except ValueError as e:
                return 2, str(e)
        return status, out.getvalue() + err.getvalue()

    def judge(self, status, output):
        log = self.dir / 'log'
        log.write_text(output)
        return self.run_main('judge', str(self.list), 'x', 'TestX', str(status), str(log),
                             '/home/u/b.2=$TMP', '/usr/go=$GOROOT')

    def same_failure(self):
        """The pinned failure on another run and host: other times, addresses,
        directories and line numbers, a message repeated, other subtests."""
        return (FAILURE.format(tmp='/home/u/b.2', goroot='/usr/go', random=42)
                .replace('0xc000012000', '0xc0000aa000').replace('0.123s', '7.000s').replace('(0.00s)', '(1.50s)')
                .replace('testing.tRunner()', 'testing.other()').replace('x_test.go:12', 'x_test.go:19')
                .replace('=== RUN   TestX/0\n', '=== RUN   TestX/0\n=== RUN   TestX/1\n    x_test.go:19: mmap failed: '
                         'function not implemented\n').replace('--- FAIL: TestX/0', '--- PASS: TestX/0'))

    def test_the_pinned_failure_passes_across_runs_and_hosts(self):
        self.assertEqual(self.judge(1, self.same_failure()), (0, ''))
        warnings = ('NOTE: Picked up JDK_JAVA_OPTIONS: -Xss1m\nWARNING: a JVM warning\n'
                    '[0.012s][warning][cds] archive not used\n')
        self.assertEqual(self.judge(1, warnings + self.same_failure()), (0, ''))

    def test_a_new_way_of_failing_is_drift(self):
        same = self.same_failure()
        planted = [same.replace('function not implemented', 'permission denied'),
                   same.replace('panic: boom', 'panic: bang'),
                   same.replace('panic: boom [recovered]\n', ''),
                   same.replace('exit status 2', 'exit status 3'),
                   same.replace('--- FAIL: TestX (', '    x_test.go:15: more\n--- FAIL: TestX ('),
                   same + '# x\n./x.go:3:5: undefined: y\n']
        for output in planted:
            self.assertNotEqual(output, same)
            status, out = self.judge(1, output)
            self.assertEqual(status, 1, output)
            self.assertTrue(out.startswith('DRIFT x TestX: fails differently: signature '), out)
        for status, output in [(124, same), (2, same), (1, '')]:
            self.assertIn('DRIFT', self.judge(status, output)[1], f'status {status}')

    def test_an_unpinned_failure_may_differ_but_not_pass(self):
        self.list.write_text('x\nx TestX unpinned why not\n')
        self.assertEqual(self.judge(1, 'anything at all\n'), (0, ''))
        self.assertEqual(self.judge(124, ''), (0, ''))
        self.assertIn('STALE', self.judge(0, '--- PASS: TestX (0.00s)\n')[1])

    def test_a_pass_and_a_vanished_test_are_stale(self):
        status, out = self.judge(0, '=== RUN   TestX\n--- PASS: TestX (0.00s)\nPASS\n')
        self.assertEqual((status, out), (1, 'STALE x TestX: passes now, remove its line from std.txt\n'))
        status, out = self.judge(0, 'testing: warning: no tests to run\nPASS\n')
        self.assertEqual((status, out), (1, 'STALE x TestX: no such test failed\n'))

    def test_malformed_lists_are_refused(self):
        for text in ['x\nx TestX no signature here\n', 'x\nx TestX 0123456789abcdef\n',
                     'x TestX 0123456789abcdef reason\n', 'x\n' + 'x T 0123456789abcdef r\n' * 2]:
            self.list.write_text(text)
            self.assertEqual(self.run_main('check', str(self.list))[0], 2, text)

    def test_usage_and_empty_directory(self):
        self.assertEqual(self.run_main('frob')[0], 2)
        log = self.dir / 'log'
        log.write_text('')
        self.assertEqual(self.run_main('judge', str(self.list), 'x', 'TestX', '1', str(log), '=$TMP')[0], 2)

    def test_the_tracked_list(self):
        self.assertEqual(self.run_main('check', str(HERE / 'std.txt')), (0, ''))
        self.assertTrue(std_excl.exclusions(HERE / 'std.txt'))


if __name__ == '__main__':
    unittest.main()

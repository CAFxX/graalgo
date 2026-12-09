#!/usr/bin/env python3
"""Unit tests of the fuzz runner's pure parts (run by `make fuzz-newpath`
before the run): the generator is seeded, the minimizer keeps the failure
and drops the rest, the known-divergence register refuses an id that
docs/dev/bugs.md does not have, signatures collapse run-specific numbers, and
a divergence is gc's (gc-split) only when its unoptimized build behaves as
graalgo; a run past a time, memory or output bound is killed, and a run past
the last two fails under the program's name; generated programs stay within
them (built by $GO, else `go`).
"""
import argparse
import concurrent.futures
import contextlib
import importlib.util
import io
import os
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))


def load(name):
    """Imports test/fuzz/<name>.py by path (test/fuzz is no package)."""
    spec = importlib.util.spec_from_file_location(name, os.path.join(HERE, name + '.py'))
    assert spec is not None and spec.loader is not None, name
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


gen = load('gen')
run = load('run')


class FakeToolchain:
    """evaluate: 'diverge' while main.go still has the marker line and parses
    (balanced braces) — a stand-in for gc plus graalgo."""

    def __init__(self):
        self.calls = 0

    def evaluate(self, d):
        self.calls += 1
        with open(os.path.join(d, 'main.go')) as f:
            text = f.read()
        if text.count('{') != text.count('}'):
            return 'bad-program', 'gc build', ''
        if 'MARK()' in text:
            return 'diverge', 'stdout: x', {}
        return 'match', '', {}


class ScriptedToolchain(run.Toolchain):
    """The real evaluate over scripted legs: `legs` maps a built executable's
    name to (exit, stdout, stderr), or to None for a failed build."""

    def __init__(self, **legs):  # no setup.sh: nothing is built
        self.legs = {name.replace('_', '-') + '.bin': leg for name, leg in legs.items()}

    def build_gc(self, moddir, exe, *flags):
        name = os.path.basename(exe)
        want = ('-gcflags=all=-N -l',) if name == 'gc-noopt.bin' else ()
        assert flags == want, (name, flags)
        return self.build_gg(moddir, exe)

    def build_gg(self, moddir, exe):
        ok = self.legs[os.path.basename(exe)] is not None
        return subprocess.CompletedProcess([], 0 if ok else 1, '', '')

    def _run(self, exe, gg):
        return self.legs[os.path.basename(exe)]

    def normalize(self, text, gg):
        return text


class FuzzTest(unittest.TestCase):
    def test_oracle_split(self):
        a, b, c = (0, b'', 'a\n'), (0, b'', 'b\n'), (0, b'', 'c\n')
        crash = (2, b'', 'java.lang.AssertionError: x\n')
        for gc, gc_noopt, gg, want in (
                (a, a, a, 'match'),
                (a, a, b, 'diverge'),
                (a, b, b, 'gc-split'),
                (a, b, c, 'diverge'),
                (a, None, b, 'diverge'),  # no second opinion: graalgo stays blamed
                (a, (1, b'', 'b\n'), b, 'diverge'),  # the exit status counts
                (a, (0, b'x', 'b\n'), b, 'diverge'),  # so does stdout
                (a, crash, crash, 'gg-crash')):  # a crash is never gc's
            tc = ScriptedToolchain(gc=gc, gc_noopt=gc_noopt, gg=gg)
            self.assertEqual(tc.evaluate('m')[0], want, (gc, gc_noopt, gg))

    def test_generator_seeded(self):
        self.assertEqual(gen.generate(7), gen.generate(7))
        self.assertNotEqual(gen.generate(7), gen.generate(8))
        self.assertIn('package main', gen.generate(1))

    def test_generated_programs_stay_small(self):
        """gen:20795011 appended to a slice inside nested ranges over it: 3^20
        elements, which took gc, and the CI runner, past 16 GiB. gc's own
        build of it runs in a few MiB."""
        with tempfile.TemporaryDirectory() as d:
            run.materialize_source(gen.generate(20795011), d)
            exe = os.path.join(d, 'gc.bin')
            subprocess.run([os.environ.get('GO') or 'go', 'build', '-o', exe, '.'], cwd=d,
                           env=dict(os.environ, GOFLAGS='', CGO_ENABLED='0', GOTOOLCHAIN='local'),
                           check=True)
            rc, _, err = run.bounded_run([exe], 60, 256 << 20, 1 << 20)
        self.assertEqual(rc, 0, err[-2000:])

    def test_generated_programs_do_not_depend_on_cap(self):
        """gen:520795006374 sorted a slice and appended to it inside a range over
        it: whether the append reallocates (the array the loop keeps reading) is
        up to cap, which gc's escape analysis decides (BUG-0027), so gc's default
        build and its `-N -l` build printed different elements. Its program now
        runs the same under both. (The first assertion pins the shape the seed
        must keep: an append in a range body is clipped, so it always
        reallocates.)"""
        text = gen.generate(520795006374)
        self.assertIn('= append(slices.Clip(', text)
        go = os.environ.get('GO') or 'go'
        env = dict(os.environ, GOFLAGS='', CGO_ENABLED='0', GOTOOLCHAIN='local', GODEBUG='cpu.all=off')
        with tempfile.TemporaryDirectory() as d:
            run.materialize_source(text, d)
            legs = []
            for name, flags in (('opt', []), ('noopt', ['-gcflags=all=-N -l'])):
                exe = os.path.join(d, name + '.bin')
                subprocess.run([go, 'build', *flags, '-o', exe, '.'], cwd=d, env=env, check=True)
                legs.append(run.bounded_run([exe], 60, 256 << 20, 1 << 20, env=env))
        self.assertEqual(legs[0][0], legs[1][0], legs[0][2][-500:])
        self.assertEqual(legs[0][1:], legs[1][1:])

    def test_bounded_run(self):
        mib = 1 << 20
        hold = 'import time; b = b"x" * (128 << 20); time.sleep(600)'
        for script, want in (
                ('import sys; print("o"); print("e", file=sys.stderr); sys.exit(3)', 3),
                (hold, 'memory'),
                # the group's memory counts, not only the direct child's
                ('import subprocess, sys; subprocess.run([sys.executable, "-c", %r])' % hold,
                 'memory'),
                ('while True: print("x" * 4096)', 'output'),
                ('import sys\nwhile True: sys.stderr.write("x" * 4096)', 'output')):
            rc, out, err = run.bounded_run([sys.executable, '-c', script], 60, 64 * mib, mib)
            self.assertEqual(rc, want, (script, err[-500:]))
            self.assertLess(len(out) + len(err), 2 * mib, script)
            if want == 3:
                self.assertEqual((out, err), (b'o\n', b'e\n'))
        # what was written before a timeout is kept, streams closed or not
        # the child must start and print inside the limit, also on a loaded host;
        # the two waits overlap
        scripts = ('import time; print("o", flush=True); time.sleep(600)',
                   'import os, time; os.write(1, b"o\\n"); os.close(1); os.close(2); time.sleep(600)')
        with concurrent.futures.ThreadPoolExecutor() as pool:
            runs = pool.map(lambda s: run.bounded_run([sys.executable, '-c', s], 5, 64 * mib, mib),
                            scripts)
            for script, got in zip(scripts, runs):
                self.assertEqual(got[:2], ('timeout', b'o\n'), script)

    def test_over_budget_fails_by_name(self):
        ok = (0, b'', '')
        for gc, gg, sig in ((('memory', b'', ''), None, 'gc memory'),
                            (('output', b'', ''), None, 'gc output'),
                            (ok, ('memory', b'', ''), 'graalgo memory'),
                            (ok, ('output', b'', ''), 'graalgo output')):
            # gg None: graalgo's leg must not run once gc is over budget
            tc = ScriptedToolchain(gc=gc, gg=gg or ())
            if gg is None:
                del tc.legs['gg.bin']
                tc.build_gg = lambda *_: subprocess.CompletedProcess([], 0, '', '')
            self.assertEqual(tc.evaluate('m')[:2], ('over-budget', sig))
            self.assertEqual(run.sig_key('over-budget', sig), ('over-budget', sig))
        out = io.StringIO()
        args = argparse.Namespace(corpus=False, programs=[__file__], gen=0, seed=1,
                                  minimize=None, report=None, keep=None, v=True)
        tc = ScriptedToolchain(gc=('memory', b'', ''))
        tc.build_gg = lambda *_: subprocess.CompletedProcess([], 0, '', '')
        with tempfile.TemporaryDirectory() as d, contextlib.redirect_stdout(out), \
                mock.patch.object(run, 'Toolchain', lambda _: tc):
            self.assertEqual(run.run(args, d), 1)
        self.assertIn('NEW test/fuzz/test_fuzz.py [over-budget] gc memory', out.getvalue())

    def test_one_panic_per_statement(self):
        """Which of two panics of one statement comes first is unspecified, and gc's choice
        follows its compiler passes (the nightly divergences of 2026-11-28..30: gc's
        "slice bounds out of range [2:1]" against graalgo's "integer divide by zero" in one
        composite literal): no generated statement holds two operations that may panic. The
        seeds are those nights' programs and a range; the planted budget proves the
        accounting sees statements with more."""
        seeds = [20786280, 20786295, 520785000423, 520786000115, 520787000097] + list(range(60))

        def most(budget):
            worst = 0
            for s in seeds:
                g = gen.Gen(s)
                g.RISKS_PER_STMT = budget
                g.program()
                worst = max(worst, g.max_stmt_risks)
            return worst

        self.assertEqual(most(1), 1)
        self.assertGreater(most(99), 1)

    def test_minimize_keeps_failure(self):
        src = '\n'.join(['package main', '', 'func a() {', '\tx := 1', '\t_ = x', '}', '',
                         'func main() {', '\tfor i := 0; i < 3; i++ {', '\t\tprintln(i)', '\t}',
                         '\tMARK()', '\tprintln("tail")', '}', ''])
        tc = FakeToolchain()
        with tempfile.TemporaryDirectory() as w:
            out = run.minimize(tc, src, ('diverge', 'stdout'), w, lambda *_: None)
        self.assertIn('MARK()', out)
        self.assertNotIn('println(i)', out)
        self.assertNotIn('func a()', out)
        self.assertLess(len(out.split('\n')), 6)

    def test_blocks(self):
        src = ['func f() {', '\tif x {', '\t\ta()', '\t} else {', '\t\tb()', '\t}', '}', 'var y = 1']
        self.assertEqual(run.blocks(src), [(0, 6), (1, 5)])

    def test_known_requires_bug_row(self):
        with tempfile.NamedTemporaryFile('w', suffix='.txt', delete=False) as f:
            f.write('test/fuzz/x.go BUG-9999 diverge stdout: x\n')
        try:
            with self.assertRaises(SystemExit), contextlib.redirect_stderr(io.StringIO()):
                run.load_known(f.name)
        finally:
            os.unlink(f.name)

    def test_known_parses(self):
        known = run.load_known(os.path.join(run.HERE, 'known.txt'))
        for prog, (_bug, cls, _sig) in known.items():
            self.assertTrue(os.path.exists(os.path.join(run.ROOT, prog)), prog)
            self.assertIn(cls, ('diverge', 'gc-split', 'gg-crash', 'gg-build', 'timeout'))

    def test_sig_text(self):
        self.assertEqual(run.sig_text('main.go:12:3: x 0x1f'), run.sig_text('main.go:9:1: x 0xab'))
        self.assertEqual(run.sig_key('diverge', 'stdout: gc=1 gg=2'), ('diverge', 'stdout'))


if __name__ == '__main__':
    unittest.main()

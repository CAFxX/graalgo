#!/usr/bin/env python3
"""Unit tests of the fuzz runner's pure parts (run by `make fuzz-newpath`
before the run): the generator is seeded, the minimizer keeps the failure
and drops the rest, the known-divergence register refuses an id that
docs/dev/bugs.md does not have, signatures collapse run-specific numbers, and
a divergence is excused only when gc's unoptimized build behaves as graalgo.
"""
import argparse
import contextlib
import importlib.util
import io
import os
import subprocess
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
        ok = self.legs[os.path.basename(exe)] is not None
        return subprocess.CompletedProcess(flags, 0 if ok else 1, '', '')

    build_gg = build_gc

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
                (a, crash, crash, 'gg-crash')):  # a crash is never excused
            tc = ScriptedToolchain(gc=gc, gc_noopt=gc_noopt, gg=gg)
            self.assertEqual(tc.evaluate('m')[0], want, (gc, gc_noopt, gg))

    def test_split_is_reported_and_passes(self):
        for cls, status, line in (('gc-split', 0, 'GC-SPLIT '), ('diverge', 1, 'NEW ')):
            tc = mock.Mock()
            tc.evaluate.return_value = (cls, 'stdout: x', {})
            args = argparse.Namespace(programs=[os.path.join(run.HERE, 'gen.py')], corpus=False,
                                      gen=0, seed=1, minimize=None, report=None, keep=None, v=False)
            with tempfile.TemporaryDirectory() as w, mock.patch.object(run, 'Toolchain', return_value=tc), \
                    contextlib.redirect_stdout(io.StringIO()) as out:
                self.assertEqual(run.run(args, w), status, cls)
            self.assertIn(line + 'test/fuzz/gen.py [%s]' % cls, out.getvalue())

    def test_generator_seeded(self):
        self.assertEqual(gen.generate(7), gen.generate(7))
        self.assertNotEqual(gen.generate(7), gen.generate(8))
        self.assertIn('package main', gen.generate(1))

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
            self.assertIn(cls, ('diverge', 'gg-crash', 'gg-build', 'timeout'))

    def test_sig_text(self):
        self.assertEqual(run.sig_text('main.go:12:3: x 0x1f'), run.sig_text('main.go:9:1: x 0xab'))
        self.assertEqual(run.sig_key('diverge', 'stdout: gc=1 gg=2'), ('diverge', 'stdout'))


if __name__ == '__main__':
    unittest.main()

#!/usr/bin/env python3
"""Regression tests for replay.py (native fuzz differential replay).

Pins the fix for the zero-coverage bug: replay used to read only
testdata/fuzz/ — which `go test -fuzz` never populates with
mutations (fuzz cache) or seeds (written nowhere) — and silently
materialized zero programs. Now seeds are required, mutated inputs
come from the fuzz cache dir, shortfalls fail loud, and unparseable
entries are fatal instead of skipped.

Run: python3 test/differential/fuzz/test_replay.py
"""
import os
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
REPLAY = os.path.join(HERE, 'replay.py')

# One seed per target, in corpus-file format, covering every arg
# shape (string, []byte, int, multi-arg).
SEEDS = {
    'FuzzStringsToUpper': 'string("hello")',
    'FuzzStringsToLower': 'string("HELLO")',
    'FuzzStringsTrimSpace': 'string("  x  ")',
    'FuzzStringsCount': 'string("hello")\nstring("l")',
    'FuzzStringsReplaceAll': 'string("hello")\nstring("l")\nstring("L")',
    'FuzzStrconvAtoi': 'string("42")',
    'FuzzStrconvItoa': 'int(42)',
    'FuzzBytesToUpper': '[]byte("hello")',
}


def write_corpus(root, entries):
    """entries: {target: [corpus-body, ...]} -> root/FuzzXxx/<n> files."""
    for target, bodies in entries.items():
        cdir = os.path.join(root, target)
        os.makedirs(cdir, exist_ok=True)
        for i, body in enumerate(bodies):
            with open(os.path.join(cdir, f'entry{i}'), 'w') as f:
                f.write('go test fuzz v1\n' + body + '\n')


class ReplayTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.seeds = os.path.join(self.tmp.name, 'seeds')
        self.cache = os.path.join(self.tmp.name, 'cache')
        self.out = os.path.join(self.tmp.name, 'out')
        write_corpus(self.seeds, {t: [b] for t, b in SEEDS.items()})

    def run_replay(self, *extra):
        return subprocess.run(
            [sys.executable, REPLAY, '--seeds', self.seeds,
             '--fuzzdir', self.cache, '--out', self.out, *extra],
            capture_output=True, text=True)

    def programs(self):
        if not os.path.isdir(self.out):
            return []
        return sorted(d for d in os.listdir(self.out)
                      if os.path.isfile(os.path.join(self.out, d, 'main.go')))

    def test_seeds_and_mutations_materialize(self):
        # A mutated entry that is not a seed must appear in the
        # replay corpus: this is the coverage that was zero.
        write_corpus(self.cache, {
            'FuzzStringsToUpper': ['string("mutated-\\x8e\\x8e")'],
            'FuzzStrconvItoa': ['int(-7)'],
        })
        r = self.run_replay('--require-mutated')
        self.assertEqual(r.returncode, 0, r.stderr)
        # 8 seeds + 2 mutations, all unique.
        self.assertEqual(len(self.programs()), 10)
        self.assertIn('mutated=1', r.stdout)
        upper = [p for p in self.programs()
                 if p.startswith('FuzzStringsToUpper_')]
        self.assertEqual(len(upper), 2)
        bodies = ''
        for p in upper:
            with open(os.path.join(self.out, p, 'main.go')) as f:
                bodies += f.read()
        self.assertIn(r'"mutated-\x8e\x8e"', bodies)
        self.assertIn('"hello"', bodies)

    def test_missing_seeds_fail_loud(self):
        # The original bug shape: no seed corpus at all.
        r = subprocess.run(
            [sys.executable, REPLAY, '--seeds',
             os.path.join(self.tmp.name, 'absent'),
             '--out', self.out],
            capture_output=True, text=True)
        self.assertNotEqual(r.returncode, 0)
        self.assertIn('ERROR', r.stderr)

    def test_empty_seed_target_fails_loud(self):
        cdir = os.path.join(self.seeds, 'FuzzBytesToUpper')
        for fn in os.listdir(cdir):
            os.remove(os.path.join(cdir, fn))
        r = self.run_replay()
        self.assertNotEqual(r.returncode, 0)
        self.assertIn('FuzzBytesToUpper', r.stderr)

    def test_require_mutated_with_no_mutations_fails_loud(self):
        # Cache dir absent entirely (fuzzing produced nothing
        # replayable): seed-only replay must not pass as fuzzing.
        r = self.run_replay('--require-mutated')
        self.assertNotEqual(r.returncode, 0)
        self.assertIn('no mutated inputs', r.stderr)

    def test_seed_only_replay_without_require_mutated(self):
        r = self.run_replay()
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(len(self.programs()), 8)

    def test_mutation_equal_to_seed_deduped_but_floor_holds(self):
        write_corpus(self.cache, {
            'FuzzStringsToUpper': ['string("hello")', 'string("new")'],
        })
        r = self.run_replay('--require-mutated')
        self.assertEqual(r.returncode, 0, r.stderr)
        upper = [p for p in self.programs()
                 if p.startswith('FuzzStringsToUpper_')]
        self.assertEqual(len(upper), 2)  # seed + one new mutation

    def test_unparseable_entry_is_fatal_not_skipped(self):
        write_corpus(self.cache, {
            'FuzzStringsToUpper': ['string("\\u2028sep")', 'bogus(1)'],
        })
        r = self.run_replay('--require-mutated')
        self.assertNotEqual(r.returncode, 0)
        self.assertIn('ERROR', r.stderr)

    def test_unicode_escape_decodes_byte_exact(self):
        # strconv.Quote emits \u escapes for non-printable runes;
        # the old decoder crashed on them and the entry was skipped.
        write_corpus(self.cache, {
            'FuzzStringsToUpper': ['string("\\u2028\\u00a0\\xff")'],
        })
        r = self.run_replay('--require-mutated')
        self.assertEqual(r.returncode, 0, r.stderr)
        upper = [p for p in self.programs()
                 if p.startswith('FuzzStringsToUpper_')]
        bodies = ''
        for p in upper:
            with open(os.path.join(self.out, p, 'main.go')) as f:
                bodies += f.read()
        # U+2028 = e2 80 a8, U+00A0 = c2 a0, then raw ff byte.
        self.assertIn(r'"\xe2\x80\xa8\xc2\xa0\xff"', bodies)

    def test_wrong_arg_type_is_fatal(self):
        write_corpus(self.cache, {'FuzzStrconvItoa': ['string("42")']})
        r = self.run_replay()
        self.assertNotEqual(r.returncode, 0)
        self.assertIn('ERROR', r.stderr)


if __name__ == '__main__':
    unittest.main(verbosity=2)

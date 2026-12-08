#!/usr/bin/env python3
"""Planted-violation test of check_gofmt.py (the real tree is check-repo's run)."""
import os
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import check_gofmt as c  # noqa: E402

GOOD = 'package p\n\nvar x = 1\n'
UNFORMATTED = 'package p\n\nvar x   = 1\n'
BROKEN = 'package p\n\nfunc {\n'


class T(unittest.TestCase):
    def run_on(self, files, staged=True):
        with tempfile.TemporaryDirectory() as d:
            subprocess.run(['git', 'init', '-q', d], check=True)
            for name, text in files.items():
                path = os.path.join(d, name)
                os.makedirs(os.path.dirname(path), exist_ok=True)
                with open(path, 'w') as f:
                    f.write(text)
            if staged:
                subprocess.run(['git', '-C', d, 'add', '-A'], check=True)
            return c.violations(d)

    def test_formatted_and_exempt_pass(self):
        self.assertEqual(self.run_on({
            'a/ok.go': GOOD,
            'docs/archive/old.go': UNFORMATTED,
            'test/corpus/p.go': UNFORMATTED,
            't/testdata/_broken/main.go': BROKEN,
        }), [])

    def test_planted_violations_fail(self):
        for staged in (True, False):
            self.assertEqual(self.run_on({'a/ok.go': GOOD, 'a/bad_test.go': UNFORMATTED}, staged),
                             ['a/bad_test.go'])
        bad = self.run_on({'a/broken.go': BROKEN})
        self.assertTrue(bad and bad[0].startswith('a/broken.go:'), bad)

    def test_nothing_to_check_fails(self):
        self.assertEqual(len(self.run_on({'a/readme.txt': ''})), 1)


if __name__ == '__main__':
    unittest.main()

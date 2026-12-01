#!/usr/bin/env python3
"""Tests for check_bug_ids.py: a planted duplicate register row and a
planted citation of an unregistered id must fail; a clean tree passes.

Run: python3 .github/scripts/test_check_bug_ids.py
"""

import atexit
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import check_bug_ids as g  # noqa: E402

# Ids are assembled at run time so the gate scanning this file sees none.
A, B, FAKE = "BUG" + "-0001", "BUG" + "-0002", "BUG" + "-0777"
REG = f"# Bugs\n\n| Id | What |\n|---|---|\n| {A} | one |\n| {B} | two |\n"


def tree(files):
    d = Path(tempfile.mkdtemp())
    atexit.register(shutil.rmtree, d, True)
    for rel, content in files.items():
        p = d / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(content)
    return d


def run(files):
    return g.scan(tree(files), files=list(files))


class BugIdGate(unittest.TestCase):
    def test_clean(self):
        self.assertEqual(run({g.REGISTER: REG, "x.yaml": f"detail: {A} and {B}\n"}), [])

    def test_duplicate_row_fails(self):
        errs = run({g.REGISTER: REG + f"| {A} | another bug, same id |\n"})
        self.assertEqual(len(errs), 1, errs)
        self.assertIn(f"{A} has 2 rows", errs[0])

    def test_unregistered_citation_fails(self):
        errs = run({g.REGISTER: REG, "src/a.go": f"// see {B}\n// TEMPORARY ({FAKE})\n"})
        self.assertEqual(errs, [f"src/a.go:2: {FAKE} has no row in {g.REGISTER}"])

    def test_mention_in_prose_is_not_a_row(self):
        # a row is `| BUG-NNNN |` at the start of a line; a cross-reference
        # in another row's text neither defines nor duplicates an id
        errs = run({g.REGISTER: REG + f"| {B[:-1]}3 | dup of {A} |\n"})
        self.assertEqual(errs, [])

    def test_missing_register_fails(self):
        self.assertEqual(run({"a.txt": "x\n"}), [f"{g.REGISTER}: missing"])

    def test_fixture_files_are_skipped(self):
        self.assertTrue(g.FIXTURES.match("test/fuzz/test_fuzz.py"))
        self.assertFalse(g.FIXTURES.match("test/fuzz/gen.py"))


if __name__ == "__main__":
    unittest.main()

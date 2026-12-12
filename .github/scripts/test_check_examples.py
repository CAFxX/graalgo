#!/usr/bin/env python3
"""Tests for check_examples.py: each rule has a planted violation that must be
reported; a clean tree passes.

Run: python3 .github/scripts/test_check_examples.py
"""

import atexit
import shutil
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import check_examples as g  # noqa: E402

INDEX = """# examples

| Example | Shows | Status |
|---|---|---|
| [hello](hello/README.md) | greeting | runs |
| [later](later/README.md) | a thing | (planned) |
"""
README = "# hello\n\nx\n\n## Run\n\n```sh\ngo run .\n```\n\n## Expected output\n\n```\nhi\n```\n"
CLEAN = {
    "examples/README.md": INDEX,
    "examples/hello/README.md": README,
    "examples/hello/go.mod": "module hello\n",
    "examples/hello/main.go": "package main\n\nfunc main() {}\n",
    "examples/hello/expected/run.out": "hi\n",
    "examples/later/README.md": "# later (planned)\n\nnot yet\n",
}


def tree(files):
    d = Path(tempfile.mkdtemp())
    atexit.register(shutil.rmtree, d, True)
    for rel, content in files.items():
        p = d / rel
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(content)
    return d


def scan(**changes):
    """The clean tree with `changes` applied (None deletes a file)."""
    files = {**CLEAN, **changes}
    return g.scan(tree({k: v for k, v in files.items() if v is not None}))


class ExamplesGate(unittest.TestCase):
    def assertOne(self, errs, text):
        self.assertEqual(len(errs), 1, errs)
        self.assertIn(text, errs[0])

    def test_clean(self):
        self.assertEqual(scan(), [])

    def test_missing_index_row(self):
        self.assertOne(scan(**{"examples/README.md": INDEX.replace("| [hello](hello/README.md) | greeting | runs |\n", "")}),
                       "no table row linking hello/README.md")

    def test_index_row_of_missing_directory(self):
        self.assertOne(scan(**{"examples/README.md": INDEX + "| [gone](gone/README.md) | x | runs |\n"}),
                       "gone links a directory that does not exist")

    def test_missing_readme(self):
        self.assertOne(scan(**{"examples/hello/README.md": None}), "no README.md")

    def test_readme_without_expected_output_verbatim(self):
        self.assertOne(scan(**{"examples/hello/expected/run.out": "hi\nmore\n"}),
                       "does not contain expected/run.out verbatim")

    def test_readme_without_sections(self):
        errs = scan(**{"examples/hello/README.md": "# hello\n\nhi\n"})
        self.assertEqual(len(errs), 2, errs)

    def test_main_without_run_out(self):
        self.assertOne(scan(**{"examples/hello/expected/run.out": None}), "expected/run.out is missing")

    def test_tests_need_test_out(self):
        self.assertOne(scan(**{"examples/hello/x_test.go": "package main\n"}), "expected/test.out is missing")

    def test_test_out_without_tests(self):
        self.assertOne(scan(**{"examples/hello/expected/test.out": "ok\n"}), "expected/test.out without a test")

    def test_stray_expected_file(self):
        self.assertOne(scan(**{"examples/hello/expected/notes.txt": "x"}), "not an expected file")

    def test_status_zero_or_garbage(self):
        self.assertOne(scan(**{"examples/hello/expected/status": "0\n"}), "non-zero exit status")
        self.assertOne(scan(**{"examples/hello/expected/status": "boom\n"}), "non-zero exit status")
        self.assertEqual(scan(**{"examples/hello/expected/status": "3\n"}), [])

    def test_nothing_to_run(self):
        errs = scan(**{"examples/hello/main.go": "package hello\n", "examples/hello/expected/run.out": None})
        self.assertOne(errs, "nothing for the gate to run")

    def test_runnable_titled_planned(self):
        errs = scan(**{"examples/hello/README.md": README.replace("# hello", "# hello (planned)")})
        self.assertOne(errs, "title says (planned)")

    def test_testargs_and_via_go_run_need_their_subject(self):
        self.assertOne(scan(**{"examples/hello/testargs": "-v\n"}), "testargs without tests")
        errs = scan(**{"examples/hello/main.go": "package hello\n", "examples/hello/a_test.go": "package hello\n",
                       "examples/hello/expected/run.out": None, "examples/hello/expected/test.out": "hi\n",
                       "examples/hello/via-go-run": ""})
        self.assertOne(errs, "via-go-run without a main package")

    def test_graalgo_only_needs_both_builds(self):
        both = {"examples/hello/graalgo-only": "",
                "examples/hello/main.go": "//go:build graalgo\n\npackage main\n\nfunc main() {}\n",
                "examples/hello/main_gc.go": "//go:build !graalgo\n\npackage main\n\nfunc main() {}\n"}
        self.assertEqual(scan(**both), [])
        self.assertOne(scan(**{**both, "examples/hello/main_gc.go": None}),
                       "graalgo-only without a main package file under //go:build !graalgo")
        self.assertOne(scan(**{**both, "examples/hello/main.go": "package main\n\nfunc main() {}\n"}),
                       "graalgo-only without a main package file under //go:build graalgo")
        self.assertOne(scan(**{**both, "examples/hello/a_test.go": "package main\n",
                               "examples/hello/expected/test.out": "hi\n"}),
                       "graalgo-only with tests")

    def test_planned_with_code(self):
        self.assertOne(scan(**{"examples/later/Host.java": "class Host {}"}), "code that is not run is not an example")

    def test_planned_title_required_without_go_mod(self):
        self.assertOne(scan(**{"examples/later/README.md": "# later\n"}), "title must say (planned)")

    def test_index_row_status_must_match(self):
        self.assertOne(scan(**{"examples/README.md": INDEX.replace("| runs |", "| (planned) |")}),
                       "the row of hello has (planned)")
        self.assertOne(scan(**{"examples/README.md": INDEX.replace("a thing | (planned)", "a thing | runs")}),
                       "the row of later lacks (planned)")

    def test_no_examples_dir(self):
        self.assertEqual(g.scan(tree({"x": ""})), ["examples/: missing"])


if __name__ == "__main__":
    unittest.main()

#!/usr/bin/env python3
"""Tests of pathfilter.py: the selection of path-filtered gates in pre-land."""
import contextlib
import io
import os
import random
import re
import subprocess
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import pathfilter  # noqa: E402

ROOT = pathfilter.ROOT
WORKFLOW = ".github/workflows/w.yml"
YML = """name: w
# a comment
on:
  push:
    branches: [master]
    paths:
      - 'src/**'
      - "Makefile"   # trailing comment
      - 'a/*.txt'
  pull_request:
    branches: [master]
    paths:
      - 'src/**'
      - "Makefile"
      - 'a/*.txt'
  workflow_dispatch:
jobs:
  j:
    steps:
      - 'not/a/path/**'
"""


class Parse(unittest.TestCase):
    def test_paths(self):
        self.assertEqual(pathfilter.workflow_paths(YML), ["src/**", "Makefile", "a/*.txt"])

    def test_refuses_what_it_does_not_understand(self):
        for text, want in (
                (YML.replace("      - 'a/*.txt'\n  workflow", "  workflow"), "differ"),
                ("on:\n  push:\n    branches: [master]\n", "no `paths:`"),
                (YML.replace("    paths:", "    paths-ignore:", 1), "paths-ignore"),
                (YML.replace("    paths:", "    paths: [x]", 1), "block"),
        ):
            with self.assertRaisesRegex(pathfilter.FilterError, re.escape(want)):
                pathfilter.workflow_paths(text)
        for p in ("a?", "[ab]", "!docs/**", "a+"):
            with self.assertRaises(pathfilter.FilterError):
                pathfilter.compile_pattern(p)

    def test_matching_property(self):
        # `dir/**` is "under dir/", a literal is itself, `dir/*.x` is one level:
        # checked against that definition over random paths.
        rng = random.Random(1)
        names = ["src", "a", "srcx", "Makefile", "b.txt", "c.go", "txt"]
        for _ in range(3000):
            path = "/".join(rng.choice(names) for _ in range(rng.randint(1, 4)))
            parts = path.split("/")
            want = (path.startswith("src/") or path == "Makefile"
                    or (len(parts) == 2 and parts[0] == "a" and parts[1].endswith(".txt")))
            got = bool(pathfilter.matching([path], pathfilter.workflow_paths(YML)))
            self.assertEqual(got, want, path)


class Select(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.d = self.tmp.name
        saved = os.environ.pop("GATE_BASE", None)
        if saved is not None:
            self.addCleanup(os.environ.__setitem__, "GATE_BASE", saved)
        self.addCleanup(os.environ.pop, "GATE_BASE", None)
        self.git("init", "-q", "-b", "master")
        for f, text in ((WORKFLOW, YML), ("src/x/y.go", "y\n"), ("docs/d.md", "d\n"), (".gitignore", "ran\n")):
            self.write(f, text)
        self.commit()
        self.git("checkout", "-q", "-b", "lane")

    def git(self, *args):
        return subprocess.run(["git", "-C", self.d, "-c", "user.name=t", "-c", "user.email=t@t"] + list(args),
                              check=True, capture_output=True, text=True).stdout.strip()

    def write(self, path, text):
        full = os.path.join(self.d, path)
        os.makedirs(os.path.dirname(full), exist_ok=True)
        with open(full, "w") as f:
            f.write(text)

    def commit(self):
        self.git("add", "-A")
        self.git("commit", "-q", "-m", "c")

    def run_filter(self, script="open('ran','w')", workflow=WORKFLOW):
        marker = os.path.join(self.d, "ran")
        if os.path.exists(marker):
            os.remove(marker)
        with contextlib.redirect_stdout(io.StringIO()) as out, contextlib.redirect_stderr(out):
            rc = pathfilter.main(["x", workflow, "--", sys.executable, "-c", script], root=self.d)
        return rc, os.path.exists(marker), out.getvalue()

    def assert_runs(self, want):
        rc, ran, out = self.run_filter()
        self.assertEqual((rc, ran), (0, want), out)
        self.assertEqual("skipped" in out, not want, out)

    def test_unaffected_changes_skip(self):
        self.assert_runs(False)  # no change at all
        self.write("docs/d.md", "changed\n")
        self.write("docs/new.md", "new\n")
        self.assert_runs(False)
        self.commit()
        self.assert_runs(False)

    def test_every_kind_of_affecting_change_runs(self):
        def delete():
            os.remove(os.path.join(self.d, "src/x/y.go"))

        for name, change in (
                ("modified, uncommitted", lambda: self.write("src/x/y.go", "z\n")),
                ("untracked", lambda: self.write("src/new.go", "n\n")),
                ("deleted", delete),
                ("renamed out of the filtered tree", lambda: self.git("mv", "src/x/y.go", "docs/y.go")),
                ("literal pattern", lambda: self.write("Makefile", "all:\n")),
        ):
            for committed in (False, True):
                with self.subTest(name, committed=committed):
                    self.git("reset", "-q", "--hard", "master")
                    self.git("clean", "-qfd")
                    change()
                    if committed:
                        self.commit()
                    self.assert_runs(True)

    def test_gate_base_overrides_the_merge_base(self):
        self.git("checkout", "-q", "master")
        before = self.git("rev-parse", "HEAD")
        self.write("src/x/y.go", "z\n")
        self.commit()
        self.assert_runs(False)  # on master the merge-base is HEAD
        os.environ["GATE_BASE"] = before
        self.assert_runs(True)

    def test_no_base_runs(self):
        self.git("branch", "-q", "-D", "master")
        self.assert_runs(True)

    def test_status_and_errors(self):
        self.write("src/x/y.go", "z\n")
        self.assertEqual(self.run_filter("raise SystemExit(7)")[0], 7)
        rc, ran, out = self.run_filter(workflow="no/such.yml")
        self.assertEqual((rc, ran), (2, False), out)
        self.write(WORKFLOW, "on:\n  push:\n")
        rc, ran, out = self.run_filter()
        self.assertEqual((rc, ran), (2, False), out)
        with contextlib.redirect_stderr(io.StringIO()):
            self.assertEqual(pathfilter.main(["x", WORKFLOW]), 2)


class Repo(unittest.TestCase):
    """The real workflow and the real pre-land rule."""

    def read(self, path):
        with open(os.path.join(ROOT, path)) as f:
            return f.read()

    def test_conformance_workflow(self):
        patterns = pathfilter.workflow_paths(self.read(".github/workflows/conformance.yml"))
        touched = ["internal/backend/truffle/src/A.java", "internal/toolexec/syscalls/table.txt",
                   "stdlib/fork/runtime/x.go", "test/differential/run_conformance.sh", "Makefile"]
        self.assertEqual(pathfilter.matching(touched + ["docs/dev/bugs.md", "AGENTS.md"], patterns), touched)

    def test_pre_land_runs_it_through_the_filter(self):
        makefile = self.read("Makefile")
        pre_land = re.search(r"^pre-land:.*\n((?:[\t ].*\n|\n)*)", makefile, re.M).group(1)
        self.assertIn("test-conformance-affected", pre_land)
        rule = re.search(r"^test-conformance-affected:.*\n((?:\t.*\n)*)", makefile, re.M).group(1)
        self.assertIn("pathfilter.py .github/workflows/conformance.yml --", rule)
        self.assertIn("test-conformance", rule.split(" -- ", 1)[1])


if __name__ == "__main__":
    unittest.main()

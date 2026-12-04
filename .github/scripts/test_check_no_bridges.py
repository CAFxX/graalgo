#!/usr/bin/env python3
"""Tests for check_no_bridges.py: every rule fails on a planted diff, and the
narrowing, rewrap, import and test-file shapes that once misfired pass.

Run: python3 .github/scripts/test_check_no_bridges.py

The fixtures are diffs of a long wrapped `case` list of std package names,
the shape the 2026-11-05 review findings were found on: the anchored `case`
pattern (F1), wrapped-list handling in both directions (F2) and the
import-block negative that the stateless reading of F2 would have
false-positived on.
"""

import contextlib
import io
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import check_no_bridges as cnb

# The list shrinks: every package of the added line was in the removed one.
NARROWING = """\
diff --git a/internal/toolexec/emit/loader.go b/internal/toolexec/emit/loader.go
index 3239f8e3..572e12b3 100644
--- a/internal/toolexec/emit/loader.go
+++ b/internal/toolexec/emit/loader.go
@@ -440,5 +440,5 @@ func resolve(path string) {
 \tswitch path {
-\tcase "runtime", "fmt", "sync", "time",
+\tcase "time",
 \t\t"encoding/xml", "encoding/csv",
"""

# A genuinely new package-name conditional in shipped code.
NEW_CONDITIONAL = """\
diff --git a/internal/toolexec/emit/loader.go b/internal/toolexec/emit/loader.go
index 3239f8e3..572e12b3 100644
--- a/internal/toolexec/emit/loader.go
+++ b/internal/toolexec/emit/loader.go
@@ -440,5 +440,5 @@ func resolve(path string) {
 \tswitch path {
 \tcase "time", "context",
+\tcase "os", "net",
 \t\t"encoding/xml",
"""

# The added line keeps "time" but adds "fmt", which no removed line mentioned.
WIDENING = """\
diff --git a/internal/toolexec/emit/loader.go b/internal/toolexec/emit/loader.go
index 3239f8e3..572e12b3 100644
--- a/internal/toolexec/emit/loader.go
+++ b/internal/toolexec/emit/loader.go
@@ -440,5 +440,5 @@ func resolve(path string) {
 \tswitch path {
-\tcase "time", "context",
+\tcase "time", "context", "fmt",
 \t\t"encoding/xml",
"""

# Test files are not shipped code.
TEST_FILE_CONDITIONAL = """\
diff --git a/internal/toolexec/emit/loader_test.go b/internal/toolexec/emit/loader_test.go
index 3239f8e3..572e12b3 100644
--- a/internal/toolexec/emit/loader_test.go
+++ b/internal/toolexec/emit/loader_test.go
@@ -440,5 +440,5 @@ func resolve(path string) {
 \tswitch path {
+\tcase "fmt":
 \t\t"encoding/xml",
"""

# F1: a comment, an identifier ending in "case" and prose containing it.
NON_CASE_LINES = """\
diff --git a/internal/toolexec/emit/loader.go b/internal/toolexec/emit/loader.go
index 3239f8e3..572e12b3 100644
--- a/internal/toolexec/emit/loader.go
+++ b/internal/toolexec/emit/loader.go
@@ -440,5 +440,5 @@ func resolve(path string) {
 \tswitch path {
+\t// edge case: prefer "fmt" over "os" here
+\ttestcase := "fmt"
+\t// lowercase "sync" handling
 \t\t"encoding/xml",
"""

# F2: widening on a continuation line under an unchanged `case` line.
CONTINUATION_WIDENING = """\
diff --git a/internal/toolexec/emit/loader.go b/internal/toolexec/emit/loader.go
index 3239f8e3..572e12b3 100644
--- a/internal/toolexec/emit/loader.go
+++ b/internal/toolexec/emit/loader.go
@@ -440,5 +440,5 @@ func resolve(path string) {
 \tswitch path {
 \tcase "time", "context", "errors",
-\t\t"encoding/xml", "encoding/csv",
+\t\t"os", "net", "encoding/xml", "encoding/csv",
 \t\t"encoding/base32",
"""

# The same with the `case` line outside the hunk: the trailing comma tells.
DEEP_CONTINUATION_WIDENING = """\
diff --git a/internal/toolexec/emit/loader.go b/internal/toolexec/emit/loader.go
index 3239f8e3..572e12b3 100644
--- a/internal/toolexec/emit/loader.go
+++ b/internal/toolexec/emit/loader.go
@@ -441,3 +441,3 @@ func resolve(path string) {
 \t\t"encoding/xml", "encoding/csv",
-\t\t"encoding/base32", "encoding/base64",
+\t\t"os", "encoding/base32", "encoding/base64",
 \t\t"encoding/ascii85", "encoding":
"""

# "os" moves from a continuation line onto the `case` line: no change.
PURE_REWRAP = """\
diff --git a/internal/toolexec/emit/loader.go b/internal/toolexec/emit/loader.go
index 3239f8e3..572e12b3 100644
--- a/internal/toolexec/emit/loader.go
+++ b/internal/toolexec/emit/loader.go
@@ -440,5 +440,5 @@ func resolve(path string) {
 \tswitch path {
-\tcase "time", "context",
-\t\t"os",
+\tcase "time", "context", "os",
 \t\t"encoding/xml",
"""

# A bare quoted line without `case` above or trailing punctuation: an import.
IMPORT_ADDITION = """\
diff --git a/internal/toolexec/emit/loader.go b/internal/toolexec/emit/loader.go
index 3239f8e3..572e12b3 100644
--- a/internal/toolexec/emit/loader.go
+++ b/internal/toolexec/emit/loader.go
@@ -1,5 +1,6 @@ package emit
 import (
 \t"fmt"
+\t"os"
 \t"time"
 )
"""

# A stub that fails fast instead of being implemented.
PANIC_STUB = """\
diff --git a/internal/toolexec/emit/loader.go b/internal/toolexec/emit/loader.go
index 3239f8e3..572e12b3 100644
--- a/internal/toolexec/emit/loader.go
+++ b/internal/toolexec/emit/loader.go
@@ -440,5 +440,5 @@ func resolve(path string) {
 func lower() {
+\tpanic("not implemented")
 }
"""

NEW_SYNTH_FILE = """\
diff --git a/internal/toolexec/synth_foo.go b/internal/toolexec/synth_foo.go
new file mode 100644
index 00000000..59d7cefb
--- /dev/null
+++ b/internal/toolexec/synth_foo.go
@@ -0,0 +1,1 @@
+package toolexec
"""


class TestNoBridgesGate(unittest.TestCase):
    def flagged(self, diff, rule):
        errs = cnb.check_no_bridges(diff)
        self.assertTrue(any(rule in e for e in errs), errs)

    def test_new_conditional_flagged(self):
        self.flagged(NEW_CONDITIONAL, "PACKAGE-NAME CONDITIONAL")

    def test_widening_conditional_flagged(self):
        self.flagged(WIDENING, "PACKAGE-NAME CONDITIONAL")

    def test_continuation_widening_flagged(self):
        self.flagged(CONTINUATION_WIDENING, "PACKAGE-NAME CONDITIONAL")

    def test_deep_continuation_widening_flagged(self):
        self.flagged(DEEP_CONTINUATION_WIDENING, "PACKAGE-NAME CONDITIONAL")

    def test_new_synth_file_flagged(self):
        self.flagged(NEW_SYNTH_FILE, "NEW SYNTHETIC FILE")

    def test_panic_stub_flagged(self):
        self.flagged(PANIC_STUB, "PANIC STUB")

    def test_harmless_shapes_not_flagged(self):
        for diff in (NARROWING, TEST_FILE_CONDITIONAL, NON_CASE_LINES, PURE_REWRAP, IMPORT_ADDITION):
            self.assertEqual(cnb.check_no_bridges(diff), [], diff)


class TestDiffSource(unittest.TestCase):
    """The diff the gate inspects: every pushed commit, never just the last."""

    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.dir, True)
        self.cwd = os.getcwd()
        os.chdir(self.dir)
        self.addCleanup(os.chdir, self.cwd)
        self.git("init", "-q", "-b", "master")
        self.git("config", "user.email", "t@example.invalid")
        self.git("config", "user.name", "t")
        self.write("README", "base\n")
        self.base = self.commit("base")

    def git(self, *args):
        return subprocess.run(["git"] + list(args), check=True, capture_output=True,
                              text=True).stdout.strip()

    def write(self, rel, text):
        p = Path(self.dir, rel)
        p.parent.mkdir(parents=True, exist_ok=True)
        p.write_text(text)

    def commit(self, msg):
        self.git("add", "-A")
        self.git("commit", "-q", "-m", msg)
        return self.git("rev-parse", "HEAD")

    def main(self, *argv):
        with contextlib.redirect_stdout(io.StringIO()) as out:
            rc = cnb.main(list(argv))
        return rc, out.getvalue()

    def fast_forward_of_three(self):
        # The bridge lands in the FIRST of three pushed commits.
        self.write("internal/toolexec/synth_newpkg.go", "package toolexec\n")
        self.commit("bridge")
        self.write("README", "base\nmore\n")
        self.commit("innocent 1")
        self.write("README", "base\nmore\nmore\n")
        self.commit("innocent 2")

    def test_explicit_base_checks_every_pushed_commit(self):
        self.fast_forward_of_three()
        rc, out = self.main("--base", self.base)
        self.assertEqual(rc, 1, out)
        self.assertIn("NEW SYNTHETIC FILE", out)
        # Control: the old HEAD~1 source alone misses it.
        diff = self.git("diff", "HEAD~1...HEAD")
        self.assertEqual(cnb.check_no_bridges(diff), [])

    def test_env_base_is_used(self):
        self.fast_forward_of_three()
        os.environ["GATE_BASE"] = self.base
        self.addCleanup(os.environ.pop, "GATE_BASE", None)
        rc, out = self.main()
        self.assertEqual(rc, 1, out)
        self.assertIn("explicit base", out)

    def test_zero_or_unknown_base_falls_back(self):
        self.write("README", "base\nx\n")
        self.commit("one")
        for base in ("0" * 40, "deadbeef" * 5):
            rc, out = self.main("--base", base)
            self.assertEqual(rc, 0, out)
            self.assertNotIn("explicit base", out)

    def test_explicit_base_with_empty_diff_passes(self):
        rc, out = self.main("--base", self.base)
        self.assertEqual(rc, 0, out)

    def test_merge_base_covers_lane_commits_and_uncommitted(self):
        self.git("checkout", "-q", "-b", "lane")
        self.write("internal/toolexec/synth_lane.go", "package toolexec\n")
        self.commit("lane bridge")
        self.write("README", "base\nlane\n")
        self.commit("lane innocent")
        rc, out = self.main()
        self.assertEqual(rc, 1, out)
        self.assertIn("merge-base with master", out)
        # Uncommitted shipped-code bridge on top of a clean lane commit.
        self.git("reset", "-q", "--hard", self.base)
        self.write("internal/toolexec/x.go", "package toolexec\n")
        self.commit("clean")
        self.assertEqual(self.main()[0], 0)
        Path(self.dir, "internal/toolexec/x.go").write_text(
            'package toolexec\nfunc f() { panic("unimplemented") }\n')
        rc, out = self.main()
        self.assertEqual(rc, 1, out)
        self.assertIn("PANIC STUB", out)


if __name__ == "__main__":
    unittest.main()

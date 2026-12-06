#!/usr/bin/env python3
"""Tests of coverage.py: every gate it implements is shown a planted violation."""
import contextlib
import io
import json
import os
import re
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
sys.dont_write_bytecode = True
import coverage as cov  # noqa: E402

PROFILE = """mode: set
m/p/a.go:1.10,3.2 2 1
m/p/a.go:4.10,6.2 3 0
m/p/b.go:1.1,2.2 5 0
m/q/gen/g.go:1.1,2.2 9 0
"""
SECOND = """mode: set
m/p/a.go:4.10,6.2 3 7
"""
XML = """<?xml version="1.0" encoding="UTF-8"?>
<report name="r">
 <package name="graalgo/go/nodes">
  <counter type="BRANCH" missed="1" covered="3"/>
  <counter type="LINE" missed="2" covered="8"/>
 </package>
 <package name="graalgo/go/marker"/>
</report>
"""
FLOORS = {"slack": {"go-unit": 0.5},
          "suites": {"go-unit": {"m/p": {"stmt": 50.0, "line": 50.0}}}}


def measured(stmt, line=90.0):
    return {"stmt": stmt, "line": line, "stmt_total": 10, "stmt_missed": 1}


class Files(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.TemporaryDirectory()
        self.addCleanup(self.dir.cleanup)

    def write(self, name, text):
        path = os.path.join(self.dir.name, name)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w") as f:
            f.write(text)
        return path

    def main(self, *argv):
        out = io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(out):
            code = cov.main(list(argv))
        return code, out.getvalue()


class Measure(Files):
    def test_go_profile(self):
        got = cov.go_coverage([self.write("a", PROFILE)])
        self.assertEqual(list(got), ["m/p"], "the generator package is not measured")
        self.assertEqual(got["m/p"]["stmt"], 20.0)
        self.assertEqual((got["m/p"]["stmt_total"], got["m/p"]["stmt_missed"]), (10, 8))
        self.assertAlmostEqual(got["m/p"]["line"], 100 * 3 / 8)

    def test_go_profiles_are_a_union(self):
        got = cov.go_coverage([self.write("a", PROFILE), self.write("b", SECOND)])
        self.assertEqual(got["m/p"]["stmt"], 50.0)

    def test_java_xml(self):
        got = cov.java_coverage(self.write("r.xml", XML))
        self.assertEqual(list(got), ["graalgo.go.nodes"], "a package without code is skipped")
        self.assertEqual((got["graalgo.go.nodes"]["line"], got["graalgo.go.nodes"]["branch"]), (80.0, 75.0))

    def test_nothing_measured_is_an_error(self):
        self.assertEqual(self.main("go", self.write("a", "mode: set\n"))[0], 2)

class Merge(Files):
    """The parts of a sharded run: planted incomplete or mismatched parts fail."""
    def classes(self, dirname="classes", **files):
        for name, text in files.items():
            self.write(os.path.join(dirname, name + ".class"), text)
        return os.path.join(self.dir.name, dirname)
    def test_digest_follows_names_and_bytes(self):
        base = cov.classes_digest(self.classes("one", A="a", B="b"))
        self.assertEqual(base, cov.classes_digest(self.classes("same", A="a", B="b")))
        self.assertNotEqual(base, cov.classes_digest(self.classes("bytes", A="a", B="c")))
        self.assertNotEqual(base, cov.classes_digest(self.classes("name", A="a", C="b")))
        self.assertNotEqual(base, cov.classes_digest(self.classes("more", A="a", B="b", C="d")))
    def test_digest_of_no_classes_is_an_error(self):
        os.makedirs(os.path.join(self.dir.name, "none"))
        self.write("none/x.txt", "x")
        code, out = self.main("classes-digest", os.path.join(self.dir.name, "none"))
        self.assertEqual(code, 2, out)
    def test_complete_parts_pass(self):
        cls = self.classes(A="a")
        d = cov.classes_digest(cls)
        raw = os.path.join(self.dir.name, "raw")
        self.write("raw/go.ok", "-\n")
        self.write("raw/test-m1a.ok", d + "\n")
        code, out = self.main("complete", raw, "go", "test-m1a", "--classes", cls)
        self.assertEqual((code, out), (0, ""))
    def test_planted_missing_part_fails(self):
        cls = self.classes(A="a")
        raw = os.path.join(self.dir.name, "raw")
        self.write("raw/go.ok", "-\n")
        code, out = self.main("complete", raw, "go", "test-m1a", "--classes", cls)
        self.assertEqual(code, 1)
        self.assertIn("unit test-m1a: no test-m1a.ok", out)
        self.assertNotIn("unit go", out)
    def test_planted_other_classes_fail(self):
        cls = self.classes(A="a")
        raw = os.path.join(self.dir.name, "raw")
        self.write("raw/test-m1a.ok", cov.classes_digest(self.classes("other", A="other")) + "\n")
        self.write("raw/test-m1r.ok", cov.classes_digest(cls) + "\n")
        code, out = self.main("complete", raw, "test-m1a", "test-m1r", "--classes", cls)
        self.assertEqual(code, 1)
        self.assertIn("unit test-m1a: ran other classes", out)
        self.assertNotIn("unit test-m1r", out)
class Gate(Files):
    def check(self, m):
        floors = self.write("floors.json", json.dumps(FLOORS))
        return self.main("check", "go-unit", self.write("m.json", json.dumps(m)), "--floors", floors)

    def test_at_the_floor_passes(self):
        self.assertEqual(self.check({"m/p": measured(50.0, 50.0)})[0], 0)

    def test_planted_drop_fails(self):
        for m in (measured(49.9), measured(90.0, 49.9)):
            code, out = self.check({"m/p": m})
            self.assertEqual(code, 1, out)
            self.assertIn("m/p", out)

    def test_planted_package_without_floor_fails(self):
        code, out = self.check({"m/p": measured(90.0), "m/new": measured(100.0)})
        self.assertEqual(code, 1, out)
        self.assertIn("m/new: no floor", out)

    def test_planted_unmeasured_floor_fails(self):
        code, out = self.check({"m/other": measured(90.0)})
        self.assertEqual(code, 1, out)
        self.assertIn("was not measured", out)


class Record(unittest.TestCase):
    def test_raises_to_the_minimum_of_the_runs_minus_slack(self):
        new, errors = cov.record(FLOORS, "go-unit", [{"m/p": measured(81.27)}, {"m/p": measured(80.06)}])
        self.assertEqual(errors, [])
        self.assertEqual(new["suites"]["go-unit"]["m/p"], {"stmt": 79.5, "line": 89.5})

    def test_small_package_margin_is_in_items(self):
        floors = {"slack": {"java-full": 0.5}, "slack_items": {"java-full": 2}}
        run = {"line": 90.0, "branch": 90.0, "line_total": 20, "branch_total": 1000}
        new, errors = cov.record(floors, "java-full", [{"p": run}])
        self.assertEqual((errors, new["suites"]["java-full"]["p"]), ([], {"line": 80.0, "branch": 89.5}))

    def test_noise_within_slack_keeps_the_floor(self):
        new, errors = cov.record(FLOORS, "go-unit", [{"m/p": measured(50.2, 50.2)}])
        self.assertEqual((errors, new["suites"]), ([], FLOORS["suites"]))

    def test_lowering_needs_a_reason(self):
        run = [{"m/p": measured(40.0)}]
        self.assertTrue(cov.record(FLOORS, "go-unit", run)[1])
        new, errors = cov.record(FLOORS, "go-unit", run, "deleted tests of deleted code")
        self.assertEqual(errors, [])
        self.assertEqual(new["suites"]["go-unit"]["m/p"]["stmt"], 39.5)
        self.assertEqual(cov.unreasoned_drops(FLOORS, new), [])

    def test_removing_needs_a_reason(self):
        run = [{"m/q": measured(40.0)}]
        self.assertTrue(cov.record(FLOORS, "go-unit", run)[1])
        new, errors = cov.record(FLOORS, "go-unit", run, "m/p deleted")
        self.assertEqual((errors, list(new["suites"]["go-unit"])), ([], ["m/q"]))


class ForwardOnly(unittest.TestCase):
    def edited(self, **change):
        new = json.loads(json.dumps(FLOORS))
        new.update(change)
        return new

    def test_planted_hand_lowered_floor(self):
        new = self.edited(suites={"go-unit": {"m/p": {"stmt": 49.0, "line": 50.0}}})
        self.assertEqual(len(cov.unreasoned_drops(FLOORS, new)), 1)
        new["reason"] = {"go-unit/m/p": "why"}
        self.assertEqual(cov.unreasoned_drops(FLOORS, new), [])
        self.assertEqual(len(cov.unreasoned_drops(dict(FLOORS, reason={"go-unit/m/p": "why"}), new)), 1,
                         "an old reason does not cover a new drop")

    def test_planted_removed_floor_and_suite(self):
        self.assertEqual(len(cov.unreasoned_drops(FLOORS, self.edited(suites={}))), 1)

    def test_planted_widened_slack(self):
        self.assertEqual(len(cov.unreasoned_drops(FLOORS, self.edited(slack={"go-unit": 5.0}))), 1)
        self.assertEqual(len(cov.unreasoned_drops(FLOORS, self.edited(slack_items={"go-unit": 5}))), 1)

    def test_raise_and_new_package_are_free(self):
        new = self.edited(suites={"go-unit": {"m/p": {"stmt": 60.0, "line": 50.0}, "m/q": {"stmt": 1.0}}})
        self.assertEqual(cov.unreasoned_drops(FLOORS, new), [])


def ci_unit_errors(workflow, script):
    """Errors where the units the ci.yml coverage-collect parts run are not
    exactly the units coverage_run.sh's `report` expects: a unit no part runs
    fails the merge only after landing, a part naming no unit never reports."""
    want = set(["go", "java-unit"] + re.search(r'^GATES="\$\{COVERAGE_GATES:-([^}]*)\}"', script, re.M)
               .group(1).split())
    parts = re.findall(r'^\s*- \{part: \S+ units: "([^"]*)"', workflow, re.M)
    parts = [u for p in parts for u in p.split()]
    errors = [f"unit {u} runs in no coverage-collect part" for u in sorted(want - set(parts))]
    errors += [f"unit {u} is not a coverage_run.sh unit" for u in sorted(set(parts) - want)]
    errors += [f"unit {u} runs in two parts" for u in sorted({u for u in parts if parts.count(u) > 1})]
    return errors
class CiParts(unittest.TestCase):
    WORKFLOW = """  coverage-collect:
        include:
          - {part: a, units: "java-unit test-m1c", jobs: 2}
          - {part: b, units: "go", jobs: 1}
"""
    SCRIPT = 'GATES="${COVERAGE_GATES:-test-m1c test-m1r}"\n'
    def test_committed_parts_are_the_scripts_units(self):
        root = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
        with open(os.path.join(root, ".github/workflows/ci.yml")) as f, \
                open(os.path.join(root, "test/lib/coverage_run.sh")) as g:
            self.assertEqual(ci_unit_errors(f.read(), g.read()), [])
    def test_planted_unit_in_no_part(self):
        self.assertEqual(ci_unit_errors(self.WORKFLOW, self.SCRIPT), ["unit test-m1r runs in no coverage-collect part"])
    def test_planted_unknown_and_repeated_units(self):
        wf = self.WORKFLOW.replace('"go"', '"go test-m1r test-m1c test-bogus"')
        self.assertEqual(ci_unit_errors(wf, self.SCRIPT),
                         ["unit test-bogus is not a coverage_run.sh unit", "unit test-m1c runs in two parts"])
class Committed(unittest.TestCase):
    def test_floors_file(self):
        floors = cov.load(cov.FLOORS)
        self.assertEqual(sorted(floors["suites"]), sorted(cov.METRICS))
        for suite, pkgs in floors["suites"].items():
            self.assertTrue(pkgs, suite)
            for pkg, vals in pkgs.items():
                self.assertEqual(sorted(vals), sorted(cov.METRICS[suite]), f"{suite}/{pkg}")
                for v in vals.values():
                    self.assertTrue(0 <= v <= 100, f"{suite}/{pkg}")


if __name__ == "__main__":
    unittest.main()

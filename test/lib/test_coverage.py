#!/usr/bin/env python3
"""Tests of coverage.py: every gate it implements is shown a planted violation."""
import contextlib
import io
import json
import os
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

    def test_java_scope(self):
        classes = ["graalgo/go/nodes/Add", "graalgo/go/nodes/Add$Inner", "graalgo/runtime/Shared",
                   "graalgo/runtime/Deeper", "graalgo/runtime/V1Only", "graalgo/frontend/Old",
                   "graalgo/runtime/BehindV1"]
        for c in classes:
            self.write(f"classes/{c}.class", "x")
        edges = {"graalgo.go.nodes.Add": {"graalgo.runtime.Shared", "graalgo.frontend.Old"},
                 "graalgo.runtime.Shared": {"graalgo.runtime.Deeper"},
                 "graalgo.frontend.Old": {"graalgo.runtime.BehindV1"},
                 "graalgo.runtime.V1Only": {"graalgo.runtime.Shared"}}
        out = os.path.join(self.dir.name, "scope")
        scope = cov.java_scope(os.path.join(self.dir.name, "classes"), out, edges)
        self.assertEqual(scope, {"graalgo.go.nodes.Add", "graalgo.runtime.Shared", "graalgo.runtime.Deeper"})
        self.assertTrue(os.path.exists(os.path.join(out, "graalgo/go/nodes/Add$Inner.class")))
        self.assertFalse(os.path.exists(os.path.join(out, "graalgo/runtime/V1Only.class")))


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

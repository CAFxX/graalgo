#!/usr/bin/env python3
"""Tests of coverage.py: every gate it implements is shown a planted violation."""
import contextlib
import hashlib
import io
import json
import os
import re
import sys
import tempfile
import unittest
from unittest import mock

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


def plant_pins(root, name):
    """A stand-in for `root`'s pinned JaCoCo jars: no test fetches the real
    ones. Returns the planted jar's path."""
    lib = os.path.join(root, os.path.relpath(cov.LIB, cov.ROOT))
    os.makedirs(lib, exist_ok=True)
    for file, text in ((name, "stand-in"), ("MAVEN.txt", f"{name}  g/{name}\n"),
                       ("SHA256SUMS.txt", f"{hashlib.sha256(b'stand-in').hexdigest()}  {name}\n")):
        with open(os.path.join(lib, file), "w") as f:
            f.write(text)
    return os.path.join(lib, name)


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

class Raw(Files):
    """A raw coverage directory and classes to plant."""

    def classes(self, dirname="classes", **files):
        for name, text in files.items():
            self.write(os.path.join(dirname, name + ".class"), text)
        return os.path.join(self.dir.name, dirname)

    def unit(self, name, digest, data=b"\x01graalgo/A"):
        """A passed unit in raw/ with its data files holding `data`."""
        self.write(f"raw/{name}.ok", ("-" if name == cov.GO_UNIT else digest) + "\n")
        for path in cov.data_files(os.path.join(self.dir.name, "raw"), name):
            self.write(path, "mode: set\nm/p/a.go:1.1,2.2 1 1\n" if path.endswith(".cov") else data.decode())

    def complete(self, units, digest):
        return cov.complete(os.path.join(self.dir.name, "raw"), units, digest)

class Merge(Raw):
    """The parts of a sharded run: planted incomplete or mismatched parts fail."""

    def test_digest_follows_names_and_bytes(self):
        base = cov.classes_digest(self.classes("one", A="a", B="b"))
        self.assertEqual(base, cov.classes_digest(self.classes("same", A="a", B="b")))
        self.assertNotEqual(base, cov.classes_digest(self.classes("bytes", A="a", B="c")))
        self.assertNotEqual(base, cov.classes_digest(self.classes("name", A="a", C="b")))
        self.assertNotEqual(base, cov.classes_digest(self.classes("more", A="a", B="b", C="d")))

    def test_digest_of_no_classes_is_an_error(self):
        os.makedirs(os.path.join(self.dir.name, "none"))
        self.write("none/x.txt", "x")
        self.assertRaises(ValueError, cov.classes_digest, os.path.join(self.dir.name, "none"))

    def test_complete_units_pass(self):
        self.unit(cov.GO_UNIT, "")
        self.unit("test-m1a", "d")
        self.assertEqual(self.complete([cov.GO_UNIT, "test-m1a"], "d"), [])

    def test_planted_unit_that_did_not_pass(self):
        self.unit("test-m1a", "d")
        errors = self.complete(["test-m1a", "test-m1r"], "d")
        self.assertEqual(len(errors), 1)
        self.assertIn("unit test-m1r: no test-m1r.ok", errors[0])

    def test_planted_other_classes_fail(self):
        self.unit("test-m1a", "other")
        self.assertIn("unit test-m1a: ran other classes", self.complete(["test-m1a"], "d")[0])

    def test_planted_gate_without_exec_data(self):
        """A gate that passed but ran no instrumented JVM: no file, or the
        header an agent writes when it saw no graalgo class; a Go unit with
        no profile or one without a block."""
        self.unit("test-m1a", "d", data=b"\x01\x00session")
        self.unit("test-m1r", "d")
        os.unlink(cov.data_files(os.path.join(self.dir.name, "raw"), "test-m1r")[0])
        self.unit(cov.GO_UNIT, "")
        unit_cov, e2e_cov = cov.data_files(os.path.join(self.dir.name, "raw"), cov.GO_UNIT)
        self.write(unit_cov, "mode: set\n")
        os.unlink(e2e_cov)
        errors = self.complete(["test-m1a", "test-m1r", cov.GO_UNIT], "d")
        self.assertEqual([e.split(":")[0] for e in errors],
                         ["unit test-m1a", "unit test-m1r", "unit test-toolexec", "unit test-toolexec"])
        self.assertTrue(all("passed but recorded no coverage" in e for e in errors), errors)

    def test_unit_environments(self):
        raw = os.path.join(self.dir.name, "raw")
        self.unit("test-m1a", "stale")
        root = self.dir.name
        plant_pins(root, "jacocoagent-0.jar")
        env = cov.unit_env(raw, "test-m1a", {"GRAALGO_JAVA_OPTS": "-Xmx2g"}, root)
        self.assertEqual(env["GRAALGO_CDS"], "off")
        self.assertRegex(env["GRAALGO_JAVA_OPTS"], r"^-Xmx2g -javaagent:\S+jacocoagent\S+destfile=\S+/test-m1a\.exec")
        self.assertFalse(os.path.exists(cov.data_files(raw, "test-m1a")[0]), "stale data is dropped")
        self.assertFalse(os.path.exists(os.path.join(raw, "test-m1a.ok")), "and the stale marker")
        env = cov.unit_env(raw, "test-java-fast", {}, root)
        self.assertIn("/test-java-fast.exec", env["COVERAGE_AGENT"])
        self.assertNotIn("GRAALGO_JAVA_OPTS", env)
        self.assertEqual(cov.unit_env(raw, cov.GO_UNIT, {}, root)["COVERAGE_GO_DIR"], os.path.join(raw, "go"))

    def test_every_gate_unit_is_a_per_push_gate(self):
        """A renamed gate must not leave its coverage unit behind."""
        import gates
        per_push = gates.all_targets(os.path.join(cov.ROOT, "Makefile"))
        self.assertEqual(set(cov.UNITS) - set(per_push), {"coverage-java-unit"})

    def test_planted_tampered_jar(self):
        """jar() hands out only what the pins' checksums admit."""
        path = plant_pins(self.dir.name, "jacocoagent-1.jar")
        with open(path, "w") as f:
            f.write("tampered")
        nowhere = {cov.fetch_jars.MIRROR_VAR: "file://" + os.path.join(self.dir.name, "nowhere")}
        with mock.patch.dict(os.environ, nowhere), mock.patch.object(cov.fetch_jars, "RETRY_DELAY", 0), \
                contextlib.redirect_stderr(io.StringIO()):
            self.assertRaisesRegex(ValueError, "cannot fetch jacocoagent-1.jar",
                                   cov.jar, "jacocoagent", self.dir.name)
        self.assertFalse(os.path.exists(path))
        plant_pins(self.dir.name, "jacocoagent-1.jar")
        with contextlib.redirect_stderr(io.StringIO()):
            self.assertRaisesRegex(ValueError, "not exactly one jacococli", cov.jar, "jacococli", self.dir.name)


class Report(Raw):
    """`report` over a whole raw directory; the JaCoCo CLI is stood in for."""

    def run_report(self, floor, *extra, incomplete=False):
        digest = cov.classes_digest(self.classes(A="a"))
        for u in cov.UNITS[1 if incomplete else 0:]:
            self.unit(u, digest)
        floors = self.write("floors.json", json.dumps({"suites": {
            "go-full": {"m/p": {"stmt": floor, "line": floor}},
            "java-full": {"graalgo.go.nodes": {"line": floor, "branch": 0.0}}}}))

        def cli(cmd, check):
            self.assertEqual(sum(c.endswith(".exec") for c in cmd), len(cov.UNITS) - 1)
            self.write(cmd[cmd.index("--xml") + 1], XML)

        with mock.patch.multiple(cov, CLASSES=os.path.join(self.dir.name, "classes"), FLOORS=floors), \
                mock.patch.object(cov.subprocess, "run", cli), \
                mock.patch.object(cov, "jar", lambda name: f"/pins/{name}-0.jar"):
            return self.main("report", os.path.join(self.dir.name, "raw"), *extra)

    def test_report_checks_both_suites(self):
        code, out = self.run_report(50.0)
        self.assertEqual(code, 0, out)
        self.assertIn("coverage floors clean (go-full", out)
        self.assertIn("coverage floors clean (java-full", out)
        self.assertTrue(os.path.exists(os.path.join(self.dir.name, "java-full.json")))

    def test_planted_coverage_below_a_floor(self):
        code, out = self.run_report(90.0)
        self.assertEqual(code, 1)
        self.assertIn("COVERAGE FLOOR: graalgo.go.nodes: line", out)

    def test_planted_missing_unit(self):
        code, out = self.run_report(50.0, incomplete=True)
        self.assertEqual(code, 1)
        self.assertIn("COVERAGE INCOMPLETE: unit test-toolexec", out)

    def test_docs_tier_has_nothing_to_check(self):
        import gates
        for changed, want in ((["docs/a.md"], 0), (["docs/a.md", "Makefile"], 1), (None, 1)):
            with mock.patch.object(gates, "changed_files", return_value=changed):
                code, out = self.run_report(50.0, "--tier-base", "x", incomplete=True)
            self.assertEqual(code, want, (changed, out))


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


def ci_errors(workflow):
    """Errors where ci.yml's shards would not leave `report` its units: a shard
    of the N that the matrix does not run, or a gate run that misses a unit's
    target or the instrumentation. Each fails the merge only after landing."""
    of = re.search(r"GATE_SHARD: \$\{\{ matrix\.shard \}\}/(\d+)", workflow)
    matrix = re.search(r"^\s*shard: \[([\d, ]*)\]", workflow, re.M)
    errors = []
    if not of or not matrix or [int(i) for i in matrix.group(1).split(",")] != list(range(1, int(of.group(1)) + 1)):
        errors.append("the shard matrix is not 1..N of GATE_SHARD")
    targets = re.search(r'run: make test-times .*TARGETS="([^"]*)"', workflow)
    missing = {"all", "coverage-java-unit"} - set(targets.group(1).split() if targets else [])
    errors += [f"the shards do not run {t}" for t in sorted(missing)]
    if "GATE_COVER: .tmp/coverage/raw" not in workflow:
        errors.append("the shards run no unit instrumented")
    return errors


class Ci(unittest.TestCase):
    WORKFLOW = """
        shard: [1, 2]
          GATE_SHARD: ${{ matrix.shard }}/2
          GATE_COVER: .tmp/coverage/raw
        run: make test-times TARGETS="all coverage-java-unit x"
"""

    def test_committed_workflow(self):
        with open(os.path.join(cov.ROOT, ".github/workflows/ci.yml")) as f:
            self.assertEqual(ci_errors(f.read()), [])
        self.assertEqual(ci_errors(self.WORKFLOW), [])

    def test_planted_violations(self):
        for old, new, want in (("[1, 2]", "[1]", "shard matrix"), ("/2", "/3", "shard matrix"),
                               (" coverage-java-unit", "", "do not run coverage-java-unit"),
                               ("GATE_COVER", "X", "no unit instrumented")):
            errors = ci_errors(self.WORKFLOW.replace(old, new))
            self.assertEqual(len(errors), 1, (old, errors))
            self.assertIn(want, errors[0])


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

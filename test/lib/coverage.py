#!/usr/bin/env python3
"""test/lib/coverage.py -- per-package coverage of the new path, ratcheted against
test/coverage-floors.json (docs/dev/test-standards.md).

Coverage is collected by the gates themselves, once: `gates.py run --cover RAW`
runs every unit of UNITS instrumented (unit_env) and marks it when it passes;
`report` then merges RAW and checks the floors.

    coverage.py report RAW [--out DIR] [--tier-base SHA]
        needs every unit's marker and data (`complete`), merges them, reports
        and checks the floors of go-full and java-full. In CI's docs tier
        (every change since SHA is a doc: the shards ran no unit) it only says so.
    coverage.py go PROFILE... [--json FILE]
        statement and line coverage per Go package, the union of the profiles
        (`go test -coverprofile`, `go tool covdata textfmt`)
    coverage.py java XML [--json FILE]
        line and branch coverage per Java package of a JaCoCo XML report
    coverage.py check SUITE MEASURED.json [--floors FILE]
        fails on a package below a floor, a measured package without a floor,
        and a floor whose package is gone
    coverage.py record SUITE MEASURED.json... [--floors FILE] [--reason TEXT]
        raises floors to the measured value minus the suite's margin (the
        minimum over several runs); lowering or removing one needs --reason.
        The margin is the larger of "slack" points and "slack_items" lines or
        branches of the package: what concurrent code may or may not reach

Suites: `go-unit` (`go test` of internal/toolexec, every push, test-toolexec),
`go-full` (the same plus the instrumented binaries its end-to-end tests build
and run: test-toolexec under --cover) and `java-full` (the Java unit classes
and the differential gates under the pinned JaCoCo agent). The gates' own
graalgo-tool is not instrumented (0.1 points for 5 minutes of cold standard
library compiles), nor is snapshot-check (0.2 points: its corpus programs are
what the others run), nor are the gates that measure speed or compilation
(test-jit, pe-check-m1a, test-pin-smoke).

Forward-only: check_ratchets.py (`make check-repo`) compares the floors file
with the git base through `unreasoned_drops`: a floor lowered or removed needs
a `reason` entry ("<suite>/<package>") added or changed in the same change.

Go measures basic blocks ("statements"), not branches: an `if` without `else`
has no counter for the false edge. Java is measured with JaCoCo (line and
branch), over every class of the truffle module's build (which compiles the GIR
sources).

Exit: 0 ok, 1 a floor violated, 2 usage or unreadable input.
"""
import argparse
import glob
import hashlib
import json
import math
import os
import re
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
FLOORS = os.path.join(ROOT, "test", "coverage-floors.json")
CLASSES = os.path.join(ROOT, "internal", "backend", "truffle", "out", "classes")
SOURCES = os.path.join(ROOT, "internal", "backend", "truffle", "src", "main", "java")
LIB = os.path.join(ROOT, "tools", "coverage", "lib")
# The units: make targets that leave coverage data when gates.py runs them with
# --cover. coverage-java-unit is the only one that exists for coverage alone
# (the classes no per-push gate runs instrumented).
GO_UNIT = "test-toolexec"
UNIT_TARGETS = ("test-java-fast", "coverage-java-unit")  # Java: $(COVERAGE_AGENT)
GATE_UNITS = ("test-m1a", "test-m1w13", "test-imgcheck", "test-m1r", "test-m1c", "test-m1d",
              "test-gotest", "test-goroutine-modes")  # Java: $GRAALGO_JAVA_OPTS
UNITS = (GO_UNIT,) + UNIT_TARGETS + GATE_UNITS
METRICS = {"go-unit": ("stmt", "line"), "go-full": ("stmt", "line"), "java-full": ("line", "branch")}
# Packages that are never measured: code generators (run by `make generate`,
# whose drift check is their test).
GO_EXCLUDED = re.compile(r"/gen$")


def pct(covered, total):
    return 100.0 if total == 0 else 100.0 * covered / total


def parse_profiles(paths):
    """{(file:range, nstmt): covered} -- the union over all profiles."""
    blocks = {}
    for path in paths:
        with open(path) as f:
            for line in f:
                if line.startswith("mode:") or not line.strip():
                    continue
                loc, nstmt, count = line.rsplit(" ", 2)
                key = (loc, int(nstmt))
                blocks[key] = blocks.get(key, False) or int(count) > 0
    return blocks


def go_coverage(paths):
    stmts, lines = {}, {}
    for (loc, nstmt), covered in parse_profiles(paths).items():
        name, span = loc.rsplit(":", 1)
        pkg = name.rsplit("/", 1)[0]
        if GO_EXCLUDED.search(pkg):
            continue
        s = stmts.setdefault(pkg, [0, 0])
        s[0] += nstmt if covered else 0
        s[1] += nstmt
        start, end = span.split(",")
        seen = lines.setdefault(pkg, {})
        for n in range(int(start.split(".")[0]), int(end.split(".")[0]) + 1):
            seen[(name, n)] = seen.get((name, n), False) or covered
    return {pkg: {"stmt": pct(*s), "line": pct(sum(lines[pkg].values()), len(lines[pkg])),
                  "stmt_total": s[1], "stmt_missed": s[1] - s[0]}
            for pkg, s in stmts.items()}


def java_coverage(xml_path):
    out = {}
    for pkg in ET.parse(xml_path).getroot().iter("package"):
        counters = {c.get("type"): (int(c.get("covered")), int(c.get("missed")))
                    for c in pkg.findall("counter")}
        if "LINE" not in counters:
            continue
        lc, lm = counters["LINE"]
        bc, bm = counters.get("BRANCH", (0, 0))
        out[pkg.get("name").replace("/", ".")] = {
            "line": pct(lc, lc + lm), "branch": pct(bc, bc + bm),
            "line_total": lc + lm, "line_missed": lm, "branch_total": bc + bm, "branch_missed": bm}
    return out


def classes_digest(directory):
    """sha256 over the sorted (relative path, content digest) of every .class
    file under directory; ValueError if there is none. JaCoCo matches
    execution data to classes by a checksum of their bytes: data of another
    build is dropped without a word, so a merged report must be over the
    classes that were run."""
    entries = []
    for dirpath, _, names in os.walk(directory):
        for n in names:
            if n.endswith(".class"):
                path = os.path.join(dirpath, n)
                with open(path, "rb") as f:
                    entries.append((os.path.relpath(path, directory), hashlib.sha256(f.read()).hexdigest()))
    if not entries:
        raise ValueError(f"no .class files under {directory}")
    h = hashlib.sha256()
    for rel, d in sorted(entries):
        h.update(f"{rel}\0{d}\n".encode())
    return h.hexdigest()
def jar(name):
    """The pinned JaCoCo jar `name`, checked against SHA256SUMS.txt."""
    found = glob.glob(os.path.join(LIB, name + "-*.jar"))
    with open(os.path.join(LIB, "SHA256SUMS.txt")) as f:
        sums = {n.lstrip("*"): d for d, n in (line.split() for line in f if line.strip())}
    if len(found) != 1:
        raise ValueError(f"not exactly one {name} jar in {LIB}")
    with open(found[0], "rb") as f:
        if hashlib.sha256(f.read()).hexdigest() != sums.get(os.path.basename(found[0])):
            raise ValueError(f"checksum mismatch: {found[0]}")
    return found[0]


def data_files(raw, unit):
    if unit == GO_UNIT:
        return [os.path.join(raw, "go", n) for n in ("unit.cov", "e2e.cov")]
    return [os.path.join(raw, "exec", unit + ".exec")]


def unit_env(raw, unit, environ):
    """The environment under which the make target `unit` leaves its coverage
    data in raw; drops what an earlier run left there."""
    raw = os.path.abspath(raw)
    for path in data_files(raw, unit) + [os.path.join(raw, unit + ".ok")]:  # stale
        if os.path.exists(path):
            os.unlink(path)
    if unit == GO_UNIT:
        go = os.path.join(raw, "go")
        shutil.rmtree(go, ignore_errors=True)  # counters of an earlier run would be merged
        os.makedirs(os.path.join(go, "covdata"))
        return dict(environ, COVERAGE_GO_DIR=go)
    os.makedirs(os.path.join(raw, "exec"), exist_ok=True)
    agent = (f"-javaagent:{jar('jacocoagent')}=destfile={data_files(raw, unit)[0]},append=true,"
             "includes=graalgo.* -Dgraalgo.coverage.dump=true")
    if unit in UNIT_TARGETS:
        # Not JAVA_TEST_OPTS: the classes that time code run without the agent.
        return dict(environ, COVERAGE_AGENT=agent)
    # Class-data sharing is off: the agent rewrites the classes the archive maps.
    return dict(environ, GRAALGO_CDS="off",
                GRAALGO_JAVA_OPTS=f"{environ.get('GRAALGO_JAVA_OPTS', '')} {agent}".strip())


def mark(raw, unit, root=ROOT):
    """Record that `unit` passed, and over which classes (of `root`'s build)."""
    with open(os.path.join(raw, unit + ".ok"), "w") as f:
        digest = "-" if unit == GO_UNIT else classes_digest(os.path.join(root, os.path.relpath(CLASSES, ROOT)))
        f.write(digest + "\n")


def holds_data(path):
    """Whether a data file records any execution: a Go profile has a block, a
    JaCoCo file names a graalgo class (an agent that saw none writes only its
    header)."""
    try:
        with open(path, "rb") as f:
            data = f.read()
    except OSError:
        return False
    if path.endswith(".exec"):
        return b"graalgo/" in data
    return any(line.strip() and not line.startswith(b"mode:") for line in data.splitlines())


def complete(raw, units, digest):
    """Errors: a unit without a marker (it did not run or did not pass), a Java
    unit that ran other classes than `digest`, or a unit that passed without
    recording coverage. Any of them would silently lower the coverage."""
    errors = []
    for u in units:
        try:
            with open(os.path.join(raw, u + ".ok")) as f:
                got = f.read().strip()
        except OSError:
            errors.append(f"unit {u}: no {u}.ok in {raw} (it did not run or did not pass)")
            continue
        if got != "-" and got != digest:
            errors.append(f"unit {u}: ran other classes ({got[:12]}) than the report's ({digest[:12]})")
        errors += [f"unit {u}: passed but recorded no coverage in {p}"
                   for p in data_files(raw, u) if not holds_data(p)]
    return errors


def merge_report(raw, out, java):
    """Merge raw into out/{go-full,java-full}.json and java.xml; True if every
    floor holds."""
    errors = complete(raw, UNITS, classes_digest(CLASSES))
    for e in errors:
        print(f"COVERAGE INCOMPLETE: {e}")
    if errors:
        return False
    os.makedirs(out, exist_ok=True)
    xml = os.path.join(out, "java.xml")
    sys.stdout.flush()
    subprocess.run([java, "-Xmx1g", "-jar", jar("jacococli"), "report",
                    *[data_files(raw, u)[0] for u in UNITS if u != GO_UNIT], "--quiet",
                    "--classfiles", CLASSES, "--sourcefiles", SOURCES, "--xml", xml], check=True)
    ok = True
    floors = load(FLOORS)
    for suite, measured in (("go-full", go_coverage(data_files(raw, GO_UNIT))),
                            ("java-full", java_coverage(xml))):
        report(measured, METRICS[suite])
        dump(os.path.join(out, suite + ".json"), measured)
        ok &= verdict(floors, suite, measured)
    return ok


def check(floors, suite, measured):
    """Violations of `measured` against the floors of `suite`."""
    want = floors.get("suites", {}).get(suite, {})
    errors = []
    for pkg in sorted(set(want) | set(measured)):
        if pkg not in measured:
            errors.append(f"{pkg}: has a floor but was not measured (deleted package: remove it with "
                          f"`coverage.py record {suite} ... --reason`)")
        elif pkg not in want:
            errors.append(f"{pkg}: no floor in suite {suite} (record one: `coverage.py record {suite} ...`)")
        else:
            for m in METRICS[suite]:
                if measured[pkg][m] < want[pkg][m]:
                    errors.append(f"{pkg}: {m} coverage {measured[pkg][m]:.2f}% < floor {want[pkg][m]}%")
    return errors


def verdict(floors, suite, measured):
    """Print the check of one suite; True if it passes."""
    errors = check(floors, suite, measured)
    for e in errors:
        print(f"COVERAGE FLOOR: {e}")
    if errors:
        return False
    want = floors["suites"][suite]
    above = sum(1 for p in measured for m in METRICS[suite] if measured[p][m] - want[p][m]
                > max(floors.get("slack", {}).get(suite, 0.0),
                      100.0 * floors.get("slack_items", {}).get(suite, 0)
                      / (measured[p].get(m + "_total") or float("inf"))) + 2)
    print(f"coverage floors clean ({suite}: {len(measured)} packages"
          + (f"; {above} values > 2 points above their floor: record" if above else "") + ")")
    return True


def drops(old, new):
    """Keys "<suite>/<package>" whose floor was lowered or removed."""
    out = {}
    for suite, pkgs in old.get("suites", {}).items():
        now = new.get("suites", {}).get(suite, {})
        for pkg, vals in pkgs.items():
            for m, v in vals.items():
                n = now.get(pkg, {}).get(m)
                if n is None or n < v:
                    out.setdefault(f"{suite}/{pkg}", []).append(f"{m} {v} -> {'removed' if n is None else n}")
    for knob in ("slack", "slack_items"):
        for suite, s in new.get(knob, {}).items():
            was = old.get(knob, {}).get(suite, 0)
            if suite in old.get("suites", {}) and s > was:
                out.setdefault(f"{suite}/{knob}", []).append(f"{knob} {was} -> {s}")
    return out


def unreasoned_drops(old, new):
    """Drops without a `reason` entry added or changed in the same change."""
    was, now = old.get("reason", {}), new.get("reason", {})
    return [f"{key}: floor {', '.join(what)} with no new `reason` entry for {key}"
            for key, what in sorted(drops(old, new).items())
            if not now.get(key) or now.get(key) == was.get(key)]


def floor_of(value, slack):
    """`value` minus the slack, rounded down to one decimal, never negative."""
    return max(0.0, math.floor((value - slack) * 10 + 1e-9) / 10)


def record(floors, suite, runs, reason=None):
    """New floors of `suite` from the measured runs; returns (floors, errors)."""
    slack = floors.get("slack", {}).get(suite, 0.0)
    items = floors.get("slack_items", {}).get(suite, 0)
    old = floors.get("suites", {}).get(suite, {})
    low = {}
    for run in runs:
        for pkg, vals in run.items():
            cur = low.setdefault(pkg, dict(vals))
            for m in METRICS[suite]:
                cur[m] = min(cur[m], vals[m])
    new, errors, reasons = {}, [], {}
    for pkg in sorted(set(old) | set(low)):
        if pkg not in low:
            reasons[f"{suite}/{pkg}"] = reason
            continue
        new[pkg] = {}
        for m in METRICS[suite]:
            total = low[pkg].get(m + "_total", 0)
            margin = max(slack, 100.0 * items / total) if total else slack
            value, was = floor_of(low[pkg][m], margin), old.get(pkg, {}).get(m)
            if was is None or value > was:
                new[pkg][m] = value
            elif low[pkg][m] < was:
                new[pkg][m] = value
                reasons[f"{suite}/{pkg}"] = reason
            else:
                new[pkg][m] = was
    if reasons and not reason:
        errors = [f"{k}: floor would be lowered or removed: --reason TEXT required" for k in sorted(reasons)]
        return floors, errors
    out = json.loads(json.dumps(floors))
    out.setdefault("suites", {})[suite] = new
    out.setdefault("reason", {}).update(reasons)
    return out, errors


def report(measured, metrics):
    totals = {m: [0, 0] for m in metrics}
    for pkg in sorted(measured, key=lambda p: measured[p][metrics[0]]):
        cells = []
        for m in metrics:
            cells.append(f"{m} {measured[pkg][m]:5.1f}%")
            key = m if m + "_total" in measured[pkg] else "stmt"
            totals[m][0] += measured[pkg][key + "_total"] - measured[pkg][key + "_missed"]
            totals[m][1] += measured[pkg][key + "_total"]
        print(f"{pkg:52s} " + "  ".join(cells))
    # Go's line total is not additive from the per-package record: skip it.
    shown = [m for m in metrics if all(m + "_total" in v for v in measured.values())]
    print("TOTAL " + "  ".join(f"{m} {pct(*totals[m]):.1f}% ({totals[m][1] - totals[m][0]} missed of "
                               f"{totals[m][1]})" for m in shown))


def load(path):
    with open(path) as f:
        return json.load(f)


def dump(path, data):
    with open(path, "w") as f:
        json.dump(data, f, indent=1, sort_keys=True)
        f.write("\n")


def main(argv):
    ap = argparse.ArgumentParser(prog="coverage.py")
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("go")
    p.add_argument("profile", nargs="+")
    p.add_argument("--json")
    p = sub.add_parser("java")
    p.add_argument("xml")
    p.add_argument("--json")
    p = sub.add_parser("report")
    p.add_argument("raw")
    p.add_argument("--out", help="where the reports go (default: RAW's parent)")
    p.add_argument("--tier-base")
    for name in ("check", "record"):
        p = sub.add_parser(name)
        p.add_argument("suite", choices=sorted(METRICS))
        p.add_argument("measured", nargs="+" if name == "record" else 1)
        p.add_argument("--floors", default=FLOORS)
        if name == "record":
            p.add_argument("--reason")
    a = ap.parse_args(argv)
    try:
        if a.cmd == "report":
            if a.tier_base:
                import gates  # lazy: gates imports this module
                if gates.docs_only(gates.changed_files(a.tier_base, ROOT)):
                    print("coverage: docs tier: no unit ran, nothing to check")
                    return 0
            home = os.environ.get("GRAALVM_HOME")
            java = os.path.join(home, "bin", "java") if home else "java"
            out = a.out or os.path.dirname(os.path.abspath(a.raw))
            return 0 if merge_report(a.raw, out, java) else 1
        if a.cmd in ("go", "java"):
            measured = go_coverage(a.profile) if a.cmd == "go" else java_coverage(a.xml)
            if not measured:
                print("coverage.py: nothing measured", file=sys.stderr)
                return 2
            report(measured, ("stmt", "line") if a.cmd == "go" else ("line", "branch"))
            if a.json:
                dump(a.json, measured)
            return 0
        floors = load(a.floors)
        if a.cmd == "check":
            return 0 if verdict(floors, a.suite, load(a.measured[0])) else 1
        floors, errors = record(floors, a.suite, [load(m) for m in a.measured], a.reason)
        for e in errors:
            print(f"COVERAGE FLOOR: {e}")
        if errors:
            return 1
        dump(a.floors, floors)
        return 0
    except (OSError, ValueError, KeyError, ET.ParseError, subprocess.CalledProcessError) as e:
        print(f"coverage.py: {e!r}", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))

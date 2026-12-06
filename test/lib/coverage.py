#!/usr/bin/env python3
"""test/lib/coverage.py -- per-package coverage of the new path, ratcheted against
test/coverage-floors.json (docs/dev/test-standards.md).

    coverage.py go PROFILE... [--json FILE]
        statement and line coverage per Go package, the union of the profiles
        (`go test -coverprofile`, `go tool covdata textfmt`)
    coverage.py java XML [--json FILE]
        line and branch coverage per Java package of a JaCoCo XML report
    coverage.py classes-digest DIR
        the digest of the .class files under DIR (names and contents)
    coverage.py complete RAW UNIT... --classes DIR
        fails unless every UNIT left RAW/<unit>.ok (coverage_run.sh collect)
        and every Java unit's marker is the digest of DIR: the parts of one
        run, over the classes the report will describe
    coverage.py check SUITE MEASURED.json [--floors FILE]
        fails on a package below a floor, a measured package without a floor,
        and a floor whose package is gone
    coverage.py record SUITE MEASURED.json... [--floors FILE] [--reason TEXT]
        raises floors to the measured value minus the suite's margin (the
        minimum over several runs); lowering or removing one needs --reason.
        The margin is the larger of "slack" points and "slack_items" lines or
        branches of the package: what concurrent code may or may not reach

Suites: `go-unit` (`go test` of internal/toolexec, every push, test-toolexec),
`go-full` (`make coverage`: the same plus the instrumented binaries its
end-to-end tests build and run) and `java-full` (`make coverage`: unit tests
plus the differential gates under a JaCoCo agent).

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
import hashlib
import json
import math
import os
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
FLOORS = os.path.join(ROOT, "test", "coverage-floors.json")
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
def complete(raw, units, digest):
    """Errors: a unit without a marker, a Java unit (marker other than "-")
    whose classes are not digest."""
    errors = []
    for u in units:
        try:
            with open(os.path.join(raw, u + ".ok")) as f:
                mark = f.read().strip()
        except OSError:
            errors.append(f"unit {u}: no {u}.ok in {raw} (its part did not run or did not finish)")
            continue
        if mark != "-" and mark != digest:
            errors.append(f"unit {u}: ran other classes ({mark[:12]}) than the report's ({digest[:12]})")
    return errors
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
    p = sub.add_parser("classes-digest")
    p.add_argument("dir")
    p = sub.add_parser("complete")
    p.add_argument("raw")
    p.add_argument("units", nargs="+")
    p.add_argument("--classes", required=True)
    for name in ("check", "record"):
        p = sub.add_parser(name)
        p.add_argument("suite", choices=sorted(METRICS))
        p.add_argument("measured", nargs="+" if name == "record" else 1)
        p.add_argument("--floors", default=FLOORS)
        if name == "record":
            p.add_argument("--reason")
    a = ap.parse_args(argv)
    try:
        if a.cmd == "classes-digest":
            print(classes_digest(a.dir))
            return 0
        if a.cmd == "complete":
            errors = complete(a.raw, a.units, classes_digest(a.classes))
            for e in errors:
                print(f"COVERAGE INCOMPLETE: {e}")
            return 1 if errors else 0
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
            measured = load(a.measured[0])
            errors = check(floors, a.suite, measured)
            for e in errors:
                print(f"COVERAGE FLOOR: {e}")
            if errors:
                return 1
            want = floors["suites"][a.suite]
            above = sum(1 for p in measured for m in METRICS[a.suite] if measured[p][m] - want[p][m]
                        > max(floors.get("slack", {}).get(a.suite, 0.0),
                              100.0 * floors.get("slack_items", {}).get(a.suite, 0)
                              / (measured[p].get(m + "_total") or float("inf"))) + 2)
            print(f"coverage floors clean ({a.suite}: {len(measured)} packages"
                  + (f"; {above} values > 2 points above their floor: record" if above else "") + ")")
            return 0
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

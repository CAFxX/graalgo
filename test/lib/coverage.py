#!/usr/bin/env python3
"""test/lib/coverage.py -- per-package coverage of the new path, ratcheted against
test/coverage-floors.json (docs/dev/test-standards.md).

    coverage.py go PROFILE... [--json FILE]
        statement and line coverage per Go package, the union of the profiles
        (`go test -coverprofile`, `go tool covdata textfmt`)
    coverage.py java-scope CLASSES OUT_DIR
        copies the in-scope class files (below) of CLASSES into OUT_DIR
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
`go-full` (`make coverage`: the same plus the instrumented binaries its
end-to-end tests build and run) and `java-full` (`make coverage`: unit tests
plus the differential gates under a JaCoCo agent).

Forward-only: check_ratchets.py (`make check-repo`) compares the floors file
with the git base through `unreasoned_drops`: a floor lowered or removed needs
a `reason` entry ("<suite>/<package>") added or changed in the same change.

Go measures basic blocks ("statements"), not branches: an `if` without `else`
has no counter for the false edge. Java is measured with JaCoCo (line and
branch). Java scope: every class of graalgo.go.* and graalgo.gir, and every
shared-runtime class they, the language or the bundle launchers reach (jdeps),
the walk not entering the v1 packages; what is not reached is v1-only and is
deleted at M3 (toolexec-design 9.1).

Exit: 0 ok, 1 a floor violated, 2 usage or unreadable input.
"""
import argparse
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
METRICS = {"go-unit": ("stmt", "line"), "go-full": ("stmt", "line"), "java-full": ("line", "branch")}
# Packages that are never measured: code generators (run by `make generate`,
# whose drift check is their test).
GO_EXCLUDED = re.compile(r"/gen$")
# v1, deleted at M3: the reachability walk does not enter these.
V1_PREFIXES = ("graalgo.frontend.", "graalgo.values.", "graalgo.sched.launcher.", "graalgo.iface.",
               "graalgo.p3", "graalgo.rtstack.", "graalgo.rtmemstats.")
JAVA_ROOTS = re.compile(r"^graalgo\.(go\.|gir\.|language\.GoLanguage$|launcher\.Bundle|launcher\.GoPolyglot$)")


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


def top_class(name):
    return name.split("$", 1)[0]


def reachable(edges, classes):
    """The in-scope top-level classes: the roots and what they reach outside v1."""
    seen = {c for c in classes if JAVA_ROOTS.match(c)}
    todo = list(seen)
    while todo:
        for dep in edges.get(todo.pop(), ()):
            if dep in classes and dep not in seen and not dep.startswith(V1_PREFIXES):
                seen.add(dep)
                todo.append(dep)
    return seen


def class_edges(classes_dir):
    jdeps = os.path.join(os.environ.get("GRAALVM_HOME") or os.path.expanduser("~/tools/graalvm-jdk-25"),
                         "bin", "jdeps")
    lib = os.path.join(ROOT, "internal", "backend", "truffle", "lib")
    cp = ":".join(os.path.join(lib, j) for j in sorted(os.listdir(lib)) if j.endswith(".jar"))
    out = subprocess.run([jdeps, "-J-Xmx1g", "--multi-release", "25", "-verbose:class", "-filter:none",
                          "-cp", cp, classes_dir], capture_output=True, text=True, check=True).stdout
    edges = {}
    for line in out.splitlines():
        f = line.split()
        if len(f) >= 3 and f[1] == "->" and f[2].startswith("graalgo."):
            edges.setdefault(top_class(f[0]), set()).add(top_class(f[2]))
    return edges


def java_scope(classes_dir, out_dir, edges=None):
    files = {}
    for dirpath, _, names in os.walk(classes_dir):
        for n in names:
            if n.endswith(".class"):
                rel = os.path.relpath(os.path.join(dirpath, n), classes_dir)
                files.setdefault(top_class(rel[:-len(".class")].replace(os.sep, ".")), []).append(rel)
    scope = reachable(class_edges(classes_dir) if edges is None else edges, set(files))
    for c in scope:
        for rel in files[c]:
            dst = os.path.join(out_dir, rel)
            os.makedirs(os.path.dirname(dst), exist_ok=True)
            shutil.copyfile(os.path.join(classes_dir, rel), dst)
    return scope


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
    p = sub.add_parser("java-scope")
    p.add_argument("classes")
    p.add_argument("out")
    for name in ("check", "record"):
        p = sub.add_parser(name)
        p.add_argument("suite", choices=sorted(METRICS))
        p.add_argument("measured", nargs="+" if name == "record" else 1)
        p.add_argument("--floors", default=FLOORS)
        if name == "record":
            p.add_argument("--reason")
    a = ap.parse_args(argv)
    try:
        if a.cmd == "java-scope":
            print(f"java scope: {len(java_scope(a.classes, a.out))} top-level classes")
            return 0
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

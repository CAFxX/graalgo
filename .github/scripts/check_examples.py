#!/usr/bin/env python3
"""examples/ structure gate (make check-repo; examples/README.md).

The examples tree is documentation that is executed: test/examples/run.sh
(`make test-examples`) runs every example and compares it with its
expected/ files. This gate keeps the tree itself honest, without a JVM:

1. examples/README.md has a table row linking every example directory, and
   every linked directory exists.
2. An example is a directory with a go.mod (runnable) or without one (a
   feature that cannot be shown yet). A runnable example has a README with
   "## Run" and "## Expected output", no "(planned)" in its title, expected/run.out
   when it has a main package, expected/test.out when it has tests, and nothing
   else in expected/ but an optional `status` (a non-zero number). Its README
   contains each expected file's text verbatim, so documentation and the gate's
   oracle cannot drift apart. `testargs` needs tests, `via-go-run` a main
   package. `graalgo-only` (a program that needs graalgo, ADR-0026 D8) needs a
   main package in a file built with the tag `graalgo` and a twin under
   `!graalgo`, so gc builds the module too, and no tests (the gate would
   compare their gc run with an oracle gc cannot produce).
3. A planned example is a README whose title says "(planned)", beside nothing
   else but that README: no Go, no Java, no expected files (code that is not
   run is not an example), and its index row says "(planned)".

Usage: check_examples.py [repo-root]
"""

import re
import sys
from pathlib import Path

EXPECTED = {"run.out", "test.out", "status"}
MAIN_PKG = re.compile(r"^package main\s*$", re.M)
BUILD_LINE = re.compile(r"^//go:build (.+)$", re.M)


def has_main(d):
    return any(MAIN_PKG.search(f.read_text(errors="replace")) for f in d.glob("*.go"))


def check_runnable(d, readme, errs):
    name = d.name
    text = readme.read_text(errors="replace")
    title = text.splitlines()[0] if text else ""
    if "(planned)" in title:
        errs.append(f"examples/{name}: has a go.mod but its README title says (planned)")
    for heading in ("## Run", "## Expected output"):
        if heading not in text:
            errs.append(f"examples/{name}/README.md: no \"{heading}\" section")
    main = has_main(d)
    tests = any(d.rglob("*_test.go"))
    if not main and not tests:
        errs.append(f"examples/{name}: no main package and no tests: nothing for the gate to run")
    exp = d / "expected"
    present = {f.name for f in exp.iterdir()} if exp.is_dir() else set()
    for stray in sorted(present - EXPECTED):
        errs.append(f"examples/{name}/expected/{stray}: not an expected file (run.out, status, test.out)")
    for want, needed in (("run.out", main), ("test.out", tests)):
        if needed and want not in present:
            errs.append(f"examples/{name}: expected/{want} is missing")
        elif not needed and want in present:
            errs.append(f"examples/{name}: expected/{want} without a {'main package' if want == 'run.out' else 'test'}")
        elif want in present and (exp / want).read_text(errors="replace") not in text:
            errs.append(f"examples/{name}/README.md: does not contain expected/{want} verbatim")
    if "status" in present:
        status = (exp / "status").read_text().strip()
        if not status.isdigit() or int(status) == 0:
            errs.append(f"examples/{name}/expected/status: {status!r}, want a non-zero exit status (omit the file for 0)")
        if not main:
            errs.append(f"examples/{name}: expected/status without a main package")
    if (d / "testargs").exists() and not tests:
        errs.append(f"examples/{name}: testargs without tests")
    if (d / "via-go-run").exists() and not main:
        errs.append(f"examples/{name}: via-go-run without a main package")
    if (d / "graalgo-only").exists():
        mains = {}
        for f in d.glob("*.go"):
            text = f.read_text(errors="replace")
            if MAIN_PKG.search(text):
                m = BUILD_LINE.search(text)
                mains[m.group(1).strip() if m else ""] = f.name
        for want in ("graalgo", "!graalgo"):
            if want not in mains:
                errs.append(f"examples/{name}: graalgo-only without a main package file under //go:build {want}")
        if tests:
            errs.append(f"examples/{name}: graalgo-only with tests: gc cannot run them as graalgo does")


def check_planned(d, readme, errs):
    name = d.name
    title = (readme.read_text(errors="replace").splitlines() or [""])[0]
    if "(planned)" not in title:
        errs.append(f"examples/{name}: no go.mod, so its README title must say (planned)")
    for f in sorted(d.rglob("*")):
        if f.is_file() and f != readme:
            errs.append(f"examples/{name}: {f.relative_to(d)} beside a (planned) README: code that is not run is not an example")


def scan(root):
    root = Path(root)
    ex = root / "examples"
    if not ex.is_dir():
        return ["examples/: missing"]
    errs = []
    index = ex / "README.md"
    if not index.is_file():
        return ["examples/README.md: missing"]
    rows = {}
    for line in index.read_text(errors="replace").splitlines():
        m = re.match(r"^\|\s*\[([^\]]+)\]\(([^/)]+)/README\.md\)\s*\|(.*)$", line)
        if m:
            rows[m.group(2)] = line
    dirs = sorted(p for p in ex.iterdir() if p.is_dir())
    if not dirs:
        errs.append("examples/: no example")
    for d in dirs:
        readme = d / "README.md"
        if not readme.is_file():
            errs.append(f"examples/{d.name}: no README.md")
            continue
        planned = not (d / "go.mod").is_file()
        (check_planned if planned else check_runnable)(d, readme, errs)
        row = rows.get(d.name)
        if row is None:
            errs.append(f"examples/README.md: no table row linking {d.name}/README.md")
        elif ("(planned)" in row) != planned:
            errs.append(f"examples/README.md: the row of {d.name} {'lacks' if planned else 'has'} (planned), "
                        f"but the example {'has no' if planned else 'has a'} go.mod")
    for name in sorted(set(rows) - {d.name for d in dirs}):
        errs.append(f"examples/README.md: the row of {name} links a directory that does not exist")
    return errs


def main():
    root = Path(sys.argv[1]) if len(sys.argv) > 1 else Path(__file__).resolve().parents[2]
    errs = scan(root)
    for e in errs:
        print(f"check_examples: {e}")
    if errs:
        sys.exit(1)
    print("check_examples: ok")


if __name__ == "__main__":
    main()

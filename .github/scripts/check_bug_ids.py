#!/usr/bin/env python3
"""BUG-id gate (make check-repo).

docs/dev/bugs.md is the bug register: one table row per id,
`| BUG-NNNN | ... |`. Parallel lanes mint ids independently, and twice
they minted the same one (two rows with one id, or a renumbering that left
citations pointing at the other bug). Two rules:

1. Every BUG id has exactly one row in docs/dev/bugs.md (no duplicate rows).
2. Every BUG id cited anywhere in the tracked tree (registers, code,
   comments, docs, the archive included) has that row: a citation of an id
   that was never minted, or a typo, fails.

Skipped: test fixtures that cite fake ids on purpose (FIXTURES) and binary
files. The diffharness `registers` gate checks the exclusion registers'
citations too; this gate is the tree-wide complement.

Usage: check_bug_ids.py [repo-root]
"""

import re
import subprocess
import sys
from pathlib import Path

REGISTER = "docs/dev/bugs.md"
ID = re.compile(r"\bBUG-\d{4}\b")
ROW = re.compile(r"^\|\s*(BUG-\d{4})\s*\|", re.M)
# Test fixtures that cite unregistered ids on purpose.
FIXTURES = re.compile(r"^(test/corpus/test_std_gate\.py"
                      r"|test/differential/internal/harness/exclusions_test\.go"
                      r"|test/fuzz/test_fuzz\.py)$")


def tracked(root):
    out = subprocess.run(["git", "-C", str(root), "ls-files", "-z"],
                         check=True, capture_output=True).stdout.decode()
    return [p for p in out.split("\0") if p and not FIXTURES.match(p)]


def rows(text):
    """Returns {id: [line numbers of its rows]}."""
    found = {}
    for m in ROW.finditer(text):
        found.setdefault(m.group(1), []).append(text.count("\n", 0, m.start()) + 1)
    return found


def scan(root, files=None):
    root = Path(root)
    reg = root / REGISTER
    if not reg.is_file():
        return [f"{REGISTER}: missing"]
    defined = rows(reg.read_text(errors="replace"))
    errors = []
    if not defined:
        errors.append(f"{REGISTER}: no `| BUG-NNNN |` rows")
    for bid, lines in sorted(defined.items()):
        if len(lines) > 1:
            errors.append(f"{REGISTER}: {bid} has {len(lines)} rows (lines "
                          f"{', '.join(map(str, lines))}): mint a new id from your lane's range for one of them")
    for rel in (files if files is not None else tracked(root)):
        p = root / rel
        if not p.is_file():
            continue
        data = p.read_bytes()
        if b"\0" in data[:8192]:
            continue
        for n, line in enumerate(data.decode(errors="replace").splitlines(), 1):
            for m in ID.finditer(line):
                if m.group(0) not in defined:
                    errors.append(f"{rel}:{n}: {m.group(0)} has no row in {REGISTER}")
    return errors


def main(argv):
    root = Path(argv[1]) if len(argv) > 1 else Path(__file__).resolve().parents[2]
    errors = scan(root)
    if errors:
        print("BUG-ID GATE FAILED (duplicate register rows, or cited ids with no row):")
        for e in errors:
            print("  " + e)
        return 1
    print("BUG-id gate clean")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))

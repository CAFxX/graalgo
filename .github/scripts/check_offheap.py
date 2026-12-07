#!/usr/bin/env python3
"""Off-heap / NIO / FFM confinement gate (make check, via the truffle
module's `check`).

Go values live on the JVM heap behind GC barriers (ADR-0002 D3/F3), and
goroutine I/O must go through the slot-releasing scheduler path
(GG-SCHED-0006). Direct use of `java.nio.channels`, the FFM API
(`java.lang.foreign`, `MemorySegment`, `Arena`) or raw off-heap memory
(`allocateDirect`, `allocateMemory`) bypasses both.

The recovery's syscall boundary (abi-spike P2, ADR-0009: Panama syscall
table, the GG-0063 epoll poller and the GG-0064 spawn helper) needs exactly
this surface, so it is confined to ONE designated package:
`graalgo.syscall` (`internal/backend/*/src/{main,test}/java/graalgo/syscall/`:
the package and its unit tests, which fill the native copies as a kernel would).
Everywhere else under internal/backend it is forbidden.

Usage: check_offheap.py [repo-root]
"""

import re
import sys
from pathlib import Path

PATTERN = re.compile(r"java\.nio\.channels|java\.lang\.foreign|\bMemorySegment\b|\bArena\b|"
                     r"\ballocateDirect\b|\ballocateMemory\b")
ALLOWED_PKG = re.compile(r"^internal/backend/[^/]+/src/(main|test)/java/graalgo/syscall/")

def scan(root):
    root = Path(root)
    errors = []
    for p in sorted((root / "internal/backend").rglob("*.java")):
        rel = p.relative_to(root).as_posix()
        if "/src/" not in rel or ALLOWED_PKG.match(rel):
            continue
        errors.extend(f"{rel}:{n}: {l.strip()}"
                      for n, l in enumerate(p.read_text(errors="replace").splitlines(), 1)
                      if PATTERN.search(l))
    return errors


def main(argv):
    root = Path(argv[1]) if len(argv) > 1 else Path(__file__).resolve().parents[2]
    errors = scan(root)
    if errors:
        print("OFF-HEAP/NIO GATE FAILED (only graalgo.syscall may use java.nio.channels, "
              "FFM or off-heap memory):")
        for e in errors:
            print("  " + e)
        return 1
    print("off-heap/NIO confinement gate clean")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))

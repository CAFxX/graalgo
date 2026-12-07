#!/usr/bin/env python3
"""The excluded tests of test/gotest/std.txt: an excluded test is expected to
fail in the way its line pins, and no other. A line is

    <package> <test> <signature> <reason>

where the signature hashes what `go test -v -run=^<test>$` said: its exit
status and the set of distinct messages of its output, normalized as the
gotest gate's (norm.py). Left out is what differs between runs and hosts of one
and the same failure: go test's progress and verdict lines, the JVM's warnings, the line numbers
of test log messages, how often a message repeats (which subtests of a racy
failure hit it), addresses, the directories given to `judge` and the numbers
in the names of temporary files (under the directory named $TMP). A new
message — an assertion, a panic, a build error — changes it. Where the output
is not reproducible even so (process ids, timing counters, racing helpers),
the signature is `unpinned` and the reason says why: such a test must still
fail, in any way.

Usage: std_excl.py check <std.txt>
       std_excl.py judge <std.txt> <package> <test> <exit status> <log> [DIR=NAME...]

`judge` exits 1, naming the verdict, when the test passes (STALE) or fails
differently (DRIFT, with the signature of what it did).
"""
import hashlib
import re
import sys

import norm

SIGNATURE = re.compile(r'^([0-9a-f]{16}|unpinned)$')
# go test's progress and verdict lines. Not its "exit status N": go test itself
# exits 1 however the test binary ended.
PROGRESS = re.compile(r'^\s*(=== (RUN|PAUSE|CONT|NAME)\b|--- (PASS|FAIL|SKIP):|(PASS|FAIL)$|(ok|FAIL)\s)')
# The JVM's own warnings, which depend on the host (as test/m1r/stack.sh drops them).
JVM_NOISE = re.compile(r'^WARNING: |^NOTE: Picked up|\[warning\]\[')
LOCATION = re.compile(r'^(\s*\w+_test\.go):\d+:')


def exclusions(path):
    """{(package, test): signature}; ValueError names the first bad line."""
    packages, out = set(), {}
    with open(path, encoding='utf-8') as f:
        for number, line in enumerate(f, 1):
            fields = line.split()
            if not fields or line.startswith('#'):
                continue
            where = f'{path}:{number}'
            if len(fields) == 1:
                packages.add(fields[0])
                continue
            if len(fields) < 4 or not SIGNATURE.match(fields[2]):
                raise ValueError(f'{where}: want <package> <test> <16 hex digit signature|unpinned> <reason>')
            key = (fields[0], fields[1])
            if fields[0] not in packages:
                raise ValueError(f'{where}: package {fields[0]} is not listed above')
            if key in out:
                raise ValueError(f'{where}: {fields[0]} {fields[1]} is excluded twice')
            out[key] = fields[2]
    return out


def messages(output, directories):
    """The distinct messages of a run's output; directories: {path: stable name}."""
    for path in sorted(directories, key=len, reverse=True):
        output = output.replace(path, directories[path])
    output = re.sub(r'\$TMP\S*', lambda m: re.sub(r'\d+', 'N', m.group()), output)
    output = re.sub(r'0x[0-9a-f]+', '0x?', norm.normalize(output))
    return sorted({LOCATION.sub(r'\1:', line).strip() for line in output.splitlines()
                   if line.strip() and not PROGRESS.match(line) and not JVM_NOISE.search(line)})


def signature(status, output, directories):
    """The signature of a failing run."""
    text = '\n'.join([str(status), *messages(output, directories)])
    return hashlib.sha256(text.encode()).hexdigest()[:16]


def judge(pinned, test, status, output, directories):
    """None for the pinned (or any, when unpinned) failure, else the verdict."""
    if status == 0:
        if f'--- PASS: {test} ' in output:
            return 'STALE', 'passes now, remove its line from std.txt'
        return 'STALE', 'no such test failed'
    if pinned == 'unpinned':
        return None
    got = signature(status, output, directories)
    if got != pinned:
        return 'DRIFT', f'fails differently: signature {got}, std.txt pins {pinned} (exit status {status})'
    return None


def main(argv):
    if len(argv) == 3 and argv[1] == 'check':
        exclusions(argv[2])
        return 0
    if len(argv) >= 7 and argv[1] == 'judge':
        _, _, path, package, test, status, log = argv[:7]
        directories = dict(arg.split('=', 1) for arg in argv[7:])
        if '' in directories:
            raise ValueError('empty directory to replace')
        with open(log, encoding='utf-8', errors='replace') as f:
            output = f.read()
        verdict = judge(exclusions(path)[(package, test)], test, int(status), output, directories)
        if verdict is None:
            return 0
        print(f'{verdict[0]} {package} {test}: {verdict[1]}')
        return 1
    print(__doc__, file=sys.stderr)
    return 2


if __name__ == '__main__':
    try:
        sys.exit(main(sys.argv))
    except ValueError as e:
        print(f'std_excl: {e}', file=sys.stderr)
        sys.exit(2)

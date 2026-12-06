#!/usr/bin/env python3
"""Normalize `go test` and test-binary output so that gc's and graalgo's
legs of test/gotest compare byte for byte, modulo timing and scheduling:

- durations, benchmark counts and figures, and the host's cpu line;
- the order of the lines in which parallel subtests resume and finish;
- the frames of a goroutine dump (the traceback corpus's subject), keeping
  the headers with their wait reasons: the panicking goroutine's first,
  the others sorted (gc lists them in allocation order of its g structs);
- in a `-json` stream: event times, and the interleaving of packages.

Usage: norm.py <file>  (prints the normalized text).
"""
import json
import re
import sys

HEADER = re.compile(r'^goroutine \d+(?: gp=\S+ m=\S+(?: mp=\S+)?)? (\[.*\]):$')
DUMP_END = ('FAIL', 'ok ', 'exit status')
PARALLEL = re.compile(r'^(=== (CONT|NAME)\s+\S+/\d+$|\s+--- (PASS|FAIL): \S+/\d+ )')
BENCH = re.compile(r'^(Benchmark[^\s-]*)(-\d+)?\s+\d+\s+[\d.]+ ns/op(.*)$')


def drop_frames(lines):
    out, headers = [], []

    def flush():
        out.extend(headers[:1] + sorted(headers[1:]))
        headers.clear()

    for line in lines:
        m = HEADER.match(line)
        if m:
            headers.append('goroutine N ' + m.group(1))
        elif not headers:
            out.append(line)
        elif line.startswith(DUMP_END):
            flush()
            out.append(line)
    flush()
    return out


def timing(line):
    line = re.sub(r'\(\d+\.\d+s\)', '(T)', line)
    line = re.sub(r'^(ok|FAIL)(\s+\S+\s+)\d+\.\d+s', r'\1\2T', line)
    line = re.sub(r'^(\t\t\S+) \((?:\d+m)?\d+m?s\)$', r'\1 (T)', line)  # "running tests:"
    m = BENCH.match(line)
    if m:
        line = m.group(1) + ' N T ns/op' + re.sub(r'\s*\d+', ' N', m.group(3))
    if line.startswith('cpu: '):
        line = 'cpu: X'
    return line


def sort_parallel(lines):
    out, run = [], []
    for line in lines:
        if PARALLEL.match(line):
            run.append(line)
            continue
        out += sorted(run)
        run = []
        out.append(line)
    return out + sorted(run)


def text(s):
    lines = [timing(line) for line in drop_frames(s.splitlines())]
    return ''.join(line + '\n' for line in sort_parallel(lines))


def events(s):
    """A `go test -json` stream: each package's events together, in their own
    order (packages run in parallel). The output events of a test are joined
    before they are normalized as text: a dump spans several."""
    packages, other = {}, []
    for line in s.splitlines():
        try:
            e = json.loads(line)
        except ValueError:
            other.append(line)
            continue
        e.pop('Time', None)
        e.pop('Elapsed', None)
        merged = packages.setdefault(e.get('Package', ''), [])
        if ('Output' in e and merged and 'Output' in merged[-1]
                and {**merged[-1], 'Output': ''} == {**e, 'Output': ''}):
            merged[-1]['Output'] += e['Output']
        else:
            merged.append(e)
    out = [timing(line) for line in other]
    for name in sorted(packages):
        for e in packages[name]:
            if 'Output' in e:
                e['Output'] = text(e['Output'])
            out.append(json.dumps(e, sort_keys=True))
    return ''.join(line + '\n' for line in out)


def normalize(s):
    return events(s) if s.startswith('{') else text(s)


if __name__ == '__main__':
    with open(sys.argv[1], encoding='utf-8', errors='replace') as f:
        sys.stdout.write(normalize(f.read()))

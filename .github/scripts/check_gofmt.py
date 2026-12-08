#!/usr/bin/env python3
"""check_gofmt.py [repo-root] — every Go file of the tree is gofmt-formatted.

Covers tracked and not-yet-added files. Left alone: docs/archive (frozen),
test/corpus (programs whose line numbers the recorded runs may hold) and
what the go tool itself ignores for a leading `_` (planted broken input).
gofmt is the one on PATH.
Exit 1 naming each unformatted or unparsable file.
"""
import os
import subprocess
import sys

EXEMPT = ('docs/archive/', 'test/corpus/')


def go_files(root):
    out = subprocess.run(
        ['git', '-C', root, 'ls-files', '-z', '--cached', '--others', '--exclude-standard', '--', '*.go'],
        check=True, capture_output=True, text=True).stdout
    return [f for f in out.split('\0')
            if f and not f.startswith(EXEMPT)
            and not any(part.startswith('_') for part in f.split('/'))
            and os.path.exists(os.path.join(root, f))]


def violations(root):
    files = go_files(root)
    if not files:
        return [f'{root}: no Go file found']
    r = subprocess.run(['gofmt', '-l', '--', *files], cwd=root, capture_output=True, text=True)
    bad = r.stdout.splitlines() + r.stderr.splitlines()
    if r.returncode and not bad:
        bad = [f'gofmt exited {r.returncode}']
    return bad


def main(argv):
    bad = violations(argv[1] if len(argv) > 1 else '.')
    for b in bad:
        print(b)
    if bad:
        print(f'GOFMT GATE FAILED: {len(bad)} finding(s) (fix: gofmt -w <file>)')
        return 1
    print('gofmt: every Go file is formatted')
    return 0


if __name__ == '__main__':
    sys.exit(main(sys.argv))

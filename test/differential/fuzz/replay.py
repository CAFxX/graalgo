#!/usr/bin/env python3
"""Replay native fuzz corpora differentially (GG-0037(i)).

Materializes corpus entries as single-file Go programs calling the
target stdlib function, writing a diffharness corpus directory. The
caller then runs `diffharness run -config backends.json -corpus
<dir>` for the gc-vs-graalgo differential.

Corpus sources (each a dir with FuzzXxx/ subdirs of corpus files):

  --seeds DIR    f.Add seed corpus, materialized by seeddump from
                 seeds.go. Required: every target must have seeds,
                 and the materialized count per target must be at
                 least the seed count (the floor). This is the
                 regression guard for the original bug, where the
                 replay read only testdata/fuzz/ — a directory
                 `go test -fuzz` never populates with mutations
                 (they live in the fuzz cache) or seeds (written
                 nowhere) — and silently materialized zero programs.
  --fuzzdir DIR  mutated corpus; repeatable. Point it at the fuzz
                 cache (run_fuzz_native.sh sets -test.fuzzcachedir
                 to a known dir) and at testdata/fuzz (failing
                 inputs the fuzzer writes there). A missing dir is
                 fine (no failures yet); an unreadable or
                 unparseable entry is fatal, never silently skipped.

  --require-mutated
                 Fail if no mutated entry was materialized. The
                 soak script passes this so a fuzz run that
                 produced nothing replayable goes red instead of
                 replaying seeds only and calling it fuzz coverage.

Identical entries (a mutation equal to a seed, or the same input in
cache and testdata) are materialized once.

Usage: replay.py --seeds DIR [--fuzzdir DIR ...] [--require-mutated]
                 --out DIR
"""
import argparse
import os
import re
import sys

# TEMPLATES[target] = (imports, argtypes, body-template).
# {a0}, {a1}, ... are replaced with Go-quoted input literals.
TEMPLATES = {
    "FuzzStringsToUpper": (
        ["strings"], ["string"],
        'fmt.Printf("%q", strings.ToUpper({a0}))'),
    "FuzzStringsToLower": (
        ["strings"], ["string"],
        'fmt.Printf("%q", strings.ToLower({a0}))'),
    "FuzzStringsTrimSpace": (
        ["strings"], ["string"],
        'fmt.Printf("%q", strings.TrimSpace({a0}))'),
    "FuzzStringsCount": (
        ["strings"], ["string", "string"],
        'fmt.Printf("%d", strings.Count({a0}, {a1}))'),
    "FuzzStringsReplaceAll": (
        ["strings"], ["string", "string", "string"],
        'fmt.Printf("%q", strings.ReplaceAll({a0}, {a1}, {a2}))'),
    "FuzzStrconvAtoi": (
        ["strconv"], ["string"],
        'n, err := strconv.Atoi({a0}); fmt.Printf("%d|%v", n, err)'),
    "FuzzStrconvItoa": (
        ["strconv"], ["int"],
        'fmt.Printf("%q", strconv.Itoa({a0}))'),
    "FuzzBytesToUpper": (
        ["bytes"], ["[]byte"],
        'fmt.Printf("%q", bytes.ToUpper({a0}))'),
}


class ReplayError(Exception):
    pass


def go_quote_string(b):
    """Go double-quoted literal for the exact bytes b."""
    out = ['"']
    for byte in b:
        if byte == 0x22:  # "
            out.append('\\"')
        elif byte == 0x5C:  # backslash
            out.append('\\\\')
        elif byte == 0x0A:
            out.append('\\n')
        elif byte == 0x09:
            out.append('\\t')
        elif byte == 0x0D:
            out.append('\\r')
        elif 32 <= byte < 127:
            out.append(chr(byte))
        else:
            out.append('\\x%02x' % byte)
    out.append('"')
    return ''.join(out)


def go_quote_bytes(b):
    return '[]byte{' + ', '.join(str(x) for x in b) + '}'


_SIMPLE_ESCAPES = {
    'a': 0x07, 'b': 0x08, 'f': 0x0C, 'n': 0x0A, 'r': 0x0D,
    't': 0x09, 'v': 0x0B, '\\': 0x5C, "'": 0x27, '"': 0x22,
}


def unquote_go_string(lit):
    """Decode a Go string literal to its exact bytes.

    Corpus files are written with strconv.Quote, which emits \\xNN
    for invalid-UTF-8 bytes, \\uNNNN / \\UNNNNNNNN for valid but
    non-printable runes, and raw UTF-8 for printable runes. All
    three shapes must decode byte-exactly or mutated inputs are
    silently lost (the previous decoder crashed on \\u escapes).
    """
    if len(lit) >= 2 and lit[0] == '`' and lit[-1] == '`':
        # Raw string literal: no escapes; carriage returns stripped.
        return lit[1:-1].replace('\r', '').encode('utf-8')
    if len(lit) < 2 or lit[0] != '"' or lit[-1] != '"':
        raise ReplayError(f'cannot unquote {lit!r}')
    inner = lit[1:-1]
    out = bytearray()
    i = 0
    while i < len(inner):
        ch = inner[i]
        if ch != '\\':
            out += ch.encode('utf-8')
            i += 1
            continue
        i += 1
        if i >= len(inner):
            raise ReplayError(f'trailing backslash in {lit!r}')
        esc = inner[i]
        i += 1
        if esc in _SIMPLE_ESCAPES:
            out.append(_SIMPLE_ESCAPES[esc])
        elif esc == 'x':
            out.append(int(inner[i:i + 2], 16))
            i += 2
        elif esc == 'u':
            out += chr(int(inner[i:i + 4], 16)).encode('utf-8')
            i += 4
        elif esc == 'U':
            out += chr(int(inner[i:i + 8], 16)).encode('utf-8')
            i += 8
        elif esc in '01234567':
            # Octal byte escape \ooo (exactly three digits in Go).
            out.append(int(esc + inner[i:i + 2], 8))
            i += 2
        else:
            raise ReplayError(f'unknown escape \\{esc} in {lit!r}')
    return bytes(out)


def parse_corpus_file(path):
    """Parse a Go fuzz corpus file into a list of (type, value).

    String and []byte values are exact bytes; int values are ints.
    """
    with open(path, 'rb') as f:
        data = f.read()
    try:
        text = data.decode('utf-8')
    except UnicodeDecodeError as e:
        raise ReplayError(f'{path}: corpus file is not UTF-8: {e}')
    lines = text.splitlines()
    if not lines or lines[0] != 'go test fuzz v1':
        raise ReplayError(f'{path}: not a v1 fuzz corpus file')
    vals = []
    for line in lines[1:]:
        line = line.strip()
        if not line:
            continue
        m = re.match(r'^(string|\[\]byte|int|int64)\((.*)\)$', line, re.S)
        if not m:
            raise ReplayError(f'{path}: cannot parse corpus line: {line!r}')
        typ, lit = m.group(1), m.group(2)
        try:
            vals.append((typ, parse_go_literal(typ, lit)))
        except (ValueError, ReplayError) as e:
            raise ReplayError(f'{path}: {e}')
    if not vals:
        raise ReplayError(f'{path}: corpus file has no arguments')
    return vals


def parse_go_literal(typ, lit):
    lit = lit.strip()
    if typ == 'string':
        return unquote_go_string(lit)
    if typ == '[]byte':
        if lit.startswith('"') or lit.startswith('`'):
            return unquote_go_string(lit)
        if lit.startswith('[]byte{') and lit.endswith('}'):
            inner = lit[len('[]byte{'):-1]
            return bytes(int(x, 0) for x in inner.split(',') if x.strip())
        raise ReplayError(f'cannot parse []byte literal {lit!r}')
    if typ in ('int', 'int64'):
        return int(lit, 0)
    raise ReplayError(f'unsupported corpus type {typ}')


def render_arg(typ, val):
    if typ == 'string':
        return go_quote_string(val)
    if typ == '[]byte':
        return go_quote_bytes(val)
    if typ == 'int':
        return str(val)
    raise ReplayError(f'unsupported arg type {typ}')


def read_corpus_dir(root, target, argtypes, required):
    """Read every corpus entry for target under root/FuzzXxx/.

    Returns a list of rendered-arg tuples (the dedup key and the
    program body inputs). Missing dir: fatal if required, else [].
    """
    cdir = os.path.join(root, target)
    if not os.path.isdir(cdir):
        if required:
            raise ReplayError(f'{target}: no corpus dir at {cdir}')
        return []
    entries = []
    for fn in sorted(os.listdir(cdir)):
        if fn.startswith('.'):
            continue
        path = os.path.join(cdir, fn)
        if not os.path.isfile(path):
            continue
        vals = parse_corpus_file(path)
        if len(vals) != len(argtypes):
            raise ReplayError(
                f'{path}: want {len(argtypes)} args, have {len(vals)}')
        rendered = []
        for i, ((typ, val), want) in enumerate(zip(vals, argtypes)):
            if typ != want and not (want == 'int' and typ == 'int64'):
                raise ReplayError(
                    f'{path}: arg {i} type {typ} != {want}')
            rendered.append(render_arg(want, val))
        entries.append(tuple(rendered))
    return entries


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument('--seeds', required=True,
                    help='seed corpus dir (seeddump output, FuzzXxx/ subdirs)')
    ap.add_argument('--fuzzdir', action='append', default=[],
                    help='mutated corpus dir (fuzz cache, testdata/fuzz); repeatable')
    ap.add_argument('--require-mutated', action='store_true',
                    help='fail if no mutated entry is materialized')
    ap.add_argument('--out', required=True, help='diffharness corpus output dir')
    args = ap.parse_args(argv)

    try:
        total = 0
        total_mutated = 0
        for target, (imports, argtypes, body) in sorted(TEMPLATES.items()):
            seeds = read_corpus_dir(args.seeds, target, argtypes, required=True)
            if not seeds:
                raise ReplayError(f'{target}: seed corpus at {args.seeds} is empty')
            mutated = []
            for fuzzdir in args.fuzzdir:
                mutated += read_corpus_dir(fuzzdir, target, argtypes,
                                           required=False)
            # Seeds first, then mutations; identical inputs once.
            seen = set()
            unique = []
            mutated_unique = 0
            for is_seed, entry in ([(True, e) for e in seeds] +
                                   [(False, e) for e in mutated]):
                if entry in seen:
                    continue
                seen.add(entry)
                unique.append(entry)
                if not is_seed:
                    mutated_unique += 1
            if len(unique) < len(seeds):
                raise ReplayError(
                    f'{target}: materialized {len(unique)} < seed floor '
                    f'{len(seeds)}')
            for i, entry in enumerate(unique):
                qargs = {f'a{j}': lit for j, lit in enumerate(entry)}
                progdir = os.path.join(args.out, f'{target}_{i:04d}')
                os.makedirs(progdir, exist_ok=True)
                implines = '\n'.join(f'\t"{imp}"' for imp in imports)
                main_go = ('package main\n\nimport (\n\t"fmt"\n%s\n)\n\n'
                           'func main() {\n\t%s\n}\n'
                           % (implines, body.format(**qargs)))
                with open(os.path.join(progdir, 'main.go'), 'w') as f:
                    f.write(main_go)
            print(f'{target}: seeds={len(seeds)} mutated={mutated_unique} '
                  f'materialized={len(unique)}')
            total += len(unique)
            total_mutated += mutated_unique
        if args.require_mutated and total_mutated == 0:
            raise ReplayError(
                'no mutated inputs materialized: the fuzz cache and '
                'testdata/fuzz contributed nothing, so this replay '
                'would cover seeds only, not fuzz coverage')
    except ReplayError as e:
        print(f'replay: ERROR: {e}', file=sys.stderr)
        return 1
    print(f'materialized {total} replay programs '
          f'({total_mutated} mutated) in {args.out}')
    return 0


if __name__ == '__main__':
    sys.exit(main())

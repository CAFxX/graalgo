#!/usr/bin/env python3
"""Replay native fuzz corpora differentially (GG-0037(i)).

Reads testdata/fuzz/FuzzXxx/ corpus files (grown by `go test -fuzz`),
materializes each entry as a single-file Go program calling the target
stdlib function, and writes a diffharness corpus directory. The caller
then runs `diffharness run -config backends.json -corpus <dir>` for the
gc-vs-graalgo differential.

Usage: replay.py --fuzzdir DIR --out DIR
"""
import argparse
import ast as pyast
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


# Raw bytes inside a parsed Go string are carried as low surrogates
# U+DC80..U+DCFF (byte b <-> chr(0xDC00 + b)): a Go \xNN or
# \ooo escape denotes one raw byte, while \uXXXX / \UXXXXXXXX denotes a
# rune, and the two must never be confused on re-emission. A decoded
# rune U+0080..U+FFFF is therefore re-emitted as \uXXXX (its UTF-8
# encoding), never as \xNN (a lone byte 0x80..0xFF is not valid UTF-8
# and denotes a different Go string); only a byte surrogate is ever
# emitted as \xNN. See D-P1-2.
_BYTE_SURROGATE_LO = 0xDC80
_BYTE_SURROGATE_HI = 0xDCFF


def _byte_to_char(b):
    return chr(0xDC00 + b)


def _go_string_to_bytes(s):
    """The bytes of a parsed Go string: raw bytes verbatim, every other
    rune UTF-8-encoded (Go []byte(string) / string-to-bytes semantics).
    A surrogate that is not a byte carrier is unrepresentable: gc
    rejects \uD800..\uDFFF escapes in string literals outright (U+FFFD
    substitution is the rune-conversion rule, not the literal rule),
    so unquote_go_string rejects them and this raises rather than
    silently substituting."""
    out = bytearray()
    for ch in s:
        o = ord(ch)
        if _BYTE_SURROGATE_LO <= o <= _BYTE_SURROGATE_HI:
            out.append(o - 0xDC00)
        elif 0xD800 <= o <= 0xDFFF:
            raise ValueError(f'invalid Unicode code point U+{o:04X}')
        elif o < 0x80:
            out.append(o)
        else:
            out.extend(ch.encode('utf-8'))
    return bytes(out)


def go_quote_string(s):
    # Go double-quoted literal with escapes.
    out = ['"']
    for ch in s:
        o = ord(ch)
        if _BYTE_SURROGATE_LO <= o <= _BYTE_SURROGATE_HI:
            # A raw byte: emit the printable form for printable ASCII
            # bytes (so \x41 round-trips as "A"), else \xNN.
            b = o - 0xDC00
            if b == 34:
                out.append('\\"')
            elif b == 92:
                out.append('\\\\')
            elif b == 10:
                out.append('\\n')
            elif b == 9:
                out.append('\\t')
            elif b == 13:
                out.append('\\r')
            elif 32 <= b < 127:
                out.append(chr(b))
            else:
                out.append('\\x%02x' % b)
        elif ch == '"':
            out.append('\\"')
        elif ch == '\\':
            out.append('\\\\')
        elif ch == '\n':
            out.append('\\n')
        elif ch == '\t':
            out.append('\\t')
        elif ch == '\r':
            out.append('\\r')
        elif 32 <= o < 127:
            out.append(ch)
        elif o < 32:
            out.append('\\x%02x' % o)
        elif 0xD800 <= o <= 0xDFFF:
            # Not a byte carrier (handled above): emitting \uD800..
            # would generate Go that does not compile. Fail loudly.
            raise ValueError(f'invalid Unicode code point U+{o:04X}')
        elif o < 65536:
            out.append('\\u%04x' % o)
        else:
            out.append('\\U%08x' % o)
    out.append('"')
    return ''.join(out)


def go_quote_bytes(b):
    return '[]byte{' + ', '.join(str(x) for x in b) + '}'


class CorpusEntryError(ValueError):
    """A well-formed v1 corpus file whose entry cannot be parsed or
    represented faithfully. Distinct from a plain ValueError (not a v1
    corpus file at all — a foreign file in the corpus dir, skippable):
    dropping a v1 entry would silently replay a smaller corpus than
    the fuzzer grew, so main() fails hard on this (D-P1-2)."""


def parse_corpus_file(path):
    """Parse a Go fuzz corpus file into a list of (type, value) pairs.

    Raises plain ValueError if the file is not a v1 corpus file, and
    CorpusEntryError if it is v1 but an entry is malformed or
    unrepresentable."""
    with open(path, 'rb') as f:
        data = f.read()
    lines = data.decode('utf-8', errors='replace').splitlines()
    if not lines or lines[0] != 'go test fuzz v1':
        raise ValueError(f'{path}: not a v1 fuzz corpus file')
    vals = []
    for line in lines[1:]:
        line = line.strip()
        if not line:
            continue
        m = re.match(r'^(string|\[\]byte|int|int64)\((.*)\)$', line, re.S)
        if not m:
            raise CorpusEntryError(
                f'{path}: cannot parse corpus line: {line!r}')
        typ, lit = m.group(1), m.group(2)
        try:
            vals.append((typ, parse_go_literal(typ, lit)))
        except ValueError as e:
            raise CorpusEntryError(f'{path}: {e}') from e
    return vals


def parse_go_literal(typ, lit):
    # Corpus literals are written by encoding/gob-ish quoting; handle the
    # common shapes: "quoted", []byte("...") / []byte{...}, decimal ints.
    lit = lit.strip()
    if typ == 'string':
        return unquote_go_string(lit)
    if typ == '[]byte':
        if lit.startswith('"'):
            return _go_string_to_bytes(unquote_go_string(lit))
        inner = lit.strip('{}')
        return bytes(int(x) for x in inner.split(',') if x.strip())
    if typ in ('int', 'int64'):
        return int(lit, 0)
    raise ValueError(f'unsupported corpus type {typ}')


_SIMPLE_ESCAPES = {
    'a': '\a', 'b': '\b', 'f': '\f', 'n': '\n', 'r': '\r',
    't': '\t', 'v': '\v', '\\': '\\', '"': '"', "'": "'",
}


def _read_hex(inner, i, n, lit):
    chunk = inner[i:i + n]
    if len(chunk) != n or any(c not in '0123456789abcdefABCDEF'
                              for c in chunk):
        raise ValueError(f'bad hex escape in {lit!r}')
    return int(chunk, 16), i + n


def unquote_go_string(lit):
    # Parse a Go interpreted string literal by hand. The old
    # unicode_escape + latin1 dance decoded \uXXXX to the true code
    # point and then re-encoded it as one latin1 byte, so "\u00a0"
    # became the single byte 0xA0 (not the UTF-8 of U+00A0), and any
    # rune above U+00FF raised UnicodeEncodeError. Here \uXXXX /
    # \UXXXXXXXX yield the true rune, \xNN / \ooo yield one raw byte
    # (a byte surrogate), and raw characters stay runes.
    if len(lit) >= 2 and lit[0] == '"' and lit[-1] == '"':
        inner = lit[1:-1]
        out = []
        i = 0
        while i < len(inner):
            c = inner[i]
            if c != '\\':
                out.append(c)
                i += 1
                continue
            i += 1
            if i >= len(inner):
                raise ValueError(f'trailing backslash in {lit!r}')
            e = inner[i]
            i += 1
            if e in _SIMPLE_ESCAPES:
                out.append(_SIMPLE_ESCAPES[e])
            elif e == 'x':
                val, i = _read_hex(inner, i, 2, lit)
                # Bytes below 0x80 are identical to the rune of the
                # same value (ASCII is UTF-8-identical); only bytes
                # 0x80..0xFF need the surrogate, where byte and rune
                # denote different Go strings.
                out.append(chr(val) if val < 0x80 else _byte_to_char(val))
            elif e == 'u':
                val, i = _read_hex(inner, i, 4, lit)
                if 0xD800 <= val <= 0xDFFF:
                    # gc: escape is invalid Unicode code point. Also
                    # U+DC80..U+DCFF would collide with the raw-byte
                    # carrier above, silently turning a rune escape
                    # into a raw byte.
                    raise ValueError(
                        f'escape is invalid Unicode code point '
                        f'U+{val:04X} in {lit!r}')
                out.append(chr(val))
            elif e == 'U':
                val, i = _read_hex(inner, i, 8, lit)
                if val > 0x10FFFF or 0xD800 <= val <= 0xDFFF:
                    raise ValueError(
                        f'escape is invalid Unicode code point '
                        f'U+{val:04X} in {lit!r}')
                out.append(chr(val))
            elif e in '01234567':
                # Go octal escape: exactly three octal digits, one byte.
                digits = e + inner[i:i + 2]
                if len(digits) != 3 or any(
                        d not in '01234567' for d in digits):
                    raise ValueError(f'bad octal escape in {lit!r}')
                val = int(digits, 8)
                if val > 0xFF:
                    # gc: octal escape value N > 255. Masking here
                    # would silently wrap to a different byte.
                    raise ValueError(
                        f'octal escape value {val} > 255 in {lit!r}')
                out.append(chr(val) if val < 0x80 else _byte_to_char(val))
                i += 2
            else:
                raise ValueError(f'unknown escape \\{e} in {lit!r}')
        return ''.join(out)
    if len(lit) >= 2 and lit[0] == '`' and lit[-1] == '`':
        return lit[1:-1]
    raise ValueError(f'cannot unquote {lit!r}')


def render_arg(typ, val):
    if typ == 'string':
        return go_quote_string(val)
    if typ == '[]byte':
        return go_quote_bytes(val)
    if typ == 'int':
        return str(val)
    raise ValueError(f'unsupported arg type {typ}')


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--fuzzdir', required=True, help='dir with testdata/fuzz/FuzzXxx/')
    ap.add_argument('--out', required=True, help='diffharness corpus output dir')
    args = ap.parse_args()

    n = 0
    for target, (imports, argtypes, body) in sorted(TEMPLATES.items()):
        cdir = os.path.join(args.fuzzdir, target)
        if not os.path.isdir(cdir):
            print(f'skip {target}: no corpus dir')
            continue
        for fn in sorted(os.listdir(cdir)):
            if fn.startswith('.'):
                continue
            path = os.path.join(cdir, fn)
            if not os.path.isfile(path):
                continue
            try:
                vals = parse_corpus_file(path)
            except CorpusEntryError as e:
                # A v1 corpus entry the parser cannot represent is an
                # oracle-fidelity failure, not a skippable entry:
                # silently dropping it would replay a different
                # (smaller) corpus than the fuzzer grew (D-P1-2).
                # CorpusEntryError is a ValueError subclass, so this
                # arm must precede the ValueError skip below, which is
                # only for foreign (non-v1) files in the corpus dir.
                print(f'FAIL {path}: {e} — refusing to skip a corpus '
                      f'entry', file=sys.stderr)
                sys.exit(1)
            except ValueError as e:
                print(f'skip {path}: {e}')
                continue
            if len(vals) != len(argtypes):
                print(f'skip {path}: want {len(argtypes)} args, have {len(vals)}')
                continue
            qargs = {}
            ok = True
            for i, ((typ, val), want) in enumerate(zip(vals, argtypes)):
                if typ != want and not (want == 'int' and typ == 'int64'):
                    print(f'skip {path}: arg {i} type {typ} != {want}')
                    ok = False
                    break
                qargs[f'a{i}'] = render_arg(want, val)
            if not ok:
                continue
            progdir = os.path.join(args.out, f'{target}_{n:04d}')
            os.makedirs(progdir, exist_ok=True)
            implines = '\n'.join(f'\t"{i}"' for i in imports)
            main_go = ('package main\n\nimport (\n\t"fmt"\n%s\n)\n\nfunc main() {\n\t%s\n}\n'
                       % (implines, body.format(**qargs)))
            with open(os.path.join(progdir, 'main.go'), 'w') as f:
                f.write(main_go)
            n += 1
    print(f'materialized {n} replay programs in {args.out}')


if __name__ == '__main__':
    main()

#!/usr/bin/env python3
r"""Regression tests for replay.py Go-literal handling (D-P1-2).

A Go corpus entry written by the fuzzer with string(%q) must replay as
the identical Go string: \uXXXX / \UXXXXXXXX escapes denote runes (their
UTF-8 encoding), while \xNN / \ooo escapes denote single raw bytes.
Run: python3 -m unittest test_replay -v  (from test/differential/fuzz/)
"""
import os
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import replay


class TestUnicodeRoundTrip(unittest.TestCase):
    # (Go literal as written by %q, expected Python value)
    CASES = [
        (r'"\u00a0"', '\u00a0'),    # NBSP: TrimSpace seed
        (r'"\u0085"', '\u0085'),    # NEL
        (r'"\u2028"', '\u2028'),    # LINE SEPARATOR
        # Lowercase hex: that is the form Go's %q (and strconv.Quote)
        # writes, so it is the canonical literal to round-trip.
        (r'"\U0001f600"', '\U0001F600'),  # emoji, astral plane
    ]

    def test_parse_and_requote_reproduces_identical_literal(self):
        for lit, want in self.CASES:
            with self.subTest(lit=lit):
                self.assertEqual(replay.parse_go_literal('string', lit), want)
                self.assertEqual(
                    replay.go_quote_string(
                        replay.parse_go_literal('string', lit)), lit)

    def test_go_quote_string_emits_unicode_escapes_for_runes(self):
        self.assertEqual(replay.go_quote_string('\u00a0'), r'"\u00a0"')
        self.assertEqual(replay.go_quote_string('\u0085'), r'"\u0085"')
        self.assertEqual(replay.go_quote_string('\u2028'), r'"\u2028"')
        self.assertEqual(replay.go_quote_string('\U0001F600'),
                         r'"\U0001f600"')
        # Printable ASCII and BMP letters stay literal / \u, never \x.
        self.assertEqual(replay.go_quote_string('ß'), r'"\u00df"')

    def test_byte_escapes_stay_bytes_not_runes(self):
        # \xNN in Go is a single raw byte, NOT the rune U+00NN.
        self.assertEqual(replay.go_quote_string(
            replay.parse_go_literal('string', r'"\xff\xfe"')), r'"\xff\xfe"')
        self.assertEqual(replay.go_quote_string(
            replay.parse_go_literal('string', r'"\x85"')), r'"\x85"')
        # Byte 0x85 and rune U+0085 are different Go strings.
        byte85 = replay.parse_go_literal('string', r'"\x85"')
        rune85 = replay.parse_go_literal('string', r'"\u0085"')
        self.assertNotEqual(byte85, rune85)
        self.assertEqual(replay.go_quote_string(byte85), r'"\x85"')
        self.assertEqual(replay.go_quote_string(rune85), r'"\u0085"')

    def test_octal_and_simple_escapes(self):
        self.assertEqual(replay.parse_go_literal('string', r'"\101"'), 'A')
        self.assertEqual(replay.go_quote_string(
            replay.parse_go_literal('string', r'"\101"')), '"A"')
        self.assertEqual(
            replay.parse_go_literal('string', r'"a\nb\tc\\d\"e"'),
            'a\nb\tc\\d"e')

    def test_raw_utf8_round_trips_as_runes(self):
        self.assertEqual(replay.go_quote_string(
            replay.parse_go_literal('string', '"ß"')), r'"\u00df"')
        self.assertEqual(replay.go_quote_string(
            replay.parse_go_literal('string', '"\u00a0"')), r'"\u00a0"')

    def test_octal_boundary_377_is_a_byte_400_is_rejected(self):
        # gc: \377 is byte 0xFF; \400 is "octal escape value 256 > 255".
        # Masking with & 0xFF would silently wrap \400 to byte 0x00.
        self.assertEqual(replay.go_quote_string(
            replay.parse_go_literal('string', r'"\377"')), r'"\xff"')
        for lit in (r'"\400"', r'"\777"', r'"\401"'):
            with self.subTest(lit=lit):
                with self.assertRaises(ValueError):
                    replay.parse_go_literal('string', lit)
                with self.assertRaises(ValueError):
                    replay.parse_go_literal('[]byte', lit)

    def test_surrogate_escapes_rejected_like_gc(self):
        # gc: "escape is invalid Unicode code point U+D800" etc. In
        # particular \udc80 must not collide with the raw-byte carrier
        # for \x80, and \ud800 must not requote into uncompilable Go.
        for lit in (r'"\ud800"', r'"\udbff"', r'"\udc00"', r'"\udc80"',
                    r'"\udcff"', r'"\udfff"', r'"\U0000d800"',
                    r'"\U0000dfff"'):
            with self.subTest(lit=lit):
                with self.assertRaises(ValueError):
                    replay.parse_go_literal('string', lit)
                with self.assertRaises(ValueError):
                    replay.parse_go_literal('[]byte', lit)
        # The neighbours of the surrogate range are valid runes.
        self.assertEqual(replay.parse_go_literal('string', r'"\ud7ff"'),
                         '\ud7ff')
        self.assertEqual(replay.parse_go_literal('string', r'"\ue000"'),
                         '\ue000')
        # A non-carrier surrogate value cannot be re-emitted either.
        with self.assertRaises(ValueError):
            replay.go_quote_string('\ud800')
        with self.assertRaises(ValueError):
            replay._go_string_to_bytes('\ud800')

    def test_malformed_escapes_rejected(self):
        for lit in (r'"\xzz"', r'"\x8"', r'"\u12"', r'"\uzzzz"',
                    r'"\U00110000"', r'"\Uffffffff"', r'"\q"', r'"\8"',
                    r'"\40"', r'"\4"', '"abc\\"', 'not-a-literal'):
            with self.subTest(lit=lit):
                with self.assertRaises(ValueError):
                    replay.parse_go_literal('string', lit)

    def test_bytes_literal_uses_utf8_encoding_of_runes(self):
        self.assertEqual(replay.parse_go_literal('[]byte', r'"\u2028"'),
                         '\u2028'.encode('utf-8'))
        self.assertEqual(replay.parse_go_literal('[]byte', r'"\xff"'),
                         b'\xff')
        self.assertEqual(replay.parse_go_literal('[]byte', r'"\u00a0"'),
                         '\u00a0'.encode('utf-8'))


class TestCorpusMaterialization(unittest.TestCase):
    def _run_replay(self, fuzzdir, outdir):
        argv = ['replay.py', '--fuzzdir', fuzzdir, '--out', outdir]
        with mock.patch.object(sys, 'argv', argv):
            replay.main()

    def test_u2028_entry_materializes_instead_of_skipped(self):
        with tempfile.TemporaryDirectory() as tmp:
            fuzzdir = os.path.join(tmp, 'fuzz')
            target = os.path.join(fuzzdir, 'FuzzStringsTrimSpace')
            os.makedirs(target)
            # One corpus entry per file: each file is one replay program.
            with open(os.path.join(target, 'seed-u2028'), 'w') as f:
                f.write('go test fuzz v1\nstring("\\u2028")\n')
            with open(os.path.join(target, 'seed-nbsp'), 'w') as f:
                f.write('go test fuzz v1\nstring("\\u00a0")\n')
            outdir = os.path.join(tmp, 'out')
            self._run_replay(fuzzdir, outdir)
            progs = sorted(os.listdir(outdir))
            self.assertEqual(len(progs), 2, progs)
            bodies = []
            for prog in progs:
                with open(os.path.join(outdir, prog, 'main.go')) as f:
                    bodies.append(f.read())
            self.assertTrue(any(r'"\u2028"' in b for b in bodies),
                            bodies)
            self.assertTrue(any(r'"\u00a0"' in b for b in bodies),
                            bodies)
            # No entry was silently re-emitted as a lone raw byte.
            self.assertFalse(any(r'"\xa0"' in b or r'"\x85"' in b
                                 for b in bodies), bodies)

    def test_malformed_v1_entry_is_a_hard_failure_not_a_skip(self):
        # Real path, no mock: a v1 file whose entry gc itself would
        # reject must fail hard, never be dropped from the replay.
        for entry in (r'string("\ud800")', r'string("\400")',
                      r'string("\xzz")', 'bogus(1)'):
            with self.subTest(entry=entry):
                with tempfile.TemporaryDirectory() as tmp:
                    fuzzdir = os.path.join(tmp, 'fuzz')
                    outdir = os.path.join(tmp, 'out')
                    target = os.path.join(fuzzdir, 'FuzzStringsTrimSpace')
                    os.makedirs(target)
                    with open(os.path.join(target, 'seed'), 'w') as f:
                        f.write('go test fuzz v1\n' + entry + '\n')
                    with mock.patch.object(
                            sys, 'argv',
                            ['replay.py', '--fuzzdir', fuzzdir,
                             '--out', outdir]):
                        with self.assertRaises(SystemExit) as cm:
                            replay.main()
                    self.assertNotEqual(cm.exception.code, 0)

    def test_foreign_non_v1_file_is_skipped_not_fatal(self):
        with tempfile.TemporaryDirectory() as tmp:
            fuzzdir = os.path.join(tmp, 'fuzz')
            outdir = os.path.join(tmp, 'out')
            target = os.path.join(fuzzdir, 'FuzzStringsTrimSpace')
            os.makedirs(target)
            with open(os.path.join(target, 'README'), 'w') as f:
                f.write('not a corpus file\n')
            with open(os.path.join(target, 'seed'), 'w') as f:
                f.write('go test fuzz v1\nstring("\\u2028")\n')
            self._run_replay(fuzzdir, outdir)
            self.assertEqual(len(os.listdir(outdir)), 1)


if __name__ == '__main__':
    unittest.main()

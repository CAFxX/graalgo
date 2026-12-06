#!/usr/bin/env python3
"""norm.py hides timing and scheduling, and nothing else: each planted
behaviour difference must survive it. Run by test/gotest/run.sh."""
import unittest

from norm import normalize

GC = """=== RUN   TestA
    a_test.go:9: got 1
--- FAIL: TestA (0.00s)
panic: test timed out after 2s
\trunning tests:
\t\tTestB (2s)

goroutine 17 [running]:
testing.(*M).startAlarm.func1()
\t/go/src/testing/testing.go:1 +0x1

goroutine 8 [sleep]:
time.Sleep(0x1)

goroutine 1 [chan receive]:
main.main()
FAIL\tgt/hang\t2.004s
"""

GG = """=== RUN   TestA
    a_test.go:9: got 1
--- FAIL: TestA (0.06s)
panic: test timed out after 2s
\trunning tests:
\t\tTestB (2s)

goroutine 5 [running]:
testing.(*M).startAlarm.func1()

goroutine 1 [chan receive]:
\tgoroutine not running; stack unavailable

goroutine 3 [sleep]:
\tgoroutine not running; stack unavailable
FAIL\tgt/hang\t3.973s
"""


class Test(unittest.TestCase):
    def test_timing_and_frames_are_hidden(self):
        self.assertEqual(normalize(GC), normalize(GG))

    def test_planted_differences_survive(self):
        for old, new in [
                ('got 1', 'got 2'),
                ('a_test.go:9', 'a_test.go:10'),
                ('--- FAIL: TestA', '--- PASS: TestA'),
                ('[sleep]', '[select]'),
                ('goroutine 3 [sleep]:\n\tgoroutine not running; stack unavailable\n', ''),
                ('TestB (2s)', 'TestC (2s)'),
                ('timed out after 2s', 'timed out after 3s'),
                ('FAIL\tgt/hang', 'ok  \tgt/hang'),
        ]:
            with self.subTest(new=new):
                self.assertIn(old, GG)
                self.assertNotEqual(normalize(GC), normalize(GG.replace(old, new)))

    def test_minutes_of_a_running_test_are_a_duration(self):
        a = 'panic: test timed out after 1m0s\nrunning tests:\n\t\tTestB (1m0s)\n'
        b = a.replace('(1m0s)', '(59s)')
        self.assertEqual(normalize(a), normalize(b))
        self.assertNotEqual(normalize(a), normalize(b.replace('TestB', 'TestC')))

    def test_cached_is_not_a_duration(self):
        self.assertNotEqual(normalize('ok  \tp\t0.1s\n'), normalize('ok  \tp\t(cached)\n'))

    def test_benchmarks(self):
        a = 'cpu: A\nBenchmarkX-16  \t 100\t 12.5 ns/op\t 0 B/op\t 0 allocs/op\n'
        b = 'cpu: B\nBenchmarkX-16  \t     100\t   900 ns/op\t    24 B/op\t 0 allocs/op\n'
        self.assertEqual(normalize(a), normalize(b))
        self.assertNotEqual(normalize(a), normalize(b.replace('BenchmarkX', 'BenchmarkY')))

    def test_parallel_order(self):
        a = '=== CONT  T/g/0\n=== CONT  T/g/1\n    --- PASS: T/g/1 (0.00s)\n'
        b = '=== CONT  T/g/1\n=== CONT  T/g/0\n    --- PASS: T/g/1 (0.00s)\n'
        self.assertEqual(normalize(a), normalize(b))
        self.assertNotEqual(normalize(a), normalize(b.replace('=== CONT  T/g/0\n', '')))

    def test_json(self):
        ev = '{"Time":"%s","Action":"output","Package":"%s","Output":"%s\\n"}\n'
        a = ev % (1, 'p', 'x (0.00s)') + ev % (2, 'q', 'y')
        b = ev % (3, 'q', 'y') + ev % (4, 'p', 'x (1.00s)')
        self.assertEqual(normalize(a), normalize(b))
        self.assertNotEqual(normalize(a), normalize(b.replace('"y', '"z')))


if __name__ == '__main__':
    unittest.main()

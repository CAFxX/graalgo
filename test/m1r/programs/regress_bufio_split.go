// bufio.Scanner.Split with every split function: the default (ScanLines),
// ScanLines/ScanWords/ScanRunes/ScanBytes set explicitly, a named and a
// literal custom SplitFunc, a SplitFunc returning an error (Err reports it
// after the tokens before it) and one returning bufio.ErrFinalToken.
// Regression of P1-1 (REVIEW-2026-11-01-21): Split panicked on the first
// Scan for every split function. Each case prints its tokens and Err, and
// exits 1 on a mismatch with the expected tokens. Converted from
// test/regression/bufio-split (m3-plan decision 3).
package main

import (
	"bufio"
	"errors"
	"fmt"
	"os"
	"slices"
	"strings"
)

func run(name string, s *bufio.Scanner, want []string, wantErr error) {
	var got []string
	for s.Scan() {
		got = append(got, s.Text())
	}
	err := s.Err()
	fmt.Printf("%s: tokens=%q err=%v\n", name, got, err)
	if !slices.Equal(got, want) || err != wantErr {
		fmt.Printf("FAIL %s: tokens=%q err=%v, want %q err=%v\n", name, got, err, want, wantErr)
		os.Exit(1)
	}
}

func commaSplit(data []byte, atEOF bool) (int, []byte, error) {
	if atEOF && len(data) == 0 {
		return 0, nil, nil
	}
	for i, b := range data {
		if b == ',' {
			return i + 1, data[:i], nil
		}
	}
	if atEOF {
		return len(data), data, nil
	}
	return 0, nil, nil
}

func scanner(in string, f bufio.SplitFunc) *bufio.Scanner {
	s := bufio.NewScanner(strings.NewReader(in))
	if f != nil {
		s.Split(f)
	}
	return s
}

func main() {
	run("default", scanner("x\ny", nil), []string{"x", "y"}, nil)
	run("ScanLines", scanner("one\r\n\r\nthree", bufio.ScanLines), []string{"one", "", "three"}, nil)
	run("ScanWords", scanner("  a\tb\nc  d ", bufio.ScanWords), []string{"a", "b", "c", "d"}, nil)
	run("ScanRunes", scanner("a\xc3\xa9\xffz", bufio.ScanRunes), []string{"a", "é", "�", "z"}, nil)
	run("ScanBytes", scanner("ab", bufio.ScanBytes), []string{"a", "b"}, nil)
	run("named custom", scanner("a,b,,c", commaSplit), []string{"a", "b", "", "c"}, nil)
	run("literal custom", scanner("x;y;z", func(data []byte, atEOF bool) (int, []byte, error) {
		if atEOF && len(data) == 0 {
			return 0, nil, nil
		}
		for i, b := range data {
			if b == ';' {
				return i + 1, data[:i], nil
			}
		}
		if atEOF {
			return len(data), data, nil
		}
		return 0, nil, nil
	}), []string{"x", "y", "z"}, nil)

	errBoom := errors.New("boom")
	run("custom error", scanner("ok bad", func(data []byte, atEOF bool) (int, []byte, error) {
		if len(data) >= 2 && string(data[:2]) == "ok" {
			return 2, data[:2], nil
		}
		if len(data) > 0 {
			return 0, nil, errBoom
		}
		return 0, nil, nil
	}), []string{"ok"}, errBoom)

	run("final token", scanner("last", func(data []byte, atEOF bool) (int, []byte, error) {
		if len(data) > 0 {
			return len(data), data, bufio.ErrFinalToken
		}
		return 0, nil, nil
	}), []string{"last"}, nil)
}

// Native differential fuzz targets (GG-0037(i)): testing.F fuzzing of
// pure stdlib functions with identical corpora under gc and graalgo.
//
// `go test -fuzz` keeps mutated inputs in the fuzz cache (not in
// testdata/fuzz, which only receives failing inputs), and the f.Add
// seeds below are written nowhere. run_fuzz_native.sh therefore
// points -test.fuzzcachedir at a known directory and runs seeddump
// to materialize the seeds (seeds.go, the single source of truth)
// in corpus-file format; replay.py then materializes seeds +
// mutations as single-file programs for the gc-vs-graalgo
// differential through the shared diffharness oracle, failing loud
// if the corpus drops below the seed floor or holds no mutation.
//
// The fuzzer's mutation engine supplies input diversity; the
// differential replay is the oracle. New targets: add a FuzzXxx
// here, a seed table in seeds.go, a seeddump entry, and a replay
// template in replay.py's TEMPLATES table.
package fuzz

import (
	"bytes"
	"strconv"
	"strings"
	"testing"
)

func FuzzStringsToUpper(f *testing.F) {
	for _, s := range SeedsStringsToUpper {
		f.Add(s)
	}
	f.Fuzz(func(t *testing.T, s string) { _ = strings.ToUpper(s) })
}

func FuzzStringsToLower(f *testing.F) {
	for _, s := range SeedsStringsToLower {
		f.Add(s)
	}
	f.Fuzz(func(t *testing.T, s string) { _ = strings.ToLower(s) })
}

func FuzzStringsTrimSpace(f *testing.F) {
	for _, s := range SeedsStringsTrimSpace {
		f.Add(s)
	}
	f.Fuzz(func(t *testing.T, s string) { _ = strings.TrimSpace(s) })
}

func FuzzStringsCount(f *testing.F) {
	for _, p := range SeedsStringsCount {
		f.Add(p[0], p[1])
	}
	f.Fuzz(func(t *testing.T, s, sub string) { _ = strings.Count(s, sub) })
}

func FuzzStringsReplaceAll(f *testing.F) {
	for _, p := range SeedsStringsReplaceAll {
		f.Add(p[0], p[1], p[2])
	}
	f.Fuzz(func(t *testing.T, s, old, new string) { _ = strings.ReplaceAll(s, old, new) })
}

func FuzzStrconvAtoi(f *testing.F) {
	for _, s := range SeedsStrconvAtoi {
		f.Add(s)
	}
	f.Fuzz(func(t *testing.T, s string) { _, _ = strconv.Atoi(s) })
}

func FuzzStrconvItoa(f *testing.F) {
	for _, n := range SeedsStrconvItoa {
		f.Add(n)
	}
	f.Fuzz(func(t *testing.T, n int) { _ = strconv.Itoa(n) })
}

func FuzzBytesToUpper(f *testing.F) {
	for _, b := range SeedsBytesToUpper {
		f.Add(b)
	}
	f.Fuzz(func(t *testing.T, b []byte) { _ = bytes.ToUpper(b) })
}

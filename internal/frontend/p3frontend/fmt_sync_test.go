package p3frontend

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// TestSyncPoolMapMergeDir pins the sync retirement
// (REVIEW-2026-11-05-11) as amended by R-P0-1: a program using
// sync.Pool and sync.Map must type-check through MergeDir against the
// REAL sync package from GOROOT (sync is asm-clean; sync/atomic is
// intrinsify, so the checkRef asm gate passes it).
//
// Formerly TestFmtFprintlnSyncPool, which also exercised
// fmt.Fprintln/Fscanf through MergeDir. fmt now fails fast in the
// checkRef asm gate (fmt -> internal/fmtsort -> reflect, whose
// asm_amd64.s is "unsupported" until the reflect wave), so the fmt
// half moved to TestFmtOsAsmGateFailFast below; it returns here when
// reflect/syscall are recategorized by their waves.
func TestSyncPoolMapMergeDir(t *testing.T) {
	dir := t.TempDir()
	src := `package main

import "sync"

func main() {
	p := &sync.Pool{New: func() any { return 0 }}
	_ = p.Get()
	var m sync.Map
	m.Store("k", 1)
	v, _ := m.Load("k")
	println(v.(int))
}
`
	path := filepath.Join(dir, "main.go")
	if err := os.WriteFile(path, []byte(src), 0644); err != nil {
		t.Fatal(err)
	}
	merged, err := MergeDir(dir)
	if err != nil {
		t.Fatalf("MergeDir: %v", err)
	}
	for _, want := range []string{`"sync"`, "sync.Pool", "sync.Map"} {
		if !strings.Contains(merged, want) {
			t.Errorf("merged source lacks %q", want)
		}
	}
}

// TestFmtOsAsmGateFailFast is the fmt half of the former
// TestFmtFprintlnSyncPool under R-P0-1: the exact program that used
// to merge (fmt.Fprintln/Fscanf + os.Stdout/Stdin + sync) now fails
// fast in checkRef's asm gate, naming reflect's unsupported assembly
// (reached via internal/fmtsort before os->syscall). This pins that
// the scope cut is the deliberate, waves-bounded one from the R-P0-1
// design, not an accidental breakage of the fmt retirement.
func TestFmtOsAsmGateFailFast(t *testing.T) {
	dir := t.TempDir()
	src := `package main

import (
	"fmt"
	"os"
	"sync"
)

func main() {
	var n int
	fmt.Fprintln(os.Stdout, "hello")
	fmt.Fscanf(os.Stdin, "%d", &n)
	p := &sync.Pool{New: func() any { return 0 }}
	_ = p.Get()
	var m sync.Map
	m.Store("k", 1)
	_, _ = m.Load("k")
	fmt.Println(n)
}
`
	path := filepath.Join(dir, "main.go")
	if err := os.WriteFile(path, []byte(src), 0644); err != nil {
		t.Fatal(err)
	}
	_, err := MergeDir(dir)
	if err == nil {
		t.Fatal("MergeDir with fmt+os+sync succeeded silently; want asm fail-fast via reflect")
	}
	assertAsmError(t, err, filepath.Join(gorootSrc(t), "reflect", "asm_amd64.s"),
		"reflect", "unsupported", "reimplemented on Truffle")
}

package typeparam

import (
	"os"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
)

// TestLoadExclusionsEdgeCases pins LoadExclusions' edge-case semantics on
// testdata/exclusions-edge.yaml (P2-8; tools/stdlib-excl's reader keeps
// the same semantics).
func TestLoadExclusionsEdgeCases(t *testing.T) {
	_, thisFile, _, _ := runtime.Caller(0)
	fixture := filepath.Join(filepath.Dir(thisFile), "..", "..", "testdata", "exclusions-edge.yaml")
	version, excl, err := LoadExclusions(fixture)
	if err != nil {
		t.Fatalf("LoadExclusions: %v", err)
	}
	if version != "99" {
		t.Errorf("version = %q, want %q", version, "99")
	}
	// Note: neither parser unquotes detail values; both keep the raw text.
	want := map[string]Exclusion{
		"a.go": {File: "a.go", Reason: "deferred-parity", Detail: `"canonical order"`},
		"b.go": {File: "b.go", Reason: "backend-specific", Detail: `"out of order"`},
		"c.go": {File: "c.go", Reason: "deferred-parity", Detail: ""},
		"d.go": {File: "d.go", Reason: "unspecified-behavior", Detail: `""`},
	}
	if len(excl) != len(want) {
		t.Fatalf("parsed %d entries, want %d: %v", len(excl), len(want), excl)
	}
	for f, w := range want {
		got, ok := excl[f]
		if !ok {
			t.Errorf("missing entry %s", f)
			continue
		}
		if got != w {
			t.Errorf("%s = %+v, want %+v", f, got, w)
		}
	}
}

// The `timing: true` marker reaches the scanned file (the verdict code reads
// it from the comparison, which copies it from here).
func TestScanCarriesTimingMarker(t *testing.T) {
	dir := t.TempDir()
	src := "// run\n\npackage main\n\nfunc main() {}\n"
	for _, n := range []string{"slow.go", "plain.go"} {
		if err := os.WriteFile(filepath.Join(dir, n), []byte(src), 0o644); err != nil {
			t.Fatal(err)
		}
	}
	y := filepath.Join(dir, "x.yaml")
	if err := os.WriteFile(y, []byte("version: 1\nexclusions:\n- file: slow.go\n  reason: deferred-parity\n  detail: BUG-0001\n  timing: true\n- file: plain.go\n  reason: deferred-parity\n  detail: BUG-0001\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	_, excl, err := LoadExclusions(y)
	if err != nil {
		t.Fatal(err)
	}
	files, err := Scan(dir, excl)
	if err != nil {
		t.Fatal(err)
	}
	got := map[string]bool{}
	for _, f := range files {
		got[f.Name] = f.Timing
	}
	if !got["slow.go"] || got["plain.go"] {
		t.Fatalf("timing marker not carried per file: %v", got)
	}
}

// Planted register/tree mismatches: an entry for a file the tree does not
// have, and a scanner-excluded file the register does not list.
func TestRegisterCoverage(t *testing.T) {
	files := []TFile{
		{Name: "ok.go", Class: ClassRun},
		{Name: "listed.go", Class: ClassRun, Expected: "deferred-parity"},
		{Name: "cgo.go", Class: "exclude:deferred-parity", Detail: "cgo"},
		{Name: "cgo2.go", Class: "exclude:deferred-parity", Expected: "deferred-parity"},
	}
	excl := map[string]Exclusion{"listed.go": {}, "cgo2.go": {}, "gone.go": {}}
	got := RegisterCoverage(files, excl, "r.yaml")
	if len(got) != 2 || !strings.HasPrefix(got[0], "cgo.go: the scanner excludes it") || !strings.HasPrefix(got[1], "gone.go: listed in r.yaml but not in the scanned tree") {
		t.Fatalf("problems: %q", got)
	}
	delete(excl, "gone.go")
	files[2].Expected = "deferred-parity"
	if got := RegisterCoverage(files, excl, "r.yaml"); len(got) != 0 {
		t.Fatalf("clean register: %q", got)
	}
}

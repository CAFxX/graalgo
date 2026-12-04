package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// A program that passes only on an infrastructure retry is a flake: it counts against
// -retry-budget (0 by default) and fails the check.
func TestInfraRetryThatPassesFailsTheRetryBudget(t *testing.T) {
	dir := t.TempDir()
	pd := filepath.Join(dir, "corpus", "p")
	if err := os.MkdirAll(pd, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(pd, "main.go"), []byte("package main\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	// the backend under test fails with an infrastructure signature on its first run only
	ran := filepath.Join(dir, "ran")
	flaky := "if [ ! -e " + ran + " ]; then touch " + ran + "; echo ClassNotFoundException >&2; exit 1; fi; cat {SRC}"
	cfg := map[string]any{
		"timeoutSec": 30,
		"backends": []map[string]any{
			{"name": "ref", "build": []string{"true"}, "run": []string{"cat", "{SRC}"}},
			{"name": "flaky", "build": []string{"true"}, "run": []string{"sh", "-c", flaky}},
		},
	}
	b, _ := json.Marshal(cfg)
	cfgPath, corpus, snap := filepath.Join(dir, "cfg.json"), filepath.Join(dir, "corpus"), filepath.Join(dir, "snap.json")
	if err := os.WriteFile(cfgPath, b, 0o644); err != nil {
		t.Fatal(err)
	}
	if err := cmdSnapshotRecord([]string{"-config", cfgPath, "-corpus", corpus,
		"-backend", "ref", "-out", snap, "-toolchain", "t", "-runs", "1"}); err != nil {
		t.Fatal(err)
	}
	check := []string{"-config", cfgPath, "-corpus", corpus, "-backend", "flaky", "-snapshot", snap}
	if err := cmdSnapshotCheck(check); err == nil || !strings.Contains(err.Error(), "retry") {
		t.Fatalf("want a retry-budget failure, got %v", err)
	}
	// within the budget the same flake passes: the failure above is the budget's
	if err := os.Remove(ran); err != nil {
		t.Fatal(err)
	}
	if err := cmdSnapshotCheck(append(check, "-retry-budget", "1")); err != nil {
		t.Fatalf("within the budget: %v", err)
	}
}

// validate compares the reference and the alternate only: a third
// configured backend (the graalgo backend) must never run.
func TestValidateRunsOnlyTwoBackends(t *testing.T) {
	dir := t.TempDir()
	pd := filepath.Join(dir, "corpus", "p")
	if err := os.MkdirAll(pd, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(pd, "main.go"), []byte("package main\n"), 0o644); err != nil {
		t.Fatal(err)
	}
	marker := filepath.Join(dir, "third-ran")
	cfg := map[string]any{
		"timeoutSec": 30,
		"backends": []map[string]any{
			{"name": "a", "build": []string{"true"}, "run": []string{"cat", "{SRC}"}},
			{"name": "b", "build": []string{"true"}, "run": []string{"cat", "{SRC}"}},
			{"name": "c", "build": []string{"touch", marker}, "run": []string{"touch", marker}},
		},
	}
	b, _ := json.Marshal(cfg)
	if err := os.WriteFile(filepath.Join(dir, "cfg.json"), b, 0o644); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(filepath.Join(dir, "mut.txt"), nil, 0o644); err != nil {
		t.Fatal(err)
	}
	// no mutations: validate fails (nothing proven), but runs the corpus
	_ = cmdValidate([]string{"-config", filepath.Join(dir, "cfg.json"), "-corpus", filepath.Join(dir, "corpus"),
		"-mutations", filepath.Join(dir, "mut.txt"), "-workdir", filepath.Join(dir, "w"),
		"-out", filepath.Join(dir, "v.json"), "-jobs", "2"})
	if _, err := os.Stat(marker); err == nil {
		t.Fatal("validate ran the third backend")
	}
	if _, err := os.Stat(filepath.Join(dir, "v.json")); err != nil {
		t.Fatalf("validate did not run the corpus: %v", err)
	}
}

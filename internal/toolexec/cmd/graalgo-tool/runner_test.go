package main

import (
	"os"
	"path/filepath"
	"testing"
)

// The runner link records: $GRAALGO_RUNNER wins, an installed layout's
// sibling is the default, and a layout without one records none.
func TestFindRunner(t *testing.T) {
	t.Parallel()
	installed, bare, dirOnly := t.TempDir(), t.TempDir(), t.TempDir()
	sibling := filepath.Join(installed, runnerName)
	if err := os.WriteFile(sibling, nil, 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(filepath.Join(dirOnly, runnerName), 0o755); err != nil {
		t.Fatal(err)
	}
	for _, c := range []struct{ env, dir, want string }{
		{"/env/runner", installed, "/env/runner"},
		{"/env/runner", bare, "/env/runner"},
		{"", installed, sibling},
		{"", bare, ""},
		{"", dirOnly, ""},
	} {
		if got := findRunner(c.env, c.dir); got != c.want {
			t.Errorf("findRunner(%q, %q) = %q, want %q", c.env, c.dir, got, c.want)
		}
	}
}

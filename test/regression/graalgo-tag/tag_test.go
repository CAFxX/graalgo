// Package tag is the `graalgo` build tag's regression (ADR-0026 D8): the
// launcher sets it, so a program's files that call out build only under
// graalgo and a !graalgo twin builds under gc. test/regression/run.sh runs
// this package through the installed launcher and through stock gc, naming
// the toolchain it expects in GRAALGO_REGRESSION_TOOLCHAIN; with -tags
// graalgo, stock gc must refuse to build it (graalgo/polyglot is not in its
// std).
package tag

import (
	"os"
	"testing"
)

func TestTagMatchesToolchain(t *testing.T) {
	want := os.Getenv("GRAALGO_REGRESSION_TOOLCHAIN")
	if want == "" {
		t.Fatal("GRAALGO_REGRESSION_TOOLCHAIN is unset: run through test/regression/run.sh")
	}
	if toolchain != want {
		t.Fatalf("built the %s variant under %s", toolchain, want)
	}
	if err := callOut(); err != nil {
		t.Fatal(err)
	}
}

// Package plant is test/regression/run.sh's planted failure: with
// GRAALGO_REGRESSION_PLANT set its test fails, and the gate requires the
// installed launcher to report that.
package plant

import (
	"os"
	"testing"
)

func TestPlanted(t *testing.T) {
	if os.Getenv("GRAALGO_REGRESSION_PLANT") != "" {
		t.Fatal("planted failure")
	}
}

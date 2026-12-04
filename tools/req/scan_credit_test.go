package main

import (
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"
)

// annotation is the verification marker, split so that this file's own text
// never reads as one.
const annotation = "verif" + "ies: "

// Rule (c) is satisfiable only by tracked source or test code: for every
// other place an annotation can be written, lint stays red (the planted
// violation), and for every kind of source it turns green. Before the rule
// read only those, a requirement's own history satisfied it, so an active
// requirement whose tests were deleted stayed green (GG-0013, GG-0023).
func TestRuleCCreditsOnlyTrackedSources(t *testing.T) {
	record := "id: GG-0001\ntitle: t\nstatement: s\nstatus: active\n"
	for _, tc := range []struct {
		path    string
		tracked bool
		credit  bool
	}{
		{"a/x.go", true, true},
		{"a/x_test.go", true, true},
		{"a/X.java", true, true},
		{"a/x.py", true, true},
		{"a/x.sh", true, true},
		{"a/x.mk", true, true},
		{"a/Makefile", true, true},
		{"a/x_test.go", false, false}, // untracked
		{".remember/x.go", false, false},
		{"README.md", true, false},
		{"a/notes.txt", true, false},
		{"a/x.yaml", true, false},
		{"docs/archive/X.java", true, false},
		{"tools/req/x_test.go", true, false},
		{"requirements/x.go", true, false},
		{"ESCAPES.md", true, false},
	} {
		name := tc.path
		if !tc.tracked {
			name += " (untracked)"
		}
		t.Run(name, func(t *testing.T) {
			root := testRoot(t, map[string]string{
				"requirements/GG-0001.yaml": record + "history:\n    - 'tests added with " + annotation + "GG-0001'\n",
			})
			git := func(args ...string) {
				t.Helper()
				if out, err := exec.Command("git", append([]string{"-C", root}, args...)...).CombinedOutput(); err != nil {
					t.Fatalf("git %v: %v\n%s", args, err, out)
				}
			}
			git("init", "-q")
			git("add", "-A")
			p := filepath.Join(root, filepath.FromSlash(tc.path))
			if err := os.MkdirAll(filepath.Dir(p), 0o755); err != nil {
				t.Fatal(err)
			}
			if err := os.WriteFile(p, []byte("// "+annotation+"GG-0001\n"), 0o644); err != nil {
				t.Fatal(err)
			}
			if tc.tracked {
				git("add", "-f", tc.path)
			}
			c := &workCtx{root: root, reqDir: filepath.Join(root, "requirements"), scanDir: root}
			refs, _, err := scanAll(c)
			if err != nil {
				t.Fatal(err)
			}
			var verifying []string
			for _, r := range refs {
				if r.Kind == KindVerifies {
					verifying = append(verifying, r.File)
				}
				if !tc.tracked && r.File == filepath.FromSlash(tc.path) {
					t.Fatalf("untracked file was scanned: %+v", r)
				}
			}
			if got := strings.Join(verifying, ","); (got != "") != tc.credit || (tc.credit && got != filepath.FromSlash(tc.path)) {
				t.Fatalf("verifying files = %q, want credit %v for %s", got, tc.credit, tc.path)
			}
		})
	}
}

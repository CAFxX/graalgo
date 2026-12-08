package main

import (
	"io"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// captureStderr runs fn with os.Stderr redirected to a pipe and returns
// fn's exit code and everything written to stderr.
func captureStderr(t *testing.T, fn func() int) (int, string) {
	t.Helper()
	r, w, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	old := os.Stderr
	os.Stderr = w
	code := fn()
	os.Stderr = old
	w.Close()
	out, err := io.ReadAll(r)
	r.Close()
	if err != nil {
		t.Fatal(err)
	}
	return code, string(out)
}

// writeMarkerProgram writes a main.go that creates ./marker if executed,
// and chdirs into its directory for the duration of the test.
func writeMarkerProgram(t *testing.T) string {
	t.Helper()
	dir := t.TempDir()
	src := "package main\n\nimport \"os\"\n\nfunc main() { os.WriteFile(\"marker\", nil, 0o644) }\n"
	if err := os.WriteFile(filepath.Join(dir, "main.go"), []byte(src), 0o644); err != nil {
		t.Fatal(err)
	}
	old, err := os.Getwd()
	if err != nil {
		t.Fatal(err)
	}
	if err := os.Chdir(dir); err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { os.Chdir(old) })
	return dir
}

// -n (dry run), -x (print commands) and -work (print work dir) are not
// implemented. They must be rejected loudly, like -ldflags, instead of
// being accepted and ignored: `run -n` must not execute the program and
// `build -n` must not write an artifact.
func TestRunRejectsUnimplementedDiagFlags(t *testing.T) {
	for _, flag := range []string{"-n", "-x", "-work"} {
		t.Run(flag, func(t *testing.T) {
			dir := writeMarkerProgram(t)
			code, stderr := captureStderr(t, func() int {
				return cmdRun("", []string{flag, "main.go"})
			})
			if code == 0 {
				t.Fatalf("cmdRun %s: exit 0, want nonzero; stderr=%q", flag, stderr)
			}
			if want := flag + ": not yet supported"; !strings.Contains(stderr, want) {
				t.Fatalf("cmdRun %s: stderr=%q, want it to contain %q", flag, stderr, want)
			}
			if _, err := os.Stat(filepath.Join(dir, "marker")); !os.IsNotExist(err) {
				t.Fatalf("cmdRun %s: program executed (marker exists, stat err=%v)", flag, err)
			}
		})
	}
}

func TestBuildRejectsUnimplementedDiagFlags(t *testing.T) {
	for _, flag := range []string{"-n", "-x", "-work"} {
		t.Run(flag, func(t *testing.T) {
			dir := writeMarkerProgram(t)
			code, stderr := captureStderr(t, func() int {
				return cmdBuild("", []string{flag, "-o", "artifact", "main.go"})
			})
			if code == 0 {
				t.Fatalf("cmdBuild %s: exit 0, want nonzero; stderr=%q", flag, stderr)
			}
			if want := flag + ": not yet supported"; !strings.Contains(stderr, want) {
				t.Fatalf("cmdBuild %s: stderr=%q, want it to contain %q", flag, stderr, want)
			}
			if _, err := os.Stat(filepath.Join(dir, "artifact")); !os.IsNotExist(err) {
				t.Fatalf("cmdBuild %s: artifact written (stat err=%v)", flag, err)
			}
		})
	}
}

// -a is accepted (no build cache to bypass; see parseBuildFlags), and
// explicitly disabling an unimplemented boolean flag is accepted, as in
// the go command: -n=false means "do run", which graalgo does.
func TestParseBuildFlagsAcceptedBooleans(t *testing.T) {
	bf, err := parseBuildFlags([]string{"-a", "-n=false", "-x=false", "-work=false", "pkg"})
	if err != nil {
		t.Fatalf("parseBuildFlags: %v", err)
	}
	if flag := bf.unsupported(); flag != "" {
		t.Fatalf("unsupported() = %q, want \"\"", flag)
	}
	if len(bf.pkgs) != 1 || bf.pkgs[0] != "pkg" {
		t.Fatalf("pkgs = %v, want [pkg]", bf.pkgs)
	}
}

func TestParseBuildFlagsUnsupported(t *testing.T) {
	for _, tc := range []struct {
		args []string
		want string
	}{
		{[]string{"-n"}, "-n"},
		{[]string{"-n=true"}, "-n"},
		{[]string{"-x"}, "-x"},
		{[]string{"-work"}, "-work"},
		{[]string{"-ldflags=-X=main.v=1"}, "-ldflags"},
		// A later -n=false turns an earlier -n back off, as in go.
		{[]string{"-n", "-n=false"}, ""},
	} {
		bf, err := parseBuildFlags(tc.args)
		if err != nil {
			t.Fatalf("parseBuildFlags(%v): %v", tc.args, err)
		}
		if got := bf.unsupported(); got != tc.want {
			t.Errorf("parseBuildFlags(%v).unsupported() = %q, want %q", tc.args, got, tc.want)
		}
	}
}

func TestParseBuildFlagsInvalidBoolean(t *testing.T) {
	for _, flag := range []string{"-a=banana", "-n=banana", "-x=banana", "-work=banana"} {
		if _, err := parseBuildFlags([]string{flag}); err == nil {
			t.Errorf("parseBuildFlags(%q): no error, want invalid boolean", flag)
		}
	}
}

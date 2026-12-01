package typeparam

import (
	"os"
	"path/filepath"
	"testing"

	"diffharness/internal/harness"
)

// G4: a negative (errorcheck) test passes only when graalgo REJECTS the
// program with a diagnostic, never when it crashes.
func TestCheckErrorcheck(t *testing.T) {
	rejected := harness.Outcome{BuildOK: false, BuildLog: "x.go:3:2: undefined: y"}
	for name, c := range map[string]struct {
		alt   harness.Outcome
		fails bool
	}{
		"diagnostic":   {rejected, false},
		"built ok":     {harness.Outcome{BuildOK: true}, true},
		"no output":    {harness.Outcome{BuildOK: false}, true},
		"jvm crash":    {harness.Outcome{BuildOK: false, BuildLog: "Exception in thread \"main\" java.lang.NullPointerException\n\tat graalgo.X"}, true},
		"internal err": {harness.Outcome{BuildOK: false, BuildLog: "graalgo-run: internal error building AST: boom"}, true},
	} {
		var msgs []string
		checkErrorcheck(rejected, c.alt, func(f string, a ...any) { msgs = append(msgs, f) })
		if (len(msgs) > 0) != c.fails {
			t.Errorf("%s: fails=%v want %v (%v)", name, len(msgs) > 0, c.fails, msgs)
		}
	}
}

// fakeBatch speaks test/lib/batchrun.sh's protocol (harness.RunBatch):
// one manifest line per program, START/END lines in the results file;
// FAKE_DIE_AFTER=N dies after N programs (a crashed batch JVM).
const fakeBatch = `#!/bin/sh
n=0
while IFS='	' read -r id cwd argv0 stdin out err to rest; do
  [ -n "$FAKE_DIE_AFTER" ] && [ "$n" -ge "$FAKE_DIE_AFTER" ] && exit 137
  echo "START $id" >> "$2"
  (cd "$cwd" && BATCHED=1 "$argv0" $rest < "$stdin" > "$out" 2> "$err"); st=$?
  echo "END $id $st" >> "$2"
  n=$((n + 1))
done < "$1"
`

// The batched alternate (the new path: built programs run in one batch
// process) must give the per-process verdicts: a planted divergence is
// caught, a match is a match, and programs a dead batch did not finish
// still get their own run, never a silent zero outcome.
func TestBatchedAltVerdicts(t *testing.T) {
	dir := t.TempDir()
	runner := filepath.Join(dir, "fake-batch")
	if err := os.WriteFile(runner, []byte(fakeBatch), 0o755); err != nil {
		t.Fatal(err)
	}
	// "build": the binary is the shell after the source's `//sh ` line;
	// the alternate prints an extra line for diverge.go (the planted bug).
	build := func(extra string) []string {
		return []string{"/bin/sh", "-c", `{ echo '#!/bin/sh'; sed -n 's,^//sh ,,p' "$0"; ` + extra + ` } > "$1" && chmod +x "$1"`, "{SRC}", "{BIN}"}
	}
	ref := harness.Backend{Name: "gc", Build: build(""), Run: []string{"{BIN}"}}
	alt := harness.Backend{Name: "gg", Build: build(`case "$0" in *diverge.go*) echo 'echo planted';; esac;`),
		Run: []string{"{BIN}"}, BatchRun: []string{runner, "{MANIFEST}", "{RESULTS}"}}
	var files []TFile
	for _, name := range []string{"a.go", "diverge.go", "z.go"} {
		src := filepath.Join(dir, name)
		if err := os.WriteFile(src, []byte("//sh echo "+name+"\n"), 0o644); err != nil {
			t.Fatal(err)
		}
		files = append(files, TFile{Name: name, Class: ClassRun, Srcs: []string{src}})
	}
	for _, die := range []string{"", "1"} {
		t.Setenv("FAKE_DIE_AFTER", die)
		cfg := &harness.Config{TimeoutSec: 10, Backends: []harness.Backend{ref, alt}}
		if !cfg.Backends[1].Batched() {
			t.Fatal("alternate is not batched")
		}
		comps, err := Run(cfg, files, "gc", "gg", 2)
		if err != nil {
			t.Fatal(err)
		}
		got := map[string]bool{}
		for _, c := range comps {
			if c.Infra {
				t.Fatalf("die=%q %s: INFRA %v", die, c.Program, c.Reasons)
			}
			got[c.Program] = c.Same
		}
		if !got["a.go"] || got["diverge.go"] || !got["z.go"] {
			t.Fatalf("die=%q: verdicts %v, want a.go/z.go match, diverge.go diverges", die, got)
		}
	}
}

func TestScrubOutcomeIsMachineIndependent(t *testing.T) {
	ref := &harness.Backend{Name: "gc", Vars: map[string]string{"GO": "/opt/go"}}
	alt := &harness.Backend{Name: "gg", Vars: map[string]string{"GRAALGO_RUN": "/ci/repo/internal/backend/graalgo-sync-run"}}
	o := harness.Outcome{
		Stderr:   "\t/tmp/tp-work-123/src/a.go/main.go:15",
		BuildLog: "build [/ci/repo/internal/backend/graalgo-sync-run --check /tmp/tp-work-123/src/a.go/main.go] failed; /opt/go/src/x",
	}
	got := scrubOutcome(o, "/tmp/tp-work-123", ref, alt)
	if got.Stderr != "\t{WORK}/src/a.go/main.go:15" {
		t.Fatalf("stderr: %q", got.Stderr)
	}
	if got.BuildLog != "build [{GRAALGO_RUN} --check {WORK}/src/a.go/main.go] failed; {GO}/src/x" {
		t.Fatalf("build log: %q", got.BuildLog)
	}
}

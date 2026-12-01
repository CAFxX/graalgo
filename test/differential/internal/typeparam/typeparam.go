// Package typeparam implements the test/typeparam differential adapter
// (GG-0033/GG-0014), and the runner srctest's GOROOT/test adapter shares.
//
// Go's test/typeparam tree (GOROOT/test/typeparam) is the
// pathological-generics corpus. `make test-typeparam` (weekly, in `make
// test`) drives it on the new path (newpath.sh, backends-newpath.json):
//
//	scan  classify every file (run | compile | errorcheck | notrun |
//	      exclude:<reason>) and emit the scan JSON.
//	run   differential gc-a vs graalgo over the included files:
//	      - run class:        full build+run parity (harness.Compare)
//	      - compile class:     build parity (both must build)
//	      - errorcheck class:  build-failure parity (both must fail;
//	                           messages are NOT compared — different compilers)
//	      and emit the report JSON.
//
// Expected divergences are the versioned, reason-coded register
// (typeparam-exclusions.yaml, GG-0033): a listed file still runs, EXPECTED
// while it diverges as pinned, STALE once it matches gc. The scanner also
// detects structural exclusions (multi-file .dir programs, cgo build
// constraints) as exclude:<reason>; RegisterCoverage requires every such
// file to be listed and every entry to name a file of the tree.
package typeparam

import (
	"bufio"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"sync"

	"diffharness/internal/harness"
)

// File classes. Excluded files carry the reason: "exclude:<reason>".
// ClassNotRun ("notrun:<why>") marks files that are not standalone test
// programs for this target at all (helper packages, no func main, build
// constraints unsatisfiable on linux/amd64): nothing to compare, so not an
// exclusion.
const (
	ClassRun        = "run"
	ClassCompile    = "compile"
	ClassErrorCheck = "errorcheck"
	ClassNotRun     = "notrun"
)

// TFile is one classified test/typeparam file.
type TFile struct {
	Name   string `json:"file"`
	Class  string `json:"class"`
	Detail string `json:"detail"`
	// Expected is the reason code of a reviewed expected-divergence entry
	// (srctest): the file still RUNS, and matching gc makes it STALE.
	Expected string `json:"expected,omitempty"`
	// ExpectedSig is the entry's pinned DiffSignature, if any (G2).
	ExpectedSig string `json:"expectedSig,omitempty"`
	// Timing is the entry's `timing: true` marker: its outcome depends on
	// host speed, so matching gc is a pass (TIMING), not STALE.
	Timing bool     `json:"timing,omitempty"`
	Srcs   []string `json:"-"`
	// Args are the program arguments and RunDir the run working
	// directory (srctest: from the GOROOT/test action line, and
	// GOROOT/test itself, as gc's test driver runs `// run` files).
	Args   []string `json:"args,omitempty"`
	RunDir string   `json:"-"`
	// TimeoutScale is the run-timeout multiplier (0 = 1; harness.Program).
	TimeoutScale int `json:"-"`
}

// Exclusion is one entry of the versioned exclusion list (GG-0033).
type Exclusion struct {
	File      string
	Reason    string
	Detail    string
	Signature string
	Timing    bool
}

var directiveRe = regexp.MustCompile(`^//\s*(run|rundir|compile|compiledir|errorcheck|build)\b`)

// Scan classifies every *.go file directly under tpDir. yamlExcl are the
// exclusions from the versioned YAML file; files they name are reported as
// exclude:<reason> regardless of directive.
func Scan(tpDir string, yamlExcl map[string]Exclusion) ([]TFile, error) {
	entries, err := os.ReadDir(tpDir)
	if err != nil {
		return nil, fmt.Errorf("read typeparam dir: %w", err)
	}
	var out []TFile
	for _, e := range entries {
		if e.IsDir() || !strings.HasSuffix(e.Name(), ".go") {
			continue
		}
		tf := classify(tpDir, e.Name())
		tf.Srcs = []string{filepath.Join(tpDir, e.Name())}
		if x, ok := yamlExcl[tf.Name]; ok {
			// Reviewed expected divergence: the file still RUNS (global
			// review G4: it used to be dropped as exclude:<reason>, so a
			// stale entry was never reported). EXPECTED while it diverges,
			// STALE once it matches gc. Files that are not programs
			// (notrun) stay notrun.
			tf.Expected = x.Reason
			tf.ExpectedSig = x.Signature
			tf.Timing = x.Timing
			tf.Detail = "expected divergence (" + ExclusionsFileName() + "): " + x.Detail
		}
		out = append(out, tf)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].Name < out[j].Name })
	return out, nil
}

// ExclusionsFileName is the conventional YAML file name.
func ExclusionsFileName() string { return "typeparam-exclusions.yaml" }

// classify determines a file's class from its directive comment, multi-file
// layout, and build constraints.
func classify(tpDir, name string) TFile {
	tf := TFile{Name: name}
	base := strings.TrimSuffix(name, ".go")

	// Structural exclusion: multi-file .dir programs. frontend/v1 is
	// single-file by design (package loading is WS G); neither backend
	// invocation in this adapter stages GOPATH packages.
	if st, err := os.Stat(filepath.Join(tpDir, base+".dir")); err == nil && st.IsDir() {
		tf.Class = "exclude:deferred-parity"
		tf.Detail = "multi-file program (" + base + ".dir): frontend/v1 is single-file; package loading is WS G"
		return tf
	}

	directive, constraint := readHeader(filepath.Join(tpDir, name))

	// Structural exclusion: cgo build constraint. graalgo has no cgo.
	if strings.Contains(constraint, "cgo") {
		tf.Class = "exclude:backend-specific"
		tf.Detail = "//go:build " + constraint + ": graalgo has no cgo support"
		return tf
	}

	switch directive {
	case "run", "rundir":
		tf.Class = ClassRun
	case "compile", "compiledir", "build":
		tf.Class = ClassCompile
	case "errorcheck":
		tf.Class = ClassErrorCheck
	default:
		tf.Class = "exclude:backend-specific"
		tf.Detail = "no recognized directive (found " + orNone(directive) + "): not runnable by the gc test driver either"
		return tf
	}
	tf.Detail = "directive // " + directive
	if constraint != "" {
		tf.Detail += " (//go:build " + constraint + ")"
	}
	return tf
}

func orNone(s string) string {
	if s == "" {
		return "<none>"
	}
	return s
}

var goBuildRe = regexp.MustCompile(`^//go:build\s+(.+)$`)

// readHeader returns the test directive and the //go:build constraint
// ("" when absent) from the file's leading comment block.
func readHeader(path string) (directive, constraint string) {
	f, err := os.Open(path)
	if err != nil {
		return "", ""
	}
	defer f.Close()
	sc := bufio.NewScanner(f)
	sc.Buffer(make([]byte, 64*1024), 64*1024)
	for i := 0; i < 40 && sc.Scan(); i++ {
		line := sc.Text()
		if m := goBuildRe.FindStringSubmatch(line); m != nil {
			constraint = strings.TrimSpace(m[1])
			continue
		}
		if m := directiveRe.FindStringSubmatch(line); m != nil {
			directive = m[1]
			// Keep scanning for the //go:build line, which may follow.
			continue
		}
		if !strings.HasPrefix(line, "//") && strings.TrimSpace(line) != "" {
			break
		}
	}
	return directive, constraint
}

// LoadExclusions parses the versioned, reason-coded exclusion file via
// the shared harness loader (one vocabulary for every layer, SPEC §5.6):
// an unknown reason code, an empty detail or a duplicate entry is an error.
func LoadExclusions(path string) (version string, excl map[string]Exclusion, err error) {
	v, rx, err := harness.LoadReviewedExclusions(path)
	if err != nil {
		return "", nil, err
	}
	excl = make(map[string]Exclusion, len(rx))
	for k, e := range rx {
		excl[k] = Exclusion{File: e.File, Reason: e.Reason, Detail: e.Detail, Signature: e.Signature, Timing: e.Timing}
	}
	return v, excl, nil
}

// WriteScanJSON writes {"scan": {"files": [...], "total": N}}.
func WriteScanJSON(path string, files []TFile) error {
	doc := map[string]any{
		"files": files, "total": len(files),
	}
	return writeJSON(path, doc)
}

// Comparison is one program's differential verdict.
type Comparison struct {
	Program  string   `json:"program"`
	Same     bool     `json:"same"`
	Reasons  []string `json:"reasons"`
	Expected string   `json:"expected,omitempty"`
	// ExpectedSig is the pinned DiffSignature of the expected divergence.
	ExpectedSig string `json:"expectedSig,omitempty"`
	// Timing: the entry is marked `timing: true` (matching gc is a pass).
	Timing bool `json:"timing,omitempty"`
	// Infra marks a comparison that could not produce a verdict (the
	// graalgo batch JVM failed, staging failed): never a pass.
	Infra bool `json:"infra,omitempty"`
}

// WriteReportJSON writes {"report": {"summary": {...}, "comparisons": [...]}}.
func WriteReportJSON(path string, comps []Comparison, skipped int) error {
	div := 0
	for _, c := range comps {
		if !c.Same {
			div++
		}
	}
	doc := map[string]any{
		"summary": map[string]int{
			"total":    len(comps),
			"diverged": div,
			"skipped":  skipped,
		},
		"comparisons": comps,
	}
	return writeJSON(path, doc)
}

func writeJSON(path string, v any) error {
	data, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return err
	}
	return os.WriteFile(path, append(data, '\n'), 0o644)
}

// Run executes the differential over the included files, jobs at a time.
// refName/altName select backends from cfg (e.g. "gc-a", "graalgo").
//
// The reference leg (gc) builds and runs each file in its own process. An
// alternate backend with a batch command (backends-newpath.json's graalgo:
// harness.RunBatch) builds every file first and then runs the built
// programs in at most jobs JVMs, a fresh context each — the same programs
// through the same code paths, with the JVM start amortized; GRAALGO_BATCH=off
// (or a backend without batchRun) runs each in its own process.
func Run(cfg *harness.Config, files []TFile, refName, altName string, jobs int) ([]Comparison, error) {
	var ref, alt *harness.Backend
	for i := range cfg.Backends {
		b := &cfg.Backends[i]
		switch b.Name {
		case refName:
			ref = b
		case altName:
			alt = b
		}
	}
	if ref == nil || alt == nil {
		return nil, fmt.Errorf("backends %q/%q not found in config", refName, altName)
	}
	workRoot, err := os.MkdirTemp("", "typeparam-work-*")
	if err != nil {
		return nil, err
	}
	defer os.RemoveAll(workRoot)

	var included []TFile
	for _, f := range files {
		if !strings.HasPrefix(f.Class, "exclude") && !strings.HasPrefix(f.Class, ClassNotRun) {
			included = append(included, f)
		}
	}

	// Reference leg (and the build-only classes, both legs), jobs at a time.
	legs := make([]refLeg, len(included))
	forEach(len(included), jobs, func(i int) { legs[i] = runRefLeg(cfg, ref, alt, included[i], workRoot) })

	// Alternate runs of the files whose reference leg ran.
	var pending []int
	for i := range legs {
		if legs[i].needAlt {
			pending = append(pending, i)
		}
	}
	alts := make([]harness.Outcome, len(pending))
	if alt.Batched() {
		progs := make([]harness.Program, len(pending))
		for k, i := range pending {
			progs[k] = legs[i].prog
		}
		alts = harness.RunBatch(cfg, alt, progs, workRoot, jobs, os.Stdout)
	} else {
		forEach(len(pending), jobs, func(k int) {
			alts[k] = harness.RunProgram(cfg, alt, legs[pending[k]].prog, workRoot)
		})
	}
	for k, i := range pending {
		hc := harness.Compare(scrubOutcome(legs[i].oRef, workRoot, ref, alt), scrubOutcome(alts[k], workRoot, ref, alt))
		legs[i].c.Same, legs[i].c.Reasons = hc.Same, hc.Reasons
	}

	comps := make([]Comparison, len(included))
	for i, l := range legs {
		c := l.c
		c.Reasons = scrubReasons(c.Reasons, workRoot, ref, alt)
		c.Expected = included[i].Expected
		c.ExpectedSig = included[i].ExpectedSig
		c.Timing = included[i].Timing
		comps[i] = c
	}
	return comps, nil
}

// refLeg is one file's state after its reference leg: a complete verdict
// (build-only classes, INFRA), or the reference outcome and the program
// the alternate still has to run (needAlt).
type refLeg struct {
	c       Comparison
	prog    harness.Program
	oRef    harness.Outcome
	needAlt bool
}

// runRefLeg stages tf, settles the build-only classes (both backends build;
// compile: both must build, errorcheck: both must reject) and runs the
// reference of a run-class file.
func runRefLeg(cfg *harness.Config, ref, alt *harness.Backend, tf TFile, workRoot string) refLeg {
	l := refLeg{c: Comparison{Program: tf.Name, Same: true}}
	c := &l.c
	fail := func(format string, args ...any) {
		c.Same = false
		c.Reasons = append(c.Reasons, fmt.Sprintf(format, args...))
	}
	dir := filepath.Join(workRoot, "src", tf.Name)
	src, err := stageFile(tf, dir)
	if err != nil {
		c.Same, c.Infra = false, true
		fail("infra: stage: %v", err)
		return l
	}
	prog := harness.Program{Name: tf.Name, Dir: dir, Main: src, Args: tf.Args, RunDir: tf.RunDir, TimeoutScale: tf.TimeoutScale}
	switch tf.Class {
	case ClassCompile, ClassErrorCheck:
		bRef := scrubOutcome(harness.BuildOnly(cfg, ref, prog, workRoot), workRoot, ref, alt)
		if refInfra(c, ref, bRef) {
			return l
		}
		bAlt := scrubOutcome(harness.BuildOnly(cfg, alt, prog, workRoot), workRoot, ref, alt)
		if tf.Class == ClassCompile {
			if !bRef.BuildOK {
				fail("build: ref failed: %s", firstLines(bRef.BuildLog, 4))
			}
			if !bAlt.BuildOK {
				fail("build: alt failed: %s", firstLines(bAlt.BuildLog, 4))
			}
		} else {
			checkErrorcheck(bRef, bAlt, fail)
		}
		return l
	}
	l.oRef = harness.RunReference(cfg, ref, prog, workRoot)
	if refInfra(c, ref, l.oRef) {
		return l
	}
	if l.oRef.RetriedTimeout {
		prog = prog.Extended() // same timeout footing for the alternate
	}
	l.prog, l.needAlt = prog, true
	return l
}

// forEach calls f(0..n-1), at most jobs at a time.
func forEach(n, jobs int, f func(int)) {
	if jobs < 1 {
		jobs = 1
	}
	var wg sync.WaitGroup
	next := make(chan int)
	for w := 0; w < min(jobs, n); w++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := range next {
				f(i)
			}
		}()
	}
	for i := 0; i < n; i++ {
		next <- i
	}
	close(next)
	wg.Wait()
}

// refInfra marks c INFRA when the reference (gc) outcome oc is unusable as
// an oracle: its run (after harness.RunReference's retry) or build timed
// out. That is a property of the host, never of graalgo: it is never
// compared (so it can neither diverge nor, via a listed entry, hide one),
// and the run fails with the infra exit status. Reports whether it did.
func refInfra(c *Comparison, ref *harness.Backend, oc harness.Outcome) bool {
	if !harness.RefInfra(oc) {
		if oc.RetriedTimeout {
			fmt.Fprintf(os.Stderr, "note: %s: reference %s timed out once and passed the extended retry (slow host)\n", c.Program, ref.Name)
		}
		return false
	}
	what := "run"
	if oc.BuildTimedOut {
		what = "build"
	}
	c.Same, c.Infra = false, true
	c.Reasons = append(c.Reasons, fmt.Sprintf("infra: reference backend %s %s timed out (also on the extended retry): the oracle has no verdict on this host", ref.Name, what))
	return true
}

// crashRe matches a build log that reports a crash of the tool rather than
// a compile diagnostic: a negative test only passes when graalgo REJECTS
// the program the way a compiler does (G4: a JVM/frontend crash used to
// count as "both builds fail").
var crashRe = regexp.MustCompile(`(?i)exception|internal error|fatal error|panic:|stack overflow|\tat |signal [A-Z]+`)

// checkErrorcheck enforces errorcheck parity: gc rejects the program, and
// graalgo rejects it with a diagnostic — not by crashing.
func checkErrorcheck(bRef, bAlt harness.Outcome, fail func(string, ...any)) {
	if bRef.BuildOK {
		fail("errorcheck: ref built ok, expected failure")
	}
	switch {
	case bAlt.BuildOK:
		fail("errorcheck: alt built ok, expected failure (gc rejects this program)")
	case strings.TrimSpace(bAlt.BuildLog) == "":
		fail("errorcheck: alt failed without a diagnostic")
	case crashRe.MatchString(bAlt.BuildLog):
		fail("errorcheck: alt crashed instead of rejecting: %s", firstLines(bAlt.BuildLog, 4))
	}
}

// overrideEnv applies KEY=VAL overrides onto a base environment.
// (Mirrors harness.overrideEnv, which is package-private.)
func overrideEnv(base []string, overrides map[string]string) []string {
	out := append([]string{}, base...)
	seen := map[string]int{}
	for i, kv := range out {
		if idx := strings.IndexByte(kv, '='); idx > 0 {
			seen[kv[:idx]] = i
		}
	}
	for k, v := range overrides {
		kv := k + "=" + v
		if i, ok := seen[k]; ok {
			out[i] = kv
		} else {
			out = append(out, kv)
		}
	}
	return out
}

// scrubOutcome replaces the run's temporary work root with "{WORK}" and
// the backends' resolved toolchain/launcher paths with their {VAR}
// placeholders in an outcome's texts, before comparison and before any
// excerpt is truncated: gc embeds the absolute build path in panic traces
// and the root is random per run; build logs echo machine-specific paths.
// Both sides are scrubbed identically, so no program-computed difference
// is hidden; divergence texts (and the pinned signatures hashed from them,
// G2) become stable across runs and hosts.
func scrubOutcome(o harness.Outcome, workRoot string, ref, alt *harness.Backend) harness.Outcome {
	f := func(s string) string {
		return alt.Unrender(ref.Unrender(strings.ReplaceAll(s, workRoot, "{WORK}")))
	}
	o.Stdout, o.Stderr, o.BuildLog = f(o.Stdout), f(o.Stderr), f(o.BuildLog)
	return o
}

// scrubReasons makes divergence texts machine-independent: the work root
// becomes {WORK} and each backend's resolved toolchain/launcher paths
// become their {VAR} placeholders, so a pinned signature (G2) computed
// on one host matches on another (CI vs local).
func scrubReasons(reasons []string, workRoot string, ref, alt *harness.Backend) []string {
	for i, r := range reasons {
		r = strings.ReplaceAll(r, workRoot, "{WORK}")
		r = alt.Unrender(ref.Unrender(r))
		reasons[i] = r
	}
	return reasons
}

// stageFile copies the program's single source into dir/main.go.
func stageFile(tf TFile, dir string) (string, error) {
	if len(tf.Srcs) != 1 {
		return "", fmt.Errorf("expected 1 source, have %d", len(tf.Srcs))
	}
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return "", err
	}
	dst := filepath.Join(dir, "main.go")
	data, err := os.ReadFile(tf.Srcs[0])
	if err != nil {
		return "", err
	}
	if err := os.WriteFile(dst, data, 0o644); err != nil {
		return "", err
	}
	return dst, nil
}

func firstLines(s string, n int) string {
	lines := strings.Split(s, "\n")
	if len(lines) > n {
		lines = append(lines[:n], "...")
	}
	out := strings.Join(lines, "\\n")
	if len(out) > 400 {
		out = out[:400] + "…"
	}
	return out
}

// RegisterCoverage checks a register against a full scan of its tree: an
// entry must name a file of the tree (a file the tree no longer has is a
// stale entry), and a file the scanner classifies exclude:<reason> (it can
// never run, so no verdict would ever flag it) must be listed with a
// reason. registerName names the register in the messages.
func RegisterCoverage(files []TFile, excl map[string]Exclusion, registerName string) []string {
	var problems []string
	seen := make(map[string]bool, len(files))
	for _, f := range files {
		seen[f.Name] = true
		if strings.HasPrefix(f.Class, "exclude") && f.Expected == "" {
			problems = append(problems, fmt.Sprintf("%s: the scanner excludes it (%s: %s) but %s does not list it", f.Name, f.Class, f.Detail, registerName))
		}
	}
	var stale []string
	for name := range excl {
		if !seen[name] {
			stale = append(stale, name)
		}
	}
	sort.Strings(stale)
	for _, name := range stale {
		problems = append(problems, fmt.Sprintf("%s: listed in %s but not in the scanned tree: prune the entry", name, registerName))
	}
	return problems
}

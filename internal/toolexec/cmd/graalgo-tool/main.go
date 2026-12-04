// Command graalgo-tool is the -toolexec wrapper of the graalgo backend:
//
//	go build -toolexec /path/to/graalgo-tool ./...
//
// cmd/go then runs every toolchain tool as "graalgo-tool <tool> <args>".
// This walking skeleton implements the protocol of
// docs/arch/toolexec-design.md §2 for the two tools graalgo replaces:
//
//   - compile: run the stock compiler unchanged (it writes the archive with
//     gc export data and the build ID), then type-check the same files with
//     go/types against that export data and append the package's IR to the
//     archive.
//   - link: collect the IR of every package of the link into a bundle and
//     write launcher stub + bundle as the executable.
//
// Every other tool (asm, cgo, cover, vet, ...) is passed through.
// "<tool> -V=full" is answered with the stock line plus a graalgo suffix,
// which separates graalgo and gc entries in a shared build cache.
//
// Response files (cmd/go uses them because graalgo-tool is installed under
// the basename "compile", design §1) are expanded and rewritten for the stock
// tool; "-chain X" runs every stock tool under the user's own -toolexec X.
//
// The IR is GIR (internal/toolexec/ir), emitted by internal/toolexec/emit
// for every package cmd/go hands over, the standard library included: the
// tool has no list of packages. Which standard library it sees is decided
// by the source tree — graalgo's GOROOT, or upstream's with the fork
// applied by -overlay (internal/toolexec/fork, design §5.1). Link resolves
// symbols against the intrinsic registry (internal/toolexec/link, design
// §5.3) and fails on a reachable function that has neither a Go body nor
// an intrinsic — which is what a build against an unforked runtime does.
package main

import (
	"bufio"
	"bytes"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"go/ast"
	"go/importer"
	"go/parser"
	"go/token"
	"go/types"
	"io"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"runtime"
	"sort"
	"strconv"
	"strings"
	"syscall"
	"time"

	"graalgo-toolexec/archive"
	"graalgo-toolexec/argv"
	"graalgo-toolexec/bundle"
	"graalgo-toolexec/emit"
	"graalgo-toolexec/intrinsics"
	"graalgo-toolexec/ir"
	golink "graalgo-toolexec/link"
	"graalgo-toolexec/release"
)

// irVersion is part of the -V=full answer: any change to the GIR schema
// (its version or its content hash) invalidates every cached archive.
var irVersion = fmt.Sprintf("gir%d.%x", ir.SchemaVersion, ir.SchemaHash[:4])

// goTools are the toolchain tools cmd/go runs from GOROOT/pkg/tool. Other
// tool names (the bare "gcc" of the C compiler probe) are host tools.
var goTools = map[string]bool{
	"compile": true, "link": true, "asm": true, "cgo": true, "cover": true,
	"vet": true, "preprofile": true, "pack": true, "buildid": true,
}

// builtBy is the release that built this binary: runtime.Version(), unless
// a test sets it with -ldflags=-X=main.builtBy=<version> to stand in for a
// build by another toolchain.
var builtBy string

func main() {
	if builtBy == "" {
		builtBy = runtime.Version()
	}
	// GG-0069: the frontend linked into this binary is the builder's
	// go/parser + go/types; refuse to run unless that is the tracked release.
	if err := release.CheckBuiltBy(builtBy); err != nil {
		fatalf("%v", err)
	}
	if len(os.Args) < 2 {
		fmt.Fprintln(os.Stderr, "usage: go build -toolexec graalgo-tool ... (graalgo-tool [-chain CMD] <tool> <args>)")
		os.Exit(2)
	}
	inv, err := argv.ParseInvocation(os.Args[1:])
	if err != nil {
		fatalf("%v", err)
	}
	// cmd/go probes the host C compiler as a bare name; exec does no PATH
	// lookup for us.
	if !strings.ContainsRune(inv.Tool, filepath.Separator) {
		p, err := exec.LookPath(inv.Tool)
		if err != nil {
			fatalf("%v", err)
		}
		inv.Tool = p
	}
	if len(inv.Chain) > 0 && !strings.ContainsRune(inv.Chain[0], filepath.Separator) {
		p, err := exec.LookPath(inv.Chain[0])
		if err != nil {
			fatalf("-chain: %v", err)
		}
		inv.Chain[0] = p
	}
	logInvocation(inv.Tool, inv.Expanded)
	name := filepath.Base(inv.Tool)
	if goTools[name] {
		checkToolchain(inv.Tool)
	}
	switch {
	case len(inv.Expanded) == 1 && inv.Expanded[0] == "-V=full":
		versionProbe(inv, name)
	case name == "compile":
		compile(inv)
	case name == "link":
		link(inv.Expanded)
	default:
		os.Exit(run(inv.Command()))
	}
}

// logInvocation appends one line per tool run to $GRAALGO_TOOL_LOG, which
// the tests use to observe what cmd/go invoked.
func logInvocation(tool string, args []string) {
	path := os.Getenv("GRAALGO_TOOL_LOG")
	if path == "" {
		return
	}
	f, err := os.OpenFile(path, os.O_APPEND|os.O_CREATE|os.O_WRONLY, 0o644)
	if err != nil {
		fatalf("%v", err)
	}
	defer f.Close()
	fmt.Fprintf(f, "%s %s\n", filepath.Base(tool), strings.Join(args, " "))
}

func fatalf(format string, a ...any) {
	fmt.Fprintf(os.Stderr, "graalgo-tool: "+format+"\n", a...)
	os.Exit(2)
}

// run executes a command with stdio inherited and returns its exit status.
func run(argv []string) int {
	cmd := exec.Command(argv[0], argv[1:]...)
	cmd.Stdin, cmd.Stdout, cmd.Stderr = os.Stdin, os.Stdout, os.Stderr
	err := cmd.Run()
	var ee *exec.ExitError
	switch {
	case err == nil:
		return 0
	case errors.As(err, &ee):
		if ws, ok := ee.Sys().(syscall.WaitStatus); ok && ws.Signaled() {
			// Die of the same signal, as the stock tool did, so that cmd/go
			// (and the user) see the signal rather than an exit status.
			sig := ws.Signal()
			signal.Reset(sig)
			syscall.Kill(syscall.Getpid(), sig)
			time.Sleep(time.Second) // delivery is asynchronous
			return 128 + int(sig)   // the signal is ignored or not terminating
		}
		return ee.ExitCode()
	default:
		fatalf("%v", err)
		return 2
	}
}

// graalgoHome returns GRAALGO_HOME when graalgo-tool runs from an installed
// layout (GRAALGO_HOME/libexec/compile), else "".
func graalgoHome() string {
	dir := filepath.Dir(selfPath())
	if filepath.Base(dir) != "libexec" {
		return ""
	}
	return filepath.Dir(dir)
}

// checkToolchain refuses toolchain tools that do not belong to graalgo's
// GOROOT: under GOTOOLCHAIN switching cmd/go re-execs another release's go,
// whose GOROOT has no graalgo fork (design §1).
func checkToolchain(tool string) {
	home := graalgoHome()
	if home == "" {
		return // development layout: no GOROOT of graalgo's own
	}
	// The tools of graalgo's GOROOT may be links into the upstream
	// distribution it was assembled from (design §5.1): the tool belongs
	// to the GOROOT if the path cmd/go ran, or what it resolves to, lies
	// under the GOROOT as named or as resolved.
	goroot := filepath.Join(home, "goroot")
	wants := []string{goroot}
	if r, err := filepath.EvalSymlinks(goroot); err == nil {
		wants = append(wants, r)
	}
	gots := []string{filepath.Clean(tool)}
	if r, err := filepath.EvalSymlinks(tool); err == nil {
		gots = append(gots, r)
	}
	for _, got := range gots {
		for _, want := range wants {
			if strings.HasPrefix(got, want+string(filepath.Separator)) {
				return
			}
		}
	}
	fatalf("%s is not a tool of graalgo's GOROOT %s; this graalgo tracks %s (was the toolchain switched with GOTOOLCHAIN?)", tool, goroot, release.GoVersion)
}

// versionProbe answers "<tool> -V=full" (design §2.1). cmd/go hashes the
// whole line into its action IDs for release toolchains, so the graalgo
// suffix separates graalgo and gc entries in a shared GOCACHE and any
// change to graalgo-tool (or, for link, to the runtime it links in)
// invalidates graalgo's entries.
func versionProbe(inv *argv.Invocation, name string) {
	cmd := exec.Command(inv.Command()[0], inv.Command()[1:]...)
	cmd.Stderr = os.Stderr
	out, err := cmd.Output()
	if err != nil {
		fatalf("%s -V=full: %v", name, err)
	}
	line := strings.TrimSpace(string(out))
	if goTools[name] {
		// "<tool> version go1.27.1[ X:exp...]"
		if f := strings.Fields(line); len(f) < 3 || f[1] != "version" || f[2] != release.GoVersion {
			fatalf("%s reports %q; this graalgo tracks %s (was the toolchain switched with GOTOOLCHAIN?)", name, line, release.GoVersion)
		}
	}
	fmt.Printf("%s graalgo-%s-%s\n", line, irVersion, toolHash(name))
}

// toolHash is the first 16 hex digits of SHA-256 over graalgo-tool and,
// for link, over everything a linked program contains besides IR: the
// launcher stub and the runtime manifest of the installed layout.
func toolHash(name string) string {
	files := []string{selfPath()}
	if name == "link" {
		files = append(files, stubPath())
		if home := graalgoHome(); home != "" {
			m := filepath.Join(home, "lib", "MANIFEST.sha256")
			if _, err := os.Stat(m); err == nil {
				files = append(files, m)
			}
		}
	}
	h := sha256.New()
	if name == "link" {
		// Link-time settings read from the environment or the layout change
		// the output without changing any input cmd/go hashes.
		fmt.Fprintf(h, "runner=%q\n", runnerPath())
		fmt.Fprintf(h, "GRAALGO_RACE=%q\n", os.Getenv("GRAALGO_RACE"))
	}
	for _, f := range files {
		data, err := os.ReadFile(f)
		if err != nil {
			fatalf("%v", err)
		}
		h.Write(data)
	}
	return fmt.Sprintf("%x", h.Sum(nil)[:8])
}

func selfPath() string {
	p, err := os.Executable()
	if err != nil {
		fatalf("%v", err)
	}
	return p
}

// stubPath locates the launcher stub: $GRAALGO_STUB, else "graalgo-stub"
// next to this executable.
func stubPath() string {
	if p := os.Getenv("GRAALGO_STUB"); p != "" {
		return p
	}
	return filepath.Join(filepath.Dir(selfPath()), "graalgo-stub")
}

// runnerName is the runner an installed layout ships next to graalgo-tool.
const runnerName = "graalgo-bundle-run"

// runnerPath is the runner link records in the program: $GRAALGO_RUNNER,
// else the graalgo-bundle-run next to this executable, else "" (the stub
// then needs GRAALGO_RUNNER at run time).
func runnerPath() string {
	return findRunner(os.Getenv("GRAALGO_RUNNER"), filepath.Dir(selfPath()))
}

func findRunner(env, toolDir string) string {
	if env != "" {
		return env
	}
	p := filepath.Join(toolDir, runnerName)
	if fi, err := os.Stat(p); err == nil && !fi.IsDir() {
		return p
	}
	return ""
}

// flags is the subset of a tool's command line the wrapper interprets.
type flags struct {
	values map[string]string   // -name value / -name=value (last occurrence)
	multi  map[string][]string // every occurrence of each value flag
	bools  map[string]bool     // -name
	rest   []string            // trailing non-flag arguments
}

// parseFlags extracts the named value flags and boolean flags from args.
// Other flags are skipped; because their arity is unknown here, the
// positional arguments are taken to be the trailing run of arguments that
// do not start with "-", which is how cmd/go lays out compile and link
// command lines.
func parseFlags(args []string, valueFlags, boolFlags []string) flags {
	fl := flags{values: map[string]string{}, multi: map[string][]string{}, bools: map[string]bool{}}
	isValue := map[string]bool{}
	for _, v := range valueFlags {
		isValue[v] = true
	}
	isBool := map[string]bool{}
	for _, b := range boolFlags {
		isBool[b] = true
	}
	end := len(args)
	for end > 0 && !strings.HasPrefix(args[end-1], "-") {
		end--
	}
	for i := 0; i < len(args); i++ {
		a := args[i]
		if !strings.HasPrefix(a, "-") {
			continue
		}
		name, val, hasVal := strings.Cut(strings.TrimLeft(a, "-"), "=")
		switch {
		case isValue[name] && hasVal:
			fl.values[name] = val
			fl.multi[name] = append(fl.multi[name], val)
		case isValue[name] && i+1 < len(args):
			fl.values[name] = args[i+1]
			fl.multi[name] = append(fl.multi[name], args[i+1])
			if i+1 >= end {
				end = i + 2
			}
			i++
		case isBool[name]:
			fl.bools[name] = true
		}
	}
	fl.rest = args[end:]
	return fl
}

// compileValueFlags are the cmd/compile flags that take a value as a
// separate argument when cmd/go passes them; parseFlags needs the full list
// to tell a flag's value from the first source file.
var compileValueFlags = []string{
	"o", "p", "importcfg", "lang", "trimpath", "embedcfg", "coveragecfg",
	"asmhdr", "symabis", "buildid", "goversion", "D", "I", "c", "d",
	"pgoprofile", "linkobj", "installsuffix", "json", "env", "spectre",
	"gendwarfinl", "bench", "blockprofile", "cpuprofile", "memprofile",
	"mutexprofile", "traceprofile", "goexperiment",
}

func compile(inv *argv.Invocation) {
	args := inv.Expanded
	fl := parseFlags(args, compileValueFlags, []string{"std", "race", "msan", "asan"})
	pkgPath := fl.values["p"]
	// Refusals that must happen before gc writes an archive cmd/go would
	// cache: these builds would otherwise succeed and behave wrongly.
	if v := fl.values["goversion"]; v != "" && v != release.GoVersion {
		fatalf("%s: compile -goversion %s; this graalgo tracks %s (was the toolchain switched with GOTOOLCHAIN?)", pkgPath, v, release.GoVersion)
	}
	if fl.values["coveragecfg"] != "" {
		fatalf("%s: coverage (-cover) not yet supported by the graalgo backend", pkgPath)
	}
	for _, d := range fl.multi["d"] { // -d may be given more than once
		if strings.Contains(","+d+",", ",libfuzzer") {
			fatalf("%s: fuzzing instrumentation (-d=libfuzzer) not supported by the graalgo backend", pkgPath)
		}
	}
	if fl.bools["msan"] || fl.bools["asan"] {
		fatalf("%s: -msan/-asan not supported by the graalgo backend", pkgPath)
	}
	// Shadow compile: gc produces the archive, export data, diagnostics.
	if code := run(inv.Command()); code != 0 {
		os.Exit(code)
	}
	// -race needs no IR difference: link refuses it (design §2.6).
	out := fl.values["o"]
	if out == "" || pkgPath == "" || len(fl.rest) == 0 {
		fatalf("compile: cannot interpret command line (need -o, -p and source files)")
	}
	for _, f := range fl.rest {
		if !strings.HasSuffix(f, ".go") {
			fatalf("%s: compile: unexpected positional argument %q", pkgPath, f)
		}
	}
	var embed *emit.EmbedConfig
	if cfg := fl.values["embedcfg"]; cfg != "" {
		data, err := os.ReadFile(cfg)
		if err != nil {
			fatalf("%s: %v", pkgPath, err)
		}
		embed = &emit.EmbedConfig{}
		if err := json.Unmarshal(data, embed); err != nil {
			fatalf("%s: -embedcfg: %v", pkgPath, err)
		}
	}
	gir, err := emitIR(pkgPath, fl.values["lang"], fl.values["importcfg"], fl.values["trimpath"], fl.bools["std"], embed, fl.rest)
	if err != nil {
		fatalf("%s: %v", pkgPath, err)
	}
	if err := archive.Append(out, archive.IRMember, gir); err != nil {
		fatalf("%s: %v", pkgPath, err)
	}
}

// readImportcfg parses an importcfg file into import path -> archive, with
// importmap entries resolved.
func readImportcfg(path string) (map[string]string, error) {
	pkgFile := map[string]string{}
	if path == "" {
		return pkgFile, nil
	}
	f, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	defer f.Close()
	importMap := map[string]string{}
	sc := bufio.NewScanner(f)
	sc.Buffer(nil, 1<<20)
	for sc.Scan() {
		verb, rest, _ := strings.Cut(strings.TrimSpace(sc.Text()), " ")
		before, after, ok := strings.Cut(rest, "=")
		if !ok {
			continue // comments, blank lines, modinfo
		}
		switch verb {
		case "packagefile":
			pkgFile[before] = after
		case "importmap":
			importMap[before] = after
		}
	}
	if err := sc.Err(); err != nil {
		return nil, err
	}
	for from, to := range importMap {
		if file, ok := pkgFile[to]; ok {
			pkgFile[from] = file
		}
	}
	return pkgFile, nil
}

// readModinfo returns the "modinfo" payload of an importcfg.link (the
// main module's build info, which cmd/go hands to the linker this way).
// toolchainVersion is the version cmd/link would stamp (buildcfg.Version):
// the first line of $GOROOT/VERSION, else the version graalgo-tool was built
// with (the tracked toolchain, test/lib/toolexec.sh and the launcher).
func toolchainVersion() string {
	if g := os.Getenv("GOROOT"); g != "" {
		if data, err := os.ReadFile(filepath.Join(g, "VERSION")); err == nil {
			if v, _, _ := strings.Cut(string(data), "\n"); strings.HasPrefix(v, "go") {
				return strings.TrimSpace(v)
			}
		}
	}
	return runtime.Version()
}

func readModinfo(path string) (string, error) {
	if path == "" {
		return "", nil
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return "", err
	}
	for _, line := range strings.Split(string(data), "\n") {
		if rest, ok := strings.CutPrefix(strings.TrimSpace(line), "modinfo "); ok {
			v, err := strconv.Unquote(rest)
			if err != nil {
				return "", fmt.Errorf("importcfg modinfo: %v", err)
			}
			return v, nil
		}
	}
	return "", nil
}

// emitIR type-checks the package with go/types, importing dependencies
// from the gc export data named by importcfg, and returns its encoded GIR.
func emitIR(pkgPath, lang, importcfg, trimpath string, std bool, embed *emit.EmbedConfig, files []string) ([]byte, error) {
	pkgFile, err := readImportcfg(importcfg)
	if err != nil {
		return nil, err
	}
	fset := token.NewFileSet()
	var astFiles []*ast.File
	for _, name := range files {
		f, err := parser.ParseFile(fset, name, nil, parser.ParseComments|parser.SkipObjectResolution)
		if err != nil {
			return nil, fmt.Errorf("internal: go/parser disagrees with gc: %v", err)
		}
		astFiles = append(astFiles, f)
	}
	lookup := func(path string) (io.ReadCloser, error) {
		file, ok := pkgFile[path]
		if !ok {
			return nil, fmt.Errorf("no packagefile for %q in importcfg", path)
		}
		return os.Open(file)
	}
	goos, goarch := targetPlatform()
	sizes := types.SizesFor("gc", goarch)
	if sizes == nil {
		return nil, fmt.Errorf("no gc layout for GOARCH=%s", goarch)
	}
	info := emit.NewInfo()
	conf := types.Config{
		Importer:  importer.ForCompiler(fset, "gc", lookup),
		GoVersion: lang,
		Sizes:     sizes,
	}
	tpkg, err := conf.Check(pkgPath, fset, astFiles, info)
	if err != nil {
		// gc accepted these files; a go/types rejection is a wrapper bug.
		return nil, fmt.Errorf("internal: go/types disagrees with gc: %v", err)
	}
	f, _, err := emit.Emit(emit.Config{
		Fset: fset, Pkg: tpkg, Info: info, Files: astFiles, Lang: lang, Std: std,
		GOOS: goos, GOARCH: goarch,
		FileName: func(name string) string { return absFile(name, trimpath) },
		Embed:    embed,
	})
	if err != nil {
		return nil, err
	}
	return ir.Encode(f)
}

// targetPlatform is the GOOS/GOARCH the stock compiler targets in this
// invocation: cmd/go puts them in the tool's environment when they differ
// from the process environment (work.makeCfgChangedEnv, which also covers
// `go env -w`); otherwise the compiler uses its built-in default, the
// host of the toolchain that also built graalgo-tool.
func targetPlatform() (goos, goarch string) {
	goos, goarch = os.Getenv("GOOS"), os.Getenv("GOARCH")
	if goos == "" {
		goos = runtime.GOOS
	}
	if goarch == "" {
		goarch = runtime.GOARCH
	}
	return goos, goarch
}

// absFile is the file name gc records for a source file
// (cmd/internal/objabi.AbsFile, ported verbatim in argv.AbsFile): made
// absolute against the working directory, then the -trimpath rewrites,
// else a $GOROOT prefix (design §6, -trimpath).
func absFile(name, trimpath string) string {
	wd, _ := os.Getwd()
	return argv.AbsFile(wd, name, trimpath, os.Getenv("GOROOT"))
}

func link(args []string) {
	fl := parseFlags(args, []string{"o", "importcfg", "buildid", "buildmode", "X", "extld", "extldflags", "linkmode", "installsuffix", "r", "E", "H", "I", "L", "T", "B", "k", "tmpdir", "pluginpath", "libgcc", "fipso", "randlayout", "compressdwarf"}, []string{"race", "msan", "asan"})
	out := fl.values["o"]
	if out == "" || len(fl.rest) != 1 {
		fatalf("link: cannot interpret command line (need -o and one main archive)")
	}
	if mode := fl.values["buildmode"]; mode != "" && mode != "exe" && mode != "pie" {
		fatalf("link: -buildmode=%s is not supported by the graalgo backend", mode)
	}
	if fl.bools["msan"] || fl.bools["asan"] {
		fatalf("link: -msan/-asan not supported by the graalgo backend")
	}
	if fl.bools["race"] && os.Getenv("GRAALGO_RACE") != "ignore" {
		// Building an uninstrumented binary by default would make
		// go test -race pass vacuously (design §2.6).
		fatalf("link: the graalgo backend has no race detector; set GRAALGO_RACE=ignore to build without one")
	}
	pkgFile, err := readImportcfg(fl.values["importcfg"])
	if err != nil {
		fatalf("link: %v", err)
	}
	mainArchive := fl.rest[0]
	paths := make([]string, 0, len(pkgFile))
	for p := range pkgFile {
		paths = append(paths, p)
	}
	sort.Strings(paths)
	modinfo, err := readModinfo(fl.values["importcfg"])
	if err != nil {
		fatalf("link: %v", err)
	}
	// -X settings (the user's -ldflags and cmd/go's own, e.g.
	// runtime.godebugDefault) and the module build info travel in the
	// bundle; the backend applies them (design §3.6).
	b := &bundle.Bundle{Runner: runnerPath(), X: fl.multi["X"], ModInfo: modinfo,
		Goroot: os.Getenv("GOROOT")}
	// cmd/link's own settings after the flags' (ld.Main): the toolchain's
	// GOROOT, which runtime.GOROOT reports (cmd/go clears GOROOT under
	// -trimpath, and then there is none), its version (runtime.Version),
	// and the build info that debug.ReadBuildInfo reads.
	xargs := fl.multi["X"]
	if g := os.Getenv("GOROOT"); g != "" {
		xargs = append(xargs, "runtime.defaultGOROOT="+g)
	}
	xargs = append(xargs, "runtime.buildVersion="+toolchainVersion())
	if modinfo != "" {
		xargs = append(xargs, "runtime.modinfo="+modinfo)
	}
	xs, err := golink.ParseX(xargs)
	if err != nil {
		fatalf("link: %v", err)
	}
	var archives []string // per b.Packages entry
	seenMain := false
	for _, p := range paths {
		gir, err := archive.Read(pkgFile[p], archive.IRMember)
		if errors.Is(err, archive.ErrNoMember) {
			fatalf("link: package %s has no graalgo IR (%s was not compiled through graalgo-tool)", p, pkgFile[p])
		}
		if err != nil {
			fatalf("link: %s: %v", p, err)
		}
		if pkgFile[p] == mainArchive {
			seenMain = true
			b.Main = p
		}
		b.Packages = append(b.Packages, bundle.Package{ImportPath: p, IR: gir})
		archives = append(archives, pkgFile[p])
	}
	if !seenMain {
		// cmd/go lists the main package in importcfg.link; be robust if
		// it does not.
		gir, err := archive.Read(mainArchive, archive.IRMember)
		if err != nil {
			fatalf("link: main package archive %s: %v (was it compiled through graalgo-tool?)", mainArchive, err)
		}
		b.Main = "main"
		b.Packages = append(b.Packages, bundle.Package{ImportPath: "main", IR: gir})
		archives = append(archives, mainArchive)
	}
	// Symbol resolution and reachability (design §5.3): a reachable
	// function without a Go body and without an intrinsic fails the link.
	files := make([]*ir.File, len(b.Packages))
	for i, p := range b.Packages {
		f, err := ir.Decode(p.IR)
		if err != nil {
			fatalf("link: %s: %v", p.ImportPath, err)
		}
		files[i] = f
	}
	applyX(b, files, xs, archives)
	res, err := golink.Resolve(files, intrinsics.Registry)
	if err != nil {
		var le *golink.Error
		if errors.As(err, &le) {
			// GRAALGO_LINK_WORKLIST=1 prints every problem: the linker
			// worklist of a package that does not link yet.
			show := 10
			if os.Getenv("GRAALGO_LINK_WORKLIST") != "" {
				show = len(le.Problems)
			}
			for i, problem := range le.Problems {
				if i == show {
					fmt.Fprintf(os.Stderr, "graalgo-tool: link: ... and %d more (is the standard library graalgo's fork? design §5.1)\n", len(le.Problems)-show)
					break
				}
				fmt.Fprintf(os.Stderr, "graalgo-tool: link: %s\n", problem)
			}
			os.Exit(2)
		}
		fatalf("link: %v", err)
	}
	b.Resolution = *res
	stub, err := os.ReadFile(stubPath())
	if err != nil {
		fatalf("link: launcher stub: %v", err)
	}
	if id := fl.values["buildid"]; id != "" {
		placeholder := []byte(bundle.BuildIDPlaceholder)
		if len(id) != len(placeholder) {
			fatalf("link: build ID is %d bytes, the stub reserves %d", len(id), len(placeholder))
		}
		if !bytes.Contains(stub, placeholder) {
			fatalf("link: launcher stub %s was not linked with the placeholder build ID", stubPath())
		}
		stub = bytes.ReplaceAll(stub, placeholder, []byte(id))
	}
	enc := bundle.Encode(b)
	file := append(append(stub, enc...), bundle.Trailer(int64(len(stub)), int64(len(enc)))...)
	if err := os.WriteFile(out, file, 0o755); err != nil {
		fatalf("link: %v", err)
	}
}

// applyX applies the link's -X settings to the packages' variable
// initializers (golink.ApplyX) and re-encodes the packages it changed.
// gc's verdict on a non-constant initializer is read from the package's gc
// object, which the archive keeps next to the IR.
func applyX(b *bundle.Bundle, files []*ir.File, xs []golink.XSetting, archives []string) {
	if len(xs) == 0 {
		return
	}
	changed, err := golink.ApplyX(files, xs, func(i int, symbol string) (bool, error) {
		obj, err := archive.Read(archives[i], "_go_.o")
		if err != nil {
			return false, fmt.Errorf("%s: %v", archives[i], err)
		}
		return golink.StaticData(obj, symbol)
	})
	if err != nil {
		var le *golink.Error
		if errors.As(err, &le) {
			// cmd/link reports every bad setting, then fails.
			for _, problem := range le.Problems {
				fmt.Fprintf(os.Stderr, "%s\n", problem)
			}
			os.Exit(2)
		}
		fatalf("link: %v", err)
	}
	for _, i := range changed {
		data, err := ir.Encode(files[i])
		if err != nil {
			fatalf("link: %s: %v", b.Packages[i].ImportPath, err)
		}
		b.Packages[i].IR = data
	}
}

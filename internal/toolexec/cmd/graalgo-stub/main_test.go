package main

import (
	"bytes"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"slices"
	"strconv"
	"strings"
	"syscall"
	"testing"
	"unsafe"

	"graalgo-toolexec/bundle"
)

const (
	sigusr1  = 1 << (syscall.SIGUSR1 - 1)
	sigterm  = 1 << (syscall.SIGTERM - 1)
	sigwinch = 1 << (syscall.SIGWINCH - 1)
)

// TestLaunchChain runs the launch chain as it is, stub -> graalgo-bundle-run
// -> java, with a stand-in for java that reports its arguments and the signals
// it was started with.
func TestLaunchChain(t *testing.T) {
	t.Parallel()
	dir, err := filepath.EvalSymlinks(t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	runner, err := filepath.Abs("../../../backend/graalgo-bundle-run")
	if err != nil {
		t.Fatal(err)
	}
	stub := filepath.Join(dir, "graalgo-stub")
	build := []string{"build", "-ldflags=-buildid=" + bundle.BuildIDPlaceholder, "-o", stub}
	// Set by test-toolexec under `gates.py run --cover` (as for graalgo-tool's
	// tests). A stub that execs writes no counters, one that fails does.
	coverDir := os.Getenv("GRAALGO_TOOL_COVERDIR")
	if coverDir != "" {
		build = append(build, "-cover", "-coverpkg=graalgo-toolexec/...")
	}
	if out, err := exec.Command("go", append(build, ".")...).CombinedOutput(); err != nil {
		t.Fatalf("go build: %v\n%s", err, out)
	}
	prog := filepath.Join(dir, "prog")
	write(t, prog, linked(t, stub, runner))
	write(t, filepath.Join(dir, "jvm/bin/java"), []byte("#!/bin/sh\nfor a; do echo \"arg $a\"; done\nexec cat /proc/self/status\n"))
	// An env as of coreutils before 8.31: the launch must not need more of it.
	write(t, filepath.Join(dir, "path/env"), []byte("#!/bin/sh\n"+
		"case \"$1\" in --block-signal*) echo \"env: unrecognized option '$1'\" >&2; exit 125 ;; esac\n"+
		"exec /usr/bin/env \"$@\"\n"))
	run := func(t *testing.T, argv ...string) launch {
		cmd := exec.Command(argv[0], argv[1:]...)
		cmd.Dir = dir
		cmd.Env = append(os.Environ(), "GRAALVM_HOME="+filepath.Join(dir, "jvm"), "GRAALGO_RUNNER=",
			"PATH="+filepath.Join(dir, "path")+":"+os.Getenv("PATH"), "GOCOVERDIR="+coverDir)
		return startBlocking(t, cmd, sigusr1|sigterm)
	}
	// checkOwn checks a JVM that runs Go programs as its process.
	checkOwn := func(t *testing.T, l launch, tail ...string) {
		t.Helper()
		if l.exit != 0 {
			t.Fatalf("exit %d: %s", l.exit, l.stderr)
		}
		if !slices.Contains(l.args, "-Xrs") {
			t.Errorf("no -Xrs: %q", l.args)
		}
		// The stub passes the mask it was started with, as gc's runtime
		// leaves it: SIGUSR1 stays blocked, SIGTERM does not.
		started := ""
		for _, a := range l.args {
			if v, ok := strings.CutPrefix(a, "-Dgraalgo.signals.blocked="); ok {
				started = v
			}
		}
		mask, err := strconv.ParseUint(started, 16, 64)
		if err != nil || mask&sigusr1 == 0 || mask&sigterm != 0 {
			t.Errorf("started mask %q (%v)", started, err)
		}
		if got, want := l.status["SigBlk"], blockedSignals|mask; got != want {
			t.Errorf("the JVM blocks %x, want %x", got, want)
		}
		if len(l.args) < len(tail) || !slices.Equal(l.args[len(l.args)-len(tail):], tail) {
			t.Errorf("arguments %q, want them to end in %q", l.args, tail)
		}
	}

	write(t, filepath.Join(dir, "manifest"), []byte("1\t"+dir+"\t./prog\t/dev/null\n"))
	// A program with capabilities, on a copy of the runner whose installation
	// has a guest language (ADR-0026 §2).
	inst := filepath.Join(dir, "inst/graalgo-bundle-run")
	if data, err := os.ReadFile(runner); err != nil {
		t.Fatal(err)
	} else {
		write(t, inst, data)
	}
	write(t, filepath.Join(dir, "inst/truffle/lib/guest/js/js-language.jar"), nil)
	write(t, filepath.Join(dir, "inst/truffle/lib/guest/empty/README"), nil)
	polyglotProg := filepath.Join(dir, "polyglot-prog")
	write(t, polyglotProg, linkedWith(t, stub, inst, []string{"java", "polyglot"}))
	javaProg := filepath.Join(dir, "java-prog")
	write(t, javaProg, linkedWith(t, stub, inst, []string{"java"}))
	write(t, filepath.Join(dir, "empty"), nil)
	// A relative path that bash's exec would read as an option.
	write(t, filepath.Join(dir, "-out/prog"), linked(t, stub, runner))

	for name, tc := range map[string]struct {
		argv, tail []string
	}{
		"linked program": {[]string{prog, "a", "--batch"},
			[]string{"graalgo.launcher.BundleMain", prog, prog, "a", "--batch"}},
		"runner with a program": {[]string{runner, prog, "invoked-as", "a"},
			[]string{"graalgo.launcher.BundleMain", prog, "invoked-as", "a"}},
		"runner with a dashed path": {[]string{runner, "-out/prog", "invoked-as"},
			[]string{"graalgo.launcher.BundleMain", "-out/prog", "invoked-as"}},
		"runner with a batch": {[]string{runner, "--batch", filepath.Join(dir, "manifest"), "results"},
			[]string{"graalgo.launcher.BundleBatchMain", filepath.Join(dir, "manifest"), "results"}},
		"program with polyglot": {[]string{polyglotProg, "a"},
			[]string{"-cp", "<cp>", "graalgo.launcher.BundleMain", polyglotProg, polyglotProg, "a"}},
		"program with java only": {[]string{javaProg, "a"},
			[]string{"-cp", "<cp>", "graalgo.launcher.BundleMain", javaProg, javaProg, "a"}},
	} {
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			l := run(t, tc.argv...)
			// The guest jars and the guest list come with `polyglot` only; a
			// program without it starts exactly as before.
			guestJar := filepath.Join(dir, "inst/truffle/lib/guest/js/js-language.jar")
			var cp string
			for i, a := range l.args {
				if a == "-cp" && i+1 < len(l.args) {
					cp = l.args[i+1]
					l.args[i+1] = "<cp>"
				}
			}
			polyglot := name == "program with polyglot"
			if strings.Contains(cp, guestJar) != polyglot || slices.Contains(l.args, "-Dgraalgo.guests=js") != polyglot ||
				(!polyglot && slices.ContainsFunc(l.args, func(a string) bool { return strings.HasPrefix(a, "-Dgraalgo.guests") })) {
				t.Errorf("class path %q, arguments %q", cp, l.args)
			}
			if !strings.HasPrefix(name, "program with") {
				tc.tail = append([]string{"-cp", "<cp>"}, tc.tail...)
			}
			checkOwn(t, l, tc.tail...)
		})
	}
	t.Run("embedding host", func(t *testing.T) {
		t.Parallel()
		l := run(t, runner, "--host", "extra", "Main", "a")
		if l.exit != 0 || slices.Contains(l.args, "-Xrs") || l.status["SigBlk"]&sigwinch != 0 {
			t.Errorf("exit %d, blocks %x, arguments %q: %s", l.exit, l.status["SigBlk"], l.args, l.stderr)
		}
	})
	// No JVM starts: with no program there is no stub to block the signals,
	// and a stub that does not know its name must not be run again and again.
	for name, tc := range map[string]struct {
		argv []string
		want string
	}{
		"runner alone":       {[]string{runner}, "usage:"},
		"an empty batch":     {[]string{runner, "--batch", filepath.Join(dir, "empty"), "results"}, "usage:"},
		"a stub of another":  {[]string{runner, prog, jvmStubName, "java"}, "rebuild it"},
		"capabilities alone": {[]string{runner, "--capabilities"}, "usage:"},
	} {
		t.Run(name, func(t *testing.T) {
			t.Parallel()
			l := run(t, tc.argv...)
			if l.exit != 2 || len(l.args) != 0 || !strings.Contains(l.stderr, tc.want) {
				t.Errorf("exit %d, arguments %q: %s", l.exit, l.args, l.stderr)
			}
		})
	}
	t.Run("no JVM", func(t *testing.T) {
		t.Parallel()
		cmd := exec.Command(prog)
		cmd.Env = append(os.Environ(), "GRAALVM_HOME="+filepath.Join(dir, "no-jvm"), "GRAALGO_RUNNER=",
			"GOCOVERDIR="+coverDir)
		// 127 is what the gates take for infrastructure (test/lib/infra.sh).
		if l := startBlocking(t, cmd, 0); l.exit != 127 || !strings.Contains(l.stderr, "no-jvm/bin/java") {
			t.Errorf("exit %d: %s", l.exit, l.stderr)
		}
	})
}

// linked is stub with a bundle appended, as graalgo-tool link writes it.
func linked(t *testing.T, stub, runner string) []byte {
	t.Helper()
	return linkedWith(t, stub, runner, nil)
}

// linkedWith is linked, the bundle recording capabilities.
func linkedWith(t *testing.T, stub, runner string, capabilities []string) []byte {
	t.Helper()
	front, err := os.ReadFile(stub)
	if err != nil {
		t.Fatal(err)
	}
	enc := bundle.Encode(&bundle.Bundle{Runner: runner, Main: "main", Resolution: bundle.Resolution{Capabilities: capabilities}})
	return append(append(front, enc...), bundle.Trailer(int64(len(front)), int64(len(enc)))...)
}

func write(t *testing.T, path string, data []byte) {
	t.Helper()
	if err := os.MkdirAll(filepath.Dir(path), 0o755); err != nil {
		t.Fatal(err)
	}
	if err := os.WriteFile(path, data, 0o755); err != nil {
		t.Fatal(err)
	}
}

// launch is what the stand-in java reported.
type launch struct {
	exit   int
	args   []string
	status map[string]uint64 // the signal sets of its /proc status
	stderr string
}

// startBlocking runs cmd with the signals of set blocked at its start.
func startBlocking(t *testing.T, cmd *exec.Cmd, set uint64) launch {
	t.Helper()
	var stdout, stderr bytes.Buffer
	cmd.Stdout, cmd.Stderr = &stdout, &stderr
	// A child starts with the mask of the thread that forked it.
	runtime.LockOSThread()
	var old uint64
	sigprocmask(t, 0 /* SIG_BLOCK */, &set, &old)
	err := cmd.Start()
	sigprocmask(t, 2 /* SIG_SETMASK */, &old, nil)
	runtime.UnlockOSThread()
	if err != nil {
		t.Fatal(err)
	}
	err = cmd.Wait()
	l := launch{exit: cmd.ProcessState.ExitCode(), status: map[string]uint64{}, stderr: stderr.String()}
	if _, ok := err.(*exec.ExitError); err != nil && !ok {
		t.Fatal(err)
	}
	for line := range strings.Lines(stdout.String()) {
		line = strings.TrimSuffix(line, "\n")
		if a, ok := strings.CutPrefix(line, "arg "); ok {
			l.args = append(l.args, a)
			continue
		}
		if key, value, ok := strings.Cut(line, ":\t"); ok && (strings.HasPrefix(key, "Sig") || key == "ShdPnd") {
			if v, err := strconv.ParseUint(value, 16, 64); err == nil {
				l.status[key] = v
			}
		}
	}
	return l
}

func sigprocmask(t *testing.T, how int, set, old *uint64) {
	if _, _, errno := syscall.RawSyscall6(syscall.SYS_RT_SIGPROCMASK, uintptr(how), uintptr(unsafe.Pointer(set)),
		uintptr(unsafe.Pointer(old)), 8, 0, 0); errno != 0 {
		t.Error(errno)
	}
}

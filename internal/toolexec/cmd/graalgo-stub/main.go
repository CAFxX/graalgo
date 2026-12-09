// Command graalgo-stub is the launcher stub that the -toolexec link
// wrapper copies to the front of every linked program. At run time it
// finds the program bundle appended to its own executable and hands the
// executable to the graalgo runner, forwarding arguments, environment,
// standard streams and (because it execs) the exit status.
//
// The runner comes back to start the JVM: run under the name jvmStubName, as
// `JAVA ARGS...`, the stub blocks the program's signals and execs the JVM with
// the flags that go with that block. It cannot be done before the runner,
// which is a bash script: bash unblocks SIGCHLD at its start.
//
// It must be linked with -ldflags=-buildid=<bundle.BuildIDPlaceholder>;
// see docs/arch/toolexec-design.md §2.4.
package main

import (
	"fmt"
	"os"
	"runtime"
	"strings"
	"syscall"
	"unsafe"

	"graalgo-toolexec/bundle"
)

// jvmStubName is the argv[0] graalgo-bundle-run runs a linked program by to
// have it start the JVM.
const jvmStubName = "graalgo-stub:jvm"

// blockedSignals are the signals (bit s-1) the runtime takes with sigwaitinfo,
// so every thread of the JVM must start with them blocked:
// graalgo.syscall.Signals.LAUNCHER_BLOCKED, which SignalsTest holds this to
// and which says why each of the others is left out.
const blockedSignals uint64 = 0xdffffffc7bcbfa27

func main() {
	if len(os.Args) > 1 && os.Args[0] == jvmStubName {
		err := execJVM(os.Args[1], os.Args[2:])
		fmt.Fprintf(os.Stderr, "graalgo: %s: %v\n", os.Args[1], err)
		os.Exit(127) // as a shell: the command could not be run
	}
	exe, err := os.Executable()
	if err != nil {
		fatal(err)
	}
	b, err := bundle.ReadFile(exe)
	if err != nil {
		fatal(err)
	}
	runner := os.Getenv("GRAALGO_RUNNER")
	if runner == "" {
		runner = b.Runner
	}
	if runner == "" {
		fatal(fmt.Errorf("no runner recorded at link time; set GRAALGO_RUNNER"))
	}
	// The runner receives the executable (it locates the bundle through
	// the trailer) followed by the program's own argv, argv[0] as this
	// process was invoked included: os.Args of the Go program. A program
	// whose bundle records capabilities (ADR-0026 §2) has them named first:
	// the class path is fixed at the JVM's start, so the runner adds the
	// guest jars for `polyglot`. Without capabilities the argv is as it was.
	argv := []string{runner}
	if caps := b.Resolution.Capabilities; len(caps) > 0 {
		argv = append(argv, "--capabilities", strings.Join(caps, ","))
	}
	argv = append(append(argv, exe), os.Args...)
	fatal(syscall.Exec(runner, argv, os.Environ()))
}

// execJVM replaces this process with the JVM at java as one that runs a Go
// program as its process: blockedSignals blocked, -Xrs (HotSpot keeps no
// handler for SIGQUIT, SIGHUP, SIGINT and SIGTERM), and the mask this process
// had until then: the one the program was started with, less the signals gc's
// runtime unblocks (and SIGCHLD, which bash does), as a gc program keeps it.
// With -Xrs HotSpot would start its
// attach listener with the JVM, a socket in /tmp that a death by signal leaves
// behind: off, as gc has none (-XX:-DisableAttachMechanism among args turns
// jcmd back on). It returns only on failure.
func execJVM(java string, args []string) error {
	// execve keeps the mask of the thread that calls it. A signal sent before
	// then may still reach another thread of this process and act on it as on
	// any Go program that has not asked for it.
	runtime.LockOSThread()
	const sigBlock = 0
	set, started := blockedSignals, uint64(0)
	if _, _, errno := syscall.RawSyscall6(syscall.SYS_RT_SIGPROCMASK, sigBlock, uintptr(unsafe.Pointer(&set)),
		uintptr(unsafe.Pointer(&started)), unsafe.Sizeof(set), 0, 0); errno != 0 {
		return fmt.Errorf("blocking the program's signals: %w", errno)
	}
	argv := append([]string{java, "-Xrs", "-XX:+DisableAttachMechanism",
		fmt.Sprintf("-Dgraalgo.signals.blocked=%x", started)}, args...)
	return syscall.Exec(java, argv, os.Environ())
}

func fatal(err error) {
	fmt.Fprintf(os.Stderr, "graalgo: %v\n", err)
	os.Exit(2)
}

// sys_signal.go — os/signal: Notify for a signal sent to self, Ignore,
// Reset, NotifyContext. A server's graceful shutdown path. And a program that
// executes itself (os.Executable) under nohup's ignored SIGHUP: the signal
// counts as ignored until asked for and is ignored again once let go. A signal
// nobody asked for is dropped where gc drops it (SIGUSR1), and a SIGTERM let go
// again by Stop ends the program. Which signals a child process inherits as
// ignored after each of Notify, Stop, Ignore and Reset, from a parent started
// with ignores and from one without. Every signal a program can take is handed
// over when sent with kill, SIGUSR2 under a flight recording included (the JVM's
// sampler must not suspend with it), and SIGPIPE asked for or ignored turns a
// broken stdout into an error. The SIGPIPE and SIGXFSZ a failed write raises
// are handed over too. SIGQUIT is the program's like any other: asked for, it
// is handed over; nobody asking, it ends the program with gc's report and
// status 2. A keyboard stop nobody asked for stops the process; once asked for
// and let go, it is dropped. A program started with signals blocked keeps
// those gc keeps blocked until asked for, and its children start so. A
// background job that reads its terminal or sets its modes is stopped.
package main

import (
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"
	"unsafe"
)

func child() {
	fmt.Println("child: inherited", signal.Ignored(syscall.SIGHUP), signal.Ignored(syscall.SIGINT))
	c := make(chan os.Signal, 1)
	signal.Notify(c, syscall.SIGHUP)
	fmt.Println("child: notified", signal.Ignored(syscall.SIGHUP))
	syscall.Kill(syscall.Getpid(), syscall.SIGHUP)
	fmt.Println("child: got", <-c)
	signal.Stop(c)
	fmt.Println("child: stopped", signal.Ignored(syscall.SIGHUP))
	syscall.Kill(syscall.Getpid(), syscall.SIGHUP) // ignored again: the child survives it
	signal.Reset(syscall.SIGHUP)
	fmt.Println("child: survived", signal.Ignored(syscall.SIGHUP))
	dispositions()
}

// childStatus is a signal set of a process spawned now: SigIgn, those it starts
// with ignored, or SigBlk, those it starts with blocked.
func childStatus(field string) uint64 {
	out, err := exec.Command("/bin/cat", "/proc/self/status").Output()
	_, rest, found := strings.Cut(string(out), field+":")
	line, _, _ := strings.Cut(rest, "\n")
	set, perr := strconv.ParseUint(strings.TrimSpace(line), 16, 64)
	if err != nil || !found || perr != nil {
		panic(fmt.Sprint(field, " of a child: ", err, found, perr))
	}
	return set
}

// dispositions walks signals of every class through Notify, Stop, Ignore and
// Reset, printing after each step what Ignored reports and what a child gets.
// SIGBUS, SIGPROF and SIGKILL are ones Ignore leaves alone. SIGBUS, which
// graalgo's JVM keeps from Notify, SIGTTIN, which it leaves to the kernel, and
// SIGKILL are only ever ignored.
func dispositions() {
	notified := []os.Signal{syscall.SIGHUP, syscall.SIGINT, syscall.SIGQUIT, syscall.SIGUSR1, syscall.SIGUSR2,
		syscall.SIGPIPE, syscall.SIGTERM, syscall.SIGCONT, syscall.SIGTSTP, syscall.SIGPROF, syscall.Signal(40)}
	all := append([]os.Signal{syscall.SIGBUS, syscall.SIGKILL, syscall.SIGTTIN}, notified...)
	c := make(chan os.Signal, 1)
	show := func(step string) {
		child := childStatus("SigIgn")
		fmt.Print(step, ":")
		for _, s := range all {
			n := s.(syscall.Signal)
			fmt.Printf(" %d=%d/%t", int(n), child>>(n-1)&1, signal.Ignored(s))
		}
		fmt.Println()
	}
	show("start")
	for _, step := range strings.Fields("notify stop ignore reset notify reset ignore notify stop") {
		switch step {
		case "notify":
			signal.Notify(c, notified...)
		case "stop":
			signal.Stop(c)
		case "ignore":
			signal.Ignore(all...)
		case "reset":
			signal.Reset(all...)
		}
		show(step)
	}
}

// received is the number of the signal c is handed (a lost one hangs the run:
// the harness's timeout bounds it).
func received(c chan os.Signal) int {
	return int((<-c).(syscall.Signal))
}

// delivered sends each signal a program can take to itself: asked for, it is
// handed over; ignored, it does nothing. SIGPROF is never handed over (gc's
// runtime keeps it for its profiler). SIGTRAP is graalgo's JVM's, as SIGBUS is
// (docs/arch/limitations.md).
func delivered() {
	fmt.Print("delivered:")
	for _, s := range []syscall.Signal{syscall.SIGHUP, syscall.SIGQUIT, syscall.SIGABRT,
		syscall.SIGUSR1, syscall.SIGUSR2, syscall.SIGPIPE, syscall.SIGALRM, syscall.SIGTERM, syscall.SIGSTKFLT,
		syscall.SIGCHLD, syscall.SIGCONT, syscall.SIGTSTP, syscall.SIGURG, syscall.SIGXCPU, syscall.SIGXFSZ,
		syscall.SIGVTALRM, syscall.SIGWINCH, syscall.SIGIO, syscall.SIGPWR, syscall.SIGSYS, syscall.Signal(40),
		syscall.Signal(64)} {
		c := make(chan os.Signal, 1)
		signal.Notify(c, s)
		syscall.Kill(syscall.Getpid(), s)
		fmt.Print(" ", received(c))
		signal.Stop(c)
		if s != syscall.SIGCHLD { // ignoring it would also give up waiting for children
			signal.Ignore(s)
			syscall.Kill(syscall.Getpid(), s)
			signal.Reset(s)
		}
	}
	prof, usr1 := make(chan os.Signal, 1), make(chan os.Signal, 1)
	signal.Notify(prof, syscall.SIGPROF)
	syscall.Kill(syscall.Getpid(), syscall.SIGPROF)
	signal.Notify(usr1, syscall.SIGUSR1)
	syscall.Kill(syscall.Getpid(), syscall.SIGUSR1)
	received(usr1) // a SIGPROF sent before it would have arrived by now
	signal.Stop(prof)
	fmt.Println(" SIGPROF", len(prof))
}

// profiled runs under a flight recording: its sampler suspends threads while
// the program holds SIGUSR2, which must see none of that. It ends by a SIGINT
// nobody ever asked for (delivered leaves it alone), and the recording survives
// that.
func profiled() {
	delivered()
	c := make(chan os.Signal, 1)
	signal.Notify(c, syscall.SIGUSR2)
	var keep [][]byte
	for start := time.Now(); time.Since(start) < 500*time.Millisecond; { // gives the sampler periods to hit
		keep = append(keep[:0], make([]byte, 4096))
	}
	signal.Stop(c)
	fmt.Println("profiled: unsent SIGUSR2", len(c), len(keep))
	syscall.Kill(syscall.Getpid(), syscall.SIGINT)
	time.Sleep(time.Hour) // the harness's timeout bounds a failure
	fmt.Println("profiled: outlived SIGINT")
}

// brokenPipe has a standard output nobody reads. It ends by a SIGABRT nobody
// asked for, with status 2.
func brokenPipe() {
	c := make(chan os.Signal, 1)
	signal.Notify(c, syscall.SIGPIPE)
	_, err := os.Stdout.WriteString("lost\n")
	fmt.Fprintln(os.Stderr, "pipe: asked for,", err, received(c))
	signal.Stop(c)
	signal.Ignore(syscall.SIGPIPE)
	_, err = os.Stdout.WriteString("lost\n")
	fmt.Fprintln(os.Stderr, "pipe: ignored,", err)
	syscall.Kill(syscall.Getpid(), syscall.SIGABRT)
	time.Sleep(time.Hour) // the harness's timeout bounds a failure
	fmt.Fprintln(os.Stderr, "pipe: outlived SIGABRT")
}

// stopped asks for SIGTERM and lets it go again.
func stopped() {
	for _, s := range []syscall.Signal{syscall.SIGUSR1, syscall.SIGUSR2, syscall.SIGPIPE, syscall.SIGALRM,
		syscall.SIGCHLD, syscall.SIGURG, syscall.SIGXCPU, syscall.SIGXFSZ, syscall.SIGVTALRM, syscall.SIGPROF,
		syscall.SIGWINCH, syscall.SIGIO, syscall.SIGPWR, syscall.Signal(40), syscall.Signal(62)} {
		syscall.Kill(syscall.Getpid(), s) // nobody asked: dropped
	}
	fmt.Println("stopped: survived the unasked")
	c := make(chan os.Signal, 1)
	signal.Ignore(syscall.SIGINT)
	signal.Notify(c, syscall.SIGINT) // asking overrides the program's own Ignore
	fmt.Println("stopped: asked again", signal.Ignored(syscall.SIGINT))
	syscall.Kill(syscall.Getpid(), syscall.SIGINT)
	fmt.Println("stopped: got", <-c)
	signal.Stop(c)
	signal.Notify(c, syscall.SIGTERM)
	syscall.Kill(syscall.Getpid(), syscall.SIGTERM)
	fmt.Println("stopped: got", <-c)
	signal.Stop(c)
	syscall.Kill(syscall.Getpid(), syscall.SIGTERM) // ends the process
	time.Sleep(time.Hour)                           // the harness's timeout bounds a failure
	fmt.Println("stopped: outlived SIGTERM")
}

// selfExec runs this program again, with signals ignored as nohup (SIGHUP) and
// a shell's `&` (SIGINT, SIGQUIT) leave them and more, then as it is.
func selfExec() {
	exe, err := os.Executable()
	st, serr := os.Stat(exe)
	fmt.Println("executable", filepath.Base(exe), filepath.IsAbs(exe), err, serr == nil && st.Mode().IsRegular())
	dir, err := os.MkdirTemp("", "sys_signal")
	if err != nil {
		panic(err)
	}
	defer os.RemoveAll(dir)
	// recorded runs cmd under a flight recording of graalgo's JVM (gc reads no
	// such variable) and reports that one which was written survived the end.
	recorded := func(name string, cmd *exec.Cmd) {
		recording := filepath.Join(dir, name+".jfr")
		cmd.Env = append(os.Environ(), "GRAALGO_JAVA_OPTS="+os.Getenv("GRAALGO_JAVA_OPTS")+
			" -Xlog:jfr*=off -XX:StartFlightRecording=settings=profile,filename="+recording)
		out, err := cmd.CombinedOutput()
		fmt.Print(string(out))
		fmt.Println("self exec", err)
		st, serr := os.Stat(recording)
		fmt.Println("recording kept", errors.Is(serr, os.ErrNotExist) || serr == nil && st.Size() > 0)
	}
	// One that ends by returning, one by a signal.
	recorded("child", exec.Command("/bin/sh", "-c", `trap '' HUP INT QUIT USR1 PIPE TERM CONT TSTP; exec "$0" child`, exe))
	out, err := exec.Command(exe, "stopped").CombinedOutput()
	fmt.Print(string(out))
	fmt.Println("self exec", err)
	recorded("profiled", exec.Command(exe, "profiled"))

	r, w, err := os.Pipe()
	if err != nil {
		panic(err)
	}
	r.Close()
	var report strings.Builder
	cmd := exec.Command(exe, "pipe")
	cmd.Stdout, cmd.Stderr = w, &report
	err = cmd.Run()
	w.Close()
	said, _, crashed := strings.Cut(report.String(), "SIGABRT: abort") // then gc's goroutine dump
	fmt.Print(said)
	fmt.Println("pipe: ended", crashed, err)

	out, err = exec.Command(exe, "quit").CombinedOutput()
	said, dump, crashed := strings.Cut(string(out), "SIGQUIT: quit\n")
	fmt.Print(said)
	fmt.Println("quit: ended", crashed, strings.Contains(dump, "\ngoroutine 1 "), err)
	keyboardStop(exe)
	out, err = exec.Command("env", "--block-signal=USR1,PIPE,TERM,CONT,TSTP", exe, "masked").CombinedOutput()
	fmt.Print(string(out))
	fmt.Println("masked: ended", err)
	backgroundTerminal(exe)
}

// masked starts with SIGUSR1, SIGPIPE, SIGTERM, SIGCONT and SIGTSTP blocked: a
// child starts so too but for SIGTERM, which gc unblocks. A held signal waits
// for being asked for, then takes the disposition it had while it waited:
// handed over, or dropped if ignored or (SIGCONT) gc had no handler for it. A
// SIGCONT drops a waiting SIGTSTP, and a SIGPIPE the kernel sends the writing
// thread stays there; a write to standard output hands one over anyway (os's
// epipecheck).
func masked() {
	fmt.Printf("masked: child blocks %x\n", childStatus("SigBlk"))
	// SIGWINCH, unblocked and above the others, is taken after any sent
	// before it: received, those are held, or were dropped.
	winch := make(chan os.Signal, 1)
	signal.Notify(winch, syscall.SIGWINCH)
	settled := func() {
		syscall.Kill(syscall.Getpid(), syscall.SIGWINCH)
		received(winch)
	}
	taken := func(c chan os.Signal) int {
		n := len(c)
		if n > 0 {
			<-c
		}
		return n
	}
	usr1 := make(chan os.Signal, 1)
	held := func() int {
		syscall.Kill(syscall.Getpid(), syscall.SIGUSR1)
		settled()
		signal.Notify(usr1, syscall.SIGUSR1)
		settled() // asked for, a held SIGUSR1 is handed over before it
		return taken(usr1)
	}
	fmt.Println("masked: held", held())
	signal.Ignore(syscall.SIGUSR1)
	fmt.Println("masked: held while ignored", held())

	tstp, cont := make(chan os.Signal, 1), make(chan os.Signal, 1)
	syscall.Kill(syscall.Getpid(), syscall.SIGTSTP)
	syscall.Kill(syscall.Getpid(), syscall.SIGCONT)
	settled()
	signal.Notify(tstp, syscall.SIGTSTP)
	signal.Notify(cont, syscall.SIGCONT)
	settled()
	fmt.Println("masked: held stop and continue", taken(tstp), taken(cont))

	pipe := make(chan os.Signal, 1)
	signal.Notify(pipe, syscall.SIGPIPE)
	r, w, err := os.Pipe()
	if err != nil {
		panic(err)
	}
	r.Close()
	_, err = w.Write([]byte("lost"))
	settled()
	fmt.Println("masked: broken pipe", errors.Is(err, syscall.EPIPE), taken(pipe))
	// A broken standard output hands an asked-for SIGPIPE over anyway (os's
	// epipecheck).
	stdout, err := syscall.Dup(1)
	if err != nil {
		panic(err)
	}
	if err := syscall.Dup2(int(w.Fd()), 1); err != nil {
		panic(err)
	}
	_, err = os.Stdout.Write([]byte("lost"))
	if err := syscall.Dup2(stdout, 1); err != nil {
		panic(err)
	}
	syscall.Close(stdout)
	w.Close()
	settled()
	fmt.Println("masked: broken stdout", errors.Is(err, syscall.EPIPE), taken(pipe))
}

// backgroundTerminal runs ttyJob in a session of its own whose controlling
// terminal is a pseudo-terminal, which script(1) makes.
func backgroundTerminal(exe string) {
	report, err := os.CreateTemp("", "sys_signal")
	if err != nil {
		panic(err)
	}
	defer os.Remove(report.Name())
	report.Close()
	cmd := exec.Command("script", "-qec", exe+" ttyjob "+report.Name(), "/dev/null")
	cmd.Env = append(os.Environ(), "SHELL=/bin/sh") // script(1) runs the command with it
	err = cmd.Run()
	got, rerr := os.ReadFile(report.Name())
	fmt.Print(string(got))
	fmt.Println("tty: ended", err, rerr)
}

// ttyJob starts two jobs in the background of its terminal: one reads it, one
// sets its modes. Neither asked for SIGTTIN or SIGTTOU, so the kernel stops
// them. Its report goes to a file: the terminal would rewrite line ends.
func ttyJob(report string) {
	f, err := os.Create(report)
	if err != nil {
		panic(err)
	}
	defer f.Close()
	exe, err := os.Executable()
	if err != nil {
		panic(err)
	}
	var jobs []*os.Process
	for _, mode := range []string{"ttyread", "ttymodes"} {
		p, err := os.StartProcess(exe, []string{exe, mode}, &os.ProcAttr{
			Files: []*os.File{os.Stdin, os.Stdout, os.Stderr}, Sys: &syscall.SysProcAttr{Setpgid: true}})
		if err != nil {
			panic(err)
		}
		jobs = append(jobs, p)
	}
	for _, p := range jobs {
		var ws syscall.WaitStatus
		if _, err := syscall.Wait4(p.Pid, &ws, syscall.WUNTRACED, nil); err != nil {
			panic(err)
		}
		if !ws.Stopped() {
			fmt.Fprintln(f, "tty: a job exited", ws.ExitStatus())
			continue
		}
		fmt.Fprintln(f, "tty: a job stopped by", int(ws.StopSignal()))
		p.Kill()
		p.Wait()
	}
}

// terminalModes sets its terminal's modes to what they are.
func terminalModes() {
	var t syscall.Termios
	if _, _, e := syscall.Syscall(syscall.SYS_IOCTL, 0, syscall.TCGETS, uintptr(unsafe.Pointer(&t))); e != 0 {
		os.Exit(4)
	}
	if _, _, e := syscall.Syscall(syscall.SYS_IOCTL, 0, syscall.TCSETS, uintptr(unsafe.Pointer(&t))); e != 0 {
		os.Exit(5)
	}
}

// fileTooLarge writes past a file size limit: the SIGXFSZ the kernel sends
// the writing thread is handed over when asked for, and dropped once let go;
// the write fails either way.
func fileTooLarge() {
	f, err := os.CreateTemp("", "sys_signal")
	if err != nil {
		panic(err)
	}
	defer os.Remove(f.Name())
	defer f.Close()
	var limit syscall.Rlimit
	if err := syscall.Getrlimit(syscall.RLIMIT_FSIZE, &limit); err != nil {
		panic(err)
	}
	defer syscall.Setrlimit(syscall.RLIMIT_FSIZE, &limit)
	if err := syscall.Setrlimit(syscall.RLIMIT_FSIZE, &syscall.Rlimit{Cur: 4096, Max: limit.Max}); err != nil {
		panic(err)
	}
	c := make(chan os.Signal, 1)
	signal.Notify(c, syscall.SIGXFSZ)
	_, err = f.Write(make([]byte, 8192))
	fmt.Println("xfsz: asked for,", errors.Is(err, syscall.EFBIG), received(c))
	signal.Stop(c)
	_, err = f.Write(make([]byte, 1))
	fmt.Println("xfsz: let go,", errors.Is(err, syscall.EFBIG))
}

// quit takes a SIGQUIT it asked for, then lets it go: the next one ends the
// program with gc's report, which lists the goroutines.
func quit() {
	c := make(chan os.Signal, 1)
	signal.Notify(c, syscall.SIGQUIT)
	syscall.Kill(syscall.Getpid(), syscall.SIGQUIT)
	fmt.Println("quit: got", <-c)
	signal.Stop(c)
	syscall.Kill(syscall.Getpid(), syscall.SIGQUIT)
	time.Sleep(time.Hour) // the harness's timeout bounds a failure
	fmt.Println("quit: outlived SIGQUIT")
}

// keyboardStop runs tstp in a process group of its own (an orphaned one would
// not stop) and continues it whenever it stops.
func keyboardStop(exe string) {
	// The child's standard input ends when this process does: a child in its
	// own process group outlives a parent the harness's timeout kills.
	r, w, err := os.Pipe()
	if err != nil {
		panic(err)
	}
	defer w.Close()
	p, err := os.StartProcess(exe, []string{exe, "tstp"}, &os.ProcAttr{
		Files: []*os.File{r, nil, os.Stderr}, Sys: &syscall.SysProcAttr{Setpgid: true}})
	r.Close()
	if err != nil {
		panic(err)
	}
	for {
		var ws syscall.WaitStatus
		if _, err := syscall.Wait4(p.Pid, &ws, syscall.WUNTRACED, nil); err != nil {
			panic(err)
		}
		if !ws.Stopped() {
			fmt.Println("tstp: exited", ws.ExitStatus())
			return
		}
		fmt.Println("tstp: stopped by", int(ws.StopSignal()))
		syscall.Kill(p.Pid, syscall.SIGCONT)
	}
}

// tstp sends itself a SIGTSTP nobody asked for, which stops it until the
// parent continues it; then one asked for and let go again, which is dropped
// (a SIGWINCH sent after it is taken after it). It gives up if the parent
// ends first: the kernel drops a SIGTSTP to an orphaned process group.
func tstp() {
	go func() {
		io.Copy(io.Discard, os.Stdin)
		fmt.Fprintln(os.Stderr, "tstp: parent gone")
		os.Exit(3)
	}()
	cont, winch := make(chan os.Signal, 1), make(chan os.Signal, 1)
	signal.Notify(cont, syscall.SIGCONT)
	syscall.Kill(syscall.Getpid(), syscall.SIGTSTP)
	<-cont
	c := make(chan os.Signal, 1)
	signal.Notify(c, syscall.SIGTSTP)
	signal.Stop(c)
	signal.Notify(winch, syscall.SIGWINCH)
	syscall.Kill(syscall.Getpid(), syscall.SIGTSTP)
	syscall.Kill(syscall.Getpid(), syscall.SIGWINCH)
	<-winch
}

func main() {
	if len(os.Args) > 1 {
		switch os.Args[1] {
		case "child":
			child()
		case "stopped":
			stopped()
		case "profiled":
			profiled()
		case "pipe":
			brokenPipe()
		case "quit":
			quit()
		case "tstp":
			tstp()
		case "masked":
			masked()
		case "ttyjob":
			ttyJob(os.Args[2])
		case "ttyread":
			os.Stdin.Read(make([]byte, 1))
			os.Exit(3)
		case "ttymodes":
			terminalModes()
			os.Exit(3)
		}
		return
	}
	_, set := os.LookupEnv("_JAVA_SR_SIGNUM") // the launcher's, not the program's
	fmt.Println("launcher variable", set)
	selfExec()
	c := make(chan os.Signal, 1)
	signal.Notify(c, syscall.SIGUSR1)
	syscall.Kill(syscall.Getpid(), syscall.SIGUSR1)
	fmt.Println("got", <-c)
	signal.Stop(c)

	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM)
	syscall.Kill(syscall.Getpid(), syscall.SIGTERM)
	<-ctx.Done()
	fmt.Println("ctx", ctx.Err())
	stop()
	fileTooLarge()

	signal.Ignore(syscall.SIGUSR2)
	fmt.Println("ignored", signal.Ignored(syscall.SIGUSR2))
	syscall.Kill(syscall.Getpid(), syscall.SIGUSR2)
	signal.Reset(syscall.SIGUSR2)
	dispositions() // last: it leaves signals ignored
	fmt.Println("done")
}

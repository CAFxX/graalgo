// sys_signal.go — os/signal: Notify for a signal sent to self, Ignore,
// Reset, NotifyContext. A server's graceful shutdown path. And a program that
// executes itself (os.Executable) under nohup's ignored SIGHUP: the signal
// counts as ignored until asked for and is ignored again once let go. A signal
// nobody asked for is dropped where gc drops it (SIGUSR1), and a SIGTERM let go
// again by Stop ends the program. Which signals a child process inherits as
// ignored after each of Notify, Stop, Ignore and Reset, from a parent started
// with ignores and from one without.
package main

import (
	"context"
	"fmt"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"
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

// childIgnores is the set of signals a process spawned now starts with ignored.
func childIgnores() uint64 {
	out, err := exec.Command("/bin/cat", "/proc/self/status").Output()
	_, rest, found := strings.Cut(string(out), "SigIgn:")
	line, _, _ := strings.Cut(rest, "\n")
	set, perr := strconv.ParseUint(strings.TrimSpace(line), 16, 64)
	if err != nil || !found || perr != nil {
		panic(fmt.Sprint("SigIgn of a child: ", err, found, perr))
	}
	return set
}

// dispositions walks signals of every class through Notify, Stop, Ignore and
// Reset, printing after each step what Ignored reports and what a child gets.
// SIGBUS and SIGKILL are ones Ignore leaves alone. SIGQUIT, which graalgo's JVM
// keeps from Notify, SIGKILL and a real-time signal are only ever ignored.
func dispositions() {
	notified := []os.Signal{syscall.SIGHUP, syscall.SIGINT, syscall.SIGBUS, syscall.SIGUSR1,
		syscall.SIGUSR2, syscall.SIGPIPE, syscall.SIGTERM, syscall.SIGCONT, syscall.SIGTSTP}
	all := append([]os.Signal{syscall.SIGQUIT, syscall.SIGKILL, syscall.Signal(40)}, notified...)
	c := make(chan os.Signal, 1)
	show := func(step string) {
		child := childIgnores()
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

// stopped asks for SIGTERM and lets it go again.
func stopped() {
	syscall.Kill(syscall.Getpid(), syscall.SIGUSR1) // nobody asked: dropped
	fmt.Println("stopped: survived SIGUSR1")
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
	time.Sleep(10 * time.Second)                    // only bounds a failure
	fmt.Println("stopped: outlived SIGTERM")
}

// selfExec runs this program again, with signals ignored as nohup (SIGHUP) and
// a shell's `&` (SIGINT, SIGQUIT) leave them and more, then as it is.
func selfExec() {
	exe, err := os.Executable()
	st, serr := os.Stat(exe)
	fmt.Println("executable", filepath.Base(exe), filepath.IsAbs(exe), err, serr == nil && st.Mode().IsRegular())
	out, err := exec.Command("/bin/sh", "-c", `trap '' HUP INT QUIT USR1 PIPE TERM CONT TSTP; exec "$0" child`, exe).CombinedOutput()
	fmt.Print(string(out))
	fmt.Println("self exec", err)
	out, err = exec.Command(exe, "stopped").CombinedOutput()
	fmt.Print(string(out))
	fmt.Println("self exec", err)
}

func main() {
	if len(os.Args) > 1 {
		switch os.Args[1] {
		case "child":
			child()
		case "stopped":
			stopped()
		}
		return
	}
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

	signal.Ignore(syscall.SIGUSR2)
	fmt.Println("ignored", signal.Ignored(syscall.SIGUSR2))
	syscall.Kill(syscall.Getpid(), syscall.SIGUSR2)
	signal.Reset(syscall.SIGUSR2)
	dispositions() // last: it leaves signals ignored
	fmt.Println("done")
}

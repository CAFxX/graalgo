// sys_signal.go — os/signal: Notify for a signal sent to self, Ignore,
// Reset, NotifyContext. A server's graceful shutdown path. And a program that
// executes itself (os.Executable) under nohup's ignored SIGHUP: the signal
// counts as ignored until asked for and is ignored again once let go.
package main

import (
	"context"
	"fmt"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"syscall"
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
}

// selfExec runs this program again, with SIGHUP ignored as nohup leaves it.
func selfExec() {
	exe, err := os.Executable()
	st, serr := os.Stat(exe)
	fmt.Println("executable", filepath.Base(exe), filepath.IsAbs(exe), err, serr == nil && st.Mode().IsRegular())
	out, err := exec.Command("/bin/sh", "-c", `trap '' HUP; exec "$0" child`, exe).CombinedOutput()
	fmt.Print(string(out))
	fmt.Println("self exec", err)
}

func main() {
	if len(os.Args) > 1 && os.Args[1] == "child" {
		child()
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
	fmt.Println("done")
}

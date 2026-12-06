// A process that cannot be started is an ordinary error, never the end of the
// program (BUG-0111): os.StartProcess and os/exec probe pidfd_open, which
// graalgo answers with ENOSYS, and report a *PathError. Only what gc and
// graalgo agree on is printed: the targets cannot be started under gc either
// (a missing program, a file without exec permission, a directory), and the
// errno is not shown.
package main

import (
	"errors"
	"fmt"
	"io/fs"
	"os"
	"os/exec"
	"syscall"
)

func report(name string, err error) {
	var pe *fs.PathError
	if !errors.As(err, &pe) {
		fmt.Println(name, "error", err != nil, "not a PathError")
		return
	}
	var errno syscall.Errno
	fmt.Println(name, pe.Op, pe.Path, errors.As(pe.Err, &errno) && errno != 0)
}

func main() {
	if err := os.WriteFile("plain", []byte("#!/bin/sh\n"), 0o644); err != nil {
		panic(err)
	}
	defer os.Remove("plain")

	// Every way in, over every kind of target that cannot be executed; the
	// pidfd probe runs once, so each start after the first takes the cached answer.
	for _, target := range []string{"/nonexistent/prog", "./plain", "/"} {
		for _, dir := range []string{"", "/", "/nonexistent/dir"} {
			p, err := os.StartProcess(target, []string{target}, &os.ProcAttr{Dir: dir})
			report("StartProcess "+dir, err)
			fmt.Println("process", p != nil)

			cmd := exec.Command(target, "a", "b")
			cmd.Dir = dir
			out, err := cmd.CombinedOutput()
			report("CombinedOutput "+dir, err)
			fmt.Println("output", len(out))
		}
	}

	// The raw probe itself, with arguments no kernel accepts.
	for _, pid := range []uintptr{0, ^uintptr(0)} {
		_, _, errno := syscall.Syscall(434 /* pidfd_open */, pid, 0, 0)
		fmt.Println("pidfd_open", errno != 0)
	}

	// Without process handles os works by process id.
	self, err := os.FindProcess(os.Getpid())
	fmt.Println("FindProcess", self != nil, err)
	fmt.Println("Release", self.Release())

	// The failed starts left no goroutine stuck and no lock held.
	done := make(chan error)
	for range 4 {
		go func() {
			_, err := os.StartProcess("/nonexistent/prog", nil, &os.ProcAttr{})
			done <- err
		}()
	}
	for range 4 {
		report("concurrent", <-done)
	}
}

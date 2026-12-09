// The program of test/m1r/stdio.sh (graalgo.launcher.StdioProbe): what a Go
// program does with its standard descriptors when its polyglot context
// supplies the streams (ADR-0025 S1). The first argument picks the scenario.
package main

import (
	"fmt"
	"graalgo/polyglot"
	"io"
	"os"
	"os/exec"
	"syscall"
	"unsafe"
)

func main() {
	switch os.Args[1] {
	case "echo":
		// io.Copy tries copy_file_range/splice first, then falls back.
		n, err := io.Copy(os.Stdout, os.Stdin)
		fmt.Fprintln(os.Stderr, "copied", n, err)
	case "interleave":
		fmt.Print("out 1\n")
		fmt.Fprint(os.Stderr, "err 1\n")
		println("print 1")
		os.Stdout.WriteString("out 2\n")
		syscall.Write(2, []byte("err 2\n"))
	case "stat":
		for _, f := range []*os.File{os.Stdin, os.Stdout, os.Stderr} {
			fi, err := f.Stat()
			if err != nil {
				fmt.Println(f.Name(), err)
				continue
			}
			fmt.Println(f.Name(), fi.Mode()&os.ModeNamedPipe != 0, fi.Mode().Perm())
		}
		_, err := os.Stdout.Seek(0, io.SeekStart)
		fmt.Println("seek", err)
	case "close":
		fmt.Println("open")
		os.Stdout.Close()
		_, err := syscall.Write(1, []byte("lost\n"))
		fmt.Fprintln(os.Stderr, "write after close:", err)
	case "dup2":
		path := os.Args[2]
		f, err := os.Create(path)
		if err != nil {
			panic(err)
		}
		fmt.Println("to the stream")
		if err := syscall.Dup2(int(f.Fd()), 1); err != nil {
			panic(err)
		}
		fmt.Println("to the file")
		f.Close()
		b, err := os.ReadFile(path)
		fmt.Fprintf(os.Stderr, "file: %q %v\n", b, err)
	case "guest-dup2":
		// A guest's output follows descriptor 1 where the program points it (ADR-0026 §6).
		path := os.Args[2]
		f, err := os.Create(path)
		if err != nil {
			panic(err)
		}
		print := guestScenario("print")
		print.Execute("guest to the stream\n")
		if err := syscall.Dup2(int(f.Fd()), 1); err != nil {
			panic(err)
		}
		print.Execute("guest to the file\n")
		f.Close()
		b, err := os.ReadFile(path)
		fmt.Fprintf(os.Stderr, "file: %q %v\n", b, err)
	case "guest-close":
		print := guestScenario("print")
		print.Execute("guest open\n")
		os.Stdout.Close()
		_, err := print.Execute("lost\n")
		fmt.Fprintln(os.Stderr, "guest write after close:", err)
	case "child":
		cmd := exec.Command("/bin/sh", "-c", "echo child says hi; cat; echo child err >&2")
		cmd.Stdin, cmd.Stdout, cmd.Stderr = os.Stdin, os.Stdout, os.Stderr
		fmt.Println("before child")
		err := cmd.Run()
		fmt.Println("after child", err)
	case "big":
		// More than the executor copies of a write it may cut: a stream takes it whole.
		n, err := syscall.Write(1, make([]byte, 5<<20))
		fmt.Fprintln(os.Stderr, "big write:", n, err)
	case "unmodelled":
		unmodelled()
	case "panic":
		fmt.Println("before")
		panic("boom")
	case "count":
		for i := 0; i < 1000; i++ {
			bump()
		}
		fmt.Println("count", counter)
	}
}

// counter is the package variable of the "count" scenario: run twice in one
// context, each run starts from zero, though bump was compiled in the first
// (compiled code folds its run's package variables: performance.md §8.10).
var counter int

func bump() { counter++ }

// unmodelled makes the calls the emulation does not model, which must not
// reach the process's own descriptors (a pipe there would answer them), and
// tries to pass a standard descriptor over a socket.
func unmodelled() {
	b := []byte("x")
	iov := syscall.Iovec{Base: &b[0]}
	iov.SetLen(1)
	_, _, errno := syscall.Syscall(syscall.SYS_WRITEV, 1, uintptr(unsafe.Pointer(&iov)), 1)
	fmt.Println("writev:", errno)
	fmt.Println("flock:", syscall.Flock(1, syscall.LOCK_EX))
	var fs syscall.Statfs_t
	fmt.Println("fstatfs:", syscall.Fstatfs(1, &fs))
	var t syscall.Termios
	_, _, errno = syscall.Syscall(syscall.SYS_IOCTL, 1, syscall.TCGETS, uintptr(unsafe.Pointer(&t)))
	fmt.Println("ioctl:", errno)
	sp, err := syscall.Socketpair(syscall.AF_UNIX, syscall.SOCK_STREAM, 0)
	if err != nil {
		panic(err)
	}
	for _, rights := range [][]int{{0}, {1}, {2}, {sp[1], 2}, {sp[1]}} {
		err := syscall.Sendmsg(sp[0], b, syscall.UnixRights(rights...), nil, 0)
		fmt.Println("rights:", len(rights), rights[len(rights)-1] < 3, err)
	}
}

// guestScenario is a scenario of a new guest of the test-only scenario language.
func guestScenario(name string) polyglot.Value {
	g, err := polyglot.NewGuest(polyglot.Config{Languages: []string{"scenario"}})
	if err != nil {
		panic(err)
	}
	v, err := g.Eval("scenario", name)
	if err != nil {
		panic(err)
	}
	return v
}

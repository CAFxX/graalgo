// The program of test/m1r/stdio.sh (graalgo.launcher.StdioProbe): what a Go
// program does with its standard descriptors when its polyglot context
// supplies the streams (ADR-0025 S1). The first argument picks the scenario.
package main

import (
	"fmt"
	"io"
	"os"
	"os/exec"
	"syscall"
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
	case "child":
		cmd := exec.Command("/bin/sh", "-c", "echo child says hi; cat; echo child err >&2")
		cmd.Stdin, cmd.Stdout, cmd.Stderr = os.Stdin, os.Stdout, os.Stderr
		fmt.Println("before child")
		err := cmd.Run()
		fmt.Println("after child", err)
	case "panic":
		fmt.Println("before")
		panic("boom")
	}
}

// exec_process.go — os/exec over the spawn glue (GG-0064) and wait4/waitid:
// output capture, exit codes, stdin, environment, directory, LookPath
// failures; stdout/stderr/stdin pipes, a megabyte through a child, a pipeline,
// ExtraFiles; Kill, Signal, signaled exit statuses, context cancellation,
// WaitDelay, waiting twice; process attributes (session, group, empty and
// large environments), os.StartProcess and Release.
package main

import (
	"bufio"
	"bytes"
	"context"
	"errors"
	"fmt"
	"io"
	"os"
	"os/exec"
	"strings"
	"syscall"
	"time"
)

func execBasic() {
	out, err := exec.Command("echo", "hello", "world").Output()
	fmt.Printf("%q %v\n", out, err)

	out, err = exec.Command("sh", "-c", "echo out; echo err >&2").CombinedOutput()
	fmt.Printf("%q %v\n", out, err)

	err = exec.Command("sh", "-c", "exit 3").Run()
	var ee *exec.ExitError
	if errors.As(err, &ee) {
		fmt.Println("exit", ee.ExitCode(), ee.Success(), ee.String())
	}

	var so, se bytes.Buffer
	c := exec.Command("sh", "-c", "cat; echo $PROBE_VAR; pwd >&2")
	c.Stdin = strings.NewReader("from stdin\n")
	c.Stdout, c.Stderr = &so, &se
	c.Env = append(os.Environ(), "PROBE_VAR=set")
	c.Dir = "/"
	fmt.Println(c.Run())
	fmt.Printf("%q %q\n", so.String(), se.String())
	fmt.Println(c.ProcessState.Exited(), c.ProcessState.ExitCode(), c.ProcessState.Pid() > 0)

	_, err = exec.LookPath("no-such-binary-xyz")
	fmt.Println(errors.Is(err, exec.ErrNotFound))
	err = exec.Command("no-such-binary-xyz").Run()
	fmt.Println(errors.Is(err, exec.ErrNotFound))
	err = exec.Command("/nonexistent/prog").Run()
	fmt.Println(errors.Is(err, os.ErrNotExist))
	p, err := exec.LookPath("sh")
	fmt.Println(p != "", err)
}

func execPipes() {
	c := exec.Command("sh", "-c", "for i in 1 2 3; do echo line$i; done; echo e1 >&2")
	so, _ := c.StdoutPipe()
	se, _ := c.StderrPipe()
	fmt.Println("start", c.Start())
	errc := make(chan string)
	go func() { b, _ := io.ReadAll(se); errc <- string(b) }()
	sc := bufio.NewScanner(so)
	for sc.Scan() {
		fmt.Println("got", sc.Text())
	}
	fmt.Printf("stderr %q\n", <-errc)
	fmt.Println("wait", c.Wait())

	c = exec.Command("tr", "a-z", "A-Z")
	in, _ := c.StdinPipe()
	out, _ := c.StdoutPipe()
	fmt.Println("start", c.Start())
	go func() {
		io.WriteString(in, "shout this\n")
		in.Close()
	}()
	b, _ := io.ReadAll(out)
	fmt.Printf("%q %v\n", b, c.Wait())

	// A megabyte through cat: both directions must make progress together.
	c = exec.Command("cat")
	data := strings.Repeat("0123456789abcdef", 1<<16)
	c.Stdin = strings.NewReader(data)
	got, err := c.Output()
	fmt.Println(len(got), string(got) == data, err)

	// A pipeline: producer | consumer, wired by os.Pipe.
	r, w, _ := os.Pipe()
	p1 := exec.Command("printf", "b\\na\\nc\\n")
	p1.Stdout = w
	p2 := exec.Command("sort")
	p2.Stdin = r
	p2out, _ := p2.StdoutPipe()
	fmt.Println(p1.Start(), p2.Start())
	w.Close()
	r.Close()
	b, _ = io.ReadAll(p2out)
	fmt.Printf("%q %v %v\n", b, p1.Wait(), p2.Wait())

	// ExtraFiles: the child sees the file as fd 3.
	r, w, _ = os.Pipe()
	c = exec.Command("sh", "-c", "echo via-fd3 >&3")
	c.ExtraFiles = []*os.File{w}
	fmt.Println(c.Run())
	w.Close()
	b, _ = io.ReadAll(r)
	fmt.Printf("%q\n", b)
}

func execSignals() {
	c := exec.Command("sleep", "60")
	fmt.Println(c.Start())
	fmt.Println("signal0", c.Process.Signal(syscall.Signal(0)))
	fmt.Println("kill", c.Process.Kill())
	err := c.Wait()
	fmt.Println("wait", err)
	var ee *exec.ExitError
	if errors.As(err, &ee) {
		ws := ee.Sys().(syscall.WaitStatus)
		fmt.Println(ws.Signaled(), ws.Signal(), ee.ExitCode(), ee.Success())
	}
	fmt.Println("signal after wait", errors.Is(c.Process.Signal(syscall.Signal(0)), os.ErrProcessDone))
	fmt.Println("second wait", c.Wait())

	c = exec.Command("sh", "-c", "kill -TERM $$; sleep 5")
	err = c.Run()
	fmt.Println("self term", err)

	ctx, cancel := context.WithCancel(context.Background())
	c = exec.CommandContext(ctx, "sleep", "60")
	fmt.Println(c.Start())
	go func() { time.Sleep(50 * time.Millisecond); cancel() }()
	err = c.Wait()
	fmt.Println("ctx", err, ctx.Err())

	expired, release := context.WithDeadline(context.Background(), time.Unix(0, 0))
	defer release()
	fmt.Println("expired", exec.CommandContext(expired, "true").Start())
	timeout()

	c = exec.Command("sh", "-c", "exit 0")
	c.Run()
	p, err := os.FindProcess(c.Process.Pid)
	fmt.Println(p != nil, err)
}

// timeout lets a context's deadline end a running child. Load can delay Start
// past the deadline, which it then reports without starting anything: the
// deadline doubles until the child was started inside it.
func timeout() {
	for d := 100 * time.Millisecond; ; d *= 2 {
		ctx, cancel := context.WithTimeout(context.Background(), d)
		defer cancel()
		c := exec.CommandContext(ctx, "sleep", "60")
		c.Cancel = func() error { return c.Process.Signal(syscall.SIGTERM) }
		c.WaitDelay = time.Second
		err := c.Start()
		if errors.Is(err, context.DeadlineExceeded) && d < time.Minute {
			continue
		}
		fmt.Println("timeout", err, c.Wait(), ctx.Err())
		return
	}
}

func execSections() {
	execBasic()
	fmt.Println("--", "execBasic")
	execPipes()
	fmt.Println("--", "execPipes")
	execSignals()
	fmt.Println("--", "execSignals")
}

func execAttrs() {
	c := exec.Command("sh", "-c", "echo $$ $(ps -o sid= -p $$ | tr -d ' ') | awk '{print ($1==$2)}'")
	c.SysProcAttr = &syscall.SysProcAttr{Setsid: true}
	out, err := c.CombinedOutput()
	fmt.Printf("setsid %q %v\n", out, err)

	c = exec.Command("sh", "-c", "ps -o pgid= -p $$ | tr -d ' ' > /dev/null; echo ok")
	c.SysProcAttr = &syscall.SysProcAttr{Setpgid: true}
	out, err = c.CombinedOutput()
	fmt.Printf("setpgid %q %v\n", out, err)

	c = exec.Command("env")
	c.Env = []string{"ONLY=this"}
	out, err = c.Output()
	fmt.Printf("env %q %v\n", out, err)

	c = exec.Command("sh", "-c", "echo ${#BIG}")
	c.Env = []string{"BIG=" + strings.Repeat("x", 100000)}
	out, err = c.Output()
	fmt.Printf("big env %q %v\n", out, err)

	c = exec.Command("sh", "-c", "yes | head -c 100000 >/dev/null; echo done")
	out, err = c.Output()
	fmt.Printf("%q %v\n", out, err)

	c = exec.Command("true")
	fmt.Println(c.Run(), c.ProcessState.String(), c.ProcessState.SystemTime() >= 0, c.ProcessState.Sys().(syscall.WaitStatus).ExitStatus())

	p, err := os.StartProcess("/bin/sh", []string{"sh", "-c", "exit 7"}, &os.ProcAttr{Files: []*os.File{os.Stdin, os.Stdout, os.Stderr}})
	fmt.Println(err)
	st, err := p.Wait()
	fmt.Println(st.ExitCode(), err, st.Exited())
	fmt.Println(p.Release())

	_, err = os.StartProcess("/bin/sh", []string{"sh"}, &os.ProcAttr{Sys: &syscall.SysProcAttr{Chroot: "/"}})
	fmt.Println("chroot attr", err != nil)
}

func main() {
	execSections()
	fmt.Println("--", "execSections")
	execAttrs()
	fmt.Println("--", "execAttrs")
}

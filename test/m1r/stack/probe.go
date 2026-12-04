// The program of test/m1r/stack.sh. Without arguments: a recursion 200,000 calls deep (gc
// stacks grow to 1 GB; GOROOT/test/peano.go goes 362,880 deep) in a goroutine that parks at
// the bottom. With "runaway": first many deep panics recovered in a loop, whose unwound frames
// must not count against the stack, then a recursion without an end under a deferred call,
// which gc ends with a fatal stack overflow and without running the call. With
// "goexit-in-panic-report": a goroutine panics with an error whose Error() calls
// runtime.Goexit.
package main

import (
	"os"
	"runtime"
)

// goexiter is an error whose Error() never returns.
type goexiter struct{}

func (goexiter) Error() string {
	runtime.Goexit()
	return ""
}

//go:noinline
func down(n int, reached, resume chan int) int {
	if n == 0 {
		reached <- 0
		return <-resume
	}
	return down(n-1, reached, resume) + 1
}

//go:noinline
func runaway(n int) int {
	if n < 0 {
		return 0
	}
	return runaway(n+1) + 1
}

func blow(d int) int {
	if d == 0 {
		panic("deep")
	}
	return blow(d-1) + 1
}

func recovering() (n int) {
	defer func() {
		if recover() != nil {
			n = 1
		}
	}()
	return blow(30)
}

func main() {
	if len(os.Args) > 1 {
		if os.Args[1] == "goexit-in-panic-report" {
			go func() { panic(goexiter{}) }()
			select {}
		}
		n := 0
		for range 20000 {
			n += recovering()
		}
		println("recovered", n)
		defer println("a deferred call ran")
		println(runaway(0))
		return
	}
	reached, resume, done := make(chan int), make(chan int), make(chan int)
	go func() { done <- down(200000, reached, resume) }()
	<-reached
	resume <- 1
	println(<-done)
}

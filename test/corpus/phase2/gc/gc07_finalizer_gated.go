package main

// A finalizer never runs while its object is reachable, whatever the
// allocation pressure, and runs after the object is dropped and runtime.GC()
// is called. (Under v1, DIV-M4-10, SetFinalizer also pins the object until an
// explicit runtime.GC(); the output is the same.) The object is kept reachable
// across the pressure loop: without that, gc is free to finalize it there, and
// gc is the oracle of this program.

import (
	"fmt"
	"runtime"
)

var finalized = false

// T is past gc's tiny allocator: see gc01.
type T struct{ v [4]int }

func main() {
	x := &T{v: [4]int{42}}
	runtime.SetFinalizer(x, func(o *T) { finalized = true })
	// Allocation pressure while x is reachable: the finalizer must not run.
	for i := 0; i < 100; i++ {
		_ = make([]byte, 1<<20)
	}
	if finalized {
		fmt.Println("UNEXPECTED: finalized without runtime.GC()")
	} else {
		fmt.Println("gated")
	}
	runtime.KeepAlive(x)
	// Drop x: the finalizer must run.
	x = nil
	for i := 0; i < 200 && !finalized; i++ {
		runtime.GC()
		runtime.Gosched() // see gc01
	}
	if finalized {
		fmt.Println("released")
	} else {
		fmt.Println("UNEXPECTED: not finalized after runtime.GC()")
	}
}

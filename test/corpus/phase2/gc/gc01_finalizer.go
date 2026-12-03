package main

// JMM note: the finalizer runs on the JVM Cleaner thread and writes the
// Go global; the main goroutine polls it. Visibility relies on the
// synchronization in runtime.GC() (MXBean poll with sleep) creating a
// happens-before edge. This is racy in the strict JMM sense but reliable
// in practice; a production implementation would need volatile globals.

import (
	"fmt"
	"runtime"
)

var finalized = false

// T is larger than gc's tiny allocator takes (a pointer-free object under 16
// bytes shares its block, so whether its finalizer ever runs is a coin flip):
// gc is the oracle of this program and must be deterministic.
type T struct{ v [4]int }

func main() {
	x := &T{v: [4]int{42}}
	runtime.SetFinalizer(x, func(o *T) { finalized = true })
	x = nil
	// Gosched lets the finalizer goroutine run between back-to-back GCs.
	for i := 0; i < 200 && !finalized; i++ {
		runtime.GC()
		runtime.Gosched()
	}
	if finalized {
		fmt.Println("finalized")
	} else {
		fmt.Println("NOT finalized")
	}
}

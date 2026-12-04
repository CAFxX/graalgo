package main

import (
	"fmt"
	"runtime"
	"time"
)

// T is past gc's tiny allocator: see gc01.
type T struct{ v [4]int }

func main() {
	x := &T{v: [4]int{42}}
	// The finalizer dereferences its argument. Under gc and the new path it
	// prints before "survived". Under v1 the argument is always nil
	// (DIV-M4-1), so it panics, and the panic must be LOUD: like a panic in any
	// goroutine (the finalizer runs on one, as in gc), it is fatal — exit 2
	// with the nil-dereference report, before "survived".
	ran := make(chan struct{})
	runtime.SetFinalizer(x, func(o *T) {
		fmt.Println(o.v[0])
		close(ran)
	})
	x = nil
	// Collect until the finalizer has run: its first run may take longer than
	// any number of collections (a cold print), so wait for it, not for a count.
	deadline := time.After(60 * time.Second)
	for {
		runtime.GC()
		select {
		case <-ran:
			fmt.Println("survived")
			return
		case <-deadline:
			fmt.Println("NOT finalized")
			return
		case <-time.After(10 * time.Millisecond):
		}
	}
}

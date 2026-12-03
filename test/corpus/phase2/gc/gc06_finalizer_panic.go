package main

import (
	"fmt"
	"runtime"
)

// T is past gc's tiny allocator: see gc01.
type T struct{ v [4]int }

var ran = false

func main() {
	x := &T{v: [4]int{42}}
	// The finalizer dereferences its argument. Under gc and the new path it
	// prints before "survived". Under v1 the argument is always nil
	// (DIV-M4-1), so it panics, and the panic must be LOUD: like a panic in any
	// goroutine (the finalizer runs on one, as in gc), it is fatal — exit 2
	// with the nil-dereference report, before "survived".
	runtime.SetFinalizer(x, func(o *T) {
		fmt.Println(o.v[0])
		ran = true
	})
	x = nil
	for i := 0; i < 200 && !ran; i++ {
		runtime.GC()
		runtime.Gosched() // see gc01
	}
	fmt.Println("survived")
}

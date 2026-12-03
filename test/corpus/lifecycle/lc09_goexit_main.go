package main

import (
	"fmt"
	"runtime"
)

func main() {
	// The other goroutine prints only after main's deferred print: unordered,
	// both orders are valid Go and the comparison with gc flips.
	unwound := make(chan struct{})
	go func() {
		<-unwound
		fmt.Println("other goroutine done")
	}()
	defer close(unwound) // runs last: defers are LIFO
	defer fmt.Println("deferred in main")
	runtime.Goexit()
}

package main

// runtime.SetFinalizer with a finalizer that is not a function is gc's fatal error.

import "runtime"

type obj struct{ v [4]int }

func main() {
	println("before")
	runtime.SetFinalizer(&obj{}, "not-a-func")
	println("unreachable")
}

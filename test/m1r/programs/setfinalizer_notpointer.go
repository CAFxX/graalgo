package main

// runtime.SetFinalizer of a value that is not a pointer is gc's fatal error.

import "runtime"

func main() {
	println("before")
	runtime.SetFinalizer("not-a-pointer", nil)
	println("unreachable")
}

package main

// runtime.SetFinalizer(nil, nil) is gc's fatal error (mfinal.go).

import "runtime"

func main() {
	println("before")
	runtime.SetFinalizer(nil, nil)
	println("unreachable")
}

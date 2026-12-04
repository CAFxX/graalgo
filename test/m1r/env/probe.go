// The program of test/m1r/env.sh (graalgo.launcher.EnvProbe): everything a
// Go program learns about its environment, printed to standard error.
package main

import (
	"os"
	"runtime"
)

func recoveredNil() (nil_ bool) {
	defer func() { nil_ = recover() == nil }()
	panic(nil)
}

func main() {
	for _, kv := range os.Environ() {
		println("env " + kv)
	}
	_, home := os.LookupEnv("HOME")
	println("home", home)
	println("goroot " + runtime.GOROOT())
	println("panicnil", recoveredNil())
	if len(os.Args) > 1 {
		go func() { select {} }()
		panic("report")
	}
}

// The program of test/m1r/env.sh (graalgo.launcher.EnvProbe): everything a
// Go program learns about its environment, printed to standard error; with
// two arguments, a death under runtime/debug.SetCrashOutput
// (graalgo.launcher.CrashProbe).
package main

import (
	"os"
	"runtime"
	"runtime/debug"
	"sync"
)

type loud struct{}

func (loud) Error() string { println("printed by Error"); return "loud error" }

// die ends the program in the way mode names, copying the report to file.
func die(mode, file string) {
	f, err := os.Create(file)
	if err != nil {
		panic(err)
	}
	// SetCrashOutput duplicates the descriptor: closing f does not matter.
	if err := debug.SetCrashOutput(f, debug.CrashOptions{}); err != nil {
		panic(err)
	}
	f.Close()
	println("before")
	switch mode {
	case "panic":
		panic(loud{})
	case "unlock":
		var mu sync.Mutex
		mu.Unlock()
	case "deadlock":
		var mu sync.Mutex
		mu.Lock()
		mu.Lock()
	case "goexit":
		runtime.Goexit()
	case "breakpoint":
		runtime.Breakpoint()
	case "reset":
		if err := debug.SetCrashOutput(nil, debug.CrashOptions{}); err != nil {
			panic(err)
		}
		panic("unrecorded")
	}
}

func recoveredNil() (nil_ bool) {
	defer func() { nil_ = recover() == nil }()
	panic(nil)
}

func main() {
	if len(os.Args) == 3 {
		die(os.Args[1], os.Args[2])
		return
	}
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

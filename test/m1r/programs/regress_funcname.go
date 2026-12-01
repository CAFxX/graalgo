// (*runtime.Func).Name and Entry, called directly and through a method value
// (f := fn.Name), on the frame CallersFrames resolves (not FuncForPC on a
// raw Callers PC, which is a return address): the frame of a caller of a
// helper and the frame of a //go:noinline helper itself. Regression of
// REVIEW-2026-11-03-00 N-P1-1 (lane rev20261103-funcname): a method value of
// fn.Name crashed the exporter. Prints gc's qualified names (the strongest
// form of the original suffix checks) and exits 1 if a name is empty, lacks
// the declared function's name as its suffix, or a method value disagrees
// with the direct call. Converted from test/regression/funcname (m3-plan
// decision 3).
package main

import (
	"fmt"
	"os"
	"runtime"
	"strings"
)

func fail(format string, args ...any) {
	fmt.Printf("FAIL "+format+"\n", args...)
	os.Exit(1)
}

// firstFrameFunc returns the *runtime.Func of its caller's frame (skip 2:
// Callers and this helper), via CallersFrames.
func firstFrameFunc() *runtime.Func {
	var pcs [8]uintptr
	n := runtime.Callers(2, pcs[:])
	if n == 0 {
		fail("Callers returned no PCs")
	}
	frames := runtime.CallersFrames(pcs[:n])
	frame, _ := frames.Next()
	if frame.Func == nil {
		fail("first frame has nil Func")
	}
	return frame.Func
}

func funcNameDirectAndMethodValue() {
	fn := firstFrameFunc()
	direct := fn.Name()
	fmt.Println("direct Name:", direct)
	if direct == "" {
		fail("fn.Name() returned empty string")
	}
	if !strings.HasSuffix(direct, "funcNameDirectAndMethodValue") {
		fail("fn.Name() = %q, want suffix %q", direct, "funcNameDirectAndMethodValue")
	}
	nameOf := fn.Name
	got := nameOf()
	fmt.Println("method value Name:", got)
	if got != direct {
		fail("method value fn.Name() = %q, want direct call %q", got, direct)
	}
	entry := fn.Entry()
	entryOf := fn.Entry
	same := entryOf() == entry
	fmt.Println("method value Entry == direct Entry:", same, entry != 0)
	if !same {
		fail("method value fn.Entry() differs from the direct call")
	}
}

//go:noinline
func helperName() string {
	var pcs [8]uintptr
	n := runtime.Callers(1, pcs[:])
	if n == 0 {
		return ""
	}
	frames := runtime.CallersFrames(pcs[:n])
	frame, _ := frames.Next()
	if frame.Func == nil {
		return ""
	}
	return frame.Func.Name()
}

func main() {
	funcNameDirectAndMethodValue()
	name := helperName()
	fmt.Println("helper frame Name:", name)
	if name == "" {
		fail("helper frame Name() returned empty string")
	}
	if !strings.HasSuffix(name, "helperName") {
		fail("helper frame Name() = %q, want suffix %q", name, "helperName")
	}
}

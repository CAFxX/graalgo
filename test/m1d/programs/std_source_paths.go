// The file names of standard-library frames, as runtime.Caller reports them
// from callbacks std calls and as an uncaught panic inside std prints them:
// gc's linker expands the "$GOROOT" its compiler records (BUG-0190).
package main

import (
	"fmt"
	"runtime"
	"slices"
	"sort"
	"strings"
)

// callers prints the file of every frame above the callback that std calls.
func callers(what string, printed map[string]bool) {
	if printed[what] {
		return
	}
	printed[what] = true
	var pcs [16]uintptr
	frames := runtime.CallersFrames(pcs[:runtime.Callers(3, pcs[:])])
	for {
		f, more := frames.Next()
		if !strings.HasPrefix(f.Function, "runtime.") {
			fmt.Println(what, f.Function, f.File)
		}
		if !more {
			return
		}
	}
}

func main() {
	printed := map[string]bool{}
	s := []int{3, 1, 2}
	sort.Slice(s, func(i, j int) bool { callers("sort", printed); return s[i] < s[j] })
	slices.SortFunc(s, func(a, b int) int { callers("slices", printed); return a - b })
	fmt.Println(strings.Map(func(r rune) rune { callers("strings", printed); return r }, "ab"), s)
	strings.Repeat("a", -1)
}

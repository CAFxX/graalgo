//go:build go1.21

// The language version is gated per file, by gc's own rules: this file's
// build constraint puts it at go1.21 inside a go1.27 module, so its loop
// variables are shared by all iterations (per-iteration variables are
// go1.22's), and the closures see the final values.
// verifies: GG-0013 (per-file -lang gate, no pinning of the whole build)
package main

func main() {
	var three []func() int
	for i := 0; i < 3; i++ {
		three = append(three, func() int { return i })
	}
	var ranged []func() (int, string)
	for k, v := range []string{"a", "b", "c"} {
		ranged = append(ranged, func() (int, string) { return k, v })
	}
	for _, f := range three {
		println(f())
	}
	for _, f := range ranged {
		println(f())
	}
}

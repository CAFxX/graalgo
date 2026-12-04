//go:build go1.21

// The language version is gated per file, by gc's own rules: this file's
// build constraint puts it at go1.21 inside a go1.27 module, so its loop
// variables are shared by all iterations (per-iteration variables are
// go1.22's), and the closures see the final values.
// verifies: GG-0013 (per-file -lang gate, no pinning of the whole build)
package main

type pair struct {
	a, b int
}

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

	// A struct variable is one object: every iteration copies into it.
	var addrs []*pair
	for _, p := range [3]pair{{1, 2}, {3, 4}, {5, 6}} {
		addrs = append(addrs, &p)
	}
	for _, p := range addrs {
		println(p == addrs[0], p.a, p.b)
	}

	ch := make(chan int, 2)
	ch <- 7
	ch <- 8
	close(ch)
	var kept []*int
	for v := range ch {
		kept = append(kept, &v)
	}
	for i, r := range "gø" {
		kept = append(kept, &i)
		defer func() { println("rune", r) }()
	}
	array := [2]int{9, 10}
	for i, v := range &array {
		kept = append(kept, &i, &v)
	}
	for k, v := range map[int]int{11: 12} {
		kept = append(kept, &k, &v)
	}
	for _, p := range kept {
		println(*p)
	}
}

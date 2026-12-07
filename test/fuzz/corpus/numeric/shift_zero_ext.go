// A uint32 constant with the high bit set, shifted by a count gc learns is 0
// only after inlining, then zero-extended: go1.27.1 sign-extends it and
// prints 13 (BUG-0330; run.py reports gc-split, and match once gc is fixed).
package main

func zero(xs ...uint8) (s uint8) {
	for _, x := range xs {
		s += x
	}
	return s
}

func max32() uint32 { return 1<<32 - 1 }

//go:noinline
func n() uint64 { return 14 }

func main() {
	v := uint64(max32() << zero())
	println(v + n())
}

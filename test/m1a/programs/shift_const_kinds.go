package main

// Untyped constant shift operands and counts of float or complex kind that
// are exact integers: an operand takes its context's type and a count the
// type uint, with the integer value (gc), never a float or complex value.

func f(x, y int) {
	if x != y {
		println(x, "!=", y)
		panic("shift")
	}
}

func main() {
	var x int = 1
	f(x<<1., 2)
	f(x<<(1+0i), 2)
	f(x<<0i, 1)
	f(x<<(1.<<x), 4)
	f(x<<((1+0i)<<x), 4)
	f(x<<(0i<<x), 1)
	var u uint8 = 3
	var r int64 = 2.0 << u
	println(r, int32(4+0i)>>u, x<<(2.0+0i))
}

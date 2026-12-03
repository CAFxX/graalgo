package main

// len/cap of an array or array pointer whose operand go/types does not fold
// (it holds a call or a receive) evaluate the operand for its effects, and do
// not dereference a pointer (gc), not just the constant length.

var calls int

func arr() [4]int { calls++; return [4]int{} }

func ptr() *[5]byte { calls++; return nil }

func main() {
	n := len(arr())
	println(n, calls)
	m := cap(ptr())
	println(m, calls)
	c := make(chan *[3]int, 1)
	c <- nil
	println(len(<-c), len(c))
	var p *[6]int
	println(len(p), cap(p)) // constant: p is not evaluated
	for i := range ptr() {
		_ = i
	}
	println(calls)
}

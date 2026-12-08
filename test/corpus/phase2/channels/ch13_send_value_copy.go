package main

import "fmt"

type S struct {
	F int
	A [2]int
}

// Note: reflect.Value.Send/TrySend/Select send cases are not covered
// here — reflect channel send currently dies with an internal NPE on
// this base even for chan int (pre-existing, unrelated to the copy
// fix; verified 2026-12-08). The reflect send paths carry the same
// send-time copy in ReflectOpNode/ReflectLinknames.
func main() {
	// Buffered struct send, then mutate the sender: the buffered value
	// must be the copy taken at send time (gc value semantics).
	ch := make(chan S, 1)
	s := S{F: 1, A: [2]int{2, 3}}
	ch <- s
	s.F = 9
	s.A[0] = 9
	v := <-ch
	fmt.Println(v.F, v.A[0], v.A[1])

	// Buffered array send, then mutate.
	cha := make(chan [2]int, 1)
	a := [2]int{4, 5}
	cha <- a
	a[0] = 9
	w := <-cha
	fmt.Println(w[0], w[1])

	// Array of structs: nested elements must copy too.
	chs := make(chan [2]S, 1)
	arr := [2]S{{F: 7}, {F: 8}}
	chs <- arr
	arr[0].F = 9
	x := <-chs
	fmt.Println(x[0].F, x[1].F)

	// Select send (struct), then mutate.
	ch2 := make(chan S, 1)
	s2 := S{F: 11}
	select {
	case ch2 <- s2:
	default:
		fmt.Println("default")
	}
	s2.F = 99
	fmt.Println((<-ch2).F)

	// Select send (array), then mutate.
	ch3 := make(chan [2]int, 1)
	a3 := [2]int{12, 13}
	select {
	case ch3 <- a3:
	default:
		fmt.Println("default")
	}
	a3[0] = 99
	fmt.Println((<-ch3)[0])

}

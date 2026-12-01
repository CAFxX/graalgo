// Channel semantics that GOROOT/test chancap.go, convT2X.go, named.go and
// cmp.go/typeswitch.go exercise (ci-green lane, 2026-11-18): make of a
// defined channel type (type C chan int), channel ==/!= (equal iff made by
// the same make, or both nil), a concrete value sent on a chan of interface
// type keeping its dynamic type (plain send and select send), and a send
// converting to a narrow element type. Each check prints the observed
// values and exits 1 on a mismatch. Converted from
// test/regression/chan-semantics (m3-plan decision 3).
package main

import (
	"fmt"
	"os"
)

type C chan int

type pt struct{ x, y int }

func check(name string, ok bool, observed ...any) {
	fmt.Println(name, observed, ok)
	if !ok {
		fmt.Println("FAIL", name)
		os.Exit(1)
	}
}

func main() {
	// make of a defined channel type.
	c := make(C, 3)
	c <- 7
	check("named chan len/cap", len(c) == 1 && cap(c) == 3, len(c), cap(c))
	v := <-c
	check("named chan recv", v == 7, v)

	// Channel equality.
	a := make(chan int)
	b := make(chan int)
	a2 := a
	var n1, n2 chan int
	check("a channel equals itself", (a == a2) && !(a != a2))
	check("distinct makes differ", !(a == b) && (a != b))
	check("nil channel equality", (n1 == n2) && !(n1 != nil) && !(a == nil))

	// A send on a chan of interface type boxes the value with its dynamic type.
	ca := make(chan any, 4)
	ca <- struct{}{}
	ca <- pt{1, 2}
	ca <- 42
	ca <- int8(-3)
	_, ok := (<-ca).(struct{})
	check("struct{} keeps its dynamic type", ok)
	p, ok := (<-ca).(pt)
	check("pt keeps its dynamic type", ok && p.y == 2, p, ok)
	i, ok := (<-ca).(int)
	check("untyped const sent on chan any is int", ok && i == 42, i, ok)
	i8, ok := (<-ca).(int8)
	check("int8 keeps its dynamic type", ok && i8 == -3, i8, ok)

	// The same through a select send.
	cs := make(chan any, 1)
	select {
	case cs <- pt{3, 4}:
	}
	p, ok = (<-cs).(pt)
	check("select send boxes", ok && p.x == 3, p, ok)

	// A send converts to a narrow element type; a nil error stays nil.
	cn := make(chan int8, 2)
	cn <- 100
	cn <- -128
	x, y := <-cn, <-cn
	check("int8 chan", x == 100 && y == -128, x, y)
	var e error
	ce := make(chan error, 1)
	ce <- e
	r := <-ce
	check("nil error", r == nil, r)
}

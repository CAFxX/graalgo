// Polls on compiled paths (performance.md §8.13): a goto loop polls once per
// strip of backward jumps, counted in a frame slot, and an inlined callee
// does not poll at entry unless it does sized work. Hot enough to compile:
// goto loops run past many strips (forward and backward jumps, labels in
// nested blocks), are re-entered by an enclosing loop (the count lives in the
// frame), recurse (one count per frame), are left by a recovered panic and
// entered again, and run in goroutines that hand off through channels at
// GOMAXPROCS(1); chains of callees that call, defer, recover, copy and
// append run inlined in hot loops, as do wrappers of O(n) intrinsics (which
// poll at entry); a defer chain built in a loop runs with a poll per record;
// both run beside a CPU-bound goroutine, so those polls may yield (at
// quantum expiry) and resume.
// gc is the oracle.
package main

import (
	"bytes"
	"fmt"
	"runtime"
	"strings"
)

// collatz counts the steps to 1 in a goto loop with forward jumps.
func collatz(n int) int {
	steps := 0
loop:
	if n == 1 {
		return steps
	}
	steps++
	if n&1 == 0 {
		goto even
	}
	n = 3*n + 1
	goto loop
even:
	n /= 2
	goto loop
}

// scan walks prog as a tiny machine: a backward goto loop whose body nests
// labels in a block and jumps forward over statements.
func scan(prog []int, steps int) (acc int) {
	pc := 0
	k := 0
top:
	if k == steps {
		return acc
	}
	k++
	{
		op := prog[pc]
		if op < 0 {
			goto neg
		}
		acc += op
		goto adv
	neg:
		acc -= op * 2
	}
adv:
	pc++
	if pc == len(prog) {
		pc = 0
	}
	goto top
}

// nested re-enters a goto loop from a counted loop: the backward-jump count
// carries over between entries of the block within one frame.
func nested(outer, inner int) int {
	s := 0
	for i := 0; i < outer; i++ {
		j := 0
	again:
		s += i ^ j
		j++
		if j < inner {
			goto again
		}
	}
	return s
}

// rec runs a goto loop in every frame of a recursion: each frame has its own count.
func rec(d, n int) int {
	if d == 0 {
		return 0
	}
	s, i := 0, 0
next:
	if i < n {
		s += d * i
		i++
		goto next
	}
	return s + rec(d-1, n)
}

// boom panics after n backward jumps; the caller recovers and enters it again.
func boom(n int) (got int, err any) {
	defer func() { err = recover() }()
	i := 0
again:
	i++
	got = i
	if i == n {
		panic(fmt.Sprintf("after %d jumps", n))
	}
	goto again
}

func leaf(x int) int { return x*3 + 1 }
func mid(x int) int  { return leaf(x) ^ leaf(x>>2) }
func top(x int) int  { return mid(x+1) - mid(x) }
func copyLeaf(b []byte) int {
	c := make([]byte, len(b))
	return copy(c, b)
}
func appendMid(b []byte, x int) []byte { return append(b, byte(x), byte(x>>8)) }

// deferring is a deferring callee in a hot loop: inlined, it still finds its goroutine.
func deferring(x int) (r int) {
	defer func() { r += x & 3 }()
	return top(x)
}

// recovering recovers a panic of a callee that calls.
func recovering(x int) (r int) {
	defer func() {
		if e := recover(); e != nil {
			r = -1
		}
	}()
	if x%97 == 0 {
		panic(top(x))
	}
	return mid(x)
}

func calls(n int) (int, int) {
	s := 0
	var buf []byte
	for i := 0; i < n; i++ {
		s += top(i) + deferring(i) + recovering(i)
		s += copyLeaf(buf[:min(len(buf), 64)])
		buf = appendMid(buf, i)
	}
	return s, len(buf)
}

// deferChain defers in a loop (the goroutine's defer chain, one poll per
// record), one record a panic that a later-running record recovers, and runs
// a range-over-func body that defers too (its records run in their place).
func deferChain(n int) (r int) {
	for i := 0; i < n; i++ {
		defer func() { r = r*31 + leaf(i) }()
		if i == n/2 {
			defer func() {
				if e := recover(); e != nil {
					r += e.(int)
				}
			}()
		}
	}
	for v := range upTo(n) {
		defer func() { r ^= mid(v) }()
	}
	if n > 0 {
		panic(n)
	}
	return 0
}

func upTo(n int) func(func(int) bool) {
	return func(yield func(int) bool) {
		for i := 0; i < n && yield(i); i++ {
		}
	}
}

// sized calls the standard library's wrappers of O(n) intrinsics in a hot
// loop: inlined, the wrappers do not poll, and the intrinsics poll at entry.
func sized(n int) int {
	s := strings.Repeat("abcdefgh", 64) + "z"
	b := []byte(s)
	t := 0
	for i := 0; i < n; i++ {
		t += strings.IndexByte(s, 'z') + bytes.Count(b[i%64:], []byte{'a'}) + strings.Compare(s[i%8:], s)
		t += bytes.Index(b[i%64:], []byte("hz"))
	}
	return t
}

func main() {
	runtime.GOMAXPROCS(1)
	// A CPU-bound goroutine runs beside deferChain and sized until they end,
	// so that their polls (per defer record, at sized intrinsics' entries)
	// may yield at quantum expiry and resume, possibly on another carrier.
	stop, bg := make(chan bool), make(chan bool)
	go func() {
		s := 0
		for i := 0; ; i++ {
			select {
			case <-stop:
				bg <- s >= 0 // its sum depends on timing: not printed
				return
			default:
			}
			s += collatz(i%3000 + 1)
		}
	}()
	for _, n := range []int{0, 1, 7, 3000} {
		fmt.Println("deferChain", n, deferChain(n))
	}
	fmt.Println("sized", sized(20000))
	close(stop)
	fmt.Println("background", <-bg)
	sum := 0
	for i := 1; i < 3000; i++ {
		sum += collatz(i)
	}
	fmt.Println("collatz", sum)
	prog := []int{3, -1, 4, -1, 5, -9, 2, 6}
	fmt.Println("scan", scan(prog, 100000), scan(prog, 7), scan(prog, 0))
	fmt.Println("nested", nested(300, 300), nested(5000, 3), nested(1, 1))
	fmt.Println("rec", rec(40, 2000), rec(1, 0))
	for _, n := range []int{1, 3, 1000, 5000} {
		got, err := boom(n)
		fmt.Println("boom", n, got, err)
	}
	for r := 0; r < 3; r++ {
		s, l := calls(20000)
		fmt.Println("calls", r, s, l)
	}
	// Two goroutines take turns through unbuffered channels while each runs
	// goto loops and inlined calls between hand-offs.
	ping, pong := make(chan int), make(chan int)
	done := make(chan int)
	go func() {
		t := 0
		for v := range ping {
			t += collatz(v%500+1) + top(v)
			pong <- v + 1
		}
		done <- t
	}()
	v := 1
	for i := 0; i < 2000; i++ {
		ping <- v
		v = <-pong + nested(3, 3)
	}
	close(ping)
	fmt.Println("pingpong", v, <-done)
}

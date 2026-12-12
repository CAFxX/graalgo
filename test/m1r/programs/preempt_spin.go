// Quantum preemption (GG-SCHED-0007, WP-POLLCOST): at GOMAXPROCS(1),
// CPU-bound goroutines that never block hold the only run slot — loops whose
// only safepoint is the back-edge (no call in the loop: one with no
// condition, one testing a package variable, one whose body is a large copy),
// one whose only safepoints are function entries (recursion, no loop), two
// counted loops (a three-clause for and a range over an int), a goto loop that
// takes forward jumps, and loops calling functions that call (inlined, their
// entries do not poll) and that copy (inlined, they still do). Compiled code
// strip-mines the loops: one poll per strip of iterations, a short strip where
// the body copies (performance.md §8.10), one per strip of backward jumps in
// the goto loop and none at inlined entries but those that copy (§8.13). The worker main waits for runs only if all
// are preempted at their quantum; a build whose back-edge, strip or
// function-entry poll is missing hangs here, and run.sh's timeout fails it.
// Main's return must then freeze the spinners (exit at the next poll).
package main

import "runtime"

var sink int

// stop is never set: the spinners that test it run until the exit.
var stop bool

func spinLoop() {
	n := 0
	for {
		n += n&3 + 1
		if n == -1 {
			break
		}
	}
	sink = n
}

func spinWhile() {
	n := 0
	for !stop {
		n++
	}
	sink = n
}

func spinCopy() {
	src := make([]byte, 1<<20)
	dst := make([]byte, 1<<20)
	for !stop {
		copy(dst, src)
		src[0]++
	}
	sink = int(dst[0])
}

func spinCounted(n int) {
	s := 0
	for i := 0; i < n; i++ {
		s += i & 3
	}
	sink = s
}

func spinRangeInt(n int) {
	s := 0
	for i := range n {
		s ^= i
	}
	sink = s
}

func spinGoto() {
	n := 0
loop:
	if n&1 == 0 {
		goto even
	}
	n += 3
	goto next
even:
	n++
next:
	if !stop {
		goto loop
	}
	sink = n
}

func callLeaf(x int) int { return x*5 + 1 }
func callMid(x int) int  { return callLeaf(x) ^ callLeaf(x>>1) }
func callTop(x int) int  { return callMid(x+1) - callMid(x) }

func spinCalls() {
	n := 0
	for !stop {
		n += callTop(n) & 7
	}
	sink = n
}

func copyLeaf(dst, src []byte) int { return copy(dst, src) }
func copyMid(dst, src []byte) int  { return copyLeaf(dst, src) + copyLeaf(dst[1:], src) }

func spinCallsCopy() {
	src := make([]byte, 1<<20)
	dst := make([]byte, 1<<20)
	n := 0
	for !stop {
		n += copyMid(dst, src)
	}
	sink = n
}

func spinRec(d int) int {
	if d == 0 {
		return 1
	}
	return spinRec(d-1) + spinRec(d-1)
}

func main() {
	runtime.GOMAXPROCS(1)
	go spinLoop()
	go spinWhile()
	go spinCopy()
	go spinCounted(1 << 62)
	go spinRangeInt(1 << 62)
	go func() { sink = spinRec(62) }()
	go spinGoto()
	go spinCalls()
	go spinCallsCopy()
	done := make(chan int)
	go func() {
		s := 0
		for i := 0; i < 1000; i++ {
			s += i
		}
		done <- s
	}()
	println(<-done)
	println("preempted")
}

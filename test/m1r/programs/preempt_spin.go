// Quantum preemption (GG-SCHED-0007, WP-POLLCOST): at GOMAXPROCS(1),
// CPU-bound goroutines that never block hold the only run slot — loops whose
// only safepoint is the back-edge (no call in the loop: one with no
// condition, one testing a package variable, one whose body is a large copy),
// one whose only safepoints are function entries (recursion, no loop), and
// two counted loops (a three-clause for and a range over an int). Compiled
// code strip-mines the loops: one poll per strip of iterations, a loop that
// is not counted ending its strip at the first iteration after the epoch
// moved (performance.md §8.10). The worker main waits for runs only if all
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

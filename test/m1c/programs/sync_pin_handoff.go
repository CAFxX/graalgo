//m1c:ldflags -checklinkname=0

// The starving mutex's direct handoff inside a pin section (BUG-0290). gc's
// semrelease1 yields to the waiter that received the handoff only when the
// releaser holds no runtime lock (m.locks == 0), and procPin is such a lock:
// sync.Pool.pinSlow releases allPoolsMu in a deferred call while still pinned,
// so a Pool's first use under contention unlocked a starving mutex in a pin
// section. The program does that directly, through the //go:linkname pulls
// the directive above allows on both legs: the waiter is parked for longer
// than the starvation threshold (1 ms) behind a holder that re-acquires the
// mutex before the waiter runs (GOMAXPROCS 1: the readied waiter cannot run
// until the holder parks), so the waiter marks the mutex starving, and the
// pinned unlock hands over to it. The holder must neither yield nor die.
package main

import (
	"runtime"
	"sync"
	"time"
	_ "unsafe"
)

//go:linkname procPin sync.runtime_procPin
func procPin() int

//go:linkname procUnpin sync.runtime_procUnpin
func procUnpin()

func main() {
	runtime.GOMAXPROCS(1)
	var mu sync.Mutex
	const rounds = 8
	for r := 0; r < rounds; r++ {
		mu.Lock()
		got := make(chan int)
		go func() {
			mu.Lock() // parks: the holder sleeps past the starvation threshold
			mu.Unlock()
			got <- r
		}()
		time.Sleep(3 * time.Millisecond) // the waiter queues and waits > 1 ms
		mu.Unlock()                      // wakes it (not yet running: one P) ...
		mu.Lock()                        // ... and barges back in first
		time.Sleep(time.Millisecond)     // the waiter runs, finds it locked after > 1 ms: starving
		procPin()
		mu.Unlock() // starving: direct handoff; gc does not yield while pinned
		procUnpin()
		println("round", <-got, "done")
	}
}

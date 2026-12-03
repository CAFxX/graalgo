//m1c:requires descriptors

// time on the runtime timer heap: Sleep ordering across goroutines, Timer
// Stop/Reset results with Go 1.23's synchronous channels (no stale value after
// Stop/Reset, an unreceived fired value counts as pending), After, AfterFunc
// and its Stop, Ticker ticks and Reset, and a program blocked only on a timer
// is not a deadlock.
package main

import (
	"sync"
	"time"
)

// sleepOrder starts four sleepers, of 4, 1, 3 and 2 units in that order, and
// returns them (as multiples of 10) in the order they woke.
func sleepOrder(unit time.Duration) (order [4]int) {
	var mu sync.Mutex
	var wg sync.WaitGroup
	n := 0
	for _, k := range []int{4, 1, 3, 2} {
		wg.Add(1)
		go func() {
			defer wg.Done()
			time.Sleep(time.Duration(k) * unit)
			mu.Lock()
			order[n] = 10 * k
			n++
			mu.Unlock()
		}()
	}
	wg.Wait()
	return order
}

func main() {
	// Sleepers wake in the order of their durations, not of their start. gc
	// promises each only "at least d": one that starts or resumes later than
	// the gap to the next deadline is overtaken, as on a loaded host
	// (BUG-0101). So, as upstream's TestAfterQueuing, an attempt out of order
	// is repeated with the gaps doubled; timers that wake in a wrong order
	// fail every attempt.
	var order [4]int
	for unit := 10 * time.Millisecond; order != [4]int{10, 20, 30, 40} && unit <= 320*time.Millisecond; unit *= 2 {
		order = sleepOrder(unit)
	}
	println("sleep order", order[0], order[1], order[2], order[3])

	start := time.Now()
	time.Sleep(15 * time.Millisecond)
	println("slept at least 15ms:", time.Since(start) >= 15*time.Millisecond)
	time.Sleep(-1)
	time.Sleep(0)

	t := time.NewTimer(time.Hour)
	println("stop pending timer", t.Stop(), "again", t.Stop())
	println("reset stopped timer", t.Reset(5*time.Millisecond))
	<-t.C
	println("received after reset")

	t2 := time.NewTimer(time.Millisecond)
	time.Sleep(20 * time.Millisecond)
	println("stop fired, unreceived timer", t2.Stop())
	select {
	case <-t2.C:
		println("stale value after Stop")
	default:
		println("no stale value after Stop")
	}

	t3 := time.NewTimer(time.Millisecond)
	time.Sleep(20 * time.Millisecond)
	println("reset fired, unreceived timer", t3.Reset(time.Hour))
	select {
	case <-t3.C:
		println("stale value after Reset")
	default:
		println("no stale value after Reset")
	}
	t3.Stop()

	v := <-time.After(5 * time.Millisecond)
	println("After delivers a time:", !v.IsZero())

	done := make(chan string)
	time.AfterFunc(5*time.Millisecond, func() { done <- "afterfunc ran" })
	println(<-done)
	f := time.AfterFunc(time.Hour, func() { println("must not run") })
	println("stop afterfunc", f.Stop())

	tk := time.NewTicker(2 * time.Millisecond)
	for i := 0; i < 3; i++ {
		<-tk.C
	}
	println("three ticks")
	tk.Reset(time.Hour)
	select {
	case <-tk.C:
		println("tick after Reset")
	case <-time.After(20 * time.Millisecond):
		println("no tick after Reset to an hour")
	}
	tk.Stop()

	// Only a timer pending: not a deadlock.
	c := make(chan int)
	time.AfterFunc(10*time.Millisecond, func() { c <- 7 })
	println("value from a timer goroutine", <-c)
}

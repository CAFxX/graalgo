package main

import "time"

// A timer's channel reports len and cap 0 in every state, as an unbuffered
// channel (Go 1.27: asynctimerchan is gone), though its fired value waits in
// it; Stop and Reset leave no stale value.

func main() {
	t := time.NewTimer(10 * time.Millisecond)
	println("armed", len(t.C), cap(t.C))
	time.Sleep(50 * time.Millisecond)
	println("fired", len(t.C), cap(t.C))
	<-t.C
	println("drained", len(t.C), cap(t.C))
	tk := time.NewTicker(5 * time.Millisecond)
	time.Sleep(30 * time.Millisecond)
	println("ticker", len(tk.C), cap(tk.C))
	tk.Stop()
	c := make(chan int, 2)
	c <- 1
	println("plain", len(c), cap(c))
}

package main

import "fmt"

// ch12: a send on a closed channel and a receive are both ready. The spec
// picks one of them at random, so one attempt either panics or receives
// (gc is the oracle of this program and must be deterministic): retry until
// the receive is picked. The send must never succeed.
func attempt(ch1, ch2 chan int) (received bool) {
	defer func() {
		if r := recover(); r != nil && fmt.Sprint(r) != "send on closed channel" {
			panic(r)
		}
	}()
	select {
	case ch1 <- 1:
		fmt.Println("sent ch1")
	case v := <-ch2:
		fmt.Println("recv ch2", v)
		received = true
	}
	return
}

func main() {
	ch1 := make(chan int)
	close(ch1)
	ch2 := make(chan int, 1)
	ch2 <- 99
	for !attempt(ch1, ch2) {
	}
}

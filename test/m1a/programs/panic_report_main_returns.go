package main

// A returning main yields to a goroutine whose panic report is being rendered
// (gc runningPanicDefers): the report is printed and the exit status is 2.
// On one processor every yield of either goroutine runs the other, so neither
// the order of the two lines nor main's bounded wait depends on the host's load.

import "runtime"

type slow struct{ rendering chan struct{} }

func (s slow) Error() string {
	close(s.rendering)
	for i := 0; i < 20; i++ {
		runtime.Gosched()
	}
	return "rendered"
}

func main() {
	runtime.GOMAXPROCS(1)
	rendering := make(chan struct{})
	go func() { panic(slow{rendering}) }()
	<-rendering
	println("main returns")
}

package main

// Error() of an uncaught panic's value may park on a timer: the report completes.

import "time"

type e struct{}

func (e) Error() string { time.Sleep(10 * time.Millisecond); return "slept" }

func main() { panic(e{}) }

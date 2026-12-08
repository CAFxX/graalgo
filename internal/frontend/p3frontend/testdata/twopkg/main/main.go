package main

import "example.com/twopkg/helper"

// T collides with helper.T by name (P0-1): after flattening, helper's
// embedded T must still denote helper's type, not this one.
type T struct {
	X int
}

// Who identifies main's T.
func (t T) Who() string { return "main.T" }

// Counter shadows helper.Counter at package level (methodology red-green
// P1-2): a Uses-name-based rename mutant merges the two QUIETLY — the
// differential test must catch it.
var Counter = 1000

func main() {
	println(helper.Greeting)
	println(helper.Add(40, 2))
	p := helper.Point{X: 1, Y: 2}
	println(p.String())
	println(helper.Inc(), helper.Inc(), helper.Counter)
	println(helper.Platform())
	println(helper.Describe(p))
	o := helper.Outer{}
	println(o.T.Who())
	println("main counter:", Counter)
	println("helper counter:", helper.Counter)
	var t T
	println(t.Who())
}

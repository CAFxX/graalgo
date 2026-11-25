package main

// A tagless switch compares each case with true: a case of interface type is
// the comparison case == interface(true), not a boolean condition.

func pick(i any) string {
	switch {
	case i:
		return "true"
	case false:
		return "false-case"
	default:
		return "default"
	}
}

type B bool

func main() {
	println(pick(true), pick(false), pick(1), pick(B(true)))
	var e error
	switch {
	case e == nil:
		println("nil error")
	}
}

//go:build graalgo

// Command embed-guest-language evaluates JavaScript in a Go program and calls
// both ways: Go calls JavaScript functions with Go values, JavaScript calls Go
// functions it was handed, and errors and panics cross as Go errors and
// panics. graalgo builds it with the build tag graalgo; main_gc.go is its twin
// under gc, which has no JavaScript.
package main

import (
	"errors"
	"fmt"
	"os"
	"strings"

	"graalgo/polyglot"
)

const library = `({
	greet: (name, times) => ("hello " + name + " ").repeat(times).trim(),
	sum: (xs) => { let s = 0; for (let i = 0; i < xs.length; i++) s += xs[i]; return s; },
	double: (xs) => { for (let i = 0; i < xs.length; i++) xs[i] *= 2; },
	map: (f, xs) => { const out = []; for (let i = 0; i < xs.length; i++) out.push(f(xs[i])); return out.join(","); },
	add: (a, b) => a + b,
	count: (json) => JSON.parse(json).items.length,
	call: (f) => f(),
	log: (s) => console.log("js says: " + s),
})`

func main() {
	js, err := polyglot.NewGuest(polyglot.Config{Languages: []string{"js"}})
	if err != nil {
		fmt.Fprintln(os.Stderr, "embed-guest-language:", err)
		os.Exit(1)
	}
	defer js.Close()

	// A source's value is its completion value.
	answer, err := js.Eval("js", "6 * 7")
	check(err)
	fmt.Println("eval:", must(polyglot.As[int](answer)))

	lib, err := js.Eval("js", library)
	check(err)

	// Go values in: strings and numbers are copied, a slice is a view.
	fmt.Println("greet:", must(polyglot.As[string](must(lib.Invoke("greet", "gopher", 2)))))
	xs := []int{1, 2, 3, 4}
	fmt.Println("sum:", must(polyglot.As[int](must(lib.Invoke("sum", xs)))))
	must(lib.Invoke("double", xs))
	fmt.Println("doubled in JS, seen by Go:", xs)

	// A Go function in: JavaScript calls it, on this goroutine.
	upper := must(lib.Invoke("map", strings.ToUpper, []string{"go", "js"}))
	fmt.Println("map:", upper)

	// A JavaScript function out, as a typed Go func.
	add := must(polyglot.As[func(int, int) int](must(lib.Get("add"))))
	fmt.Println("add:", add(40, 2))

	// A JavaScript exception is a *polyglot.Error.
	_, err = lib.Invoke("count", "{not json")
	var jsErr *polyglot.Error
	if errors.As(err, &jsErr) {
		fmt.Println("error type:", jsErr.Type)
	}

	// A Go callback's error comes back as itself, through JavaScript.
	errEmpty := errors.New("empty basket")
	_, err = lib.Invoke("call", func() error { return errEmpty })
	fmt.Println("callback error is ours:", errors.Is(err, errEmpty))

	// A Go panic crosses JavaScript's frames and resumes as itself.
	fmt.Println("recovered:", func() (r any) {
		defer func() { r = recover() }()
		lib.Invoke("call", func() { panic("out of tea") })
		return nil
	}())

	// JavaScript's console writes to the program's standard output.
	must(lib.Invoke("log", "bye"))
}

func check(err error) {
	if err != nil {
		fmt.Fprintln(os.Stderr, "embed-guest-language:", err)
		os.Exit(1)
	}
}

func must[T any](v T, err error) T {
	check(err)
	return v
}

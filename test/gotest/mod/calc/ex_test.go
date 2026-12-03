package calc_test

import (
	"fmt"
	"testing"

	"gt/calc"
)

func ExampleAdd() {
	fmt.Println(calc.Add(2, 3))
	// Output: 5
}

func ExampleWords() {
	for _, w := range calc.Words("b a") {
		fmt.Println(w)
	}
	// Unordered output:
	// a
	// b
}

func TestExternal(t *testing.T) {
	if calc.Add(1, 1) != 2 {
		t.Fatal("no")
	}
}

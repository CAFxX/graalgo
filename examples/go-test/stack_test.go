package stack_test

import (
	"fmt"
	"testing"
	"testing/quick"

	stack "example/go-test"
)

func TestPopOrder(t *testing.T) {
	var s stack.Stack[int]
	for i := range 3 {
		s.Push(i)
	}
	for want := 2; want >= 0; want-- {
		if got, ok := s.Pop(); !ok || got != want {
			t.Fatalf("Pop() = %d, %v; want %d, true", got, ok, want)
		}
	}
	if _, ok := s.Pop(); ok {
		t.Fatal("Pop on an empty stack reported ok")
	}
}

// Popping everything pushed returns it reversed: a property, checked on
// random inputs by testing/quick.
func TestPushPopReverses(t *testing.T) {
	prop := func(xs []string) bool {
		var s stack.Stack[string]
		for _, x := range xs {
			s.Push(x)
		}
		for i := len(xs) - 1; i >= 0; i-- {
			if got, ok := s.Pop(); !ok || got != xs[i] {
				return false
			}
		}
		return s.Len() == 0
	}
	if err := quick.Check(prop, nil); err != nil {
		t.Fatal(err)
	}
}

func ExampleStack() {
	var s stack.Stack[string]
	s.Push("a")
	s.Push("b")
	top, _ := s.Pop()
	fmt.Println(top, s.Len())
	// Output: b 1
}

func BenchmarkPushPop(b *testing.B) {
	var s stack.Stack[int]
	for i := 0; i < b.N; i++ {
		s.Push(i)
		s.Pop()
	}
}

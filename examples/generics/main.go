// Command generics shows type parameters, range-over-func iterators and the
// slices, maps and iter packages.
package main

import (
	"cmp"
	"fmt"
	"iter"
	"maps"
	"slices"
	"strings"
)

type Number interface{ ~int | ~int64 | ~float64 }

// Sum adds the values of a sequence.
func Sum[T Number](seq iter.Seq[T]) (s T) {
	for v := range seq {
		s += v
	}
	return s
}

// Filter yields the values of seq for which keep is true.
func Filter[T any](seq iter.Seq[T], keep func(T) bool) iter.Seq[T] {
	return func(yield func(T) bool) {
		for v := range seq {
			if keep(v) && !yield(v) {
				return
			}
		}
	}
}

// Fib yields the Fibonacci numbers forever.
func Fib() iter.Seq[int] {
	return func(yield func(int) bool) {
		for a, b := 0, 1; yield(a); a, b = b, a+b {
		}
	}
}

type Pair[K cmp.Ordered, V any] struct {
	Key K
	Val V
}

func (p Pair[K, V]) String() string { return fmt.Sprintf("%v=%v", p.Key, p.Val) }

func main() {
	even := Filter(Fib(), func(n int) bool { return n%2 == 0 })
	var firstEvens []int
	for v := range even {
		if len(firstEvens) == 6 {
			break
		}
		firstEvens = append(firstEvens, v)
	}
	fmt.Println("even Fibonacci:", firstEvens, "sum", Sum(slices.Values(firstEvens)))

	words := strings.Fields("pear apple fig banana apple fig fig")
	freq := map[string]int{}
	for _, w := range words {
		freq[w]++
	}
	var pairs []Pair[string, int]
	for _, k := range slices.Sorted(maps.Keys(freq)) {
		pairs = append(pairs, Pair[string, int]{k, freq[k]})
	}
	slices.SortStableFunc(pairs, func(a, b Pair[string, int]) int { return cmp.Compare(b.Val, a.Val) })
	fmt.Println("by frequency:", pairs)
	fmt.Println("max:", slices.MaxFunc(pairs, func(a, b Pair[string, int]) int { return cmp.Compare(a.Val, b.Val) }))
}

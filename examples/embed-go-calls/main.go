// A Go library a Java host loads and calls into (Host.java). The host evaluates
// the program with go.RunMain=false: the packages initialize, main never runs,
// and the exported functions, variables and constants of every package are
// members of what the eval returns.
package main

import (
	"errors"
	"strings"
)

type Item struct {
	Name  string
	Price int
}

type Cart struct {
	Items []Item
}

// Discount is the percentage Total takes off; the host sets it.
var Discount int

const Currency = "EUR"

func NewCart() *Cart { return &Cart{} }

// Add returns an error, which the host catches as an exception.
func Add(c *Cart, name string, price int) error {
	if price < 0 {
		return errors.New("negative price for " + name)
	}
	c.Items = append(c.Items, Item{name, price})
	return nil
}

func Total(c *Cart) int {
	sum := 0
	for _, it := range c.Items {
		sum += it.Price
	}
	return sum * (100 - Discount) / 100
}

func WordCounts(text string) map[string]int {
	counts := map[string]int{}
	for _, w := range strings.Fields(text) {
		counts[w]++
	}
	return counts
}

// Squares computes each element on its own goroutine.
func Squares(xs []int) []int {
	out := make([]int, len(xs))
	done := make(chan struct{})
	for i, x := range xs {
		go func() {
			out[i] = x * x
			done <- struct{}{}
		}()
	}
	for range xs {
		<-done
	}
	return out
}

// Counter returns a closure: the host holds it and calls it.
func Counter() func() int {
	n := 0
	return func() int {
		n++
		return n
	}
}

// Check panics on a negative number: the host gets an exception, the library
// stays usable.
func Check(n int) {
	if n < 0 {
		panic("negative number")
	}
}

func main() {
	println("a host that loads this as a library never runs main")
}

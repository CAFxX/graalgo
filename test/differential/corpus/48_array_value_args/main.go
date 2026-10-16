package main

import "fmt"

func mut1(a [4]int) { a[0] = 99 }

func mut2(a [2][3]int) { a[1][2] = 77 }

type P struct{ x, y int }

func mut3(a [3]P) { a[1].x = 42 }

func muts(s []int) { s[0] = 99 }

func ident(a [4]int) [4]int { return a }

func main() {
	a := [4]int{1, 2, 3, 4}
	mut1(a)
	fmt.Println("call-1d:", a == [4]int{1, 2, 3, 4})

	b := [2][3]int{{1, 2, 3}, {4, 5, 6}}
	mut2(b)
	fmt.Println("call-2d:", b == [2][3]int{{1, 2, 3}, {4, 5, 6}})

	c := [3]P{{1, 2}, {3, 4}, {5, 6}}
	mut3(c)
	fmt.Println("call-struct-elem:", c == [3]P{{1, 2}, {3, 4}, {5, 6}})

	// Slices are reference types: callee mutation must stay visible.
	s := []int{1, 2, 3}
	muts(s)
	fmt.Println("slice-shared:", s[0] == 99)

	d := [4]int{7, 8, 9, 10}
	e := ident(d)
	e[0] = -1
	fmt.Println("return-assign:", d == [4]int{7, 8, 9, 10})

	// Defer arguments are evaluated AND copied at the defer statement.
	f := [2]int{1, 2}
	defer func(a [2]int) {
		fmt.Println("defer-func-arg:", a == [2]int{1, 2})
	}(f)
	f[0] = 100

	g := [2]int{5, 6}
	defer fmt.Println("defer-fmt-arg:", g == [2]int{5, 6})
	g[0] = 500
}

// Interface dispatch at a site that sees 16 dynamic types: past every inline
// cache (ifacemega sees 8, which a cache keeps: performance.md §8.11).
package main

import "graalgo/bench/h"

type Shape interface{ Area() int }

type t0 struct{ a, b int }
type t1 struct{ a, b int }
type t2 struct{ a, b int }
type t3 struct{ a, b int }
type t4 struct{ a, b int }
type t5 struct{ a, b int }
type t6 struct{ a, b int }
type t7 struct{ a, b int }
type t8 struct{ a, b int }
type t9 struct{ a, b int }
type t10 struct{ a, b int }
type t11 struct{ a, b int }
type t12 struct{ a, b int }
type t13 struct{ a, b int }
type t14 struct{ a, b int }
type t15 struct{ a, b int }

func (s t0) Area() int   { return s.a * s.a }
func (s *t1) Area() int  { return s.a * s.b }
func (s t2) Area() int   { return s.a + 2 }
func (s t3) Area() int   { return s.a ^ 3 }
func (s t4) Area() int   { return s.a << 1 }
func (s *t5) Area() int  { return s.a - 5 }
func (s t6) Area() int   { return s.a & 6 }
func (s t7) Area() int   { return s.a | 7 }
func (s t8) Area() int   { return s.a + 9 }
func (s *t9) Area() int  { return s.a * 3 }
func (s t10) Area() int  { return s.a - 1 }
func (s t11) Area() int  { return s.a ^ 11 }
func (s t12) Area() int  { return s.a + s.a }
func (s *t13) Area() int { return s.a >> 1 }
func (s t14) Area() int  { return s.a & 13 }
func (s t15) Area() int  { return s.a | 14 }

func mk(i, kinds int) Shape {
	a, b := i&15, i&3
	switch i % kinds {
	case 0:
		return t0{a, b}
	case 1:
		return &t1{a, b}
	case 2:
		return t2{a, b}
	case 3:
		return t3{a, b}
	case 4:
		return t4{a, b}
	case 5:
		return &t5{a, b}
	case 6:
		return t6{a, b}
	case 7:
		return t7{a, b}
	case 8:
		return t8{a, b}
	case 9:
		return &t9{a, b}
	case 10:
		return t10{a, b}
	case 11:
		return t11{a, b}
	case 12:
		return t12{a, b}
	case 13:
		return &t13{a, b}
	case 14:
		return t14{a, b}
	case 15:
		return t15{a, b}
	}
	panic("unreachable")
}

func sum(shapes []Shape) int {
	t := 0
	for k := 0; k < 300; k++ {
		for _, s := range shapes {
			t += s.Area()
		}
	}
	return t
}

func main() {
	shapes := make([]Shape, 1000)
	for i := range shapes {
		shapes[i] = mk(i, 16)
	}
	h.Run("ifacemega16", 30, func() int { return sum(shapes) })
}

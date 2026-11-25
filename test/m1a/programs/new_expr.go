package main

// new(expr) (go1.26): a new variable initialized to the operand's value, of
// the operand's type (an untyped constant's default type) — not the zero
// value (BUG-0005), for every operand kind and at package level.

type pair struct{ a, b int }

var (
	pk = new(7)
	pj = pk
)

func two() (int, string) { return 2, "two" }

func main() {
	x := 42
	p := new(x)
	x++
	println(*p, x)
	q := new(123)
	println(*q)
	f := new(1.5)
	println(*f)
	s := new("str" + "ing")
	println(*s)
	arr := [2]int{3, 4}
	pa := new(arr)
	arr[0] = 9
	println(pa[0], pa[1])
	st := new(pair{5, 6})
	println(st.a, st.b)
	var i int
	b := new(i > 0)
	println(*b)
	n, _ := two()
	pn := new(n * 10)
	println(*pn)
	println(*pk, pk == pj)
	var e any = new(any(3))
	println((*e.(*any)).(int))
}

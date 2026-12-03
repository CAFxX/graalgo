package main

// for k, v = range x assigns as one assignment statement: the index operands
// of a target (x[i]) are evaluated before any target is assigned (gc).

func main() {
	x := []int{10, 20}
	y := []int{99}
	i := 1
	for i, x[i] = range y {
		break
	}
	println(i, x[0], x[1])

	m := map[string]int{}
	k := "a"
	for k, m[k] = range map[string]int{"b": 7} {
	}
	println(k, m["a"], m["b"])

	var s struct{ a [3]int }
	j := 2
	for j, s.a[j] = range [1]int{5} {
	}
	println(j, s.a[0], s.a[2])
}

package main

// Types declared in function bodies: a generic local type (its definition is
// reached only through its instances), the same name in two functions, and a
// local type of a generic function, which is a distinct type per instance of
// the function (T[int] in F[int] and in F[string] differ); a method expression
// T.M of a type parameter is the instance's method.

func one() any {
	type T[_ any] int
	return T[int](1)
}

func two() any {
	type T[_ any] int
	return T[int](1)
}

func F[A any]() any {
	type T[B any] struct {
		a A
		b B
	}
	var z T[int]
	return z
}

func G[A any]() any {
	type L int
	return L(0)
}

type S struct{ n int }

func (s S) Get() int   { return s.n }
func (s *S) Inc(d int) { s.n += d }

type getter interface{ Get() int }

func call[T getter](v T) int {
	f := T.Get
	return f(v)
}

func incr[P interface {
	*S
	Inc(int)
}](p P) {
	g := P.Inc
	g(p, 5)
}

func main() {
	p, q := one(), two()
	println(p == q, p == one())
	a, b := F[int](), F[string]()
	_, isB := b.(struct{})
	println(a == F[int](), isB)
	switch a.(type) {
	case struct{}:
		println("wrong")
	default:
		println("instance")
	}
	println(G[int]() == G[int](), G[int]() == G[string]())
	s := S{3}
	println(call(s))
	incr(&s)
	println(s.n)
}

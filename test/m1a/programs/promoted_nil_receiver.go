package main

// A promoted method with a pointer receiver reached through a nil embedded
// pointer is called with that nil receiver: through an interface, a method
// value or a method expression nothing is dereferenced (gc); a value receiver
// there is a nil dereference.

type T []T

func (*T) Sum(a ...int) int {
	s := 0
	for _, x := range a {
		s += x
	}
	return s
}

type U struct{ *T }

type I interface{ Sum(...int) int }

type S1 string

func (*S1) val() int { return 2 }

type D int

func (D) h() int { return 1 }

type Val interface{ val() int }

func main() {
	var u U
	var i I = &u
	println(i.Sum(2, 3))
	i = u
	println(i.Sum(4))
	f := u.Sum
	println(f(1, 1))
	println(U.Sum(u, 7))
	var zps struct{ *S1 }
	var v Val = zps
	println(v.val())
	var zd struct{ *D }
	func() {
		defer func() { println("recovered:", recover() != nil) }()
		var h interface{ h() int } = zd
		println(h.h())
	}()
}

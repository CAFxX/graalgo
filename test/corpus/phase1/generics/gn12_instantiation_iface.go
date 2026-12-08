package main

// E-P1-1: a generic instantiation whose generic method (Map) cannot be
// monomorphized into the wire method table must still box into a
// non-empty interface requiring only its non-generic methods (Get,
// which IS monomorphized and present). This phase-1 corpus harness has
// no ifacemethod dispatch, so the program observes boxing, interface
// parameters, type assertion, and type switch without dispatching;
// dispatch through the boxed value is covered end-to-end by
// InstantiationIfaceEndToEndTest (interop module, P3SyncMain).

type S[T any] struct{ v T }

func (s S[T]) Get() T { return s.v }

func (s S[T]) Map[U any](f func(T) U) U { return f(s.v) }

type Getter interface{ Get() int }

func take(g Getter) int {
	if g == nil {
		return 0
	}
	return 3
}

func main() {
	var g Getter = S[int]{1}
	a := 0
	if g != nil {
		a = 1
	}
	b := S[int]{2}.Map(func(x int) int { return x + 10 })
	c := take(S[int]{3})
	var anyv any = S[int]{4}
	d := 0
	if _, ok := anyv.(Getter); ok {
		d = 4
	}
	e := 0
	switch anyv.(type) {
	case Getter:
		e = 5
	default:
		e = -1
	}
	var p Getter = &S[int]{6}
	f := 0
	if p != nil {
		f = 6
	}
	a = a
	b = b
	c = c
	d = d
	e = e
	f = f
}

// verifies: GG-0014
// observe: a b c d e f

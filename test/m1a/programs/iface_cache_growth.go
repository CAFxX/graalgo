// Interface call sites whose inline cache grows one dynamic type at a time
// past its limit (8 entries, then the megamorphic call: performance.md
// §8.11), hot enough to compile at each size. The receivers cover every
// adaptation of an interface's data word: a value method that only reads
// its receiver (the data word shared), one that writes its copy (the
// interface's value must not change), a pointer method, methods promoted
// through an embedded value and an embedded pointer, a pointer method on a
// nil pointer, and a promoted method through a nil embedded pointer (a
// panic, recovered).
package main

type I interface{ M(k int) int }

type ro struct{ a, b int }
type wr struct{ a int }
type big struct{ a [5]int }
type ptr struct{ a int }
type inner struct{ a int }
type embV struct {
	x int
	inner
}
type embP struct {
	x int
	*inner
}
type nilOK struct{ a int }
type s8 struct{ a int8 }
type str struct{ s string }
type fl float64
type named int

func (s ro) M(k int) int  { return s.a*k + s.b }
func (s wr) M(k int) int  { s.a += k; return s.a }
func (s big) M(k int) int { s.a[k%5] += 100; return s.a[0] + s.a[1] + s.a[2] + s.a[3] + s.a[4] }
func (s *ptr) M(k int) int {
	s.a += k
	return s.a
}
func (s inner) M(k int) int { return s.a + 2*k }
func (s *nilOK) M(k int) int {
	if s == nil {
		return -k
	}
	return s.a
}
func (s s8) M(k int) int    { s.a += int8(k); return int(s.a) }
func (s str) M(k int) int   { return len(s.s) + k }
func (f fl) M(k int) int    { return int(float64(f) * float64(k)) }
func (n named) M(k int) int { n += named(k); return int(n) }

func call(xs []I, k int) (t int) {
	for _, x := range xs {
		t += x.M(k)
	}
	return t
}

func safe(x I, k int) (r int) {
	defer func() {
		if e := recover(); e != nil {
			r = -1000
		}
	}()
	return x.M(k)
}

func main() {
	p := &ptr{1}
	all := []I{
		ro{2, 3}, wr{4}, big{[5]int{1, 2, 3, 4, 5}}, p, embV{1, inner{5}}, embP{2, &inner{6}},
		(*nilOK)(nil), &nilOK{7}, s8{120}, str{"héllo"}, fl(1.5), named(9),
	}
	// One site per cache size: the site sees the first n types, each hot.
	for n := 1; n <= len(all); n++ {
		xs := all[:n]
		t := 0
		for r := 0; r < 3000; r++ {
			t += call(xs, r&7)
		}
		println(n, t, p.a)
	}
	// One site that grows: every type added while it runs hot.
	t := 0
	for n := 1; n <= len(all); n++ {
		for r := 0; r < 2000; r++ {
			t += call(all[:n], r&3)
		}
	}
	println("grown", t, p.a)
	// The interface values never changed (value receivers got copies).
	for _, x := range all {
		println(x.M(1))
	}
	// A promoted method through a nil embedded pointer panics at every cache size.
	bad := embP{3, nil}
	for n := 1; n <= len(all); n++ {
		xs := append(append([]I{}, all[:n]...), bad)
		s := 0
		for r := 0; r < 500; r++ {
			for _, x := range xs {
				s += safe(x, r&1)
			}
		}
		println("nil", n, s)
	}
}

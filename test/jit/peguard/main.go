// PE regression guard program (lane T0.B): each function below exercises
// one node family on a hot path. test/jit/run_pe_guard.sh runs it with
// eager compilation and fails if any of them is not compiled or any
// compilation fails (e.g. a PermanentBailoutException from partial
// evaluation wandering into JDK code).
package main

import (
	"encoding/binary"
	"fmt"
	"runtime"
	"strings"
	"unsafe"
)

type Shape interface{ Area() int }

type Sq struct{ s int }
type Rect struct{ w, h int }

func (q Sq) Area() int    { return q.s * q.s }
func (r *Rect) Area() int { return r.w * r.h }

type point struct{ x, y int }

// guardCall: direct recursive calls.
func guardCall(n int) int {
	if n < 2 {
		return n
	}
	return guardCall(n-1) + guardCall(n-2)
}

// guardLoop: nested loops, arithmetic, switch.
func guardLoop(n int) int {
	s := 0
	for i := 0; i < n; i++ {
		switch i & 3 {
		case 0:
			s += i
		case 1:
			s -= i >> 1
		default:
			s ^= i
		}
	}
	return s
}

// guardIface: monomorphic + bimorphic interface dispatch.
func guardIface(shapes []Shape) int {
	t := 0
	for _, s := range shapes {
		t += s.Area()
	}
	return t
}

// Six more Shapes: with Sq and Rect, the eight dynamic types a polymorphic
// call site's inline cache keeps (Calls.IfaceDispatch.CACHE_LIMIT).
type tri struct{ b, h int }
type circ struct{ r int }
type hexa struct{ s int }
type line int
type dot struct{}
type poly struct{ n, s int }

func (t tri) Area() int   { return t.b * t.h / 2 }
func (c *circ) Area() int { return 3 * c.r * c.r }
func (h hexa) Area() int  { return 5 * h.s }
func (l line) Area() int  { return int(l) }
func (dot) Area() int     { return 1 }
func (p *poly) Area() int { return p.n * p.s }

// guardIface8: one interface call site that sees eight dynamic types. The
// inline cache keeps all eight, so compiled code calls each method directly
// and inlines it, and the loop allocates nothing (report). A cache that keeps
// fewer goes megamorphic: an indirect call with an argument array per call
// (performance.md §8.11).
func guardIface8(shapes []Shape) int {
	t := 0
	for _, s := range shapes {
		t += s.Area()
	}
	return t
}

// Package variables read and written on a hot path.
var (
	pkgText  = strings.Repeat("héllo wörld, quick fox ✓; ", 8)
	pkgTable = [16]int{3, 1, 4, 1, 5, 9, 2, 6, 5, 3, 5, 8, 9, 7, 9, 3}
	pkgCount int
)

// guardGlobals: package variables in loops — a string scanned by byte and by
// rune, an array indexed, a counter written. The JIT guard runs it with
// graalgo.go.assertConstantGlobals, under which a compilation fails unless
// every package's variable object is a constant of the compiled code (a
// context -> process -> globals[] chain with a volatile read in it made
// each access a dependent load chain and a barrier: performance.md §8.10).
func guardGlobals() int {
	t := 0
	for i := 0; i < len(pkgText); i++ {
		if pkgText[i] == ' ' {
			t += pkgTable[i&15]
		}
	}
	for _, r := range pkgText {
		t += int(r) & 7
	}
	pkgCount++
	return t + pkgCount
}

// guardWhile: loops that are not counted, which compiled code runs in strips
// with one poll each (Ctl.Repeat#stripWhile; performance.md §8.10). Trip
// counts sweep across the strip lengths (powers of two up to 1024), and the
// strip's exits are all taken: the condition, continue at and off a strip's
// end, labelled break and continue out of an inner loop, goto, return, and a
// panic recovered by the caller.
func guardWhile(n int) int {
	t := 0
	i := 0
	for i < n {
		t += i & 7
		i++
	}
	j := 0
outer:
	for j < n {
		j++
		if j&1023 == 0 {
			continue
		}
		k := 0
		for k < 3 {
			k++
			if j%777 == 0 {
				continue outer
			}
			if j == n-5 {
				break outer
			}
			t += k
		}
		t ^= j
	}
	m := 0
	for {
		m++
		if m >= n {
			goto done
		}
		t += m & 1
	}
done:
	t += whileReturn(n) + whilePanic(n)
	return t
}

func whileReturn(n int) int {
	i := 0
	for {
		i += 3
		if i > n {
			return i
		}
	}
}

func whilePanic(n int) (r int) {
	defer func() {
		if e := recover(); e != nil {
			r += 1000
		}
	}()
	i := 0
	for i <= n {
		i++
		r += i & 5
		if i == n/2+1 {
			panic("mid-strip")
		}
	}
	return r
}

// guardStruct: struct field reads/writes through pointers, composite literals.
func guardStruct(ps []point) int {
	for i := range ps {
		p := &ps[i]
		p.x += p.y
		ps[i] = point{p.x, p.y + 1}
	}
	return ps[len(ps)-1].x
}

type vec3 struct{ x, y, z int }

func (v vec3) add(w vec3) vec3 { return vec3{v.x + w.x, v.y + w.y, v.z + w.z} }
func (v vec3) dot(w vec3) int  { return v.x*w.x + v.y*w.y + v.z*w.z }

type particle struct{ pos, vel vec3 }

// guardValues: struct values as temporaries — a value method's result stored
// into an element, and a range variable copied out of every element.
func guardValues(ps []particle) int {
	for i := range ps {
		p := &ps[i]
		p.pos = p.pos.add(p.vel)
	}
	e := 0
	for _, p := range ps {
		e += p.pos.dot(p.vel)
	}
	return e
}

// guardPtrs: two pointer locals into one slice across an inner loop
// (nbody's bi and bj), the element's start included (i == 0).
func guardPtrs(ps []particle) int {
	for i := range ps {
		pi := &ps[i]
		for j := i + 1; j < len(ps); j++ {
			pj := &ps[j]
			d := pi.pos.x - pj.pos.x
			pi.vel.x -= d
			pj.vel.x += d
		}
	}
	return ps[0].vel.x
}

// allocFree: whether 100 runs of guard allocate less than a byte per element
// of its n (guardPtrs visits each of 256 elements' 255 pairs: a regression that
// materializes only the outer pointer, 32 bytes an element, is caught too).
// gc's allocate nothing, and
// neither may graalgo's: a temporary or range variable left set at the loop
// back-edge made escape analysis allocate each iteration's struct, about 100
// bytes an element (docs/arch/performance.md §8.8); &ps[i] built as the
// element's Flat at offset zero and a Ptr elsewhere made it materialize the
// pointer where the two merge, 128 bytes a pair (§8.9).
//
// TotalAlloc counts every thread's allocation (the runtime's own included), and
// the bound is about 25 KB: a one-off allocation by another thread, or by the
// first window's lazy initialization, must not fail the guard (it did once on
// CI, BUG-0399's neighbour). The smallest of five windows is judged: a
// regression allocates in every one of them. It returns that smallest delta.
func allocFree(guard func(), n int) (bool, uint64) {
	best := ^uint64(0)
	for w := 0; w < 5; w++ {
		var m0, m1 runtime.MemStats
		runtime.ReadMemStats(&m0)
		for r := 0; r < 100; r++ {
			guard()
		}
		runtime.ReadMemStats(&m1)
		best = min(best, m1.TotalAlloc-m0.TotalAlloc)
	}
	return best < uint64(100*n), best
}

// memStatsWindow: the bytes two consecutive runtime.ReadMemStats calls report
// allocated between them, the smallest of 5 tries: the floor of every
// allocFree window. gc's is 0; graalgo's counts what ReadMemStats allocates
// on the Go side, but not the JVM-side allocation of the call itself (20 KB,
// most of guardPtrs' 25.6 KB bound: BUG-0470).
func memStatsWindow() uint64 {
	best := ^uint64(0)
	for range 5 {
		var m0, m1 runtime.MemStats
		runtime.ReadMemStats(&m0)
		runtime.ReadMemStats(&m1)
		best = min(best, m1.TotalAlloc-m0.TotalAlloc)
	}
	return best
}

// report prints a guard's verdict as gc's run prints it (expected.txt), and
// only when it fails, the evidence the diff against it then shows.
func report(name string, guard func(), n int) {
	ok, best := allocFree(guard, n)
	fmt.Println(name, "allocation-free:", ok)
	if !ok {
		fmt.Println("  smallest of 5 windows of 100 runs allocated", best, "bytes")
	}
}

// guardAppend: append, slices, strings.Builder.
func guardAppend(n int) int {
	var b strings.Builder
	var xs []int
	for i := 0; i < n; i++ {
		xs = append(xs, i)
		b.WriteByte(byte('a' + i%26))
	}
	return len(xs) + len(b.String())
}

// guardMap: map assign/lookup.
func guardMap(n int) int {
	m := make(map[int]int)
	for i := 0; i < n; i++ {
		m[i&255] += i
	}
	return len(m) + m[7]
}

// guardWide: words read as encoding/binary reads them, an OR of shifted byte
// loads that load combining turns into one read (performance.md §8.12).
func guardWide(b []byte) uint64 {
	var s uint64
	for i := 0; i+8 <= len(b); i += 8 {
		w := b[i:]
		s += binary.LittleEndian.Uint64(w) ^ binary.BigEndian.Uint64(w)
	}
	return s
}

type step struct{ op, next, a, b int }

type ab struct{ a, b int }

// guardGoto: a goto loop in regexp's backtracker shape holding a pointer into
// a slice and a struct value per pass; the jump clears them (§8.12).
func guardGoto(prog []step, n int) int {
	pc, steps, acc := 0, 0, 0
Next:
	in := &prog[pc]
	v := ab{in.a, in.b}
	steps++
	switch in.op {
	case 0:
		acc += v.a
		pc = in.next
		if steps < n {
			goto Next
		}
	default:
		acc -= v.b
		pc = in.next
		if steps < n {
			goto Next
		}
	}
	return acc
}

// guardPoll: a loop calling a chain of small functions that call. Inlined into
// the compiled loop their entries do not poll, so nothing is reloaded at each
// one (performance.md §8.13).
func guardPoll(n int) int {
	s := 0
	for i := 0; i < n; i++ {
		s += pollC1(i)
	}
	return s
}

func pollLeaf(x int) int { return x*3 + 1 }
func pollC4(x int) int   { return pollLeaf(x) ^ (x >> 3) }
func pollC3(x int) int   { return pollC4(x+1) + x&7 }
func pollC2(x int) int   { return pollC3(x^5) - (x >> 2) }
func pollC1(x int) int   { return pollC2(x*7) + pollC4(x) }

// guardJumps: a goto loop whose passes take forward jumps; only its backward
// jump polls, once per strip of them in compiled code (§8.13).
func guardJumps(prog []int, n int) int {
	s, pc, k := 0, 0, 0
loop:
	if k >= n {
		return s
	}
	k++
	if prog[pc]&1 == 0 {
		goto even
	}
	s += prog[pc]
	goto next
even:
	s -= prog[pc] >> 1
	if s < 0 {
		goto neg
	}
	goto next
neg:
	s = -s
next:
	pc = (pc + 1) % len(prog)
	goto loop
}

// guardCont: a loop body's pointer and struct value left by continue (§8.12).
func guardCont(ps []particle) int {
	e := 0
	for i := range ps {
		p := &ps[i]
		v := vec3{p.pos.x, p.vel.y, i}
		if v.z&3 == 1 {
			continue
		}
		e += v.x + v.y
	}
	return e
}

// guardDefer: defer on a hot path.
func guardDefer(x int) (r int) {
	defer func() { r += x }()
	return x * 2
}

// Types whose first field is an int64 at different layouts: one conversion site sees more of
// them than a site keeps plans for (the megamorphic fallback of the pointer conversions).
type u0 struct{ a int64 }
type u1 struct{ a, b int64 }
type u2 struct {
	a int64
	b string
}
type u3 struct {
	a int64
	b []int
}
type u4 struct {
	a int64
	b [3]int8
}
type u5 struct {
	a int64
	b *int
}
type u6 struct {
	a int64
	b float64
}
type u7 struct {
	a int64
	b interface{}
}
type u8 struct {
	a int64
	b [2]int16
}
type u9 struct {
	a int64
	b bool
}

//go:noinline
func firstWord(p unsafe.Pointer) *int64 { return (*int64)(p) }

//go:noinline
func pair(p unsafe.Pointer) *[2]int64 { return (*[2]int64)(p) }

// guardUnsafe: unsafe.Pointer conversions, monomorphic (a backing store's elements at every
// position, interior pointers) and megamorphic, and accesses through the views they yield.
func guardUnsafe(vals []int64, many []unsafe.Pointer) int64 {
	var t int64
	for i := 0; i+1 < len(vals); i++ {
		t += (*pair(unsafe.Pointer(&vals[i])))[1] // one plan for element 0, one for all the others
		t += *firstWord(unsafe.Add(unsafe.Pointer(&vals[0]), 8*i))
	}
	var s struct {
		a int8
		b int32
		c int64
	}
	s.c = 7
	t += *(*int64)(unsafe.Pointer(&s.c)) + int64(*(*uint32)(unsafe.Pointer(&s.b)))
	hdr := (*[3]uintptr)(unsafe.Pointer(&vals)) // the slice header as words: loads through a view
	t += int64(hdr[1]) + int64(hdr[2])
	for _, p := range many {
		t += *firstWord(p)
	}
	return t
}

func main() {
	shapes := []Shape{Sq{2}, &Rect{2, 3}, Sq{4}}
	shapes8 := make([]Shape, 256)
	for i := range shapes8 {
		shapes8[i] = []Shape{Sq{i}, &Rect{i, 2}, tri{i, 4}, &circ{i}, hexa{i}, line(i), dot{}, &poly{i, 3}}[i%8]
	}
	ps := make([]point, 64)
	parts := make([]particle, 64)
	for i := range parts {
		parts[i] = particle{vec3{i, -i, 2 * i}, vec3{1, i & 3, -1}}
	}
	total := 0
	wideBuf := make([]byte, 256)
	for i := range wideBuf {
		wideBuf[i] = byte(i*29 + 3)
	}
	prog := []step{{0, 1, 3, 4}, {1, 2, 5, 6}, {0, 3, 7, 1}, {1, 0, 2, 9}}
	jumps := []int{3, 8, 5, 12, 7, 2, 9, 4}
	vals := make([]int64, 16)
	for i := range vals {
		vals[i] = int64(i * i)
	}
	many := []unsafe.Pointer{unsafe.Pointer(&u0{1}), unsafe.Pointer(&u1{2, 0}), unsafe.Pointer(&u2{3, "x"}),
		unsafe.Pointer(&u3{4, nil}), unsafe.Pointer(&u4{5, [3]int8{}}), unsafe.Pointer(&u5{6, nil}),
		unsafe.Pointer(&u6{7, 0}), unsafe.Pointer(&u7{8, nil}), unsafe.Pointer(&u8{9, [2]int16{}}),
		unsafe.Pointer(&u9{10, true})}
	for round := 0; round < 3000; round++ {
		total += guardCall(10)
		total += guardLoop(200)
		total += guardIface(shapes)
		total += guardIface8(shapes8[:64])
		total += guardStruct(ps)
		total += guardValues(parts)
		total += guardPtrs(parts[:16])
		total += guardAppend(40)
		total += guardMap(40)
		total += guardDefer(round)
		total += int(guardUnsafe(vals, many))
		total += guardGlobals()
		total += guardWhile(round % 2100)
		total += int(guardWide(wideBuf))
		total += guardGoto(prog, 64)
		total += guardCont(parts)
		total += guardPoll(100)
		total += guardJumps(jumps, 100)
	}
	fmt.Println(total)
	vals4k, ptrs := make([]particle, 4096), make([]particle, 256)
	if w := memStatsWindow(); w < 12<<10 {
		fmt.Println("ReadMemStats window under 12 KB: true")
	} else {
		fmt.Println("ReadMemStats window under 12 KB: false")
		fmt.Println("  smallest of 5 windows of two calls allocated", w, "bytes")
	}
	report("guardValues", func() { guardValues(vals4k) }, len(vals4k))
	report("guardPtrs", func() { guardPtrs(ptrs) }, len(ptrs))
	report("guardIface8", func() { guardIface8(shapes8) }, len(shapes8))
	report("guardGoto", func() { guardGoto(prog, 1024) }, 1024)
	report("guardCont", func() { guardCont(vals4k) }, len(vals4k))
}

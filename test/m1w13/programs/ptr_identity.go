// Pointer identity across the representations of one location. A pointer to
// the start of an object is the object itself when the runtime or a
// constant-offset address-of makes it (unsafe.SliceData, &arr, new, unsafe.Add
// back to the start, unsafe.Pointer from an integer) and an all-zero interior
// pointer when an address-of with a run-time offset does (&s[i], &pa[i],
// &p.f through such a pointer; docs/arch/performance.md §8.9). Every consumer
// of identity must see one pointer: ==, switch, interfaces, comparable type
// parameters, map keys (plain, in a struct, an array, an interface), method
// receivers (direct and promoted through an embedded pointer), atomic.Pointer
// and atomic.Value compare-and-swap, channels, uintptr, reflect, fmt's %p,
// weak pointers, finalizers. Each line prints what gc prints only if both
// representations are one pointer.
package main

import (
	"fmt"
	"reflect"
	"runtime"
	"sync/atomic"
	"unsafe"
	"weak"
)

type pair struct {
	a int64
	b *int64
}

type key struct {
	p *int64
	n int
}

func eq[T comparable](a, b T) bool { return a == b }

// is compares its receiver: &ts[i] taken implicitly by a method call.
func (p *pair) is(q *pair) bool { return p == q }

type outer struct{ *pair } // is promoted through an embedded pointer

type iser interface{ is(*pair) bool }

//go:noinline
func at(s []int64, i int) *int64 { return &s[i] }

func show(what string, ok bool) { fmt.Println(what, ok) }

func main() {
	s := make([]int64, 64) // large enough to be no tiny allocation (finalizers)
	start := unsafe.SliceData(s)
	for i := 0; i < 3; i++ { // the start through the dynamic-offset path, and its neighbours
		p := at(s, i)
		show(fmt.Sprint("== start, i=", i), p == start)
		show(fmt.Sprint("unsafe == start, i=", i), unsafe.Pointer(p) == unsafe.Pointer(start))
		show(fmt.Sprint("== Add(start), i=", i), unsafe.Pointer(p) == unsafe.Add(unsafe.Pointer(start), 8*i))
	}
	p0 := &s[0]
	show("== both ways", p0 == start && start == p0 && !(p0 != start))
	show("Add back to start", unsafe.Add(unsafe.Pointer(&s[1]), -8) == unsafe.Pointer(p0))
	show("from uintptr", (*int64)(unsafe.Pointer(uintptr(unsafe.Pointer(start)))) == p0)
	show("uintptr", uintptr(unsafe.Pointer(p0)) == uintptr(unsafe.Pointer(start)))
	switch p0 {
	case start:
		show("switch", true)
	default:
		show("switch", false)
	}
	show("interface", any(p0) == any(start))
	show("interface unsafe", any(unsafe.Pointer(p0)) == any(unsafe.Pointer(start)))
	show("comparable", eq(p0, start))

	// Map keys: one entry per location.
	m := map[*int64]int{start: 1}
	m[p0]++
	show("map key", len(m) == 1 && m[start] == 2)
	ma := map[any]int{start: 1}
	ma[p0]++
	show("map any key", len(ma) == 1 && ma[start] == 2)
	ms := map[key]int{{start, 7}: 1}
	ms[key{p0, 7}]++
	show("map struct key", len(ms) == 1 && ms[key{start, 7}] == 2)
	mr := map[[2]*int64]int{{start, nil}: 1}
	mr[[2]*int64{p0, nil}]++
	show("map array key", len(mr) == 1 && mr[[2]*int64{start, nil}] == 2)

	// A struct slice: the element's start, its first field, the backing's start.
	ts := make([]pair, 8)
	tstart := unsafe.SliceData(ts)
	show("struct elem", &ts[0] == tstart)
	show("first field", unsafe.Pointer(&ts[0].a) == unsafe.Pointer(tstart))
	e := &ts[0]
	show("field through elem", unsafe.Pointer(&e.a) == unsafe.Pointer(&tstart.a))
	show("receiver", ts[0].is(tstart) && tstart.is(&ts[0]))
	var i iser = outer{&ts[0]}
	show("promoted receiver", i.is(tstart))
	ts[1].b = start
	show("stored pointer", ts[1].b == p0)

	// An array variable and a new'd array: &arr vs &arr[i].
	var arr [4]int64
	for i := range arr {
		show(fmt.Sprint("array var, i=", i), unsafe.Pointer(&arr[i]) == unsafe.Add(unsafe.Pointer(&arr), 8*i))
	}
	pa := new([4]int64)
	j := len(s) - 64 // 0, not a constant
	show("new array", unsafe.Pointer(&pa[j]) == unsafe.Pointer(pa))
	show("slice to array pointer", (*[4]int64)(pa[:]) == pa && &(*[4]int64)(pa[:])[j] == &pa[0])

	// Atomics compare pointers, not instances.
	var ap atomic.Pointer[int64]
	ap.Store(p0)
	show("atomic.Pointer CAS", ap.CompareAndSwap(start, &s[1]) && ap.Load() == &s[1])
	var av atomic.Value
	av.Store(p0)
	show("atomic.Value CAS", av.CompareAndSwap(start, &s[2]) && av.Load() == any(&s[2]))

	// A channel carries the pointer.
	ch := make(chan *int64, 1)
	ch <- p0
	show("channel", <-ch == start)

	// reflect and fmt.
	show("reflect Pointer", reflect.ValueOf(p0).Pointer() == reflect.ValueOf(start).Pointer())
	show("reflect Equal", reflect.ValueOf(p0).Equal(reflect.ValueOf(start)))
	show("reflect Addr", reflect.ValueOf(s).Index(0).Addr().Interface() == any(start))
	show("reflect UnsafeAddr", reflect.ValueOf(s).Index(0).UnsafeAddr() == uintptr(unsafe.Pointer(p0)))
	show("%p", fmt.Sprintf("%p", p0) == fmt.Sprintf("%p", start))
	show("%v unsafe", fmt.Sprint(unsafe.Pointer(p0)) == fmt.Sprint(unsafe.Pointer(start)))

	// Weak pointers: one handle per location.
	w0, w1 := weak.Make(p0), weak.Make(start)
	show("weak", w0 == w1 && w0.Value() == start)

	// Finalizers: set through one representation, cleared through the other, then
	// set again (a finalizer still set is gc's fatal "finalizer already set").
	runtime.SetFinalizer(p0, func(*int64) {})
	runtime.SetFinalizer(start, nil)
	runtime.SetFinalizer(&s[0], func(*int64) {})
	runtime.SetFinalizer(start, nil)
	show("finalizer", true)
	runtime.KeepAlive(s)
}

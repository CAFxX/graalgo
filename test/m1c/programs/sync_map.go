//m1c:requires descriptors

// sync.Map (internal/sync.HashTrieMap, upstream's source): Store, Load,
// LoadOrStore, LoadAndDelete, Swap, CompareAndSwap, CompareAndDelete, Range,
// Clear, under concurrent writers.
package main

import "sync"

func main() {
	var m sync.Map
	var wg sync.WaitGroup
	for g := 0; g < 8; g++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := 0; i < 200; i++ {
				m.Store(g*1000+i, i)
			}
		}()
	}
	wg.Wait()
	n := 0
	m.Range(func(k, v any) bool { n++; return true })
	println("entries", n)
	v, loaded := m.LoadOrStore("a", 1)
	println(v.(int), loaded)
	v, loaded = m.LoadOrStore("a", 2)
	println(v.(int), loaded)
	old, ok := m.Swap("a", 3)
	println(old.(int), ok)
	println(m.CompareAndSwap("a", 3, 4), m.CompareAndSwap("a", 3, 5))
	println(m.CompareAndDelete("a", 5), m.CompareAndDelete("a", 4))
	v, loaded = m.LoadAndDelete(7)
	println(v.(int), loaded)
	_, ok = m.Load(7)
	println(ok)
	m.Clear()
	n = 0
	m.Range(func(k, v any) bool { n++; return true })
	println("after clear", n)
	edges()
}

// edges: operations on missing keys leave the map alone and report nil, a
// delete keeps the other entries, and nil is a legal key and value.
func edges() {
	var m sync.Map
	v, ok := m.Load("k")
	println(v == nil, ok)
	v, ok = m.LoadAndDelete("k")
	println(v == nil, ok)
	println(m.CompareAndSwap("k", "a", "b"), m.CompareAndDelete("k", "a"))
	v, ok = m.Swap("k", "a")
	println(v == nil, ok)
	println(m.CompareAndSwap("k", "x", "b"), m.CompareAndDelete("k", "x"))
	v, ok = m.Load("k")
	println(v.(string), ok)
	println(m.CompareAndSwap("k", "a", "b"))
	v, ok = m.Load("k")
	println(v.(string), ok)
	m.Store("other", 1)
	m.Delete("k")
	_, ok = m.Load("k")
	v, ok2 := m.Load("other")
	println(ok, v.(int), ok2)
	m.Store(nil, "v")
	v, ok = m.Load(nil)
	println(v.(string), ok)
	m.Store("nil value", nil)
	v, ok = m.Load("nil value")
	println(v == nil, ok)
}

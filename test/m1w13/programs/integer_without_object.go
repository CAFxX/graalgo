// An integer that names no live object converts to a raw address: gc builds
// the pointer and faults only when it is used (its -d=checkptr would trap).
package main

import "unsafe"

var addr uintptr = 0xdead0000

func main() {
	println(unsafe.Pointer(uintptr(0)) == nil)
	p := unsafe.Pointer(addr)
	println(p != nil)
	println(uintptr(p) == addr, unsafe.Add(p, 16) == unsafe.Pointer(addr+16), p == unsafe.Pointer(addr))
	m := map[unsafe.Pointer]int{p: 1}
	println(m[unsafe.Pointer(addr)])
}

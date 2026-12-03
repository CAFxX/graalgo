// unsafe.Add past the end of the object and back: the end pointer is the
// object's, a pointer far past it is a raw address that converts back to its
// integer (gc computes it freely; only -d=checkptr would trap, m3-plan G4).
package main

import "unsafe"

func main() {
	xs := make([]int64, 4)
	end := unsafe.Add(unsafe.Pointer(&xs[0]), 32)
	println(uintptr(end)-uintptr(unsafe.Pointer(&xs[0])), *(*int64)(unsafe.Add(end, -8)))
	far := unsafe.Add(unsafe.Pointer(&xs[0]), 4096)
	println(far != nil)
}

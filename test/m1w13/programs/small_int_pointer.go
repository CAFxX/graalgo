// An arithmetic result in the first 4096 addresses is a non-resolving
// integer: graalgo does not reproduce gc -d=checkptr's "computed bad pointer
// value" where it is computed (GG-0075, docs/arch/limitations.md), so it
// behaves as gc without checkptr until the pointer is dereferenced.
package main

import "unsafe"

var sink *int64

func main() {
	x := new(int64)
	sink = x
	p := unsafe.Pointer(x)
	q := unsafe.Pointer(uintptr(p) - uintptr(p) + 8)
	println(q != nil, uintptr(q), q == unsafe.Pointer(uintptr(8)))
}

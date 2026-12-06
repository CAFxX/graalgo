// The extent check of a conversion belongs to the object, not to the site: a conversion that
// was fine for a long backing store still stops for a short one of the same element type
// (a conversion cache keyed on the layout type alone answered the second without the check).
package main

import "unsafe"

//go:noinline
func head(p unsafe.Pointer) *[4]int64 { return (*[4]int64)(p) }

var sink [][]int64 // heap allocations: gc's checkptr does not check stack objects

func main() {
	long := make([]int64, 8)
	short := make([]int64, 2)
	sink = [][]int64{long, short}
	for i := 0; i < 3; i++ {
		println(head(unsafe.Pointer(&long[0])) != nil)
	}
	println(head(unsafe.Pointer(&short[0])) != nil)
}

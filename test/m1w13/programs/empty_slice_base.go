package main

import "unsafe"

// An empty result of slicing keeps the operand's data pointer (gc never makes
// a past-the-end pointer): a string, a byte slice and an int slice sliced to
// length or capacity 0 at the end, and substrings made before the first
// unsafe.StringData of their string share its storage.

func strBase(s, of string) uintptr {
	return uintptr(unsafe.Pointer(unsafe.StringData(s))) - uintptr(unsafe.Pointer(unsafe.StringData(of)))
}

func main() {
	x := string([]byte("hello"))
	sub := x[1:]
	mid := x[2:4]
	end := x[5:]
	five := 5
	println(strBase(sub, x), strBase(mid, x), strBase(end, x) < 5, len(x[five:five]))

	b := []byte("bytes")
	e := b[5:]
	println(uintptr(unsafe.Pointer(unsafe.SliceData(e)))-uintptr(unsafe.Pointer(&b[0])) < 5, len(e), cap(e))
	ints := []int{1, 2, 3, 4, 5}
	ie := ints[2:2:2]
	println(uintptr(unsafe.Pointer(unsafe.SliceData(ie)))-uintptr(unsafe.Pointer(&ints[0])) < 5*8, len(ie), cap(ie))
	var arr [4]int
	ae := arr[4:]
	println(uintptr(unsafe.Pointer(unsafe.SliceData(ae)))-uintptr(unsafe.Pointer(&arr[0])) < 4*8)
}

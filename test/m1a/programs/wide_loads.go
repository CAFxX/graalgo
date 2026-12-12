// Load combining (performance.md §8.12): an OR of shifted byte loads of one
// byte slice or string local is read as one 2-, 4- or 8-byte word. The
// shapes: little- and big-endian, every width, signed and wider result types,
// strings, offsets past zero, a captured slice; the near misses that must not
// combine (a byte missing or repeated, a wrong shift, two slices, int8
// elements, an extra term); and short operands, whose panic must name the
// first index out of range in evaluation order, as written.
package main

func le16(b []byte) uint16 { return uint16(b[0]) | uint16(b[1])<<8 }
func be16(b []byte) uint16 { return uint16(b[1]) | uint16(b[0])<<8 }
func le32(b []byte) uint32 {
	return uint32(b[0]) | uint32(b[1])<<8 | uint32(b[2])<<16 | uint32(b[3])<<24
}
func be32(b []byte) uint32 {
	return uint32(b[3]) | uint32(b[2])<<8 | uint32(b[1])<<16 | uint32(b[0])<<24
}
func le64(b []byte) uint64 {
	return uint64(b[0]) | uint64(b[1])<<8 | uint64(b[2])<<16 | uint64(b[3])<<24 |
		uint64(b[4])<<32 | uint64(b[5])<<40 | uint64(b[6])<<48 | uint64(b[7])<<56
}
func be64(b []byte) uint64 {
	return uint64(b[7]) | uint64(b[6])<<8 | uint64(b[5])<<16 | uint64(b[4])<<24 |
		uint64(b[3])<<32 | uint64(b[2])<<40 | uint64(b[1])<<48 | uint64(b[0])<<56
}

// The terms in another order: still one word.
func le32Shuffled(b []byte) uint32 {
	return uint32(b[2])<<16 | uint32(b[0]) | uint32(b[3])<<24 | uint32(b[1])<<8
}

// At an offset, signed results (the top byte sets the sign), a wider result.
func at3(b []byte) int32 { return int32(b[3]) | int32(b[4])<<8 | int32(b[5])<<16 | int32(b[6])<<24 }
func s16(b []byte) int16 { return int16(b[1]) | int16(b[0])<<8 }
func s64(b []byte) int64 {
	return int64(b[0]) | int64(b[1])<<8 | int64(b[2])<<16 | int64(b[3])<<24 | int64(b[4])<<32 | int64(b[5])<<40 | int64(b[6])<<48 | int64(b[7])<<56
}
func wide(b []byte) uint64 {
	return uint64(b[0]) | uint64(b[1])<<8 | uint64(b[2])<<16 | uint64(b[3])<<24
}
func str32(s string) uint32 {
	return uint32(s[0]) | uint32(s[1])<<8 | uint32(s[2])<<16 | uint32(s[3])<<24
}
func strBE64(s string) uint64 {
	return uint64(s[9]) | uint64(s[8])<<8 | uint64(s[7])<<16 | uint64(s[6])<<24 |
		uint64(s[5])<<32 | uint64(s[4])<<40 | uint64(s[3])<<48 | uint64(s[2])<<56
}

// Near misses: each must keep the operation as written.
func missing(b []byte) uint32 { return uint32(b[0]) | uint32(b[1])<<8 | uint32(b[3])<<24 }
func repeated(b []byte) uint32 {
	return uint32(b[0]) | uint32(b[1])<<8 | uint32(b[1])<<16 | uint32(b[3])<<24
}
func badShift(b []byte) uint32 {
	return uint32(b[0]) | uint32(b[1])<<8 | uint32(b[2])<<17 | uint32(b[3])<<24
}
func twoSlices(b, c []byte) uint16 { return uint16(b[0]) | uint16(c[1])<<8 }
func signedElems(b []int8) int32 {
	return int32(b[0]) | int32(b[1])<<8 | int32(b[2])<<16 | int32(b[3])<<24
}
func extra(b []byte, x uint32) uint32 {
	return uint32(b[0]) | uint32(b[1])<<8 | uint32(b[2])<<16 | uint32(b[3])<<24 | x
}
func narrow(b []byte) uint16 {
	return uint16(b[0]) | uint16(b[1])<<8 | uint16(b[2])<<16 | uint16(b[3])<<24
}

func try(name string, f func()) {
	defer func() {
		if r := recover(); r != nil {
			println(name, "panic:", r.(interface{ Error() string }).Error())
		}
	}()
	f()
}

func main() {
	b := make([]byte, 16)
	for i := range b {
		b[i] = byte(i*37 + 0x81)
	}
	var sum uint64
	// Hot enough to be compiled; the result is the same either way.
	for r := 0; r < 3000; r++ {
		for o := 0; o+8 <= len(b); o++ {
			w := b[o:]
			sum += uint64(le16(w)) + uint64(be16(w)) + uint64(le32(w)) + uint64(be32(w)) + le64(w) ^ be64(w)
			sum += uint64(le32Shuffled(w)) + wide(w)
		}
		b[r%16]++
	}
	println("sum", sum)
	println(le16(b), be16(b), le32(b), be32(b), le64(b), be64(b), le32Shuffled(b))
	println(at3(b), s16(b), s64(b), wide(b))
	s := "0123456789abcdef\xff\xfe"
	println(str32(s), str32(s[14:]), strBE64(s), strBE64(s[8:]))
	println(missing(b), repeated(b), badShift(b), twoSlices(b, b[5:]), extra(b, 1<<31), narrow(b))
	println(signedElems([]int8{-1, 2, -3, 4}))

	// A captured slice (its local is boxed).
	c := b[2:12]
	get := func() uint64 {
		return uint64(c[0]) | uint64(c[1])<<8 | uint64(c[2])<<16 | uint64(c[3])<<24 | uint64(c[4])<<32 | uint64(c[5])<<40 | uint64(c[6])<<48 | uint64(c[7])<<56
	}
	println(get())
	c = c[1:]
	println(get())

	// Short operands: the first index out of range, as written.
	for n := 0; n <= 8; n++ {
		w := b[:n]
		try("le16", func() { println(le16(w)) })
		try("be16", func() { println(be16(w)) })
		try("le32", func() { println(le32(w)) })
		try("be32", func() { println(be32(w)) })
		try("le64", func() { println(le64(w)) })
		try("be64", func() { println(be64(w)) })
		try("le32Shuffled", func() { println(le32Shuffled(w)) })
	}
	try("at3", func() { println(at3(b[:6])) })
	try("str32", func() { println(str32("abc")) })
	try("strBE64", func() { println(strBE64("0123456")) })
	var nilSlice []byte
	try("nil", func() { println(le64(nilSlice)) })
	try("capped", func() { println(le64(b[:4:16])) })
}

// fmt printing of arrays and slices with narrow element kinds
// (int8/uint8/int16/uint16), nested, through fmt's reflect walk (debt-paydown,
// 2026-11-18: it crashed with "ClassCastException: [I cannot be cast to
// [B"). Unsigned array elements stay below the high bit as in the original
// (BUG-0003 in docs/dev/bugs.md). Prints every result and exits 1 on a
// mismatch. Converted from test/regression/narrow-array-fmt (m3-plan
// decision 3).
package main

import (
	"fmt"
	"os"
)

func main() {
	cases := []struct {
		got, want string
	}{
		{fmt.Sprint([2]uint8{5, 127}), "[5 127]"},
		{fmt.Sprint([2]int8{-3, 7}), "[-3 7]"},
		{fmt.Sprint([2]uint16{32767, 1}), "[32767 1]"},
		{fmt.Sprint([]uint8{250, 1}), "[250 1]"},
		{fmt.Sprint([2]int16{-32768, 2}), "[-32768 2]"},
		{fmt.Sprint([][]uint8{{1, 2}}), "[[1 2]]"},
		{fmt.Sprint([2][2]uint8{{1, 2}, {3, 4}}), "[[1 2] [3 4]]"},
		{fmt.Sprintf("%v", [2][2][2][2]uint8{}), "[[[[0 0] [0 0]] [[0 0] [0 0]]] [[[0 0] [0 0]] [[0 0] [0 0]]]]"},
	}
	failed := false
	for i, c := range cases {
		fmt.Printf("case %d: %s\n", i, c.got)
		if c.got != c.want {
			fmt.Printf("FAIL case %d: got %q, want %q\n", i, c.got, c.want)
			failed = true
		}
	}
	if failed {
		os.Exit(1)
	}
}

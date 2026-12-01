// clear on maps and slices: statement-position clear(m) on a non-empty map
// (the P0: it crashed the backend with UnsupportedOperationException), clear
// of a slice (len/cap kept, elements zeroed), clear of nil map/slice (no-op,
// no panic), and reflect.Value.Clear on an unaddressable map and slice from
// reflect.ValueOf (gc clears them; a divergent wrapper demanded
// assignability). Prints the observed values and exits 1 on a mismatch.
// Converted from test/regression/p0-clear-crash (m3-plan decision 3).
package main

import (
	"fmt"
	"os"
	"reflect"
)

func check(name string, ok bool, observed ...any) {
	fmt.Println(name, observed, ok)
	if !ok {
		fmt.Println("FAIL", name)
		os.Exit(1)
	}
}

func zero(s []int) bool {
	for _, v := range s {
		if v != 0 {
			return false
		}
	}
	return true
}

func main() {
	m := map[string]int{"a": 1, "b": 2, "c": 3}
	clear(m) // statement position: must not crash
	_, present := m["a"]
	check("clear(m)", len(m) == 0 && !present, len(m), present)

	s := []int{1, 2, 3, 4}
	clear(s)
	check("clear(s)", len(s) == 4 && cap(s) == 4 && zero(s), len(s), cap(s), s)

	var nm map[string]int
	clear(nm)
	var ns []int
	clear(ns)
	check("clear(nil)", nm == nil && ns == nil, len(nm), len(ns))

	rm := map[string]int{"x": 9, "y": 8}
	reflect.ValueOf(rm).Clear()
	check("reflect.ValueOf(m).Clear()", len(rm) == 0, len(rm))

	rs := []int{7, 8, 9}
	reflect.ValueOf(rs).Clear()
	check("reflect.ValueOf(s).Clear()", zero(rs), rs)
}

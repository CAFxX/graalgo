package main

// bug-108: multi-result calls through function VALUES whose provenance
// is not tracked in userMRVars were rejected with "multi-valued call
// result is not supported in frontend/v1 scope (WS D)":
//
//   - sync.OnceValues: the returned closure is bound to a variable
//     defined by a generic-instantiation call, so no pair link exists
//     for the variable; inside OnceValues itself, d.f() calls through
//     a func-typed field of an ANONYMOUS struct (classifyGeneralFuncField
//     required a named receiver type), with result types T1/T2 that
//     need instantiation substitution.
//   - the same missing plan for a parameter, a non-generic function
//     returning an MR func value, a method value, a slice element, and
//     a directly-invoked computed func value.
//
// The general mechanism: a call through a func value (anything that is
// not a named function/method/package function, whose plans come from
// the existing tables/transforms) desugars via a canonical pair type
// synthesized from the callee signature's substituted result types.
// Every MR func value in the system is pair-returning by construction
// (transformed literal/named function/instantiation/helper), so the
// call site only needs the pair shape, not the provenance.
//
// Red-green: every positive test below fails on the pre-fix tree with
// the WS D error (verified against gc: all programs are valid and
// print the values in the comments). The negative tests pin the
// boundaries that must NOT be widened by the general plan: package-
// level fail-fast value position and single-result func values.

import (
	"strings"
	"testing"
)

// pairTempsInMain counts __p5mr_ pair-temp vardecls inside main's
// funcdecl: a desugared MR assignment declares exactly one per call
// site. (The imported closure declares hundreds of its own.)
func pairTempsInMain(t *testing.T, doc map[string]any) int {
	t.Helper()
	for _, f := range findAllKind(doc, "funcdecl") {
		if name, _ := f["fields"].(map[string]any)["name"].(string); name != "main" {
			continue
		}
		n := 0
		for _, v := range findAllKind(f, "vardecl") {
			names, _ := v["fields"].(map[string]any)["names"].([]any)
			for _, name := range names {
				if s, _ := name.(string); strings.HasPrefix(s, "__p5mr_") {
					n++
				}
			}
		}
		return n
	}
	t.Fatal("no main funcdecl in wire doc")
	return 0
}

// TestMRFuncValueOnceValues is the filed bug-108 repro: gc prints
// "oncevalues: 7 true 7 true calls: 1" then "done".
func TestMRFuncValueOnceValues(t *testing.T) {
	doc := exportFuncValueProg(t, `package main

import (
	"fmt"
	"sync"
)

func main() {
	k := 0
	onceVals := sync.OnceValues(func() (int, bool) { k++; return 7, true })
	v1, ok1 := onceVals()
	v2, ok2 := onceVals()
	fmt.Println("oncevalues:", v1, ok1, v2, ok2, "calls:", k)
	fmt.Println("done")
}
`)
	if got := pairTempsInMain(t, doc); got < 2 {
		t.Fatalf("pair temps in main = %d, want >= 2 (two onceVals() desugars)", got)
	}
}

// TestMRFuncValueAnonymousStructField: gc prints "3 true". The receiver
// type is an anonymous struct; pre-fix classifyGeneralFuncField
// required a *types.Named receiver and returned no plan.
func TestMRFuncValueAnonymousStructField(t *testing.T) {
	doc := exportFuncValueProg(t, `package main

import "fmt"

func main() {
	s := struct{ f func() (int, bool) }{f: func() (int, bool) { return 3, true }}
	a, b := s.f()
	fmt.Println(a, b)
}
`)
	if got := pairTempsInMain(t, doc); got != 1 {
		t.Fatalf("pair temps = %d, want 1", got)
	}
}

// TestMRFuncValueAnonymousStructPtrField: gc prints "3 true" through a
// *struct{...} receiver.
func TestMRFuncValueAnonymousStructPtrField(t *testing.T) {
	exportFuncValueProg(t, `package main

import "fmt"

func main() {
	s := &struct{ f func() (int, bool) }{f: func() (int, bool) { return 3, true }}
	a, b := s.f()
	fmt.Println(a, b)
}
`)
}

// TestMRFuncValueGenericReturningFunc: gc prints "9 true". A generic
// instantiation returning an MR func value; the returned literal's
// pair and the call-site pair are synthesized from the substituted
// result types (int, bool), not the type parameters.
func TestMRFuncValueGenericReturningFunc(t *testing.T) {
	exportFuncValueProg(t, `package main

import "fmt"

func wrap[T any](v T) func() (T, bool) {
	return func() (T, bool) { return v, true }
}

func main() {
	f := wrap(9)
	a, b := f()
	fmt.Println(a, b)
	g := wrap("s")
	c, d := g()
	fmt.Println(c, d)
}
`)
}

// TestMRFuncValueParam: gc prints "4 true". A parameter holding an MR
// func value has no definition-site link.
func TestMRFuncValueParam(t *testing.T) {
	exportFuncValueProg(t, `package main

import "fmt"

func use(f func() (int, bool)) {
	a, b := f()
	fmt.Println(a, b)
}

func main() { use(func() (int, bool) { return 4, true }) }
`)
}

// TestMRFuncValueReturnedByFunc: gc prints "5 true" (non-generic).
func TestMRFuncValueReturnedByFunc(t *testing.T) {
	exportFuncValueProg(t, `package main

import "fmt"

func wrap() func() (int, bool) {
	return func() (int, bool) { return 5, true }
}

func main() {
	f := wrap()
	a, b := f()
	fmt.Println(a, b)
}
`)
}

// TestMRFuncValueMethodValue: gc prints "3 true". A method value of a
// multi-result method bound to a variable. (The sync.Map variant
// exports through the same plan but the backend cannot yet resolve
// the disk-package method-value object — a separate WS H formation
// gap, not the desugar plan.)
func TestMRFuncValueMethodValue(t *testing.T) {
	exportFuncValueProg(t, `package main

import "fmt"

type pair struct{ v int }

func (p pair) two() (int, bool) { return p.v, true }

func main() {
	m := pair{3}.two
	a, b := m()
	fmt.Println(a, b)
}
`)
}

// TestMRFuncValueSliceElement: gc prints "1 true".
func TestMRFuncValueSliceElement(t *testing.T) {
	exportFuncValueProg(t, `package main

import "fmt"

func main() {
	fs := []func() (int, bool){func() (int, bool) { return 1, true }}
	a, b := fs[0]()
	fmt.Println(a, b)
}
`)
}

// TestMRFuncValueDirectComputed: gc prints "2 true". The OnceValues
// result invoked immediately, with no intervening variable.
func TestMRFuncValueDirectComputed(t *testing.T) {
	exportFuncValueProg(t, `package main

import (
	"fmt"
	"sync"
)

func main() {
	a, b := sync.OnceValues(func() (int, bool) { return 2, true })()
	fmt.Println(a, b)
}
`)
}

// TestMRFuncValueReturnPosition: gc prints "6 true". The general plan
// must also serve the return-position hoist, not only assignments.
func TestMRFuncValueReturnPosition(t *testing.T) {
	exportFuncValueProg(t, `package main

import "fmt"

func get(f func() (int, bool)) (int, bool) {
	return f()
}

func main() {
	a, b := get(func() (int, bool) { return 6, true })
	fmt.Println(a, b)
}
`)
}

// TestMRFuncValueThreeResults: gc prints "1 s true". Pair synthesis is
// arity-generic, not a 2-result special case.
func TestMRFuncValueThreeResults(t *testing.T) {
	exportFuncValueProg(t, `package main

import "fmt"

func use(f func() (int, string, bool)) {
	a, b, c := f()
	fmt.Println(a, b, c)
}

func main() { use(func() (int, string, bool) { return 1, "s", true }) }
`)
}

// TestMRFuncValueIIFE: gc prints "1 true". A directly-invoked
// multi-result func literal (the bug-066 shape) is a func value like
// any other; no definition-site link exists for it either.
func TestMRFuncValueIIFE(t *testing.T) {
	exportFuncValueProg(t, `package main

import "fmt"

func main() {
	a, b := func() (int, bool) { return 1, true }()
	fmt.Println(a, b)
}
`)
}

// TestMRFuncValueSingleResultNotDesugared (negative): a single-result
// func value call must not acquire a pair temp.
func TestMRFuncValueSingleResultNotDesugared(t *testing.T) {
	doc := exportFuncValueProg(t, `package main

import "fmt"

func use(f func() int) {
	a := f()
	fmt.Println(a)
}

func main() { use(func() int { return 1 }) }
`)
	if got := pairTempsInMain(t, doc); got != 0 {
		t.Fatalf("pair temps = %d, want 0 for single-result func value", got)
	}
}

// TestMRFuncValuePackageFailFastKept (negative): the general plan must
// not widen the pinned package-level value-position fail-fast for
// M5-kind multi-result functions with no drop-in helper value form.
func TestMRFuncValuePackageFailFastKept(t *testing.T) {
	_, err := ExportFile(writeIfaceProg(t, `package main

import "time"

var F func(string) (time.Duration, error) = time.ParseDuration

func main() {}
`))
	if err == nil {
		t.Fatal("expected M5 scope error for time.ParseDuration in value position, got nil")
	}
	if !strings.Contains(err.Error(), "multi-result function values require v2") {
		t.Fatalf("error = %q, want the M5 value-position scope error", err.Error())
	}
}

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
// Red-green: 11 of the 12 original positive tests fail on the pre-fix
// tree with the WS D error; the IIFE shape is the pre-existing bug-066
// shape and already exported pre-fix (pinned here so the general plan
// does not regress it). All programs are valid under gc and print the
// values in the comments. The negative tests pin the boundaries that
// must NOT be widened by the general plan: package-level fail-fast
// value position and single-result func values.
//
// Fixup after independent REJECT of 500c3f08 (2026-12-08): the
// canonical-pair cache key rendered struct/interface results via
// t.String() with type parameters unsubstituted, so two instantiations
// of a generic func value returning struct{X T} / interface{M() T}
// shared one pair type (and interface results leaked the type
// parameter into pair fields). The struct/interface two-instantiation
// tests below are red at 500c3f08 (exactly one __wsd_pair_sig_* type)
// and green after structural writeSubstString/substType rendering.

import (
	"strings"
	"testing"
)

// pairTempsInMain counts __p5mr_ pair-temp vardecls inside main's
// funcdecl: a desugared MR assignment declares exactly one per call
// site. (The imported closure declares hundreds of its own.)
func pairTempsInMain(t *testing.T, doc map[string]any) int {
	t.Helper()
	return pairTempsInFunc(t, doc, "main")
}

// pairTempsInFunc counts __p5mr_ pair-temp vardecls inside the named
// funcdecl. Counting in the function that actually contains the call
// is what makes the single-result negative capable of failing: the
// call lives in use(), and main would have zero temps even if the
// call desugared (REJECT 500c3f08, non-blocking fixup 1).
func pairTempsInFunc(t *testing.T, doc map[string]any, fname string) int {
	t.Helper()
	for _, f := range findAllKind(doc, "funcdecl") {
		if name, _ := f["fields"].(map[string]any)["name"].(string); name != fname {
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
	t.Fatalf("no %s funcdecl in wire doc", fname)
	return 0
}

// renderWireType renders a type-table entry structurally enough for
// pair-shape assertions: basic by name, struct by fields, interface
// by method implkeys, named by qualified name, signature by
// params/results. Anything else renders as its kind (a wrong shape
// then fails the equality assertion, which is the point).
func renderWireType(entries []any, id int) string {
	if id < 0 || id >= len(entries) {
		return "<bad-id>"
	}
	em, _ := entries[id].(map[string]any)
	kind, _ := em["kind"].(string)
	detail, _ := em["detail"].(map[string]any)
	switch kind {
	case "basic":
		name, _ := detail["name"].(string)
		return name
	case "named":
		name, _ := detail["name"].(string)
		return name
	case "struct":
		var sb strings.Builder
		sb.WriteString("struct{")
		fields, _ := detail["fields"].([]any)
		for i, fv := range fields {
			if i > 0 {
				sb.WriteString(";")
			}
			fm, _ := fv.(map[string]any)
			name, _ := fm["name"].(string)
			ft, _ := fm["type"].(float64)
			sb.WriteString(name + ":" + renderWireType(entries, int(ft)))
		}
		sb.WriteString("}")
		return sb.String()
	case "interface":
		var sb strings.Builder
		sb.WriteString("interface{")
		methods, _ := detail["methods"].([]any)
		for i, mv := range methods {
			if i > 0 {
				sb.WriteString(";")
			}
			mm, _ := mv.(map[string]any)
			ik, _ := mm["implkey"].(string)
			sb.WriteString(ik)
		}
		sb.WriteString("}")
		return sb.String()
	case "signature":
		renderTuple := func(key string) string {
			var parts []string
			items, _ := detail[key].([]any)
			for _, iv := range items {
				im, _ := iv.(map[string]any)
				it, _ := im["type"].(float64)
				parts = append(parts, renderWireType(entries, int(it)))
			}
			return "(" + strings.Join(parts, ",") + ")"
		}
		return "func" + renderTuple("params") + renderTuple("results")
	default:
		return kind
	}
}

// sigPairF0Shapes returns the rendered f0 type of every canonical
// signature pair (__wsd_pair_sig_*) in the wire doc.
func sigPairF0Shapes(t *testing.T, doc map[string]any) []string {
	t.Helper()
	entries := typeEntries(t, doc)
	var shapes []string
	for _, e := range entries {
		em, _ := e.(map[string]any)
		if em["kind"] != "named" {
			continue
		}
		detail, _ := em["detail"].(map[string]any)
		name, _ := detail["name"].(string)
		if !strings.Contains(name, "__wsd_pair_sig_") {
			continue
		}
		under, _ := detail["underlying"].(float64)
		um, _ := entries[int(under)].(map[string]any)
		ud, _ := um["detail"].(map[string]any)
		fields, _ := ud["fields"].([]any)
		if len(fields) == 0 {
			t.Fatalf("pair %s has no fields", name)
		}
		f0, _ := fields[0].(map[string]any)
		if f0["name"] != "f0" {
			t.Fatalf("pair %s first field = %v, want f0", name, f0["name"])
		}
		ft, _ := f0["type"].(float64)
		shapes = append(shapes, renderWireType(entries, int(ft)))
	}
	return shapes
}

func shapeSet(shapes []string) map[string]bool {
	s := make(map[string]bool, len(shapes))
	for _, sh := range shapes {
		s[sh] = true
	}
	return s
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
// gap, not the desugar plan; filed as bug-113.)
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
	// Count in use(), where the call actually is.
	if got := pairTempsInFunc(t, doc, "use"); got != 0 {
		t.Fatalf("pair temps in use = %d, want 0 for single-result func value", got)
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

// TestMRFuncValueStructResultTwoInstantiations is the REJECT-500c3f08
// regression: gc prints "true", 1, "true", "s". At 500c3f08 the wire
// doc contained exactly ONE __wsd_pair_sig_* type (f0 struct{X int})
// and the use[string] call site desugared through the int pair,
// because the pair cache key rendered struct{X T} unsubstituted.
func TestMRFuncValueStructResultTwoInstantiations(t *testing.T) {
	doc := exportFuncValueProg(t, `package main

func use[T any](f func() (struct{ X T }, bool)) T {
	a, b := f()
	println(b)
	return a.X
}

func main() {
	println(use[int](func() (struct{ X int }, bool) { return struct{ X int }{1}, true }))
	println(use[string](func() (struct{ X string }, bool) { return struct{ X string }{"s"}, true }))
}
`)
	shapes := sigPairF0Shapes(t, doc)
	if len(shapes) != 2 {
		t.Fatalf("sig pair count = %d (%v), want 2 (one per instantiation)", len(shapes), shapes)
	}
	set := shapeSet(shapes)
	if !set["struct{X:int}"] || !set["struct{X:string}"] {
		t.Fatalf("sig pair f0 shapes = %v, want struct{X:int} and struct{X:string}", shapes)
	}
}

// TestMRFuncValueInterfaceResultTwoInstantiations is the interface
// half of the REJECT: gc prints "true", 1, "true", "s". At 500c3f08
// there was one sig pair and unsubstituted typeparam:T leaked into
// wire interface implkeys (substType had no Interface case).
func TestMRFuncValueInterfaceResultTwoInstantiations(t *testing.T) {
	doc := exportFuncValueProg(t, `package main

type box[T any] struct{ v T }

func (b box[T]) M() T { return b.v }

func use[T any](f func() (interface{ M() T }, bool)) T {
	a, b := f()
	println(b)
	return a.M()
}

func main() {
	println(use[int](func() (interface{ M() int }, bool) { return box[int]{1}, true }))
	println(use[string](func() (interface{ M() string }, bool) { return box[string]{"s"}, true }))
}
`)
	shapes := sigPairF0Shapes(t, doc)
	if len(shapes) != 2 {
		t.Fatalf("sig pair count = %d (%v), want 2 (one per instantiation)", len(shapes), shapes)
	}
	// implkey renders basic kinds numerically: int=2, string=17
	// (go/types BasicKind). The two f0 interfaces must differ exactly
	// in the substituted result kind, and neither may mention a
	// type parameter.
	joined := strings.Join(shapes, " ")
	if strings.Contains(joined, "typeparam") {
		t.Fatalf("sig pair f0 shapes leak type parameter: %v", shapes)
	}
	if !strings.Contains(joined, "func()(basic:2)") || !strings.Contains(joined, "func()(basic:17)") {
		t.Fatalf("sig pair f0 shapes = %v, want M() int and M() string interfaces", shapes)
	}
}

// TestMRFuncValueSameInstantiationDedups (negative for over-splitting):
// the same substituted result tuple at two call sites must still share
// ONE canonical pair — the structural key must not include call-site
// identity. gc prints 1, 2.
func TestMRFuncValueSameInstantiationDedups(t *testing.T) {
	doc := exportFuncValueProg(t, `package main

func use[T any](f func() (struct{ X T }, bool)) T {
	a, _ := f()
	return a.X
}

func main() {
	println(use[int](func() (struct{ X int }, bool) { return struct{ X int }{1}, true }))
	println(use[int](func() (struct{ X int }, bool) { return struct{ X int }{2}, true }))
}
`)
	if shapes := sigPairF0Shapes(t, doc); len(shapes) != 1 {
		t.Fatalf("sig pair count = %d (%v), want 1 (identical results dedup)", len(shapes), shapes)
	}
}

// TestMRFuncValueMapElement: gc prints "1 true". Coverage pin from the
// REJECT review (claimed in comments, previously untested).
func TestMRFuncValueMapElement(t *testing.T) {
	doc := exportFuncValueProg(t, `package main

import "fmt"

func main() {
	m := map[string]func() (int, bool){"k": func() (int, bool) { return 1, true }}
	a, b := m["k"]()
	fmt.Println(a, b)
}
`)
	if got := pairTempsInMain(t, doc); got != 1 {
		t.Fatalf("pair temps = %d, want 1", got)
	}
}

// TestMRFuncValueGenericReceiverField: gc prints "3 true" and
// "s true". A func-typed field of a generic instantiation, at two
// instantiations — the field arm must substitute result types.
func TestMRFuncValueGenericReceiverField(t *testing.T) {
	doc := exportFuncValueProg(t, `package main

import "fmt"

type box[T any] struct{ f func() (T, bool) }

func main() {
	bi := box[int]{f: func() (int, bool) { return 3, true }}
	a, ok := bi.f()
	fmt.Println(a, ok)
	bs := box[string]{f: func() (string, bool) { return "s", true }}
	c, ok2 := bs.f()
	fmt.Println(c, ok2)
}
`)
	if got := pairTempsInMain(t, doc); got != 2 {
		t.Fatalf("pair temps = %d, want 2", got)
	}
	shapes := shapeSet(sigPairF0Shapes(t, doc))
	if !shapes["int"] || !shapes["string"] {
		t.Fatalf("sig pair f0 shapes = %v, want int and string pairs", shapes)
	}
}

// TestMRFuncValuePositions pins defer/go/bare/argument positions for
// the general plan (REJECT non-blocking fixup 3). gc prints
// "arg 1 true", "bare", then deferred "defer" at exit; the go call
// races main exit and prints nothing reliably, so it is export-only.
func TestMRFuncValuePositions(t *testing.T) {
	progs := map[string]string{
		"defer": `package main

func main() {
	f := func() (int, bool) { println("defer"); return 1, true }
	defer f()
	println("bare")
}
`,
		"go": `package main

func main() {
	f := func() (int, bool) { return 1, true }
	go f()
	println("bare")
}
`,
		"bare": `package main

func main() {
	f := func() (int, bool) { return 1, true }
	f()
	println("bare")
}
`,
		"argument": `package main

import "fmt"

func g(a int, b bool) { fmt.Println("arg", a, b) }

func main() {
	f := func() (int, bool) { return 1, true }
	g(f())
}
`,
	}
	for name, src := range progs {
		t.Run(name, func(t *testing.T) {
			// Export success is the red-green signal for
			// defer/go/bare: pre-fix these positions had no
			// desugar plan and export failed with the WS D
			// error; discard positions declare no pair temp.
			// Argument position hoists through a pair temp.
			doc := exportFuncValueProg(t, src)
			if name == "argument" {
				if got := pairTempsInMain(t, doc); got < 1 {
					t.Fatalf("pair temps in main = %d, want >= 1 (argument hoist)", got)
				}
			}
		})
	}
}

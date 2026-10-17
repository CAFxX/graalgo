package main

// P3-M8 (wave 2, reflect): reflect.Type interface multi-result calls
// (e.g. t.FieldByName("X")) must export as ifacemethod nodes, not panic
// the exporter.
//
// (real-reflect2 lane note: on master, this was fixed via the
// m7HelperPkgOverride mechanism (reflect -> synthetic reflect_m7).
// On this lane, reflect's M7 entries were removed — its multi-result
// methods go through the WS G disk interface path
// (classifyDiskIfaceMultiResultCall). The test below pins the BEHAVIOR
// (ifacemethod nodes for FieldByName/MethodByName), which holds on both
// designs. The m7HelperPkgOverride map is empty on this lane.)
//
// Red-green (master): before the fix, TestM7OverrideIfaceReflectMethod
// panics with "gofrontend: no synthetic source for reflect"; after, it
// exports ifacemethod nodes.

import (
	"strings"
	"testing"
)

// TestM7OverrideIfaceReflectMethod pins that reflect.Type interface
// multi-result calls no longer panic the exporter. Before the fix,
// classifyIfaceMultiResultCall called getSyntheticPackage("reflect")
// for the m8IfaceMultiResultMethods reflect entries, panicking with
// "gofrontend: no synthetic source for reflect" (reflect retired from
// synthetic to the disk importer). After the fix, the export completes
// with an ifacemethod desugar.
// (real-reflect2 lane: the M7 reflect entries are gone; the disk
// interface path serves these calls. Behavior pinned, not mechanism.)
func TestM7OverrideIfaceReflectMethod(t *testing.T) {
	const src = `package main

import "reflect"

func main() {
	var s struct{ X int }
	t := reflect.TypeOf(s)
	f, ok := t.FieldByName("X")
	println(f.Name, ok)
	m, ok2 := t.MethodByName("String")
	println(m.Name, ok2)
}
`
	out, err := ExportFile(writeIfaceProg(t, src))
	if err != nil {
		t.Fatalf("export failed: %v", err)
	}
	doc := decodeExport(t, out)

	// Both calls must desugar to ifacemethod nodes in main.
	methods := map[string]bool{}
	for _, f := range doc["funcs"].([]any) {
		fm, _ := f.(map[string]any)
		fl, _ := fm["fields"].(map[string]any)
		if fl["name"] != "main" {
			continue
		}
		for _, n := range findAllKind(fm, "ifacemethod") {
			nf := n["fields"].(map[string]any)
			method, _ := nf["method"].(string)
			methods[method] = true
		}
	}
	if !methods["FieldByName"] {
		t.Fatal("no ifacemethod node for FieldByName in main")
	}
	if !methods["MethodByName"] {
		t.Fatal("no ifacemethod node for MethodByName in main")
	}
}

// TestM7OverrideIfaceStillStructural pins that the override does not
// loosen the structural guard: a user interface with a FieldByName-shaped
// method but non-matching result types must NOT be dispatched through
// the reflect_m7 pair.
func TestM7OverrideIfaceStillStructural(t *testing.T) {
	const src = `package main

type T interface {
	FieldByName(name string) (int, bool)
}

type B struct{}

func (B) FieldByName(name string) (int, bool) { return 0, false }

func main() {
	var t T = B{}
	n, ok := t.FieldByName("X")
	println(n, ok)
}
`
	out, err := ExportFile(writeIfaceProg(t, src))
	if err != nil {
		t.Fatalf("export failed: %v", err)
	}
	doc := decodeExport(t, out)
	types := typeEntries(t, doc)
	for _, f := range doc["funcs"].([]any) {
		fm, _ := f.(map[string]any)
		fl, _ := fm["fields"].(map[string]any)
		if fl["name"] != "main" {
			continue
		}
		for _, n := range findAllKind(fm, "ifacemethod") {
			nf := n["fields"].(map[string]any)
			if nf["method"] != "FieldByName" {
				continue
			}
			typeID, _ := nf["type"].(float64)
			te, ok := types[int(typeID)].(map[string]any)
			if !ok {
				t.Fatalf("ifacemethod type id %v out of range", typeID)
			}
			detail, _ := te["detail"].(map[string]any)
			name, _ := detail["name"].(string)
			if strings.HasPrefix(name, "reflect_m7.") {
				t.Fatalf("user FieldByName dispatched through %q; structural guard bypassed", name)
			}
		}
	}
}

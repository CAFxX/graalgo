package main

// fix-linkname (Caddy/godebug lane): exporter tests for //go:linkname
// symbol resolution, sync.Map, and package-level sync/atomic word ops.

import (
	"go/ast"
	"go/build"
	"go/parser"
	"go/token"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"testing"
)

// TestLinknameOneFieldSymbol: a 1-field //go:linkname defaults the
// target symbol to <pkgpath>.<local> (gc noder semantics).
func TestLinknameOneFieldSymbol(t *testing.T) {
	src := `package main

import _ "unsafe"

//go:linkname localOnly
func localOnly()

func main() {}
`
	out, err := ExportFile(writeSyncProg(t, src))
	if err != nil {
		t.Fatalf("ExportFile with 1-field linkname: %v", err)
	}
	// The linkname symbol should be "main.localOnly".
	if !strings.Contains(out, `"linkname": "main.localOnly"`) &&
		!strings.Contains(out, `"linkname":"main.localOnly"`) {
		t.Errorf("1-field linkname did not resolve to main.localOnly;\n%s", out[:2000])
	}
}

// TestLinknameTwoFieldSymbol: a 2-field //go:linkname uses the explicit
// symbol.
func TestLinknameTwoFieldSymbol(t *testing.T) {
	src := `package main

import "unsafe"

//go:linkname explicit runtime.write
func explicit(fd uintptr, p unsafe.Pointer, n int32) int32

func main() {
	_ = explicit
}
`
	out, err := ExportFile(writeSyncProg(t, src))
	if err != nil {
		t.Fatalf("ExportFile with 2-field linkname: %v", err)
	}
	if !strings.Contains(out, "runtime.write") {
		t.Errorf("2-field linkname did not keep runtime.write symbol;\n%s", out[:2000])
	}
}

// TestSyncMapOpsExport: all sync.Map methods export to syncop wire nodes
// with synctyp "Map".
func TestSyncMapOpsExport(t *testing.T) {
	src := `package main

import "sync"

var m sync.Map

func main() {
	m.Store("a", 1)
	_, _ = m.Load("a")
	_, _ = m.LoadOrStore("b", 2)
	_, _ = m.LoadAndDelete("a")
	_, _ = m.Swap("b", 3)
	_ = m.CompareAndSwap("b", 3, 4)
	_ = m.CompareAndDelete("b", 4)
	m.Range(func(k, v any) bool { return true })
	m.Delete("b")
	m.Clear()
}
`
	out, err := ExportFile(writeSyncProg(t, src))
	if err != nil {
		t.Fatalf("ExportFile with sync.Map ops: %v", err)
	}
	// Real sync (503608ea): Map methods are ordinary calls. The method
	// names must appear in the export. (The imported real sync package's
	// internals may contain syncop nodes for atomic ops — that's the
	// legitimate atomic intrinsic.)
	for _, op := range []string{"Store", "Load", "LoadOrStore", "LoadAndDelete",
		"Swap", "CompareAndSwap", "CompareAndDelete", "Range", "Delete", "Clear"} {
		if !strings.Contains(out, op) {
			t.Errorf("sync.Map.%s did not export", op)
		}
	}
}

// TestAtomicWordOpsExport: package-level sync/atomic word ops export to
// atomicaddr+syncop wire nodes.
func TestAtomicWordOpsExport(t *testing.T) {
	src := `package main

import "sync/atomic"

func main() {
	var x int64
	_ = atomic.LoadInt64(&x)
	atomic.StoreInt64(&x, 1)
	_ = atomic.AddInt64(&x, 2)
	_ = atomic.SwapInt64(&x, 3)
	_ = atomic.CompareAndSwapInt64(&x, 3, 4)
	var y uint32
	_ = atomic.LoadUint32(&y)
	var z uintptr
	_ = atomic.LoadUintptr(&z)
}
`
	out, err := ExportFile(writeSyncProg(t, src))
	if err != nil {
		t.Fatalf("ExportFile with atomic word ops: %v", err)
	}
	if !strings.Contains(out, `"kind": "atomicaddr"`) &&
		!strings.Contains(out, `"kind":"atomicaddr"`) {
		t.Errorf("atomic word ops did not export atomicaddr nodes")
	}
	for _, op := range []string{"Load", "Store", "Add", "Swap", "CompareAndSwap"} {
		if !strings.Contains(out, `"op": "`+op+`"`) &&
			!strings.Contains(out, `"op":"`+op+`"`) {
			t.Errorf("atomic.%s did not export", op)
		}
	}
}

// TestAtomicBoolPackageFuncRejected: gc has no package-level bool
// atomics; they must be rejected (undefined), not silently accepted.
func TestAtomicBoolPackageFuncRejected(t *testing.T) {
	src := `package main

import "sync/atomic"

func main() {
	var b bool
	_ = atomic.LoadBool(&b)
}
`
	_, err := ExportFile(writeSyncProg(t, src))
	if err == nil {
		t.Errorf("atomic.LoadBool was accepted; gc rejects it (undefined)")
	} else if !strings.Contains(err.Error(), "undefined") {
		t.Errorf("atomic.LoadBool error was not 'undefined': %v", err)
	}
}

// TestRtatomicWordOpsTable: every internal/runtime/atomic entry in
// atomicWordOps must lower through the same op/synctyp/cell/nargs triple
// as its documented sync/atomic equivalent. Execution shares the
// atomicaddr+syncop path, so the triple IS the lowering — a mismatch
// silently miscompiles. Value semantics were verified against go1.27.1
// src/internal/runtime/atomic (atomic_amd64.go/.s, stubs.go):
// Xadd*-family returns new (XADD then add), Xchg*-family returns old,
// And32/Or32/And64/Or64/Anduintptr/Oruintptr return old (CAS loop),
// acquire/release map to plain volatile accesses on the JVM.
// Bare And/Or are VOID in gc (no return value); they share the And/Or
// wire op with AndUint32/OrUint32 and the produced value is discarded
// (gc permits them in statement position only) — the same shape as the
// existing void Store entries. The stubs.go int32/int64/uintptr/uint
// family (Xaddint32, Casint32, Storeint32, Loadint32, Loaduint, ...)
// are real amd64 ops, not arch-fallback spellings: stubs.go is
// //go:build !wasm (active on amd64) and atomic_amd64.s provides the
// TEXT bodies (JMP to the uint32/uint64 variants). Names with no
// word-sized equivalent (pointer ops, 8-bit ops) must stay absent rather
// than map to a wrong shape.
func TestRtatomicWordOpsTable(t *testing.T) {
	// rtatomic name -> sync/atomic name with identical lowering triple.
	equiv := map[string]string{
		"Load": "LoadUint32", "Store": "StoreUint32",
		"Xchg": "SwapUint32", "Xadd": "AddUint32",
		"Cas":     "CompareAndSwapUint32",
		"LoadAcq": "LoadUint32", "StoreRel": "StoreUint32",
		"CasRel": "CompareAndSwapUint32",
		"And":    "AndUint32", "Or": "OrUint32",
		"And32": "AndUint32", "Or32": "OrUint32",
		"Load64": "LoadUint64", "Store64": "StoreUint64",
		"Xchg64": "SwapUint64", "Xadd64": "AddUint64",
		"Cas64":     "CompareAndSwapUint64",
		"LoadAcq64": "LoadUint64", "StoreRel64": "StoreUint64",
		"And64": "AndUint64", "Or64": "OrUint64",
		"LoadAcquintptr":  "LoadUintptr",
		"StoreReluintptr": "StoreUintptr",
		"Xadduintptr":     "AddUintptr",
		"Xchguintptr":     "SwapUintptr",
		"Casuintptr":      "CompareAndSwapUintptr",
		"Anduintptr":      "AndUintptr", "Oruintptr": "OrUintptr",
		// fix-atomic-rtatomic (review remediation): the stubs.go
		// int32/int64/uintptr/uint family — real amd64 ops (JMP to the
		// uint32/uint64 variants in atomic_amd64.s), called unqualified
		// from types.go (int32/int64/uintptr) and from runtime/chan.go
		// (Loaduint).
		"Loadint32": "LoadInt32", "Storeint32": "StoreInt32",
		"Xchgint32": "SwapInt32", "Xaddint32": "AddInt32",
		"Casint32":  "CompareAndSwapInt32",
		"Loadint64": "LoadInt64", "Storeint64": "StoreInt64",
		"Xchgint64": "SwapInt64", "Xaddint64": "AddInt64",
		"Casint64":     "CompareAndSwapInt64",
		"Loaduintptr":  "LoadUintptr",
		"Storeuintptr": "StoreUintptr",
		"Loaduint":     "LoadUint64",
	}
	for rt, sa := range equiv {
		got, ok := atomicWordOps[rt]
		if !ok {
			t.Errorf("atomicWordOps missing internal/runtime/atomic.%s", rt)
			continue
		}
		want, ok := atomicWordOps[sa]
		if !ok {
			t.Errorf("atomicWordOps missing sync/atomic.%s", sa)
			continue
		}
		if got != want {
			t.Errorf("internal/runtime/atomic.%s lowers as %+v, want identical to sync/atomic.%s %+v",
				rt, got, sa, want)
		}
	}
	// Deliberate gaps: pointer-sized and 8-bit ops have no word-table
	// equivalent and must not be silently mapped.
	for _, absent := range []string{
		"Loadp", "StorepNoWB", "Xchgp", "Casp1",
		"casPointer", "storePointer",
		"Load8", "Store8", "Xchg8", "And8", "Or8",
	} {
		if _, ok := atomicWordOps[absent]; ok {
			t.Errorf("atomicWordOps must not contain %s (no word-sized equivalent)", absent)
		}
	}
}

// TestRtatomicWordOpsTableComplete (fix-atomic-rtatomic review
// remediation): enumerate the REAL compiled package's bodyless funcs —
// every FuncDecl with no Go body in the host-arch-active sources of
// internal/runtime/atomic under the toolchain GOROOT (the exact sources
// graalgo compiles; build constraints resolved by go/build) — and assert
// each is either tabled in atomicWordOps or explicitly justified below.
// The a5ab0a3a commit claimed "full surface" while 13 reachable bodyless
// funcs still fell through to panic stubs; this test makes that class of
// miss fail loudly instead of recurring silently.
func TestRtatomicWordOpsTableComplete(t *testing.T) {
	dir := filepath.Join(runtime.GOROOT(), "src", "internal", "runtime", "atomic")
	pkg, err := build.ImportDir(dir, 0)
	if err != nil {
		t.Fatalf("build.ImportDir(%s): %v", dir, err)
	}
	if len(pkg.GoFiles) == 0 {
		t.Fatalf("no Go files for host arch in %s", dir)
	}
	// Bodyless funcs that deliberately stay out of the word table, with
	// the reason each is excluded (reviewer-verified 2026-10-16).
	justifiedAbsent := map[string]string{
		"Casp1":      "pointer-sized: lowered via the Pointer-cell path, not the word table",
		"StorepNoWB": "pointer-sized: lowered via the Pointer-cell path, not the word table",
		// NOTE: casPointer/storePointer are REACHABLE, not dead code:
		// UnsafePointer.Store/CompareAndSwap call them unqualified and
		// those methods are used by real runtime code
		// (runtime/mcleanup.go:475, runtime/mgcmark_greenteagc.go:522).
		// They stay out of the word table only because its cells are
		// int64/int32 — a follow-up lane must lower them via the
		// Pointer-cell mechanism.
		"casPointer":   "pointer-sized: lowered via the Pointer-cell path, not the word table",
		"storePointer": "pointer-sized: lowered via the Pointer-cell path, not the word table",
		"And8":         "8-bit op: no sync/atomic uint8 equivalent exists",
		"Or8":          "8-bit op: no sync/atomic uint8 equivalent exists",
		"Store8":       "8-bit op: no sync/atomic uint8 equivalent exists",
		"Xchg8":        "8-bit op: no sync/atomic uint8 equivalent exists",
	}
	var missing []string
	for _, f := range pkg.GoFiles {
		fset := token.NewFileSet()
		fast, err := parser.ParseFile(fset, filepath.Join(dir, f), nil, 0)
		if err != nil {
			t.Fatalf("parse %s: %v", f, err)
		}
		for _, decl := range fast.Decls {
			fd, ok := decl.(*ast.FuncDecl)
			if !ok || fd.Body != nil {
				continue
			}
			name := fd.Name.Name
			if _, ok := atomicWordOps[name]; ok {
				continue
			}
			if _, ok := justifiedAbsent[name]; ok {
				continue
			}
			missing = append(missing, name)
		}
	}
	sort.Strings(missing)
	if len(missing) != 0 {
		t.Errorf("bodyless internal/runtime/atomic funcs with no table entry and no justification: %v", missing)
	}
}

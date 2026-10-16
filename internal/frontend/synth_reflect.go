package main

import (
	"go/ast"
	"go/types"
	"strings"
)

// P3-M8 (wave 2): synthetic reflect package (frontend overlay).
//
// RETIRED 2026-10-16 (real-reflect lane, Phase 3): the synthetic reflect /
// reflectlite sources (syntheticReflectSource, syntheticReflectliteSource)
// were deleted — real reflect + internal/reflectlite now compile unmodified
// from GOROOT via the disk importer. This file now holds only:
//   - syntheticIterSource: the minimal synthetic iter package (still live:
//     registered in synth_machinery.go; real reflect's signatures mention
//     iter.Seq/iter.Seq2)
//   - reflectIntrinsicNames: the __reflect_* names intercepted at call sites
//   - isReflectIntrinsicFunc: call-site predicate
//   - exportReflectIntrinsic: emits the "reflectop" wire node
// (the __reflect_* glue is B-3 bridge machinery; its Phase-3 deletion is
// tracked in docs/arch/bridge-inventory.md and owned by the frontend-rewrite
// lane — real reflect defines no __reflect_* functions, so it is inert).
//
// The GoRType runtime table lives in phases/phase3 (p3reflect package);
// the wire "reflectop" node carries {"op","args","type","pkgpath"} and the
// Java ReflectOpNode dispatches on op.

// P3-M8 (wave 2): minimal synthetic iter package. Only the two generic
// sequence type declarations, so the exact gc reflect signatures that
// mention iter.Seq/iter.Seq2 type-check. The iter methods are fail-fast
// (re-test: iter package bring-up).
const syntheticIterSource = `package iter

type Seq[V any] func(yield func(V) bool)

type Seq2[K, V any] func(yield func(K, V) bool)

// P3-M9 (tier-1a, wave 3): Pull/Pull2 added. The stdlib implements these
// with runtime-internal coroutines (runtime.newcoro/coroswitch via
// go:linkname), which v1 cannot import. This adapter collects the sequence
// eagerly into a slice and serves next() from an index -- correct for all
// finite sequences; observable next/stop semantics are preserved.
func Pull[V any](seq Seq[V]) (next func() (V, bool), stop func()) {
	var values []V
	seq(func(v V) bool {
		values = append(values, v)
		return true
	})
	index := 0
	stopped := false
	next = func() (V, bool) {
		if stopped || index >= len(values) {
			var zero V
			return zero, false
		}
		v := values[index]
		index++
		return v, true
	}
	stop = func() {
		stopped = true
	}
	return next, stop
}

func Pull2[K, V any](seq Seq2[K, V]) (next func() (K, V, bool), stop func()) {
	type pair struct {
		k K
		v V
	}
	var pairs []pair
	seq(func(k K, v V) bool {
		pairs = append(pairs, pair{k, v})
		return true
	})
	index := 0
	stopped := false
	next = func() (K, V, bool) {
		if stopped || index >= len(pairs) {
			var zk K
			var zv V
			return zk, zv, false
		}
		p := pairs[index]
		index++
		return p.k, p.v, true
	}
	stop = func() {
		stopped = true
	}
	return next, stop
}
`

// reflectIntrinsicNames is the set of __reflect_* names intercepted at
// call sites into the "reflectop" wire node. Real-Go helpers
// (__reflect_taglookup, __reflectSelect, __reflectTMethodByName,
// __reflectTFieldByName, __reflectTFieldByNameFunc,
// __reflectFieldByIndexErr, __reflectTryRecv, reflectItoa) are NOT here;
// they are emitted as ordinary synthetic functions.
var reflectIntrinsicNames = map[string]bool{
	"__reflect_tKind": true, "__reflect_tString": true, "__reflect_tName": true,
	"__reflect_tPkgPath": true, "__reflect_tSize": true, "__reflect_tAlign": true,
	"__reflect_tFieldAlign": true, "__reflect_tBits": true, "__reflect_tChanDir": true,
	"__reflect_tLen": true, "__reflect_tNumField": true, "__reflect_tNumMethod": true,
	"__reflect_tNumIn": true, "__reflect_tNumOut": true, "__reflect_tIsVariadic": true,
	"__reflect_tComparable": true, "__reflect_tField": true, "__reflect_tMethod": true,
	"__reflect_tElem": true, "__reflect_tKey": true, "__reflect_tIn": true,
	"__reflect_tOut": true, "__reflect_tImplements": true, "__reflect_tAssignableTo": true,
	"__reflect_tConvertibleTo": true, "__reflect_tPtrTo": true,
	"__reflect_tArrayOf": true, "__reflect_tSliceOf": true,
	"__reflect_tMapOf": true, "__reflect_tChanOf": true,
	"__reflect_tFuncOf": true, "__reflect_tStructOf": true,
	"__reflect_typeof": true, "__reflect_valueof": true, "__reflect_new": true,
	"__reflect_newat": true, "__reflect_field": true, "__reflect_index": true,
	"__reflect_elem": true, "__reflect_len": true, "__reflect_cap": true,
	"__reflect_isnil": true, "__reflect_iszero": true,
	"__reflect_getint": true, "__reflect_getuint": true, "__reflect_getfloat": true,
	"__reflect_getcomplex": true, "__reflect_getbool": true, "__reflect_getstring": true,
	"__reflect_getbytes": true,
	"__reflect_setint":   true, "__reflect_setuint": true, "__reflect_setfloat": true,
	"__reflect_setcomplex": true, "__reflect_setbool": true, "__reflect_setstring": true,
	"__reflect_setbytes": true, "__reflect_set": true, "__reflect_setzero": true,
	"__reflect_setmapindex": true, "__reflect_mapindex": true,
	"__reflect_interface": true, "__reflect_rawinterface": true, "__reflect_convert": true,
	"__reflect_slice": true, "__reflect_slice3": true,
	"__reflect_grow": true, "__reflect_setlen": true, "__reflect_setcap": true,
	"__reflect_clear": true,
	"__reflect_call":  true, "__reflect_callslice": true, "__reflect_methodval": true,
	"__reflect_makefunc": true,
	"__reflect_append":   true, "__reflect_makeslice": true, "__reflect_makemap": true,
	"__reflect_makechan": true, "__reflect_sliceat": true,
	"__reflect_send": true, "__reflect_recv": true, "__reflect_trysend": true,
	"__reflect_close": true, "__reflect_swap": true,
	"__reflect_selectimpl":  true,
	"__reflect_mapiterinit": true, "__reflect_mapiternext": true,
	"__reflect_mapiterkey": true, "__reflect_mapiterval": true,
	"__reflect_mapiterreset": true,
}

// isReflectIntrinsicFunc reports whether fn is a synthetic reflect
// intrinsic (package-level __reflect_* in the synthetic reflect package).
func isReflectIntrinsicFunc(fn *types.Func) bool {
	return fn.Pkg() != nil && fn.Pkg().Path() == "reflect" && reflectIntrinsicNames[fn.Name()]
}

// exportReflectIntrinsic lowers a call to a synthetic reflect intrinsic
// to the "reflectop" wire node: {"op","args","type"}. The Java
// ReflectOpNode dispatches on op; the result type id lets Java box the
// result per the call-site type. Intercepted in exportFuncCall before
// the funcByObj lookup (staged patch 02).
func (e *exporter) exportReflectIntrinsic(c *ast.CallExpr, name string) (*Node, error) {
	args, err := e.exportCallArgs(c)
	if err != nil {
		return nil, err
	}
	typ, err := e.callType(c)
	if err != nil {
		return nil, err
	}
	op := strings.TrimPrefix(name, "__reflect_")
	return e.node("reflectop", c, map[string]any{
		"op":   op,
		"args": args,
		"type": typ,
	}), nil
}

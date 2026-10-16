package main

import (
	"go/ast"
	"go/types"
)

// Real-reflect value data-path memory primitives (Phase 3, item 5; see
// docs/dev/real-reflect-mem-primitives.md).
//
// Real reflect's value.go loads/stores through Value.ptr (an unsafe.Pointer
// handle) via *(*T)(ptr) patterns, and navigates with add(ptr, offset,
// whySafe). The generic unsafetooptr+deref path cannot serve these
// (UnsafeAddNode traps under D5/GG-0015; reflect.add's body does
// uintptr(p), which hits the D5 unsafe.Pointer->uintptr trap). So — scoped
// to packages reflect and internal/abi — these patterns lower to
// "reflectop" wire nodes (ops memload/memstore/memadd) that the backend
// implements against the UnsafeTable handle model. This is the plan's
// endorsed "primitives only" interception (same mechanism as the existing
// __reflect_* intrinsics): every bit of logic stays in the real reflect
// package; graalgo provides only the memory primitives.
//
// Descriptor downcasts ((*arrayType)(unsafe.Pointer(t)) etc.) are
// deliberately NOT intercepted here: with most-derived materialization the
// existing unsafetooptr path round-trips the same object (plan item 3).

// inReflectMemScope reports whether the exporter is currently compiling a
// package whose unsafe.Pointer data-path patterns get the primitive
// lowering (real reflect and internal/abi only).
func inReflectMemScope(e *exporter) bool {
	if e == nil || e.pkg == nil {
		return false
	}
	p := e.pkg.Path()
	return p == "reflect" || p == "internal/abi"
}

// reflectMemDerefTarget matches *(*T)(arg) where arg : unsafe.Pointer.
// It returns T (the pointed-to data type) and the arg expression for
// export. The second return is nil when the pattern does not match.
func reflectMemDerefTarget(e *exporter, s *ast.StarExpr) (types.Type, ast.Expr, bool) {
	call, ok := unparen(s.X).(*ast.CallExpr)
	if !ok || len(call.Args) != 1 {
		return nil, nil, false
	}
	tv, ok := e.info.Types[call]
	if !ok || tv.Type == nil {
		return nil, nil, false
	}
	ptr, ok := tv.Type.(*types.Pointer)
	if !ok {
		return nil, nil, false
	}
	argT := e.info.TypeOf(call.Args[0])
	if argT == nil || types.Unalias(argT) != types.Typ[types.UnsafePointer] {
		return nil, nil, false
	}
	return ptr.Elem(), call.Args[0], true
}

// isAbiEmptyInterface reports whether t is internal/abi.EmptyInterface.
func isAbiEmptyInterface(t types.Type) bool {
	t = types.Unalias(t)
	named, ok := t.(*types.Named)
	if !ok {
		return false
	}
	obj := named.Obj()
	return obj != nil && obj.Pkg() != nil &&
		obj.Pkg().Path() == "internal/abi" && obj.Name() == "EmptyInterface"
}

// reflectEfaceTarget matches *(*abi.EmptyInterface)(unsafe.Pointer(&i))
// where i is an interface value (the abi.TypeOf / reflect.TypeOf /
// unpackEface pattern, plan item 4). It returns the interface expression i.
func reflectEfaceTarget(e *exporter, s *ast.StarExpr) (ast.Expr, bool) {
	T, ptrExpr, ok := reflectMemDerefTarget(e, s)
	if !ok || !isAbiEmptyInterface(T) {
		return nil, false
	}
	// ptrExpr is unsafe.Pointer(&i); unwrap to &i, then to i.
	call, ok := unparen(ptrExpr).(*ast.CallExpr)
	if !ok || len(call.Args) != 1 {
		return nil, false
	}
	addr, ok := unparen(call.Args[0]).(*ast.UnaryExpr)
	if !ok || addr.Op.String() != "&" {
		return nil, false
	}
	// i must be an interface type (any).
	ifaceT := e.info.TypeOf(addr.X)
	if ifaceT == nil {
		return nil, false
	}
	if _, ok := types.Unalias(ifaceT).(*types.Interface); !ok {
		return nil, false
	}
	return addr.X, true
}

// exportReflectEface emits reflectop{op:efaceof} for
// *(*abi.EmptyInterface)(unsafe.Pointer(&i)): materializes the
// abi.EmptyInterface{Type, Data} from the graalgo interface value.
func (e *exporter) exportReflectEface(s *ast.StarExpr, ifaceExpr ast.Expr) (*Node, error) {
	iface, err := e.exportExpr(ifaceExpr)
	if err != nil {
		return nil, err
	}
	tid, err := e.exprType(s)
	if err != nil {
		return nil, err
	}
	return e.node("reflectop", s, map[string]any{
		"op":   "efaceof",
		"args": []*Node{iface},
		"type": tid,
	}), nil
}

// isReflectMemDataType reports whether T is a value data-path type: a
// basic kind, unsafe.Pointer, a slice/string header, or an interface.
// Descriptor types (*abi.Type, *arrayType, …) return false — those go
// through the generic unsafetooptr downcast path (plan item 3).
// Note: abi.EmptyInterface is handled by reflectEfaceTarget, not here.
func isReflectMemDataType(t types.Type) bool {
	t = types.Unalias(t)
	switch t := t.(type) {
	case *types.Basic:
		return true
	case *types.Pointer:
		// unsafe.Pointer only; *T for other T is a descriptor or a
		// genuine pointer dereference, not a data-path load.
		return types.Unalias(t.Elem()) == types.Typ[types.UnsafePointer]
	case *types.Named:
		obj := t.Obj()
		if obj == nil || obj.Pkg() == nil {
			return false
		}
		pkg, name := obj.Pkg().Path(), obj.Name()
		// Slice/String headers (Value.SetZero, SetString, etc.).
		if pkg == "internal/unsafeheader" && (name == "Slice" || name == "String") {
			return true
		}
		// abi.EmptyInterface (Value.SetZero Interface case).
		if pkg == "internal/abi" && name == "EmptyInterface" {
			return true
		}
		return false
	case *types.Interface:
		// any (e.g. *(*any)(target) in value.go).
		return t.NumMethods() == 0
	}
	return false
}

// exportReflectMemLoad emits reflectop{op:memload} for *(*T)(ptr).
func (e *exporter) exportReflectMemLoad(s *ast.StarExpr, T types.Type, ptrExpr ast.Expr) (*Node, error) {
	ptr, err := e.exportExpr(ptrExpr)
	if err != nil {
		return nil, err
	}
	tid, err := e.typeID(T)
	if err != nil {
		return nil, err
	}
	return e.node("reflectop", s, map[string]any{
		"op":   "memload",
		"args": []*Node{ptr},
		"type": tid,
	}), nil
}

// exportReflectMemStore emits reflectop{op:memstore} for *(*T)(ptr) = val,
// wrapped in an exprstmt (the reflectop node is an expression kind; the
// store is a statement).
func (e *exporter) exportReflectMemStore(s *ast.AssignStmt, star *ast.StarExpr, T types.Type, ptrExpr ast.Expr) (*Node, error) {
	ptr, err := e.exportExpr(ptrExpr)
	if err != nil {
		return nil, err
	}
	val, err := e.exportExpr(s.Rhs[0])
	if err != nil {
		return nil, err
	}
	tid, err := e.typeID(T)
	if err != nil {
		return nil, err
	}
	op := e.node("reflectop", s, map[string]any{
		"op":   "memstore",
		"args": []*Node{ptr, val},
		"type": tid,
	})
	return e.node("exprstmt", s, map[string]any{"x": op}), nil
}

// isReflectAddFunc reports whether fn is reflect.add (type.go) — the
// pointer-arithmetic primitive whose body (uintptr(p)) traps under D5.
// Calls lower to reflectop{op:memadd} instead.
func isReflectAddFunc(fn *types.Func) bool {
	return fn.Pkg() != nil && fn.Pkg().Path() == "reflect" && fn.Name() == "add"
}

// exportReflectMemAdd lowers add(ptr, offset, whySafe) to
// reflectop{op:memadd}. The whySafe string is evaluated (gc argument
// evaluation order) and discarded — it is documentation only.
func (e *exporter) exportReflectMemAdd(c *ast.CallExpr) (*Node, error) {
	args, err := e.exportCallArgs(c)
	if err != nil {
		return nil, err
	}
	if len(args) != 3 {
		return nil, scopeErrorf("reflect.add takes 3 arguments")
	}
	typ, err := e.callType(c)
	if err != nil {
		return nil, err
	}
	return e.node("reflectop", c, map[string]any{
		"op":   "memadd",
		"args": []*Node{args[0], args[1], args[2]},
		"type": typ,
	}), nil
}

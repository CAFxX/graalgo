package main

// Range-over-func desugar (Go 1.23 iterators).
//
// Theory of operation (mirrors cmd/compile/internal/rangefunc in gc,
// adapted to the wire pipeline):
//
//	for k, v := range seq { body }
//
// where seq has type func(yield func(K, V) bool), becomes:
//
//	{
//	    var __rf_next_N int          // only if body contains `return`
//	    var __rf_rv_N_0 T0 ...       // only if body contains `return`
//	    seq(func(k K, v V) bool {
//	        body'                     // break→return false, continue→return true
//	        return true               // `return a, b` → {__rf_rv= a,b; __rf_next=-1; return false}
//	    })
//	    if __rf_next_N == -1 { return __rf_rv_N_0 ... }  // only if needed
//	}
//
// For `for k, v = range seq` (assign form), the yield takes fresh params and
// the body is prepended with `k, v = __rf_p_0, __rf_p_1`.
//
// This is a general mechanism (works for any iterator, user code included),
// not a package-specific special case. Control flow that cannot be expressed
// through the yield protocol — labeled break/continue, goto out of the loop,
// defer in the loop body — fails loud with a scope error naming the
// limitation, never silently miscompiles.
//
// Known limitation (documented, not silent): gc also emits an iterator-
// misbehavior state machine (abi.RF_READY/RF_PANIC/..., runtime.
// panicrangestate) that panics if the iterator calls yield after it returned
// false or after the loop exited. That check is not yet emitted; a
// misbehaving iterator will not panic the way gc does. Well-behaved
// iterators (including all stdlib ones) are unaffected.

import (
	"fmt"
	"go/ast"
	"go/token"
	"go/types"
)

// rangeFuncCtx is one active range-over-func desugar. Nested loops share the
// #next/#rv variables of the outermost context (parent == nil).
type rangeFuncCtx struct {
	parent *rangeFuncCtx
	// depth counts enclosing for/range/switch/select statements between the
	// loop and the statement being exported; unlabeled break/continue are
	// only rewritten at depth 0 (they target this loop).
	depth int
	// nextObj/nextName identify the #next variable (-1 when the loop nest
	// contains no `return`, i.e. no #next protocol needed). Shared with the
	// outermost context.
	nextObj  int
	nextName string
	// rvObjs/rvNames/rvTypes are the #rv temporaries holding return values,
	// one per enclosing-function result. Shared with the outermost context.
	rvObjs  []int
	rvNames []string
	rvTypes []types.Type
	// labels defined inside the loop body (for the goto-out check).
	labels map[string]bool
}

// rangeFuncSig reports whether t is a range-over-func iterator type,
// func(yield func(K[, V]) bool), returning the outer signature. A func type
// that is not iterator-shaped yields nil (go/types rejects ranging over it;
// the backend's "cannot range over FUNC" stays the loud failure).
func rangeFuncSig(t types.Type) *types.Signature {
	sig, ok := types.Unalias(t).(*types.Signature)
	if !ok {
		return nil
	}
	if sig.Params().Len() != 1 {
		return nil
	}
	yield, ok := types.Unalias(sig.Params().At(0).Type()).(*types.Signature)
	if !ok {
		return nil
	}
	if n := yield.Params().Len(); n < 1 || n > 2 {
		return nil
	}
	if yield.Results().Len() != 1 {
		return nil
	}
	if b, ok := types.Unalias(yield.Results().At(0).Type()).(*types.Basic); !ok || b.Kind() != types.Bool {
		return nil
	}
	return sig
}

// rangeFuncScan is the pre-pass over a loop body: whether any `return`
// needs the #next protocol, and which labels are defined inside the body.
// It descends into nested loops (their returns share the protocol) but not
// into nested func literals (their returns belong to the literal).
type rangeFuncScan struct {
	needsNext bool
	labels    map[string]bool
}

func scanRangeFuncBody(body *ast.BlockStmt) rangeFuncScan {
	sc := rangeFuncScan{labels: map[string]bool{}}
	var walkList func(l []ast.Stmt)
	var walkStmt func(s ast.Stmt)
	walkList = func(l []ast.Stmt) {
		for _, s := range l {
			walkStmt(s)
			if sc.needsNext {
				// keep walking for labels, but returns are already known
			}
		}
	}
	walkStmt = func(s ast.Stmt) {
		switch t := s.(type) {
		case *ast.ReturnStmt:
			sc.needsNext = true
		case *ast.LabeledStmt:
			if t.Label != nil {
				sc.labels[t.Label.Name] = true
			}
			walkStmt(t.Stmt)
		case *ast.BlockStmt:
			walkList(t.List)
		case *ast.IfStmt:
			walkList(t.Body.List)
			switch e := t.Else.(type) {
			case *ast.BlockStmt:
				walkList(e.List)
			case *ast.IfStmt:
				walkStmt(e)
			}
		case *ast.ForStmt:
			walkList(t.Body.List)
		case *ast.RangeStmt:
			walkList(t.Body.List)
		case *ast.SwitchStmt:
			for _, c := range t.Body.List {
				if cc, ok := c.(*ast.CaseClause); ok {
					walkList(cc.Body)
				}
			}
		case *ast.TypeSwitchStmt:
			for _, c := range t.Body.List {
				if cc, ok := c.(*ast.CaseClause); ok {
					walkList(cc.Body)
				}
			}
		case *ast.SelectStmt:
			for _, c := range t.Body.List {
				if cc, ok := c.(*ast.CommClause); ok {
					walkList(cc.Body)
				}
			}
		case *ast.DeferStmt, *ast.GoStmt:
			// Do not descend: a return inside the deferred/go func literal
			// belongs to that literal. (A bare `defer f()` / `go f()` has
			// no body to descend into anyway.)
		}
	}
	walkList(body.List)
	return sc
}

// exportRangeFunc desugars `for k[, v] := range seq` / `for k[, v] = range seq`
// / `for range seq` where seq is an iterator func. seqSig is the iterator's
// signature (from rangeFuncSig).
func (e *exporter) exportRangeFunc(s *ast.RangeStmt, seqSig *types.Signature) (*Node, error) {
	var parent *rangeFuncCtx
	if len(e.rangeFuncStack) > 0 {
		parent = e.rangeFuncStack[len(e.rangeFuncStack)-1]
	}
	yieldSig := types.Unalias(seqSig.Params().At(0).Type()).(*types.Signature)
	nYield := yieldSig.Params().Len()

	define := s.Tok == token.DEFINE

	e.rangeFuncSeq++
	tag := e.rangeFuncSeq

	ctx := &rangeFuncCtx{parent: parent, nextObj: -1, labels: map[string]bool{}}
	if parent != nil {
		// Nested loop: share the outermost #next/#rv.
		ctx.nextObj = parent.nextObj
		ctx.nextName = parent.nextName
		ctx.rvObjs = parent.rvObjs
		ctx.rvNames = parent.rvNames
		ctx.rvTypes = parent.rvTypes
		ctx.labels = parent.labels
	} else {
		sc := scanRangeFuncBody(s.Body)
		ctx.labels = sc.labels
		if sc.needsNext {
			if e.curFuncResults == nil {
				return nil, fmt.Errorf("gofrontend: range-over-func with `return` outside a function body")
			}
			intType := types.Typ[types.Int]
			nextVar := types.NewVar(token.NoPos, nil, fmt.Sprintf("__rf_next_%d", tag), intType)
			nextObj, err := e.defVar(nextVar, false)
			if err != nil {
				return nil, err
			}
			ctx.nextObj = nextObj
			ctx.nextName = nextVar.Name()
			for i := 0; i < e.curFuncResults.Len(); i++ {
				rt := e.curFuncResults.At(i).Type()
				rvVar := types.NewVar(token.NoPos, nil, fmt.Sprintf("__rf_rv_%d_%d", tag, i), rt)
				rvObj, err := e.defVar(rvVar, false)
				if err != nil {
					return nil, err
				}
				ctx.rvObjs = append(ctx.rvObjs, rvObj)
				ctx.rvNames = append(ctx.rvNames, rvVar.Name())
				ctx.rvTypes = append(ctx.rvTypes, rt)
			}
		}
	}

	// The iterator value; evaluated once, like the range expression.
	seqNode, err := e.exportExpr(s.X)
	if err != nil {
		return nil, err
	}

	// Yield parameters. For `:=`, the loop variables become the params (same
	// *types.Var, so body references resolve); otherwise fresh params.
	var paramVars []*types.Var
	var paramNodes []*Node
	rangeIdents := []*ast.Ident{nil, nil}
	if s.Key != nil {
		if id, ok := unparen(s.Key).(*ast.Ident); ok {
			rangeIdents[0] = id
		} else if define {
			return nil, scopeErrorf("range-over-func: cannot define non-identifier %T (WS E)", s.Key)
		}
	}
	if s.Value != nil {
		if id, ok := unparen(s.Value).(*ast.Ident); ok {
			rangeIdents[1] = id
		} else if define {
			return nil, scopeErrorf("range-over-func: cannot define non-identifier %T (WS E)", s.Value)
		}
	}
	for i := 0; i < nYield; i++ {
		pt := yieldSig.Params().At(i).Type()
		var v *types.Var
		if define && i < 2 && rangeIdents[i] != nil && rangeIdents[i].Name != "_" {
			if dv, ok := e.info.Defs[rangeIdents[i]].(*types.Var); ok {
				v = dv
			}
		}
		if v == nil {
			v = types.NewVar(token.NoPos, nil, fmt.Sprintf("__rf_p_%d_%d", tag, i), pt)
		}
		pn, err := e.exportParamVar(s, v)
		if err != nil {
			return nil, err
		}
		paramVars = append(paramVars, v)
		paramNodes = append(paramNodes, pn)
	}

	// Export the body with the rewrite hook active.
	e.rangeFuncStack = append(e.rangeFuncStack, ctx)
	bodyBlock, err := e.exportBlock(s.Body)
	e.rangeFuncStack = e.rangeFuncStack[:len(e.rangeFuncStack)-1]
	if err != nil {
		return nil, err
	}
	stmts := bodyBlock.Fields["stmts"].([]*Node)

	// Assign form: prepend `targets = params`.
	if !define {
		var lhs, rhs []*Node
		targets := []ast.Expr{s.Key, s.Value}
		for i, target := range targets {
			if i >= len(paramVars) || target == nil {
				continue
			}
			if id, ok := unparen(target).(*ast.Ident); ok && id.Name == "_" {
				continue
			}
			l, err := e.exportAssignable(target)
			if err != nil {
				return nil, err
			}
			pt, err := e.typeID(paramVars[i].Type())
			if err != nil {
				return nil, err
			}
			pid, err := objID(e, paramVars[i])
			if err != nil {
				return nil, err
			}
			lhs = append(lhs, l)
			rhs = append(rhs, e.node("ident", s, map[string]any{
				"name": paramVars[i].Name(), "obj": pid, "type": pt,
			}))
		}
		if len(lhs) > 0 {
			stmts = append([]*Node{
				e.node("assign", s, map[string]any{"tok": "=", "lhs": lhs, "rhs": rhs}),
			}, stmts...)
		}
	}

	// Trailing `return true` (fallthrough = continue).
	boolTid, err := e.typeID(types.Typ[types.Bool])
	if err != nil {
		return nil, err
	}
	stmts = append(stmts, e.node("return", s, map[string]any{"results": []*Node{
		e.node("basiclit", s, map[string]any{"value": "", "const": "true", "type": boolTid}),
	}}))
	yieldBody := e.node("block", s, map[string]any{"stmts": stmts})

	// The yield closure: func(K[, V]) bool.
	resParam := types.NewParam(token.NoPos, nil, "", types.Typ[types.Bool])
	resNode, err := e.exportParamVar(s, resParam)
	if err != nil {
		return nil, err
	}
	yieldTid, err := e.typeID(yieldSig)
	if err != nil {
		return nil, err
	}
	yieldNode := e.node("funclit", s, map[string]any{
		"params": paramNodes, "results": []*Node{resNode}, "body": yieldBody, "type": yieldTid,
	})

	// seq(yield).
	callNode := e.node("call", s, map[string]any{
		"fun": seqNode, "args": []*Node{yieldNode}, "type": nil,
	})
	callStmt := e.node("exprstmt", s, map[string]any{"x": callNode})

	var outer []*Node
	if parent == nil && ctx.nextObj >= 0 {
		intTid, err := e.typeID(types.Typ[types.Int])
		if err != nil {
			return nil, err
		}
		outer = append(outer, e.node("vardecl", s, map[string]any{
			"names": []string{ctx.nextName}, "objs": []int{ctx.nextObj},
			"define": true, "type": intTid, "values": []*Node{},
		}))
		for i, oid := range ctx.rvObjs {
			rt, err := e.typeID(ctx.rvTypes[i])
			if err != nil {
				return nil, err
			}
			outer = append(outer, e.node("vardecl", s, map[string]any{
				"names": []string{ctx.rvNames[i]}, "objs": []int{oid},
				"define": true, "type": rt, "values": []*Node{},
			}))
		}
	}
	outer = append(outer, callStmt)
	if ctx.nextObj >= 0 {
		if parent != nil {
			// Nested: stop the outer iterator too when an inner `return` fired.
			prop, err := e.rangeFuncPropagate(s, ctx)
			if err != nil {
				return nil, err
			}
			outer = append(outer, prop)
		} else {
			post, err := e.rangeFuncPostDispatch(s, ctx)
			if err != nil {
				return nil, err
			}
			outer = append(outer, post)
		}
	}
	return e.node("block", s, map[string]any{"stmts": outer}), nil
}

// objID returns the object-table id for v (registered via defVar or
// exportParamVar). A miss is an exporter-internal bug — fail loud rather
// than emitting a dangling id the v1 validator would reject downstream.
func objID(e *exporter, v *types.Var) (int, error) {
	if id, ok := e.objIDs[v]; ok {
		return id, nil
	}
	return 0, fmt.Errorf("gofrontend: range-over-func references unregistered var %q (exporter bug)", v.Name())
}

// rangeFuncPropagate builds `if __rf_next != 0 { return false }`: after a
// nested loop's iterator returns, a `return` deeper inside must also stop the
// enclosing iterators.
func (e *exporter) rangeFuncPropagate(s ast.Stmt, ctx *rangeFuncCtx) (*Node, error) {
	intTid, err := e.typeID(types.Typ[types.Int])
	if err != nil {
		return nil, err
	}
	boolTid, err := e.typeID(types.Typ[types.Bool])
	if err != nil {
		return nil, err
	}
	cond := e.node("binary", s, map[string]any{
		"op": "!=", "type": boolTid,
		"x": e.node("ident", s, map[string]any{"name": ctx.nextName, "obj": ctx.nextObj, "type": intTid}),
		"y": e.node("basiclit", s, map[string]any{"value": "", "const": "0", "type": intTid}),
	})
	then := e.node("block", s, map[string]any{"stmts": []*Node{
		e.node("return", s, map[string]any{"results": []*Node{
			e.node("basiclit", s, map[string]any{"value": "", "const": "false", "type": boolTid}),
		}}),
	}})
	return e.node("if", s, map[string]any{"init": nil, "cond": cond, "then": then, "else": nil}), nil
}

// rangeFuncPostDispatch builds `if __rf_next == -1 { return __rf_rv... }`:
// the outermost loop translates a body `return` into a real function return.
func (e *exporter) rangeFuncPostDispatch(s ast.Stmt, ctx *rangeFuncCtx) (*Node, error) {
	intTid, err := e.typeID(types.Typ[types.Int])
	if err != nil {
		return nil, err
	}
	boolTid, err := e.typeID(types.Typ[types.Bool])
	if err != nil {
		return nil, err
	}
	cond := e.node("binary", s, map[string]any{
		"op": "==", "type": boolTid,
		"x": e.node("ident", s, map[string]any{"name": ctx.nextName, "obj": ctx.nextObj, "type": intTid}),
		"y": e.node("basiclit", s, map[string]any{"value": "", "const": "-1", "type": intTid}),
	})
	results := make([]*Node, 0, len(ctx.rvObjs))
	for i, oid := range ctx.rvObjs {
		rt, err := e.typeID(ctx.rvTypes[i])
		if err != nil {
			return nil, err
		}
		results = append(results, e.node("ident", s, map[string]any{
			"name": ctx.rvNames[i], "obj": oid, "type": rt,
		}))
	}
	var ret *Node
	// A multi-result-transformed enclosing function returns the pair; pack
	// the temporaries exactly like a normal `return a, b` (see exportStmt's
	// ReturnStmt case).
	if e.currentMR != nil && len(results) > 1 {
		mr := e.currentMR
		pairTypeID, err := e.typeID(mr.pairType)
		if err != nil {
			return nil, err
		}
		pairNode := e.node("complit", s, map[string]any{
			"type": pairTypeID, "keyed": true, "values": results, "fieldkeys": mr.pairFields,
		})
		ret = e.node("return", s, map[string]any{"results": []*Node{pairNode}})
	} else {
		ret = e.node("return", s, map[string]any{"results": results})
	}
	then := e.node("block", s, map[string]any{"stmts": []*Node{ret}})
	return e.node("if", s, map[string]any{"init": nil, "cond": cond, "then": then, "else": nil}), nil
}

// rangeFuncHook intercepts statements while a range-over-func body is being
// exported (called from exportStmt when the desugar stack is non-empty).
// It returns handled=true when the statement was fully exported here.
func (e *exporter) rangeFuncHook(s ast.Stmt) (*Node, bool, error) {
	ctx := e.rangeFuncStack[len(e.rangeFuncStack)-1]
	switch t := s.(type) {
	case *ast.BranchStmt:
		return e.rangeFuncBranch(t, ctx)
	case *ast.ReturnStmt:
		n, err := e.rangeFuncReturn(t, ctx)
		return n, true, err
	case *ast.DeferStmt:
		return nil, true, scopeErrorf("defer in range-over-func body is not yet implemented (WS E)")
	case *ast.ForStmt, *ast.SwitchStmt, *ast.TypeSwitchStmt, *ast.SelectStmt:
		// Unlabeled break/continue inside target this construct, not the
		// loop; `return` is still rewritten by the hook on the way down.
		ctx.depth++
		n, err := e.exportStmtInner(s)
		ctx.depth--
		return n, true, err
	case *ast.RangeStmt:
		if tv, ok := e.info.Types[t.X]; ok && tv.Type != nil && rangeFuncSig(tv.Type) != nil {
			// Nested range-over-func: normal export nests via the stack.
			return nil, false, nil
		}
		ctx.depth++
		n, err := e.exportStmtInner(s)
		ctx.depth--
		return n, true, err
	}
	return nil, false, nil
}

// rangeFuncBranch rewrites break/continue inside the loop body:
// unlabeled ones targeting this loop become `return false` / `return true`
// (stop / continue the iterator). Labeled ones fail loud.
func (e *exporter) rangeFuncBranch(s *ast.BranchStmt, ctx *rangeFuncCtx) (*Node, bool, error) {
	if s.Tok == token.GOTO {
		if s.Label != nil && ctx.labels[s.Label.Name] {
			return nil, false, nil // label is inside the body; normal goto
		}
		return nil, true, scopeErrorf("goto out of range-over-func body is not yet implemented (WS E)")
	}
	if s.Tok != token.BREAK && s.Tok != token.CONTINUE {
		return nil, false, nil
	}
	if s.Label != nil {
		return nil, true, scopeErrorf("labeled break/continue in range-over-func body is not yet implemented (WS E)")
	}
	if ctx.depth > 0 {
		return nil, false, nil // targets a nested for/switch/select
	}
	boolTid, err := e.typeID(types.Typ[types.Bool])
	if err != nil {
		return nil, true, err
	}
	val := "false"
	if s.Tok == token.CONTINUE {
		val = "true"
	}
	return e.node("return", s, map[string]any{"results": []*Node{
		e.node("basiclit", s, map[string]any{"value": "", "const": val, "type": boolTid}),
	}}), true, nil
}

// rangeFuncReturn rewrites `return args` inside the loop body to
// `{ __rf_rv... = args; __rf_next = -1; return false }`. The outermost
// post-dispatch turns __rf_next == -1 into the real function return.
func (e *exporter) rangeFuncReturn(s *ast.ReturnStmt, ctx *rangeFuncCtx) (*Node, error) {
	if ctx.nextObj < 0 {
		return nil, fmt.Errorf("gofrontend: range-over-func `return` without #next (exporter bug)")
	}
	var vals []*Node
	var pre []*Node
	if len(s.Results) == 1 {
		if c, ok := unparen(s.Results[0]).(*ast.CallExpr); ok {
			if plan := e.classifyMultiResultCall(c); plan != nil {
				unpacked, preStmts, err := e.hoistMRCallArg(c, plan)
				if err != nil {
					return nil, err
				}
				vals = unpacked
				pre = preStmts
			}
		}
	}
	if vals == nil {
		for _, r := range s.Results {
			x, err := e.exportExpr(r)
			if err != nil {
				return nil, err
			}
			vals = append(vals, x)
		}
	}
	if len(vals) > 0 && len(vals) != len(ctx.rvObjs) {
		return nil, fmt.Errorf("gofrontend: return has %d values but enclosing function has %d results", len(vals), len(ctx.rvObjs))
	}
	stmts := append([]*Node{}, pre...)
	if len(vals) > 0 {
		lhs := make([]*Node, 0, len(vals))
		for i, oid := range ctx.rvObjs {
			rt, err := e.typeID(ctx.rvTypes[i])
			if err != nil {
				return nil, err
			}
			lhs = append(lhs, e.node("ident", s, map[string]any{
				"name": ctx.rvNames[i], "obj": oid, "type": rt,
			}))
		}
		stmts = append(stmts, e.node("assign", s, map[string]any{
			"tok": "=", "lhs": lhs, "rhs": vals,
		}))
	}
	intTid, err := e.typeID(types.Typ[types.Int])
	if err != nil {
		return nil, err
	}
	boolTid, err := e.typeID(types.Typ[types.Bool])
	if err != nil {
		return nil, err
	}
	stmts = append(stmts, e.node("assign", s, map[string]any{
		"tok": "=",
		"lhs": []*Node{e.node("ident", s, map[string]any{
			"name": ctx.nextName, "obj": ctx.nextObj, "type": intTid,
		})},
		"rhs": []*Node{e.node("basiclit", s, map[string]any{
			"value": "", "const": "-1", "type": intTid,
		})},
	}))
	stmts = append(stmts, e.node("return", s, map[string]any{"results": []*Node{
		e.node("basiclit", s, map[string]any{"value": "", "const": "false", "type": boolTid}),
	}}))
	return e.node("block", s, map[string]any{"stmts": stmts}), nil
}

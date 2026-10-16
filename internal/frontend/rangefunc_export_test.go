package main

import (
	"encoding/json"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// Range-over-func (Go 1.23 iterators) desugar tests (rangefunc.go).
//
// The exporter desugars `for k[, v] := range seq` (seq an iterator func)
// into `seq(func(k[, v] K[, V]) bool { body'; return true })` with
// break/continue/return rewritten against the yield protocol. These tests
// assert the structural contract of that desugar: the funclit shape, the
// #next/#rv return protocol, and the fail-loud cases. They are
// non-tautological: without the desugar, ExportFile rejects ranging over a
// func operand (the backend's range node only handles chan/array/slice/map/
// string), so every test here fails on the pre-desugar exporter.

const rangeFuncSrc = `package main

func each1(yield func(int) bool) {
	for i := 0; i < 3; i++ {
		if !yield(i) {
			return
		}
	}
}

func each2(yield func(int, string) bool) {
	if !yield(7, "seven") {
		return
	}
	if !yield(8, "eight") {
		return
	}
}

func sum() int {
	total := 0
	for v := range each1 {
		if v == 1 {
			continue
		}
		total += v
		if v == 2 {
			break
		}
	}
	return total
}

func find() int {
	for v := range each1 {
		if v == 2 {
			return v * 10
		}
	}
	return -1
}

func nested() int {
	for a := range each1 {
		for b := range each1 {
			if b > a {
				return b
			}
		}
	}
	return -1
}

func assignForm() (int, string) {
	k := 0
	v := ""
	for k, v = range each2 {
		if k == 8 {
			break
		}
	}
	return k, v
}

func main() {
	println(sum())
	println(find())
	println(nested())
	k, v := assignForm()
	println(k, v)
}
`

// exportRangeFuncSource exports src to raw JSON, failing the test on error.
func exportRangeFuncSource(t *testing.T, src string) map[string]any {
	t.Helper()
	dir := t.TempDir()
	p := filepath.Join(dir, "rangefunc.go")
	if err := os.WriteFile(p, []byte(src), 0644); err != nil {
		t.Fatal(err)
	}
	out, err := ExportFile(p)
	if err != nil {
		t.Fatalf("ExportFile: %v", err)
	}
	var raw map[string]any
	if err := json.Unmarshal([]byte(out), &raw); err != nil {
		t.Fatal(err)
	}
	return raw
}

// walkNodes collects every (kind, fields) node in the exported document.
func walkNodes(raw map[string]any) []nodeKind {
	var nodes []nodeKind
	var walk func(v any)
	walk = func(v any) {
		switch v := v.(type) {
		case map[string]any:
			if k, ok := v["kind"].(string); ok {
				f, _ := v["fields"].(map[string]any)
				nodes = append(nodes, nodeKind{k, f})
			}
			for _, c := range v {
				walk(c)
			}
		case []any:
			for _, c := range v {
				walk(c)
			}
		}
	}
	walk(raw)
	return nodes
}

// returnConsts returns the const values of every `return <basiclit>` whose
// results list is exactly one basiclit.
func returnConsts(nodes []nodeKind) []string {
	var out []string
	for _, n := range nodes {
		if n.kind != "return" {
			continue
		}
		res, ok := n.fields["results"].([]any)
		if !ok || len(res) != 1 {
			continue
		}
		r, ok := res[0].(map[string]any)
		if !ok || r["kind"] != "basiclit" {
			continue
		}
		f, _ := r["fields"].(map[string]any)
		if c, ok := f["const"].(string); ok {
			out = append(out, c)
		}
	}
	return out
}

// TestRangeOverFuncDesugarShape pins the desugar's output shape:
//   - no "range" node survives (the func range is fully desugared)
//   - a call node applies the iterator to a funclit
//   - the funclit body ends with `return true` (fallthrough = continue)
//   - break/continue rewrite to `return false` / `return true`
func TestRangeOverFuncDesugarShape(t *testing.T) {
	nodes := walkNodes(exportRangeFuncSource(t, rangeFuncSrc))

	for _, n := range nodes {
		if n.kind == "range" {
			t.Errorf("range node survived the desugar (func operand)")
		}
	}

	// The seq(yield) call: a call whose single arg is a funclit.
	var sawSeqCall bool
	for _, n := range nodes {
		if n.kind != "call" {
			continue
		}
		args, ok := n.fields["args"].([]any)
		if !ok || len(args) != 1 {
			continue
		}
		a, ok := args[0].(map[string]any)
		if !ok || a["kind"] != "funclit" {
			continue
		}
		sawSeqCall = true
		// The funclit's result must be a single bool.
		ff, _ := a["fields"].(map[string]any)
		res, ok := ff["results"].([]any)
		if !ok || len(res) != 1 {
			t.Errorf("yield funclit has %d results, want 1 (bool)", len(res))
			continue
		}
		// The funclit body must end with `return true`.
		body, ok := ff["body"].(map[string]any)
		if !ok {
			t.Errorf("yield funclit has no body")
			continue
		}
		bf, _ := body["fields"].(map[string]any)
		stmts, _ := bf["stmts"].([]any)
		if len(stmts) == 0 {
			t.Errorf("yield funclit body is empty")
			continue
		}
		last, ok := stmts[len(stmts)-1].(map[string]any)
		if !ok || last["kind"] != "return" {
			t.Errorf("yield funclit body does not end with return, ends with %v", stmts[len(stmts)-1])
			continue
		}
		lf, _ := last["fields"].(map[string]any)
		lr, _ := lf["results"].([]any)
		if len(lr) != 1 {
			t.Errorf("trailing return has %d results, want 1", len(lr))
			continue
		}
		lrm, _ := lr[0].(map[string]any)
		lrf, _ := lrm["fields"].(map[string]any)
		if lrf["const"] != "true" {
			t.Errorf("trailing return const = %v, want true", lrf["const"])
		}
	}
	if !sawSeqCall {
		t.Errorf("no seq(yield) call node found")
	}

	// break -> `return false`, continue -> `return true` must both occur
	// (sum()'s body exercises both).
	consts := returnConsts(nodes)
	var sawFalse, sawTrue bool
	for _, c := range consts {
		if c == "false" {
			sawFalse = true
		}
		if c == "true" {
			sawTrue = true
		}
	}
	if !sawFalse {
		t.Errorf("no `return false` (break rewrite) found; consts=%v", consts)
	}
	if !sawTrue {
		t.Errorf("no `return true` (continue/fallthrough rewrite) found; consts=%v", consts)
	}
}

// TestRangeOverFuncReturnProtocol pins the #next/#rv protocol for `return`
// inside a loop body:
//   - __rf_next_<tag> and one __rf_rv_<tag>_<i> per enclosing result are
//     declared
//   - the outermost loop emits `if __rf_next == -1 { return __rf_rv... }`
//   - a nested loop emits `if __rf_next != 0 { return false }` (propagate)
func TestRangeOverFuncReturnProtocol(t *testing.T) {
	nodes := walkNodes(exportRangeFuncSource(t, rangeFuncSrc))

	var sawNext, sawRv bool
	for _, n := range nodes {
		if n.kind != "vardecl" {
			continue
		}
		names, _ := n.fields["names"].([]any)
		for _, nm := range names {
			s, ok := nm.(string)
			if !ok {
				continue
			}
			if strings.HasPrefix(s, "__rf_next_") {
				sawNext = true
			}
			if strings.HasPrefix(s, "__rf_rv_") {
				sawRv = true
			}
		}
	}
	if !sawNext {
		t.Errorf("no __rf_next_ vardecl (return protocol) emitted")
	}
	if !sawRv {
		t.Errorf("no __rf_rv_ vardecl (return protocol) emitted")
	}

	// Post-dispatch: `if __rf_next_N == -1 { return ... }`.
	var sawPostDispatch bool
	for _, n := range nodes {
		if n.kind != "if" {
			continue
		}
		cond, ok := n.fields["cond"].(map[string]any)
		if !ok || cond["kind"] != "binary" {
			continue
		}
		cf, _ := cond["fields"].(map[string]any)
		if cf["op"] != "==" {
			continue
		}
		x, _ := cf["x"].(map[string]any)
		xf, _ := x["fields"].(map[string]any)
		xn, _ := xf["name"].(string)
		if !strings.HasPrefix(xn, "__rf_next_") {
			continue
		}
		y, _ := cf["y"].(map[string]any)
		yf, _ := y["fields"].(map[string]any)
		if yf["const"] != "-1" {
			continue
		}
		sawPostDispatch = true
	}
	if !sawPostDispatch {
		t.Errorf("no `if __rf_next_N == -1` post-dispatch found")
	}

	// Propagate (nested()): `if __rf_next_N != 0 { return false }`.
	var sawPropagate bool
	for _, n := range nodes {
		if n.kind != "if" {
			continue
		}
		cond, ok := n.fields["cond"].(map[string]any)
		if !ok || cond["kind"] != "binary" {
			continue
		}
		cf, _ := cond["fields"].(map[string]any)
		if cf["op"] != "!=" {
			continue
		}
		x, _ := cf["x"].(map[string]any)
		xf, _ := x["fields"].(map[string]any)
		xn, _ := xf["name"].(string)
		if !strings.HasPrefix(xn, "__rf_next_") {
			continue
		}
		y, _ := cf["y"].(map[string]any)
		yf, _ := y["fields"].(map[string]any)
		if yf["const"] != "0" {
			continue
		}
		then, _ := n.fields["then"].(map[string]any)
		tf, _ := then["fields"].(map[string]any)
		stmts, _ := tf["stmts"].([]any)
		if len(stmts) != 1 {
			continue
		}
		st, _ := stmts[0].(map[string]any)
		if st["kind"] != "return" {
			continue
		}
		sawPropagate = true
	}
	if !sawPropagate {
		t.Errorf("no `if __rf_next_N != 0 { return false }` propagate found (nested loop)")
	}
}

// TestRangeOverFuncAssignForm pins the `for k, v = range seq` (assign, not
// define) form: the yield takes fresh __rf_p_ params and the body is
// prepended with `k, v = __rf_p_0, __rf_p_1`.
func TestRangeOverFuncAssignForm(t *testing.T) {
	nodes := walkNodes(exportRangeFuncSource(t, rangeFuncSrc))

	// Find the yield funclit of assignForm's loop: params named __rf_p_* and
	// the body's first statement an assign whose rhs idents are __rf_p_*.
	var sawPrependAssign bool
	for _, n := range nodes {
		if n.kind != "funclit" {
			continue
		}
		f := n.fields
		params, _ := f["params"].([]any)
		allFresh := len(params) == 2
		for _, pm := range params {
			pmm, _ := pm.(map[string]any)
			pf, _ := pmm["fields"].(map[string]any)
			pn, _ := pf["name"].(string)
			if !strings.HasPrefix(pn, "__rf_p_") {
				allFresh = false
			}
		}
		if !allFresh {
			continue
		}
		body, _ := f["body"].(map[string]any)
		bf, _ := body["fields"].(map[string]any)
		stmts, _ := bf["stmts"].([]any)
		if len(stmts) == 0 {
			continue
		}
		first, _ := stmts[0].(map[string]any)
		if first["kind"] != "assign" {
			continue
		}
		af, _ := first["fields"].(map[string]any)
		rhs, _ := af["rhs"].([]any)
		if len(rhs) != 2 {
			continue
		}
		rhsFresh := true
		for _, r := range rhs {
			rm, _ := r.(map[string]any)
			rf, _ := rm["fields"].(map[string]any)
			rn, _ := rf["name"].(string)
			if rm["kind"] != "ident" || !strings.HasPrefix(rn, "__rf_p_") {
				rhsFresh = false
			}
		}
		if rhsFresh {
			sawPrependAssign = true
		}
	}
	if !sawPrependAssign {
		t.Errorf("no assign-form yield found with prepended `k, v = __rf_p_*`")
	}
}

// TestRangeOverFuncLoudFailures: control flow the yield protocol cannot
// express fails loud with a scope error naming the limitation — never
// silently miscompiles.
func TestRangeOverFuncLoudFailures(t *testing.T) {
	cases := []struct {
		name string
		src  string
		want string
	}{
		{
			name: "labeled break",
			src: `package main

func each1(yield func(int) bool) {
	for i := 0; i < 3; i++ {
		if !yield(i) {
			return
		}
	}
}

func main() {
outer:
	for v := range each1 {
		if v == 1 {
			break outer
		}
		_ = v
	}
}
`,
			want: "labeled break/continue",
		},
		{
			name: "goto out",
			src: `package main

func each1(yield func(int) bool) {
	for i := 0; i < 3; i++ {
		if !yield(i) {
			return
		}
	}
}

func main() {
	for v := range each1 {
		if v == 1 {
			goto done
		}
		_ = v
	}
done:
}
`,
			want: "goto out of range-over-func",
		},
		{
			name: "defer in body",
			src: `package main

func each1(yield func(int) bool) {
	for i := 0; i < 3; i++ {
		if !yield(i) {
			return
		}
	}
}

func main() {
	for v := range each1 {
		defer println(v)
	}
}
`,
			want: "defer in range-over-func",
		},
	}
	for _, c := range cases {
		dir := t.TempDir()
		p := filepath.Join(dir, "bad.go")
		if err := os.WriteFile(p, []byte(c.src), 0644); err != nil {
			t.Fatal(err)
		}
		_, err := ExportFile(p)
		if err == nil {
			t.Errorf("%s: expected scope error, got success", c.name)
			continue
		}
		if !strings.Contains(err.Error(), c.want) {
			t.Errorf("%s: error %q does not name the limitation (%q)", c.name, err, c.want)
		}
	}
}

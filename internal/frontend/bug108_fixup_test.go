package main

// bug-108 fixups after independent APPROVE-WITH-FIXUPS review of
// 28bc333f (REVIEW-2026-12-08-bug108-28bc333f.md):
//
//   FX-1 (merge-blocking): typeKeyOf's Interface case appended ALL
//   embedded types to the implkey, so interface{io.Reader} and
//   interface{Read([]byte)(int,error)} — identical in gc — keyed
//   differently in method-param position and the backend implements
//   check rejected a valid implementation. Only embedded terms that
//   restrict the type set beyond the method set may be appended.
//
//   FX-2 (merge-blocking): the namedIDs dedup key was the display
//   name (namedTypeName/qualifiedNameForType via types.TypeString),
//   which renders struct{x int} / interface{m()} identically
//   regardless of the unexported field/method package, so
//   Box[struct{x int}] from two packages shared one wire id.
//
//   FX-3/FX-5 (non-blocking, same code paths): mentionsTypeParam had
//   no Interface case; substType's Interface rebuild retained the
//   unsubstituted interface as receiver on unchanged explicit
//   methods.
//
//   FX-4: alias-result and embedded-interface-result two-instantiation
//   probes for the canonical pair desugar.
//
// Red on 28bc333f: FX-1 wire/unit tests (implkey mismatch), FX-2
// (shared wire id), FX-3 (false), FX-5 (stale receiver). FX-4 probes
// pin behavior that already worked. gc oracle: the FX-1 program
// prints "impl ok" twice; alias/embedded programs print true/1/true/s
// shapes like the struct/interface probes.

import (
	"go/ast"
	"go/importer"
	"go/parser"
	"go/token"
	"go/types"
	"strings"
	"testing"
)

// TestBug108EmbeddedVsExplicitImplKey (FX-1, wire level): a method
// whose parameter spells an interface by embedding must share its
// implkey with the same method spelling the interface explicitly, in
// both directions — otherwise the runtime implements check rejects
// S as an I even though gc accepts it (prints "impl ok" twice).
func TestBug108EmbeddedVsExplicitImplKey(t *testing.T) {
	doc := exportFuncValueProg(t, `package main

import "io"

type I interface{ M(interface{ io.Reader }) }
type S struct{}

func (S) M(interface{ Read([]byte) (int, error) }) {}

type I2 interface{ M(interface{ Read([]byte) (int, error) }) }
type S2 struct{}

func (S2) M(interface{ io.Reader }) {}

func main() {
	var i I = S{}
	i.M(nil)
	var i2 I2 = S2{}
	i2.M(nil)
	println("impl ok")
}
`)
	entries := typeEntries(t, doc)
	ifaceImplKey := func(name string) string {
		_, detail := findNamedEntry(t, entries, name)
		under, _ := detail["underlying"].(float64)
		um, _ := entries[int(under)].(map[string]any)
		ud, _ := um["detail"].(map[string]any)
		methods, _ := ud["methods"].([]any)
		if len(methods) != 1 {
			t.Fatalf("%s underlying methods = %d, want 1", name, len(methods))
		}
		mm, _ := methods[0].(map[string]any)
		ik, _ := mm["implkey"].(string)
		return ik
	}
	implImplKey := func(name string) string {
		_, detail := findNamedEntry(t, entries, name)
		methods, _ := detail["methods"].([]any)
		for _, mv := range methods {
			mm, _ := mv.(map[string]any)
			if mm["name"] == "M" {
				ik, _ := mm["implkey"].(string)
				return ik
			}
		}
		t.Fatalf("%s has no M method entry", name)
		return ""
	}
	if got, want := implImplKey("main.S"), ifaceImplKey("main.I"); got != want {
		t.Fatalf("S.M implkey %q != I.M implkey %q (embedded vs explicit spelling must match)", got, want)
	}
	if got, want := implImplKey("main.S2"), ifaceImplKey("main.I2"); got != want {
		t.Fatalf("S2.M implkey %q != I2.M implkey %q (explicit vs embedded spelling must match)", got, want)
	}
}

// typeCheckBug108 type-checks src as package p and returns the scope.
func typeCheckBug108(t *testing.T, src string) *types.Scope {
	t.Helper()
	fset := token.NewFileSet()
	f, err := parser.ParseFile(fset, "p.go", src, 0)
	if err != nil {
		t.Fatal(err)
	}
	conf := types.Config{Importer: importer.Default()}
	pkg, err := conf.Check("p", fset, []*ast.File{f}, nil)
	if err != nil {
		t.Fatal(err)
	}
	return pkg.Scope()
}

// TestBug108TypeKeyInterfaceIdentity (FX-1, unit level): typeKeyOf is
// an identity-for-matching key — equal iff gc-identical for these
// interface spellings. Method-set-only embeddeds (named, anonymous,
// alias, generic instantiation) expand away; type-set restrictions
// (union terms, specific types, comparable) remain distinguishing,
// including when nested inside embedded interfaces.
func TestBug108TypeKeyInterfaceIdentity(t *testing.T) {
	scope := typeCheckBug108(t, `package p

import "io"

type ReaderAlias = io.Reader
type Getter[T any] interface{ Get() T }

type EmbedNamed interface{ io.Reader }
type Explicit interface{ Read([]byte) (int, error) }
type EmbedAnon interface{ interface{ io.Reader } }
type EmbedAlias interface{ ReaderAlias }
type EmbedGeneric interface{ Getter[int] }
type ExplicitGeneric interface{ Get() int }
type EmbedError interface{ error }
type ExplicitError interface{ Error() string }

type TildeInt interface{ ~int }
type TildeIntNested interface{ interface{ ~int } }
type TildeString interface{ ~string }
type UnionIS interface{ ~int | ~string }
type UnionSI interface{ ~string | ~int }
type SpecificInt interface{ int }
type Comparable interface{ comparable }
type ComparableNested interface{ interface{ comparable } }
type ComparableMethod interface{ comparable; M() }
type MethodOnly interface{ M() }
type ReaderTildeInt interface{ io.Reader; ~int }
type ExplicitTildeInt interface{ Read([]byte) (int, error); ~int }
type Empty interface{}
`)
	key := func(name string) string {
		obj := scope.Lookup(name)
		if obj == nil {
			t.Fatalf("no %s in scope", name)
		}
		return typeKeyOf(obj.Type().Underlying())
	}
	equal := [][2]string{
		{"EmbedNamed", "Explicit"},
		{"EmbedAnon", "Explicit"},
		{"EmbedAlias", "Explicit"},
		{"EmbedGeneric", "ExplicitGeneric"},
		{"EmbedError", "ExplicitError"},
		{"TildeInt", "TildeIntNested"},
		{"UnionIS", "UnionSI"},
		{"Comparable", "ComparableNested"},
		{"ReaderTildeInt", "ExplicitTildeInt"},
	}
	for _, pair := range equal {
		if a, b := key(pair[0]), key(pair[1]); a != b {
			t.Errorf("typeKeyOf(%s) = %q, typeKeyOf(%s) = %q, want equal (gc-identical)", pair[0], a, pair[1], b)
		}
	}
	unequal := [][2]string{
		{"TildeInt", "TildeString"},
		{"TildeInt", "SpecificInt"},
		{"Comparable", "Empty"},
		{"ComparableMethod", "MethodOnly"},
		{"ReaderTildeInt", "EmbedNamed"},
		{"UnionIS", "TildeInt"},
	}
	for _, pair := range unequal {
		if a, b := key(pair[0]), key(pair[1]); a == b {
			t.Errorf("typeKeyOf(%s) == typeKeyOf(%s) == %q, want distinct (different type sets)", pair[0], pair[1], a)
		}
	}
	// ifaceStructKey (anonymous-interface wire dedup) must agree: same
	// identity semantics, or two spellings mint two wire ids / two
	// restrictions share one.
	ifaceKey := func(name string) string {
		return ifaceStructKey(scope.Lookup(name).Type().Underlying().(*types.Interface))
	}
	if a, b := ifaceKey("EmbedNamed"), ifaceKey("Explicit"); a != b {
		t.Errorf("ifaceStructKey(EmbedNamed) = %q, ifaceStructKey(Explicit) = %q, want equal", a, b)
	}
	if a, b := ifaceKey("TildeInt"), ifaceKey("TildeString"); a == b {
		t.Errorf("ifaceStructKey(TildeInt) == ifaceStructKey(TildeString) == %q, want distinct", a)
	}
	if a, b := ifaceKey("Comparable"), ifaceKey("Empty"); a == b {
		t.Errorf("ifaceStructKey(Comparable) == ifaceStructKey(Empty) == %q, want distinct", a)
	}
}

// TestBug108NamedIDsUnexportedPkgPath (FX-2): Box[struct{x int}]
// instantiated with the unexported field from two different packages
// is two different Go types and must mint two wire ids, even though
// the display name is identical; likewise Box[interface{m()}]. The
// same instantiation again must dedup to the same id, and identical
// types spelled differently (embedded vs explicit interface, byte vs
// uint8, renamed func params) must share one id.
func TestBug108NamedIDsUnexportedPkgPath(t *testing.T) {
	pkgMain := types.NewPackage("main", "main")
	pkgA := types.NewPackage("example.com/aaa", "aaa")
	pkgB := types.NewPackage("example.com/bbb", "bbb")

	tp := types.NewTypeParam(types.NewTypeName(0, pkgMain, "T", nil),
		types.NewInterfaceType(nil, nil).Complete())
	box := types.NewNamed(types.NewTypeName(0, pkgMain, "Box", nil), nil, nil)
	box.SetTypeParams([]*types.TypeParam{tp})
	box.SetUnderlying(types.NewStruct([]*types.Var{
		types.NewField(0, pkgMain, "V", tp, false),
	}, nil))

	inst := func(arg types.Type) types.Type {
		t.Helper()
		it, err := types.Instantiate(nil, box, []types.Type{arg}, false)
		if err != nil {
			t.Fatal(err)
		}
		return it
	}
	structArg := func(pkg *types.Package) types.Type {
		return types.NewStruct([]*types.Var{
			types.NewField(0, pkg, "x", types.Typ[types.Int], false),
		}, nil)
	}
	ifaceArg := func(pkg *types.Package) types.Type {
		m := types.NewFunc(0, pkg, "m",
			types.NewSignatureType(nil, nil, nil, nil, nil, false))
		return types.NewInterfaceType([]*types.Func{m}, nil).Complete()
	}

	e := &exporter{
		typeIDs:      make(map[types.Type]int),
		typeparamIDs: make(map[*types.TypeName]int),
		substTypeIDs: make(map[types.Type]int),
		substCanon:   make(map[string]types.Type),
		namedIDs:     make(map[string]int),
		ifaceIDs:     make(map[string]int),
		objIDs:       make(map[types.Object]int),
		sizes:        types.SizesFor("gc", "amd64"),
	}
	idOf := func(arg types.Type) int {
		t.Helper()
		id, err := e.typeID(inst(arg))
		if err != nil {
			t.Fatal(err)
		}
		return id
	}

	idStructA := idOf(structArg(pkgA))
	idStructB := idOf(structArg(pkgB))
	if idStructA == idStructB {
		t.Fatalf("Box[struct{x int}] from aaa and bbb share wire id %d, want distinct (unexported field pkgpath is identity)", idStructA)
	}
	if got := idOf(structArg(pkgA)); got != idStructA {
		t.Fatalf("Box[struct{x int}] from aaa again = id %d, want dedup to %d", got, idStructA)
	}
	// Display name unchanged (and identical) for both.
	nameA, _ := e.types[idStructA].Detail["name"].(string)
	nameB, _ := e.types[idStructB].Detail["name"].(string)
	if nameA != nameB || !strings.Contains(nameA, "struct{x int}") {
		t.Fatalf("display names = %q / %q, want identical Box[struct{x int}] spelling", nameA, nameB)
	}

	idIfaceA := idOf(ifaceArg(pkgA))
	idIfaceB := idOf(ifaceArg(pkgB))
	if idIfaceA == idIfaceB {
		t.Fatalf("Box[interface{m()}] from aaa and bbb share wire id %d, want distinct (unexported method pkgpath is identity)", idIfaceA)
	}
	if got := idOf(ifaceArg(pkgA)); got != idIfaceA {
		t.Fatalf("Box[interface{m()}] from aaa again = id %d, want dedup to %d", got, idIfaceA)
	}

	// Identical types, different spellings: one wire id.
	readSig := types.NewSignatureType(nil, nil, nil,
		types.NewTuple(types.NewVar(0, pkgA, "p", types.NewSlice(types.Typ[types.Byte]))),
		types.NewTuple(
			types.NewVar(0, pkgA, "n", types.Typ[types.Int]),
			types.NewVar(0, pkgA, "err", types.Universe.Lookup("error").Type())),
		false)
	read := types.NewFunc(0, pkgA, "Read", readSig)
	explicit := types.NewInterfaceType([]*types.Func{read}, nil).Complete()
	readerNamed := types.NewNamed(types.NewTypeName(0, pkgA, "Reader", nil), nil, nil)
	readerNamed.SetUnderlying(types.NewInterfaceType([]*types.Func{read}, nil).Complete())
	embedded := types.NewInterfaceType(nil, []types.Type{readerNamed}).Complete()
	if a, b := idOf(embedded), idOf(explicit); a != b {
		t.Fatalf("Box[interface{Reader}] id %d != Box[interface{Read...}] id %d, want one id for identical types", a, b)
	}
	if a, b := idOf(types.Typ[types.Byte]), idOf(types.Typ[types.Uint8]); a != b {
		t.Fatalf("Box[byte] id %d != Box[uint8] id %d, want one id", a, b)
	}
	sigA := types.NewSignatureType(nil, nil, nil,
		types.NewTuple(types.NewVar(0, pkgMain, "a", types.Typ[types.Int])), nil, false)
	sigB := types.NewSignatureType(nil, nil, nil,
		types.NewTuple(types.NewVar(0, pkgMain, "b", types.Typ[types.Int])), nil, false)
	if a, b := idOf(sigA), idOf(sigB); a != b {
		t.Fatalf("Box[func(a int)] id %d != Box[func(b int)] id %d, want one id (param names are not identity)", a, b)
	}
}

// TestBug108MentionsTypeParamInterface (FX-3): an interface mentioning
// a type parameter — explicit method, embedded anonymous interface,
// embedded union — must report true so unbound interface results
// fail fast instead of leaking.
func TestBug108MentionsTypeParamInterface(t *testing.T) {
	pkg := types.NewPackage("p", "p")
	tp := types.NewTypeParam(types.NewTypeName(0, pkg, "T", nil),
		types.NewInterfaceType(nil, nil).Complete())
	mkIface := func(methods []*types.Func, embeddeds []types.Type) *types.Interface {
		return types.NewInterfaceType(methods, embeddeds).Complete()
	}
	mReturning := func(result types.Type) *types.Func {
		sig := types.NewSignatureType(nil, nil, nil, nil,
			types.NewTuple(types.NewVar(0, pkg, "", result)), false)
		return types.NewFunc(0, pkg, "M", sig)
	}
	cases := []struct {
		name string
		typ  types.Type
		want bool
	}{
		{"explicit method", mkIface([]*types.Func{mReturning(tp)}, nil), true},
		{"embedded anonymous", mkIface(nil, []types.Type{mkIface([]*types.Func{mReturning(tp)}, nil)}), true},
		// Not Complete()d: go/types cannot compute the type set of
		// ~T for a manually minted T; mentionsTypeParam must not care.
		{"embedded union", types.NewInterfaceType(nil, []types.Type{types.NewUnion([]*types.Term{types.NewTerm(true, tp)})}), true},
		{"concrete", mkIface([]*types.Func{mReturning(types.Typ[types.Int])}, nil), false},
		{"empty", mkIface(nil, nil), false},
	}
	for _, c := range cases {
		if got := mentionsTypeParam(c.typ); got != c.want {
			t.Errorf("mentionsTypeParam(interface %s) = %v, want %v", c.name, got, c.want)
		}
	}
}

// TestBug108SubstInterfaceStripsAllRecvs (FX-5): rebuilding an
// interface under substitution (mixed explicit unchanged + explicit
// changed + embedded generic) must not retain the unsubstituted
// interface as any method's receiver.
func TestBug108SubstInterfaceStripsAllRecvs(t *testing.T) {
	pkg := types.NewPackage("p", "p")
	tp := types.NewTypeParam(types.NewTypeName(0, pkg, "T", nil),
		types.NewInterfaceType(nil, nil).Complete())

	// Getter[T] interface{ Get() T }, embedded as Getter[T].
	getter := types.NewNamed(types.NewTypeName(0, pkg, "Getter", nil), nil, nil)
	getter.SetTypeParams([]*types.TypeParam{tp})
	getSig := types.NewSignatureType(nil, nil, nil, nil,
		types.NewTuple(types.NewVar(0, pkg, "", tp)), false)
	getter.SetUnderlying(types.NewInterfaceType(
		[]*types.Func{types.NewFunc(0, pkg, "Get", getSig)}, nil).Complete())
	getterT, err := types.Instantiate(nil, getter, []types.Type{tp}, false)
	if err != nil {
		t.Fatal(err)
	}

	mkMethod := func(name string, result types.Type) *types.Func {
		sig := types.NewSignatureType(nil, nil, nil, nil,
			types.NewTuple(types.NewVar(0, pkg, "", result)), false)
		return types.NewFunc(0, pkg, name, sig)
	}
	old := types.NewInterfaceType(
		[]*types.Func{mkMethod("M", types.Typ[types.Int]), mkMethod("N", tp)},
		[]types.Type{getterT}).Complete()

	e := &exporter{
		subst:      &typeSubst{bind: map[*types.TypeParam]types.Type{tp: types.Typ[types.Int]}},
		substCanon: make(map[string]types.Type),
	}
	got, ok := e.substType(old).(*types.Interface)
	if !ok {
		t.Fatalf("substType(interface) = %T, want *types.Interface", e.substType(old))
	}
	if got == old {
		t.Fatal("substType returned the unsubstituted interface")
	}
	for i := 0; i < got.NumMethods(); i++ {
		m := got.Method(i)
		sig, _ := m.Type().(*types.Signature)
		if sig == nil {
			t.Fatalf("method %s has non-signature type %T", m.Name(), m.Type())
		}
		if recv := sig.Recv(); recv != nil && recv.Type() == types.Type(old) {
			t.Errorf("method %s receiver still points at the unsubstituted interface", m.Name())
		}
		// Substituted results: every method returns int now.
		if sig.Results().Len() != 1 || sig.Results().At(0).Type() != types.Typ[types.Int] {
			t.Errorf("method %s results = %v, want (int)", m.Name(), sig.Results())
		}
	}
	if got.NumMethods() != 3 {
		t.Fatalf("substituted interface methods = %d, want 3 (M, N, Get)", got.NumMethods())
	}
}

// TestMRFuncValueAliasResultTwoInstantiations (FX-4): a generic func
// value returning a generic alias instantiation at two instantiations
// must mint two canonical pairs with substituted shapes. gc prints
// true, 1, true, s.
func TestMRFuncValueAliasResultTwoInstantiations(t *testing.T) {
	doc := exportFuncValueProg(t, `package main

type Alias[T any] = struct{ X T }

func use[T any](f func() (Alias[T], bool)) T {
	a, b := f()
	println(b)
	return a.X
}

func main() {
	println(use[int](func() (Alias[int], bool) { return Alias[int]{1}, true }))
	println(use[string](func() (Alias[string], bool) { return Alias[string]{"s"}, true }))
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

// TestMRFuncValueEmbeddedInterfaceResultTwoInstantiations (FX-4): a
// generic func value returning an interface that embeds a generic
// interface (pure embedded, and mixed explicit+embedded) at two
// instantiations must mint two canonical pairs with substituted
// implkeys and no typeparam leak. gc prints true, 1, true, s.
func TestMRFuncValueEmbeddedInterfaceResultTwoInstantiations(t *testing.T) {
	progs := map[string]string{
		"embedded": `package main

type Getter[T any] interface{ Get() T }
type box[T any] struct{ v T }

func (b box[T]) Get() T { return b.v }

func use[T any](f func() (interface{ Getter[T] }, bool)) T {
	a, b := f()
	println(b)
	return a.Get()
}

func main() {
	println(use[int](func() (interface{ Getter[int] }, bool) { return box[int]{1}, true }))
	println(use[string](func() (interface{ Getter[string] }, bool) { return box[string]{"s"}, true }))
}
`,
		"mixed": `package main

type Getter[T any] interface{ Get() T }
type box[T any] struct{ v T }

func (b box[T]) Get() T { return b.v }
func (b box[T]) M() T   { return b.v }

func use[T any](f func() (interface {
	Getter[T]
	M() T
}, bool)) T {
	a, b := f()
	println(b)
	return a.Get()
}

func main() {
	println(use[int](func() (interface {
		Getter[int]
		M() int
	}, bool) {
		return box[int]{1}, true
	}))
	println(use[string](func() (interface {
		Getter[string]
		M() string
	}, bool) {
		return box[string]{"s"}, true
	}))
}
`,
	}
	for name, src := range progs {
		t.Run(name, func(t *testing.T) {
			doc := exportFuncValueProg(t, src)
			shapes := sigPairF0Shapes(t, doc)
			if len(shapes) != 2 {
				t.Fatalf("sig pair count = %d (%v), want 2 (one per instantiation)", len(shapes), shapes)
			}
			joined := strings.Join(shapes, " ")
			if strings.Contains(joined, "typeparam") {
				t.Fatalf("sig pair f0 shapes leak type parameter: %v", shapes)
			}
			if !strings.Contains(joined, "func()(basic:2)") || !strings.Contains(joined, "func()(basic:17)") {
				t.Fatalf("sig pair f0 shapes = %v, want Get() int and Get() string interfaces", shapes)
			}
		})
	}
}

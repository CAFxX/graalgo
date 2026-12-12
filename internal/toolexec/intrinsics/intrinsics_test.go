package intrinsics

import (
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strings"
	"testing"
)

// The checked-in Java dispatch table is what the registry generates.
// verifies: GG-0020 (partly: the intrinsic surface is one versioned
// registry, and the backend's dispatch table is its current generated image;
// the rtype/itab layouts reflect uses and the per-release audit are not
// checked here)
func TestJavaUpToDate(t *testing.T) {
	got, err := os.ReadFile(filepath.Join("..", filepath.FromSlash(JavaPath)))
	if err != nil {
		t.Fatal(err)
	}
	if string(got) != Registry.Java() {
		t.Errorf("%s is stale: run `go generate ./intrinsics` in internal/toolexec", JavaPath)
	}
}

func TestParse(t *testing.T) {
	tab, err := Parse("version 3\nintrinsic a/b.F C func(int, func(int) (int, error)) (string, bool) # c\nreplace a/b.G C func()\n")
	if err != nil {
		t.Fatal(err)
	}
	if tab.Version != 3 || len(tab.Entries) != 2 {
		t.Fatalf("got %+v", tab)
	}
	e, ok := tab.Lookup("a/b.F")
	if !ok || e.Replace || e.Class != "C" {
		t.Fatalf("Lookup = %+v, %v", e, ok)
	}
	params, results, err := SplitSig(e.Sig)
	if err != nil || !reflect.DeepEqual(params, []string{"int", "func(int) (int, error)"}) || !reflect.DeepEqual(results, []string{"string", "bool"}) {
		t.Errorf("SplitSig = %q, %q, %v", params, results, err)
	}
	if g, _ := tab.Lookup("a/b.G"); !g.Replace {
		t.Errorf("a/b.G is not a replace entry")
	}
	if _, ok := tab.Lookup("a/b.H"); ok {
		t.Errorf("a/b.H found")
	}
	// The hash covers every field of every entry and the version.
	for _, other := range []string{
		"version 4\nintrinsic a/b.F C func(int, func(int) (int, error)) (string, bool)\nreplace a/b.G C func()\n",
		"version 3\nintrinsic a/b.F C func(int, func(int) (int, error)) (string, bool)\nintrinsic a/b.G C func()\n",
		"version 3\nintrinsic a/b.F C func(int, func(int) (int, error)) string\nreplace a/b.G C func()\n",
		"version 3\nintrinsic a/b.F D func(int, func(int) (int, error)) (string, bool)\nreplace a/b.G C func()\n",
	} {
		o, err := Parse(other)
		if err != nil {
			t.Fatal(err)
		}
		if o.Hash == tab.Hash {
			t.Errorf("same hash for a different registry:\n%s", other)
		}
	}
}

func TestParseErrors(t *testing.T) {
	for text, want := range map[string]string{
		"intrinsic a.F C func()\n":                                        "no version",
		"version 1\nversion 2\n":                                          "exactly one",
		"version 1\nintrinsic a.F C func()\nreplace a.F C func()\n":       "registered twice",
		"version 1\nintrinsic a.b.F C func()\nintrinsic a/b.F C func()\n": "same Java method",
		"version 1\nintrinsic F C func()\n":                               "no package",
		"version 1\nintrinsic a.F C int\n":                                "not a function type key",
		"version 1\nintrinsic a.F 9C func()\n":                            "not a Java identifier",
		"version 1\nbogus a.F C func()\n":                                 "unknown declaration",
		"version 1\nintrinsic a.F C func() @nope\n":                       "unknown capability @nope",
		"version 1\nreplace a.F C func() @java\n":                         "carries no capability",
		"version 1\nmethod a.T.M C func() @java\n":                        "a method entry carries no capability",
		"version 1\nintrinsic a.F C @java\n":                              "want `intrinsic SYMBOL CLASS SIGNATURE [+sized] [@CAPABILITY]`",
		"version 1\nintrinsic a.F C +sized\n":                             "want `intrinsic SYMBOL CLASS SIGNATURE [+sized] [@CAPABILITY]`",
		"version 1\nintrinsic a.F C func() +big\n":                        "unknown attribute +big",
		"version 1\nintrinsic a.F C func() @java +sized\n":                "want `intrinsic SYMBOL CLASS SIGNATURE [+sized] [@CAPABILITY]`",
		"version 1\nintrinsic a.F C func() +sized +sized\n":               "want `intrinsic SYMBOL CLASS SIGNATURE [+sized] [@CAPABILITY]`",
	} {
		if _, err := Parse(text); err == nil || !strings.Contains(err.Error(), want) {
			t.Errorf("Parse(%q) = %v, want error containing %q", text, err, want)
		}
	}
}

// A capability tag is the entry's last field, never part of its signature,
// and the hash covers it: a bundle linked against other grants is refused.
func TestCapability(t *testing.T) {
	tab, err := Parse("version 1\nintrinsic a.F C func(int) (string, bool) @polyglot # x\nintrinsic a.H C func() @java\nmethod a.T.M C func()\n")
	if err != nil {
		t.Fatal(err)
	}
	for sym, want := range map[string]string{"a.F": "polyglot", "a.H": "java", "a.T.M": ""} {
		if e, _ := tab.Lookup(sym); e.Capability != want || strings.Contains(e.Sig, "@") {
			t.Errorf("%s: capability %q, signature %q; want %q", sym, e.Capability, e.Sig, want)
		}
	}
	other, err := Parse("version 1\nintrinsic a.F C func(int) (string, bool) @java\nintrinsic a.H C func() @java\nmethod a.T.M C func()\n")
	if err != nil {
		t.Fatal(err)
	}
	if other.Hash == tab.Hash {
		t.Errorf("the registry hash does not cover the capability")
	}
	if !slices.IsSorted(Capabilities) || !strings.Contains(tab.Java(), `CAPABILITIES = java.util.List.of("java", "polyglot");`) {
		t.Errorf("Capabilities %q unsorted or not generated", Capabilities)
	}
}

// A `+sized` entry's root polls at entry, before its O(n) work, and no other
// root does; the attribute is never part of the signature, and the hash
// covers it.
func TestSized(t *testing.T) {
	text := "version 1\nintrinsic a.F C func([]uint8) int +sized @java\nreplace a.G C func(string) int +sized\nintrinsic a.H C func(int) int\n"
	tab, err := Parse(text)
	if err != nil {
		t.Fatal(err)
	}
	for sym, want := range map[string]bool{"a.F": true, "a.G": true, "a.H": false} {
		e, _ := tab.Lookup(sym)
		if e.Sized != want || strings.Contains(e.Sig, "+") {
			t.Errorf("%s: sized %v, signature %q; want sized %v", sym, e.Sized, e.Sig, want)
		}
		java := tab.Java()
		body := java[strings.Index(java, "class R_"+MethodName(sym)+" "):]
		body = body[:strings.Index(body, "\n    }\n")]
		if polls := strings.Contains(body, "Safepoint.poll(this);\n            "); polls != want {
			t.Errorf("%s: root polls at entry = %v, want %v:\n%s", sym, polls, want, body)
		}
	}
	other, err := Parse(strings.Replace(text, "int +sized @java", "int @java", 1))
	if err != nil {
		t.Fatal(err)
	}
	if other.Hash == tab.Hash {
		t.Errorf("the registry hash does not cover the sized bit")
	}
}

// constantWorkSlices are the registry's entries that take a slice and are not
// `+sized`, each with the reason its work does not grow with the slice
// between two polls.
var constantWorkSlices = map[string]string{
	"reflect.rselect":              "reflect.Select first loops over the same cases in Go, which polls",
	"reflect.callFunc":             "a call: the slices are its arguments, and the Go callee polls at entry",
	"reflect.callMethodByName":     "a call: the slices are its arguments, and the Go callee polls at entry",
	"reflect.typeFuncOf":           "FuncOf panics above 128 parameters before calling it",
	"reflect.typeStructOf":         "StructOf first loops over the same fields in Go, which polls",
	"graalgo/polyglot.execute":     "a foreign call: the slice is its arguments",
	"graalgo/polyglot.invoke":      "a foreign call: the slice is its arguments",
	"graalgo/polyglot.instantiate": "a foreign call: the slice is its arguments",
	"graalgo/polyglot.newGuest":    "a guest context's creation: its options",
}

// Every entry that takes a slice is `+sized` or listed in constantWorkSlices
// with its reason: a new O(n) intrinsic cannot slip in unmarked
// (performance.md §8.13), and a listed entry must still exist unmarked.
func TestSizedSlices(t *testing.T) {
	for _, e := range Registry.Entries {
		params, _, err := SplitSig(e.Sig)
		if err != nil {
			t.Fatal(err)
		}
		slice := slices.ContainsFunc(params, func(p string) bool { return strings.HasPrefix(p, "[]") })
		_, listed := constantWorkSlices[e.Symbol]
		if slice && !e.Sized && !listed {
			t.Errorf("%s takes a slice: mark it `+sized` or list it in constantWorkSlices with the reason", e.Symbol)
		}
		if listed && (e.Sized || !slice) {
			t.Errorf("%s is in constantWorkSlices but is sized or takes no slice", e.Symbol)
		}
	}
	for sym := range constantWorkSlices {
		if _, ok := Registry.Lookup(sym); !ok {
			t.Errorf("constantWorkSlices lists %s, which the registry does not", sym)
		}
	}
}

// A method's Java implementation takes the receiver before the arguments of
// its signature; a function's does not.
func TestMethodReceiver(t *testing.T) {
	tab, err := Parse("version 1\nmethod p.(*T).M C func(int) string\nintrinsic p.F C func(int) string\nmethod q.v2.T.N C func()\n")
	if err != nil {
		t.Fatal(err)
	}
	java := tab.Java()
	for _, want := range []string{"C.p___T__M(this, a[1], (long) a[2])", "C.p_F(this, (long) a[1])", "C.q_v2_T_N(this, a[1])"} {
		if !strings.Contains(java, want) {
			t.Errorf("generated Java lacks %q", want)
		}
	}
	if e, _ := tab.Lookup("p.(*T).M"); !e.Method || e.Replace {
		t.Errorf("p.(*T).M parsed as %+v", e)
	}
	other, _ := Parse("version 1\nintrinsic p.(*T).M C func(int) string\nintrinsic p.F C func(int) string\nmethod q.v2.T.N C func()\n")
	if other.Hash == tab.Hash {
		t.Errorf("the registry hash does not cover the method bit")
	}
}

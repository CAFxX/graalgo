package polyglot_test

import (
	"errors"
	"graalgo/java"
	"graalgo/polyglot"
	"math"
	"math/rand"
	"reflect"
	"slices"
	"strings"
	"testing"
)

// Run by test-regression through the installed launcher (`graalgo test
// graalgo/polyglot graalgo/java`): a standalone test binary, so the launch
// grants what its capabilities name (polyglot bindings, Java classes of
// java.* and javax.*). What a context without those grants gives is
// PolyglotProbe's (test-m1r).

func class(t *testing.T, name string) polyglot.Value {
	t.Helper()
	c, err := java.Class(name)
	if err != nil {
		t.Fatalf("java.Class(%q): %v", name, err)
	}
	return c
}

// checker returns must for t: the Value of an operation that must succeed.
func checker(t *testing.T) func(polyglot.Value, error) polyglot.Value {
	return func(v polyglot.Value, err error) polyglot.Value {
		t.Helper()
		if err != nil {
			t.Fatal(err)
		}
		return v
	}
}

func as[T any](t *testing.T, v polyglot.Value) T {
	t.Helper()
	x, err := polyglot.As[T](v)
	if err != nil {
		t.Fatalf("As[%T](%v): %v", x, v, err)
	}
	return x
}

// newList returns a java.util.ArrayList holding xs.
func newList(t *testing.T, xs ...any) polyglot.Value {
	t.Helper()
	must := checker(t)
	l := must(class(t, "java.util.ArrayList").New())
	for _, x := range xs {
		must(l.Invoke("add", x))
	}
	return l
}

func TestListOperations(t *testing.T) {
	t.Parallel()
	must := checker(t)
	l := newList(t, 10, "b", true, 2.5)
	if n := as[int](t, must(l.Invoke("size"))); n != 4 {
		t.Errorf("size() = %d, want 4", n)
	}
	if n, err := l.Len(); n != 4 || err != nil {
		t.Errorf("Len() = %d, %v; want 4, nil", n, err)
	}
	if x := as[string](t, must(l.Index(1))); x != "b" {
		t.Errorf("Index(1) = %q", x)
	}
	if err := l.SetIndex(1, "c"); err != nil {
		t.Fatal(err)
	}
	if x := as[string](t, must(l.Invoke("get", 1))); x != "c" {
		t.Errorf("after SetIndex(1, \"c\"): get(1) = %q", x)
	}
	if x := as[any](t, must(l.Index(2))); x != true {
		t.Errorf("As[any] of a Java true = %#v", x)
	}
	if x := as[any](t, must(l.Index(3))); x != 2.5 {
		t.Errorf("As[any] of a Java 2.5 = %#v", x)
	}
	if x := as[any](t, must(l.Index(0))); x != 10 {
		t.Errorf("As[any] of a Java 10 = %#v (an int)", x)
	}
}

func TestNewStringAndMembers(t *testing.T) {
	t.Parallel()
	must := checker(t)
	sb := must(class(t, "java.lang.StringBuilder").New("ab"))
	must(sb.Invoke("append", "cd"))
	must(sb.Invoke("append", 7))
	if s := sb.String(); s != "abcd7" {
		t.Errorf("String() = %q", s)
	}
	if s := as[string](t, must(sb.Invoke("toString"))); s != "abcd7" {
		t.Errorf("toString() as string = %q", s)
	}
	names, err := sb.Members()
	if err != nil {
		t.Fatal(err)
	}
	for _, m := range []string{"append", "length", "reverse"} {
		if !slices.Contains(names, m) {
			t.Errorf("Members() has no %q: %v", m, names)
		}
	}
	// A string's text is itself, not a display form with quotes.
	if s := must(sb.Invoke("toString")).String(); s != "abcd7" {
		t.Errorf("String() of a Java string = %q", s)
	}
}

func TestStaticsAndFields(t *testing.T) {
	t.Parallel()
	must := checker(t)
	m := class(t, "java.lang.Math")
	if x := as[int](t, must(m.Invoke("max", 3, 7))); x != 7 {
		t.Errorf("Math.max(3, 7) = %d", x)
	}
	if x := as[float64](t, must(m.Get("PI"))); x != math.Pi {
		t.Errorf("Math.PI = %v", x)
	}
	p := must(class(t, "java.awt.Point").New(1, 2))
	if err := p.Set("x", 5); err != nil {
		t.Fatal(err)
	}
	if x := as[int](t, must(p.Get("x"))); x != 5 {
		t.Errorf("after Set(\"x\", 5): x = %d", x)
	}
	if err := p.Set("z", 1); !errors.Is(err, polyglot.ErrUnknownMember) {
		t.Errorf("Set of no such field: %v, want ErrUnknownMember", err)
	}
}

func TestNullAndIdentity(t *testing.T) {
	t.Parallel()
	must := checker(t)
	var zero polyglot.Value
	if !zero.IsNull() || !zero.Same(zero) {
		t.Errorf("the zero Value: IsNull %v, Same itself %v", zero.IsNull(), zero.Same(zero))
	}
	l := newList(t, nil)
	null := must(l.Index(0))
	if !null.IsNull() {
		t.Errorf("a Java null: IsNull false")
	}
	if l.IsNull() {
		t.Errorf("a list: IsNull true")
	}
	if !l.Same(l) || l.Same(newList(t)) || l.Same(zero) || zero.Same(l) {
		t.Errorf("Same is not identity")
	}
	if p, err := polyglot.As[*int](null); p != nil || err != nil {
		t.Errorf("As[*int](null) = %v, %v; want nil, nil", p, err)
	}
	if _, err := polyglot.As[int](null); !errors.Is(err, polyglot.ErrType) {
		t.Errorf("As[int](null): %v, want ErrType", err)
	}
}

func TestSentinels(t *testing.T) {
	t.Parallel()
	must := checker(t)
	l := newList(t, 1)
	sb := must(class(t, "java.lang.StringBuilder").New())
	s := must(sb.Invoke("toString"))
	big := must(newList(t, 300).Index(0))
	cases := []struct {
		name string
		err  error
		want error
	}{
		{"Get of no member", second(l.Get("nosuch")), polyglot.ErrUnknownMember},
		{"Invoke of no member", second(l.Invoke("nosuch")), polyglot.ErrUnknownMember},
		{"Index out of range", second(l.Index(5)), polyglot.ErrIndex},
		{"SetIndex out of range", l.SetIndex(-1, 0), polyglot.ErrIndex},
		{"arity", second(l.Invoke("add", 1, 2, 3)), polyglot.ErrArity},
		{"argument type", second(sb.Invoke("setLength", "x")), polyglot.ErrType},
		{"Execute of an object", second(l.Execute()), polyglot.ErrUnsupported},
		{"New of an object", second(l.New()), polyglot.ErrUnsupported},
		{"Len of a non-array", second(sb.Len()), polyglot.ErrUnsupported},
		{"Members of a string", second(s.Members()), polyglot.ErrUnsupported},
		{"As out of range", second(polyglot.As[int8](big)), polyglot.ErrType},
		{"As of a string to int", second(polyglot.As[int](s)), polyglot.ErrType},
		{"Import of no binding", second(polyglot.Import("polyglot_test.unbound")), polyglot.ErrUnknownMember},
		{"Class of no class", second(java.Class("java.util.NoSuchClass")), polyglot.ErrAccess},
		{"Class outside the allow-list", second(java.Class("sun.misc.Unsafe")), polyglot.ErrAccess},
	}
	for _, c := range cases {
		if !errors.Is(c.err, c.want) {
			t.Errorf("%s: %v, want %v", c.name, c.err, c.want)
			continue
		}
		var pe *polyglot.Error
		if errors.As(c.err, &pe) {
			t.Errorf("%s: a refusal is an *Error: %v", c.name, c.err)
		}
		if !strings.HasPrefix(c.err.Error(), "polyglot: ") {
			t.Errorf("%s: %q does not start with the package", c.name, c.err)
		}
	}
}

func second[T any](_ T, err error) error { return err }

func TestException(t *testing.T) {
	t.Parallel()
	must := checker(t)
	l := newList(t, 1)
	_, err := l.Invoke("get", 9)
	var e *polyglot.Error
	if !errors.As(err, &e) {
		t.Fatalf("get(9): %v (%T), want an *Error", err, err)
	}
	if e.Type != "java.lang.IndexOutOfBoundsException" || !strings.Contains(e.Message, "9") {
		t.Errorf("get(9): Type %q, Message %q", e.Type, e.Message)
	}
	if err.Error() != e.Type+": "+e.Message {
		t.Errorf("Error() = %q", err.Error())
	}
	if msg := as[string](t, must(e.Value.Invoke("getMessage"))); msg != e.Message {
		t.Errorf("the exception object's getMessage() = %q, Message %q", msg, e.Message)
	}
	located, caller := false, false
	for _, f := range e.Stack {
		located = located || (f.Language == "host" && f.Function != "" && strings.HasSuffix(f.File, ".java") && f.Line > 0)
		caller = caller || (f.Language == "go" && strings.HasSuffix(f.Function, ".TestException") && strings.HasSuffix(f.File, "_test.go"))
	}
	if !located || !caller {
		t.Errorf("no Java frame with a function, file and line, or no frame of the Go caller, in %+v", e.Stack)
	}
	if errors.Unwrap(err) != nil {
		t.Errorf("an exception without a cause unwraps to %v", errors.Unwrap(err))
	}
}

// TestErrorText: Error() is Type + ": " + Message, without repeating a type
// the message already starts with.
func TestErrorText(t *testing.T) {
	t.Parallel()
	for _, c := range []struct{ typ, msg, want string }{
		{"java.lang.IllegalStateException", "no", "java.lang.IllegalStateException: no"},
		{"TypeError", "TypeError: x is null", "TypeError: x is null"},
		{"TypeError", "TypeError:x", "TypeError: TypeError:x"},
		{"Error", "ErrorProne: y", "Error: ErrorProne: y"},
		{"", "42", "42"},
		{"E", "", "E: "},
	} {
		if got := (&polyglot.Error{Type: c.typ, Message: c.msg}).Error(); got != c.want {
			t.Errorf("Error{Type: %q, Message: %q}.Error() = %q, want %q", c.typ, c.msg, got, c.want)
		}
	}
}

func TestExceptionCause(t *testing.T) {
	t.Parallel()
	must := checker(t)
	future := must(class(t, "java.util.concurrent.CompletableFuture").New())
	inner := must(class(t, "java.lang.IllegalStateException").New("inner"))
	must(future.Invoke("completeExceptionally", inner))
	_, err := future.Invoke("join")
	var e *polyglot.Error
	if !errors.As(err, &e) || e.Type != "java.util.concurrent.CompletionException" {
		t.Fatalf("join(): %v, want a CompletionException", err)
	}
	var cause *polyglot.Error
	if !errors.As(errors.Unwrap(err), &cause) || cause.Type != "java.lang.IllegalStateException" ||
		cause.Message != "inner" || !cause.Value.Same(inner) {
		t.Errorf("its cause: %v, want the IllegalStateException passed in", errors.Unwrap(err))
	}
}

// TestRoundTrip is the conversion table's inverse property (ADR-0026, test
// strategy): a Go value passed to Java and back (Objects.requireNonNull
// returns its argument) converts to itself, for random values of every kind
// that crosses.
func TestRoundTrip(t *testing.T) {
	t.Parallel()
	must := checker(t)
	const seed = 0x5eed
	rnd := rand.New(rand.NewSource(seed))
	objects := class(t, "java.util.Objects")
	identity := func(x any) polyglot.Value {
		t.Helper()
		return must(objects.Invoke("requireNonNull", x))
	}
	type point struct {
		X, Y int
		Name string
	}
	str := func() string {
		r := make([]rune, rnd.Intn(8))
		for i := range r {
			r[i] = rune(rnd.Intn(0x2000))
		}
		return string(r)
	}
	for i := 0; i < 200; i++ {
		n := rnd.Int63() - rnd.Int63()
		f := rnd.NormFloat64() * 1e6
		s := str()
		xs := make([]int, rnd.Intn(5))
		for j := range xs {
			xs[j] = rnd.Int()
		}
		m := map[string]int{str(): rnd.Int(), str(): rnd.Int()}
		p := point{rnd.Int(), rnd.Int(), str()}
		check(t, seed, i, n, as[int64](t, identity(n)))
		check(t, seed, i, int8(n), as[int8](t, identity(int8(n))))
		check(t, seed, i, uint64(n), as[uint64](t, identity(uint64(n))))
		check(t, seed, i, f, as[float64](t, identity(f)))
		check(t, seed, i, float32(f), as[float32](t, identity(float32(f))))
		check(t, seed, i, s, as[string](t, identity(s)))
		check(t, seed, i, n > 0, as[bool](t, identity(n > 0)))
		check(t, seed, i, xs, as[[]int](t, identity(xs)))
		check(t, seed, i, m, as[map[string]int](t, identity(m)))
		check(t, seed, i, p, as[point](t, identity(p)))
		check(t, seed, i, []byte(s), as[[]byte](t, identity([]byte(s))))
	}
	// A Value crosses as its foreign object, and an `any` of a non-primitive
	// comes back as a Value.
	l := newList(t)
	if !as[polyglot.Value](t, identity(l)).Same(l) {
		t.Errorf("a Value did not cross as its own object")
	}
	if v, ok := as[any](t, identity(l)).(polyglot.Value); !ok || !v.Same(l) {
		t.Errorf("As[any] of a Java object is not its Value")
	}
}

func check[T any](t *testing.T, seed int64, i int, want, got T) {
	t.Helper()
	if !reflect.DeepEqual(want, got) {
		t.Fatalf("seed %#x case %d: %#v crossed back as %#v", seed, i, want, got)
	}
}

// TestSharedView: a slice crosses as a view (ADR-0025 S2), so Java writing
// through a java.util.List writes Go's slice; a []byte crosses as a copy.
// (A Java array parameter is always a copy: host interop converts.)
func TestSharedView(t *testing.T) {
	t.Parallel()
	collections := class(t, "java.util.Collections")
	xs := []int{3, 1, 2}
	if _, err := collections.Invoke("fill", xs, 7); err != nil {
		t.Fatal(err)
	}
	if !slices.Equal(xs, []int{7, 7, 7}) {
		t.Errorf("Collections.fill through a []int view: %v", xs)
	}
	bs := []byte{3, 1, 2}
	if _, err := collections.Invoke("fill", bs, 7); err != nil {
		t.Fatal(err)
	}
	if !slices.Equal(bs, []byte{3, 1, 2}) {
		t.Errorf("a []byte copy was written through: %v", bs)
	}
}

func TestBindings(t *testing.T) {
	t.Parallel()
	must := checker(t)
	if err := polyglot.Export("polyglot_test.answer", 42); err != nil {
		t.Fatal(err)
	}
	if x := as[int](t, must(polyglot.Import("polyglot_test.answer"))); x != 42 {
		t.Errorf("Import after Export(42) = %d", x)
	}
	l := newList(t)
	if err := polyglot.Export("polyglot_test.list", l); err != nil {
		t.Fatal(err)
	}
	if v := must(polyglot.Import("polyglot_test.list")); !v.Same(l) {
		t.Errorf("an exported Value imports as another object")
	}
}

// TestNewGuestRefusals: what NewGuest refuses before it builds anything (the
// guests themselves run in PolyglotProbe, test-m1r, over the test-only
// scenario language: a standalone launch installs no guest language here).
func TestNewGuestRefusals(t *testing.T) {
	for _, c := range []struct {
		cfg  polyglot.Config
		want error
	}{
		{polyglot.Config{}, polyglot.ErrAccess},
		{polyglot.Config{Languages: []string{"no-such-language"}}, polyglot.ErrNotInstalled},
		{polyglot.Config{Languages: []string{"go"}}, polyglot.ErrAccess},
	} {
		g, err := polyglot.NewGuest(c.cfg)
		if !errors.Is(err, c.want) || g != nil {
			t.Errorf("NewGuest(%+v) = %v, %v; want %v", c.cfg, g, err, c.want)
		}
		if err != nil && !strings.HasPrefix(err.Error(), "polyglot: NewGuest: ") {
			t.Errorf("NewGuest(%+v): error %q does not name the operation", c.cfg, err)
		}
	}
}

// TestZeroGuest: a Guest NewGuest did not make has no context, as a closed one.
func TestZeroGuest(t *testing.T) {
	var g polyglot.Guest
	if _, err := g.Eval("js", "1"); !errors.Is(err, polyglot.ErrClosed) || !strings.HasPrefix(err.Error(), "polyglot: Eval: ") {
		t.Errorf("Eval of a zero Guest: %v", err)
	}
	if err := g.Close(); !errors.Is(err, polyglot.ErrClosed) || !strings.HasPrefix(err.Error(), "polyglot: Close: ") {
		t.Errorf("Close of a zero Guest: %v", err)
	}
}

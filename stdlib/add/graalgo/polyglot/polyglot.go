// Package polyglot calls out of a Go program run by graalgo: to Java
// objects and to the values of the other languages of its polyglot context
// (ADR-0026).
//
// A Value is a handle to a value of another language. Operations on it are
// Truffle interop messages, each a foreign call on the calling goroutine, as
// a cgo call is: the goroutine keeps its P, and the scheduler hands the P to
// other goroutines only if the call lasts. Arguments convert by their dynamic
// type through the runtime's one conversion table (ADR-0025 S2): booleans,
// numbers and strings as values, []byte, strings, arrays and structs as
// copies, other slices, maps and struct pointers as shared views, funcs as
// executables, and a Value as its foreign object. Results are always Values;
// As converts one to a Go type.
//
// A Go func passed out may be called back. From the thread of the call that
// passed it, it runs on the calling goroutine, nested in the call, as a cgo
// callback does; from any other thread, on a goroutine of its own. A panic or
// runtime.Goexit in a callback crosses the foreign frames as an exception
// (their handlers run) and resumes in the caller's Go frames unless the
// foreign code handled it; a Goexit cannot be stopped. A callback's non-nil
// trailing error comes back as an *Error that unwraps to it.
//
// Failures are errors, never panics: an exception of the other language is
// an *Error; a refused message is one of the sentinel errors, wrapped with
// the operation (errors.Is). An exception that ends the Go program's run (an
// exit, a cancellation) ends the calling goroutine with the run.
//
// The package exists only in graalgo's GOROOT: under gc, a program importing
// it fails to build. Put the files that use it under //go:build graalgo (the
// tag graalgo's launcher sets) and a !graalgo fallback beside them.
package polyglot

import (
	"strconv"
	"unsafe"
)

// Value is a handle to a value of another language: a host (Java) object or
// a guest value. The zero Value is null. Values are not comparable; Same is
// the identity test. A Value keeps its foreign object alive while it is
// reachable.
type Value struct {
	_ [0]func()
	h unsafe.Pointer
}

func init() {
	// The runtime recognizes Value by this registration (ADR-0026 §1):
	// conversions into a Value or an `any` give a handle, and a Value passed
	// as an argument passes its foreign object. A func that As made reports
	// its call's failure through the function.
	register(Value{}, func(f unsafe.Pointer) error { return failed("call", f) })
}

// IsNull reports whether v is null: the zero Value, or a null of its
// language (Java's null, JavaScript's null and undefined).
func (v Value) IsNull() bool {
	if v.h == nil {
		return true
	}
	null, f := isNull(v.h)
	return f == nil && null
}

// Execute calls v with args.
func (v Value) Execute(args ...any) (Value, error) {
	r, f := execute(v.h, args)
	return result("Execute", r, f)
}

// Invoke calls v's member with args: a method call.
func (v Value) Invoke(member string, args ...any) (Value, error) {
	r, f := invoke(v.h, member, args)
	return result("Invoke "+strconv.Quote(member), r, f)
}

// New instantiates v (a class, a constructor) with args.
func (v Value) New(args ...any) (Value, error) {
	r, f := instantiate(v.h, args)
	return result("New", r, f)
}

// Get reads v's member.
func (v Value) Get(member string) (Value, error) {
	r, f := get(v.h, member)
	return result("Get "+strconv.Quote(member), r, f)
}

// Set writes v's member.
func (v Value) Set(member string, x any) error {
	return failed("Set "+strconv.Quote(member), set(v.h, member, x))
}

// Members returns the names of v's members.
func (v Value) Members() ([]string, error) {
	names, f := members(v.h)
	if f != nil {
		return nil, failed("Members", f)
	}
	return names, nil
}

// Len returns the number of v's array elements.
func (v Value) Len() (int, error) {
	n, f := size(v.h)
	if f != nil {
		return 0, failed("Len", f)
	}
	return n, nil
}

// Index reads v's array element i.
func (v Value) Index(i int) (Value, error) {
	r, f := index(v.h, i)
	return result("Index "+strconv.Itoa(i), r, f)
}

// SetIndex writes v's array element i.
func (v Value) SetIndex(i int, x any) error {
	return failed("SetIndex "+strconv.Itoa(i), setIndex(v.h, i, x))
}

// Same reports whether v and w are the same foreign object (interop
// identity). Two zero Values are the same.
func (v Value) Same(w Value) bool {
	if v.h == nil || w.h == nil {
		return v.h == w.h
	}
	same, f := same(v.h, w.h)
	return f == nil && same
}

// String returns v's text: the string itself when v is a string, else the
// language's display string. A failure is shown in angle brackets: "<closed>"
// for a value of a closed guest.
func (v Value) String() string {
	s, f := str(v.h)
	if f != nil {
		err := failed("String", f)
		if e, ok := err.(*opError); ok && error(e.err) == ErrClosed {
			return "<closed>"
		}
		return "<" + err.Error() + ">"
	}
	return s
}

// As converts v to a value of type T by the runtime's conversion table
// (ADR-0025 S2): a boolean, number or string to a Go type of its kind, range
// checked; a null to a nilable type's nil; a foreign array to a slice or
// array and a hash to a map, element by element; a Go value that crossed
// out to its own type. To a Value it is v itself; to an `any` it is the
// natural Go value of a boolean, number or string and a Value otherwise.
// To a func type it is an adapter that executes v: its arguments convert as
// Execute's do (a variadic tail element by element), and its result converts
// to the func's results — the whole result for one, an array's elements for
// several. A failure of the call is the func's trailing error if it has one,
// else a panic with that error. What does not convert is ErrType.
func As[T any](v Value) (T, error) {
	var t T
	err := failed("As", convert(v.h, &t))
	return t, err
}

// Import returns the value the embedder or another language exported to the
// polyglot bindings under name. It needs polyglot bindings access (ErrAccess);
// an unbound name is ErrUnknownMember.
func Import(name string) (Value, error) {
	r, f := importSymbol(name)
	return result("Import "+strconv.Quote(name), r, f)
}

// Export binds x to name in the polyglot bindings, converted as an argument
// is. It needs polyglot bindings access (ErrAccess).
func Export(name string, x any) error {
	return failed("Export "+strconv.Quote(name), exportSymbol(name, x))
}

// result is an operation's outcome as the API returns it.
func result(op string, r, f unsafe.Pointer) (Value, error) {
	if f != nil {
		return Value{}, failed(op, f)
	}
	return Value{h: r}, nil
}

// handleResult gives graalgo/java an operation's outcome (//go:linkname: the
// one way into this package's representation, so the error mapping stays
// here).
//
//go:linkname handleResult
func handleResult(op string, r, f unsafe.Pointer) (Value, error) {
	return result(op, r, f)
}

// The runtime side (graalgo.go.intrinsics.PolyglotIntrinsics over
// graalgo.interop.Foreign). A handle is an unsafe.Pointer holding the
// runtime's object, never Go memory: dereferencing it is a fatal error. Every
// operation returns its failure, nil on success, for failed to describe.

//go:linkname register graalgo/polyglot.register
func register(v any, fail func(f unsafe.Pointer) error)

//go:linkname isNull graalgo/polyglot.isNull
func isNull(h unsafe.Pointer) (bool, unsafe.Pointer)

//go:linkname same graalgo/polyglot.same
func same(h, w unsafe.Pointer) (bool, unsafe.Pointer)

//go:linkname str graalgo/polyglot.str
func str(h unsafe.Pointer) (string, unsafe.Pointer)

//go:linkname execute graalgo/polyglot.execute
func execute(h unsafe.Pointer, args []any) (unsafe.Pointer, unsafe.Pointer)

//go:linkname invoke graalgo/polyglot.invoke
func invoke(h unsafe.Pointer, member string, args []any) (unsafe.Pointer, unsafe.Pointer)

//go:linkname instantiate graalgo/polyglot.instantiate
func instantiate(h unsafe.Pointer, args []any) (unsafe.Pointer, unsafe.Pointer)

//go:linkname get graalgo/polyglot.get
func get(h unsafe.Pointer, member string) (unsafe.Pointer, unsafe.Pointer)

//go:linkname set graalgo/polyglot.set
func set(h unsafe.Pointer, member string, x any) unsafe.Pointer

//go:linkname members graalgo/polyglot.members
func members(h unsafe.Pointer) ([]string, unsafe.Pointer)

//go:linkname size graalgo/polyglot.size
func size(h unsafe.Pointer) (int, unsafe.Pointer)

//go:linkname index graalgo/polyglot.index
func index(h unsafe.Pointer, i int) (unsafe.Pointer, unsafe.Pointer)

//go:linkname setIndex graalgo/polyglot.setIndex
func setIndex(h unsafe.Pointer, i int, x any) unsafe.Pointer

// convert stores v's conversion through dst, a non-nil pointer to the
// target: the target type is dst's dynamic type's element, so no intrinsic
// is generic.
//
//go:linkname convert graalgo/polyglot.convert
func convert(h unsafe.Pointer, dst any) unsafe.Pointer

//go:linkname importSymbol graalgo/polyglot.importSymbol
func importSymbol(name string) (unsafe.Pointer, unsafe.Pointer)

//go:linkname exportSymbol graalgo/polyglot.exportSymbol
func exportSymbol(name string, x any) unsafe.Pointer

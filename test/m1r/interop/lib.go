// The library of test/m1r/interop.sh (graalgo.launcher.InteropProbe): a Go
// program a Java host loads under go.RunMain=false and calls into (ADR-0025
// S2), and that calls out (ADR-0026: graalgo.launcher.PolyglotProbe). main
// never runs there: it says so if it does. Each exported function
// is one row of the probe's checks; the Echo* functions are the identity per
// kind of the round-trip properties. graalgo.launcher.LifecycleProbe runs the
// file as a program too (main with arguments) and as a library (Hold,
// Background).
package main

import (
	"errors"
	"graalgo/java"
	"graalgo/polyglot"
	"os"
	"runtime"
	"syscall"
	"time"
)

type Point struct {
	X, Y   int
	hidden string
	Tags   []string
}

type Celsius float64

// Level is a named integer type: a range error names it.
type Level int8

type MyErr struct{ Code int }

type Inner struct{ A int }

// BadErr's and QuitErr's Error fail the report that would print them.
type BadErr struct{}

func (BadErr) Error() string { panic("inside Error") }

type QuitErr struct{}

func (QuitErr) Error() string { runtime.Goexit(); return "" }

type Outer struct {
	Inner Inner
	_     int
}

func (e *MyErr) Error() string { return "my error " + itoa(e.Code) }

var (
	Counter   int64 = 41
	Names           = []string{"a", "b"}
	Table           = map[string]int{"one": 1}
	Origin          = &Point{X: 1, Y: 2, hidden: "h"}
	NilSlice  []int
	InitState = "not initialized"
	Flags     = map[bool]string{true: "yes"}
	Squares   = map[int]string{4: "two"}
	ByAny     = map[any]int{}
	Nest      = &Outer{}
	Row       [2]Point
	NilMap    map[int]int
	NilFunc   func()
	NilChan   chan int
	NilAny    any
)

const (
	Greeting            = "hello"
	Big                 = 1 << 62
	Huge                = 1 << 100 // an untyped constant int cannot hold: not a member
	MaxU        uint64  = 1<<64 - 1
	Ratio               = 3.25
	Flag                = true
	Letter              = 'a'
	Small       float32 = 0.1
	HugeFloat           = 1e400 // beyond float64: not a member
	Cplx                = 1 + 2i
	notExported         = 1
)

func init() {
	switch os.Getenv("INTEROP_INIT") {
	case "panic":
		panic("init boom")
	case "goexit":
		runtime.Goexit()
	}
	InitState = "initialized"
}

// main says so, or with arguments STATE EVENT [TRIGGER] runs a row of the
// lifecycle matrix (graalgo.launcher.LifecycleProbe): a goroutine holds STATE;
// then the program exits or panics (EVENT exit, panic) once the host, having
// seen the state held, writes a byte to the FIFO TRIGGER, or sleeps for the
// host's event.
func main() {
	if len(os.Args) < 3 {
		println("main ran")
		return
	}
	state, event := os.Args[1], os.Args[2]
	var trigger *os.File
	if len(os.Args) > 3 {
		// Read and write: the open does not wait for a writer, and the host's
		// byte stays in the FIFO whenever it comes.
		var err error
		if trigger, err = os.OpenFile(os.Args[3], os.O_RDWR, 0); err != nil {
			panic(err)
		}
	}
	if state == "idle" {
		ready(state)
	} else {
		go Hold(state)
		<-readied
	}
	if trigger != nil {
		if _, err := trigger.Read(make([]byte, 1)); err != nil {
			panic(err)
		}
	}
	switch event {
	case "exit":
		os.Exit(3)
	case "panic":
		panic("lifecycle boom")
	}
	time.Sleep(time.Hour)
}

// readied is told of each state Hold reached.
var readied = make(chan struct{}, 1)

func ready(state string) {
	os.Stderr.WriteString("ready " + state + "\n")
	select {
	case readied <- struct{}{}:
	default:
	}
}

// Spins counts the loop of the "run" state.
var Spins int

// Hold puts its goroutine in a lifecycle state, says "ready STATE" on stderr
// and never returns: run (spinning), park (parked), read (in a read of the
// standard input), child (waiting for a cat on the standard descriptors),
// host (parked after a child wrote more than a pipe holds to stdout).
func Hold(state string) {
	switch state {
	case "run":
		ready(state)
		for {
			Spins++
		}
	case "read":
		ready(state)
		ReadInput()
	case "child":
		p, err := os.StartProcess("/bin/cat", []string{"cat"},
			&os.ProcAttr{Files: []*os.File{os.Stdin, os.Stdout, os.Stderr}})
		if err != nil {
			panic(err)
		}
		ready(state)
		p.Wait()
	case "host":
		p, err := os.StartProcess("/bin/head", []string{"head", "-c", "300000", "/dev/zero"},
			&os.ProcAttr{Files: []*os.File{nil, os.Stdout, os.Stderr}})
		if err != nil {
			panic(err)
		}
		p.Wait()
		_, err = os.Stdout.WriteString("to a failing stream\n")
		ready(state + " " + errText(err))
	default:
		ready(state)
	}
	select {}
}

// Background starts Hold(state) on a goroutine of its own and returns once
// the state is reached: no call is under way while it holds.
func Background(state string) {
	go Hold(state)
	<-readied
}

func errText(err error) string {
	if err == nil {
		return "<nil>"
	}
	return err.Error()
}

func EchoBool(x bool) bool                      { return x }
func EchoInt(x int) int                         { return x }
func EchoInt8(x int8) int8                      { return x }
func EchoInt16(x int16) int16                   { return x }
func EchoInt32(x int32) int32                   { return x }
func EchoInt64(x int64) int64                   { return x }
func EchoUint(x uint) uint                      { return x }
func EchoUint8(x uint8) uint8                   { return x }
func EchoUint16(x uint16) uint16                { return x }
func EchoUint32(x uint32) uint32                { return x }
func EchoUint64(x uint64) uint64                { return x }
func EchoUintptr(x uintptr) uintptr             { return x }
func EchoFloat32(x float32) float32             { return x }
func EchoFloat64(x float64) float64             { return x }
func EchoCelsius(x Celsius) Celsius             { return x }
func EchoLevel(x Level) Level                   { return x }
func EchoString(x string) string                { return x }
func EchoBytes(x []byte) []byte                 { return x }
func EchoInts(x []int) []int                    { return x }
func EchoArray(x [3]int16) [3]int16             { return x }
func EchoPoint(x Point) Point                   { return x }
func EchoPtr(x *Point) *Point                   { return x }
func EchoMap(x map[string]int) map[string]int   { return x }
func EchoAny(x any) any                         { return x }
func EchoFunc(f func(int) int) func(int) int    { return f }
func EchoChan(c chan int) chan int              { return c }
func Generic[T any](x T) T                      { return x }
func hidden() int                               { return 0 }
func Add(a, b int) int                          { return a + b }
func Nothing()                                  {}
func Pair() (string, int)                       { return "two", 2 }
func NamesAt(i int) string                      { return Names[i] }
func TableGet(k string) int                     { return Table[k] }
func CounterValue() int64                       { return Counter }
func OriginX() int                              { return Origin.X }
func NewPoint(x, y int) *Point                  { return &Point{X: x, Y: y} }
func Same(a, b *Point) bool                     { return a == b }
func Invalid() string                           { return "a\xffb\xe2\x82" }
func Adder(n int) func(int) int                 { return func(x int) int { return x + n } }
func Apply(f func(int) int, x int) int          { return f(x) }
func Boom(msg string)                           { panic(msg) }
func BoomError()                                { panic(errors.New("bad thing")) }
func Goexit()                                   { runtime.Goexit() }
func Exit(code int)                             { os.Exit(code) }
func Fail() error                               { return &MyErr{Code: 7} }
func NilError() error                           { return nil }
func Len(xs []int) int                          { return len(xs) }
func Kind(x any) string                         { return kind(x) }
func Shout(s string, err error) (string, error) { return s + "!", err }
func Mutate()                                   { Names[0] = "z"; Table["two"] = 2; Counter++ }
func MakeChan() chan int                        { return make(chan int, 1) }
func IsNil(xs []int) bool                       { return xs == nil }
func Empty() []int                              { return []int{} }
func EchoGrid(x [][]string) [][]string          { return x }
func EchoFlags(x map[int][]bool) map[int][]bool { return x }
func SameBacking(a, b []int) bool               { return len(a) == len(b) && &a[0] == &b[0] }
func SameChan(a, b chan int) bool               { return a == b }
func Say(s string)                              { os.Stdout.WriteString(s) }

// Deep is a type a host value can nest without end.
type Deep []Deep

func DeepLen(d Deep) int                    { return len(d) }
func InnerOf(o *Outer) *Inner               { return &o.Inner }
func Unit() *struct{}                       { return &struct{}{} }
func IntPtr(v int) *int                     { return &v }
func Deref(p *int) int                      { return *p }
func Rect(re, im float64) complex128        { return complex(re, im) }
func Parts(c complex128) (float64, float64) { return real(c), imag(c) }
func EchoError(e error) error               { return e }
func NilDeref() int                         { var p *Point; return p.X }
func Quotient(b int) int                    { return 1 / b }
func NilMapWrite()                          { var m map[string]int; m["x"] = 1 }
func CloseTwice()                           { c := make(chan int); close(c); close(c) }
func Assert(x any) string                   { return x.(string) }
func PanicNil()                             { panic(nil) }
func PanicPoint()                           { panic(Point{X: 3}) }

func PanicBad()        { panic(BadErr{}) }
func PanicQuit()       { panic(QuitErr{}) }
func ReturnBad() error { return BadErr{} }

// Recovered returns the runtime error it recovered from.
func Recovered() (err error) {
	defer func() { err = recover().(error) }()
	var p *Point
	p.X++
	return nil
}

// RowAt points into the middle of an array: an interior pointer.
func RowAt(i int) *Point { return &Row[i] }

func Join(sep string, xs ...string) string {
	s := ""
	for i, x := range xs {
		if i > 0 {
			s += sep
		}
		s += x
	}
	return s
}

// Block says so on stderr and never returns.
func Block() {
	println("blocked")
	select {}
}

// Crash panics on a goroutine of its own: fatal to the program.
func Crash() {
	go func() { panic("in a goroutine") }()
	select {}
}

// Child runs a program on the library's standard descriptors.
func Child() error {
	p, err := os.StartProcess("/bin/echo", []string{"echo", "from a child"},
		&os.ProcAttr{Files: []*os.File{os.Stdin, os.Stdout, os.Stderr}})
	if err != nil {
		return err
	}
	_, err = p.Wait()
	return err
}

// Later starts a child that writes to the library's standard output once the
// file gate exists (or after a minute), and does not wait for it.
func Later(gate string) error {
	const script = `i=0; while [ ! -e "$0" ] && [ $i -lt 6000 ]; do sleep 0.01; i=$((i+1)); done; echo late`
	_, err := os.StartProcess("/bin/sh", []string{"sh", "-c", script, gate},
		&os.ProcAttr{Files: []*os.File{nil, os.Stdout, os.Stderr}})
	return err
}

// ReadInput reads one byte of the standard input.
func ReadInput() int {
	var b [1]byte
	n, _ := syscall.Read(0, b[:])
	return n
}

// Sum of no argument is -1: Go passes a variadic parameter nil then.
func Sum(xs ...int) int {
	if xs == nil {
		return -1
	}
	s := 0
	for _, x := range xs {
		s += x
	}
	return s
}

func Div(a, b int) (int, error) {
	if b == 0 {
		return 0, errors.New("division by zero")
	}
	return a / b, nil
}

// Parks: the call's goroutine blocks on a channel and a timer.
func Parks() int {
	ch := make(chan int)
	go func() {
		time.Sleep(time.Millisecond)
		ch <- 7
	}()
	return <-ch
}

func kind(x any) string {
	switch x.(type) {
	case nil:
		return "nil"
	case bool:
		return "bool"
	case int:
		return "int"
	case float64:
		return "float64"
	case string:
		return "string"
	case *Point:
		return "*Point"
	case Point:
		return "Point"
	case polyglot.Value:
		return "polyglot.Value"
	}
	return "other"
}

func itoa(n int) string {
	if n == 0 {
		return "0"
	}
	s := ""
	for ; n > 0; n /= 10 {
		s = string(rune('0'+n%10)) + s
	}
	return s
}

// Calling out (ADR-0026 S3.1a; PolyglotProbe): each reports how a foreign
// call of the library's own went, so the probe sees what the embedder's
// policy grants.

func PolyglotImport(name string) string {
	v, err := polyglot.Import(name)
	if err != nil {
		return outcome(err)
	}
	return "ok " + v.String()
}

func PolyglotExport(name string, x any) string { return outcome(polyglot.Export(name, x)) }

func JavaClass(name string) string {
	_, err := java.Class(name)
	return outcome(err)
}

// CallOut invokes v's method: a host object the probe passed in.
func CallOut(v polyglot.Value, method string) string {
	r, err := v.Invoke(method)
	if err != nil {
		return outcome(err)
	}
	return "ok " + r.String()
}

// HostTour runs every Value operation on what the probe passes in, l a
// java.util.ArrayList of 1, 2, 3 and g an object with a public int field
// count, and reports each result.
func HostTour(l, g polyglot.Value) string {
	var out []string
	add := func(s string, err error) { out = append(out, s+"="+outcome(err)) }
	n, err := l.Len()
	add(itoa(n), err)
	x, err := l.Index(1)
	add(x.String(), err)
	add("set", l.SetIndex(0, 9))
	xs, err := polyglot.As[[]int](l)
	add(itoa(len(xs))+":"+itoa(append(xs, -1)[0]), err)
	names, err := l.Members()
	has := "no add"
	for _, n := range names {
		if n == "add" {
			has = "add"
		}
	}
	add(has, err)
	add(l.String(), nil)
	same := l.Same(l) && !l.Same(g) && !l.IsNull()
	add(map[bool]string{true: "same", false: "not same"}[same], nil)
	_, err = l.Execute()
	add("execute", err)
	_, err = l.New()
	add("new", err)
	add("count", g.Set("count", 5))
	c, err := g.Get("count")
	add(c.String(), err)
	_, err = l.Index(7)
	add("index", err)
	_, err = polyglot.As[int](l)
	add("as", err)
	_, err = l.Invoke("get", 7)
	var e *polyglot.Error
	add(map[bool]string{true: "stack", false: "no stack"}[errors.As(err, &e) && len(e.Stack) > 0], err)
	r := ""
	for i, s := range out {
		if i > 0 {
			r += " "
		}
		r += s
	}
	return r
}

func outcome(err error) string {
	var e *polyglot.Error
	switch {
	case err == nil:
		return "ok"
	case errors.Is(err, polyglot.ErrAccess):
		return "access"
	case errors.Is(err, polyglot.ErrUnknownMember):
		return "unknown member"
	case errors.As(err, &e):
		return "error " + e.Error()
	}
	return "other " + err.Error()
}

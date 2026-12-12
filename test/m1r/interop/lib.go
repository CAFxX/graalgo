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
	"fmt"
	"graalgo/java"
	"graalgo/polyglot"
	"math/rand/v2"
	"os"
	"runtime"
	"strconv"
	"strings"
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
// host (parked after a child wrote more than a pipe holds to stdout), guest
// (in a guest's loop, called from a Go callback of a call of that guest), js
// (guest's, with JavaScript).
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
	case "guest":
		g, err := polyglot.NewGuest(polyglot.Config{Languages: []string{"scenario"}})
		if err != nil {
			panic(err)
		}
		call, loop := scenario(g, "call"), scenario(g, "loop")
		_, err = call.Execute(func() {
			ready(state)
			loop.Execute()
		})
		panic("the guest's loop ended: " + errText(err))
	case "js":
		// The loop writes the ready line itself, after main heard of it: from the line on the
		// goroutine is in JavaScript's frames.
		g, err := polyglot.NewGuest(polyglot.Config{Languages: []string{"js"}})
		if err != nil {
			panic(err)
		}
		call, loop := (&guestT{lang: "js", src: behaviours["js"]}).fn(g, "call"), polyglot.Value{}
		if loop, err = g.Eval("js", "(heard) => { heard(); console.error('ready js'); for (;;) {} }"); err != nil {
			panic(err)
		}
		_, err = call.Execute(func() {
			loop.Execute(func() {
				select {
				case readied <- struct{}{}:
				default:
				}
			})
		})
		panic("the guest's loop ended: " + errText(err))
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

// NewGuest builds a guest of the scenario language, with an inner-context
// option when options, and closes it: its outcome.
func NewGuest(options bool) string {
	cfg := polyglot.Config{Languages: []string{"scenario"}}
	if options {
		cfg.Options = map[string]string{"scenario.Threads": "multi"}
	}
	g, err := polyglot.NewGuest(cfg)
	if err != nil {
		return outcome(err)
	}
	return outcome(g.Close())
}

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

// Guests (ADR-0026 S3.2; PolyglotProbe), in a context that permits the
// test-only scenario language (graalgo.scenario.ScenarioLanguage) and sets
// go.MaxGuestContexts to probeGuestLimit. GuestSuite runs every check and returns "ok" or
// the failures, one per line; sync is the probe's host object whose await
// returns once a guest's "blocked" hook is in the guest's frames.
func GuestSuite(sync polyglot.Value, seed int) string {
	t := &guestT{lang: "scenario", errType: "scenario.Error", errText: "%s"}
	t.config()
	t.common(uint64(seed))
	t.closeInFrames(sync)
	t.closeRefusesCallbacks(sync)
	t.exitThreads()
	t.guestThreads()
	return t.result()
}

// JSSuite is GuestSuite's real-language leg (PolyglotProbe, when the GraalJS
// jars are installed): the checks that need no scenario hook, run against
// JavaScript (jsBehaviours), plus what only a real language shows.
func JSSuite(seed int) string {
	t := &guestT{lang: "js", src: behaviours["js"], errType: "Error", errText: "Error: %s",
		options: map[string]string{"js.shell": "true"}} // quit(n): a guest's own exit
	t.common(uint64(seed))
	t.closeInLoop()
	t.jsValues()
	t.jsErrors()
	t.noneOpen()
	return t.result()
}

// closeInLoop: Close from another goroutine while the owner runs the guest's
// endless loop, entered right after a Go callback said so. Whether the Close
// finds the owner still in that callback (it waits, then cancels) or in the
// loop (it cancels at once), the call ends with ErrClosed and Close with nil.
func (t *guestT) closeInLoop() {
	g := t.guest(polyglot.Config{})
	loop, err := g.Eval(t.lang, "(f) => { f(); for (;;) {} }")
	if err != nil {
		panic(err)
	}
	in, res := make(chan bool), make(chan error)
	go func() {
		_, err := loop.Execute(func() { in <- true })
		res <- err
	}()
	<-in
	t.check("Close of a guest in its endless loop", g.Close() == nil, "error")
	err = <-res
	t.check("the loop's call", errors.Is(err, polyglot.ErrClosed), err)
}

// jsValues: D10's views and copies seen from JavaScript: it writes a slice's
// element and a struct's field through Go's views, a string's copy is its own.
func (t *guestT) jsValues() {
	g := t.guest(polyglot.Config{})
	defer g.Close()
	xs, p := []int{1, 2, 3}, &Point{X: 1, Y: 2}
	write, err := g.Eval(t.lang, "(xs, p) => { xs[1] = 20; p.X = 10; return xs.length + p.Y }")
	if err != nil {
		panic(err)
	}
	v, err := write.Execute(xs, p)
	n, err2 := polyglot.As[int](v)
	t.check("JavaScript writing Go's slice and struct views", err == nil && err2 == nil && n == 5 && xs[1] == 20 && p.X == 10,
		fmt.Sprint(err, err2, n, xs, *p))
	upper, err := g.Eval(t.lang, "(s) => s.toUpperCase()")
	if err != nil {
		panic(err)
	}
	s := "gö"
	got := asString(upper.Execute(s))
	t.check("a string through JavaScript", got == "GÖ" && s == "gö", got)
	sum, err := g.Eval(t.lang, "(f) => f(1, 2) + f(3, 4)")
	if err != nil {
		panic(err)
	}
	v, err = sum.Execute(func(a, b int) int { return a * b })
	n, err2 = polyglot.As[int](v)
	t.check("a Go func with typed parameters called by JavaScript", err == nil && err2 == nil && n == 14, fmt.Sprint(err, err2, n))
}

// jsErrors: a JavaScript error as a *polyglot.Error: its type and message
// (said once in Error()), and its stack, with JavaScript's frames and its Go
// caller's.
func (t *guestT) jsErrors() {
	g := t.guest(polyglot.Config{})
	defer g.Close()
	_, err := g.Eval(t.lang, "function f() { return null.x }\nf()")
	var e *polyglot.Error
	if !errors.As(err, &e) {
		t.check("a TypeError", false, err)
		return
	}
	t.check("a TypeError's type and message", e.Type == "TypeError" && strings.Contains(e.Message, "null") &&
		e.Error() == e.Message && strings.Count(e.Error(), "TypeError") == 1, err)
	jsFrame, goFrame := false, false
	for _, f := range e.Stack {
		jsFrame = jsFrame || (f.Language == t.lang && f.Function == "f" && f.Line == 1)
		goFrame = goFrame || (f.Language == "go" && strings.HasSuffix(f.Function, ".jsErrors"))
	}
	t.check("a JavaScript error's stack: its frames and its Go caller's", jsFrame && goFrame, fmt.Sprintf("%+v", e.Stack))
}

// probeGuestLimit is go.MaxGuestContexts in the probe's contexts
// (PolyglotProbe.GUEST_LIMIT).
const probeGuestLimit = 6

// noneOpen: every guest the suite made is closed (each check closes its
// guests, by Close, an exit or a cancellation): as many as the limit open
// again.
func (t *guestT) noneOpen() {
	var open []*polyglot.Guest
	for range probeGuestLimit {
		g, err := polyglot.NewGuest(polyglot.Config{Languages: []string{t.lang}})
		if err != nil {
			t.check(fmt.Sprintf("a guest left open by the suite: guest %d of the limit", len(open)+1), false, err)
			break
		}
		open = append(open, g)
	}
	for _, g := range open {
		g.Close()
	}
}

// common is the suite of every guest language.
func (t *guestT) common(seed uint64) {
	t.roundTrip(seed)
	t.crossings()
	t.wrongGuest()
	t.limit()
	t.closeIdle()
	t.closeInCallback()
	t.closeDeep()
	t.contention(seed)
	t.exits()
}

// behaviours are the scenario language's behaviours (ScenarioLanguage's
// Javadoc) in each real language: the source of each by its name. The
// scenario language's own are their names.
var behaviours = map[string]map[string]string{"js": {
	"identity":      "(x) => x",
	"call":          "(f, ...a) => f(...a)",
	"throw":         "(m) => { throw new Error(m) }",
	"catch-report":  "(f, ...a) => { try { return f(...a) } catch (e) { return String(e) } }",
	"catch-rethrow": "(f, ...a) => { try { return f(...a) } catch (e) { throw e } }",
	"catch-swallow": "(f, ...a) => { try { f(...a) } catch (e) {} return 'swallowed' }",
	"catch-other":   "(f, ...a) => { try { return f(...a) } catch (e) { throw new Error('other') } }",
	"loop":          "() => { for (;;) {} }",
	"exit":          "(n) => quit(n)",
	"object":        "({ m() { return 1 } })",
	"print":         "(s) => console.log(s.replace(/\\n$/, ''))", // console.log ends the line itself
}}

type guestT struct {
	lang    string            // the guest language
	src     map[string]string // its source of each behaviour; nil: the name (the scenario language)
	errType string            // the type of its "throw" behaviour's exception
	errText string            // the message of an exception it throws with text %s
	options map[string]string // every guest's options
	fails   []string
}

func (t *guestT) result() string {
	if len(t.fails) == 0 {
		return "ok"
	}
	return strings.Join(t.fails, "\n")
}

func (t *guestT) check(what string, ok bool, got any) {
	if !ok {
		t.fails = append(t.fails, fmt.Sprintf("%s: got %v", what, got))
	}
}

func (t *guestT) guest(cfg polyglot.Config) *polyglot.Guest {
	if cfg.Languages == nil {
		cfg.Languages = []string{t.lang}
	}
	if cfg.Options == nil {
		cfg.Options = t.options
	}
	g, err := polyglot.NewGuest(cfg)
	if err != nil {
		panic("NewGuest: " + err.Error())
	}
	return g
}

// through calls f with x and converts its result to T.
func through[T any](f polyglot.Value, x any) (any, error) {
	v, err := f.Execute(x)
	if err != nil {
		return nil, err
	}
	return polyglot.As[T](v)
}

func scenario(g *polyglot.Guest, name string) polyglot.Value {
	v, err := g.Eval("scenario", name)
	if err != nil {
		panic("Eval " + name + ": " + err.Error())
	}
	return v
}

// fn is the behaviour name of the scenario language (its Javadoc) in the
// suite's language.
func (t *guestT) fn(g *polyglot.Guest, name string) polyglot.Value {
	src, ok := name, true
	if t.src != nil {
		src, ok = t.src[name]
	}
	if !ok {
		panic("no " + t.lang + " behaviour " + name)
	}
	v, err := g.Eval(t.lang, src)
	if err != nil {
		panic("Eval " + name + ": " + err.Error())
	}
	return v
}

func asString(v polyglot.Value, err error) string {
	if err != nil {
		return "error " + err.Error()
	}
	s, err := polyglot.As[string](v)
	if err != nil {
		return "error " + err.Error()
	}
	return s
}

// config: what NewGuest refuses, and the grants a guest gets.
func (t *guestT) config() {
	for _, c := range []struct {
		cfg  polyglot.Config
		want error
	}{
		{polyglot.Config{}, polyglot.ErrAccess},
		{polyglot.Config{Languages: []string{"nosuch"}}, polyglot.ErrNotInstalled},
		{polyglot.Config{Languages: []string{"go"}}, polyglot.ErrAccess},
		{polyglot.Config{Languages: []string{"scenario"}, Allow: polyglot.AllowIO}, polyglot.ErrAccess},
		{polyglot.Config{Languages: []string{"scenario"}, Allow: polyglot.AllowProcess}, polyglot.ErrAccess},
		{polyglot.Config{Languages: []string{"scenario"}, Allow: polyglot.AllowHost}, polyglot.ErrAccess},
		{polyglot.Config{Languages: []string{"scenario"}, Allow: 1 << 10}, polyglot.ErrAccess},
		{polyglot.Config{Languages: []string{"scenario"}, Options: map[string]string{"scenario.Nope": "x"}}, polyglot.ErrUnsupported},
	} {
		g, err := polyglot.NewGuest(c.cfg)
		t.check(fmt.Sprintf("NewGuest(%+v)", c.cfg), errors.Is(err, c.want) && g == nil, err)
	}
	g := t.guest(polyglot.Config{Allow: polyglot.AllowThreads | polyglot.AllowNative | polyglot.AllowEnv,
		Options: map[string]string{"scenario.Threads": "multi"}})
	grants := asString(scenario(g, "grants").Execute())
	t.check("the grants of a guest with threads and native", grants == "io=false threads=true process=false native=true host=false", grants)
	t.check("a thread of a guest with AllowThreads", asString(scenario(g, "thread").Execute()) == "ok", "refused")
	_, err := g.Eval("js", "1")
	t.check("Eval of a language the guest does not run", errors.Is(err, polyglot.ErrAccess), err)
	t.check("Close", g.Close() == nil, "error")
	bare := t.guest(polyglot.Config{})
	grants = asString(scenario(bare, "grants").Execute())
	t.check("the grants of a guest with none", grants == "io=false threads=false process=false native=false host=false", grants)
	bare.Close()
}

// roundTrip: values through a guest's identity come back as themselves (a
// property over generated values; the seed is the probe's).
func (t *guestT) roundTrip(seed uint64) {
	g := t.guest(polyglot.Config{})
	defer g.Close()
	id := t.fn(g, "identity")
	r := rand.New(rand.NewPCG(seed, 2))
	for i := 0; i < 200; i++ {
		var x, back any
		var err error
		switch r.IntN(5) {
		case 0:
			x = r.Int64()
			back, err = through[int64](id, x)
		case 1:
			x = r.NormFloat64()
			back, err = through[float64](id, x)
		case 2:
			x = strconv.Itoa(r.Int())
			back, err = through[string](id, x)
		case 3:
			x = randomText(r)
			back, err = through[string](id, x)
		default:
			x = r.IntN(2) == 0
			back, err = through[bool](id, x)
		}
		t.check(fmt.Sprintf("%s identity(%#v) (seed %d)", t.lang, x, seed), err == nil && back == x, fmt.Sprint(back, err))
	}
	v, err := id.Execute(id)
	t.check("a guest's own value back from it", err == nil && v.Same(id), err)
	f, err := id.Execute(func(n int) int { return n * 2 })
	if err == nil {
		double, err2 := polyglot.As[func(int) int](f)
		t.check("a Go func through a guest", err2 == nil && double(21) == 42, err2)
	}
}

// randomText is up to 8 runes of every plane but the surrogates: valid UTF-8,
// so it crosses as a Java string and back unchanged.
func randomText(r *rand.Rand) string {
	var b strings.Builder
	for n := r.IntN(9); n > 0; n-- {
		c := rune(r.IntN(0x10FFFF + 1))
		if c >= 0xD800 && c <= 0xDFFF {
			c = 'a' + c%26
		}
		b.WriteRune(c)
	}
	return b.String()
}

// crossings: ADR-0026 §5 through an inner context.
func (t *guestT) crossings() {
	g := t.guest(polyglot.Config{})
	defer g.Close()
	call := t.fn(g, "call")
	got := func() (r any) {
		defer func() { r = recover() }()
		call.Execute(func() { panic("boom") })
		return nil
	}()
	t.check("a callback's panic resumes through the guest", got == "boom", got)
	mine := errors.New("mine")
	_, err := call.Execute(func() error { return mine })
	t.check("a callback's error comes back as itself", errors.Is(err, mine), err)
	_, err = t.fn(g, "throw").Execute("thrown")
	var e *polyglot.Error
	t.check("a guest exception", errors.As(err, &e) && e.Type == t.errType && e.Message == fmt.Sprintf(t.errText, "thrown"), err)
	report := asString(t.fn(g, "catch-report").Execute(func() { panic("seen") }))
	t.check("a callback's panic read by the guest", strings.Contains(report, "seen"), report)
	got = func() (r any) {
		defer func() { r = recover() }()
		t.fn(g, "catch-rethrow").Execute(func() { panic("again") })
		return nil
	}()
	t.check("a callback's panic rethrown by the guest resumes", got == "again", got)
	_, err = t.fn(g, "catch-other").Execute(func() { panic("hidden") })
	t.check("a guest that throws another exception for a panic: its own wins", errors.As(err, &e) && e.Message == fmt.Sprintf(t.errText, "other"), err)
	swallowed := asString(t.fn(g, "catch-swallow").Execute(func() { panic("gone") }))
	t.check("a callback's panic the guest swallowed", swallowed == "swallowed", swallowed)
	done := make(chan bool)
	go func() {
		defer func() { done <- true }()
		t.fn(g, "catch-swallow").Execute(func() { runtime.Goexit() })
		done <- false
	}()
	t.check("a Goexit through a guest that swallows it", <-done, "the goroutine went on")
}

// wrongGuest: a guest's values go into that guest only.
func (t *guestT) wrongGuest() {
	a := t.guest(polyglot.Config{})
	defer a.Close()
	b := t.guest(polyglot.Config{})
	defer b.Close()
	other := t.fn(b, "object")
	_, err := t.fn(a, "identity").Execute(other)
	t.check("a value of another guest", errors.Is(err, polyglot.ErrWrongGuest), err)
	t.check("a value of another guest by Set", errors.Is(t.fn(a, "object").Set("x", other), polyglot.ErrWrongGuest), "")
	t.check("a value of another guest by SetIndex", errors.Is(t.fn(a, "object").SetIndex(0, other), polyglot.ErrWrongGuest), "")
	_, err = t.fn(a, "object").Invoke("m", 1, other)
	t.check("a value of another guest by Invoke", errors.Is(err, polyglot.ErrWrongGuest), err)
	_, err = t.fn(a, "object").New(other)
	t.check("a value of another guest by New", errors.Is(err, polyglot.ErrWrongGuest), err)
	t.check("a guest's value to the bindings", errors.Is(polyglot.Export("guestValue", other), polyglot.ErrWrongGuest), "")
	t.check("values of two guests are never the same", !other.Same(t.fn(a, "object")), "same")
	v, err := t.fn(b, "identity").Execute(other)
	t.check("a guest's value into its own guest", err == nil && v.Same(other), err)
}

// limit: go.MaxGuestContexts (probeGuestLimit).
func (t *guestT) limit() {
	var open []*polyglot.Guest
	for {
		g, err := polyglot.NewGuest(polyglot.Config{Languages: []string{t.lang}})
		if err != nil {
			t.check("past the limit", errors.Is(err, polyglot.ErrLimit) && len(open) == probeGuestLimit, fmt.Sprint(len(open), " ", err))
			break
		}
		open = append(open, g)
		if len(open) > probeGuestLimit {
			t.check("the limit", false, len(open))
			break
		}
	}
	open[0].Close()
	g, err := polyglot.NewGuest(polyglot.Config{Languages: []string{t.lang}})
	t.check("a guest after a Close under the limit", err == nil, err)
	if g != nil {
		g.Close()
	}
	for _, g := range open[1:] {
		g.Close()
	}
}

// closeIdle: a guest nobody is in closes at once, and is closed from then on.
func (t *guestT) closeIdle() {
	g := t.guest(polyglot.Config{})
	id := t.fn(g, "identity")
	t.check("Close", g.Close() == nil, "error")
	t.check("a second Close", errors.Is(g.Close(), polyglot.ErrClosed), "")
	_, err := g.Eval(t.lang, "1")
	t.check("Eval after Close", errors.Is(err, polyglot.ErrClosed), err)
	_, err = id.Execute(1)
	t.check("a closed guest's value", errors.Is(err, polyglot.ErrClosed), err)
	t.check("a closed guest's value's String", id.String() == "<closed>", id.String())
	_, err = polyglot.As[int](id)
	t.check("As of a closed guest's value", errors.Is(err, polyglot.ErrClosed), err)
}

// closeInFrames: row 2b. The owner is in the guest's frames, one level deep:
// Close cancels it at once, and its call returns ErrClosed.
func (t *guestT) closeInFrames(sync polyglot.Value) {
	g := t.guest(polyglot.Config{})
	hook := scenario(g, "hook")
	res := make(chan error)
	go func() {
		_, err := hook.Execute("blocked")
		res <- err
	}()
	if _, err := sync.Invoke("await"); err != nil {
		panic(err)
	}
	t.check("Close of a guest a goroutine is in", g.Close() == nil, "error")
	err := <-res
	t.check("the cancelled call", errors.Is(err, polyglot.ErrClosed), err)
}

// closeRefusesCallbacks: a guest that a Close waits for (its owner's Go
// frames are nested inside) calls no Go function any more: the owner is in
// the guest's frames two brackets deep (the probe's "await-call" hook) when
// Close comes, and the hook's call of a Go func then fails in the guest.
func (t *guestT) closeRefusesCallbacks(sync polyglot.Value) {
	g := t.guest(polyglot.Config{})
	call, hook := scenario(g, "call"), scenario(g, "hook")
	called := false
	var refused error
	res := make(chan error)
	go func() {
		_, err := call.Execute(func() {
			_, refused = hook.Execute("await-call", func() { called = true })
		})
		res <- err
	}()
	if _, err := sync.Invoke("await"); err != nil {
		panic(err)
	}
	closed := make(chan error)
	go func() { closed <- g.Close() }()
	// Waited for, unbounded: the closer parked in Close.
	for !strings.Contains(allStacks(), "[polyglot guest close]") {
		runtime.Gosched()
	}
	if _, err := sync.Invoke("open"); err != nil {
		panic(err)
	}
	err := <-res
	t.check("a callback while a Close waits", !called && refused != nil && strings.Contains(refused.Error(), "closing"),
		fmt.Sprint(called, " ", refused))
	t.check("the owner's call around it", err == nil || errors.Is(err, polyglot.ErrClosed), err)
	t.check("the waiting Close", <-closed == nil, "error")
}

// closeInCallback: row 2a and the deferred close. The owner is in a Go
// callback: Close waits; the owner's new calls into the guest are ErrClosed;
// Close by the owner itself is ErrBusy; once the callback is back in the
// guest, the close goes ahead.
func (t *guestT) closeInCallback() {
	g := t.guest(polyglot.Config{})
	call := t.fn(g, "call")
	in, release := make(chan bool), make(chan bool)
	var busy, nested error
	res := make(chan error)
	go func() {
		_, err := call.Execute(func() {
			busy = g.Close()
			in <- true
			<-release
			// The closer waits for this callback: once it is closing, calls are refused at entry.
			// Waited for unbounded: a yield from a callback lets the closer run.
			for _, nested = g.Eval(t.lang, "1"); nested == nil; _, nested = g.Eval(t.lang, "1") {
				runtime.Gosched()
			}
		})
		res <- err
	}()
	<-in
	closed := make(chan error)
	go func() { closed <- g.Close() }()
	release <- true
	err := <-res
	t.check("Close from the owner's callback", errors.Is(busy, polyglot.ErrBusy), busy)
	t.check("a call into a closing guest", errors.Is(nested, polyglot.ErrClosed), nested)
	t.check("the owner's call around the deferred close", err == nil || errors.Is(err, polyglot.ErrClosed), err)
	t.check("the deferred Close", <-closed == nil, "error")
	_, err = g.Eval(t.lang, "1")
	t.check("Eval after the deferred close", errors.Is(err, polyglot.ErrClosed), err)
}

// closeDeep: Close while the owner is two levels deep (guest, Go, guest, Go):
// Close waits until the owner is back at the guest's outermost level, every
// Go defer runs, and no cancellation reaches Go code afterwards.
func (t *guestT) closeDeep() {
	g := t.guest(polyglot.Config{})
	call := t.fn(g, "call")
	in, release := make(chan bool), make(chan bool)
	outer, inner := 0, 0
	res := make(chan error)
	go func() {
		_, err := call.Execute(func() {
			defer func() { outer++ }()
			call.Execute(func() {
				defer func() { inner++ }()
				in <- true
				<-release
			})
		})
		res <- err
	}()
	<-in
	// Two closers: one closes the guest, the other finds it closed (ErrClosed).
	closed := make(chan error, 2)
	for range 2 {
		go func() { closed <- g.Close() }()
	}
	// Waited for, unbounded: both closers parked in Close.
	for strings.Count(allStacks(), "[polyglot guest close]") < 2 {
		runtime.Gosched()
	}
	release <- true
	err := <-res
	t.check("the owner's call around a close at depth 2", err == nil || errors.Is(err, polyglot.ErrClosed), err)
	e1, e2 := <-closed, <-closed
	t.check("Close at depth 2, twice at once", (e1 == nil) != (e2 == nil) && errors.Is(errors.Join(e1, e2), polyglot.ErrClosed),
		fmt.Sprint(e1, " / ", e2))
	t.check("every Go defer ran", outer == 1 && inner == 1, fmt.Sprint(outer, inner))
	// Go code goes on: no cancellation of the closed guest fires in it.
	c := make(chan int, 1)
	for i := 0; i < 100; i++ {
		c <- i
		runtime.Gosched()
		<-c
	}
	_, err = call.Execute(func() {})
	t.check("a call after the close", errors.Is(err, polyglot.ErrClosed), err)
}

// guestThreads: a thread the guest created (AllowThreads) calls Go: what it
// hands over is that guest's, so it goes into no other guest, calls on it take
// the guest's lock, and it is closed with the guest.
func (t *guestT) guestThreads() {
	g := t.guest(polyglot.Config{Allow: polyglot.AllowThreads, Options: map[string]string{"scenario.Threads": "multi"}})
	other := t.guest(polyglot.Config{})
	defer other.Close()
	// The callback runs on a new goroutine while this one, the guest's owner, waits in the
	// guest for the thread: it must not call into g itself (D4: it would wait for this one).
	var own polyglot.Value
	var into error
	back, err := scenario(g, "thread-call").Execute(func(v polyglot.Value) polyglot.Value {
		own = v
		_, into = scenario(other, "identity").Execute(v)
		return v
	})
	t.check("a guest thread's value into another guest", errors.Is(into, polyglot.ErrWrongGuest), into)
	t.check("a guest thread's value back to its thread", err == nil && back.Same(own), fmt.Sprint(err, " ", back))
	v, err := own.Execute(9)
	n, err2 := polyglot.As[int](v)
	t.check("a guest thread's value called from a goroutine", err == nil && err2 == nil && n == 9, fmt.Sprint(err, err2, n))
	t.check("Close", g.Close() == nil, "error")
	_, err = own.Execute(9)
	t.check("a guest thread's value after Close", errors.Is(err, polyglot.ErrClosed), err)
}

// GuestExitFatal: a thread of a guest exits it while the goroutine that owns
// the guest runs Go code nested inside it. The exit would unwind those Go
// frames wherever they are, so it ends the program: gc's process ends when C
// code exits inside a cgo callback. latch is a host CountDownLatch: the
// guest's thread exits once it opened, which the callback does in Go code (a
// host call, then a park) or, nested, a second guest does in its own frames
// (a loop there): the exit then crosses that guest's boundary on its way to
// the callback, which must neither close that guest nor stop the exit there.
// Never returns.
func GuestExitFatal(latch polyglot.Value, nested bool) string {
	cfg := polyglot.Config{Languages: []string{"scenario"}, Allow: polyglot.AllowThreads,
		Options: map[string]string{"scenario.Threads": "multi"}}
	g, err := polyglot.NewGuest(cfg)
	if err != nil {
		return err.Error()
	}
	g2, err := polyglot.NewGuest(cfg)
	if err != nil {
		return err.Error()
	}
	exit, loop := scenario(g, "exit-thread"), scenario(g2, "loop")
	_, err = scenario(g, "call").Execute(func() {
		exit.Execute(5, latch)
		if nested {
			_, err := loop.Execute(latch)
			panic(fmt.Sprint("the second guest's loop returned: ", err))
		}
		latch.Invoke("countDown")
		select {}
	})
	return fmt.Sprint("the call returned: ", err)
}

// allStacks is every goroutine's stack, whole: the buffer grows until the dump fits.
func allStacks() string {
	buf := make([]byte, 1<<16)
	for {
		if n := runtime.Stack(buf, true); n < len(buf) {
			return string(buf[:n])
		}
		buf = make([]byte, 2*len(buf))
	}
}

// contention: one goroutine at a time in a guest (D4). A goroutine that calls
// while another is in it waits in Go, and many callers never see the
// single-threaded guest refuse a thread.
func (t *guestT) contention(seed uint64) {
	g := t.guest(polyglot.Config{})
	defer g.Close()
	call, id := t.fn(g, "call"), t.fn(g, "identity")
	in, release, done := make(chan bool), make(chan bool), make(chan error)
	go func() {
		_, err := call.Execute(func() { in <- true; <-release })
		done <- err
	}()
	<-in
	waited := make(chan error)
	go func() {
		_, err := id.Execute(1)
		waited <- err
	}()
	// Waited for, unbounded: the waiter's park in Go, named in its stack header.
	for !strings.Contains(allStacks(), "[polyglot guest]") {
		runtime.Gosched()
	}
	release <- true
	t.check("the owner", <-done == nil, "error")
	t.check("the waiter", <-waited == nil, "error")
	// Many goroutines, each call at a random depth: a call into the guest whose callback calls
	// it again (the owner's re-entry) up to three levels deep (seeded).
	const workers, calls = 8, 50
	var nest func(depth, n int) (int, error)
	nest = func(depth, n int) (int, error) {
		if depth == 0 {
			v, err := id.Execute(n)
			if err != nil {
				return 0, err
			}
			return polyglot.As[int](v)
		}
		var got int
		var err error
		_, err2 := call.Execute(func() { got, err = nest(depth-1, n) })
		if err2 != nil {
			return 0, err2
		}
		return got, err
	}
	errs := make(chan string, workers)
	for w := 0; w < workers; w++ {
		go func() {
			r := rand.New(rand.NewPCG(seed, uint64(w)))
			for i := 0; i < calls; i++ {
				n, err := nest(r.IntN(4), w*1000+i)
				if err != nil || n != w*1000+i {
					errs <- fmt.Sprintf("worker %d call %d (seed %d): %v %v", w, i, seed, n, err)
					return
				}
			}
			errs <- ""
		}()
	}
	for w := 0; w < workers; w++ {
		s := <-errs
		t.check("many goroutines in one guest", s == "", s)
	}
}

// exits: row 2c. A guest's own exit closes only it: its outermost caller
// gets ErrClosed with the status, and the Go frames between unwind without
// their deferred calls, as an exit unwinds them.
func (t *guestT) exits() {
	g := t.guest(polyglot.Config{})
	_, err := t.fn(g, "exit").Execute(3)
	t.check("a guest's exit", errors.Is(err, polyglot.ErrClosed) && strings.Contains(err.Error(), "status 3"), err)
	t.check("Close of an exited guest", errors.Is(g.Close(), polyglot.ErrClosed), "")
	g = t.guest(polyglot.Config{})
	call, exit := t.fn(g, "call"), t.fn(g, "exit")
	innerDefer, after, outerDefer := false, false, false
	func() {
		defer func() { outerDefer = true }()
		_, err = call.Execute(func() {
			defer func() { innerDefer = true }()
			exit.Execute(4)
			after = true
		})
	}()
	t.check("a nested exit", errors.Is(err, polyglot.ErrClosed) && strings.Contains(err.Error(), "status 4"), err)
	t.check("the callback's frames unwound without defers", !innerDefer && !after, fmt.Sprint(innerDefer, after))
	t.check("the caller's defers run", outerDefer, "not run")
	r := func() (r any) {
		defer func() { r = recover() }()
		panic("after")
	}()
	t.check("panics after an exit", r == "after", r)
	// The owner's own exit unwinds through a second guest's frames (g1, Go, g2, Go, g1 exits):
	// g1 closes, g2 stays open and usable.
	g1, g2 := t.guest(polyglot.Config{}), t.guest(polyglot.Config{})
	defer g2.Close()
	exit1, call2 := t.fn(g1, "exit"), t.fn(g2, "call")
	_, err = t.fn(g1, "call").Execute(func() {
		call2.Execute(func() { exit1.Execute(9) })
	})
	t.check("an exit through another guest's frames", errors.Is(err, polyglot.ErrClosed) && strings.Contains(err.Error(), "status 9"), err)
	v, err := t.fn(g2, "identity").Execute(4)
	n, err2 := polyglot.As[int](v)
	t.check("the other guest after the exit", err == nil && err2 == nil && n == 4, fmt.Sprint(err, err2, n))
}

// exitThreads: a thread of the guest exits it while no Go code is nested
// inside: the guest's calls are ErrClosed from then on (the exit is noticed at
// the next call, or unwinds the one under way).
func (t *guestT) exitThreads() {
	g := t.guest(polyglot.Config{Allow: polyglot.AllowThreads, Options: map[string]string{"scenario.Threads": "multi"}})
	id := scenario(g, "identity")
	_, err := scenario(g, "exit-thread").Execute(6)
	for err == nil { // waited for, unbounded: the thread's exit
		runtime.Gosched()
		_, err = id.Execute(1)
	}
	t.check("an exit by a guest's thread", errors.Is(err, polyglot.ErrClosed) && strings.Contains(err.Error(), "status 6"), err)
	// Close races such an exit: it closes the guest or finds it closed, never fails otherwise.
	g = t.guest(polyglot.Config{Allow: polyglot.AllowThreads, Options: map[string]string{"scenario.Threads": "multi"}})
	scenario(g, "exit-thread").Execute(8)
	err = g.Close()
	t.check("Close racing a guest thread's exit", err == nil || errors.Is(err, polyglot.ErrClosed), err)
}

// GuestSays writes a line before and after a line s of a guest of lang (the
// scenario language or JavaScript), and leaves the guest open: the run's end
// closes it.
func GuestSays(lang, s string) string {
	g, err := polyglot.NewGuest(polyglot.Config{Languages: []string{lang}})
	if err != nil {
		return err.Error()
	}
	t := &guestT{lang: lang, src: behaviours[lang]}
	os.Stdout.WriteString("go before\n")
	if _, err := t.fn(g, "print").Execute(s + "\n"); err != nil {
		return err.Error()
	}
	os.Stdout.WriteString("go after\n")
	return "ok"
}

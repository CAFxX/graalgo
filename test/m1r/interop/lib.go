// The library of test/m1r/interop.sh (graalgo.launcher.InteropProbe): a Go
// program a Java host loads under go.RunMain=false and calls into (ADR-0025
// S2). main never runs there: it says so if it does. Each exported function
// is one row of the probe's checks; the Echo* functions are the identity per
// kind of the round-trip properties.
package main

import (
	"errors"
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

func main() { println("main ran") }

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

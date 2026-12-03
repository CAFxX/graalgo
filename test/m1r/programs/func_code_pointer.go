package main

import (
	"fmt"
	"reflect"
	"runtime"
	"strings"
)

// A func value's code pointer (reflect.Value.Pointer, UnsafePointer, fmt's
// %p): the function's entry, which runtime.FuncForPC names. The address
// itself is the backend's own, so only its properties are printed.

func foo() {}

type T struct{}

func (T) M() {}

func main() {
	p := reflect.ValueOf(foo).Pointer()
	fmt.Println(p != 0, runtime.FuncForPC(p).Name())
	fmt.Println(reflect.ValueOf(foo).UnsafePointer() != nil)
	fmt.Println(p == reflect.ValueOf(foo).Pointer())
	fmt.Println(strings.HasPrefix(fmt.Sprintf("%p", foo), "0x"))
	fmt.Println(reflect.ValueOf(T{}.M).Pointer() != 0)
	var nf func()
	fmt.Println(reflect.ValueOf(nf).Pointer())
	f := func() {}
	fmt.Println(runtime.FuncForPC(reflect.ValueOf(f).Pointer()).Name())
}

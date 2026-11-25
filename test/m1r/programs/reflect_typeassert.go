package main

import (
	"encoding/xml"
	"fmt"
	"reflect"
)

// reflect.TypeAssert to an interface type tests the dynamic type on an
// interface whose data word is not set yet (Go 1.27 asserts on {type, nil}
// and stores the data afterwards); encoding/xml decodes through it. Local
// generic types are named as gc names them.

type A[T, U any] struct {
	Name T `xml:"name"`
	Data U `xml:"data"`
}

type B struct{ N int }

func (b B) String() string { return fmt.Sprint("B", b.N) }

func one() any {
	type T[_ any] int
	return T[int](0)
}

func F[X any]() any {
	type T[Y any] struct{}
	type U[_ any] int
	return T[U[X]]{}
}

func main() {
	src := &A[string, int]{Name: "n", Data: 1}
	data, err := xml.Marshal(src)
	fmt.Println(string(data), err)
	dst := &A[string, int]{}
	fmt.Println(xml.Unmarshal(data, dst), *dst == *src)

	s, ok := reflect.TypeAssert[fmt.Stringer](reflect.ValueOf(B{7}))
	fmt.Println(s, ok)
	_, ok = reflect.TypeAssert[fmt.Stringer](reflect.ValueOf(3))
	fmt.Println(ok)
	n, ok := reflect.TypeAssert[int](reflect.ValueOf(4))
	fmt.Println(n, ok)

	fmt.Println(reflect.TypeOf(one()), reflect.TypeOf(F[int]()), reflect.TypeOf(F[string]()))
}

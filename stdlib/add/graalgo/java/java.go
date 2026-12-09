// Package java reaches Java classes from a Go program run by graalgo
// (ADR-0026). Everything else about a Java value is graalgo/polyglot's: a
// class is a polyglot.Value whose New instantiates it and whose members are
// its static fields and methods.
//
// The package exists only in graalgo's GOROOT: under gc, a program importing
// it fails to build.
package java

import (
	"graalgo/polyglot"
	"strconv"
	"unsafe"
)

// Class returns the Java class named name ("java.util.ArrayList"; a nested
// class as "java.util.Map$Entry"). The context's host class lookup must
// allow it: ErrAccess when lookup is not granted, when the context's filter
// refuses name, and when there is no such class (Truffle does not tell the
// last two apart).
func Class(name string) (polyglot.Value, error) {
	r, f := class(name)
	return handleResult("Class "+strconv.Quote(name), r, f)
}

//go:linkname class graalgo/java.class
func class(name string) (unsafe.Pointer, unsafe.Pointer)

//go:linkname handleResult graalgo/polyglot.handleResult
func handleResult(op string, r, f unsafe.Pointer) (polyglot.Value, error)

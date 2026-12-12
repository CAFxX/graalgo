# embed-guest-language

A Go program that embeds JavaScript and calls both ways:
[main.go](main.go) evaluates JavaScript in a guest context
(`polyglot.NewGuest`), calls the functions it defines with Go values, hands a
Go function to JavaScript, which calls it, turns a JavaScript function into a
typed Go `func`, and sees a JavaScript exception as a `*polyglot.Error`, a Go
callback's `error` as itself and a Go panic that crossed JavaScript's frames
resume as the same panic.

`graalgo/polyglot` exists only under graalgo
([ADR-0026](../../docs/dev/adr/ADR-0026-go-calls-out.md)), whose launcher
builds with the tag `graalgo`. So `main.go` says `//go:build graalgo`, and its
twin [main_gc.go](main_gc.go) (`//go:build !graalgo`) keeps the module
buildable by gc, which has no JavaScript: that build says so on stderr and
exits 2.

## What works, and what does not (yet)

| | |
|---|---|
| evaluate JavaScript; call its functions with Go values, slices and maps as views; Go funcs as JavaScript functions | works (this example) |
| JavaScript exceptions as `*polyglot.Error`; Go errors and panics through JavaScript | works (this example) |
| several goroutines on one guest (one at a time), `Close` from another goroutine, a guest per worker for parallelism | works ([ADR-0026](../../docs/dev/adr/ADR-0026-go-calls-out.md) §4, §6) |
| Python (GraalPy) | **no**, not pinned: [BUG-0243](../../docs/dev/bugs.md) |
| Node.js's runtime (`process`, its built-in modules) | **no**: GraalVM's Node.js is a separate distribution; this is GraalJS's plain ECMAScript |

A program that does not import `graalgo/polyglot` gets no JavaScript on its
class path and pays nothing for it: the launcher adds the GraalJS jars only for
a program whose bundle records the `polyglot` capability. The first guest
context of a run costs about a second (GraalJS starting in the JVM); later ones
tens of milliseconds.

## Run

With `graalgo` on the PATH (`make graalgo` builds it into `out/graalgo/`, and
`make build` fetches the pinned GraalJS jars):

```sh
cd examples/embed-guest-language
graalgo run .
```

## Expected output

```
eval: 42
greet: hello gopher hello gopher
sum: 10
doubled in JS, seen by Go: [2 4 6 8]
map: GO,JS
add: 42
error type: SyntaxError
callback error is ours: true
recovered: out of tea
js says: bye
```

Gate: `make test-examples` builds the example under gc and under graalgo and
runs the graalgo build in its own launch (a `graalgo-only` example:
[test/examples/run.sh](../../test/examples/run.sh)); its expected output is
graalgo's own, as gc cannot run it.

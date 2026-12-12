# embed-go-calls

A Java application that loads a compiled Go program as a library and calls
into it: [Host.java](Host.java) calls the functions of [main.go](main.go),
reads and writes its variables, walks the slices, structs and maps they return,
holds a Go closure, and catches a returned `error` and a panic.

With the option `go.RunMain=false`, `Context.eval` of the program's bundle runs
the package initializers (not `main`) and returns the module object: its members
are the packages by import path, theirs the exported functions, variables and
constants ([ADR-0025](../../docs/dev/adr/ADR-0025-polyglot-interop.md)). Each
call runs on a new goroutine, so Go code may start goroutines and block.

## What works, and what does not (yet)

| | |
|---|---|
| call exported functions; read variables and constants, write variables | works (this example) |
| structs, slices, arrays, maps, funcs and `nil` as interop values; host arrays and hashes as Go slices and maps | works (this example) |
| a returned `error` or a panic as a host exception | works (this example) |
| exported types and their methods | **no**, [BUG-0311](../../docs/dev/bugs.md) |
| inspect channels, complex numbers, pointers to non-structs | **no**, [BUG-0312](../../docs/dev/bugs.md): opaque handles |
| Go calling a host function, a host function as a Go `func` | works through `graalgo/polyglot` and `graalgo/java` ([ADR-0026](../../docs/dev/adr/ADR-0026-go-calls-out.md)) |
| a JavaScript host in Go's own context | **no**: GraalJS refuses the threads Go's goroutines run on (ADR-0026 §7); Go embeds JavaScript instead, [embed-guest-language](../embed-guest-language/README.md) |

## Run

With `graalgo` on the PATH (`make graalgo` builds it into `out/graalgo/`):

```sh
cd examples/embed-go-calls
R=../../out/graalgo/libexec/graalgo-bundle-run
graalgo build -o shop .
mkdir -p classes && javac -cp "$($R --classpath)" -d classes Host.java
$R --host classes Host ./shop
```

## Expected output

```
item: tea 7
item: cake 5
total: 9 EUR
words: {be=2, not=1, or=1, to=2}
squares: 1 4 9
counter: 2
error: negative price for refund
exception: panic: negative number
items after the failures: 2
```

Gate: `make test-examples` compiles and runs the host
([test/examples/run.sh](../../test/examples/run.sh)). There is no gc leg: gc
cannot run a Java host.

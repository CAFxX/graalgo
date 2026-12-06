# embed-go-in-java

A Java application that runs a compiled Go program inside a polyglot
`Context` and observes how it ended: [Host.java](Host.java) hosts
[main.go](main.go) three times (a normal return, `os.Exit(3)`, a panic). The Go
language is a Truffle language (`"go"`); `Context.eval` of the program's bundle
runs the package initializers and `main.main`, and returns `0` when `main`
returns or throws a `PolyglotException` with `isExit()` and the status
(`os.Exit(n)`, an uncaught panic: 2).

## What works, and what does not (yet)

| | |
|---|---|
| run a Go program in a context built by the host, with arguments, the process environment, goroutines and system calls | works (this example) |
| learn how it ended: status, exit versus return | works (this example) |
| capture or redirect the program's stdin/stdout/stderr through the context (`Context.Builder.out`) | **no**, [BUG-0240](../../docs/dev/bugs.md): the program's system calls write to the process's descriptors, so the host's stream stays empty; the last line of each scenario pins it |
| call a Go function from Java, read a Go value | **no**, [BUG-0241](../../docs/dev/bugs.md): no Go value exports `InteropLibrary`; see [embed-go-calls](../embed-go-calls/README.md) (planned) |
| a JavaScript (or any other GraalVM language) host | needs the same exports plus a guest-language distribution, [BUG-0243](../../docs/dev/bugs.md) |

## Run

With `graalgo` on the PATH (`make graalgo` builds it into `out/graalgo/`;
`graalgo-bundle-run` is its runner, which also prints the class path to compile
against and runs an embedder's own main class with the runtime's JVM flags):

```sh
cd examples/embed-go-in-java
R=../../out/graalgo/libexec/graalgo-bundle-run
graalgo build -o greeter .
mkdir -p classes && javac -cp "$($R --classpath)" -d classes Host.java
$R --host classes Host ./greeter
```

## Expected output

```
host: running greeter Ada Grace
hello from Go, Ada and Grace
host: greeter ended with status 0
host: the context's out stream captured 0 bytes
host: running greeter exit 3
greeter: exiting with 3
host: greeter ended with status 3
host: the context's out stream captured 0 bytes
host: running greeter panic
host: greeter ended with status 2
host: the context's out stream captured 0 bytes
```

The program's own lines come from the Go program writing to the process's
standard output, between the host's lines (the gate compares standard output
only; the panic's goroutine dump goes to standard error).

Gate: `make test-regression` compiles and runs the host
([test/examples/run.sh](../../test/examples/run.sh)). There is no gc leg: gc
cannot run a Java host.

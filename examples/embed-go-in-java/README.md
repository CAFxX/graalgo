# embed-go-in-java

A Java application that runs a compiled Go program inside a polyglot
`Context` and observes how it ended and what it printed: [Host.java](Host.java)
hosts [main.go](main.go) three times (a normal return, `os.Exit(3)`, a panic).
The Go language is a Truffle language (`"go"`); `Context.eval` of the program's
bundle runs the package initializers and `main.main`, and returns `0` when
`main` returns or throws a `PolyglotException` with `isExit()` and the status
(`os.Exit(n)`, an uncaught panic: 2). The program's standard input, output and
error are the context's streams (`Context.Builder.in/out/err`, [ADR-0025](../../docs/dev/adr/ADR-0025-polyglot-interop.md)):
the host captures them.

## What works, and what does not (yet)

| | |
|---|---|
| run a Go program in a context built by the host, with arguments, the process environment, goroutines and system calls | works (this example) |
| learn how it ended: status, exit versus return | works (this example) |
| capture or redirect the program's stdin/stdout/stderr through the context (`Context.Builder.out`) | works (this example); the descriptors look like pipes to the program |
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
host: greeter ended with status 0
host: captured out: hello from Go, Ada and Grace
host: captured err: (nothing)
host: running greeter exit 3
host: greeter ended with status 3
host: captured out: greeter: exiting with 3
host: captured err: (nothing)
host: running greeter panic
host: greeter ended with status 2
host: captured out: (nothing)
host: captured err: panic: greeter: boom
```

The program's lines are the host's: it captured them from the context's
streams (the launcher `graalgo run` instead gives a program the process's own
descriptors, as gc does).

Gate: `make test-examples` compiles and runs the host
([test/examples/run.sh](../../test/examples/run.sh)). There is no gc leg: gc
cannot run a Java host.

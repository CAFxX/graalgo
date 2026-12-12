# examples

One directory per feature. Each is self-contained (its own `go.mod`, a README
with what it shows, how to run it and the expected output) and exercised by the
examples gate, `make test-examples` (per push; built through
the installed launcher, as a user would): the example runs under gc and under
graalgo and must print what its `expected/` files say. A directory that holds
only a README marked `(planned)` is a feature that cannot be shown yet, with
the bug rows that block it.

| Example | Shows | Status |
|---|---|---|
| [go-run](go-run/README.md) | `go run`: arguments, output, exit status | runs |
| [go-build](go-build/README.md) | `go build -o` of a multi-package module, run as a binary with stdin | runs |
| [go-test](go-test/README.md) | `go test -v -bench`: unit, property, example and benchmark | runs |
| [concurrency](concurrency/README.md) | goroutines, channels, sync, select, context | runs |
| [generics](generics/README.md) | type parameters, iterators, `slices`/`maps` | runs |
| [stdlib](stdlib/README.md) | `encoding/json`, `text/template`, `regexp`, `time`, `errors` | runs |
| [embed-go-in-java](embed-go-in-java/README.md) | a Java host runs a Go program in a polyglot context, sees its status and captures its output | runs |
| [embed-go-calls](embed-go-calls/README.md) | a Java host loads a Go program as a library and calls into it | runs |
| [embed-guest-language](embed-guest-language/README.md) | a Go program embedding JavaScript and calling both ways (graalgo only) | runs (Python: BUG-0243) |

## Layout of an example

| File | Meaning |
|---|---|
| `go.mod`, `*.go` | an ordinary module: nothing graalgo-specific |
| `args` | the program's arguments, one per line (optional) |
| `stdin` | the program's standard input (optional) |
| `testargs` | the flags of `go test`, one per line (optional, default `-v`) |
| `via-go-run` | empty marker: the gate runs this example through `graalgo run .` instead of a built binary |
| `graalgo-only` | empty marker: the program needs graalgo (`graalgo/polyglot`): its files say `//go:build graalgo`, beside a `!graalgo` twin that gc only builds; `expected/run.out` is graalgo's own |
| `Host.java` | the example is a Java host: the gate compiles and runs it against the runtime |
| `expected/run.out`, `expected/status` | the program's standard output and its exit status when not 0 |
| `expected/test.out` | the normalized `go test` transcript |

The expected files are what gc prints: `UPDATE_EXAMPLES=1 test/examples/run.sh
out/graalgo` rewrites them from gc, never from graalgo (a `Host.java` or
`graalgo-only` example's file is its own). The README of a runnable example must contain its
expected output verbatim: `make check` ([check_examples.py](../.github/scripts/check_examples.py))
fails otherwise, and for a directory without a `go.mod` that is not marked
`(planned)`.

Run one example by hand: `cd examples/<name>` and the command in its README;
all of them: `test/examples/run.sh out/graalgo` after `make graalgo`.

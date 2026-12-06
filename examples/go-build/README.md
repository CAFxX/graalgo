# go-build

A multi-package module (a `main` package and an `internal/` package) built
with `go build -o` and run as an ordinary executable that reads standard input
(the file `stdin`) and takes an argument (the file `args`): the top 4 words of
a text. The executable is a file like any other: running it starts the
graalgo runtime through the launcher stub linked into it.

## Run

With `graalgo` on the PATH (`make graalgo` builds it into `out/graalgo/bin`):

```sh
cd examples/go-build
graalgo build -o wordfreq .
./wordfreq 4 < stdin
```

## Expected output

```
   4 the
   3 quick
   2 dog
   2 fox
```

Gate: `make test-regression` runs this example under gc and graalgo and compares both with [expected/](expected/) ([test/examples/run.sh](../../test/examples/run.sh)).

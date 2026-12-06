# go-test

A package with a unit test, a property test (`testing/quick`), an `Example`
whose `// Output:` is verified, and a benchmark, run with
`go test -v -bench=. -benchtime=100x` through `graalgo test`. gc prints the
same lines; the gate normalizes what varies between runs (times, the machine
banner, benchmark numbers), and so does the transcript below.

## Run

With `graalgo` on the PATH (`make graalgo` builds it into `out/graalgo/bin`):

```sh
cd examples/go-test
graalgo test -v -bench=. -benchtime=100x ./...
```

## Expected output

```
=== RUN TestPopOrder
--- PASS: TestPopOrder (Ts)
=== RUN TestPushPopReverses
--- PASS: TestPushPopReverses (Ts)
=== RUN ExampleStack
--- PASS: ExampleStack (Ts)
BenchmarkPushPop
BenchmarkPushPop 100 N ns/op
PASS
ok example/go-test Ts
```

Gate: `make test-regression` runs this example under gc and graalgo and compares both with [expected/](expected/) ([test/examples/run.sh](../../test/examples/run.sh)).

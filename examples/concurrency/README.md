# concurrency

Goroutines, channels, `sync.WaitGroup`, `sync/atomic`, `select` and
`context`: a worker pool, a three-stage pipeline, 100 goroutines bumping one
atomic counter, and a goroutine woken by a cancelled context. Every line of
output is independent of scheduling, so the program prints the same under gc
and graalgo.

## Run

With `graalgo` on the PATH (`make graalgo` builds it into `out/graalgo/bin`):

```sh
cd examples/concurrency
graalgo run .
```

## Expected output

```
squares: [0 1 4 9 16 25 36 49]
pipeline sum: 10100
atomic counter: 100
worker stopped: context canceled
```

Gate: `make test-regression` runs this example under gc and graalgo and compares both with [expected/](expected/) ([test/examples/run.sh](../../test/examples/run.sh)).

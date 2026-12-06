# generics

Type parameters with constraints, a generic struct with a method,
range-over-func iterators (`iter.Seq`), and the `slices`, `maps` and `cmp`
packages.

## Run

With `graalgo` on the PATH (`make graalgo` builds it into `out/graalgo/bin`):

```sh
cd examples/generics
graalgo run .
```

## Expected output

```
even Fibonacci: [0 2 8 34 144 610] sum 798
by frequency: [fig=3 apple=2 banana=1 pear=1]
max: fig=3
```

Gate: `make test-regression` runs this example under gc and graalgo and compares both with [expected/](expected/) ([test/examples/run.sh](../../test/examples/run.sh)).

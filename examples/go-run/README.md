# go-run

A single-file program run with `go run`, unchanged: graalgo is a drop-in `go`
command (`alias go=graalgo`). Arguments, standard output and the exit status
pass through as under gc. A trailing `!` makes the program exit with status 3
after its greeting; `go run` reports that as its own status 1 plus the line
`exit status 3` on stderr, exactly as gc's does.

## Run

With `graalgo` on the PATH (`make graalgo` builds it into `out/graalgo/bin`):

```sh
cd examples/go-run
graalgo run . Ada Grace !
echo $?     # 1: go run's status for a program that exited 3
```

## Expected output

```
hello, Ada and Grace
```

The program exits with status 3 (`go run` itself exits 1 and prints `exit status 3` on stderr).

Gate: `make test-regression` runs this example under gc and graalgo and compares both with [expected/](expected/) ([test/examples/run.sh](../../test/examples/run.sh)).

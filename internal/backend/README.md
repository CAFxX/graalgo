# internal/backend — the JVM side

Plain-`javac` modules (each with its own `Makefile`, no Maven/Gradle) and
the script that runs linked programs. `make build` builds the truffle module.

| Path | What |
|---|---|
| [truffle/](truffle/README.md) | the core module: node package `graalgo.go.*`, runtime, scheduler, syscall executor, launchers' Java side |
| [gir/](gir/README.md) | Java GIR codec, generated from the schema |
| [graalgo-bundle-run](graalgo-bundle-run) | runner of executables linked by graalgo-tool (`graalgo.launcher.BundleMain`); the stub execs it, and it runs the stub again to start the JVM |
| [fast-cycle/](fast-cycle/README.md) | warm-JVM incremental compile / Java test loop (`make fast-build`, `fast-test`) |

**Not here:** anything that runs at `go build` time — that is
[internal/toolexec/](../toolexec/README.md). Map: [docs/MAP.md](../../docs/MAP.md).

**Test:** `make build test-java-fast test-gir`; end to end:
`make test-m1a test-m1r test-m1c test-m1w13 test-imgcheck`.

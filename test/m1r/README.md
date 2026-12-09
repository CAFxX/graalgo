# test/m1r — upstream std (per-push)

Named after toolexec milestone **M1r** (the runtime floor: intrinsic
registry, pointer model, descriptor images, first syscalls). [run.sh](run.sh)
builds each program of [programs/](programs/) against graalgo's
[stdlib fork](../../stdlib/README.md) with `go build -toolexec graalgo-tool`,
runs it on the node package and compares stdout, normalized stderr and
exit status with gc.

**Add a test:** a `package main` in [programs/](programs/) that imports the
std packages under test — the place for intrinsic and std-behavior fixes
(e.g. [reflectlite_views.go](programs/reflectlite_views.go),
[preempt_spin.go](programs/preempt_spin.go)). The runtime surface M3's gaps
G1–G3 added is pinned by [finalizers.go](programs/finalizers.go)
(finalizers and cleanups after `runtime.GC`; `SetFinalizer`'s fatal argument
errors are the `setfinalizer_*.go` programs), [iter_pull.go](programs/iter_pull.go)
(coroutines), [std_kernels.go](programs/std_kernels.go) (crypto, `hash/crc32`,
`math/big`, `chacha8rand`, `hash/maphash`) and
[runtime_facade.go](programs/runtime_facade.go) (memory statistics, the
`runtime/debug` knobs, linknames, GOROOT and build info). The `regress_*.go`
programs are the fixed-bug repros converted from `test/regression` packages
(m3-plan decision 3).

**Goroutine mode:** every program runs in the default carrier mode
(goroutines as continuations on carrier threads, GG-0074,
[ADR-0018](../../docs/dev/adr/ADR-0018-carrier-goroutines.md)).
[spawn_parked.go](programs/spawn_parked.go) keeps 20,000 goroutines parked at
once (functional output only); that their creation does not slow down with the
live count is a wall-clock property, checked in the benchmark tier by
[spawn_flat.go](../bench/scaling/spawn_flat.go) (`make bench-spawn-flat`,
weekly), never here. `make test-goroutine-modes` reruns a few programs in the
opt-in thread-per-goroutine mode. [stack.sh](stack.sh) (`make test-m1r`) builds
[stack/probe.go](stack/probe.go): a deep recursion that parks at the bottom succeeds
interpreted, and runaway recursion dies with gc's fatal stack overflow (BUG-0130).
[cancel.sh](cancel.sh) builds [cancel/probe.go](cancel/probe.go)
(goroutines parked and spinning) and cancels it with
`Context.close(true)` in both modes: bounded, cancelled, no thread left.
[tools.sh](tools.sh) runs Truffle tools on [tools/probe.go](tools/probe.go) in
both modes (`graalgo.launcher.ToolsProbe`: a statement/root
`ExecutionListener` sees `main.fib`'s exact calls and statements at their
lines, a collecting `CPUSampler` records Go names and `main.go` sections —
in both goroutine modes, ADR-0020).
[env.sh](env.sh) embeds [env/probe.go](env/probe.go) with nothing, with only
the embedder's variables and with the inherited environment allowed
(`graalgo.launcher.EnvProbe`; BUG-0202).
[stdio.sh](stdio.sh) runs [stdio/probe.go](stdio/probe.go) in contexts that
supply their own streams: its descriptors 0-2 are the context's, no write to
them reaches the JVM's own (`graalgo.launcher.StdioProbe`; ADR-0025 S1, BUG-0240).
[interop.sh](interop.sh) loads [interop/lib.go](interop/lib.go) as a library
(`go.RunMain=false`) and calls into it from Java (`graalgo.launcher.InteropProbe`:
the interop protocol per kind, round trips over generated values (the seed is
printed; `-Dgraalgo.test.seed` replays it), concurrent calls, cancellation and
exits; ADR-0025 S2, BUG-0241; [interop/plain.go](interop/plain.go), a library
without `graalgo/polyglot`, refuses a host value with no Go type), then, in the same JVM, the lifecycle matrix
(`graalgo.launcher.LifecycleProbe`: interrupt, close, cancel, `os.Exit` and
panic against the same file run as a program and as a library, its goroutine
running, parked, absent, reading the input, waiting for a child, or its output
stream failing; ADR-0025 Lifecycle).
[leak.sh](leak.sh) builds [leak/cycle.go](leak/cycle.go) and runs it in 12
successive contexts of one JVM per mode (`graalgo.launcher.ContextLeakProbe`):
every run right, no thread left, live heap flat (≤ 2 MB per cycle; BUG-0052).

**Not here:** `sync`/`time`/syscall programs ([test/m1c/](../m1c/README.md)),
import-free language programs ([test/m1a/](../m1a/README.md)).

**Run:** `make test-m1r` (~20 s) or `make test-m1r M1R_PROGRAMS="test/m1r/programs/x.go"`.

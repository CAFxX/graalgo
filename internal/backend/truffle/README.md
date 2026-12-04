# internal/backend/truffle — the core JVM module

One `javac` module (nodes and runtime call each other). Packages of
`src/main/java/graalgo/`:

| Part | Packages |
|---|---|
| language | [`go`](src/main/java/graalgo/go/): `go.loader` (bundle, lazy function units, generics), `go.types` (descriptors, layouts, itabs), `go.values` (flat value model: `Flat`, `Ptr`, `Slice`, `Iface`, …), `go.nodes` (typed node families), `go.build` (`NodeFactory` over GIR), `go.runtime` (panics, `G`, scheduler adapter), `go.intrinsics` (registry implementations, generated `IntrinsicTable`); [`language`](src/main/java/graalgo/language/) (`GoLanguage`, `GoContext`) |
| runtime | `sched` (scheduler core; `sched.audit`: pin audit), [`runtime`](src/main/java/graalgo/runtime/README.md) and `runtime.sync`, [`syscall`](src/main/java/graalgo/syscall/) (Panama executor, generated `SyscallTable`), `safepoint`, `jfr` |
| embedding | [`launcher`](src/main/java/graalgo/launcher/README.md) (`BundleMain`, `BundleBatchMain`, `GoPolyglot`) |
| tests (`src/test/java`) | `graalgo.test` (`Runner`, `Bundles`), `sched.SchedTestRunner`, `sched.torture`, `conventions` (the Truffle coding-convention checker), per-package tests |

Also here: [lib/](lib/) (pinned Truffle jars); the GIR codec sources of
[../gir/](../gir/README.md) are compiled into this module. Design:
[truffle-design.md](../../../docs/arch/truffle-design.md) §15.

**Test:** `make build test-java-fast pe-check-m1a`; `make test-ci` (smoke +
JIT guard); end to end: `make test-m1a test-m1w13`.

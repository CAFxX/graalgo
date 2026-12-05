# M3 readiness and deletion plan (W11)

**Date:** 2026-11-25. **Status:** plan of record for M3 (toolexec-design
§8, W11). Lane `m3-readiness` (`wt/m3/readiness`, base master `04e68ec5`).
Planning and measurement only: no code was deleted in this lane. Steps D0–D7
are done (2026-12-04, §4); §0–§3 are the readiness evidence as measured.

M3 is the cutover: the v1 pipeline (~497k tracked lines when measured: v1's
frontend 426k, interop 34k, v1 Java in the truffle module 22k, the v1 vet 5k and
driver 4k packages (deleted at D4), `tools/gate1`, two launchers, their
tests) is deleted. Everything the v1 path still covers must either be
covered by the new path (`-toolexec` → GIR → `graalgo.go`) or be dropped on
purpose. This document has the evidence (§1–§2), the gaps (§3), the ordered
steps (§4), and the decisions that belong to the owner (§5). What M3 deletes
and what stays: [toolexec-design.md §9.1](../arch/toolexec-design.md#91-m3-delete-inventory-w11),
updated by this lane.

## 0. Verdict

**The new path already beats v1 on every corpus that has a v1 baseline.**
M3's gate, "the corpus passes through the new path at ≥ v1's pass rate"
(toolexec-design §8), is met for the snapshot corpus and for GOROOT/test.
It is **not** met per program: 35 test/corpus programs, 32 GOROOT/test
files, 1 typeparam file and 1 snapshot program that v1 passes fail on the
new path (§2). Most of them have one
root cause each, and the causes are few. The deletion can start now (steps
D0–D3 of §4 do not depend on any gap). The big delete (D6) waits for gaps
G1–G4 to close or to be accepted as dropped coverage (§3, §5).

## 1. Method (reproducible)

Every v1-only corpus ran through the **new** path against gc, with the
existing harnesses and only the backend changed:

- **diffharness** (snapshot and `srctest`/`typeparam` modes): a backend
  config identical to `backends-p3.json` (deleted at D2)
  except the `graalgo` backend, whose `build` is `go build -overlay <fork>
  -toolexec graalgo-tool -o {BIN} {SRC}` (the `toolexec_build` of
  [test/lib/toolexec.sh](../../test/lib/toolexec.sh), as a 4-line wrapper)
  and whose `run` is `{BIN}`. Same gc snapshot, same comparator, same
  `GOMAXPROCS=1`. Exclusions: none for the snapshot corpus (raw numbers);
  the existing v1 registers for `srctest`/`typeparam` (so "stale" = v1
  fails, new path matches).
- **test/corpus programs that import something** (486; the 140 import-free
  ones already run in `make test-m1a`): [test/m1r/run.sh](../../test/m1r/run.sh)
  with the programs as arguments (it takes any single-file `package main`):
  gc vs the new path, stdout bytes + normalized stderr + exit status, gc leg
  from the gc-oracle cache, `GODEBUG=cpu.all=off` on both legs.
- **v1 baseline for the new-path failures**: the same comparison with
  `graalgo-sync-run` (v1's product launcher) as the graalgo leg.

Host: dev host, `nice -n 19`, one job, `-Xmx2g -XX:ActiveProcessorCount=4`.

## 2. Coverage audit

### 2.1 Measured: v1-only corpora through the new path

| Corpus (v1 gate) | Programs | v1 vs gc | **new path vs gc** | per-program regressions vs v1 | new-path cost (wall / CPU) | v1 cost |
|---|--:|---|---|--:|---|---|
| snapshot corpus `test/differential/corpus` (`snapshot-check`, per push) | 61 | 54 match (7 exclusions) | **59 match**, 2 diverge | 1 (`47_reflect_funcof_structof`) | 57 s / 112 s | 433 s / 659 s (baseline) |
| GOROOT/test `run` files (`conformance.yml`, srctest) | 201 compared (356 scanned: 165 run, 32 errorcheck, 4 compile, 155 not programs) | 155 match (46 listed in `srctest-exclusions.yaml` diverge) | **162 match**, 39 diverge | 32 | 234 s / 330 s | – (CI only) |
| GOROOT/test/typeparam (`TypeparamDifferentialTest`, weekly) | 196 compared | 109 match (87 diverge, listed in `typeparam-exclusions.yaml`) | **186 match**, 10 diverge | 1 | 162 s / 178 s | part of 437 s weekly |
| test/corpus with imports (stdlib-gate waves, topic dirs, phase2; manual or no runner) | 486 | not run as a gate (BUG-0033: untriaged) | **379 pass**, 90 diverge, 17 corpus bugs | 35 of the 90 pass on v1 | 552 s / 895 s | – |
| test/corpus import-free (already `test-m1a`) | 140 | – | all pass (per-push gate) | 0 | in `test-m1a` | – |

Corpus bugs (17, counted out above): 11 programs gc itself rejects — they
call APIs of the v1 synthetic packages (`csv.NewReaderString`,
`csv.NewBufferWriter`, …) or import `internal/*`; 6 print nothing (the
fail-fast probes whose only output is an exit status). They test v1, not
Go: they are deleted with v1 (§4 D6), not ported.

Snapshot corpus: of v1's 7 exclusions, 5 match gc on the new path
(`10_closures`, `19_sort`, `40_method_values`, `42_json`: BUG-0001;
`58_float_minmax_signed_zero`: BUG-0009; `59_recover_named_results`:
BUG-0010); `27_panic_trace` (BUG-0011) still diverges, now only on the
frame-line form `main.main(...)` vs gc's `main.main()`. New divergence:
`47_reflect_funcof_structof` (`reflect: method code pointers are not
available`, the W9b reflect call path).

GOROOT/test: 39 of v1's 46 listed divergences match gc on the new path.
GOROOT/test/typeparam: 78 of v1's 87 listed divergences match gc; the 10
left are 4 harness classifications (gc rejects `issue47896.go` and
`issue50177.go` too; `pragma.go`, `issue54497.go` are errorcheck files),
`chans.go` (timeout), and 5 node-package bugs (G4): a `NullPointerException`
on a nil array length (`boundmethod.go`, and `interfacearg.go`, which v1
passes), the `RawIface` cast (`issue48318.go`), and a missing definition of a
local generic type (`main.T?1`: `issue54456.go`, `nested.go`).

### 2.2 Gate-by-gate: what each v1 gate covers and what covers it on the new path

| v1 gate / corpus | Cadence | Behavior covered | New-path coverage today | Action at M3 |
|---|---|---|---|---|
| `snapshot-check` (62 programs, `graalgo-sync-run`) | per push | language + small std on gc's snapshot | the same 61 programs: 59/61 (§2.1); `test-m1a` (~190 programs), `test-m1r`/`m1c`/`m1d` | **re-pointed** (D1, done); 2 entries in the register |
| `conformance.yml` srctest (GOROOT/test, `backends-p3.json`) | path-filtered push | the Go language suite | 162/201 (§2.1) | **re-point** (D2); register re-triaged from §2.1 |
| `TypeparamDifferentialTest` (`backends.json` → `graalgo-run`) | weekly | generics suite | 186/196 (§2.1) | replace the Java class by `diffharness typeparam run` on the new backend (D2) |
| `test-regression` (7 `graalgo test` packages via the v1 driver) | per push | `go test` on user packages (M2) + 7 fixed v1 bugs | `go test` through toolexec (M2, `make test-gotest`) | **re-pointed** (D4, done): six became `test-m1r` programs (D2), the last is a `net.Pipe` test run by the installed launcher |
| `test-p3frontend`, `test-v2`, `check`'s gofrontend `build.sh check`, `check_mr_table_subset.py` | per push | v1 frontends, synth tables, wire format | nothing to cover: the code under test dies | delete (D6) |
| `test-jit` (`test/jit/peguard`, `graalgo-sync-run`), `pe-check` | per push / manual | hot code compiles, no PE bailout | `pe-check-m1a` + [pe_std.sh](../../test/m1a/pe_std.sh) (per push), `make pe-report` (nightly) | **re-pointed** (D3, done): `peguard` built through graalgo-tool and run on the bundle runner (hot + OSR, CompileImmediately breadth without the `init·vars` initializers, a planted graph-size violation); v1's `pe-check` deleted (`pe-check-m1a` is the benchmark-set gate) |
| v1 Java classes, truffle (21) and interop (26 = all of `IfaceTestRunner`) | per push / weekly | v1 node classes, values, p3 stand-ins | the new node package's tests + the differential gates | delete (D6); quarantine's 3 lines go with them |
| shared-runtime Java tests that use v1 as driver or values (12: `FreezeSignatureTest`, `StructSizeNestedTest`, `ZeroSizeSliceTest`, `GcInteropTest`, `GcVisibilityTest`, `LifecycleTest`, `NodeConventionsTest`'s predicate, `GcDifferentialTest`, `GoDebugTest`, `LauncherOsArgsTest`, interop-hosted `SyncMapTest`/`AtomicContentionTest`) | per push / weekly | runtime, GC, scheduler, GODEBUG, `os.Args` | partly (`test-m1c`, `test-goroutine-modes`, `ContextLeakProbe`) | **retargeted** (D5, done). On the shared runtime or `graalgo.go`: `LifecycleTest` (the shared panic), `GcVisibilityTest` (`graalgo.go.values` carriers), `NodeConventionsTest` (no `graalgo.values`, no interop classes), `FreezeSignatureTest`'s shared signatures, `GcDifferentialTest` (the same corpus as linked programs, `graalgo.test.Bundles`). Subject is v1's own class, so the test moved into v1 (dies at D6) with the behavior covered on the new path: `V1FreezeSignatureTest`; `StructSizeNestedTest` (new path: gc computes sizes, `test-imgcheck`); `ZeroSizeSliceTest` (`test/m1r/programs/slices_maps_cmp.go`); `GcInteropTest` (`test-m1r`: `finalizers.go`, `runtime_facade.go`, `frame_liveness.go`, `setfinalizer_*.go`); `SyncMapTest`/`AtomicContentionTest` (`test-m1c` `sync_map.go`, `test-m1r` `atomic_contention.go`/`sync_atomic.go`); `GoDebugTest` (`graalgo.go.runtime.GodebugTest`/`GodebugBundleTest`; v1's registry, `schedtrace` and unsupported-knob failure have no counterpart: BUG-0141); `LauncherOsArgsTest` (`graalgo.launcher.BundleOsArgsTest`) |
| `test-pin-smoke` (all `SchedTestRunner` classes in thread mode) | per push | pinning under JFR | itself | the v1 classes left it (D5, done) |
| `mutation.yml` (32 mutants: 27 in `graalgo/frontend`, 4 in `graalgo/values`, 1 runtime; gate = v1 snapshot-check) | nightly | the oracle can fail | nothing: no new-path mutant set | **G6 closed** (D3): the new-path mutant set (see G6 below) |
| `fuzz-soak.yml` 4a (`tools/fuzz-soak`, `graalgo-sync-run`) | nightly | template-fuzzer differential | `fuzz-newpath.yml` (nightly) and fuzz-soak 4b, both new path | **re-pointed** (D3, done): 4a runs the new path's generator (`test/fuzz/gen.py`, derived from v1's) in batches of 200 via `make fuzz-newpath FUZZ_CORPUS=0` until the deadline, on a seed range disjoint from `fuzz-newpath.yml`'s; v1's `tools/fuzz-soak` (4b never used it) was deleted |
| `stdlib-gate.yml` (334 wave programs via 76 `run_differential.sh`) | manual (BUG-0033) | std package behavior | §2.1 row 4: 379/486 on the new path | **re-pointed** (D3, done): `make stdlib-gate` = `test/m1r/run.sh` over the 486 programs with imports, judged by [std_gate.py](../../test/corpus/std_gate.py) against [std-register.tsv](../../test/corpus/std-register.tsv) (re-recorded after G1–G3: 43 entries, 26 deferred-parity citing BUG-0033 with the gap named, 17 corpus-bug; 443/486 match gc, 360 s wall); the 76 wave runners, the 3 `run_wave*.sh` and `tools/run_stdlib_gate.sh` deleted; still manual |
| test/corpus topic `run_differential.sh` (9 scripts), `tools/fuzz` | no caller | – | – | **deleted** (D0, done) |
| `test/e2e` (module mode) | manual | module-mode build/run | `test-toolexec` multi-package and launcher tests | **re-pointed** (D4, done): `graalgo build` from the installation |
| `make bench`, `fast-run`, truffle `run`/`run-sched`/`smoke`/`pin-audit` | manual | v1 benchmarks, warm-JVM loop | `make bench-suite`, `bench-realistic`, `bench-m1a` | **done** (D3): `bench` = `bench-suite`; `test/bench/run.sh`, `fast-run`/`fast-watch`, truffle `run`/`run-sched`/`smoke`/`pin-audit` deleted (`fast-build`/`fast-test` stay: Java only) |
| `tools/godebug-diff` (`SchedMain`) | manual | GODEBUG parity | WP-GODEBUG (new path, W5) | **re-pointed** (D3, done): probes built through graalgo-tool, run on the bundle runner; `panicnil` matches, `schedtrace`/`scheddetail`/`gctrace` are not emulated on the new path yet (WP-GODEBUG; [REPORT.md](../../tools/godebug-diff/REPORT.md)) |
| `gate1`, `gate1-pilot` | manual | v1 trial `go test` of 5 std packages | M2's std-test runner | delete (D6) |
| `test-diffharness` | per push | the comparator (gc vs gc) | itself | precondition on `graalgo-sync-run`/interop classes dropped (D1, done) |

## 3. Gaps that must close (or be accepted as dropped) before D6

Sizes are focused agent-days `[EST]`. "Programs" are the measured failures
of §2.1 the gap explains; ★ = v1 passes some of them (a per-program
regression).

| # | Gap | Programs | Proposed work | Size | Prio |
|---|---|---|---|---|---|
| G1 ★ | **link floor of `crypto/*`, `hash/crc32`, `math/big`, `hash/maphash`, `iter`**: `crypto/fips140.isBypassed` (23), `crypto/internal/fips140.fatal` (9), `fips140/subtle.xorBytes` (1), `hash/crc32.castagnoliSSE42` (17), `math/big.addMulVVWW` (2), `runtime.memhash` (3), `runtime.coroswitch` (2, `iter.Pull`) | 57 corpus (21 ★) | **closed** (§3.1): 48/57 match gc; the 9 left are G7 (sockets: 4), gc-nondeterministic programs (random keys, hedged ECDSA: 4) and BUG-0062 (1) | done | – |
| G2 ★ | **runtime API surface of the facade**: `runtime.ReadMemStats` (3), `MemProfile` (2), `runtime/debug.setGCPercent`, `setPanicOnFault`, `runtime.Breakpoint` (3, not declared), `internal/cpu.cpuid` (12: `testing` imports), `runtime.fastrand`/`fastrandn` linknames (4), `syscall.runtimeClearenv` (1), `runtime.GOROOT()` (`winbatch.go`) | 10 srctest + 18 corpus (5 ★) | **closed** (§3.1): corpus 16/17, srctest 6/11 match gc; left: BUG-0060 (`MemProfile` records, 2), BUG-0061 (`recover` rule, 2, now reached), `recover4.go` (`mmap`, G7), `testing/05_subtests` (unnormalized test durations, a G9 harness artifact) | done | – |
| G3 ★ | **finalizers**: `SetFinalizer` never runs on the new path (`deferfin`, `mallocfin`, `tinyfin`, `lc32_finalizer_wakes_main`) or a finalizer panic is not fatal (`lc33`) | 3 srctest + 2 corpus (2 ★) | **closed** (§3.1): srctest 3/3, corpus `lc32`, `lc33`, `gc05`, `gc06` match gc; `gc01`/`gc07` are nondeterministic under gc itself (tiny allocator, racy reads) | done | – |
| G4 ★ | **new-path node bugs found by the run**: `ClassCastException` `Iface`↔`RawIface` (`switch.go`, `testing/quick`), `Complex` (`shift3.go`); `len` of a constant-length array pointer skips the call (`range.go`, `const4.go`: side effect elided); nil dereference at a large offset not trapped (`nilptr.go`) and nil method value calls (`ddd.go`, `method.go`); `new(x)` (`newexpr.go`, BUG-0005 still open on the new path); `slicecap.go`; zero-size allocation identity (`zerosize.go`); false `checkptr` traps (`inline_literal.go`, `unsafebuiltins.go`, `03c_uintptr2ptr_trap.go`: gc traps only under `-d=checkptr`); `runtime.Caller` skip through inlined frames (`inline_caller.go`); traceback `main.main(...)` vs `main.main()` (`27_panic_trace`, `maymorestack.go`); generics: nil array length NPE (`boundmethod.go`, `interfacearg.go`), local generic type definitions (`issue54456.go`, `nested.go`); timer channel `len`/`cap` must be 0 (go ≥ 1.23: `tm15`, `tc07`); `reflect.FuncOf`/`StructOf` method code pointers (`47_reflect_funcof_structof`, W9b) | 17 srctest + 5 typeparam + 5 corpus + 2 snapshot (v1 passes most) | **closed** (§3.2): 20/26 G4 programs match gc; srctest 182/201, typeparam 191/196, snapshot 60/61, importing corpus 444/486; left: BUG-0059, BUG-0063, BUG-0064, BUG-0065 and 2 backend-specific programs | done | – |
| G5 ✅ | **`go test` through the launcher (M2)**: `test-regression`'s packages (**closed** 2026-12-04, lane `m3-d4d5`) | – | `go test` landed 2026-12-03 (lane `m2-gotest`, `make test-gotest`); `tls-wrap-hang` was rewritten over `net.Pipe` (D4). M2's other open items (txtar scripts; std tests of `os`/`testing`/`sync`/`reflect`/`time`; parked-goroutine frames in dumps; BUG-0111–BUG-0113): [toolexec-design §13](../arch/toolexec-design.md), "M2 slice"; `-cover` is M5 | done | – |
| G6 ✅ | **mutation oracle on the new path** (**closed** 2026-11-25, lane `m3-d3`) | – | [mutants.json](../../tools/mutation/mutants.json): 52 mutants over the `graalgo.go` nodes/values/runtime/build, the scheduler, `graalgo.syscall`, the `-toolexec` emitter and the `stdlib/` facade (slice bounds, int32 wrap, select bias, lost wakeups, map iteration, defer order, recover eligibility, string/byte aliasing, UTF-8, interface equality, checkptr, timer order, exit status, loop variables, evaluation order, constant folding, facade error text; plus the 23 of test/m1c and test/m1d's unrun `mutants.py`, 6 of which had rotted), each with kill programs of the per-push gates (snapshot-check, test-m1a/m1r/m1c/m1d/m1w13; a slice survivor re-runs them in full). Local run (dev host, 1 job, load 6–11): **50 killed, 2 justified survivors** (the two poller mutants: no per-push program reaches the poller, BUG-0080), 1056 s wall / 2860 s CPU. Tests added for 3 survivors: `test/m1r/programs/nondeterminism.go` (select and map-range randomness), `test/m1a/programs/loopvar_range.go`, `test/m1c/programs/goexit_timer.go`; found BUG-0080 (fd deadlines expire at once) | 2–3 | P1 |
| G7 | **syscall role table** (M4 scope): `getgroups` 115, `open` 2, `mmap` 9 (W8b), `kill` 62 (`sigchld.go`), `socket` 41 (`net`: 3 programs); `os/exec` spawn (`syscall.runtime_AfterFork`: 6 srctest + 1 corpus, GG-0064); `os` pipe hang (`08_pipe`) | 7 srctest + 9 corpus (3 ★) | W8b (M4) | in M4 | P2: accept as M4-deferred coverage (§5 decision 1) |
| G8 | **GC-observable behavior** (`stackobj`, `stackobj3`, `maplinear` timing): diverge on v1 too | 3 srctest | stay reason-coded (`backend-specific`, `timing: true`) | 0 | – |
| G9 | `GOMAXPROCS` default follows `-XX:ActiveProcessorCount` (`lc20_gomaxprocs`), unnormalized `log` timestamps (`testing/iotest`) | 2 corpus | harness artifacts of this measurement: the gate runs without the CPU cap / with a normalizer | 0.5 | P2 |

### 3.1 G1–G3 closed (lane `m3-gaps-std`, 2026-11-25)

Measured with §1's method (`test/m1r/run.sh` over the 486 importing
programs; the srctest backend config over the 18 GOROOT/test files the gaps
name), new path vs gc, before (master `fb7d6e56`) and after:

| Corpus | Before | After |
|---|--:|--:|
| test/corpus importing programs | 376 / 486 | **442 / 486** |
| G1 programs (link floor) | 0 / 57 | **48 / 57** |
| G2 programs (corpus) | 0 / 17 | **16 / 17** |
| G3 programs (corpus: `lc32`, `lc33`, `gc05`, `gc06`) | 0 / 4 | **4 / 4** |
| GOROOT/test files of G2 + G3 (18) | 2 / 18 | **11 / 18** |

What landed:

- **Link floor (G1).** The gates build with `-tags=purego`, as the product
  launcher does (ADR-0010 DV3; [toolexec.sh](../../test/lib/toolexec.sh)):
  std crypto's pure-Go files, not its assembly. Intrinsics for the
  remaining assembly and runtime-provided symbols: `math/big`'s vector
  kernels, `hash/crc32`'s SSE 4.2 / CLMUL kernels (exact, unreached while no
  CPU feature is reported; `CrcKernelTest`), `internal/chacha8rand.block`,
  `crypto/internal/boring/sig`, gc's compiler intrinsics of
  `crypto/internal/constanttime`, the FIPS hooks (`crypto/fips140` bypass,
  the service indicator: per-goroutine `G` fields), the `fatal`s,
  `runtime.memhash`/`memequal`, `vgetrandom` and the `getrandom` system call
  (role table; the scanner learned `unsafe.SliceData` buffers).
  `crypto/internal/fips140/subtle.xorBytes` is a `TEMPORARY (BUG-0058)`
  replace: its purego body views `[]byte` as `[]uintptr`.
- **Coroutines (G1, `iter.Pull`).** `runtime.newcoro`/`coroswitch` are the
  facade's Go ([coro.go](../../stdlib/fork/runtime/coro.go)): a coroutine is
  a goroutine blocked on an unbuffered channel, a switch hands off through it
  (exactly one side runs); `iter` stays verbatim, so `next`/`stop`, panics
  and `runtime.Goexit` propagate by upstream's own code
  ([iter_pull.go](../../test/m1r/programs/iter_pull.go)).
- **Runtime API (G2).** `ReadMemStats` maps the JVM's heap and collector
  figures (documented on it, [mstats.go](../../stdlib/fork/runtime/mstats.go));
  `internal/cpu` (and `x/sys/cpu`) probes model "no optional feature" with
  the host's vendor and brand string; `runtime/debug` and `runtime/trace`
  hooks, profiles (empty, BUG-0060), `Breakpoint` (SIGTRAP crash),
  `LockOSThread`, `Pinner`, the legacy `fastrand`/`cheaprand` linknames,
  `runtimeClearenv`; the link now stamps `runtime.defaultGOROOT`,
  `buildVersion` and `modinfo` as cmd/link does (`runtime.GOROOT`,
  `runtime.Version`, `debug.ReadBuildInfo`). Per program:
  [runtime_facade.go](../../test/m1r/programs/runtime_facade.go),
  [std_kernels.go](../../test/m1r/programs/std_kernels.go).
- **Finalizers and cleanups (G3).**
  [Finalizers.java](../../internal/backend/truffle/src/main/java/graalgo/go/runtime/Finalizers.java):
  a weak reference per special; the finalizer gets its object rebuilt over
  the object's own storage (contents, resurrection, one-shot as gc); one
  finalizer and one cleanup runtime goroutine; `runtime.GC` dispatches what
  its collection cleared and yields; `KeepAlive` is a reachability fence;
  chained finalizers run one cycle apart, as gc's
  ([finalizers.go](../../test/m1r/programs/finalizers.go); the leak probe
  now also covers the finalizer watcher).

Left on these programs (none of them a G1–G3 symbol): G7's sockets and
`mmap` (5), gc-nondeterministic programs (6: `ecdh`, three `ecdsa`
signatures, `gc01`'s tiny-allocated finalizer target, `gc07`'s racy
reads), BUG-0060 (2), BUG-0061 (2), BUG-0062 (1), G8 (2) and one G9
harness artifact. `lc09_goexit_main` races a new goroutine against main's
deferred call (both orders are valid Go; 1 run in 8 differs from gc's).

### 3.2 G4 closed (lane `m3-g4`, 2026-11-25)

Measured with §1's method, new path vs gc: before = the readiness run
(§2.1, every G4 program failing), after = master `1430c2af` + this lane:

| Corpus | Before | After |
|---|--:|--:|
| G4 programs (14 srctest, 5 typeparam, 5 corpus, 2 snapshot) | 0 / 26 | **20 / 26** |
| snapshot corpus (`make snapshot-check`) | 59 / 61 | **60 / 61** |
| test/corpus importing programs | 442 / 486 | **444 / 486** |
| GOROOT/test `run` files (srctest, new-path backend) | 162 / 201 | **182 / 201** |
| GOROOT/test/typeparam | 186 / 196 | **191 / 196** |

Each bug class, its root cause and its regression program (all in the
existing batched runners: 8 in `test/m1a/programs`, 3 in
`test/m1r/programs`, 4 in `test/m1w13/programs`):

- **Emitter lowerings.** `new(expr)` dropped its operand (BUG-0005,
  [new_expr.go](../../test/m1a/programs/new_expr.go)); an interface-typed
  case of a tagless switch was used as a condition (`switch.go`,
  [switch_iface_case.go](../../test/m1a/programs/switch_iface_case.go));
  constants of an integer type carried a float or complex value
  (`shift3.go`, [shift_const_kinds.go](../../test/m1a/programs/shift_const_kinds.go));
  `for i, x[i] = range` assigned `i` before evaluating `x[i]` (`range.go`,
  [range_parallel_assign.go](../../test/m1a/programs/range_parallel_assign.go)).
- **Elided effects.** `len`/`cap` of an array operand go/types did not fold
  were constants without evaluating the operand (`const4.go`,
  [len_effects.go](../../test/m1a/programs/len_effects.go)).
- **Generic instances taken for their declaration.** A generic type local
  to a function had no definition; a type local to a generic function was
  one type for every instance of the function; `T.M` of a type parameter
  looked for an interface table (`issue54456.go`, `nested.go`,
  `boundmethod.go`, `interfacearg.go`,
  [generic_local_types.go](../../test/m1a/programs/generic_local_types.go)).
- **Interface slots.** Type tests cast a not-yet-complete interface slot
  (Go 1.27's `reflect.TypeAssert` asserts on `{type, nil}`) to a value
  (`issue48318.go`, `testing/quick`, `encoding/xml`,
  [reflect_typeassert.go](../../test/m1r/programs/reflect_typeassert.go)).
- **Receivers.** A promoted pointer method through a nil embedded pointer
  dereferenced it (`method.go`, `ddd.go`,
  [promoted_nil_receiver.go](../../test/m1a/programs/promoted_nil_receiver.go)).
- **recover.** `defer recover()` was always nil (BUG-0061,
  [defer_recover_direct.go](../../test/m1a/programs/defer_recover_direct.go)).
- **Runtime values.** A timer's channel reports `len`/`cap` 0 (`tm15`,
  `tc07`, [timer_chan_len_cap.go](../../test/m1r/programs/timer_chan_len_cap.go));
  a func value's first word is its code pointer (BUG-0062, `inline_literal.go`,
  [func_code_pointer.go](../../test/m1r/programs/func_code_pointer.go));
  an empty slice result keeps its operand's data pointer and substrings
  share their string's wrapper (`slicecap.go`,
  [empty_slice_base.go](../../test/m1w13/programs/empty_slice_base.go)).
- **False checkptr traps.** An integer in no object, or arithmetic that
  leaves its object, is a raw address (`graalgo.go.values.Addr`), not the
  fatal error (`03c_uintptr2ptr_trap`; `add_past_end`,
  `integer_without_object` and `bad_value` moved to
  [test/m1w13/programs](../../test/m1w13/programs/)).
- **Traceback frame form.** A frame gc cannot inline prints `f()` for a
  function without argument words (BUG-0011, `27_panic_trace`; its
  register entry is pruned).

Left (none a per-program regression that v1 passes, except as noted):
BUG-0059 (`47_reflect_funcof_structof`: `StructOf` with promoted methods;
`FuncOf`'s nil-type panic now matches), BUG-0063 (`recover.go`: recover
through reflect's call frames, which gc marks `WRAPPER`), BUG-0064
(`unsafebuiltins.go`: `unsafe.Slice` over a raw address), BUG-0065
(`zerosize.go`: zero-size allocations share no address; the spec leaves
it unspecified), and two backend-specific programs: `nilptr.go` asserts
that a global's address is below 256 MB (a `uintptr` here is a handle)
and `gzip/00_roundtrip_levels` prints a function's address.
`maymorestack.go` (BUG-0011's srctest witness) now matches gc;
`inline_caller.go` (`runtime.Caller` skip through frames gc inlines under
`-l=4`) still diverges (backend-specific: graalgo's inlining is not gc's).
The other srctest divergences (19) are G2/G7 (`finprofiled`,
`heapsampling`, `recover4`, `sigchld`, the `os/exec` link floor of five
programs), BUG-0020 (`devirtualization_nil_panics`), `maplinear`
(timeout), `stackobj`/`stackobj3` (GC timing) and the four G4 left-overs
above; typeparam's 5 are the 4 harness classifications of §2.1 and
`chans.go` (timeout). The importing corpus's 42 are the G1–G3 left-overs
of §3.1 plus `gzip/00_roundtrip_levels` (address) and
`ch12_select_poison_ready` (gc picks a ready case at random).

**Register follow-up** (2026-12-03, after the D3 merge). Seven corpus
programs could flip the stdlib gate from run to run and are now
deterministic, so they are compared rather than listed: `gc01`, `gc05`
and `gc06` (gc's tiny allocator decided whether the finalizer ran), `gc07`
(the same, and it dropped its object before the allocation pressure that
must not finalize it),
`lc09_goexit_main` (two unordered prints), `ch12_select_poison_ready`
(a random select case), `tm14_ticker_reset_buffered` (its clock was read
after `Reset`) and `ecdsa/01_curves` (signature lengths follow
`randutil.MaybeReadByte`). The gate then reads 449 / 486, 37 listed; one of
its runs saw an unreproduced exit status (BUG-0066).

Test-duration impact: +15 programs in existing batched runners (one JVM
each): `test-m1a` +8, `test-m1r` +3, `test-m1w13` +4 (−3 restricted/
checkptr programs moved, net +1); measured gate times in the lane's
pre-land report.

**Total before D6: G1–G4 + G6 = 17–29 agent-days**, parallel in 3 lanes
(link floor + runtime surface; node bugs; finalizers + mutants). G5 is M2's
own work; G7 is M4's.

## 4. Deletion plan: ordered, independently landable steps

Each step lands green on `make pre-land` and leaves the tree consistent
(docs in the same commit, AGENTS.md §8). Savings are the measured or
baselined gate costs of [test/duration-baseline.json](../../test/duration-baseline.json)
(dev host) and [test/duration-baseline-ci.json](../../test/duration-baseline-ci.json)
(CI, warm); "est." marks an estimate.

| Step | What | Depends on | Per-push saving (dev wall / CPU; CI CPU) | Weekly / nightly saving |
|---|---|---|---|---|
| **D0** ✅ | **ADR-0017 stage 1** (accepted; **done** 2026-11-25, lane `m3-d0d1`): the archive docs `git mv`'d to [docs/archive/]() (601 renames; links and the archive skips of `check_doc_paths`/`check_gg_ids`/`check_ratchets`/`check_makefile` re-pointed), the lifecycle corpus's `normalize.py` → [test/lib/](../../test/lib/normalize.py) (6 callers); the proven-dead files of §6 deleted (`tools/fuzz`, the 9 topic `run_differential.sh`, the frontend probe) | quiet window | 0 | 0 |
| **D1** ✅ | **snapshot-check on the new path** (**done** 2026-11-25, lane `m3-d0d1`): [backends-newpath.json](../../test/differential/backends-newpath.json) — the backend of §1, each program built as gc's leg builds it ([newpath_build.sh](../../test/differential/newpath_build.sh), set up once by [newpath.sh](../../test/differential/newpath.sh)) — is the `snapshot-check` (and `make snapshot`) config, and the built programs run **batched** in one JVM, a fresh context each (the diffharness speaks batchrun.sh's protocol: `batchRun`, `test/differential/internal/harness/batch.go`; `GRAALGO_BATCH=off` = one JVM each, same 61 verdicts); `corpus-exclusions.yaml` re-triaged to the 2 measured divergences (`27_panic_trace` BUG-0011, `47_reflect_funcof_structof` BUG-0059, both G4; 6 v1 entries pruned as STALE), v1's register kept as `corpus-exclusions-v1.yaml` for the v1 mutation oracle only (G6/D3 retire it); `test-diffharness` dropped its `graalgo-sync-run` precondition; the diffharness default `-config` is `backends-newpath.json` (`srctest`/`typeparam` keep theirs until D2); `jvmcds.sh sync-env` left the recipe; tracebacks through std scrub the toolchain's GOROOT. Planted DRIFT (changed output, unlisted divergence), STALE and UNPINNED fail the gate | — | **−410 s / −631 s** (433 → 23 wall, 659 → 28 CPU, measured; one JVM per program would be 52 / 104); CI −795 s CPU est. (875 → ~80 baseline estimate) | mutation.yml's per-mutant gate gets ~6× cheaper once G6 lands |
| **D2** ✅ | **conformance and typeparam on the new path** (**done** 2026-12-03, lane `m3-d2`): `run_conformance.sh` (and `conformance.yml`) use [backends-newpath.json](../../test/differential/backends-newpath.json), srctest and typeparam run batched (`harness.RunBatch`) with that config as default, `backends-p3.json` deleted; `TypeparamDifferentialTest` replaced by `make test-typeparam` (in `make test`, weekly, `TYPEPARAM_JOBS=2` in CI) over `diffharness typeparam run`. **GOROOT/test** (201 compared): before (v1, CI) 125 match / 76 expected; after **182 match** gc (181 + the timing entry `gc2.go`), 19 expected divergences; `srctest-exclusions.yaml` 76 → 20 entries (56 stale pruned, the rest re-stated and re-signed: BUG-0011/0015/0016/0020/0023/0032/0060/0063/0064/0065/0090; `nilptr.go` backend-specific). `init1.go` depended on the batch JVM's adaptive young generation: `run_conformance.sh` pins `-Xmn512m` (BUG-0025). **GOROOT/test/typeparam** (196 compared): before (v1) 109 match / 87 diverge; after **191 match**, 5 expected (`chans.go` BUG-0016, two compile-only files gc cannot build, two errorcheck files); `typeparam-exclusions.yaml` 11 entries + 7 v1 groups → 6 entries (the cgo file never runs) + one group of the 69 multi-package `.dir` programs the adapter never stages (BUG-0091). Six `test/regression` packages that only needed v1 are now `test/m1r/programs/regress_*.go` (`tls-wrap-hang` stays until M2's `go test`) | D1 | 0 (path-filtered job: conformance 179 s wall at 1 job on the dev host, v1 on CI ~8m16s at 4 jobs) | weekly: `TypeparamDifferentialTest`'s share of the 437 s v1 classes, replaced by `test-typeparam` (140-159 s wall at 1 batch JVM, dev host) |
| **D3** ✅ | **re-point or delete the v1-driven tools** (**done** 2026-11-25, lane `m3-d3`): `test-jit`'s `peguard` on the new path (bundle runner, planted graph-size violation; `pe-check` and `run_pe_check.sh` deleted); `make bench` = `bench-suite` (`test/bench/run.sh` deleted); `fast-run`/`fast-watch` and truffle `run`/`run-sched`/`smoke`/`pin-audit` deleted; fuzz-soak 4a on the new path's generator, v1's fuzz-soak tool deleted; the 76 wave runners, the `run_wave*.sh` and `run_stdlib_gate.sh` deleted, `stdlib-gate.yml` → `make stdlib-gate` with [std-register.tsv](../../test/corpus/std-register.tsv) (BUG-0033); `tools/godebug-diff` on bundles; G6's mutant set in `tools/mutation`, `corpus-exclusions-v1.yaml` deleted | D1 | test-jit ~30 → ~8 s wall (measured 7 s; v1's frontend JSON build gone); `check-repo` +~1 s (mutant-set validation, `test_std_gate.py`) | fuzz-soak 4a's runner time unchanged (deadline-bound), now on the new path; mutation.yml 1056 s wall locally at 1 job (CI: 4 jobs) |
| **D4** ✅ | **the launcher is `graalgo`** (ADR-0017 stage 2 head; **done** 2026-12-04, lane `m3-d4d5`): `make graalgo` ([install.sh](../../internal/toolexec/install.sh)) assembles a development `GRAALGO_HOME` (`out/graalgo`: `bin/graalgo` = [graalgo-launcher](../../internal/toolexec/cmd/graalgo-launcher/), `libexec/compile`, the stub, a link to the runner, the forked `goroot/`, `lib/MANIFEST.sha256`); graalgo-tool's link records the sibling runner when `GRAALGO_RUNNER` is unset. The v1 driver and its `driver`/`vet` packages are deleted (the source of the launcher moves to `cmd/` at ADR-0017 stage 3a). `test-regression` tests through the installation with a planted failure; its last package, `tls-wrap-hang`, is [tls-version-mismatch](../../test/regression/tls-version-mismatch/mismatch_test.go) over `net.Pipe` (the new path links `net` and `crypto/tls`; only sockets wait for M4), which closes G5 and BUG-0053. `test/e2e` builds with `graalgo build` (uuid 8/8); `jvmcds.sh`'s v1 `sync` mode and `infra_setup_graalgo` deleted | G5 (closed) | test-regression 25 s / 59 CPU s → 11 s / 24 CPU s warm (measured, load ~11; 21 s / 60 CPU s with std cold for the installed GOROOT) | – |
| **D5** ✅ | **the shared code is cut loose from v1** (**done** 2026-12-04, lane `m3-d4d5`; RECOVERY "Layering debt"): the language builds bundles and hands other sources to a `GoFrontend` on the class path (v1's `WireFrontend`); `Intrinsics`, the runtime helpers' v1 adapters and v1's panic (`ValuePanic`) are `graalgo.frontend.runtime`; the shared core keeps `PanicException`, `SliceGrowth`, `GoTraceback`; `SchedulerCore` references no v1 type; the 12 tests of §2.2 are retargeted or moved into v1; the runtime/scheduler lists, `java-test-classes`, the pin-audit smoke and `test-goroutine-modes` need no interop classes (v1's slow classes run as `JAVA_SLOW_V1` on `JT_V1_CP`, interop's test classes build in `java-test-classes-interop`); `layering_allowlist.txt` is empty (38 → 0 edges). Fixed on the way: BUG-0140. Left to D6: [toolexec-design §9.1](../arch/toolexec-design.md) (v1-only classes still in `graalgo.runtime`; BUG-0141) | D1 | measured (dev host): test-pin-smoke 181 → 39 CPU s (35 s wall; the baseline predates this lane); test-java-fast 40 CPU s (39); test-m1r +3 programs, about +1 CPU s warm; weekly: `GcDifferentialTest` 13 s on linked programs (v1's took ~41 s on CI), `GodebugBundleTest` +4 s, `BundleOsArgsTest` +6 s | `GcDifferentialTest` retargeted; `GoDebugTest`'s subject is v1's registry (kept, v1), new-path `GodebugTest`/`GodebugBundleTest` |
| **D6** ✅ | **the delete** (**done** 2026-12-04, lane `m3-d6`; [toolexec-design §9.1](../arch/toolexec-design.md#91-m3-delete-inventory-w11)): v1's frontend tree, the interop module, v1's Java and runtime classes in the truffle module, both v1 launchers, the Gate-1 harness, the linkname-diff tool, the assembly inventory, the v1 gates, Makefile targets, tests, corpus artifacts and diffharness modes; the stdlib exclusion-list validation moved into the root `check-repo`; the 21 importing `test/corpus/phase1` programs run in `test-m1r`; fixed on the way: BUG-0170; found: BUG-0171 (coverage left behind below) | G1–G4 (or §5 decision 2), D1–D5 | all baselined gates 655 → 442 s wall / 1104 → 748 CPU s (dev host, load 12–14; [test-profile.md](../dev/test-profile.md)) | `test-java-slow`: v1's classes gone, 5 left, 46 s wall |
| **D7** ✅ | docs (**done** 2026-12-04, lane `m3-d6`): MAP, REPO_STRUCTURE, AGENTS.md §2/§6, the READMEs, test-standards.md, test-profile.md, toolexec-design §9.1 marked done, the bridge inventory removed, bugs.md rows of deleted v1 code closed and the rest re-stated | D6 | 0 | 0 |

**Total per-push saving, D1–D6:** about −550 s wall and −900 s CPU on
the dev host out of `make pre-land`'s ~950 s / ~1700 s (est. ~50 % of the
CPU), and the snapshot-check shard stops being CI's floor (CI −725 s CPU
from D1 alone). Weekly: −437 s of the 608 s full suite, minus what the
replacement typeparam run costs (162 s wall at 1 job, measured).

### D6 coverage left behind

- **BUG-0171** (open): v1's launcher preloaded its classes; under file
  descriptor exhaustion the first lazy class load of the node package's runner
  fails.
- **BUG-0141** (open, WP-GODEBUG): v1's `GODEBUG` registry,
  `schedtrace`/`gctrace` and the unsupported-knob startup failure went with
  `SchedMain` and its tests.
- **GG-0021's linkname diff**: the tool was deleted (its provided set was
  v1's); WP-UPG1 rebuilds it on the intrinsic registry.
- Where v1-hosted tests went:

| v1-hosted tests | Covered by now |
|---|---|
| the Java Go `sync` primitives' tests | died with the classes; the new path runs upstream `sync` (`make test-m1c`, [atomic_contention.go](../../test/m1r/programs/atomic_contention.go)) |
| `PanicRenderingTest` | [test/corpus/lifecycle/](../../test/corpus/lifecycle/README.md) `lc15`, `lc16`, `lc18`; [repanic_pointer.go](../../test/m1a/programs/repanic_pointer.go) |
| `LifecycleTest`'s `Error()`-during-report cases | BUG-0170's programs; `lc27`, `lc28` |
| v1's corpus Java classes | `make test-m1a` (import-free programs), `make test-m1r` (the importing `phase1/` programs) |
| `StackDepthLimitTest`, `CallPathWarmupTest` | [test/m1r/stack.sh](../../test/m1r/stack.sh) (the new path bounds recursion itself) |

## 5. Decisions for the owner

1. **Accept G7 (syscalls `open`/`mmap`/`getgroups`/`kill`/`socket`, `os/exec`
   spawn) as M4-deferred coverage at M3.** v1 passes 3 of those corpus
   programs; the new path's role table and spawn helper are M4 work
   (W8b, GG-0064). Proposed: yes, with reason-coded register entries citing
   the W8b/GG-0064 bug ids.
2. **Gate D6 on G1–G4 closed, or on "≥ v1's pass rate" only.** The pass
   rate is already met (§0); the per-program criterion of toolexec-design
   §8 ("zero regressions vs the v1 baseline per program") is not (35 + 32 + 1 +
   1 programs). Proposed: close G1, G2 and G4 (they are P0 for the north
   star anyway), and accept G3 if finalizers slip, with entries.
3. **test-regression before M2.** Settled: six packages became `package
   main` programs (D2); the seventh waited for M2's `go test` and runs
   through the installed launcher over `net.Pipe` (D4).

## 6. Trivially dead files (proven unused; deleted in D0)

| Path | Evidence |
|---|---|
| `tools/fuzz` (deleted) | no Makefile target, workflow or script calls it; the only reference outside it is a `.gitignore` line (removed with it) |
| the 9 topic `run_differential.sh` of [test/corpus/](../../test/corpus/) (`atomic`, `fastrand`, `iface`, `lifecycle`, `map`, `slice`, `sync`, `timectx`, `traceback`) | `git grep run_differential.sh` outside test/corpus matches only docs; the `.go` programs stay (`test-m1a` reads them) |
| `internal/frontend/tools/probe/main.go` (deleted) | zero references outside docs |

Two tools without a caller were kept at D0: `tools/stdlib-vendor`, and
the linkname diff, deleted at D6 (its provided set was v1's).

## Decisions (coordinator, 2026-11-25)

1. **G7 (syscalls, `net`, `os/exec` spawn) is deferred to M4** and accepted
   as coverage dropped at M3: the affected programs get reason-coded
   `deferred-parity` entries citing their BUG ids, never silent removal.
2. **D6 (the §9.1 delete) is gated on G1–G4 closed**, not on the pass
   rate alone: zero per-program regressions vs v1 except the ones G5 (M2)
   and G7 (M4) own, each listed with its id. D0–D5 may land as soon as
   they are green, in order.
3. **test-regression's 7 packages become `package main` programs now**
   where a package is a self-contained repro (cheap, keeps the coverage on
   the new path before D4); the rest wait for M2's `go test` launcher.

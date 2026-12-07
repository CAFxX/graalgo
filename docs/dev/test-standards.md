# Test standards, coverage baseline and the road to a one-minute run

## Standing orders (owner, 2026-12-04)

1. Branch and line coverage as close to 100% as possible.
2. Tests run in parallel as much as possible.
3. General and property-based whenever possible.
4. Never tautological: every test and gate can be shown to fail.
5. Resource-efficient and fast; the whole test run ideally under 1 minute
   (CI north star: sub-minute,
   [Moab's write-up](https://engineering.moab.com/posts/subminute-ci/):
   shard by recorded duration, initialize once and fork, every check its own
   job, warm caches; paid runners are the owner's decision).
6. Never flaky: wait on conditions, never on a guessed duration.
7. Reshape the implementation when testability needs it.

## How coverage is measured

| Suite | What runs | Metrics | Checked by |
|---|---|---|---|
| `go-unit` | `go test -coverpkg=./...` in [internal/toolexec/](../../internal/toolexec/) | statement, line | `make test-toolexec` (every push) |
| `go-full` | the same, plus the `-cover` binaries its end-to-end tests build and run | statement, line | `coverage-report` |
| `java-full` | the Java unit classes (`test-java-fast`, and `coverage-java-unit` with the slow runtime classes and `GirTests`) plus `test-m1a`, `test-m1w13`, `test-imgcheck`, `test-m1r`, `test-m1c`, `test-m1d`, `test-gotest`, `test-goroutine-modes` under JaCoCo 0.8.16 ([tools/coverage/lib/](../../tools/coverage/lib/LIB.md)) | line, branch | `coverage-report` |

[coverage.py](../../test/lib/coverage.py) is the tool and
[coverage-floors.json](../../test/coverage-floors.json) the per-package
floors. Coverage is not a second run: `make pre-land` and CI run each unit
once, instrumented (`gates.py run --cover`), and that run is the gate's
verdict too; `coverage-report` merges the units' data and checks the floors.
A unit that did not pass, ran other classes, or passed without recording
anything fails the report. The classes that assert on the cost of the code
they run (`JAVA_TIMED` in the [Makefile](../../Makefile)) and the gates that
measure speed or compilation (`test-jit`, `pe-check-m1a`, `test-pin-smoke`)
run uninstrumented. `make coverage` runs the units alone.

- A package below a floor, a measured package without one, and a floor whose
  package is gone fail. Floors only rise: `check_ratchets.py`
  (`make check-repo`) fails on a floor lowered or removed against the git
  base, or on a wider margin, without a new `reason` entry. Planted
  violations: [test_coverage.py](../../test/lib/test_coverage.py).
- Raise floors: `python3 test/lib/coverage.py record <suite> <measured.json>`
  (`go-unit`: the `go-unit.json` that `test-toolexec` leaves in the module's
  scratch directory; the others: `go-full.json` and `java-full.json` in
  `.tmp/coverage/`). Java floors keep a margin of max(0.5
  points, 3 lines or branches) for what concurrent code may or may not reach;
  Go floors 0.2 points.
- Java scope: every class of the truffle module's build, which compiles the
  GIR sources. JaCoCo drops Truffle DSL output (`@GeneratedBy`).
- Go measures basic blocks, not branches: the false edge of an `if` without
  `else` has no counter. A branch tool for Go is an open item.
- A runner JVM ends with `Runtime.halt`, which skips the agent's exit hook:
  `graalgo.sched.ProcessHalt` dumps first when
  `-Dgraalgo.coverage.dump=true`.

## Baseline (2026-12-04, dev host, base 8e9a7367)

| Suite | Total |
|---|---|
| `go-unit` | statements 84.0% (1431 of 8933 missed) |
| `go-full` | statements 88.0% (1071 missed); the `graalgo-tool` command 0 → 80.6%, `graalgo-launcher` 0 → 71.4% |
| Java unit tests alone | line 27.9%, branch 20.7% |
| `java-full` | line 84.5% (2690 of 17328 missed), branch 75.2% (2459 of 9922) |

After M3 deleted v1 (m3-plan D6, 2026-12-04, load 12–14) Java coverage
measures every class of the Truffle module: `java-full` line 87.4% (2096
missed of 16591), branch 78.7% (2010 of 9432); `go-full` unchanged at
statements 88.0%.

`snapshot-check` is not in `java-full`: it added 0.2 points of lines and of
branches for 35 s. Instrumenting the gates' own graalgo-tool added 0.1
points of Go statements and a cold standard-library compile: not done.

### Lowest-covered important packages (ranked by what is missed)

| # | Package (floor suite) | line / branch or stmt | Largest holes (lines, branches missed) | Next step |
|---|---|---|---|---|
| 1 | `graalgo.runtime` | 73.7 / 51.4 | `GoFloatFmt` | property-test float formatting against gc |
| 2 | `graalgo.go.intrinsics` | 77.9 / 66.1 | `IntrinsicTable` (329, 64), `ReflectIntrinsics` (107, 114), `AtomicIntrinsics` (53, 54) | a registry-driven differential (property 3) |
| 3 | `graalgo-toolexec/girinterp` | stmt 86.2 | 311 statements | property 1 |
| 4 | `graalgo-toolexec/ir` | stmt 87.4 | 239 statements (error paths of the codec) | property 2 plus malformed vectors per error |
| 4 | `graalgo.sched` | 84.2 / 73.2 | `SchedulerCore` (139, 137) | property 7 |
| 6 | `graalgo.go.runtime` | 89.1 / 75.5 | `Unsafe` (96, 203) | property 4 |
| 6 | `graalgo.syscall` | 77.9 / 57.7 | `Poller` (71, 50) | property 9 |
| 8 | `graalgo.language` | 77.1 / 60.0 | `GoContext` | embedding tests of context close/cancel |
| 9 | `graalgo.gir` | 90.5 / 86.3 | `Gir` (183, 116) | property 2 |
| 10 | `graalgo.go.nodes`, `graalgo.go.build` | 95.2 / 83.5, 95.8 / 90.6 | `NodeFactory` (90, 167), `Arith` (51, 63) | property 1 on the JVM side |

`graalgo.sched.audit` (21.1 / 20.6) is the pin-audit tool: its `main` runs
only in `test-pin-smoke`, which is not a coverage gate.

Also 0%: the commands `girstat`, `graalgo-goroot` (run only by gate scripts)
and `graalgo-stub` (execs away before the counters are written). Either move
their logic into tested packages or delete the tool.

## Property-test candidates

Each: a printed or fixed seed, many cases per process, `t.Parallel` or one
JVM, an oracle that is not the code under test.

1. **Emitter**: generated programs ([test/fuzz/gen.py](../../test/fuzz/gen.py),
   or a Go generator in-process): gc's output = the reference interpreter's
   ([girinterp/](../../internal/toolexec/girinterp/)) on the emitted GIR;
   the validator accepts all of it. JVM-free.
2. **GIR codecs**: random documents: decode(encode(x)) = x in Go; Go bytes
   re-encode identically in Java; every truncation or bit flip is rejected
   or re-encodes identically.
3. **Intrinsics**: a program generated from
   [registry.txt](../../internal/toolexec/intrinsics/registry.txt) calls each
   pure intrinsic (math, bits, atomics, bytealg, crc) on random and edge
   arguments, compared with gc. A registry row without cases fails.
4. **`unsafe`**: random type layouts and load/store sequences against a byte
   array model (extends [test/m1w13/gen.py](../../test/m1w13/gen.py)).
5. **Maps**: random operation sequences against a model, with NaN and ±0
   keys and the iteration rules under mutation (`KeyOpsTest` already does
   keys).
6. **Strings**: `[]byte`/`[]rune`/`range` over random bytes, invalid UTF-8
   included, against gc.
7. **Scheduler**: random spawn/park/unpark/GOMAXPROCS scripts with invariant
   checks, on stepped run queues (`PQueueTest` models the rings and the
   pick order) and an injectable clock (reshape
   `SchedulerCore` and the timer heap): deterministic and without sleeps.
8. **Channels and select**: random histories checked against a sequential
   channel model (each value received once, per-sender order, close rules).
9. **Poller and syscall executor**: random readiness and close orders over
   pipes.

## Flakes

Fixed with this document (each was a guessed duration):
`test/gotest/mod/calc/stack_test.go` (waits for the parked goroutine),
`LifecycleTest.testGomaxprocsChangesCap` and two unpark-before-park tests of
`SchedulerCoreTest` (condition waits; the latter now also assert the unpark
was stashed, which a stalled test thread could silently skip),
[test/m1r/batch.sh](../../test/m1r/batch.sh)'s crash killer (waited a fixed
60 s), `test/gotest/run.sh`'s panic case (shared the 2 s `-timeout` of the
hang case), `CarriersTest`'s two terminate budgets (`< 1 s`, `< 2 s`: terminate
now runs with an hour's deadline and "it returned" is the awaited condition).

Remaining, ranked:

| # | Where | Mechanism | Fix |
|---|---|---|---|
| 1 | dev host ([bugs.md](bugs.md) BUG-0012) | memory corruption under load, any gate | host fix; cap load |
| 2 | `graalgo/launcher/CancelProbe.java` (`test-goroutine-modes`), `test/m1r/cancel/probe.go` | sleeps "to let readers enter read" can pass vacuously; the close/exit budgets are still wall-clock (5 s against a 10 s teardown deadline, BUG-0320) | wait on thread state; assert that teardown never waited out its deadline |
| 3 | BUG-0105 | carrier close race, seen once | join carriers that left before `stop()` |
| 4 | `JfrParkCostTest` | CPU-time ratio | min of rounds on both sides, re-run its planted fault |
| 5 | [test/fuzz/run.py](../../test/fuzz/run.py) (nightly) | a 60 s timeout is a finding | rerun alone at 2x; label slow or hang |
| 6 | `GcTortureTest`, `TimerTest` | 18 s of sleep literals (also the biggest sleep cost, in `test-pin-smoke`) | wait for parked/exited state; fake clock (property 7) |

`make coverage` runs the gates slower than they run plain: a program that
fails only there is still a failure, and a wall-clock assumption to remove.

## What coverage costs

| Measurement (dev host, load 11–14) | plain | with coverage |
|---|---|---|
| `internal/toolexec` tests, `-count=1` | 19.2 s wall, 139 s CPU | `-coverpkg=./...`: 19.0 s, 138 s |
| Java unit classes of `java-full` (217 tests, with v1's) | 34.4 s, 19 s user | JaCoCo: 35.1 s, 22 s |
| the eight differential gates of `java-full` | their own run on every push | 321 s wall, one gate at a time |
| `make coverage` | — | about 6 min at `COVERAGE_JOBS=1` |
| `test-conformance` (`CONFORMANCE_JOBS=1`; not in `java-full`) | 179 s wall ([test-profile.md](test-profile.md)) | 282 s wall, 382 s CPU |

So `go-unit` is checked inside `test-toolexec` at no cost, and everything
else is its own CI job (`coverage` in
[ci.yml](../../.github/workflows/ci.yml)) with uninstrumented shards beside
it. `make pre-land` runs it too, so a landing cannot turn that job red.

Per gate, what only it reaches (lines / branches): `test-m1r` 766 / 353,
`test-m1d` 268 / 117, `test-m1a` 195 / 153, `test-m1w13` 85 / 80, `test-m1c`
81 / 22, `test-gotest` 67 / 42, `test-goroutine-modes` 48 / 57 (most of the
thread-mode scheduler), `test-imgcheck` 22 / 71; the unit tests 1377 / 596.

Conformance (GOROOT/test vs gc) would add about 85 lines and 80 branches
outside `graalgo.syscall` (0.5 and 0.8 points) for 282 s: not in
`java-full`. Its programs that alone reach something are the cheaper thing to
move: into the `test/m1*` programs, or into a coverage shard once programs
are sharded (step 3 below).

## CI: from 3.6–7.7 minutes to under one

Measured on `master`: push to verdict 3 m 40 s when runners are free (run
47292676079: shard jobs 144–216 s), 7 m 43 s with a 4 minute queue (run
47323008889). Each job pays 55–75 s before and after its gates (checkout with
full history 7–10 s, JDK 10–15 s, Go 8–12 s, cache restore and save 6–30 s,
`generate`/`build`/`java-test-classes` 15–22 s). The gates summed to 760 s of
wall at 2 per runner (v1's still among them): `test-pin-smoke` 127 s, `check` 100, `test-p3frontend`
85, `test-m1a` 84, `test-goroutine-modes` 70, `test-regression` 43,
`test-m1r` 42, `pe-check-m1a` 36, `snapshot-check` 36, `test-toolexec` 33,
`test-java-fast` 32.

Warm runs 47511053032 and 47521427226 (2026-12-05, the first with v1 gone):
shard jobs 103-156 s (their gates 108-186 s of wall summed, two at a time, plus
45-60 s of setup) and `coverage` 350 s, the critical path: `go` 35 s, Java
unit 35 s, the eight gates 231 s at `COVERAGE_JOBS=2`. The baseline numbers
the shards were split by were stale estimates from before v1's deletion
(shard 3: 107 s, shard 4: 156 s); `test/duration-baseline-ci.json` is
re-recorded from these runs (max of the two per gate), which splits the same
gates into four shards of equal predicted wall.

Since 2026-12-06 the coverage job is `coverage-collect` (six parallel parts
of [coverage_run.sh](../../test/lib/coverage_run.sh) `collect UNIT...`: Java
unit tests with the three small gates, the Go tests with `test-m1d`, and
`test-m1a`, `test-gotest`, `test-goroutine-modes`, `test-m1r` alone) and a
merge job (`report`: the parts' raw data over the one set of classes they all
ran, a digest-checked pair; no toolchain). Estimated critical path: part
~50 s of setup plus its longest gate (60-90 s) plus the merge ~35 s, about
150-170 s, from 350 s; to be measured on the first run after landing. The
union of the parts' units is checked against the script's list by
[test_coverage.py](../../test/lib/test_coverage.py) (`CiParts`), the parts'
completeness and class digest by `coverage.py complete` in the merge. The
path-filtered
[conformance.yml](../../.github/workflows/conformance.yml) job takes 224 s
(`generate build` 25 s, the differential 167 s) beside them, and
`make pre-land` runs it when the change touches its paths.

Expected longest job (estimates, in order of work):

| Step | Change | Expected longest job |
|---|---|---|
| 0 | today | 224 s (conformance), shards 216 s |
| 1 | M3 deleted v1 (done 2026-12-04): measured on the dev host, the per-push gates went from 655 to 442 s of wall ([test-profile.md](test-profile.md)); not yet on a runner | ~165 s |
| 2 | overhead: a prebuilt image with JDK and Go, a shallow checkout plus the base commit, build outputs restored from a source-keyed cache, caches saved by one job | ~130 s (overhead ~25 s) |
| 3 | split by recorded duration into 16–20 jobs: `test-pin-smoke` by class over 4 processes, `check` into its sub-gates, `test-m1a`, `test-goroutine-modes` and conformance (4 shards of about 45 s) by program shard (`gates.py --shard` learns sub-gate units) | ~75 s |
| 4 | initialize once: one runner JVM for all differential programs of a job running contexts in parallel, a shared polyglot engine, a cached JDK AOT cache | ~55 s |
| 5 | sleeps out of `test-pin-smoke` (property 7); coverage collected by the same program shards, merged and checked by one short job (parts and merge job exist since 2026-12-06; the parts still re-run their gates, a gate per part) | ~50 s |
| 6 | queue time: only paid or larger runners remove it — **owner decides** | — |

Rules for every step: no assertion is weakened, no gate leaves the merge
path, and [test-profile.md](test-profile.md)'s ratchet records the gain.

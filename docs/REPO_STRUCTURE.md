# Repository structure

> **Looking for where to make a change? Start at [MAP.md](MAP.md)** (task →
> place, data flow, names). This file is the full annotated tree.

graalgo is organized by **function**, not by research phase. New code never
gets a phase name; the remaining phase-named paths are the
[test/corpus/phase1/](../test/corpus/phase1/) and
[test/corpus/phase2/](../test/corpus/phase2/) corpora. What graalgo is and how
to run it lives in [README.md](../README.md); how agents work in this repo
lives in [AGENTS.md](../AGENTS.md). This document is the map of where things
live and why, plus the [old → new mapping](#old--new-mapping) for contributors
from the research era.

Related: [Makefile](../Makefile) (root build entry point),
[.github/workflows/](../.github/workflows/) (CI; their shared step that
restores and fetches the pinned jars is
[.github/actions/jars/](../.github/actions/jars/action.yml)).

## Directory tree

- [README.md](../README.md) — what graalgo is, quickstart (drop-in `go` via
  `alias go=graalgo`).
- [AGENTS.md](../AGENTS.md) — operating manual for agents working in this
  repo.
- [Makefile](../Makefile) — root build entry point. `make all` regenerates
  all generated artifacts and runs the per-push suite; CI then runs
  `git diff --exit-code` — drift fails the build.
- [internal/](../internal/) — private implementation. Nothing outside the
  module imports it (Go `internal` convention); everything user-facing flows
  through the launcher
  ([internal/toolexec/cmd/graalgo-launcher/](../internal/toolexec/cmd/graalgo-launcher/)),
  which `make graalgo` installs ([toolexec/install.sh](../internal/toolexec/install.sh)).
  - [toolexec/](../internal/toolexec/) — separate module (own `go.mod`):
    the compiler side, the `-toolexec` wrapper of the per-package
    compile/link path ([toolexec-design.md](arch/toolexec-design.md)). [cmd/graalgo-tool/](../internal/toolexec/cmd/graalgo-tool/)
    is the wrapper `go build -toolexec` runs (shadow gc compile + IR archive
    member, link to stub + bundle, `-V=full` identity, response files,
    `-chain`); [cmd/graalgo-launcher/](../internal/toolexec/cmd/graalgo-launcher/)
    is the thin `graalgo` launcher that execs stock `go` with graalgo-tool
    injected (`alias go=graalgo`, SPEC GG-0011);
    [cmd/graalgo-stub/](../internal/toolexec/cmd/graalgo-stub/) is the
    launcher stub prepended to linked programs;
    [argv/](../internal/toolexec/argv/) holds response files, cmd/go's
    quoted fields and the graalgo-tool command line;
    [launcher/](../internal/toolexec/launcher/) composes the launcher's
    environment and argv; [release/](../internal/toolexec/release/) names
    the tracked Go release;
    [ir/](../internal/toolexec/ir/) is the GIR container: the schema
    ([schema.txt](../internal/toolexec/ir/schema.txt)), its generator
    ([schema/](../internal/toolexec/ir/schema/), [gen/](../internal/toolexec/ir/gen/)),
    the generated Go codec, canonical type keys, golden and malformed
    vectors ([testdata/](../internal/toolexec/ir/testdata/));
    [emit/](../internal/toolexec/emit/) lowers go/types-checked packages to
    GIR; [girinterp/](../internal/toolexec/girinterp/) is a test-only
    reference interpreter of GIR with the differential harness against gc
    (its programs in [testdata/progs/](../internal/toolexec/girinterp/testdata/progs/))
    and the emitter mutation test;
    [cmd/girstat/](../internal/toolexec/cmd/girstat/) measures emitter
    coverage and GIR size/speed over std;
    [archive/](../internal/toolexec/archive/) reads/extends gc package
    archives; [bundle/](../internal/toolexec/bundle/) is the program-bundle
    format (with the link's resolution table);
    [fork/](../internal/toolexec/fork/) applies the standard-library fork
    of [stdlib/](../stdlib/) to an upstream GOROOT (validation, strict
    patch application, `-overlay` file, assembled GOROOT, fork-size audit)
    and [cmd/graalgo-goroot/](../internal/toolexec/cmd/graalgo-goroot/) is
    its command (`make goroot`);
    [intrinsics/](../internal/toolexec/intrinsics/) is the intrinsic
    registry — [registry.txt](../internal/toolexec/intrinsics/registry.txt)
    is the single source of truth, from which
    [gen/](../internal/toolexec/intrinsics/gen/) generates the backend's
    Java dispatch table; [syscalls/](../internal/toolexec/syscalls/) is the
    syscall role table of the executor —
    [table.txt](../internal/toolexec/syscalls/table.txt), the generated Java
    table, and the R15 gate that checks every entry against the roles
    derived from the standard library's own call sites (`Scan`, `Check`);
    [link/](../internal/toolexec/link/) is link-time
    symbol resolution and reachability (toolexec-design §5.3) and the
    link's `-X` settings (§3.6).
    Tested by `make test-toolexec`.
  - [backend/](../internal/backend/) — GIR → Truffle nodes and the Go runtime
    on the JVM. Java modules with their own `Makefile` (plain `javac`,
    `-Werror`); root `make build` builds truffle, which compiles the GIR codec
    sources with it.
    - [truffle/](../internal/backend/truffle/) — the core module, under
      [src/main/java/](../internal/backend/truffle/src/main/java/): the node
      package [graalgo/go/](../internal/backend/truffle/src/main/java/graalgo/go/),
      the syscall executor, the runtime (`graalgo.runtime` channels, select,
      timers, panics; `graalgo.sched` scheduler; `graalgo.safepoint`;
      `graalgo.jfr`), the Truffle language registration
      [graalgo.language](../internal/backend/truffle/src/main/java/graalgo/language/)
      (`GoLanguage`, id `go`; `GoContext`) and the runners
      [graalgo.launcher](../internal/backend/truffle/src/main/java/graalgo/launcher/README.md)
      (truffle-design TR-1). Nodes and runtime call each other, so they compile
      in one javac round. Two test-class registries: `graalgo.test.Runner`
      (language, node package, linked-program tests over
      `graalgo.test.Bundles`) and `graalgo.sched.SchedTestRunner`
      (scheduler/runtime: also the pin-audit smoke's suite);
      [src/scenario/java/](../internal/backend/truffle/src/scenario/java/graalgo/scenario/ScenarioLanguage.java)
      holds the test-only guest language `scenario` (ADR-0026 §8), compiled
      into the test classes with the whole DSL processor;
      `make test-java-fast`/`test-java-slow`/`test` run their classes (the
      module Makefile has no `test` target). The Truffle jars are pinned in
      [lib/](../internal/backend/truffle/lib/) and fetched there
      (gitignored) by the build, the guest languages' (GraalJS) in
      [lib/guest/js/](../internal/backend/truffle/lib/guest/js/MAVEN.txt),
      on a program's class path only by its `polyglot` capability; the runner script
      [graalgo-bundle-run](../internal/backend/graalgo-bundle-run) sits
      alongside.
      The node package (toolexec W4, decision D12):
      [loader/](../internal/backend/truffle/src/main/java/graalgo/go/loader/)
      (bundle, package and lazily decoded function units, generic
      instantiation),
      [intrinsics/](../internal/backend/truffle/src/main/java/graalgo/go/intrinsics/)
      (the Java implementations of registered Go symbols and the generated
      dispatch table `IntrinsicTable.java`),
      [types/](../internal/backend/truffle/src/main/java/graalgo/go/types/)
      (type descriptors interned by canonical key, flat layouts, method
      sets, lazy itabs),
      [values/](../internal/backend/truffle/src/main/java/graalgo/go/values/)
      (the flat value model of SPEC §3.4: `Flat`, `Ptr`, `Slice`, `GoMap`,
      `Iface`, `Closure`),
      [nodes/](../internal/backend/truffle/src/main/java/graalgo/go/nodes/)
      (typed node families, memory locations, DSL arithmetic, calls with
      inline caches, open-coded defers, the map-key hash/`==` nodes of
      `MapKeys`),
      [build/](../internal/backend/truffle/src/main/java/graalgo/go/build/)
      (the node factory over decoded GIR) and
      [runtime/](../internal/backend/truffle/src/main/java/graalgo/go/runtime/)
      (panics, goroutine state, the adapter onto the scheduler, the pointer
      model's `Unsafe` and its conversion plans `PtrConv`);
      [graalgo/syscall/](../internal/backend/truffle/src/main/java/graalgo/syscall/)
      is the syscall executor (Panama downcalls to libc `syscall(2)` through
      the generated role table; the only package the off-heap gate allows to
      use `java.lang.foreign`);
      [graalgo/interop/](../internal/backend/truffle/src/main/java/graalgo/interop/)
      is what a polyglot host sees of a Go library (`go.RunMain=false`,
      ADR-0025 S2: the module and package objects, the typed value views,
      the conversions both ways, the guest exceptions) and the runtime of
      Go calling out (`Foreign`: ADR-0026's handles, bracket, classification
      and func adapter; `Crossing`: what a callback's panic, Goexit or error
      left for its bracket; `Guest`, `GuestLock`, `Guests`: guest contexts,
      their owner lock and close protocol, a run's open guests); the scheduler's half of the bracket is
      `SchedulerCore.enterForeign` and the monitor that retakes a P,
      `graalgo.sched.Sysmon`. `GoLanguage`
      parses a linked bundle (`application/x-graalgo-bundle`) with the node
      package; the runner of linked executables is
      [graalgo-bundle-run](../internal/backend/graalgo-bundle-run)
      (`graalgo.launcher.BundleMain`). Design notes:
      [truffle-design.md §15](arch/truffle-design.md).
      [src/test/java/graalgo/conventions/](../internal/backend/truffle/src/test/java/graalgo/conventions/)
      is the class-file checker of the Truffle coding conventions
      (`NodeConventionsTest`, its planted-violation `fixtures/` and the
      shrink-only `allowlist.txt`; [truffle-design.md §16](arch/truffle-design.md)).
    - [gir/](../internal/backend/gir/) — the Java GIR decoder/encoder
      (JDK-only, own [Makefile](../internal/backend/gir/Makefile));
      `Gir.java`/`GirCodec.java`/`GirLocals.java` (the visitor of every
      local reference in a subtree) are generated from
      [schema.txt](../internal/toolexec/ir/schema.txt). Tested by
      `make test-gir`. Its sources are also compiled into the truffle
      module, whose bundle loader (`graalgo.go.loader`) consumes them.
    - [fast-cycle/](../internal/backend/fast-cycle/) — fast debug cycle:
      [FastCycleDaemon.java](../internal/backend/fast-cycle/FastCycleDaemon.java)
      plus the [`fast-cycle`](../internal/backend/fast-cycle/fast-cycle)
      wrapper script; wired into the root Makefile `fast-*` targets
      (`fast-build`, `fast-test`). See
      [README.md](../internal/backend/fast-cycle/README.md).
- [stdlib/](../stdlib/) — Go standard library support: graalgo compiles
  upstream's std source; only what must differ lives here.
  - [fork/](../stdlib/fork/) — the *replaced* packages
    (toolexec-design D8, §5.1): one complete directory per import
    path, taking the place of upstream's.
    [fork/runtime/](../stdlib/fork/runtime/) is the facade `runtime`
    (upstream's exported API, declarations and documentation upstream's,
    functions without bodies resolved by the intrinsic registry, plus the
    plain-Go linkname providers: coroutines, legacy random generators,
    `runtime/debug` and `runtime/trace` hooks); [fork/runtime/race/](../stdlib/fork/runtime/race/)
    is the empty package a `GRAALGO_RACE=ignore` build links;
    [fork/internal/runtime/maps/](../stdlib/fork/internal/runtime/maps/) is
    the facade of the Swiss-table package (reflect's map iterator over the
    backend's map object).
  - [patches/](../stdlib/patches/) — minimal diffs against upstream
    [go/](https://go.dev/dl/) sources, as
    `patches/<import path>/<file>.patch`:
    [patches/reflect/](../stdlib/patches/reflect/) (the call path and the
    type constructors, which gc's ABI frames, itabs and self-made
    descriptors cannot serve; toolexec-design §13),
    [patches/internal/abi/](../stdlib/patches/internal/abi/) (the body of a
    generic compiler intrinsic),
    [patches/os/](../stdlib/patches/os/) (`os.Executable` answers the linked
    executable, not the JVM that `/proc/self/exe` names) and
    [patches/syscall/](../stdlib/patches/syscall/) (the fork half of
    `forkAndExecInChild1`, replaced by one `posix_spawn`, GG-0064).
  - [add/](../stdlib/add/) — *added* packages, graalgo's own std packages
    that must not exist upstream:
    [add/graalgo/polyglot/](../stdlib/add/graalgo/polyglot/) and
    [add/graalgo/java/](../stdlib/add/graalgo/java/), Go calling out
    (ADR-0026; their body-less functions are registry intrinsics, their
    tests run in `make test-regression`). Which
    packages are replaced, patched or added is exactly
    what these directories contain: no tool has a package list, and
    [internal/toolexec/fork/](../internal/toolexec/fork/) refuses a fork
    that does not apply exactly to the tracked release.
- [examples/](../examples/README.md) — one self-contained, runnable demo per
  feature (its own `go.mod`, a README with the command and the expected
  output): drop-in `go run`/`build`/`test`, concurrency, generics, the
  standard library, a Java host running a Go program or calling into it,
  and a Go program embedding JavaScript (`graalgo-only`: gc only builds its
  `!graalgo` twin); a feature that cannot be shown yet is a README-only
  `(planned)` directory naming its bug rows. Gated by
  `make test-examples` ([test/examples/](../test/examples/run.sh)) and,
  structurally, by `make check`
  ([check_examples.py](../.github/scripts/check_examples.py)).
- [test/](../test/) — organized by what each suite proves, not by which phase
  wrote it.
  - [corpus/](../test/corpus/) — differential corpus programs (moved here
    from `phases/phase3/corpus/`, 2026-10-13).
    `phase1/`, `phase2/` (language and scheduler corpora) and topic corpora (`atomic/`, `iface/`, `map/`,
    `slice/`, `sync/`, `timectx/`, `traceback/`, `fastrand/`). Every
    program that imports a package runs in `make stdlib-gate`
    (manual [stdlib-gate.yml](../.github/workflows/stdlib-gate.yml)):
    test/m1r's runner against gc, judged by
    [std_gate.py](../test/corpus/std_gate.py) (tested by
    [test_std_gate.py](../test/corpus/test_std_gate.py)) against the
    reviewed register [std-register.tsv](../test/corpus/std-register.tsv)
    (BUG-0033); `make test-m1r` runs the importing programs of
    `phase1/` per push.
    - [lifecycle/](../test/corpus/lifecycle/) — program lifecycle and
      panic model vs gc (exit on main return, fatal goroutine panics,
      deadlock detection, panic chains, runtime error values, GOMAXPROCS,
      slot-releasing pipe reads); its import-free programs run in
      `make test-m1a`.
  - [differential/](../test/differential/) — the differential harness: run
    each corpus program under graalgo and under `gc`, byte-compare outputs.
    `make snapshot-check` runs the corpus
    ([backends-newpath.json](../test/differential/backends-newpath.json):
    [newpath.sh](../test/differential/newpath.sh) sets up graalgo-tool and
    the fork, [newpath_build.sh](../test/differential/newpath_build.sh)
    builds each program, the built ones run batched in one JVM).
    Moved here from `tools/diffharness/` (2026-10-13). Reviewed,
    reason-coded expected divergences (SPEC §5.6):
    [corpus-exclusions.yaml](../test/differential/corpus-exclusions.yaml)
    (corpus) and
    [srctest-exclusions.yaml](../test/differential/srctest-exclusions.yaml)
    (GOROOT/test, layer 2); listed tests still run and fail when stale.
    Layout: [cmd/diffharness/](../test/differential/cmd/diffharness/) (the
    CLI: `snapshot`, `srctest`, `typeparam` modes),
    [internal/](../test/differential/internal/) (`harness`, `srctest`,
    `typeparam`, `mutate` packages),
    [fuzz/](../test/differential/fuzz/) (native `testing.F` differential
    fuzzing + replay), [testdata/](../test/differential/testdata/) (harness
    self-test fixtures), [corpus/](../test/differential/corpus/) (the
    snapshot corpus).
  - [lib/](../test/lib/) — [infra.sh](../test/lib/infra.sh), the shared
    exit-code contract of the shell differential runners (0 pass,
    1 divergence, 2 usage, 3 infrastructure error);
    [toolexec.sh](../test/lib/toolexec.sh) builds graalgo-tool, the stub
    and the standard-library fork overlay for the differential runners
    ([javabundle.sh](../test/lib/javabundle.sh) links programs for the
    Java tests that run them: `graalgo.test.Bundles`); [gcoracle.sh](../test/lib/gcoracle.sh) replays their gc leg from
    a content-addressed cache; [jvmcds.sh](../test/lib/jvmcds.sh) gives
    their runner JVMs a class-data-sharing archive;
    [normalize.py](../test/lib/normalize.py) is their stderr normalizer
    (goroutine ids, frame lines, addresses; moved from the lifecycle corpus
    by ADR-0017 stage 1);
    [batchrun.sh](../test/lib/batchrun.sh) runs their graalgo legs in one
    JVM, a fresh context per program (`graalgo-bundle-run --batch`,
    `graalgo.launcher.BundleBatchMain`; a program that kills the JVM and
    every later one rerun in their own processes);
    [gates.py](../test/lib/gates.py) runs the gates timed (`make
    test-times`, `make pre-land`, CI) and ratchets their CPU time against
    [duration-baseline.json](../test/duration-baseline.json) (CI's:
    [duration-baseline-ci.json](../test/duration-baseline-ci.json))
    ([test-profile.md](dev/test-profile.md));
    [coverage.py](../test/lib/coverage.py) names the coverage units
    gates.py instruments, merges what they leave and ratchets it per package
    against
    [coverage-floors.json](../test/coverage-floors.json)
    ([test-standards.md](dev/test-standards.md));
    [pathfilter.py](../test/lib/pathfilter.py) runs a gate only when the
    change touches the paths a CI workflow is filtered on (`make
    test-conformance-affected`, in `make pre-land`); `test_*.py` are their
    self-tests, and [test_java_stamps.py](../test/lib/test_java_stamps.py)
    that of the Java modules' make stamps (`make check`).
  - [m1r/](../test/m1r/) — the differential gate of the standard library
    through the `-toolexec` path (`make test-m1r`, ~20 s, per-push in `make all`):
    [run.sh](../test/m1r/run.sh) builds each program of
    [programs/](../test/m1r/programs/) against graalgo's fork with
    `go build -toolexec graalgo-tool`, runs it on the node package and
    compares stdout, normalized stderr and exit status with gc (in the
    default carrier goroutine mode; `spawn_parked.go` keeps 20,000
    goroutines parked at once, functional output only);
    [stack.sh](../test/m1r/stack.sh) runs
    [stack/probe.go](../test/m1r/stack/probe.go) (a deep recursion that parks
    succeeds interpreted; runaway recursion dies as in gc; BUG-0130);
    [cancel.sh](../test/m1r/cancel.sh) builds
    [cancel/probe.go](../test/m1r/cancel/probe.go) and cancels it from the
    embedder (`Context.close(true)` with goroutines blocked everywhere,
    system calls included; thread-local action reach; `os.Exit` and panic
    as Truffle hard exits; both goroutine modes, ADR-0019; run by `make
    test-goroutine-modes`); [tools.sh](../test/m1r/tools.sh) builds
    [tools/probe.go](../test/m1r/tools/probe.go) and runs Truffle tools on it
    (an `ExecutionListener` on statements and roots in both goroutine modes,
    a collecting `CPUSampler`: Go names and file:line, both modes;
    ADR-0020; run by `make test-goroutine-modes`);
    [hostprobe.sh](../test/m1r/hostprobe.sh) is the shared build-and-JVM half
    of the Java probe scripts (cancel.sh, leak.sh and the three below);
    [env.sh](../test/m1r/env.sh) embeds
    [env/probe.go](../test/m1r/env/probe.go) under three environment policies
    (BUG-0202; `make test-m1r`);
    [stdio.sh](../test/m1r/stdio.sh) runs
    [stdio/probe.go](../test/m1r/stdio/probe.go) with the context's streams as
    its standard descriptors (ADR-0025 S1, BUG-0240; `make test-m1r`);
    [interop.sh](../test/m1r/interop.sh) loads
    [interop/lib.go](../test/m1r/interop/lib.go) as a library and calls into
    it from Java (ADR-0025 S2, BUG-0241; `make test-m1r`), and in the same
    JVM `PolyglotProbe` has the library call out under the embedder's
    policies and run its guest suite over the scenario language and over
    GraalJS (its real-JS leg: a JVM without the GraalJS jars fails; `make
    build` fetches them) in both goroutine modes (ADR-0026), and [interop/plain.go](../test/m1r/interop/plain.go),
    a library without `graalgo/polyglot`, refuses a host value with no Go type;
    [leak.sh](../test/m1r/leak.sh) runs
    [leak/cycle.go](../test/m1r/leak/cycle.go) in successive contexts of one
    JVM and fails on a leaked thread or live-heap growth (BUG-0052; same
    target); [batch.sh](../test/m1r/batch.sh) plants the batch runner's
    hazards ([batch/](../test/m1r/batch/): a leaked goroutine, a hang, a
    hard exit, a JVM-killing raw exit, a divergence) and checks each
    program still gets its own process's verdict (same target).
  - [m1c/](../test/m1c/) — the M1c gate (`make test-m1c`, ~15 s, per-push in `make all`):
    `sync`'s semaphores and notify lists, `internal/bytealg`, `time` and the
    syscall executor, with [run.sh](../test/m1c/run.sh) following the m1r
    conventions; [programs/](../test/m1c/programs/) marked
    `//m1c:requires <probe>` are PENDING until the program of that name in
    [probes/](../test/m1c/probes/) matches gc (another lane's piece landed);
    its mutants are the `M1C-*` entries of
    [tools/mutation/mutants.json](../tools/mutation/mutants.json) (nightly
    `make mutation`).
  - [m1d/](../test/m1d/) — the M1d gate (`make test-m1d`, ~27 s, per-push in `make all`):
    hello world and a verb matrix with the real `fmt`, `os` over
    `internal/poll` and the syscall role table, the reflect probe, and the
    packages on top (`encoding/json`, `regexp`, `text/template`, …); since M4
    also `net` (`net_sockets`, `net_deadline`, `net_http` with TLS and HTTP/2),
    `os/exec` (`exec_process`), raw syscalls (`sys_basic`) and `os/signal`
    (`sys_signal`); [slow/](../test/m1d/slow/) holds the programs too
    CPU-heavy for the per-push gate (`net_tls`: a TLS + HTTP/2 round trip;
    `make test-m1d-slow`, weekly in `make test`);
    [run.sh](../test/m1d/run.sh) follows the m1r conventions and reads
    `// args:`, `// env:` and `// stdin:` directives of a program;
    its mutants are the `M1D-*` entries of
    [tools/mutation/mutants.json](../tools/mutation/mutants.json) (nightly
    `make mutation`).
  - [gotest/](../test/gotest/) — the M2 gate (`make test-gotest`, per-push in
    `make all`): `go test` through graalgo-tool against gc on the module
    [mod/](../test/gotest/mod/) — `-json`, a panic and a `-timeout` dump,
    result caching, many `-test.*` flag sets of the test binaries in one JVM,
    and a planted divergence the gate must report;
    [run.sh](../test/gotest/run.sh), normalized by
    [norm.py](../test/gotest/norm.py) ([its tests](../test/gotest/test_norm.py)).
    [std.sh](../test/gotest/std.sh) runs std's own tests the same way over
    [std.txt](../test/gotest/std.txt) (`make test-gotest-std`, weekly with
    `make test`), each excluded test failing as its line pins
    ([std_excl.py](../test/gotest/std_excl.py),
    [its tests](../test/gotest/test_std_excl.py)).
  - [fuzz/](../test/fuzz/) — the differential fuzzer
    (`make fuzz-newpath N= SEED=`, nightly
    [fuzz-newpath.yml](../.github/workflows/fuzz-newpath.yml), not per-push):
    [run.py](../test/fuzz/run.py) builds each program with gc and through
    graalgo-tool ([setup.sh](../test/fuzz/setup.sh)), classifies it (the
    classes: [README](../test/fuzz/README.md)), dedups signatures and
    delta-debugs failures (`--minimize`); [gen.py](../test/fuzz/gen.py)
    generates seeded programs (println output, generics, interfaces,
    closures, runtime panics under recover); [corpus/](../test/fuzz/corpus/)
    holds hand-written adversarial programs by area; [repro/](../test/fuzz/repro/) the minimal
    reproducers of open bugs, listed with their pinned signatures in
    [known.txt](../test/fuzz/known.txt). A fixed bug's reproducer moves to
    the gate it belongs to (test/m1a, test/m1r, ...).
  - [java/](../test/java/) — [ClassListRunner.java](../test/java/ClassListRunner.java),
    runs named backend unit-test classes with per-test timing
    (`make test-java-fast` / `test-java-slow`);
    [check_lists.py](../test/java/check_lists.py) keeps the Makefile lists,
    the two test-class registries and every `*Test.java` consistent;
    [quarantine.txt](../test/java/quarantine.txt) lists known-failing slow
    classes, judged by [quarantine_verdict.py](../test/java/quarantine_verdict.py).
  - [e2e/](../test/e2e/) — end-to-end: real published Go modules compiled
    as-published (e.g. `github.com/google/uuid`), output matching `go run`.
  - [snapshots/](../test/snapshots/) — committed behavior snapshots of
    **gc** (`go1.27.1.json`); `make snapshot-check` fails when graalgo
    diverges from gc outside the reviewed expected-divergence list. See
    [test/snapshots/README.md](../test/snapshots/README.md).
  - [regression/](../test/regression/) — regressions that need `go test`,
    tested by the installed launcher (`graalgo test`,
    [run.sh](../test/regression/run.sh), planted failure included) via
    `make test-regression` (per push): a gate of the installation `make
    graalgo` assembles, which also runs the tests of graalgo's own std
    packages (`graalgo/polyglot`, `graalgo/java`) and checks the `graalgo`
    build tag under stock gc
    ([graalgo-tag/](../test/regression/graalgo-tag/)). Self-contained repros are
    `test/m1r/programs/regress_*.go` (`make test-m1r`) instead.
  - [examples/](../test/examples/run.sh) — the examples gate (`make
    test-examples`, per push): every [examples/](../examples/README.md) example
    built and run through the installed launcher (built programs in one
    JVM, a Java host compiled against the runtime, `graalgo test`) against
    its `expected/` files and gc, planted failure included; every JVM maps a
    class-data-sharing archive.
  - [jit/](../test/jit/) — JIT regression guard:
    [run_pe_guard.sh](../test/jit/run_pe_guard.sh) builds
    [peguard/main.go](../test/jit/peguard/main.go) through graalgo-tool and
    runs the bundle with traced, synchronous
    Truffle compilation, in a hot and a CompileImmediately breadth mode; it
    fails on any compilation failure (e.g. a partial evaluation bailout),
    on a hot function or OSR loop that never compiles, or on output that
    differs from gc's, and checks itself with a planted graph-size limit.
    `make test-jit` (part of `make test-ci`). The PE gate over the
    benchmark set is `make pe-check-m1a`.
  - [imgcheck/](../test/imgcheck/) — the descriptor-image gate (`make
    test-imgcheck`, per-push; toolexec W9a): [main.go](../test/imgcheck/main.go)
    walks the type descriptors of the generated corpus
    ([gen.py](../test/imgcheck/gen.py) → [corpus.go](../test/imgcheck/corpus.go))
    as `internal/reflectlite` reads them and prints every fact;
    [run.sh](../test/imgcheck/run.sh) compares the run built by gc (where
    [oracle_gc.go](../test/imgcheck/oracle_gc.go) checks the walker against
    package `reflect`) with the run on the node package, then requires five
    seeded builder errors to be detected.
  - [m1w13/](../test/m1w13/) — the pointer-model gate (`make test-m1w13`,
    ~1.5 min, per-push in `make all`; toolexec W13, SPEC §3.4,
    GG-0072/GG-0075): [run.sh](../test/m1w13/run.sh) runs programs that use
    package `unsafe` through graalgo-tool on the node package against gc.
    [gen.py](../test/m1w13/gen.py) generates a corpus of struct types and
    from it the layout program whose gc output is
    [layout_corpus.txt](../test/m1w13/layout_corpus.txt) (the fixture of the
    backend's `LeafTableTest`) and the access program (loads and stores at
    every byte offset, per addressable kind);
    [programs/](../test/m1w13/programs/) holds unsafe idioms of real code,
    [checkptr/](../test/m1w13/checkptr/) programs gc's `-d=checkptr` stops
    (same fatal text), [restricted/](../test/m1w13/restricted/) programs gc
    runs and the flat value model stops
    ([limitations.md](arch/limitations.md)).
  - [m1a/](../test/m1a/) — the differential gate of toolexec milestone M1a
    (`make test-m1a`, ~2.5 min, per-push in `make all`): [run.sh](../test/m1a/run.sh)
    builds every corpus program that imports nothing with the stock
    `go build -toolexec graalgo-tool`, runs the linked bundle on the new
    node package and compares stdout, normalized stderr and exit status
    with gc. [transform.py](../test/m1a/transform.py) makes the phase-1
    programs print their `// observe:` variables (both legs; tested by
    [test_transform.py](../test/m1a/test_transform.py));
    [programs/](../test/m1a/programs/) adds programs for areas the corpus
    is thin on (open-coded and chained defers, Goexit, recover through
    wrappers, range-over-func, the flat value model, interfaces, generics,
    goroutines, bounds and conversion edge cases); a program with a
    `// m1a:traceback` line has its traceback frames (names, file:line)
    compared too, normalized by [tbnorm.py](../test/m1a/tbnorm.py) (tested by
    [test_tbnorm.py](../test/m1a/test_tbnorm.py); ADR-0020);
    [multipkg/](../test/m1a/multipkg/) holds multi-package modules
    (`xflags/`: link `-X`, built with its `//m1a:ldflags` line).
    [defer_path.sh](../test/m1a/defer_path.sh) pins GG-0071's open-coding
    limit and runs the defer programs with every function forced onto the
    chain.
    [bench.sh](../test/m1a/bench.sh) runs the [bench/](../test/bench/)
    workloads on the node package, rewritten by
    [bench.py](../test/m1a/bench.py) to need no standard library
    (`make bench-m1a`), and as the partial-evaluation gate of the new
    nodes (`make pe-check-m1a`, per-push: zero failed compilations);
    [pe_std.sh](../test/m1a/pe_std.sh) extends that gate to the
    standard-library paths of the realistic programs
    ([pe/stdhot.go](../test/m1a/pe/stdhot.go)) and plants a violation.
  - [bench/](../test/bench/) — gc vs graalgo steady-state micro-benchmarks
    (fib, loops, slices, maps, structs, interface dispatch, string builder,
    channel ping-pong), run by `make bench-m1a` and `pe-check-m1a` (`make
    bench` is `bench-suite`).
    [suite/](../test/bench/suite/) is the benchmark suite of
    [performance.md](arch/performance.md): 27 programs on a shared harness
    ([suite/h](../test/bench/suite/h/): `runtime.nanotime` by linkname,
    `println`), run by [suite.sh](../test/bench/suite.sh) /
    [suite.py](../test/bench/suite.py) under gc, gc+PGO and graalgo
    with results checked against gc, warmup curves, steady-state
    medians and JSON (`make bench-suite`; not a gate).
    [realistic/](../test/bench/realistic/README.md) holds whole-workload
    programs (stdlib pipelines, allocation tail latency, goroutine scaling)
    of [north-star.md](arch/north-star.md) on the same runner (`--dir`;
    peak RSS, CPU time, `STAT` lines): `make bench-realistic`, not a gate;
    [pe-report.sh](../test/bench/realistic/pe-report.sh) (with
    [pe_report.py](../test/bench/realistic/pe_report.py)) prints their
    failed, deoptimized and invalidated compilations (`make pe-report`;
    nightly with `--max-churn` as
    [compile-health.yml](../.github/workflows/compile-health.yml); parser
    test [test_pe_report.py](../test/bench/realistic/test_pe_report.py) in
    `make pe-check-m1a`).
    [scaling/spawn_flat.go](../test/bench/scaling/spawn_flat.go) is the
    spawn-scaling check of ADR-0018 (spawn cost flat in the live count; a
    wall-clock ratio compared with gc's output by the m1r runner): `make
    bench-spawn-flat`, weekly in ci.yml's full-suite job, never per-push.
- [docs/](../docs/)
  - [REPO_STRUCTURE.md](../docs/REPO_STRUCTURE.md) — this map.
  - [MAP.md](../docs/MAP.md) — the task-oriented entry point (task →
    place, data flow, naming).
  - [arch/](../docs/arch/) — current architecture documentation:
    [SPEC.md](arch/SPEC.md) (authoritative), consolidated from the
    research-era PHASES.md and FEASIBILITY.md ([removed](#removed-material)).
    [RECOVERY.md](arch/RECOVERY.md) is the 2026-11-17 recovery plan;
    [abi-spike.md](arch/abi-spike.md) reports the two de-risking prototypes
    of that design (verbatim reflect on descriptor views; the syscall table);
    [toolexec-design.md](arch/toolexec-design.md) is its track-T1 design for
    the per-package `-toolexec` compile/link path (tool protocol, IR,
    stdlib fork boundary, measured intrinsic surface, milestones).
    [traceback-normalization.md](arch/traceback-normalization.md) defines
    what "same caller frames and tracebacks as gc" compares (GG-0070).
    [htm-lock-elision.md](arch/htm-lock-elision.md) is the research note and
    experimental design behind WP-TMELIDE.
  - [dev/](../docs/dev/) — the test standards and coverage baseline
    ([test-standards.md](dev/test-standards.md)), environment ([ENV.md](dev/ENV.md)), the bug
    register cited by exclusions and quarantines ([bugs.md](dev/bugs.md)),
    and architecture decision records ([adr/](../docs/dev/adr/)).
- [tools/](../tools/) — developer tooling (not the product):
  [stdlib-fork/](../tools/stdlib-fork/) (the pinned release, vendor manifest
  and exclusion list),
  [stdlib-vendor/](../tools/stdlib-vendor/) (vendors a pinned GOROOT/src
  into `~/dev/graalgo-stdlib/<ver>/` and verifies it against
  [vendor-manifest.json](../tools/stdlib-fork/vendor-manifest.json)),
  [stdlib-excl/](../tools/stdlib-excl/) (exclusion-list validator, in `make
  check`),
  [torture/](../tools/torture/) (scheduler torture),
  [coverage/](../tools/coverage/lib/LIB.md) (the pinned JaCoCo jars of
  the instrumented gate runs),
  [jars/](../tools/jars/) (fetches and checks every pinned third-party
  jar; none is in git),
  [godebug-diff/](../tools/godebug-diff/) (GODEBUG knob parity, gc vs the
  bundle runner),
  [land.sh](../tools/land.sh) (landing, gated on the `make pre-land`
  stamp; AGENTS.md §4),
  [mutation/](../tools/mutation/) (plants the mutants of
  [mutants.json](../tools/mutation/mutants.json) on a scratch copy and
  requires `snapshot-check` and the m1a/m1r/m1c/m1d/m1w13 gates, narrowed
  to each mutant's kill programs, to go red; `make mutation`, nightly
  [mutation.yml](../.github/workflows/mutation.yml)), and
  [req/](../tools/req/) (requirements CLI; `tools/req lint` runs in
  `make check`).
- [requirements/](../requirements/) — live requirements registry
  (`GG-*.yaml`); the [req](../tools/req/) CLI walks up to find it. Moves
  deferred (see the old → new mapping).

## Removed material

The research-era records were removed from the tree on 2026-12-08 and live in
history, at the git tag `archive/pre-prune-2026-12-08` (not pushed: in
another clone use its commit, `fb68b0cd`, which is on `master`):

| Removed path | What it held |
|---|---|
| docs/archive/ | FEASIBILITY, PHASES, the phase records, reviews, spike reports, study tracks T1–T8, the v1 front-end docs, the M3 plan |
| research/phase5-opt-survey/ | the Phase-5 optimization survey (its lock-elision design is now [htm-lock-elision.md](arch/htm-lock-elision.md)) |
| test/spikes/abi/ | the prototypes behind [abi-spike.md](arch/abi-spike.md) |
| test/corpus/wave1/–wave3/ | per-package stdlib programs that only the manual `make stdlib-gate` ran |

Read a file with `git show archive/pre-prune-2026-12-08:<path>`. Text that
cites them by name ("M3 plan", "m3-plan G7", "PHASES §7", "spike 5") means
these copies.

## Old → new mapping

For contributors from the research era. Old paths are historical references —
they are not links because the moved/deleted paths no longer exist at the
new locations.

| Today | Becomes |
|---|---|
| `phases/phase1/src/main/java/{runtime,launcher,safepoint}/` | [internal/backend/truffle/src/main/java/](../internal/backend/truffle/src/main/java/) (via the `runtime/` module, merged into truffle by T0.D) |
| the 8 same-FQN shadow classes (`graalgo/runtime/` × 7, `graalgo/safepoint/Safepoint`) | deleted by T0.D (2026-11-18); the phase-2 implementations are the only copies, in [internal/backend/truffle/src/main/java/](../internal/backend/truffle/src/main/java/) |
| `phases/phase2/src/main/java/{sched,jfr,runtime,safepoint}/` | [internal/backend/truffle/src/main/java/](../internal/backend/truffle/src/main/java/) (scheduler keeps package `graalgo.sched`) |
| `phases/phase1/lib/` (Truffle jars) | [internal/backend/truffle/lib/](../internal/backend/truffle/lib/) |
| `phases/phase3/stdlib-fork/` | [stdlib/](../stdlib/) |
| `phases/phase3/corpus/` | [test/corpus/](../test/corpus/) (landed 2026-10-13) |
| `tools/diffharness/` | [test/differential/](../test/differential/) (landed 2026-10-13) |
| `phases/phase3/stdlib-fork/` (tooling) | [tools/stdlib-fork/](../tools/stdlib-fork/) (landed 2026-10-14) |
| `phases/phase3/fuzzing/` | [test/fuzz/gen.py](../test/fuzz/gen.py) |
| `phases/phase1/corpus/`, `phases/phase2/corpus/` | [test/corpus/phase1/](../test/corpus/phase1/), [test/corpus/phase2/](../test/corpus/phase2/) (landed 2026-10-14) |
| `phases/phase2/tools/torture/` | [tools/torture/](../tools/torture/) (landed 2026-10-14) |
| `modprobe/` | [test/e2e/](../test/e2e/) (landed 2026-10-14; harness, uuid cases, bug log) |
| `SPEC.md`, `PHASES.md`, `FEASIBILITY.md` | [docs/arch/](../docs/arch/) (one consolidated arch doc) |
| `adr/` | [docs/dev/adr/](../docs/dev/adr/) (landed 2026-10-14) |
| `spikes/`, `reviews/`, `research/` study tracks (`T1`–`T8`) | [removed](#removed-material) with the archived docs |
| `requirements/` | still at root — live registry, `tools/req/` walks up to find it; move deferred |
| `spec/` | removed 2026-10-14 — was outline drafts and rework scratch, not curated spec content (which went with the [archived docs](#removed-material)) |
| `hidden_files/` | removed — evidence lives in commit messages |
| `phases/*/out/`, `*.err`, compiled binaries | removed — build artifacts, covered by [.gitignore](../.gitignore) |
| `phases/` (all) | **removed 2026-10-14** — migration complete, zero tracked files remain |

## Principles

1. **Function, not phase.** Directory names describe what the code does, not
   which milestone produced it. Scaffolding is not architecture.
2. **One binary, one entry point.** The toolexec launcher
   ([internal/toolexec/cmd/graalgo-launcher/](../internal/toolexec/cmd/graalgo-launcher/));
   [internal/](../internal/) exists to serve it.
3. **No research debris ships.** Experiment logs, wave reports, scratch
   files → commit messages or deleted. If it does not serve the tool, it does
   not stay in the tree.
4. **Stdlib honesty.** The standard library is compiled from upstream's
   source and never reimplemented; a package that cannot compile gets a fix in
   the backend, a facade in [stdlib/fork/](../stdlib/fork/) or a diff in
   [stdlib/patches/](../stdlib/patches/).
5. **Tests prove the tool.** [test/](../test/) is organized by what each
   suite proves (corpus programs, differential comparison, end-to-end
   modules), never by authorship.
6. **Every file/dir named in a doc is a link.** Relative paths, resolvable
   from the doc's own directory, mechanically checked by
   [.github/scripts/check_markdown_links.py](../.github/scripts/check_markdown_links.py).

## What's intentionally NOT in the repo

- **Lane worktrees (`.worktrees/`)** — `<repo>/.worktrees/<lane>` holds one
  git worktree per lane ([AGENTS.md](../AGENTS.md) §4): gitignored
  (root-anchored `/.worktrees/`), local-only, other checkouts of this repo.
  No gate scans it and no recipe deletes it
  ([test_worktrees_ignored.py](../.github/scripts/test_worktrees_ignored.py)).
- **Local scratch (`.tmp/`)** — gitignored per-host caches and logs (CDS
  archives, gc-oracle cache, gate logs).
- **Build artifacts** — `out/` directories, `*.err` logs, compiled binaries.
  Regenerated by `make all` from sources; covered by [.gitignore](../.gitignore).
- **Experiment logs (`hidden_files/`)** — per-run evidence belongs in commit
  messages (which are permanent and searchable), not in untracked scratch
  directories. Must never reappear (see [AGENTS.md](../AGENTS.md)).
- **Vendored copies of upstream Go** —
  [stdlib/patches/](../stdlib/patches/) holds *diffs* against upstream Go
  sources, never forks of the sources themselves. Upstream Go is never
  modified; fixes go into graalgo.
- **Research-era working notes** — wave run logs, per-commit scratch,
  speculative drafts. Consolidated into [docs/arch/](../docs/arch/) and
  [docs/dev/](../docs/dev/), or deleted.
- **Credentials and tokens** — CI uses connector-managed credentials; no
  secrets are ever committed (see [AGENTS.md](../AGENTS.md)).
- **Duplicated sources of truth** — validity rules, generated artifacts, and
  test baselines live in exactly one place each; docs link to the source,
  never copy it.

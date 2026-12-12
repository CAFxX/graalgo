# graalgo — root build orchestration
#
# Per project standing order (2026-10-12): `make all` regenerates all
# generated artifacts and runs the test suite. CI
# ([.github/workflows/ci.yml](.github/workflows/ci.yml)) runs `make all`
# and then `git diff --exit-code` — if the build regenerates any tracked
# file differently from what's committed, CI fails.
#
# Backend layout: [internal/backend/truffle](internal/backend/truffle) (the
# Truffle language, node package and Go runtime on the JVM — scheduler,
# channels, timers, syscalls; one javac round, since nodes and runtime call
# each other) and [internal/backend/gir](internal/backend/gir) (the program
# IR codec, compiled into it). Each module has its own Makefile; this file
# orchestrates.
#
# CI SCOPE — honest, not aspirational. Kept in sync with the `all:` rule
# by .github/scripts/check_makefile.py (part of `make check`).
#   `make all` = generate build snapshot-check check test-pin-smoke
#                test-toolexec test-gir test-ci test-java-fast
#                test-regression test-examples test-m1a pe-check-m1a
#                test-m1w13 test-imgcheck test-m1r test-m1c test-m1d
#                test-gotest test-goroutine-modes:
#     generate  rebuilds the GIR Go/Java codecs and the intrinsic and
#               syscall tables
#     build     fetches the pinned jars (tools/jars/fetch_jars.py) and
#               compiles the backend (javac, -Werror)
#     snapshot-check
#               behavior snapshots (SPEC 5.9): runs the differential
#               corpus under graalgo and fails on any divergence from gc's
#               committed snapshot in [test/snapshots/](test/snapshots/)
#               that is not a reviewed, reason-coded expected divergence,
#               and on stale expected-divergence entries.
#     check     static gates: backend grep gates (placeholder, debug-leftover,
#               java.net, off-heap/NIO, pin surface); dead
#               paths; check-repo (tracked-file size/binary, doc paths,
#               GG ids, this Makefile's .PHONY/header, generated-files
#               list, placeholder + stub ratchets, the no-bridges gate (vs
#               GATE_BASE or the merge-base), the exclusion-register
#               gate (bug id + signature per deferred-parity entry), the
#               stdlib fork's exclusion list (tools/stdlib-excl), every
#               gate directory's test_*.py, no gate `go test` under cmd/go's
#               result cache, markdown links, `tools/req`'s
#               tests + `lint`)
#     test-pin-smoke
#               the pin-audit smoke (P2-M7, GG-0057; ~1.5 min): the whole
#               scheduler/runtime suite (SchedTestRunner, fast and slow
#               classes) in thread-per-goroutine mode under
#               jdk.VirtualThreadPinned; fails on a pin (the JVM's class
#               loading waits aside) or a failing test.
#               Was part of `check` until 2026-11-25 (its own gate so CI's
#               shards balance)
#     test-toolexec / test-gir
#               the Go/Java module suites (-toolexec wrapper, GIR Java codec)
#     test-ci   truffle smoke tests + test-jit (JIT regression guard)
#     test-java-fast
#               the fast backend Java unit tests (~30 s); the slow ones are
#               test-java-slow (weekly; quarantine in test/java/quarantine.txt)
#     test-regression
#               `go test` regressions ([test/regression/](test/regression/))
#               through the installed launcher (`make graalgo`, then
#               `graalgo test`), planted failure included; the self-contained
#               repros are test/m1r/programs/regress_*.go. Per-push.
#     test-examples
#               the examples gate ([examples/](examples/README.md),
#               test/examples/run.sh): every example builds and runs through
#               the installed launcher and prints what gc prints (planted
#               failure included); its structure is checked by `check`
#               (check_examples.py). Per-push.
#     test-m1a  the new path's differential gate (~2.5 min): import-free
#               corpus programs, test/m1a/programs, multi-package modules
#               and girinterp's programs built through graalgo-tool and run
#               on the new node package vs live gc; plus GG-0071's defer-path
#               checks (test/m1a/defer_path.sh)
#     pe-check-m1a
#               partial-evaluation gate of the new node package over the
#               benchmark set and the std paths of the realistic programs
#               (~35 s; test/m1a/pe_std.sh with its planted violation): any
#               failed compilation fails it
#     test-m1w13
#               the pointer-model gate (~1.5 min; GG-0072/GG-0075): programs
#               that use package unsafe through graalgo-tool on the new node
#               package vs live gc — generated loads and stores at every
#               byte offset per addressable kind, unsafe idioms of real
#               code, gc's -d=checkptr fatal errors, documented restrictions
#               ([test/m1w13/](test/m1w13/))
#     test-imgcheck
#               the descriptor-image gate (~15 s; toolexec W9a): every fact
#               of the type descriptors the node package builds for a
#               corpus of 1,800 types vs the ones gc's compiler emits, read
#               the way internal/reflectlite reads them; the walker is
#               checked against gc's reflect, and five seeded builder
#               errors must each be detected ([test/imgcheck/](test/imgcheck/))
#     test-m1r  the standard-library differential gate (~20 s): programs
#               importing std packages (upstream's source on graalgo's
#               fork) through graalgo-tool on the node package vs live gc,
#               deep and runaway recursion, and the embedder's side of a
#               context: environment, streams, a Go library called from Java
#               ([test/m1r/](test/m1r/))
#     test-m1c  the M1c gate (~15 s): sync's semaphores, internal/bytealg,
#               time and the syscall executor, the same way
#               ([test/m1c/](test/m1c/))
#     test-m1d  the M1d gate (~27 s; ~60 s on a cold build cache): hello world and a verb matrix with
#               the real fmt, os over internal/poll and the syscall role
#               table, the reflect probe, encoding/json, regexp,
#               text/template and friends, the same way; and, since M4, net
#               (sockets, deadlines, net/http), os/exec and os/signal
#               ([test/m1d/](test/m1d/))
#     test-gotest
#               the M2 gate (~40 s): `go test` through graalgo-tool against
#               gc on a small module (-json, panics, -timeout's dump, result
#               caching, many -test.* flag sets of the test binaries in one
#               JVM) with a planted divergence it must report
#               ([test/gotest/](test/gotest/run.sh))
#     test-goroutine-modes
#               the goroutine-mode matrix (~45 s; GG-0074: carrier mode is
#               the default): a few m1a/m1r/m1c goroutine programs in the
#               opt-in thread-per-goroutine mode (the scheduler suites run
#               in it in test-pin-smoke),
#               goroutine programs in carrier mode under -ea,
#               Context.close(true) of a running program in both modes, and
#               graalgo/polyglot's tests (foreign calls, callbacks) in
#               thread mode
#
# EXCLUDED from per-push CI (documented here and in ci.yml, not forgotten):
#   `make test` — the full suite: test-java-fast + test-java-slow (every
#   class of graalgo.test.Runner and SchedTestRunner, judged against
#   test/java/quarantine.txt) +
#   test-typeparam (GOROOT/test/typeparam vs gc on the new path, against
#   test/differential/typeparam-exclusions.yaml) + test-gotest-std +
#   test-m1d-slow (test/m1d/slow: the TLS + HTTP/2 probe). LONG; the weekly CI
#   full-suite job, not per-push.
#   `make check-links-external`, `make test-diffharness`, coverage
#   (coverage-java-unit, coverage-report) — per-push CI (markdown-links.yml,
#   ci.yml's harness self-test and its coverage merge job) outside `make all`;
#   `make test-conformance` (GOROOT/test vs gc) — per-push CI from the
#   path-filtered conformance.yml;
#   `make pre-land` runs `all` with the coverage units instrumented (once:
#   their verdict and their coverage), the first three, CI's drift check, and
#   `test-conformance-affected`: test-conformance when the change touches
#   a path conformance.yml is filtered on (test/lib/pathfilter.py).
#   `make test-times` runs `all`'s list through test/lib/gates.py: each
#   gate timed (wall + CPU) and ratcheted against
#   test/duration-baseline.json (CI: test/duration-baseline-ci.json);
#   GATE_JOBS gates at a time. CI runs `all`
#   coverage-java-unit and test-diffharness this way, the coverage units
#   instrumented (GATE_COVER), as parallel jobs (GATE_SHARD=I/N:
#   disjoint shards covering the list, gates.py --shard; GATE_JOBS=2,
#   RATCHET=fail; off master, a Markdown-only change runs only the docs
#   tier). Cost profile:
#   docs/dev/test-profile.md.
#   `make quick` — the inner-loop tier (minutes; never landing evidence).
#   `make fuzz-newpath` — the differential fuzzer of the new path
#   ([test/fuzz/](test/fuzz/)): the hand-written adversarial corpus plus N
#   generated programs from SEED, each vs live gc (~1 s a program); nightly
#   (fuzz-newpath.yml), never per-push.
#   `make bench-spawn-flat` — goroutine spawn cost flat in the live count
#   (ADR-0018), a wall-clock check: weekly in ci.yml's full-suite job,
#   never per-push (host load moves it).
#   `make mutation` — the new path's mutation oracle (tools/mutation, m3-plan G6):
#   each mutant of tools/mutation/mutants.json must turn the per-push
#   differential gates red; nightly (mutation.yml). `make stdlib-gate` —
#   the test/corpus programs with imports vs gc against
#   test/corpus/std-register.tsv; manual (stdlib-gate.yml, BUG-0033).
#


# Generated artifacts and their generators (standing order: every generated
# file committed to the repo must list its generator here; `make all`
# regenerates them and CI fails on drift).
#   - GIR codecs: [internal/toolexec/ir/gir_gen.go](internal/toolexec/ir/gir_gen.go),
#     [Gir.java](internal/backend/gir/src/main/java/graalgo/gir/Gir.java) and
#     [GirCodec.java](internal/backend/gir/src/main/java/graalgo/gir/GirCodec.java)
#     and [GirLocals.java](internal/backend/gir/src/main/java/graalgo/gir/GirLocals.java)
#     (the local-reference visitor the dead-slot analysis uses):
#     regenerated by `generate` (`go generate ./ir` in internal/toolexec,
#     from [schema.txt](internal/toolexec/ir/schema.txt)). Committed and
#     drift-gated.
#   - Intrinsic dispatch table:
#     [IntrinsicTable.java](internal/backend/truffle/src/main/java/graalgo/go/intrinsics/IntrinsicTable.java):
#     regenerated by `generate` (`go generate ./intrinsics` in
#     internal/toolexec, from
#     [registry.txt](internal/toolexec/intrinsics/registry.txt)). Committed
#     and drift-gated.
#   - Syscall role table:
#     [SyscallTable.java](internal/backend/truffle/src/main/java/graalgo/syscall/SyscallTable.java):
#     regenerated by `generate` (`go generate ./syscalls` in
#     internal/toolexec, from
#     [table.txt](internal/toolexec/syscalls/table.txt)). Committed and
#     drift-gated.
# GENERATED_EXTERNAL: committed generated files whose generator is NOT run
# by `make all` (run it by hand when its input changes):
#   - test/imgcheck/corpus.go
#     <- test/imgcheck/gen.py | gofmt (test/imgcheck/run.sh fails when stale)
# check_makefile.py fails if a tracked file carrying a "Code generated ...
# DO NOT EDIT" header is in neither list.
GENERATED := internal/toolexec/ir/gir_gen.go \
	internal/backend/gir/src/main/java/graalgo/gir/Gir.java \
	internal/backend/gir/src/main/java/graalgo/gir/GirCodec.java \
	internal/backend/gir/src/main/java/graalgo/gir/GirLocals.java \
	internal/backend/truffle/src/main/java/graalgo/go/intrinsics/IntrinsicTable.java \
	internal/backend/truffle/src/main/java/graalgo/syscall/SyscallTable.java
GENERATED_EXTERNAL := test/imgcheck/corpus.go
# NOTE: [test/snapshots/](test/snapshots/)/go<VERSION>.json are also generated
# and committed, but their generator is `make snapshot` (gc's behavior on
# the corpus: re-record when a corpus program changes or on a toolchain
# upgrade), NOT `make all` — `make all` *verifies* graalgo against them via
# snapshot-check.

GO ?= $(HOME)/tools/go/bin/go

.PHONY: all generate build graalgo check check-repo test-pin-smoke test-ci test-jit bench test-java-fast test-java-slow test-typeparam test-m1d-slow test-java-timing java-test-classes java-test-lists-check test-regression test-examples test-toolexec test-gir test-m1a bench-m1a bench-suite bench-realistic bench-goroutines bench-spawn-flat pe-report pe-check-m1a test-m1r test-m1c test-m1d test-gotest test-gotest-std test-goroutine-modes test-m1w13 fuzz-newpath check-links-external test-diffharness test-conformance test-conformance-affected pre-land goroot test clean snapshot snapshot-check mutation stdlib-gate fast-build fast-test test-imgcheck test-times quick coverage coverage-report coverage-java-unit

all: generate build snapshot-check check test-pin-smoke test-toolexec test-gir test-ci test-java-fast test-regression test-examples test-m1a pe-check-m1a test-m1w13 test-imgcheck test-m1r test-m1c test-m1d test-gotest test-goroutine-modes

# Regenerate the committed generated sources: the GIR codecs (Go + Java) from
# internal/toolexec/ir/schema.txt, the Java intrinsic table from
# internal/toolexec/intrinsics/registry.txt and the syscall role table from
# internal/toolexec/syscalls/table.txt.
generate:
	cd internal/toolexec && PATH="$(dir $(GO)):$$PATH" $(GO) generate ./ir ./intrinsics ./syscalls

build:
	$(MAKE) -C internal/backend/truffle main

# A graalgo installation (GRAALGO_HOME) assembled from this tree: the launcher
# $(GRAALGO_OUT)/bin/graalgo (`alias go=graalgo`), graalgo-tool, the stub and
# the forked GOROOT (internal/toolexec/install.sh). Needs `build`.
GRAALGO_OUT ?= $(CURDIR)/out/graalgo
graalgo: build
	GO="$(GO)" internal/toolexec/install.sh "$(GRAALGO_OUT)"

# java-test-classes first: the module's own check would otherwise compile the
# class directories (which a compile empties) beside a parallel gate's build.
check: java-test-classes
	$(MAKE) -C internal/backend/truffle check
	# dead-path gate: no executable reference to the deleted per-phase
	# tree or the banned scratch dir (a dead path makes a harness report
	# ClassNotFoundException as a divergence). The gate's own test first.
	python3 .github/scripts/test_check_no_dead_paths.py
	python3 .github/scripts/check_no_dead_paths.py
	$(MAKE) check-repo

# The pin-audit smoke (Makefile header; internal/backend/truffle's
# pin-smoke): the scheduler/runtime suite in thread mode under
# jdk.VirtualThreadPinned. Shares truffle/out/test-tmp with test-ci and
# test-java-fast (gates.py never runs them at once).
test-pin-smoke: build java-test-classes
	$(MAKE) -C internal/backend/truffle pin-smoke

# Repo-wide static gates (no build needed). Each check_*.py has a
# test_*.py that plants the violation it guards; every test_*.py runs here.
check-repo:
	# Gate self-tests plant violations, so their passing output is full of
	# gate failure lines, and a "file.go:N: ..." line becomes a fake
	# ##[error] annotation through setup-go's problem matcher (the top
	# annotation of a red run pointed at test_check_ratchets.py's planted
	# tools/b.go). A self-test's output is shown only when it fails.
	@set -e; for t in .github/scripts/test_*.py test/java/test_*.py test/lib/test_*.py test/corpus/test_*.py test/gotest/test_*.py tools/jars/test_*.py; do \
	  if out=$$(PATH="$(dir $(GO)):$$PATH" python3 $$t 2>&1); then echo "== $$t: ok"; \
	  else echo "== $$t: FAILED"; echo "$$out"; exit 1; fi; done
	python3 .github/scripts/check_tracked_files.py
	PATH="$(dir $(GO)):$$PATH" python3 .github/scripts/check_gofmt.py
	python3 .github/scripts/check_doc_paths.py
	python3 .github/scripts/check_gg_ids.py
	python3 .github/scripts/check_bug_ids.py
	python3 .github/scripts/check_examples.py
	python3 .github/scripts/check_makefile.py
	python3 .github/scripts/check_ratchets.py
	# no gate runs `go test` with cmd/go's result cache: it cannot see the
	# inputs these tests read (BUG-0210).
	python3 .github/scripts/check_go_test_cache.py
	python3 .github/scripts/check_no_bridges.py
	# exclusion registers: every deferred-parity entry cites a bugs.md id
	# and (differential registers) pins a signature; gate tests first.
	cd test/differential && PATH="$(dir $(GO)):$$PATH" $(GO) test -count=1 -run 'Register|IsPinned|LoadBugIDs|Parse' ./internal/harness/ && \
	  PATH="$(dir $(GO)):$$PATH" $(GO) run ./cmd/diffharness registers -bugs ../../docs/dev/bugs.md \
	  -unsigned ../../tools/stdlib-fork/exclusions.yaml \
	  corpus-exclusions.yaml srctest-exclusions.yaml typeparam-exclusions.yaml
	# the stdlib fork's exclusion list: the validator's own tests, then the list
	cd tools/stdlib-excl && GOTOOLCHAIN=local GO="$(GO)" PATH="$(dir $(GO)):$$PATH" $(GO) test -count=1 ./... && \
	  GOTOOLCHAIN=local GO="$(GO)" PATH="$(dir $(GO)):$$PATH" $(GO) run . validate
	# the mutant set of the nightly mutation oracle stays applicable (anchors
	# occur exactly once, kill programs exist), and the tool's own tests.
	cd tools/mutation && PATH="$(dir $(GO)):$$PATH" $(GO) test -count=1 .
	python3 .github/scripts/check_markdown_links.py --skip-external
	# the req CLI's own tests first (gate-of-the-gate, ~0.5 s; incl. its
	# .worktrees skip), then the lint itself.
	cd tools/req && PATH="$(dir $(GO)):$$PATH" $(GO) test -count=1 . && PATH="$(dir $(GO)):$$PATH" $(GO) run . lint

# The rest of per-push CI that `make all` does not cover (2026-11-20: lanes
# that ran a hand-picked subset of the gates landed a girinterp regression
# and dead-looking external links; both reddened master).
#   check-links-external  the markdown-links workflow: check-repo's link
#                         check plus every external URL (~1 min, network)
#   test-diffharness      ci.yml's harness self-test (~12 min): the diffharness
#                         comparator gc-vs-gc on the corpus (no false
#                         positives, rerun stability, mutation sensitivity)
#   pre-land              what a lane runs before reporting done: `make
#                         all`'s gates, both of the above and
#                         test-conformance-affected, the coverage units
#                         instrumented, then coverage-report (the floors) and
#                         ci.yml's drift check
#                         (no modified or untracked file left behind). Only a
#                         complete run on a clean, unmoved HEAD writes the
#                         stamp .tmp/preland-ok that tools/land.sh lands by
check-links-external:
	python3 .github/scripts/check_markdown_links.py

# Timed gate runs ([test/lib/gates.py](test/lib/gates.py); profile and
# costs: [docs/dev/test-profile.md](docs/dev/test-profile.md)). The setup
# targets (generate build graalgo java-test-classes) run first, then the
# gates GATE_JOBS at a time (output buffered per gate, never interleaved),
# each timed (wall + CPU); the table goes to stdout and GATE_TIMES (JSON),
# and each gate's CPU time is ratcheted against
# GATE_BASELINE, the baseline of the environment (the dev host's
# [test/duration-baseline.json](test/duration-baseline.json) by default; CI
# passes [test/duration-baseline-ci.json](test/duration-baseline-ci.json)),
# under its GATE_CACHE section (warm, or cold: CI's caches missed): RATCHET=warn
# (local default) prints SLOWER above 1.2x; RATCHET=fail (CI) also fails
# above 2x + 30 s. GATE_JOBS defaults to 1 (shared hosts: AGENTS.md §7);
# CI runs 2.
#   make test-times                    `make all`'s gates, timed
#   make test-times TARGETS="test-m1a test-m1r"
# GATE_COVER=DIR runs the coverage units instrumented (gates.py --cover).
GATE_JOBS ?= 1
RATCHET ?= warn
GATE_TIMES ?= $(CURDIR)/.tmp/gate-times.json
GATE_BASELINE ?= test/duration-baseline.json
GATE_CACHE ?= warm
GATES = python3 test/lib/gates.py run --make "$(MAKE)" -j $(GATE_JOBS) --ratchet $(RATCHET) --json $(GATE_TIMES) \
	--baseline $(GATE_BASELINE) --cache $(GATE_CACHE)
TARGETS ?= all
test-times:
	$(GATES) $(TARGETS)

# The inner-loop tier (~3 min on a quiet host): never landing evidence —
# `make pre-land` is. The static repo gates, the cheap module suites, and
# slices of the differential gates: the edge-case snapshot slice
# (QUICK_SNAPSHOT: arithmetic, shifts, conversions, slices, maps, defers) and a few programs
# of m1a/m1r/m1d across defers, interfaces, generics, goroutines, panics
# and the real fmt.
QUICK_M1A ?= test/m1a/programs/defer_chain.go test/m1a/programs/flat_values.go test/m1a/programs/generics.go test/m1a/programs/ifaces.go test/m1a/programs/concurrency.go test/m1a/programs/goroutine_panic.go test/m1a/programs/eval_order.go test/m1a/programs/panic_print.go
QUICK_SNAPSHOT ?= 06_nested_defer,60_narrow_unary_widen,49_int_arith_edges,50_shifts,51_int_conversions,52_float_edges,53_compare_ops,55_slice_bounds,56_map_ops,57_defer_order
QUICK_M1R ?= test/m1r/programs/sort_slice.go test/m1r/programs/strconv_conv.go
QUICK_M1D ?= test/m1d/programs/hello_fmt.go
quick: generate build
	$(MAKE) check-repo test-gir
	$(MAKE) snapshot-check SNAPSHOT_PROGRAMS=$(QUICK_SNAPSHOT)
	$(MAKE) test-m1a M1A_PROGRAMS="$(QUICK_M1A)"
	$(MAKE) test-m1r M1R_PROGRAMS="$(QUICK_M1R)"
	$(MAKE) test-m1d M1D_PROGRAMS="$(QUICK_M1D)"

test-diffharness: build
	DH_TIMEOUT=$${DH_TIMEOUT:-90} DH_JOBS=$${DH_JOBS:-$(SNAPSHOT_JOBS)} ./test/differential/run.sh

# Layer-2 conformance (GOROOT/test vs gc on the new path; needs a Go with a
# full test/ tree). CI runs it from the path-filtered conformance.yml;
# pre-land runs it when the change touches the paths that workflow lists.
CONFORMANCE_JOBS ?= $(SNAPSHOT_JOBS)
test-conformance: build
	DH_TIMEOUT=$${DH_TIMEOUT:-90} JOBS=$(CONFORMANCE_JOBS) ./test/differential/run_conformance.sh

test-conformance-affected: build
	python3 test/lib/pathfilter.py .github/workflows/conformance.yml -- $(MAKE) -o build test-conformance

# The first and last lines are tools/land.sh's: the stamp it lands by exists
# only after every line between them succeeded (.github/scripts/test_land.py).
pre-land:
	tools/land.sh --begin
	rm -rf .tmp/coverage
	$(GATES) --tier-base= --cover .tmp/coverage/raw all coverage-java-unit check-links-external test-diffharness test-conformance-affected
	$(MAKE) coverage-report
	git diff --exit-code
	@if [ -n "$$(git status --porcelain --untracked-files=all)" ]; then \
	  echo "DRIFT: modified or untracked files:"; git status --porcelain --untracked-files=all; exit 1; fi
	@MAKE_WORD="$(firstword -$(MAKEFLAGS))" tools/land.sh --stamp

# CI-feasible tests: truffle module smoke tests (runtime + DSL processor).
# Fast (<2 min) and dependency-free. The full differential corpora are
# `make test` (see header comment).
test-ci: build
	$(MAKE) -C internal/backend/truffle smoke-test
	$(MAKE) test-jit

# JIT regression guard (~10 s): builds test/jit/peguard through graalgo-tool
# and runs it on the new node package with synchronous, traced Truffle
# compilation (default tiers + OSR, then CompileImmediately); fails if any
# compilation fails (e.g. a PermanentBailoutException from partial
# evaluation entering JDK code), if a guarded hot function or an OSR loop is
# never compiled, or if the output differs from gc's; a planted graph-size
# limit must fail compilations. See test/jit/run_pe_guard.sh.
# Keep the JVM temp files off the shared /tmp tmpfs.
test-jit: build
	mkdir -p $(CURDIR)/test/jit/.tmp
	TMPDIR="$(CURDIR)/test/jit/.tmp" test/jit/run_pe_guard.sh

# gc-vs-graalgo benchmarks (not a gate): the benchmark suite, bench-suite
# below (the partial-evaluation gate over the benchmark set is pe-check-m1a).
bench: bench-suite

# Regressions that need `go test` ([test/regression/](test/regression/)),
# tested by the installed launcher — `graalgo test`, as a user runs it — with
# a planted failure (test/regression/run.sh). It and test-examples are the
# gates of the installation `make graalgo` assembles. Self-contained repros are
# test/m1r/programs/regress_*.go instead.
test-regression: build graalgo
	GO="$(GO)" test/regression/run.sh "$(GRAALGO_OUT)"

# The examples/ tree through that installation (test/examples/run.sh, planted
# failure included).
test-examples: build graalgo
	GO="$(GO)" test/examples/run.sh "$(GRAALGO_OUT)"

# -toolexec wrapper module tests: [internal/toolexec](internal/toolexec)
# (own go.mod) — the graalgo-tool walking skeleton of
# docs/arch/toolexec-design.md. The end-to-end tests drive the stock
# `go build -toolexec` over a two-package module and assert the archive IR
# member, the patched build ID, warm-cache behaviour (zero tool runs) and
# gc/graalgo cache separation. $(GO)'s directory is put first on PATH
# because the tests invoke `go` themselves.
TOOLEXEC_TMP := $(CURDIR)/internal/toolexec/.tmp
# Every package's coverage by the whole module's tests (-coverpkg: costs no
# measurable time) is ratcheted against test/coverage-floors.json, suite
# go-unit. -count=1: the tests read the stdlib fork and the corpus and run
# `go build`, which cmd/go's result cache cannot see (BUG-0210).
# graalgo-tool's end-to-end tests (each its own GOCACHE, module and tool
# binaries) run 4 at a time (t.Parallel; -parallel caps it at the CI
# runner's vCPUs): the package was the gate's critical path, 30 -> 15 s.
# Under gates.py --cover (COVERAGE_GO_DIR) the end-to-end tests also build
# instrumented binaries, and the profile and their counters are left there
# (suite go-full).
test-toolexec:
	mkdir -p $(TOOLEXEC_TMP) && \
	cd internal/toolexec && PATH="$(dir $(GO)):$$PATH" TMPDIR="$(TOOLEXEC_TMP)" GOTMPDIR="$(TOOLEXEC_TMP)" $(GO) vet ./... && \
	PATH="$(dir $(GO)):$$PATH" TMPDIR="$(TOOLEXEC_TMP)" GOTMPDIR="$(TOOLEXEC_TMP)" \
	  GRAALGO_TOOL_COVERDIR="$(COVERAGE_GO_DIR:%=%/covdata)" $(GO) test -count=1 -parallel 4 \
	  -coverpkg=./... -coverprofile="$(TOOLEXEC_TMP)/unit.cov" ./...
	$(if $(COVERAGE_GO_DIR),cp "$(TOOLEXEC_TMP)/unit.cov" "$(COVERAGE_GO_DIR)/unit.cov" && \
	  $(GO) tool covdata textfmt -i="$(COVERAGE_GO_DIR)/covdata" -o="$(COVERAGE_GO_DIR)/e2e.cov")
	python3 test/lib/coverage.py go "$(TOOLEXEC_TMP)/unit.cov" --json "$(TOOLEXEC_TMP)/go-unit.json"
	python3 test/lib/coverage.py check go-unit "$(TOOLEXEC_TMP)/go-unit.json"

# GIR Java decoder (W2): [internal/backend/gir](internal/backend/gir),
# JDK-only, generated from internal/toolexec/ir/schema.txt. Decodes,
# validates and re-encodes the golden vectors of internal/toolexec/ir/testdata
# byte for byte, checks the malformed vectors are rejected, and fuzzes the
# decoder. The Go side is in test-toolexec (ir/, emit/).
test-gir:
	$(MAKE) -C internal/backend/gir test

# Toolexec milestone M1a differential gate (~2.5 min; per-push since the M1a
# close-out): the corpus programs that import nothing and test/m1a/programs,
# built by the stock `go build` through graalgo-tool and run as linked
# bundles on the new node package
# (internal/backend/truffle/src/main/java/graalgo/go), compared with gc on
# stdout, normalized stderr and exit status (test/m1a/run.sh); then the
# defer-mechanism checks of GG-0071 (test/m1a/defer_path.sh: the open-coding
# limit and the forced-chain differential). M1A_PROGRAMS narrows run.sh to
# the given programs and skips defer_path.sh.
test-m1a: build
	python3 test/m1a/test_transform.py
	python3 test/m1a/test_tbnorm.py
	GO="$(GO)" test/m1a/run.sh $(M1A_PROGRAMS)
	@if [ -z "$(strip $(M1A_PROGRAMS))" ]; then echo GO="$(GO)" test/m1a/defer_path.sh; GO="$(GO)" test/m1a/defer_path.sh; fi
M1A_PROGRAMS ?=

# The test/bench workloads on the new node package (test/m1a/bench.sh):
# bench-m1a prints best-round times against gc (not a gate); pe-check-m1a is
# the partial-evaluation gate of the new nodes (CompilationFailureAction=
# ExitVM, synchronous compilation): any failed compilation fails it; then
# the same check on the standard-library paths of test/bench/realistic (json,
# regexp, flate, template, strings/maps/sort) with its planted violation
# (test/m1a/pe_std.sh). M1A_BENCH narrows both to the given benchmarks and
# skips pe_std.sh.
bench-m1a: build
	GO="$(GO)" test/m1a/bench.sh $(M1A_BENCH)
pe-check-m1a: build
	python3 test/bench/realistic/test_pe_report.py
	GO="$(GO)" test/m1a/bench.sh --pe-check $(M1A_BENCH)
	@if [ -z "$(strip $(M1A_BENCH))" ]; then echo GO="$(GO)" test/m1a/pe_std.sh; GO="$(GO)" test/m1a/pe_std.sh; fi
M1A_BENCH ?=

# The benchmark suite (not a gate; ~25 min for the whole suite with --pgo):
# test/bench/suite/ under gc, gc+PGO and graalgo (graalgo-tool, node
# package), results checked against gc; warmup curves, steady-state medians,
# time to peak, JSON. Method and numbers: docs/arch/performance.md.
# BENCH_ARGS: e.g. "--reps 3 --pgo --json out.json fib loop".
bench-suite: build
	GO="$(GO)" test/bench/suite.sh $(BENCH_ARGS)
BENCH_ARGS ?=

# The realistic benchmarks (not a gate; docs/arch/north-star.md §3):
# stdlib pipelines, an allocation-heavy heap with tail latency, goroutine
# scaling — test/bench/realistic/ on the bench-suite runner, gc legs at
# GOMAXPROCS=4 to match the JVM's -XX:ActiveProcessorCount=4; peak RSS and
# CPU time per leg. BENCH_ARGS as for bench-suite, plus e.g.
# --gg-variant zgc="-XX:+UseZGC" or --gc-variant gogc400="GOGC=400".
bench-realistic: build
	GO="$(GO)" test/bench/suite.sh --dir test/bench/realistic --gc-env GOMAXPROCS=4 $(BENCH_ARGS)

# Goroutine scaling (not a gate; north-star.md §4.3, ADR-0018): the realistic
# `goroutines` program at each GOR_N of GOR_NS, gc against graalgo in the
# default carrier mode (the opt-in thread-per-goroutine mode,
# -Dgraalgo.sched.goroutines=thread, is quadratic: 100,000 take minutes to
# spawn). 1,000,000 goroutines need a ~5 GB heap: GOR_JAVA_OPTS sets -Xmx12g;
# run it alone on a shared host (minutes per N).
GOR_NS ?= 10000 100000 1000000
GOR_JAVA_OPTS ?= -Xmx12g -XX:ActiveProcessorCount=4
bench-goroutines: build
	for n in $(GOR_NS); do \
	  GOR_N=$$n GRAALGO_JAVA_OPTS="$(GOR_JAVA_OPTS)" GO="$(GO)" test/bench/suite.sh \
	    --dir test/bench/realistic --gc-env GOMAXPROCS=4 --reps 1 $(BENCH_ARGS) goroutines || exit 1; \
	done

# Spawn-scaling check (benchmark tier; weekly in ci.yml's full-suite job,
# never per-push: a wall-clock assertion follows host speed and load):
# test/bench/scaling/spawn_flat.go times batches of 1,000 spawns with 1,000
# vs 19,000 goroutines alive and prints "spawn flat" when the late batches
# stay within 3x the early ones (or under 50 ms) — gc's output, which
# test/m1r/run.sh compares with graalgo's in the default carrier mode. The
# O(1)-spawn regression signal of ADR-0018 (the thread-per-goroutine path
# grows ~5x at 20,000); per push, CarriersTest guards the mechanism (no
# polyglot thread per goroutine) and test/m1r/programs/spawn_parked.go the
# workload.
bench-spawn-flat: build
	GO="$(GO)" test/m1r/run.sh test/bench/scaling/spawn_flat.go

# The compilation report of the realistic programs (~1.5 min; nightly as
# .github/workflows/compile-health.yml with --max-churn): failed, deoptimized
# and invalidated Truffle compilations per program
# (test/bench/realistic/pe-report.sh). PE_REPORT_ARGS: e.g. "--sync jsonrt".
pe-report: build
	GO="$(GO)" test/bench/realistic/pe-report.sh $(PE_REPORT_ARGS)
PE_REPORT_ARGS ?=

# Toolexec milestone M1r/M1b differential gate (per-push in `make all`): programs
# that import standard-library packages, built through graalgo-tool against
# graalgo's fork ([stdlib/](stdlib/): facade runtime, everything else
# upstream's source) and run on the node package, compared with gc. See
# test/m1r/run.sh. M1R_PROGRAMS narrows the run to the given programs.
test-m1r: build java-test-classes
	GO="$(GO)" test/m1r/run.sh $(M1R_PROGRAMS)
	GO="$(GO)" test/m1r/stack.sh
	GO="$(GO)" test/m1r/env.sh
	GO="$(GO)" test/m1r/stdio.sh
	GO="$(GO)" test/m1r/interop.sh
M1R_PROGRAMS ?=

# The M1c gate (per-push in `make all`): sync's semaphores and notify lists,
# internal/bytealg, time on the runtime timer heap and the syscall executor,
# through graalgo-tool on the node package against gc; programs that need
# another lane's piece are PENDING until their probe passes. See
# test/m1c/run.sh. M1C_PROGRAMS narrows the run.
test-m1c: build
	GO="$(GO)" test/m1c/run.sh $(M1C_PROGRAMS)
M1C_PROGRAMS ?=

# The M1d gate (per-push in `make all`): the real fmt (hello world, the verb
# matrix), os from upstream's source over internal/poll, the runtime poller
# and the syscall role table, reflect (the abi-spike probe: Value.Call,
# MakeFunc, run-time-made types) and the packages that stand on them
# (encoding/json, regexp, text/template, bufio, flag, log, ...), through
# graalgo-tool on the node package against gc. See test/m1d/run.sh;
# the M1D-* mutants of tools/mutation/mutants.json plant bugs the gate must
# catch (`make mutation`, nightly). M1D_PROGRAMS narrows the run.
test-m1d: build
	GO="$(GO)" test/m1d/run.sh $(M1D_PROGRAMS)
M1D_PROGRAMS ?=

# The M2 gate (per-push in `make all`): `go test` through graalgo-tool on
# the node package against gc, over the module test/gotest/mod (testing,
# flag, testdeps and their closure from upstream's source): the cmd/go
# protocol and the test binaries' flags, with a planted divergence the gate
# must report. See test/gotest/run.sh.
test-gotest: build
	GO="$(GO)" test/gotest/run.sh

# The differential fuzzer of the new path (not per-push; nightly
# fuzz-newpath.yml): test/fuzz/run.py builds every program of the
# hand-written corpus (test/fuzz/corpus/, test/fuzz/repro/) and N programs
# generated by test/fuzz/gen.py from seeds SEED..SEED+N-1 with gc and through
# graalgo-tool, and compares them; a divergence not listed in
# test/fuzz/known.txt fails. FUZZ_ARGS adds run.py flags (e.g. --minimize DIR,
# --keep DIR, -v); FUZZ_CORPUS=0 runs only the generated programs.
fuzz-newpath: build
	GO="$(GO)" python3 test/fuzz/test_fuzz.py
	GO="$(GO)" python3 test/fuzz/run.py $(if $(filter 0,$(FUZZ_CORPUS)),,--corpus) --gen $(N) --seed $(SEED) $(FUZZ_ARGS)
N ?= 200
SEED ?= 1
FUZZ_CORPUS ?= 1
FUZZ_ARGS ?=

# The pointer-model gate (toolexec W13; SPEC §3.4, GG-0072/GG-0075, ADR-0015;
# ~1.5 min, per-push): programs that use package unsafe, through graalgo-tool
# on the node package against gc — the generated load/store program over every
# byte offset of a corpus of struct types per addressable kind, unsafe idioms
# of real code, gc's own -d=checkptr fatal errors, and the documented
# restrictions. See test/m1w13/run.sh. M1W13_PROGRAMS narrows the run.
test-m1w13: build
	GO="$(GO)" test/m1w13/run.sh $(M1W13_PROGRAMS)
M1W13_PROGRAMS ?=

# The descriptor-image gate (toolexec W9a; toolexec-design §3.4/§5.6,
# abi-spike §1.4; ~15 s, per-push): one Go program prints every fact of the
# type descriptors of a corpus of types, read through unsafe as
# internal/reflectlite reads them — built by gc (the compiler's descriptors;
# the walker itself checked against package reflect) and through graalgo-tool
# on the node package (the images graalgo/go/types/Descriptors.java builds).
# The outputs must be identical, and five seeded builder errors must each be
# detected. See test/imgcheck/run.sh. IMGCHECK_ARGS: -v, --no-mutants.
test-imgcheck: build
	GO="$(GO)" test/imgcheck/run.sh $(IMGCHECK_ARGS)
IMGCHECK_ARGS ?=

# The GOROOT a graalgo distribution ships (docs/arch/toolexec-design.md
# §5.1): the upstream distribution of $(GO) with the fork of
# [stdlib/](stdlib/) applied to a copy of its src, assembled at GOROOT_OUT
# by graalgo-goroot ([internal/toolexec/fork](internal/toolexec/fork)),
# which also prints the fork-size audit. Upstream is never modified, and an
# existing GOROOT_OUT is never overwritten: the tool refuses it.
GOROOT_OUT ?= $(CURDIR)/out/goroot
goroot:
	cd internal/toolexec && PATH="$(dir $(GO)):$$PATH" $(GO) run ./cmd/graalgo-goroot \
		-stdlib "$(CURDIR)/stdlib" -upstream "$$($(GO) env GOROOT)" -o "$(GOROOT_OUT)" -audit

# Full test suite: every class the Java runners register (the union of the
# fast and slow lists below, enforced by java-test-lists-check), with the slow
# half judged against test/java/quarantine.txt. LONG; weekly CI (full-suite),
# not per-push.
test: test-java-fast test-java-slow test-typeparam test-gotest-std test-m1d-slow

# M2's std oracle (weekly, in `make test`; ~3 min): the standard library's
# own tests, `go test -short` through graalgo-tool, over the packages of
# test/gotest/std.txt less its reasoned exclusions, each of which must
# still fail. GOTEST_STD_PKGS narrows the run. See test/gotest/std.sh.
test-gotest-std: build
	GO="$(GO)" test/gotest/std.sh $(GOTEST_STD_PKGS)
GOTEST_STD_PKGS ?=

# The m1d programs too CPU-heavy for the per-push gate (weekly, in `make
# test`; ~20 s): test/m1d/slow, the same differential as test-m1d (net_tls:
# a TLS + HTTP/2 round trip, whose handshake is the JVM warming its crypto).
test-m1d-slow: build
	GO="$(GO)" test/m1d/run.sh test/m1d/slow/*.go

# The typeparam differential (m3-plan D2; weekly, in `make test`):
# GOROOT/test/typeparam built by gc and by the new path
# (test/differential/newpath.sh, backends-newpath.json: the built programs
# run in TYPEPARAM_JOBS batch JVMs, a fresh context each), judged against
# test/differential/typeparam-exclusions.yaml (EXPECTED as pinned, STALE
# once a listed file matches gc, every entry naming a file of the tree).
# Shared hosts: TYPEPARAM_JOBS=1 GRAALGO_JAVA_OPTS="-Xmx2g -XX:ActiveProcessorCount=4".
TYPEPARAM_JOBS ?= $(SNAPSHOT_JOBS)
test-typeparam: build
	mkdir -p $(SNAPSHOT_TMP) && cd $(DH) && $(SNAPSHOT_ENV) GO="$(GO)" \
	  bash newpath.sh typeparam run \
	  -dir "$(SNAPSHOT_GOROOT)/test/typeparam" \
	  -exclusions typeparam-exclusions.yaml -config backends-newpath.json \
	  -jobs $(TYPEPARAM_JOBS) -timeout 90 -out $(SNAPSHOT_TMP)/typeparam-report.json

# Backend Java unit tests, split by measured cost (SPEC §5.10: fast→slow).
# The runners (graalgo.test.Runner, graalgo.sched.SchedTestRunner) run
# everything in `make test` (weekly). Here
# [test/java/ClassListRunner.java](test/java/ClassListRunner.java) runs named
# classes with per-test timing:
#   test-java-fast  per-push (in `make all`): classes measured fast
#   test-java-slow  nightly/weekly: the differentials and stress tests
# Split measured 2026-11-18 (make test-java-timing, nice 19, -Xmx2g): fast
# lists total ~30 s of test time (classes <= ~4 s each); slow lists hold the
# classes > ~4 s. Known failures live ONLY in
# [test/java/quarantine.txt](test/java/quarantine.txt) (class | reason |
# owner | expiry): test-java-slow fails on any failure outside it and on a
# quarantined class that now passes (quarantine_verdict.py).
# Re-measure with `make test-java-timing` (all classes, timings printed)
# before moving a class between lists. A class missing from both lists is
# caught by `java-test-lists-check` (every class registered in a runner must
# be in exactly one list).
JT_BK := $(CURDIR)/internal/backend
JT_JARS := $(subst $(eval) ,:,$(strip $(addprefix $(JT_BK)/truffle/lib/,$(filter %.jar,$(file < $(JT_BK)/truffle/lib/SHA256SUMS.txt)))))
JT_RUNNER := $(CURDIR)/test/java/out
JT_TRUFFLE_CP := $(JT_RUNNER):$(JT_BK)/truffle/out/test-classes:$(JT_BK)/truffle/out/classes:$(JT_JARS)
JT_JAVA := $(or $(GRAALVM_HOME),$(HOME)/tools/graalvm-jdk-25)/bin/java
JT_FLAGS := --enable-native-access=ALL-UNNAMED --add-exports java.base/jdk.internal.vm=ALL-UNNAMED -Xss32m $(JAVA_TEST_OPTS)
JAVA_TEST_OPTS ?=
# run_java_tests <module> <classpath> <classes> <extra JVM flags>; the extra
# flags come AFTER JAVA_TEST_OPTS so a call can override a global heap cap.
define run_java_tests
	cd $(JT_BK)/$(1) && mkdir -p out/test-tmp && \
	  TMPDIR="$(JT_BK)/$(1)/out/test-tmp" GOTMPDIR="$(JT_BK)/$(1)/out/test-tmp" \
	  GO="$(GO)" \
	  $(JT_JAVA) -Djava.io.tmpdir="$(JT_BK)/$(1)/out/test-tmp" $(JT_FLAGS) $(4) \
	  -cp "$(2)" ClassListRunner $(3)
endef
JT_TRUFFLE_PROPS := -Dgraalgo.repo.dir="$(CURDIR)"
JAVA_FAST_TRUFFLE := graalgo.runtime.SliceGrowthTest graalgo.go.types.LeafTableTest graalgo.go.types.LeafIndexTest graalgo.go.runtime.PtrConvTest graalgo.go.values.ValueEqualityTest graalgo.go.runtime.HandlesTest graalgo.go.runtime.EnvironTest graalgo.go.nodes.KeyOpsTest graalgo.go.nodes.EntryPollTest graalgo.go.nodes.WideLoadTest graalgo.go.intrinsics.MemStatsTest graalgo.go.nodes.StackBoundTest graalgo.go.nodes.FrameEnvTest graalgo.go.nodes.SourcesTest graalgo.go.intrinsics.BytealgKernelTest graalgo.go.intrinsics.CrcKernelTest graalgo.go.intrinsics.SyscallIntrinsicsTest graalgo.launcher.BundleReadTest graalgo.launcher.GoPolyglotTest graalgo.interop.ForeignTest graalgo.interop.InnerContextContractTest graalgo.interop.GuestLockTest graalgo.go.runtime.GodebugTest graalgo.conventions.NodeConventionsTest
JAVA_SLOW_TRUFFLE := graalgo.runtime.GcDifferentialTest graalgo.go.runtime.GodebugBundleTest graalgo.launcher.BundleOsArgsTest
JAVA_FAST_RUNTIME := graalgo.jfr.JfrRegistrationTest graalgo.sched.audit.PinAuditTest graalgo.sched.SchedulerCoreTest graalgo.sched.PQueueTest graalgo.sched.LifecycleTest graalgo.sched.ChannelTest graalgo.runtime.SelectAtomicityTest graalgo.runtime.SelectModelTest graalgo.runtime.WaiterQueueTest graalgo.sched.ChannelDifferentialTest graalgo.sched.IoSlotsTest graalgo.go.values.GcVisibilityTest graalgo.jfr.JfrEventsTest graalgo.sched.WakeupRaceStressTest graalgo.sched.CarriersTest graalgo.sched.ForeignBracketTest graalgo.sched.ForeignBracketCostTest graalgo.sched.TeardownContextTest graalgo.syscall.BlockingCallTest graalgo.syscall.EntryTest graalgo.syscall.PartTest graalgo.syscall.SignalsTest graalgo.syscall.SpawnTest graalgo.syscall.StdioTest graalgo.sched.JfrParkCostTest
JAVA_SLOW_RUNTIME := graalgo.runtime.TimerTest graalgo.runtime.GcTortureTest
java-test-classes: build
	$(MAKE) -C internal/backend/truffle out/test-classes/.built
	mkdir -p $(JT_RUNNER) && $(dir $(JT_JAVA))javac -Werror -d $(JT_RUNNER) test/java/ClassListRunner.java

# Every class a runner registers must be in exactly one list.
JAVA_QUARANTINE := test/java/quarantine.txt
JAVA_SLOW_ALL = $(JAVA_SLOW_TRUFFLE) $(JAVA_SLOW_RUNTIME)
java-test-lists-check:
	python3 test/java/check_lists.py --quarantine $(JAVA_QUARANTINE) --slow "$(JAVA_SLOW_ALL)" \
	  internal/backend/truffle/src/test/java/graalgo/test/Runner.java "$(JAVA_FAST_TRUFFLE) $(JAVA_SLOW_TRUFFLE)" \
	  internal/backend/truffle/src/test/java/graalgo/sched/SchedTestRunner.java "$(JAVA_FAST_RUNTIME) $(JAVA_SLOW_RUNTIME)"

# Under gates.py --cover (COVERAGE_AGENT) the classes run instrumented,
# except the ones that assert on the cost of the code they run: the agent
# rewrites that code, so their verdict comes from a plain JVM.
JAVA_TIMED := graalgo.jfr.JfrEventsTest graalgo.sched.JfrParkCostTest graalgo.sched.ForeignBracketCostTest
test-java-fast: java-test-classes java-test-lists-check
	$(call run_java_tests,truffle,$(JT_TRUFFLE_CP),$(JAVA_FAST_TRUFFLE),$(JT_TRUFFLE_PROPS) $(COVERAGE_AGENT))
	$(call run_java_tests,truffle,$(JT_TRUFFLE_CP),$(filter-out $(JAVA_TIMED),$(JAVA_FAST_RUNTIME)),$(COVERAGE_AGENT))
	$(call run_java_tests,truffle,$(JT_TRUFFLE_CP),$(JAVA_TIMED),)

# The goroutine-mode matrix (GG-0074; per-push in `make all`). Carrier mode is
# the default, so every other gate runs it; this target keeps the opt-in
# thread-per-goroutine mode honest and checks what only a mode switch or
# a carrier migration can break: (1) a few goroutine-heavy m1a/m1r/m1c
# programs with -Dgraalgo.sched.goroutines=thread — the scheduler suites run
# in thread mode in test-pin-smoke: every class SchedTestRunner registers, a
# superset of the four this target ran too until 2026-11-25 (LifecycleTest,
# ChannelTest, WakeupRaceStressTest, JfrEventsTest), the same JVM mode;
# (2) goroutine programs in carrier mode under -ea, so Truffle's per-thread assertions
# (EncapsulatingNodeReference) see goroutines migrate between carriers;
# (3) test/m1r/cancel.sh: Context.close(true) of a running program, bounded
# and leak-free, in both modes; (4) test/m1r/leak.sh: successive contexts in
# one JVM leave no thread and no live heap behind (BUG-0052), in both modes;
# (5) test/m1r/batch.sh: the planted hazards of the gates' batch runner
# (test/lib/batchrun.sh: every m1* gate runs its graalgo legs in one JVM);
# (6) graalgo/polyglot's tests in thread mode (ADR-0026 §4: foreign calls,
# their retake and callbacks; test-regression runs them in carrier mode).
THREAD_MODE_M1A := test/m1a/programs/concurrency.go test/m1a/programs/goroutine_panic.go test/m1a/programs/traceback_goroutine.go
THREAD_MODE_M1R := test/m1r/programs/preempt_spin.go test/m1r/programs/select_send_races.go test/m1r/programs/carrier_migration.go test/m1r/programs/callers.go
THREAD_MODE_M1C := test/m1c/programs/sync_contention.go test/m1c/programs/time_timers.go
THREAD_MODE_OPTS = $(GRAALGO_JAVA_OPTS) -Dgraalgo.sched.goroutines=thread
test-goroutine-modes: build java-test-classes graalgo
	GRAALGO_JAVA_OPTS="$(THREAD_MODE_OPTS)" GO="$(GO)" test/m1a/run.sh $(THREAD_MODE_M1A)
	GRAALGO_JAVA_OPTS="$(THREAD_MODE_OPTS)" GO="$(GO)" test/m1r/run.sh $(THREAD_MODE_M1R)
	GRAALGO_JAVA_OPTS="$(THREAD_MODE_OPTS)" GO="$(GO)" test/m1c/run.sh $(THREAD_MODE_M1C)
	GRAALGO_JAVA_OPTS="$(GRAALGO_JAVA_OPTS) -ea" GO="$(GO)" test/m1r/run.sh test/m1r/programs/carrier_migration.go $(THREAD_MODE_M1A)
	GO="$(GO)" test/m1r/cancel.sh
	GO="$(GO)" test/m1r/tools.sh carrier,thread
	GO="$(GO)" test/m1r/leak.sh
	GO="$(GO)" test/m1r/batch.sh
	GRAALGO_JAVA_OPTS="$(THREAD_MODE_OPTS)" GOFLAGS= GOENV=off GOTOOLCHAIN=local \
	  timeout 600 "$(GRAALGO_OUT)/bin/graalgo" test -count=1 -timeout=5m graalgo/polyglot

# Each module's run is logged (exit status ignored: a JVM crash or INFRA
# exit shows up as a class with no CLASS line); quarantine_verdict.py then
# decides. Logs live under the gitignored out/ dirs. Each run is also
# streamed (tee) so a hang or a lost runner leaves its progress in the CI
# log instead of nothing (the CLASS lines carry per-class timings).
JT_SLOW_LOGS := $(JT_BK)/truffle/out/test-tmp/java-slow-truffle.log $(JT_BK)/truffle/out/test-tmp/java-slow-runtime.log
test-java-slow: java-test-classes java-test-lists-check
	rm -f $(JT_SLOW_LOGS)
	-$(call run_java_tests,truffle,$(JT_TRUFFLE_CP),$(JAVA_SLOW_TRUFFLE),$(JT_TRUFFLE_PROPS)) 2>&1 | tee $(word 1,$(JT_SLOW_LOGS))
	-$(call run_java_tests,truffle,$(JT_TRUFFLE_CP),$(JAVA_SLOW_RUNTIME),) 2>&1 | tee $(word 2,$(JT_SLOW_LOGS))
	python3 test/java/quarantine_verdict.py $(JAVA_QUARANTINE) "$(JAVA_SLOW_ALL)" $(JT_SLOW_LOGS)

# Coverage (docs/dev/test-standards.md): the coverage units (test/lib/coverage.py
# UNITS) run instrumented, once, and coverage-report merges what they left and
# checks test/coverage-floors.json. pre-land and CI do both within their gate
# run; `make coverage` runs the units alone.
coverage:
	rm -rf .tmp/coverage
	$(GATES) --ratchet off --cover .tmp/coverage/raw covered
	$(MAKE) coverage-report
coverage-report:
	GRAALVM_HOME="$(patsubst %/bin/java,%,$(JT_JAVA))" python3 test/lib/coverage.py report .tmp/coverage/raw
# The Java coverage no per-push gate collects: the timed classes (whose verdict
# stays test-java-fast's, uninstrumented), the slow runtime classes, and
# GirTests against the truffle module's compile of the GIR sources (the classes
# the report describes).
coverage-java-unit: java-test-classes
	$(call run_java_tests,truffle,$(JT_TRUFFLE_CP),$(JAVA_TIMED) $(JAVA_SLOW_RUNTIME),$(COVERAGE_AGENT))
	$(MAKE) -C internal/backend/gir build
	cd internal/backend/gir && $(JT_JAVA) $(JT_FLAGS) $(COVERAGE_AGENT) -cp "$(JT_BK)/truffle/out/classes:out/classes" \
	  graalgo.gir.GirTests -fuzz 300 ../../toolexec/ir/testdata
test-java-timing: java-test-classes
	-$(call run_java_tests,truffle,$(JT_TRUFFLE_CP),$(JAVA_FAST_TRUFFLE) $(JAVA_SLOW_TRUFFLE),$(JT_TRUFFLE_PROPS))
	-$(call run_java_tests,truffle,$(JT_TRUFFLE_CP),$(JAVA_FAST_RUNTIME) $(JAVA_SLOW_RUNTIME),)

# Behavior snapshots (SPEC §5.9, GG-0036). The committed snapshot
# [test/snapshots/](test/snapshots/)go<VERSION>.json records gc's (the
# REFERENCE toolchain's) observable behavior on the differential corpus
# ([test/differential/corpus/](test/differential/corpus/)), content-addressed
# by program source hash. graalgo is checked against gc's snapshot; its own
# output is never the baseline. See
# [test/snapshots/README.md](test/snapshots/README.md).
#
# `make snapshot` RE-RECORDS gc's behavior: run when a corpus program is
# added/edited or for a toolchain upgrade (then triage any gc drift), and
# commit the result. It never needs graalgo.
#
# `make snapshot-check` (per-push, via `make all`) runs every corpus program
# on the new path (m3-plan D1: backends-newpath.json through
# test/differential/newpath.sh — each program built by `go build -toolexec
# graalgo-tool` with the stdlib fork, the built programs run in one JVM, a
# fresh context each; GRAALGO_BATCH=off: one JVM per program) and compares
# with the gc snapshot. Expected divergences are explicit, reviewed entries
# with a SPEC §5.6 reason code in
# [test/differential/corpus-exclusions.yaml](test/differential/corpus-exclusions.yaml);
# an expected divergence that now matches gc FAILS (stale entry: prune it).
# `-verify-ref gc-a` also re-runs gc and fails if gc no longer matches its
# own snapshot. Exit 3 = infrastructure failure (no verdict).
# Slice: `make snapshot-check SNAPSHOT_PROGRAMS=49_int_arith,50_shifts`.
DH := test/differential
SNAPSHOT_TOOLCHAIN := $(shell $(GO) version 2>/dev/null | awk '{print $$3}')
# /tmp may be a small shared tmpfs: keep go build temps and harness scratch
# dirs on the persistent disk. $(DH)/.tmp is gitignored.
SNAPSHOT_TMP := $(CURDIR)/$(DH)/.tmp
# SNAPSHOT_JOBS: programs built at a time, and batch JVMs (each runs a
# slice of the corpus). Sized to the machine, capped at 4 (CI runners have
# 4 vCPUs). The per-run timeout is 120s. Shared hosts: run with
# SNAPSHOT_JOBS=1 GRAALGO_JAVA_OPTS="-Xmx2g -XX:ActiveProcessorCount=4".
SNAPSHOT_JOBS ?= $(shell n=$$(nproc 2>/dev/null || echo 4); [ $$n -gt 4 ] && echo 4 || echo $$n)
SNAPSHOT_PROGRAMS ?=
# DH_GO pins the gc reference to $(GO)'s root (never whatever `go` is on
# PATH); snapshot_guard asserts both are the pinned release.
SNAPSHOT_GOROOT := $(abspath $(dir $(GO))..)
SNAPSHOT_PIN := $(shell cat tools/stdlib-fork/pinned-version.txt 2>/dev/null)
SNAPSHOT_ENV := TMPDIR="$(SNAPSHOT_TMP)" GOTMPDIR="$(SNAPSHOT_TMP)" \
	GRAALGO_BACKEND_DIR="$(CURDIR)/internal/backend" DH_GO="$(SNAPSHOT_GOROOT)"
define snapshot_guard
	@test "$(SNAPSHOT_TOOLCHAIN)" = "$(SNAPSHOT_PIN)" || { echo "SNAPSHOT: GO=$(GO) is '$(SNAPSHOT_TOOLCHAIN)', pinned reference is '$(SNAPSHOT_PIN)' (tools/stdlib-fork/pinned-version.txt)"; exit 3; }
	@test "$$($(SNAPSHOT_GOROOT)/bin/go version | awk '{print $$3}')" = "$(SNAPSHOT_PIN)" || { echo "SNAPSHOT: DH_GO=$(SNAPSHOT_GOROOT) is not $(SNAPSHOT_PIN)"; exit 3; }
endef
snapshot:
	$(snapshot_guard)
	mkdir -p $(SNAPSHOT_TMP) && cd $(DH) && $(SNAPSHOT_ENV) \
	  $(GO) run ./cmd/diffharness snapshot record \
	  -config backends-newpath.json -corpus corpus -backend gc-a \
	  -corpus-label test/differential/corpus \
	  -out ../../test/snapshots/$(SNAPSHOT_TOOLCHAIN).json \
	  -toolchain $(SNAPSHOT_TOOLCHAIN) -runs 3 -jobs $(SNAPSHOT_JOBS) -timeout 120

snapshot-check: build
	$(snapshot_guard)
	mkdir -p $(SNAPSHOT_TMP) && cd $(DH) && $(SNAPSHOT_ENV) GO="$(GO)" \
	  bash newpath.sh snapshot check \
	  -config backends-newpath.json -corpus corpus -backend graalgo \
	  -snapshot ../../test/snapshots/$(SNAPSHOT_TOOLCHAIN).json \
	  -expected corpus-exclusions.yaml -verify-ref gc-a \
	  $(if $(SNAPSHOT_PROGRAMS),-programs $(SNAPSHOT_PROGRAMS)) \
	  -jobs $(SNAPSHOT_JOBS) -timeout 120

# Oracle validation by mutation of the new path (SPEC §5.7, GG-0034;
# m3-plan G6): tools/mutation applies each curated mutant of
# tools/mutation/mutants.json (node package, runtime, scheduler,
# graalgo.syscall, the -toolexec emitter, the stdlib/ fork) to a scratch
# copy of the tree, rebuilds, and requires the per-push differential gates
# to go red on the mutant's own kill programs (snapshot-check corpus names,
# test/m1a, m1r, m1c, m1d, m1w13 programs); a slice survivor is re-run on
# every one of those gates in full. Exit 1 = unjustified survivor, 3 =
# infra error / red baseline. Nightly in .github/workflows/mutation.yml, not
# per-push (one rebuild per mutant); check-repo validates the set (anchors
# apply exactly once, kill programs exist). MUTANTS=ID,... narrows the run.
MUTATION_WORK ?=
# Programs/JVMs the snapshot gate runs at a time (1: shared host;
# mutation.yml's 4-vCPU runner passes 4).
MUTATION_JOBS ?= 1
mutation: build
	cd tools/mutation && GO="$(GO)" $(GO) run . -repo $(CURDIR) -jobs $(MUTATION_JOBS) \
	  $(if $(MUTATION_WORK),-work $(MUTATION_WORK)) $(if $(MUTANTS),-only $(MUTANTS))

# The standard-library corpus gate (SPEC §5.3 layer 3; manual:
# .github/workflows/stdlib-gate.yml): every
# test/corpus program that imports a package (the import-free ones run
# per push in test-m1a) through test/m1r/run.sh against gc, judged by
# test/corpus/std_gate.py against the reviewed register
# test/corpus/std-register.tsv (DRIFT, STALE and malformed entries fail).
# ~3 min on one job. STDLIB_GATE_REPORT is the per-program report.
STDLIB_GATE_REPORT ?= $(CURDIR)/.tmp/stdlib-gate.report
stdlib-gate: build
	mkdir -p $(dir $(STDLIB_GATE_REPORT)) && : > $(STDLIB_GATE_REPORT)
	st=0; M1R_REPORT="$(STDLIB_GATE_REPORT)" GO="$(GO)" test/m1r/run.sh \
	  $$(python3 test/corpus/std_gate.py list) || st=$$?; \
	  [ $$st -le 1 ] || exit $$st
	python3 test/corpus/std_gate.py judge $(STDLIB_GATE_REPORT)

# Fast Java debug cycle (see internal/backend/fast-cycle/fast-cycle).
# Uses a persistent warm JVM: in-process compilation (~0.5s) and Java test
# runs without JVM startup (~1s).
#   make fast-build          incremental compile of changed files
#   make fast-test TEST=com.foo.Bar [METHOD=testX]  compile + run Java test
fast-build:
	internal/backend/fast-cycle/fast-cycle build

fast-test:
	@test -n "$(TEST)" || (echo "usage: make fast-test TEST=<class> [METHOD=<m>]"; exit 1)
	internal/backend/fast-cycle/fast-cycle test "$(TEST)" $(METHOD)

clean:
	$(MAKE) -C internal/backend/truffle clean

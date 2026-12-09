# AGENTS.md — operating manual for graalgo

This is the working contract for agents (and humans) editing this repo.
**Start at [docs/MAP.md](docs/MAP.md)**: task → place and the pipeline's data
flow. Full annotated tree: [docs/REPO_STRUCTURE.md](docs/REPO_STRUCTURE.md). The
current plan of record is [docs/arch/RECOVERY.md](docs/arch/RECOVERY.md);
[docs/arch/SPEC.md](docs/arch/SPEC.md) is authoritative.

## 1. Environment

- Toolchains (see [docs/dev/ENV.md](docs/dev/ENV.md)):
  `export PATH=~/tools/go/bin:~/tools/graalvm-jdk-25/bin:$PATH
  JAVA_HOME=~/tools/graalvm-jdk-25` — Go go1.27.1 at `~/tools/go`, Oracle
  GraalVM JDK 25 at `~/tools/graalvm-jdk-25`. The Makefiles honor `GO=` and
  `GRAALVM_HOME=`.

## 2. Build & test

**Standing test orders** (owner, 2026-12-04; baseline, gaps and plan:
[docs/dev/test-standards.md](docs/dev/test-standards.md)): branch and line
coverage as close to 100% as possible; tests in parallel as much as possible;
general and property-based whenever possible; never tautological; resource
efficient and fast; never flaky (wait on conditions, never on a guessed
duration); a whole test run under 1 minute is the goal — reshape the
implementation for testability when that is what it takes. Coverage floors
only rise.

- The third-party jars are not in git: builds fetch them and check them
  against the tracked `SHA256SUMS.txt`
  ([lib/LIB.md](internal/backend/truffle/lib/LIB.md)).
- `make all` — the per-push gate, in order: `generate` (the GIR Go/Java
  codecs and the intrinsic and syscall tables), `build` (the Truffle module),
  `snapshot-check`, `check`, `test-pin-smoke` (the scheduler/runtime suite in
  thread mode under `jdk.VirtualThreadPinned`), the module tests
  `test-toolexec` and `test-gir`, then `test-ci` (smoke + `test-jit`, the JIT
  guard), `test-java-fast`, `test-regression` (`go test` through the installed
  launcher, `make graalgo`), `test-examples` (every
  [examples/](examples/README.md) example, built and run through it against
  gc), and the differential gates `test-m1a`
  (import-free corpus vs gc through the `-toolexec` path), `pe-check-m1a`,
  `test-m1w13`, `test-imgcheck`, `test-m1r`, `test-m1c` and `test-m1d` (std
  from upstream's source vs gc: pointer model, descriptor images, leaf
  packages, `sync`/`time`/syscalls, `os`/`reflect`/`fmt`), `test-gotest`
  (`go test` through the toolexec path vs gc), and `test-goroutine-modes`
  (the opt-in thread-per-goroutine mode; every other gate runs the default
  carrier mode, GG-0074); the Makefile header is the exact list. CI
  then fails if `make all` left any modified **or untracked** file
  (`git diff --exit-code` + `git status --porcelain`).
- Every differential gate builds with `-tags=purego,graalgo`, as the product
  launcher does (ADR-0010 DV3, ADR-0026 D8;
  [test/lib/toolexec.sh](test/lib/toolexec.sh)): gates build what the
  product builds.
- `make pre-land` — **the pre-land checklist; a lane runs it in full
  before reporting done**: `make all`'s gates, the coverage units among them
  instrumented (below: each runs once, and that run is both its verdict and
  its coverage), `coverage-java-unit`, `check-links-external` (the
  markdown-links workflow: every external URL, network; local `make
  check` skips them; a 403/429/5xx/timeout that survives the retries is an
  *unverifiable* warning, never a failure — only 404/410/NXDOMAIN fail), `test-diffharness` (ci.yml's harness self-test),
  `test-conformance-affected` (below), then `coverage-report` (the floors;
  ci.yml's coverage job) and CI's drift check. A run that passes all of it on a clean tree
  whose HEAD did not move, unnarrowed (none of the variables [tools/land.sh](tools/land.sh) lists as
  narrowing is set, `$GATE_BASE` included) and without `make -i`, writes the stamp
  `.tmp/preland-ok` (the HEAD sha) that landing requires (§4). The gates run
  through
  [test/lib/gates.py](test/lib/gates.py), which times every gate (wall +
  CPU) and prints the table; `GATE_JOBS=N` runs N gates at once (default
  1 on this shared host; CI uses 2; the network-bound
  `check-links-external` runs beside them without a slot). CI splits the
  list into six parallel jobs (`GATE_SHARD=I/6`, `gates.py --shard`:
  disjoint shards covering the whole list; `gates.py shards 6` prints
  them). Never a hand-picked subset of targets: gates
  share inputs (a new `test/m1a/programs` file is also an input of
  `test-toolexec`'s reference-interpreter differential), so "the gate for
  my area passed" is not evidence. **Conformance** (`make
  test-conformance`: GOROOT/test vs gc; needs a Go with a
  full GOROOT/test tree; `CONFORMANCE_JOBS`, default `SNAPSHOT_JOBS`) is
  in pre-land as `test-conformance-affected`: it runs when the change
  since the forward-only gates' base (`$GATE_BASE`, else the merge-base
  with `origin/master`; working tree and untracked files included)
  touches a path [conformance.yml](.github/workflows/conformance.yml) is
  filtered on, and is skipped otherwise
  ([test/lib/pathfilter.py](test/lib/pathfilter.py); the workflow's
  `paths:` is the only list). Per-push CI outside `pre-land`: only
  `fuzz-newpath.yml` (`make fuzz-newpath`; run it when `test/fuzz/`
  changes).
- **Test cost is a gate too** ([docs/dev/test-profile.md](docs/dev/test-profile.md):
  the per-gate profile, the top costs, the levers). More tests are
  welcome; longer test runs are not. `make test-times` (`TARGETS=...` to
  narrow) prints every gate's wall and CPU time and ratchets the CPU time
  against [test/duration-baseline.json](test/duration-baseline.json):
  locally a gate >1.2x its baseline prints SLOWER; CI fails one >2x + 30 s.
  Baselines are per environment and cache state (dev host vs CI's
  [test/duration-baseline-ci.json](test/duration-baseline-ci.json), warm vs
  `_cold` sections: test-profile.md "Baselines per environment").
  Re-record (`python3 test/lib/gates.py record .tmp/gate-times.json`) only
  for a reviewed, intended cost increase, and say so in the commit. The gc
  leg of the m1* gates is replayed from a content-addressed cache
  (`.tmp/gc-oracle`, [test/lib/gcoracle.sh](test/lib/gcoracle.sh);
  `GC_ORACLE_CACHE=off` forces live gc). Every test cache keys on all
  of its inputs (the scripts' own text included), verifies a sha256
  manifest on load (a damaged entry is a deleted miss: BUG-0012) and never
  stores a timed-out, signal-killed or crashed run. Tiers: `make quick` is the
  inner loop (static repo gates, module suites, slices of the
  differential gates; minutes, never landing evidence); CI off master runs
  only the docs tier for a Markdown-only change; master, `make all` and
  `make pre-land` always run everything.
- **Coverage** is collected by the gates themselves, once
  (`gates.py --cover DIR`, `GATE_COVER`; the units are listed in
  [test/lib/coverage.py](test/lib/coverage.py)): `test-toolexec` (its
  end-to-end tests building `-cover` binaries), `test-java-fast` (all but the
  classes that time the code they run), the differential gates (not
  `snapshot-check`) and `coverage-java-unit`, the Java ones under the pinned
  JaCoCo agent ([tools/coverage/lib/](tools/coverage/lib/LIB.md)). A failure
  under instrumentation is a failure. `coverage-report` then needs every
  unit passed *and* its data (a unit that recorded none fails), merges and
  checks the floors (CI: the `coverage` job over the six shards' parts);
  `make coverage` runs the units alone, then the report. `make all` is
  uninstrumented. Per-package floors in
  [test/coverage-floors.json](test/coverage-floors.json) (suites `go-full`:
  statement and line; `java-full`: line and branch). Results in
  `.tmp/coverage/` (`java.xml`, `*-full.json`). `test-toolexec`
  checks the free `go-unit` floors on every `make all`.
  A package below its floor, a new package without one, or a floor without a
  package fails; `python3 test/lib/coverage.py record <suite> <measured.json>`
  raises floors (the minimum over the given runs, minus the suite's slack);
  lowering or removing one needs `--reason` and `check-repo` enforces that
  against the git base.
- `make check` — the static gates: the Truffle module's placeholder,
  debug-leftover, `java.net`, off-heap/NIO (only
  `graalgo.syscall` may use `MemorySegment`/`Arena`/`java.nio.channels`) and
  pin-surface grep gates; dead-path; repo gates (`check-repo`: tracked-file
  size/binary gate, gofmt (`check_gofmt.py`), doc-path existence, GG-id existence, BUG-id uniqueness and
  existence (`check_bug_ids.py`: one `docs/dev/bugs.md` row per id, every
  cited id has its row), Makefile `.PHONY`/header consistency, placeholder/TODO
  and stub ratchets (`unimplemented`, `Unsupported`/`unsupportedf`), the
  no-bridges gate, the exclusion registers (§3), the stdlib fork's exclusion
  list ([tools/stdlib-excl](tools/stdlib-excl/)), the mutation set's
  applicability, no gate `go test` under cmd/go's result cache
  ([check_go_test_cache.py](.github/scripts/check_go_test_cache.py): the
  cache sees neither inputs outside a test's module nor what its
  subprocesses read, so every invocation is `-count=1`, `-c` or `-fuzz`, or
  says why it is cached; BUG-0210), every `test_*.py` of the gate
  directories (each gate has a planted-violation test), markdown links,
  `tools/req`'s tests and `lint` (rules (a)–(f))).
- **Forward-only gates** compare against a base: `$GATE_BASE` (CI: the
  push's `before` sha or the PR base), else the merge-base with
  `origin/master`. The no-bridges gate inspects every commit since the
  base; ratchet budgets may not rise above the base's; `LOCKED-TEXT.sum`
  lines are only added and requirement statuses never move back (`req
  lint` rule (f)); `req seal` is one-shot.
- `make test-java-slow` — the slow Java classes (the weekly CI
  `full-suite` job, Mondays; it caps every JVM heap via `JAVA_TEST_OPTS` /
  `GRAALGO_JAVA_OPTS` and runs `make test-typeparam` with 2 batch JVMs
  (`TYPEPARAM_JOBS`), because 4 uncapped JVMs starved the 16 GB runner; it streams a `[watch]`
  memory sampler and uploads its logs even on failure). Known
  failures are listed in [test/java/quarantine.txt](test/java/quarantine.txt)
  (class, reason, owner — a RECOVERY.md track/work-package id or
  `lane:<name>` —, expiry — a future date or a RECOVERY.md milestone —;
  validated by `make java-test-lists-check`); the target fails on any failure
  outside the quarantine **and** on a quarantined class that now passes.
- `make test` — the full suite, `test-java-fast` + `test-java-slow` +
  `test-typeparam` (GOROOT/test/typeparam vs gc, judged
  against [typeparam-exclusions.yaml](test/differential/typeparam-exclusions.yaml))
  + `test-gotest-std` (std's own tests through `go test` on the toolexec path,
  over the list and exclusions of [std.txt](test/gotest/std.txt))
  + `test-m1d-slow` ([test/m1d/slow/](test/m1d/slow/): the CPU-heavy m1d
  programs, a TLS + HTTP/2 round trip)
  (the Java classes: every
  class `graalgo.test.Runner` and `graalgo.sched.SchedTestRunner` register,
  judged against the quarantine): never per-push, never on a shared host without
  asking; the weekly CI `full-suite` job runs it. (Nightly: `mutation.yml`
  — `make mutation`, the mutation oracle: every mutant of
  `tools/mutation/mutants.json` must turn the per-push differential gates
  red on its kill programs; `check-repo` keeps every anchor applicable —,
  `fuzz-soak.yml` (4a: the program generator in batches until the
  deadline; 4b: `testing.F` replay), `fuzz-newpath.yml` — `make
  fuzz-newpath`, the differential fuzzer — and
  `compile-health.yml` — `make pe-report`, failed compilations and deopt
  churn of the realistic programs; the layer-3 `stdlib-gate.yml` — `make
  stdlib-gate`, the `test/corpus` programs with imports vs gc against
  the register `test/corpus/std-register.tsv` — is manual-only until
  BUG-0033 closes.)
- Per-module Go tests: `go test -count=1 ./...` inside the module's own
  directory (each of `internal/toolexec`, `test/differential`, `tools/*`, …
  has its own `go.mod`); without `-count=1` a `(cached)` pass proves
  nothing (BUG-0210).

## 3. Snapshots and expected divergences

- [test/snapshots/](test/snapshots/) records **gc's** behavior on the
  differential corpus — never graalgo's. `make snapshot` re-records gc and
  runs only when a corpus program changes or on a toolchain upgrade.
- `make snapshot-check` runs the corpus on graalgo (each program
  built by `go build -toolexec graalgo-tool` with the stdlib fork, the
  built programs in one JVM, a fresh context each:
  [backends-newpath.json](test/differential/backends-newpath.json)) and fails on any divergence from gc's snapshot. A known graalgo divergence is a reviewed,
  reason-coded (SPEC §5.6: `backend-specific`, `unspecified-behavior`,
  `deferred-parity`) entry in
  [test/differential/corpus-exclusions.yaml](test/differential/corpus-exclusions.yaml);
  graalgo bugs carry an id from [docs/dev/bugs.md](docs/dev/bugs.md), and
  each entry pins the `signature:` of its divergence (a listed program that
  diverges in a new way is DRIFT; an unpinned one fails). A listed program
  that now matches gc fails as STALE. A failure that only an infra retry
  makes pass is counted against `-retry-budget` (default 0): flakes are
  bugs. **Never run
  `make snapshot` to silence graalgo** — it cannot (it records gc), and an
  exclusion without review is the same lie.
- `make check` enforces the register rules (`diffharness registers`):
  every `deferred-parity` entry cites a `BUG-NNNN` row of bugs.md, every
  cited id exists, and every individual entry of a differential register
  pins its `signature:` — or says `signature: unpinned (<why>)` when the
  divergence text is not reproducible (timings, timestamps) or the file
  never runs.
- The same rules hold for
  [srctest-exclusions.yaml](test/differential/srctest-exclusions.yaml),
  [typeparam-exclusions.yaml](test/differential/typeparam-exclusions.yaml)
  and [tools/stdlib-fork/exclusions.yaml](tools/stdlib-fork/exclusions.yaml).
- **Timing-dependent programs.** A listed program that is a wall-clock check
  (a timeout, a "too slow" assertion: its outcome follows host speed and
  load, so a perf win or a faster runner makes it match gc) carries
  `timing: true`: matching gc is reported `TIMING` ("passes
  (timing-dependent)"), not STALE, while a divergence is still judged by
  the entry's signature. The marker needs a `BUG-NNNN` in the detail and a
  signature, and the count of marked entries is the shrink-only
  `timing-excl` ratchet (`.github/scripts/ratchet_budget.json`): never use
  it for a program that fails for any other reason.
- **A timeout of the reference (gc) is INFRA, never a divergence.** gc
  is the oracle: if it times out (a slow runner) the harness retries once
  with 2x the timeout, and if it still times out the program is `INFRA`
  (exit 3, fails loudly; never compared, never masked by an exclusion
  entry). Only a graalgo-side timeout can diverge. Programs importing
  `os/exec` (they run the go tool) get a 4x per-program timeout
  (`test/differential/internal/harness/runner.go`: `RunReference`).

## 4. Worktrees and commits

- The integration checkout is `~/dev/graalgo` on `master`, which advances by
  **fast-forward merges only**; never edit, build or commit there (its own
  files: the lane worktrees inside it are not part of it).
- One git worktree + branch per lane, **inside** the integration checkout at
  `.worktrees/<lane>` (`cd ~/dev/graalgo && git worktree add
  .worktrees/<lane> -b wt/<area>/<lane> master`). `/.worktrees/` is
  gitignored and local-only: the checkout stays `git status`-clean, no gate
  scans it (planted test `.github/scripts/test_worktrees_ignored.py`), and
  nothing may delete it — never `git clean -x` there without
  `-e '!.worktrees'`. Lanes started before 2026-11-25 used
  `~/dev/graalgo-wt/<lane>` (moved with `git worktree move`).
  Work only in your worktree; the coordinator fast-forwards `master`, with
  `tools/land.sh <branch>` run in the integration checkout and by no other
  means: it refuses unless the branch's worktree holds the `make pre-land`
  stamp of exactly the branch's HEAD (a report of a green run is not
  evidence; planted test `.github/scripts/test_land.py`). A
  non-fast-forward means you rebase in your worktree and re-verify.
- **Batch landing.** When several lanes are ready, the coordinator stacks
  them on one integration branch (its own worktree), runs one `make pre-land`
  on the combined tip and lands that branch with `tools/land.sh`. Only on red
  does it bisect (pre-land of a prefix of the stack) to find the lane to drop
  or fix. One pre-land per wave, not one per lane per landing.
- CI runs only for `master` (and PRs into it): every workflow's `push` /
  `pull_request` trigger is `branches: [master]`
  ([check_workflow_triggers.py](.github/scripts/check_workflow_triggers.py),
  in `make check`). Pushing other branches costs nothing and proves nothing.
- Commit with **explicit pathspecs**; never `git add -A` or a bare
  `git commit -a`. Never `git stash` in a tree someone else may be using.
- [docs/dev/bugs.md](docs/dev/bugs.md) merges with git's union driver
  ([.gitattributes](.gitattributes)): lanes append rows in parallel without
  conflicts. After a rebase or cherry-pick run `python3
  .github/scripts/check_bug_ids.py`: a row both sides edited appears twice and
  is merged by hand.
- Push only when the coordinator asks; watch CI to a verdict before calling
  a lane done. A lane's report states that `make pre-land` passed (with
  its duration and the stamped sha) on the commit it hands over.
- The coordinator watches **every** workflow of every push to `master`
  (`gh run list --commit <sha>`) to a verdict before the next merge; a
  red `master` is fixed (or the push reverted) before anything else
  lands. Scheduled workflows count too: after every merge wave and at
  least daily the coordinator runs
  [ci_status.sh](.github/scripts/ci_status.sh) (latest run per
  workflow/event on `master`, exit 1 on any red not superseded by a
  later green schedule/dispatch run of the same workflow on a commit at
  or after it) and turns every red row into lane work the same day.

## 5. Correctness contract

- **Test standards** (§2's standing orders;
  [test-standards.md](docs/dev/test-standards.md)): a change ships with tests
  that reach its new lines and branches; prefer a property over an example
  (a reference model, gc as oracle, a round trip), with a fixed or printed
  seed; a test waits on the condition it needs, never on a guessed duration;
  no coverage floor is lowered to make room for untested code.
- Observable behavior is defined by `gc`. Any change that can alter
  behavior runs the differential probe for the affected area (a
  `SNAPSHOT_PROGRAMS=` slice of `make snapshot-check`, the relevant corpus
  runner) and shows no new divergence.
- Tests are never tautological: every test (and every gate) must be
  demonstrably capable of failing — gates ship with a test that plants the
  violation they guard. If a bug escapes, hunt the error class and patch the
  process, not just the instance.
- Done means: spec exists; no placeholders; gates green; independent review
  findings remediated and re-tested.
- **Periodic global reviews**: at each milestone (and at least weekly while
  lanes are active) an independent reviewer audits the whole tree against
  SPEC and this file; findings become lane work items with tests, not
  notes.

## 6. Generality and upstream

- Fixes are **structural, never name-keyed**: never special-case a
  package, symbol, or test name.
- **Upstream Go is never modified.** [stdlib/patches/](stdlib/patches/)
  holds minimal diffs when a package cannot compile unmodified.
- **The standard library is compiled from upstream's source and never
  reimplemented**, in Go or in Java. The no-bridges gate
  ([.github/scripts/check_no_bridges.py](.github/scripts/check_no_bridges.py))
  rejects added `synth_*.go` stand-ins, package-name conditionals and panic
  stubs.

## 7. Resources and hygiene (shared host)

- Every heavy command runs under `nice -n 19` (`nice -n 10` for short
  interactive builds). One JVM / heavy process at a time per lane; JVMs with
  `-Xmx2g -XX:ActiveProcessorCount=4` (`GRAALGO_JAVA_OPTS`,
  `JAVA_TEST_OPTS`); `make -j2` at most; `SNAPSHOT_JOBS=1` for snapshot
  slices. Kill stray processes you started.
- JVM crash logs go to scratch, never the repo:
  `-XX:ErrorFile=<scratch>/hs_err_pid%p.log`. Scratch lives outside the
  tree (or in a gitignored `.tmp/`); `git status` is clean when a lane
  ends.
- No debris: no `hidden_files/`, build outputs, binaries, archives, JFR
  recordings or logs > 1 MB in git (the size/binary gate enforces it;
  exceptions go in
  [.github/scripts/large_files_allowlist.txt](.github/scripts/large_files_allowlist.txt)
  with a reason). Per-run evidence goes in commit messages.
- Performance: treat every commit as performance-sensitive — no accidental
  quadratic paths, no hot-path allocations, no synchronized I/O in the
  scheduler loop.
- Java/Truffle practices: anything that can be
  `final`, `static final` or a record is; Truffle annotations are used
  wherever they apply (truffle-design §11). `NodeConventionsTest` (in
  `make test-java-fast`) enforces the class-file-visible rules over
  `graalgo.go.*` and the runtime packages; exceptions live in its shrink-only
  allowlist with a reason ([truffle-design §16](docs/arch/truffle-design.md)).

## 8. Docs

[docs/REPO_STRUCTURE.md](docs/REPO_STRUCTURE.md) is the authoritative map.
Docs are part of the change: add/move a directory → update the map in the
same commit. Every repo path written in a doc must exist
(links checked by
[check_markdown_links.py](.github/scripts/check_markdown_links.py),
backticked paths by `check_doc_paths.py` in `make check`); mark a path that
does not exist yet as "(planned)".

## 9. Truffle work (standing order)

- All work touching the Truffle runtime (design, nodes/DSL, optimization and PE diagnosis, tests/CI modes, interop, tooling, Native Image, upgrades, reviews) MUST apply the skill `implementing-truffle-languages:implementing-truffle-languages` (playbook, outside the repo: `~/.claude/skills/synced/350a013d-75ee-4e70-bf7b-1d06ee3d77bd_15e2d836-7958-43b4-ad91-c9a2e0ddb880/implementing-truffle-languages/SKILL.md`).
- Lane briefs and reviewers cite its §17 checklist, §15 test matrix and §16 diagnosis order; findings are reported as file:line → violated invariant → consequence → fix.
- Check the pinned Truffle version (jars 25.0.4.1.1) against the playbook's §18 before giving API-level advice.
- The current audit, its findings and work packages: [docs/arch/truffle-audit.md](docs/arch/truffle-audit.md).
- graalgo is unreleased and greenfield: backwards compatibility is never a constraint; prefer redesign and deletion over accommodation.

#!/usr/bin/env bash
# test/jit/run_pe_guard.sh — JIT regression guard (lane T0.B; on the new
# path since m3-plan D3).
#
# Builds test/jit/peguard/main.go through graalgo-tool with the
# standard-library fork (test/lib/toolexec.sh) and runs the linked bundle on
# the new node package with the Truffle compiler traced, in two modes:
#   hot     — default tier thresholds: the guard* functions compile after
#             warm-up with their inline caches filled (specialized code);
#             the low OSR threshold makes main's 3000-iteration loop OSR.
#   breadth — CompileImmediately: every call target the program executes
#             (including the upstream fmt/strings/reflect/sync code it
#             drags in) is compiled on first call.
# Either mode fails the guard when
#   - any compilation fails (opt failed: e.g. PermanentBailoutException
#     "Too deep inlining" because partial evaluation followed a runtime
#     helper into JDK code, or a frame that escapes PE), or
#   - the program output differs from test/jit/peguard/expected.txt
#     (gc's output, recorded with `go run`) — it includes whether the
#     compiled guardValues and guardPtrs allocate (runtime.MemStats.TotalAlloc
#     over 409,600 and 25,600 elements: gc 0, the regressions about 100 bytes
#     an element and 128 bytes a pair, the bound 1 byte an element;
#     docs/arch/performance.md §8.8, §8.9);
#   - guardGoto and guardCont (a goto loop and a loop left by continue,
#     holding a pointer and a struct value per pass) allocate when compiled
#     (performance.md §8.12; guardCont planted with graalgo.go.keepDeadSlots),
#     or guardGoto allocates under graalgo.go.keepDeadSlots alone (§8.13: the
#     strip keeps the kept slot's values virtual, so a lost goto strip fails
#     it; planted with graalgo.go.gotoPolls=back, a poll at every backward
#     jump). The strip also masks a lost dead-slot clear in goto blocks
#     (about one allocation a strip of up to 1024 jumps): goto_slots.go
#     (test/m1a) pins the clearing's semantics, regexscan its cost, or
#     guardWide's encoding/binary word reads are not combined into one read
#     each (its graph against one built with graalgo.go.noWideLoads), or the
#     inlined callees of guardPoll or the forward jumps of guardJumps poll
#     (§8.13: their graphs against ones built with graalgo.go.pollInlined and
#     graalgo.go.gotoPolls=all);
#   - (every mode) a package's variable object is not a constant of a
#     compiled function: graalgo.go.assertConstantGlobals turns that into a
#     failed compilation (§8.10; planted with graalgo.go.dynamicProcess);
# the hot mode also fails when a guard* function or an OSR loop never
# finishes compiling (a silent fallback to the interpreter is a
# regression too). Compilation is synchronous (BackgroundCompilation=
# false), so every compile is finished — and traced — before the program
# continues, independent of machine load. pe-check-m1a covers the benchmark
# set and the std paths under ExitVM; this guard adds the named-function and
# OSR checks and the CompileImmediately breadth over the whole program.
#
# The guard also fails, with a message naming the cause rather than a
# misleading output diff, when
#   - the program crashes (non-zero exit: the tail of its stderr is
#     printed), or
#   - the JVM has no optimizing Truffle runtime (Truffle fell back to the
#     interpreter-only runtime: wrong JDK, JVMCI disabled, jars missing) —
#     nothing can compile there, so every other check would be noise.
#
# Env: GO, GRAALVM_HOME, PEGUARD_JAVA_OPTS (default -Xmx2g
# -XX:ActiveProcessorCount=4). Exit: the infra.sh contract.
# Requires `make build`.
set -euo pipefail
HERE="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../lib/infra.sh
. "$HERE/../lib/infra.sh"
ROOT="$GRAALGO_ROOT"
GUARDS="guardCall guardLoop guardIface guardIface8 guardStruct guardValues guardPtrs guardAppend guardMap guardDefer guardUnsafe guardGlobals guardWhile guardWide guardGoto guardCont guardPoll guardJumps"

infra_setup_go
GRAALVM_HOME="${GRAALVM_HOME:-$HOME/tools/graalvm-jdk-25}"
export GRAALVM_HOME
RUNNER="$ROOT/internal/backend/graalgo-bundle-run"
[ -f "$ROOT/internal/backend/truffle/out/classes/graalgo/launcher/BundleMain.class" ] \
  || infra_die "backend not built (BundleMain missing) — run \`make build\` at the repo root"
infra_mktemp peguard
WORK="$TMP"
# shellcheck source=../lib/toolexec.sh
. "$ROOT/test/lib/toolexec.sh"
toolexec_setup
PROG="$WORK/peguard.bin"
( cd "$HERE/peguard" && toolexec_build_files "$PROG" "$RUNNER" main.go ) \
  || infra_die "graalgo-tool build of peguard failed"

fail=0
# run_mode <name> <extra -D options...>
run_mode() {
  local mode="$1"; shift
  local out="$WORK/$mode.out" err="$WORK/$mode.err" status=0
  GRAALGO_JAVA_OPTS="${PEGUARD_JAVA_OPTS:--Xmx2g -XX:ActiveProcessorCount=4} \
 -Dpolyglot.engine.TraceCompilation=true \
 -Dpolyglot.engine.CompilationFailureAction=Print \
 -Dpolyglot.engine.BackgroundCompilation=false $*" TMPDIR="$WORK" \
    timeout 300 "$PROG" >"$out" 2>"$err" || status=$?
  if grep -q 'uses a fallback runtime that does not support runtime compilation' "$err"; then
    echo "peguard[$mode]: FAIL: the JVM has no optimizing Truffle runtime (fallback" >&2
    echo "  interpreter-only runtime), so nothing can be compiled. Use the pinned" >&2
    echo "  Oracle GraalVM JDK 25 (docs/dev/ENV.md) with JVMCI enabled. Truffle says:" >&2
    grep -m1 'The following cause was found' "$err" | sed 's/^/  /' >&2 || true
    exit "$INFRA_EXIT"
  fi
  if [ "$status" -ne 0 ]; then
    echo "peguard[$mode]: program exited $status; stderr tail:" >&2
    grep -v '^\[engine\] opt \|^Picked up JAVA_TOOL_OPTIONS' "$err" | tail -n 15 | cut -c1-300 | sed 's/^/  /' >&2 || true
    fail=1
  fi
  if ! cmp -s "$out" "$HERE/peguard/expected.txt"; then
    echo "peguard[$mode]: output differs from gc (expected.txt):" >&2
    diff "$HERE/peguard/expected.txt" "$out" | head -5 >&2 || true
    fail=1
  fi
  if grep -q '^\[engine\] opt failed' "$err"; then
    echo "peguard[$mode]: compilation failures:" >&2
    grep '^\[engine\] opt failed' "$err" | cut -c1-240 >&2
    # The first graalgo frames of each failure's inlining stack name the
    # node or helper that partial evaluation should not have entered.
    grep -A400 '^\[engine\] opt failed' "$err" | grep -m 12 '^graalgo\.\|at graalgo\.' >&2 || true
    fail=1
  fi
  nfailed="$(grep -c '^\[engine\] opt failed' "$err" || true)"
  echo "peguard[$mode]: $(grep -c '^\[engine\] opt done' "$err" || true) compilations, $nfailed failed"
}

# Every mode asserts that a package's variable object is a constant of the
# compiled code (graalgo.go.assertConstantGlobals: Mem.Globals).
GLOBALS=-Dgraalgo.go.assertConstantGlobals=true
run_mode hot -Dpolyglot.engine.OSRCompilationThreshold=1024 $GLOBALS
for g in $GUARDS; do
  if ! grep -q "^\[engine\] opt done .*main\.$g[[:space:]]" "$WORK/hot.err"; then
    echo "peguard[hot]: $g was never compiled" >&2
    fail=1
  fi
done
if ! grep -q '^\[engine\] opt done .*<OSR>' "$WORK/hot.err"; then
  echo "peguard[hot]: no loop was OSR-compiled" >&2
  fail=1
fi
# The package variable initializers (`<pkg>.init·vars`: unicode's tables
# are thousands of composite literals) run once and never compile under
# normal tiering; compiled eagerly, unicode's alone takes > 100 s of partial
# evaluation. They are excluded from the breadth run (CompileOnly `~`
# exclusion), every other executed call target compiles.
run_mode breadth -Dpolyglot.engine.CompileImmediately=true '-Dpolyglot.engine.CompileOnly=~init·vars' $GLOBALS

# The planted violation (the guard can fail): the hot run under a graph-size
# limit every guard exceeds must report failed compilations.
if [ "$fail" -eq 0 ]; then
  run_mode plant -Dpolyglot.engine.OSRCompilationThreshold=1024 -Dpolyglot.compiler.MaximumGraalGraphSize=100 2>/dev/null
  if [ "$nfailed" -eq 0 ]; then
    echo "peguard: the planted violation (MaximumGraalGraphSize=100) failed no compilation — the guard cannot fail" >&2
    fail=1
  else
    fail=0
  fi
  # The allocation checks' planted violations, one run each, so that each
  # proves its own check can fail: without dead-slot clearing
  # (graalgo.go.keepDeadSlots) the compiled guardValues allocates (and so does
  # guardPtrs) and guardCont, while guardGoto must not: since §8.13 only a
  # strip's last backward jump polls, and partial escape analysis
  # materializes the values a kept slot merges on that path alone. A lost
  # strip fails that check, as the plant gotoback shows (every backward jump
  # polls: graalgo.go.gotoPolls=back); with the canonical pointer at a run-time offset
  # (graalgo.go.canonicalPtr) the compiled guardPtrs does and guardValues not;
  # with an interface inline cache of 7 entries (graalgo.go.ifaceCacheLimit)
  # guardIface8's site goes megamorphic and allocates an argument array a call.
  if [ "$fail" -eq 0 ]; then
    run_mode keepdead -Dpolyglot.engine.OSRCompilationThreshold=1024 -Dgraalgo.go.keepDeadSlots=true 2>/dev/null
    run_mode gotoback -Dpolyglot.engine.OSRCompilationThreshold=1024 -Dgraalgo.go.keepDeadSlots=true \
      -Dgraalgo.go.gotoPolls=back 2>/dev/null
    run_mode canonptr -Dpolyglot.engine.OSRCompilationThreshold=1024 -Dgraalgo.go.canonicalPtr=true 2>/dev/null
    # (noWideLoads, pollInlined and gotoPolls=all are the graph-size plants
    # below; they change no allocation.)
    run_mode icache7 -Dpolyglot.engine.OSRCompilationThreshold=1024 $GLOBALS -Dgraalgo.go.ifaceCacheLimit=7 \
      -Dgraalgo.go.noWideLoads=true -Dgraalgo.go.pollInlined=true -Dgraalgo.go.gotoPolls=all 2>/dev/null
    fail=0 # run_mode failed them on the planted output; the verdict is the lines below
    for want in 'keepdead guardValues false' 'keepdead guardGoto true' 'keepdead guardCont false' \
        'gotoback guardGoto false' \
        'canonptr guardPtrs false' 'canonptr guardValues true' \
        'icache7 guardIface8 false' 'icache7 guardValues true'; do
      set -- $want
      if ! grep -qx "$2 allocation-free: $3" "$WORK/$1.out"; then
        if ! grep -q "^$2 allocation-free: " "$WORK/$1.out"; then
          echo "peguard: under $1, $2 reported no allocation (the run crashed or diverged first)" >&2
        elif [ "$3" = true ] && [ "$2" = guardGoto ]; then
          echo "peguard: under keepDeadSlots the compiled guardGoto allocates — its goto loop no longer polls once per strip (§8.13)" >&2
        else
          echo "peguard: under the planted violation $1, $2 allocation-free is not $3 — the allocation check cannot fail" >&2
        fi
        fail=1
      fi
      # A guard that allocates because it never compiled proves nothing.
      if ! grep -q "^\[engine\] opt done .*main\.$2[[:space:]]" "$WORK/$1.err"; then
        echo "peguard: under the planted violation $1, $2 did not compile" >&2
        fail=1
      fi
    done
  fi
  # Graph-size checks, each against a planted run (icache7's, with hot's
  # flags otherwise; none of these guards makes an interface call), both from
  # the same deterministic, synchronous compilation of the same program; only
  # the root compilation counts, not an OSR one. The compiled guard's partially
  # evaluated graph must be at most 4/5 of the planted one's:
  #   guardWide   load combining (§8.12): without it (noWideLoads) the per-byte
  #               loads, bounds checks, shifts and ORs (measured 1.376 larger);
  #   guardPoll   no poll at inlined entries (§8.13): with them (pollInlined)
  #               a volatile read and a slow-path call per inlined callee
  #               (measured 232 against 521 nodes);
  #   guardJumps  no poll at forward jumps (§8.13): with a poll at every jump
  #               (gotoPolls=all; measured 193 against 341). That backward
  #               jumps poll once per strip is keepdead's guardGoto check:
  #               with a poll at each (gotoback) it allocates.
  if [ "$fail" -eq 0 ]; then
    # ir <guard> <mode>: the guard's last Tier 2 root graph size in the mode's trace.
    ir() { grep "^\[engine\] opt done .*main\.$1[[:space:]]*|Tier 2|" "$WORK/$2.err" \
      | sed -n 's/.*|IR *\([0-9]*\)\/.*/\1/p' | tail -n 1; }
    for g in guardWide guardPoll guardJumps; do
      with="$(ir "$g" hot)" without="$(ir "$g" icache7)"
      echo "peguard: $g Tier 2 graph: $with nodes, $without planted"
      if [ -z "$with" ] || [ -z "$without" ] || [ $((with * 5)) -gt $((without * 4)) ]; then
        echo "peguard: $g's graph is not at most 4/5 of the planted one's ($with nodes, $without planted)" >&2
        fail=1
      fi
    done
  fi
  # The constant-globals check's planted violation: with the context's run
  # read as a load compiled code cannot fold (graalgo.go.dynamicProcess, the
  # volatile field it was), no package's variable object is a constant, and
  # guardGlobals' compilation must fail.
  if [ "$fail" -eq 0 ]; then
    run_mode dynproc -Dpolyglot.engine.OSRCompilationThreshold=1024 $GLOBALS -Dgraalgo.go.dynamicProcess=true 2>/dev/null
    fail=0 # run_mode failed it on the planted failure; the verdict is below
    if ! grep -q '^\[engine\] opt failed .*main\.guardGlobals[[:space:]]' "$WORK/dynproc.err"; then
      echo "peguard: under the planted violation (graalgo.go.dynamicProcess) guardGlobals compiled — the constant-globals check cannot fail" >&2
      fail=1
    fi
  fi
fi

if [ "$fail" -ne 0 ]; then
  echo "peguard: FAIL" >&2
  exit "$DIVERGENCE_EXIT"
fi
echo "peguard: OK (no compilation failed)"

#!/usr/bin/env bash
# test/examples/run.sh GRAALGO_HOME — the examples gate (`make test-examples`;
# examples/README.md): every example under examples/ is a
# self-contained Go module that builds and runs through the installed
# launcher, as a user would, and prints what its expected/ files say. The gc
# toolchain runs the same example and must print the same, so an expected file
# can neither drift from gc nor hide a graalgo divergence.
#
# Per example (a directory with a go.mod; one without is a "(planned)" README):
#   expected/run.out [expected/status]
#                 stdout and exit status of the program with the `args` and
#                 `stdin` files of the example (both optional). Built with
#                 `graalgo build`, the built programs of all examples run in ONE
#                 JVM (test/lib/batchrun.sh); an example with a `via-go-run`
#                 file runs through `graalgo run .` instead.
#   expected/test.out
#                 `go test` with the lines of `testargs` (default -v), times,
#                 the CPU banner and benchmark numbers normalized, through
#                 `graalgo test`; for an example with *_test.go files.
#   Host.java     an embedder (examples/embed-go-in-java): compiled against the
#                 runtime and run on its JVM through `graalgo-bundle-run
#                 --host`, with the Go program built from the example as its
#                 argument; compared to expected/run.out only (gc cannot run a
#                 Java host).
#   graalgo-only  a program that needs graalgo (graalgo/polyglot; ADR-0026 D8):
#                 gc builds its `!graalgo` twin, which is not run; the graalgo
#                 build runs (in its own launch when its capabilities need one:
#                 test/lib/batchrun.sh) and is compared to expected/run.out.
# UPDATE_EXAMPLES=1 rewrites the expected files from gc (never from graalgo; a
# Host.java or graalgo-only example's expected file is its own and is never
# rewritten).
#
# Planted failure: the first plain example's gc output against a corrupted copy
# of its expected file must be reported as failing — or the gate fails.
#
# Cost: every JVM maps a class-data-sharing archive (test/lib/jvmcds.sh; the
# same classes, about a third of the CPU), so a new JVM leg costs little only
# if it keeps the runner's class path as its prefix.
#
# Env:   GO, GRAALVM_HOME, GRAALGO_TMP (see test/lib/infra.sh),
#        GRAALGO_JAVA_OPTS (JVM flags), GRAALGO_CDS=off
# Exit:  the infra.sh contract (0 pass, 1 failure, 2 usage, 3 infra).
set -uo pipefail
HERE="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../lib/infra.sh
. "$HERE/../lib/infra.sh"
# shellcheck source=../lib/batchrun.sh
. "$HERE/../lib/batchrun.sh"
# shellcheck source=../lib/jvmcds.sh
. "$HERE/../lib/jvmcds.sh"
[ $# -eq 1 ] || { echo "usage: test/examples/run.sh GRAALGO_HOME" >&2; exit 2; }
GRAALGO_HOME_DIR="$(cd -- "$1" 2>/dev/null && pwd)"
GRAALGO="$GRAALGO_HOME_DIR/bin/graalgo"
RUNNER="$GRAALGO_HOME_DIR/libexec/graalgo-bundle-run"
[ -x "$GRAALGO" ] || infra_die "no graalgo installation at $1 (run \`make graalgo\`)"
[ -x "$RUNNER" ] || infra_die "no runner at $RUNNER"
infra_setup_go
GRAALVM_HOME="${GRAALVM_HOME:-$HOME/tools/graalvm-jdk-25}"
export GRAALVM_HOME
ROOT="$GRAALGO_ROOT/examples"

infra_mktemp examples
mkdir -p "$TMP/gotmp" "$TMP/gg" "$TMP/gc" "$TMP/out"
export GOTMPDIR="$TMP/gotmp" GOFLAGS= GOENV=off GOTOOLCHAIN=local
unset CGO_ENABLED GRAALGO_HOME GRAALGO_RUNNER GRAALGO_STUB
TIMEOUT=300
JOBS=2
cds_build() { "$GRAALGO" build -o "$1" .; }

mapfile -t EXAMPLES < <(cd "$ROOT" && for d in */; do [ -f "$d/go.mod" ] && echo "${d%/}"; done)
[ ${#EXAMPLES[@]} -gt 0 ] || { echo "EXAMPLES: no example with a go.mod under $ROOT (zero cases is not a pass)"; exit 1; }

FAILURES=0
LEGS=0 # outputs compared with an expected file
fail() { echo "EXAMPLES FAIL $*"; FAILURES=$((FAILURES + 1)); }

has_main() { grep -qs '^package main$' "$ROOT/$1"/*.go; }
has_tests() { [ -n "$(find "$ROOT/$1" -name '*_test.go' -print -quit)" ]; }
is_host() { [ -f "$ROOT/$1/Host.java" ]; }
graalgo_only() { [ -f "$ROOT/$1/graalgo-only" ]; }
# lines_of <file> <array name>: one argument per line, [] when absent.
lines_of() { local -n out="$2"; out=(); [ -f "$1" ] && mapfile -t out <"$1"; return 0; }
# test_args <example> <array name>: the flags of `go test`, -v by default.
test_args() { lines_of "$ROOT/$1/testargs" "$2"; local -n out="$2"; [ ${#out[@]} -gt 0 ] || out=(-v); return 0; }
stdin_of() { if [ -f "$ROOT/$1/stdin" ]; then echo "$ROOT/$1/stdin"; else echo /dev/null; fi; }
expected_status() { if [ -f "$ROOT/$1/expected/status" ]; then tr -d '[:space:]' <"$ROOT/$1/expected/status"; else echo 0; fi; }

# normalize: a `go test -v -bench` transcript without what varies between runs
# and between gc and graalgo (times, the machine banner, benchmark numbers and
# GOMAXPROCS suffix, column padding).
normalize() {
    sed -E '/^(goos|goarch|cpu|pkg):/d;
            s/[0-9]+(\.[0-9]+)?s\b/Ts/g;
            s/^(Benchmark[A-Za-z0-9_]*)-[0-9]+/\1/;
            s/[0-9.]+ ns\/op/N ns\/op/;
            s/[0-9.]+ [BM]\/s//;
            s/[ \t]+/ /g' "$1"
}

# compare <example> <leg> <stdout file> <status>: against the expected files.
compare() {
    local ex="$1" leg="$2" out="$3" status="$4" want
    LEGS=$((LEGS + 1))
    want="$(expected_status "$ex")"
    if [ "$status" != "$want" ]; then
        fail "$ex [$leg]: exit status $status, expected $want"
        sed 's/^/    stderr | /' "${out%.out}.err" 2>/dev/null | head -10
    fi
    if ! diff -u "$ROOT/$ex/expected/run.out" "$out" >"$TMP/diff.txt"; then
        fail "$ex [$leg]: stdout differs from expected/run.out"
        head -20 "$TMP/diff.txt" | sed 's/^/    /'
    fi
}

# verdict: the gate's exit status, from the failures reported so far.
verdict() { [ "$FAILURES" -eq 0 ] || { echo "examples: $FAILURES failure(s)"; return 1; }; }

# --- UPDATE_EXAMPLES: record from gc, nothing else --------------------------
update_expected() {
    local ex="$1" args=() status
    lines_of "$ROOT/$ex/args" args
    mkdir -p "$ROOT/$ex/expected"
    if has_main "$ex" && ! is_host "$ex" && ! graalgo_only "$ex"; then
        (cd "$ROOT/$ex" && "$GO" build -o "$TMP/gc/$ex" .) || infra_die "gc cannot build $ex"
        (cd "$ROOT/$ex" && "$TMP/gc/$ex" "${args[@]}" <"$(stdin_of "$ex")" >"$ROOT/$ex/expected/run.out" 2>/dev/null)
        status=$?
        if [ "$status" -ne 0 ]; then echo "$status" >"$ROOT/$ex/expected/status"; else rm -f "$ROOT/$ex/expected/status"; fi
    fi
    if has_tests "$ex"; then
        local targs
        test_args "$ex" targs
        (cd "$ROOT/$ex" && "$GO" test -count=1 "${targs[@]}" ./... 2>&1) >"$TMP/test.raw"
        normalize "$TMP/test.raw" >"$ROOT/$ex/expected/test.out"
    fi
}
if [ "${UPDATE_EXAMPLES:-}" = 1 ]; then
    for ex in "${EXAMPLES[@]}"; do update_expected "$ex"; done
    echo "examples: expected files of ${#EXAMPLES[@]} example(s) rewritten from gc"
    exit 0
fi
jvm_cds_setup bundle "$RUNNER" cds_build

# --- phase 1: build every example, gc and graalgo, in parallel ---------------
build_one() {
    local ex="$1"
    if has_main "$ex"; then
        (cd "$ROOT/$ex" && timeout "$TIMEOUT" "$GO" build -o "$TMP/gc/$ex" . ) >"$TMP/out/$ex.gcbuild" 2>&1 \
            || echo "gc build failed" >>"$TMP/out/$ex.buildfail"
        (cd "$ROOT/$ex" && timeout "$TIMEOUT" "$GRAALGO" build -o "$TMP/gg/$ex" . ) >"$TMP/out/$ex.ggbuild" 2>&1 \
            || echo "graalgo build failed" >>"$TMP/out/$ex.buildfail"
    fi
}
running=0
for ex in "${EXAMPLES[@]}"; do
    build_one "$ex" &
    running=$((running + 1))
    if [ "$running" -ge "$JOBS" ]; then wait -n; running=$((running - 1)); fi
done
wait
for ex in "${EXAMPLES[@]}"; do
    if [ -f "$TMP/out/$ex.buildfail" ]; then
        fail "$ex: $(tr '\n' ' ' <"$TMP/out/$ex.buildfail")"
        head -20 "$TMP/out/$ex.gcbuild" "$TMP/out/$ex.ggbuild" | sed 's/^/    build | /'
    fi
done

# --- phase 2: run. gc leg per process; graalgo leg: the built programs in one JVM
# (one whose capabilities need a launch of its own runs through its stub: batchrun.sh)
via_run=()
batched=()
batch_init
for ex in "${EXAMPLES[@]}"; do
    has_main "$ex" && [ ! -f "$TMP/out/$ex.buildfail" ] || continue
    args=()
    lines_of "$ROOT/$ex/args" args
    if ! is_host "$ex" && ! graalgo_only "$ex"; then
        (cd "$ROOT/$ex" && timeout "$TIMEOUT" "$TMP/gc/$ex" "${args[@]}" <"$(stdin_of "$ex")" >"$TMP/gc/$ex.out" 2>"$TMP/gc/$ex.err")
        compare "$ex" gc "$TMP/gc/$ex.out" $?
    fi
    if is_host "$ex"; then
        :
    elif [ -f "$ROOT/$ex/via-go-run" ]; then
        via_run+=("$ex")
    else
        batched+=("$ex")
        batch_add "$ex" "$ROOT/$ex" "$TMP/gg/$ex" "$(stdin_of "$ex")" "$TMP/gg/$ex.out" "$TMP/gg/$ex.err" "$TIMEOUT" "${args[@]}"
    fi
done

proc_fn() { # per-process fallback of a program the batch JVM did not finish
    local ex="$1" args=()
    lines_of "$ROOT/$ex/args" args
    (cd "$ROOT/$ex" && timeout "$TIMEOUT" "$TMP/gg/$ex" "${args[@]}" <"$(stdin_of "$ex")" >"$TMP/gg/$ex.out" 2>"$TMP/gg/$ex.err")
}
if [ ${#batched[@]} -gt 0 ]; then
    batch_run "$RUNNER" proc_fn
    for ex in "${batched[@]}"; do compare "$ex" graalgo "$TMP/gg/$ex.out" "${BATCH_STATUS[$ex]}"; done
fi
for ex in "${via_run[@]}"; do
    args=()
    lines_of "$ROOT/$ex/args" args
    (cd "$ROOT/$ex" && timeout "$TIMEOUT" "$GRAALGO" run . "${args[@]}" <"$(stdin_of "$ex")" >"$TMP/gg/$ex.out" 2>"$TMP/gg/$ex.err")
    st=$?
    infra_check_run "$ex" "$st" "$TMP/gg/$ex.err"
    # `go run` exits 1 for any program that exits non-zero and says so on
    # stderr ("exit status N"): the program's own status is N.
    if [ "$st" = 1 ] && last="$(tail -n1 "$TMP/gg/$ex.err")" && [[ "$last" =~ ^exit\ status\ ([0-9]+)$ ]]; then
        st="${BASH_REMATCH[1]}"
    fi
    compare "$ex" "graalgo run" "$TMP/gg/$ex.out" "$st"
done

# Java hosts: compile against the runtime, run on its JVM with the program built above.
for ex in "${EXAMPLES[@]}"; do
    is_host "$ex" && [ ! -f "$TMP/out/$ex.buildfail" ] || continue
    mkdir -p "$TMP/gg/$ex.classes"
    # javac is not under test: no optimizing JIT, one GC thread
    if ! "$GRAALVM_HOME/bin/javac" -J-XX:TieredStopAtLevel=1 -J-XX:+UseSerialGC -cp "$("$RUNNER" --classpath)" -d "$TMP/gg/$ex.classes" "$ROOT/$ex/Host.java" 2>"$TMP/gg/$ex.err"; then
        fail "$ex: Host.java does not compile"
        head -20 "$TMP/gg/$ex.err" | sed 's/^/    javac | /'
        continue
    fi
    (cd "$ROOT/$ex" && timeout "$TIMEOUT" "$RUNNER" --host "$TMP/gg/$ex.classes" Host "$TMP/gg/$ex" >"$TMP/gg/$ex.out" 2>"$TMP/gg/$ex.err" </dev/null)
    st=$?
    infra_check_run "$ex" "$st" "$TMP/gg/$ex.err"
    compare "$ex" "java host" "$TMP/gg/$ex.out" "$st"
done

# --- phase 3: go test, gc and graalgo, normalized ---------------------------
test_one() {
    local ex="$1" targs
    test_args "$ex" targs
    (cd "$ROOT/$ex" && timeout "$TIMEOUT" "$GO" test -count=1 "${targs[@]}" ./... >"$TMP/out/$ex.gctest" 2>&1)
    echo $? >"$TMP/out/$ex.gctest.status"
    (cd "$ROOT/$ex" && timeout "$TIMEOUT" "$GRAALGO" test -count=1 "${targs[@]}" ./... >"$TMP/out/$ex.ggtest" 2>&1)
    echo $? >"$TMP/out/$ex.ggtest.status"
}
running=0
tested=()
for ex in "${EXAMPLES[@]}"; do
    has_tests "$ex" || continue
    tested+=("$ex")
    test_one "$ex" &
    running=$((running + 1))
    if [ "$running" -ge "$JOBS" ]; then wait -n; running=$((running - 1)); fi
done
wait
for ex in "${tested[@]}"; do
    for leg in gc gg; do
        LEGS=$((LEGS + 1))
        st="$(cat "$TMP/out/$ex.${leg}test.status")"
        infra_check_run "$ex test" "$st" "$TMP/out/$ex.${leg}test"
        [ "$st" = 0 ] || fail "$ex [$leg test]: the test run exited $st"
        normalize "$TMP/out/$ex.${leg}test" >"$TMP/out/$ex.${leg}test.norm"
        if ! diff -u "$ROOT/$ex/expected/test.out" "$TMP/out/$ex.${leg}test.norm" >"$TMP/diff.txt"; then
            fail "$ex [$leg test]: output differs from expected/test.out"
            head -20 "$TMP/diff.txt" | sed 's/^/    /'
        fi
    done
done

# A pass means every leg of every example was compared: a phase that skips an
# example must not be able to pass.
want_legs=0
for ex in "${EXAMPLES[@]}"; do
    if is_host "$ex" || graalgo_only "$ex"; then want_legs=$((want_legs + 1)); elif has_main "$ex"; then want_legs=$((want_legs + 2)); fi
    if has_tests "$ex"; then want_legs=$((want_legs + 2)); fi
done
[ "$FAILURES" -ne 0 ] || [ "$LEGS" -eq "$want_legs" ] || fail "$LEGS of $want_legs legs were compared"
verdict || exit 1
echo "examples: ${#EXAMPLES[@]} example(s) match their expected files under gc and graalgo" \
    "(${#batched[@]} in one JVM, ${#via_run[@]} through \`graalgo run\`, ${#tested[@]} tested)"

# --- planted failure ---------------------------------------------------------
# The comparison and verdict of this run, on gc output it already produced.
plain=""
for ex in "${EXAMPLES[@]}"; do
    if has_main "$ex" && ! is_host "$ex" && ! graalgo_only "$ex" && [ -f "$ROOT/$ex/expected/run.out" ]; then plain="$ex"; break; fi
done
[ -n "$plain" ] || infra_die "no plain example to plant a failure in"
mkdir -p "$TMP/plant"
cp -r "$ROOT/$plain" "$TMP/plant/$plain"
echo "planted: this line is in no output" >>"$TMP/plant/$plain/expected/run.out"
out="$(ROOT="$TMP/plant"; compare "$plain" gc "$TMP/gc/$plain.out" "$(expected_status "$plain")"; verdict)"
status=$?
if [ $status -ne 1 ] || ! grep -q 'stdout differs from expected/run.out' <<<"$out"; then
    echo "EXAMPLES: the planted failure was not reported (exit $status):"
    printf '%s\n' "$out"
    exit 1
fi
echo "examples: planted failure reported"

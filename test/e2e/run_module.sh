#!/bin/bash
# Module probe: differential runner for published Go modules via graalgo.
#
# Usage: run_module.sh <probe-dir> [case...]
#   probe-dir: contains go.mod and one subdir per case, each a package-main
#   program (caseNN/main.go). Each case is built with gc's `go build` and with
#   `graalgo build` (the installed launcher), both run at GOMAXPROCS=1 and 4:
#   byte-identical stdout and equal exit codes. Panic programs: the first
#   stderr line is compared (wave3 convention).
#
# Environment (set by caller or defaults; see test/lib/infra.sh):
#   GO                gc toolchain (default ~/tools/go/bin/go)
#   GRAALGO_HOME      graalgo installation (default <repo>/out/graalgo,
#                     `make graalgo`)
#   GRAALVM_HOME      JDK of the runner (default ~/tools/graalvm-jdk-25)
#   TMPDIR            scratch (default <probe-dir>/.tmp, created)
#
# Exit: 0 every case passes every leg; 1 a divergence; 3 infrastructure
# error (installation or toolchain missing, JVM class-load failure).
# Prints a per-case table.
set -uo pipefail

PROBE_DIR="${1:?usage: run_module.sh <probe-dir> [case...]}"
shift
# shellcheck source=../lib/infra.sh
. "$(dirname "$0")/../lib/infra.sh"
infra_setup_go
GRAALGO="${GRAALGO_HOME:-$GRAALGO_ROOT/out/graalgo}/bin/graalgo"
[ -x "$GRAALGO" ] || infra_die "no graalgo launcher at $GRAALGO (run \`make graalgo\`)"
PROBE_DIR="$(cd -- "$PROBE_DIR" && pwd)" || infra_die "no probe dir"
TMPDIR="${TMPDIR:-$PROBE_DIR/.tmp}"
export TMPDIR
mkdir -p "$TMPDIR"

filter_stderr() { grep -v '^WARNING: ' || true; }

if [ $# -gt 0 ]; then
    cases=("$@")
else
    cases=()
    for d in "$PROBE_DIR"/case*/; do
        [ -f "$d/main.go" ] && cases+=("$(basename "$d")")
    done
fi

# Zero cases is never a pass (a wrong probe-dir would otherwise exit 0).
if [ "${#cases[@]}" -eq 0 ]; then
    echo "INFRA: no case*/main.go under $PROBE_DIR" >&2
    exit 3
fi

pass=0; fail=0; skip=0
declare -a rows
for c in "${cases[@]}"; do
    casedir="$PROBE_DIR/$c"
    [ -f "$casedir/main.go" ] || { echo "SKIP $c: no main.go"; skip=$((skip+1)); continue; }
    # both legs module-aware; the module cache supplies deps, no network
    ( cd "$PROBE_DIR" && GOFLAGS=-mod=mod "$GO" build -o "$TMPDIR/$c.gcbin" "./$c" ) \
        || { rows+=("FAIL $c [gc build failed]"); fail=$((fail+1)); continue; }
    ( cd "$PROBE_DIR" && GOFLAGS=-mod=mod "$GRAALGO" build -o "$TMPDIR/$c.grbin" "./$c" ) \
        || { rows+=("FAIL $c [graalgo build failed]"); fail=$((fail+1)); continue; }
    ok=1; why=""
    for gmp in 1 4; do
        GOMAXPROCS=$gmp "$TMPDIR/$c.gcbin" > "$TMPDIR/$c.gc.out" 2> "$TMPDIR/$c.gc.err"
        gc_exit=$?
        GOMAXPROCS=$gmp "$TMPDIR/$c.grbin" > "$TMPDIR/$c.gr.out" 2> "$TMPDIR/$c.gr.err"
        gr_exit=$?
        infra_check_run "$c@gmp$gmp" "$gr_exit" "$TMPDIR/$c.gr.err"
        cmp -s "$TMPDIR/$c.gc.out" "$TMPDIR/$c.gr.out" || { ok=0; why="$why stdout@gmp$gmp;"; }
        [ "$gr_exit" = "$gc_exit" ] || { ok=0; why="$why exit@gmp$gmp($gr_exit!=$gc_exit);"; }
        # panic programs: compare first stderr line (wave3 convention)
        if [ "$gc_exit" -ne 0 ]; then
            gc_line="$(filter_stderr < "$TMPDIR/$c.gc.err" | head -1)"
            gr_line="$(filter_stderr < "$TMPDIR/$c.gr.err" | head -1)"
            [ "$gc_line" = "$gr_line" ] || { ok=0; why="$why stderr@gmp$gmp;"; }
        fi
    done
    if [ "$ok" = 1 ]; then
        pass=$((pass+1)); rows+=("PASS $c")
    else
        fail=$((fail+1)); rows+=("FAIL $c [$why]")
    fi
done

printf '%s\n' "${rows[@]}"
echo "== $pass passed, $fail failed, $skip skipped =="
[ "$pass" -gt 0 ] || { echo "INFRA: no case ran" >&2; exit 3; }
[ "$fail" = 0 ] && [ "$skip" = 0 ]

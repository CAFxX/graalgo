#!/usr/bin/env bash
# test/m1r/stack.sh — goroutine stack depth on the node package (part of `make test-m1r`;
# BUG-0130), on stack/probe.go built through graalgo-tool:
#
# 1. A recursion 200,000 calls deep in a goroutine that parks at the bottom succeeds,
#    interpreted only: the largest frames a recursion can have, whenever the compiler would have
#    got to it. (The park: a stack too big to unmount stays on its carrier.)
# 2. A recursion without an end dies with gc's fatal stack overflow and exit status 2, running no
#    deferred call; the 20,000 panics recovered from 30 calls deep before it leave nothing
#    counted. The bound is lowered to 8 MB, so the run takes seconds; the message is gc's first
#    two lines, with that figure.
#
# 3. A goroutine that yields inside calls 20,000 times, resuming on other carriers, stays
#    within a 1 MB bound: a call's estimate follows its goroutine (BUG-0360).
#
# 4. runtime.Goexit in the Error() of an uncaught panic's value, in a goroutine while main
#    blocks: still fatal, exit status 2, the cause named (gc crashes there with "fatal error:
#    unknown pc", so no differential program can hold it).
#
# Env: as test/m1r/run.sh. Exit: the infra.sh contract.
set -uo pipefail
HERE="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../lib/infra.sh
. "$HERE/../lib/infra.sh"
# shellcheck source=../lib/toolexec.sh
. "$HERE/../lib/toolexec.sh"
ROOT="$GRAALGO_ROOT"

infra_setup_go
GRAALVM_HOME="${GRAALVM_HOME:-$HOME/tools/graalvm-jdk-25}"
export GRAALVM_HOME
RUNNER="$ROOT/internal/backend/graalgo-bundle-run"
[ -f "$ROOT/internal/backend/truffle/out/classes/graalgo/launcher/BundleMain.class" ] \
    || infra_die "backend not built (BundleMain missing) — run \`make build\` at the repo root"
infra_mktemp m1r-stack
TIMEOUT="${M1R_TIMEOUT:-120}"
toolexec_setup
mkdir -p "$TMP/mod"
cp "$HERE/stack/probe.go" "$TMP/mod/main.go"
printf 'module m1r/stack\n\ngo 1.27\n' > "$TMP/mod/go.mod"
( cd "$TMP/mod" && toolexec_build "$TMP/probe" "$RUNNER" ) >"$TMP/build.log" 2>&1 \
    || { cat "$TMP/build.log" >&2; infra_die "graalgo-tool cannot build stack/probe.go"; }

fail=0
run() { # <name> <extra JVM flags> <args...> -> status in $st, output in $TMP/<name>.{out,err}
    local name=$1 flags=$2
    shift 2
    st=0
    GRAALGO_JAVA_OPTS="${GRAALGO_JAVA_OPTS:-} $flags" timeout "$TIMEOUT" "$TMP/probe" "$@" \
        >"$TMP/$name.out" 2>"$TMP/$name.raw" </dev/null || st=$?
    grep -av '^WARNING: \|^NOTE: Picked up\|\[warning\]\[' "$TMP/$name.raw" >"$TMP/$name.err" || true
    infra_check_run "stack/$name" "$st" "$TMP/$name.err"
}
check() { # <name> <want status> <want stderr>
    if [ "$st" -ne "$2" ] || [ "$(cat "$TMP/$1.err")" != "$3" ]; then
        echo "FAIL stack/$1: exit status $st (want $2), stderr:"
        head -20 "$TMP/$1.err"
        fail=1
    fi
}

run deep "-Dpolyglot.engine.Compilation=false -Dpolyglot.engine.WarnInterpreterOnly=false"
check deep 0 "200001"
run runaway "-Dgraalgo.sched.maxStackBytes=8000000" runaway
check runaway 2 "recovered 20000
runtime: goroutine stack exceeds 8000000-byte limit
fatal error: stack overflow

goroutine 1 [running]:"
run migrate "-Dgraalgo.sched.maxStackBytes=1048576" migrate
check migrate 0 "migrated 20000"
run goexit "" goexit-in-panic-report
check goexit 2 "fatal error: panic while printing panic value: runtime.Goexit called

goroutine 2 [running]:"

[ "$fail" -eq 0 ] || exit "$DIVERGENCE_EXIT"
echo "m1r stack: pass"

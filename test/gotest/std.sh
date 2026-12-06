#!/usr/bin/env bash
# test/gotest/std.sh — M2's std oracle (`make test-gotest-std`, weekly with
# `make test`; docs/arch/toolexec-design.md §13): the standard library's own
# tests, from upstream's source, through `go test -toolexec graalgo-tool`.
# gc passes them by definition, so a failure is graalgo's. The list of
# packages, and of the tests excluded from them with their reasons, is
# std.txt; an excluded test that passes (a stale line) or fails in another
# way than its line pins (std_excl.py) fails too.
#
# Usage: test/gotest/std.sh [PACKAGE...]   (default: every package listed)
# Env:   GO, GRAALVM_HOME, GRAALGO_TMP, GRAALGO_JAVA_OPTS,
#        GOTEST_TIMEOUT (seconds per go test, default 600)
# Exit:  the infra.sh contract (0 pass, 1 failure, 2 usage, 3 infra).
set -uo pipefail
HERE="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../lib/infra.sh
. "$HERE/../lib/infra.sh"
# shellcheck source=../lib/toolexec.sh
. "$HERE/../lib/toolexec.sh"
ROOT="$GRAALGO_ROOT"
LIST="$HERE/std.txt"

infra_setup_go
GRAALVM_HOME="${GRAALVM_HOME:-$HOME/tools/graalvm-jdk-25}"
export GRAALVM_HOME
RUNNER="$ROOT/internal/backend/graalgo-bundle-run"
[ -f "$ROOT/internal/backend/truffle/out/classes/graalgo/launcher/BundleMain.class" ] \
    || infra_die "backend not built (BundleMain missing) — run \`make build\` at the repo root"
infra_mktemp gotest-std
export TOOLEXEC_TEST_TIMEOUT="${GOTEST_TIMEOUT:-600}"
toolexec_setup

if [ $# -eq 0 ]; then
    mapfile -t packages < <(awk '!/^#/ && NF == 1 { print $1 }' "$LIST")
else
    packages=("$@")
fi
[ "${#packages[@]}" -gt 0 ] || infra_die "no packages in $LIST"

# A GOROOT of the caller's environment would change what std's tests do
# (runtime/debug's TestStack starts a process when it is set).
unset GOROOT
python3 "$HERE/std_excl.py" check "$LIST" || infra_die "$LIST is malformed"
goroot="$("$GO" env GOROOT)" && [ -n "$goroot" ] || infra_die "no GOROOT"
excluded() { awk -v p="$1" '!/^#/ && NF > 1 && $1 == p { print $2 }' "$LIST"; }

# go test runs from GOROOT/src, the module of std: from anywhere under this repository it would
# be this repository's module, whose old go version gives the test binary the GODEBUG defaults
# of that version (urlmaxqueryparams=0, ...), which gc's own run of the same tests does not have.
pass=0
fail=0
for pkg in "${packages[@]}"; do
    awk -v p="$pkg" '!/^#/ && NF == 1 && $1 == p { found = 1 } END { exit !found }' "$LIST" \
        || infra_die "$pkg is not listed in $LIST"
    mapfile -t skips < <(excluded "$pkg")
    flags=(-short -count=1)
    # A package's TestMain may check that every helper process it defines ran (os/exec) unless
    # -test.run is set: with tests skipped that is no longer true, and `-run=.` says so.
    [ "${#skips[@]}" -eq 0 ] || flags+=(-run=. "-skip=^($(IFS='|'; echo "${skips[*]}"))\$")
    log="$TMP/test.log"
    if ( cd "$goroot/src" && toolexec_test "$RUNNER" "${flags[@]}" "$pkg" ) >"$log" 2>&1; then
        pass=$((pass + 1))
        echo "ok   $pkg"
    else
        fail=$((fail + 1))
        echo "FAIL $pkg"
        grep -v '^=== ' "$log" | head -30 | sed 's/^/    /'
    fi
    for t in "${skips[@]}"; do
        status=0
        ( cd "$goroot/src" && toolexec_test "$RUNNER" -short -count=1 -v -timeout=60s "-run=^$t\$" "$pkg" ) >"$log" 2>&1 || status=$?
        if ! python3 "$HERE/std_excl.py" judge "$LIST" "$pkg" "$t" "$status" "$log" \
            "$TMP=\$TMP" "$goroot=\$GOROOT" "$GRAALVM_HOME=\$GRAALVM_HOME"; then
            fail=$((fail + 1))
            grep -v '^=== ' "$log" | head -30 | sed 's/^/    /'
        fi
    done
done

echo "gotest-std: $pass of ${#packages[@]} packages passed, $fail failures"
[ "$fail" -eq 0 ]

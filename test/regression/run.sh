#!/usr/bin/env bash
# test/regression/run.sh GRAALGO_HOME — `make test-regression`: the packages
# of test/regression/ (regressions that need `go test`) tested by the
# installed graalgo launcher, `graalgo test`, as a user would (and graalgo's
# own std packages, graalgo/polyglot and graalgo/java): no -overlay,
# no GRAALGO_RUNNER, the toolchain and the fork of GRAALGO_HOME. It is the
# per-push gate of that installation (internal/toolexec/install.sh).
#
# Planted failure: testdata/plant, run with its failure switched on, must make
# `graalgo test` exit 1 and print it — or the gate fails.
#
# Env:   GO, GRAALVM_HOME, GRAALGO_TMP (see test/lib/infra.sh),
#        GRAALGO_JAVA_OPTS (JVM flags)
# Exit:  the infra.sh contract (0 pass, 1 failure, 2 usage, 3 infra).
set -uo pipefail
HERE="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../lib/infra.sh
. "$HERE/../lib/infra.sh"
[ $# -eq 1 ] || { echo "usage: test/regression/run.sh GRAALGO_HOME" >&2; exit 2; }
GRAALGO="$(cd -- "$1" 2>/dev/null && pwd)/bin/graalgo"
[ -x "$GRAALGO" ] || infra_die "no graalgo installation at $1 (run \`make graalgo\`)"
GRAALVM_HOME="${GRAALVM_HOME:-$HOME/tools/graalvm-jdk-25}"
export GRAALVM_HOME

pkgs=()
for d in "$HERE"/*/; do
    d="$(basename "$d")"
    [ "$d" = testdata ] || pkgs+=("./test/regression/$d")
done
[ ${#pkgs[@]} -gt 0 ] || { echo "TEST-REGRESSION: no test/regression/*/ package (zero cases is not a pass)"; exit 1; }

infra_mktemp regression
mkdir -p "$TMP/gotmp"
export GOTMPDIR="$TMP/gotmp" GOFLAGS= GOENV=off GOTOOLCHAIN=local
unset CGO_ENABLED GRAALGO_HOME GRAALGO_RUNNER GRAALGO_STUB
cd "$GRAALGO_ROOT" || infra_die "cannot enter $GRAALGO_ROOT"

# graalgo's own std packages (stdlib/add) have their tests here, not in
# test-gotest: gc cannot link them, so there is no differential.
pkgs+=(graalgo/polyglot graalgo/java)
GRAALGO_REGRESSION_TOOLCHAIN=graalgo timeout 600 "$GRAALGO" test -count=1 -timeout=5m "${pkgs[@]}" || exit 1
# The graalgo tag (ADR-0026 D8): stock gc builds the package's !graalgo twin,
# and refuses its graalgo variant; gc's vet with graalgo's GOROOT (what gopls
# does) resolves graalgo's own packages.
tag=./test/regression/graalgo-tag
GRAALGO_REGRESSION_TOOLCHAIN=gc timeout 300 "$GO" test -count=1 "$tag" || exit 1
out="$(timeout 300 "$GO" vet -tags graalgo "$tag" 2>&1)"
if [ $? -eq 0 ] || ! grep -Eq 'package graalgo/(polyglot|java) is not in std' <<<"$out"; then
    echo "TEST-REGRESSION: stock gc built the graalgo variant, or failed otherwise:"
    printf '%s\n' "$out"
    exit 1
fi
goroot="$("$GRAALGO" env GOROOT)" || infra_die "graalgo env GOROOT failed"
GOROOT="$goroot" timeout 300 "$GO" vet graalgo/polyglot graalgo/java || exit 1
GOROOT="$goroot" timeout 300 "$GO" vet -tags graalgo "$tag" || exit 1

out="$(GRAALGO_REGRESSION_PLANT=1 timeout 600 "$GRAALGO" test -count=1 ./test/regression/testdata/plant 2>&1)"
status=$?
if [ $status -ne 1 ] || ! grep -q 'planted failure' <<<"$out"; then
    echo "TEST-REGRESSION: the planted failure was not reported (exit $status):"
    printf '%s\n' "$out"
    exit 1
fi
echo "test-regression: ${#pkgs[@]} package(s) pass through $GRAALGO; the graalgo tag holds under gc; planted failure reported"

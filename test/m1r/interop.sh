#!/usr/bin/env bash
# test/m1r/interop.sh — Go values exported to a polyglot host (ADR-0025 S2,
# BUG-0241): builds interop/lib.go through graalgo-tool and runs
# graalgo.launcher.InteropProbe on it, which loads it under go.RunMain=false
# and calls into it from Java (its Javadoc lists the checks), then runs the
# ADR's lifecycle matrix on the same file as a program and as a library
# (graalgo.launcher.LifecycleProbe). One JVM, one build. Run by `make test-m1r`.
#
# Usage: test/m1r/interop.sh
# Env:   as test/m1r/run.sh; -Dgraalgo.test.seed=N in GRAALGO_JAVA_OPTS replays
#        a seed. Exit: the infra.sh contract.
set -uo pipefail
HERE="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../lib/infra.sh
. "$HERE/../lib/infra.sh"
# shellcheck source=../lib/toolexec.sh
. "$HERE/../lib/toolexec.sh"
ROOT="$GRAALGO_ROOT"

infra_setup_go
GRAALVM_HOME="${GRAALVM_HOME:-$HOME/tools/graalvm-jdk-25}"
BK="$ROOT/internal/backend"
[ -f "$BK/truffle/out/test-classes/graalgo/launcher/InteropProbe.class" ] \
    || infra_die "test classes not built (InteropProbe missing) — run \`make java-test-classes\`"
infra_mktemp m1r-interop
toolexec_setup
mkdir -p "$TMP/mod"
cp "$HERE/interop/lib.go" "$TMP/mod/main.go"
printf 'module m1r/interop\n\ngo 1.27\n' > "$TMP/mod/go.mod"
( cd "$TMP/mod" && toolexec_build "$TMP/lib" "$BK/graalgo-bundle-run" ) >"$TMP/build.log" 2>&1 \
    || { cat "$TMP/build.log" >&2; infra_die "graalgo-tool cannot build interop/lib.go"; }
CP="$BK/truffle/out/test-classes:$BK/truffle/out/classes"
for jar in "$BK"/truffle/lib/*.jar; do CP="$CP:$jar"; done
status=0
# shellcheck disable=SC2086
timeout 300 "$GRAALVM_HOME/bin/java" --enable-native-access=ALL-UNNAMED \
    --add-exports java.base/jdk.internal.vm=ALL-UNNAMED -Xss32m -XX:-UsePerfData \
    -XX:G1HeapRegionSize=32m -Djava.lang.invoke.MethodHandle.CUSTOMIZE_THRESHOLD=-1 \
    --sun-misc-unsafe-memory-access=allow ${GRAALGO_JAVA_OPTS:-} \
    -cp "$CP" graalgo.launcher.InteropProbe "$TMP/lib" </dev/null \
    >"$TMP/probe.out" 2>"$TMP/probe.err" || status=$?
infra_check_run m1r-interop "$status" "$TMP/probe.err"
cat "$TMP/probe.err" >&2
if [ "$status" -eq 0 ] && [ "$(cat "$TMP/probe.out")" != "interop probe: ok" ]; then
    echo "m1r interop: unexpected output on the probe's stdout:" >&2
    cat "$TMP/probe.out" >&2
    status=1
fi
[ "$status" -eq 0 ] && echo "m1r interop: pass" || echo "m1r interop: FAIL (exit $status)"
exit "$status"

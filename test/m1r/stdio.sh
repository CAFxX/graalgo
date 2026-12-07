#!/usr/bin/env bash
# test/m1r/stdio.sh — an embedded Go program's standard descriptors are its
# context's streams (ADR-0025 S1, BUG-0240): builds stdio/probe.go through
# graalgo-tool and runs graalgo.launcher.StdioProbe on it (its Javadoc lists
# the scenarios). The probe's own standard output must be its one line:
# anything else is the program writing to this process's descriptors. Run by
# `make test-m1r`.
#
# Usage: test/m1r/stdio.sh
# Env:   as test/m1r/run.sh. Exit: the infra.sh contract.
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
[ -f "$BK/truffle/out/test-classes/graalgo/launcher/StdioProbe.class" ] \
    || infra_die "test classes not built (StdioProbe missing) — run \`make java-test-classes\`"
infra_mktemp m1r-stdio
toolexec_setup
mkdir -p "$TMP/mod" "$TMP/scratch"
cp "$HERE/stdio/probe.go" "$TMP/mod/main.go"
printf 'module m1r/stdio\n\ngo 1.27\n' > "$TMP/mod/go.mod"
( cd "$TMP/mod" && toolexec_build "$TMP/probe" "$BK/graalgo-bundle-run" ) >"$TMP/build.log" 2>&1 \
    || { cat "$TMP/build.log" >&2; infra_die "graalgo-tool cannot build stdio/probe.go"; }
CP="$BK/truffle/out/test-classes:$BK/truffle/out/classes"
for jar in "$BK"/truffle/lib/*.jar; do CP="$CP:$jar"; done
status=0
# The probe's stdout is a pipe: one check makes it non-blocking.
# shellcheck disable=SC2086
timeout 300 "$GRAALVM_HOME/bin/java" --enable-native-access=ALL-UNNAMED \
    --add-exports java.base/jdk.internal.vm=ALL-UNNAMED -Xss32m -XX:-UsePerfData \
    -XX:G1HeapRegionSize=32m -Djava.lang.invoke.MethodHandle.CUSTOMIZE_THRESHOLD=-1 \
    --sun-misc-unsafe-memory-access=allow ${GRAALGO_JAVA_OPTS:-} \
    -cp "$CP" graalgo.launcher.StdioProbe "$TMP/probe" "$TMP/scratch" </dev/null \
    2>"$TMP/probe.err" | cat >"$TMP/probe.out" || status=$?
infra_check_run m1r-stdio "$status" "$TMP/probe.err"
cat "$TMP/probe.err" >&2
if [ "$status" -eq 0 ] && [ "$(cat "$TMP/probe.out")" != "stdio probe: ok" ]; then
    echo "m1r stdio: the program wrote to the process's descriptors:" >&2
    cat "$TMP/probe.out" >&2
    status=1
fi
[ "$status" -eq 0 ] && echo "m1r stdio: pass" || echo "m1r stdio: FAIL (exit $status)"
exit "$status"

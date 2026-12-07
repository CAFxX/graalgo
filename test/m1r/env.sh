#!/usr/bin/env bash
# test/m1r/env.sh — the environment of a Go program is the embedder's
# (BUG-0202): builds env/probe.go through graalgo-tool and runs
# graalgo.launcher.EnvProbe on it (its Javadoc lists the policies, and
# CrashProbe's check of runtime/debug.SetCrashOutput). Run by `make test-m1r`.
#
# Usage: test/m1r/env.sh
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
[ -f "$BK/truffle/out/test-classes/graalgo/launcher/EnvProbe.class" ] \
    || infra_die "test classes not built (EnvProbe missing) — run \`make java-test-classes\`"
infra_mktemp m1r-env
toolexec_setup
mkdir -p "$TMP/mod"
cp "$HERE/env/probe.go" "$TMP/mod/main.go"
printf 'module m1r/env\n\ngo 1.27\n' > "$TMP/mod/go.mod"
( cd "$TMP/mod" && toolexec_build "$TMP/probe" "$BK/graalgo-bundle-run" ) >"$TMP/build.log" 2>&1 \
    || { cat "$TMP/build.log" >&2; infra_die "graalgo-tool cannot build env/probe.go"; }
CP="$BK/truffle/out/test-classes:$BK/truffle/out/classes"
for jar in "$BK"/truffle/lib/*.jar; do CP="$CP:$jar"; done
status=0
# shellcheck disable=SC2086
timeout 300 "$GRAALVM_HOME/bin/java" --enable-native-access=ALL-UNNAMED \
    --add-exports java.base/jdk.internal.vm=ALL-UNNAMED -Xss32m -XX:-UsePerfData \
    -XX:G1HeapRegionSize=32m -Djava.lang.invoke.MethodHandle.CUSTOMIZE_THRESHOLD=-1 \
    --sun-misc-unsafe-memory-access=allow ${GRAALGO_JAVA_OPTS:-} \
    -cp "$CP" graalgo.launcher.EnvProbe "$TMP/probe" </dev/null 2>"$TMP/probe.err" || status=$?
infra_check_run m1r-env "$status" "$TMP/probe.err"
cat "$TMP/probe.err" >&2
[ "$status" -eq 0 ] && echo "m1r env: pass" || echo "m1r env: FAIL (exit $status)"
exit "$status"

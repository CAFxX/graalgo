# shellcheck shell=bash
# test/m1r/hostprobe.sh — sourced by the host-probe scripts (env, stdio,
# interop, cancel, leak): each builds a Go program through graalgo-tool and runs
# a graalgo.launcher probe class on it in a JVM of its own.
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
BK="$ROOT/internal/backend"

# hostprobe_build <name> <probe class> <Go file under test/m1r>: leaves the
# linked executable at $TMP/probe.
hostprobe_build() {
    [ -f "$BK/truffle/out/test-classes/graalgo/launcher/$2.class" ] \
        || infra_die "test classes not built ($2 missing) — run \`make java-test-classes\`"
    infra_mktemp "m1r-$1"
    toolexec_setup
    hostprobe_link "$1" "$3" "$TMP/probe"
}

# hostprobe_link NAME SRC OUT: links the one-file program test/m1r/SRC, as
# module m1r/NAME, to the executable OUT (after hostprobe_build: its $TMP).
hostprobe_link() {
    mkdir -p "$TMP/$1.mod"
    cp "$HERE/$2" "$TMP/$1.mod/main.go"
    printf 'module m1r/%s\n\ngo 1.27\n' "$1" >"$TMP/$1.mod/go.mod"
    ( cd "$TMP/$1.mod" && toolexec_build "$3" "$BK/graalgo-bundle-run" ) >"$TMP/build-$1.log" 2>&1 \
        || { cat "$TMP/build-$1.log" >&2; infra_die "graalgo-tool cannot build $2"; }
}

# hostprobe_java <JVM args, class and its args>: the backend and test classes on
# the class path, and with HOSTPROBE_GUESTS=1 the installed guest languages'
# jars (lib/guest/*/: the runner's class path for a `polyglot` program).
# $HOSTPROBE_DEFAULTS are flags $GRAALGO_JAVA_OPTS may override.
# The timeout only ends a hung JVM (the probe judges its own bounds): generous,
# so that a loaded host is not a failure (BUG-0320).
hostprobe_java() {
    local cp="$BK/truffle/out/test-classes:$BK/truffle/out/classes" jar
    for jar in "$BK"/truffle/lib/*.jar; do cp="$cp:$jar"; done
    if [ "${HOSTPROBE_GUESTS:-}" = 1 ]; then
        for jar in "$BK"/truffle/lib/guest/*/*.jar; do [ -e "$jar" ] && cp="$cp:$jar"; done
    fi
    # shellcheck disable=SC2086
    timeout 300 "$GRAALVM_HOME/bin/java" --enable-native-access=ALL-UNNAMED \
        --add-exports java.base/jdk.internal.vm=ALL-UNNAMED -Xss32m -XX:-UsePerfData \
        -XX:G1HeapRegionSize=32m -Djava.lang.invoke.MethodHandle.CUSTOMIZE_THRESHOLD=-1 \
        --sun-misc-unsafe-memory-access=allow ${HOSTPROBE_DEFAULTS:-} ${GRAALGO_JAVA_OPTS:-} \
        -cp "$cp" "$@"
}

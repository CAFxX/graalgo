#!/usr/bin/env bash
# test/m1r/interop.sh — Go values exported to a polyglot host (ADR-0025 S2,
# BUG-0241): builds interop/lib.go (and interop/plain.go, a library without
# graalgo/polyglot) through graalgo-tool and runs
# graalgo.launcher.InteropProbe on it, which loads it under go.RunMain=false
# and calls into it from Java (its Javadoc lists the checks), then runs the
# ADR's lifecycle matrix on the same file as a program and as a library
# (graalgo.launcher.LifecycleProbe). One JVM, one build. Run by `make test-m1r`.
# The guests' real-language leg (PolyglotProbe.js, LifecycleProbe's JS cells)
# needs the GraalJS jars on the class path (`make build` fetches them): with the
# jars fetched, a JVM that does not see them fails (graalgo.test.requireJs);
# without them the leg is skipped, and says so.
#
# Usage: test/m1r/interop.sh
# Env:   as test/m1r/run.sh; -Dgraalgo.test.seed=N in GRAALGO_JAVA_OPTS replays
#        a seed. Exit: the infra.sh contract.
# shellcheck source=hostprobe.sh
. "$(dirname -- "${BASH_SOURCE[0]}")/hostprobe.sh"

hostprobe_build interop InteropProbe interop/lib.go
hostprobe_link plain interop/plain.go "$TMP/plain"
status=0
# The lifecycle matrix forces BUG-0460's exit race through GoContext's exit seam.
require_js=false
compgen -G "$BK/truffle/lib/guest/js/*.jar" >/dev/null && require_js=true
HOSTPROBE_GUESTS=1 hostprobe_java -Dgraalgo.test.requireJs=$require_js -Dgraalgo.test.exitSeam='graalgo.launcher.LifecycleProbe$ExitSeam' \
    graalgo.launcher.InteropProbe "$TMP/probe" "$TMP/plain" </dev/null \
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

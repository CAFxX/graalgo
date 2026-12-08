#!/usr/bin/env bash
# test/m1r/leak.sh — the context lifecycle leak gate (playbook §10, §15;
# BUG-0052), run by `make test-goroutine-modes`: builds leak/cycle.go
# through graalgo-tool and runs graalgo.launcher.ContextLeakProbe on it,
# which runs it in 12 successive contexts of one JVM per goroutine mode and
# fails on a wrong result, on a runtime thread outliving its context, or on
# live-heap growth above 2 MB per cycle (a retained context is ~15 MB; its
# Javadoc has the contract).
#
# Usage: test/m1r/leak.sh [MODES]   (default "carrier,thread")
# Env:   as test/m1r/run.sh; LEAKPROBE_JAVA: extra probe JVM flags (e.g.
#        -Dleakprobe.verbose=true prints every cycle's live heap and timing).
# Exit:  the infra.sh contract.
# shellcheck source=hostprobe.sh
. "$(dirname -- "${BASH_SOURCE[0]}")/hostprobe.sh"
MODES="${1:-carrier,thread}"

hostprobe_build leak ContextLeakProbe leak/cycle.go
status=0
# shellcheck disable=SC2086
HOSTPROBE_DEFAULTS=-Xmx1g hostprobe_java ${LEAKPROBE_JAVA:-} \
    graalgo.launcher.ContextLeakProbe "$TMP/probe" "$MODES" </dev/null || status=$?
[ "$status" -eq 0 ] && echo "m1r leak: pass ($MODES)" || echo "m1r leak: FAIL ($MODES, exit $status)"
exit "$status"

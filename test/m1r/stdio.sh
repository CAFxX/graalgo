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
# shellcheck source=hostprobe.sh
. "$(dirname -- "${BASH_SOURCE[0]}")/hostprobe.sh"

hostprobe_build stdio StdioProbe stdio/probe.go
mkdir -p "$TMP/scratch"
status=0
hostprobe_java graalgo.launcher.StdioProbe "$TMP/probe" "$TMP/scratch" </dev/null \
    2>"$TMP/probe.err" | cat >"$TMP/probe.out" || status=$?
infra_check_run m1r-stdio "$status" "$TMP/probe.err"
cat "$TMP/probe.err" >&2
if [ "$status" -eq 0 ] && [ "$(cat "$TMP/probe.out")" != "stdio probe: ok" ]; then
    echo "m1r stdio: the program wrote to the process's descriptors:" >&2
    cat "$TMP/probe.out" >&2
    status=1
fi
# The rerun scenario's planted violation: with a new run leaving the previous
# run's compiled code valid (graalgo.go.keepStaleRun), it must fail.
if [ "$status" -eq 0 ]; then
    plant=0
    hostprobe_java -Dgraalgo.go.keepStaleRun=true graalgo.launcher.StdioProbe "$TMP/probe" "$TMP/scratch" rerun \
        </dev/null >"$TMP/plant.out" 2>"$TMP/plant.err" || plant=$?
    if [ "$plant" -eq 0 ] || ! grep -q 'rerun 2:' "$TMP/plant.err"; then
        echo "m1r stdio: under the planted violation (graalgo.go.keepStaleRun) the rerun scenario passed — it cannot fail" >&2
        tail -n 5 "$TMP/plant.err" >&2
        status=1
    fi
fi
[ "$status" -eq 0 ] && echo "m1r stdio: pass" || echo "m1r stdio: FAIL (exit $status)"
exit "$status"

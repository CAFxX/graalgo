#!/usr/bin/env bash
# test/m1r/cancel.sh — embedder cancellation, hard exit and thread-local
# actions of a running program in each goroutine mode (playbook §10;
# WP-TR-AUDIT-3; GG-0074), run by `make test-goroutine-modes`: builds
# cancel/probe.go through graalgo-tool and runs graalgo.launcher.CancelProbe
# on it (its Javadoc lists the cases: a bounded close(true) with goroutines
# blocked everywhere, including read(2) on a pipe and on stdin; os.Exit and
# panic as hard exits; a thread-local action reaching every thread; no
# thread left behind). Stdin is a FIFO opened read-write, so a read on it
# blocks forever.
#
# Usage: test/m1r/cancel.sh [MODES]   (default "carrier,thread")
# Env:   as test/m1r/run.sh. Exit: the infra.sh contract.
# shellcheck source=hostprobe.sh
. "$(dirname -- "${BASH_SOURCE[0]}")/hostprobe.sh"
MODES="${1:-carrier,thread}"

hostprobe_build cancel CancelProbe cancel/probe.go
status=0
mkfifo "$TMP/stdin" || infra_die "mkfifo failed"
hostprobe_java graalgo.launcher.CancelProbe "$TMP/probe" "$MODES" 0<>"$TMP/stdin" || status=$?
[ "$status" -eq 0 ] && echo "m1r cancel: pass ($MODES)" || echo "m1r cancel: FAIL ($MODES, exit $status)"
exit "$status"

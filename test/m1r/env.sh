#!/usr/bin/env bash
# test/m1r/env.sh — the environment of a Go program is the embedder's
# (BUG-0202): builds env/probe.go through graalgo-tool and runs
# graalgo.launcher.EnvProbe on it (its Javadoc lists the policies, and
# CrashProbe's check of runtime/debug.SetCrashOutput). Run by `make test-m1r`.
#
# Usage: test/m1r/env.sh
# Env:   as test/m1r/run.sh. Exit: the infra.sh contract.
# shellcheck source=hostprobe.sh
. "$(dirname -- "${BASH_SOURCE[0]}")/hostprobe.sh"

hostprobe_build env EnvProbe env/probe.go
status=0
hostprobe_java graalgo.launcher.EnvProbe "$TMP/probe" </dev/null 2>"$TMP/probe.err" || status=$?
infra_check_run m1r-env "$status" "$TMP/probe.err"
cat "$TMP/probe.err" >&2
[ "$status" -eq 0 ] && echo "m1r env: pass" || echo "m1r env: FAIL (exit $status)"
exit "$status"

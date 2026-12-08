# shellcheck shell=bash
# test/lib/infra.sh — shared verdict plumbing for graalgo's shell-level
# differential runners (test/corpus/*, test/e2e, tools/fuzz-soak,
# tools/torture, tools/godebug-diff). Source it; do not execute it.
#
# Exit-code contract (every script that sources this file follows it):
#   0  PASS        — every case matched the gc reference
#   1  DIVERGENCE  — at least one real behavior difference (or a corpus
#                    bug such as a program gc itself rejects)
#   2  USAGE       — bad command-line arguments
#   3  INFRA       — the harness could not produce a verdict: java, compiled
#                    backend classes, the graalgo installation or the gc
#                    toolchain missing, or the JVM failed to load a class
#                    (ClassNotFoundException & co). Never reported as a
#                    divergence and never as a pass.
#
# A script that sources this file, directly or through another library, runs
# with every signal but SIGHUP at its default: if it was started with one
# ignored (`trap '' INT`, a shell's `&`), it re-executes itself. Ignored
# signals pass through every exec and a program can observe them
# (signal.Ignored, its children), so both legs of a verdict would depend on
# how the gate was launched (BUG-0381). An ignored SIGHUP stays: nohup is what
# keeps a detached run alive (the gc oracle's key covers it).
#
# This library never builds anything: a missing build is an INFRA error
# telling the user what to run.
#
# Overridable environment:
#   GRAALGO_ROOT       repo root (default: derived from this file's path)
#   GO                 gc reference toolchain (default ~/tools/go/bin/go)
#   GRAALVM_HOME       JDK of the runner (default ~/tools/graalvm-jdk-25)
#   GRAALGO_TMP        scratch root (default <repo>/.tmp, gitignored); the
#                      JVM is kept off /tmp (a full /tmp tmpfs silently
#                      yields empty output with exit 0)

INFRA_EXIT=3
DIVERGENCE_EXIT=1
USAGE_EXIT=2

GRAALGO_ROOT="${GRAALGO_ROOT:-$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)}"

# infra_die <msg...>: report an infrastructure failure and exit 3.
infra_die() {
    echo "INFRA: $*" >&2
    exit "$INFRA_EXIT"
}

# Only in an executed script (a shell that sources this by hand keeps its
# dispositions). SigIgn is read by a child: what the legs would inherit. Bits
# 1..30 are signals 2..31; INFRA_SIGNALS_RESET (this pid, which exec keeps)
# ends the loop.
if [ "${BASH_SOURCE[-1]}" = "$0" ]; then
    infra_ignored=$(sed -n 's/^SigIgn:[[:space:]]*//p' /proc/self/status)
    [ -n "$infra_ignored" ] || infra_die "no SigIgn in /proc/self/status"
    if (( 16#$infra_ignored & 0x7ffffffe )); then
        [ "${INFRA_SIGNALS_RESET:-}" != "$$" ] || infra_die "signals still ignored (SigIgn $infra_ignored)"
        # the command line as launched, whatever the script has shifted since
        mapfile -d '' -t infra_argv < "/proc/$$/cmdline"
        infra_env=(--default-signal)
        (( 16#$infra_ignored & 1 )) && infra_env+=(--ignore-signal=HUP)
        INFRA_SIGNALS_RESET=$$ exec env "${infra_env[@]}" "${infra_argv[@]}"
    fi
    unset infra_ignored INFRA_SIGNALS_RESET # no trace of the launch in the legs' environment
fi

# infra_setup_go: locate the gc reference toolchain, put it first on PATH.
infra_setup_go() {
    GO="${GO:-$HOME/tools/go/bin/go}"
    [ -x "$GO" ] || infra_die "gc toolchain not found or not executable: $GO (set GO=)"
    PATH="$(dirname -- "$GO"):$PATH"
    export PATH GO
}

# infra_mktemp <tag>: create a private scratch dir under GRAALGO_TMP, export
# it as TMPDIR (so the launcher's -Djava.io.tmpdir follows), set $TMP and
# register cleanup on exit.
infra_mktemp() {
    local root="${GRAALGO_TMP:-$GRAALGO_ROOT/.tmp}"
    mkdir -p "$root" || infra_die "cannot create scratch root $root"
    TMP="$(mktemp -d "$root/${1:-run}.XXXXXX")" || infra_die "mktemp failed under $root"
    export TMPDIR="$TMP"
    # shellcheck disable=SC2064
    trap "rm -rf '$TMP'" EXIT
}

# infra_is_failure <exit> <stderr-file>: true when a graalgo run failed for
# an infrastructure reason rather than because of the Go program. Only
# JVM-level load/launch failures qualify; a guest panic or an internal
# graalgo exception (NPE, ClassCastException, ...) is a real failure.
infra_is_failure() {
    local rc="$1" err="$2"
    case "$rc" in 126|127) return 0 ;; esac
    [ "$rc" = 0 ] && return 1
    [ -f "$err" ] || return 1
    grep -q -E 'Could not find or load main class|java\.lang\.ClassNotFoundException|java\.lang\.NoClassDefFoundError|java\.lang\.UnsupportedClassVersionError|Error: Unable to initialize main class|Error occurred during initialization of VM|(java|graalgo-bundle-run): (command )?not found|Could not create the Java Virtual Machine' "$err"
}

# infra_check_run <label> <exit> <stderr-file>: exit 3 (with the evidence)
# if the run was an infrastructure failure; otherwise return normally.
infra_check_run() {
    if infra_is_failure "$2" "$3"; then
        echo "INFRA $1: graalgo run failed for an infrastructure reason (exit $2):" >&2
        grep -v '^WARNING: ' "$3" | head -5 | sed 's/^/    /' >&2
        exit "$INFRA_EXIT"
    fi
}

# infra_show_diff <workdir>: how a failing differential program differs from
# gc, from <workdir>/{gc,gg}.{out,nerr} (the heads of the two diffs). Every
# m1* runner prints it for every failure: a divergence seen only in a CI log
# must be diagnosable from that log.
infra_show_diff() {
    local w="$1"
    [ -f "$w/gg.nerr" ] || return 0
    diff -a "$w/gc.out" "$w/gg.out" | head -20 | sed 's/^/    out | /'
    diff -a "$w/gc.nerr" "$w/gg.nerr" | head -40 | sed 's/^/    err | /'
}

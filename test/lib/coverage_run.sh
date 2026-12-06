#!/usr/bin/env bash
# test/lib/coverage_run.sh — coverage of the new path (`make coverage`;
# docs/dev/test-standards.md): what the unit tests and the differential gates
# together execute, per package, ratcheted against test/coverage-floors.json.
#
#   Go    internal/toolexec's tests, whose end-to-end tests build instrumented
#         binaries (GRAALGO_TOOL_COVERDIR): suite go-full. The gates' own
#         graalgo-tool is not instrumented: it added 0.1 points and 5 minutes
#         of cold standard-library compiles.
#   Java  the unit classes (`make coverage-java-unit`) and
#         every JVM of the differential gates under the pinned JaCoCo agent
#         (tools/coverage/): suite java-full
#
# The gates are the per-push differential gates themselves, all but
# snapshot-check (35 s for 0.2 points: its corpus programs are what the others
# already run); any failure fails the run (a program that only fails under
# instrumentation is still a failure).
#
# Two phases over one raw directory (RAW, default OUT/raw), so that CI can run
# the first on many runners and the second once (ci.yml: `coverage-collect`
# parts, then `coverage`):
#   collect UNIT...  runs units and leaves their raw data in RAW: UNIT is `go`,
#                    `java-unit` or one of the gates below. Each finished unit
#                    leaves RAW/<unit>.ok (for a Java unit: the digest of the
#                    classes it ran, test/lib/coverage.py classes-digest).
#   report           needs every unit's marker and the same classes as the
#                    Java units ran (`coverage.py complete`: a missing part or
#                    classes of another build would silently lower the
#                    coverage), merges the data, reports and checks the floors.
# No argument: `collect` of every unit into a fresh RAW, then `report`
# (`make coverage`). `collect` needs `make generate build java-test-classes`;
# `report` needs the classes of that build and the sources, not a toolchain.
#
# Usage: test/lib/coverage_run.sh [collect UNIT... | report]
# Env: GO (collect), GRAALVM_HOME (the JDK of the runs; `report` needs a java),
#      GRAALGO_JAVA_OPTS (JVM flags; kept),
#      COVERAGE_OUT (where the reports and logs are copied; default
#      <repo>/.tmp/coverage), COVERAGE_RAW (default $COVERAGE_OUT/raw),
#      COVERAGE_JOBS (gates at a time; default 1),
#      COVERAGE_GATES (default: the list below),
#      COVERAGE_CHECK (off: measure only, no floor check)
# Exit: the infra.sh contract (0 pass, 1 a gate or a floor failed, 2 usage,
# 3 infra).
set -uo pipefail
HERE="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=infra.sh
. "$HERE/infra.sh"
ROOT="$GRAALGO_ROOT"
GRAALVM_HOME="${GRAALVM_HOME:-$HOME/tools/graalvm-jdk-25}"
export GRAALVM_HOME
GATES="${COVERAGE_GATES:-test-m1a test-m1w13 test-imgcheck test-m1r test-m1c test-m1d test-gotest test-goroutine-modes}"
UNITS="go java-unit $GATES"
OUT="${COVERAGE_OUT:-$ROOT/.tmp/coverage}"
CLASSES="$ROOT/internal/backend/truffle/out/classes"
LIB="$ROOT/tools/coverage/lib"
(cd "$LIB" && sha256sum --quiet --strict -c SHA256SUMS.txt) || infra_die "JaCoCo jar checksum mismatch ($LIB)"
AGENT=("$LIB"/jacocoagent-*.jar)
CLI=("$LIB"/jacococli-*.jar)
mkdir -p "$OUT" || infra_die "cannot create $OUT"
OUT="$(cd "$OUT" && pwd)"
RAW="${COVERAGE_RAW:-$OUT/raw}"
usage() {
    echo "usage: coverage_run.sh [collect UNIT... | report]   (units: $UNITS)" >&2
    exit "$USAGE_EXIT"
}
fail=0
step() { # <name> <command...>: timed; the log is shown only on failure
    local name="$1" t0=$SECONDS st=0
    shift
    "$@" >"$OUT/$name.log" 2>&1 || st=$?
    printf 'coverage: %-10s %4d s  %s\n' "$name" $((SECONDS - t0)) "$([ "$st" = 0 ] && echo ok || echo "FAILED ($st)")"
    if [ "$st" != 0 ]; then
        tail -40 "$OUT/$name.log"
        fail=1
    fi
    return "$st"
}
mark() { # <unit> <content>: the unit finished and produced its data
    printf '%s\n' "$2" >"$RAW/$1.ok"
}
agent_opts() { # <name> -> JVM flags that record into exec/<name>.exec
    printf -- '-javaagent:%s=destfile=%s,append=true,includes=graalgo.* -Dgraalgo.coverage.dump=true' \
        "${AGENT[0]}" "$RAW/exec/$1.exec"
}
go_tests() {
    local covdata="$W/covdata"
    mkdir -p "$covdata" "$RAW/go"
    (cd "$ROOT/internal/toolexec" && mkdir -p .tmp \
        && PATH="$(dirname "$GO"):$PATH" TMPDIR="$PWD/.tmp" GOTMPDIR="$PWD/.tmp" \
           GRAALGO_TOOL_COVERDIR="$covdata" \
           "$GO" test -count=1 -parallel 4 -coverpkg=./... -coverprofile="$RAW/go/unit.cov" ./...) \
        && "$GO" tool covdata textfmt -i="$covdata" -o="$RAW/go/e2e.cov"
}
java_digest() {
    python3 "$HERE/coverage.py" classes-digest "$CLASSES"
}
collect() { # UNIT...
    local unit gates=() digest
    for unit in "$@"; do
        case " $UNITS " in *" $unit "*) ;; *) echo "coverage_run.sh: unknown unit $unit" >&2; usage ;; esac
    done
    infra_setup_go
    infra_mktemp coverage-work
    W="$TMP"
    # The gates get their own scratch directories: not under this one's TMPDIR.
    unset TMPDIR
    mkdir -p "$RAW/exec" || infra_die "cannot create $RAW"
    digest="$(java_digest)" || infra_die "no classes in $CLASSES (make build java-test-classes)"
    for unit in "$@"; do
        case "$unit" in
        go)
            rm -rf "$RAW/go" "$RAW/go.ok"
            step go go_tests && mark go -
            ;;
        java-unit)
            rm -f "$RAW/exec/java-unit.exec" "$RAW/java-unit.ok"
            step java-unit make -C "$ROOT" -o build -o java-test-classes coverage-java-unit \
                JAVA_TEST_OPTS="${JAVA_TEST_OPTS:-} $(agent_opts java-unit)" && mark java-unit "$digest"
            ;;
        *) gates+=("$unit") ;;
        esac
    done
    [ "${#gates[@]}" = 0 ] && return
    local name
    name="gates-$(IFS=+; echo "${gates[*]}")"
    rm -f "$RAW/exec/$name.exec"
    # Class-data sharing is off: the agent rewrites the classes the archive maps.
    step "$name" env GRAALGO_CDS=off \
        GRAALGO_JAVA_OPTS="${GRAALGO_JAVA_OPTS:-} $(agent_opts "$name")" \
        python3 "$HERE/gates.py" run --ratchet off -k -j "${COVERAGE_JOBS:-1}" \
            --json "$OUT/$name.json" "${gates[@]}" \
        && for unit in "${gates[@]}"; do mark "$unit" "$digest"; done
}
report() {
    [ -x "$GRAALVM_HOME/bin/java" ] || infra_die "no java in GRAALVM_HOME=$GRAALVM_HOME"
    python3 "$HERE/coverage.py" complete "$RAW" --classes "$CLASSES" $UNITS || return 1
    python3 "$HERE/coverage.py" go "$RAW/go/unit.cov" "$RAW/go/e2e.cov" --json "$OUT/go-full.json" \
        && "$GRAALVM_HOME/bin/java" -Xmx1g -jar "${CLI[0]}" report "$RAW"/exec/*.exec --quiet \
            --classfiles "$CLASSES" --sourcefiles "$ROOT/internal/backend/truffle/src/main/java" \
            --xml "$OUT/java.xml" \
        && python3 "$HERE/coverage.py" java "$OUT/java.xml" --json "$OUT/java-full.json"
}
check() {
    if [ "${COVERAGE_CHECK:-on}" != off ]; then
        local suite
        for suite in go-full java-full; do
            python3 "$HERE/coverage.py" check "$suite" "$OUT/$suite.json" || fail=1
        done
    fi
}
report_and_check() {
    if ! report >"$OUT/report.txt" 2>&1; then
        cat "$OUT/report.txt"
        infra_die "cannot report coverage"
    fi
    cat "$OUT/report.txt"
    check
}
case "${1:-}" in
"")
    rm -rf "$RAW"
    # shellcheck disable=SC2086
    collect $UNITS
    # A failed unit is its own verdict: a report over the rest would be partial.
    [ "$fail" = 0 ] || exit 1
    report_and_check
    ;;
collect)
    shift
    [ "$#" -gt 0 ] || usage
    collect "$@"
    ;;
report)
    [ "$#" = 1 ] || usage
    report_and_check
    ;;
*) usage ;;
esac
exit "$fail"

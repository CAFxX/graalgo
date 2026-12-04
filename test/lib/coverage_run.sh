#!/usr/bin/env bash
# test/lib/coverage_run.sh — coverage of the new path (`make coverage`;
# docs/dev/test-standards.md): what the unit tests and the differential gates
# together execute, per package, ratcheted against test/coverage-floors.json.
#
#   Go    internal/toolexec's tests, whose end-to-end tests build instrumented
#         binaries (GRAALGO_TOOL_COVERDIR): suite go-full. The gates' own
#         graalgo-tool is not instrumented: it added 0.1 points and 5 minutes
#         of cold standard-library compiles.
#   Java  the unit classes that stay after M3 (`make coverage-java-unit`) and
#         every JVM of the differential gates under the pinned JaCoCo agent
#         (tools/coverage/): suite java-full
#
# The gates are the per-push differential gates themselves, all but
# snapshot-check (35 s for 0.2 points: its corpus programs are what the others
# already run); any failure fails the run (a program that only fails under
# instrumentation is still a failure).
#
# Needs `make build java-test-classes`. Usage: test/lib/coverage_run.sh
# Env: GO, GRAALVM_HOME, GRAALGO_JAVA_OPTS (JVM flags; kept),
#      COVERAGE_OUT (where the reports and logs are copied; default
#      <repo>/.tmp/coverage), COVERAGE_JOBS (gates at a time; default 1),
#      COVERAGE_GATES (default: the list below),
#      COVERAGE_CHECK (off: measure only, no floor check)
# Exit: the infra.sh contract (0 pass, 1 a gate or a floor failed, 3 infra).
set -uo pipefail
HERE="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=infra.sh
. "$HERE/infra.sh"
ROOT="$GRAALGO_ROOT"
infra_setup_go
GRAALVM_HOME="${GRAALVM_HOME:-$HOME/tools/graalvm-jdk-25}"
export GRAALVM_HOME GO

GATES="${COVERAGE_GATES:-test-m1a test-m1w13 test-imgcheck test-m1r test-m1c test-m1d test-gotest test-goroutine-modes}"
OUT="${COVERAGE_OUT:-$ROOT/.tmp/coverage}"
LIB="$ROOT/tools/coverage/lib"
(cd "$LIB" && sha256sum --quiet --strict -c SHA256SUMS.txt) || infra_die "JaCoCo jar checksum mismatch ($LIB)"
AGENT=("$LIB"/jacocoagent-*.jar)
CLI=("$LIB"/jacococli-*.jar)
mkdir -p "$OUT" || infra_die "cannot create $OUT"
# The work directory is this run's own (nothing of an earlier run is counted)
# and removed on exit (infra.sh).
OUT="$(cd "$OUT" && pwd)"
infra_mktemp coverage-work
W="$TMP"
mkdir -p "$W/covdata" "$W/exec" "$W/scope" || infra_die "cannot create $W"
# The gates get their own scratch directories: not under this one's TMPDIR.
unset TMPDIR

agent_opts() { # <name> -> JVM flags that record into exec/<name>.exec
    printf -- '-javaagent:%s=destfile=%s,append=true,includes=graalgo.* -Dgraalgo.coverage.dump=true' \
        "${AGENT[0]}" "$W/exec/$1.exec"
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
}

go_tests() {
    cd "$ROOT/internal/toolexec" && mkdir -p .tmp \
        && PATH="$(dirname "$GO"):$PATH" TMPDIR="$PWD/.tmp" GOTMPDIR="$PWD/.tmp" \
           GRAALGO_TOOL_COVERDIR="$W/covdata" \
           "$GO" test -count=1 -parallel 4 -coverpkg=./... -coverprofile="$W/unit.cov" ./...
}
step go go_tests

step java-unit make -C "$ROOT" -o build -o java-test-classes coverage-java-unit \
    JAVA_TEST_OPTS="${JAVA_TEST_OPTS:-} $(agent_opts unit)"

# Class-data sharing is off: the agent rewrites the classes the archive maps.
# shellcheck disable=SC2086
step gates env GRAALGO_CDS=off \
    GRAALGO_JAVA_OPTS="${GRAALGO_JAVA_OPTS:-} $(agent_opts gates)" \
    python3 "$HERE/gates.py" run --ratchet off -k -j "${COVERAGE_JOBS:-1}" \
        --json "$OUT/gate-times.json" $GATES

report() {
    "$GO" tool covdata textfmt -i="$W/covdata" -o="$W/e2e.cov" \
        && python3 "$HERE/coverage.py" go "$W/unit.cov" "$W/e2e.cov" --json "$OUT/go-full.json" \
        && python3 "$HERE/coverage.py" java-scope "$ROOT/internal/backend/truffle/out/classes" "$W/scope" \
        && "$GRAALVM_HOME/bin/java" -Xmx1g -jar "${CLI[0]}" report "$W"/exec/*.exec --quiet \
            --classfiles "$W/scope" --sourcefiles "$ROOT/internal/backend/truffle/src/main/java" \
            --xml "$OUT/java.xml" \
        && python3 "$HERE/coverage.py" java "$OUT/java.xml" --json "$OUT/java-full.json"
}
if ! report >"$OUT/report.txt" 2>&1; then
    cat "$OUT/report.txt"
    infra_die "cannot report coverage"
fi
cat "$OUT/report.txt"

if [ "${COVERAGE_CHECK:-on}" != off ]; then
    for suite in go-full java-full; do
        python3 "$HERE/coverage.py" check "$suite" "$OUT/$suite.json" || fail=1
    done
fi
exit "$fail"

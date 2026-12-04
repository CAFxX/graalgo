#!/usr/bin/env bash
# test/gotest/run.sh — differential gate of `go test` through graalgo-tool
# (`make test-gotest`; docs/arch/toolexec-design.md §6, milestone M2): the
# module test/gotest/mod tested by the stock `go test` with gc and with
# -toolexec graalgo-tool and graalgo's fork (testing, flag, testdeps and
# the rest from upstream's source), test binaries run on the node package.
# Compared: combined output, exit status; normalized by norm.py (timing,
# scheduling order, dump frames).
#
# Legs, cheapest process count that covers the surface:
#   go test      the cmd/go protocol, one JVM per package: -json (test2json,
#                ok/FAIL lines, vet), a panicking and a timing-out package
#                (-timeout's panic and its dump of every goroutine), and
#                result caching (a second run prints "(cached)");
#   binaries     `go test -c`, then many -test.* flag sets of the testing
#                package in one JVM (test/lib/batchrun.sh).
# Planted failure: a graalgo build with -tags gotestplant, whose test logs
# another value, must be reported as diverging — or the gate fails.
#
# The gc leg is replayed from the oracle cache (test/lib/gcoracle.sh), except
# the caching case (cmd/go's own cache is what it tests).
#
# Both legs run with GOMAXPROCS=4.
#
# Env:   GO, GRAALVM_HOME, GRAALGO_TMP (see test/lib/infra.sh),
#        GRAALGO_JAVA_OPTS (JVM flags of the graalgo leg),
#        GOTEST_TIMEOUT (seconds per command or run, default 300)
# Exit:  the infra.sh contract (0 pass, 1 divergence, 2 usage, 3 infra).
set -uo pipefail
HERE="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../lib/infra.sh
. "$HERE/../lib/infra.sh"
# shellcheck source=../lib/toolexec.sh
. "$HERE/../lib/toolexec.sh"
ROOT="$GRAALGO_ROOT"
[ $# -eq 0 ] || { echo "usage: test/gotest/run.sh" >&2; exit 2; }

infra_setup_go
GRAALVM_HOME="${GRAALVM_HOME:-$HOME/tools/graalvm-jdk-25}"
export GRAALVM_HOME
RUNNER="$ROOT/internal/backend/graalgo-bundle-run"
[ -x "$RUNNER" ] || infra_die "runner not found: $RUNNER"
[ -f "$ROOT/internal/backend/truffle/out/classes/graalgo/launcher/BundleMain.class" ] \
    || infra_die "backend not built (BundleMain missing) — run \`make build\` at the repo root"
command -v python3 >/dev/null || infra_die "python3 not found"
python3 "$HERE/test_norm.py" -q || { echo "gotest: norm.py's own tests failed"; exit 1; }
infra_mktemp gotest
TIMEOUT="${GOTEST_TIMEOUT:-300}"
export TOOLEXEC_TEST_TIMEOUT="$TIMEOUT"
# Both legs: -test.parallel and -test.cpu default to it.
export GOMAXPROCS=4
toolexec_setup
# shellcheck source=../lib/gcoracle.sh
. "$HERE/../lib/gcoracle.sh"
# shellcheck source=../lib/batchrun.sh
. "$HERE/../lib/batchrun.sh"

cp -r "$HERE/mod" "$TMP/mod"
MOD="$TMP/mod"

# The go test cases: id, then the arguments.
CMD_CASES=(
    "json -json -skip TestParallel ./calc ./fail"
    "panic ./boom"
    "timeout -timeout 2s ./hang"
)
# The test binary cases: id, package, then the arguments ('|' as in
# -test.run: no field holds a space).
BIN_CASES=(
    "verbose calc -test.v=true"
    "select calc -test.v=true -test.run=TestAdd/1|TestSk|Example -test.skip=TestSkip"
    "count calc -test.v=true -test.count=2 -test.run=TestAdd -test.failfast=true"
    "shuffle calc -test.v=true -test.shuffle=1234 -test.run=TestA|TestS|TestD"
    "list calc -test.list=."
    "cpu calc -test.v=true -test.short=true -test.cpu=1,2 -test.parallel=1 -test.run=TestPar|TestSkip"
    "bench calc -test.run=NoTest -test.bench=. -test.benchmem -test.benchtime=100x"
    "userflag calc -calc.level=7 -test.v=true -test.run=TestSetup"
    "profiles calc -test.run=TestAdd -test.cpuprofile=cpu.out -test.memprofile=mem.out -test.outputdir=."
    "badflag calc -test.nosuchflag"
    "failures fail -test.v=true -test.fullpath=true"
    "failfast fail -test.failfast=true"
    "offset calc -test.v=true -test.run=TestOffset"
)

# The run's scratch path, and the two legs' test binary directories.
scrub() { sed "s|$TMP/g[cg]bin|TMPDIR/bin|g; s|$TMP|TMPDIR|g" "$1" > "$2"; }

pass=0
fail=0

# same <dir>: whether the two legs of <dir> agree; the differences to
# <dir>/diff.
same() {
    local d="$1" s ok=0
    : > "$d/diff"
    [ "$(cat "$d/gc.status")" = "$(cat "$d/gg.status")" ] \
        || { echo "exit status: gc $(cat "$d/gc.status"), graalgo $(cat "$d/gg.status")" >> "$d/diff"; ok=1; }
    for s in out err; do
        grep -av '^WARNING: \|^NOTE: Picked up' "$d/gg.$s" > "$d/gg.$s.kept"
        scrub "$d/gg.$s.kept" "$d/gg.$s.scrubbed"
        python3 "$HERE/norm.py" "$d/gc.$s" > "$d/gc.$s.norm" || infra_die "norm.py failed"
        python3 "$HERE/norm.py" "$d/gg.$s.scrubbed" > "$d/gg.$s.norm" || infra_die "norm.py failed"
        diff -u --label "gc $s" --label "graalgo $s" "$d/gc.$s.norm" "$d/gg.$s.norm" >> "$d/diff" || ok=1
    done
    return "$ok"
}

check() { # <id>
    local d="$TMP/w/$1"
    infra_check_run "$1" "$(cat "$d/gg.status")" "$d/gg.err"
    if [ ! -s "$d/gc.out" ]; then
        echo "FAIL $1: gc printed nothing (nothing was compared)"
        fail=$((fail + 1))
    elif same "$d"; then
        pass=$((pass + 1))
    else
        echo "FAIL $1"
        head -40 "$d/diff" | sed 's/^/    /'
        fail=$((fail + 1))
    fi
}

# --- go test -----------------------------------------------------------
gc_cmd() {
    local st=0
    ( cd "$MOD" && timeout "$TIMEOUT" "$GO" test -count=1 -tags=purego "${args[@]}" ) >"$w/gc.raw" 2>&1 || st=$?
    scrub "$w/gc.raw" "$w/gc.out"
    : > "$w/gc.err"
    echo "$st" > "$w/gc.status"
}
for c in "${CMD_CASES[@]}"; do
    read -r -a args <<< "$c"
    id="${args[0]}"
    args=("${args[@]:1}")
    w="$TMP/w/$id"
    mkdir -p "$w"
    gc_oracle "$w" "$MOD" gc_cmd gotest "${args[@]}"
    st=0
    ( cd "$MOD" && toolexec_test "$RUNNER" "${args[@]}" ) >"$w/gg.out" 2>&1 || st=$?
    : > "$w/gg.err"
    echo "$st" > "$w/gg.status"
    check "$id"
done

# --- result caching ----------------------------------------------------
# A copy of the module with a file of this run's own (neither leg may hit
# an earlier run's cached result) whose inputs are old (cmd/go does not
# cache a result that read a just-written file).
cp -r "$MOD" "$TMP/cachemod"
printf 'package calc\n\nconst stamp = "%s"\n' "$TMP" > "$TMP/cachemod/calc/stamp_test.go"
touch -d '1 hour ago' "$TMP/cachemod/calc/testdata/words.txt"
w="$TMP/w/cache"
mkdir -p "$w"
st=0
# go-test-cache: this case compares the two legs' caching; the module is new in every run
( cd "$TMP/cachemod" && timeout "$TIMEOUT" "$GO" test -tags=purego ./calc \
    && timeout "$TIMEOUT" "$GO" test -tags=purego ./calc ) >"$w/gc.raw" 2>&1 || st=$?
scrub "$w/gc.raw" "$w/gc.out"
: > "$w/gc.err"
echo "$st" > "$w/gc.status"
grep -q '(cached)$' "$w/gc.out" || infra_die "gc did not cache the test result: $(cat "$w/gc.out")"
st=0
# go-test-cache: the graalgo leg of the same case
( cd "$TMP/cachemod" && toolexec_test_cached "$RUNNER" ./calc && toolexec_test_cached "$RUNNER" ./calc ) >"$w/gg.out" 2>&1 || st=$?
: > "$w/gg.err"
echo "$st" > "$w/gg.status"
check cache

# --- test binaries -----------------------------------------------------
mkdir -p "$TMP/gcbin" "$TMP/ggbin" "$TMP/plantbin"
( cd "$MOD" && toolexec_test "$RUNNER" -c -o "$TMP/ggbin/" ./calc ./fail ) >"$TMP/ggbin.log" 2>&1 \
    || { echo "FAIL go test -c through graalgo-tool"; head -30 "$TMP/ggbin.log"; exit 1; }
( cd "$MOD" && toolexec_test "$RUNNER" -tags=purego,gotestplant -c -o "$TMP/plantbin/" ./calc ) >"$TMP/plant.log" 2>&1 \
    || { echo "FAIL go test -c of the planted build"; head -30 "$TMP/plant.log"; exit 1; }

gc_bin() {
    local st=0
    if [ ! -x "$TMP/gcbin/$pkg.test" ]; then
        ( cd "$MOD" && timeout "$TIMEOUT" "$GO" test -c -tags=purego -o "$TMP/gcbin/$pkg.test" "./$pkg" ) \
            >"$w/gc.build" 2>&1 || infra_die "gc cannot build the tests of $pkg: $(head -5 "$w/gc.build")"
    fi
    ( cd "$MOD/$pkg" && timeout "$TIMEOUT" "$TMP/gcbin/$pkg.test" "${args[@]}" ) >"$w/gc.raw" 2>"$w/gc.rawerr" </dev/null || st=$?
    scrub "$w/gc.raw" "$w/gc.out"
    scrub "$w/gc.rawerr" "$w/gc.err"
    # a flag error prints on stderr only
    [ -s "$w/gc.out" ] || echo "(no standard output)" > "$w/gc.out"
    echo "$st" > "$w/gc.status"
}
declare -A P_BIN=() P_PKG=() P_ARGS=()
gg_proc() { # <id>: a binary case in its own process -> exit status
    local st=0 a
    read -r -a a <<< "${P_ARGS[$1]}"
    ( cd "$MOD/${P_PKG[$1]}" && timeout "$TIMEOUT" "${P_BIN[$1]}" "${a[@]}" ) \
        >"$TMP/w/$1/gg.out" 2>"$TMP/w/$1/gg.err" </dev/null || st=$?
    return "$st"
}
queue() { # <id> <bin dir> <pkg> <args...>
    local id="$1" bin="$2/$3.test" pkg="$3"
    shift 3
    mkdir -p "$TMP/w/$id"
    P_BIN[$id]="$bin" P_PKG[$id]="$pkg" P_ARGS[$id]="$*"
    batch_add "$id" "$MOD/$pkg" "$bin" /dev/null "$TMP/w/$id/gg.out" "$TMP/w/$id/gg.err" "$TIMEOUT" "$@"
}
batch_init
ids=()
for c in "${BIN_CASES[@]}"; do
    read -r -a args <<< "$c"
    id="${args[0]}" pkg="${args[1]}"
    args=("${args[@]:2}")
    w="$TMP/w/$id"
    mkdir -p "$w"
    gc_oracle "$w" "$MOD" gc_bin gotest-bin "$pkg" "${args[@]}"
    queue "$id" "$TMP/ggbin" "$pkg" "${args[@]}"
    ids+=("$id")
done
queue planted "$TMP/plantbin" calc -test.v=true -test.run=TestOffset
cp "$TMP/w/offset"/gc.{status,out,err} "$TMP/w/planted/"
batch_run "$RUNNER" gg_proc
for id in "${ids[@]}"; do
    d="$TMP/w/$id"
    echo "${BATCH_STATUS[$id]}" > "$d/gg.status"
    [ -s "$d/gg.out" ] || echo "(no standard output)" > "$d/gg.out"
    check "$id"
done
d="$TMP/w/planted"
echo "${BATCH_STATUS[planted]}" > "$d/gg.status"
if same "$d" || ! grep -q 'offset 1' "$d/diff"; then
    echo "FAIL planted: the planted divergence (offset 1 for gc's offset 0) was not reported"
    head -20 "$d/diff" | sed 's/^/    /'
    fail=$((fail + 1))
else
    pass=$((pass + 1))
fi

echo "gotest: $pass passed, $fail failed"
[ "$fail" -eq 0 ]

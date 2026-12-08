#!/usr/bin/env bash
# Native differential fuzzing (GG-0037(i)): testing.F fuzzing of pure
# stdlib functions with identical corpora under gc and graalgo.
#
# 1. `go test -fuzz` grows the mutated corpus per target. Mutations
#    live in the fuzz cache, NOT in testdata/fuzz (that only receives
#    failing inputs), so -test.fuzzcachedir points the cache at a
#    known directory under --out. The f.Add seeds are written
#    nowhere by the fuzzer; seeddump materializes them from seeds.go
#    (the single source of truth) in corpus-file format.
# 2. replay.py materializes seeds + mutations as single-file
#    programs, failing loud if the corpus drops below the seed floor
#    or contains no mutated input (--require-mutated).
# 3. `diffharness run` executes the materialized corpus differential
#    gc vs graalgo through the shared oracle (GG-0030).
#
# A divergence is a graalgo bug: the functions are pure and the inputs
# are identical on both legs.
#
# Usage: run_fuzz_native.sh [--fuzztime SEC] [--out DIR]
#
# Environment:
#   DH_GO        Go toolchain root (default: ~/tools/go, else PATH)
#   GRAALVM_HOME GraalVM root for the graalgo backend
#   PHASE1_DIR   phase-1 tree with the graalgo-run launcher
set -euo pipefail

HERE="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
DH_ROOT="$(cd "$HERE/.." && pwd)"
REPO_ROOT="$(cd "$DH_ROOT/../.." && pwd)"

export TMPDIR="${TMPDIR:-$HOME/workspace/.tmp}"
mkdir -p "$TMPDIR"

if [ -z "${DH_GO:-}" ]; then
  if [ -x "$HOME/tools/go/bin/go" ]; then
    export DH_GO="$HOME/tools/go"
  fi
fi
if [ -n "${DH_GO:-}" ]; then
  export PATH="$DH_GO/bin:$PATH"
fi
export GOTOOLCHAIN=local
export GRAALVM_HOME="${GRAALVM_HOME:-$HOME/tools/graalvm-jdk-25}"
export PHASE1_DIR="${PHASE1_DIR:-$REPO_ROOT/phases/phase1}"

FUZZTIME="30"
OUTDIR=""
while [ $# -gt 0 ]; do
  case "$1" in
    --fuzztime) FUZZTIME="$2"; shift 2;;
    --out) OUTDIR="$2"; shift 2;;
    *) echo "unknown arg: $1" >&2; exit 2;;
  esac
done
OUTDIR="${OUTDIR:-$DH_ROOT/test-results/fuzz-native}"
mkdir -p "$OUTDIR"
# Absolute: the fuzz cache path is handed to test binaries whose
# working directory is the package dir, not the caller's cwd.
OUTDIR="$(cd "$OUTDIR" && pwd)"

FUZZCACHE="$OUTDIR/fuzz-cache"
SEEDDIR="$OUTDIR/seed-corpus"
rm -rf "$FUZZCACHE" "$SEEDDIR"
mkdir -p "$FUZZCACHE" "$SEEDDIR"

echo "== [1/4] native fuzz: grow corpora (${FUZZTIME}s per target) =="
cd "$HERE"
for target in FuzzStringsToUpper FuzzStringsToLower FuzzStringsTrimSpace \
    FuzzStringsCount FuzzStringsReplaceAll FuzzStrconvAtoi FuzzStrconvItoa \
    FuzzBytesToUpper; do
  echo "--- $target ---"
  go test -run=NONE -fuzz="$target" -fuzztime="${FUZZTIME}s" \
    -test.fuzzcachedir="$FUZZCACHE" . 2>&1 | tail -2
done

echo "== [2/4] replay: materialize differential corpus (seeds + mutations) =="
go build -o "$OUTDIR/seeddump" ./seeddump
"$OUTDIR/seeddump" --out "$SEEDDIR"
REPLAY_DIR="$OUTDIR/replay-corpus"
rm -rf "$REPLAY_DIR" && mkdir -p "$REPLAY_DIR"
python3 "$HERE/replay.py" \
  --seeds "$SEEDDIR" \
  --fuzzdir "$FUZZCACHE" \
  --fuzzdir "$HERE/testdata/fuzz" \
  --require-mutated \
  --out "$REPLAY_DIR" | tee "$OUTDIR/replay.log"

echo "== [3/4] differential: gc vs graalgo =="
cd "$DH_ROOT"
go build -o "$OUTDIR/diffharness" ./cmd/diffharness
rc=0
PHASE1_DIR="$PHASE1_DIR" \
"$OUTDIR/diffharness" run \
  -config "$DH_ROOT/backends.json" \
  -corpus "$REPLAY_DIR" \
  -out "$OUTDIR/report.json" 2>&1 | tee "$OUTDIR/run.log" || rc=$?

echo "== [4/4] verdict =="
if [ $rc -eq 0 ]; then
  echo "FUZZ-NATIVE GREEN: zero divergences (see $OUTDIR/report.json)"
else
  echo "FUZZ-NATIVE RED: divergences above (see $OUTDIR/report.json)"
fi
exit $rc

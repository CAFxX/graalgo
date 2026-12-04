#!/usr/bin/env bash
# test/lib/javabundle.sh — build Go programs with graalgo for the Java tests that run linked
# programs (graalgo.test.Bundles):
#
#   javabundle.sh <work dir> <program.go>...
#
# Each <name>.go (a one-file main package) becomes the linked program <work dir>/<name>, which
# runs on internal/backend/graalgo-bundle-run. The toolchain is set up once per call.
#
# Env:  as test/lib/toolexec.sh (GO, GRAALVM_HOME). Needs `make build`.
# Exit: the infra.sh contract (3: cannot build).
set -uo pipefail
HERE="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=infra.sh
. "$HERE/infra.sh"
# shellcheck source=toolexec.sh
. "$HERE/toolexec.sh"

[ $# -ge 2 ] || infra_die "usage: javabundle.sh <work dir> <program.go>..."
infra_setup_go
export GRAALVM_HOME="${GRAALVM_HOME:-$HOME/tools/graalvm-jdk-25}"
TMP="$(cd -- "$1" && pwd)" || infra_die "no work directory $1"
export TMPDIR="$TMP"
shift
# The programs run from the test JVM, not from this shell: a class-data-sharing archive set up
# here would not reach them.
export GRAALGO_CDS=off
toolexec_setup

for src in "$@"; do
    name="$(basename -- "$src" .go)"
    d="$TMP/src/$name"
    mkdir -p "$d" && cp -- "$src" "$d/main.go" || infra_die "cannot copy $src"
    printf 'module bundles/%s\n\ngo 1.27\n' "$name" >"$d/go.mod"
    ( cd "$d" && toolexec_build "$TMP/$name" "$GRAALGO_ROOT/internal/backend/graalgo-bundle-run" ) \
        || infra_die "graalgo-tool cannot build $src"
done

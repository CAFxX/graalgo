#!/usr/bin/env bash
# internal/toolexec/install.sh GRAALGO_HOME — assemble a graalgo installation
# from this tree (`make graalgo`; layout: docs/arch/toolexec-design.md §1,
# internal/toolexec/launcher):
#
#   bin/graalgo                  the launcher (cmd/graalgo-launcher)
#   libexec/compile              graalgo-tool
#   libexec/graalgo-stub         the front of every linked program
#   libexec/graalgo-bundle-run   link to the tree's runner (needs `make build`)
#   goroot/                      the upstream distribution of $GO with stdlib/
#                                applied (§5.1)
#   lib/MANIFEST.sha256          hashes of the backend the runner loads: part of
#                                the link tool's identity, so that `go test`
#                                does not reuse results of another backend
#
# A development installation: it runs the backend classes of this tree.
# Rerunning replaces it; a goroot/ this script did not write is not touched.
# Env: GO (default go).
set -euo pipefail
ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
[ $# -eq 1 ] || { echo "usage: install.sh GRAALGO_HOME" >&2; exit 2; }
mkdir -p "$1/bin" "$1/libexec" "$1/lib"
OUT="$(cd -- "$1" && pwd)"
GO="${GO:-go}"
B="$ROOT/internal/backend"
[ -f "$B/truffle/out/classes/graalgo/launcher/BundleMain.class" ] \
    || { echo "install.sh: backend not built (run \`make build\`)" >&2; exit 1; }
export CGO_ENABLED=0 GOTOOLCHAIN=local GOFLAGS=
stub_id="GRAALGO-STUB-BUILDID/GRAALGO-STUB-BUILDID/GRAALGO-STUB-BUILDID/GRAALGO-STUB-BUILDID"
upstream="$("$GO" env GOROOT)"
[ ! -f "$OUT/.graalgo-home" ] || rm -rf "$OUT/goroot"
: > "$OUT/.graalgo-home"
( cd "$ROOT/internal/toolexec"
  "$GO" build -o "$OUT/bin/graalgo" ./cmd/graalgo-launcher
  "$GO" build -o "$OUT/libexec/compile" ./cmd/graalgo-tool
  "$GO" build -ldflags="-buildid=$stub_id" -o "$OUT/libexec/graalgo-stub" ./cmd/graalgo-stub
  "$GO" run ./cmd/graalgo-goroot -stdlib "$ROOT/stdlib" -upstream "$upstream" -o "$OUT/goroot" )
ln -sfn "$B/graalgo-bundle-run" "$OUT/libexec/graalgo-bundle-run"
( cd "$B" && find truffle/out/classes truffle/lib -type f -print0 | LC_ALL=C sort -z | xargs -0 sha256sum ) \
    > "$OUT/lib/MANIFEST.sha256"
echo "graalgo installed: $OUT/bin/graalgo"

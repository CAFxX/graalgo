# stdlib — graalgo's standard-library fork

graalgo compiles **upstream Go's own std source**. The only
differences live here, and nowhere else (no tool keeps a package list):

- [fork/](fork/) — *replaced* packages, one complete directory per import
  path. Today only [fork/runtime/](fork/runtime/): the facade `runtime`
  (upstream's declarations and docs; body-less functions are resolved by the
  [intrinsic registry](../internal/toolexec/intrinsics/README.md)) and
  [fork/runtime/race/](fork/runtime/race/).
- [patches/](patches/) — minimal diffs, `patches/<import path>/<file>.patch`
  Upstream Go is never modified in place.
- `add/` — *added* packages, `add/<import path>/`: graalgo's own std
  packages, which must **not** exist upstream (re-checked at every Go
  upgrade) and hold Go source only — body-less functions with a self
  `//go:linkname`, resolved by the intrinsic registry, never assembly
  ([ADR-0026](../docs/dev/adr/ADR-0026-go-calls-out.md) §2). Being in
  GOROOT makes them std (`go list`: `Standard=true`); the fork-size audit
  counts them apart from upstream's changes, and the lists that enumerate
  upstream's std (the vendor manifest and exclusion list of
  [tools/stdlib-fork/](../tools/stdlib-fork/), `test/gotest/std.txt`) never
  include them. Under stock gc an import of one fails at build time.

[internal/toolexec/fork/](../internal/toolexec/fork/) validates and applies
all three to the tracked release (`make goroot`, or the `-overlay` the test
scripts build via [test/lib/toolexec.sh](../test/lib/toolexec.sh)). It
rejects any file directly in `fork/`, `patches/` or `add/` — which is why this
README sits here and not inside them.

**Not here:** the pinned release, vendor manifest and exclusion list
([tools/stdlib-fork/](../tools/stdlib-fork/)). Fixing a std behavior usually
means fixing the backend or an intrinsic ([docs/MAP.md](../docs/MAP.md)).

**Test:** `cd internal/toolexec && go test ./fork`; `make test-m1r test-m1c`
([toolexec-design.md](../docs/arch/toolexec-design.md) D8, §5).

# tools — developer tooling, not the product

| Path | What |
|---|---|
| [land.sh](land.sh) | lands a lane: fast-forwards `master` only to a branch whose worktree holds the stamp a complete green `make pre-land` writes ([AGENTS.md](../AGENTS.md) §4) |
| [req/](req/README.md) | requirements CLI over [requirements/](../requirements/); `req lint` runs in `make check` |
| [mutation/](mutation/) | plants the mutants of [mutants.json](mutation/mutants.json) on a scratch copy and requires `snapshot-check` and the m1a/m1r/m1c/m1d/m1w13 gates, narrowed to each mutant's kill programs (survivors re-run in full), to go red (`make mutation`, nightly) |
| [torture/](torture/) | scheduler torture battery |
| [coverage/](coverage/lib/LIB.md) | the pinned JaCoCo jars of `make coverage` ([test/lib/coverage.py](../test/lib/coverage.py)) |
| [jars/](jars/fetch_jars.py) | fetches and checks the pinned third-party jars (none is in git); run by the builds, tests in `make check` |
| [godebug-diff/](godebug-diff/) | emulated GODEBUG knobs vs gc (probes built through graalgo-tool, run on graalgo-bundle-run) |
| [stdlib-fork/](stdlib-fork/) | the pinned release, [vendoring procedure](stdlib-fork/VENDORING.md) and manifest, coupled-package measurement, `exclusions.yaml` (checked by `make check`); the fork itself is [stdlib/](../stdlib/README.md) |
| [stdlib-vendor/](stdlib-vendor/) | vendors and verifies a pinned GOROOT source tree |
| [stdlib-excl/](stdlib-excl/README.md) | exclusion-list validator (in `make check`) and coupled-package measurement |

**Not here:** test gates ([test/](../test/)), CI scripts and repo gates
([.github/scripts/](../.github/scripts/)). Map: [docs/MAP.md](../docs/MAP.md).

**Test:** `req`, `mutation`, `stdlib-excl`, `stdlib-vendor` are separate Go
modules: `cd tools/<name> && go test ./...`.

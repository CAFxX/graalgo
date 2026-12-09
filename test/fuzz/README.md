# test/fuzz — differential fuzzer (nightly)

Not per-push: `make fuzz-newpath N=200 SEED=1`, nightly in
[fuzz-newpath.yml](../../.github/workflows/fuzz-newpath.yml).

- [run.py](run.py) — builds each program with gc and through graalgo-tool
  ([setup.sh](setup.sh)), classifies it (match, diverge, gg-crash, gg-build,
  timeout, bad-program, gc-split: gc built with `-N -l` agrees with graalgo
  against default gc, so gc disagrees with itself: a gc compiler bug
  (BUG-0330: list the program in known.txt) or a program that depends on
  something the spec leaves open, which is a generator bug (BUG-0394: fix
  gen.py; the nightly keeps failing on it until then); over-budget: either
  leg passed the per-run memory or output bound, which fails by name —
  BUG-0370), dedups signatures, delta-debugs with `--minimize`
- [gen.py](gen.py) — seeded program generator; its programs stay small
  however their loops nest
- [corpus/](corpus/) — hand-written adversarial programs by area and round
- [repro/](repro/) + [known.txt](known.txt) — minimal reproducers of open
  bugs with their pinned signatures (known.txt also lists the corpus programs
  gc itself miscompiles) (each cites a `BUG-NNNN` of
  [bugs.md](../../docs/dev/bugs.md)); a fixed bug's reproducer moves to the
  gate it belongs to ([test/m1a/](../m1a/README.md), [test/m1r/](../m1r/README.md), …)
- [test_fuzz.py](test_fuzz.py) — the harness's own tests

The nightly [fuzz-soak.yml](../../.github/workflows/fuzz-soak.yml) Layer 4a
runs this generator too (`make fuzz-newpath FUZZ_CORPUS=0`, in batches, on a
seed range disjoint from fuzz-newpath.yml's).

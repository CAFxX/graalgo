# test/corpus — the research-era differential corpus

Go programs whose output is compared with gc: [test/m1a/](../m1a/README.md) runs every program
here that imports nothing (per push;
[girinterp](../../internal/toolexec/girinterp/README.md) too), and `make
stdlib-gate` every program that imports a package (468, manual
[stdlib-gate.yml](../../.github/workflows/stdlib-gate.yml)): test/m1r's
runner against gc, judged by [std_gate.py](std_gate.py) (tested by
[test_std_gate.py](test_std_gate.py)) against the reviewed register
[std-register.tsv](std-register.tsv), BUG-0033's triage list.
`make test-m1r` runs the importing programs of phase1/ per push.
Frozen in spirit: new programs go to `test/m1*/programs/`.

- [phase1/](phase1/), [phase2/](phase2/) — language/scheduler corpora (`// observe:` comments)
- [wave1/](wave1/), [wave2/](wave2/), [wave3/](wave3/) — stdlib corpora per package
- topic corpora: [atomic/](atomic/), [fastrand/](fastrand/), [iface/](iface/),
  [map/](map/), [slice/](slice/), [sync/](sync/), [timectx/](timectx/),
  [traceback/](traceback/)
- [lifecycle/](lifecycle/README.md) — exit, fatal panics, deadlock detection
  vs gc; the stderr normalizer it introduced, every new-path gate's, is now
  [test/lib/normalize.py](../lib/normalize.py)

**Not here:** the snapshot corpus of `make snapshot-check`
([test/differential/corpus/](../differential/corpus/README.md)); gc's
recorded output ([test/snapshots/](../snapshots/README.md)).

# graalgo.launcher

The embeddings that run a linked program (a bundle) on the JVM.

- `BundleMain` — the runner of executables linked by graalgo-tool: the stub
  execs [graalgo-bundle-run](../../../../../../graalgo-bundle-run) with the
  executable's path, `argv[0]` and the program's arguments; `BundleMain` reads
  the bundle through the executable's trailer, evaluates it in one polyglot
  context (`GOMAXPROCS` from the environment) and exits with the program's
  status (2 and a `graalgo:` line for an internal error).
- `BundleBatchMain` — the test gates' runner
  ([test/lib/batchrun.sh](../../../../../../../../test/lib/batchrun.sh)): many
  linked programs in one JVM, a fresh context each; usage and the results
  protocol are in its javadoc. Its planted hazards:
  [test/m1r/batch.sh](../../../../../../../../test/m1r/batch.sh).
- `GoPolyglot` — how both build a context; embedders that change streams or
  tools start from its builder.

Design: [toolexec-design.md](../../../../../../../../docs/arch/toolexec-design.md)
§4.2, [truffle-design.md](../../../../../../../../docs/arch/truffle-design.md)
§2.

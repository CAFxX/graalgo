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
  tools start from its builder. A standalone program gets the interop grants
  its bundle's capabilities name, nothing more (ADR-0026 §7: `polyglot` —
  guest languages and the polyglot bindings; `java` — host class lookup by
  package allow-list, `java`/`javax` plus `-Dgraalgo.hostClasses=`, and
  public host access without method scoping). `BundleMain.readBundle` is the public way to
  the bundle of a linked executable (an `IOException` for a malformed one);
  `graalgo-bundle-run --classpath` / `--host` compile and run an embedder
  against the runtime with its JVM flags
  ([examples/embed-go-in-java](../../../../../../../../examples/embed-go-in-java/README.md)).

Design: [toolexec-design.md](../../../../../../../../docs/arch/toolexec-design.md)
§4.2, [truffle-design.md](../../../../../../../../docs/arch/truffle-design.md)
§2.

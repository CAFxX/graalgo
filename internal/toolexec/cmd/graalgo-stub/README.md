# graalgo-stub — the executable's front

The small Go program that `graalgo-tool link` copies to the front of every
linked executable. At run time it finds the bundle appended to itself and
execs the runner [graalgo-bundle-run](../../../backend/graalgo-bundle-run)
(JVM, `graalgo.launcher.BundleMain`), forwarding args, env, streams and exit
status. Linked with a placeholder build ID that link patches
([toolexec-design.md](../../../../docs/arch/toolexec-design.md) §2.4, §4.2).

The runner runs the same program again, under the name `graalgo-stub:jvm`, to
start the JVM: the stub blocks the program's signals and adds `-Xrs` and the
mask the program was started with
([limitations.md](../../../../docs/arch/limitations.md), Signals). Bash can do
neither the block nor keep one (it unblocks SIGCHLD), and `env
--block-signal` needs coreutils 8.31.

**Not here:** the bundle format ([../../bundle/](../../bundle/)).

**Test:** `go test ./cmd/graalgo-stub` (the launch chain through the runner,
with a stand-in for java), `go test ./cmd/graalgo-tool` (link end-to-end) and
every differential gate (`make test-m1a`).

# graalgo.runtime

The runtime library between the node package ([graalgo/go/](../go/)) and the
scheduler ([graalgo/sched/](../sched/)). The node package's own runtime entry
points are in [graalgo/go/runtime/](../go/runtime/) and
[graalgo/go/intrinsics/](../go/intrinsics/); package split:
[the module README](../../../../../README.md).

- Channels, select and timers: `GoChan`, `ChanOps`, `SelectOp`, `TimerHeap`
  (with `GoTimer`/`TimerChan`).
- Panics and exits: `PanicException` (what this library raises; the node
  package re-raises it as a Go panic), `GoErrorValue`/`GoErrors` (gc-exact
  runtime error values), `Goexit`, `GoroutineState` (what a `select` leaves
  for its goroutine).
- Ports of gc: `GoFloatFmt` (float formatting), `SliceGrowth` (capacity
  policy).
- `sync.PinLock`: the pin-section lock.

The signature set frozen in Phase 1 (GG-0020/GG-0021) is
[freeze-stub.md](../../../../../../../../docs/archive/spec/freeze-stub.md),
checked by `FreezeSignatureTest`.

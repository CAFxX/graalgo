# graalgo.runtime

The runtime library under the scheduler: what the new node package
([graalgo/go/](../go/)) and v1 share. Nothing the new path reaches here
references v1 ([check_layering.py](../../../../../../../../.github/scripts/check_layering.py));
v1's surface over its own value model is
[graalgo/frontend/runtime/](../frontend/runtime/) (`Intrinsics`, `Panic`,
`ValuePanic`, `ValueRendering`, `RuntimeErrorTypes`, `PanicNilError`,
`BuiltinPrint`, `GoCalls`, `GoDeferredCall`), deleted at M3. The new path's
own runtime entry points are in [graalgo/go/runtime/](../go/runtime/) and
[graalgo/go/intrinsics/](../go/intrinsics/); package split:
[the module README](../../../../../README.md).

**Shared:**
- `PanicException` (the shared runtime's panics are gc runtime errors; a
  front end with its own value model subclasses it) and `PanicRendering`
  (the crash header of a panic chain).
- `GoErrorValue`/`GoErrors` (gc-exact runtime error values), `Goexit`,
  `GoroutineState`/`GoStackFrame`, `GoTraceback` (stacks as gc prints them),
  `SliceGrowth` (gc's capacity policy).
- Channels, select and timers: `GoChan`, `ChanOps`, `SelectOp`, `TimerHeap`
  (with `GoTimer`/`TimerChan`).
- Formatting ported from gc: `GoFloatFmt`, `GoQuote`, `GoIsPrint`.
- `sync.PinLock`.

**Without a new-path user** (v1 only; [toolexec-design §9.1](../../../../../../../../docs/arch/toolexec-design.md)):
`Atomics`, `GcInterop`, `GoDebug`, `Linknames`, `Scheduler`, `DeferChain`,
`DeferredCall`, `StackTrace`, `GoFrames`, `GoFuncInfo`, `Timers`, `Netpoll`
(documents the v1 netpoller deletion, P2-M3), `Runtime` and the `sync`
primitives.

The frozen signature set of Phase 1 (GG-0020/GG-0021) is
[docs/freeze-stub.md](../../../../../../../../docs/archive/spec/freeze-stub.md)
(freeze v2; v2 delta: ADR-0008 `elemDesc` on `makeslice`/`growslice`),
checked by `FreezeSignatureTest` (shared) and `V1FreezeSignatureTest` (v1).

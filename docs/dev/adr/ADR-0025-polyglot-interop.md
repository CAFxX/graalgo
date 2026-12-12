# ADR-0025 — graalgo as a polyglot citizen: context streams, exported values, Go calling out

**Date:** 2026-12-06
**Status:** accepted (lane interop, WP-TR-AUDIT-13 of
[truffle-audit.md](../../arch/truffle-audit.md): F-9.4, F-11; BUG-0240,
BUG-0241, BUG-0242, BUG-0243). Implements, in three stages, the interop
design of [truffle-design.md](../../arch/truffle-design.md) §5 and SPEC §4.3
(GG-0005); where this ADR narrows or changes §5 it says so.
**Scope:** `graalgo.syscall` (the standard descriptors), `graalgo.language`
(eval, the module object), a new `graalgo.interop` package (the exported
value views and the boundary conversions), the `graalgo/java` Go package and
its intrinsics, `examples/embed-*`. Truffle pin 25.0.4.1.1: the language
messages are `hasLanguage`/`getLanguage` (`hasLanguageId` is 25.1+, playbook
§18).

## Context

An embedded Go program was a closed box (truffle-audit PB §11): `Context.eval`
of a bundle ran `main` and returned the exit status; every system call,
including writes to descriptors 1 and 2, was a libc downcall on the *process's*
descriptors, so `Context.Builder.out(...)` captured nothing (BUG-0240); no Go
value exported `InteropLibrary` (BUG-0241); and a Go program could reach
neither the host nor another language (BUG-0242). Playbook §1.8/§13 says all
I/O goes through `TruffleLanguage.Env`; §11 says every value that crosses a
boundary exports coherent interop capabilities.

The three stages land separately, each green on `make pre-land`:

| Stage | Bug | Delivers |
|---|---|---|
| S1 | BUG-0240 | descriptors 0–2 of a program are the context's `in`/`out`/`err` |
| S2 | BUG-0241 | `go.RunMain=false`: eval returns the module object; exported functions, variables and constants with Go↔host conversions; panics and errors as guest exceptions |
| S3 | BUG-0242, BUG-0243 | `graalgo/java`: Go evaluates, looks up and calls host and guest-language values, and is called back |

## Decision

### S1 — the standard descriptors honour the context's streams

1. **Two modes, chosen by the embedder** (option `go.Stdio`):
   `context` (the default) — descriptors 0, 1, 2 of the program are the
   context's `Env.in()`/`out()`/`err()`; `process` — they are the process's
   kernel descriptors 0–2, exactly as under gc (terminal detection, `dup2`
   onto them, children inheriting them). The launchers (`BundleMain`,
   `BundleBatchMain`) set `process`; every differential gate therefore runs
   unchanged. An embedder gets the Truffle contract by default.
2. **In `context` mode the three descriptors are emulated, not piped.**
   `graalgo.syscall.Stdio` holds one slot per standard descriptor: *stream*
   (the context's stream), *kernel k* (after `dup2(k', 1)` made it another
   file: the slot owns a kernel copy `k`), or *closed*. The syscall role
   table marks every descriptor word (`fd` role, generated; the table gate
   requires it wherever the standard library's source names the word a
   descriptor: `fd`, `dirfd`, `oldfd`, …, the socket wrappers' `s`); the
   executor, before marshalling, routes a call that names a standard descriptor:
   *kernel k* words are rewritten to `k` and the call runs natively;
   *closed* answers `EBADF`; *stream* runs the emulation below. The program
   sees its standard descriptors as pipes (`fstat`: `S_IFIFO`), which is
   what gc sees when a parent process captures its output.
3. **The emulation**, per linux call on a *stream* slot:

   | call | answer |
   |---|---|
   | `write` to 1/2 | the bytes to the stream, then `flush`; an `IOException` is `EIO` |
   | `read` from 0 | `InputStream.read`; end of stream is 0 (EOF). What an earlier read left over is taken inline; else off the carrier pool as a cancellable blocking call (ADR-0019's wait). A carrier never calls the stream: even `available()` blocks while another context's read of `System.in` holds its lock |
   | `write` to 0, `read` from 1/2 | `EBADF` (the read end / the write end of a pipe) |
   | `pread64`, `pwrite64`, `lseek` | `ESPIPE` |
   | `fstat` | `S_IFIFO \| 0600`, `st_blksize` 4096, the rest 0 |
   | `fcntl` `F_GETFD`/`F_SETFD` | 0 / accepted; `F_GETFL`: `O_RDONLY` (0) or `O_WRONLY` (1, 2); `F_SETFL` without `O_NONBLOCK` accepted, with it `EINVAL` |
   | `ioctl` | `ENOTTY`, a pipe's answer to a terminal request |
   | `close` | the slot becomes *closed* (the stream is the embedder's: never closed) |
   | `dup2`/`dup3` of a kernel descriptor onto a slot | the slot becomes *kernel* `dup(k)` |
   | any other call with a *stream* word (`dup`, `F_DUPFD*`, `dup2` of a slot onto a kernel descriptor, sockets, `*at` dirfds, `fsync`, `splice`, `sendfile`, `copy_file_range`, `writev`, `flock`, `fstatfs`, `sendmsg`, …) | `EINVAL`: never the process's descriptor. `os`'s copy paths fall back to `read`/`write` on `EINVAL` |
   | the poller (`internal/poll` registration) | `EPERM` (not pollable, as a regular file), so `os` keeps the descriptor blocking |

   A descriptor can also travel as data: a `sendmsg` on any socket whose
   control data passes 0, 1 or 2 (`SCM_RIGHTS`) is `EINVAL`. This is
   deliberately conservative: it refuses by number, whatever the slot holds,
   so passing a file the program `dup2`ed onto 1 is `EINVAL` where gc sends
   it, and passing a closed slot is `EINVAL` where gc answers `EBADF`. Data
   is not rewritten as descriptor words are; passing the file's own
   descriptor works.

   The runtime's own output (`print`, panic and fatal reports) already goes
   to `Env.err()`; with descriptor 2 emulated on the same stream and both
   synchronous, their order is the program's order.
4. **Children.** A spawn request that maps a *stream* slot into a child
   gets a pipe in its place and a pump on a daemon thread of the syscall
   pool. Child output is copied to the stream until EOF. Every emulated write
   and the end of the run first drain what the children's pipes hold
   (non-blocking, at most 1 MiB a pipe: the largest an unprivileged child can
   make), so output a child wrote before the parent's `Wait` returned
   precedes the parent's next line, as with a shared descriptor, and a child
   that keeps writing does not hold its parent. What a pipe holds beyond
   1 MiB when the run ends is dropped (BUG-0345).

   Input is the context's (`graalgo.syscall.ContextInput`, one per context):
   the stream is read only when the program or a child's pump asks, by one
   thread at a time, so spawning leaves no reader behind. A read asked by a
   run that has ended before it reaches the stream is not made, and a result
   its asker no longer wants is kept for the next. A stdin pump ends when the
   input does, when the child closes its
   end (it exited) and when the run ends. It fills the pipe as it has room,
   and gives back what it took and had no room for, so it is ahead of the
   child's reads by at most the pipe's capacity: what a child does not read
   of that is gone, as with `producer | child`, where gc's child,
   sharing the parent's descriptor, would have left it (BUG-0341).
5. **Thread safety.** One lock per output stream (one lock when the
   embedder passes the same stream for both) orders descriptor writes, the
   runtime's reports and the pumps' drains; slot changes take a leaf lock.
   No lock is held across guest code or a blocking read. The streams are host
   code, which may call back: a thread inside a call of one
   (`graalgo.syscall.HostStream`) cannot call into Go (S2, Calls).
   A run ends the same way however it ends — exit, interrupt, cancellation or
   close: its goroutines stop first, then its streams are let go
   (`GoContext.endRun`; every event and state: Lifecycle below).
6. **Words, not paths.** A descriptor word is read as the kernel reads it
   (32 bits), so no word reaches the process's 0–2. Opening a stream by
   path (`/dev/stdout`, `/proc/self/fd/1`) does (BUG-0314). A child's pump
   and the parent's own reads share one input: who gets which bytes is a
   race, as for two processes reading one pipe. An `InputStream.read` cannot
   be interrupted: the one under way when the context closes keeps its
   thread until the stream returns, and takes what it returns (BUG-0340).

Alternatives rejected:

- *Pipes for 0–2 plus pump threads, all calls native.* Every kernel
  semantics for free (`dup`, children), but: output becomes asynchronous
  (the host reads its buffer right after `eval` returns: needs a drain that
  can block on a `dup`ed write end), stdout and stderr lose their relative
  order when the embedder passes one stream for both, and a stdin pump
  consumes the host's `System.in` eagerly whether the program reads or
  not.
- *`dup2` the process's descriptors* (`ProcessStdio`, what the batch runner
  does between programs): redirects the host's own `System.out` too; only
  valid when the caller owns the process.
- *Detecting "the embedder supplied streams"*: `Env` cannot tell a
  supplied stream from the default; an explicit option is the contract.

### S2 — Go values exported to the host

1. **Library mode.** `go.RunMain` (default `true`: eval runs `main` and
   returns the status, as today). With `false`, eval runs package
   initialization on a goroutine (not `spawnMain`: no deadlock detection,
   there is no `main` to strand) and returns the **module object**; the
   scheduler stays installed until the context closes (the one-program slot
   of `GoContext` is held until then: another context of the process cannot
   eval a bundle before this one closes, BUG-0344). An initializer's panic, `os.Exit` or
   `runtime.Goexit` is the context's hard exit; a second eval in the same
   context is an error. This is truffle-design §5.4.
2. **Module object.** `GoModule`: members are the bundle's package import
   paths; each `GoPackage`'s members are its exported (`flags & 1`)
   package-level functions (executable; generic ones are omitted: they have
   no instance without type arguments), variables (readable and modifiable
   through the context's global storage) and constants (readable). Types
   are not members yet (BUG-0311). The layers under a program are no host
   surface and not members: `runtime`, `syscall`, vendored and `internal`
   packages.
3. **Values are views typed at the boundary.** Go values carry no type
   (`Slice`, `Flat`, `Long` carriers), so nothing is exported on the hot
   value classes: `ToInterop(GoType, carrier)` wraps a value in a view that
   carries its static type, `ToGo(GoType, foreign)` converts back. Per kind
   (SPEC §4.3, truffle-design §5.2):

   | Go | host sees | semantics |
   |---|---|---|
   | `bool` | `Boolean` | value |
   | signed integers, unsigned ≤ 63 bits | `Long` (interop narrows with `fitsIn*`) | value |
   | `uint`/`uint64`/`uintptr` ≥ 2⁶³ | `GoUnsigned`: `isNumber`, `fitsInBigInteger`, `fitsInDouble` when exact | value |
   | `float32`, `float64` | `Double` | value |
   | `string` | `String` (UTF-8 decoded, invalid bytes as U+FFFD) | copy |
   | `[]byte` | `GoSequence` (one class for slices and arrays): array elements over a copy | copy (SPEC) |
   | other slices | `GoSequence`: array elements, readable/modifiable in `len` | view |
   | `[N]T` | `GoSequence` over a private copy | copy |
   | struct | `GoStruct` over a private copy: exported fields as members | copy |
   | `*T` (struct T) | `GoStruct` over the shared object: modifiable members, `isIdentical` | reference |
   | `map[K]V` | `GoMapView`: hash entries (read, write, remove, iterate) | view |
   | `func` | `GoFunction`: executable | adapter |
   | interface | its dynamic value, converted by its dynamic type | per value |
   | `nil` pointer/slice/map/func/interface | `GoNil.INSTANCE`: `isNull` | |
   | chan, complex, other pointers, `unsafe.Pointer` | `GoOpaque`: `toDisplayString`, meta-object only | handle (BUG-0312) |

   Every view answers `hasLanguage`/`getLanguage`, `toDisplayString`
   (type-directed, behind a boundary; `fmt` is not reimplemented — a struct
   shows as `T{…}`) and `hasMetaObject` (a `GoTypeMeta`: `isMetaObject`,
   simple and qualified name = gc's `%T`, `isMetaInstance`).
   **Into Go** (`ToGo`): `Boolean`/numbers/strings to the target kind with a
   range check (`UnsupportedTypeException` otherwise), `isNull` to a nilable
   kind's nil, a view of the same Go type unwrapped, host arrays to slices
   and arrays (element-wise copy; an empty one is an empty slice, not nil),
   host hashes to maps (copy); a `*T` view to `T` copies the pointee, a `T`
   view to `*T` points at the view's copy; to an interface, the natural Go
   type (`bool`, `int`, `float64` — also for a host float with an integral
   value —, `string`, a view's own value) when it implements it.
4. **Calls.** `GoFunction.execute` converts the arguments by the static
   parameter types (`ArityException`, `UnsupportedTypeException`; a host
   array or hash is followed 200 deep, as it may contain itself, up to 2^24
   elements and entries in all, as it may share its parts, and gets room
   for the elements read, not for the size it claims), then
   runs the call **on a new goroutine** of the context's scheduler — a host
   thread is not a goroutine, and anything that parks (channels, mutexes,
   `time.Sleep`) needs one — while the host thread waits Truffle-blocked
   (cancellable, playbook §10). Results: none → `GoNil`; one → converted;
   several → a `GoTuple` (array elements); a trailing `error` result is
   dropped when nil and thrown as `GoError` otherwise (truffle-design §5.3),
   as is a `runtime.Goexit` in the call. When a call returns, what a child it
   waited for had written is in the context's streams. A call from a thread
   that is running Go, or is inside a call of one of the context's streams (a
   child's output pump and a read of the input run on threads of their own),
   is refused: waiting there would hold the thread, the stream's lock or the
   input's read that the new goroutine may need.
5. **Exceptions.** An unrecovered panic of a host-initiated call is caught
   on its goroutine (it never reaches `fatalPanic`: there is no Go caller to
   crash) and thrown to the host as `GoPanicException`
   (`AbstractTruffleException`: `isException`, `getExceptionType` =
   `RUNTIME_ERROR`, message = gc's `panic: …` line rendered on that
   goroutine). A non-nil `error` result is `GoError` (message = `Error()`).
   The Go value — the panic value, or the error — is the exception's member
   `value`, not the exception object itself. `os.Exit` in a call, and a
   panic of another goroutine, are the context's hard exit (`isExit()`), as
   from `main`: every call in flight ends with it.
6. **Context independence.** Views hold only Go values and `GoType`s;
   the scheduler and globals are reached through `GoContext.get(node)` at
   message time, never cached in a view, node or the language
   (playbook §1.7). The exports are plain messages behind
   `@TruffleBoundary`: no specializations or caches until a measured host
   call needs them.

Alternatives rejected: `@ExportLibrary` on `Slice`/`Flat`/`Str` (they carry
no Go type, so a `[]int8` and a `[]int64` could not convert elements; it
would also put interop dispatch on the hot value classes, truffle-design
§5.1); running host calls on the host thread (parks fail: it is not a
goroutine); `ProxyObject`/`ProxyArray` (host-side adapters, not a
language's exports).

### S3 — Go calling the host and other languages

**Superseded by [ADR-0026](ADR-0026-go-calls-out.md)** (the detailed
design, the guest-language pin and the slices). The outline below is
kept as history.

`graalgo/java` (SPEC §4.3 names it; truffle-design §5.5) is an ordinary Go
package in graalgo's GOROOT whose body-less functions are intrinsics (D9).
The stage implements the minimal surface:

```go
type Value struct{ /* a foreign or host object */ }
func Eval(language, source string) (Value, error)  // Env.parsePublic + call
func Import(name string) (Value, error)            // Env.importSymbol (polyglot bindings)
func Export(name string, v any) error              // Env.exportSymbol (S2's conversions)
func Class(name string) (Value, error)             // Env.lookupHostSymbol
func (v Value) IsNull() bool
func (v Value) Call(args ...any) (Value, error)                  // execute
func (v Value) Invoke(member string, args ...any) (Value, error) // invokeMember
func (v Value) New(args ...any) (Value, error)                   // instantiate
func (v Value) Get(member string) (Value, error)                 // readMember
func (v Value) String() string                                   // asString, else toDisplayString
func (v Value) Int() (int64, error); func (v Value) Float() (float64, error); func (v Value) Bool() (bool, error)
```

A foreign exception (`InteropLibrary.isException`) is returned as a Go
`error` (`*java.Throwable` semantics of §5.5: message, never a panic). Go
arguments convert with S2's `ToInterop`, so a Go `func` passed to a guest is
a `GoFunction` the guest can call back (on a new goroutine, as a host call).
Host access stays the embedder's policy (`HostAccess`, `allowHostClassLookup`);
`allowAllAccess` is never used (truffle-design §5.6).

**Guest languages.** No JavaScript or Python distribution is pinned
(BUG-0243: an owner decision on size, licence and CI cache; the options,
measured, are in ADR-0026 §8). Both-way calls with another
Truffle language are tested against a minimal test-only language registered
from the test tree; the host (Java) side is real in the examples.

### Lifecycle — every way a run ends (S1, S2)

A run (a program's `eval`, a library's life) ends by one of five events.
What its goroutines do then — running, parked, none live (every carrier
idle), blocked in a read of the input, waiting for a child whose pumps are
live, after the context's output stream failed — never changes the outcome,
only the path to it. One rule makes that so: whatever ends a Go thread from
outside — the polyglot layer's interrupt, cancellation or hard exit, on a
goroutine or on an idle carrier — ends the run as an exit does (nothing is
dispatched any more, `terminate` unwinds the rest:
`SchedulerCore.endedByHost`) but decides no exit status: the same event ends
every thread that waits for the run, so no status decided on a goroutine can
race it, and a decided exit is never undone by an interrupt that follows it.
A host call waits for that end too (`endedFromOutside`), so one never waits
on a run that is over. Then the streams are let go (`Stdio.end`: by
`GoContext.endRun` on the eval's thread, or, for a library's run with no call
to wait for it, on a syscall-pool thread); the input pumps are over before it
returns (one that is not, within its bound, is a loud graalgo error), and what they took and could not pass on is the input's
again, in the input's order whatever order they ended in.

| Event | Program (an `eval` under way) | Library (a call under way, or none) |
|---|---|---|
| `Context.interrupt` | the `eval` is interrupted; the context takes the next `eval`, a fresh run | a call under way is interrupted; the run is over: later calls are refused ("interrupted"), the context closes normally (a second `eval` is refused, as ever) |
| `close()` | refused by the polyglot layer while the `eval` runs; the run goes on | refused while a call runs; with none under way the context closes, every goroutine stopped where it is (a running one at its next safepoint) |
| `close(true)` | the `eval` is cancelled; the close returns once every Go thread has left | the call under way is cancelled; the same |
| `os.Exit(n)` | the context's hard exit: the `eval` ends `isExit()` with `n`; closing reports it again | the hard exit: the exiting call and every call under way end `isExit()` with `n` (with none under way, the next call does); closing reports it again |
| unrecovered panic | as `os.Exit(2)`, after gc's report on the context's `err` | a call's own panic is its `GoPanicException` (the library goes on); another goroutine's is `os.Exit(2)` |

A failed stream is a failed descriptor in every state: a stream that throws
an unchecked exception — one that called back into Go and let the refusal
through included — failed as one that throws an `IOException`
(`HostStream.call`; but a Truffle exception, the thread's own interrupt or
cancellation, goes on up and leaves no error behind for the next reader): the write is `EIO`, a runtime report or a child's output
is dropped, the pump drains on so a child is never stuck on a full pipe, and
neither the run's end nor a hard exit's flush throws.

`LifecycleProbe` (in `test/m1r/interop.sh`) runs the cells — 5 events × 6
states × 2 modes, plus a library whose goroutine runs with no call under
way, less a program's exit or panic with no Go running, and with one state
standing for all where `close()` meets a run under way (the polyglot layer
refuses it before Go sees it): 54, one context each — and compares the
outcome under way, the event's, what follows (the next `eval`, the next
call) and the close with the table, the polyglot layer's and graalgo's texts
pinned. Every event comes once the state is held — a program's own exit or
panic too: its `main` waits for a byte the probe writes to a FIFO then. A
library's exit and panic with a call under way run once more with the exit
race forced (BUG-0460) through `GoContext`'s exit seam
(`-Dgraalgo.test.exitSeam`, steps `DECIDING`, `HARD_EXIT`, `NOTIFYING`):
every call that sees the exit decides how it ends; the probe holds the
second one until the first one's hard exit has let the library's hold go and
its notification began, and that notification until the second call has
decided. It must still end `isExit()`: that the context is a library's is a
fact of the context, never of its hold. 56 cells in all.

In carrier mode (the default) a library always has a carrier for an
interrupt to reach; in the opt-in thread mode it has no Go thread while no
goroutine lives, and an interrupt then ends nothing (BUG-0346; the bundle
probes run carrier mode only).

## Invariants

| Invariant | Holds because | Test |
|---|---|---|
| In `process` mode nothing changes | the executor routes only when a `Stdio` exists | every differential gate (launchers set `process`) |
| In `context` mode no call reaches the process's 0–2 | every descriptor word is an `fd` role; *stream* slots never become native words; spawn maps them to pipes; the poller refuses them; `SCM_RIGHTS` naming 0–2 is refused | `StdioTest` (each row of the emulation table), the `fd`-role table test (`go test ./syscalls`), `test/m1r/stdio.sh` |
| The input is read only on demand, by one thread, and no pump outlives its child or its run | `ContextInput`; the pump waits in `poll(2)` for room, the child's exit and the run's end, which awaits it | `StdioTest` (pumps of a gone child and of an ended run; every byte once, in order; what readers give back, in any order, is read in the input's) |
| A run ends the same way in every state, and every wait for it ends | `SchedulerCore.endedByHost` (an outside end of any Go thread is the run's end, without a status), `GoContext.endRun` | `LifecycleProbe` (every cell of the Lifecycle table) |
| A failed stream never escapes to the program, a pump or the teardown | `HostStream.call` reports an unchecked exception as an `IOException` | `StdioTest` (a throwing stream: `EIO`, a pump that drains on), `LifecycleProbe` (the failed-stream state) |
| Output order is the program's | writes are synchronous under the slot lock; the runtime's reports use the same stream; pumps drain before each write | `test/m1r/stdio.sh` (interleaved `print`, stdout, stderr into one stream) |
| A blocked stdin read never holds a P and is cancellable | off-pool read (`BlockingCall.runTask`), Truffle-blocked wait as every may-block call (ADR-0019) | `test/m1r/stdio.sh` (the read at EOF takes the off-pool path) |
| Views are typed by the boundary, never by the value | `ToInterop(GoType, v)` | interop protocol tests, per kind |
| Claimed capabilities are coherent | members never both modifiable and insertable; `isNull` values export nothing else; exact checked exceptions | interop protocol tests (one per message row) |
| A host call never crashes the program with a panic | caught on its goroutine, thrown as `GoPanicException` | `test/m1r/interop.sh` (Go and runtime panics; the context stays usable) |
| A host call always ends | the wait is for the call's result or the program's exit, and is cancellable and interruptible; a `Goexit` is reported | `test/m1r/interop.sh` (`Goexit` in a call and in init, `os.Exit` and a crash with calls in flight, `close(true)`, `Context.interrupt`) |
| No context state in views, nodes or the language | context via `GoContext.get` at message time | successive contexts in `test/m1r/interop.sh` |

## Test matrix

| Layer | S1 | S2 | S3 |
|---|---|---|---|
| unit (no Go) | `StdioTest`: emulation table, slot transitions, random write/read sequences against a byte model (printed seed) | — (the views are typed by a loaded bundle) | — |
| bundle (built Go program, in-process context) | `test/m1r/stdio.sh` (`StdioProbe`): stdin→stdout of random bytes (seeded), one stream for both outputs, `fstat`/seek, close, `dup2` to a file, a child given all three, a panic's report, an eval interrupted in a read | `test/m1r/interop.sh` (`InteropProbe`): one check per interop message row, round trips Go → host → Go through identity functions per kind (random values, printed seed), calls, panics, errors, views, concurrency, exits; `LifecycleProbe`, in the same JVM: the Lifecycle table, a program's and a library's cells | (planned) `JavaPackageBundleTest`: `Class`, `Import`/`Export`, `Eval` of the test language, callbacks both ways, foreign exceptions as `error` |
| example gate (`test-examples`) | `embed-go-in-java` captures the program's output | `embed-go-calls` | (planned) `embed-guest-language` |
| modes | carrier (default) — the bundle tests run in the default mode only; thread mode is the `test-goroutine-modes` gate's | same | same |

The Polyglot TCK (`truffle-tck-tests`) is not pinned; adding it is BUG-0313.

## Consequences

- An embedder captures, redirects and feeds a Go program's standard streams
  through the context, as for every Truffle language.
- `isatty(1)` is false in `context` mode (the descriptor is a pipe):
  programs that colour terminal output do not, as under a pipe with gc.
- Known gaps, each a bug row: `dup` of a stream descriptor (BUG-0310),
  standard streams opened by path (BUG-0314), type
  members of a package and instantiation (BUG-0311), channels/complex/other
  pointers as opaque handles (BUG-0312), the TCK (BUG-0313), an
  interrupt of an idle library in thread mode (BUG-0346), a stream that
  re-enters the context and is interrupted inside (BUG-0347).

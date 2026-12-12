# Known limitations

Implementation limits that are fail-fast (clean error, no silent wrong
result), with re-test triggers for the phase that owns the fix.

## CPU features: none reported

In a program (the standard library compiled from upstream's
source against the facade `runtime`, [toolexec-design.md](toolexec-design.md)
§5.4) nothing calls `internal/cpu.Initialize`, so `internal/cpu` reports no
optional CPU feature and every feature-gated path of the standard library
takes its portable branch. A program behaves as under gc with
`GODEBUG=cpu.all=off`. The x86 probes themselves (`internal/cpu.cpuid`,
`xgetbv`, `getGOAMD64level` and `golang.org/x/sys/cpu`'s, all assembly
upstream) are intrinsics that model this feature set
([CpuIntrinsics.java](../../internal/backend/truffle/src/main/java/graalgo/go/intrinsics/CpuIntrinsics.java)):
every feature leaf and `XGETBV` read zero, GOAMD64 is v1, and only the
identification leaves are the host's (vendor and brand string, from
`/proc/cpuinfo`: `cpu.Name`, `testing`'s `cpu:` line). The feature-guarded
assembly that packages still reference (the SSE 4.2 / CLMUL kernels of
`hash/crc32`) has exact intrinsics, unreached while no feature is reported. The only observable difference found so far is the
last bit of `math.Exp` (and what is built on it) on hosts with FMA, where
upstream's amd64 assembly has a second path; the intrinsic ports the path
without FMA. [test/m1r/run.sh](../../test/m1r/run.sh) therefore runs both
legs with `GODEBUG=cpu.all=off`.

- Re-test trigger: the parity-stance log (WP-PAR) decides whether graalgo
  reports the host's features; the intrinsic then reads `math.useFMA` as
  the assembly does.

## `sync`

`sync` and `internal/sync` are upstream's source on the runtime intrinsics
of [SyncIntrinsics.java](../../internal/backend/truffle/src/main/java/graalgo/go/intrinsics/SyncIntrinsics.java)
(gc's semaphore and notify-list algorithms on the scheduler). Differences:

- `testing/synctest` bubbles are not supported: no goroutine is ever in a
  bubble (`internal/synctest.IsInBubble` is false), so the bubble checks of
  `WaitGroup` never fire.
- `sync.Pool`'s pin sections serialize on one process-wide lock and use one
  per-P slot (gc: one per P, no lock); `runtime.GC` runs the pool cleanup,
  so the victim-cache behaviour across collections is gc's.
- `throw` from `sync` (a corrupted lock word, never reached by correct
  code) prints like `fatal`: the current goroutine only, where gc dumps all.
- The mutex and semaphore profiles (`runtime.SetMutexProfileFraction`,
  block profile) record nothing.

- Re-test trigger: `testing/synctest` support (M2, `testing`).

## `time` and the syscall executor

- A timer channel (`Timer.C`, `Ticker.C`) holds a fired value in its
  one-slot buffer until it is received (gc sends only when a receiver
  arrives); `len` and `cap` of it are 0 as under gc, and `Stop` and
  `Reset` behave as gc's (no stale value afterwards; an unreceived value
  counts as pending).
- A program's environment is what the embedder's policy allows the language
  (`Env.getEnvironment()`; the launchers inherit the process's), in the order
  and with the bytes of `/proc/self/environ` where that has the variable
  (entries without a `=` are not variables). An embedder's own variables
  follow, sorted by name.
- System calls: only the numbers of
  [table.txt](../../internal/toolexec/syscalls/table.txt) execute; any other
  number is a fatal error naming it (W8b adds `os`'s). A may-block call
  costs a hand-off to a platform thread.

- Re-test trigger: W8b (role table for `os`), M2 (`testing/synctest`).

## `unsafe` on the flat value model (SPEC §3.4, GG-0075)

Pointers never leave their referent, and every access goes through the
referent's leaf table ([ADR-0015](../dev/adr/ADR-0015-pointer-model-w13.md),
[truffle-design.md](truffle-design.md) §15). Where gc without `-d=checkptr`
runs a program that this model cannot, graalgo stops with a Go fatal error
in gc's `checkptr` wording (exit status 2) — never a wrong result:

- **A small non-nil integer is not rejected where it is computed.** gc
  `-d=checkptr` stops `unsafe.Pointer(uintptr(p)-uintptr(p)+8)` with
  `checkptr: pointer arithmetic computed bad pointer value`; graalgo keeps the
  integer (it compares, converts back to `uintptr` and does arithmetic like gc
  without checkptr) and traps with `pointer arithmetic result points to invalid
  allocation` when it is dereferenced (gc without checkptr: SIGSEGV).
  [small_int_pointer.go](../../test/m1w13/programs/small_int_pointer.go).

- **A slice shares storage, so its elements must be leaves of the referent.**
  `unsafe.Slice((*byte)(unsafe.Pointer(&ints[0])), n)` — a `[]byte` over
  wider scalars — and slicing `(*[N]T)(p)[:]` when `T`'s leaves are not the
  referent's are `checkptr: unsafe.Slice result straddles multiple
  allocations` / `converted pointer straddles multiple allocations`. Scalar
  loads and stores through the same pointer (`*(*uint64)(p)`) work, and so
  does `unsafe.String` (it copies when the bytes are not byte leaves; a
  string is immutable). This is the price of one slice shape; the first std
  package that needs a byte view of words decides what replaces it.
  Two functions of `internal/reflectlite` are such idioms (found by W9a):
  `reflectlite.Swapper` (`sort.Slice`, `SliceStable`) swaps pointer-free
  elements of size 1, 2, 4, 8 through `[]int8`/`[]int16`/`[]int32`/`[]int64`
  views of the slice, and `reflectlite.pkgPath` copies a name's package
  offset into an `int32` through a `[]byte` over the variable. They are not
  a restriction: until checked views over wider scalars exist, both run as
  temporary registry intrinsics that do the same work through typed
  accessors (BUG-0037, WP-REFLECTLITE-VIEW in
  [RECOVERY.md](RECOVERY.md)), so `sort.Slice` works on every element type
  and `errors.As` to an unnamed interface type with an unexported method
  works ([reflectlite_views.go](../../test/m1r/programs/reflectlite_views.go)).
- **gc's checkptr conditions on conversions always apply**, not only in
  instrumented builds: a converted pointer whose pointee reaches past the
  object, a misaligned pointer to a type with pointers, a load through an
  object's end pointer. An address in no object is not one of them (m3-plan
  G4): an integer that names no live object, or arithmetic that leaves its
  object, is a raw address (`graalgo.go.values.Addr`) that compares, hashes
  and converts back to its integer as gc's pointer does, and lands in
  whatever object holds it; dereferencing it is the checkptr fatal error
  (where gc faults, also fatally, on unmapped memory). `unsafe.Slice`/`unsafe.String` over one with a length that
  does not overflow the address space is still the fatal error (BUG-0064).
- **Padding has no storage**: a load reads 0, a store is dropped (gc leaves
  padding undefined — a stack variable's trailing padding holds whatever
  the stack held).
- **`uintptr(p)` is a handle**, not an address: stable for the object's
  life, ordered within an object, meaningless across objects; it does not
  keep the object alive (as in gc), and an integer whose object is gone
  converts to nothing.
- **A word addressed through a view is not lock-free**: `sync/atomic` on it
  (an `int32` operated on as `uint32`, the words of an interface header in
  `atomic.Value`) goes through the referent's monitor — atomic, but a
  monitor.
- An interface header written word by word holds its two words as they are
  until they form a value; typed code reading it in between would read
  what gc calls a corrupt interface.

- **`(*[N]T)(p)[lo:hi:max]` is sized by the slice bounds**, as gc's
  checkptr does (the array type may overrun the object: `internal/abi`'s
  `(*[1 << 16]Method)(p)[:n:n]`); the same conversion not sliced on the
  spot is the fatal error.

- Gate: [test/m1w13/](../../test/m1w13/) (`make test-m1w13`):
  `restricted/` pins each restriction with its fatal text, `checkptr/`
  compares with gc built with `-d=checkptr`.
- Re-test trigger: W9a/W8a (descriptor images, syscall `Bytes` roles) and
  every std package admitted to `make test-m1r`.

## Stack depth

**Carrier mode (the default; BUG-0130).** A goroutine
runs on its carrier's thread stack, reserved at 2 GB and committed only as
deep as goroutines go. As in gc a goroutine may grow to 1 GB, but what is
bounded is an estimate: each active call of a function that calls adds
`200 + 16 * frame slots` bytes (three times that interpreted; calls inlined
into compiled code add nothing, except of deferring functions). Reaching the bound is gc's fatal error
(`runtime: goroutine stack exceeds ...`, `fatal error: stack overflow`,
exit status 2, no deferred call runs), without the runtime frames and
goroutine traceback gc adds. Measured: `count` over 3,000,000 list nodes
runs; gc reaches roughly three times deeper. Deviations and costs:

- a launched program halts at the bound; an embedded one (the gates' batch
  runner) unwinds first, which deoptimizes a deep compiled stack frame by
  frame (about 20 µs a call: a minute or two for the default bound);
- the first return through a deep compiled stack deoptimizes the same way
  (ADR-0018, "mass deoptimization": 1,000,000 calls take about 10 s once);
- a function whose compiled frames outgrew twice the estimate, or an
  interpreter-only run of one outgrowing six times it, would reach the
  thread's end instead (reported on stderr before gc's lines), where
  Truffle's walk of the stack costs gigabytes (BUG-0130);
- a goroutine with more than half a heap region (16 MB) of stack cannot be
  unmounted: its parks block its carrier (a spare takes over);
- `runtime/debug.SetMaxStack` does not change the bound;
  `-Dgraalgo.sched.maxStackBytes` does;
- thread mode (opt-in) keeps `-Xss32m` stacks (BUG-0131).

[test/m1r/stack.sh](../../test/m1r/stack.sh) pins a deep recursion that parks
(succeeds) and runaway recursion (dies as above).

## Type descriptors and `runtime.Caller` (toolexec W9a)

- **Descriptors are data, not code, so far**: a type descriptor read
  through `unsafe` has gc's layout and content
  ([truffle-design.md](truffle-design.md) §15, gate `make test-imgcheck`)
  except the words that are code in gc — `abi.Method.Ifn`/`Tfn` hold gc's
  "unreachable method" value -1 — and
  `PtrToThis`, which is set for defined types and types with pointer
  methods only (gc also sets it when its linker kept the pointer type). The
  first word of a non-empty interface header reads as the dynamic type's
  descriptor, not as an itab. All of this is W9b's (package `reflect`).
- **Call stacks are Truffle frames** (ADR-0020): `runtime.Caller`, `Callers`,
  `CallersFrames`, `FuncForPC`, `runtime.Stack` and fatal tracebacks report
  gc's function names and file:line for Go frames, but not yet gc's boundary
  runtime frames (`runtime.main`, `runtime.goexit` at the bottom of
  `Callers`; the `panic(...)` frame and the panic site's frames under a
  deferred call run by a panic), and a deferred call run at a normal return
  sees its deferring frame at the function's declaration line, where gc
  reports the closing brace or `return`. Standard-library file names keep
  gc's object-file form `$GOROOT/src/...`; `runtime.Stack(buf, true)` and a
  fatal panic under `GOTRACEBACK=all` or `debug.SetTraceback("all")` (the
  `go test -timeout` panic) list the other goroutines with gc's header and
  wait reason but without frames (a stack is walkable only from its own
  goroutine) or `created by` lines, and only in the default carrier mode;
  tracebacks print no argument words
  (`f(...)`) and no `created by` line. A literal nested in a literal is
  named `outer.funcN.funcM` — gc's name when its compiler inlined the outer
  literal (an immediately called one); otherwise gc says `outer.funcN.M`.

## `os`, `reflect`, `fmt` and the runtime facade (toolexec M1c/M1d)

- **Finalizers and cleanups** (`runtime.SetFinalizer`, `runtime.AddCleanup`,
  [Finalizers.java](../../internal/backend/truffle/src/main/java/graalgo/go/runtime/Finalizers.java))
  run when the JVM collector finds their object unreachable: on a runtime
  goroutine, one at a time (finalizers and cleanups each have their own),
  the finalizer receiving its object (contents intact, resurrectable, never
  finalized twice); a panic in either is fatal. `runtime.GC` dispatches
  every special its collection found before it returns and yields once, as
  gc's does; after a collection nobody asked for they are dispatched within
  100 ms. Differences: liveness is the JVM's — an interpreted frame keeps
  a local variable's object until the variable is overwritten or the frame
  returns, where gc's precise liveness ends it at the last use — and a
  pointer into a tiny-allocated block never shares its block's fate (gc
  combines small pointer-free objects, so some of their finalizers never
  run; here each runs). `runtime.KeepAlive` is the JVM's reachability fence.
- **`runtime.ReadMemStats`** reports the JVM's heap and collector figures
  (the mapping is documented on `ReadMemStats` in
  [mstats.go](../../stdlib/fork/runtime/mstats.go)): heap in use, committed
  and maximum, non-heap memory, bytes allocated, collections, pause times,
  `runtime.GC` calls. The JVM counts no objects: `Mallocs`, `Frees`,
  `HeapObjects`, `Lookups` and `BySize` are 0, so `testing.AllocsPerRun`
  reports 0.
- **Profiles and the tracer:** `runtime.MemProfile`, `BlockProfile`,
  `MutexProfile` and `ThreadCreateProfile` return no records,
  `GoroutineProfile` records without stacks, `SetCPUProfileRate` has no
  effect and `runtime.StartTrace` returns an error; `runtime/pprof` (so
  `go test -cpuprofile`, `-memprofile`, ...) writes well-formed profiles
  without samples: profile a graalgo program with the JVM's tools. The
  `runtime/debug` knobs (`SetGCPercent`, `SetMemoryLimit`, `SetMaxStack`,
  `SetMaxThreads`) record and report their settings but steer nothing (the
  JVM's heap flags size the heap); `WriteHeapDump` writes nothing.
- **Signals:** `os/signal` takes the signals as gc does
  ([Signals.java](../../internal/backend/truffle/src/main/java/graalgo/syscall/Signals.java),
  whose header lists what the JVM uses itself). A program run as its own
  process (every linked executable) has its JVM started by the launcher stub
  ([graalgo-stub](../../internal/toolexec/cmd/graalgo-stub/README.md)) with
  `-Xrs` and with the program's signals blocked in every thread; the runtime
  takes them with `sigwaitinfo`. It starts with gc's dispositions, and `Notify`, `Stop`,
  `Ignore`, `Reset` and `NotifyContext` behave as under gc for every signal but
  those below, SIGQUIT, SIGUSR2 (graalgo-bundle-run moves HotSpot's
  thread-suspension signal to real-time signal 61) and the real-time signals
  included. A signal nobody asked for does what it does under gc: SIGHUP,
  SIGINT and SIGTERM end the program by the signal, SIGQUIT with gc's report
  and status 2, a keyboard stop (SIGTSTP) stops it, and those gc drops are
  dropped; a background job that reads its terminal or sets its modes is
  stopped (SIGTTIN, SIGTTOU). A process started with SIGHUP or SIGINT ignored
  (`nohup`) keeps them ignored until `Notify` asks, and one started with
  signals blocked keeps those gc keeps blocked until asked for, and starts its
  children with them blocked, as under gc. A flight
  recording with a file name is written however the program ends (SIGKILL and
  the JVM's crashes apart). Dispositions are process-global, as under gc, so
  contexts that share a JVM (the batch gates) share them. Where this differs
  from gc:
  - SIGILL, SIGTRAP, SIGBUS, SIGFPE, SIGSEGV and real-time signals 61 and 62
    are the JVM's (HotSpot unblocks SIGTRAP with its fault signals whenever it
    handles one, so it cannot stay blocked for the runtime): `Notify` of one is
    a fatal error naming it, and so is `Notify` with no signals (all of them).
    Sent by `kill`, the fault signals end the program with the JVM's crash
    report even after `Ignore`, and a SIGTRAP nobody ignored ends it by the
    signal (gc: its report, status 2); 62 does nothing, and a 61 does nothing
    but make the JVM print a warning on standard output.
  - SIGTTIN and SIGTTOU are left to the kernel's terminal job control (it
    takes a blocked one for an ignored one: a background read would fail with
    EIO): `Notify` of one is a fatal error naming it (BUG-0389). `Ignore` and
    `Reset` of them behave as under gc.
  - A SIGCONT sent within microseconds (longer across a JVM pause) of the
    runtime stopping the process for a SIGTSTP nobody asked for (or one held
    since the start that the program asks for) is lost, and
    the process stays stopped (the kernel drops a pending SIGCONT when a stop
    signal is sent; one sent earlier cancels the stop, as under gc; BUG-0391).
    A SIGCONT held since the start survives a later SIGSTOP, SIGTTIN or
    SIGTTOU, which the kernel would drop it for.
  - SIGQUIT's report lists the goroutines without their stacks (as
    `runtime.Stack` does), a running one as `[runnable]` (gc: `[running]`);
    SIGABRT, SIGSTKFLT and SIGSYS sent by `kill` and nobody asked for end the
    program with status 2 and the first line of gc's report, without its
    goroutine dump. One the kernel raises for the program (a seccomp filter's
    SIGSYS) ends it by the signal, with a core dump where gc reports.
  - The JVM has no attach listener (gc has none either): `jcmd` and `jstack`
    need `-XX:-DisableAttachMechanism` in `GRAALGO_JAVA_OPTS`.
  - An embedding host keeps its own dispositions and the JVM's handlers:
    nothing is taken before the program asks, and then by the JVM's signal
    dispatcher. There `Notify` of SIGQUIT (the JVM's thread dump) or of a
    real-time signal is a fatal error too (BUG-0255), and so is `Notify` of
    SIGUSR2 unless the host's JVM was started with `_JAVA_SR_SIGNUM=61` (as
    `graalgo-bundle-run --host` does). A handler of the host's that the
    program took is not put back by `Stop` or `Reset`: the signal then has
    gc's default, which for SIGHUP, SIGINT, SIGTERM, SIGTRAP, SIGABRT,
    SIGSTKFLT and SIGSYS ends the host process.
- **`runtime.LockOSThread`** has no effect: no Go-visible state is
  per-thread (no cgo; system calls run where the executor puts them).
- **System calls outside the role table are fatal errors**, never guesses
  ([table.txt](../../internal/toolexec/syscalls/table.txt)): `mmap` and its
  family, `execve` (`syscall.Exec`, BUG-0252), `inotify_*`, the raw `epoll_*`
  calls, the credential calls, and the `ioctl` requests and `prctl` options the
  table does not list (BUG-0257). Served: vectored and message I/O (`writev`,
  `sendmsg`, `recvmsg`: `net.Buffers`, `ReadMsgUDP`, descriptor passing), the
  terminal `ioctl`s, `flock` and the `fcntl` locks, `statfs`, `getrusage`,
  `sysinfo`, `times`, `nanosleep`, `getgroups`, the process-group calls,
  `prctl` and `gettimeofday`. `syscall.AllThreadsSyscall` (so `Setuid`,
  `Setgid` and the like) answers `ENOTSUP`, as gc does in a cgo binary: the
  JVM's threads are out of reach. One call copies at most 2 GiB - 17 bytes of
  a buffer (a longer one is a fatal error), and a write to a non-blocking
  stream socket or pipe at most 4 MiB, returning short (a message is never
  split). A call the table marks `enosys` (`pidfd_open`)
  answers `ENOSYS` instead, as an older kernel would.
- **Sockets** (TCP, UDP, unix stream and datagram, `net/http` and TLS over
  them) run on the runtime poller: deadlines, `Close` of a waiting call and
  `Accept` work as under gc. A `splice` always leaves the carrier pool (the
  table cannot see `SPLICE_F_NONBLOCK`), so `io.Copy` between two TCP
  connections costs a thread hand-off per splice (BUG-0256).
- **Processes:** `os/exec` and `os.StartProcess` start a child with one
  `posix_spawn` ([Spawn.java](../../internal/backend/truffle/src/main/java/graalgo/syscall/Spawn.java),
  GG-0064; the JVM never forks) and wait with `wait4`/`waitid`. Descriptor
  maps (`Files`, `ExtraFiles`), `Dir`, `Env`, `Setsid` and `Setpgid` are
  supported. What `posix_spawn` cannot express fails with `ENOSYS`, never an
  approximation: `Chroot`, `Credential`, `Ptrace`, `Setctty`, `Noctty`,
  `Foreground`, `Pdeathsig`, `Cloneflags`, `Unshareflags`, ID mappings,
  `AmbientCaps`, `UseCgroupFD`, `PidFD` (BUG-0254). `os.FindProcess` and
  `Process.Wait` work without process handles (no pidfd).
- **SIGPIPE:** a write to a broken stdout/stderr pipe ends the process with
  exit status 141, the status a shell reports for death by SIGPIPE; the
  process does not die of the signal. With SIGPIPE asked for or ignored the
  write fails with `EPIPE`, as under gc.
- **`reflect.StructOf` types have no promoted methods**; upstream supports
  them only for some embedded-field shapes and panics for the rest.
- **GODEBUG:** the runtime's own settings are `panicnil` only (the default
  from `//go:debug` lines and `go.mod`, which cmd/go passes as
  `-X runtime.godebugDefault`, then the environment, re-read when the program
  changes `GODEBUG`); `internal/godebug` sees the same default and
  environment. `runtime/metrics` has no `/godebug/non-default-behavior`
  samples.
- **`-X` and `//go:linkname`:** the link matches a `-X` setting against a
  package's variables by their declared names; a string variable that
  `//go:linkname` gives another symbol name is matched by its declared
  name, where cmd/link matches the symbol name.
- **Blocking I/O cost:** a `read`/`write` whose descriptor is not ready
  (an empty pipe, a full one, a terminal waiting for input) is handed to a
  thread outside the scheduler; ready descriptors — regular files always —
  cost one downcall.

## Calling out: `graalgo/polyglot`, `graalgo/java` (ADR-0026 S3)

- **JavaScript is the one guest language that ships** (GraalJS, plain
  ECMAScript: no Node.js runtime, no `process`). Python is not pinned
  (BUG-0243): `NewGuest` of `python` returns `ErrNotInstalled`. An embedder's
  context offers whatever languages the embedder installed and permitted.
- **A guest's first context costs about a second** (GraalJS starting in the
  JVM; later guests take tens of milliseconds). Only programs that import
  `graalgo/polyglot` pay it: the launcher puts the GraalJS jars on the class
  path of no other program.
- **A JavaScript guest exits only through `quit(n)`**, a shell builtin that
  needs the guest option `js.shell=true`; it then closes the guest as any
  guest's own exit does (below).
- **A guest's exit unwinds Go frames without their deferred calls.** When a
  guest exits by itself (JavaScript's `quit(n)`) inside a Go callback of a call
  of that guest, the Go frames between the exit and the outermost call into
  the guest unwind as an exit unwinds them: their `defer`s do not run, and a
  lock they held stays held. The outermost caller gets `ErrClosed` and goes
  on (ADR-0026 §5 row 2c). An exit by another thread of the guest
  (`AllowThreads`) that reaches its caller in Go code (a callback, a Go wait
  in it) is Go's fatal error instead: it would unwind that code wherever it
  is.
- **A guest's value laundered through a host object** (stored by the guest
  in a Java collection Go passed it, read back by Go) is owned by nobody, so
  calls on it take no guest lock: they fail fatally once the guest closed,
  or when goroutines call a single-threaded guest's object at once. A guest's
  object that reaches Go on a host thread not inside the guest (a Java
  executor) is owned by nobody the same way (BUG-0440).
- **`Close` waits for Go code.** `Close` of a guest whose caller is in a Go
  callback waits until the callback returns to the guest (a cancellation
  must not reach Go frames); a callback that never returns makes `Close`
  wait until the run ends, as a goroutine waiting on another does.
- **`AllowEnv` is not checked.** Truffle offers no query for the Go context's
  own environment access, so `NewGuest` cannot refuse `AllowEnv`; Truffle
  caps the guest's at the Go context's.
- **A guest value inside a Go value** (a struct field, a slice element) that
  reaches another guest or a host value is refused when it is read there, as
  a guest exception (`*Error`), not as `ErrWrongGuest`: only a call's own
  arguments are checked before the call.
- **A host call that blocks forever in Java code** (a `take()` nobody
  feeds) holds its carrier, as a cgo call holds its M: the scheduler hands
  its P on, and a carrier replaces it. The run's end (`os.Exit`, the
  context's interrupt or cancellation) interrupts the thread of every
  goroutine inside a foreign call, so a call that waits interruptibly
  ends; one that ignores interrupts keeps its thread until it returns.
  The carriers such calls hold count against `debug.SetMaxThreads`.
- **Deadlock detection** stands down once the program has handed a Go func
  to foreign code (as gc's does once a cgo callback can come): a goroutine
  blocked forever then waits rather than ending the program with "all
  goroutines are asleep".
- **Callbacks from the JDK's common `ForkJoinPool`** (`runAsync(f)` without
  an executor) wait for their goroutine without Truffle's safepoints: the
  pool erases a worker's thread locals after each task, Truffle's among them
  (BUG-0430). Such a wait cannot run a thread-local action of the context
  (a debugger's suspension); the run's end still ends it.
- **`java.Class`** reports a class that does not exist as `ErrAccess`, as one
  the filter refuses: Truffle's lookup does not tell them apart.

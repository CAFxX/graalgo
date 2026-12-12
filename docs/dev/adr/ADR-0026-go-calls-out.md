# ADR-0026 — Go calling out: `graalgo/polyglot`, guest contexts, host access (ADR-0025 S3)

**Date:** 2026-12-09
**Status:** accepted 2026-12-09 by the maintainer, as written (lane
interop/s3; two independent review rounds, findings remediated). The
**[owner]** decisions are approved: D1 (two packages; SPEC §4.3 amended
accordingly), D8 (the `graalgo` build tag), D9 (GraalJS pinned now, GraalPy
later; BUG-0243 stays open for Python), D10 (arguments cross per S2's
per-type table; SPEC's "defaults to copy" sentence and truffle-design's
`View`/`Of` text are amended in the slice that changes behaviour, S3.1a),
D11 (no guest jar per push except the GraalJS example; budget: at most
+15 s on a per-push gate, with an offsetting speedup sought). Details stage
S3 of [ADR-0025](ADR-0025-polyglot-interop.md) (BUG-0242, BUG-0243) and
replaces its S3 outline. Amends [SPEC.md](../../arch/SPEC.md) §4.3 and
[truffle-design.md](../../arch/truffle-design.md) §5.5–§5.6 as listed under
*Amendments*. Requirements: GG-0003 and GG-0005, both locked and satisfied
as worded. Truffle pin 25.0.4.1.1: no `hasLanguageId`, and no
`allowPublicAccess(Predicate)` (playbook §18).

## Summary

| # | Decision |
|---|---|
| D1 **[owner]** | Two added GOROOT packages. `graalgo/polyglot` is language-neutral: `Value`, `Guest` (a guest-language context), `Import`/`Export`, `Error`. `graalgo/java` holds what only the host has: `Class`. SPEC's single `graalgo/java` and its `Throwable` become this pair and `polyglot.Error`. |
| D2 | Every guest language runs in an **inner context** (`TruffleContext`) that Go creates, never in Go's own context. Go keeps several entered threads, and GraalJS refuses multi-threaded access (measured). |
| D3 | A Go call into a guest or host value runs **on the calling goroutine's carrier, synchronously**, inside a foreign-call bracket. The P stays attached and is retaken only if the call lasts, as gc's `entersyscall` and sysmon do; graalgo gains that lazy retake. A callback into Go on that thread runs **on the same goroutine**, as gc's cgo callback does. No thread hand-off. |
| D4 | **One goroutine at a time per guest context**, reentrant for its owner, with the same rule for every language. Waiting for a guest is a Go park. |
| D5 | A guest gets only the capabilities the Go program asks for. Truffle caps each one by Go's own grant (bytecode), and graalgo reports a refused request as `ErrAccess` instead of letting Truffle drop it silently. The default is none. Without `AllowHost` a guest cannot end the Go program. `AllowHost` is all of Java, process exit included. |
| D6 | Errors cross as values: a guest or host exception is a `*polyglot.Error`. A Go panic that crosses a guest and comes back resumes as the same panic, matched by the goroutine's own record and the exception's identity, not by exception class. A guest cannot stop `runtime.Goexit`. `Close` never unwinds Go frames. A guest's own exit does unwind the Go callback frames nested inside that guest, as an exit does. |
| D7 | Built without a special case: an added-package fork category, body-less functions with a self `//go:linkname` (no `.s`), and registry entries tagged with a capability. The launcher grants access and adds the guest jars by the capabilities the bundle links, never by a package name. |
| D8 **[owner]** | The launcher adds the build tag `graalgo`, so one program can build under both toolchains. |
| D9 **[owner]** | Pin **GraalJS** (`org.graalvm.polyglot:js-community` 25.0.4.1.1: 49.2 MB of new jars, under UPL, MIT and ICU licences). **GraalPy is not pinned** (141 MB new, 2.5–3.5 s cold, 495 MB RSS); BUG-0243 stays open for it. |
| D10 **[owner]** | Go→guest arguments follow S2's per-type table: slices and maps cross as **views**, `[]byte`, strings, structs and arrays as copies. SPEC §4.3's sentence "defaults to copy; views are explicit" is amended to match its own table. There is no `View`/`Of`. |
| D11 **[owner]** | Per-push gates need **no guest jar except the GraalJS example**: an in-repo test-only scenario language and Java host objects cover every rule. Estimated added per-push time ≈ 15 s, to be measured per slice. The offsets are in *Test strategy*. |

## Context

S1 and S2 made Go a polyglot citizen that others call. S3 is the reverse:
a Go program evaluates code in another language, calls host and guest
values, passes Go values in, and is called back. The constraints are these.
std is compiled from upstream and never reimplemented. No package or symbol
is special-cased by name (AGENTS.md §6). `go build` under gc must not change
for programs that do not use S3. Goroutines are continuations on a few
polyglot carrier threads, each entered in the context for its life
([ADR-0018](ADR-0018-carrier-goroutines.md),
[ADR-0024](ADR-0024-processor-run-queues.md)). Guest languages have
threading rules of their own, and the run's lifecycle is ADR-0025's.

### Evidence (2026-12-09)

*Probed* means a throwaway probe in the lane's scratchpad, run against
JDK 25.0.4 and the Truffle 25.0.4.1.1 jars from Maven Central (sha1-checked),
with `-Xmx2g -XX:ActiveProcessorCount=4`. The probe language keeps two
entered polyglot threads, as Go's carriers do. *Bytecode* means read with
`javap` from `truffle-api-25.0.4.1.1.jar`, not exercised. Each row that
supports a decision becomes a test in the slice that relies on it.

| Question | Result | How |
|---|---|---|
| A guest in Go's own context while ≥2 threads are entered | GraalJS throws `IllegalStateException: Multi threaded access requested … not allowed for language(s) js`. SL does the same. GraalPy allows it. | probed |
| The guest in an inner context (`newInnerContextBuilder(id).initializeCreatorContext(false).inheritAllAccess(false).allowPolyglotAccess(true)`) | JS and Python eval fine; their values are `OtherContextGuestObject`s. `f(cb, 20)` returns 42, and the callback ran **on the caller's thread**. | probed |
| Two threads in one inner context at once: A parked in a callback, B calls | JS: B gets `IllegalStateException`. Python: B runs, because GraalPy releases its GIL during the foreign callback. Sequential use from another thread afterwards works in both. | probed |
| The parent's polyglot access is `NONE` | the inner `evalPublic` fails: `Access to language 'js' is not permitted` (python likewise) | probed |
| An inner context asks for more than its parent grants | `createInternalContext` computes `inheritAccess(inheritAll, requested, parentAllowed)`, which is requested ∧ parent, for threads, native access, host lookup and class loading, processes, polyglot and inner-context options. IO reuses the parent's file-system configuration (deny-IO when the parent has none). The request is **dropped silently**, with no error. | bytecode; the probe only showed that `build()` succeeds |
| Language options for an inner context | need the outer context's `allowInnerContextOptions`; otherwise it throws "Language options were specified for the inner context but the outer context does not have the required …" | bytecode |
| A guest value used after its inner context closed | `IllegalStateException: Context close exception of inner context leaks outside to a non-closed context!` | probed |
| A thread loops in an inner context; the outer `close(true)` | the loop ends with `CancelExecution` in 18 ms (JS) and 7 ms (Python), and the inner context is then `isClosed()` | probed |
| A thread loops in an inner context; the outer `Context.interrupt` | the loop ends in 12 ms (`OtherContextException: Execution got interrupted`). The inner context's state after an interrupt alone was not checked. Truffle has no API to interrupt an inner context on its own ("Cannot interrupt inner context separately"). | probed / bytecode |
| An `AbstractTruffleException` crossing a context boundary | is wrapped in the package-private `OtherContextException` (`OtherContextGuestObject.migrateException`), and is re-wrapped, not unwrapped, on the way back | bytecode (review) |
| GraalPy initialization in Go's **own** context while an entered thread waits without Truffle-blocking | hangs: its initialization handshake waits for every entered thread. Not shown for inner contexts, which the design uses. | probed |
| Cold start: a fresh JVM, the first context and `1+1` | JS takes 650–1260 ms at 214 MB RSS. Python takes 2.5–3.5 s at 495 MB RSS and extracts 24 MB of resources into `polyglot.engine.userResourceCache` (default `~/.cache/org.graalvm.polyglot`). SL takes 316 ms on the fallback runtime. | probed |
| A later inner context in the same JVM | JS 22–27 ms, Python 164 ms | probed |
| An added GOROOT package under stock gc | the import fails at load: `package graalgo/polyglot is not in std (…/src/graalgo/polyglot)` | probed |
| The same package in graalgo's GOROOT shape, built by gc | it compiles, then the link fails: `relocation target graalgo/polyglot.eval not defined`. With an `.s` file added through `-overlay`, `asm` and `vet` fail (`chdir …/src/graalgo/polyglot: no such file or directory`). | probed |
| graalgo's existing syscall bracket | `SchedulerCore.ioEnter` hands the P off eagerly (`procs.schedule(detachP)`, which may start a carrier). It is non-reentrant (`inIo`). graalgo has no sysmon-style retake. | code |

Maven Central closures at 25.0.4.1.1, resolved from the POMs (compile and
runtime scope); download times are from Central, measured here:

| Artifact | Closure | New beyond the pinned jars | Licences | Cold download |
|---|---|---|---|---|
| `org.graalvm.polyglot:js-community` | 64.9 MB | 49.2 MB: `js-language` 26.6, `icu4j` 18.0, `regex` 3.9, `xz` 0.3, `jniutils` 0.3, `truffle-compiler` 0.06, `word` 0.04 | UPL 1.0, MIT, Unicode/ICU | 6.8 s |
| `org.graalvm.polyglot:python-community` | 158.4 MB | ≈141 MB: `python-language` 102.3, `python-resources` 13.3, `icu4j`, `regex`, NFI 3.8, … | UPL, MIT, PSF, ICU | 16.0 s |
| `org.graalvm.truffle:truffle-sl` | 17.4 MB | 2.5 MB: `truffle-sl` 2.2, `antlr4-runtime` 0.3 | UPL, BSD-3 | 2.2 s |
| `org.graalvm.polyglot:wasm-community` | 18.8 MB | 3.0 MB | UPL | — |
| `org.graalvm.truffle:truffle-tck-tests` | 15.8 MB | 0.8 MB, plus JUnit 4 and hamcrest | UPL, EPL 1.0, BSD | 3.5 s |

`truffle-tck-tests` registers only `JavaHostLanguageProvider`, a value
provider for the host; it is not a guest language.

## Decision

### 1. The Go API (D1)

```go
package polyglot // import "graalgo/polyglot"

// Value is a handle to a value of another language: a host (Java) object
// or a guest value. The zero Value is null. Values are not comparable;
// Same is the identity test.
type Value struct {
	_ [0]func()
	h unsafe.Pointer
}

func (v Value) IsNull() bool
func (v Value) Execute(args ...any) (Value, error)               // execute
func (v Value) Invoke(member string, args ...any) (Value, error) // invokeMember
func (v Value) New(args ...any) (Value, error)                   // instantiate
func (v Value) Get(member string) (Value, error)                 // readMember
func (v Value) Set(member string, x any) error                   // writeMember
func (v Value) Members() ([]string, error)                       // getMembers
func (v Value) Len() (int, error)                                // getArraySize
func (v Value) Index(i int) (Value, error)                       // readArrayElement
func (v Value) SetIndex(i int, x any) error                      // writeArrayElement
func (v Value) Same(w Value) bool                                // isIdentical
func (v Value) String() string                                   // asString, else toDisplayString; "<closed>" after Close
func As[T any](v Value) (T, error)                               // S2's ToGo into T; func types: an adapter (below)

// Guest is a guest-language context: an inner context of the Go program's.
type Guest struct{ /* handle */ }
type Config struct {
	Languages []string          // at least one; installed and permitted to Go; never Go itself
	Allow     Access            // capabilities beyond none
	Options   map[string]string // language options ("js.ecmascript-version": "2024")
}
type Access uint
const (
	AllowIO      Access = 1 << iota // files, through the Go context's file system
	AllowThreads                    // the guest may create threads
	AllowEnv                        // the process environment
	AllowProcess                    // subprocesses
	AllowNative                     // native access (GraalPy C extensions)
	AllowHost                       // the guest's own host class lookup (JS Java.type): all of Java, System.exit included
)
func NewGuest(cfg Config) (*Guest, error)                       // builds the inner context now
func (g *Guest) Eval(language, source string) (Value, error)  // the source's value (JS: its completion value)
func (g *Guest) Close() error

// The embedder's polyglot bindings (the Go context's).
func Import(name string) (Value, error)
func Export(name string, v any) error

// Error is an exception of another language (InteropLibrary.isException).
type Error struct {
	Value   Value   // the exception object
	Type    string  // its meta-object's qualified name, captured when it crossed
	Message string  // getExceptionMessage (else its display string), captured when it crossed
	Stack   []Frame // getExceptionStackTrace, innermost first, every language's frames
}
type Frame struct{ Language, Function, File string; Line int }
func (e *Error) Error() string // Type + ": " + Message; runs no guest code
func (e *Error) Unwrap() error // the cause, as *Error; for a Go error a callback returned, that error

var ErrClosed, ErrBusy, ErrAccess, ErrNotInstalled, ErrLimit, ErrWrongGuest,
	ErrUnsupported, ErrUnknownMember, ErrIndex, ErrArity, ErrType error
```

```go
package java // import "graalgo/java"

func Class(name string) (polyglot.Value, error) // Env.lookupHostSymbol; ErrAccess unless allowed
```

- **Why two packages.** Truffle interop is language-neutral: a host object
  is just one more foreign value. So one `Value` type and one error type
  cover host, JS and Python. Class lookup is the only Java-specific
  operation. Putting it in `graalgo/java` satisfies GG-0003's locked
  wording ("the `graalgo/java` package and polyglot bindings") without
  superseding it, and leaves room there for typed Java bindings
  (truffle-design §5.5).
- **Why `Guest`, not `Context`.** A `polyglot.Context` would be misread as
  a `context.Context`.
- **The surface is narrow.** Typed accessors are `As[int64]` and similar.
  `As` is ordinary Go: `var t T; err := convert(v.h, &t)`. The body-less
  `convert` reads the target type from the interface's dynamic type, so no
  intrinsic is generic. Not in S3: iterators, buffers, date and time,
  per-call cancellation and typed bindings (*Later*).
- **Arguments (D10).** `...any` converts by dynamic type through S2's
  `ToInterop`, the single conversion table. A `Value` passes its foreign
  object. A Go `func` becomes an executable `GoFunction`. A `*T` becomes a
  shared struct view, and slices and maps become views, as in SPEC §4.3's
  own table. `[]byte`, strings, structs and arrays are copied.
- **Results.** They are always `Value` handles, never converted eagerly
  (playbook §11). `As` converts on request.
- **Callback arguments.** A guest's arguments convert to the Go function's
  static parameter types (S2). A parameter of type `polyglot.Value`, or an
  `any` holding a non-primitive, gets a handle.
- **`As` into a func type.** It builds an adapter: a Go func that converts
  its arguments, calls `Execute` and converts the results. A guest
  exception becomes the trailing `error` if the func type has one, and
  otherwise panics with the `*Error`. This is truffle-design §5.5's
  `Func[F]`. S2's `ToGo` has no such conversion, so S3.2 adds it.
- **No name-keyed conversion.** The package's `init` registers its handle
  type with the runtime: an intrinsic takes `reflect.TypeOf(Value{})`,
  stored per Go context. `ToInterop` and `ToGo` recognise `Value` through
  that registration. A program that does not import the package has no
  handle type, and foreign objects are refused into `any` as in S2.

### 2. How it is built, and what gc does with it (D7, D8)

- **Added packages.** The fork has two categories today: *replaced*
  packages, which must exist upstream, and *patched* files, which must
  apply. S3 adds a third, `stdlib/add/<import path>/`: a package that must
  **not** exist upstream (the inverse check, re-run at every Go upgrade).
  The fork tool (`internal/toolexec/fork/fork.go`) puts its files in the
  `-overlay` and in the assembled GOROOT
  (`internal/toolexec/cmd/graalgo-goroot`). Being in GOROOT makes it a std
  package (`go list`: `Standard=true`). S3.1a also handles the gates and
  lists that enumerate std: the `go test` std list
  (`test/gotest/std.txt`), the stdlib exclusion list (`tools/stdlib-excl`),
  the vendor manifest and the fork-size audit. Each either includes or
  explicitly excludes the added packages, so they are never miscounted as
  upstream code.
- **Body-less functions** carry a self `//go:linkname`, and the package
  has no `.s` file. gc then compiles it without the `-complete` error, and
  the overlay path builds it, since an overlay cannot add a directory that
  `asm` enters (both probed). D9 resolves them at link time to `intrinsic`
  entries of `internal/toolexec/intrinsics/registry.txt`, implemented in
  `graalgo.go.intrinsics.PolyglotIntrinsics` over
  `graalgo.interop`. Gates that `go vet` or `go test` the packages use the
  assembled GOROOT through the installed launcher.
- **Capabilities, not names.** The registry entries of these packages that
  need a grant carry a capability tag (`polyglot`, `java`), which extends the
  registry's grammar. The linker writes the capabilities of the bound
  intrinsics the program reaches into the bundle manifest. The launcher stub adds the guest jars
  to the class path only for a bundle with `polyglot`, and `GoPolyglot`
  grants access by the capabilities (§7). So other programs start exactly
  as today. Nothing in the tool, the linker or the launcher names the
  package.
- **Under gc.** A program that does not import the packages builds and
  behaves exactly as before: they are not in its import graph, and nothing
  else imports them. A program that does import them fails clearly at build
  time:
  - with the stock GOROOT: `package graalgo/polyglot is not in std`;
  - with graalgo's GOROOT but gc's linker:
    `relocation target graalgo/polyglot.… not defined`.

  This is GG-0003's "purely additive". gopls and `go vet` resolve the
  packages when GOROOT is graalgo's (`graalgo env GOROOT`); S3.1a verifies
  this against the assembled GOROOT.
- **The `graalgo` tag (D8).** The launcher already injects `-tags=purego`
  ([toolexec-design.md](../../arch/toolexec-design.md) §1). It will also
  inject `graalgo`, so a program can put `//go:build graalgo` on the files
  that call out and a `!graalgo` twin on its fallback. No std file mentions
  the tag. `test/lib/toolexec.sh` injects it too, so the gates build what
  the product builds. The tag is outward-facing, so the decision is the
  owner's.

### 3. Values and handles

- A `Value` holds a `Foreign.Handle` (`graalgo.interop`) in its
  `unsafe.Pointer` field. The handle carries the foreign object and its
  **owner**: the guest it came from, or none for host values and values of
  the Go context's own languages. An `unsafe.Pointer` already holds non-Go
  objects elsewhere (the weak handles of `WeakIntrinsics`, printed by
  identity hash in `Values.address`). Dereferencing one through `unsafe`
  is the runtime's checkptr-class fatal error, as it is for an `Addr`,
  never a JVM exception.
- The JVM keeps the foreign object alive while the Go value is reachable,
  so there is no handle table and nothing to free.
- `Value` is not comparable (`_ [0]func()`), so no `==` or map key can
  silently mean "the same handle". Identity is `Same`.
- **Ownership is checked.** A guest `Value` passed into a different guest
  is `ErrWrongGuest`: entering a guest without its lock would break D4,
  and JS would throw. Host values pass anywhere. A value a guest hands to
  a Go callback is owned by the guest the goroutine's innermost bracket is
  in (§4).

### 4. Calls, callbacks and threads (D3, D4)

- **The bracket.** Every `Value` operation, `Eval`, `NewGuest` and
  `java.Class` runs in a foreign-call bracket on the calling goroutine's
  carrier. Entering it pins the goroutine (`Carriers.pinCurrent`: its
  parks wait bound and never yield). The P stays attached, as gc's
  `entersyscall` keeps it, and a **retake** (new in S3.1b) detaches it if
  the call lasts. A goroutine never yields while it has guest frames, so an
  inner-context enter never moves to another carrier or interleaves with
  another goroutine on the same thread.
- **The retake's state machine** (S3.1b), after gc's `entersyscall`,
  `exitsyscallfast` and sysmon's `retake`:
  - **P status.** The P gets a status word: `RUNNING` →
    `FOREIGN(seq, since)` on bracket entry (a plain store by the owning
    carrier).
  - **One CAS decides between exit and retake.**
    - *Exit:* CAS `FOREIGN(seq)` → `RUNNING`. On success the goroutine
      continues with no hand-off.
    - *Retake:* CAS `FOREIGN(seq)` → `IDLE`, only when `now − since` ≥ 20
      µs. It then hands the P, local run queue included (ADR-0024's
      accounting is unchanged: the P keeps its queue), to an idle or new
      carrier, as gc's `handoffp`.
    - An exit that loses the CAS reacquires a P with a bound wait, as
      gc's `exitsyscall` slow path.
    - `seq` changes on every entry, so a stale retake of an earlier call
      fails.
  - **The monitor.** One per Go context: a Truffle-blocked
    `Env`-created thread. It sleeps while no P is `FOREIGN`, and the first
    bracket entry wakes it. While any P is `FOREIGN`, it polls at 20 µs,
    backing off to 10 ms after polls that found nothing to retake (gc's
    sysmon policy).
  - **Goroutine status.** The goroutine is in the system-call status that
    `ioEnter` sets, so the deadlock detector treats it as gc treats a
    goroutine in a cgo call: never asleep.
  - **Test** (`ForeignBracketTest`, unit, no Go): random interleavings
    of entry, exit and retake against a reference model (printed seed);
    the same protocol under real concurrency, a holder against a
    retaking thread, with an ownership token that must always be free
    for the winner; and the monitor's sleep and wake, repeated. Every P
    has exactly one owner, no exit is lost, and both outcomes occur.
- **Nesting.** Brackets nest per goroutine, with a depth and a stack of
  the guests entered. A callback leaves the bracket the way the exit path
  does (the CAS above): it reacquires a P if the P was retaken. Returning
  from the callback re-enters the bracket with a new `seq`.
- **A callback on the same thread.** A guest or host may call a
  `GoFunction` on a carrier whose goroutine is inside a bracket. The call
  then runs **on that goroutine**, nested, on its stack (gc's
  `cgocallbackg`; the probe confirmed it is the same thread). Parks inside
  the callback are bound parks, because the carrier holds guest frames:
  the P is released and the carrier blocks. S2's refusal ("a thread that
  runs Go") is narrowed to a carrier *not* inside a bracket, that is, a
  host stream's callback (ADR-0025 S1 §5). Recursion depth
  (Go→guest→Go→…) is bounded by the carrier's stack. A `StackOverflowError`
  in guest frames is the guest's error (a JS `RangeError`); in Go frames it
  is Go's fatal stack overflow.
- **A callback from another thread** (a Java executor, or a guest thread
  under `AllowThreads`) is a host call and takes S2's path: a new
  goroutine, while the caller waits Truffle-blocked.
- **One goroutine per guest (D4).** Each guest has an owner lock built on
  a runtime semaphore (the park primitive behind `sync.Mutex`), and the
  owner may re-enter it.
  - A goroutine's *outermost* acquisition parks in Go before it enters any
    bracket. That park holds no carrier and is visible to Go's deadlock
    detection.
  - An acquisition from inside a callback is a bound park and holds the
    carrier.
  - The owner keeps the lock until its outermost bracket for that guest
    returns, including while it is parked in a callback: JS refuses a
    second thread then (probed).
  - The rule is the same for every language. JS and SL need it. GraalPy's
    GIL would allow more, but a GIL wait is a carrier blocked inside Java,
    which Go cannot see. The uniform rule turns every guest wait into a Go
    park and needs no language-name conditional.
  - Parallelism comes from several guests, for example one per worker,
    which is also how JS runs in parallel.
- **Host values take no lock.** Java is multi-threaded, and a host
  object's thread safety is its class's contract. A long host call holds
  its carrier (its P is retaken), like a cgo call. Carriers held by guest
  calls are bounded by `go.MaxGuestContexts` (§6). Host calls are bounded,
  as gc's cgo calls are, by the runtime thread limit
  (`debug.SetMaxThreads`, default 10000) on the carriers alive: the one
  that would exceed it is gc's fatal "thread exhaustion".
- **Thread mode** (opt-in, one thread per goroutine): the rules hold. A
  goroutine is its own Truffle thread, so its enter state moves with it
  and it needs no pin. Every goroutine that calls a guest joins that inner
  context's thread map, which is ADR-0018's O(live) cost and acceptable
  for the opt-in mode. `test-goroutine-modes` runs one S3 program.
- **Safepoints.** Every Go wait, bound parks in callbacks included, is
  Truffle-blocked ([ADR-0019](ADR-0019-truffle-cancellation-exit.md)).
  Synchronous thread-local actions need that (the GraalPy probe hung in
  the same-context case, which the design does not use).

### 5. Errors, panics, Goexit, exits (D6)

**The crossing record.** A callback can end with a panic, a Goexit or a
non-nil trailing `error`. The goroutine then stores the raw Go value,
unconverted, in a crossing record for that callback's bracket level. It
detaches the panic from its own panic chain while guest frames run, and
throws an exception into the guest:

- for a panic, a `GoPanicException`;
- for a Goexit, a `GoexitException`;
- for an error, a `GoError`.

The exception's message is rendered lazily: Go's `Error()`/`String()` runs
only when the guest asks for it, as a callback.

While guest frames run, a `recover()` in a callback that the guest's
`finally` calls sees no panic: the panic is not in that callback's frames,
the same rule as gc's for a deferred call that the panicking chain did not
make.

**Classification at the bracket.** Truffle re-wraps exceptions that cross
contexts (bytecode), so the bracket never tests exception classes. It
decides, in this order:

| # | Condition | Go sees |
|---|---|---|
| 1 | the Go context is ending (the scheduler's state: `endedByHost`, an exit decided, or this thread's own interrupt or cancellation) | the goroutine ends with the run (ADR-0025 Lifecycle): a host call's exception, and a nested bracket's, is rethrown unchanged; the outermost bracket of a call into a guest records the interrupt it judged (an exit is recorded already) and ends the goroutine as the teardown does (`Foreign.failed`, `SchedulerCore.endedInForeign`), since the guest's exception belongs to a context the run's end closes (BUG-0481). This is the only case that unwinds Go frames, as an exit does under gc |
| 2a | the guest is `closing` and this bracket is nested inside it: a deferred `Close` (§6), so no Truffle cancellation is in flight | `ErrClosed`, decided at bracket entry under the guest's leaf lock; Go frames unwind normally, with defers |
| 2b | the guest's cancellation (from a `Close` issued at depth 1, §6) reaches the owner's **outermost** bracket for the guest | `ErrClosed`. What Truffle throws for the cancellation (a plain `IllegalStateException`, "… leaks outside …") reaches the bracket only once the inner context is closed, and the action never fires again: S3.2 measured it (`InnerContextContractTest`), so the absorb loop this row first planned is not needed. A call that returned before the cancellation reached it keeps its result; its bracket waits (Truffle-blocked) for the close before Go code runs |
| 2c | the guest exited by itself (Python `os._exit`), at any level | the exit cannot be deferred. At a nested level the exit unwinds the Go callback frames between that level and the outermost bracket **without their defers**, as an exit does (gc: C `exit()` in a cgo callback). The outermost bracket absorbs it as in 2b and returns `ErrClosed` with the exit status |
| 3 | this level's record holds a panic **and** the exception is the one thrown for it (`isIdentical` through interop, which the wrapper forwards; S3.1b's out-and-back test verifies it) | **that panic resumes** with the original value; `recover` gets it |
| 4 | the record holds a Goexit, whatever the bracket ended with | Goexit resumes; a guest cannot stop it |
| 5 | the record holds an error and the exception is the one thrown for it | `*Error` whose `Unwrap` is that very error |
| 6 | an interop exception (`isException`) | `*Error`: type and message captured now, plus stack and cause |
| 7 | `UnsupportedMessage`, `UnknownIdentifier`, `InvalidArrayIndex`, `Arity`, `UnsupportedType` | `ErrUnsupported`, `ErrUnknownMember`, `ErrIndex`, `ErrArity`, `ErrType`, each wrapped with the operation and member |
| 8 | a Java `OutOfMemoryError` / `StackOverflowError` | Go's fatal out-of-memory report / §4's stack rule |
| 9 | anything else | a graalgo bug: fatal error with the Java stack, never swallowed |

A panic or error record that the bracket did not consume is cleared when
the bracket returns. Two cases show what that means:

- The guest caught a panic and returned normally. The guest recovered it,
  as a Go `recover` would.
- The guest caught a panic and threw a different exception. The guest
  handled the panic, and its own exception wins: row 6, `*Error`.

Panics therefore unwind in gc's order through foreign frames: first the
callback's defers, then the guest's handlers, then the outer Go defers.

**Exits.**

- `os.Exit` in a callback, or a fatal panic of any goroutine, is the Go
  context's hard exit (S2, row 1).
- A guest's own exit (`os._exit` in Python) exits **only its inner
  context** (`TruffleContext.Builder.onExited`). It follows row 2c. The Go
  program goes on, and the outermost Go caller gets `ErrClosed`.

### 6. Guests: lifecycle, streams, limits

- **Construction.** `NewGuest` builds the inner context immediately:
  `newInnerContextBuilder(langs).initializeCreatorContext(false).inheritAllAccess(false).allowPolyglotAccess(true)`,
  plus the requested grants and options.
  - Builder errors (an unknown option, a refused language) become
    `ErrAccess`, `ErrNotInstalled` or an options error.
  - `Languages` must be non-empty, since an empty list would permit every
    parent language. It must not name the creator language, compared by
    `LanguageInfo` and not by name: that would start a second Go runtime
    inside.
  - Go is thus never initialized inside, so a guest cannot reach Go's
    packages or globals, only the values it is handed.
- **State.** Each guest has a state, `open`, `closing` or `closed`, under
  a leaf lock. Every bracket entry for the guest checks the state under
  that lock, so a `Close` racing a call either precedes the entry
  (`ErrClosed`, no message sent) or finds it inside. Truffle's "close
  exception … leaks outside" therefore cannot arise.
- **`Close`**:
  - **Constraint.** Truffle's cancellation fires at the owner thread's
    next safepoint while the thread is inside the guest, Go callback code
    included (S3.2 measured it). So `closeCancelled` may be issued **only when no Go frames
    sit between the owner's outermost bracket for the guest and the
    guest's current frames**. In bracket terms: the owner is exactly one
    level deep in this guest and in guest frames.
  - **No goroutine inside:** the guest closes, and `Close` returns.
  - **The owner is one level deep, in guest frames** (another goroutine
    calls `Close`): `closeCancelled` is issued at once. The owner's
    outermost bracket absorbs the cancellation and returns `ErrClosed`
    (row 2b). `Close` parks in Go until the guest is `closed`.
  - **Otherwise** (the owner is in a Go callback, or deeper than one
    level): the guest becomes `closing`. The owner's new brackets into the
    guest get `ErrClosed` at entry (row 2a), and no Truffle cancellation
    is in flight.
    - The cancellation is issued at the first moment the constraint holds:
      when the owner's callbacks have returned into the outermost guest
      level. The callback-return path checks `closing`.
    - `Close` parks in Go meanwhile, a Go-visible wait. If the owner's
      Go code never returns (it parks forever, or a nested guest level
      loops forever), `Close` waits until the run ends, just as a Go
      program waits for a goroutine that never finishes.
  - **Called by the owner from inside its own callback:** `ErrBusy`, and
    nothing changes. It would wait on itself.
- **The run's end.** All five of ADR-0025's events end the run. A program
  `eval` that is interrupted takes a fresh run in the *same* Go context,
  and Truffle cannot interrupt an inner context separately. So
  `GoContext.endRun` closes every guest the run made and resets the count.
  The `close(true)` probe shows Truffle closing inner contexts with their
  parent. `LifecycleProbe` gains the state "a goroutine inside a guest
  call", and asserts every guest closed after every event.
- **No finalizer** closes an unreferenced guest: that would be
  nondeterministic. It lives until `Close` or the run's end.
- **Bound.** The option `go.MaxGuestContexts` (default 64). Past it,
  `NewGuest` returns `ErrLimit`.
- **Streams (`go.Stdio`).**
  - A guest's `out` and `err` are adapters over a new slot-aware
    descriptor write, `Stdio.writeDescriptor(fd, bytes)`, for
    descriptors 1 and 2.
    - It resolves the slot as the executor's routing does: a *stream* is
      written under the slot's output lock, a *kernel k* is a native
      `write(k)`, and *closed* is an `IOException`, which the guest sees as
      `EBADF`.
    - It is plain Java and needs neither a goroutine nor a P, so it serves
      the owner's carrier and a guest-created thread alike.
    - The existing `Stdio.writeRuntime` does not do this: it writes fd 2's
      stream and ignores the slots.
    - So guest output follows ADR-0025 S1 in both modes. `StdioProbe`
      keeps its `dup2` and `close` cases, now with a guest writer.
  - A guest's `in` is empty (EOF), so a guest never races the Go program
    for its input.
  - Explicit streams are *Later*.

### 7. Security model and host-access policy (D5)

- **The Go program is trusted code.** It has native access in every mode:
  system calls are Panama downcalls, and `GoPolyglot` grants
  `allowNativeAccess`. Host-access policies scope what Go reaches through
  interop. They are not a sandbox against a hostile Go program.
- **Embedded.** The embedder's policy is used as given (truffle-design
  §5.6). Go can create a guest for a language only if the embedder
  permitted that language, gave Go polyglot eval access to it, and allowed
  inner-context options whenever `Options` is used. Otherwise `NewGuest`
  returns `ErrAccess`, or `ErrNotInstalled` when the engine lacks the
  language or Go has no eval access to it (Truffle shows a language only
  to the languages that may evaluate it). `Import` and `Export` need bindings access.

  A context that holds both Go and a single-threaded language (JS) cannot
  work, because Go's threads make it multi-threaded. Embedders keep JS in
  its own context or let Go make one.
- **Standalone.** Two components act on the bundle's capabilities (§2).
  The class path is fixed at JVM start, so the ELF launcher stub
  (`internal/toolexec/cmd/graalgo-stub`, which execs `java`) reads them
  and adds the installed guest jars. `GoPolyglot` then builds the context
  with these grants:
  - `polyglot`: the context permits Go plus the installed guest languages,
    with polyglot eval from `go` and inner-context options.
  - `java`: host class lookup through an allow-list predicate (default
    `java.*` and `javax.*`, extended by a launcher flag), and a `HostAccess`
    built from `SCOPED` with public access and **method scoping off**. A Go
    func handed to Java (an executor, a listener) must stay valid after the
    call; the program is trusted code.

  A bundle with neither capability gets no access, as today. On
  25.0.4.1.1 the allow-list only filters lookup: a reachable
  `java.lang.Class` gets past it, which is why this is scoping and not a
  boundary.
- **What a guest can do to Go.** It can call, read and write only what Go
  passed it: functions, struct pointers (mutable), slice and map views
  (mutable, racing with Go just as a goroutine would), and Go values it
  keeps (alive until it drops them).
  - Its capabilities are D5's. Truffle caps them (bytecode). graalgo
    compares each request with `Env` (`isFileIOAllowed`,
    `isCreateThreadAllowed`, …) and returns `ErrAccess` instead of letting
    Truffle drop the request silently.
  - Without `AllowHost` it cannot exit or cancel the Go program, reach Go's
    packages, or throw a panic into it (it can only resume one that Go
    threw). With `AllowHost` it can do anything Java can, `System.exit`
    included, so that flag is documented as such.
  - It **can** run forever and allocate without bound. A Go program limits
    it with `Close` from another goroutine.
  - Inner contexts share Go's engine and heap, so they are no isolation
    boundary. Hostile guest code needs a separate process (playbook §13).
- **What Go can do to a guest:** everything a creator can; that is the
  contract.

### 8. Guest-language pin (D9, D11)

- **GraalJS: pin.** The goal names it. The pin adds 49.2 MB of new jars:
  6.8 s cold from Central, then cached by the `jars` action, whose key
  covers the SHA256SUMS files. First-context start is 0.65–1.3 s, paid
  only by programs with the `polyglot` capability. The licences are
  permissive: UPL, MIT and ICU.
  - The jars get a pin directory of their own,
    `internal/backend/truffle/lib/guest/js/` (S3.3), with `MAVEN.txt`
    and `SHA256SUMS.txt`.
  - `tools/jars/fetch_jars.py` and the action add it to their lists, and
    `make graalgo` installs it under `$GRAALGO_HOME`.
  - It moves in lockstep with the Truffle pin (LIB.md upgrade rule).
- **GraalPy: do not pin yet.** It adds 141 MB of new jars, takes 2.5–3.5 s
  cold with 495 MB RSS per JVM, and extracts 24 MB of resources that a
  gate would have to redirect into `.tmp`. The design needs nothing
  Python-specific, and the inner-context probe passed every row. Adding it
  later takes a pin directory and a weekly smoke test. BUG-0243 stays open
  for it.
- **Per-push guests.** Apart from the GraalJS example, two things cover
  every rule without a jar:
  - **`ScenarioLanguage`** (planned, test tree only, about 250 lines). Eval
    of a scenario name returns an executable with that behaviour: identity,
    call back N times, throw, catch what a callback throws (then report,
    rethrow or swallow it), block on a latch, loop forever, exit its
    context, report its effective grants (`env.isFileIOAllowed`, …). A
    language option picks the thread policy: `single` refuses a second
    thread as JS does, `multi` does not. It is deterministic and models
    both threading rules, which SL (single-threaded, no catch) cannot.
  - **Java host objects** (`java.util.*` and test-tree helper classes):
    synchronous callbacks (`forEach`), callbacks retained by an executor,
    and Java exceptions.

  The Truffle TCK ships no guest language. Running it (BUG-0313) checks
  *our* exports, which is a separate item.

## Failure modes

| Failure | Behaviour |
|---|---|
| A language is not installed or not evaluable by Go / is the creator | `ErrNotInstalled` / `ErrAccess` from `NewGuest` |
| A capability Go lacks, options without `allowInnerContextOptions` | `ErrAccess` naming it (never Truffle's silent drop or its builder exception) |
| Use after `Close` or after a guest exit | `ErrClosed`, decided under the guest's lock before any message |
| A second goroutine wants a busy guest | it parks (Go-visible) until the owner's outermost call returns |
| A callback waits on a goroutine that waits for the same guest | a Go deadlock: `fatal error: all goroutines are asleep` when nothing else runs, otherwise a stuck pair, as with a `sync.Mutex` |
| Goroutine X owns guest A and wants B while Y owns B and wants A (via callbacks) | lock-order deadlock, as with two `sync.Mutex`es; documented: take guests in a fixed order |
| A guest loops or blocks forever | its goroutine stays pinned and its P is retaken, so the program goes on; `Close` or the run's end stops it |
| A host call blocks forever (a `take()` nobody feeds) | its P is retaken and its carrier stays held, as a cgo call holds its M; the run's end interrupts the threads of goroutines in foreign calls, so an interruptible wait ends, and one that ignores interrupts keeps its thread until it returns |
| Foreign calls hold more carriers than `debug.SetMaxThreads` | gc's `fatal error: thread exhaustion`, exit 2 |
| A goroutine waits forever after the program handed a Go func out | it waits: deadlock detection stands down once foreign code may call Go, as gc's does once cgo callbacks are possible |
| `Close` while the owner is in a Go callback or nested deeper than one level | `Close` waits (Go park) until the owner is back at its outermost guest level; never unwinds Go frames; waits until the run ends if the owner never gets back |
| The guest exits by itself while Go callback frames are nested inside it | from the owner's own thread: those intermediate Go frames unwind without their defers, as an exit does (row 2c); the outermost caller gets `ErrClosed`. From another thread (a guest thread) while the owner runs Go code inside the guest: Go's fatal error, exit 2 (Implementation notes S3.2) |
| The guest throws | `*Error`; a Go panic or Goexit that went through resumes |
| A guest `Value` used with another guest | `ErrWrongGuest` |
| Go↔guest recursion too deep | the guest's stack error, or Go's fatal stack overflow (whichever side overflowed) |
| The guest holds `AllowHost` | it can do anything Java can, process exit included (documented on the flag) |
| A Java callback retained past the call under an embedder's `SCOPED` access | the host's "released" error at the later call; graalgo's standalone policy turns scoping off |
| An embedder runs JS in Go's own context | Truffle's multi-threaded-access error from the polyglot layer; documented |
| `go.MaxGuestContexts` reached | `ErrLimit` |
| An unexpected Java exception from Truffle | fatal error with the Java stack (a graalgo bug, never swallowed) |

## Invariants

| Invariant | Holds because | Test |
|---|---|---|
| Programs that do not import the packages are unchanged, under gc and graalgo, startup included | added packages, imported by nothing else; guest jars on the class path only by capability | every differential gate; the example's `go build` under stock gc |
| No name-keyed special case | added-package category; registry entries; capability tags; the handle type registered by the package; the creator compared by `LanguageInfo` | no-bridges gate; review |
| One goroutine at a time per guest; no yield with guest frames | owner semaphore; pinned bracket | `ScenarioLanguage` `single`: K goroutines × M calls with random nesting (printed seed): never a multi-threaded-access error, **and** observed contention > 0 (no vacuous pass) |
| Callbacks run on the calling goroutine | the bracket stack | the callback's goroutine id (`runtime.Stack` header) equals the caller's |
| Conversions are S2's and round-trip | one `ToInterop`/`ToGo` | `As[T](identity(v))` equals `v` for random `v` of every convertible kind, through the scenario identity and through JS |
| A panic crossing a guest resumes with the same value, after the guest's handlers, unless the guest handled it; Goexit cannot be stopped | the crossing record and identity (rows 3–4) | `ScenarioLanguage` no-catch, catch-and-rethrow, catch-and-return, catch-and-throw-other (`*Error` wins); `recover` identity; Goexit through a swallowing scenario; the out-and-back row through JS |
| `Close` never unwinds Go frames | rows 2a–2b; cancellation issued only at depth 1 in guest frames | `ScenarioLanguage`: `Close` while the owner blocks in a callback, and at depth 2 (every Go defer runs; `Close` returns after the guest is `closed`); no re-fired cancellation reaches Go code afterwards. Also a nested guest exit (row 2c: documented unwinding, `ErrClosed` at the top) |
| Requests beyond Go's grant are reported | `requested` vs `Env`, then Truffle's cap | for each capability, granted and not by the parent: `NewGuest` result, **and** the effective grant reported from inside the inner context by the scenario |
| Guests end with the run, in every lifecycle cell | `GoContext.endRun`; row 1 | `LifecycleProbe` with the guest-call state: every guest `closed` after every event, the count reset |
| Guest output follows Go's descriptors | adapters over the descriptor path | `StdioProbe` (in-process, `ScenarioLanguage` on its class path): a guest writer interleaved with Go's writes |

## Test strategy

Every test is deterministic: no sleeps, only latches and conditions, with
printed seeds. Each runs inside an existing JVM or runner, and no case
starts a process of its own.

| Layer | What | Where | Added time (estimate, measured per slice) |
|---|---|---|---|
| unit, no Go | classification table (each row); the owner-lock and `Close` state machine, and the P retake state machine (§4), each against a reference model under random interleavings (printed seed; contention and retakes asserted to occur) | `test-java-fast` | < 1 s |
| Go package tests | the package's own `_test.go` against host values (`java.util.ArrayList`, `java.lang.Math`, `StringBuilder`): every method, every sentinel | `test-regression` (`go test` through the installed launcher; **not** `test-gotest`, a differential gate gc cannot link) | ≈ 5 s |
| bundle (in-process) | `PolyglotProbe` in the JVM of `InteropProbe` (`test/m1r/interop.sh`): round trips, callbacks, the crossing table, the lock property, grants, `Close` cases, ownership; `LifecycleProbe` cells with a goroutine inside a guest; `StdioProbe`'s guest writer | `test-m1r` | ≈ 5 s |
| example | `examples/embed-guest-language`: Go evals JS, calls it with Go values, and JS calls back. Its output under graalgo is compared. Its `!graalgo` twin is only *built* under stock gc. | `test-examples` | ≈ 3 s |
| modes | one S3 program in thread mode | `test-goroutine-modes` | ≈ 1 s |
| cost proxies | deterministic, per push: a short guest call makes **zero** P hand-offs and retakes (counters); a non-polyglot program's class path and loaded-class set are unchanged. Wall-clock bracket cost (target ≤ 1 µs) is reported by `make test-times`, never a pass/fail | `test-ci` | ≈ 1 s |
| weekly | JS metamorphic: `json.Marshal(v)` vs `JSON.stringify` of the passed value, with the generator limited to the kinds where both agree (no `[]byte`, no integers beyond 2^53, string-keyed maps; key order normalized) | `full-suite` | — |

**Cost (D11).** The added time is an estimated 15 s against the owner's
sub-minute aim. That estimate already counts the cost avoided by running
the S3 probes inside the existing `InteropProbe`, `LifecycleProbe` and
`StdioProbe` JVMs and by sharing the example gate's launcher build. **No
offsetting speedup elsewhere has been identified**, which is why D11 goes
to the owner.

`test/duration-baseline.json` is re-recorded only with the measured
increase, stated in the commit. If the measured cost exceeds 15 s, the
slice profiles and trims before it lands.

**Differential oracles.** gc has no polyglot. The oracles are:

- the round trip (`ToGo ∘ ToInterop = id`, S2's inverse map);
- JS's own `JSON.stringify` as an independent serializer;
- gc for the dual-build twin's compilation.

## Slices

| Slice | Delivers | Size (estimate) | Risks | Gate |
|---|---|---|---|---|
| S3.1a | Plumbing and host-only calls. The added-package category (fork tool, overlay, assembled GOROOT, the std-enumerating lists). Registry capability tags → manifest → launcher grants and class path. The `graalgo` tag. `graalgo/polyglot` host side (`Value`, `As` minus the func adapter, `Error`, sentinels, `Import`/`Export`) and `graalgo/java` (`Class`), over the existing eager `ioEnter` bracket, with no callbacks yet. Classification rows 1 and 6–9. The SPEC and truffle-design amendments. | M–L: ≈ 1k code, 0.8k test | manifest format change; the std-list gates | `make pre-land`; package tests in `test-regression`; `PolyglotProbe` host part |
| S3.1b | Scheduler work. The lazy bracket (foreign-call P state, the retake, nesting, reacquire); same-goroutine callbacks; the crossing record (rows 3–5, with the out-and-back and catch-and-throw-other rows); the func adapter for `As`; the runtime thread limit if missing; the bracket microbenchmark. | M–L: ≈ 0.8k code, 0.8k test | the retake in the P scheduler; bound parks inside callbacks; whether interop forwards `isIdentical` through Truffle's exception wrapper (fallback: a hidden token member) | `make pre-land` (incl. `test-pin-smoke`, `test-goroutine-modes`); out-and-back rows |
| S3.2 | Guests: `NewGuest`/`Eval`/`Close`, the owner lock, the state machine, ownership, grant reporting, row 2, streams, `go.MaxGuestContexts`, `endRun` closing, lifecycle cells; `ScenarioLanguage`. | L: ≈ 1.2k code, 1k test | row 2b: whether Truffle's cancellation action stops re-firing on the owner thread once the inner context is `closed` (it does: `InnerContextContractTest`, S3.2 notes; no absorb loop) | `make pre-land`; `PolyglotProbe` guest part; `LifecycleProbe` |
| S3.3 | GraalJS pin (after approval): pin directory, fetch, CI cache, install, class path by capability; `examples/embed-guest-language`; BUG-0242 closed, BUG-0243 narrowed to Python. | S–M: ≈ 300 code plus docs | CI cache +49 MB; first-context cost in the example | `make pre-land` (`test-examples`) |

S3.1a, S3.1b and S3.2 do not depend on the pin. S3.3 does.

*Later (not S3):*

- per-call cancellation through a `context.Context` per call: Truffle
  cannot interrupt an inner context separately, so this needs a probe of a
  thread-local action reaching a thread inside one;
- explicit guest streams;
- iterators, buffers, date and time;
- typed Java bindings;
- GraalPy;
- the TCK (BUG-0313);
- S2's types and opaque kinds (BUG-0311, BUG-0312).

## Alternatives rejected

- **The guest in Go's own context.** JS and SL refuse it (probed). GraalPy
  accepts it, but only with a rule per language.
- **A dedicated thread per guest**, with goroutines handing calls over and
  callbacks handed back. It is structurally single-threaded and never pins
  a carrier. But every call and every callback costs two thread hand-offs
  (park/unpark: an estimate of microseconds each, not measured). It also
  needs a thread pool of its own, and host calls gain nothing. D3's lazy
  bracket costs no hand-off unless the call lasts.
- **An eager P hand-off per call** (`ioEnter` for everything). It is
  correct but pays the hand-off on short calls (`Get`, `Len`). It stays
  only as S3.1a's interim.
- **A separate polyglot `Context` reached through host interop.** Values
  would cross as host objects wrapping polyglot `Value`s, callbacks would
  need `Proxy*` adapters, and neither the embedder's policy nor the run's
  lifecycle would cover it.
- **A Go module outside GOROOT with a gc fallback.** It needs a hosted
  module path (outward-facing) and a gc twin of every function. The build
  tag (D8) gives the dual build at the program's choice.
- **A handle table** (`cgo.Handle` style). It needs explicit frees or
  finalizers, and the JVM already traces the reference.
- **Explicit `View`/`Of`** (truffle-design §5.5). It adds a second
  conversion vocabulary beside S2's table, which already fixes the
  per-type semantics in both directions (D10).

## Amendments (applied in S3.1a, after approval)

- SPEC §4.3:
  - the package pair and `polyglot.Error` (type, message, stack, cause)
    replace `graalgo/java` alone and `Throwable` (`JavaStack` becomes
    `Stack`, with every language's frames);
  - "View-vs-copy defaults to copy; views are explicit" becomes "per the
    table" (D10);
  - the standalone trigger becomes the bundle's capabilities.
- truffle-design §5.5: the API above replaces the sketch. `Func[F]` is
  `As` into a func type; `Of`/`View` are dropped (D10). §5.6 gets the
  capability rule, method scoping off, and the 25.0 note on the
  allow-list.
- ADR-0025 S3: superseded by this ADR.

## Implementation notes (S3.1a)

Where S3.1a's code departs from the text above, and why:

- **Registration** takes `Value{}` in an `any` (its dynamic type is the
  descriptor), not `reflect.TypeOf(Value{})`: the package need not import
  `reflect`.
- **Capability tags** are on the entries that need a grant, not on every
  entry of the packages: `importSymbol`/`exportSymbol` carry `polyglot`,
  `java.class` carries `java`, and the `Value` operations carry none (they
  act on values the program already holds). Tagging every entry would give
  a program that only uses `graalgo/java` the `polyglot` capability through
  the package's `init`, and with it the guest class path. For the same
  reason the link collects the tags of the entries the program *reaches*,
  not of every entry it binds: `graalgo/java` imports `graalgo/polyglot`,
  whose `Import`/`Export` are linked into a program that never calls them.
- **`Import`/`Export`** read and write members of the bindings object
  (`Env.getPolyglotBindings`): `Env.importSymbol` throws a
  `NullPointerException` on 25.0.4.1.1 when nothing has created the bindings
  yet. An unbound name is `ErrUnknownMember`.
- **`java.Class`**: Truffle's lookup reports a class the filter refuses and
  one that does not exist with one message, so both are `ErrAccess`.
- **S2's refusal** of a host call from a thread that runs Go is now a guest
  exception (`graalgo.interop.GoRefusal`), so it reaches Go as an `*Error`
  instead of an internal error.
- **Row 1** is `SchedulerCore.endsRun`, a pure predicate (the context's
  interrupt, or an `Error` once the context is torn down); the goroutine's
  own end does the bookkeeping (since S3.3 the outermost bracket of a call
  into a guest does it, `endedInForeign`: BUG-0481). The classification is
  `Foreign.classify`, unit-tested row by row (`ForeignTest`).

## Implementation notes (S3.1b)

Where S3.1b's code departs from the text above, and why:

- **The P word** is a sequence number, not a state: `0` while Go runs on
  the P, the call's `seq` (`P.publishForeign`) while it is foreign, and
  both the exit and the retake CAS it back to `0` (`P.claimForeign`); a
  retaken P is then the scheduler's ordinary idle P, so no `IDLE` state is
  needed. `since` is a second field written before the word.
- **The monitor** (`graalgo.sched.Sysmon`) is a daemon platform thread
  started at the first foreign call, not an `Env`-created Truffle thread:
  it runs no guest code and never enters the context, as the timer and
  deadlock-check threads do not. It sleeps after a few polls find no P
  foreign, and an entry wakes it (a Dekker pair: entry publishes then
  reads `sleeping`, the monitor sets `sleeping` then rescans). A retake
  counts the held carrier as blocked (`Carriers.beginBlocking`, as
  `ioEnter` does) so a spare carrier takes the P.
- **Classification order:** the run's end, JVM resource errors and
  non-exception throwables (rows 1, 8, 9) are rethrown before any crossing
  record is consulted, so a recorded Goexit never masks them; then rows
  3–5 (the record of the bracket's level), then 6–7. A record is cleared
  when its bracket classifies.
- **Abandon.** A bracket left by what unwinds the goroutine without Go
  frames running (rows 1, 8, 9) is abandoned: a P still held stays held
  for the goroutine's end, a retaken one is let go. A callback that never
  returns to the foreign part (Java swallowed its panic) leaves the
  bracket in Go; `exitForeign` then keeps or reacquires the P.
- **Deadlock detection** stands down for the rest of the run once a Go
  func is converted to an executable (`ToInterop`'s FUNC row), as gc's
  `checkdead` does once a cgo callback's extra M exists: a host thread may
  call it at any time.
- **The run's end** interrupts the thread of every goroutine inside a
  foreign call (`SchedulerCore.terminate`), so an interruptible host wait
  ends; an uninterruptible one keeps its carrier (the known limitation of
  §4, documented in limitations.md). A bracket entered after the end is
  refused (the entry reads the end after publishing its thread, the end
  scans the threads after publishing itself).
- **A callback's own failures:** its results and crossing exceptions are
  made after it returned to the foreign part, so a conversion that fails
  fails there; a stack overflow in its Go frames is reported as Go's fatal
  one before it crosses the foreign frames (which may catch it).
- **`SetMaxThreads`** below the carriers alive reports gc's fatal error and
  unwinds its goroutine, as gc's `checkmcount` throws.
- **Lazy messages.** The exception a callback's panic or error crosses as
  renders its text only when read (`getMessage`), through
  `GoContext.callFromHost`: on the same goroutine inside a foreign call,
  else on a new one. A message that cannot be rendered says so.
- **The func adapter** reports a failure through a Go function the package
  registers with its `Value` type (`register(Value{}, fail)`), which makes
  the `error`; `failure` gained the callback's Go error (row 5), so an
  `*Error` unwraps to it.
- **A running program's** functions may now be called from any host thread
  (S2's path); when the program exits during such a call, the caller gets
  a `GoRefusal` (a library's context still exits hard).
- **The common `ForkJoinPool`** erases a worker's thread locals between
  tasks, Truffle's safepoint state among them: a callback from its second
  task on failed (BUG-0430; S3.2 waits without safepoints on such a thread).
- **Bracket cost**, an empty call in carrier mode (`ForeignBracketCostTest`,
  2026-12-09, dev host): 42 ns, against 160 ns for S3.1a's eager
  `ioEnter`/`ioExit`.

## Implementation notes (S3.2)

- **The named risk is disproven** (`InnerContextContractTest`, on the pin):
  a cancellation of the inner context that unwinds the guest's frames
  arrives at the creator's frames as a plain `IllegalStateException` once
  the inner context is closed, and never fires again, also when it races
  the caller leaving the guest. A cancellation issued while the caller runs
  a callback fires *in the callback's Go frames*, which is why `Close`
  defers it. The caller cannot close the guest from inside its own
  callback (Truffle refuses: another context is the top-most). A guest's
  own exit arrives the same way, through callback frames in between, after
  `onExited`. Row 2b has no absorb loop.
- **The protocol is one pure class**, `graalgo.interop.GuestLock` (state,
  owner, holds, the owner's outermost level, whether the owner is in the
  guest's frames, lock and close waiters), under the guest's leaf monitor;
  `Guest` parks, wakes, closes and waits for what it decides.
  `GuestLockTest` runs it against a simulation of goroutines (random
  interleavings, printed seed; every outcome must occur; six mutants fail
  it). The cancellation is decided only with the owner one bracket deep and
  in the guest's frames — at `Close` or, deferred, when the owner's callback
  returns to that level — and the closer issues it in a bracket of its own.
- **Callbacks from a closing guest are refused** (a `GoRefusal` into the
  guest, no Go code runs): once the close is decided, no Go code may run
  where the cancellation could reach it. Entries are refused too (row 2a).
- **Ownership.** A handle carries its owner (`Foreign.Handle`); a value
  converted while the goroutine is inside a guest's bracket is that guest's
  (`G.guest`, the innermost bracket's guest, saved and restored by each
  bracket: the per-goroutine stack of guests). A call's own arguments are
  checked before the call (`ErrWrongGuest`, also for a guest's value passed
  to a host value or to `Export`: a host call holds no guest's lock); a
  guest value nested in a Go value is refused where it is read (a
  `GoRefusal`, an `*Error`). Values of two owners are never `Same`.
- **Row 2c's unwinding** leaves the goroutine's defer chain, panic and stack
  estimate as the unwound frames had them; the outermost bracket restores
  what it saved at its entry. It absorbs an exception only once the guest is
  closed or its cancellation was issued (a deferred close sends nothing into
  the guest, so an exception then is the guest's own or a bug), and never
  while the program is exiting (row 1).
- **A guest's exit from another thread** (a thread it created under
  `AllowThreads`) reaches its owner wherever the owner is. In the guest's own
  frames, at any depth, it unwinds as row 2c: Truffle runs `onExited` on each
  thread whose call meets the exit at an inner context's boundary (which need
  not be the exiting thread), so the Go frames it passes are suspended at a call. In Go
  frames, or in the runtime's Java code under a callback, it would leave
  whatever that code was in the middle of — a Go wait's registration (a
  channel's waiter, a semaphore's) — behind. That is Go's fatal error instead
  (`fatal error: a guest exited while Go code it called was running`, exit
  2), as a C `exit` in a cgo callback ends gc's process: an exception that
  unwinds a callback while the thread is still inside an exiting guest (one
  whose `onExited` has not run) fired there. In a second guest's frames under
  that callback it is the same fatal error: Truffle runs the second guest's
  `onExited` for an exit that is not its own, which closes nothing (only a
  guest whose own context is closed, with no other exiting guest entered on
  the thread, takes it), and its bracket lets Truffle's "leaks outside"
  exception through even when the second guest is being closed meanwhile. `Close` racing such an exit
  either closes the guest first (nil) or finds it closing (`ErrClosed`,
  without the status while no call met the exit yet); a `Close` that waited
  for the owner and finds the guest closed meanwhile is `ErrClosed` too.
- **A thread a guest created calls Go** (S2's path): what it hands over is
  owned by the guest whose inner context it is entered in (the run's open
  guests, at most `go.MaxGuestContexts`, are asked), so those values go into
  no other guest, take that guest's lock and close with it.
- **The run's end during `NewGuest`'s build:** the guest takes its context
  under its leaf lock, which the run's end reads it under; a guest whose run
  ended meanwhile is closed by its builder and `NewGuest` returns
  `ErrClosed`. A failed build gives its `go.MaxGuestContexts` slot back
  however it failed. The run's end closes guests once: every later signal of
  it returns the same future, which the teardown awaits. A zero `Guest` is
  `ErrClosed`.
- **Crossing identity through inner contexts** (rows 3, 5): Truffle wraps an
  exception again in each context it crosses, and a wrapper from another
  context is never interop-identical (`OtherContextGuestObject`), nor are
  objects read through it. Go's crossing exceptions carry a serial number
  under a member that is readable but never listed (`graalgo.crossing`),
  which the wrappers forward; a number crosses contexts as itself.
- **`NewGuest`** maps Truffle's builder refusal of an option to
  `ErrUnsupported` (the "options error" of §6). `AllowEnv` is never
  refused: `Env` has no query for it, and Truffle caps it. The guest's
  descriptors 1 and 2 are `Stdio.descriptor` streams (`writeDescriptor`
  on the program's slots, or the process's descriptor with
  `go.Stdio=process`); its input is empty.
- **Inner contexts inherit the creator's language options**, so a test that
  wants a guest with other options sets them on the guest
  (`allowInnerContextOptions` on the creator).
- **The run's end** closes the run's guests on a helper thread (Truffle's
  close waits for the threads inside, which the teardown unwinds), and the
  teardown waits for it, bounded as the scheduler's. `LifecycleProbe`'s
  `GUEST` state (a goroutine in a guest's loop under a Go callback) runs
  every event and checks that no guest outlives the run.
- **Thread mode** runs the whole guest suite (`PolyglotProbe`, in
  `test-m1r`'s interop probe) besides carrier mode; `test-goroutine-modes`
  keeps `graalgo/polyglot`'s own tests, which need no guest language.
- **BUG-0430** is fixed structurally: a host thread whose Truffle safepoint
  state the JDK erased waits for its goroutine with a plain wait (every way
  the run ends completes one of the futures it waits on); the common pool
  works (`TestCallbackCommonPool`).

## Implementation notes (S3.3)

- **The pin** is the closure beyond the Truffle jars, read from the POMs:
  `js-language`, `regex`, `icu4j` and `xz` (48.8 MB, not 49.2: the
  `truffle-runtime` dependencies `truffle-compiler`, `jniutils` and `word`
  stay out, as for the Truffle pin, because the JDK provides the compiler).
  `make build` fetches it with the other pins (cold 3.3 s here, a warm check
  0.05 s); the CI `jars` action caches `lib/guest/*/*.jar` under a key that
  covers the guest sums. Licences and what a redistributor must ship:
  [LIB.md](../../../internal/backend/truffle/lib/LIB.md).
- **The installation** reaches the jars through its link to the tree's
  runner (`make graalgo`), and its `lib/MANIFEST.sha256`, the hashes of the
  backend the runner loads, covers them: a changed pin changes the link
  tool's identity, so `go test` reruns rather than reusing a result.
- **The class path by capability** was already S3.1a's: the runner scans
  `lib/guest/<id>/` and names each installed language in `-Dgraalgo.guests`
  for a `polyglot` bundle only. `graalgo.guests` has no default language:
  it names what is installed, so a launch without the jars offers none
  (`ErrNotInstalled`), never a language it cannot load.
- **The batch runner** (the gates' one JVM for many programs) was launched
  without any capability, so a `polyglot` program ran there without its
  guests. It now skips such a program (`SKIP`, `GoPolyglot.launchedFor`),
  and the gate runs it in its own launch, through its stub: the example takes
  that path in `make test-examples`.
- **The example** is `graalgo-only` (a marker `test/examples/run.sh` and
  `check_examples.py` know): gc builds its `!graalgo` twin, which says it
  needs graalgo and exits 2, and only graalgo's output is compared.
- **Real JavaScript** (`PolyglotProbe.js`, `JSSuite` in `test/m1r/interop`):
  the language-neutral part of the guest suite runs on GraalJS through a
  table of the scenario behaviours in JavaScript; JS-only checks add a
  `Close` in an endless loop, D10's views written by JS, and a JS error. The
  lifecycle matrix gains a JS state. Nothing in the protocol needed a change
  for JS. Found and fixed: a JS error's message is its `toString`
  (`TypeError: …`), so `Error()` no longer repeats a type the message starts
  with; a frame's `Language` comes from its source (Truffle's stack trace
  elements have none, so every frame said `""`; a Java frame says `host`).
- **A JavaScript guest's own exit** is `quit(n)`, a shell builtin that needs
  the guest option `js.shell=true`; GraalJS has no `process.exit` outside
  Node.js. It takes row 2c as the scenario's exit does.
- **A write to a closed descriptor** from JavaScript's `console` is
  swallowed by GraalJS (the scenario's `print` reports `EBADF`): the
  language's choice; the descriptor routing is the same adapter.
- **Found by real JS:** BUG-0481, an interrupt crossing a guest's frames
  asked about again after the run's end closed the guest, which Truffle
  refuses. The scheduler's handlers take that refusal for "not the run's
  end" (`SchedulerCore.endsRun`; the bracket's classification,
  `endsRunStrict`, takes it for the guest's close), the bracket's catch
  asks only while the run is not exiting, and the outermost bracket of a
  call into a guest ends the goroutine itself (`Foreign.failed`,
  `SchedulerCore.endedInForeign`).
- **Not done:** the weekly JavaScript metamorphic oracle of the test
  strategy (`json.Marshal` against `JSON.stringify`), BUG-0480.
- **Cost.** `test-m1r`'s interop JVM: the JS leg 0.8–1.0 s wall, 3.3–4.0 s
  CPU (GraalJS's first context included); the 8 JS lifecycle cells are lost
  in the matrix's noise. `test-examples`: the example's own launch, about
  1.7 s wall.

## Consequences

- A Go program can embed JavaScript and call it both ways with Go's
  semantics: panics, `error`s, goroutines and the run's lifecycle hold
  across the boundary.
- graalgo's GOROOT grows by two std packages, and the launcher gains one
  tag and a capability rule.
- With the pin, the jar cache grows by 49 MB, and per-push time by an
  estimated 15 s, measured per slice against
  `test/duration-baseline.json`.

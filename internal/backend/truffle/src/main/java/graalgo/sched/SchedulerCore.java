package graalgo.sched;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.function.Function;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import com.oracle.truffle.api.TruffleSafepoint;

import graalgo.runtime.GoroutineState;
import graalgo.runtime.sync.PinLock;
import graalgo.jfr.JfrEvents;
import graalgo.jfr.ParkReason;
import graalgo.syscall.ProcessStdio;

/**
 * The user-space scheduler core: goroutine lifecycle, parks, process exit (ADR-0024 for the
 * run queues, ADR-0018 for carrier mode).
 *
 * <ul>
 *   <li>Processors ({@link Procs}, {@link P}): a goroutine runs Go code only on a thread that
 *       holds a P, and only the first {@code cap = min(GOMAXPROCS, ncpu)} Ps can be held, so at
 *       most {@code cap} goroutines run at once. Each P has gc's run queues ({@code runnext}, a
 *       bounded ring that idle Ps steal from); a global queue takes external wakes, preempted
 *       goroutines and ring overflow.
 *   <li>Quantum-based preemption (10&nbsp;ms default): a goroutine checks its deadline in
 *       {@link #pollCurrentThread()} (the replacement {@code graalgo.safepoint.Safepoint.poll()}
 *       at function entries and loop back-edges) and on expiry yields to the global queue when
 *       anything else could run on its P.
 *   <li>Park/unpark: a per-goroutine permit plus a status CAS ({@link GoroutineHandle}); a wake
 *       by a running goroutine goes to its P's {@code runnext}, so the woken goroutine runs next
 *       on the same P when the waker parks (gc's direct handoff), inheriting the slice.
 *   <li>Deadlock detection (gc {@code checkdead}): requested when the last held P goes idle or
 *       the timer heap empties, run on a small watcher thread ({@link #checkdead}).
 * </ul>
 *
 * <p>The static {@link #install}/{@link #current} holds the launcher-installed scheduler; unit
 * tests use instances directly.
 */
public final class SchedulerCore {
    /**
     * Builds one goroutine's unstarted thread (thread mode), or one unstarted carrier thread
     * (carrier mode: {@link #carriers} is non-null).
     */
    private final Function<Runnable, Thread> goroutineThreads;
    /** The calling thread's context thread-local slot (null outside a context). */
    private final java.util.function.Supplier<graalgo.language.GoThreadSlot> threadSlots;
    /** This scheduler's goroutine ids (GoroutineHandle#id): the first spawned, main, is 1. */
    private final java.util.concurrent.atomic.AtomicLong goroutineIds =
            new java.util.concurrent.atomic.AtomicLong(1);

    /**
     * Carrier mode (ADR-0018, the default): goroutines are continuations on a few carrier
     * threads, so spawning one costs the same however many are alive. Null in thread mode, the
     * explicit opt-in of one thread per goroutine ({@code -Dgraalgo.sched.goroutines=thread} or
     * {@code go.GoroutineThreads=thread}). Never chosen automatically: a JVM that does not export
     * {@code jdk.internal.vm} to the runtime fails at scheduler creation in carrier mode.
     */
    private final Carriers carriers;

    /**
     * Live goroutines ({@link #terminate} unwinds them, {@link #checkdead} inspects them): an intrusive list
     * through {@link GoroutineHandle#liveNext}/{@code livePrev}, guarded by
     * {@link #quiescenceLock} (taken by spawn and exit anyway), so tracking a goroutine costs
     * neither an allocation nor a hash-set resize.
     */
    private GoroutineHandle liveList;

    /**
     * Carrier mode is available: {@code java.base} exports {@code jdk.internal.vm} to the
     * runtime ({@code --add-exports java.base/jdk.internal.vm=ALL-UNNAMED}, which every graalgo
     * launcher passes).
     */
    public static final boolean CARRIER_MODE_AVAILABLE =
            Object.class.getModule().isExported("jdk.internal.vm", SchedulerCore.class.getModule());

    /**
     * Whether new schedulers run in carrier mode (GG-0074, ADR-0018: the default). The system
     * property {@code graalgo.sched.goroutines} selects the mode when a context does not set
     * {@code go.GoroutineThreads}: unset or {@code carrier}, carrier mode; {@code thread}, one
     * thread per goroutine (GG-0074's explicit opt-in). Read per scheduler, so a test can switch
     * it. A JVM without the {@code jdk.internal.vm} export fails loudly at scheduler creation
     * rather than falling back to the quadratic mode unnoticed.
     */
    public static boolean carrierModeDefault() {
        String mode = System.getProperty("graalgo.sched.goroutines", "carrier");
        return switch (mode) {
            case "carrier" -> true;
            case "thread" -> false;
            default -> throw new IllegalArgumentException(
                    "graalgo.sched.goroutines must be 'carrier' or 'thread', got '" + mode + "'");
        };
    }

    /**
     * Whether the embedding is tearing the program down (a polyglot context being cancelled or
     * hard-exited): an {@link Error} that ends a goroutine then is that teardown, not a crash.
     * Set once, before {@link #start}, by the context; never outside one.
     */
    private java.util.function.BooleanSupplier tornDown = () -> false;

    /**
     * Whether an exception is the embedder's interrupt of the context ({@code Context.interrupt}),
     * which unwinds every thread of it: it ends a goroutine, and is not a crash.
     */
    private java.util.function.Predicate<RuntimeException> interrupt = e -> false;

    /**
     * Goroutine threads (thread mode) are polyglot threads of a context: their parks are
     * Truffle-blocked ({@link TruffleSafepoint#setBlockedThreadInterruptible}), so thread-local
     * actions — cancellation, hard exit, samplers, the debugger — reach parked goroutines
     * (playbook §10). Carrier mode decides the same per carrier ({@link Carriers}).
     */
    private boolean inContext;

    /**
     * Binds the scheduler to the polyglot context that owns its threads (before {@link #start}):
     * {@code tornDown} tells whether the context is being cancelled or hard-exited,
     * {@code interrupt} whether an exception is the context's interrupt.
     */
    public void bindContext(java.util.function.BooleanSupplier tornDown,
            java.util.function.Predicate<RuntimeException> interrupt) {
        this.tornDown = tornDown;
        this.interrupt = interrupt;
        this.inContext = true;
    }

    /**
     * Tests: the context teardown signal of {@link #bindContext} without a context (the
     * scheduler's threads stay plain threads).
     */
    void tornDownForTest(java.util.function.BooleanSupplier tornDown) {
        this.tornDown = tornDown;
    }

    /** Tests: the interrupt signal of {@link #bindContext} without a context. */
    void interruptForTest(java.util.function.Predicate<RuntimeException> interrupt) {
        this.interrupt = interrupt;
    }

    /** {@link #terminate} has begun (tests). */
    boolean terminatedForTest() {
        return terminated;
    }

    /** {@link #endedByHost} or {@link #endedInForeign} saw the context's interrupt. */
    private volatile boolean interrupted;
    /**
     * Completed by {@link #endedByHost} or {@link #endedInForeign}: the run is over without an
     * exit status.
     */
    private final java.util.concurrent.CompletableFuture<Void> endedFromOutside =
            new java.util.concurrent.CompletableFuture<>();

    /**
     * Whether {@code t}, which ended a goroutine or a carrier, is the polyglot layer's: the
     * context's interrupt, or its cancellation or hard exit (ADR-0025, Lifecycle). Then the run is
     * over, as on exit — nothing is dispatched any more, {@link #terminate} unwinds the rest — but
     * no exit status is decided: the same event ends every thread that waits for the run (an
     * {@code eval}, a host call), and an exit decided here could reach one of them first and
     * turn its interrupt into an exit. Not a crash: nothing is reported.
     */
    boolean endedByHost(Throwable t) {
        boolean isInterrupt = t instanceof RuntimeException e && isInterrupt(e);
        if (!isInterrupt && !(t instanceof Error && tornDown.getAsBoolean())) {
            return false;
        }
        endFromOutside(isInterrupt);
        return true;
    }

    private void endFromOutside(boolean isInterrupt) {
        if (isInterrupt && !exitCode.isDone()) {
            interrupted = true; // a decided exit is the run's end, whatever follows it
        }
        markExiting();
        endedFromOutside.complete(null); // after both: a waiter it wakes sees them
    }

    /**
     * What a goroutine throws instead of the exception a foreign call into a guest failed with
     * once the run is ending ({@code interrupt}: the context's interrupt, judged by {@link
     * #endsRun} at the call's boundary; otherwise the run is exiting): it ends the goroutine as
     * {@link #terminate} does, and the run's end is recorded as {@link #endedByHost} would. The
     * guest's exception must not travel on: the run's end closes the guest, and Truffle refuses
     * any message to an object of a closed inner context ("... leaks outside to a non-cancelled
     * context"), so the goroutine's end could not judge it again.
     */
    public GoroutineTerminated endedInForeign(boolean interrupt) {
        if (interrupt) {
            endFromOutside(true);
        }
        return TERMINATED;
    }

    /**
     * Whether {@code t}, which a foreign call threw on a goroutine, is the polyglot layer's end of
     * this run — the context's interrupt, or its cancellation or hard exit — and not the foreign
     * code's own failure (ADR-0026 §5, row 1). Pure: the bookkeeping is the goroutine's own end
     * ({@link #endedByHost}) when the exception reaches it, or {@link #endedInForeign} when the
     * call was into a guest (whose exception does not travel on). Total, for the handlers that
     * ask (they must not fail): an exception of a closed guest, which refuses the question, is no
     * end of this run, and the refusal stays on it as a suppressed exception (BUG-0481).
     */
    public boolean endsRun(Throwable t) {
        return t instanceof RuntimeException e ? isInterrupt(e) : t instanceof Error && tornDown.getAsBoolean();
    }

    /**
     * {@link #endsRun} for the bracket's classification, where a closed guest's refusal of the
     * question is an answer of its own: the guest closed under the call (ADR-0026 §5 rows 2b, 2c),
     * so the refusal is thrown on.
     */
    public boolean endsRunStrict(Throwable t) {
        return t instanceof RuntimeException e ? interrupt.test(e) : t instanceof Error && tornDown.getAsBoolean();
    }

    private boolean isInterrupt(RuntimeException e) {
        try {
            return interrupt.test(e);
        } catch (IllegalStateException refused) {
            e.addSuppressed(refused);
            return false;
        }
    }

    /**
     * Whether the context's interrupt ended this run ({@link #endedByHost},
     * {@link #endedInForeign}): a run without an exit status, which a library's later calls
     * cannot reach.
     */
    public boolean interrupted() {
        return interrupted;
    }

    /**
     * Completes once something outside ended the run ({@link #endedByHost},
     * {@link #endedInForeign}): a waiter for the run (a host call) waits for it too, as no exit
     * status may ever come. A copy.
     */
    public java.util.concurrent.CompletableFuture<Void> endedFromOutside() {
        return endedFromOutside.copy();
    }

    /**
     * Whether the program is ending: process exit, scheduler teardown, or the owning context
     * being cancelled or hard-exited. Then a carrier that cannot be started (a closing context
     * refuses threads) is expected, not a runtime bug.
     */
    boolean ending() {
        return terminated || exiting || tornDown.getAsBoolean();
    }

    /** True when goroutines run as continuations on carrier threads. */
    public boolean carrierMode() {
        return carriers != null;
    }

    /** The carrier pool (carrier mode), or null; tests only. */
    Carriers carriersForTest() {
        return carriers;
    }

    /**
     * Thrown out of a park into a goroutine when its scheduler is torn down
     * ({@link #terminate}): unwinds the goroutine without running defers
     * (gc runs none at exit) and is swallowed by the goroutine wrapper.
     */
    public static final class GoroutineTerminated extends Error {
        private static final long serialVersionUID = 1L;

        GoroutineTerminated() {
            super("goroutine terminated: scheduler torn down", null, false, false);
        }
    }

    private static final GoroutineTerminated TERMINATED = new GoroutineTerminated();

    /** Set by {@link #terminate}: every park throws {@link GoroutineTerminated}. */
    private volatile boolean terminated;

    /**
     * Thread mode: the started goroutine threads that may still be alive, guarded by
     * {@link #quiescenceLock}. A thread is removed only once it has terminated (pruned on
     * spawn), so {@link #terminate} also joins those whose goroutine body already returned but
     * whose thread is still finishing.
     */
    private final java.util.Set<Thread> startedThreads = new java.util.HashSet<>();

    /**
     * Starts a goroutine's thread as a member of {@link #startedThreads}; quiescenceLock held,
     * so {@link #terminate} never sees a member that is not started (it cannot be joined), and
     * a start that throws leaves no member behind (BUG-0225).
     */
    private void startThread(Thread t) {
        // Amortized pruning: the set stays within a constant factor of
        // the live goroutine count.
        if (startedThreads.size() > 2 * liveGoroutines.get() + 64) {
            startedThreads.removeIf(c -> c.getState() == Thread.State.TERMINATED);
        }
        startedThreads.add(t);
        try {
            t.start();
        } catch (RuntimeException | Error e) {
            startedThreads.remove(t);
            throw e;
        }
    }

    private static Thread plainVirtualThread(Runnable body) {
        return Thread.ofVirtual().unstarted(body);
    }

    private static Thread plainPlatformThread(Runnable body) {
        return Thread.ofPlatform().unstarted(body);
    }

    /**
     * The most one goroutine's stack grows to: gc's default {@code maxstacksize} on 64-bit
     * ({@code -Dgraalgo.sched.maxStackBytes} lowers it: tests of runaway recursion). graalgo.go
     * counts each call's estimated bytes against it.
     */
    public static final int GOROUTINE_STACK_BYTES = (int) Math.clamp(
            Long.getLong("graalgo.sched.maxStackBytes", 1_000_000_000L), 1 << 20, 1_000_000_000L);

    /**
     * A carrier's thread stack: reserved address space, committed only as deep as goroutines go.
     * Twice the goroutine bound, so that an estimate short of the real frames still ends at the
     * bound and not at the thread's end ({@link StackExhausted}).
     */
    public static final long CARRIER_STACK_BYTES = 2L * GOROUTINE_STACK_BYTES;

    /** Default quantum: 10 ms (P2-D5, measured in spike 2b). */
    public static final long DEFAULT_QUANTUM_NANOS = 10_000_000L;

    private static volatile SchedulerCore installed;

    /**
     * Installs the launcher-wide scheduler. Returns the previous one.
     */
    public static SchedulerCore install(SchedulerCore next) {
        synchronized (SchedulerCore.class) {
            SchedulerCore prev = installed;
            installed = next;
            return prev;
        }
    }

    /**
     * The scheduler whose goroutine runs on the calling thread (null off
     * goroutine threads). Safepoints poll their OWN scheduler, not the
     * installed one: a goroutine left behind by an earlier program (whose
     * scheduler is no longer installed) must still freeze and unwind when
     * that scheduler exits or is torn down.
     */
    private static final ThreadLocal<SchedulerCore> GOROUTINE_SCHEDULER = new ThreadLocal<>();

    /**
     * The installed scheduler; fail-fast when none (a loud error beats
     * silently running unscheduled).
     */
    public static SchedulerCore current() {
        SchedulerCore sc = installed;
        if (sc == null) {
            throw new IllegalStateException(
                    "graalgo.sched: no SchedulerCore installed (a GoContext run installs one; "
                    + "plain Phase-1 runs must not reach scheduler entry points)");
        }
        return sc;
    }

    /** The installed scheduler, or null when none is installed. */
    public static SchedulerCore installedOrNull() {
        return installed;
    }

    /**
     * Static entry for the replacement {@code Safepoint.poll()}: no-op
     * when no scheduler is installed (Phase-1 parity for scheduler-less
     * runs), otherwise the quantum check for the current vthread.
     *
     * @return true when the calling goroutine's own scheduler is exiting
     *         and the poll returned without freezing (pin section, fatal
     *         reporter), or when the goroutine's P still holds a deferred wake
     *         ({@link P#runnext}, made stealable by the first full
     *         poll past {@link #HANDOFF_WINDOW_NANOS}): the caller's next
     *         poll must be a full one again ({@link #exitEpoch}).
     */
    public static boolean pollCurrentThreadStatic() {
        // Common case first: a goroutine of the installed scheduler (one
        // ThreadLocal lookup, as before). Only a thread that is not one
        // pays the second lookup for its own scheduler.
        SchedulerCore sc = installed;
        GoroutineHandle h;
        if (sc != null && (h = sc.pollIfGoroutine()) != null) {
            return sc.exiting || holdsRunnext(h);
        }
        SchedulerCore own = GOROUTINE_SCHEDULER.get();
        if (own != null && own != sc) {
            h = own.pollIfGoroutine();
            return own.exiting || holdsRunnext(h);
        }
        return false;
    }

    /**
     * The poll slot ({@link GoroutineHandle#pollSlot}) of the goroutine running on the calling
     * thread, or null (no goroutine, or outside a context). Read after a full poll: a quantum
     * park inside it may have moved the goroutine to another carrier, whose slot is the one the
     * poll's result belongs to.
     */
    public static graalgo.language.GoThreadSlot currentPollSlot() {
        SchedulerCore sc = installed;
        GoroutineHandle h = sc == null ? null : sc.currentHandle.get();
        if (h == null) {
            SchedulerCore own = GOROUTINE_SCHEDULER.get();
            h = own == null ? null : own.currentHandle.get();
        }
        return h == null ? null : h.pollSlot;
    }

    /** Whether {@code h} runs on a P whose runnext holds a deferred wake (its polls stay full). */
    private static boolean holdsRunnext(GoroutineHandle h) {
        P p;
        return h != null && (p = h.p) != null && p.runnext != null;
    }

    private volatile int requestedCap;
    private final Object capLock = new Object();
    private final int carrierParallelism;
    private final long quantumNanos;
    /** The processors and run queues (ADR-0024). */
    private final Procs procs;
    /** Retakes the P of a foreign call that lasts (ADR-0026 §4). */
    private final Sysmon sysmon;
    private final graalgo.runtime.TimerHeap timerHeap;
    private final ThreadLocal<GoroutineHandle> currentHandle = new ThreadLocal<>();
    private final AtomicInteger liveGoroutines = new AtomicInteger();
    /**
     * Quiescence monitor (reviewer2 P0). A one-shot CountDownLatch cannot
     * work here: the live count hits zero transiently mid-spawn-stream
     * (early trivial goroutines drain before later spawns are issued),
     * firing the latch early with no way to un-fire. The monitor
     * re-checks the condition on every wakeup, so a transient zero
     * before the await call cannot cause an early return.
     */
    private final Object quiescenceLock = new Object();

    /**
     * @param gomaxprocs requested GOMAXPROCS (clamped to &ge;1)
     * @param quantumNanos length of a slice, nanoseconds
     */
    public SchedulerCore(int gomaxprocs, long quantumNanos) {
        this(gomaxprocs, quantumNanos, carrierModeDefault());
    }

    private SchedulerCore(int gomaxprocs, long quantumNanos, boolean carrierMode) {
        this(gomaxprocs, quantumNanos,
                carrierMode ? SchedulerCore::plainPlatformThread : SchedulerCore::plainVirtualThread,
                null, carrierMode);
    }

    /**
     * Thread mode with an explicit thread factory (tests, tools).
     *
     * @param goroutineThreads builds the (unstarted) thread of one goroutine
     *     around its body. Inside a polyglot context these are polyglot
     *     threads (graalgo.language.GoContext); the two-argument constructor,
     *     for embedders and tests without a context, follows
     *     {@link #carrierModeDefault()} with bare platform carriers or bare
     *     virtual threads.
     */
    public SchedulerCore(int gomaxprocs, long quantumNanos,
            Function<Runnable, Thread> goroutineThreads) {
        this(gomaxprocs, quantumNanos, goroutineThreads, null, false);
    }

    /**
     * @param threads builds unstarted threads: one per goroutine in thread mode, the carriers
     *     in carrier mode
     * @param threadSlots inside a context: the calling thread's context thread-local slot (a
     *     carrier's or, in thread mode, a goroutine's); null outside a context
     * @param carrierMode run goroutines as continuations on carriers ({@link #carriers})
     */
    public SchedulerCore(int gomaxprocs, long quantumNanos, Function<Runnable, Thread> threads,
            java.util.function.Supplier<graalgo.language.GoThreadSlot> threadSlots, boolean carrierMode) {
        this.goroutineThreads = threads;
        this.threadSlots = threadSlots;
        this.requestedCap = Math.max(1, gomaxprocs);
        this.carrierParallelism = Math.max(1, Runtime.getRuntime().availableProcessors());
        if (carrierMode && !CARRIER_MODE_AVAILABLE) {
            throw new IllegalStateException("graalgo.sched: carrier mode (the default) needs the JVM "
                    + "option --add-exports java.base/jdk.internal.vm=ALL-UNNAMED; "
                    + "-Dgraalgo.sched.goroutines=thread selects one thread per goroutine instead");
        }
        if (carrierMode) {
            Carriers.requireGraalHostCompiler();
        }
        this.carriers = carrierMode ? new Carriers(this, threads, threadSlots) : null;
        this.quantumNanos = quantumNanos;
        // Effective cap = min(GOMAXPROCS, carrier parallelism): one P per processor.
        this.procs = new Procs(this, carrierParallelism, Math.min(requestedCap, carrierParallelism),
                quantumNanos, carriers);
        if (carriers != null) {
            carriers.bind(procs);
        }
        this.sysmon = new Sysmon(this, procs.all);
        startPollTicker(quantumNanos);
        // P2-M7 (GG-0057): force-initialize the JFR event classes here on
        // the startup thread. Their <clinit> calls FlightRecorder.register,
        // which parks while pinned; doing it lazily on a goroutine carrier
        // emits jdk.VirtualThreadPinned on the conformance corpus.
        JfrEvents.ensureRegistered();
        this.timerHeap = new graalgo.runtime.TimerHeap(this);
    }

    /** Effective cap: the usable Ps, {@code min(GOMAXPROCS, carrier parallelism)}. */
    public int cap() {
        return procs.cap();
    }

    public int requestedCap() {
        return requestedCap;
    }

    /**
     * {@code runtime.GOMAXPROCS(n)} (gc parity): returns the previous setting; {@code n < 1} only
     * queries. Raising it makes the new Ps idle and wakes them for queued work at once; lowering
     * it retires the Ps above the new cap — an idle one at once, a held one at its holder's next
     * scheduling decision (the running goroutine's next park, or its next full poll, which
     * yields). gc stops the world and resizes the P set; here the excess drains at those points.
     * The effective cap stays clamped to the carrier parallelism (SPEC §3.5).
     */
    public int setGomaxprocs(int n) {
        synchronized (capLock) {
            int prev = requestedCap;
            if (n >= 1) {
                requestedCap = n;
                procs.setCap(Math.min(n, carrierParallelism));
            }
            return prev;
        }
    }

    public int carrierParallelism() {
        return carrierParallelism;
    }

    /** gc's default thread limit ({@code runtime/debug.SetMaxThreads}). */
    public static final int DEFAULT_MAX_THREADS = 10_000;
    /** The thread limit: carriers, gc's Ms (carrier mode; thread mode has one thread per goroutine). */
    private volatile int maxThreads = DEFAULT_MAX_THREADS;

    /**
     * {@code runtime/debug.SetMaxThreads} (gc's {@code setMaxThreads}): sets the limit on the
     * carriers alive and returns the previous one. A carrier that would exceed it is the
     * program's fatal "thread exhaustion" — goroutines blocked in system or foreign calls each
     * hold one, as gc's hold an M — and so is a limit set below the carriers alive, which the
     * caller checks next ({@link #overThreadLimit}).
     */
    public int setMaxThreads(int n) {
        int prev;
        synchronized (capLock) {
            prev = maxThreads;
            maxThreads = n;
        }
        return prev;
    }

    /**
     * Whether the carriers alive exceed the thread limit — then the program dies of it (reported,
     * exit status 2) and the caller unwinds its goroutine, as gc's {@code setMaxThreads} throws
     * in {@code checkmcount}.
     */
    public boolean overThreadLimit() {
        return carriers != null && threadsExhausted(carriers.aliveCarriers());
    }

    /**
     * Whether {@code alive} carriers exceed the limit: then the program dies of it, as gc's
     * {@code checkmcount} does — reported once, exit status 2.
     */
    boolean threadsExhausted(int alive) {
        int limit = maxThreads;
        if (alive <= limit) {
            return false;
        }
        crashCount.incrementAndGet();
        if (claimFatalReport()) {
            report("runtime: program exceeds " + limit + "-thread limit\nfatal error: thread exhaustion\n", "");
            requestExit(2);
        }
        return true;
    }

    /**
     * A fatal error that a thread outside the program's goroutines finds (gc's {@code throw}
     * from the runtime): {@code fatal error: text}, reported once, exit status 2; every
     * goroutine freezes at its next safepoint.
     */
    public void fatalError(String text) {
        crashCount.incrementAndGet();
        if (claimFatalReport()) {
            report("fatal error: " + text + "\n", "");
            requestExit(2);
        }
    }

    /** Starts the timer heap. */
    public void start() {
        timerHeap.start();
    }

    /** Whether goroutines may be dispatched: not during process exit, unless tearing down. */
    boolean dispatchAllowed() {
        return !exiting || terminated;
    }

    /** The scheduler's timer heap (P2-M3, WS C). */
    public graalgo.runtime.TimerHeap timerHeap() {
        return timerHeap;
    }

    /**
     * Enter blocking I/O (GG-0063, GG-SCHED-0006; gc entersyscallblock): the goroutine gives up
     * its P before it returns, so the P runs other goroutines (on another carrier) while this one
     * blocks in the system call; in carrier mode it stays on — and blocks — its carrier.
     *
     * <p>Every {@code ioEnter} must be paired with {@code ioExit} on the same goroutine (use
     * try/finally); re-entrant ioEnter and unpaired ioExit fail fast on the calling thread.
     */
    public void ioEnter() {
        GoroutineHandle h = requireHandle();
        if (h.inIo) {
            throw new IllegalStateException(
                    "graalgo.sched: re-entrant ioEnter (goroutine already in blocking I/O)");
        }
        h.inIo = true;
        if (carriers != null) {
            // The goroutine stays on its carrier from here to ioExit (callers hold
            // thread-confined resources around the system call: confined native memory).
            Carriers.pinCurrent();
            carriers.beginBlocking();
        }
        h.ioStartNanos = System.nanoTime();
        h.ioParkEvent = JfrEvents.ioParkBegin();
        // SYSCALL before the P goes: a deadlock check that finds no P held sees a goroutine
        // that can still wake others.
        h.setStatus(GoroutineHandle.SYSCALL);
        procs.schedule(detachP(h));
    }

    /**
     * Leave blocking I/O (gc exitsyscall): takes an idle P when there is one, else queues the
     * goroutine on the global queue and waits for a P — it never runs unaccounted.
     */
    public void ioExit() {
        GoroutineHandle h = requireHandle();
        if (!h.inIo) {
            throw new IllegalStateException(
                    "graalgo.sched: ioExit without ioEnter");
        }
        h.inIo = false;
        if (carriers != null) {
            carriers.endBlocking();
        }
        reacquireP(h);
        // P2-M6: report the full blocking-I/O interval. The P handshakes around it are
        // deliberately NOT notePark'd: they are scheduler latency, not I/O — emitting them
        // would double-count one syscall and mislabel the reason. ioParkEnd is the single
        // authoritative IO event: the interval begun at ioEnter commits spanning the syscall
        // (reviewer2 P2-7); if no interval was begun (recording started mid-syscall) it falls
        // back to emitting the full duration at exit.
        if (carriers != null) {
            Carriers.unpinCurrent();
        }
        graalgo.jfr.GoroutineParkEvent ioEvent = h.ioParkEvent;
        h.ioParkEvent = null;
        JfrEvents.ioParkEnd(h, ioEvent, System.nanoTime() - h.ioStartNanos);
    }

    /**
     * Ends an {@link #ioEnter} (complete or interrupted part-way) that no {@link #ioExit} will
     * follow: the goroutine is leaving a cancelled blocking call because the program is being
     * torn down (context cancel or exit, {@link #terminate}). Undoes the carrier-side state —
     * the pin and the blocked-carrier count — without taking a P: nothing is scheduled any
     * more. No-op when no ioEnter is pending.
     */
    public void ioAbandon() {
        GoroutineHandle h = currentHandle.get();
        if (h == null || !h.inIo) {
            return;
        }
        h.inIo = false;
        if (carriers != null) {
            carriers.endBlocking();
            Carriers.unpinCurrent();
        }
    }

    /**
     * gc's {@code exitsyscall} slow path: the goroutine, which holds no P, takes an idle one, or
     * queues on the global queue and waits for one — it never runs unaccounted. During process
     * exit nothing is dispatched: it queues and waits (it unwinds at terminate), as it would
     * without an idle P.
     */
    private void reacquireP(GoroutineHandle h) {
        P p = dispatchAllowed() ? procs.acquireIdle() : null;
        if (p != null) {
            p.sliceDeadlineNanos = h.quantumDeadlineNanos = System.nanoTime() + quantumNanos;
        } else {
            markBound(h);
            h.setStatus(GoroutineHandle.RUNNABLE);
            procs.putGlobal(h);
            procs.wakep();
            p = awaitGrant(h);
        }
        attachP(h, p);
    }

    // ================= foreign calls (ADR-0026 §4) =================

    /** Foreign parts that ended with their P retaken (racy statistics). */
    private final java.util.concurrent.atomic.AtomicLong foreignSlowExits =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * Opens a foreign-call bracket on the calling goroutine and enters its foreign part (gc's
     * {@code entersyscall}): the goroutine keeps its P, and the monitor ({@link Sysmon}) retakes
     * the P if the call lasts. The outermost bracket pins the goroutine to its carrier: guest
     * frames are on the carrier's stack from here on, so every park until the bracket ends — in
     * a callback — waits bound and never yields. Returns the bracket's level, 1 for the
     * outermost. End it with {@link #exitForeign}, or {@link #abandonForeign} when the call
     * threw what unwinds the goroutine.
     */
    public int enterForeign() {
        GoroutineHandle h = requireHandle();
        if (h.inForeign || h.inIo) {
            throw new IllegalStateException("graalgo.sched: a foreign call inside "
                    + (h.inIo ? "blocking I/O" : "a foreign call"));
        }
        if (h.foreignDepth++ == 0) {
            if (carriers != null) {
                Carriers.pinCurrent();
            }
            h.foreignThread = Thread.currentThread();
        }
        try {
            // After the volatile foreignThread, before the call: terminate() sets terminated, then
            // scans foreignThread, so either it interrupts this call or this call sees the end.
            if (terminated) {
                throw TERMINATED;
            }
            toForeign(h);
        } catch (Throwable t) {
            abandonForeign(); // the bracket is not left half open
            throw t;
        }
        return h.foreignDepth;
    }

    /**
     * Ends the calling goroutine's innermost bracket (gc's {@code exitsyscall}): one
     * compare-and-set keeps its P; if the P was retaken it takes another, waiting if need be. A
     * foreign part left by a callback that never came back to it (foreign code swallowed what
     * unwound the callback) ends with the P the goroutine holds, reacquired if it lost it.
     */
    public void exitForeign() {
        GoroutineHandle h = requireHandle();
        if (h.foreignDepth == 0) {
            throw new IllegalStateException("graalgo.sched: exitForeign outside a foreign call");
        }
        try {
            if (h.inForeign) {
                toGo(h);
            } else if (h.p == null) {
                reacquireP(h);
            }
        } finally {
            endBracket(h);
        }
    }

    /**
     * A callback into Go on the goroutine, from its foreign part (gc's {@code cgocallbackg}): it
     * leaves the foreign part as {@link #exitForeign} does — keeping its P or reacquiring one —
     * and stays inside the bracket, still pinned. {@link #returnToForeign} ends the callback.
     */
    public void leaveForeign() {
        GoroutineHandle h = requireHandle();
        if (!h.inForeign) {
            throw new IllegalStateException("graalgo.sched: a callback outside a foreign call");
        }
        toGo(h);
    }

    /**
     * The callback {@link #leaveForeign} began returns to the foreign code that made it: a new
     * foreign part, with a new sequence number. Not after a callback that is unwinding the
     * goroutine (the bracket abandons it).
     */
    public void returnToForeign() {
        GoroutineHandle h = requireHandle();
        if (h.inForeign || h.inIo || h.foreignDepth == 0) {
            throw new IllegalStateException("graalgo.sched: a callback returns outside its bracket");
        }
        toForeign(h);
    }

    /**
     * Ends the calling goroutine's innermost bracket without taking a P: the call threw what
     * unwinds the goroutine (the run's end, ADR-0026 §5 row 1; a runtime failure). A P the
     * goroutine still holds stays held — its end hands it on — and a retaken one is let go. No-op
     * outside a bracket.
     */
    public void abandonForeign() {
        GoroutineHandle h = currentHandle.get();
        if (h == null || h.foreignDepth == 0) {
            return;
        }
        if (h.inForeign) {
            h.inForeign = false;
            long seq = h.foreignSeq;
            h.foreignSeq = 0;
            if (h.p.claimForeign(seq)) {
                h.setStatus(GoroutineHandle.RUNNING);
            } else {
                dropRetaken(h);
            }
        }
        endBracket(h);
    }

    /**
     * Whether the calling thread runs a goroutine of this scheduler in the foreign part of a
     * bracket: a call into Go on this thread is then a callback on that goroutine.
     */
    public boolean inForeignCall() {
        GoroutineHandle h = currentHandle.get();
        return h != null && h.inForeign;
    }

    /** The calling goroutine's innermost bracket level, 0 outside any. */
    public int foreignLevel() {
        return requireHandle().foreignDepth;
    }

    /**
     * A Go func was handed to foreign code (ADR-0026 §4): any thread may call it from now on, as a
     * C thread may call a cgo callback, so a program whose goroutines are all parked may still be
     * woken from outside. Deadlock detection stands down for good, as gc's does once cgo can call
     * back (its extra M is never idle).
     */
    public void externalCallersPossible() {
        if (!externalCallers) {
            externalCallers = true;
        }
    }

    private volatile boolean externalCallers;

    /**
     * {@code retakes=N slowExits=N}: Ps the monitor retook from foreign calls, and foreign parts
     * that then reacquired a P (racy totals, for tests and A/B measurements).
     */
    public String foreignStats() {
        return "retakes=" + sysmon.retakes() + " slowExits=" + foreignSlowExits.get();
    }

    /** The foreign-call monitor (tests). */
    Sysmon sysmonForTest() {
        return sysmon;
    }

    /** {@code h} enters a foreign part: SYSCALL first (a retake's hand-off may run checkdead), then its P's word. */
    private void toForeign(GoroutineHandle h) {
        h.inForeign = true;
        h.setStatus(GoroutineHandle.SYSCALL);
        h.foreignSeq = h.p.publishForeign(System.nanoTime());
        sysmon.noteForeign();
    }

    /** {@code h} leaves its foreign part: it keeps its P, or takes another if the P was retaken. */
    private void toGo(GoroutineHandle h) {
        h.inForeign = false;
        long seq = h.foreignSeq;
        h.foreignSeq = 0;
        if (h.p.claimForeign(seq)) {
            h.setStatus(GoroutineHandle.RUNNING);
            return;
        }
        dropRetaken(h);
        reacquireP(h);
    }

    /** {@code h}'s P was retaken in its foreign call: it drops its stale reference. */
    private void dropRetaken(GoroutineHandle h) {
        h.p = null;
        if (carriers != null) {
            h.carrier.p = null;
            carriers.endBlocking(); // the retake counted this carrier as blocked under h
        }
        foreignSlowExits.incrementAndGet();
    }

    private void endBracket(GoroutineHandle h) {
        if (--h.foreignDepth == 0) {
            h.foreignThread = null;
            if (carriers != null) {
                Carriers.unpinCurrent();
            }
        }
    }

    /**
     * The monitor retook {@code p} from a foreign call: it hands the P, local queue included, on
     * (gc's {@code handoffp}) — to a goroutine waiting for one, another carrier, or idle.
     */
    void retaken(P p) {
        if (carriers != null) {
            // The holder's slow exit (dropRetaken: endBlocking) may run first: the blocked count
            // then dips for an instant, which only delays a spare carrier's retirement.
            carriers.beginBlocking();
        }
        try {
            procs.schedule(p);
        } catch (RuntimeException | Error e) {
            reportServiceFailure("foreign-call retake", e);
        }
    }

    /**
     * The system-call layer's abort hook of this scheduler (graalgo.syscall's cancellable
     * blocking calls, ADR-0019), created by {@code create} on first use; {@link #terminate}
     * runs it (at once, if this scheduler is already terminated).
     */
    public Runnable syscallAborter(java.util.function.Supplier<? extends Runnable> create) {
        Runnable a = syscallAborter.get();
        if (a == null) {
            Runnable n = create.get();
            if (syscallAborter.compareAndSet(null, n)) {
                a = n;
                if (terminated) {
                    n.run();
                }
            } else {
                a = syscallAborter.get();
            }
        }
        return a;
    }

    private final java.util.concurrent.atomic.AtomicReference<Runnable> syscallAborter =
            new java.util.concurrent.atomic.AtomicReference<>();

    /** Whether the goroutine threads are polyglot threads of a context ({@link #bindContext}). */
    public boolean inContext() {
        return inContext;
    }

    /** The processors and run queues (tests). */
    Procs procs() {
        return procs;
    }

    /**
     * Scheduling counters, racy totals: {@code dispatches} (goroutines started on a P),
     * {@code steals} (taken from another P's ring), {@code globalPuts} (global-queue entries) and
     * {@code spinners} (carriers woken to look for work). For A/B measurements and tests.
     */
    public String schedStats() {
        return procs.stats();
    }

    // ================= goroutine side =================

    /**
     * Whether {@code h}, the calling goroutine, is pinned: in a pin section (it holds {@link
     * PinLock}) or with preemption off — gc's {@code m.locks != 0}, under which no yield or
     * preemption deschedules a goroutine (semrelease1's handoff yield checks it). A yield there
     * would hold the lock across the wait: in thread mode the goroutines that block on it keep
     * every P and the holder never gets one back (BUG-0270); in carrier mode the lock belongs to
     * the carrier thread, so the next goroutine there would re-enter it. Pin sections are short
     * and never park, so a deferred yield happens at the first poll after the section.
     */
    private static boolean pinned(GoroutineHandle h) {
        // In a foreign part (ADR-0026 §4) the P may be retaken at any moment: Go code reached
        // there without a callback (a view's hash function) must not yield a P it may not hold.
        return h.preemptOff > 0 || h.inForeign || PinLock.isHeldByCurrentThread();
    }

    /**
     * Quantum expiry or a voluntary yield (GG-SCHED-0007; gc goschedImpl): the goroutine goes to
     * the back of the global queue and its P runs something else. When nothing else could run
     * on this P — its runnext, ring and the global queue are empty and the P is still usable —
     * the goroutine keeps the P with a fresh slice: gc would schedule it again at once.
     * A pinned goroutine never yields (BUG-0270): its slice stays spent, so the first poll
     * after the section yields.
     */
    void quantumPark(GoroutineHandle h) {
        if (pinned(h)) {
            return;
        }
        P p = h.p;
        if (p != null && p.runnext == null && p.localSize() == 0 && procs.globalEmpty()
                && p.id < procs.cap()) {
            p.sliceDeadlineNanos = h.quantumDeadlineNanos = System.nanoTime() + quantumNanos;
            return;
        }
        h.parks++;
        JfrEvents.notePark(h, ParkReason.QUANTUM);
        if (carriers != null) {
            carriers.yield(h);
        } else {
            boundYield(h);
        }
        if (terminated) {
            throw TERMINATED;
        }
        JfrEvents.parkResumed(h);
    }

    /**
     * Voluntary yield ({@code runtime.Gosched}): as quantum expiry.
     */
    public void yieldCurrent() {
        GoroutineHandle h = requireHandle();
        quantumPark(h);
    }

    /**
     * gc's {@code timeSleep}: parks the calling goroutine on a sleep timer; {@code ns <= 0}
     * returns at once.
     */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public void sleep(long ns) {
        if (ns <= 0) {
            return;
        }
        long deadline = System.nanoTime() + ns;
        if (deadline < 0) {
            deadline = Long.MAX_VALUE;
        }
        // Registered before the park: an early fire's unpark leaves the permit.
        timerHeap.addSleep(deadline, currentGoroutine());
        parkCurrent(null, ParkReason.TIMER, "sleep");
    }

    /**
     * Park the current goroutine until {@link #unpark(GoroutineHandle)}. {@code onWake} runs on
     * the goroutine itself right after it resumes (before {@code parkCurrent} returns).
     *
     * <p>The contract (gc gopark/goready; GG-WAKE-0004): the caller first registers its wait
     * where exactly one waker will find it (a channel's waiter queue, a semaphore root, the
     * timer heap, the netpoller), then parks; the waker removes the registration and unparks
     * exactly once. An unpark that comes between the registration and the park leaves a permit,
     * and the park returns at once: no wakeup (and no wake action) is lost. A park never returns
     * spuriously: it returns because of its own wait's one unpark, or it throws when the
     * scheduler is torn down. {@link #unpark} enforces the "exactly once" side: a second unpark
     * while the first one's permit is still pending is a runtime bug and fails fast.
     */
    public void parkCurrent(Runnable onWake) {
        parkCurrent(onWake, ParkReason.UNKNOWN);
    }

    /**
     * Park the current goroutine, with a JFR park reason. See {@link #parkCurrent(Runnable)} for
     * the protocol; {@code reason} is recorded on the handle for the {@code
     * graalgo.GoroutinePark} event committed on resume.
     */
    public void parkCurrent(Runnable onWake, ParkReason reason) {
        parkCurrent(onWake, reason, defaultWaitReason(reason));
    }

    /**
     * Park with gc's wait-reason string ({@code runtime/runtime2.go}
     * {@code waitReasonStrings}: {@code "chan receive"},
     * {@code "sync.Mutex.Lock"}, ...), rendered in the
     * {@code goroutine N [reason]:} header of a deadlock dump.
     *
     * <p>{@link ParkReason#NETPOLL} parks are woken by the netpoller's
     * thread, not by a goroutine: they mark the goroutine
     * externally wakeable, so they never count toward deadlock.
     */
    public void parkCurrent(Runnable onWake, ParkReason reason, String waitReason) {
        GoroutineHandle h = requireHandle();
        if (h.inIo || h.inForeign) {
            throw new IllegalStateException("graalgo.sched: park in "
                    + (h.inIo ? "blocking I/O (between ioEnter and ioExit)" : "a foreign call (outside a callback)"));
        }
        h.parks++;
        JfrEvents.notePark(h, reason);
        h.wakeAction = onWake;
        h.waitReason = waitReason;
        h.externalWake = reason == ParkReason.NETPOLL;
        if (carriers != null) {
            carriers.park(h);
        } else {
            boundPark(h);
        }
        if (terminated) {
            // terminate() wakes every goroutine to unwind it: this was no wake of the caller's.
            throw TERMINATED;
        }
        h.waitReason = null;
        h.externalWake = false;
        Runnable action = h.wakeAction;
        h.wakeAction = null;
        if (action != null) {
            action.run();
        }
        JfrEvents.parkResumed(h);
    }

    /** gc wait reason for a park that did not name one explicitly. */
    static String defaultWaitReason(ParkReason reason) {
        return switch (reason) {
            case CHANNEL -> "chan receive";
            case SELECT -> "select";
            case TIMER -> "sleep";
            case NETPOLL, IO -> "IO wait";
            default -> "semacquire";
        };
    }

    /**
     * Wake a parked goroutine (gc {@code ready}): leaves its permit and, if it is parked,
     * enqueues it — on the waking goroutine's P as {@code runnext} (it runs next there when the
     * waker parks, inheriting the slice: ADR-0016's direct handoff), or, from a thread that is
     * not one of this scheduler's goroutines (timer heap, netpoller, cleaner, a test's thread),
     * on the global queue with an idle P woken. Safe to call before the target parks; called
     * exactly once per registered wait ({@link #parkCurrent(Runnable)}'s contract).
     */
    public void unpark(GoroutineHandle g) {
        GoroutineHandle.Wake wake = g.offerAndClaim(GoroutineHandle.NO_PAUSE);
        if (wake == GoroutineHandle.Wake.TWICE) {
            if (terminated) {
                return; // terminate() wakes every goroutine, whatever it waits for
            }
            throw new AssertionError("graalgo.sched: goroutine " + g.id
                    + " unparked twice for one wait (the first wake's permit is still pending)");
        }
        if (wake == GoroutineHandle.Wake.LEFT) {
            // The goroutine is not parked yet: it sees the permit at its park (or its carrier
            // does, after the yield). Or its parker's re-check claimed the wake first.
            return;
        }
        GoroutineHandle w = currentHandle.get();
        // Not the P of a goroutine in a foreign call: the monitor may have retaken it (a view's Go
        // runtime work there goes through the global queue).
        P p = w == null || w.inForeign ? null : w.p;
        if (p != null) {
            procs.ready(p, g, HANDOFF);
            if (HANDOFF) {
                // The deferred wake is flushed by the waker's own poll once the handoff window
                // has passed; that thread may have done its full poll of this tick already, so
                // its next poll is made full (the window is ~20 µs, the tick up to 1 ms).
                graalgo.safepoint.Safepoint.forceFullPoll(w.pollSlot);
            }
        } else {
            procs.putGlobal(g);
            procs.wakep();
        }
    }

    /**
     * How long a goroutine may keep a deferred wake ({@link P#runnext}) while it keeps running:
     * its polls stay full meanwhile, and the first one past this window moves the wake to the
     * P's ring, where an idle P can steal it. gc protects a P's runnext from stealing for ~3 µs
     * for the same reason (the waker usually blocks within nanoseconds — a channel ping-pong, a
     * request/response); the window is wider here because the poll, not a timer, closes it. It
     * only delays the woken goroutine, never the waker, and only while the waker runs on.
     */
    static final long HANDOFF_WINDOW_NANOS = 20_000L;

    /**
     * Direct handoff on/off ({@code -Dgraalgo.sched.handoff=false} turns it off: a wake by a
     * goroutine goes to its P's ring, stealable, instead of {@code runnext}). For A/B
     * measurement on one build (performance.md) and as a diagnostic switch; on by default.
     */
    static final boolean HANDOFF = !"false".equals(System.getProperty("graalgo.sched.handoff"));

    /**
     * The calling goroutine's handle. Fail-fast when the current thread
     * is not a scheduler goroutine (a loud error beats silently running
     * unscheduled).
     */
    public GoroutineHandle currentGoroutine() {
        return requireHandle();
    }

    /**
     * Starts a section in which the calling goroutine is not preempted (gc's {@code acquirem}:
     * a goroutine holding a runtime lock runs with preemption off). For runtime code that holds
     * a Java monitor across guest code: in carrier mode a quantum park is a continuation yield,
     * and the JDK freezes a continuation together with the monitors it holds, so every carrier
     * that then contends for the monitor blocks (BLOCKED, not parked: it is never given back)
     * while the frozen owner waits for one of them to run it again — BUG-0054. The section's
     * code must not park in any other way; the deferred quantum park happens at the first poll
     * after {@link #enablePreemption} (the deadline stays expired). No-op off goroutines.
     */
    public void disablePreemption() {
        GoroutineHandle h = currentHandle.get();
        if (h != null) {
            h.preemptOff++;
        }
    }

    /** Ends a {@link #disablePreemption} section. */
    public void enablePreemption() {
        GoroutineHandle h = currentHandle.get();
        if (h != null) {
            h.preemptOff--;
        }
    }

    /**
     * Quantum check for the calling thread. No handle (not a scheduler
     * vthread) &rarr; no-op, so scheduler-less Phase-1 runs are
     * unaffected even with the replacement Safepoint on the classpath.
     */
    public void pollCurrentThread() {
        pollIfGoroutine();
    }

    /**
     * {@link #pollCurrentThread}; null when the caller is not one of this
     * scheduler's goroutines, else its handle.
     */
    private GoroutineHandle pollIfGoroutine() {
        GoroutineHandle h = currentHandle.get();
        if (h == null) {
            return null;
        }
        if (pinned(h)) {
            return h;
        }
        if (exiting) {
            if (h == fatalOwner) {
                // The fatal reporter prints with the world stopped (Go
                // Error()/String() already ran, world running, before it
                // claimed the report): it must never quantum-park (nothing
                // is scheduled any more), so it runs to completion.
                return h;
            }
            // Process exit in progress (main returned, os.Exit, fatal
            // panic/deadlock): freeze this goroutine at its safepoint so
            // it produces no further output while the launcher exits
            // (gc: exit/fatalpanic stop the world first). After the pin
            // check, so a frozen goroutine never holds PinLock (the
            // reporter's fmt calls pin sync.Pool).
            freezeForExit();
        }
        P p = h.p;
        long now = System.nanoTime();
        if (p != null && p.runnext != null && now - p.runnextSinceNanos >= HANDOFF_WINDOW_NANOS) {
            // The waker kept running past the handoff window: the deferred wake becomes
            // stealable (it may run elsewhere now).
            procs.flushRunnext(p);
        }
        if (now >= h.quantumDeadlineNanos || (p != null && p.id >= procs.cap())) {
            // Slice spent, or GOMAXPROCS retired this P: yield it.
            quantumPark(h);
        }
        return h;
    }

    // ================= bound waits (thread mode; unmountable parks in carrier mode) =========

    /**
     * A park of a goroutine that waits on its own thread (gc's {@code stopm} with a goroutine
     * attached): published as {@link GoroutineHandle#WAITING} with its permit re-read, then its P
     * is handed on ({@link Procs#schedule}) and it waits until an unpark enqueued it and a P was
     * granted to it. Its status is {@code PARKING} (carrier mode) or {@code RUNNING} on entry.
     */
    void boundPark(GoroutineHandle h) {
        markBound(h);
        if (h.publishAndClaim(GoroutineHandle.RUNNING, GoroutineHandle.NO_PAUSE)) {
            // Woken before it let go of its P: it keeps it.
            unbind(h);
            return;
        }
        // Not woken yet, or a waker already claimed the wake and enqueued it: it waits for a P.
        procs.schedule(detachP(h));
        attachP(h, awaitGrant(h));
    }

    /**
     * A yield of a goroutine that waits on its own thread: queued on the global queue, its P
     * handed on (possibly back to itself), an idle P woken for the queue (gc goschedImpl:
     * globrunqput, then wakep), and it waits for a P.
     */
    void boundYield(GoroutineHandle h) {
        markBound(h);
        h.setStatus(GoroutineHandle.RUNNABLE);
        procs.putGlobal(h);
        procs.schedule(detachP(h));
        procs.wakep();
        attachP(h, awaitGrant(h));
    }

    /** {@code h}, on the calling thread, waits for a P on this thread. */
    private void markBound(GoroutineHandle h) {
        h.boundThread = Thread.currentThread();
        h.bound = true;
        if (carriers != null) {
            carriers.beginBlocking();
        }
    }

    /** Ends {@link #markBound} once the goroutine holds a P again (thread mode stays bound). */
    private void unbind(GoroutineHandle h) {
        if (carriers != null) {
            carriers.endBlocking();
            h.bound = false;
        }
    }

    /** Takes the calling goroutine's P away from it (and its carrier); returns it. */
    private P detachP(GoroutineHandle h) {
        P p = h.p;
        h.p = null;
        if (carriers != null) {
            h.carrier.p = null;
        }
        if (p == null) {
            throw new AssertionError("graalgo.sched: goroutine " + h.id + " holds no P");
        }
        return p;
    }

    /** The calling goroutine (and its carrier) now hold {@code p}; it is running again. */
    private void attachP(GoroutineHandle h, P p) {
        h.p = p;
        if (carriers != null) {
            h.carrier.p = p;
        }
        if (h.bound) {
            unbind(h);
        }
        h.setStatus(GoroutineHandle.RUNNING);
    }

    /**
     * Waits until a P is granted to the bound goroutine {@code h} ({@link Procs#grant}); throws
     * {@link GoroutineTerminated} once the scheduler is torn down. Truffle-blocked inside a
     * context (playbook §10), the grant re-read right before each park (BUG-0191). A wait that
     * ends without a P (teardown, or an exception a thread-local action throws: cancellation)
     * abandons the grant first, so no P is handed to a goroutine that is gone.
     */
    private P awaitGrant(GoroutineHandle h) {
        for (;;) {
            if (terminated) {
                abandonGrant(h);
                throw TERMINATED;
            }
            P p = h.takeGrant();
            if (p != null) {
                return p;
            }
            if (!inContext) {
                LockSupport.park(this);
                continue;
            }
            try {
                TruffleSafepoint.setBlockedThreadInterruptible(null, grantPark, h);
            } catch (RuntimeException | Error e) {
                abandonGrant(h);
                throw e;
            }
        }
    }

    /**
     * The bound goroutine {@code h} stops waiting for a P: no grant is accepted any more, and a P
     * granted meanwhile is handed on. Ends the wait's blocked-carrier count; {@code h} stays
     * {@code bound}, so a queue that still holds it offers it a grant (refused), never runs it.
     */
    private void abandonGrant(GoroutineHandle h) {
        P p = h.abandonGrant();
        if (p != null) {
            procs.schedule(p);
        }
        if (carriers != null) {
            carriers.endBlocking();
        }
    }

    /** {@link #awaitGrant}'s Truffle-blocked park. */
    final TruffleSafepoint.Interruptible<GoroutineHandle> grantPark =
            Carriers.interruptiblePark(h -> terminated || h.hasGrant());

    /** Carrier mount: the goroutine's thread-local view (Carriers#mount). */
    void mountLocals(GoroutineHandle h) {
        currentHandle.set(h);
        GOROUTINE_SCHEDULER.set(this);
    }

    /** Carrier unmount. */
    void unmountLocals() {
        currentHandle.set(null);
        GOROUTINE_SCHEDULER.set(null);
    }

    private GoroutineHandle requireHandle() {
        GoroutineHandle h = currentHandle.get();
        if (h == null) {
            throw new IllegalStateException(
                    "graalgo.sched: current thread is not a scheduler goroutine");
        }
        return h;
    }

    // ================= spawn =================

    /**
     * Spawns a goroutine running {@code body}: runnable at once, at the tail of the spawning
     * goroutine's P's ring (the global queue when the caller is not a goroutine of this
     * scheduler), and an idle P is woken for it. Returns the handle (for tests and wakeups).
     *
     * <p>Failure discipline (Go parity): an uncaught Go panic in
     * <em>any</em> goroutine is recorded and printed (the launcher exits
     * 2); {@code Goexit} kills just that goroutine; internal
     * {@code RuntimeException}s and stack overflows are recorded loudly
     * (the launcher exits 1).
     */
    public GoroutineHandle spawn(Runnable body) {
        return spawn(body, false, false);
    }

    /**
     * Spawns the program's main goroutine: when its body returns, the
     * process exits 0 (gc: {@code main} returning calls {@code exit(0)}
     * without waiting for other goroutines); if it calls
     * {@code runtime.Goexit}, the program continues until the remaining
     * goroutines finish or deadlock (gc {@code checkdead}).
     */
    public GoroutineHandle spawnMain(Runnable body) {
        return spawn(body, true, false);
    }

    /**
     * Spawns a runtime-internal goroutine (gc {@code isSystemGoroutine}):
     * it never appears in deadlock dumps and does not keep a deadlock
     * from being reported.
     */
    public GoroutineHandle spawnSystem(Runnable body) {
        return spawn(body, false, true);
    }

    private GoroutineHandle spawn(Runnable body, boolean main, boolean system) {
        GoroutineHandle h = new GoroutineHandle(goroutineIds.getAndIncrement());
        h.isMain = main;
        h.system = system;
        if (main) {
            // Deadlock detection is a property of a Go PROGRAM (gc
            // checkdead): armed only once a main goroutine exists, so
            // embedders and unit tests that drive goroutines from outside
            // (unparking them from a platform thread) never trip it.
            mainSpawned = true;
            startCheckdeadThread();
        }
        Runnable run = () -> {
            if (carriers == null) {
                currentHandle.set(h);
                GOROUTINE_SCHEDULER.set(this);
                h.thread = Thread.currentThread();
                h.pollSlot = threadSlots == null ? null : threadSlots.get();
            }
            GoroutineState prev = GoroutineState.install(new GoroutineState());
            try {
                if (carriers == null) {
                    // Thread mode: the goroutine's thread waits for its first P.
                    attachP(h, awaitGrant(h));
                }
                // P2-M6: the first dispatch is not a park (no reason was noted, so
                // parkResumed emits nothing); the goroutine genuinely starts here.
                h.startNanos = System.nanoTime();
                JfrEvents.goroutineStart(h);
                body.run();
                if (h.isMain) {
                    // gc: main returning exits the process with status 0,
                    // abandoning every other goroutine (runtime.main).
                    mainReturned();
                }
            } catch (GoroutineTerminated gt) {
                // Torn down by terminate(): the program is over.
            } catch (graalgo.runtime.PanicException pe) {
                try {
                    recordPanic(pe);
                } catch (GoroutineTerminated gt) {
                    // Torn down while rendering the report.
                }
            } catch (graalgo.runtime.Goexit g) {
                // Goexit: this goroutine just dies. For main, the program
                // keeps running until the other goroutines finish or
                // block (gc: "no goroutines (main called
                // runtime.Goexit) - deadlock!" via checkdead).
                if (h.isMain) {
                    mainGoexited = true;
                }
            } catch (StackExhausted | StackOverflowError e) {
                recordStackOverflow(h, e);
            } catch (NoClassDefFoundError | ExceptionInInitializerError e) {
                if (isStackOverflowCascade(e)) {
                    recordStackOverflow(h, e);
                } else {
                    recordCrash("internal error", e);
                }
            } catch (RuntimeException | Error e) {
                if (!endedByHost(e)) {
                    // Any other exception or JVM error (AssertionError, OutOfMemoryError, ...):
                    // the program can no longer be trusted — loud exit, never a silently dead
                    // goroutine and a hung process.
                    recordCrash("internal error", e);
                }
            } finally {
                // Unwound by a teardown from inside a pin section (no deferred procUnpin ran):
                // the lock belongs to this thread and must not outlive the goroutine.
                PinLock.releaseAllHeldByCurrentThread();
                if (h.inIo) {
                    // The body ended inside ioEnter…ioExit: a blocking call cancelled by the
                    // teardown (ADR-0019), or an unpaired ioEnter — a runtime bug, loud.
                    if (!terminated && !exiting) {
                        recordCrash("internal error", new IllegalStateException(
                                "graalgo.sched: goroutine " + h.id + " exited while in blocking I/O"));
                    }
                    ioAbandon();
                }
                if (h.foreignDepth != 0) {
                    // Every bracket ends or abandons itself (try/finally): one still open is a
                    // runtime bug.
                    if (!terminated && !exiting) {
                        recordCrash("internal error", new IllegalStateException(
                                "graalgo.sched: goroutine " + h.id + " exited inside a foreign call"));
                    }
                    while (h.foreignDepth != 0) {
                        abandonForeign();
                    }
                }
                // P2-M6: every start gets an end.
                JfrEvents.goroutineEnd(h, System.nanoTime() - h.startNanos);
                GoroutineState.install(prev);
                if (carriers == null) {
                    currentHandle.remove();
                    GOROUTINE_SCHEDULER.remove();
                }
                if (!h.system) {
                    liveUser.decrementAndGet();
                }
                synchronized (quiescenceLock) {
                    unlinkLive(h);
                    if (liveGoroutines.decrementAndGet() == 0) {
                        quiescenceLock.notifyAll();
                    }
                }
                if (carriers == null) {
                    // Thread mode: the thread ends and hands its P on (carrier mode: the carrier
                    // keeps it and runs the next goroutine).
                    h.setStatus(GoroutineHandle.DEAD);
                    if (h.p != null) {
                        procs.schedule(detachP(h));
                    }
                }
            }
        };
        Thread thread = null;
        if (carriers != null) {
            // A continuation: no thread is created, so the cost does not grow with the live
            // goroutine count.
            carriers.prepare(h, run);
        } else {
            thread = goroutineThreads.apply(run);
            thread.setName("goroutine-" + h.id);
            h.thread = thread;
            // Thread mode: every goroutine waits for its P on its own thread.
            h.boundThread = thread;
            h.bound = true;
        }
        synchronized (quiescenceLock) {
            if (terminated) {
                // terminate takes what it unwinds and joins under this lock after setting
                // terminated: a goroutine added later would never be unwound (BUG-0056)
                // nor joined, and its thread could outlive the context
                // (BUG-0225). Refused instead: the spawner unwinds as at its next park.
                throw TERMINATED;
            }
            if (carriers == null) {
                // Started before it is counted: a start that throws leaves nothing to undo.
                // The thread waits in awaitGrant until a P is granted to it.
                startThread(thread);
            }
            linkLive(h);
            liveGoroutines.incrementAndGet();
            if (!system) {
                liveUser.incrementAndGet();
            }
        }
        GoroutineHandle w = currentHandle.get();
        // Not the P of a goroutine in a foreign call: the monitor may have retaken it (a view's Go
        // runtime work there goes through the global queue).
        P p = w == null || w.inForeign ? null : w.p;
        if (p != null) {
            procs.putLocal(p, h);
        } else {
            procs.putGlobal(h);
        }
        procs.wakep();
        return h;
    }

    /** Adds {@code h} to {@link #liveList}; quiescenceLock held. */
    private void linkLive(GoroutineHandle h) {
        GoroutineHandle head = liveList;
        h.liveNext = head;
        if (head != null) {
            head.livePrev = h;
        }
        liveList = h;
    }

    /** Removes {@code h} from {@link #liveList}; quiescenceLock held. */
    private void unlinkLive(GoroutineHandle h) {
        GoroutineHandle prev = h.livePrev;
        GoroutineHandle next = h.liveNext;
        if (prev != null) {
            prev.liveNext = next;
        } else {
            liveList = next;
        }
        if (next != null) {
            next.livePrev = prev;
        }
        h.livePrev = null;
        h.liveNext = null;
    }

    private final AtomicInteger panicCount = new AtomicInteger();
    private final AtomicInteger crashCount = new AtomicInteger();

    /**
     * An uncaught panic of the runtime itself (a Java body: the program's own panics are
     * reported by its front end, {@link graalgo.go.runtime.GoProcess}) is fatal to the whole
     * process, in any goroutine: gc's panic line, the goroutine header, exit status 2. Other
     * goroutines are frozen, never awaited.
     */
    private void recordPanic(graalgo.runtime.PanicException pe) {
        panicCount.incrementAndGet();
        if (!claimFatalReport()) {
            return; // exit/another fatal won: nothing prints
        }
        graalgo.runtime.GoErrorValue value = pe.value();
        StringBuilder sb = new StringBuilder("panic: ").append(value.errorString()).append('\n');
        if (value.signalSegv()) {
            sb.append("[signal SIGSEGV: segmentation violation code=0x1 addr=0x0 pc=0x0]\n");
        }
        GoroutineHandle h = currentHandle.get();
        sb.append("\ngoroutine ").append(h != null ? h.id : 1).append(" [running]:\n");
        report("", sb.toString());
        requestExit(2);
    }

    /** No {@link #setCrashFd crash descriptor}: {@code ^uintptr(0)} to {@code runtime/debug}. */
    public static final int NO_CRASH_FD = -1;

    /** Written under {@link #lifecycleLock} until a report is claimed; then the reporter's. */
    private volatile int crashFd = NO_CRASH_FD;

    /**
     * {@code runtime/debug.SetCrashOutput}: fatal reports are copied to {@code fd} too. Returns
     * the previous descriptor, which the caller closes. As in gc, a claimed report keeps its
     * descriptor: nothing changes and there is nothing to close.
     */
    public int setCrashFd(int fd) {
        synchronized (lifecycleLock) {
            if (fatal.get()) {
                return NO_CRASH_FD;
            }
            int old = crashFd;
            crashFd = fd;
            if (fd != NO_CRASH_FD) {
                // Loads the writer now (ProcessStdio.write), not in the middle of a crash.
                ProcessStdio.write(fd, new byte[0]);
            }
            return old;
        }
    }

    /**
     * Teardown: the descriptor is the runtime's own, which gc's process exit would close. A
     * claimed report owns it ({@link #copyToCrashOutput}): closed under the reporter, the number
     * could be another context's file by the time of the write.
     */
    private void closeUnclaimedCrashFd() {
        synchronized (lifecycleLock) {
            if (!fatal.get()) {
                closeCrashFd();
            }
        }
    }

    private void closeCrashFd() {
        int fd = crashFd;
        crashFd = NO_CRASH_FD;
        if (fd == NO_CRASH_FD) {
            return;
        }
        try {
            ProcessStdio.close(fd);
        } catch (IOException | RuntimeException | Error lost) {
            // The program closed the number itself, or a dying one has no memory or stack left
            // to close it with; a reporter still has to exit.
        }
    }

    /**
     * Copies {@code body}, already on standard error, to the crash descriptor and closes it: the
     * {@link #claimFatalReport claimant} calls this once, as the end of its report. As gc, the
     * copy starts where the runtime starts dying: a whole panic or signal report, but not the
     * {@code fatal error:} lines of a throw, which callers therefore leave out.
     */
    public void copyToCrashOutput(String body) {
        assert fatal.get() : "no fatal report was claimed";
        int fd = crashFd;
        if (fd != NO_CRASH_FD) {
            ProcessStdio.write(fd, body.getBytes(StandardCharsets.UTF_8));
            closeCrashFd();
        }
    }

    /** One of the scheduler's own fatal reports; see {@link #copyToCrashOutput} for the parts. */
    private void report(String head, String body) {
        System.out.flush();
        System.err.print(head);
        System.err.print(body);
        System.err.flush();
        copyToCrashOutput(body);
    }

    /**
     * The front end starts rendering an uncaught panic's report, which runs program code
     * ({@code Error()}/{@code String()}, gc {@code preprintpanics}) with the world running: until
     * {@link #endPanicReport}, a returning main yields to it ({@link #mainReturned}, gc
     * {@code runningPanicDefers}). Request the exit before ending the report.
     */
    public void beginPanicReport() {
        synchronized (lifecycleLock) {
            panicsRendering++;
        }
    }

    /** Ends {@link #beginPanicReport}. */
    public void endPanicReport() {
        synchronized (lifecycleLock) {
            panicsRendering--;
        }
    }

    /**
     * The runtime's own machinery, not the program's code, failed with {@code t}:
     * {@code service} names it (a timer's fire, a carrier start, an idle carrier's park). While
     * the program is {@link #ending} such a failure is expected (a closing context refuses new
     * carriers) and dropped. Otherwise it is recorded as a goroutine's internal error is:
     * counted, and, if it wins the one fatal report, printed with its stack (or named as fd
     * exhaustion) before exit 1. This only reports: the calling thread goes on as its caller
     * decides. A goroutine can be that caller (a {@code go} statement starting a carrier);
     * having claimed the report, it is not frozen with the others.
     */
    public void reportServiceFailure(String service, Throwable t) {
        if (ending()) {
            return;
        }
        recordCrash("internal error (" + service + ")", t);
    }

    private void recordCrash(String what, Throwable t) {
        crashCount.incrementAndGet();
        if (!claimFatalReport()) {
            return;
        }
        // M10 (self-attack D3): a class-loading failure while fds are
        // exhausted is resource exhaustion, not a logic bug. The JVM loads
        // node classes lazily; a guest that consumed every fd breaks that
        // load, surfacing as NoClassDefFoundError. Reporting "internal
        // error" would send operators hunting a phantom graalgo bug —
        // name the resource instead.
        if (isClassLoadingFailure(t) && fdExhausted()) {
            report("", "graalgo: fatal fd exhaustion in goroutine: " + t + " (too many open files)\n");
        } else {
            // An internal error is a graalgo bug: its stack is the only evidence a report has.
            StringWriter trace = new StringWriter();
            t.printStackTrace(new PrintWriter(trace));
            report("", "graalgo: fatal " + what + " in goroutine: " + t + "\n" + trace);
        }
        requestExit(1);
    }

    /** The JVM exists to run one program ({@link #ownProcess}). */
    private static final java.util.concurrent.atomic.AtomicBoolean PROCESS_OWNED =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * The launcher's declaration that this JVM runs one program and ends with it: a fatal stack
     * overflow then halts at once, as gc does, instead of unwinding the stack first.
     */
    public static void ownProcess() {
        PROCESS_OWNED.set(true);
    }

    /**
     * The calling goroutine reached its stack bound: never returns in a process of its own;
     * otherwise returns what the caller throws to unwind the goroutine to its report. (Unwinding
     * a deep compiled stack deoptimizes it frame by frame: some 20 µs a call.)
     */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public static StackExhausted stackExhausted() {
        SchedulerCore s = installed;
        if (PROCESS_OWNED.get() && s != null) {
            s.recordStackOverflow(s.currentHandle.get(), StackExhausted.INSTANCE);
        }
        return StackExhausted.INSTANCE;
    }

    /**
     * gc's fatal report of a goroutine whose stack outgrew its limit: no deferred call runs (the
     * host error passes every Go handler), exit status 2. A thread stack that ran out first (the
     * JVM's error: a bound estimated short, thread mode) is named before it.
     */
    /**
     * The calling goroutine's Go frames outgrew its stack inside a callback (ADR-0026 §4): Go's
     * fatal stack overflow, reported now, before the error crosses foreign frames that may catch
     * it.
     */
    public void reportStackOverflow(Throwable end) {
        recordStackOverflow(currentHandle.get(), end);
    }

    private void recordStackOverflow(GoroutineHandle h, Throwable end) {
        crashCount.incrementAndGet();
        if (!claimFatalReport()) {
            return;
        }
        String cause = end instanceof StackExhausted ? ""
                : "graalgo: the thread's stack ran out below the goroutine's bound: " + end + "\n";
        report(cause + "runtime: goroutine stack exceeds " + GOROUTINE_STACK_BYTES + "-byte limit\n"
                + "fatal error: stack overflow\n", "\ngoroutine " + (h != null ? h.id : 1) + " [running]:\n");
        if (PROCESS_OWNED.get()) {
            ProcessHalt.halt(2);
        }
        requestExit(2);
    }

    // ================= process lifecycle =================

    private final java.util.concurrent.CompletableFuture<Integer> exitCode =
            new java.util.concurrent.CompletableFuture<>();
    /** Set once the process is exiting: admissions stop, safepoints freeze. */
    private volatile boolean exiting;
    /**
     * Exit epoch for the strided {@code Safepoint.poll()} fast path (one
     * static volatile read per poll): bumped whenever ANY scheduler begins
     * process exit. A poll skips the full quantum check for up to
     * {@code STRIDE - 1} polls only while the epoch equals the one its
     * thread saw at its last full poll, so a pending exit freezes a
     * running goroutine at its very next safepoint (no extra output after
     * exit/fatal begins) — whichever scheduler it belongs to and whether
     * or not that scheduler is still installed. Pre-fix this was a flag
     * mirroring only the INSTALLED scheduler's {@link #exiting}, cleared
     * by {@link #install}: a goroutine whose scheduler exited and was then
     * uninstalled (a test harness, an embedder's finished context) ran up
     * to {@code STRIDE - 1} more polls (LifecycleTest
     * testExitFreezesAfterUninstall). Another scheduler's exit costs a
     * running program's threads one full poll each, never the slow path
     * for good; a thread whose own scheduler is exiting but whose poll
     * returned (pin section, fatal reporter) re-polls in full every time
     * ({@link #pollCurrentThreadStatic}'s result). Written under the class
     * lock, so concurrent exits never lose a bump.
     */
    private static volatile int exitEpoch;

    /** The current exit epoch (see the field). */
    public static int exitEpoch() {
        return exitEpoch;
    }

    /**
     * The poll epoch (WP-POLLCOST): the only shared word {@code Safepoint.poll}
     * reads on its fast path. A poll takes the full quantum check
     * ({@link #pollCurrentThreadStatic}) only when the epoch differs from the one its thread saw
     * at its last full poll, so the fast path is one load and one compare — no store, no
     * per-poll countdown. The epoch moves (a) every {@link #pollTickNanos} on the
     * {@code graalgo-poll-ticker} daemon thread, so a running goroutine checks its quantum
     * deadline at its first poll after each tick: quantum expiry is noticed at most one tick
     * late (the tick is at most a quarter of the smallest quantum, GG-SCHED-0007); and (b) in
     * {@link #markExiting}, together with {@link #exitEpoch}, so a pending exit still freezes a
     * running goroutine at its very next poll (in a strip-mined loop, at its strip's end:
     * {@code Ctl.Repeat}). Volatile so that a compiled loop re-reads it on
     * every back-edge (a plain read could be hoisted out of a loop whose full-poll branch was
     * never taken) and so a tick is seen promptly; on x86 the read is a plain load.
     */
    private static volatile int pollEpoch;

    /** The current poll epoch (see the field). */
    public static int pollEpoch() {
        return pollEpoch;
    }

    /** The upper bound of the poll tick: 1 ms. */
    static final long MAX_POLL_TICK_NANOS = 1_000_000L;
    /** The lower bound of the poll tick: 50 µs. */
    static final long MIN_POLL_TICK_NANOS = 50_000L;
    /** The tick period: a quarter of the smallest quantum seen, clamped (guarded by the class). */
    private static long pollTickNanos = MAX_POLL_TICK_NANOS;
    private static Thread pollTicker;

    /** The current tick period, nanoseconds. */
    public static synchronized long pollTickNanos() {
        return pollTickNanos;
    }

    /**
     * Starts the poll ticker on first use and shortens its period to a quarter of
     * {@code quantumNanos} (clamped to [{@link #MIN_POLL_TICK_NANOS}, {@link
     * #MAX_POLL_TICK_NANOS}]) when that is shorter. The ticker is a daemon platform thread
     * that lives as long as the JVM: one wake-up per tick (≈1,000/s at the default quantum)
     * whether or not goroutines run, which is the price of a store-free poll.
     */
    private static synchronized void startPollTicker(long quantumNanos) {
        long tick = Math.max(MIN_POLL_TICK_NANOS, Math.min(MAX_POLL_TICK_NANOS, quantumNanos / 4));
        if (tick < pollTickNanos) {
            pollTickNanos = tick;
        }
        if (pollTicker != null) {
            return;
        }
        pollTicker = Thread.ofPlatform().daemon(true).name("graalgo-poll-ticker").unstarted(() -> {
            while (true) {
                java.util.concurrent.locks.LockSupport.parkNanos(pollTickNanos());
                bumpPollEpoch();
            }
        });
        pollTicker.start();
    }

    private static synchronized void bumpPollEpoch() {
        pollEpoch++;
    }

    /**
     * Sets {@link #exiting}, then bumps the fast-path {@link #exitEpoch} —
     * once per scheduler: later calls (teardown of an exited scheduler)
     * leave the epoch, and so every other thread's fast path, alone.
     */
    private void markExiting() {
        if (exiting) {
            return;
        }
        synchronized (SchedulerCore.class) {
            if (!exiting) {
                exiting = true;
                exitEpoch++;
                pollEpoch++;
            }
        }
    }
    /** First fatal reporter wins the right to print (gc: one fatal trace). */
    private final java.util.concurrent.atomic.AtomicBoolean fatal =
            new java.util.concurrent.atomic.AtomicBoolean();
    /** The goroutine printing the fatal report (exempt from the freeze). */
    private volatile GoroutineHandle fatalOwner;
    /**
     * Guards the exit decision: {@link #exiting}, the fatal claim and
     * {@link #panicsRendering} change together under it, so a goroutine
     * panic and main returning (or os.Exit) agree on one outcome. A leaf
     * lock (taken with no scheduler lock held).
     */
    private final Object lifecycleLock = new Object();
    /**
     * Uncaught panics whose report is being rendered (gc
     * {@code runningPanicDefers} for the preprintpanics phase).
     */
    private int panicsRendering;
    /** Live non-system goroutines (gc checkdead's user goroutine count). */
    private final AtomicInteger liveUser = new AtomicInteger();
    /** A main goroutine was spawned: deadlock detection is armed. */
    private volatile boolean mainSpawned;

    /** Main goroutine called runtime.Goexit. */
    private volatile boolean mainGoexited;

    /**
     * Asks for the deadlock check (the timer heap calls this when its last timer retires, so a
     * deadlock that a pending timer was masking gets reported). Never blocks and takes no lock:
     * callers may hold theirs.
     */
    public void pokeScheduler() {
        requestCheckdead();
    }

    /** The deadlock watcher ({@link #checkdead}), started with the main goroutine. */
    private volatile Thread checkdeadThread;
    private volatile boolean checkdeadRequested;
    private volatile boolean checkdeadStopped;

    /**
     * Asks the watcher to run {@link #checkdead} (the last held P went idle, or the timer heap
     * emptied). The check runs on its own thread so that it never takes the timer heap's lock or
     * prints while the requesting thread holds a lock of its own. Nothing to do before a main
     * goroutine exists or once the process exits.
     */
    void requestCheckdead() {
        if (!mainSpawned || exiting) {
            return;
        }
        checkdeadRequested = true;
        Thread t = checkdeadThread;
        if (t != null) {
            LockSupport.unpark(t);
        }
    }

    private synchronized void startCheckdeadThread() {
        if (checkdeadThread == null && !checkdeadStopped) {
            Thread t = Thread.ofPlatform().daemon(true).name("graalgo-checkdead").unstarted(() -> {
                while (!checkdeadStopped) {
                    if (!checkdeadRequested) {
                        LockSupport.park(this);
                        continue;
                    }
                    checkdeadRequested = false;
                    checkdead();
                }
            });
            checkdeadThread = t;
            t.start();
        }
    }

    private void stopCheckdead() {
        Thread t;
        synchronized (this) {
            checkdeadStopped = true;
            t = checkdeadThread;
        }
        if (t != null) {
            LockSupport.unpark(t);
        }
    }

    /**
     * gc {@code checkdead}: when no P is held and no goroutine is queued, every live goroutine
     * is parked, in a system call or on the netpoller — and if every user goroutine is parked
     * on another goroutine and no timer can fire, none will ever run again: the deadlock is
     * reported (or, after main's Goexit, "no goroutines") and the process exits.
     *
     * <p>Race-freedom: the timer probe ({@link graalgo.runtime.TimerHeap#hasPending}) is
     * bracketed by two readings of the P-acquisition epoch with no P held. A goroutine that ran
     * in between (and might have armed a timer, or woken another) acquired a P and voids the
     * check — it requests a new one when its P goes idle. A timer firing in between wakes its
     * goroutine (RUNNABLE, queued) before it retires, so the second phase sees it.
     */
    void checkdead() {
        if (!mainSpawned || exiting || externalCallers) {
            return;
        }
        long epoch = procs.quiescentEpoch();
        if (epoch < 0) {
            return;
        }
        boolean timers = timerHeap.hasPending();
        if (timers && !mainGoexited) {
            return;
        }
        java.util.List<GoroutineHandle> parked = new java.util.ArrayList<>();
        synchronized (procs.lock) {
            if (!procs.stillQuiescentLocked(epoch)) {
                return;
            }
            synchronized (quiescenceLock) {
                for (GoroutineHandle h = liveList; h != null; h = h.liveNext) {
                    if (!h.parkedUnwoken() || h.externalWake) {
                        return; // in a system call, on the netpoller, or still in transit
                    }
                    parked.add(h);
                }
            }
        }
        onAllParked(parked, timers);
    }

    /** True once the main goroutine called runtime.Goexit. */
    boolean mainGoexited() {
        return mainGoexited;
    }

    /**
     * Claims the process's single fatal report for the calling goroutine and stops the world;
     * false if another report won or process exit already began (gc: the first of
     * exit/fatalpanic owns the process), and then nothing may print. The claimant prints and
     * calls {@link #requestExit}.
     */
    public boolean claimFatalReport() {
        synchronized (lifecycleLock) {
            if (exiting || !fatal.compareAndSet(false, true)) {
                return false;
            }
            // The reporting goroutine keeps running to print; everyone
            // else freezes at its next safepoint.
            fatalOwner = currentHandle.get();
            markExiting();
            return true;
        }
    }

    /**
     * Main returned (gc {@code runtime.main}): if another goroutine is
     * rendering a panic report, yield to it a bounded number of times
     * (gc: up to 1000 {@code Gosched} while {@code runningPanicDefers});
     * if a fatal report then owns the process, park forever (gc
     * {@code waitReasonPanicWait}) so the exit status is the report's 2,
     * never 0 with panic output; otherwise exit 0.
     */
    private void mainReturned() {
        for (int i = 0; i < 1000; i++) {
            synchronized (lifecycleLock) {
                if (panicsRendering == 0 || exiting) {
                    break;
                }
            }
            yieldCurrent();
        }
        synchronized (lifecycleLock) {
            if (!fatal.get()) {
                if (!exiting) {
                    naturalExit = true;
                }
                requestExit(0);
                return;
            }
        }
        freezeForExit();
    }

    /**
     * Requests process exit with {@code code} (main returned: 0; uncaught
     * panic / deadlock: 2; {@code os.Exit(n)}: n). The first request
     * wins; the launcher's {@link #awaitExit} returns it. Admissions stop
     * immediately and running goroutines freeze at their next safepoint.
     */
    public void requestExit(int code) {
        synchronized (lifecycleLock) {
            markExiting();
            exitCode.complete(code);
        }
    }

    /** True when the calling thread is a scheduler goroutine. */
    public boolean onGoroutine() {
        return currentHandle.get() != null;
    }

    /** True when the calling thread runs goroutines: it is one's now, or is a carrier. */
    public boolean onSchedulerThread() {
        return onGoroutine() || Carriers.current() != null;
    }

    /** Set when the first exit request is main returning (not os.Exit, a panic or a fatal). */
    private volatile boolean naturalExit;

    /**
     * Whether the program's exit was {@code main} returning — a natural end, as opposed to a
     * process exit ({@code os.Exit}, an uncaught panic, a fatal error). Valid once
     * {@link #awaitExit} returned.
     */
    public boolean exitedNaturally() {
        return naturalExit;
    }

    /** True once process exit has been requested. */
    public boolean isExiting() {
        return exiting;
    }

    /**
     * Blocks until the program requests process exit; returns the exit
     * code. This replaces waiting for quiescence: gc never waits for
     * goroutines other than main.
     */
    public int awaitExit() throws InterruptedException {
        try {
            return exitCode.get();
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        }
    }

    /**
     * Completes with the exit code once process exit is requested: a waiter that must also
     * notice the program's exit (a host-initiated call, ADR-0025 S2) waits for either. A copy:
     * completing it does not complete the exit.
     */
    public java.util.concurrent.CompletableFuture<Integer> exitRequested() {
        return exitCode.copy();
    }

    /**
     * Tears the scheduler down after the program has exited (an embedder
     * closing its context, truffle-design §2.3): every goroutine still
     * parked — frozen by exit, blocked on a channel, waiting for
     * admission — unwinds with {@link GoroutineTerminated} at its park;
     * no defers run. Waits up to {@code timeoutMillis} for the carriers to
     * finish and returns the ones that did not (a goroutine inside a
     * blocking system call, or spinning without a park, cannot be
     * stopped this way). Inside a context the waits are Truffle-blocked;
     * an exception a thread-local action throws there (a cancellation)
     * leaves once the teardown is done ({@link #awaitTeardown}).
     */
    public java.util.List<Thread> terminate(long timeoutMillis) throws InterruptedException {
        terminated = true;
        markExiting();
        stopCheckdead();
        sysmon.stop();
        timerHeap.stop();
        interruptForeignCalls();
        Runnable aborter = syscallAborter.get();
        if (aborter != null) {
            // Goroutines waiting for a blocking system call leave now (ADR-0019).
            aborter.run();
        }
        long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
        try {
            if (carriers != null) {
                return terminateCarriers(deadline);
            }
            java.util.List<Thread> threads;
            synchronized (quiescenceLock) {
                threads = java.util.List.copyOf(startedThreads);
            }
            threads.forEach(LockSupport::unpark);
            return join(threads, deadline);
        } finally {
            closeUnclaimedCrashFd();
        }
    }

    /**
     * The run's end reaches the goroutines inside a foreign call (ADR-0026 §4; a callback's
     * included, which parks or polls there and so unwinds anyway): their threads are interrupted, so a host call that waits interruptibly ({@code Object.wait}, a lock, a
     * queue, a future) ends — as a Java {@code InterruptedException} the program sees as an
     * {@code *Error} — and its goroutine unwinds at its next park. A host call that never
     * returns and ignores interrupts holds its carrier, as a cgo call holds its thread under gc;
     * the teardown then reports that carrier as still alive.
     */
    private void interruptForeignCalls() {
        java.util.List<Thread> blocked = new java.util.ArrayList<>();
        synchronized (quiescenceLock) {
            for (GoroutineHandle h = liveList; h != null; h = h.liveNext) {
                Thread t = h.foreignThread;
                if (t != null) {
                    blocked.add(t);
                }
            }
        }
        blocked.forEach(Thread::interrupt);
    }

    /** Joins {@code threads}; returns those still alive at {@code deadline}. */
    private java.util.List<Thread> join(java.util.List<Thread> threads, long deadline)
            throws InterruptedException {
        awaitTeardown(all -> {
            for (Thread t : all) {
                // A non-positive duration does not wait.
                t.join(java.time.Duration.ofNanos(deadline - System.nanoTime()));
            }
        }, threads);
        return threads.stream().filter(Thread::isAlive).toList();
    }

    /**
     * One wait of the teardown; {@code wait} bounds itself by the teardown's absolute deadline
     * and may be called again. Inside a context the thread waits Truffle-blocked (playbook
     * §10): thread-local actions — a sampler, a synchronous action other threads cannot finish
     * without this one, a cancellation — reach it (BUG-0226). An action may throw out of the
     * wait, as a cancellation does at every further one. The context must not end with the
     * program's threads alive (BUG-0105), so the wait is then finished unblocked, to the same
     * deadline, before the exception leaves.
     */
    private <T> void awaitTeardown(TruffleSafepoint.Interruptible<T> wait, T on)
            throws InterruptedException {
        if (!inContext) {
            wait.apply(on);
            return;
        }
        try {
            TruffleSafepoint.setBlockedThreadInterruptible(null, wait, on);
        } catch (RuntimeException | Error thrown) {
            wait.apply(on);
            throw thrown;
        }
    }

    /**
     * {@link #terminate} in carrier mode: every live goroutine is unparked and unwinds at its
     * park; then the carriers stop. Returns the carriers still alive at {@code deadline} (one
     * blocked under a goroutine in a system call).
     *
     * <p>A cancellation or hard exit can end every carrier before they have unwound the
     * goroutines (ADR-0019). Nothing can run those then, and a closing context starts no thread:
     * the wait ends with the last carrier and the unmounted continuations are dropped (BUG-0100).
     */
    private java.util.List<Thread> terminateCarriers(long deadline) throws InterruptedException {
        java.util.List<GoroutineHandle> live = new java.util.ArrayList<>();
        synchronized (quiescenceLock) {
            for (GoroutineHandle h = liveList; h != null; h = h.liveNext) {
                live.add(h);
            }
        }
        for (GoroutineHandle h : live) {
            // Parked ones are queued (and run now: dispatch resumes once terminated), and
            // their parks throw; bound waits see terminated once unparked.
            unpark(h);
            Thread bound = h.boundThread;
            if (bound != null) {
                LockSupport.unpark(bound);
            }
        }
        procs.wakep(); // for goroutines that were queued already
        java.util.List<Thread> stuck;
        try {
            awaitTeardown(lock -> {
                synchronized (lock) {
                    long left;
                    while (liveGoroutines.get() != 0 && !carriers.gone()
                            && (left = deadline - System.nanoTime()) > 0) {
                        java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(lock, left);
                    }
                }
            }, quiescenceLock);
        } finally {
            stuck = join(carriers.stop(), deadline);
        }
        return stuck;
    }

    /** The stopped carrier pool's last carrier left: ends {@link #terminateCarriers}'s wait. */
    void carriersGone() {
        synchronized (quiescenceLock) {
            quiescenceLock.notifyAll();
        }
    }

    /**
     * Stops the calling goroutine for good during process exit: it parks
     * forever (no defers run — gc's exit runs none either), so it can
     * produce no further output while the launcher exits the process.
     * No-op off scheduler goroutines.
     */
    public void freezeForExit() {
        GoroutineHandle h = currentHandle.get();
        if (h == null) {
            return;
        }
        // Nothing is dispatched while exiting: a wake queues the goroutine, and only
        // terminate() (which re-enables dispatch) runs it again — to unwind.
        for (;;) {
            if (terminated) {
                throw TERMINATED;
            }
            if (carriers != null) {
                carriers.park(h);
            } else {
                boundPark(h);
            }
        }
    }

    /**
     * {@link #checkdead}'s verdict: no goroutine can run and nothing outside the scheduler
     * (I/O, netpoller; a timer only after main's Goexit) can wake one. {@code parked} are the
     * live goroutines, all parked. Called on the deadlock watcher, with no lock held.
     *
     * @return true if a fatal deadlock was reported
     */
    boolean onAllParked(java.util.List<GoroutineHandle> parked, boolean timersPending) {
        if (exiting) {
            return false;
        }
        java.util.List<GoroutineHandle> user = new java.util.ArrayList<>();
        for (GoroutineHandle h : parked) {
            if (!h.system) {
                user.add(h);
            }
        }
        if (user.isEmpty() && liveUser.get() == 0) {
            if (!mainGoexited) {
                return false; // main not started yet / already exiting
            }
            if (!claimFatalReport()) {
                return false;
            }
            report("fatal error: no goroutines (main called runtime.Goexit) - deadlock!\n", "");
            requestExit(2);
            return true;
        }
        if (timersPending || user.isEmpty() || user.size() != liveUser.get()) {
            // A timer may still wake someone (gc returns from checkdead
            // while any P has timers), or a user goroutine is not parked
            // (still starting/exiting): not a deadlock.
            return false;
        }
        if (!claimFatalReport()) {
            return false;
        }
        user.sort(java.util.Comparator.comparingLong(h -> h.id));
        StringBuilder sb = new StringBuilder();
        for (GoroutineHandle h : user) {
            String reason = h.waitReason != null ? h.waitReason : "semacquire";
            sb.append("\ngoroutine ").append(h.id).append(" [").append(reason).append("]:\n");
        }
        report("fatal error: all goroutines are asleep - deadlock!\n", sb.toString());
        requestExit(2);
        return true;
    }

    /**
     * A user goroutine as a traceback of all goroutines lists it (gc {@code tracebackothers}):
     * {@code status} is the wait reason of a parked goroutine, else {@code runnable}.
     */
    public record GoroutineStatus(long id, String status) {}

    /**
     * The user goroutines other than the caller's, by id: what {@code runtime.Stack(buf, true)}
     * and a fatal panic under {@code GOTRACEBACK=all} list after the caller. A snapshot taken
     * while they run.
     */
    public java.util.List<GoroutineStatus> otherGoroutines() {
        GoroutineHandle self = currentHandle.get();
        java.util.List<GoroutineStatus> others = new java.util.ArrayList<>();
        synchronized (quiescenceLock) {
            for (GoroutineHandle h = liveList; h != null; h = h.liveNext) {
                if (h != self && !h.system) {
                    String reason = h.waitReason;
                    others.add(new GoroutineStatus(h.id, reason != null ? reason : "runnable"));
                }
            }
        }
        others.sort(java.util.Comparator.comparingLong(GoroutineStatus::id));
        return others;
    }

    private static boolean isClassLoadingFailure(Throwable t) {
        return t instanceof NoClassDefFoundError
                || t instanceof ExceptionInInitializerError
                || t instanceof ClassNotFoundException;
    }

    /**
     * Direct fd-exhaustion probe: can this process still open a file?
     * Used to distinguish resource exhaustion from genuine internal
     * errors at crash-report time (M10 self-attack D3).
     */
    private static boolean fdExhausted() {
        try (java.io.InputStream in =
                java.nio.file.Files.newInputStream(java.nio.file.Path.of("/dev/null"))) {
            return false;
        } catch (java.io.IOException e) {
            String m = e.getMessage();
            return m != null
                    && m.toLowerCase(java.util.Locale.ROOT).contains("too many open files");
        }
    }

    /** True if any goroutine died from an uncaught Go panic. */
    public boolean panicked() {
        return panicCount.get() > 0;
    }

    /** True if any goroutine died from an internal error. */
    public boolean crashed() {
        return crashCount.get() > 0;
    }

    /**
     * The M10 self-attack's stack-overflow cascade: Truffle's exception
     * profiler can blow the exhausted stack while handling a
     * StackOverflowError, masking it as a class-init failure.
     */
    private static boolean isStackOverflowCascade(Throwable t) {
        Throwable c = t;
        while (c != null) {
            if (c instanceof StackOverflowError) {
                return true;
            }
            c = c.getCause();
        }
        return false;
    }

    /** Number of live goroutines (for tests and the netpoller contract). */
    public int runnableCount() {
        return liveGoroutines.get();
    }

    /**
     * Number of goroutines that currently exist, for
     * {@code runtime.NumGoroutine} (gc: "returns the number of goroutines
     * that currently exist", {@code src/runtime/debug.go}).
     *
     * <p>Definition (graalgo): a goroutine exists from the moment
     * {@link #spawn} returns (the count increments immediately after the
     * vthread starts) until its body completes (the count decrements in
     * the goroutine's {@code finally} block). Blocked/parked goroutines — channel waits, mutexes,
     * timers, scheduler parks — count, exactly like gc, which counts
     * waiting goroutines. The main goroutine counts: launchers run main
     * via {@code spawn}, so a fresh program observes 1, like gc.
     *
     * <p>The only window the count misses is the instant between
     * {@code vthread.start()} and the increment; no "created but not
     * started" goroutine is observable to Go code, matching gc where a
     * goroutine exists from {@code newproc} on.
     */
    public int numGoroutines() {
        return liveGoroutines.get();
    }

    /** Highest number of Ps held at once: the most goroutines that ran at once. */
    public int maxInflightObserved() {
        return procs.maxHeld();
    }

    /**
     * Blocks until every spawned goroutine has finished.
     *
     * <p><strong>No-concurrent-spawn contract:</strong> {@code spawn()}
     * must not be called concurrently with this method from another
     * thread. The spawn set must be closed before awaiting; a spawn that
     * starts after this method has observed zero and returned will not
     * be waited for. (The canonical spawn-loop-then-await from a single
     * thread is safe: the monitor re-checks the live count at await
     * time, so a transient zero mid-loop cannot cause an early return —
     * reviewer2 P0.)
     */
    public void awaitQuiescence() throws InterruptedException {
        synchronized (quiescenceLock) {
            while (liveGoroutines.get() != 0) {
                quiescenceLock.wait();
            }
        }
    }
}

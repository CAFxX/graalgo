package graalgo.sched;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import com.oracle.truffle.api.TruffleSafepoint;
import graalgo.language.GoThreadSlot;
import graalgo.runtime.GoroutineState;
import graalgo.runtime.sync.PinLock;
import jdk.internal.vm.Continuation;
import jdk.internal.vm.ContinuationScope;
import jdk.internal.vm.VMSupport;

/**
 * Goroutines as continuations on carrier threads (ADR-0018), the Ms of ADR-0024.
 *
 * <p>A goroutine is a {@link Continuation}, not a thread: spawning one allocates a handle and a
 * continuation and touches no thread registry, so its cost does not depend on how many
 * goroutines are alive. The carriers are the only threads that run Go code in carrier mode:
 * inside a context they are polyglot threads, entered once for their whole life, so the
 * language's context thread-local belongs to the carrier and the per-goroutine values in it are
 * swapped on every mount ({@link #mount}/{@link #unmount}).
 *
 * <p>A carrier runs goroutines while it holds a P ({@link Procs}): it takes the next one from
 * its P's queues ({@link Procs#findRunnable}), mounts and runs it until it yields, and after the
 * yield finishes what the goroutine began — a park becomes {@link GoroutineHandle#WAITING}, a
 * yield goes to the global queue. Without a P it waits idle until {@link #startM} hands it one;
 * idle carriers above the processor count retire after {@link #SPARE_IDLE_NANOS}. A park that
 * cannot yield (a monitor or native frame pins the continuation, or the stack is too deep to
 * freeze) waits bound to the carrier while the P runs on another carrier ({@link
 * SchedulerCore#boundPark}).
 */
final class Carriers implements Procs.MStarter {
    /** The scope every goroutine continuation runs in. */
    static final ContinuationScope SCOPE = new ContinuationScope("graalgo-goroutine");

    /** The first and the longest wait before a goroutine whose stack was too big tries again. */
    private static final long YIELD_RETRY_MIN_NANOS = TimeUnit.MILLISECONDS.toNanos(100);
    private static final long YIELD_RETRY_MAX_NANOS = TimeUnit.SECONDS.toNanos(30);

    /**
     * Carrier mode needs Graal as the host JIT (BUG-0361): a goroutine's continuation moves
     * between platform threads, so {@code Thread.currentThread()} — and with it every {@code
     * ThreadLocal} — changes across a yield. C2 reuses the value it read before the yield,
     * which is sound only for virtual threads; Graal reads it again.
     */
    static void requireGraalHostCompiler() {
        if (!HostCompiler.GRAAL) {
            throw new IllegalStateException("graalgo.sched: carrier mode (the default) needs Graal as "
                    + "the JVM's JIT compiler: run on a GraalVM JDK without -XX:-UseJVMCICompiler, or "
                    + "select one thread per goroutine with -Dgraalgo.sched.goroutines=thread");
        }
    }

    /** Read once, on first use: the options the JVM was started with do not change. */
    private static final class HostCompiler {
        static final boolean GRAAL = isGraal(System.getProperty("java.vendor.version"), jvmOptions());

        private static String jvmOptions() {
            // The launch options, JAVA_TOOL_OPTIONS and flag files included; unlike the
            // diagnostic MXBean (about 10 ms to start), a fraction of a millisecond.
            java.util.Properties p = VMSupport.getAgentProperties();
            return p.getProperty("sun.jvm.flags", "") + " " + p.getProperty("sun.jvm.args", "");
        }
    }

    /**
     * Whether a JVM of {@code vendorVersion} started with {@code options} (blank-separated, the
     * last of a flag wins) compiles with Graal: a GraalVM distribution does unless told not to,
     * any other JDK only when told to.
     */
    static boolean isGraal(String vendorVersion, String options) {
        boolean graal = vendorVersion != null && vendorVersion.contains("GraalVM");
        for (String option : options.split("\\s+")) {
            // A flag file's entries (-XX:Flags) come without the -XX: of the command line's.
            switch (option.startsWith("-XX:") ? option.substring(4) : option) {
                case "+UseJVMCICompiler" -> graal = true;
                case "-UseJVMCICompiler", "-EnableJVMCI" -> graal = false;
                default -> {
                    // Not about the compiler.
                }
            }
        }
        return graal;
    }

    /** How long an idle carrier above the processor count waits before it retires. */
    private static final long SPARE_IDLE_NANOS = TimeUnit.SECONDS.toNanos(10);

    /**
     * A goroutine's {@link LockSupport#park(Object)} as a Truffle {@code Interruptible} (a bound
     * wait): Truffle delivers a thread-local action to a blocked thread by interrupting it, so the
     * interrupt (which {@code park} only returns on) becomes the {@link InterruptedException}
     * Truffle waits for. Truffle then runs the action and calls the interruptible AGAIN: that call
     * returns at once (a spurious wakeup, which every caller re-checks). Parking again there lost
     * wakes (BUG-0050): the park the interrupt ended may also have consumed the waker's unpark,
     * and the action itself may park and swallow it, so a re-park could wait forever for a wake
     * that had already happened — the caller's condition, never the permit, says whether to wait
     * on.
     *
     * <p>For the same reason {@code woken}, the caller's condition, is read again in here, right
     * before the park (BUG-0191): between the caller's own check and this call Truffle enters its
     * blocked state under a {@code ReentrantLock} of the thread's safepoint state, and a
     * contended acquire parks too, eating the unpark of a wake that arrived meanwhile.
     */
    static TruffleSafepoint.Interruptible<GoroutineHandle> interruptiblePark(Predicate<GoroutineHandle> woken) {
        return h -> {
            if (h.parkInterrupted) {
                h.parkInterrupted = false;
                return;
            }
            if (woken.test(h)) {
                return;
            }
            LockSupport.park(h);
            if (Thread.interrupted()) {
                h.parkInterrupted = true;
                throw new InterruptedException();
            }
        };
    }

    /** An idle carrier's wait for a P, as a Truffle {@code Interruptible}. */
    private static final TruffleSafepoint.Interruptible<Carrier> IDLE_PARK = c -> {
        if (c.assigned != null || c.pool.stopped) {
            return;
        }
        LockSupport.parkNanos(c, c.idleDeadlineNanos - System.nanoTime());
        if (Thread.interrupted()) {
            throw new InterruptedException();
        }
    };

    /** One goroutine's continuation: a park that cannot yield returns false instead of throwing. */
    private static final class GoContinuation extends Continuation {
        GoContinuation(Runnable body) {
            super(SCOPE, body);
        }

        @Override
        protected void onPinned(Continuation.Pinned reason) {
            // yield() returns false; the park waits bound to the carrier instead.
        }
    }

    /** One carrier thread (gc's M). Fields without a note are its own thread's. */
    static final class Carrier {
        final Carriers pool;
        final Thread thread;
        /** The language's context thread-local of this carrier, or null outside a context. */
        final GoThreadSlot slot;
        /** The P this carrier holds, or null. */
        P p;
        /** A goroutine to run first (handed with the P). */
        GoroutineHandle next;
        /** Looking for work to steal (counted in Procs#nspinning). */
        boolean spinning;
        /** A P handed by {@link #startM} to this idle carrier (published last; idle lock for the rest). */
        volatile P assigned;
        GoroutineHandle assignedFirst;
        boolean assignedSpinning;
        /** Idle-stack link and membership (idle lock). */
        Carrier idleNext;
        boolean idle;
        long idleDeadlineNanos;

        Carrier(Carriers pool, Thread thread, GoThreadSlot slot) {
            this.pool = pool;
            this.thread = thread;
            this.slot = slot;
        }
    }

    private static final ThreadLocal<Carrier> CURRENT = new ThreadLocal<>();

    private final SchedulerCore sched;
    private Procs procs;
    private final Function<Runnable, Thread> carrierThreads;
    private final Supplier<GoThreadSlot> slots;
    /**
     * The carriers are polyglot threads of a context: every blocking wait of theirs goes through
     * {@link TruffleSafepoint} (playbook §10), so cancellation, hard exit and thread-local actions
     * reach idle and blocked carriers too.
     */
    private final boolean inContext;
    /** Carrier threads alive (started, not retired). */
    private final AtomicInteger alive = new AtomicInteger();
    /** Carriers blocked under a goroutine (bound wait, system call). */
    private final AtomicInteger blocked = new AtomicInteger();
    /** Idle carriers: a stack (idle lock). */
    private final Object idleLock = new Object();
    private Carrier idleTop;
    /** The carriers started whose loop has not ended. */
    private final java.util.Set<Thread> threads = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /**
     * The carriers whose loop has ended but whose thread may still run: {@link #stop} returns
     * them too, for a closing context requires terminated threads (BUG-0105). Pruned of the
     * terminated ones as carriers leave; guarded by {@link #lifecycle}.
     */
    private final List<Thread> leaving = new ArrayList<>();
    volatile boolean stopped;
    /** Orders carrier starts against {@link #stop} (see {@link #startCarrier}). */
    private final Object lifecycle = new Object();
    /** Parks that could not yield and waited bound to their carrier (diagnostics, tests). */
    final AtomicInteger pinnedParks = new AtomicInteger();

    /**
     * @param carrierThreads builds an unstarted carrier thread around its loop (polyglot threads
     *     inside a context)
     * @param slots the calling carrier's context thread-local slot, or null outside a context
     */
    Carriers(SchedulerCore sched, Function<Runnable, Thread> carrierThreads, Supplier<GoThreadSlot> slots) {
        this.sched = sched;
        this.carrierThreads = carrierThreads;
        this.slots = slots;
        this.inContext = slots != null;
    }

    /** Set once, by the scheduler's constructor, before any carrier starts. */
    void bind(Procs procs) {
        this.procs = procs;
    }

    /** A new goroutine's continuation. */
    void prepare(GoroutineHandle h, Runnable body) {
        h.cont = new GoContinuation(body);
    }

    /** The carrier the calling thread is, or null. */
    static Carrier current() {
        return CURRENT.get();
    }

    // ---------------------------------------------------------------- goroutine side

    /**
     * Parks the calling goroutine until an unpark: returns at once when a permit is pending.
     * Unmounts the continuation; one that cannot unmount waits bound ({@link
     * SchedulerCore#boundPark}).
     */
    void park(GoroutineHandle h) {
        if (PinLock.isHeldByCurrentThread()) {
            // The pin lock belongs to the carrier THREAD: a goroutine that yielded holding it
            // would hand it to every goroutine that runs on this carrier next (reentrant, so
            // their pin sections would not exclude each other) and starve the rest. Pin
            // sections are short and never park (SchedulerCore defers quantum parks past them).
            throw new IllegalStateException("graalgo.sched: goroutine " + h.id + " parks inside a pin section");
        }
        if (!h.beginPark(GoroutineHandle.NO_PAUSE)) {
            return;
        }
        if (tryYield(h)) {
            return; // resumed by a carrier (possibly another one): its wake was claimed
        }
        pinnedParks.incrementAndGet();
        sched.boundPark(h);
    }

    /**
     * Yields the calling goroutine to the global queue (quantum expiry, Gosched); one that
     * cannot unmount yields bound ({@link SchedulerCore#boundYield}).
     */
    void yield(GoroutineHandle h) {
        h.setStatus(GoroutineHandle.YIELDING);
        if (!tryYield(h)) {
            sched.boundYield(h);
        }
    }

    /**
     * Yields the continuation; false when it stays mounted. A deep stack cannot be unmounted: the
     * JVM freezes it into one heap object and refuses, by throwing from the yield, one that G1
     * would call humongous (over half a heap region) or whose walk would itself overflow the
     * thread's stack. Goroutine stacks grow to gc's limit ({@link
     * SchedulerCore#GOROUTINE_STACK_BYTES}), so such a goroutine waits bound instead. A refused
     * freeze walks the whole stack first (hundreds of milliseconds for the deepest), so the
     * goroutine backs off, doubling, before it tries again.
     */
    private static boolean tryYield(GoroutineHandle h) {
        // The clock is read only while a refusal is remembered.
        if (h.yieldBackoffNanos != 0 && yieldDeferred(h, System.nanoTime())) {
            return false;
        }
        try {
            boolean yielded = Continuation.yield(SCOPE);
            if (yielded) {
                h.yieldBackoffNanos = 0;
            }
            return yielded;
        } catch (StackOverflowError tooDeep) {
            // The continuation is untouched: nothing was frozen. A stack that is really
            // exhausted overflows again in the bound wait.
            yieldRefused(h, System.nanoTime());
            return false;
        }
    }

    /** Whether a refused yield's backoff still runs at {@code now} ({@code nanoTime}). */
    static boolean yieldDeferred(GoroutineHandle h, long now) {
        return h.yieldBackoffNanos != 0 && now - h.yieldRetryNanos < 0;
    }

    /** A yield refused at {@code now}: the next try waits, twice as long as the last wait. */
    static void yieldRefused(GoroutineHandle h, long now) {
        long last = h.yieldBackoffNanos;
        h.yieldBackoffNanos = last == 0 ? YIELD_RETRY_MIN_NANOS : Math.min(2 * last, YIELD_RETRY_MAX_NANOS);
        h.yieldRetryNanos = now + h.yieldBackoffNanos;
    }

    /** Carriers blocked under their goroutines (tests). */
    int blockedForTest() {
        return blocked.get();
    }

    /** The calling goroutine's carrier blocks under it (bound wait, system call). */
    void beginBlocking() {
        blocked.incrementAndGet();
    }

    /** Ends {@link #beginBlocking}. */
    void endBlocking() {
        blocked.decrementAndGet();
    }

    /**
     * Binds the calling goroutine to its carrier until {@link #unpinCurrent}: its parks wait
     * bound instead of yielding. For regions that hold carrier-confined resources across a park
     * (thread-confined native memory around a system call).
     */
    static void pinCurrent() {
        Continuation.pin();
    }

    /** Ends {@link #pinCurrent}. */
    static void unpinCurrent() {
        Continuation.unpin();
    }

    // ---------------------------------------------------------------- carriers

    /**
     * Runs P {@code p} on an idle carrier, or a new one when none is idle ({@link
     * Procs.MStarter}). A stopped pool starts nothing: the P stays held, for nothing runs any
     * more.
     */
    @Override
    public void startM(P p, GoroutineHandle first, boolean spinning) {
        Carrier c;
        synchronized (idleLock) {
            c = idleTop;
            if (c != null) {
                idleTop = c.idleNext;
                c.idleNext = null;
                c.idle = false;
                c.assignedFirst = first;
                c.assignedSpinning = spinning;
                c.assigned = p;
            }
        }
        if (c != null) {
            LockSupport.unpark(c.thread);
            return;
        }
        if (sched.threadsExhausted(alive.incrementAndGet())) {
            // gc's thread limit (debug.SetMaxThreads): the program dies of it; the caller puts
            // the P and the goroutine back as for a carrier that cannot start.
            alive.decrementAndGet();
            throw new IllegalStateException("graalgo.sched: thread exhaustion");
        }
        startCarrier(p, first, spinning);
    }

    /**
     * Starts one carrier, registered in {@link #threads} BEFORE it starts and under the pool's
     * lifecycle lock, so {@link #stop} sees every carrier that will ever run: none starts after
     * it, and one started just before it is already a member (a carrier that registered itself
     * from its own loop could be missed by a concurrent stop and outlive the context: "the
     * language did not complete all polyglot threads").
     */
    private void startCarrier(P p, GoroutineHandle first, boolean spinning) {
        synchronized (lifecycle) {
            if (stopped) {
                alive.decrementAndGet();
                return;
            }
            Thread[] self = new Thread[1];
            Thread t;
            try {
                t = carrierThreads.apply(() -> loop(self[0], p, first, spinning));
            } catch (RuntimeException | Error e) {
                alive.decrementAndGet();
                throw e;
            }
            self[0] = t;
            t.setName("graalgo-carrier-" + t.threadId());
            t.setDaemon(true);
            Thread.UncaughtExceptionHandler outer = t.getUncaughtExceptionHandler();
            t.setUncaughtExceptionHandler((dead, e) -> {
                try {
                    endedBeforeLoop(dead, e);
                } finally {
                    outer.uncaughtException(dead, e); // the original failure stays visible
                }
            });
            threads.add(t);
            try {
                t.start();
            } catch (RuntimeException | Error e) {
                threads.remove(t); // never ran: nothing to join
                alive.decrementAndGet();
                throw e;
            }
        }
    }

    private void loop(Thread self, P p0, GoroutineHandle first, boolean spinning) {
        // Registered by startCarrier; leave() when the loop ends.
        Carrier c = new Carrier(this, self, slots == null ? null : slots.get());
        c.p = p0;
        c.next = first;
        c.spinning = spinning;
        CURRENT.set(c);
        try {
            for (;;) {
                if (stopped) {
                    return;
                }
                if (c.p == null) {
                    if (!idleWait(c)) {
                        return;
                    }
                    continue;
                }
                GoroutineHandle g = c.next;
                if (g != null) {
                    c.next = null;
                } else if ((g = procs.findRunnable(c)) == null) {
                    continue;
                }
                if (g.bound) {
                    // A goroutine waiting on its own thread (a pinned park, a system call's
                    // return): it gets this carrier's P, and this carrier looks for another.
                    // One that unwound meanwhile (teardown) refuses it: the carrier keeps it.
                    if (procs.grant(g, c.p)) {
                        c.p = null;
                    }
                    continue;
                }
                try {
                    run(c, g);
                } catch (Throwable t) {
                    if (sched.endedByHost(t)) {
                        // The context's interrupt, cancellation or hard exit reached this carrier
                        // outside the goroutine body: the run is over and the carrier leaves.
                        stopFromTeardown();
                        if (t instanceof Error e) {
                            throw e;
                        }
                        throw (RuntimeException) t; // endedByHost: an Error or a RuntimeException
                    }
                    // The goroutine body catches everything; a throwable here means the
                    // scheduler's state is corrupt. Fail loud: never a silently lost carrier.
                    System.err.println("FATAL: goroutine carrier failed, halting: " + t);
                    t.printStackTrace();
                    Runtime.getRuntime().halt(1);
                }
            }
        } finally {
            CURRENT.remove();
            leave(self);
        }
    }

    /**
     * Carrier thread {@code t} dies of {@code e}. One still registered never ran its loop (whose
     * end leaves): the polyglot layer refused to enter it — the context's cancellation, hard exit
     * or close had begun — and threw before the loop. It leaves now, or the pool would never be
     * {@link #gone} and the teardown would wait out its deadline for a thread that is dead
     * (BUG-0393). An outside end is the run's end, as on an idle carrier ({@link #idleWait}); any
     * other failure is graalgo's and is reported, and the pool stops all the same.
     */
    private void endedBeforeLoop(Thread t, Throwable e) {
        synchronized (lifecycle) {
            if (!threads.contains(t)) {
                return; // it ran its loop and left
            }
        }
        if (!sched.endedByHost(e)) {
            sched.reportServiceFailure("carrier start", e);
        }
        stopFromTeardown();
        leave(t);
    }

    /** A carrier's loop ends (on thread {@code t}); the stopped pool's last one tells the scheduler. */
    private void leave(Thread t) {
        synchronized (lifecycle) {
            threads.remove(t);
            leaving.removeIf(left -> !left.isAlive());
            leaving.add(t);
        }
        if (gone()) {
            sched.carriersGone();
        }
    }

    /**
     * The pool is stopped and its last carrier has left its loop: no goroutine runs any more (and
     * no carrier starts after a stop). Final once true. The threads may still be terminating.
     */
    boolean gone() {
        return stopped && threads.isEmpty();
    }

    /**
     * Carrier {@code c}, holding no P, waits until {@link #startM} hands it one (true), or the
     * pool stops or the carrier retires (false). Inside a context the wait is Truffle-blocked: a
     * thread-local action interrupts it, runs, and the wait resumes; the context's cancellation
     * or hard exit ends the carrier (and the pool) with its exception.
     */
    private boolean idleWait(Carrier c) {
        synchronized (idleLock) {
            c.idleNext = idleTop;
            idleTop = c;
            c.idle = true;
        }
        c.idleDeadlineNanos = System.nanoTime() + SPARE_IDLE_NANOS;
        for (;;) {
            P p = c.assigned;
            if (p != null) {
                synchronized (idleLock) {
                    // startM wrote these under the lock before publishing the P.
                    c.next = c.assignedFirst;
                    c.spinning = c.assignedSpinning;
                    c.assignedFirst = null;
                    c.assigned = null;
                }
                c.p = p;
                return true;
            }
            if (stopped) {
                leaveIdle(c);
                return false;
            }
            if (System.nanoTime() - c.idleDeadlineNanos >= 0) {
                synchronized (idleLock) {
                    if (c.idle && alive.get() - blocked.get() > procs.all.length) {
                        leaveIdleLocked(c);
                        alive.decrementAndGet();
                        return false;
                    }
                }
                c.idleDeadlineNanos = System.nanoTime() + SPARE_IDLE_NANOS;
            }
            if (!inContext) {
                IDLE_PARK_PLAIN.accept(c);
                continue;
            }
            try {
                TruffleSafepoint.setBlockedThreadInterruptible(null, IDLE_PARK, c);
            } catch (RuntimeException | Error e) {
                // The polyglot layer ends this carrier: the run is over (ADR-0025, Lifecycle) —
                // an idle carrier's interrupt too, or a library would take its next call into a
                // pool that no longer runs anything.
                leaveIdle(c);
                if (!sched.endedByHost(e)) {
                    // Not the polyglot layer's (a tool's action that threw, a JVM error): the
                    // pool stops all the same, so the run must not look alive — a loud exit.
                    sched.reportServiceFailure("idle carrier", e);
                }
                stopFromTeardown();
                throw e;
            }
        }
    }

    /** {@link #IDLE_PARK} outside a context: interrupts are ignored ({@link #stop} unparks). */
    private static final java.util.function.Consumer<Carrier> IDLE_PARK_PLAIN = c -> {
        if (c.assigned == null && !c.pool.stopped) {
            LockSupport.parkNanos(c, c.idleDeadlineNanos - System.nanoTime());
        }
        Thread.interrupted();
    };

    private void leaveIdle(Carrier c) {
        synchronized (idleLock) {
            leaveIdleLocked(c);
        }
    }

    /** Removes {@code c} from the idle stack if it is there; idle lock held. */
    private void leaveIdleLocked(Carrier c) {
        if (!c.idle) {
            return;
        }
        c.idle = false;
        if (idleTop == c) {
            idleTop = c.idleNext;
        } else {
            for (Carrier x = idleTop; x != null; x = x.idleNext) {
                if (x.idleNext == c) {
                    x.idleNext = c.idleNext;
                    break;
                }
            }
        }
        c.idleNext = null;
    }

    /**
     * The polyglot layer ends this carrier (cancel, hard exit, interrupt): no carrier starts
     * any more — a closing context refuses new threads, and the pool's work is over.
     */
    private void stopFromTeardown() {
        synchronized (lifecycle) {
            stopped = true; // under the lock: a start in progress joins threads first (gone)
        }
        alive.decrementAndGet();
        wakeIdle();
    }

    private void run(Carrier c, GoroutineHandle h) {
        h.carrier = c;
        h.pollSlot = c.slot;
        h.p = c.p;
        mount(c, h);
        h.setStatus(GoroutineHandle.RUNNING);
        Continuation cont = (Continuation) h.cont;
        try {
            cont.run();
        } finally {
            unmount(c, h);
        }
        h.p = null;
        if (cont.isDone()) {
            h.setStatus(GoroutineHandle.DEAD);
            h.cont = null;
            h.carrier = null;
            return;
        }
        // The goroutine yielded: finish what it began, now that it is unmounted. An idle P may
        // run it (gc goschedImpl: globrunqput, then wakep).
        if (h.status() == GoroutineHandle.YIELDING) {
            h.setStatus(GoroutineHandle.RUNNABLE);
            procs.putGlobal(h);
            procs.wakep();
            return;
        }
        // A park: parked unless a permit arrived meanwhile (the waker saw PARKING and left it).
        if (h.publishAndClaim(GoroutineHandle.RUNNABLE, GoroutineHandle.NO_PAUSE)) {
            procs.ready(c.p, h, true);
        }
    }

    /** Installs {@code h}'s goroutine-local values on the carrier. */
    private void mount(Carrier c, GoroutineHandle h) {
        sched.mountLocals(h);
        GoroutineState.install(h.savedState);
        if (c.slot != null) {
            load(c.slot, h);
        }
    }

    /** Puts {@code h}'s per-goroutine values into its carrier's context thread-local. */
    static void load(GoThreadSlot s, GoroutineHandle h) {
        s.g = h.savedG;
    }

    /** Takes {@code h}'s per-goroutine values back out ({@code state} is the holder's). */
    static void store(GoThreadSlot s, GoroutineHandle h) {
        h.savedG = s.g;
        s.g = null;
    }

    /** Saves the carrier's goroutine-local values into {@code h}. */
    private void unmount(Carrier c, GoroutineHandle h) {
        h.savedState = GoroutineState.install(null);
        if (c.slot != null) {
            store(c.slot, h);
        }
        sched.unmountLocals();
    }

    /** Unparks every idle carrier (they see {@link #stopped}). */
    private void wakeIdle() {
        synchronized (idleLock) {
            for (Carrier x = idleTop; x != null; x = x.idleNext) {
                LockSupport.unpark(x.thread);
            }
        }
    }

    /**
     * Stops the pool (scheduler teardown): idle carriers exit, a carrier running or blocked under
     * a goroutine exits once that goroutine yields or ends. Returns the carrier threads that may
     * still run, those that left their loop included: the caller joins them.
     */
    List<Thread> stop() {
        List<Thread> all;
        synchronized (lifecycle) {
            stopped = true;
            all = new ArrayList<>(threads);
            leaving.removeIf(left -> !left.isAlive());
            all.addAll(leaving);
        }
        wakeIdle();
        return all;
    }

    /** Carriers alive now (tests). */
    int aliveCarriers() {
        return alive.get();
    }
}

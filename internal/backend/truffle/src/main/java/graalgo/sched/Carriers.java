package graalgo.sched;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.LinkedTransferQueue;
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

/**
 * Goroutines as continuations on a small pool of carrier threads (ADR-0018).
 *
 * <p>A goroutine is a {@link Continuation}, not a thread: spawning one allocates a handle and a
 * continuation and touches no thread registry, so its cost does not depend on how many
 * goroutines are alive (a polyglot thread per goroutine made every spawn walk all of them:
 * {@code PolyglotContextImpl.checkAllThreadAccesses}). The carriers are the only threads that run
 * Go code: inside a context they are polyglot threads, entered once for their whole life, so the
 * language's context thread-local belongs to the carrier and the per-goroutine values in it are
 * swapped on every mount ({@link #mount}/{@link #unmount}).
 *
 * <p>Park/unpark is {@link java.util.concurrent.locks.LockSupport}'s permit protocol, per
 * goroutine: {@link #park} yields the continuation unless a permit is pending; {@link #unpark}
 * grants the permit and queues the goroutine if it is parked. A park that cannot yield (a
 * monitor or a native frame on the goroutine's stack pins it) blocks its carrier instead, and a
 * spare carrier replaces it while it blocks, as for a goroutine in a blocking system call
 * ({@link #beginBlocking}): the pool keeps {@link #target} carriers able to run goroutines.
 *
 * <p>The admission protocol above this class is unchanged: the drainer decides which goroutine
 * may run and in-flight never exceeds the cap, so the pool needs no fairness of its own: one
 * FIFO run queue. A direct handoff (a goroutine waking the one that runs next on its slot) goes
 * to the waker's carrier ({@link Carrier#next}), which runs it as soon as the waker yields.
 */
final class Carriers {
    /** The scope every goroutine continuation runs in. */
    static final ContinuationScope SCOPE = new ContinuationScope("graalgo-goroutine");

    /** Goroutine run states ({@link GoroutineHandle#runState}). */
    static final int RUNNING = 0;
    static final int PARKING = 1;
    static final int PARKED = 2;
    static final int QUEUED = 3;
    static final int PINNED = 4;

    private static final VarHandle RUN_STATE;
    private static final VarHandle PERMIT;

    static {
        try {
            MethodHandles.Lookup l = MethodHandles.lookup();
            RUN_STATE = l.findVarHandle(GoroutineHandle.class, "runState", int.class);
            PERMIT = l.findVarHandle(GoroutineHandle.class, "permit", boolean.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** The first and the longest wait before a goroutine whose stack was too big tries again. */
    private static final long YIELD_RETRY_MIN_NANOS = TimeUnit.MILLISECONDS.toNanos(100);
    private static final long YIELD_RETRY_MAX_NANOS = TimeUnit.SECONDS.toNanos(30);

    /** How long a spare carrier (above {@link #target}) idles before it retires. */
    private static final long SPARE_IDLE_NANOS = TimeUnit.SECONDS.toNanos(10);

    /**
     * A goroutine's {@link LockSupport#park(Object)} as a Truffle {@code Interruptible} (thread
     * mode, and a pinned park in carrier mode): Truffle delivers a thread-local action to a
     * blocked thread by interrupting it, so the interrupt (which {@code park} only returns on)
     * becomes the {@link InterruptedException} Truffle waits for. Truffle then runs the action
     * and calls the interruptible AGAIN: that call returns at once (a spurious wakeup, which
     * every caller re-checks). Parking again there lost wakes (BUG-0050): the park the interrupt
     * ended may also have consumed the waker's permit (unpark and interrupt together), and the
     * action itself may park and swallow it, so a re-park could wait forever for a wake that had
     * already happened — the caller's condition, never the permit, says whether to wait on.
     *
     * <p>For the same reason {@code woken}, the caller's condition, is read again in here,
     * right before the park (BUG-0191): between the caller's own check and this call Truffle
     * enters its blocked state under a {@code ReentrantLock} of the thread's safepoint state,
     * and a contended acquire parks too, eating the permit of a wake that arrived meanwhile.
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

    /** A pinned park in carrier mode: woken once {@link #unpark} has left its permit. */
    static final TruffleSafepoint.Interruptible<GoroutineHandle> PINNED_PARK =
            interruptiblePark(h -> (boolean) PERMIT.getVolatile(h));

    /** An idle carrier's wait for work, as a Truffle {@code InterruptibleFunction}. */
    private static final TruffleSafepoint.InterruptibleFunction<LinkedTransferQueue<Object>, Object> IDLE_POLL =
            q -> q.poll(SPARE_IDLE_NANOS, TimeUnit.NANOSECONDS);

    /** One goroutine's continuation: a park that cannot yield returns false instead of throwing. */
    private static final class GoContinuation extends Continuation {
        GoContinuation(Runnable body) {
            super(SCOPE, body);
        }

        @Override
        protected void onPinned(Continuation.Pinned reason) {
            // yield() returns false; park() blocks the carrier instead.
        }
    }

    /** One carrier thread's state. */
    static final class Carrier {
        final Thread thread;
        /** The language's context thread-local of this carrier, or null outside a context. */
        final GoThreadSlot slot;
        /** A handed-off goroutine to run as soon as the current one yields (owner thread only). */
        GoroutineHandle next;

        Carrier(Thread thread, GoThreadSlot slot) {
            this.thread = thread;
            this.slot = slot;
        }
    }

    private static final ThreadLocal<Carrier> CURRENT = new ThreadLocal<>();

    private final SchedulerCore sched;
    private final Function<Runnable, Thread> carrierThreads;
    private final Supplier<GoThreadSlot> slots;
    /**
     * The carriers are polyglot threads of a context: every blocking wait of theirs goes through
     * {@link TruffleSafepoint} (playbook §10), so cancellation, hard exit and thread-local
     * actions reach idle and blocked carriers too.
     */
    private final boolean inContext;
    private final LinkedTransferQueue<Object> runq = new LinkedTransferQueue<>();
    /** Carriers that should be able to run goroutines: the scheduler's carrier parallelism. */
    private final int target;
    /** Carrier threads alive (started, not retired). */
    private final AtomicInteger alive = new AtomicInteger();
    /** Carriers blocked under a goroutine (blocking system call, pinned park). */
    private final AtomicInteger blocked = new AtomicInteger();
    /** The carriers started whose loop has not ended. */
    private final java.util.Set<Thread> threads = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /**
     * The carriers whose loop has ended but whose thread may still run: {@link #stop} returns
     * them too, for a closing context requires terminated threads (BUG-0105). Pruned of the
     * terminated ones as carriers leave; guarded by {@link #lifecycle}.
     */
    private final List<Thread> leaving = new ArrayList<>();
    private volatile boolean stopped;
    /** Orders carrier starts against {@link #stop} (see {@link #startCarrier}). */
    private final Object lifecycle = new Object();
    /** Parks that could not yield and blocked their carrier (diagnostics, tests). */
    final AtomicInteger pinnedParks = new AtomicInteger();

    /**
     * @param carrierThreads builds an unstarted carrier thread around its loop (polyglot threads
     *     inside a context)
     * @param slots the calling carrier's context thread-local slot, or null outside a context
     */
    Carriers(SchedulerCore sched, int target, Function<Runnable, Thread> carrierThreads,
            Supplier<GoThreadSlot> slots) {
        this.sched = sched;
        this.target = Math.max(1, target);
        this.carrierThreads = carrierThreads;
        this.slots = slots;
        this.inContext = slots != null;
    }

    /** A new goroutine's continuation, parked until its first {@link #unpark}. */
    void prepare(GoroutineHandle h, Runnable body) {
        h.cont = new GoContinuation(body);
        h.runState = PARKED;
    }

    // ---------------------------------------------------------------- goroutine side

    /**
     * Parks the calling goroutine until {@link #unpark}: returns at once when a permit is
     * pending; may return spuriously (callers re-check their condition).
     */
    void park(GoroutineHandle h) {
        if (PinLock.isHeldByCurrentThread()) {
            // The pin lock belongs to the carrier THREAD: a goroutine that yielded holding it
            // would hand it to every goroutine that runs on this carrier next (reentrant, so
            // their pin sections would not exclude each other) and starve the rest. Pin
            // sections are short and never park (SchedulerCore defers quantum parks past them).
            throw new IllegalStateException("graalgo.sched: goroutine " + h.id + " parks inside a pin section");
        }
        if ((boolean) PERMIT.getAndSet(h, false)) {
            return;
        }
        Carrier c = h.carrier;
        RUN_STATE.setVolatile(h, PARKING);
        if (tryYield(h)) {
            // Resumed by a carrier (possibly another one) after an unpark.
            PERMIT.setVolatile(h, false);
            return;
        }
        // The continuation cannot unmount (pinned, or its stack is too deep to freeze). Block
        // the carrier, with a spare in its place.
        pinnedParks.incrementAndGet();
        GoroutineHandle n = c.next;
        if (n != null) {
            c.next = null;
            submit(n);
        }
        RUN_STATE.setVolatile(h, PINNED);
        beginBlocking();
        try {
            while (!(boolean) PERMIT.getAndSet(h, false)) {
                if (inContext) {
                    // The carrier is a polyglot thread: blocked, it still answers thread-local
                    // actions (cancel, hard exit, samplers, debugger) — playbook §10.
                    TruffleSafepoint.setBlockedThreadInterruptible(null, PINNED_PARK, h);
                } else {
                    LockSupport.park(this);
                }
            }
        } finally {
            RUN_STATE.setVolatile(h, RUNNING);
            endBlocking();
        }
    }

    /**
     * Yields the continuation; false when it stays mounted. A deep stack cannot be unmounted: the
     * JVM freezes it into one heap object and refuses, by throwing from the yield, one that G1
     * would call humongous (over half a heap region) or whose walk would itself overflow the
     * thread's stack. Goroutine stacks grow to gc's limit ({@link
     * SchedulerCore#GOROUTINE_STACK_BYTES}), so such a goroutine parks on its carrier instead. A
     * refused freeze walks the whole stack first (hundreds of milliseconds for the deepest), so
     * the goroutine backs off, doubling, before it tries again.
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
            // exhausted overflows again in the pinned park.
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

    /**
     * Grants {@code h} a permit; queues it when it is parked. {@code handoff}: the caller is a
     * goroutine handing its slot to {@code h} and about to park, so {@code h} runs next on the
     * caller's carrier.
     */
    void unpark(GoroutineHandle h, boolean handoff) {
        if ((boolean) PERMIT.getAndSet(h, true)) {
            return; // a permit is already pending: the goroutine will see it
        }
        int s = (int) RUN_STATE.getVolatile(h);
        if (s == PARKED) {
            if (RUN_STATE.compareAndSet(h, PARKED, QUEUED)) {
                Carrier c;
                if (handoff && (c = CURRENT.get()) != null && c.next == null) {
                    c.next = h;
                } else {
                    submit(h);
                }
            }
        } else if (s == PINNED) {
            // Read once, and maybe null: between the state read and this one the goroutine can
            // take our permit without our wake (a spurious return, or a thread-local action
            // interrupting its Truffle-blocked park), run to completion and have run() clear
            // h.carrier — BUG-0055. Null then means it consumed the permit and needs no wake; a
            // carrier it moved on to gets a harmless spurious unpark.
            Carrier c = h.carrier;
            if (c != null) {
                LockSupport.unpark(c.thread);
            }
        }
        // RUNNING / PARKING / QUEUED: the goroutine (or its carrier, after the yield) sees the
        // permit.
    }

    /**
     * The calling goroutine's carrier is about to block outside the scheduler (a system call):
     * a spare carrier keeps {@link #target} carriers available meanwhile.
     */
    void beginBlocking() {
        blocked.incrementAndGet();
        ensureCarriers();
    }

    /** Ends {@link #beginBlocking}. */
    void endBlocking() {
        blocked.decrementAndGet();
    }

    /**
     * Binds the calling goroutine to its carrier until {@link #unpinCurrent}: its parks block the
     * carrier instead of yielding (a spare carrier takes over meanwhile). For regions that hold
     * carrier-confined resources across a park (thread-confined native memory around a system
     * call).
     */
    static void pinCurrent() {
        Continuation.pin();
    }

    /** Ends {@link #pinCurrent}. */
    static void unpinCurrent() {
        Continuation.unpin();
    }

    // ---------------------------------------------------------------- carriers

    private void submit(GoroutineHandle h) {
        runq.offer(h);
        if (!runq.hasWaitingConsumer()) {
            ensureCarriers();
        }
    }

    /** Starts carriers until {@code target} of them are not blocked. */
    private void ensureCarriers() {
        for (;;) {
            int a = alive.get();
            if (stopped || a - blocked.get() >= target) {
                return;
            }
            if (alive.compareAndSet(a, a + 1)) {
                startCarrier();
            }
        }
    }

    /**
     * Starts one carrier, registered in {@link #threads} BEFORE it starts and under the pool's
     * lifecycle lock, so {@link #stop} sees every carrier that will ever run: none starts after
     * it, and one started just before it is already a member (a carrier that registered itself
     * from its own loop could be missed by a concurrent stop and outlive the context: "the
     * language did not complete all polyglot threads").
     */
    private void startCarrier() {
        synchronized (lifecycle) {
            if (stopped) {
                alive.decrementAndGet();
                return;
            }
            Thread[] self = new Thread[1];
            Thread t;
            try {
                t = carrierThreads.apply(() -> loop(self[0]));
            } catch (RuntimeException | Error e) {
                alive.decrementAndGet();
                throw e;
            }
            self[0] = t;
            t.setName("graalgo-carrier-" + t.threadId());
            t.setDaemon(true);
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

    private void loop(Thread self) {
        // Registered by startCarrier; leave() when the loop ends.
        Carrier c = new Carrier(self, slots == null ? null : slots.get());
        CURRENT.set(c);
        try {
            for (;;) {
                Object h = c.next;
                if (h != null) {
                    c.next = null;
                } else {
                    h = runq.poll();
                    if (h == null) {
                        if (stopped) {
                            return;
                        }
                        try {
                            h = idleWait();
                        } catch (InterruptedException ie) {
                            continue; // carriers ignore interrupts; stop() wakes them
                        }
                        if (h == null) {
                            if (stopped || retireSpare()) {
                                return;
                            }
                            continue;
                        }
                    }
                }
                if (h == STOP) {
                    return;
                }
                try {
                    run(c, (GoroutineHandle) h);
                } catch (Throwable t) {
                    if (t instanceof Error e && sched.isTornDown()) {
                        // The context's cancellation or hard exit reached this carrier outside
                        // the goroutine body: the carrier leaves, as every polyglot thread must.
                        stopFromTeardown();
                        throw e;
                    }
                    // The goroutine body catches everything and offers its EXIT token in a
                    // finally block; a throwable here means the scheduler's accounting is
                    // corrupt. Fail loud, as the drainer does: never a silently lost carrier.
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
     * An idle carrier's wait for work (at most {@link #SPARE_IDLE_NANOS}). Inside a context it
     * is Truffle-blocked: a thread-local action interrupts it, runs, and the wait resumes; the
     * context's cancellation or hard exit ends the carrier (and the pool) with its exception.
     */
    private Object idleWait() throws InterruptedException {
        if (!inContext) {
            return runq.poll(SPARE_IDLE_NANOS, TimeUnit.NANOSECONDS);
        }
        try {
            return TruffleSafepoint.setBlockedThreadInterruptibleFunction(null, IDLE_POLL, runq);
        } catch (RuntimeException | Error e) {
            stopFromTeardown();
            throw e;
        }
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
    }

    /** An idle carrier above {@link #target} retires. */
    private boolean retireSpare() {
        for (;;) {
            int a = alive.get();
            if (a - blocked.get() <= target) {
                return false;
            }
            if (alive.compareAndSet(a, a - 1)) {
                return true;
            }
        }
    }

    private void run(Carrier c, GoroutineHandle h) {
        h.carrier = c;
        mount(c, h);
        RUN_STATE.setVolatile(h, RUNNING);
        Continuation cont = (Continuation) h.cont;
        try {
            cont.run();
        } finally {
            unmount(c, h);
        }
        if (cont.isDone()) {
            h.cont = null;
            h.carrier = null;
            return;
        }
        // Yielded in park(): parked unless a permit arrived meanwhile.
        RUN_STATE.setVolatile(h, PARKED);
        if ((boolean) PERMIT.getVolatile(h) && RUN_STATE.compareAndSet(h, PARKED, QUEUED)) {
            submit(h);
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
        s.stackBytes = h.savedStackBytes;
    }

    /** Takes {@code h}'s per-goroutine values back out ({@code state} is the holder's). */
    static void store(GoThreadSlot s, GoroutineHandle h) {
        h.savedG = s.g;
        h.savedStackBytes = s.stackBytes;
        s.g = null;
        s.stackBytes = 0;
    }

    /** Saves the carrier's goroutine-local values into {@code h}. */
    private void unmount(Carrier c, GoroutineHandle h) {
        h.savedState = GoroutineState.install(null);
        if (c.slot != null) {
            store(c.slot, h);
        }
        sched.unmountLocals();
    }

    /** Sentinel that stops one carrier. */
    private static final Object STOP = new Object();

    /**
     * Stops the pool (scheduler teardown): idle carriers exit, a carrier running or blocked under
     * a goroutine exits once that goroutine yields or ends. Returns the carrier threads that may
     * still run, those that left their loop included: the caller joins them.
     */
    List<Thread> stop() {
        synchronized (lifecycle) {
            stopped = true;
            for (int i = threads.size(); i > 0; i--) {
                runq.offer(STOP);
            }
            List<Thread> all = new ArrayList<>(threads);
            leaving.removeIf(left -> !left.isAlive());
            all.addAll(leaving);
            return all;
        }
    }

    /** Carriers alive now (tests). */
    int aliveCarriers() {
        return alive.get();
    }
}

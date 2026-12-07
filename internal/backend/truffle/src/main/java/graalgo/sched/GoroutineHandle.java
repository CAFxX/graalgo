package graalgo.sched;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * One goroutine's scheduling state (ADR-0024): its status, its wake permit, the P it runs on,
 * and — in carrier mode — its continuation and the goroutine-local values a carrier swaps in on
 * mount (ADR-0018).
 *
 * <p>Park/unpark is a permit plus a {@link #status}: an unpark leaves the permit and, when the
 * goroutine is {@link #WAITING}, moves it to {@link #RUNNABLE} by CAS and enqueues it — the CAS
 * decides who enqueues, so a goroutine is in at most one queue. A parker publishes {@link
 * #PARKING} or {@link #WAITING} before it reads the permit again (both sides sequentially
 * consistent), so a wake is never lost.
 */
public final class GoroutineHandle {
    /** Status: in a run queue, or handed a P and about to run. */
    static final int RUNNABLE = 0;
    /** Status: running Go code on a thread that holds a P. */
    static final int RUNNING = 1;
    /** Status: parking (carrier mode: yielding its continuation); an unpark only leaves the permit. */
    static final int PARKING = 2;
    /** Status: parked; an unpark enqueues it. */
    static final int WAITING = 3;
    /** Status (carrier mode): yielding to the global queue (quantum expiry, Gosched). */
    static final int YIELDING = 4;
    /** Status: in a blocking system call ({@code ioEnter}…{@code ioExit}), holding no P. */
    static final int SYSCALL = 5;
    /** Status: its body has returned. */
    static final int DEAD = 6;

    private static final VarHandle STATUS;
    private static final VarHandle PERMIT;
    private static final VarHandle GRANTED;

    /** {@link #granted} of a bound goroutine that unwound (teardown): no P is handed to it. */
    static final P ABANDONED = new P(-1);

    static {
        try {
            MethodHandles.Lookup l = MethodHandles.lookup();
            STATUS = l.findVarHandle(GoroutineHandle.class, "status", int.class);
            PERMIT = l.findVarHandle(GoroutineHandle.class, "permit", boolean.class);
            GRANTED = l.findVarHandle(GoroutineHandle.class, "granted", P.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static final java.util.concurrent.atomic.AtomicLong UNSCHEDULED_IDS =
            new java.util.concurrent.atomic.AtomicLong(1);

    /** The goroutine id gc would print (main is 1). */
    public final long id;
    /** Thread mode: the goroutine's own thread. */
    public volatile Thread thread;

    // ---- scheduling (ADR-0024) ----
    @SuppressWarnings("unused") private volatile int status = RUNNABLE;
    @SuppressWarnings("unused") private volatile boolean permit;
    /** The P this goroutine runs on while it runs (owner thread only). */
    P p;
    /** Link of the global run queue (scheduler lock). */
    GoroutineHandle schedLink;
    /**
     * Waits for a P on its own thread instead of being mounted by a carrier: always in thread
     * mode; in carrier mode while a park or yield cannot unmount, and around a system call.
     * Written before the status that makes it visible to a waker.
     */
    boolean bound;
    /** The thread a {@link #bound} goroutine waits on; written with {@link #bound}. */
    Thread boundThread;
    /**
     * The P handed to a {@link #bound} goroutine (published by CAS before its thread is
     * unparked), or {@link #ABANDONED} once it unwound without one.
     */
    @SuppressWarnings("unused") private volatile P granted;

    /**
     * The context thread-local slot of the thread running this goroutine (its carrier's, or its
     * own thread's), where that thread's compiled polls keep their last-seen epoch; null outside
     * a context (language-less polls keep it in {@code Safepoint}'s thread-local). Owner thread.
     */
    graalgo.language.GoThreadSlot pollSlot;

    // ---- carrier mode (Carriers, ADR-0018) ----
    /** The goroutine's continuation; null once its body has returned. */
    Object cont;
    /** The carrier running (or, bound, blocked under) this goroutine; owner thread. */
    Carriers.Carrier carrier;
    /** A Truffle-blocked park ended by an interrupt (see Carriers#interruptiblePark). */
    boolean parkInterrupted;
    /** Backoff after a refused yield (Carriers#tryYield); zero when none is remembered. */
    long yieldBackoffNanos;
    long yieldRetryNanos;
    /** Goroutine-local values swapped on mount/unmount. */
    graalgo.runtime.GoroutineState savedState;
    graalgo.go.runtime.G savedG;
    int savedStackBytes;
    /** Live-list links (SchedulerCore#liveList, quiescence lock). */
    GoroutineHandle liveNext;
    GoroutineHandle livePrev;

    // ---- park bookkeeping (owner thread) ----
    /** Parks and yields so far: JFR samples 1 in 1024 quantum parks by it. */
    public long parks;
    public volatile graalgo.jfr.ParkReason parkReason;
    public volatile long parkStartNanos;
    public volatile long ioStartNanos;
    public volatile graalgo.jfr.GoroutineParkEvent ioParkEvent;
    public volatile long startNanos;
    /** End of the current slice: the poll after it yields (GG-SCHED-0007). */
    volatile long quantumDeadlineNanos;
    /** Depth of disablePreemption sections. */
    int preemptOff;
    /** Runs on the goroutine right after the park it was registered for resumes. */
    Runnable wakeAction;
    /** Between ioEnter and ioExit. */
    boolean inIo;
    /** gc's wait reason while parked (deadlock dump). */
    volatile String waitReason;
    /** Parked on the netpoller: woken from outside the scheduler, never part of a deadlock. */
    volatile boolean externalWake;
    volatile boolean system;
    volatile boolean isMain;

    GoroutineHandle(long id) {
        this.id = id;
    }

    /** A handle outside any scheduler (tests, tools). */
    GoroutineHandle() {
        this(UNSCHEDULED_IDS.getAndIncrement());
    }

    int status() {
        return (int) STATUS.getVolatile(this);
    }

    void setStatus(int s) {
        STATUS.setVolatile(this, s);
    }

    boolean casStatus(int expect, int next) {
        return STATUS.compareAndSet(this, expect, next);
    }

    /** Leaves the wake permit; true when one was already pending. */
    boolean offerPermit() {
        return (boolean) PERMIT.getAndSet(this, true);
    }

    /** Consumes the wake permit; true when one was pending. */
    boolean takePermit() {
        return (boolean) PERMIT.getAndSet(this, false);
    }

    boolean hasPermit() {
        return (boolean) PERMIT.getVolatile(this);
    }

    void clearPermit() {
        PERMIT.setVolatile(this, false);
    }

    /** Hands {@code p} to this bound goroutine; false when it abandoned its wait. */
    boolean offerGrant(P p) {
        return GRANTED.compareAndSet(this, (P) null, p);
    }

    /** The granted P, taken (null when none was granted yet). */
    P takeGrant() {
        P p = (P) GRANTED.getVolatile(this);
        if (p == null || p == ABANDONED) {
            return null;
        }
        GRANTED.setVolatile(this, (P) null);
        return p;
    }

    /** Whether a P waits to be taken (the bound wait's condition). */
    boolean hasGrant() {
        P p = (P) GRANTED.getVolatile(this);
        return p != null && p != ABANDONED;
    }

    /**
     * The wait ends without a P (teardown): no grant is accepted from now on. Returns the P
     * granted meanwhile, which the caller must hand on, or null.
     */
    P abandonGrant() {
        P p = (P) GRANTED.compareAndExchange(this, (P) null, ABANDONED);
        if (p == null || p == ABANDONED) {
            return null;
        }
        GRANTED.setVolatile(this, ABANDONED);
        return p;
    }
}

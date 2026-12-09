package graalgo.sched;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * One goroutine's scheduling state (ADR-0024): its status, its wake permit, the P it runs on,
 * and — in carrier mode — its continuation and the goroutine-local values a carrier swaps in on
 * mount (ADR-0018).
 *
 * <p>Park/unpark is a permit plus a {@link #status}, both in one atomic word: an unpark leaves
 * the permit and, when the goroutine is {@link #WAITING}, claims the wake ({@link #claimWake}: the
 * CAS from {@code WAITING} with the permit to {@link #RUNNABLE}, which consumes the permit) and
 * enqueues it — the CAS decides who enqueues, so a goroutine is in at most one queue. A parker
 * publishes {@link #PARKING} or {@link #WAITING} before it reads the permit again (both sides
 * sequentially consistent), so a wake is never lost. The protocol's multi-step moves are {@link
 * #offerAndClaim}, {@link #beginPark} and {@link #publishAndClaim}, each with a pause between its
 * steps through which a test explores every interleaving.
 *
 * <p>One word, not two, because {@code WAITING} recurs: with the permit in a word of its own, a
 * waker (or the parker's carrier) that read "permit pending" and then lost the CPU could win the
 * {@code WAITING → RUNNABLE} CAS of the goroutine's NEXT wait, after the wake it carried had
 * already been served and its permit consumed — a spurious resume, after which the goroutine
 * registers its still-registered wait again and is woken twice (BUG-0350). The claim CAS
 * requires the permit in the same word, and a {@code WAITING} word holds a permit only for a
 * wake not served yet.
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

    /** The permit bit of {@link #state}, beside the status. */
    private static final int PERMIT = 8;
    private static final int STATUS_MASK = PERMIT - 1;

    private static final VarHandle STATE;
    private static final VarHandle GRANTED;

    /** {@link #granted} of a bound goroutine that unwound (teardown): no P is handed to it. */
    static final P ABANDONED = new P(-1);

    static {
        try {
            MethodHandles.Lookup l = MethodHandles.lookup();
            STATE = l.findVarHandle(GoroutineHandle.class, "state", int.class);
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
    /** The status, and the {@link #PERMIT} bit of a wake not consumed yet. */
    @SuppressWarnings("unused") private volatile int state = RUNNABLE;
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
    /**
     * Foreign-call brackets entered and not yet ended (ADR-0026 §4): a callback into Go keeps its
     * level, a call out of the callback opens the next one.
     */
    int foreignDepth;
    /** In the foreign part of the innermost bracket: no Go code runs, the P may be retaken. */
    boolean inForeign;
    /** The sequence number the innermost foreign part published on its P, or 0. */
    long foreignSeq;
    /**
     * The thread blocked under this goroutine's outermost bracket, or null: the run's end
     * interrupts it ({@link SchedulerCore#terminate}).
     */
    volatile Thread foreignThread;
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
        return (int) STATE.getVolatile(this) & STATUS_MASK;
    }

    /** Moves to status {@code s}; a pending permit stays pending. */
    void setStatus(int s) {
        int old;
        do {
            old = (int) STATE.getVolatile(this);
        } while (!STATE.compareAndSet(this, old, s | (old & PERMIT)));
    }

    /** The pause between the two steps of a half of the wake protocol, outside tests. */
    static final Runnable NO_PAUSE = () -> { };

    /** What {@link #offerAndClaim} did with a wake. */
    enum Wake {
        /** Claimed: the goroutine was parked, and the caller enqueues it. */
        ENQUEUE,
        /** Left as a permit: not parked yet, or its parker's re-check claimed it first. */
        LEFT,
        /** A permit was already pending: two wakes of one wait. */
        TWICE
    }

    /**
     * The waker's half: leaves the wake permit, then claims the wake of a parked goroutine.
     * {@code pause} runs between the two.
     */
    Wake offerAndClaim(Runnable pause) {
        if (((int) STATE.getAndBitwiseOr(this, PERMIT) & PERMIT) != 0) {
            return Wake.TWICE;
        }
        pause.run();
        return claimWake(RUNNABLE) ? Wake.ENQUEUE : Wake.LEFT;
    }

    /**
     * The start of a carrier-mode park: false when a permit left before it is taken (nothing to
     * wait for), else publishes {@link #PARKING}. {@code pause} runs between the two.
     */
    boolean beginPark(Runnable pause) {
        if (takePermit()) {
            return false;
        }
        pause.run();
        setStatus(PARKING);
        return true;
    }

    /**
     * The parker's half, run by whoever parks it (its carrier once it is unmounted, or its own
     * thread in a bound wait): publishes {@link #WAITING}, then claims a wake that arrived on
     * the way, to {@code next} as {@link #claimWake}. {@code pause} runs between the two: from
     * then on a waker may claim the wake, and the goroutine run and park again, before this
     * claim is made.
     */
    boolean publishAndClaim(int next, Runnable pause) {
        setStatus(WAITING);
        pause.run();
        return claimWake(next);
    }

    /** Consumes the wake permit; true when one was pending. */
    private boolean takePermit() {
        return ((int) STATE.getAndBitwiseAnd(this, ~PERMIT) & PERMIT) != 0;
    }

    boolean hasPermit() {
        return ((int) STATE.getVolatile(this) & PERMIT) != 0;
    }

    /**
     * Parked with no wake pending. One read of the word: with the status and the permit read in
     * turn, a waker's claim between the two shows a goroutine it has just woken as parked.
     */
    boolean parkedUnwoken() {
        return (int) STATE.getVolatile(this) == WAITING;
    }

    /**
     * Claims the wake of a parked goroutine: {@link #WAITING} with a pending permit moves to
     * {@code next} ({@link #RUNNABLE}: the caller enqueues it; {@link #RUNNING}: a bound parker
     * keeps its P), the permit consumed. False when the goroutine is not parked or no wake is
     * pending — or another thread claimed it first.
     */
    private boolean claimWake(int next) {
        return STATE.compareAndSet(this, WAITING | PERMIT, next);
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

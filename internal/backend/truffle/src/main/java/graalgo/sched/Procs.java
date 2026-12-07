package graalgo.sched;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * The scheduler's processors and run queues (ADR-0024; gc's {@code proc.go}): who runs next,
 * on which P, and how idle Ps are woken.
 *
 * <p>A thread runs Go code only while it holds a P; {@link #acquireIdle} hands out only Ps whose
 * id is below the cap, so at most {@code cap} goroutines run at once (GG-SCHED-0009's
 * obligation, structurally). Order on a P: {@link P#runnext}, the P's ring, the global queue
 * (a batch), stealing half of another P's ring; every 61st decision looks at the global queue
 * first, so nothing waits behind an unbounded stream.
 *
 * <p>Wake-up protocol (gc's spinning Ms): work placed where an idle P could run it calls
 * {@link #wakep}; in carrier mode that starts one <em>spinning</em> carrier at a time. A
 * spinner that finds nothing idles its P, drops its spinning count and then re-checks every
 * queue; a pusher pushes and then reads the spinning count. Both sides are sequentially
 * consistent (volatile ring tails, the lock, atomics), so either the spinner sees the work or
 * the pusher sees no spinner and wakes one.
 */
final class Procs {
    /** How many goroutines one global-queue visit moves to the ring, at most. */
    private static final int GLOBAL_BATCH = P.RING / 2;
    /** Rounds over all Ps a thief makes (gc's stealTries). */
    private static final int STEAL_ROUNDS = 4;

    /** Starts a carrier with a P (carrier mode); null in thread mode. */
    interface MStarter {
        /**
         * Runs P {@code p} on an idle or new carrier: {@code first} runs first (or null), and a
         * {@code spinning} carrier was counted in {@link #nspinning} by the caller.
         */
        void startM(P p, GoroutineHandle first, boolean spinning);
    }

    /** Guards P states, the idle set, the global queue and the counters below. */
    final Object lock = new Object();
    private final SchedulerCore sched;
    private final MStarter starter;
    private final long quantumNanos;
    final P[] all;
    /** Usable Ps: ids below it (min(GOMAXPROCS, ncpu)). Written under the lock. */
    private volatile int cap;
    /** Idle Ps (state IDLE). Written under the lock. */
    private volatile int npidle;
    /** Ps in state HELD. Lock. */
    private int held;
    private int maxHeld;
    /** P acquisitions so far: a goroutine ran between two equal readings only if it changed. Lock. */
    private long acquireEpoch;
    /** Spinning carriers: looking for work to steal with a P in hand. */
    final AtomicInteger nspinning = new AtomicInteger();

    // The global queue (lock): an intrusive FIFO through GoroutineHandle#schedLink.
    private GoroutineHandle ghead;
    private GoroutineHandle gtail;
    /** Global queue length; written under the lock, read without it as a hint. */
    private volatile int gsize;

    /** Statistics (lock): global puts, carriers woken to spin. */
    private long globalPuts;
    private long spinnerStarts;

    Procs(SchedulerCore sched, int nprocs, int cap, long quantumNanos, MStarter starter) {
        this.sched = sched;
        this.starter = starter;
        this.quantumNanos = quantumNanos;
        this.all = new P[nprocs];
        for (int i = 0; i < nprocs; i++) {
            P p = new P(i);
            p.state = i < cap ? P.IDLE : P.RETIRED;
            all[i] = p;
        }
        this.cap = cap;
        this.npidle = cap;
    }

    int cap() {
        return cap;
    }

    // ------------------------------------------------------------------ queues

    /** Appends {@code g} to the global queue. */
    void putGlobal(GoroutineHandle g) {
        synchronized (lock) {
            linkGlobal(g);
        }
    }

    private void linkGlobal(GoroutineHandle g) {
        g.schedLink = null;
        if (gtail == null) {
            ghead = g;
        } else {
            gtail.schedLink = g;
        }
        gtail = g;
        gsize++;
        globalPuts++;
    }

    boolean globalEmpty() {
        return gsize == 0;
    }

    /**
     * Holder of {@code p}: takes the global queue's head and moves up to {@code max - 1} more
     * into the ring (gc globrunqget: a fair share, {@code size / cap + 1}).
     */
    private GoroutineHandle globalGet(P p, int max) {
        synchronized (lock) {
            int n = gsize;
            if (n == 0) {
                return null;
            }
            n = Math.min(Math.min(n, n / cap + 1), max);
            GoroutineHandle g = unlinkGlobal();
            for (int i = 1; i < n; i++) {
                if (!p.push(unlinkGlobal())) {
                    throw new AssertionError("graalgo.sched: global batch overflowed P" + p.id + "'s ring");
                }
            }
            return g;
        }
    }

    private GoroutineHandle unlinkGlobal() {
        GoroutineHandle g = ghead;
        ghead = g.schedLink;
        if (ghead == null) {
            gtail = null;
        }
        g.schedLink = null;
        gsize--;
        return g;
    }

    /**
     * Holder of {@code p}: appends {@code g} to the ring; a full ring moves its older half and
     * {@code g} to the global queue (gc runqputslow).
     */
    void putLocal(P p, GoroutineHandle g) {
        while (!p.push(g)) {
            GoroutineHandle[] batch = new GoroutineHandle[P.RING / 2 + 1];
            int n = p.takeHalfForOverflow(batch);
            if (n > 0) {
                batch[n] = g;
                synchronized (lock) {
                    for (int i = 0; i <= n; i++) {
                        linkGlobal(batch[i]);
                    }
                }
                return;
            }
        }
    }

    /**
     * Holder of {@code p}: {@code g} became runnable because the goroutine running on {@code p}
     * woke it. {@code next}: it runs next on this P (gc runnext; the previous one moves to the
     * ring); else it goes to the ring. Work another P could run wakes one. The handoff window of
     * runnext ({@link SchedulerCore#HANDOFF_WINDOW_NANOS}) starts with every new occupant: a wake
     * that replaces an older one gets the whole window, as the first one did.
     */
    void ready(P p, GoroutineHandle g, boolean next) {
        if (next) {
            GoroutineHandle old = p.runnext;
            p.runnext = g;
            p.runnextSinceNanos = System.nanoTime();
            if (old == null) {
                return;
            }
            g = old;
        }
        putLocal(p, g);
        wakep();
    }

    /** Holder of {@code p}: {@link P#runnext} waited too long; it goes to the ring, stealable. */
    void flushRunnext(P p) {
        GoroutineHandle g = p.runnext;
        if (g != null) {
            p.runnext = null;
            putLocal(p, g);
            wakep();
        }
    }

    /** Whether any ring or the global queue holds work (a racy hint, sequentially consistent reads). */
    boolean anyQueuedWork() {
        if (gsize != 0) {
            return true;
        }
        for (P p : all) {
            if (p.localSize() > 0) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ choosing work

    /**
     * Holder of {@code p}: the next goroutine to run on it, or null (gc findRunnable without
     * blocking); {@code steal} allows taking from other Ps' rings. Starts the goroutine's slice.
     * Package-private for the queue-order model test.
     */
    GoroutineHandle takeWork(P p, boolean steal) {
        GoroutineHandle g;
        if (++p.schedTick % 61 == 0 && gsize != 0 && (g = globalGet(p, 1)) != null) {
            return startSlice(p, g, false);
        }
        g = p.runnext;
        if (g != null) {
            p.runnext = null;
            return startSlice(p, g, true);
        }
        g = p.pop();
        if (g == null && gsize != 0) {
            g = globalGet(p, GLOBAL_BATCH);
        }
        if (g == null && steal) {
            g = stealWork(p);
        }
        return g == null ? null : startSlice(p, g, false);
    }

    /** Holder of {@code p}, ring empty: half of some other P's ring, or null. */
    private GoroutineHandle stealWork(P p) {
        int n = all.length;
        if (n == 1) {
            return null;
        }
        for (int round = 0; round < STEAL_ROUNDS; round++) {
            int start = ThreadLocalRandom.current().nextInt(n);
            for (int i = 0; i < n; i++) {
                P victim = all[(start + i) % n];
                if (victim != p) {
                    GoroutineHandle g = p.stealFrom(victim);
                    if (g != null) {
                        return g;
                    }
                }
            }
        }
        return null;
    }

    /**
     * The quantum of {@code g}, about to run on {@code p}: a goroutine taken from runnext
     * inherits the rest of the running slice (gc inheritTime; a ping-ponging pair yields at the
     * quantum like one goroutine), anything else starts a fresh one.
     */
    private GoroutineHandle startSlice(P p, GoroutineHandle g, boolean fromRunnext) {
        long now = System.nanoTime();
        if (!fromRunnext || p.sliceDeadlineNanos - now <= 0) {
            p.sliceDeadlineNanos = now + quantumNanos;
        }
        g.quantumDeadlineNanos = p.sliceDeadlineNanos;
        p.dispatches++;
        return g;
    }

    /**
     * Carrier mode: the next goroutine for carrier {@code c} to run on {@code c.p}, or null when
     * the carrier no longer holds a P (it idled, retired or granted it). Never blocks.
     */
    GoroutineHandle findRunnable(Carriers.Carrier c) {
        for (;;) {
            P p = c.p;
            if (!sched.dispatchAllowed()) {
                dropSpinning(c);
                c.p = release(p, null);
                return null;
            }
            if (p.id >= cap) {
                dropSpinning(c);
                c.p = null;
                retire(p);
                return null;
            }
            boolean steal = c.spinning || 2 * nspinning.get() < cap - npidle;
            if (steal && !c.spinning) {
                c.spinning = true;
                nspinning.incrementAndGet();
            }
            GoroutineHandle g = takeWork(p, steal);
            if (g != null) {
                if (c.spinning) {
                    // gc resetspinning: the last spinner to find work wakes another, so that
                    // parallelism ramps up while work keeps arriving.
                    c.spinning = false;
                    if (nspinning.decrementAndGet() == 0) {
                        wakep();
                    }
                }
                return g;
            }
            P q = release(p, c);
            c.p = q;
            if (q == null) {
                return null;
            }
        }
    }

    private void dropSpinning(Carriers.Carrier c) {
        if (c.spinning) {
            c.spinning = false;
            nspinning.decrementAndGet();
        }
    }

    /**
     * The calling thread gives up {@code p} (it blocks, or its goroutine ended in thread mode):
     * the P runs its next goroutine elsewhere — granted to a bound one, or on another carrier —
     * or goes idle (gc handoffp).
     */
    void schedule(P p) {
        while (p != null) {
            if (!sched.dispatchAllowed()) {
                release(p, null);
                return;
            }
            if (p.id >= cap) {
                retire(p);
                return;
            }
            GoroutineHandle g = takeWork(p, true);
            if (g == null) {
                p = release(p, null);
            } else if (dispatchElsewhere(p, g)) {
                return;
            }
        }
    }

    /**
     * Runs {@code g} on {@code p}, held by the caller, on another thread; false when {@code g}
     * is a bound goroutine that unwound meanwhile (the caller keeps {@code p}). When no carrier
     * can be started (a closing context refuses threads), {@code g} goes back to the global
     * queue and {@code p} goes idle before the failure propagates (unless the program is
     * ending: {@link SchedulerCore#ending}): neither is lost, and the deadlock check still sees
     * every P that is really held.
     */
    private boolean dispatchElsewhere(P p, GoroutineHandle g) {
        if (g.bound) {
            return grant(g, p);
        }
        try {
            starter.startM(p, g, false);
        } catch (RuntimeException | Error e) {
            putGlobal(g);
            idleAfterFailedStart(p);
            // A closing context refusing threads is expected while the program ends: the caller
            // (a carrier's own loop, among others) must not take it for a broken scheduler.
            if (!sched.ending()) {
                throw e;
            }
        }
        return true;
    }

    /**
     * {@code p}, just taken for a carrier that could not be started, goes idle unconditionally
     * (unlike {@link #release}, which may hand a P back to retry: no caller is left to run it).
     */
    private void idleAfterFailedStart(P p) {
        if (giveBack(p) == 0) {
            sched.requestCheckdead();
        }
    }

    /**
     * Hands P {@code p}, held by the caller, to the bound goroutine {@code g}: published, then its
     * thread unparked (the wake-after-publish order of GG-WAKE-0004). False when {@code g}
     * abandoned its wait (it unwound in a teardown): the caller keeps {@code p}.
     */
    boolean grant(GoroutineHandle g, P p) {
        if (!g.offerGrant(p)) {
            return false;
        }
        LockSupport.unpark(g.boundThread);
        return true;
    }

    /**
     * The holder of {@code p} found no work: {@code p} goes idle, unless the global queue has
     * work (then {@code p} is returned to try again). A carrier {@code c} drops its spinning
     * state; then every queue is re-checked and, if work appeared, an idle P is taken again
     * (returned; spinning again for a carrier). When no P is held any more, the deadlock check
     * runs (gc checkdead).
     */
    P release(P p, Carriers.Carrier c) {
        boolean allowed = sched.dispatchAllowed();
        int nowHeld;
        boolean retired;
        synchronized (lock) {
            if (p.state != P.HELD) {
                throw new AssertionError("graalgo.sched: P" + p.id + " released in state " + p.state);
            }
            // GOMAXPROCS may have been lowered since the holder checked the cap: a P at or
            // above it retires (an idle one would be handed out above the cap).
            retired = p.id >= cap;
            if (!retired && allowed && gsize != 0) {
                return p;
            }
            // Only while dispatch is stopped (process exit) or when retiring can the P still
            // hold work: it moves to the global queue, where another P (or terminate) finds it.
            moveLocalToGlobalLocked(p);
            p.state = retired ? P.RETIRED : P.IDLE;
            held--;
            if (!retired) {
                npidle++;
            }
            nowHeld = held;
        }
        boolean wasSpinning = c != null && c.spinning;
        if (wasSpinning) {
            c.spinning = false;
            nspinning.decrementAndGet();
        }
        // The wake-up protocol's re-check (gc findRunnable after dropping spinning): only a
        // carrier that was spinning re-checks, and it spins again, so the spinner count never
        // grows past what findRunnable's bound admitted (gc: at most half the busy Ps). A
        // carrier that was not spinning was never counted on by a pusher: it just stops. The
        // hand-off path ({@code c == null}: schedule, wakep in thread mode) keeps the re-check.
        if (allowed && (c == null || wasSpinning) && anyQueuedWork()) {
            P q = acquireIdle();
            if (q != null) {
                if (wasSpinning) {
                    c.spinning = true;
                    nspinning.incrementAndGet();
                }
                return q;
            }
        }
        if (nowHeld == 0) {
            sched.requestCheckdead();
        }
        return null;
    }

    /**
     * {@code p}'s id is no longer below the cap (GOMAXPROCS lowered): its holder retires it, and
     * its queued goroutines move to the global queue.
     */
    void retire(P p) {
        int nowHeld = giveBack(p);
        wakep();
        if (nowHeld == 0) {
            sched.requestCheckdead();
        }
    }

    /**
     * The holder gives {@code p} back without looking for work: its queued goroutines move to the
     * global queue, and it goes idle — or retired, when its id is not below the cap. Returns the
     * Ps still held.
     */
    private int giveBack(P p) {
        synchronized (lock) {
            if (p.state != P.HELD) {
                throw new AssertionError("graalgo.sched: P" + p.id + " given back in state " + p.state);
            }
            moveLocalToGlobalLocked(p);
            // GOMAXPROCS may have been raised again since the holder saw the lower cap: a P
            // below it stays usable.
            if (p.id < cap) {
                p.state = P.IDLE;
                npidle++;
            } else {
                p.state = P.RETIRED;
            }
            held--;
            return held;
        }
    }

    /** Holder of {@code p}, lock held: its runnext and ring go to the global queue. */
    private void moveLocalToGlobalLocked(P p) {
        GoroutineHandle g = p.runnext;
        if (g != null) {
            p.runnext = null;
            linkGlobal(g);
        }
        while ((g = p.pop()) != null) {
            linkGlobal(g);
        }
    }

    // ------------------------------------------------------------------ idle Ps

    /** An idle P, now held by the caller, or null. */
    P acquireIdle() {
        if (npidle == 0) {
            return null;
        }
        synchronized (lock) {
            for (P p : all) {
                if (p.state == P.IDLE) {
                    if (p.id >= cap) {
                        throw new AssertionError("graalgo.sched: idle P" + p.id + " above cap " + cap);
                    }
                    p.state = P.HELD;
                    npidle--;
                    held++;
                    acquireEpoch++;
                    if (held > maxHeld) {
                        maxHeld = held;
                    }
                    return p;
                }
            }
            return null;
        }
    }

    /**
     * Work was placed where another P could run it: wakes an idle P (gc wakep). Carrier mode:
     * starts one spinning carrier unless one already spins; thread mode: the idle P runs its
     * next goroutine right away (granted to it). A carrier that cannot be started is not thrown
     * to the caller, which may hold the goroutine it just dequeued ({@link #findRunnable}): the
     * failure is reported and ends the program.
     */
    void wakep() {
        if (npidle == 0 || !sched.dispatchAllowed()) {
            return;
        }
        if (starter == null) {
            P p = acquireIdle();
            if (p != null) {
                schedule(p);
            }
            return;
        }
        if (nspinning.get() != 0 || !nspinning.compareAndSet(0, 1)) {
            return;
        }
        P p = acquireIdle();
        if (p == null) {
            nspinning.decrementAndGet();
            return;
        }
        synchronized (lock) {
            spinnerStarts++;
        }
        try {
            starter.startM(p, null, true);
        } catch (RuntimeException | Error e) {
            // No carrier could be started (a closing context refuses threads): the P and the
            // spinner count go back, or no later wake would ever start one again.
            nspinning.decrementAndGet();
            idleAfterFailedStart(p);
            sched.reportServiceFailure("carrier start", e); // dropped while the program ends
        }
    }

    /**
     * {@code runtime.GOMAXPROCS}: Ps at or above the new cap retire (an idle one now, a held one
     * at its holder's next scheduling decision); Ps below it become idle and are woken.
     */
    void setCap(int n) {
        int raised = 0;
        synchronized (lock) {
            cap = n;
            for (P p : all) {
                if (p.id >= n && p.state == P.IDLE) {
                    p.state = P.RETIRED;
                    npidle--;
                } else if (p.id < n && p.state == P.RETIRED) {
                    p.state = P.IDLE;
                    npidle++;
                    raised++;
                }
            }
        }
        for (int i = 0; i < raised && anyQueuedWork(); i++) {
            wakep();
        }
    }

    // ------------------------------------------------------------------ deadlock check support

    /** The acquisition epoch when no P is held, else -1. */
    long quiescentEpoch() {
        synchronized (lock) {
            return held == 0 ? acquireEpoch : -1;
        }
    }

    /**
     * Lock held: still no P held, none acquired since {@code epoch}, and no goroutine queued
     * anywhere.
     */
    boolean stillQuiescentLocked(long epoch) {
        if (held != 0 || acquireEpoch != epoch || gsize != 0) {
            return false;
        }
        for (P p : all) {
            if (p.runnext != null || p.localSize() != 0) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ statistics

    /** Highest number of Ps held at once. */
    int maxHeld() {
        synchronized (lock) {
            return maxHeld;
        }
    }

    /** Ps held now (tests). */
    int held() {
        synchronized (lock) {
            return held;
        }
    }

    /** {@code dispatches=N steals=N globalPuts=N spinners=N} (racy totals, for A/B and tests). */
    String stats() {
        long dispatches = 0;
        long steals = 0;
        for (P p : all) {
            dispatches += p.dispatches;
            steals += p.steals;
        }
        synchronized (lock) {
            return "dispatches=" + dispatches + " steals=" + steals + " globalPuts=" + globalPuts
                    + " spinners=" + spinnerStarts;
        }
    }
}

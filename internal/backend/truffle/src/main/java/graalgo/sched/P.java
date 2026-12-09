package graalgo.sched;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * A processor (gc's P, ADR-0024): the right to run Go code, and its local run queue.
 *
 * <p>The local queue is gc's {@code runq}: a ring of {@link #RING} entries that only the P's
 * holder pushes to (at the tail) and that the holder and thieves take from (at the head, by
 * CAS). A thief copies the entries it wants before its CAS claims them, so an entry is taken
 * exactly once: the holder can overwrite a slot only after the head has moved past it, which
 * fails every older claim on that slot. {@link #runnext} is the holder's alone (never stolen):
 * the goroutine its last running goroutine woke, which runs next on this P (gc's runnext).
 *
 * <p>Holder-only fields need no synchronization: a P changes holder only through the
 * scheduler lock or a grant (a volatile write read before the new holder touches the P).
 */
final class P {
    /** Ring capacity (gc's 256): bounds the work one P can hoard. A power of two. */
    static final int RING = 256;
    private static final int MASK = RING - 1;

    /** States, guarded by the scheduler lock ({@link Procs#lock}). */
    static final int IDLE = 0;
    static final int HELD = 1;
    static final int RETIRED = 2;

    private static final VarHandle HEAD;
    private static final VarHandle TAIL;
    private static final VarHandle FOREIGN;
    private static final VarHandle FOREIGN_SINCE;

    static {
        try {
            MethodHandles.Lookup l = MethodHandles.lookup();
            HEAD = l.findVarHandle(P.class, "head", int.class);
            TAIL = l.findVarHandle(P.class, "tail", int.class);
            FOREIGN = l.findVarHandle(P.class, "foreign", long.class);
            FOREIGN_SINCE = l.findVarHandle(P.class, "foreignSince", long.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    final int id;
    private final GoroutineHandle[] ring = new GoroutineHandle[RING];
    /** Next entry to take; advanced by CAS (holder and thieves). Wraps: compare by difference. */
    @SuppressWarnings("unused") private volatile int head;
    /** Next free slot; written by the holder only. */
    @SuppressWarnings("unused") private volatile int tail;

    /** The goroutine to run next on this P (holder only). */
    GoroutineHandle runnext;
    /** When {@link #runnext} was set, {@code nanoTime} (holder only). */
    long runnextSinceNanos;
    /** The quantum deadline of the slice this P is running (holder only). */
    long sliceDeadlineNanos;
    /** Scheduling decisions taken on this P (holder only): every 61st looks at the global queue first. */
    int schedTick;

    /** {@link #IDLE}, {@link #HELD} or {@link #RETIRED}; scheduler lock. */
    int state;

    /** Goroutines stolen by this P's holders (racy statistics). */
    long steals;
    /** Goroutines dispatched on this P (racy statistics). */
    long dispatches;

    /**
     * The foreign-call word (ADR-0026 §4, gc's {@code _Psyscall}): 0 while the holder runs Go
     * code, else the sequence number of the foreign call its goroutine is in. The holder publishes
     * it ({@link #publishForeign}); one compare-and-set to 0 ({@link #claimForeign}) then decides
     * the call's end: the holder's exit keeps the P, the monitor's retake takes it. Sequence
     * numbers never repeat on a P, so a retake decided on an earlier call fails.
     */
    @SuppressWarnings("unused") private volatile long foreign;
    /** When the call of {@link #foreign} began, {@code nanoTime}; written before it. */
    @SuppressWarnings("unused") private volatile long foreignSince;
    /** The last foreign-call sequence number issued on this P (holder only). */
    private long lastSeq;

    P(int id) {
        this.id = id;
    }

    /**
     * Holder: its goroutine enters a foreign call at {@code now}; returns the call's sequence
     * number. The word's store is sequentially consistent: the monitor's sleep protocol reads its
     * flag after it ({@link Sysmon#noteForeign}).
     */
    long publishForeign(long now) {
        long seq = ++lastSeq;
        FOREIGN_SINCE.setRelease(this, now);
        FOREIGN.setVolatile(this, seq);
        return seq;
    }

    /** The sequence number of the foreign call under way, or 0 (any thread). */
    long foreignSeq() {
        return (long) FOREIGN.getVolatile(this);
    }

    /** When the call under way began; read after {@link #foreignSeq} (any thread). */
    long foreignSince() {
        return (long) FOREIGN_SINCE.getAcquire(this);
    }

    /**
     * Ends foreign call {@code seq}: true for the one caller that wins it — the holder's exit
     * (it keeps the P) or the monitor's retake (it owns the P now and hands it on) — false when
     * the other won or {@code seq} is not the call under way.
     */
    boolean claimForeign(long seq) {
        return FOREIGN.compareAndSet(this, seq, 0L);
    }

    /** Ring entries now (racy for non-holders; exact for the holder at quiescence). */
    int localSize() {
        int t = (int) TAIL.getVolatile(this);
        int h = (int) HEAD.getVolatile(this);
        return t - h;
    }

    /**
     * Holder: appends {@code g}; false when the ring is full (the caller moves half of it to the
     * global queue, {@link #takeHalfForOverflow}, and retries). The tail store is volatile
     * (sequentially consistent): a pusher's later read of the spinning count is ordered after it
     * (the wake-up protocol, {@link Procs#wakep}).
     */
    boolean push(GoroutineHandle g) {
        int h = (int) HEAD.getAcquire(this);
        int t = (int) TAIL.getOpaque(this);
        if (t - h >= RING) {
            return false;
        }
        ring[t & MASK] = g;
        TAIL.setVolatile(this, t + 1);
        return true;
    }

    /** Holder: takes the oldest ring entry, or null. */
    GoroutineHandle pop() {
        for (;;) {
            int h = (int) HEAD.getAcquire(this);
            int t = (int) TAIL.getOpaque(this);
            if (t == h) {
                return null;
            }
            GoroutineHandle g = ring[h & MASK];
            if (HEAD.compareAndSet(this, h, h + 1)) {
                ring[h & MASK] = null; // the slot is the holder's again: a taken entry is not retained
                return g;
            }
        }
    }

    /**
     * Holder, ring full: claims the older half into {@code batch} (gc runqputslow). Returns the
     * count, or 0 when a thief moved the head meanwhile (the ring is no longer full: retry the
     * push).
     */
    int takeHalfForOverflow(GoroutineHandle[] batch) {
        int h = (int) HEAD.getAcquire(this);
        int t = (int) TAIL.getOpaque(this);
        int n = (t - h) / 2;
        if (n != RING / 2) {
            return 0;
        }
        for (int i = 0; i < n; i++) {
            batch[i] = ring[(h + i) & MASK];
        }
        if (!HEAD.compareAndSet(this, h, h + n)) {
            return 0;
        }
        for (int i = 0; i < n; i++) {
            ring[(h + i) & MASK] = null; // claimed: the caller's batch owns them now
        }
        return n;
    }

    /**
     * Holder of this P, whose ring is empty: steals half of {@code victim}'s ring into this
     * one and returns one of the stolen goroutines to run now, or null when there was nothing
     * to steal. Lock-free: a failed claim means another taker made progress. The victim's claimed
     * slots keep their (stale) references until its holder takes or overwrites them: a thief
     * cannot clear them, the holder may already have refilled them. That retention is bounded by
     * {@link #RING} per P.
     */
    GoroutineHandle stealFrom(P victim) {
        int myTail = (int) TAIL.getOpaque(this);
        int n;
        for (;;) {
            int h = (int) HEAD.getAcquire(victim);
            int t = (int) TAIL.getAcquire(victim);
            n = t - h;
            n -= n / 2;
            if (n <= 0) {
                return null;
            }
            if (n > RING / 2) {
                continue; // head and tail read at different moments: read again
            }
            for (int i = 0; i < n; i++) {
                ring[(myTail + i) & MASK] = victim.ring[(h + i) & MASK];
            }
            if (HEAD.compareAndSet(victim, h, h + n)) {
                break;
            }
        }
        steals += n;
        n--;
        GoroutineHandle g = ring[(myTail + n) & MASK];
        ring[(myTail + n) & MASK] = null; // it runs now: this slot lies beyond the tail
        if (n > 0) {
            TAIL.setVolatile(this, myTail + n);
        }
        return g;
    }
}

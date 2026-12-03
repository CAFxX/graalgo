package graalgo.runtime;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;

import graalgo.sched.GoroutineHandle;
import graalgo.sched.SchedulerCore;
import graalgo.jfr.ChannelOp;
import graalgo.jfr.JfrEvents;
import graalgo.jfr.ParkReason;

/**
 * A single {@code select} operation (P2-M2, WS B; GG-0074 chan slice), after gc's
 * {@code selectgo}.
 *
 * <ol>
 *   <li>Lock every channel of the select, in {@link GoChan#channelId} order (selects take
 *       several monitors only here and always in that order, so they cannot deadlock).
 *   <li>With all of them held, try the cases in a uniformly random order; the first that
 *       completes wins (a send on a closed channel is poison: it panics when nothing
 *       completes).
 *   <li>If none completes and a {@code default} case is present (a {@code SelectCase} with
 *       {@code chan == null} — documented convention for the future exporter), return its
 *       index.
 *   <li>Otherwise enqueue one {@link SelectCaseWaiter} per case, release the locks and park
 *       scheduler-aware. The first waker to claim the select completes its case; the resumed
 *       goroutine removes its other waiters.
 * </ol>
 *
 * <p>The locks of step 2 are held until the waiters of step 4 are enqueued: no value can
 * arrive, and no space can free, on a channel the select has already looked at before it is
 * there to be woken (BUG-0102), and the select never meets its own waiters (BUG-0103).
 *
 * <p>The chosen case completes atomically under the winning channel's
 * monitor. A received value/ok is stashed here and read via
 * {@link ChanOps#selectRecvValue} / {@link ChanOps#selectRecvOk}.
 */
public final class SelectOp {
    /** {@link #lockedPass}: the waiters are enqueued; park. */
    private static final int BLOCKED = -1;
    /** {@link #lockedPass}: nothing completes and a send case's channel is closed: panic. */
    private static final int POISONED = -2;

    private static final Comparator<GoChan> LOCK_ORDER = Comparator.comparingLong(c -> c.channelId);

    private final ChanOps.SelectCase[] cases;
    /** Taken by the one waker that completes the parked select. */
    private final AtomicBoolean claimed = new AtomicBoolean();

    private volatile int resultIndex = -1;
    private volatile Object resultValue;
    private volatile boolean resultOk;
    private volatile boolean resultPoison;

    public SelectOp(ChanOps.SelectCase[] cases) {
        this.cases = cases.clone();
    }

    /** One (channel, case) waiter entry enqueued on a channel's queue. */
    static final class SelectCaseWaiter extends GoChan.ChanWaiter {
        final SelectOp op;
        final int caseIndex;
        final boolean isSend;
        final Object sendValue;
        final GoChan chan;

        SelectCaseWaiter(SelectOp op, int caseIndex, GoChan chan,
                boolean isSend, Object sendValue, GoroutineHandle handle) {
            super(handle);
            this.op = op;
            this.caseIndex = caseIndex;
            this.chan = chan;
            this.isSend = isSend;
            this.sendValue = sendValue;
        }

        @Override
        boolean claim() {
            return op.claimed.compareAndSet(false, true);
        }
    }

    /** Called by the winning waker under the channel monitor, pre-unpark. */
    void setResult(int caseIndex, Object value, boolean ok) {
        this.resultIndex = caseIndex;
        this.resultValue = value;
        this.resultOk = ok;
    }

    /** Called by close() when it poisons a blocked select send case. */
    void setPoison(int caseIndex) {
        this.resultIndex = caseIndex;
        this.resultPoison = true;
    }

    /**
     * Executes the select on the current goroutine. Returns the chosen
     * case index; for a recv case the value/ok are stashed for
     * {@link ChanOps#selectRecvValue}/{@link ChanOps#selectRecvOk}.
     */
    public int execute() {
        SchedulerCore sched = SchedulerCore.current();
        GoroutineHandle self = sched.currentGoroutine();
        GoChan[] locks = channelsInLockOrder();
        List<SelectCaseWaiter> mine = new ArrayList<>(0);
        int done = lockedPass(locks, 0, sched, self, mine);
        if (done >= 0) {
            return done;
        }
        if (done == POISONED) {
            Panic.throwPanic(graalgo.runtime.GoErrors.plain("send on closed channel"));
        }
        if (mine.isEmpty()) {
            // Zero cases: `select {}` blocks forever (gc deadlock).
            // Park indefinitely; the deadlock detector (P2-M10) owns it.
            // P2-M6: it genuinely blocks — record with channelId -1
            // (multi-channel select has no single channel).
            JfrEvents.channelBlock(self, -1, ChannelOp.SELECT);
            sched.parkCurrent(null, ParkReason.SELECT, "select (no cases)");
            throw new IllegalStateException("unreachable: empty select woke");
        }
        // Scheduler-aware park. A waker that claimed us before we park
        // has its UNPARK stashed by the drainer — no wakeup lost.
        // P2-M6: the select genuinely blocks — record it before parking
        // (channelId -1: multi-channel select has no single channel).
        JfrEvents.channelBlock(self, -1, ChannelOp.SELECT);
        sched.parkCurrent(null, ParkReason.SELECT);
        try {
            if (resultPoison) {
                Panic.throwPanic(graalgo.runtime.GoErrors.plain("send on closed channel"));
            }
            return resultIndex;
        } finally {
            // One monitor at a time: no lock-ordering issue.
            for (SelectCaseWaiter w : mine) {
                w.chan.removeSelectWaiter(w, w.isSend);
            }
        }
    }

    private GoChan[] channelsInLockOrder() {
        int n = 0;
        GoChan[] chans = new GoChan[cases.length];
        for (ChanOps.SelectCase c : cases) {
            if (c.chan() != null) {
                chans[n++] = requireGoChan(c.chan());
            }
        }
        if (n < chans.length) {
            chans = Arrays.copyOf(chans, n);
        }
        Arrays.sort(chans, LOCK_ORDER);
        return chans;
    }

    /**
     * Takes the monitors of {@code locks[k..]} (one stack frame each: Java has no other way to
     * hold a variable number of monitors; a channel listed twice is re-entered), then, with all
     * held, completes a case, picks the default, or enqueues the waiters into {@code mine}.
     * Returns the completed case's index, {@link #POISONED} or {@link #BLOCKED}.
     */
    private int lockedPass(GoChan[] locks, int k, SchedulerCore sched, GoroutineHandle self,
            List<SelectCaseWaiter> mine) {
        if (k < locks.length) {
            synchronized (locks[k]) {
                return lockedPass(locks, k + 1, sched, self, mine);
            }
        }
        // Random order (P2-4, Go fairness: no case starves under contention).
        int[] order = new int[cases.length];
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        for (int i = 0; i < order.length; i++) {
            int j = rng.nextInt(i + 1);
            order[i] = order[j];
            order[j] = i;
        }
        int defaultIndex = -1;
        boolean poison = false;
        for (int i : order) {
            ChanOps.SelectCase c = cases[i];
            if (c.chan() == null) {
                defaultIndex = i;
                continue;
            }
            GoChan ch = requireGoChan(c.chan());
            if (!c.send()) {
                GoChan.RecvResult r = ch.tryRecv(sched);
                if (r != null) {
                    setResult(i, r.value(), r.ok());
                    return i;
                }
            } else if (ch.isClosed()) {
                poison = true;
            } else if (ch.trySend(c.sendValue(), sched)) {
                setResult(i, null, true);
                return i;
            }
        }
        // Poison (send on closed) panics BEFORE default: gc panics for
        // `select { case closedCh <- v: default: }` (verified p1/p4).
        // A ready case above already won, so poison is only reached
        // when nothing is ready.
        if (poison) {
            return POISONED;
        }
        if (defaultIndex >= 0) {
            return defaultIndex;
        }
        for (int i : order) {
            ChanOps.SelectCase c = cases[i];
            GoChan ch = requireGoChan(c.chan());
            SelectCaseWaiter w = new SelectCaseWaiter(this, i, ch, c.send(), c.sendValue(), self);
            ch.enqueueSelectWaiter(w, c.send());
            mine.add(w);
        }
        return BLOCKED;
    }

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private static GoChan requireGoChan(ChanOps.Chan ch) {
        if (!(ch instanceof GoChan g)) {
            throw new IllegalArgumentException(
                    "select on non-GoChan channel: " + ch.getClass());
        }
        return g;
    }

    // ---- result accessors (read by ChanOps after execute) ----

    Object resultValue() {
        return resultValue;
    }

    boolean resultOk() {
        return resultOk;
    }
}

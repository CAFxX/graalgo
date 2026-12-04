package graalgo.runtime;

import graalgo.sched.GoroutineHandle;
import graalgo.sched.SchedulerCore;
import graalgo.jfr.ChannelOp;
import graalgo.jfr.JfrEvents;
import graalgo.jfr.ParkReason;

/**
 * Go channel implementation (P2-M2, WS B; GG-0074 chan slice).
 *
 * <p>Adapted from Go's {@code runtime/chan.go} to scheduler-aware park:
 * every blocking operation parks the goroutine via
 * {@link SchedulerCore#parkCurrent} (never blocks a carrier thread) and
 * every handoff wakes via {@link SchedulerCore#unpark} through the
 * drainer's WAKE lane.
 *
 * <p>Concurrency protocol: all channel state (buffer, closed flag, waiter
 * queues) is guarded by the channel monitor. A waiter enqueues itself
 * under the monitor and only then parks (outside the monitor — the waker
 * needs it). Lost-wakeup freedom comes from the P2-M1 drainer protocol:
 * the drainer matches PARKED/UNPARK tokens by handle tolerating both
 * orders, so a waker that dequeues + unparks before the waiter parks
 * cannot lose the wakeup. The waiter re-checks its outcome under the
 * monitor after resume.
 *
 * <p>Waiter queues are FIFO (Go fairness): {@code sendWaiters} and
 * {@code recvWaiters} are separate, matching Go's sendq/recvq. A direct
 * sender→receiver handoff bypasses the buffer.
 *
 * <p>State-machine core: monitor-held {@link #trySend} /
 * {@link #tryRecv} are the single non-blocking primitives; {@link #send},
 * {@link #recv} and {@link SelectOp} all build on them, so the three
 * agree exactly. There is no check-then-act split: trySend/tryRecv
 * either complete or report "would block" atomically under one monitor
 * hold, and a caller that then waits enqueues under the same hold (a
 * select holds the monitors of all its channels while it does both).
 *
 * <p>Subclassing (P3-M2a): the class is intentionally non-final for the
 * single dedicated {@link TimerChan} flavor. The masking contract is:
 * {@code buffered()} is called only from {@code ChanOps.len} and
 * {@code capacity()} only from {@code ChanOps.cap}; ALL internal logic
 * (send/recv/select/waiters/{@code trySend}/{@code tryRecv}) uses the
 * buffer fields directly. A subclass may therefore mask the observation
 * probes without changing delivery behavior.
 */
public class GoChan implements ChanOps.Chan {
    private static final java.util.concurrent.atomic.AtomicLong ID_GEN =
            new java.util.concurrent.atomic.AtomicLong(1);

    /**
     * Stable channel identity for JFR ({@code graalgo.ChannelBlock}).
     * Diagnostic only; never observed by the Go program.
     */
    final long channelId = ID_GEN.getAndIncrement();

    /** Circular buffer; length == capacity (0 for unbuffered). */
    private final Object[] buf;
    private int head;
    private int tail;
    private int count;
    private boolean closed;
    /** The element zero value, for recv-on-closed-drained. */
    private final Object zeroValue;

    private final WaiterQueue sendWaiters = new WaiterQueue();
    private final WaiterQueue recvWaiters = new WaiterQueue();

    /**
     * @param capacity buffer capacity (0 = unbuffered)
     * @param zeroValue element zero value observed by recv on a closed,
     *                  drained channel
     */
    public GoChan(int capacity, Object zeroValue) {
        if (capacity < 0) {
            throw new IllegalArgumentException("negative channel capacity");
        }
        this.buf = new Object[capacity];
        this.zeroValue = zeroValue;
    }

    /**
     * A timer's channel (gc's {@code c.timer != nil}, set once before any channel operation):
     * since Go 1.27 (asynctimerchan removed) {@code len} and {@code cap} report 0 for it, as for
     * an unbuffered channel, though its buffer holds the fired value.
     */
    private boolean timer;

    /** Marks this channel as a timer's ({@code time.newTimer}). */
    public synchronized void markTimer() {
        timer = true;
    }

    /** Buffer capacity (Go's {@code cap(ch)}: 0 for a timer's channel). */
    public synchronized int capacity() {
        return timer ? 0 : buf.length;
    }

    /** Buffered element count (Go's {@code len(ch)}: waiters excluded; 0 for a timer's channel). */
    public synchronized int buffered() {
        return timer ? 0 : count;
    }

    public synchronized boolean isClosed() {
        return closed;
    }

    /**
     * Number of parked send waiters. Test-only deterministic probe
     * (replaces sleep-gated "must be parked" assertions).
     */
    public synchronized int sendWaitersCount() {
        return sendWaiters.size();
    }

    /**
     * Number of parked recv waiters. Test-only deterministic probe.
     */
    public synchronized int recvWaitersCount() {
        return recvWaiters.size();
    }

    // ================= waiter records =================

    /** A goroutine parked on this channel (plain or select case). */
    abstract static class ChanWaiter {
        final GoroutineHandle handle;
        /** The links of the {@link WaiterQueue} holding this waiter; all null when none does. */
        WaiterQueue queue;
        ChanWaiter prev;
        ChanWaiter next;

        ChanWaiter(GoroutineHandle handle) {
            this.handle = handle;
        }

        /**
         * Called under the channel monitor by a waker that dequeued this waiter, before it
         * completes it. False when another channel's waker has completed the waiter's select:
         * the waiter is dead.
         */
        abstract boolean claim();
    }

    /** Plain blocking send: carries the value; may be told to panic. */
    static final class SendWaiter extends ChanWaiter {
        final Object value;
        /** Set by close(): this send must panic on resume. */
        boolean panicOnWake;

        SendWaiter(GoroutineHandle handle, Object value) {
            super(handle);
            this.value = value;
        }

        @Override
        boolean claim() {
            return true;
        }
    }

    /** Plain blocking recv: receives the value + ok on wakeup. */
    static final class RecvWaiter extends ChanWaiter {
        Object value;
        boolean ok;

        RecvWaiter(GoroutineHandle handle) {
            super(handle);
        }

        @Override
        boolean claim() {
            return true;
        }
    }

    /** Result of a receive: value + ok (false = zero from closed). */
    public record RecvResult(Object value, boolean ok) {}

    // ================= monitor-held primitives =================
    // (Caller must hold the monitor.)

    /**
     * Sends without waiting: true if the value was handed to a receiver or buffered, false if
     * the send would block. Never parks; the channel is open.
     */
    boolean trySend(Object v, SchedulerCore sched) {
        ChanWaiter r = dequeue(recvWaiters);
        if (r != null) {
            deliverToReceiver(r, v, true, sched);
            return true;
        }
        if (count < buf.length) {
            buf[tail] = v;
            tail = (tail + 1) % buf.length;
            count++;
            return true;
        }
        return false;
    }

    /** Receives without waiting: null if the receive would block. Never parks. */
    RecvResult tryRecv(SchedulerCore sched) {
        ChanWaiter s = dequeue(sendWaiters);
        if (s != null) {
            return new RecvResult(takeFromSender(s, sched), true);
        }
        if (count > 0) {
            Object v = buf[head];
            buf[head] = null;
            head = (head + 1) % buf.length;
            count--;
            return new RecvResult(v, true);
        }
        return closed ? new RecvResult(zeroValue, false) : null;
    }

    /**
     * Dequeues the first waiter this waker claims ({@link ChanWaiter#claim}), dropping the
     * dead ones before it; null if there is none.
     */
    private static ChanWaiter dequeue(WaiterQueue q) {
        ChanWaiter w;
        do {
            w = q.pollFirst();
        } while (w != null && !w.claim());
        return w;
    }

    /** Hands value v to a dequeued receiver waiter (plain or select). */
    private void deliverToReceiver(ChanWaiter r, Object v, boolean ok, SchedulerCore sched) {
        if (r instanceof RecvWaiter rw) {
            rw.value = v;
            rw.ok = ok;
            sched.unpark(rw.handle);
        } else {
            SelectOp.SelectCaseWaiter sw = (SelectOp.SelectCaseWaiter) r;
            sw.op.setResult(sw.caseIndex, v, ok);
            sched.unpark(sw.handle);
        }
    }

    /**
     * Takes the value from a dequeued sender waiter (plain or select).
     * For buffered channels the sender's value refills the freed buffer
     * slot (runtime/chan.go); unbuffered takes it directly.
     */
    private Object takeFromSender(ChanWaiter s, SchedulerCore sched) {
        Object sv;
        if (s instanceof SendWaiter sw) {
            sv = sw.value;
        } else {
            SelectOp.SelectCaseWaiter sel = (SelectOp.SelectCaseWaiter) s;
            sv = sel.sendValue;
            sel.op.setResult(sel.caseIndex, null, true);
        }
        Object v;
        if (count > 0) {
            v = buf[head];
            buf[head] = null; // P2-1: avoid retaining the consumed slot
            head = (head + 1) % buf.length;
            buf[tail] = sv;
            tail = (tail + 1) % buf.length;
            // count unchanged: one out, one in.
        } else {
            v = sv; // unbuffered direct handoff
        }
        sched.unpark(s.handle);
        return v;
    }

    // ================= public operations =================

    /**
     * Sends {@code v}, parking scheduler-aware if no receiver and no
     * buffer space. Panics (Go: "send on closed channel") if closed.
     */
    public void send(Object v) {
        SchedulerCore sched = SchedulerCore.current();
        SendWaiter w;
        synchronized (this) {
            if (closed) {
                throw PanicException.runtime(GoErrors.plain("send on closed channel"));
            }
            if (trySend(v, sched)) {
                return;
            }
            w = new SendWaiter(sched.currentGoroutine(), v);
            sendWaiters.addLast(w);
        }
        // Outside the monitor: scheduler-aware park (P2-D4: never blocks
        // the carrier). A waker that dequeued us before we park has its
        // UNPARK stashed by the drainer — no wakeup lost.
        // P2-M6: the send genuinely blocks — record it before parking.
        JfrEvents.channelBlock(w.handle, channelId, ChannelOp.SEND);
        sched.parkCurrent(null, ParkReason.CHANNEL, "chan send");
        synchronized (this) {
            if (w.panicOnWake) {
                throw PanicException.runtime(GoErrors.plain("send on closed channel"));
            }
            // Otherwise a receiver took our value via direct handoff.
        }
    }

    /**
     * Receives, parking scheduler-aware if empty. Returns
     * {@code (zeroValue, false)} once closed and drained.
     */
    public RecvResult recv() {
        SchedulerCore sched = SchedulerCore.current();
        RecvWaiter w;
        synchronized (this) {
            RecvResult r = tryRecv(sched);
            if (r != null) {
                return r;
            }
            w = new RecvWaiter(sched.currentGoroutine());
            recvWaiters.addLast(w);
        }
        // P2-M6: the receive genuinely blocks — record it before parking.
        JfrEvents.channelBlock(w.handle, channelId, ChannelOp.RECV);
        sched.parkCurrent(null, ParkReason.CHANNEL, "chan receive");
        synchronized (this) {
            return new RecvResult(w.value, w.ok);
        }
    }

    /**
     * Closes the channel. Panics (Go: "close of closed channel") if
     * already closed. Receivers are woken with (zero, ok=false); senders
     * are woken to panic; select waiters are claimed or poisoned.
     */
    public void close() {
        SchedulerCore sched = SchedulerCore.current();
        synchronized (this) {
            if (closed) {
                throw PanicException.runtime(GoErrors.plain("close of closed channel"));
            }
            closed = true;
            for (ChanWaiter r; (r = dequeue(recvWaiters)) != null;) {
                if (r instanceof RecvWaiter rw) {
                    rw.value = zeroValue;
                    rw.ok = false;
                } else {
                    // Select recv case: closed is always ready.
                    SelectOp.SelectCaseWaiter sw = (SelectOp.SelectCaseWaiter) r;
                    sw.op.setResult(sw.caseIndex, zeroValue, false);
                }
                sched.unpark(r.handle);
            }
            for (ChanWaiter s; (s = dequeue(sendWaiters)) != null;) {
                if (s instanceof SendWaiter pw) {
                    pw.panicOnWake = true;
                } else {
                    // Select send case on a channel being closed: poison.
                    // The select panics on resume ("send on closed
                    // channel"); see SelectOp.
                    SelectOp.SelectCaseWaiter sw = (SelectOp.SelectCaseWaiter) s;
                    sw.op.setPoison(sw.caseIndex);
                }
                sched.unpark(s.handle);
            }
        }
    }

    // ================= select support (package) =================

    /** Enqueues a select waiter on the send or recv queue. */
    void enqueueSelectWaiter(SelectOp.SelectCaseWaiter w, boolean isSend) {
        // Caller holds the monitor.
        (isSend ? sendWaiters : recvWaiters).addLast(w);
    }

    /**
     * Removes a select waiter entry (resumed goroutine cleaning up its
     * non-winning entries). Acquires the monitor.
     */
    void removeSelectWaiter(SelectOp.SelectCaseWaiter w, boolean isSend) {
        synchronized (this) {
            (isSend ? sendWaiters : recvWaiters).remove(w);
        }
    }
}

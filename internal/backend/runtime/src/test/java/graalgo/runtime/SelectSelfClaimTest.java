package graalgo.runtime;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import graalgo.jfr.ParkReason;
import graalgo.sched.GoroutineHandle;
import graalgo.sched.SchedulerCore;

/**
 * White-box regression tests for the select self-claim lost-wakeup bug
 * (CI run 41943236460: ChannelTest.testSelectRacyCompleteNoStaleWakeup
 * "timeout waiting for: select done").
 *
 * <p>Root cause: while a select sweeps, it transiently holds a SELF_CLAIM
 * on its shared claim (one channel at a time, under that channel's
 * monitor). A waker on another channel that observes the claim taken
 * must NOT drop the select's waiter, and must NOT treat the queue as
 * empty and park: unlike a claim won by a waker (unpark in flight), a
 * self-claim carries no wakeup. The contract, tested here:
 * <ul>
 *   <li>{@code trySend}/{@code tryRecv} report RETRY whenever the only
 *       waiter is self-claimed — even when the buffer could complete
 *       the operation. The claim is op-wide: a selector mid-sweep on
 *       another channel reads as self-claimed on every waiter it has
 *       already enqueued, so buffering past it (or freeing a buffer
 *       slot past it) leaves the selector parked with a ready case
 *       and nobody to wake it (REVIEW-2026-12-08-09 A-P0-1). The one
 *       exception is {@code tryRecv} on a closed channel, where
 *       {@code close()}'s deferred retry owns the wakeup.</li>
 *   <li>{@code close()} RETRIES a self-claimed waiter outside the
 *       monitor until its transient self-claim resolves (claiming it
 *       then), instead of dropping it or returning with it stranded.</li>
 *   <li>Timer fire and timer drain likewise retry on RETRY instead of
 *       dropping the tick / leaving a stale value buffered.</li>
 *   <li>{@code canSend}/{@code canRecv} never purge a self-claimed
 *       waiter (purge is waker-claim-only).</li>
 * </ul>
 *
 * <p>Each test constructs the self-claimed state directly (via
 * reflection on the private claim field — the only reflective access).
 * Tests that never deliver to a waiter use null handles (unpark is only
 * called for accepted waiters); the close-retry test uses a real
 * spawned goroutine's handle so the claiming unpark is delivered and
 * observed. Every test fails on a mutant that drops/ignores the
 * self-claimed waiter (see the lane report for the mutant run).
 */
public final class SelectSelfClaimTest {

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    private static void assertEquals(long expected, long actual, String msg) {
        if (expected != actual) {
            throw new AssertionError(msg + " expected=" + expected + " actual=" + actual);
        }
    }

    /** Puts op's shared claim into the SELF_CLAIM state. */
    private static void setSelfClaim(SelectOp op) throws Exception {
        setClaim(op, "SELF_CLAIM");
    }

    /** Releases op's shared claim back to UNCLAIMED. */
    private static void setUnclaimed(SelectOp op) throws Exception {
        setClaim(op, "UNCLAIMED");
    }

    private static void setClaim(SelectOp op, String fieldName) throws Exception {
        Field claimField = SelectOp.class.getDeclaredField("claim");
        claimField.setAccessible(true);
        @SuppressWarnings("unchecked")
        AtomicReference<Object> claim =
                (AtomicReference<Object>) claimField.get(op);
        Field sentinel = SelectOp.class.getDeclaredField(fieldName);
        sentinel.setAccessible(true);
        claim.set(sentinel.get(null));
    }

    /** Enqueues one select waiter for cases[0] on ch (monitor taken here). */
    private static SelectOp.SelectCaseWaiter enqueueWaiter(SelectOp op, GoChan ch,
            boolean isSend, Object sendValue, GoroutineHandle handle) {
        SelectOp.SelectCaseWaiter w = new SelectOp.SelectCaseWaiter(
                op, 0, ch, isSend, sendValue, handle);
        synchronized (ch) {
            ch.enqueueSelectWaiter(w, isSend);
        }
        return w;
    }

    private static SchedulerCore installScheduler() {
        SchedulerCore sched = new SchedulerCore(2, SchedulerCore.DEFAULT_QUANTUM_NANOS);
        sched.start();
        SchedulerCore.install(sched);
        return sched;
    }

    private static void awaitQuiescence(SchedulerCore sched) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (sched.runnableCount() != 0) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError(
                        "quiescence timeout: " + sched.runnableCount() + " live");
            }
            Thread.sleep(5);
        }
    }

    /**
     * trySend reports RETRY (not WOULD_BLOCK) when the buffer is full
     * and the only recv waiter is self-claimed; the waiter stays
     * enqueued and the buffer is untouched.
     */
    public void testTrySendReturnsRetryWhenBlockedBySelfClaim() throws Exception {
        SchedulerCore sched = installScheduler();
        try {
            GoChan ch = new GoChan(1, 0L);
            assertTrue(ch.trySend(1L, sched) == GoChan.SendAttempt.SENT,
                    "buffer fill must send");
            SelectOp op = new SelectOp(new ChanOps.SelectCase[]{
                    new ChanOps.SelectCase(ch, false, null)});
            setSelfClaim(op);
            enqueueWaiter(op, ch, false, null, null);
            assertTrue(ch.trySend(2L, sched) == GoChan.SendAttempt.RETRY,
                    "send past self-claimed waiter with full buffer must RETRY");
            assertEquals(1, ch.buffered(), "buffer untouched by RETRY");
            assertEquals(1, ch.recvWaitersCount(),
                    "RETRY must not drop the self-claimed waiter");
        } finally {
            SchedulerCore.install(null);
        }
    }

    /**
     * A-P0-1: trySend must RETRY past a self-claimed recv waiter even
     * when the buffer has space. Buffering the value and returning
     * SENT strands the selector: it finishes its sweep on another
     * channel, parks, and nobody wakes it for the buffered value.
     * After the claim resolves, the retrying send must hand off to
     * the waiter and wake its goroutine.
     */
    public void testTrySendRetriesPastSelfClaimedWaiterWithBufferSpace()
            throws Exception {
        SchedulerCore sched = installScheduler();
        try {
            GoChan ch = new GoChan(1, 0L);
            SelectOp op = new SelectOp(new ChanOps.SelectCase[]{
                    new ChanOps.SelectCase(ch, false, null)});
            GoroutineHandle h = sched.spawn(() ->
                    SchedulerCore.current().parkCurrent(null, ParkReason.CHANNEL));
            setSelfClaim(op);
            SelectOp.SelectCaseWaiter w = enqueueWaiter(op, ch, false, null, h);
            synchronized (ch) {
                assertTrue(ch.trySend(7L, sched) == GoChan.SendAttempt.RETRY,
                        "send past self-claimed waiter must RETRY, not buffer");
            }
            assertEquals(0, ch.buffered(), "RETRY must not buffer the value");
            assertEquals(1, ch.recvWaitersCount(),
                    "RETRY must not drop the self-claimed waiter");
            // Claim resolves (selector finished its sweep step and
            // parked): the retried send claims the waiter and wakes it.
            setUnclaimed(op);
            synchronized (ch) {
                assertTrue(ch.trySend(7L, sched) == GoChan.SendAttempt.SENT,
                        "retried send must complete");
            }
            assertTrue(w.isClaimedByWaker(), "retried send must claim the waiter");
            assertEquals(0, ch.recvWaitersCount(), "claimed waiter removed");
            assertTrue(Long.valueOf(7L).equals(op.resultValue()) && op.resultOk(),
                    "selector must observe the sent value");
            awaitQuiescence(sched);
        } finally {
            SchedulerCore.install(null);
        }
    }

    /**
     * tryRecv reports retry (not an empty result) when the buffer is
     * empty, the channel is open, and the only send waiter is
     * self-claimed; the waiter stays enqueued.
     */
    public void testTryRecvReturnsRetryWhenBlockedBySelfClaim() throws Exception {
        SchedulerCore sched = installScheduler();
        try {
            GoChan ch = new GoChan(0, 0L);
            SelectOp op = new SelectOp(new ChanOps.SelectCase[]{
                    new ChanOps.SelectCase(ch, true, 5L)});
            setSelfClaim(op);
            enqueueWaiter(op, ch, true, 5L, null);
            GoChan.RecvAttempt a = ch.tryRecv(sched);
            assertTrue(a.retry(), "recv past self-claimed sender must retry");
            assertTrue(a.result() == null, "retry carries no value");
            assertEquals(1, ch.sendWaitersCount(),
                    "RETRY must not drop the self-claimed waiter");
        } finally {
            SchedulerCore.install(null);
        }
    }

    /**
     * A-P0-1 symmetric hole: tryRecv must RETRY past a self-claimed
     * send waiter even when the buffer is non-empty. Taking the
     * buffered value frees a slot the parked selector's send case is
     * ready for, with nobody to wake it. After the claim resolves,
     * the retried recv takes the buffered head, refills the slot from
     * the waiter, and wakes its goroutine.
     */
    public void testTryRecvRetriesPastSelfClaimedSenderWithBufferedValue()
            throws Exception {
        SchedulerCore sched = installScheduler();
        try {
            GoChan ch = new GoChan(1, 0L);
            synchronized (ch) {
                assertTrue(ch.trySend(9L, sched) == GoChan.SendAttempt.SENT,
                        "buffer fill must send");
            }
            SelectOp op = new SelectOp(new ChanOps.SelectCase[]{
                    new ChanOps.SelectCase(ch, true, 5L)});
            GoroutineHandle h = sched.spawn(() ->
                    SchedulerCore.current().parkCurrent(null, ParkReason.CHANNEL));
            setSelfClaim(op);
            SelectOp.SelectCaseWaiter w = enqueueWaiter(op, ch, true, 5L, h);
            GoChan.RecvAttempt a;
            synchronized (ch) {
                a = ch.tryRecv(sched);
            }
            assertTrue(a.retry(), "recv past self-claimed sender must RETRY");
            assertTrue(a.result() == null, "retry carries no value");
            assertEquals(1, ch.buffered(), "RETRY must not take the buffered value");
            assertEquals(1, ch.sendWaitersCount(),
                    "RETRY must not drop the self-claimed waiter");
            setUnclaimed(op);
            synchronized (ch) {
                a = ch.tryRecv(sched);
            }
            assertTrue(!a.retry() && a.result() != null
                            && Long.valueOf(9L).equals(a.result().value()),
                    "retried recv must return the buffered head");
            assertTrue(w.isClaimedByWaker(), "retried recv must claim the waiter");
            assertEquals(0, ch.sendWaitersCount(), "claimed waiter removed");
            assertEquals(1, ch.buffered(), "waiter's value refills the freed slot");
            awaitQuiescence(sched);
            synchronized (ch) {
                a = ch.tryRecv(sched);
            }
            assertTrue(a.result() != null && Long.valueOf(5L).equals(a.result().value()),
                    "selector's sent value is next in FIFO order");
        } finally {
            SchedulerCore.install(null);
        }
    }

    /**
     * Closed-channel exception: tryRecv on a closed channel returns
     * the buffered value / zero past a self-claimed send waiter
     * without RETRY, because close()'s deferred retry owns waking
     * (poisoning) that waiter once its claim resolves. The wakeup
     * must still arrive.
     */
    public void testTryRecvOnClosedPastSelfClaimedSenderCloseOwnsWakeup()
            throws Exception {
        SchedulerCore sched = installScheduler();
        try {
            GoChan ch = new GoChan(1, 0L);
            synchronized (ch) {
                assertTrue(ch.trySend(9L, sched) == GoChan.SendAttempt.SENT,
                        "buffer fill must send");
            }
            SelectOp op = new SelectOp(new ChanOps.SelectCase[]{
                    new ChanOps.SelectCase(ch, true, 5L)});
            GoroutineHandle h = sched.spawn(() ->
                    SchedulerCore.current().parkCurrent(null, ParkReason.CHANNEL));
            setSelfClaim(op);
            SelectOp.SelectCaseWaiter w = enqueueWaiter(op, ch, true, 5L, h);
            AtomicBoolean closerDone = new AtomicBoolean(false);
            Thread closer = new Thread(() -> {
                ChanOps.close(ch);
                closerDone.set(true);
            });
            closer.start();
            Thread.sleep(150);
            assertTrue(ch.isClosed(), "close marks the channel closed");
            assertTrue(!closerDone.get(),
                    "close must still be retrying the self-claimed waiter");
            GoChan.RecvAttempt a;
            synchronized (ch) {
                a = ch.tryRecv(sched);
            }
            assertTrue(!a.retry() && a.result() != null
                            && Long.valueOf(9L).equals(a.result().value()),
                    "closed recv returns the buffered value without RETRY");
            synchronized (ch) {
                a = ch.tryRecv(sched);
            }
            assertTrue(!a.retry() && a.result() != null && !a.result().ok(),
                    "closed drained recv returns zero, ok=false");
            setUnclaimed(op);
            closer.join(5000);
            assertTrue(closerDone.get(), "close must return after the claim resolves");
            assertTrue(w.isClaimedByWaker(),
                    "close's deferred retry must claim (poison) the waiter");
            assertEquals(0, ch.sendWaitersCount(), "claimed waiter removed");
            awaitQuiescence(sched);
        } finally {
            SchedulerCore.install(null);
        }
    }

    /**
     * A-P0-1 timer path: a one-shot timer firing while a select recv
     * waiter on its channel is self-claimed must defer and retry, not
     * buffer past the waiter (stranding the selector) and not drop
     * the tick (RETRY treated as lossy). Once the claim resolves the
     * fire must claim the waiter and wake its goroutine.
     */
    public void testTimerFireDefersPastSelfClaimedWaiter() throws Exception {
        SchedulerCore sched = installScheduler();
        try {
            // Long-lived owner so its own arm never fires; the heap
            // entry under test targets a plain buffered channel whose
            // buffer occupancy is observable (TimerChan masks it).
            GoTimer owner = GoTimer.newTimer(60_000_000_000L);
            GoChan ch = new GoChan(1, 0L);
            SelectOp op = new SelectOp(new ChanOps.SelectCase[]{
                    new ChanOps.SelectCase(ch, false, null)});
            GoroutineHandle h = sched.spawn(() ->
                    SchedulerCore.current().parkCurrent(null, ParkReason.CHANNEL));
            setSelfClaim(op);
            SelectOp.SelectCaseWaiter w = enqueueWaiter(op, ch, false, null, h);
            sched.timerHeap().addChan(System.nanoTime(), ch, owner, 0,
                    owner.generationLocked());
            // Give the timer thread ample time to attempt the fire.
            // Buffering past the waiter (the bug) shows up as a
            // buffered value with the waiter still enqueued.
            long deadline = System.currentTimeMillis() + 2000;
            while (System.currentTimeMillis() < deadline) {
                assertEquals(0, ch.buffered(),
                        "timer fire must not buffer past a self-claimed waiter");
                Thread.sleep(10);
            }
            assertEquals(1, ch.recvWaitersCount(), "waiter still enqueued");
            assertTrue(!w.isClaimedByWaker(), "not claimed while self-claimed");
            setUnclaimed(op);
            deadline = System.currentTimeMillis() + 5000;
            while (!w.isClaimedByWaker()) {
                assertTrue(System.currentTimeMillis() < deadline,
                        "deferred timer fire must claim the waiter after release");
                Thread.sleep(5);
            }
            assertTrue(op.resultValue() instanceof Long && op.resultOk(),
                    "selector must observe the fire nanotime");
            assertEquals(0, ch.recvWaitersCount(), "claimed waiter removed");
            awaitQuiescence(sched);
            owner.stop();
        } finally {
            SchedulerCore.install(null);
        }
    }

    /**
     * A-P0-1 drain path: Stop's unconditional drain must discard the
     * stale buffered fire value even while a select send waiter on
     * the timer channel is self-claimed — without consuming or
     * dropping that waiter (gc timerchandrain discards buffered
     * values only). A tryRecv-based drain reports RETRY here and
     * leaves the stale tick receivable after Stop returns.
     */
    public void testTimerStopDrainPastSelfClaimedSender() throws Exception {
        SchedulerCore sched = installScheduler();
        try {
            GoTimer timer = GoTimer.newTimer(10_000_000L);
            GoChan ch = timer.channelImpl();
            Thread.sleep(500); // let the fire value buffer
            SelectOp op = new SelectOp(new ChanOps.SelectCase[]{
                    new ChanOps.SelectCase(ch, true, 5L)});
            GoroutineHandle h = sched.spawn(() ->
                    SchedulerCore.current().parkCurrent(null, ParkReason.CHANNEL));
            setSelfClaim(op);
            SelectOp.SelectCaseWaiter w = enqueueWaiter(op, ch, true, 5L, h);
            assertTrue(timer.stop(),
                    "fired-but-undrained timer counts active");
            assertTrue(!w.isClaimedByWaker(),
                    "drain must not claim the self-claimed send waiter");
            assertEquals(1, ch.sendWaitersCount(),
                    "drain must not drop the self-claimed send waiter");
            setUnclaimed(op);
            // The stale fire value is gone: the only receivable value
            // is the waiter's own send, which now completes and wakes
            // its goroutine.
            GoChan.RecvAttempt a;
            synchronized (ch) {
                a = ch.tryRecv(sched);
            }
            assertTrue(a.result() != null && Long.valueOf(5L).equals(a.result().value()),
                    "only the waiter's value remains, stale tick drained");
            assertTrue(w.isClaimedByWaker(), "recv must claim the waiter");
            awaitQuiescence(sched);
        } finally {
            SchedulerCore.install(null);
        }
    }

    /**
     * close() RETRIES a self-claimed select recv waiter instead of
     * dropping it: while the self-claim is held, close() must not
     * return; once released, close() claims the waiter, unparks its
     * goroutine (observed via quiescence), and removes it.
     */
    public void testCloseRetriesSelfClaimedWaiter() throws Exception {
        SchedulerCore sched = installScheduler();
        try {
            GoChan ch = new GoChan(0, 0L);
            SelectOp op = new SelectOp(new ChanOps.SelectCase[]{
                    new ChanOps.SelectCase(ch, false, null)});
            // A real goroutine that parks (its handle is unparked by
            // close's claiming retry); it exits once resumed.
            GoroutineHandle h = sched.spawn(() ->
                    SchedulerCore.current().parkCurrent(null, ParkReason.CHANNEL));
            setSelfClaim(op);
            SelectOp.SelectCaseWaiter w = enqueueWaiter(op, ch, false, null, h);
            assertEquals(1, ch.recvWaitersCount(), "waiter enqueued");
            AtomicBoolean closerDone = new AtomicBoolean(false);
            Thread closer = new Thread(() -> {
                ChanOps.close(ch);
                closerDone.set(true);
            });
            closer.start();
            Thread.sleep(150);
            assertTrue(!closerDone.get(),
                    "close must still be retrying while the self-claim is held");
            setUnclaimed(op);
            closer.join(5000);
            assertTrue(closerDone.get(), "close must return after the claim resolves");
            assertTrue(ch.isClosed(), "channel closed");
            assertTrue(w.isClaimedByWaker(), "retry must claim the waiter");
            assertEquals(0, ch.recvWaitersCount(), "claimed waiter removed");
            awaitQuiescence(sched);
        } finally {
            SchedulerCore.install(null);
        }
    }

    /**
     * canRecv() must preserve a self-claimed select send waiter: it is
     * not deliverable right now (so canRecv is false), but it is not
     * dead either — purging it strands the selecting goroutine.
     */
    public void testCanRecvPreservesSelfClaimedSendWaiter() throws Exception {
        installScheduler();
        try {
            GoChan ch = new GoChan(0, 0L);
            SelectOp op = new SelectOp(new ChanOps.SelectCase[]{
                    new ChanOps.SelectCase(ch, true, 5L)});
            setSelfClaim(op);
            enqueueWaiter(op, ch, true, 5L, null);
            assertTrue(!ch.canRecv(), "self-claimed sender is not deliverable now");
            assertEquals(1, ch.sendWaitersCount(),
                    "canRecv must not purge a self-claimed select waiter");
        } finally {
            SchedulerCore.install(null);
        }
    }

    /**
     * Guard: an UNCLAIMED select send waiter still counts as a live
     * waiter for readiness (the scan must not over-exclude).
     */
    public void testCanRecvSeesUnclaimedSelectWaiter() throws Exception {
        installScheduler();
        try {
            GoChan ch = new GoChan(0, 0L);
            SelectOp op = new SelectOp(new ChanOps.SelectCase[]{
                    new ChanOps.SelectCase(ch, true, 5L)});
            enqueueWaiter(op, ch, true, 5L, null);
            assertTrue(ch.canRecv(), "unclaimed select sender is deliverable");
            assertEquals(1, ch.sendWaitersCount(), "waiter still enqueued");
        } finally {
            SchedulerCore.install(null);
        }
    }
}

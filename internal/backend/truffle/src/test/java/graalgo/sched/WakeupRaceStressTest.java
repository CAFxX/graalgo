package graalgo.sched;

import java.util.concurrent.atomic.AtomicLong;

import graalgo.runtime.GoChan;

/**
 * P2-M9: JVM-level race stress on the wakeup paths (done-gate 4).
 *
 * <p>Companion to {@link WakeupModelTest}: the explorer is exhaustive but
 * works on token scripts; this runs REAL virtual threads under contention
 * on the exact paths the explorer models — thundering herds on one
 * channel, timer storms, quantum expiry racing park/unpark, and
 * multi-channel receiver herds. Any hang trips the quiescence timeout (a
 * lost wakeup is LOUD, never a silent pass); any drainer invariant
 * violation halts the JVM via the drainer's fatal path. All counts are
 * asserted exactly at the end.
 */
public final class WakeupRaceStressTest {

    private SchedulerCore sched;

    private void withScheduler(int gmp, long quantumNanos, ThrowingRunnable body)
            throws Exception {
        sched = new SchedulerCore(gmp, quantumNanos);
        sched.start();
        SchedulerCore.install(sched);
        try {
            body.run();
            awaitQuiescence(60_000);
        } finally {
            SchedulerCore.install(null);
        }
        if (sched.panicked() || sched.crashed()) {
            throw new AssertionError("goroutine panic/crash during race stress");
        }
    }

    /** Quiescence with a hang diagnosis (lost wakeup => loud failure). */
    private void awaitQuiescence(long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (sched.runnableCount() != 0) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError(
                        "quiescence timeout: " + sched.runnableCount()
                        + " goroutines still live — lost wakeup?");
            }
            Thread.sleep(10);
        }
        sched.awaitQuiescence();
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void assertEquals(long expected, long actual, String msg) {
        if (expected != actual) {
            throw new AssertionError(msg + " expected=" + expected + " actual=" + actual);
        }
    }

    /**
     * Thundering herd: 32 senders x 32 receivers on ONE unbuffered
     * channel, 200 round trips each. Every park/unpark pair races;
     * every value must transfer exactly once.
     *
     * <p>The start barrier is scheduler-aware (spin + yieldCurrent):
     * a JVM-blocking barrier (e.g. CountDownLatch.await) would hold
     * scheduler slots while parked and deadlock admission under the cap
     * — that deadlock is the test's bug, not the scheduler's.
     */
    public void testThunderingHerd() throws Exception {
        final int senders = 32, receivers = 32, iters = 200;
        final int total = senders + receivers;
        final AtomicLong sent = new AtomicLong();
        final AtomicLong received = new AtomicLong();
        withScheduler(4, SchedulerCore.DEFAULT_QUANTUM_NANOS, () -> {
            GoChan ch = new GoChan(0, null);
            AtomicLong arrived = new AtomicLong();
            for (int i = 0; i < senders; i++) {
                final long base = (long) i * iters;
                sched.spawn(() -> {
                    herdBarrier(arrived, total);
                    for (long k = 0; k < iters; k++) {
                        ch.send(base + k);
                        sent.incrementAndGet();
                    }
                });
            }
            for (int i = 0; i < receivers; i++) {
                sched.spawn(() -> {
                    herdBarrier(arrived, total);
                    for (long k = 0; k < iters; k++) {
                        ch.recv();
                        received.incrementAndGet();
                    }
                });
            }
        });
        // Exact accounting: every send paired with exactly one receive.
        assertEquals((long) senders * iters, sent.get(), "thundering-herd sends");
        assertEquals(sent.get(), received.get(), "thundering-herd recv==send");
    }

    /** Scheduler-aware start barrier: spin + yield (releases the slot). */
    private void herdBarrier(AtomicLong arrived, int total) {
        arrived.incrementAndGet();
        while (arrived.get() < total) {
            sched.yieldCurrent();
        }
    }

    /**
     * Timer storm: 48 goroutines x 25 short sleeps (1-3ms) while 8
     * sender/receiver pairs move traffic on a side channel. The timer
     * thread fires unparks concurrently with quantum expiry and channel
     * park/unpark traffic.
     */
    public void testTimerStorm() throws Exception {
        final int n = 48, iters = 25;
        final AtomicLong sleeps = new AtomicLong();
        final AtomicLong moved = new AtomicLong();
        withScheduler(4, SchedulerCore.DEFAULT_QUANTUM_NANOS, () -> {
            GoChan ch = new GoChan(16, null);
            for (int i = 0; i < n; i++) {
                sched.spawn(() -> {
                    for (int k = 0; k < iters; k++) {
                        SchedulerCore.current().sleep(1_000_000L + (k % 3) * 1_000_000L);
                        sleeps.incrementAndGet();
                    }
                });
            }
            for (int i = 0; i < 8; i++) {
                sched.spawn(() -> {
                    for (int k = 0; k < iters * 6; k++) {
                        ch.send(k);
                    }
                });
                sched.spawn(() -> {
                    for (int k = 0; k < iters * 6; k++) {
                        ch.recv();
                        moved.incrementAndGet();
                    }
                });
            }
        });
        assertEquals((long) n * iters, sleeps.get(), "timer-storm sleeps");
        assertEquals((long) 8 * iters * 6, moved.get(), "timer-storm side traffic");
    }

    /**
     * Quantum expiry racing park/unpark: 100us quantum (100x the default)
     * with channel ping-pong, so quantumPark (RESUME token) constantly
     * interleaves with PARKED/UNPARK on the same goroutines.
     */
    public void testTinyQuantumWithChannels() throws Exception {
        final int pairs = 16, iters = 300;
        final AtomicLong rounds = new AtomicLong();
        withScheduler(2, 100_000L, () -> {
            for (int i = 0; i < pairs; i++) {
                GoChan ch = new GoChan(0, null);
                sched.spawn(() -> {
                    for (int k = 0; k < iters; k++) {
                        ch.send(k);
                    }
                });
                sched.spawn(() -> {
                    long sink = 0;
                    for (int k = 0; k < iters; k++) {
                        ch.recv();
                        // Burn a little CPU per round: the ~40us channel
                        // round-trip latency (not this ~0.5us burn) is what
                        // actually pushes goroutines past the 100us quantum,
                        // so quantumPark keeps racing PARKED/UNPARK here.
                        for (int j = 0; j < 500; j++) {
                            sink += j;
                        }
                        rounds.incrementAndGet();
                    }
                    if (sink == -1) {
                        throw new RuntimeException("unreachable");
                    }
                });
            }
        });
        assertEquals((long) pairs * iters, rounds.get(), "tiny-quantum ping-pong rounds");
    }

    /**
     * Receiver herd: 24 goroutines receiving across 4 channels with 4
     * senders. Stresses channel wakeup paths under contention (the
     * select shared-claim protocol itself is covered by ChannelTest;
     * here the target is park/unpark pairing at scale).
     */
    public void testReceiverHerd() throws Exception {
        final int chans = 4, receivers = 24, perReceiver = 100;
        final AtomicLong received = new AtomicLong();
        withScheduler(4, SchedulerCore.DEFAULT_QUANTUM_NANOS, () -> {
            GoChan[] chs = new GoChan[chans];
            for (int i = 0; i < chans; i++) {
                chs[i] = new GoChan(0, null);
            }
            for (int i = 0; i < receivers; i++) {
                final GoChan ch = chs[i % chans];
                sched.spawn(() -> {
                    for (int k = 0; k < perReceiver; k++) {
                        ch.recv();
                        received.incrementAndGet();
                    }
                });
            }
            for (int i = 0; i < chans; i++) {
                final GoChan ch = chs[i];
                sched.spawn(() -> {
                    int total = receivers * perReceiver / chans;
                    for (int k = 0; k < total; k++) {
                        ch.send(k);
                    }
                });
            }
        });
        assertEquals((long) receivers * perReceiver, received.get(),
                "receiver-herd total receives");
    }

    /**
     * A direct handoff passes the slot's quantum on (gc: {@code runnext} inherits the time
     * slice): the woken goroutine runs on the waker's deadline. That is what keeps a pair
     * handing the slot back and forth from holding it past one quantum
     * ({@link #testHandoffPairDoesNotStarveSpinner}). The quantum is an hour, so no expiry
     * renews a deadline, and at GOMAXPROCS 1 the sleeper parks before the waker is admitted.
     * Mutation: the woken goroutine keeps its own deadline, or gets a fresh one — red.
     */
    public void testHandoffInheritsTheSlotsQuantum() throws Exception {
        java.util.concurrent.atomic.AtomicReference<GoroutineHandle> sleeper =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<GoroutineHandle> waker =
                new java.util.concurrent.atomic.AtomicReference<>();
        long[] deadlines = new long[2]; // the waker's, then the woken's
        withScheduler(1, java.util.concurrent.TimeUnit.HOURS.toNanos(1), () -> {
            sched.spawn(() -> {
                GoroutineHandle self = sched.currentGoroutine();
                sleeper.set(self);
                sched.parkCurrent(null);
                deadlines[1] = self.quantumDeadlineNanos;
                sched.unpark(waker.get());
            });
            sched.spawn(() -> {
                GoroutineHandle self = sched.currentGoroutine();
                GoroutineHandle other = sleeper.get();
                deadlines[0] = self.quantumDeadlineNanos;
                waker.set(self);
                sched.unpark(other);
                sched.parkCurrent(null); // hands the slot to the sleeper
            });
        });
        assertEquals(deadlines[0], deadlines[1], "deadline of the goroutine handed the slot");
    }

    /**
     * Direct handoff starvation freedom (WP-SCHED, GG-SCHED-0001): at
     * GOMAXPROCS 1 a channel ping-pong pair passes the only slot back and
     * forth by direct handoff, never through the drainer's lanes. The pair
     * must still yield the slot at the quantum, so a CPU-bound spinner
     * queued in the run lane gets its turns.
     *
     * <p>It counts turns, never wall time: with one slot, the spinner sees a
     * turn boundary when the pair's round counter moved between two of its
     * polls (the pair ran in between). How long a turn takes follows the
     * host's load (BUG-0193, BUG-0227), so no bound is put on it; that each
     * turn is bounded by a quantum is
     * {@link #testHandoffInheritsTheSlotsQuantum}.
     */
    public void testHandoffPairDoesNotStarveSpinner() throws Exception {
        final long capNanos = 5_000_000_000L; // only a starved run reaches it
        final long quantum = 2_000_000L;
        final AtomicLong rounds = new AtomicLong();
        final java.util.concurrent.atomic.AtomicBoolean stop =
                new java.util.concurrent.atomic.AtomicBoolean();
        final int[] turns = new int[1];
        withScheduler(1, quantum, () -> {
            GoChan ping = new GoChan(0, 0L);
            GoChan pong = new GoChan(0, 0L);
            sched.spawn(() -> {
                for (;;) {
                    GoChan.RecvResult r = ping.recv();
                    if (!r.ok()) {
                        return;
                    }
                    pong.send(r.value());
                    graalgo.safepoint.Safepoint.poll();
                }
            });
            sched.spawn(() -> {
                long start = System.nanoTime();
                // The cap ends a starved run (the spinner never runs to set stop).
                while (!stop.get() && System.nanoTime() - start < capNanos) {
                    ping.send(1L);
                    pong.recv();
                    rounds.incrementAndGet();
                    graalgo.safepoint.Safepoint.poll();
                }
                ping.close();
            });
            sched.spawn(() -> {
                long start = System.nanoTime();
                long seen = rounds.get();
                int n = 0;
                while (n < HANDOFF_TURNS && System.nanoTime() - start < capNanos) {
                    graalgo.safepoint.Safepoint.poll();
                    long r = rounds.get();
                    if (r != seen) {
                        n++;
                        seen = r;
                    }
                }
                turns[0] = n;
                stop.set(true);
            });
        });
        if (turns[0] < HANDOFF_TURNS) {
            throw new AssertionError("ping-pong pair starved the spinner: " + turns[0] + " of "
                    + HANDOFF_TURNS + " turns");
        }
        if (rounds.get() == 0) {
            throw new AssertionError("spinner starved the ping-pong pair");
        }
    }

    /** Turns {@link #testHandoffPairDoesNotStarveSpinner} waits for (~4 ms each when fair). */
    private static final int HANDOFF_TURNS = 40;

    /**
     * BUG-0038 (torture leg F6): a {@code select} receiving on {@code ping}
     * and {@code quit} races a plain {@code ping} send on every round: a
     * sender must wake the selector however far it is into the select.
     * Half the pairs end with a send on {@code quit}, half with a close.
     * With the protocol that locked one channel at a time, a single
     * repetition (32 pairs x 300 rounds) hung in 2 of 3 runs; four fresh
     * schedulers make a miss unlikely (the quiescence timeout reports it).
     * The forced interleavings are SelectAtomicityTest's.
     */
    public void testSelectRecvRacesSend() throws Exception {
        for (int rep = 0; rep < 4; rep++) {
            selectRecvRacesSendOnce();
        }
    }

    private void selectRecvRacesSendOnce() throws Exception {
        final int pairs = 32, rounds = 300;
        final AtomicLong ponged = new AtomicLong();
        final AtomicLong bad = new AtomicLong();
        withScheduler(4, SchedulerCore.DEFAULT_QUANTUM_NANOS, () -> {
            for (int i = 0; i < pairs; i++) {
                final boolean closeQuit = (i & 1) == 1;
                GoChan ping = new GoChan(0, 0L);
                GoChan pong = new GoChan(0, 0L);
                GoChan quit = new GoChan(0, 0L);
                sched.spawn(() -> {
                    for (;;) {
                        int idx = graalgo.runtime.ChanOps.selectGo(
                                new graalgo.runtime.ChanOps.SelectCase[]{
                                    new graalgo.runtime.ChanOps.SelectCase(ping, false, null),
                                    new graalgo.runtime.ChanOps.SelectCase(quit, false, null),
                                });
                        if (idx == 1) {
                            if (graalgo.runtime.ChanOps.selectRecvOk() == closeQuit) {
                                bad.incrementAndGet(); // ok must be !closed
                            }
                            return;
                        }
                        pong.send((Long) graalgo.runtime.ChanOps.selectRecvValue() + 1);
                    }
                });
                sched.spawn(() -> {
                    for (long k = 0; k < rounds; k++) {
                        ping.send(k);
                        if ((Long) pong.recv().value() != k + 1) {
                            bad.incrementAndGet();
                        }
                        ponged.incrementAndGet();
                    }
                    if (closeQuit) {
                        quit.close();
                    } else {
                        quit.send(0L);
                    }
                });
            }
        });
        assertEquals((long) pairs * rounds, ponged.get(), "select/send ping-pong rounds");
        assertEquals(0, bad.get(), "select/send ping-pong wrong values or ok bits");
    }
}

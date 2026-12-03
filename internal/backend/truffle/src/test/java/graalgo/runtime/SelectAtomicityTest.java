package graalgo.runtime;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import graalgo.sched.SchedulerCore;

/**
 * Forced interleavings against a {@code select} that is polling and enqueueing (gc's
 * {@code selectgo} does both with every channel locked).
 *
 * <p>BUG-0102: the select used to lock one channel at a time under a transient claim of its own,
 * and a buffered send (or receive) on a channel it had already passed completed through the
 * buffer, past the select's waiter: the select parked with a case ready, until some other case
 * woke it (test/m1r/programs/finalizers.go: the finalizer's event sat in the buffered channel
 * while {@code select} waited out its 20 s timeout). BUG-0103: with a send and a receive on one
 * unbuffered channel, the same select found its own waiter claimed by itself and retried
 * forever.
 */
public final class SelectAtomicityTest {

    /** Attempts of each interleaving: the poll order is random, both orders must pass. */
    private static final int ROUNDS = 32;

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    private static SchedulerCore installScheduler() {
        SchedulerCore sched = new SchedulerCore(2, SchedulerCore.DEFAULT_QUANTUM_NANOS);
        sched.start();
        SchedulerCore.install(sched);
        return sched;
    }

    /**
     * An empty unbuffered channel that runs {@code action} on another thread while the select
     * tries it, and goes on only when that thread is done or waits for a channel the select
     * holds: the other party of a race, at its worst moment.
     */
    private static final class Interposer extends GoChan {
        private final Runnable action;
        private final AtomicBoolean fired = new AtomicBoolean();
        volatile Thread other;

        Interposer(Runnable action) {
            super(0, 0L);
            this.action = action;
        }

        @Override
        RecvResult tryRecv(SchedulerCore sched) {
            if (fired.compareAndSet(false, true)) {
                Thread t = new Thread(action, "select-interposer");
                t.setDaemon(true);
                other = t;
                t.start();
                while (t.isAlive() && t.getState() != Thread.State.BLOCKED) {
                    Thread.onSpinWait();
                }
            }
            return super.tryRecv(sched);
        }
    }

    private static int select(SchedulerCore sched, ChanOps.SelectCase... cases) throws Exception {
        AtomicInteger chosen = new AtomicInteger(-1);
        CountDownLatch done = new CountDownLatch(1);
        sched.spawn(() -> {
            chosen.set(ChanOps.selectGo(cases));
            done.countDown();
        });
        assertTrue(done.await(5, TimeUnit.SECONDS),
                "select stayed parked although one of its cases became ready");
        return chosen.get();
    }

    /** BUG-0102: a value buffered while the select looks at another channel reaches it. */
    public void testBufferedSendDuringSelectWakesIt() throws Exception {
        SchedulerCore sched = installScheduler();
        try {
            for (int i = 0; i < ROUNDS; i++) {
                GoChan events = new GoChan(1, 0L);
                Interposer quiet = new Interposer(() -> events.send(7L));
                int chosen = select(sched,
                        new ChanOps.SelectCase(events, false, null),
                        new ChanOps.SelectCase(quiet, false, null));
                assertTrue(chosen == 0, "chose case " + chosen);
                quiet.other.join(5000);
                assertTrue(events.buffered() == 0, "the value was not received");
            }
        } finally {
            SchedulerCore.install(null);
        }
    }

    /** BUG-0102, send side: space freed while the select looks at another channel is used. */
    public void testBufferedReceiveDuringSelectWakesItsSender() throws Exception {
        SchedulerCore sched = installScheduler();
        try {
            for (int i = 0; i < ROUNDS; i++) {
                GoChan full = new GoChan(1, 0L);
                full.send(1L);
                Interposer quiet = new Interposer(() -> full.recv());
                int chosen = select(sched,
                        new ChanOps.SelectCase(full, true, 2L),
                        new ChanOps.SelectCase(quiet, false, null));
                assertTrue(chosen == 0, "chose case " + chosen);
                quiet.other.join(5000);
                assertTrue(full.buffered() == 1 && Long.valueOf(2L).equals(full.recv().value()),
                        "the select's value is not in the buffer");
            }
        } finally {
            SchedulerCore.install(null);
        }
    }

    /** BUG-0103: a select cannot rendezvous with itself; it parks until someone else comes. */
    public void testSendAndReceiveOnOneChannelParks() throws Exception {
        SchedulerCore sched = installScheduler();
        try {
            GoChan ch = new GoChan(0, 0L);
            AtomicInteger chosen = new AtomicInteger(-1);
            CountDownLatch done = new CountDownLatch(1);
            sched.spawn(() -> {
                chosen.set(ChanOps.selectGo(new ChanOps.SelectCase[] {
                    new ChanOps.SelectCase(ch, true, 5L),
                    new ChanOps.SelectCase(ch, false, null),
                }));
                done.countDown();
            });
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (ch.sendWaitersCount() != 1 || ch.recvWaitersCount() != 1) {
                assertTrue(System.nanoTime() < deadline, "the select never parked on both cases");
                Thread.sleep(1);
            }
            assertTrue(chosen.get() == -1, "the select completed with nobody else there");
            AtomicInteger got = new AtomicInteger();
            sched.spawn(() -> got.set(((Long) ch.recv().value()).intValue()));
            assertTrue(done.await(5, TimeUnit.SECONDS), "a receiver did not wake the select");
            assertTrue(chosen.get() == 0, "chose case " + chosen.get());
            assertTrue(ch.sendWaitersCount() == 0 && ch.recvWaitersCount() == 0,
                    "waiters left behind");
        } finally {
            SchedulerCore.install(null);
        }
    }
}

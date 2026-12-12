package graalgo.runtime;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import graalgo.sched.SchedulerCore;

/**
 * Timer heap unit tests (GG-SCHED-0006): sleep parks (slot release at GOMAXPROCS=1), the
 * sleep(0) fast path, sleep order, and the callback timers the Go runtime's
 * {@code time.Timer}/{@code Ticker} are built on. Their Go-level semantics (Stop/Reset,
 * Go 1.23 synchronous channels, tickers) are checked against gc by {@code make test-m1c}
 * ({@code test/m1c/programs/time_timers.go}).
 *
 * <p>verifies: GG-SCHED-0006 (timer slice)
 */
public final class TimerTest {

    private static void assertTrue(boolean c, String msg) {
        if (!c) {
            throw new AssertionError(msg);
        }
    }

    private static void assertEquals(Object e, Object a, String msg) {
        if (!e.equals(a)) {
            throw new AssertionError(msg + " expected=" + e + " actual=" + a);
        }
    }

    private SchedulerCore sched;

    private void withScheduler(int gmp, ThrowingRunnable body) throws Exception {
        sched = new SchedulerCore(gmp, SchedulerCore.DEFAULT_QUANTUM_NANOS);
        sched.start();
        SchedulerCore.install(sched);
        try {
            body.run();
            sched.awaitQuiescence();
        } finally {
            SchedulerCore.install(null);
        }
    }

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    // Sleep parks the goroutine and releases its slot: at GOMAXPROCS=1 a
    // sleeping peer must not starve a busy one. Mutation (sleep via
    // Thread.sleep, i.e. without parkCurrent) keeps the only P and the
    // busy goroutine never runs → counter stays 0 → red.
    // verifies: GG-SCHED-0006 (P2-D4 falsifier)
    public void testSleepReleasesSlot() throws Exception {
        AtomicLong counter = new AtomicLong();
        AtomicBoolean stop = new AtomicBoolean();
        withScheduler(1, () -> {
            sched.spawn(() -> SchedulerCore.current().sleep(800_000_000L));
            sched.spawn(() -> {
                while (!stop.get()) {
                    counter.incrementAndGet();
                }
            });
            Thread.sleep(300); // sleeper still parked (800ms)
            long c = counter.get();
            assertTrue(c > 1000,
                    "busy goroutine starved at GOMAXPROCS=1 while peer slept: " + c);
            stop.set(true);
        });
        assertTrue(sched.maxInflightObserved() <= 1,
                "cap violated: maxInflight=" + sched.maxInflightObserved());
    }

    // Sleep(0)/Sleep(-1) return immediately and enqueue no timer.
    public void testSleepZeroImmediate() throws Exception {
        AtomicBoolean done = new AtomicBoolean();
        withScheduler(1, () -> {
            sched.spawn(() -> {
                SchedulerCore.current().sleep(0);
                SchedulerCore.current().sleep(-1);
                done.set(true);
            });
        });
        assertTrue(done.get(), "sleep(0) goroutine did not complete");
        assertTrue(sched.timerHeap().pendingCount() == 0,
                "sleep(0) enqueued a timer");
    }

    // Three sleeps fire in deadline order. P1-2: separations ≥300ms;
    // 50ms sat inside the measured fire-lateness noise band and flaked.
    public void testSleepOrder() throws Exception {
        StringBuilder log = new StringBuilder();
        withScheduler(2, () -> {
            sched.spawn(() -> {
                SchedulerCore.current().sleep(900_000_000L);
                synchronized (log) {
                    log.append("slow\n");
                }
            });
            sched.spawn(() -> {
                SchedulerCore.current().sleep(300_000_000L);
                synchronized (log) {
                    log.append("fast\n");
                }
            });
            sched.spawn(() -> {
                SchedulerCore.current().sleep(600_000_000L);
                synchronized (log) {
                    log.append("mid\n");
                }
            });
        });
        assertEquals("fast\nmid\nslow\n", log.toString(), "sleep order");
    }

    // Callback timer: arm, cancel before fire.
    public void testCancelledCallbackDoesNotFire() throws Exception {
        AtomicBoolean fired = new AtomicBoolean();
        withScheduler(1, () -> {
            TimerHeap timers = SchedulerCore.current().timerHeap();
            long id = timers.addCallback(
                    System.nanoTime() + 500_000_000L,
                    () -> fired.set(true));
            timers.cancel(id);
            Thread.sleep(700);
        });
        assertTrue(!fired.get(), "cancelled callback timer fired");
    }

    // P2-7: pin the b3a7546 headline — the timer callback runs on
    // the timer thread (gc timer-proc parity), not a carrier.
    public void testStartTimerCallbackOnTimerThread() throws Exception {
        AtomicReference<String> threadName = new AtomicReference<>();
        withScheduler(1, () -> {
            SchedulerCore.current().timerHeap().addCallback(System.nanoTime() + 50_000_000L,
                    () -> threadName.set(Thread.currentThread().getName()));
            Thread.sleep(300);
        });
        assertEquals("graalgo-timer", threadName.get(),
                "callback thread");
    }

    // P2-7: a throwing timer callback does not kill the timer thread —
    // the next timer still fires.
    public void testThrowingCallbackDoesNotKillTimerThread() throws Exception {
        // Waits for the second callback, never for a guessed duration (BUG-0482: a 400 ms sleep
        // failed under load).
        java.util.concurrent.CountDownLatch secondRan = new java.util.concurrent.CountDownLatch(1);
        AtomicBoolean ran = new AtomicBoolean();
        withScheduler(1, () -> {
            SchedulerCore.current().timerHeap().addCallback(System.nanoTime() + 50_000_000L,
                    () -> { throw new RuntimeException("boom"); });
            SchedulerCore.current().timerHeap().addCallback(System.nanoTime() + 150_000_000L,
                    secondRan::countDown);
            ran.set(secondRan.await(60, java.util.concurrent.TimeUnit.SECONDS));
        });
        assertTrue(ran.get(),
                "timer thread died after throwing callback");
    }

    /**
     * A sleep timer whose wake fails (BUG-0306) neither kills the timer thread nor goes
     * unreported. The failure is injected through the park contract (BUG-0303): the sleeper's
     * handle already holds a pending wake, so the timer's unpark is a second one for one wait —
     * an internal error. Then a later timer must still fire, and the scheduler records the
     * crash. Mutation: no catch in timerLoop — the second timer never fires (red); no
     * double-unpark check — nothing is reported (red).
     */
    public void testFailingSleepWakeIsReportedAndTimersGoOn() throws Exception {
        java.util.concurrent.CountDownLatch armed = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch secondFired = new java.util.concurrent.CountDownLatch(1);
        withScheduler(1, () -> {
            sched.spawn(() -> {
                SchedulerCore s = SchedulerCore.current();
                graalgo.sched.GoroutineHandle self = s.currentGoroutine();
                s.unpark(self); // a wake that this goroutine never parks for: its permit stays
                s.timerHeap().addSleep(System.nanoTime(), self);
                armed.countDown();
                try {
                    release.await();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            });
            assertTrue(armed.await(10, java.util.concurrent.TimeUnit.SECONDS), "sleep timer armed");
            sched.timerHeap().addCallback(System.nanoTime(), secondFired::countDown);
            boolean fired = secondFired.await(10, java.util.concurrent.TimeUnit.SECONDS);
            release.countDown();
            assertTrue(fired, "the timer thread died with the failed wake");
            assertTrue(sched.crashed(), "the failed wake was not reported");
        });
    }
}

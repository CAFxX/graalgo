package graalgo.sched;

import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * P2-M3 blocking-I/O slot tests (WS C; GG-0063, GG-SCHED-0006).
 *
 * <p>Netpoller deletion: blocking I/O runs on the virtual thread
 * bracketed by {@code ioEnter} (hands its P on) /
 * {@code ioExit} (takes an idle P, or queues for one). A goroutine blocked
 * in I/O must not count against GOMAXPROCS.
 *
 * <p>verifies: GG-SCHED-0006 (io slice: ioEnter/ioExit slot accounting)
 */
public final class IoSlotsTest {

    private static void assertTrue(boolean c, String msg) {
        if (!c) {
            throw new AssertionError(msg);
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

    /**
     * GOMAXPROCS=1: a goroutine blocked in real blocking I/O must not
     * starve a busy peer. Mutation (ioEnter without slot release, or
     * ioExit without re-acquire): the busy goroutine is never admitted
     * (inflight stuck at 1) → counter stays 0 → red. Also asserts the
     * hard cap was never exceeded.
     */
    public void testIoEnterReleasesSlot() throws Exception {
        AtomicLong counter = new AtomicLong();
        AtomicBoolean stop = new AtomicBoolean();
        AtomicBoolean inIo = new AtomicBoolean();
        AtomicBoolean readerDone = new AtomicBoolean();
        AtomicReference<Throwable> readerError = new AtomicReference<>();
        withScheduler(1, () -> {
            PipedInputStream in = new PipedInputStream();
            PipedOutputStream out = new PipedOutputStream(in);
            sched.spawn(() -> {
                sched.ioEnter();
                inIo.set(true);
                try {
                    int b = in.read(); // N4: parks in a monitor wait
                    // (PipedInputStream), not a syscall — but it does block
                    // the carrier thread, which is what the slot-release
                    // accounting must survive.
                    if (b != 7) {
                        throw new AssertionError("short read: " + b);
                    }
                } catch (java.io.IOException e) {
                    readerError.set(e);
                } finally {
                    sched.ioExit();
                }
                readerDone.set(true);
            });
            // Wait until the reader is inside blocking I/O (slot released
            // synchronously by ioEnter).
            long deadline = System.currentTimeMillis() + 5000;
            while (!inIo.get()) {
                if (System.currentTimeMillis() > deadline) {
                    throw new AssertionError("reader never entered blocking I/O");
                }
                Thread.sleep(5);
            }
            // Busy peer must now be admittable at cap=1.
            sched.spawn(() -> {
                while (!stop.get()) {
                    counter.incrementAndGet();
                }
            });
            Thread.sleep(300);
            long c = counter.get();
            assertTrue(c > 1000,
                    "busy goroutine starved at GOMAXPROCS=1 while peer in I/O: " + c);
            out.write(7);
            out.flush();
            stop.set(true);
            out.close();
        });
        assertTrue(readerError.get() == null,
                "reader failed: " + readerError.get());
        assertTrue(readerDone.get(), "reader did not complete after ioExit");
        assertTrue(sched.maxInflightObserved() <= 1,
                "cap violated: max Ps held=" + sched.maxInflightObserved());
    }

    // ioExit re-acquires the slot: the goroutine continues and the cap
    // still holds when both run. P2-2: pins the re-acquire — a no-op
    // ioExit leaves inIo set, so the second ioEnter/ioExit pair throws
    // the re-entrant ISE instead of succeeding (the old assertions
    // passed vacuously under a no-op ioExit).
    public void testIoExitReacquiresSlot() throws Exception {
        AtomicBoolean continued = new AtomicBoolean();
        AtomicBoolean inIoAfter = new AtomicBoolean(true);
        AtomicReference<String> err = new AtomicReference<>();
        withScheduler(1, () -> {
            sched.spawn(() -> {
                sched.ioEnter();
                // No actual blocking: immediate re-acquire.
                sched.ioExit();
                inIoAfter.set(sched.currentGoroutine().inIo);
                try {
                    sched.ioEnter();
                    sched.ioExit();
                } catch (IllegalStateException ise) {
                    err.set(ise.getMessage());
                }
                continued.set(true);
            });
        });
        assertTrue(err.get() == null, "second ioEnter/ioExit failed: " + err.get());
        assertTrue(!inIoAfter.get(), "inIo still set after ioExit");
        assertTrue(continued.get(), "goroutine did not continue after ioExit");
        assertTrue(sched.maxInflightObserved() <= 1,
                "cap violated: max Ps held=" + sched.maxInflightObserved());
    }

    // Re-entrant ioEnter fails fast on the calling thread.
    public void testReentrantIoEnterFails() throws Exception {
        AtomicReference<String> err = new AtomicReference<>();
        withScheduler(1, () -> {
            sched.spawn(() -> {
                sched.ioEnter();
                try {
                    sched.ioEnter();
                } catch (IllegalStateException e) {
                    err.set(e.getMessage());
                } finally {
                    sched.ioExit();
                }
            });
        });
        assertTrue(err.get() != null && err.get().contains("re-entrant ioEnter"),
                "expected re-entrant ioEnter failure, got: " + err.get());
    }

    // Unpaired ioExit fails fast on the calling thread (no scheduler
    // state touched).
    public void testUnpairedIoExitFails() throws Exception {
        AtomicReference<String> err = new AtomicReference<>();
        withScheduler(1, () -> {
            sched.spawn(() -> {
                try {
                    sched.ioExit();
                } catch (IllegalStateException e) {
                    err.set(e.getMessage());
                }
            });
        });
        assertTrue(err.get() != null && err.get().contains("ioExit without ioEnter"),
                "expected unpaired ioExit failure, got: " + err.get());
    }

    // A goroutine whose body ends inside ioEnter…ioExit (outside a teardown) is a runtime bug:
    // recorded as a crash (the process exits 1), the goroutine still ends cleanly.
    public void testExitWhileInIoIsACrash() throws Exception {
        withScheduler(1, () -> sched.spawn(sched::ioEnter));
        assertTrue(sched.crashed(), "exit inside the I/O bracket recorded as a crash");
        assertTrue(sched.numGoroutines() == 0, "the goroutine ended");
    }

    // A park between ioEnter and ioExit fails fast: the goroutine holds no P then, so a park
    // would hand on a P it does not have.
    public void testParkWhileInIoFails() throws Exception {
        AtomicReference<Throwable> err = new AtomicReference<>();
        withScheduler(1, () -> {
            sched.spawn(() -> {
                sched.ioEnter();
                try {
                    sched.parkCurrent(null);
                } catch (IllegalStateException e) {
                    err.set(e);
                } finally {
                    sched.ioExit();
                }
            });
        });
        assertTrue(err.get() != null && err.get().getMessage().contains("park in blocking I/O"),
                "expected park-in-I/O failure, got: " + err.get());
    }

    // M10 (P3-M10 WS J, self-attack F6): ioEnter/ioExit from a thread
    // that is not a scheduler goroutine fail fast with a named
    // IllegalStateException — they must not touch another goroutine's
    // P, block, or corrupt the scheduler. The attack is the
    // cross-thread call: the caller's ThreadLocal has no handle.
    public void testIoEnterExitFromForeignThreadFails() throws Exception {
        AtomicBoolean ok = new AtomicBoolean();
        withScheduler(1, () -> {
            // Main (test) thread: not a goroutine — both must fail fast.
            try {
                sched.ioEnter();
                throw new AssertionError("ioEnter from foreign thread must fail fast");
            } catch (IllegalStateException e) {
                assertTrue(e.getMessage().contains("not a scheduler goroutine"),
                        "wrong message: " + e.getMessage());
            }
            try {
                sched.ioExit();
                throw new AssertionError("ioExit from foreign thread must fail fast");
            } catch (IllegalStateException e) {
                assertTrue(e.getMessage().contains("not a scheduler goroutine"),
                        "wrong message: " + e.getMessage());
            }
            // And a goroutine's paired ioEnter/ioExit still works after
            // the failed foreign calls (no accounting corruption).
            sched.spawn(() -> {
                sched.ioEnter();
                sched.ioExit();
                ok.set(true);
            });
        });
        assertTrue(ok.get(), "paired ioEnter/ioExit broke after foreign-thread failures");
    }
}

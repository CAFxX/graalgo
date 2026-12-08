package graalgo.sched;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import graalgo.runtime.sync.PinLock;
import graalgo.syscall.ProcessStdio;
import jdk.internal.vm.Continuation;
import jdk.internal.vm.ContinuationScope;

/**
 * P2-M1 scheduler-core unit tests (WS A).
 *
 * <p>Red-green discipline: every test fails against a broken scheduler
 * (no quantum check, no cap assert, lost wakeups) and passes against the
 * real one. GG IDs activate here per the plan's activation policy via
 * {@code verifies:} annotations in javadoc.
 */
public final class SchedulerCoreTest {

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

    // ---------- fatal report ----------

    /**
     * The descriptor of {@code runtime/debug.SetCrashOutput}: setting it returns the previous
     * one and writes to it once, so that no later crash is the first to need the writer; teardown
     * closes it (an embedder's reader of a pipe must see it end).
     */
    public void testCrashDescriptor() throws Exception {
        Path first = Files.createTempFile("crash", "first");
        Path second = Files.createTempFile("crash", "second");
        try {
            int a = ProcessStdio.open(first.toString(), ProcessStdio.O_WRITE_TRUNC);
            int b = ProcessStdio.open(second.toString(), ProcessStdio.O_WRITE_TRUNC);
            SchedulerCore sched = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS);
            assertEquals(SchedulerCore.NO_CRASH_FD, sched.setCrashFd(b), "none at first");
            long writes = writeCalls();
            assertEquals(b, sched.setCrashFd(a), "previous");
            assertTrue(writeCalls() > writes, "no write(2) at set time");
            sched.terminate(1_000);
            assertTrue(!names(a, first), "closed at teardown");
            assertTrue(names(b, second), "the replaced descriptor is the caller's");
            ProcessStdio.close(b);
        } finally {
            Files.delete(first);
            Files.delete(second);
        }
    }

    /**
     * From the claim of the fatal report the descriptor is the reporter's: it cannot be replaced,
     * a teardown in mid-report leaves it open (the number could be another context's file by the
     * time of the write), and the reporter closes it behind its copy.
     */
    public void testCrashDescriptorBelongsToTheReporter() throws Exception {
        Path file = Files.createTempFile("crash", "report");
        try {
            int fd = ProcessStdio.open(file.toString(), ProcessStdio.O_WRITE_TRUNC);
            SchedulerCore sched = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS);
            sched.setCrashFd(fd);
            assertTrue(sched.claimFatalReport(), "claim");
            assertEquals(SchedulerCore.NO_CRASH_FD, sched.setCrashFd(1 << 30), "nothing to close");
            sched.terminate(1_000);
            assertTrue(names(fd, file), "closed under the reporter");
            sched.copyToCrashOutput("report");
            assertTrue(Files.readString(file).equals("report"), "the copy");
            assertTrue(!names(fd, file), "the reporter closes it");

            SchedulerCore broken = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS);
            broken.setCrashFd(1 << 30);
            assertTrue(broken.claimFatalReport(), "claim");
            broken.copyToCrashOutput("a descriptor that is not open loses the copy, silently");
        } finally {
            Files.delete(file);
        }
    }

    /** Whether {@code fd} is open on {@code file}; a closed number may be reused at once. */
    private static boolean names(int fd, Path file) throws IOException {
        Path link = Path.of("/proc/self/fd/" + fd);
        return Files.exists(link) && Files.isSameFile(link, file);
    }

    /** The calling thread's {@code write(2)} calls so far, those of no bytes included. */
    private static long writeCalls() throws IOException {
        for (String line : Files.readAllLines(Path.of("/proc/thread-self/io"))) {
            if (line.startsWith("syscw: ")) {
                return Long.parseLong(line.substring("syscw: ".length()));
            }
        }
        throw new AssertionError("/proc/thread-self/io has no syscw");
    }

    // ---------- spawn / join / quiescence ----------

    /**
     * Basic spawn/join: N goroutines each do work; all complete.
     * (No specific GG ID; exercises spawn/admission machinery.)
     */
    public void testSpawnAndJoin() throws Exception {
        SchedulerCore sched = new SchedulerCore(4, SchedulerCore.DEFAULT_QUANTUM_NANOS);
        sched.start();
        SchedulerCore.install(sched);
        try {
            int n = 50;
            AtomicInteger done = new AtomicInteger();
            for (int i = 0; i < n; i++) {
                sched.spawn(done::incrementAndGet);
            }
            sched.awaitQuiescence();
            assertEquals(n, done.get(), "all goroutines ran");
            assertEquals(0, sched.runnableCount(), "quiescence: none live");
        } finally {
            SchedulerCore.install(null);
        }
    }

    // ---------- numGoroutines (PKG-023: runtime.NumGoroutine) ----------

    /**
     * PKG-023: {@code numGoroutines()} counts exactly the goroutines that
     * currently exist. N goroutines are spawned and parked
     * (scheduler-aware park — blocked goroutines must count, like gc);
     * the count is asserted while they are blocked, then all are woken
     * and the count is asserted again at quiescence.
     *
     * <p>Red-green: fails if the counter misses spawns (blocked-phase
     * assert), misses completions (quiescence assert), or excludes
     * parked goroutines.
     */
    public void testNumGoroutines() throws Exception {
        SchedulerCore sched = new SchedulerCore(16, SchedulerCore.DEFAULT_QUANTUM_NANOS);
        sched.start();
        SchedulerCore.install(sched);
        try {
            int n = 8;
            CountDownLatch parked = new CountDownLatch(n);
            List<GoroutineHandle> handles = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                handles.add(sched.spawn(() -> {
                    parked.countDown();
                    // Scheduler-aware park: releases the in-flight slot
                    // (runner rule: never JVM-block inside a goroutine).
                    sched.parkCurrent(null);
                }));
            }
            assertTrue(parked.await(10, TimeUnit.SECONDS), "all goroutines parked");
            assertEquals(n, sched.numGoroutines(),
                    "N blocked goroutines counted while parked");
            for (GoroutineHandle h : handles) {
                sched.unpark(h);
            }
            sched.awaitQuiescence();
            assertEquals(0, sched.numGoroutines(), "quiescence: none live");
        } finally {
            SchedulerCore.install(null);
        }
    }

    /**
     * Quiescence at scale: 10k goroutines all run to completion.
     * P2-M1 acceptance: quiescence probe green at 10k goroutines.
     * (No specific GG ID; exercises the quiescence machinery.)
     *
     * <p>The canonical spawn-loop-then-await pattern: the monitor-based
     * quiescence (reviewer2 P0) re-checks the live count at await time,
     * so a transient zero mid-loop cannot cause an early return.
     */
    public void testQuiescenceAt10k() throws Exception {
        SchedulerCore sched = new SchedulerCore(2, SchedulerCore.DEFAULT_QUANTUM_NANOS);
        sched.start();
        SchedulerCore.install(sched);
        try {
            int n = 10_000;
            AtomicInteger done = new AtomicInteger();
            for (int i = 0; i < n; i++) {
                sched.spawn(done::incrementAndGet);
            }
            sched.awaitQuiescence();
            assertEquals(n, done.get(), "10k goroutines all ran");
            assertTrue(sched.maxInflightObserved() <= 2,
                    "cap held at 10k: max Ps held=" + sched.maxInflightObserved());
        } finally {
            SchedulerCore.install(null);
        }
    }

    // ---------- park / unpark ----------

    /**
     * verifies: GG-WAKE-0004 (no lost wakeup under stress).
     * 200 park/unpark cycles, each unpark after the park is published; a
     * lost wakeup hangs the cycle.
     */
    public void testParkUnparkStress() throws Exception {
        SchedulerCore sched = new SchedulerCore(2, 3_600_000_000_000L);
        sched.start();
        SchedulerCore.install(sched);
        try {
            for (int i = 0; i < 200; i++) {
                CountDownLatch resumed = new CountDownLatch(1);
                GoroutineHandle h = sched.spawn(() -> {
                    sched.parkCurrent(null);
                    resumed.countDown();
                });
                awaitParked(h);
                sched.unpark(h);
                assertTrue(resumed.await(5, TimeUnit.SECONDS),
                        "cycle " + i + ": wakeup lost");
            }
            sched.awaitQuiescence();
        } finally {
            SchedulerCore.install(null);
        }
    }

    // ---------- cap enforcement ----------

    /**
     * verifies: GG-SCHED-0009 (cap held under load).
     * 8 spinners at cap=2: max in-flight never exceeds 2, all finish.
     */
    public void testCapEnforcedUnderLoad() throws Exception {
        SchedulerCore sched = new SchedulerCore(2, 20_000_000L); // 20ms quantum
        sched.start();
        SchedulerCore.install(sched);
        try {
            int n = 8;
            AtomicInteger done = new AtomicInteger();
            AtomicBoolean stop = new AtomicBoolean();
            for (int i = 0; i < n; i++) {
                sched.spawn(() -> {
                    long iters = 0;
                    while (!stop.get()) {
                        iters++;
                        if ((iters & 0xFFF) == 0) {
                            sched.pollCurrentThread();
                        }
                    }
                    done.incrementAndGet();
                });
            }
            Thread.sleep(400);
            stop.set(true);
            sched.awaitQuiescence();
            assertEquals(n, done.get(), "all spinners finished");
            assertTrue(sched.maxInflightObserved() <= 2,
                    "cap=2 held: max Ps held=" + sched.maxInflightObserved());
            assertTrue(sched.maxInflightObserved() >= 1,
                    "sanity: something actually ran");
        } finally {
            SchedulerCore.install(null);
        }
    }

    // ---------- quantum expiry ----------

    /**
     * verifies: GG-SCHED-0007 (quantum park at Safepoint.poll).
     * cap=1, infinite spinner + one-shot: the one-shot only runs if the
     * spinner is preempted. Red-green: fails (timeout) when the quantum
     * check is disabled.
     */
    public void testQuantumExpiryPreempts() throws Exception {
        SchedulerCore sched = new SchedulerCore(1, 20_000_000L); // 20ms quantum
        sched.start();
        SchedulerCore.install(sched);
        try {
            AtomicBoolean stop = new AtomicBoolean();
            AtomicLong spinnerIters = new AtomicLong();
            // Infinite spinner: would hold cap=1 forever without preemption.
            sched.spawn(() -> {
                while (!stop.get()) {
                    spinnerIters.incrementAndGet();
                    sched.pollCurrentThread(); // what the AST Safepoint.poll does
                }
            });
            CountDownLatch oneshot = new CountDownLatch(1);
            sched.spawn(oneshot::countDown);
            assertTrue(oneshot.await(10, TimeUnit.SECONDS),
                    "one-shot goroutine starved: quantum expiry did not preempt the spinner");
            assertTrue(spinnerIters.get() > 0, "spinner actually spun");
            stop.set(true);
            sched.awaitQuiescence();
        } finally {
            SchedulerCore.install(null);
        }
    }

    /**
     * Safepoint.poll() resolves to the Phase-2 overlay (not the Phase-1
     * stub) and delegates to the installed scheduler.
     * (No specific GG ID; exercises the overlay wiring.)
     * The same preemption through the REAL replacement
     * {@code graalgo.safepoint.Safepoint.poll()} — proves the classpath
     * overlay resolves to Phase-2 semantics.
     */
    public void testSafepointPollWiring() throws Exception {
        SchedulerCore sched = new SchedulerCore(1, 20_000_000L);
        sched.start();
        SchedulerCore.install(sched);
        try {
            AtomicBoolean stop = new AtomicBoolean();
            sched.spawn(() -> {
                while (!stop.get()) {
                    graalgo.safepoint.Safepoint.poll();
                }
            });
            CountDownLatch oneshot = new CountDownLatch(1);
            sched.spawn(oneshot::countDown);
            assertTrue(oneshot.await(10, TimeUnit.SECONDS),
                    "Safepoint.poll() did not trigger quantum preemption "
                    + "(overlay not active?)");
            stop.set(true);
            sched.awaitQuiescence();
        } finally {
            SchedulerCore.install(null);
        }
    }

    /**
     * Bounded stress (~2 s): spinners run while another goroutine toggles
     * GOMAXPROCS between 1 and the carrier count as fast as it can. Any
     * spurious scheduler invariant violation halts the JVM (loud failure).
     */
    public void testConcurrentGomaxprocsToggleStress() throws Exception {
        SchedulerCore sched = new SchedulerCore(1, 1_000_000L); // 1 ms quantum
        sched.start();
        java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
        int hi = Math.min(8, sched.carrierParallelism());
        for (int i = 0; i < 6; i++) {
            sched.spawn(() -> {
                while (!stop.get()) {
                    sched.pollCurrentThread();
                }
            });
        }
        for (int t = 0; t < 2; t++) {
            sched.spawn(() -> {
                int n = 0;
                while (!stop.get()) {
                    sched.setGomaxprocs((n++ & 1) == 0 ? hi : 1);
                    sched.pollCurrentThread();
                }
            });
        }
        Thread.sleep(2000);
        stop.set(true);
        sched.awaitQuiescence();
        assertTrue(sched.maxInflightObserved() <= hi, "max inflight " + sched.maxInflightObserved());
    }

    /** Waits until {@code h} is parked (its status published as WAITING). */
    private static void awaitParked(GoroutineHandle h) {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (h.status() != GoroutineHandle.WAITING) {
            assertTrue(System.nanoTime() < deadline, "goroutine " + h.id + " never parked");
            Thread.onSpinWait();
        }
    }

    // ---------- failure discipline ----------

    /**
     * verifies: GG-WAKE-0004 (wake action not dropped).
     * Reviewer1 P0-2: unpark-before-park must still run the wake action,
     * on the woken vthread. Red-green: fails pre-fix (action dropped).
     */
    public void testWakeActionSurvivesUnparkBeforePark() throws Exception {
        SchedulerCore sched = new SchedulerCore(2, 3_600_000_000_000L);
        sched.start();
        SchedulerCore.install(sched);
        try {
            AtomicBoolean actionRan = new AtomicBoolean();
            AtomicReference<GoroutineHandle> actionGoroutine = new AtomicReference<>();
            CountDownLatch resumed = new CountDownLatch(1);
            CountDownLatch unparked = new CountDownLatch(1);
            GoroutineHandle h = sched.spawn(() -> {
                awaitUninterrupted(unparked);
                sched.parkCurrent(() -> {
                    actionRan.set(true);
                    actionGoroutine.set(sched.currentGoroutine());
                });
                resumed.countDown();
            });
            sched.unpark(h); // before the goroutine parks
            unparked.countDown();
            assertTrue(resumed.await(5, TimeUnit.SECONDS), "resumed after early unpark");
            assertTrue(actionRan.get(), "wake action ran (dropped pre-fix)");
            assertTrue(actionGoroutine.get() == h, "wake action ran on the woken goroutine");
            sched.awaitQuiescence();
        } finally {
            SchedulerCore.install(null);
        }
    }

    /**
     * verifies: GG-0074 (Go panic parity).
     * Reviewer1 P1-1: an uncaught panic in a SPAWNED goroutine must be
     * recorded (launcher exits 2), not a silent exit 0 with a raw JVM
     * stack trace.
     */
    public void testSpawnedPanicRecorded() throws Exception {
        SchedulerCore sched = new SchedulerCore(2, SchedulerCore.DEFAULT_QUANTUM_NANOS);
        sched.start();
        SchedulerCore.install(sched);
        try {
            sched.spawn(() -> {
                throw graalgo.runtime.PanicException.runtime(graalgo.runtime.GoErrors.plain("boom"));
            });
            sched.awaitQuiescence();
            assertTrue(sched.panicked(), "spawned panic recorded");
            assertTrue(!sched.crashed(), "panic is not an internal crash");
        } finally {
            SchedulerCore.install(null);
        }
    }

    /**
     * Internal errors are loud: a RuntimeException escaping a goroutine
     * body is recorded as a crash (launcher exits 1), never swallowed.
     * verifies: GG-0074 (Goexit/panic/crash discipline).
     * A RuntimeException escaping a goroutine body is recorded as a
     * crash (launcher exits 1), never swallowed.
     */
    public void testSpawnedRuntimeExceptionRecorded() throws Exception {
        SchedulerCore sched = new SchedulerCore(2, SchedulerCore.DEFAULT_QUANTUM_NANOS);
        sched.start();
        SchedulerCore.install(sched);
        try {
            sched.spawn(() -> {
                throw new IllegalStateException("synthetic internal error");
            });
            sched.awaitQuiescence();
            assertTrue(sched.crashed(), "internal error recorded");
        } finally {
            SchedulerCore.install(null);
        }
    }

    // ---------- yieldCurrent (PKG-040: runtime.Gosched) ----------

    /**
     * PKG-040: {@code yieldCurrent()} really yields the processor. The
     * scheduler runs with a single in-flight slot and a one-hour quantum
     * (so no preemptive quantum expiry can interleave — the quantum
     * deadline {@code nanoTime + 3.6e12} cannot overflow), which makes
     * execution effectively cooperative: the only way a second goroutine
     * runs is a voluntary yield.
     *
     * <p>The spinner is confirmed running (it holds the only slot) before
     * the peer is spawned; the spinner then spins on
     * {@code yieldCurrent()} until it observes the peer's write. With a
     * working yield each iteration parks and re-queues the spinner behind
     * the peer, the peer runs, and the spinner observes it. If the yield
     * were a no-op the spinner would hold the slot forever and the await
     * would time out.
     *
     * <p>Red-green: fails (30s timeout) with the yield call stubbed out;
     * passes with the real {@code yieldCurrent}.
     */
    public void testGoschedYields() throws Exception {
        SchedulerCore sched = new SchedulerCore(1, TimeUnit.HOURS.toNanos(1));
        sched.start();
        SchedulerCore.install(sched);
        try {
            AtomicLong spins = new AtomicLong();
            AtomicBoolean peerRan = new AtomicBoolean(false);
            CountDownLatch spinnerDone = new CountDownLatch(1);
            sched.spawn(() -> {
                while (!peerRan.get()) {
                    sched.yieldCurrent();
                    spins.incrementAndGet();
                }
                spinnerDone.countDown();
            });
            // Wait until the spinner is confirmed running: it holds the
            // only in-flight slot from here on.
            long spinDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (spins.get() < 100 && System.nanoTime() < spinDeadline) {
                Thread.sleep(1);
            }
            assertTrue(spins.get() >= 100, "spinner started and holds the slot");
            // The peer can only be admitted when the spinner yields.
            sched.spawn(() -> peerRan.set(true));
            assertTrue(spinnerDone.await(30, TimeUnit.SECONDS),
                    "spinner observed the peer: yield admitted it");
            assertTrue(peerRan.get(), "peer ran");
            sched.awaitQuiescence();
        } finally {
            SchedulerCore.install(null);
        }
    }

    /**
     * BUG-0270: a goroutine inside a pin section never yields its P (gc: {@code semrelease1}
     * yields only when {@code m.locks == 0}, and procPin raises it). {@code sync.Pool.pinSlow}
     * unlocks {@code allPoolsMu} while pinned; a starving mutex hands off and yields there. In
     * thread mode the yield gave the only P to a goroutine that then blocked on the pin lock,
     * while the lock's holder waited for a P forever (carrier_migration hung under
     * test-goroutine-modes); carrier mode hangs the same way (or, the peer on the holder's
     * carrier, re-enters the carrier-owned reentrant lock). Mutation: no pinned check in
     * {@code quantumPark}: red in both modes (each hangs).
     */
    public void testYieldInsidePinSectionKeepsTheP() throws Exception {
        for (boolean carrierMode : new boolean[] {false, true}) {
            String mode = carrierMode ? "carrier mode" : "thread mode";
            SchedulerCore s = new SchedulerCore(1, TimeUnit.HOURS.toNanos(1),
                    r -> Thread.ofPlatform().unstarted(r), null, carrierMode);
            s.start();
            SchedulerCore prev = SchedulerCore.install(s);
            AtomicBoolean peerInSection = new AtomicBoolean();
            AtomicBoolean overlapped = new AtomicBoolean();
            CountDownLatch done = new CountDownLatch(2);
            try {
                s.spawn(() -> {
                    PinLock.LOCK.lock();
                    try {
                        // Queued behind the holder: the yield below would hand it the only P.
                        s.spawn(() -> {
                            PinLock.LOCK.lock();
                            try {
                                peerInSection.set(true);
                            } finally {
                                PinLock.LOCK.unlock();
                                done.countDown();
                            }
                        });
                        s.yieldCurrent();
                        overlapped.set(peerInSection.get());
                    } finally {
                        PinLock.LOCK.unlock();
                        done.countDown();
                    }
                });
                assertTrue(done.await(10, TimeUnit.SECONDS), mode + ": both pin sections ended");
                assertTrue(!overlapped.get(), mode + ": the peer entered while the holder was pinned");
            } finally {
                SchedulerCore.install(prev);
                assertTrue(s.terminate(10_000).isEmpty(), mode + ": scheduler stopped");
            }
        }
    }

    /** A two-P scheduler in the given mode with an hour's quantum, or null when the host has one CPU. */
    private static SchedulerCore twoPs(boolean carrierMode) throws InterruptedException {
        SchedulerCore s = new SchedulerCore(2, TimeUnit.HOURS.toNanos(1),
                r -> Thread.ofPlatform().unstarted(r), null, carrierMode);
        if (s.cap() < 2) {
            assertTrue(s.terminate(10_000).isEmpty(), "scheduler stopped");
            return null;
        }
        s.start();
        return s;
    }

    /**
     * BUG-0301 (GG-WAKE-0005): a wake deferred in the waker's runnext is flushed by the waker's
     * first poll after the handoff window, so another P runs it while the waker keeps running.
     * The waker may have done this tick's full poll before the wake, so the wake makes its next
     * poll full; without that the deferred wake waited for the next tick (up to 1 ms, not
     * 20 µs). The waker spins for twice the window without polling, then polls once: runnext
     * must be empty after that one poll. Mutation: no forced full poll after a deferred wake —
     * red (unless a tick happens to land inside the 40 µs). Both goroutine modes.
     */
    public void testDeferredWakeFlushedByTheFirstPollAfterTheWindow() throws Exception {
        for (boolean carrierMode : new boolean[] {false, true}) {
            String mode = carrierMode ? "carrier mode" : "thread mode";
            SchedulerCore s = twoPs(carrierMode);
            if (s == null) {
                return;
            }
            SchedulerCore prev = SchedulerCore.install(s);
            AtomicBoolean wokenRan = new AtomicBoolean();
            AtomicReference<String> failure = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(2);
            try {
                GoroutineHandle woken = s.spawn(() -> {
                    s.parkCurrent(null);
                    wokenRan.set(true);
                    done.countDown();
                });
                awaitParked(woken);
                s.spawn(() -> {
                    try {
                        P p = s.currentGoroutine().p;
                        // This tick's full poll happens before the wake: from here on, polls
                        // are fast until the next tick unless the wake makes the next one full.
                        graalgo.safepoint.Safepoint.poll();
                        s.unpark(woken);
                        if (p.runnext != woken) {
                            failure.compareAndSet(null, "the wake was not deferred to runnext");
                            return;
                        }
                        long start = System.nanoTime();
                        while (System.nanoTime() - start < 2 * SchedulerCore.HANDOFF_WINDOW_NANOS) {
                            Thread.onSpinWait(); // no poll inside the window
                        }
                        graalgo.safepoint.Safepoint.poll();
                        if (p.runnext != null) {
                            failure.compareAndSet(null, "the first poll after the window kept the wake");
                        }
                        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                        while (!wokenRan.get() && System.nanoTime() < deadline) {
                            graalgo.safepoint.Safepoint.poll();
                        }
                        if (!wokenRan.get()) {
                            failure.compareAndSet(null, "the woken one did not run beside the waker");
                        }
                    } finally {
                        done.countDown();
                    }
                });
                assertTrue(done.await(20, TimeUnit.SECONDS), mode + ": both goroutines ended");
                assertTrue(failure.get() == null, mode + ": " + failure.get());
            } finally {
                SchedulerCore.install(prev);
                assertTrue(s.terminate(10_000).isEmpty(), mode + ": scheduler stopped");
            }
        }
    }

    /**
     * BUG-0302 (GG-WAKE-0005): a yield queues the goroutine globally and wakes an idle P for it
     * (gc goschedImpl), in both modes. A wakes B (B goes to A's runnext), then yields: A's P runs
     * B, which spins until A has resumed — on the other P, which only a wake can start. Mutation:
     * no wakep after the yield's global put — red in thread mode (A waits behind B's hour-long
     * quantum). In carrier mode the carrier that runs B spins first and its spinner hand-off
     * wakes a P anyway, so that half guards the behavior, not the mutation.
     */
    public void testYieldWakesAnIdleP() throws Exception {
        for (boolean carrierMode : new boolean[] {false, true}) {
            String mode = carrierMode ? "carrier mode" : "thread mode";
            SchedulerCore s = twoPs(carrierMode);
            if (s == null) {
                return;
            }
            SchedulerCore prev = SchedulerCore.install(s);
            AtomicBoolean yielderResumed = new AtomicBoolean();
            AtomicBoolean sawResume = new AtomicBoolean();
            CountDownLatch done = new CountDownLatch(2);
            try {
                GoroutineHandle spinner = s.spawn(() -> {
                    s.parkCurrent(null);
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                    while (!yielderResumed.get() && System.nanoTime() < deadline) {
                        graalgo.safepoint.Safepoint.poll();
                    }
                    sawResume.set(yielderResumed.get());
                    done.countDown();
                });
                awaitParked(spinner);
                s.spawn(() -> {
                    s.unpark(spinner);
                    s.yieldCurrent();
                    yielderResumed.set(true);
                    done.countDown();
                });
                assertTrue(done.await(20, TimeUnit.SECONDS), mode + ": both goroutines ended");
                assertTrue(sawResume.get(), mode + ": the yielder stayed queued while a P was idle");
            } finally {
                SchedulerCore.install(prev);
                assertTrue(s.terminate(10_000).isEmpty(), mode + ": scheduler stopped");
            }
        }
    }

    /**
     * BUG-0303: the park contract — one unpark per registered wait — is enforced: a second unpark
     * while the first one's permit is pending fails fast instead of leaving a permit that would
     * end the goroutine's next, unrelated park spuriously. A teardown's wake-everyone is exempt.
     */
    public void testSecondUnparkForOneWaitFailsFast() throws Exception {
        SchedulerCore s = new SchedulerCore(1, TimeUnit.HOURS.toNanos(1));
        s.start();
        SchedulerCore prev = SchedulerCore.install(s);
        AtomicReference<Throwable> second = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        try {
            s.spawn(() -> {
                GoroutineHandle self = s.currentGoroutine();
                s.unpark(self); // registered-then-woken before the park: the permit is kept
                try {
                    s.unpark(self);
                } catch (AssertionError e) {
                    second.set(e);
                }
                s.parkCurrent(null); // the first wake's permit: returns at once
                done.countDown();
            });
            assertTrue(done.await(10, TimeUnit.SECONDS), "the kept wake ended the park");
            assertTrue(second.get() != null && second.get().getMessage().contains("unparked twice"),
                    "a second unpark for one wait was accepted: " + second.get());
        } finally {
            SchedulerCore.install(prev);
            assertTrue(s.terminate(10_000).isEmpty(), "scheduler stopped");
        }
    }

    /**
     * BUG-0350: a wake is claimed for the wait it belongs to, never for a later one. Every
     * interleaving of one goroutine's two consecutive waits (each parked through the carrier
     * yield, the bound thread-mode park or the pinned carrier's bound fallback) with their two
     * wakers and the carriers that finish its parks, running the scheduler's own protocol moves
     * ({@link GoroutineHandle#offerAndClaim}, {@code beginPark}, {@code publishAndClaim}) step by
     * step. A carrier's re-check is an actor of its own: the goroutine can be woken, run
     * elsewhere and park again before it. No wait ends before its own wake, the goroutine is
     * never queued twice, a goroutine with a wake on the way never looks parked to {@code
     * checkdead}, and no wake is lost or left over. The failure it pins (sync_contention on CI):
     * a waker that left the permit while the goroutine was {@code PARKING} lost the CPU, the
     * carrier's re-check served that wake, the goroutine parked again — and the waker's late
     * {@code WAITING → RUNNABLE} CAS enqueued the new wait. Mutations: {@code claimWake} accepts
     * {@code WAITING} without the permit — red (a wait ends before its wake); {@code setStatus}
     * drops a pending permit — red (a lost wake); {@code publishAndClaim} claims before it
     * publishes — red (a lost wake).
     */
    public void testWakeIsClaimedOnlyForItsOwnWait() {
        int paths = 0;
        for (ParkPath first : ParkPath.values()) {
            for (ParkPath second : ParkPath.values()) {
                paths += explore(new ParkPath[] {first, second}, new ArrayList<>());
            }
        }
        assertTrue(paths > 2_000, "interleavings explored: " + paths);
    }

    /** How a park waits: what the scheduler does after the goroutine registered its wait. */
    private enum ParkPath {
        /** Carriers.park: the continuation yields; its carrier publishes WAITING and re-checks. */
        CARRIER,
        /** Thread mode: boundPark from RUNNING. */
        THREAD,
        /** A carrier park whose yield was refused: PARKING, then boundPark. */
        PINNED
    }

    /** Depth-first over every interleaving that extends {@code prefix}; returns the paths. */
    private static int explore(ParkPath[] waits, List<Integer> prefix) {
        WakeSim sim = new WakeSim(waits);
        for (int actor : prefix) {
            sim.step(actor);
        }
        int paths = 0;
        for (int actor = 0; actor < sim.actors.length; actor++) {
            if (sim.actors[actor].enabled()) {
                prefix.add(actor);
                paths += explore(waits, prefix);
                prefix.remove(prefix.size() - 1);
            }
        }
        if (paths == 0) {
            sim.checkFinal(prefix);
            return 1;
        }
        return paths;
    }

    /** A thread of the simulation: a script that stops between its steps. */
    private static final class Actor {
        private static final ContinuationScope SCOPE = new ContinuationScope("wake-sim");

        private final Continuation script;
        private BooleanSupplier ready;

        Actor(BooleanSupplier start, Consumer<Actor> body) {
            ready = start;
            script = new Continuation(SCOPE, () -> body.accept(this));
        }

        boolean enabled() {
            return !script.isDone() && ready.getAsBoolean();
        }

        void pause() {
            await(() -> true);
        }

        /** Stops here; the next step is possible once {@code condition} holds. */
        void await(BooleanSupplier condition) {
            ready = condition;
            Continuation.yield(SCOPE);
        }
    }

    /** One goroutine, the wakers of its waits 1 and 2, and the carriers that finish its parks. */
    private static final class WakeSim {
        final ParkPath[] waits;
        final GoroutineHandle h = new GoroutineHandle();
        /** The wait the goroutine registered last (1-based; 0: none yet); 3 once both ended. */
        int registered;
        /** Copies of the goroutine in run queues. */
        int queued;
        /** By wait: its wake was left; its continuation was unmounted for its carrier to park. */
        final boolean[] offered = new boolean[4];
        final boolean[] unmounted = new boolean[3];
        final Actor[] actors;

        WakeSim(ParkPath[] waits) {
            this.waits = waits;
            h.setStatus(GoroutineHandle.RUNNING);
            actors = new Actor[] {new Actor(() -> true, this::goroutine), waker(1), waker(2),
                    carrier(1), carrier(2)};
        }

        void step(int actor) {
            actors[actor].script.run();
            assertTrue(queued <= 1, "the goroutine is queued twice");
            assertTrue(!h.parkedUnwoken() || !offered[registered],
                    "a goroutine with its wake on the way looks parked");
        }

        private void goroutine(Actor self) {
            for (int wait = 1; wait <= 2; wait++) {
                registered = wait;
                self.pause();
                park(self, wait);
                assertTrue(offered[wait], "wait " + wait + " ended before its wake");
                if (wait == 1) {
                    self.pause();
                }
            }
            registered = 3;
        }

        private void park(Actor self, int wait) {
            ParkPath path = waits[wait - 1];
            if (path != ParkPath.THREAD) {
                if (!h.beginPark(self::pause)) {
                    return;
                }
                self.pause();
            }
            if (path == ParkPath.CARRIER) {
                unmounted[wait] = true;
            } else if (h.publishAndClaim(GoroutineHandle.RUNNING, self::pause)) {
                return; // a bound parker woken before it let go of its P keeps it
            }
            self.await(() -> queued > 0); // a carrier runs it, or its P is granted
            queued--;
            h.setStatus(GoroutineHandle.RUNNING);
        }

        /** {@link SchedulerCore#unpark} of wait {@code wait}. */
        private Actor waker(int wait) {
            return new Actor(() -> registered >= wait, self -> {
                GoroutineHandle.Wake wake = h.offerAndClaim(() -> {
                    offered[wait] = true;
                    self.pause();
                });
                assertTrue(wake != GoroutineHandle.Wake.TWICE, "wake " + wait + " found a permit pending");
                if (wake == GoroutineHandle.Wake.ENQUEUE) {
                    queued++;
                }
            });
        }

        /** The carrier that unmounted the goroutine in wait {@code wait}. */
        private Actor carrier(int wait) {
            return new Actor(() -> unmounted[wait], self -> {
                if (h.publishAndClaim(GoroutineHandle.RUNNABLE, self::pause)) {
                    queued++;
                }
            });
        }

        void checkFinal(List<Integer> schedule) {
            String where = " (waits " + java.util.Arrays.toString(waits) + ", schedule " + schedule + ")";
            assertTrue(registered == 3, "a wake was lost: the goroutine never ended wait " + registered + where);
            assertTrue(queued == 0, "the goroutine is left queued" + where);
            assertTrue(!h.hasPermit(), "a permit is left over" + where);
            assertTrue(h.status() == GoroutineHandle.RUNNING, "status " + h.status() + where);
        }
    }

    /** Blocks a goroutine on a latch the test thread releases. */
    private static void awaitUninterrupted(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}

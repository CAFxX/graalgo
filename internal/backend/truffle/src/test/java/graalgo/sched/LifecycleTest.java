package graalgo.sched;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import graalgo.jfr.ParkReason;
import graalgo.runtime.Goexit;
import graalgo.runtime.GoErrors;
import graalgo.runtime.PanicException;

/**
 * T0.A: Go program lifecycle at the scheduler level — exit when main
 * returns, fatal exit on a panic in any goroutine, gc {@code checkdead}
 * deadlock detection (and its absence while a timer, blocking I/O or the
 * netpoller can still wake someone), and run-time GOMAXPROCS.
 *
 * <p>Red-green: each test pins one behavior the pre-T0.A scheduler lacked
 * (it awaited every goroutine, recorded panics without exiting, had no
 * deadlock check and a fixed cap); a regression makes {@link #exitOf}
 * time out or return the wrong code, or the stderr assertion fail.
 */
public final class LifecycleTest {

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

    /** Result of one program run: exit code + captured stderr. */
    private record Run(int code, String stderr) {}

    /**
     * Runs {@code main} as the main goroutine of a fresh scheduler and
     * returns the requested exit code (fails after 20 s: a hang is the
     * pre-fix behavior for most of these tests). Captures System.err.
     */
    private static Run run(int gomaxprocs, java.util.function.Consumer<SchedulerCore> main)
            throws Exception {
        SchedulerCore sched = new SchedulerCore(gomaxprocs, SchedulerCore.DEFAULT_QUANTUM_NANOS);
        sched.start();
        SchedulerCore prev = SchedulerCore.install(sched);
        PrintStream oldErr = System.err;
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        try {
            sched.spawnMain(() -> main.accept(sched));
            AtomicReference<Integer> code = new AtomicReference<>();
            Thread waiter = Thread.ofPlatform().daemon(true).start(() -> {
                try {
                    code.set(sched.awaitExit());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            waiter.join(TimeUnit.SECONDS.toMillis(20));
            if (code.get() == null) {
                throw new AssertionError("program did not exit within 20s (hang)");
            }
            return new Run(code.get(), err.toString(StandardCharsets.UTF_8));
        } finally {
            System.setErr(oldErr);
            SchedulerCore.install(prev);
        }
    }

    private static int exitOf(Run r) {
        return r.code();
    }

    /** Parks the calling goroutine until something unparks it. */
    private static void parkForever(SchedulerCore s, String reason) {
        s.parkCurrent(null, ParkReason.CHANNEL, reason);
    }

    // ---------- main returning ----------

    /**
     * Main returning exits 0 even while other goroutines are blocked
     * forever or spinning (gc runtime.main calls exit(0)).
     */
    public void testMainReturnExitsDespiteLiveGoroutines() throws Exception {
        Run r = run(2, s -> {
            s.spawn(() -> parkForever(s, "chan receive"));
            s.spawn(() -> {
                for (;;) {
                    s.pollCurrentThread(); // a spinning goroutine
                }
            });
            s.yieldCurrent();
        });
        assertEquals(0, exitOf(r), "main return exit code");
        assertTrue(r.stderr().isEmpty(), "no output on clean exit, got: " + r.stderr());
    }

    /**
     * Exit freezes a running goroutine at its very next
     * {@code Safepoint.poll()}, even mid-stride: the JIT fast path skips
     * the full quantum check for up to STRIDE-1 polls, and must not skip
     * the exit freeze with it (integration of the lifecycle model with
     * the strided poll). The spinner positions its countdown mid-stride
     * (one full-path poll, then 10 fast polls), waits for main to request
     * exit, then polls in a loop counting completed polls: with the freeze
     * honored it completes none; a strided exit check lets ~117 through.
     */
    public void testExitFreezesAtNextStridedPoll() throws Exception {
        java.util.concurrent.atomic.AtomicLong after = new java.util.concurrent.atomic.AtomicLong();
        CountDownLatch ready = new CountDownLatch(1);
        AtomicBoolean go = new AtomicBoolean();
        Run r = run(2, s -> {
            s.spawn(() -> {
                for (int i = 0; i < 11; i++) {
                    graalgo.safepoint.Safepoint.poll();
                }
                ready.countDown();
                while (!go.get()) {
                    Thread.onSpinWait(); // no polls while waiting
                }
                for (;;) {
                    graalgo.safepoint.Safepoint.poll();
                    after.incrementAndGet();
                }
            });
            try {
                ready.await();
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            s.requestExit(0);
            go.set(true);
        });
        assertEquals(0, exitOf(r), "exit code");
        Thread.sleep(200); // give a non-frozen spinner time to run on
        assertEquals(0, after.get(), "polls completed after exit was requested");
    }

    // ---------- the embedder's interrupt ----------

    /**
     * A goroutine the context's interrupt ends is no crash, and ends the run, a program's or a
     * library's: whoever waits for the run is interrupted too, so no exit code is decided here
     * (one could reach a waiter first and turn its interrupt into an exit).
     */
    public void testAnInterruptedGoroutineIsNoCrash() throws Exception {
        class Interrupt extends RuntimeException {
            private static final long serialVersionUID = 1L;
        }
        for (boolean program : new boolean[] {true, false}) {
            SchedulerCore sched = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS);
            sched.interruptForTest(e -> e instanceof Interrupt);
            PrintStream oldErr = System.err;
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            try {
                sched.start();
                Runnable body = () -> {
                    throw new Interrupt();
                };
                if (program) {
                    sched.spawnMain(body);
                } else {
                    sched.spawn(body);
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
                while (!sched.isExiting()) {
                    assertTrue(System.nanoTime() < deadline, "the scheduler did not stop");
                    Thread.onSpinWait();
                }
                assertTrue(sched.terminate(10_000).isEmpty(), "goroutines did not stop");
            } finally {
                System.setErr(oldErr);
            }
            assertTrue(err.size() == 0 && !sched.crashed(), "reported as a crash: " + err);
            assertTrue(!sched.exitRequested().isDone() && sched.interrupted(), "program " + program
                    + ": exit requested " + sched.exitRequested().isDone() + ", interrupted " + sched.interrupted());
        }
    }

    /**
     * A foreign call's interrupt is judged once, at the call's boundary, while the guest whose
     * object it is still lives, and the goroutine ends as the teardown ends it: nothing asks
     * again. By then the run's end may have closed that guest, and Truffle refuses any message to
     * an object of a closed inner context ("... leaks outside to a non-cancelled context"): asked
     * again, the goroutine's end failed on it and halted the carrier (a real-JS lifecycle cell
     * under coverage, 2026-12-12). Both verdicts: the interrupt ends the run as an interrupt; a
     * failure while the run exits ends only the goroutine.
     */
    public void testAForeignFailureAtTheRunsEndIsJudgedOnce() throws Exception {
        class Interrupt extends RuntimeException {
            private static final long serialVersionUID = 1L;
        }
        for (boolean interrupt : new boolean[] {true, false}) {
            SchedulerCore sched = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS);
            java.util.concurrent.atomic.AtomicInteger asked = new java.util.concurrent.atomic.AtomicInteger();
            sched.interruptForTest(e -> {
                if (asked.incrementAndGet() > 1) {
                    throw new IllegalStateException("asked again: the guest is closed");
                }
                return e instanceof Interrupt;
            });
            java.util.concurrent.CountDownLatch thrown = new java.util.concurrent.CountDownLatch(1);
            PrintStream oldErr = System.err;
            ByteArrayOutputStream err = new ByteArrayOutputStream();
            System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
            try {
                sched.start();
                sched.spawn(() -> {
                    // Foreign's outermost bracket: the interrupt is judged there; once the run
                    // exits nothing is asked (Foreign.failed: row 1 either way).
                    boolean endsRun;
                    if (interrupt) {
                        endsRun = sched.endsRun(new Interrupt());
                    } else {
                        sched.requestExit(0);
                        endsRun = false;
                    }
                    thrown.countDown();
                    throw sched.endedInForeign(endsRun);
                });
                assertTrue(thrown.await(20, TimeUnit.SECONDS), "the goroutine did not run");
                assertTrue(sched.terminate(10_000).isEmpty(), "goroutines did not stop");
            } finally {
                System.setErr(oldErr);
            }
            assertTrue(err.size() == 0 && !sched.crashed() && sched.isExiting(), "reported as a crash: " + err);
            assertTrue(asked.get() == (interrupt ? 1 : 0) && sched.interrupted() == interrupt
                    && sched.exitRequested().isDone() != interrupt,
                    "interrupt " + interrupt + ": asked " + asked + ", interrupted " + sched.interrupted());
        }
    }

    /**
     * A question a closed guest's exception refuses (Truffle's {@code IllegalStateException}) is
     * no answer for the handlers: {@code endsRun} and a goroutine's end take it for "not the run's
     * end" and keep the refusal on the exception, so the goroutine's end is the orderly crash
     * report, never a failure of the handler itself (BUG-0481); the bracket's question passes
     * it on.
     */
    public void testARefusedQuestionIsNoRunEnd() throws Exception {
        SchedulerCore sched = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS);
        sched.interruptForTest(e -> {
            throw new IllegalStateException("leaks outside: the guest is closed");
        });
        RuntimeException guest = new RuntimeException("a closed guest's");
        assertTrue(!sched.endsRun(guest) && guest.getSuppressed().length == 1, "endsRun: " + java.util.Arrays.toString(guest.getSuppressed()));
        Throwable strict = null;
        try {
            sched.endsRunStrict(guest);
        } catch (IllegalStateException e) {
            strict = e;
        }
        assertTrue(strict != null, "the bracket's question passes the refusal on");
        PrintStream oldErr = System.err;
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        int status;
        try {
            sched.start();
            sched.spawn(() -> {
                throw new RuntimeException("another closed guest's");
            });
            status = sched.exitRequested().get(20, TimeUnit.SECONDS);
            assertTrue(sched.terminate(10_000).isEmpty(), "goroutines did not stop");
        } finally {
            System.setErr(oldErr);
        }
        assertTrue(status == 1 && sched.crashed() && err.toString().contains("another closed guest's")
                && err.toString().contains("leaks outside"), "status " + status + ", report: " + err);
    }

    // ---------- fatal panic ----------

    /** An uncaught panic in a non-main goroutine prints and exits 2 at once. */
    public void testGoroutinePanicIsFatal() throws Exception {
        Run r = run(2, s -> {
            s.spawn(() -> raise("boom"));
            parkForever(s, "chan receive"); // main never returns by itself
        });
        assertEquals(2, exitOf(r), "panic exit code");
        assertTrue(r.stderr().startsWith("panic: boom\n\ngoroutine "),
                "panic header, got: " + r.stderr());
        assertTrue(!r.stderr().contains("deadlock"), "panic, not deadlock: " + r.stderr());
    }

    /**
     * Runs {@code main} like {@link #run}, then tears the scheduler down
     * (joining every goroutine carrier) before reading stderr, so output a
     * goroutine prints after the exit decision is captured too.
     */
    private static Run runAndTerminate(int gomaxprocs,
            java.util.function.Consumer<SchedulerCore> main) throws Exception {
        SchedulerCore sched = new SchedulerCore(gomaxprocs, SchedulerCore.DEFAULT_QUANTUM_NANOS);
        sched.start();
        SchedulerCore prev = SchedulerCore.install(sched);
        PrintStream oldErr = System.err;
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        try {
            sched.spawnMain(() -> main.accept(sched));
            java.util.concurrent.CompletableFuture<Integer> code =
                    java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                        try {
                            return sched.awaitExit();
                        } catch (InterruptedException e) {
                            throw new IllegalStateException(e);
                        }
                    });
            int c = code.get(20, TimeUnit.SECONDS);
            java.util.List<Thread> stuck = sched.terminate(10_000);
            assertTrue(stuck.isEmpty(), "goroutines did not stop: " + stuck);
            return new Run(c, err.toString(StandardCharsets.UTF_8));
        } catch (java.util.concurrent.TimeoutException e) {
            throw new AssertionError("program did not exit within 20s (hang)");
        } finally {
            System.setErr(oldErr);
            SchedulerCore.install(prev);
        }
    }

    /** Panics the calling goroutine as the shared runtime does (a gc runtime error). */
    private static void raise(String text) {
        throw PanicException.runtime(GoErrors.plain(text));
    }

    /**
     * One fatal report per process: the first claim wins, and none once an exit has begun — a
     * report rendered while main returned must not print beside exit status 0.
     */
    public void testFatalReportIsClaimedOnceAndNeverAfterAnExit() throws Exception {
        java.util.List<Boolean> claims = new java.util.concurrent.CopyOnWriteArrayList<>();
        runAndTerminate(2, s -> {
            claims.add(s.claimFatalReport());
            claims.add(s.claimFatalReport());
            s.requestExit(2);
        });
        runAndTerminate(2, s -> {
            s.requestExit(0);
            claims.add(s.claimFatalReport());
        });
        assertTrue(claims.equals(java.util.List.of(true, false, false)), "claims: " + claims);
    }

    /**
     * A goroutine panic racing main's return has exactly two gc outcomes:
     * exit 0 with nothing printed, or the panic report with exit 2 — never
     * the report with exit 0 (the pre-fix race: requestExit(0) won while
     * the panicking goroutine still printed).
     */
    public void testPanicRacingMainReturnNeverExitsZeroWithReport() throws Exception {
        int printedZero = 0;
        int reports = 0;
        for (int i = 0; i < 200; i++) {
            AtomicBoolean go = new AtomicBoolean();
            CountDownLatch ready = new CountDownLatch(1);
            Run r = runAndTerminate(2, s -> {
                s.spawn(() -> {
                    ready.countDown();
                    while (!go.get()) {
                        Thread.onSpinWait();
                    }
                    raise("racing");
                });
                try {
                    ready.await();
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                go.set(true);
            });
            boolean printed = r.stderr().contains("panic: racing");
            if (r.code() == 0 && printed) {
                printedZero++;
            } else if (r.code() == 2) {
                assertTrue(printed, "exit 2 without the report: " + r.stderr());
                reports++;
            } else {
                assertEquals(0, r.code(), "exit code");
                assertTrue(r.stderr().isEmpty(), "exit 0 with output: " + r.stderr());
            }
        }
        assertEquals(0, printedZero, "runs printing the panic yet exiting 0 (reports=" + reports + ")");
    }

    // ---------- several schedulers in one process (embedding) ----------

    /**
     * Tearing down a scheduler that is not the installed one (an
     * embedder's finished context) must not send the RUNNING program's
     * polls down the slow path for good: pre-fix terminate() set a static
     * exit flag unconditionally. The fast path now compares a per-thread
     * copy of the exit epoch, so only a bump costs a full poll: an exit
     * bumps the epoch once, while install and the teardown of an exited
     * scheduler never do.
     */
    public void testTerminatingOtherSchedulerLeavesFastPathClear() throws Exception {
        SchedulerCore running = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS);
        running.start();
        SchedulerCore prev = SchedulerCore.install(running);
        try {
            SchedulerCore old = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS);
            old.start();
            int e0 = SchedulerCore.exitEpoch();
            old.requestExit(0);
            int e1 = SchedulerCore.exitEpoch();
            assertTrue(e1 != e0, "an exit bumps the epoch");
            assertTrue(old.terminate(1000).isEmpty(), "old scheduler torn down");
            assertEquals(e1, SchedulerCore.exitEpoch(), "teardown of an exited scheduler leaves the epoch alone");
            SchedulerCore.install(prev);
            SchedulerCore.install(running);
            assertEquals(e1, SchedulerCore.exitEpoch(), "install leaves the epoch alone");
            running.requestExit(0);
            assertTrue(SchedulerCore.exitEpoch() != e1, "installed scheduler's exit bumps the epoch");
        } finally {
            SchedulerCore.install(prev);
            running.terminate(1000);
        }
    }

    /**
     * The exit freeze holds at the very next poll for a goroutine whose
     * scheduler is no longer installed when it polls (deterministic form
     * of the CI flake of testExitFreezesAtNextStridedPoll: there
     * {@link #run} reinstalls the previous scheduler as soon as the exit
     * code is in, and a spinner descheduled until then ran 117 polls).
     * Pre-fix the strided fast path read a flag mirroring only the
     * INSTALLED scheduler, cleared by install(): {@code next} null is the
     * harness's uninstall, non-null a later program; both let the 117
     * polls left in the stride through.
     */
    public void testExitFreezesAfterUninstall() throws Exception {
        exitFreezesAfterUninstall(false);
    }

    /** {@link #testExitFreezesAfterUninstall} with a later program installed. */
    public void testExitFreezesWithLaterSchedulerInstalled() throws Exception {
        exitFreezesAfterUninstall(true);
    }

    private static void exitFreezesAfterUninstall(boolean installNext) throws Exception {
        SchedulerCore s = new SchedulerCore(2, SchedulerCore.DEFAULT_QUANTUM_NANOS);
        s.start();
        SchedulerCore prev = SchedulerCore.install(s);
        SchedulerCore next = null;
        java.util.concurrent.atomic.AtomicLong after = new java.util.concurrent.atomic.AtomicLong();
        CountDownLatch ready = new CountDownLatch(1);
        AtomicBoolean go = new AtomicBoolean();
        try {
            s.spawn(() -> {
                for (int i = 0; i < 11; i++) {
                    graalgo.safepoint.Safepoint.poll(); // countdown mid-stride
                }
                ready.countDown();
                while (!go.get()) {
                    Thread.onSpinWait(); // no polls while waiting
                }
                for (;;) {
                    graalgo.safepoint.Safepoint.poll();
                    after.incrementAndGet();
                }
            });
            assertTrue(ready.await(10, TimeUnit.SECONDS), "spinner admitted");
            s.requestExit(0);
            if (installNext) {
                next = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS);
                next.start();
            }
            SchedulerCore.install(next); // the exited scheduler is gone
            go.set(true);
            Thread.sleep(200); // give a non-frozen spinner time to run on
            assertEquals(0L, after.get(), "polls completed after exit was requested");
        } finally {
            SchedulerCore.install(prev);
            assertTrue(s.terminate(3000).isEmpty(), "spinner unwound");
            if (next != null) {
                next.terminate(1000);
            }
        }
    }

    /**
     * A goroutine left running by an earlier program whose scheduler is no
     * longer installed still freezes at its safepoint once its own
     * scheduler exits, and unwinds on teardown: pre-fix the poll consulted
     * the INSTALLED scheduler (where the goroutine has no handle), so a
     * spinning leftover never stopped and teardown reported it stuck.
     */
    public void testLeftoverGoroutineOfUninstalledSchedulerUnwinds() throws Exception {
        SchedulerCore old = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS);
        old.start();
        SchedulerCore prev = SchedulerCore.install(old);
        CountDownLatch spinning = new CountDownLatch(1);
        old.spawn(() -> {
            spinning.countDown();
            for (;;) {
                graalgo.safepoint.Safepoint.poll();
            }
        });
        assertTrue(spinning.await(10, TimeUnit.SECONDS), "spinner admitted");
        SchedulerCore next = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS);
        next.start();
        SchedulerCore.install(next); // a later program is now installed
        try {
            old.requestExit(0);
            java.util.List<Thread> stuck = old.terminate(3000);
            assertTrue(stuck.isEmpty(), "leftover spinner did not unwind: " + stuck);
        } finally {
            SchedulerCore.install(prev);
            next.terminate(1000);
        }
    }

    // ---------- teardown against thread starts (thread mode, BUG-0225) ----------

    /** A scheduler in thread mode whose threads run {@code beforeStart} as they are started. */
    private static SchedulerCore startingWith(Runnable beforeStart) {
        SchedulerCore s = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS,
                body -> new Thread(body) {
                    @Override
                    public void start() {
                        beforeStart.run();
                        super.start();
                    }
                });
        s.start();
        return s;
    }

    /**
     * A goroutine thread that fails to start is not one the teardown joins (joining a thread
     * that never started throws). Mutation: track it before the start and keep it — red.
     */
    public void testFailedThreadStartLeavesNothingBehind() throws Exception {
        IllegalStateException planted = new IllegalStateException("planted start failure");
        SchedulerCore s = startingWith(() -> {
            throw planted;
        });
        try {
            s.spawn(() -> { });
            throw new AssertionError("spawn swallowed the failed start");
        } catch (IllegalStateException e) {
            assertTrue(e == planted, "start failure: " + e);
        }
        assertEquals(0, s.numGoroutines(), "goroutines after a failed start");
        assertTrue(s.terminate(10_000).isEmpty(), "nothing to join");
    }

    /**
     * A terminate arriving while a goroutine thread is being started waits for the start and
     * joins the thread. The race is forced: the start proceeds once terminate is blocked on
     * it. Mutation: track the thread outside the lock terminate takes — terminate joins a
     * thread that has not started and throws, red.
     */
    public void testTerminateRacingThreadStartJoinsIt() throws Exception {
        AtomicReference<SchedulerCore> sched = new AtomicReference<>();
        AtomicReference<Thread> terminator = new AtomicReference<>();
        AtomicReference<Object> outcome = new AtomicReference<>();
        sched.set(startingWith(() -> {
            Thread t = Thread.ofPlatform().start(() -> {
                try {
                    outcome.set(sched.get().terminate(10_000));
                } catch (Exception e) {
                    outcome.set(e);
                }
            });
            terminator.set(t);
            while (t.getState() != Thread.State.BLOCKED && t.isAlive()) {
                Thread.onSpinWait();
            }
        }));
        sched.get().spawn(() -> { });
        assertTrue(terminator.get().join(java.time.Duration.ofSeconds(20)), "terminate returned");
        assertTrue(java.util.List.of().equals(outcome.get()), "terminate: " + outcome.get());
    }

    /**
     * No goroutine starts on a torn-down scheduler: its thread could outlive the teardown's
     * joins, and the context with it. Mutation: no terminated check in thread mode — red.
     */
    public void testSpawnAfterTerminateStartsNoThread() throws Exception {
        java.util.concurrent.atomic.AtomicInteger starts = new java.util.concurrent.atomic.AtomicInteger();
        SchedulerCore s = startingWith(starts::incrementAndGet);
        assertTrue(s.terminate(10_000).isEmpty(), "idle teardown");
        try {
            s.spawn(() -> { });
            throw new AssertionError("spawned on a torn-down scheduler");
        } catch (SchedulerCore.GoroutineTerminated expected) {
            // the spawner unwinds, as at its next park
        }
        assertEquals(0, starts.get(), "threads started");
        assertEquals(0, s.numGoroutines(), "goroutines");
    }

    /**
     * A timer callback that spawns on a scheduler torn down meanwhile ({@code time.AfterFunc}
     * racing the context's close) is refused without a report. Mutation: the timer thread
     * reports it as a throwing callback — red.
     */
    public void testTimerSpawnRacingTeardownIsSilent() throws Exception {
        SchedulerCore s = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS);
        s.start();
        PrintStream oldErr = System.err;
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
        try {
            AtomicReference<Thread> timer = new AtomicReference<>();
            CountDownLatch firing = new CountDownLatch(1);
            s.timerHeap().addCallback(System.nanoTime(), () -> {
                timer.set(Thread.currentThread());
                firing.countDown();
                while (!s.terminatedForTest()) {
                    Thread.onSpinWait();
                }
                s.spawn(() -> { });
            });
            assertTrue(firing.await(10, TimeUnit.SECONDS), "timer fired");
            assertTrue(s.terminate(10_000).isEmpty(), "teardown");
            assertTrue(timer.get().join(java.time.Duration.ofSeconds(10)), "timer thread ended");
        } finally {
            System.setErr(oldErr);
        }
        assertEquals(0, err.size(), "reported: " + err.toString(StandardCharsets.UTF_8));
    }

    // ---------- deadlock detection ----------

    /** Main blocked with no possible waker: gc's fatal deadlock, exit 2. */
    public void testDeadlockMainOnly() throws Exception {
        Run r = run(1, s -> parkForever(s, "chan receive"));
        assertEquals(2, exitOf(r), "deadlock exit code");
        assertTrue(r.stderr().startsWith(
                "fatal error: all goroutines are asleep - deadlock!\n\ngoroutine "),
                "deadlock header, got: " + r.stderr());
        assertTrue(r.stderr().contains(" [chan receive]:\n"), "wait reason: " + r.stderr());
    }

    /** Every goroutine (main and others) blocked: all are dumped. */
    public void testDeadlockDumpsEveryUserGoroutine() throws Exception {
        Run r = run(2, s -> {
            s.spawn(() -> parkForever(s, "chan send"));
            s.spawnSystem(() -> parkForever(s, "internal"));
            parkForever(s, "sync.WaitGroup.Wait");
        });
        assertEquals(2, exitOf(r), "deadlock exit code");
        assertTrue(r.stderr().contains("[sync.WaitGroup.Wait]:"), "main dumped: " + r.stderr());
        assertTrue(r.stderr().contains("[chan send]:"), "worker dumped: " + r.stderr());
        assertTrue(!r.stderr().contains("[internal]"), "system goroutine hidden: " + r.stderr());
    }

    /** A pending sleep timer is a future waker: no deadlock (gc checkdead). */
    public void testNoDeadlockWhileTimerPending() throws Exception {
        Run r = run(1, s -> SchedulerCore.current().sleep(300_000_000L));
        assertEquals(0, exitOf(r), "sleeping main is not deadlocked");
    }

    /**
     * After the last timer fires without waking anyone, the deadlock is
     * reported (the timer heap requests the deadlock check when it empties).
     */
    public void testDeadlockAfterLastTimerRetires() throws Exception {
        AtomicBoolean fired = new AtomicBoolean();
        Run r = run(1, s -> {
            s.timerHeap().addCallback(System.nanoTime() + 100_000_000L, () -> fired.set(true));
            parkForever(s, "chan receive");
        });
        assertTrue(fired.get(), "timer fired before the deadlock report");
        assertEquals(2, exitOf(r), "deadlock after timer");
    }

    /** A goroutine in blocking I/O can wake main later: no deadlock. */
    public void testNoDeadlockWhileGoroutineInIo() throws Exception {
        Run r = run(1, s -> {
            GoroutineHandle main = s.currentGoroutine();
            s.spawn(() -> {
                s.ioEnter();
                try {
                    Thread.sleep(300); // the "syscall"
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    s.ioExit();
                }
                s.unpark(main);
            });
            parkForever(s, "chan receive");
        });
        assertEquals(0, exitOf(r), "I/O-blocked waker is not a deadlock");
    }

    /** A netpoll park is woken from outside the scheduler: no deadlock. */
    public void testNoDeadlockWhileNetpollParked() throws Exception {
        Run r = run(1, s -> {
            GoroutineHandle main = s.currentGoroutine();
            Thread.ofPlatform().daemon(true).start(() -> {
                try {
                    Thread.sleep(300); // the selector thread seeing readiness
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                s.unpark(main);
            });
            s.parkCurrent(() -> { }, ParkReason.NETPOLL);
        });
        assertEquals(0, exitOf(r), "netpoll park is not a deadlock");
    }

    /** Main's Goexit with nothing left: gc's "no goroutines" fatal. */
    public void testMainGoexitNoGoroutines() throws Exception {
        Run r = run(1, s -> {
            Goexit.goexit();
        });
        assertEquals(2, exitOf(r), "goexit exit code");
        assertEquals(0, r.stderr().compareTo(
                "fatal error: no goroutines (main called runtime.Goexit) - deadlock!\n"),
                "goexit message, got: " + r.stderr());
    }

    /** Main's Goexit while another goroutine still runs: it finishes first. */
    public void testMainGoexitWaitsForOthers() throws Exception {
        CountDownLatch otherDone = new CountDownLatch(1);
        Run r = run(1, s -> {
            s.spawn(() -> {
                SchedulerCore.current().sleep(100_000_000L);
                otherDone.countDown();
            });
            Goexit.goexit();
        });
        assertEquals(0, otherDone.getCount(), "other goroutine ran to completion");
        assertEquals(2, exitOf(r), "then no goroutines");
    }

    // ---------- GOMAXPROCS ----------

    /**
     * runtime.GOMAXPROCS(n) returns the previous value and changes the
     * in-flight cap at run time (SCHED-0003): raised to 2, two spinners
     * run concurrently; lowered again, the invariant holds.
     */
    public void testGomaxprocsChangesCap() throws Exception {
        if (Runtime.getRuntime().availableProcessors() < 2) {
            return; // cap is clamped to carriers; nothing to observe
        }
        AtomicReference<String> failure = new AtomicReference<>();
        Run r = run(1, s -> {
            if (s.cap() != 1) {
                failure.set("initial cap " + s.cap());
            }
            int prev = s.setGomaxprocs(2);
            if (prev != 1 || s.cap() != 2 || s.setGomaxprocs(0) != 2) {
                failure.set("prev=" + prev + " cap=" + s.cap());
            }
            CountDownLatch both = new CountDownLatch(2);
            AtomicBoolean stop = new AtomicBoolean();
            for (int i = 0; i < 2; i++) {
                s.spawn(() -> {
                    both.countDown();
                    while (!stop.get()) {
                        s.pollCurrentThread();
                    }
                });
            }
            // Main parks (sleeps) until both spinners are admitted at once.
            long deadline = System.nanoTime() + 10_000_000_000L;
            while (s.maxInflightObserved() < 2 && System.nanoTime() < deadline) {
                SchedulerCore.current().sleep(1_000_000L);
            }
            if (s.maxInflightObserved() < 2) {
                failure.set("cap raise not applied: maxInflight=" + s.maxInflightObserved());
            }
            if (s.setGomaxprocs(1) != 2) {
                failure.set("lowering did not return the previous value");
            }
            SchedulerCore.current().sleep(50_000_000L);
            stop.set(true);
        });
        assertEquals(0, exitOf(r), "exit code (an invariant violation halts the JVM)");
        assertTrue(failure.get() == null, String.valueOf(failure.get()));
    }
}

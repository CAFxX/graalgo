package graalgo.sched;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/**
 * The foreign-call bracket (ADR-0026 §4; gc's {@code entersyscall}/{@code exitsyscall} and
 * sysmon's {@code retake}), without Go: a goroutine in a foreign call keeps its P, the monitor
 * retakes a P whose call lasts, one compare-and-set decides between the exit and the retake, and a
 * callback leaves and re-enters the foreign part on the same goroutine, its parks bound to the
 * carrier. Every wait is on a condition (latches, counters), every random choice has a printed
 * seed, and each property runs in carrier and thread mode.
 */
public final class ForeignBracketTest {
    private static final long SEED = Long.getLong("graalgo.test.seed", 0x5eedL);
    private static final long TIMEOUT_SECONDS = 30;

    private static void check(boolean c, String msg) {
        if (!c) {
            throw new AssertionError(msg);
        }
    }

    private static SchedulerCore scheduler(int gomaxprocs, boolean carrierMode) {
        SchedulerCore s = new SchedulerCore(gomaxprocs, SchedulerCore.DEFAULT_QUANTUM_NANOS,
                carrierMode ? r -> Thread.ofPlatform().unstarted(r) : r -> Thread.ofVirtual().unstarted(r), null,
                carrierMode);
        s.start();
        return s;
    }

    private static void await(CountDownLatch l, String what) throws InterruptedException {
        check(l.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "timed out: " + what);
    }

    private static void awaitTrue(java.util.function.BooleanSupplier c, String what) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
        while (!c.getAsBoolean()) {
            check(System.nanoTime() < deadline, "timed out: " + what);
            LockSupport.parkNanos(50_000);
        }
    }

    /** A host call that blocks until {@code l} opens, as a foreign call blocks its carrier. */
    private static void hostWait(CountDownLatch l) {
        try {
            check(l.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "host call timed out");
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static long stat(SchedulerCore s, String name) {
        for (String kv : s.foreignStats().split(" ")) {
            if (kv.startsWith(name + "=")) {
                return Long.parseLong(kv.substring(name.length() + 1));
            }
        }
        throw new AssertionError("no " + name + " in " + s.foreignStats());
    }

    /** Runs {@code body} on a goroutine of {@code s} and waits for it; its failure is rethrown. */
    private static void onGoroutine(SchedulerCore s, Runnable body) throws InterruptedException {
        AtomicReference<Throwable> failed = new AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        s.spawn(() -> {
            try {
                body.run();
            } catch (Throwable t) {
                failed.set(t);
            } finally {
                done.countDown();
            }
        });
        await(done, "goroutine");
        if (failed.get() != null) {
            throw new AssertionError("the goroutine failed", failed.get());
        }
    }

    /**
     * The exit/retake protocol of a P's foreign word against a reference model, under random
     * interleavings of a holder's entries and exits and the monitor's snapshots and retakes: the
     * word is always the model's, exactly one of an exit and a retake wins each call, a retake
     * decided on an earlier call never wins a later one, and an exit fails exactly when its P was
     * retaken (no exit is lost, none is wrongly won). Mutation: claim with a plain write — red.
     */
    public void testRetakeProtocolModel() {
        for (long seed = SEED; seed < SEED + 200; seed++) {
            Random r = new Random(seed);
            P p = new P(0);
            long word = 0; // the model of p's foreign word
            long holderCall = 0; // the holder's call under way, or 0 while it runs Go
            List<Long> lost = new ArrayList<>(); // calls whose P was retaken: their exits must fail
            long snapshot = 0;
            int retakes = 0;
            for (int step = 0; step < 2_000; step++) {
                switch (r.nextInt(5)) {
                    case 0 -> {
                        if (holderCall == 0) {
                            holderCall = p.publishForeign(step);
                            check(holderCall > word, "seed " + seed + ": a sequence number repeated");
                            word = holderCall;
                        }
                    }
                    case 1 -> {
                        if (holderCall != 0) {
                            check(p.claimForeign(holderCall), "seed " + seed + ": a holder's exit lost its P");
                            holderCall = 0;
                            word = 0;
                        }
                    }
                    case 2 -> snapshot = p.foreignSeq();
                    case 3 -> {
                        if (snapshot != 0) {
                            boolean won = p.claimForeign(snapshot);
                            check(won == (snapshot == word), "seed " + seed + ": retake of call " + snapshot
                                    + " won " + won + " with the word at " + word);
                            if (won) {
                                // The monitor hands the P on: a new holder runs Go code.
                                lost.add(holderCall);
                                holderCall = 0;
                                word = 0;
                                retakes++;
                            }
                            snapshot = 0;
                        }
                    }
                    default -> {
                        if (!lost.isEmpty()) {
                            long call = lost.remove(r.nextInt(lost.size()));
                            check(!p.claimForeign(call), "seed " + seed + ": a retaken call's exit kept the P");
                        }
                    }
                }
                check(p.foreignSeq() == word, "seed " + seed + ": word " + p.foreignSeq() + ", model " + word);
            }
            check(retakes > 0, "seed " + seed + ": no retake happened (vacuous)");
        }
    }

    /**
     * The same protocol under real concurrency: a holder thread enters and exits foreign calls
     * (spinning a random while in them) against a monitor thread that retakes whatever word it
     * reads, and hands a retaken P back the way the scheduler does (the holder waits for it, as
     * its slow exit does). Every winner of a claim takes the ownership token, which must be free:
     * at no time do two threads own the P. Both outcomes must occur many times (not vacuous).
     */
    public void testRetakeProtocolConcurrent() throws Exception {
        P p = new P(0);
        AtomicReference<Thread> owner = new AtomicReference<>();
        Semaphore handBack = new Semaphore(0);
        AtomicInteger retakes = new AtomicInteger();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
        Thread monitor = Thread.ofPlatform().start(() -> {
            Thread me = Thread.currentThread();
            while (!done.get()) {
                Thread.onSpinWait();
                long seq = p.foreignSeq();
                if (seq != 0 && p.claimForeign(seq)) {
                    if (!owner.compareAndSet(null, me)) {
                        failed.compareAndSet(null, new AssertionError("a retake won a P that " + owner.get() + " owns"));
                        return;
                    }
                    retakes.incrementAndGet();
                    // Held a while: a second winner of the same call (a claim that is not a
                    // compare-and-set) then meets the token taken, not a lucky free one.
                    for (int spin = 0; spin < 64; spin++) {
                        Thread.onSpinWait();
                    }
                    if (owner.get() != me) {
                        failed.compareAndSet(null, new AssertionError("another thread took a retaken P"));
                        return;
                    }
                    owner.set(null);
                    handBack.release(); // the P goes back to the holder, its next owner
                }
            }
        });
        Random r = new Random(SEED);
        Thread me = Thread.currentThread();
        owner.set(me);
        int exits = 0;
        try {
            // Until both outcomes occurred often enough, bounded by a deadline, not an iteration
            // count: a loaded or small runner interleaves less per iteration.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(TIMEOUT_SECONDS);
            for (int i = 0; (exits < 1_000 || retakes.get() < 1_000) && failed.get() == null
                    && System.nanoTime() < deadline; i++) {
                check(owner.compareAndSet(me, null), "the holder entered a call without owning its P");
                long seq = p.publishForeign(i);
                for (int spin = r.nextInt(64); spin > 0; spin--) {
                    Thread.onSpinWait();
                }
                if (p.claimForeign(seq)) {
                    exits++;
                } else {
                    check(handBack.tryAcquire(TIMEOUT_SECONDS, TimeUnit.SECONDS), "a retaken P never came back");
                }
                check(owner.compareAndSet(null, me), "the holder took back a P that " + owner.get() + " owns");
            }
        } finally {
            done.set(true);
            monitor.join();
        }
        if (failed.get() != null) {
            throw new AssertionError(failed.get());
        }
        check(exits >= 1_000 && retakes.get() >= 1_000, "seed " + SEED + ": exits " + exits + ", retakes "
                + retakes.get() + " (one outcome never occurred: vacuous)");
    }

    /**
     * A short foreign call keeps its P (the cost proxy of ADR-0026's test strategy): through the
     * foreign part the P stays the goroutine's, published as foreign, and the carrier is not
     * counted blocked — no hand-off and no spare carrier, which the eager {@code ioEnter} it
     * replaced paid on every call. The monitor is off, so nothing but the bracket acts on the P.
     */
    public void testShortCallKeepsItsP() throws Exception {
        for (boolean carrier : new boolean[] {true, false}) {
            SchedulerCore s = scheduler(2, carrier);
            s.sysmonForTest().disableForTest();
            try {
                onGoroutine(s, () -> {
                    GoroutineHandle h = s.currentGoroutine();
                    P before = h.p;
                    for (int i = 0; i < 10_000; i++) {
                        check(s.enterForeign() == 1, "level 1");
                        check(h.inForeign && h.status() == GoroutineHandle.SYSCALL, "in the foreign part");
                        check(h.p == before && before.foreignSeq() == h.foreignSeq && h.foreignSeq != 0,
                                "the P is not the call's");
                        check(!carrier || s.carriersForTest().blockedForTest() == 0, "the carrier counts as blocked");
                        s.exitForeign();
                        check(!h.inForeign && h.foreignDepth == 0 && h.status() == GoroutineHandle.RUNNING,
                                "back in Go");
                        check(before.foreignSeq() == 0, "the P is still foreign");
                    }
                    check(h.p == before, "the P changed");
                });
            } finally {
                s.terminate(5_000);
            }
        }
    }

    /**
     * A foreign call that lasts gives its P up: with GOMAXPROCS=1 another goroutine runs while
     * the call blocks — it is what unblocks the call — and the call's exit takes the slow path.
     * Mutation: no monitor — red (timeout).
     */
    public void testLongCallIsRetaken() throws Exception {
        for (boolean carrier : new boolean[] {true, false}) {
            SchedulerCore s = scheduler(1, carrier);
            try {
                CountDownLatch otherRan = new CountDownLatch(1);
                CountDownLatch inCall = new CountDownLatch(1);
                CountDownLatch done = new CountDownLatch(2);
                s.spawn(() -> {
                    s.enterForeign();
                    try {
                        inCall.countDown();
                        hostWait(otherRan);
                    } finally {
                        s.exitForeign();
                    }
                    done.countDown();
                });
                await(inCall, "the call");
                s.spawn(() -> {
                    otherRan.countDown();
                    done.countDown();
                });
                await(done, "both goroutines");
                check(stat(s, "retakes") >= 1 && stat(s, "slowExits") >= 1, (carrier ? "carrier" : "thread")
                        + " mode: " + s.foreignStats());
                check(s.procs().maxHeld() <= 1, "more Ps held than GOMAXPROCS");
            } finally {
                s.terminate(5_000);
            }
        }
    }

    /**
     * A callback leaves the foreign part and comes back to it on the same goroutine, still pinned:
     * its park waits bound (in carrier mode, on the carrier that holds the foreign frames) and
     * hands the P on; a call out of the callback opens level 2.
     */
    public void testCallbackParksBoundAndNests() throws Exception {
        for (boolean carrier : new boolean[] {true, false}) {
            SchedulerCore s = scheduler(1, carrier);
            try {
                int pinnedBefore = carrier ? s.carriersForTest().pinnedParks.get() : 0;
                onGoroutine(s, () -> {
                    GoroutineHandle h = s.currentGoroutine();
                    Thread thread = Thread.currentThread();
                    check(s.enterForeign() == 1, "level 1");
                    s.leaveForeign(); // the callback
                    check(!h.inForeign && h.foreignDepth == 1 && h.status() == GoroutineHandle.RUNNING, "in the callback");
                    check(!s.inForeignCall(), "a callback is Go code");
                    s.spawn(() -> s.unpark(h)); // runs once this goroutine's park hands the P on
                    s.parkCurrent(null);
                    check(Thread.currentThread() == thread, "the callback moved to another thread");
                    check(s.enterForeign() == 2, "a call out of the callback is level 2");
                    check(s.inForeignCall(), "level 2 is foreign");
                    s.exitForeign();
                    check(h.foreignDepth == 1 && !h.inForeign, "back in the callback");
                    s.returnToForeign();
                    check(h.inForeign && h.foreignDepth == 1, "back in the foreign part");
                    s.exitForeign();
                    check(h.foreignDepth == 0 && h.foreignThread == null, "out of the bracket");
                });
                if (carrier) {
                    check(s.carriersForTest().pinnedParks.get() > pinnedBefore, "the callback's park yielded");
                }
            } finally {
                s.terminate(5_000);
            }
        }
    }

    /** The bracket's misuse fails fast: a park or a second call in the foreign part, unpaired ends. */
    public void testMisuseFailsFast() throws Exception {
        SchedulerCore s = scheduler(1, true);
        try {
            onGoroutine(s, () -> {
                expectIllegalState(s::exitForeign, "exit outside a bracket");
                expectIllegalState(s::leaveForeign, "callback outside a bracket");
                expectIllegalState(s::returnToForeign, "return outside a bracket");
                s.enterForeign();
                expectIllegalState(() -> s.parkCurrent(null), "park in the foreign part");
                expectIllegalState(s::enterForeign, "a call in the foreign part");
                expectIllegalState(s::returnToForeign, "return while in the foreign part");
                s.exitForeign();
                s.ioEnter();
                expectIllegalState(s::enterForeign, "a call in blocking I/O");
                s.ioExit();
            });
        } finally {
            s.terminate(5_000);
        }
    }

    private static void expectIllegalState(Runnable r, String what) {
        try {
            r.run();
        } catch (IllegalStateException expected) {
            return;
        }
        throw new AssertionError(what + " did not fail");
    }

    /**
     * Abandoning a bracket (the run's end unwinds the goroutine) keeps a P still held and lets a
     * retaken one go; the scheduler stays whole: the goroutine ends, the next one runs, no P is
     * held afterwards.
     */
    public void testAbandon() throws Exception {
        for (boolean carrier : new boolean[] {true, false}) {
            SchedulerCore quiet = scheduler(1, carrier);
            quiet.sysmonForTest().disableForTest(); // no retake can race the kept P
            try {
                onGoroutine(quiet, () -> {
                    GoroutineHandle h = quiet.currentGoroutine();
                    P p = h.p;
                    quiet.enterForeign();
                    quiet.abandonForeign();
                    check(h.p == p && h.foreignDepth == 0 && h.status() == GoroutineHandle.RUNNING, "kept P");
                    quiet.abandonForeign(); // outside a bracket: nothing
                });
            } finally {
                quiet.terminate(5_000);
            }
            SchedulerCore s = scheduler(1, carrier);
            try {
                long retakes = stat(s, "retakes");
                onGoroutine(s, () -> {
                    GoroutineHandle h = s.currentGoroutine();
                    s.enterForeign();
                    awaitTrue(() -> stat(s, "retakes") > retakes, "the retake");
                    s.abandonForeign();
                    check(h.p == null && h.foreignDepth == 0, "a retaken P stays retaken");
                });
                onGoroutine(s, () -> { });
                awaitTrue(() -> s.procs().held() == 0, "no P held");
            } finally {
                s.terminate(5_000);
            }
        }
    }

    /**
     * The monitor sleeps once no call has been foreign for a while, and the next call's entry
     * wakes it: repeated, a lost wake would leave a blocked call un-retaken (timeout).
     */
    public void testMonitorSleepsAndWakes() throws Exception {
        SchedulerCore s = scheduler(1, true);
        try {
            for (int round = 0; round < 4; round++) {
                Sysmon m = s.sysmonForTest();
                if (round > 0) {
                    awaitTrue(m::sleepingForTest, "the monitor's sleep");
                }
                long retakes = stat(s, "retakes");
                CountDownLatch retaken = new CountDownLatch(1);
                CountDownLatch done = new CountDownLatch(1);
                s.spawn(() -> {
                    s.enterForeign();
                    try {
                        hostWait(retaken);
                    } finally {
                        s.exitForeign();
                    }
                    done.countDown();
                });
                awaitTrue(() -> stat(s, "retakes") > retakes, "round " + round + "'s retake");
                retaken.countDown();
                await(done, "round " + round);
            }
        } finally {
            s.terminate(5_000);
        }
    }

    /**
     * Many goroutines (GOMAXPROCS=2) make foreign calls of every shape at random — short, blocked
     * on host-side work of other goroutines, callbacks that park, yield and call out again — while
     * one call lasts until a retake was seen (so the retake path runs, never vacuously). Every
     * call completes, no more Ps are ever held than GOMAXPROCS, and every bracket is closed.
     */
    public void testStress() throws Exception {
        for (boolean carrier : new boolean[] {true, false}) {
            int goroutines = 48;
            int calls = 60;
            SchedulerCore s = scheduler(2, carrier);
            try {
                Semaphore tokens = new Semaphore(0);
                AtomicReference<Throwable> failed = new AtomicReference<>();
                AtomicInteger callbacks = new AtomicInteger();
                CountDownLatch finished = new CountDownLatch(goroutines);
                CountDownLatch longCall = new CountDownLatch(1);
                CountDownLatch longDone = new CountDownLatch(1);
                s.spawn(() -> {
                    s.enterForeign();
                    try {
                        hostWait(longCall);
                    } finally {
                        s.exitForeign();
                    }
                    longDone.countDown();
                });
                for (int g = 0; g < goroutines; g++) {
                    long seed = SEED * 31 + g;
                    s.spawn(() -> {
                        Random r = new Random(seed);
                        try {
                            for (int i = 0; i < calls; i++) {
                                oneCall(s, r, tokens, callbacks);
                            }
                            GoroutineHandle h = s.currentGoroutine();
                            check(h.foreignDepth == 0 && !h.inForeign, "a bracket stayed open");
                        } catch (Throwable t) {
                            failed.compareAndSet(null, new AssertionError("seed " + seed, t));
                        } finally {
                            finished.countDown();
                        }
                    });
                }
                await(finished, "the stress goroutines (" + (carrier ? "carrier" : "thread") + " mode)");
                awaitTrue(() -> stat(s, "retakes") > 0, "a retake");
                longCall.countDown();
                await(longDone, "the long call");
                if (failed.get() != null) {
                    throw new AssertionError(failed.get());
                }
                check(callbacks.get() > 0, "no callback ran");
                check(s.procs().maxHeld() <= 2, "Ps held: " + s.procs().maxHeld() + " > GOMAXPROCS 2");
                // Quiescent: every P back (none lost to a retake) and every blocked carrier
                // counted back (retake, slow exit and abandon balance).
                awaitTrue(() -> s.procs().held() == 0, "every P idle");
                if (carrier) {
                    awaitTrue(() -> s.carriersForTest().blockedForTest() == 0, "no carrier counted blocked");
                }
            } finally {
                s.terminate(5_000);
            }
        }
    }

    private static void oneCall(SchedulerCore s, Random r, Semaphore tokens, AtomicInteger callbacks) {
        int shape = r.nextInt(4);
        if (shape == 1) {
            tokens.release(); // what another goroutine's blocked call waits for
        }
        s.enterForeign();
        try {
            switch (shape) {
                case 0 -> Thread.onSpinWait();
                case 1 -> tokens.acquireUninterruptibly();
                default -> {
                    s.leaveForeign();
                    callbacks.incrementAndGet();
                    if (shape == 2) {
                        s.yieldCurrent();
                    } else {
                        s.enterForeign();
                        s.exitForeign();
                    }
                    s.returnToForeign();
                }
            }
        } finally {
            s.exitForeign();
        }
    }

    /**
     * The run's end interrupts a goroutine blocked in a foreign call, so a host call that waits
     * interruptibly ends and the teardown leaves no thread behind.
     */
    public void testTerminateInterruptsForeignCalls() throws Exception {
        for (boolean carrier : new boolean[] {true, false}) {
            SchedulerCore s = scheduler(2, carrier);
            CountDownLatch inCall = new CountDownLatch(1);
            AtomicReference<Boolean> interrupted = new AtomicReference<>(false);
            s.spawn(() -> {
                s.enterForeign();
                try {
                    inCall.countDown();
                    new CountDownLatch(1).await();
                } catch (InterruptedException e) {
                    interrupted.set(true);
                } finally {
                    s.exitForeign();
                }
            });
            await(inCall, "the call");
            List<Thread> stuck = s.terminate(10_000);
            check(stuck.isEmpty(), "threads left: " + stuck);
            check(interrupted.get(), "the host call was not interrupted");
        }
    }

    /**
     * gc's thread limit: carriers held by blocked foreign calls count against it, and the carrier
     * that would exceed it is the program's fatal "thread exhaustion" (exit 2); so is a limit set
     * below the carriers alive. {@code SetMaxThreads} returns the previous limit.
     */
    public void testThreadLimit() throws Exception {
        SchedulerCore s = scheduler(1, true);
        CountDownLatch release = new CountDownLatch(1);
        try {
            check(s.setMaxThreads(3) == SchedulerCore.DEFAULT_MAX_THREADS, "the default limit");
            check(s.setMaxThreads(2) == 3, "the previous limit");
            for (int i = 0; i < 4; i++) {
                s.spawn(() -> {
                    s.enterForeign();
                    try {
                        hostWait(release);
                    } finally {
                        s.exitForeign();
                    }
                });
            }
            check(s.exitRequested().get(TIMEOUT_SECONDS, TimeUnit.SECONDS) == 2, "exit status");
        } finally {
            release.countDown();
            s.terminate(5_000);
        }
        SchedulerCore t = scheduler(1, true);
        try {
            onGoroutine(t, () -> { });
            check(t.carriersForTest().aliveCarriers() >= 1, "a carrier");
            t.setMaxThreads(1_000);
            check(!t.overThreadLimit() && !t.exitRequested().isDone(), "a limit above the carriers alive");
            t.setMaxThreads(0);
            check(t.overThreadLimit(), "a limit below the carriers alive is not exceeded");
            check(t.exitRequested().get(TIMEOUT_SECONDS, TimeUnit.SECONDS) == 2, "a limit below the carriers alive");
        } finally {
            t.terminate(5_000);
        }
    }
}

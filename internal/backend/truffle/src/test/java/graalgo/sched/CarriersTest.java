package graalgo.sched;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Carrier mode (ADR-0018): goroutines as continuations on a few carrier threads.
 *
 * <p>The structural property behind O(1) spawn — no thread per goroutine — is asserted
 * directly (the carrier count stays at the pool target however many goroutines live); the
 * park/unpark permit protocol, the pinned-park fallback and blocking compensation each have a
 * test that fails when the mechanism is removed. Carrier mode is the default (GG-0074), so the
 * scheduler's own suites (LifecycleTest, ChannelTest, WakeupRaceStressTest) run in it; {@code
 * make test-goroutine-modes} reruns them in the thread-per-goroutine fallback.
 *
 * <p>verifies: GG-SCHED-0009 (carrier slice: in-flight cap with carriers), GG-WAKE-0004
 * (carrier slice: no lost wakeup through the permit), GG-SCHED-0006 (carrier slice: a
 * goroutine blocked in a system call holds a carrier, a spare replaces it)
 */
public final class CarriersTest {
    private static void assertTrue(boolean c, String msg) {
        if (!c) {
            throw new AssertionError(msg);
        }
    }

    private static SchedulerCore carrierScheduler(int gomaxprocs) {
        SchedulerCore s = new SchedulerCore(gomaxprocs, SchedulerCore.DEFAULT_QUANTUM_NANOS,
                r -> Thread.ofPlatform().unstarted(r), null, true);
        assertTrue(s.carrierMode(), "carrier mode");
        s.start();
        return s;
    }

    private static void awaitTrue(java.util.function.BooleanSupplier c, String what) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!c.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("timed out: " + what);
            }
            Thread.sleep(1);
        }
    }

    /**
     * 5,000 goroutines parked at once run on the carrier pool: the number of carrier threads
     * never exceeds the pool target (thread mode would hold 5,000 threads). Mutation: a thread
     * per goroutine — red.
     */
    public void testParkedGoroutinesHoldNoThread() throws Exception {
        SchedulerCore s = carrierScheduler(2);
        SchedulerCore prev = SchedulerCore.install(s);
        try {
            int n = 5_000;
            CountDownLatch started = new CountDownLatch(n);
            List<GoroutineHandle> hs = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                hs.add(s.spawn(() -> {
                    started.countDown();
                    s.parkCurrent(null);
                }));
            }
            assertTrue(started.await(20, TimeUnit.SECONDS), "all goroutines started");
            awaitTrue(() -> s.numGoroutines() == n, "live count");
            int carriers = s.carriersForTest().aliveCarriers();
            assertTrue(carriers <= s.carrierParallelism(),
                    "carriers " + carriers + " > pool target " + s.carrierParallelism());
            for (GoroutineHandle h : hs) {
                s.unpark(h);
            }
            s.awaitQuiescence();
            assertTrue(s.maxInflightObserved() <= 2, "in-flight cap held: " + s.maxInflightObserved());
        } finally {
            SchedulerCore.install(prev);
            assertTrue(s.terminate(10_000).isEmpty(), "carriers stopped");
        }
    }

    /**
     * A park that cannot yield (the continuation is pinned) blocks its carrier; a spare carrier
     * runs the goroutine that wakes it. One pinned goroutine per carrier of the pool: without the
     * spare (mutation: the pool does not count blocked carriers) the waker never runs — red by
     * timeout (checked).
     */
    public void testPinnedParkGetsSpareCarrier() throws Exception {
        SchedulerCore s = carrierScheduler(64);
        SchedulerCore prev = SchedulerCore.install(s);
        try {
            int pinned = s.carrierParallelism();
            CountDownLatch parked = new CountDownLatch(pinned);
            List<GoroutineHandle> hs = new ArrayList<>();
            AtomicInteger resumed = new AtomicInteger();
            for (int i = 0; i < pinned; i++) {
                hs.add(s.spawn(() -> {
                    Carriers.pinCurrent();
                    try {
                        parked.countDown();
                        s.parkCurrent(null);
                        resumed.incrementAndGet();
                    } finally {
                        Carriers.unpinCurrent();
                    }
                }));
            }
            CountDownLatch woke = new CountDownLatch(1);
            s.spawn(() -> {
                try {
                    parked.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                for (GoroutineHandle h : hs) {
                    s.unpark(h);
                }
                woke.countDown();
            });
            assertTrue(woke.await(20, TimeUnit.SECONDS), "waker ran on a spare carrier");
            s.awaitQuiescence();
            assertTrue(resumed.get() == pinned, "pinned goroutines resumed: " + resumed.get());
            assertTrue(s.carriersForTest().pinnedParks.get() >= 1, "parks were pinned");
        } finally {
            SchedulerCore.install(prev);
            assertTrue(s.terminate(10_000).isEmpty(), "carriers stopped");
        }
    }

    private static long recurseThenPark(Runnable bottom, int depth) {
        if (depth == 0) {
            bottom.run();
            return 0;
        }
        long a = depth;
        long b = a * 3;
        long below = recurseThenPark(bottom, depth - 1);
        return below + a + b;
    }

    /** Wakes {@code h}'s park number {@code n} once the goroutine is off the CPU in it. */
    private static void wakePark(SchedulerCore s, GoroutineHandle h, AtomicInteger parks, int n)
            throws InterruptedException {
        awaitTrue(() -> s.crashed() || parks.get() == n
                && h.status() == GoroutineHandle.WAITING, "park " + n);
        assertTrue(!s.crashed(), "a deep park crashed the goroutine");
        s.spawn(() -> s.unpark(h));
    }

    /**
     * A recursion that parks at the bottom, twice, returns intact at every depth, and from some
     * depth on parks on its carrier: the JVM refuses to freeze a stack over half a heap region
     * (the second park finds the refusal's backoff running, or is refused again). Depths grow
     * until one is refused, so the property holds whatever the region size. Mutation: the yield's error is not caught —
     * red (the goroutine dies with StackOverflowError).
     */
    public void testParkAtAnyDepthReturnsIntact() throws Exception {
        SchedulerCore s = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS,
                r -> Thread.ofPlatform().stackSize(SchedulerCore.CARRIER_STACK_BYTES).unstarted(r), null, true);
        s.start();
        SchedulerCore prev = SchedulerCore.install(s);
        try {
            boolean refused = false;
            for (int depth = 1_000; !refused; depth *= 4) {
                assertTrue(depth <= 4_096_000, "no freeze refused up to " + depth / 4 + " calls");
                int before = s.carriersForTest().pinnedParks.get();
                int d = depth;
                AtomicInteger parks = new AtomicInteger();
                java.util.concurrent.atomic.AtomicLong sum = new java.util.concurrent.atomic.AtomicLong();
                CountDownLatch done = new CountDownLatch(1);
                GoroutineHandle h = s.spawn(() -> {
                    sum.set(recurseThenPark(() -> {
                        for (int i = 0; i < 2; i++) {
                            parks.incrementAndGet();
                            s.parkCurrent(null);
                        }
                    }, d));
                    done.countDown();
                });
                wakePark(s, h, parks, 1);
                wakePark(s, h, parks, 2);
                assertTrue(done.await(20, TimeUnit.SECONDS), "returned from depth " + d);
                assertTrue(sum.get() == 2L * d * (d + 1L), "intact at depth " + d + ": " + sum.get());
                int pinned = s.carriersForTest().pinnedParks.get() - before;
                refused = pinned > 0;
            }
        } finally {
            SchedulerCore.install(prev);
            assertTrue(s.terminate(10_000).isEmpty(), "carriers stopped");
        }
    }

    /**
     * The refusal backoff against a model, over random sequences of refusals, successes and
     * clock readings from anywhere on the {@code nanoTime} circle: no try before the wait ends,
     * the wait doubles from 100 ms to at most 30 s, a success forgets it.
     */
    public void testYieldBackoffFollowsModel() {
        java.util.Random r = new java.util.Random(1);
        for (int run = 0; run < 200; run++) {
            GoroutineHandle h = new GoroutineHandle();
            long now = run % 2 == 0 ? r.nextLong() : Long.MAX_VALUE - r.nextInt(1_000_000_000);
            long wait = 0;
            long until = 0;
            for (int step = 0; step < 100; step++) {
                now += r.nextInt(4) == 0 ? r.nextLong(100_000_000_000L) : r.nextInt(50_000_000);
                assertTrue(Carriers.yieldDeferred(h, now) == (wait != 0 && now - until < 0),
                        "deferred, run " + run + " step " + step);
                if (wait != 0) {
                    assertTrue(Carriers.yieldDeferred(h, until - 1) && !Carriers.yieldDeferred(h, until),
                            "the wait's end");
                }
                if (r.nextInt(8) == 0) {
                    h.yieldBackoffNanos = 0; // a yield succeeded
                    wait = 0;
                } else if (r.nextBoolean()) {
                    Carriers.yieldRefused(h, now);
                    wait = wait == 0 ? 100_000_000L : Math.min(2 * wait, 30_000_000_000L);
                    until = now + wait;
                }
            }
        }
    }

    /**
     * Goroutines sharing carriers keep their own state (its defer chain, panic and stack
     * estimate): over random interleavings of mounts and unmounts, a goroutine finds the state
     * it left, and an idle slot holds none.
     */
    public void testGoroutineStateBelongsToTheGoroutine() {
        java.util.Random r = new java.util.Random(2);
        GoroutineHandle[] hs = new GoroutineHandle[5];
        graalgo.go.runtime.G[] model = new graalgo.go.runtime.G[hs.length];
        for (int i = 0; i < hs.length; i++) {
            hs[i] = new GoroutineHandle();
        }
        graalgo.language.GoThreadSlot[] slots = {new graalgo.language.GoThreadSlot(),
                new graalgo.language.GoThreadSlot()};
        for (int step = 0; step < 10_000; step++) {
            graalgo.language.GoThreadSlot slot = slots[r.nextInt(slots.length)];
            int g = r.nextInt(hs.length);
            Carriers.load(slot, hs[g]);
            assertTrue(slot.g == model[g], "goroutine " + g + " step " + step);
            if (r.nextBoolean()) {
                model[g] = graalgo.go.runtime.G.of(slot);
                assertTrue(model[g] != null && slot.g == model[g], "first use");
            }
            Carriers.store(slot, hs[g]);
            assertTrue(slot.g == null, "idle slot");
        }
    }

    /**
     * BUG-0361: carrier mode runs only where Graal is the JVM's compiler. Which JVMs those are,
     * over distributions and flag orders; this one is; and one told to use C2 refuses to start a
     * scheduler in carrier mode, naming the way out, while thread mode still starts.
     */
    public void testCarrierModeNeedsGraalAsHostCompiler() throws Exception {
        String graalvm = "Oracle GraalVM 25.0.4+7.1";
        String on = "-XX:+UseJVMCICompiler";
        String off = "-XX:-UseJVMCICompiler";
        for (String vendor : new String[] {graalvm, "GraalVM CE 25.0.1+8.1", "Temurin-25+36", null}) {
            boolean byDefault = vendor != null && vendor.contains("GraalVM");
            assertTrue(Carriers.isGraal(vendor, "") == byDefault, "default of " + vendor);
            assertTrue(Carriers.isGraal(vendor, " -Xmx2g -XX:+EnableJVMCI") == byDefault, "other flags");
            assertTrue(Carriers.isGraal(vendor, off + " " + on), "last flag on, " + vendor);
            assertTrue(!Carriers.isGraal(vendor, on + " " + off), "last flag off, " + vendor);
            assertTrue(!Carriers.isGraal(vendor, "-XX:-EnableJVMCI"), "no JVMCI, " + vendor);
            // sun.jvm.flags (a flag file) is bare, and the command line after it wins.
            assertTrue(!Carriers.isGraal(vendor, "+UnlockExperimentalVMOptions -UseJVMCICompiler "), "file off");
            assertTrue(Carriers.isGraal(vendor, "-UseJVMCICompiler " + on), "command line over the file");
        }
        Carriers.requireGraalHostCompiler(); // the JDK graalgo runs on

        // Told to on the command line, and by a flag file.
        java.nio.file.Path flags = java.nio.file.Files.createTempFile("c2", ".flags");
        java.nio.file.Files.writeString(flags, "+UnlockExperimentalVMOptions\n-UseJVMCICompiler\n");
        try {
            refusesCarrierMode(off);
            refusesCarrierMode("-XX:Flags=" + flags);
        } finally {
            java.nio.file.Files.delete(flags);
        }
    }

    /** Runs {@link C2Host} in a JVM started with {@code compilerOption}. */
    private static void refusesCarrierMode(String compilerOption) throws Exception {
        java.nio.file.Path log = java.nio.file.Files.createTempFile("c2host", ".log");
        try {
            Process p = new ProcessBuilder(System.getProperty("java.home") + "/bin/java", compilerOption,
                    "-Xmx256m", "--add-exports", "java.base/jdk.internal.vm=ALL-UNNAMED",
                    "-cp", System.getProperty("java.class.path"), C2Host.class.getName())
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            boolean ended = p.waitFor(60, TimeUnit.SECONDS);
            if (!ended) {
                p.destroyForcibly();
            }
            String out = java.nio.file.Files.readString(log);
            assertTrue(ended && p.exitValue() == 0, compilerOption + ": " + out);
            assertTrue(out.contains("refused: graalgo.sched: carrier mode") && out.contains("goroutines=thread")
                    && out.contains("thread mode started"), compilerOption + ": " + out);
        } finally {
            java.nio.file.Files.delete(log);
        }
    }

    /** The child JVM of {@link #testCarrierModeNeedsGraalAsHostCompiler}. */
    static final class C2Host {
        public static void main(String[] args) throws InterruptedException {
            try {
                carrierScheduler(1);
            } catch (IllegalStateException refused) {
                System.out.println("refused: " + refused.getMessage());
            }
            System.setProperty("graalgo.sched.goroutines", "thread");
            SchedulerCore threads = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS);
            threads.start();
            System.out.println("thread mode started");
            threads.terminate(10_000);
        }
    }

    /**
     * A goroutine at its stack bound, in a JVM that is not its program's own (the gates' batch
     * runner, embedders), is unwound to its report: a crash, exit status 2 (its text:
     * test/m1r/stack.sh).
     */
    public void testExhaustedStackIsFatal() throws Exception {
        SchedulerCore s = carrierScheduler(1);
        SchedulerCore prev = SchedulerCore.install(s);
        try {
            s.spawn(() -> {
                throw SchedulerCore.stackExhausted();
            });
            assertTrue(s.awaitExit() == 2, "exit status");
            assertTrue(s.crashed(), "recorded as a crash");
        } finally {
            SchedulerCore.install(prev);
            s.terminate(10_000);
        }
    }

    /**
     * Goroutines blocked in a system call ({@code ioEnter}…{@code ioExit}) each hold their
     * carrier; spares keep the pool able to run the goroutine that releases them. Mutation: the pool
     * does not count blocked carriers — red by timeout (checked).
     */
    public void testBlockingCallsGetSpareCarriers() throws Exception {
        SchedulerCore s = carrierScheduler(64);
        SchedulerCore prev = SchedulerCore.install(s);
        try {
            int blockers = s.carrierParallelism() + 1;
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch inIo = new CountDownLatch(blockers);
            for (int i = 0; i < blockers; i++) {
                s.spawn(() -> {
                    s.ioEnter();
                    try {
                        inIo.countDown();
                        release.await(); // blocks the carrier, like a system call
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    } finally {
                        s.ioExit();
                    }
                });
            }
            assertTrue(inIo.await(20, TimeUnit.SECONDS), "all blockers in I/O");
            s.spawn(release::countDown);
            s.awaitQuiescence();
        } finally {
            SchedulerCore.install(prev);
            assertTrue(s.terminate(10_000).isEmpty(), "carriers stopped");
        }
    }

    /**
     * Teardown unwinds every live goroutine — parked, never admitted, frozen by exit — and stops
     * the carriers. Mutation: terminate without unparking — the live count stays, red.
     */
    public void testTerminateUnwindsAndStopsCarriers() throws Exception {
        SchedulerCore s = carrierScheduler(1);
        SchedulerCore prev = SchedulerCore.install(s);
        AtomicInteger unwound = new AtomicInteger();
        AtomicInteger parking = new AtomicInteger();
        try {
            for (int i = 0; i < 100; i++) {
                s.spawn(() -> {
                    try {
                        parking.incrementAndGet();
                        s.parkCurrent(null);
                    } finally {
                        unwound.incrementAndGet();
                    }
                });
            }
            awaitTrue(() -> parking.get() > 0, "a goroutine parked");
        } finally {
            SchedulerCore.install(prev);
        }
        List<Thread> stuck = s.terminate(10_000);
        assertTrue(stuck.isEmpty(), "carriers stopped: " + stuck);
        assertTrue(s.numGoroutines() == 0, "live goroutines after teardown: " + s.numGoroutines());
        assertTrue(s.carriersForTest().aliveCarriers() == 0 || allDead(s), "carrier threads ended");
        assertTrue(unwound.get() > 0, "admitted goroutines unwound through their finally blocks");
    }

    /**
     * A carrier started but not yet running its loop when the pool stops is still stopped and
     * joined: {@code stop()} returns it and it ends at once (CI: "the language did not complete
     * all polyglot threads" after a program exit with a goroutine left blocked, the carrier
     * started by the teardown's unpark raced the stop). The gate holds every new carrier thread
     * before its loop, so the race is forced, not sampled. Mutation: a carrier that registers
     * itself from its loop — stop() misses it and it idles on, red.
     */
    public void testStopIncludesCarriersNotYetRunning() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        List<Thread> created = java.util.Collections.synchronizedList(new ArrayList<>());
        SchedulerCore s = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS, r -> {
            Thread t = Thread.ofPlatform().unstarted(() -> {
                try {
                    gate.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                r.run();
            });
            created.add(t);
            return t;
        }, null, true);
        s.start();
        SchedulerCore prev = SchedulerCore.install(s);
        try {
            s.spawn(() -> { });
            awaitTrue(() -> !created.isEmpty(), "a carrier started");
        } finally {
            SchedulerCore.install(prev);
        }
        List<Thread> stopped = s.carriersForTest().stop();
        gate.countDown();
        List<Thread> snapshot;
        synchronized (created) {
            snapshot = new ArrayList<>(created);
        }
        assertTrue(stopped.containsAll(snapshot), "stop() returned every started carrier: " + stopped
                + " of " + snapshot);
        for (Thread t : snapshot) {
            assertTrue(t.join(java.time.Duration.ofSeconds(5)), "carrier ended after stop: " + t);
        }
        s.terminate(1_000);
    }

    /**
     * BUG-0105: a carrier that has left its loop is not yet a terminated thread, and a closing
     * context requires terminated ones ("the language did not complete all polyglot threads").
     * The gate holds every carrier between the two: teardown must report it, and join it once it
     * ends. Mutation: forget a carrier when it leaves its loop — terminate reports nothing, red.
     */
    public void testTeardownJoinsCarriersThatLeftButStillRun() throws Exception {
        CountDownLatch left = new CountDownLatch(1);
        CountDownLatch gate = new CountDownLatch(1);
        List<Thread> created = java.util.Collections.synchronizedList(new ArrayList<>());
        SchedulerCore s = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS, r -> {
            Thread t = Thread.ofPlatform().unstarted(() -> {
                r.run();
                left.countDown();
                try {
                    gate.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            created.add(t);
            return t;
        }, null, true);
        s.start();
        SchedulerCore prev = SchedulerCore.install(s);
        try {
            s.spawn(() -> { });
            awaitTrue(() -> !created.isEmpty(), "a carrier started");
        } finally {
            SchedulerCore.install(prev);
        }
        try {
            s.carriersForTest().stop();
            assertTrue(left.await(20, TimeUnit.SECONDS), "a carrier left its loop");
            awaitTrue(() -> s.carriersForTest().gone(), "the pool is gone");
            List<Thread> stuck = s.terminate(50);
            assertTrue(!stuck.isEmpty() && created.containsAll(stuck), "teardown reports the running carriers: "
                    + stuck + " of " + created);
        } finally {
            gate.countDown();
        }
        assertTrue(s.terminate(10_000).isEmpty(), "carriers joined once they end");
        synchronized (created) {
            for (Thread t : created) {
                assertTrue(!t.isAlive(), "carrier alive after teardown: " + t);
            }
        }
    }

    /**
     * BUG-0393: a carrier thread the polyglot layer refuses to enter (the context's cancellation
     * had begun) dies before its loop, of the cancellation (a {@code ThreadDeath}, as Truffle's
     * is). It must leave the pool, which the outside end stops: else the pool is never gone and
     * the teardown waits out its whole deadline for a dead thread (10 s per cancelled context in
     * the lifecycle matrix). Any other failure there is graalgo's: reported (exit 1), and the
     * pool stops all the same. The factory's threads die before the loop, so the race is forced.
     * Mutation: no leave for a thread that never ran its loop — the pool is not gone, red.
     */
    @SuppressWarnings("removal") // ThreadDeath: what Truffle's cancellation is
    public void testCarrierRefusedBeforeItsLoopLeavesThePool() throws Exception {
        for (boolean outside : new boolean[] {true, false}) {
            List<Thread> created = java.util.Collections.synchronizedList(new ArrayList<>());
            SchedulerCore s = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS, r -> {
                Thread t = Thread.ofPlatform().unstarted(() -> {
                    if (outside) {
                        throw new ThreadDeath();
                    }
                    throw new IllegalStateException("refused");
                });
                created.add(t);
                return t;
            }, null, true);
            s.tornDownForTest(() -> outside);
            s.start();
            SchedulerCore prev = SchedulerCore.install(s);
            try {
                s.spawn(() -> { });
            } finally {
                SchedulerCore.install(prev);
            }
            List<Thread> snapshot;
            synchronized (created) {
                snapshot = new ArrayList<>(created);
            }
            assertTrue(!snapshot.isEmpty(), "the spawn started a carrier");
            for (Thread t : snapshot) {
                // The handler runs on the dying thread: its effects are visible once it is joined.
                assertTrue(t.join(java.time.Duration.ofSeconds(20)), "refused carrier ended: " + t);
            }
            assertTrue(s.carriersForTest().gone(), "outside=" + outside + ": the pool is gone");
            assertTrue(s.carriersForTest().aliveCarriers() == 0, "outside=" + outside + ": no carrier counted alive");
            if (!outside) {
                assertTrue(s.awaitExit() == 1, "a carrier that failed to start is graalgo's error: exit 1");
            }
            assertTrue(s.terminate(60_000).isEmpty(), "outside=" + outside + ": nothing to join");
        }
    }

    /**
     * BUG-0055: an unpark that reaches a goroutine after it ended (the waker read its state,
     * then lost the CPU while the goroutine ran to completion and its carrier let go of it)
     * must leave only the permit — no enqueue of a dead goroutine, no dereference of the
     * carrier it no longer has. The waker's stale view is forced: the handle is DEAD with its
     * carrier cleared. Mutation: unpark enqueues whatever is not running — red (queued).
     */
    public void testUnparkOfGoroutineThatEndedMeanwhile() throws Exception {
        SchedulerCore s = carrierScheduler(1);
        try {
            GoroutineHandle h = new GoroutineHandle();
            h.setStatus(GoroutineHandle.DEAD);
            h.carrier = null;
            s.unpark(h);
            assertTrue(h.hasPermit(), "the permit is left");
            assertTrue(h.status() == GoroutineHandle.DEAD, "still dead");
            assertTrue(s.procs().globalEmpty(), "nothing queued");
        } finally {
            assertTrue(s.terminate(10_000).isEmpty(), "carriers stopped");
        }
    }

    /**
     * BUG-0056: a goroutine spawned after {@code terminateCarriers} snapshotted the live list was
     * never unparked, so the teardown waited its whole deadline (10 s
     * for a closing context) for a goroutine that could never run. Forced interleaving: the
     * spawner is running (blocked on a latch) when terminate starts; once terminate's unpark of
     * the snapshot reached it (its permit is set, so the snapshot is taken) it spawns. Fixed,
     * that spawn is refused with the teardown unwind and terminate returns at once. Mutation:
     * no terminated check in spawn — red (terminate waits out its deadline and the join fails, a goroutine stays live).
     */
    public void testSpawnRacingTerminateDoesNotStallTeardown() throws Exception {
        SchedulerCore s = carrierScheduler(1);
        SchedulerCore prev = SchedulerCore.install(s);
        CountDownLatch inBody = new CountDownLatch(1);
        CountDownLatch spawnNow = new CountDownLatch(1);
        AtomicInteger refused = new AtomicInteger();
        GoroutineHandle spawner;
        try {
            spawner = s.spawn(() -> {
                inBody.countDown();
                try {
                    spawnNow.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                try {
                    s.spawn(() -> { });
                } catch (SchedulerCore.GoroutineTerminated t) {
                    refused.incrementAndGet();
                    throw t;
                }
            });
            assertTrue(inBody.await(20, TimeUnit.SECONDS), "spawner running");
            // Nothing wakes a goroutine running its body but terminate's unpark of its live-list
            // snapshot: its permit says the snapshot was taken.
            assertTrue(!spawner.hasPermit(), "no permit before terminate");
        } finally {
            SchedulerCore.install(prev);
        }
        List<List<Thread>> stuck = java.util.Collections.synchronizedList(new ArrayList<>());
        Thread term = startTerminate(s, stuck);
        awaitTrue(() -> s.terminatedForTest() && spawner.hasPermit(), "terminate's live-list snapshot reached the spawner");
        spawnNow.countDown();
        assertTrue(term.join(java.time.Duration.ofSeconds(20)),
                "terminate returned (it waited for a goroutine that cannot run)");
        assertTrue(stuck.size() == 1 && stuck.get(0).isEmpty(), "carriers stopped: " + stuck);
        assertTrue(s.numGoroutines() == 0, "live goroutines after teardown: " + s.numGoroutines());
        assertTrue(refused.get() == 1, "the late spawn was refused");
    }

    /**
     * BUG-0100: a cancellation or hard exit ends the carriers (polyglot threads) before the
     * context's teardown does; with the stopped pool gone no parked goroutine can ever run again,
     * so terminate must not wait for them (weekly CI: {@code close(true)} with 10k parked
     * goroutines took the whole 10 s teardown deadline). Mutation: terminate waits for the live
     * count alone — red (checked).
     */
    public void testTerminateAfterThePoolStoppedDoesNotWait() throws Exception {
        terminateWithStoppedPool(false);
    }

    /**
     * BUG-0100: the same when the last carrier leaves only after terminate began to wait: here
     * it is still under a goroutine, and finds its stop request queued ahead of the goroutines
     * terminate unparks. Mutation: a leaving carrier does not wake terminate — red (checked).
     */
    public void testLastCarrierLeavingEndsTerminatesWait() throws Exception {
        terminateWithStoppedPool(true);
    }

    /**
     * {@code s.terminate} on its own thread with a deadline no test outlasts (an hour): "terminate
     * does not wait for what cannot run" is then the condition "it returned", awaited by the
     * caller's join, not a wall budget that a loaded host can exceed. A daemon, so that a
     * terminate that does wait cannot keep the JVM alive after the failed join.
     */
    private static Thread startTerminate(SchedulerCore s, List<List<Thread>> stuck) {
        return Thread.ofPlatform().daemon().start(() -> {
            try {
                stuck.add(s.terminate(3_600_000));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private static void terminateWithStoppedPool(boolean carrierBusy) throws Exception {
        SchedulerCore s = carrierScheduler(2);
        SchedulerCore prev = SchedulerCore.install(s);
        CountDownLatch release = new CountDownLatch(carrierBusy ? 1 : 0);
        try {
            int parked = 100;
            CountDownLatch started = new CountDownLatch(parked + 1);
            for (int i = 0; i < parked; i++) {
                s.spawn(() -> {
                    started.countDown();
                    s.parkCurrent(null);
                });
            }
            s.spawn(() -> {
                started.countDown();
                try {
                    release.await(); // outside the scheduler: its carrier stays under it
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            });
            assertTrue(started.await(20, TimeUnit.SECONDS), "all goroutines started");
            List<Thread> carriers = s.carriersForTest().stop();
            if (!carrierBusy) {
                for (Thread t : carriers) {
                    assertTrue(t.join(java.time.Duration.ofSeconds(10)), "carrier left: " + t);
                }
            }
            List<List<Thread>> stuck = java.util.Collections.synchronizedList(new ArrayList<>());
            Thread term = startTerminate(s, stuck);
            if (carrierBusy) {
                awaitTrue(() -> term.getState() == Thread.State.TIMED_WAITING, "terminate waits");
                release.countDown();
            }
            assertTrue(term.join(java.time.Duration.ofSeconds(20)),
                    "terminate returned (it waited for goroutines no carrier can run)");
            assertTrue(stuck.size() == 1 && stuck.get(0).isEmpty(), "no carrier stuck: " + stuck);
        } finally {
            release.countDown();
            SchedulerCore.install(prev);
        }
    }

    /**
     * BUG-0050: a Truffle-blocked goroutine park ({@link Carriers#interruptiblePark}: a bound
     * goroutine's wait for a P) whose wake and a thread-local action's interrupt (CPU sampler,
     * debugger) arrived together threw for the interrupt and lost the wake: Truffle runs the
     * action and calls the interruptible again, which parked with no permit left — forever,
     * although the waker had published the goroutine's admission (a sampled thread-mode program
     * never finished). Truffle's re-invocation contract is driven directly, so the interleaving
     * is forced: permit and interrupt pending, first call, then the second call. Mutation: the
     * second call parks again — red (it never returns).
     */
    public void testInterruptedParkDoesNotLoseTheWake() throws Exception {
        GoroutineHandle h = new GoroutineHandle();
        // The condition never holds: only the permit/interrupt protocol can end the park.
        com.oracle.truffle.api.TruffleSafepoint.Interruptible<GoroutineHandle> park =
                Carriers.interruptiblePark(g -> false);
        java.util.concurrent.atomic.AtomicReference<String> problem = new java.util.concurrent.atomic.AtomicReference<>();
        Thread t = Thread.ofPlatform().start(() -> {
            java.util.concurrent.locks.LockSupport.unpark(Thread.currentThread()); // the waker
            Thread.currentThread().interrupt(); // a thread-local action's delivery
            try {
                park.apply(h);
                problem.set("the interrupt was not reported to Truffle");
            } catch (InterruptedException expected) {
                // Truffle runs the action, then calls the interruptible again.
            }
            try {
                park.apply(h);
            } catch (InterruptedException e) {
                problem.set("no interrupt is pending: " + e);
            }
        });
        boolean returned = t.join(java.time.Duration.ofSeconds(5));
        if (!returned) {
            java.util.concurrent.locks.LockSupport.unpark(t);
            t.join();
        }
        assertTrue(returned, "the re-invoked park returned (the wake was not lost)");
        assertTrue(problem.get() == null, String.valueOf(problem.get()));
    }

    /**
     * BUG-0191: the wake arrives after the caller checked its condition and its permit is gone
     * before the park — what a contended lock acquire inside Truffle's blocked-state entry
     * does. The park reads the condition itself and returns. Every way each Truffle-blocked
     * goroutine park is woken, with no permit left. Mutation: no condition read inside the
     * interruptible — red (the park never returns).
     */
    public void testParkWhoseWakePermitWasEatenReturns() throws Exception {
        SchedulerCore live = carrierScheduler(1);
        SchedulerCore down = carrierScheduler(1);
        assertTrue(down.terminate(10_000).isEmpty(), "carriers stopped");
        record Wake(String how, com.oracle.truffle.api.TruffleSafepoint.Interruptible<GoroutineHandle> park,
                java.util.function.Consumer<GoroutineHandle> publish) {
        }
        try {
            for (Wake w : new Wake[] {
                    new Wake("bound wait, P granted", live.grantPark, h -> h.offerGrant(new P(0))),
                    new Wake("bound wait, teardown", down.grantPark, h -> { })}) {
                GoroutineHandle h = new GoroutineHandle();
                w.publish().accept(h);
                java.util.concurrent.atomic.AtomicReference<Throwable> failed =
                        new java.util.concurrent.atomic.AtomicReference<>();
                Thread t = Thread.ofPlatform().daemon().start(() -> {
                    try {
                        w.park().apply(h);
                    } catch (InterruptedException e) {
                        failed.set(e);
                    }
                });
                boolean returned = t.join(java.time.Duration.ofSeconds(5));
                if (!returned) {
                    java.util.concurrent.locks.LockSupport.unpark(t);
                    t.join();
                }
                assertTrue(returned, w.how() + ": the park returned without a permit");
                assertTrue(failed.get() == null, w.how() + ": " + failed.get());
            }
        } finally {
            assertTrue(live.terminate(10_000).isEmpty(), "carriers stopped");
        }
    }

    /**
     * A goroutine never parks holding the pin lock (review round 4, finding 5): the lock is owned
     * by the carrier thread, so a yield inside a pin section would let the next goroutine on that
     * carrier re-enter the section (the lock is reentrant) and block every other carrier's. The
     * park fails loud instead. Mutation: no check in {@code Carriers.park} — red (the park goes
     * ahead with the lock held).
     */
    public void testParkInsidePinSectionFailsLoud() throws Exception {
        SchedulerCore s = carrierScheduler(1);
        SchedulerCore prev = SchedulerCore.install(s);
        java.util.concurrent.atomic.AtomicReference<Throwable> got = new java.util.concurrent.atomic.AtomicReference<>();
        CountDownLatch done = new CountDownLatch(1);
        try {
            s.spawn(() -> {
                graalgo.runtime.sync.PinLock.LOCK.lock();
                try {
                    s.carriersForTest().park(s.currentGoroutine());
                } catch (IllegalStateException e) {
                    got.set(e);
                } finally {
                    graalgo.runtime.sync.PinLock.LOCK.unlock();
                    done.countDown();
                }
            });
            assertTrue(done.await(5, TimeUnit.SECONDS), "the park inside the pin section returned");
            assertTrue(got.get() != null, "the park failed loud");
            assertTrue(!graalgo.runtime.sync.PinLock.LOCK.isLocked(), "pin lock released");
        } finally {
            SchedulerCore.install(prev);
            assertTrue(s.terminate(10_000).isEmpty(), "carriers stopped");
        }
    }

    private static boolean allDead(SchedulerCore s) {
        return s.carriersForTest().stop().stream().noneMatch(Thread::isAlive);
    }

    /**
     * Teardown with a goroutine waiting bound (a pinned park) at GOMAXPROCS=1: terminate queues
     * it and wakes its thread, which unwinds; the P a carrier then dequeues it with must not be
     * granted to the dead goroutine — the only P would be lost and the other parked goroutines
     * never unwound (terminate waits its whole deadline). Mutation: grant without the handshake
     * — red (terminate does not return).
     */
    public void testTerminateWithBoundWaiterKeepsTheP() throws Exception {
        SchedulerCore s = carrierScheduler(1);
        SchedulerCore prev = SchedulerCore.install(s);
        AtomicInteger unwound = new AtomicInteger();
        try {
            for (int i = 0; i < 10; i++) {
                s.spawn(() -> {
                    try {
                        s.parkCurrent(null);
                    } finally {
                        unwound.incrementAndGet();
                    }
                });
            }
            // Spawned last, so terminate (which walks the live list newest first) queues it
            // ahead of the others: the P that dequeues it is the one the others need.
            GoroutineHandle pinned = s.spawn(() -> {
                Carriers.pinCurrent();
                try {
                    s.parkCurrent(null);
                } finally {
                    Carriers.unpinCurrent();
                    unwound.incrementAndGet();
                }
            });
            awaitTrue(() -> pinned.bound && pinned.status() == GoroutineHandle.WAITING, "pinned park waits bound");
            awaitTrue(() -> s.procs().held() == 0, "everyone parked");
        } finally {
            SchedulerCore.install(prev);
        }
        List<List<Thread>> stuck = java.util.Collections.synchronizedList(new ArrayList<>());
        Thread term = startTerminate(s, stuck);
        assertTrue(term.join(java.time.Duration.ofSeconds(20)), "terminate returned");
        assertTrue(stuck.size() == 1 && stuck.get(0).isEmpty(), "carriers stopped: " + stuck);
        assertTrue(unwound.get() == 11, "every goroutine unwound: " + unwound.get());
    }
}

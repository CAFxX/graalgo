package graalgo.sched;

import java.util.ArrayDeque;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The run queues of ADR-0024 against reference models: a P's ring (push, pop, overflow, steal)
 * and the order in which a P picks its next goroutine (runnext, ring, global queue, the 1/61
 * global-fairness tick, the global batch). The concurrent test checks the one property the
 * lock-free ring must keep under thieves: every queued goroutine is taken exactly once.
 *
 * <p>Seeds are printed and fixed per run; {@code -Dgraalgo.test.seed=N} replays one.
 */
public final class PQueueTest {
    private static void assertTrue(boolean c, String msg) {
        if (!c) {
            throw new AssertionError(msg);
        }
    }

    private static long seed(String test) {
        long seed = Long.getLong("graalgo.test.seed", 0x5eed_0024L);
        System.out.println("PQueueTest." + test + " seed=" + seed);
        return seed;
    }

    private static GoroutineHandle[] handles(int n) {
        GoroutineHandle[] hs = new GoroutineHandle[n];
        for (int i = 0; i < n; i++) {
            hs[i] = new GoroutineHandle(i);
        }
        return hs;
    }

    /**
     * Single-threaded ring operations against a FIFO model: push fails exactly when the ring
     * holds {@link P#RING}, pop and steal take the oldest entries, an overflow takes the older
     * half of a full ring, and a steal moves half (rounded up) of the victim's ring, running the
     * newest stolen one at once. Mutation: steal takes from the tail, or pop is LIFO — red.
     */
    public void testRingAgainstModel() {
        Random r = new Random(seed("testRingAgainstModel"));
        GoroutineHandle[] hs = handles(100_000);
        int next = 0;
        P a = new P(0);
        P b = new P(1);
        ArrayDeque<GoroutineHandle> ma = new ArrayDeque<>();
        ArrayDeque<GoroutineHandle> mb = new ArrayDeque<>();
        GoroutineHandle[] batch = new GoroutineHandle[P.RING / 2];
        for (int step = 0; step < 200_000 && next < hs.length; step++) {
            int op = r.nextInt(10);
            if (op < 5) {
                GoroutineHandle g = hs[next++];
                boolean pushed = a.push(g);
                assertTrue(pushed == (ma.size() < P.RING), "push at size " + ma.size() + ", step " + step);
                if (pushed) {
                    ma.addLast(g);
                } else {
                    int n = a.takeHalfForOverflow(batch);
                    assertTrue(n == P.RING / 2, "overflow takes half: " + n);
                    for (int i = 0; i < n; i++) {
                        assertTrue(batch[i] == ma.pollFirst(), "overflow order, step " + step);
                    }
                }
            } else if (op < 7) {
                GoroutineHandle g = a.pop();
                assertTrue(g == ma.pollFirst(), "pop order, step " + step);
            } else if (op < 9) {
                if (b.localSize() != 0) {
                    continue; // a thief's own ring is empty when it steals
                }
                int want = ma.size() - ma.size() / 2;
                GoroutineHandle g = b.stealFrom(a);
                if (want == 0) {
                    assertTrue(g == null, "nothing to steal");
                    continue;
                }
                for (int i = 0; i < want - 1; i++) {
                    mb.addLast(ma.pollFirst());
                }
                assertTrue(g == ma.pollFirst(), "the newest stolen runs, step " + step);
            } else {
                GoroutineHandle g = b.pop();
                assertTrue(g == mb.pollFirst(), "thief ring order, step " + step);
            }
            assertTrue(a.localSize() == ma.size() && b.localSize() == mb.size(), "sizes, step " + step);
        }
    }

    private static WeakReference<GoroutineHandle>[] weak(GoroutineHandle[] hs, int from, int to) {
        @SuppressWarnings("unchecked")
        WeakReference<GoroutineHandle>[] w = new WeakReference[to - from];
        for (int i = from; i < to; i++) {
            w[i - from] = new WeakReference<>(hs[i]);
        }
        return w;
    }

    /** Collects until every reference of {@code w} is cleared; the number still alive otherwise. */
    private static int alive(WeakReference<GoroutineHandle>[] w) {
        int alive = w.length;
        // Bounded: System.gc() is a synchronous full collection, so a few rounds settle it.
        for (int round = 0; round < 20 && alive > 0; round++) {
            System.gc();
            alive = 0;
            for (WeakReference<GoroutineHandle> r : w) {
                alive += r.get() != null ? 1 : 0;
            }
        }
        return alive;
    }

    /**
     * An entry the ring has handed out is no longer retained by it (a dead goroutine's handle
     * would otherwise stay reachable until its slot is next overwritten): after pop, after the
     * overflow's claimed half and after a steal (the entry that runs at once and the ones the
     * thief later pops), every taken handle is collectible while the entries still queued stay
     * reachable and in order. Mutation: pop, takeHalfForOverflow or stealFrom leaves its slot
     * set — red (BUG-0300).
     */
    public void testTakenEntriesAreNotRetained() {
        // The Ps stay reachable (fenced) while the handles are checked: a collected ring
        // would prove nothing.
        P popped = new P(0);
        assertTrue(alive(popScenario(popped)) == 0, "popped entries still reachable");
        P overflowed = new P(1);
        assertTrue(alive(overflowScenario(overflowed)) == 0, "overflowed entries still reachable");
        P victim = new P(2);
        P thief = new P(3);
        assertTrue(alive(stealScenario(victim, thief)) == 0, "stolen entries still reachable");
        Reference.reachabilityFence(popped);
        Reference.reachabilityFence(overflowed);
        Reference.reachabilityFence(victim);
        Reference.reachabilityFence(thief);
    }

    // The scenarios build and drop their strong references in their own frames: an interpreter
    // frame keeps every reference-typed local alive, so a caller's locals would hide the result.

    /** Pushes a ring full, pops it all; the handles are then referenced by nothing but the ring. */
    private static WeakReference<GoroutineHandle>[] popScenario(P p) {
        GoroutineHandle[] hs = handles(P.RING);
        WeakReference<GoroutineHandle>[] w = weak(hs, 0, hs.length);
        for (GoroutineHandle g : hs) {
            assertTrue(p.push(g), "push");
        }
        for (int i = 0; i < hs.length; i++) {
            assertTrue(p.pop() == hs[i], "pop order");
        }
        return w;
    }

    /** The older half of a full ring is claimed into a batch that is then dropped. */
    private static WeakReference<GoroutineHandle>[] overflowScenario(P p) {
        GoroutineHandle[] hs = handles(P.RING);
        WeakReference<GoroutineHandle>[] w = weak(hs, 0, P.RING / 2);
        for (GoroutineHandle g : hs) {
            assertTrue(p.push(g), "push");
        }
        assertTrue(p.takeHalfForOverflow(new GoroutineHandle[P.RING / 2]) == P.RING / 2, "claimed half");
        for (int i = P.RING / 2; i < P.RING; i++) {
            assertTrue(p.pop() == hs[i], "unclaimed entries stay queued, in order");
        }
        return w;
    }

    /**
     * The victim's holder laps its ring after the steal (a thief cannot clear the victim's slots),
     * then the thief runs the newest stolen entry and pops the others.
     */
    private static WeakReference<GoroutineHandle>[] stealScenario(P victim, P thief) {
        GoroutineHandle[] hs = handles(64);
        WeakReference<GoroutineHandle>[] w = weak(hs, 0, hs.length);
        for (GoroutineHandle g : hs) {
            assertTrue(victim.push(g), "push");
        }
        assertTrue(thief.stealFrom(victim) == hs[31], "newest stolen runs");
        while (victim.pop() != null) {
            // the victim runs the 32 it kept
        }
        for (GoroutineHandle g : handles(P.RING)) {
            assertTrue(victim.push(g), "lap push");
        }
        while (victim.pop() != null) {
            // and its own lap, which overwrote every slot the thief had claimed
        }
        while (thief.pop() != null) {
            // the thief runs the 31 it queued
        }
        return w;
    }

    /**
     * The scheduling order on one P against a model of gc's findRunnable (without stealing):
     * every 61st decision takes the global queue's head when it has one; otherwise runnext,
     * then the ring, then a batch of the global queue (its fair share, {@code size / cap + 1},
     * at most half a ring) whose head runs. A wake with {@code next} displaces runnext to the
     * ring's tail; a full ring moves its older half and the new goroutine to the global queue.
     * Mutation: the fairness tick removed, or runnext not displaced — red.
     */
    public void testPickOrderAgainstModel() {
        Random r = new Random(seed("testPickOrderAgainstModel"));
        int cap = 2;
        Procs procs = new Procs(null, cap, cap, 1_000_000L, null);
        P p = procs.acquireIdle();
        assertTrue(procs.acquireIdle() != null && procs.acquireIdle() == null, "every P held: no wakep");
        GoroutineHandle[] hs = handles(200_000);
        int next = 0;
        GoroutineHandle[] runnext = {null};
        ArrayDeque<GoroutineHandle> ring = new ArrayDeque<>();
        ArrayDeque<GoroutineHandle> global = new ArrayDeque<>();
        int tick = 0;
        for (int step = 0; step < 300_000 && next < hs.length; step++) {
            int op = r.nextInt(16);
            if (op < 3) {
                GoroutineHandle g = hs[next++];
                procs.putGlobal(g);
                global.addLast(g);
            } else if (op < 8) {
                GoroutineHandle g = hs[next++];
                boolean wakeNext = r.nextBoolean();
                procs.ready(p, g, wakeNext);
                if (wakeNext) {
                    GoroutineHandle old = runnext[0];
                    runnext[0] = g;
                    if (old != null) {
                        modelPutLocal(ring, global, old);
                    }
                } else {
                    modelPutLocal(ring, global, g);
                }
            } else {
                GoroutineHandle got = procs.takeWork(p, false);
                GoroutineHandle want;
                tick++;
                if (tick % 61 == 0 && !global.isEmpty()) {
                    want = global.pollFirst();
                } else if (runnext[0] != null) {
                    want = runnext[0];
                    runnext[0] = null;
                } else if (!ring.isEmpty()) {
                    want = ring.pollFirst();
                } else if (!global.isEmpty()) {
                    int n = Math.min(Math.min(global.size(), global.size() / cap + 1), P.RING / 2);
                    want = global.pollFirst();
                    for (int i = 1; i < n; i++) {
                        ring.addLast(global.pollFirst());
                    }
                } else {
                    want = null;
                }
                assertTrue(got == want, "step " + step + ": took " + id(got) + ", model " + id(want));
            }
            assertTrue(p.localSize() == ring.size(), "ring size, step " + step);
            assertTrue(procs.globalEmpty() == global.isEmpty(), "global emptiness, step " + step);
        }
    }

    private static String id(GoroutineHandle g) {
        return g == null ? "none" : String.valueOf(g.id);
    }

    private static void modelPutLocal(ArrayDeque<GoroutineHandle> ring, ArrayDeque<GoroutineHandle> global,
            GoroutineHandle g) {
        if (ring.size() < P.RING) {
            ring.addLast(g);
            return;
        }
        for (int i = 0; i < P.RING / 2; i++) {
            global.addLast(ring.pollFirst());
        }
        global.addLast(g);
    }

    /**
     * One holder pushing and popping while thieves steal from its ring (and run what they stole
     * from their own): every goroutine is taken exactly once — none lost, none duplicated —
     * across overflows, wrap-around and contended claims. Mutation: the thief's CAS replaced by
     * a plain head store — red (duplicates).
     */
    public void testConcurrentStealTakesEachOnce() throws Exception {
        long seed = seed("testConcurrentStealTakesEachOnce");
        int n = 400_000;
        int thieves = 3;
        GoroutineHandle[] hs = handles(n);
        AtomicIntegerArray taken = new AtomicIntegerArray(n);
        P victim = new P(0);
        AtomicBoolean done = new AtomicBoolean();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<Thread> threads = new ArrayList<>();
        for (int t = 0; t < thieves; t++) {
            P own = new P(t + 1);
            threads.add(Thread.ofPlatform().unstarted(() -> {
                try {
                    for (;;) {
                        boolean finished = done.get();
                        GoroutineHandle g = own.stealFrom(victim);
                        if (g == null && finished) {
                            return;
                        }
                        for (; g != null; g = own.pop()) {
                            taken.incrementAndGet((int) g.id);
                        }
                    }
                } catch (Throwable e) {
                    failure.compareAndSet(null, e);
                }
            }));
        }
        threads.forEach(Thread::start);
        Random r = new Random(seed);
        GoroutineHandle[] batch = new GoroutineHandle[P.RING / 2];
        for (int i = 0; i < n; i++) {
            while (!victim.push(hs[i])) {
                int k = victim.takeHalfForOverflow(batch);
                for (int j = 0; j < k; j++) {
                    taken.incrementAndGet((int) batch[j].id); // to the global queue: taken here
                }
            }
            if (r.nextInt(4) == 0) {
                GoroutineHandle g = victim.pop();
                if (g != null) {
                    taken.incrementAndGet((int) g.id);
                }
            }
        }
        for (GoroutineHandle g; (g = victim.pop()) != null; ) {
            taken.incrementAndGet((int) g.id);
        }
        done.set(true);
        for (Thread t : threads) {
            t.join();
        }
        assertTrue(failure.get() == null, "thief failed: " + failure.get());
        for (int i = 0; i < n; i++) {
            assertTrue(taken.get(i) == 1, "goroutine " + i + " taken " + taken.get(i) + " times");
        }
    }

    /** A scheduler whose Ps are all held by the test (no carrier is ever woken), or null. */
    private static SchedulerCore heldProcs(int n) {
        SchedulerCore s = new SchedulerCore(n, SchedulerCore.DEFAULT_QUANTUM_NANOS);
        if (s.procs().cap() < n) {
            return null; // the cap is clamped to the carriers: the race needs n
        }
        for (int i = 0; i < n; i++) {
            assertTrue(s.procs().acquireIdle() != null, "P" + i + " acquired");
        }
        return s;
    }

    /**
     * A P whose holder found no work after GOMAXPROCS was lowered under it (the holder checked
     * the cap before its search) retires instead of going idle: an idle P above the cap would be
     * handed out by the next wake — an assertion halt. Mutation: release ignores the cap — red.
     */
    public void testReleaseAboveCapRetires() throws InterruptedException {
        SchedulerCore s = heldProcs(4);
        if (s == null) {
            return;
        }
        Procs procs = s.procs();
        procs.setCap(1);
        P p2 = procs.all[2];
        assertTrue(procs.release(p2, null) == null, "nothing to run");
        assertTrue(p2.state == P.RETIRED, "P2 retired, state " + p2.state);
        assertTrue(procs.acquireIdle() == null, "no P to hand out");
        assertTrue(procs.held() == 3, "held " + procs.held());
        assertTrue(s.terminate(10_000).isEmpty(), "carriers stopped");
    }

    /**
     * A holder that saw a lowered cap and retires its P after GOMAXPROCS was raised again keeps
     * the P usable: it goes idle, not retired. Mutation: retire ignores the cap — red (the P is
     * lost until the next GOMAXPROCS call).
     */
    public void testRetireBelowCapIdles() throws InterruptedException {
        SchedulerCore s = heldProcs(4);
        if (s == null) {
            return;
        }
        Procs procs = s.procs();
        procs.setCap(1);
        procs.setCap(4);
        P p2 = procs.all[2];
        procs.retire(p2);
        // Idle, or already taken again by the wake that follows a retirement.
        assertTrue(p2.state != P.RETIRED, "P2 usable, state " + p2.state);
        assertTrue(s.terminate(10_000).isEmpty(), "carriers stopped");
    }
}

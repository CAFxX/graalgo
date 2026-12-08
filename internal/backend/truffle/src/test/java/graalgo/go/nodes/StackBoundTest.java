package graalgo.go.nodes;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.frame.FrameDescriptor;
import com.oracle.truffle.api.frame.FrameSlotKind;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.IndirectCallNode;
import graalgo.go.nodes.N.Stmt;
import graalgo.go.runtime.G;
import graalgo.go.runtime.GoProcess;
import graalgo.go.runtime.Positions;
import graalgo.language.GoLanguage;
import graalgo.safepoint.Safepoint;
import graalgo.sched.GoroutineHandle;
import graalgo.sched.SchedulerCore;
import graalgo.sched.StackExhausted;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.graalvm.polyglot.Context;

/**
 * A goroutine's stack bound (BUG-0130): what its calls add to the estimate, over random call
 * trees with panics and recoveries, and where it ends.
 */
public final class StackBoundTest {
    private static Calls.FuncRoot root(int slots) {
        FrameDescriptor.Builder b = FrameDescriptor.newBuilder();
        for (int i = 0; i < slots; i++) {
            b.addSlot(FrameSlotKind.Long, null, null);
        }
        return new Calls.FuncRoot(null, b.build(), new Positions("f", false, false, false, () -> null),
                new Stmt[0], new Ctl.Block(new Stmt[0]), null);
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
    }

    private static final class Unwind extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Unwind() {
            super(null, null, false, false);
        }
    }

    /** One call as the function roots make it; a deferring one recovers its callees' panics. */
    private static void call(Random r, G g, Calls.FuncRoot[] roots, int depth) {
        Calls.FuncRoot f = roots[r.nextInt(roots.length)];
        boolean defers = r.nextBoolean();
        int entry = g.stackBytes;
        int below = f.countCall(g);
        int inside = g.stackBytes;
        check(below == entry && inside > entry, "entry " + entry + " below " + below + " inside " + inside);
        for (int i = depth < 12 ? r.nextInt(4) : 0; i > 0; i--) {
            try {
                call(r, g, roots, depth + 1);
            } catch (Unwind p) {
                if (!defers) {
                    throw p;
                }
                f.resumeCall(g, below);
            }
            check(g.stackBytes == inside, "after a callee: " + g.stackBytes + ", want " + inside);
        }
        if (r.nextInt(8) == 0) {
            throw new Unwind();
        }
        Calls.FuncRoot.popCall(g, below);
        check(g.stackBytes == entry, "after the return: " + g.stackBytes + ", want " + entry);
    }

    /** Whatever returns or recovers, the estimate is what it was around the call. */
    public void testReturnsAndRecoveriesRestoreTheEstimate() {
        Calls.FuncRoot[] roots = {root(0), root(1), root(7), root(40)};
        Random r = new Random(1);
        G g = new G();
        for (int run = 0; run < 2_000; run++) {
            g.stackBytes = 0;
            try {
                call(r, g, roots, 0);
                check(g.stackBytes == 0, "run " + run);
            } catch (Unwind unrecovered) {
                // The goroutine would die of it.
            }
        }
    }

    /**
     * Every call of a function charges the same, bigger frames more; the call that finds the
     * estimate at the bound is refused and charges nothing, no earlier one is.
     */
    public void testRecursionEndsAtTheBound() {
        int smaller = 0;
        for (int slots : new int[] {0, 3, 60, 1_000}) {
            Calls.FuncRoot f = root(slots);
            G g = new G();
            f.countCall(g);
            int charge = g.stackBytes;
            check(charge > smaller, slots + " slots charge " + charge);
            smaller = charge;
            long calls = 1;
            try {
                while (true) {
                    int below = f.countCall(g);
                    calls++;
                    check(below < SchedulerCore.GOROUTINE_STACK_BYTES && g.stackBytes == below + charge,
                            "call " + calls);
                }
            } catch (StackExhausted end) {
                check(calls == (SchedulerCore.GOROUTINE_STACK_BYTES + charge - 1L) / charge,
                        "calls " + calls + " of " + charge);
                check(g.stackBytes == calls * charge, "the refused call charges nothing");
            }
        }
    }

    private static final long QUANTUM_NANOS = 1_000_000;
    private static final long WAIT_SECONDS = 30;

    /** The estimate of the goroutine running on this thread. */
    private static int estimate(GoLanguage language) {
        return G.of(language.threadSlot()).stackBytes;
    }

    private static void setEstimate(GoLanguage language, int bytes) {
        G.of(language.threadSlot()).stackBytes = bytes;
    }

    /** A function body that runs a test's action; its call node makes the function a counted one. */
    private static final class Act extends Stmt {
        @Child private IndirectCallNode call = IndirectCallNode.create();
        Runnable action;

        @Override
        public void executeVoid(VirtualFrame frame) {
            run();
        }

        @TruffleBoundary
        private void run() {
            action.run();
        }
    }

    private enum Kind {
        PLAIN, DEFER, OPEN_DEFER;

        Calls.FuncRoot root(GoLanguage language, Stmt body) {
            FrameDescriptor.Builder b = FrameDescriptor.newBuilder();
            int bits = b.addSlot(FrameSlotKind.Static, null, null);
            Positions positions = new Positions("f", false, false, false, () -> null);
            return switch (this) {
                case PLAIN -> new Calls.FuncRoot(language, b.build(), positions, new Stmt[0], body, null);
                case DEFER -> new Calls.DeferRoot(language, b.build(), positions, new Stmt[0], body, null);
                case OPEN_DEFER -> new Calls.OpenDeferRoot(language, b.build(), positions, new Stmt[0], body,
                        null, bits, new int[0], new int[0]);
            };
        }
    }

    /** Where a counted call can move to another carrier: the poll at its entry, a park inside. */
    private enum MovesAt {
        ENTRY_POLL, BODY_PARK
    }

    /**
     * BUG-0360: a goroutine that moves to another carrier inside a call keeps its estimate — the
     * call charges and restores the goroutine's own, and leaves the goroutine now running on the
     * old carrier alone. Every function root, both migration points; the move is forced: with one
     * P, the goroutine queued behind the caller runs on the caller's carrier and holds that thread
     * in a system call, so the P (and the caller) goes to another carrier.
     */
    public void testEstimateFollowsTheGoroutineToAnotherCarrier() throws Exception {
        try (Context context = Context.newBuilder(GoLanguage.ID).allowCreateThread(true)
                .allowExperimentalOptions(true).option("engine.WarnInterpreterOnly", "false").build()) {
            context.initialize(GoLanguage.ID);
            context.enter();
            GoLanguage language = GoLanguage.get(null);
            context.leave();
            SchedulerCore sched = new SchedulerCore(1, QUANTUM_NANOS, body -> new Thread(() -> {
                context.enter();
                try {
                    body.run();
                } finally {
                    context.leave();
                }
            }), language::threadSlot, true);
            SchedulerCore prev = SchedulerCore.install(sched);
            List<Thread> stuck;
            try {
                sched.start();
                CompletableFuture<Void> done = new CompletableFuture<>();
                sched.spawn(() -> {
                    try {
                        for (Kind kind : Kind.values()) {
                            for (MovesAt at : MovesAt.values()) {
                                migrate(sched, language, kind, at);
                            }
                        }
                        done.complete(null);
                    } catch (Throwable t) {
                        done.completeExceptionally(t);
                    }
                });
                done.get(WAIT_SECONDS, TimeUnit.SECONDS);
            } finally {
                SchedulerCore.install(prev);
                stuck = sched.terminate(10_000);
            }
            check(stuck.isEmpty(), "scheduler stopped: " + stuck); // after the cases' own failure
        }
    }

    /** One call of a {@code kind} root by the calling goroutine that moves {@code at}. */
    private static void migrate(SchedulerCore sched, GoLanguage language, Kind kind, MovesAt at) {
        String what = kind + " moving at its " + at + ": ";
        int base = 1_000;
        GoroutineHandle self = sched.currentGoroutine();
        CountDownLatch moved = new CountDownLatch(1);
        CountDownLatch returned = new CountDownLatch(1);
        CompletableFuture<Integer> neighbour = new CompletableFuture<>();
        AtomicBoolean holderDone = new AtomicBoolean();
        Runnable holdThisCarrier = () -> {
            sched.ioEnter();
            if (at == MovesAt.BODY_PARK) {
                sched.unpark(self);
            }
            await(moved);
            await(returned);
            neighbour.complete(estimate(language));
            sched.ioExit();
            holderDone.set(true);
        };
        Thread[] ranOn = new Thread[1];
        int[] inside = new int[1];
        Act body = new Act();
        body.action = () -> {
            if (at == MovesAt.BODY_PARK) {
                sched.spawn(holdThisCarrier);
                sched.parkCurrent(null);
            }
            ranOn[0] = Thread.currentThread();
            inside[0] = estimate(language);
            moved.countDown();
        };
        Calls.FuncRoot f = kind.root(language, body);
        setEstimate(language, base);
        Thread start = Thread.currentThread();
        if (at == MovesAt.ENTRY_POLL) {
            sched.spawn(holdThisCarrier);
            long spent = System.nanoTime() + 2 * QUANTUM_NANOS;
            while (System.nanoTime() - spent < 0) {
                Thread.onSpinWait(); // the slice must be over for the entry poll to yield
            }
            Safepoint.forceFullPoll(language.threadSlot());
        }
        try {
            f.getCallTarget().call(GoProcess.NO_CALLER); // it moves inside: G1-calltarget
        } finally {
            moved.countDown(); // a failed call must not leave the holder waiting
        }
        int after = estimate(language);
        returned.countDown();
        check(ranOn[0] != start, what + "it did not move");
        check(inside[0] > base, what + "estimate inside the call " + inside[0]);
        check(after == base, what + "estimate after the call " + after);
        int other = neighbour.orTimeout(WAIT_SECONDS, TimeUnit.SECONDS).join();
        check(other == 0, what + "the goroutine on the old carrier was given " + other);
        setEstimate(language, 0);
        // The next case needs this carrier to pick its own holder: let this one finish first.
        while (!holderDone.get()) {
            sched.yieldCurrent();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            check(latch.await(WAIT_SECONDS, TimeUnit.SECONDS), "latch");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** Outside a context (unit tests, no language) nothing is counted. */
    public void testNoGoroutineCountsNothing() {
        Calls.FuncRoot f = root(1);
        int below = f.countCall(null);
        f.resumeCall(null, below);
        Calls.FuncRoot.popCall(null, below);
        check(below < 0, "below " + below);
    }
}

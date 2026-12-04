package graalgo.go.nodes;

import com.oracle.truffle.api.frame.FrameDescriptor;
import com.oracle.truffle.api.frame.FrameSlotKind;
import graalgo.go.nodes.N.Stmt;
import graalgo.go.runtime.Positions;
import graalgo.language.GoThreadSlot;
import graalgo.sched.SchedulerCore;
import graalgo.sched.StackExhausted;
import java.util.Random;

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
    private static void call(Random r, GoThreadSlot slot, Calls.FuncRoot[] roots, int depth) {
        Calls.FuncRoot f = roots[r.nextInt(roots.length)];
        boolean defers = r.nextBoolean();
        int entry = slot.stackBytes;
        int below = defers ? f.countCall(slot) : f.pushCall(slot);
        int inside = slot.stackBytes;
        check(below == entry && inside > entry, "entry " + entry + " below " + below + " inside " + inside);
        for (int i = depth < 12 ? r.nextInt(4) : 0; i > 0; i--) {
            try {
                call(r, slot, roots, depth + 1);
            } catch (Unwind p) {
                if (!defers) {
                    throw p;
                }
                f.resumeCall(slot, below);
            }
            check(slot.stackBytes == inside, "after a callee: " + slot.stackBytes + ", want " + inside);
        }
        if (r.nextInt(8) == 0) {
            throw new Unwind();
        }
        Calls.FuncRoot.popCall(slot, below);
        check(slot.stackBytes == entry, "after the return: " + slot.stackBytes + ", want " + entry);
    }

    /** Whatever returns or recovers, the estimate is what it was around the call. */
    public void testReturnsAndRecoveriesRestoreTheEstimate() {
        Calls.FuncRoot[] roots = {root(0), root(1), root(7), root(40)};
        Random r = new Random(1);
        GoThreadSlot slot = new GoThreadSlot();
        for (int run = 0; run < 2_000; run++) {
            slot.stackBytes = 0;
            try {
                call(r, slot, roots, 0);
                check(slot.stackBytes == 0, "run " + run);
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
            GoThreadSlot slot = new GoThreadSlot();
            f.countCall(slot);
            int charge = slot.stackBytes;
            check(charge > smaller, slots + " slots charge " + charge);
            smaller = charge;
            long calls = 1;
            try {
                while (true) {
                    int below = f.countCall(slot);
                    calls++;
                    check(below < SchedulerCore.GOROUTINE_STACK_BYTES && slot.stackBytes == below + charge,
                            "call " + calls);
                }
            } catch (StackExhausted end) {
                check(calls == (SchedulerCore.GOROUTINE_STACK_BYTES + charge - 1L) / charge,
                        "calls " + calls + " of " + charge);
                check(slot.stackBytes == calls * charge, "the refused call charges nothing");
            }
        }
    }

    /** Outside a context (unit tests, no language) nothing is counted. */
    public void testNoSlotCountsNothing() {
        Calls.FuncRoot f = root(1);
        int below = f.pushCall(null);
        f.resumeCall(null, below);
        Calls.FuncRoot.popCall(null, below);
        check(below < 0, "below " + below);
    }
}

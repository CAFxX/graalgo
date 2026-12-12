package graalgo.go.nodes;

import com.oracle.truffle.api.frame.FrameDescriptor;
import com.oracle.truffle.api.frame.FrameSlotKind;
import graalgo.go.nodes.N.Expr;
import graalgo.go.nodes.N.Jump;
import graalgo.go.nodes.N.Stmt;
import graalgo.go.runtime.Positions;

/**
 * The entry poll of a Go function (GG-SCHED-0007): present exactly when the body can call Go
 * code. Its absence for a call-free body is the optimization; its presence wherever a call
 * hides — nested in a loop, in the result expression, in a deferred or {@code go} call — is
 * what keeps every recursion cycle polling (test/m1r/programs/preempt_spin.go is the
 * end-to-end check). And the loop poll's strip bound: how much work a strip runs unpolled.
 */
public final class EntryPollTest {
    private static final FrameDescriptor FD;
    private static final int SLOT;

    static {
        FrameDescriptor.Builder b = FrameDescriptor.newBuilder();
        SLOT = b.addSlot(FrameSlotKind.Long, null, null);
        FD = b.build();
    }

    private static Calls.FuncRoot root(Stmt body, Expr result) {
        return new Calls.FuncRoot(null, FD, new Positions("f", false, false, false, () -> null), new Stmt[0], body, result);
    }

    private static Stmt assign() {
        return new N.WriteI64(SLOT, new N.ConstI64(1));
    }

    private static Stmt loop(Stmt body) {
        return new Ctl.For(new N.ConstBool(false), body, null, new Jump(), new Jump());
    }

    private static Expr call() {
        return new Calls.Call(() -> null, new Expr[0]);
    }

    private static void check(boolean want, Calls.FuncRoot r, String what) {
        if (r.pollsAtEntry() != want) {
            throw new AssertionError(what + ": pollsAtEntry " + r.pollsAtEntry() + ", want " + want);
        }
    }

    /** A strip calling a leaf that copies stays bounded: the leaf polls at entry, inlined or not. */
    public void testSizedWorkPollsAtEntry() {
        checkInlined(true, root(new Ctl.Block(new Stmt[] {assign(), new Sized()}), null), "sized work");
        checkInlined(true, root(loop(new Sized()), null), "sized work in a loop");
        checkInlined(true, root(new Ctl.Block(new Stmt[] {new N.WriteRef(SLOT, call()), new Sized()}), null),
                "sized work beside a call");
    }

    /**
     * A body that calls but does no sized work polls at entry as a compilation root or
     * interpreted, not inlined into a compiled caller (performance.md §8.13).
     */
    public void testCallingBodiesInlinedDoNotPoll() {
        Calls.FuncRoot r = root(new Ctl.Block(new Stmt[] {assign(), new N.WriteRef(SLOT, call())}), null);
        check(true, r, "calling body");
        checkInlined(false, r, "calling body");
        checkInlined(false, root(new Ctl.Block(new Stmt[0]), call()), "call in the result");
    }

    private static void checkInlined(boolean want, Calls.FuncRoot r, String what) {
        if (r.pollsWhenInlined() != want) {
            throw new AssertionError(what + ": pollsWhenInlined " + r.pollsWhenInlined() + ", want " + want);
        }
    }

    /** The node kinds whose work grows with an operand are marked (dropping one fails here). */
    public void testSizedNodeKinds() {
        Class<?>[] sized = {Data.CopySlice.class, Data.CopyStr.class, Data.AppendSlice.class, Data.AppendStr.class,
            Data.StrConv.class, Data.MakeSlice.class, Data.ClearSlice.class, Data.ClearMap.class, Data.Print.class,
            Arith.Concat.class};
        for (Class<?> c : sized) {
            if (!Ctl.SizedWork.class.isAssignableFrom(c)) {
                throw new AssertionError(c.getName() + " is not Ctl.SizedWork");
            }
        }
        for (Class<?> c : new Class<?>[] {Data.AppendPrim.class, Data.AppendRef.class, Data.AppendFlat.class}) {
            if (Ctl.SizedWork.class.isAssignableFrom(c)) {
                throw new AssertionError(c.getName() + " appends elements (amortized constant), yet is SizedWork");
            }
        }
    }

    public void testCallFreeBodiesDoNotPoll() {
        check(false, root(new Ctl.Block(new Stmt[] {assign()}), new N.ReadI64(SLOT)), "straight line");
        check(false, root(loop(assign()), null), "loop without calls");
    }

    /** A node whose work grows with its operands ({@link Ctl.SizedWork}), with no operand. */
    private static final class Sized extends Stmt implements Ctl.SizedWork {
        @Override
        public void executeVoid(com.oracle.truffle.api.frame.VirtualFrame frame) {}
    }

    /**
     * Over random iterations of {@code k} assignments (two nodes each), {@code c} calls and
     * {@code s} sized-work nodes, a strip is a power of two up to STRIP_MAX, runs at most
     * STRIP_NODES node executions of the loop's own nodes (or is one iteration), at most STRIP_MAX
     * calls and at most 16 sized operations: a copy or a concatenation in a loop body cannot run
     * a thousand times between polls (performance.md §8.10), nor can a strip's calls of inlined
     * callees, which do not poll at entry, add up past STRIP_MAX (§8.13). These upper bounds hold
     * whatever a call is charged. From below, a small body's strip runs more than STRIP_MAX/8
     * calls, and a loop without calls or sized work gets the longest strip its size allows.
     */
    public void testStripBoundsWork() {
        long seed = 0x5713_b0d5L;
        java.util.Random r = new java.util.Random(seed);
        for (int t = 0; t < 2000; t++) {
            int k = r.nextInt(t < 1000 ? 16 : 20_000);
            int s = r.nextInt(3) == 0 ? 0 : r.nextInt(6);
            int c = r.nextInt(2) == 0 ? 0 : r.nextInt(5);
            // The sized nodes sit directly in the body, nested in a block of their own, or in the
            // post statement; each wrapper is one more node. A call is an assignment of its
            // result (two nodes besides the call).
            Stmt[] stmts = new Stmt[k + c];
            for (int i = 0; i < k; i++) {
                stmts[i] = assign();
            }
            for (int i = k; i < k + c; i++) {
                stmts[i] = new N.WriteRef(SLOT, call());
            }
            Stmt[] sizedStmts = new Stmt[s];
            for (int i = 0; i < s; i++) {
                sizedStmts[i] = new Sized();
            }
            int where = s == 0 ? 0 : r.nextInt(3);
            Stmt body;
            Stmt post = null;
            int nodes;
            int n = k + c;
            if (where == 0) {
                Stmt[] all = java.util.Arrays.copyOf(stmts, n + s);
                System.arraycopy(sizedStmts, 0, all, n, s);
                body = new Ctl.Block(all);
                nodes = 1 + 2 * n + s;
            } else {
                Stmt[] all = java.util.Arrays.copyOf(stmts, n + 1);
                all[n] = new Ctl.Block(sizedStmts);
                body = where == 1 ? new Ctl.Block(all) : new Ctl.Block(stmts);
                post = where == 2 ? new Ctl.Block(sizedStmts) : null;
                nodes = 2 + 2 * n + s;
            }
            boolean counted = r.nextBoolean();
            N.Bool cond = counted ? null : new N.ConstBool(true);
            int strip = Ctl.Repeat.stripLength(cond, body, post);
            String what = "seed " + seed + " case " + t + " (k=" + k + ", c=" + c + ", s=" + s + ", where=" + where
                    + ", counted=" + counted + "): strip " + strip;
            nodes += counted ? 0 : 1;
            if (strip < 1 || strip > Ctl.Repeat.STRIP_MAX || Integer.bitCount(strip) != 1) {
                throw new AssertionError(what + " is not a power of two in [1, STRIP_MAX]");
            }
            if (strip > 1 && (long) strip * nodes > Ctl.Repeat.STRIP_NODES) {
                throw new AssertionError(what + " runs more than STRIP_NODES node executions");
            }
            if ((long) strip * s > 16) {
                throw new AssertionError(what + " runs more than 16 sized operations unpolled");
            }
            if ((long) strip * c > Ctl.Repeat.STRIP_MAX) {
                throw new AssertionError(what + " runs more than STRIP_MAX calls unpolled");
            }
            // A call must not cost much more than an iteration: a strip of a small body runs at
            // least an eighth of STRIP_MAX calls (a charge of 256 node executions, which
            // cost deflate 5-10 %, gets 1/16: performance.md §8.13).
            if (s == 0 && c > 0 && k <= 4 && (long) strip * c * 8 <= Ctl.Repeat.STRIP_MAX) {
                throw new AssertionError(what + " runs at most STRIP_MAX/8 calls a strip");
            }
            if (s == 0 && c == 0 && nodes <= Ctl.Repeat.STRIP_NODES / Ctl.Repeat.STRIP_MAX
                    && strip != Ctl.Repeat.STRIP_MAX) {
                throw new AssertionError(what + ": a small iteration gets the longest strip");
            }
        }
    }

    /**
     * A goto block polls once per strip of backward jumps in compiled code; between two of them
     * each statement runs at most once, so a strip of a seeded random block runs at most
     * STRIP_NODES node executions of its own (or is one jump), at most STRIP_MAX calls and 16
     * sized operations, whatever a call is charged.
     */
    public void testGotoStripBoundsWork() {
        long seed = 0x60_70_5eedL;
        java.util.Random r = new java.util.Random(seed);
        for (int t = 0; t < 1000; t++) {
            int k = r.nextInt(t < 500 ? 16 : 20_000);
            int c = r.nextInt(3) == 0 ? r.nextInt(5) : 0;
            int s = r.nextInt(3) == 0 ? r.nextInt(4) : 0;
            Stmt[] stmts = new Stmt[k + c + s];
            for (int i = 0; i < k; i++) {
                stmts[i] = assign();
            }
            for (int i = k; i < k + c; i++) {
                stmts[i] = new N.WriteRef(SLOT, call());
            }
            for (int i = k + c; i < stmts.length; i++) {
                stmts[i] = new Sized();
            }
            int strip = new Ctl.GotoBlock(stmts, new Jump[0], new int[0], new int[0][], SLOT).strip();
            long nodes = 1 + 2L * k + 2L * c + (long) Ctl.Repeat.SIZED_WORK_NODES * s;
            String what = "seed " + seed + " case " + t + " (k=" + k + ", c=" + c + ", s=" + s + "): strip " + strip;
            if (strip < 1 || strip > Ctl.Repeat.STRIP_MAX || Integer.bitCount(strip) != 1) {
                throw new AssertionError(what + " is not a power of two in [1, STRIP_MAX]");
            }
            if (strip > 1 && strip * nodes > Ctl.Repeat.STRIP_NODES) {
                throw new AssertionError(what + " runs more than STRIP_NODES node executions");
            }
            if ((long) strip * c > Ctl.Repeat.STRIP_MAX || (long) strip * s > 16) {
                throw new AssertionError(what + " runs more than STRIP_MAX calls or 16 sized operations unpolled");
            }
            if (c == 0 && s == 0 && nodes <= Ctl.Repeat.STRIP_NODES / Ctl.Repeat.STRIP_MAX && strip != Ctl.Repeat.STRIP_MAX) {
                throw new AssertionError(what + ": a small block gets the longest strip");
            }
        }
    }

    public void testEveryCallSitePolls() {
        check(true, root(new Ctl.Block(new Stmt[0]), call()), "call in the result");
        check(true, root(loop(new Ctl.Block(new Stmt[] {assign(), new N.WriteRef(SLOT, call())})), null),
                "call nested in a loop body");
        check(true, root(new N.WriteRef(SLOT, new Calls.CallClosure(new N.ReadRef(SLOT), new Expr[0])), null),
                "func value call");
        check(true, root(new Calls.Go(new Calls.PrepStatic(SLOT, () -> null, new Expr[0])), null), "go statement");
    }
}

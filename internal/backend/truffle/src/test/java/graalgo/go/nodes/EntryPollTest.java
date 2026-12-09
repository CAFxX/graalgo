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

    /** A strip calling a leaf that copies stays bounded: the leaf polls at entry. */
    public void testSizedWorkPollsAtEntry() {
        check(true, root(new Ctl.Block(new Stmt[] {assign(), new Sized()}), null), "sized work");
        check(true, root(loop(new Sized()), null), "sized work in a loop");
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
     * Over random iterations of {@code k} assignments (two nodes each) and {@code s} sized-work
     * nodes, a strip is a power of two up to STRIP_MAX, runs at most STRIP_NODES node executions
     * (or is one iteration), and runs at most 16 sized operations: a copy or a concatenation in
     * a loop body cannot run a thousand times between polls (performance.md §8.10).
     */
    public void testStripBoundsWork() {
        long seed = 0x5713_b0d5L;
        java.util.Random r = new java.util.Random(seed);
        for (int t = 0; t < 2000; t++) {
            int k = r.nextInt(t < 1000 ? 16 : 20_000);
            int s = r.nextInt(3) == 0 ? 0 : r.nextInt(6);
            // The sized nodes sit directly in the body, nested in a block of their own, or in the
            // post statement; each wrapper is one more node.
            Stmt[] stmts = new Stmt[k];
            for (int i = 0; i < k; i++) {
                stmts[i] = assign();
            }
            Stmt[] sizedStmts = new Stmt[s];
            for (int i = 0; i < s; i++) {
                sizedStmts[i] = new Sized();
            }
            int where = s == 0 ? 0 : r.nextInt(3);
            Stmt body;
            Stmt post = null;
            int nodes;
            if (where == 0) {
                Stmt[] all = java.util.Arrays.copyOf(stmts, k + s);
                System.arraycopy(sizedStmts, 0, all, k, s);
                body = new Ctl.Block(all);
                nodes = 1 + 2 * k + s;
            } else {
                Stmt[] all = java.util.Arrays.copyOf(stmts, k + 1);
                all[k] = new Ctl.Block(sizedStmts);
                body = where == 1 ? new Ctl.Block(all) : new Ctl.Block(stmts);
                post = where == 2 ? new Ctl.Block(sizedStmts) : null;
                nodes = 2 + 2 * k + s;
            }
            boolean counted = r.nextBoolean();
            N.Bool cond = counted ? null : new N.ConstBool(true);
            int strip = Ctl.Repeat.stripLength(cond, body, post);
            String what = "seed " + seed + " case " + t + " (k=" + k + ", s=" + s + ", where=" + where + ", counted="
                    + counted + "): strip " + strip;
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
            if (s == 0 && nodes <= Ctl.Repeat.STRIP_NODES / Ctl.Repeat.STRIP_MAX && strip != Ctl.Repeat.STRIP_MAX) {
                throw new AssertionError(what + ": a small iteration gets the longest strip");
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

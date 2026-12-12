package graalgo.go.nodes;

import com.oracle.truffle.api.CompilerAsserts;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.CompilationFinal;
import com.oracle.truffle.api.Truffle;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.ExplodeLoop;
import com.oracle.truffle.api.nodes.LoopNode;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.RepeatingNode;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.api.profiles.CountingConditionProfile;
import graalgo.go.nodes.N.Bool;
import graalgo.go.nodes.N.I64;
import graalgo.go.nodes.N.Jump;
import graalgo.go.nodes.N.Stmt;
import graalgo.safepoint.Safepoint;

/**
 * Statements and control flow (truffle-design §4.8). {@code break}, {@code continue},
 * {@code goto} and {@code return} are {@link Jump}s resolved to their target statement by the
 * factory; {@code switch}, {@code range} and type switches are lowered by the factory onto
 * these nodes, with {@code fallthrough} chained statically.
 */
public final class Ctl {
    private Ctl() {}

    /**
     * Reports {@code n} loop iterations the enclosing loop node did not count (a compiled strip,
     * a backward {@code goto}), while a higher tier is to come (PB §8, truffle-audit F-6.4).
     */
    static void reportIterations(Node loop, int n) {
        if (CompilerDirectives.hasNextTier()) {
            LoopNode.reportLoopCount(loop, n);
        }
    }

    public static final class Block extends Stmt {
        @Children private final Stmt[] stmts;

        public Block(Stmt[] stmts) {
            this.stmts = stmts;
        }

        @Override
        @ExplodeLoop
        public void executeVoid(VirtualFrame frame) {
            for (Stmt s : stmts) {
                s.executeVoid(frame);
            }
        }
    }

    public static final class If extends Stmt {
        @Child private Bool cond;
        @Child private Stmt then;
        @Child private Stmt otherwise;
        private final CountingConditionProfile profile = CountingConditionProfile.create();

        public If(Bool cond, Stmt then, Stmt otherwise) {
            this.cond = cond;
            this.then = then;
            this.otherwise = otherwise;
        }

        @Override
        public void executeVoid(VirtualFrame frame) {
            if (profile.profile(cond.executeBoolean(frame))) {
                then.executeVoid(frame);
            } else if (otherwise != null) {
                otherwise.executeVoid(frame);
            }
        }
    }

    public static final class Throw extends Stmt {
        private final Jump jump;

        public Throw(Jump jump) {
            this.jump = jump;
        }

        @Override
        public void executeVoid(VirtualFrame frame) {
            throw jump;
        }
    }

    /** A statement that is the target of {@code break} (switch, select, labeled block). */
    public static final class BreakTarget extends Stmt {
        @Child private Stmt body;
        private final Jump jump;

        public BreakTarget(Stmt body, Jump jump) {
            this.body = body;
            this.jump = jump;
        }

        @Override
        public void executeVoid(VirtualFrame frame) {
            try {
                body.executeVoid(frame);
            } catch (Jump j) {
                if (j != jump) {
                    throw j;
                }
            }
        }
    }

    /**
     * Every Go loop: a Truffle {@link LoopNode} (OSR, back-edge profiling) whose repeating node
     * evaluates condition, body and post statement and polls the scheduler safepoint at the
     * back-edge (SPEC §3.5, GG-SCHED-0007). In compiled code a loop whose iteration is small
     * polls once per strip of iterations ({@link Repeat#strip}, {@link Repeat#stripWhile}).
     */
    public static final class For extends Stmt {
        @Child private LoopNode loop;
        private final Jump brk;

        public For(Bool cond, Stmt body, Stmt post, Jump brk, Jump cont) {
            this(cond, body, post, brk, cont, -1, null);
        }

        /**
         * A counted loop when {@code limit} is not null: {@code cond} is {@code idx < limit} on
         * the integer slot {@code idx}, {@code post} ends with {@code idx++}, and neither the
         * body nor the post statement assigns {@code idx} or anything {@code limit} reads (the
         * factory proves it; {@code limit} is a second copy of the bound expression).
         */
        public For(Bool cond, Stmt body, Stmt post, Jump brk, Jump cont, int idx, I64 limit) {
            this.loop = Truffle.getRuntime().createLoopNode(new Repeat(cond, body, post, cont, idx, limit));
            this.brk = brk;
        }

        @Override
        public void executeVoid(VirtualFrame frame) {
            try {
                loop.execute(frame);
            } catch (Jump j) {
                if (j != brk) {
                    throw j;
                }
            }
        }
    }

    /**
     * A node whose work grows with an operand's size and never polls: a copy, an append of a
     * slice or string, a concatenation, a string conversion, a {@code make} of a slice, a
     * clear, a write. A loop strip
     * counts it as {@link Repeat#SIZED_WORK_NODES} node executions, so a strip runs few of them
     * between polls whatever their operands, and its function polls at entry, inlined or not
     * ({@link Calls.FuncRoot}), so a strip that calls a leaf doing it is bounded too. A call is
     * not one, nor an append of elements (amortized constant: its
     * growth copies are paid once per doubling). Not marked, known gaps: string comparisons
     * (marking them would collapse the strips of every string {@code switch}; since an inlined
     * callee no longer polls at entry, performance.md §8.13, a strip can also run
     * {@link Repeat#STRIP_MAX} of them inside the inlined calls it makes), a value copy,
     * zeroing or comparison of a large array type (its size is fixed by the type but not small:
     * it needs a per-instance weight), and a map's size hint.
     */
    public interface SizedWork {}

    static final class Repeat extends Node implements RepeatingNode {
        /** Upper bound of the iterations of one strip. */
        static final int STRIP_MAX = 1024;
        /** Node executions of the body and post statement one strip may run without a poll. */
        static final int STRIP_NODES = 1 << 15;
        /**
         * What a {@link SizedWork} node counts for in {@link #STRIP_NODES}: one in an iteration
         * bounds the strip to at most 16 iterations, so a strip runs at most that many such
         * operations unpolled.
         */
        static final int SIZED_WORK_NODES = STRIP_NODES / 16;
        /**
         * What a call of Go code counts for in {@link #STRIP_NODES}. A callee inlined into the
         * compiled loop does not poll at entry ({@link Calls.FuncRoot}): its straight-line code
         * runs in the strip, its loops poll themselves, and the calls it does not inline poll at
         * their entries. The charge bounds a strip to {@link #STRIP_MAX} iterations whatever its
         * calls; the calls' own inlined callees are not charged, so what one strip runs unpolled
         * is up to {@link #STRIP_MAX} times the straight-line code of the call tree the compiler
         * inlined (bounded by its inlining budget) plus the iterations its loops run short of a
         * strip of their own, which is the bound a loop nested in place already had (HotSpot's
         * strips are 1000 iterations, inlined calls included). A charge of 256 cost
         * {@code deflate} 5–10 % (performance.md §8.13).
         */
        static final int CALL_NODES = STRIP_NODES / STRIP_MAX;

        @Child private Bool cond;
        @Child private Stmt body;
        @Child private Stmt post;
        private final Jump cont;
        private final CountingConditionProfile profile = CountingConditionProfile.create();
        private final int idx;
        @Child private I64 limit;
        /**
         * Iterations per strip (a power of two); the loop is strip-mined in compiled code iff it
         * is above 1, counted ({@link #strip}) iff {@code limit != null} too.
         */
        private final int strip;

        Repeat(Bool cond, Stmt body, Stmt post, Jump cont, int idx, I64 limit) {
            this.body = body;
            this.post = post;
            this.cont = cont;
            this.idx = idx;
            this.strip = stripLength(limit == null ? cond : null, body, post);
            this.limit = strip > 1 ? limit : null;
            // A strip-mined loop tests idx < limit everywhere ({@link #once}).
            this.cond = this.limit != null ? null : cond;
        }

        /**
         * The loop's name in compilation traces: an OSR compilation is named after its
         * repeating node ({@code main.f<OSR>}), not {@code Ctl.Repeat@hash}.
         */
        @Override
        public String toString() {
            RootNode root = getRootNode();
            return root == null ? "loop" : root.getName();
        }

        /**
         * {@link #STRIP_NODES} divided by the size of one iteration (the condition of a loop that
         * is not counted included), as a power of two at most {@link #STRIP_MAX}: what an
         * iteration runs beyond its own nodes is inner loops, which poll themselves (back-edges,
         * strip ends), calls, which weigh {@link #CALL_NODES}, and {@link SizedWork}, which
         * weighs {@link #SIZED_WORK_NODES}.
         */
        static int stripLength(Bool cond, Stmt body, Stmt post) {
            return stripOf(weight(body) + weight(post) + weight(cond));
        }

        /** {@link #STRIP_NODES} divided by {@code nodes}, as a power of two in [1, {@link #STRIP_MAX}]. */
        static int stripOf(long nodes) {
            long n = Math.min(STRIP_MAX, STRIP_NODES / Math.max(1, nodes));
            return n <= 1 ? 1 : Integer.highestOneBit((int) n);
        }

        /** The node executions a strip charges for one execution of {@code node}'s tree. */
        static long weight(Node node) {
            if (node == null) {
                return 0;
            }
            long[] w = {0};
            node.accept(n -> {
                w[0] += n instanceof SizedWork ? SIZED_WORK_NODES : Calls.isGoCall(n) ? CALL_NODES : 1;
                return true;
            });
            return w[0];
        }

        @Override
        public boolean executeRepeating(VirtualFrame frame) {
            if (strip > 1 && CompilerDirectives.inCompiledCode()) {
                return limit != null ? strip(frame) : stripWhile(frame);
            }
            return once(frame);
        }

        /**
         * One strip of a counted loop in compiled code: at most {@link #strip} iterations of an
         * inner loop whose only test is {@code idx < end} at its head, then one poll. The inner
         * loop has no call and no volatile load, so it is a counted loop the compiler optimizes
         * like a Java one (invariant motion, guard hoisting, vectorization) — the per-iteration
         * poll's slow-path call blocked all of that. {@code idx < limit} is exactly
         * {@code cond} ({@link For}). The preemption bound of GG-SCHED-0007 stays: a strip runs
         * at most {@link #STRIP_NODES} node executions plus inner loops and calls, which poll.
         * The interpreter keeps a poll per iteration, so OSR still counts every iteration.
         */
        private boolean strip(VirtualFrame frame) {
            long i = frame.getLongStatic(idx);
            long n = limit.executeLong(frame);
            if (!profile.profile(i < n)) {
                return false;
            }
            // i < n, so n - i is the exact distance as an unsigned number.
            long end = Long.compareUnsigned(n - i, strip) > 0 ? i + strip : n;
            // The test at the head (not a do-while): the compiler recognizes only that shape as
            // a counted loop.
            while (profile.profile(frame.getLongStatic(idx) < end)) {
                try {
                    body.executeVoid(frame);
                } catch (Jump j) {
                    if (j != cont) {
                        throw j;
                    }
                }
                post.executeVoid(frame);
            }
            // The loop node counts this strip as one iteration; tier-2 of the callers and OSR
            // follow the loop count, so report the rest (truffle-audit F-6.4). A strip left by
            // break, return or panic is not reported: it ends the loop anyway.
            reportIterations(this, (int) (end - i) - 1);
            Safepoint.poll(this);
            return true;
        }

        /**
         * One strip of a loop that is not counted, in compiled code: at most {@link #strip}
         * iterations, each testing {@code cond} first, then one poll. Like {@link #strip} it
         * takes the poll's volatile read and slow-path call — memory kills — out of the
         * iterations, so the compiler shares and hoists what the body only reads (a package
         * variable's value, a string's fields: performance.md §8.10); the strip counter is the
         * only extra work. The preemption bound is {@link #strip}'s. A strip the condition ends
         * or a jump (break, return, goto) reports the iterations it ran and ends the loop; one
         * left by a panic reports none.
         */
        private boolean stripWhile(VirtualFrame frame) {
            int k = 0;
            while (k < strip) {
                if (!profile.profile(cond == null || cond.executeBoolean(frame))) {
                    reportIterations(this, k);
                    return false;
                }
                try {
                    body.executeVoid(frame);
                } catch (Jump j) {
                    if (j != cont) {
                        reportIterations(this, k);
                        throw j;
                    }
                }
                if (post != null) {
                    post.executeVoid(frame);
                }
                k++;
            }
            reportIterations(this, strip - 1);
            Safepoint.poll(this);
            return true;
        }

        /**
         * One iteration. A strip-mined loop tests {@code idx < limit} here too (it is exactly
         * {@code cond}): {@code limit} is what compiled code runs, and a node that only compiled
         * code executes never leaves its uninitialized state — its first compiled execution
         * deoptimizes, the interpreter does not specialize it, and the compilation fails with
         * "Deopt taken too many times".
         */
        private boolean once(VirtualFrame frame) {
            boolean go;
            if (limit != null) {
                go = frame.getLongStatic(idx) < limit.executeLong(frame);
            } else {
                go = cond == null || cond.executeBoolean(frame);
            }
            if (!profile.profile(go)) {
                return false;
            }
            try {
                body.executeVoid(frame);
            } catch (Jump j) {
                if (j != cont) {
                    throw j;
                }
            }
            if (post != null) {
                post.executeVoid(frame);
            }
            Safepoint.poll(this);
            return true;
        }
    }

    /**
     * A block containing {@code goto} targets: statements run from a program counter that a
     * caught label jump resets (labels are indices; merge-exploded like a bytecode loop).
     *
     * <p>The caught {@link Jump} is not a partial-evaluation constant when several statements
     * (or several {@code goto}s nested in one statement) throw: it is a phi of their constants.
     * So the dispatch compares it with each label and continues the exploded loop from inside the
     * matching branch, where the new program counter is a constant; a dispatch that returned the
     * target (a phi of constants after the merge) failed partial evaluation and left the whole
     * function interpreted.
     *
     * <p>A backward jump is the back-edge of the loop it makes, and polls like one (GG-SCHED-0007):
     * in the interpreter at each one, in compiled code once per {@link #strip} of them, counted in
     * the frame slot {@link #counter} (a Java local would be a partial-evaluation constant that
     * changes at every jump, and merge explosion would never merge). Between two backward jumps
     * the program counter only grows, so each statement runs at most once: a strip's weight is
     * the statements' ({@link Repeat#weight}). The count lives as long as the function's frame,
     * so a block re-entered by an enclosing loop does not start a fresh strip. A forward jump
     * repeats nothing and does not poll.
     */
    public static final class GotoBlock extends Stmt {
        @Children private final Stmt[] stmts;
        @CompilationFinal(dimensions = 1) private final Jump[] labels;
        @CompilationFinal(dimensions = 1) private final int[] targets;
        /**
         * Per label, the reference slots dead when the jump lands (null: none): the locals the
         * statements from the target on declare, which run their declarations again before any
         * read (a goto cannot jump over one), and those of nested scopes, which the jump left. A
         * slot still holding the object of the pass before would merge it with the next pass's
         * at the loop a backward goto makes, and escape analysis would materialize both.
         */
        @CompilationFinal(dimensions = 2) private final int[][] deadAt;
        /** The long slot counting the backward jumps since the last poll (compiled code). */
        private final int counter;
        /** Backward jumps per poll in compiled code: {@link Repeat#stripOf} the statements' weight. */
        private final int strip;

        public GotoBlock(Stmt[] stmts, Jump[] labels, int[] targets, int[][] deadAt, int counter) {
            this.stmts = stmts;
            this.labels = labels;
            this.targets = targets;
            this.deadAt = deadAt;
            this.counter = counter;
            long nodes = 1;
            for (Stmt st : stmts) {
                nodes += Repeat.weight(st);
            }
            this.strip = GOTO_STRIPS ? Repeat.stripOf(nodes) : 1;
        }

        /**
         * {@code graalgo.go.gotoPolls}: {@code strip} (the default), or the planted violations of
         * the JIT guard's goto checks (test/jit/run_pe_guard.sh; performance.md §8.13): {@code back}
         * polls at every backward jump in compiled code too, as the interpreter does, and
         * {@code all} at every jump, forward ones included, as before §8.13.
         */
        private static final String GOTO_POLLS = System.getProperty("graalgo.go.gotoPolls", "strip");
        private static final boolean GOTO_STRIPS = GOTO_POLLS.equals("strip");
        private static final boolean POLL_EVERY_JUMP = GOTO_POLLS.equals("all");

        static {
            if (!java.util.List.of("strip", "back", "all").contains(GOTO_POLLS)) {
                throw new IllegalArgumentException("graalgo.go.gotoPolls=" + GOTO_POLLS + ": want strip, back or all");
            }
        }

        /** Backward jumps per poll in compiled code (tests). */
        int strip() {
            return strip;
        }

        @Override
        @ExplodeLoop(kind = ExplodeLoop.LoopExplosionKind.MERGE_EXPLODE)
        public void executeVoid(VirtualFrame frame) {
            int pc = 0;
            dispatch:
            while (pc < stmts.length) {
                CompilerAsserts.partialEvaluationConstant(pc);
                try {
                    stmts[pc].executeVoid(frame);
                    pc++;
                } catch (Jump j) {
                    if (POLL_EVERY_JUMP) {
                        Safepoint.poll(this);
                    }
                    for (int i = 0; i < labels.length; i++) {
                        if (labels[i] == j) {
                            if (targets[i] <= pc) {
                                backEdge(frame);
                            }
                            if (deadAt[i] != null) {
                                for (int slot : deadAt[i]) {
                                    frame.clearObjectStatic(slot);
                                }
                            }
                            pc = targets[i];
                            continue dispatch;
                        }
                    }
                    throw j;
                }
            }
        }

        /**
         * A backward jump: counted like a loop's back-edge, so a goto loop's function reaches
         * compilation (F-6.4), and polled once per strip in compiled code.
         */
        private void backEdge(VirtualFrame frame) {
            reportIterations(this, 1);
            if (strip > 1 && CompilerDirectives.inCompiledCode()) {
                long k = frame.getLongStatic(counter) + 1;
                if (k < strip) {
                    frame.setLongStatic(counter, k);
                    return;
                }
                frame.setLongStatic(counter, 0);
            }
            if (!POLL_EVERY_JUMP) {
                Safepoint.poll(this);
            }
        }
    }
}

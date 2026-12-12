package graalgo.go.nodes;

import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.CompilationFinal;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.RootCallTarget;
import com.oracle.truffle.api.dsl.Bind;
import com.oracle.truffle.api.dsl.Cached;
import com.oracle.truffle.api.dsl.GenerateInline;
import com.oracle.truffle.api.dsl.NeverDefault;
import com.oracle.truffle.api.dsl.ReportPolymorphism;
import com.oracle.truffle.api.dsl.Specialization;
import com.oracle.truffle.api.frame.FrameDescriptor;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.instrumentation.StandardTags;
import com.oracle.truffle.api.instrumentation.Tag;
import com.oracle.truffle.api.nodes.DirectCallNode;
import com.oracle.truffle.api.nodes.ExplodeLoop;
import com.oracle.truffle.api.nodes.IndirectCallNode;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.NodeUtil;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.api.profiles.BranchProfile;
import com.oracle.truffle.api.source.SourceSection;
import graalgo.go.nodes.N.Expr;
import graalgo.go.nodes.N.GoNode;
import graalgo.go.nodes.N.Jump;
import graalgo.go.nodes.N.Ref;
import graalgo.go.nodes.N.Stmt;
import graalgo.go.runtime.G;
import graalgo.go.runtime.GoPanic;
import graalgo.go.runtime.GoProcess;
import graalgo.go.runtime.Panics;
import graalgo.go.runtime.Positions;
import graalgo.go.runtime.Receivers;
import graalgo.go.types.GoType;
import graalgo.go.types.Itab;
import graalgo.go.types.Method;
import graalgo.go.values.Closure;
import graalgo.go.values.Env;
import graalgo.go.values.Flat;
import graalgo.go.values.Iface;
import graalgo.language.GoLanguage;
import graalgo.language.GoThreadSlot;
import graalgo.runtime.Goexit;
import graalgo.safepoint.Safepoint;
import graalgo.sched.SchedulerCore;
import java.util.function.Supplier;

/**
 * Functions and calls (truffle-design §4.3, §4.5, §4.6).
 *
 * <p>Calling convention: {@code arguments[0]} is the callee's capture environment (a closure's
 * {@link Env}, null without captures), {@code arguments[1..]} the Go arguments in carrier
 * form, boxed; a method's receiver is the first Go argument. One result is returned boxed,
 * several as an {@code Object[]} tuple. Struct and array arguments are private copies made by
 * the caller.
 *
 * <p>Defers: a function whose {@code defer} statements each run at most once is an
 * {@link OpenDeferRoot} (open-coded, amendment A8, GG-0071); any other deferring function is a
 * {@link DeferRoot} over the explicit per-goroutine chain of SPEC §3.5 (GG-0071). Both unwind a
 * panic the same way. Functions without {@code defer} never touch goroutine state.
 */
public final class Calls {
    private Calls() {}

    /**
     * A Go function body. Its entry polls the scheduler safepoint (GG-SCHED-0007) only when the
     * body contains a call or {@link Ctl.SizedWork}: loops poll at their back-edges or strip
     * ends, so a function without either runs a bounded stretch of code before its first poll,
     * and every recursion cycle passes through the entry of a function that does call (gc's
     * analogue: a leaf function has no stack-bound check in its prologue). A sized operation
     * polls at its function's entry so that a strip calling a leaf that copies still runs a
     * bounded amount of work unpolled (performance.md §8.10).
     *
     * <p>Inlined into a compiled caller, a body without sized work does not poll at entry
     * (performance.md §8.13; HotSpot polls no inlined method either): the poll's volatile read is
     * a memory barrier, and at every inlined entry it kept the compiler from sharing loads across
     * the call. The work it bounded stays bounded: a recursion cycle leaves the compilation at the
     * call it does not inline, whose callee polls as a compilation root or interpreted; the
     * callee's loops poll themselves (once per strip of their own); a loop strip charges each
     * call {@link Ctl.Repeat#CALL_NODES}, so a strip runs at most {@code STRIP_MAX} iterations of
     * the inlined call tree's straight-line code (its size bounded by the inlining budget, not
     * by the charge); and an intrinsic whose work grows with an operand polls at its own entry
     * (registry.txt {@code +sized}).
     */
    public static class FuncRoot extends RootNode implements Positions.Root {
        private final Positions positions;
        @Children private final Stmt[] prologue;
        @Child private Stmt body;
        @Child private Expr result;
        private final boolean poll;
        /** Whether the entry polls also when inlined into a compiled caller: the body does sized work. */
        private final boolean pollInlined;

        public FuncRoot(GoLanguage language, FrameDescriptor descriptor, Positions positions, Stmt[] prologue,
                Stmt body, Expr result) {
            super(language, descriptor);
            this.positions = positions;
            this.prologue = prologue;
            this.body = new Body(body);
            this.result = result;
            this.poll = pollsAtEntry(body) || pollsAtEntry(result) || pollsAtEntryAny(prologue);
            this.pollInlined = POLL_INLINED || sizedWork(body) || sizedWork(result) || sizedWorkAny(prologue);
            this.stackCost = 200 + 16 * descriptor.getNumberOfSlots();
        }

        @Override
        public final Positions positions() {
            return positions;
        }

        /**
         * Whether {@code n}'s subtree can call Go code (a call, deferred or {@code go} call, or
         * range-over-func loop; intrinsics are calls of their own roots, so they count) or does
         * {@link Ctl.SizedWork}.
         */
        static boolean pollsAtEntry(Node n) {
            if (n == null) {
                return false;
            }
            if (isGoCall(n) || n instanceof Prepared || n instanceof Dispatch || n instanceof IfaceDispatch
                    || n instanceof DirectCallNode || n instanceof IndirectCallNode || n instanceof Ctl.SizedWork) {
                return true;
            }
            return !NodeUtil.forEachChild(n, c -> !pollsAtEntry(c));
        }

        private static boolean pollsAtEntryAny(Node[] ns) {
            for (Node n : ns) {
                if (pollsAtEntry(n)) {
                    return true;
                }
            }
            return false;
        }

        /** Whether {@code n}'s subtree does {@link Ctl.SizedWork}. */
        static boolean sizedWork(Node n) {
            if (n == null) {
                return false;
            }
            return n instanceof Ctl.SizedWork || !NodeUtil.forEachChild(n, c -> !sizedWork(c));
        }

        private static boolean sizedWorkAny(Node[] ns) {
            for (Node n : ns) {
                if (sizedWork(n)) {
                    return true;
                }
            }
            return false;
        }

        /**
         * {@code graalgo.go.pollInlined}: inlined entries poll, as before performance.md §8.13 —
         * the planted violation of the JIT guard's poll check (test/jit/run_pe_guard.sh).
         */
        private static final boolean POLL_INLINED = Boolean.getBoolean("graalgo.go.pollInlined");

        @CompilationFinal private boolean readOnlyReceiver;

        @CompilationFinal private int exitPos;

        /** Set by the factory: the position of the function's final {@code return} (its exit). */
        public final void setExitPos(int pos) {
            this.exitPos = pos;
        }

        @Override
        public final int exitPos() {
            return exitPos;
        }

        /** Set by the factory: the body never writes or escapes its struct/array value receiver. */
        public final void setReadOnlyReceiver(boolean v) {
            this.readOnlyReceiver = v;
        }

        /**
         * Whether a call through an interface may pass the interface's data word itself as this
         * method's value receiver: Go never mutates an interface's data, and the body does not.
         */
        public static boolean sharesReceiver(Method m) {
            return m.mode == Method.COPY && m.target().getRootNode() instanceof FuncRoot f && f.readOnlyReceiver;
        }

        /** Builds this function's tree afresh; set by the factory (null: no splitting). */
        @CompilationFinal private Supplier<FuncRoot> rebuild;

        public final void setRebuild(Supplier<FuncRoot> rebuild) {
            this.rebuild = rebuild;
        }

        /**
         * Splitting (SPEC §2.6.1, truffle-design §4.7): a call site of a function whose inline
         * caches went polymorphic can get a copy of its own, with caches specialized to that
         * site's types — the devirtualization cascade from user code into library helpers.
         */
        @Override
        public final boolean isCloningAllowed() {
            return rebuild != null;
        }

        @Override
        protected final boolean isCloneUninitializedSupported() {
            return rebuild != null;
        }

        /** A copy with fresh inline caches: the body decoded again from GIR (no AST cloning). */
        @Override
        protected final RootNode cloneUninitialized() {
            FuncRoot r = rebuild.get();
            return r;
        }

        /** Whether the entry polls (tests: a function without calls or sized work does not). */
        public final boolean pollsAtEntry() {
            return poll;
        }

        /** Whether the entry polls also when inlined into a compiled caller (tests). */
        public final boolean pollsWhenInlined() {
            return poll && pollInlined;
        }

        /**
         * What a compiled call of this function adds to its goroutine's stack estimate, in bytes;
         * an interpreted one adds {@link #INTERPRETED_FRAMES} times as much (measured: compiled
         * recursions need at most the estimate, interpreted ones up to 3.5 times it, and the
         * carrier has twice the bound). Counted are the functions that call (every recursion cycle
         * passes through one), in compiled code only at the compilation root: calls inlined into
         * it are in its machine frame. gc bounds a goroutine's stack at 1 GB; bounding the estimate
         * by the same figure ends runaway recursion before the thread's stack does
         * ({@link graalgo.sched.StackExhausted}).
         */
        private final int stackCost;

        private static final int INTERPRETED_FRAMES = 3;

        @Override
        public Object execute(VirtualFrame frame) {
            if (!poll) {
                enter(frame);
                runBody(frame);
                return result(frame);
            }
            G g = pollEntry(CompilerDirectives.inInterpreter() || CompilerDirectives.inCompilationRoot());
            int below = countCall(g);
            enter(frame);
            runBody(frame);
            Object r = result(frame);
            popCall(g, below);
            return r;
        }

        /**
         * The safepoint poll of a function's entry, skipped where the class comment says; the
         * calling goroutine when the call is {@code counted} against its stack bound, else null
         * (also outside a context). The goroutine is read before the poll, which may park it and
         * resume it on another carrier: nothing carrier-local outlives the poll or the body
         * (BUG-0360).
         */
        final G pollEntry(boolean counted) {
            boolean polls = pollInlined || CompilerDirectives.inInterpreter() || CompilerDirectives.inCompilationRoot();
            GoLanguage language = getLanguage(GoLanguage.class);
            if (language == null) {
                if (polls) {
                    Safepoint.poll(this);
                }
                return null;
            }
            if (!counted && !polls) {
                return null;
            }
            GoThreadSlot slot = language.threadSlot();
            G g = counted ? G.of(slot) : null;
            if (polls) {
                Safepoint.poll(slot);
            }
            return g;
        }

        /**
         * Counts this call against {@code g}'s bound; the estimate to restore when it returns, or
         * -1 for an uncounted call (null). A deferring function counts, inlined or not: an
         * unwinding panic leaves the estimate high, and the frame that recovers it restores its
         * own.
         */
        final int countCall(G g) {
            if (g == null) {
                return -1;
            }
            int below = g.stackBytes;
            if (CompilerDirectives.injectBranchProbability(CompilerDirectives.SLOWPATH_PROBABILITY,
                    below >= SchedulerCore.GOROUTINE_STACK_BYTES)) {
                CompilerDirectives.transferToInterpreter();
                throw SchedulerCore.stackExhausted();
            }
            g.stackBytes = below + charge();
            return below;
        }

        private int charge() {
            return CompilerDirectives.inInterpreter() ? INTERPRETED_FRAMES * stackCost : stackCost;
        }

        /** The estimate while this call is the innermost one again (a panic caught here). */
        final void resumeCall(G g, int below) {
            if (below >= 0) {
                g.stackBytes = below + charge();
            }
        }

        static void popCall(G g, int below) {
            if (below >= 0) {
                g.stackBytes = below;
            }
        }

        @ExplodeLoop
        final void enter(VirtualFrame frame) {
            for (Stmt s : prologue) {
                s.executeVoid(frame);
            }
        }

        final void runBody(VirtualFrame frame) {
            body.executeVoid(frame);
        }

        final Object result(VirtualFrame frame) {
            return result == null ? null : result.executeGeneric(frame);
        }

        @Override
        public final String getName() {
            return positions.function;
        }

        @Override
        public final String getQualifiedName() {
            return positions.function;
        }

        /** The function's declaration line (tools; the root of a stack trace element). */
        @Override
        public final SourceSection getSourceSection() {
            return positions.section(0);
        }

        @Override
        public final boolean isInternal() {
            return positions.wrapper;
        }

        @Override
        public final String toString() {
            return positions.function;
        }
    }

    /**
     * A function's body: the {@code return} target, and the node a tool sees as the function
     * ({@code RootTag}, {@code RootBodyTag}; its section is the declaration's).
     */
    public static final class Body extends Stmt {
        @Child private Stmt body;

        Body(Stmt body) {
            this.body = body;
        }

        @Override
        public void executeVoid(VirtualFrame frame) {
            try {
                body.executeVoid(frame);
            } catch (Jump j) {
                if (j != Jump.RETURN) {
                    throw j;
                }
            }
        }

        @Override
        public boolean isInstrumentable() {
            return getSourceSection() != null;
        }

        @Override
        public boolean hasTag(Class<? extends Tag> tag) {
            return tag == StandardTags.RootTag.class || tag == StandardTags.RootBodyTag.class;
        }

        @Override
        public SourceSection getSourceSection() {
            return getRootNode() instanceof FuncRoot f ? f.getSourceSection() : null;
        }
    }

    /** Shared machinery of the two kinds of deferring function. */
    abstract static class DeferringRoot extends FuncRoot {
        final BranchProfile panicked = BranchProfile.create();

        DeferringRoot(GoLanguage language, FrameDescriptor descriptor, Positions positions, Stmt[] prologue,
                Stmt body, Expr result) {
            super(language, descriptor, positions, prologue, body, result);
        }

        /**
         * Runs one deferred call while the function exits; {@code cur} is what is unwinding it:
         * null (normal return), a {@link GoPanic} or a {@link Goexit}. Without either it is a
         * plain call. With a panic the goroutine state names the panic, and the call's argument
         * array carries it as a hidden trailing element (the recover token), which is what makes
         * {@code recover()} effective in exactly the function called here: any call that function
         * makes builds a fresh argument array without it. During a Goexit no panic is named, so
         * {@code recover()} returns nil (GG-0070). (The token is an element, not the array's
         * identity: compiled code with argument type speculation hands the callee a copy of the
         * argument array, so an identity test made recover() return nil once the deferred
         * function was compiled, BUG-0049.)
         * The result is what still unwinds the function afterwards: null once a panic is
         * recovered (or the Goexit that panic interrupted, which then resumes), a panic raised
         * by the call (chained to the one it ran for), or a Goexit called by it (gc: it aborts
         * the panic in flight).
         */
        final RuntimeException callDeferred(Dispatch site, Object target, Object[] args, RuntimeException cur,
                Object[] own) {
            boolean recoverThunk = target instanceof RootCallTarget t && t.getRootNode() instanceof RecoverThunkRoot;
            if (cur == null) {
                try {
                    invoke(site, target, recoverThunk ? deferredRecoverArgs(args, own) : args);
                    return null;
                } catch (GoPanic p) {
                    panicked.enter();
                    return p;
                } catch (Goexit e) {
                    panicked.enter();
                    return e;
                }
            }
            G g = G.current(this);
            GoPanic outer = g.panic;
            GoPanic running = cur instanceof GoPanic p ? p : null;
            g.panic = running;
            try {
                // A deferred recover() that this unwinding runs is not called by a deferred
                // function: it never gets the token (gc: "defer recover()" during a panic is a no-op).
                invoke(site, target, running == null || recoverThunk ? args : withRecoverToken(args, running));
                if (running != null && running.recovered) {
                    return running.resumeExit;
                }
                return cur;
            } catch (GoPanic p) {
                return raisedDuring(p, cur);
            } catch (Goexit e) {
                return e;
            } finally {
                g.panic = outer;
            }
        }

        /**
         * The arguments of a deferred {@code recover()} that runs at this function's normal exit:
         * it acts as called by this function (gc), so it recovers when this function is itself
         * the deferred call a panic runs (its own arguments carry that panic's token).
         */
        private Object[] deferredRecoverArgs(Object[] args, Object[] own) {
            GoPanic p = G.current(this).panic;
            return p != null && hasRecoverToken(own, p) ? withRecoverToken(args, p) : args;
        }

        private void invoke(Dispatch site, Object target, Object[] args) {
            if (target == null) {
                throw Panics.nilDeref(this);
            }
            site.execute((RootCallTarget) target, args);
        }

        /**
         * A panic raised by a deferred call that ran for {@code cur}: linked to the panic that
         * call was running for; raised during a Goexit, it remembers the Goexit, which resumes
         * if the panic is recovered (gc).
         */
        @TruffleBoundary
        private static GoPanic raisedDuring(GoPanic raised, RuntimeException cur) {
            if (cur instanceof Goexit e) {
                if (raised.resumeExit == null) {
                    raised.resumeExit = e;
                }
                return raised;
            }
            GoPanic running = (GoPanic) cur;
            if (raised.resumeExit == null) {
                raised.resumeExit = running.resumeExit;
            }
            if (raised != running) {
                GoPanic tail = raised;
                while (tail.link != null && tail.link != running) {
                    tail = tail.link;
                }
                tail.link = running;
            }
            return raised;
        }
    }

    /**
     * A function whose {@code defer} statements can run more than once or are too many to
     * open-code (in a loop, with {@code goto}, over the bit limit): its deferred calls are the
     * records of the goroutine's defer chain above the mark taken at entry (SPEC §3.5).
     */
    public static final class DeferRoot extends DeferringRoot {
        @Child private Dispatch site = CallsFactory.DispatchNodeGen.create();

        public DeferRoot(GoLanguage language, FrameDescriptor descriptor, Positions positions, Stmt[] prologue,
                Stmt body, Expr result) {
            super(language, descriptor, positions, prologue, body, result);
        }

        @Override
        public Object execute(VirtualFrame frame) {
            G g = pollEntry(true);
            int below = countCall(g);
            G.Defer mark = g.defers;
            RuntimeException cur = null;
            try {
                enter(frame);
                runBody(frame);
            } catch (GoPanic | Goexit p) {
                panicked.enter();
                cur = p;
                resumeCall(g, below);
            }
            // The chain is as long as the body made it: one poll per record, as an inlined
            // deferred callee does not poll at entry (§8.13).
            while (g.defers != mark) {
                Safepoint.poll(this);
                G.Defer d = g.defers;
                g.defers = d.next;
                if (d instanceof G.RangeDefers r) {
                    // The defers of a range-over-func body (RangeFunc), in their place.
                    while (r.list != null) {
                        Safepoint.poll(this);
                        G.Defer x = r.list;
                        r.list = x.next;
                        cur = callDeferred(site, x.target, x.args, cur, frame.getArguments());
                    }
                } else {
                    cur = callDeferred(site, d.target, d.args, cur, frame.getArguments());
                }
            }
            if (cur != null) {
                throw cur;
            }
            Object r = result(frame);
            popCall(g, below);
            return r;
        }
    }

    /**
     * A function with open-coded defers (truffle-design §4.5, amendment A8; gc's design since
     * Go 1.14): every {@code defer} statement runs at most once, so it stores its function and
     * arguments in frame slots of its own and sets its bit; the exit sequence tests the bits in
     * reverse order and calls through a per-site inline cache, so a deferred call to a known
     * function is a direct, inlinable call. The goroutine state is touched only while a panic
     * unwinds.
     */
    public static final class OpenDeferRoot extends DeferringRoot {
        private final int bitsSlot;
        @CompilerDirectives.CompilationFinal(dimensions = 1) private final int[] targetSlots;
        @CompilerDirectives.CompilationFinal(dimensions = 1) private final int[] argsSlots;
        @Children private final Dispatch[] sites;

        public OpenDeferRoot(GoLanguage language, FrameDescriptor descriptor, Positions positions, Stmt[] prologue,
                Stmt body, Expr result, int bitsSlot, int[] targetSlots, int[] argsSlots) {
            super(language, descriptor, positions, prologue, body, result);
            this.bitsSlot = bitsSlot;
            this.targetSlots = targetSlots;
            this.argsSlots = argsSlots;
            this.sites = new Dispatch[targetSlots.length];
            for (int i = 0; i < sites.length; i++) {
                sites[i] = CallsFactory.DispatchNodeGen.create();
            }
        }

        @Override
        public Object execute(VirtualFrame frame) {
            G g = pollEntry(true);
            int below = countCall(g);
            frame.setIntStatic(bitsSlot, 0);
            RuntimeException cur = null;
            try {
                enter(frame);
                runBody(frame);
            } catch (GoPanic | Goexit p) {
                panicked.enter();
                cur = p;
                resumeCall(g, below);
            }
            cur = runDefers(frame, cur);
            if (cur != null) {
                throw cur;
            }
            Object r = result(frame);
            popCall(g, below);
            return r;
        }

        @ExplodeLoop
        private RuntimeException runDefers(VirtualFrame frame, RuntimeException unwinding) {
            RuntimeException cur = unwinding;
            for (int i = sites.length - 1; i >= 0; i--) {
                int bits = frame.getIntStatic(bitsSlot);
                if ((bits & (1 << i)) != 0) {
                    frame.setIntStatic(bitsSlot, bits & ~(1 << i));
                    Object target = frame.getObjectStatic(targetSlots[i]);
                    Object[] args = (Object[]) frame.getObjectStatic(argsSlots[i]);
                    cur = callDeferred(sites[i], target, args, cur, frame.getArguments());
                }
            }
            return cur;
        }
    }

    /**
     * A generated wrapper (method value, method expression, embedded-interface forwarder,
     * deferred builtin): one expression. The forwarding wrappers are gc's {@code WRAPPER}
     * frames: invisible to {@code recover()} eligibility, which their call node passes on to
     * the method they forward to ({@link #passRecover}).
     */
    public static final class ThunkRoot extends RootNode {
        private final String name;
        @Child private Expr body;

        public ThunkRoot(GoLanguage language, FrameDescriptor descriptor, String name, Expr body) {
            super(language, descriptor);
            this.name = name;
            this.body = body;
        }

        @Override
        public Object execute(VirtualFrame frame) {
            return body.executeGeneric(frame);
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public boolean isInternal() {
            return true;
        }
    }

    /**
     * The function of {@code defer recover()} (and {@code go recover()}): {@code recover()}
     * itself, effective only when its argument array carries the running panic's token, which
     * {@link DeferringRoot#callDeferred} hands it only at its deferring function's normal exit,
     * and only when that function is itself a panic's deferred call (gc).
     */
    public static final class RecoverThunkRoot extends RootNode {
        private final String name;
        @Child private Recover recover = new Recover();

        public RecoverThunkRoot(GoLanguage language, String name) {
            super(language);
            this.name = name;
        }

        @Override
        public Object execute(VirtualFrame frame) {
            return recover.executeGeneric(frame);
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public boolean isInternal() {
            return true;
        }
    }

    // ---------------------------------------------------------------- calls

    /**
     * Stress mode of the splitting machinery: every static call site splits its callee at once,
     * so every function a program calls runs as a copy built by {@code cloneUninitialized} (the
     * m1 corpora under {@code -Dgraalgo.go.forceSplit=true} must still match gc).
     */
    static final boolean FORCE_SPLIT = Boolean.getBoolean("graalgo.go.forceSplit");

    /**
     * Whether {@code n} calls Go code where it stands — a static, func-value or interface call,
     * or a range-over-func loop — rather than through a child that does or after the statement
     * (a deferred or {@code go} call): what a loop strip charges {@link Ctl.Repeat#CALL_NODES}.
     */
    static boolean isGoCall(Node n) {
        return n instanceof Call || n instanceof CallClosure || n instanceof IfaceCall || n instanceof graalgo.go.nodes.RangeFunc;
    }

    /** A call of a statically known function or method: a direct call, target built lazily. */
    public static final class Call extends N.CallRef {
        private final Supplier<RootCallTarget> target;
        @Children private final Expr[] args;
        @Child private DirectCallNode call;
        private final boolean forward;

        public Call(Supplier<RootCallTarget> target, Expr[] args) {
            this(target, args, false);
        }

        /** {@code forward}: the body of a forwarding wrapper (see {@link ThunkRoot}). */
        public Call(Supplier<RootCallTarget> target, Expr[] args, boolean forward) {
            this.target = target;
            this.args = args;
            this.forward = forward;
        }

        @Override
        @ExplodeLoop
        public Object executeGeneric(VirtualFrame frame) {
            Object[] a = new Object[args.length + 1];
            for (int i = 0; i < args.length; i++) {
                a[i + 1] = args[i].executeGeneric(frame);
            }
            if (call == null) {
                CompilerDirectives.transferToInterpreterAndInvalidate();
                call = insert(DirectCallNode.create(target.get()));
                if (FORCE_SPLIT) {
                    call.cloneCallTarget();
                }
            }
            if (forward) {
                a = passRecover(this, frame, a);
            }
            return call.call(a);
        }
    }

    /** The func-value inline cache: target identity, limit 3, then an indirect call. */
    @ReportPolymorphism
    @GenerateInline(false)
    public abstract static class Dispatch extends GoNode {
        public abstract Object execute(RootCallTarget target, Object[] args);

        @Specialization(guards = "target == cached", limit = "3")
        static Object direct(RootCallTarget target, Object[] args,
                @Cached("target") RootCallTarget cached,
                @Cached("create(cached)") DirectCallNode call) {
            return call.call(args);
        }

        @Specialization(replaces = "direct")
        static Object indirect(RootCallTarget target, Object[] args, @Cached IndirectCallNode call) {
            return call.call(target, args);
        }
    }

    /** A call of a func value. */
    public static final class CallClosure extends N.CallRef {
        @Child private Expr fn;
        @Children private final Expr[] args;
        @Child private Dispatch dispatch = CallsFactory.DispatchNodeGen.create();
        private final BranchProfile nil = BranchProfile.create();

        public CallClosure(Expr fn, Expr[] args) {
            this.fn = fn;
            this.args = args;
        }

        @Override
        @ExplodeLoop
        public Object executeGeneric(VirtualFrame frame) {
            Closure c = (Closure) fn.executeGeneric(frame);
            Object[] a = new Object[args.length + 1];
            for (int i = 0; i < args.length; i++) {
                a[i + 1] = args[i].executeGeneric(frame);
            }
            if (c == null) {
                nil.enter();
                throw Panics.nilDeref(this);
            }
            a[0] = c.env();
            return dispatch.execute(c.target(), a);
        }
    }

    /**
     * Interface method dispatch, the central dynamic site (SPEC §3.3): an inline cache on the
     * dynamic type's identity whose entry holds the itab method (a PE constant: itabs are
     * immutable, no assumption) and a direct call; megamorphic sites load the method from the
     * type's itab by the site's constant method index and call indirectly.
     */
    @ReportPolymorphism
    @GenerateInline(false)
    public abstract static class IfaceDispatch extends GoNode {
        /**
         * The inline cache's entries (TruffleRuby's method dispatch keeps 8 too). A library's
         * interface call sites see the union of the program's types — sort.Interface,
         * io.Writer, hash.Hash, an interpreter's node types — and an entry is a type compare
         * and a direct call the inliner may inline, where the megamorphic call is an indirect
         * Truffle call (about 6 ns: performance.md §8.11). Past 8 types the site goes megamorphic.
         * {@code graalgo.go.ifaceCacheLimit} is the JIT guard's planted violation
         * (test/jit/run_pe_guard.sh: 7 entries must fail guardIface8).
         */
        static final int CACHE_LIMIT = Integer.getInteger("graalgo.go.ifaceCacheLimit", 8);

        final GoType iface;
        final int index;
        final int ifaceId;

        IfaceDispatch(GoType iface, int index) {
            this.iface = iface;
            this.index = index;
            this.ifaceId = iface.ifaceId();
        }

        public abstract Object execute(Iface recv, Object[] args);

        @Specialization(guards = "recv.type == cachedType", limit = "CACHE_LIMIT")
        static Object cached(Iface recv, Object[] args,
                @Bind Node node,
                @Cached("recv.type") GoType cachedType,
                @Cached("method(cachedType)") Method method,
                @Cached("copyShape(method)") int shape,
                @Cached("create(method.target())") DirectCallNode call) {
            if (shape == SHARE) {
                args[1] = recv.data;
            } else if (shape >= 0) {
                // A value receiver: the callee's private copy, with the counts constant so an
                // inlined callee's copy can be scalar-replaced (Flat.copyFixed).
                args[1] = ((Flat) recv.data).copyFixed(shape & 0x3FF, (shape >>> 10) & 0x3FF, shape >>> 20);
            } else {
                args[1] = Receivers.adapt(method, recv.data, node);
            }
            return call.call(args);
        }

        /**
         * For a {@link Method#COPY} entry whose region counts fit 10 bits each, the counts packed
         * as {@code nPrim | nRef << 10 | nByte << 20}; {@link #SHARE} when the callee only reads
         * its receiver ({@link FuncRoot#sharesReceiver}); -1 otherwise.
         */
        static final int SHARE = -2;

        static int copyShape(Method m) {
            if (m.mode != Method.COPY) {
                return -1;
            }
            if (FuncRoot.sharesReceiver(m)) {
                return SHARE;
            }
            GoType t = m.owner;
            int np = t.nPrim();
            int nr = t.nRef();
            int nb = t.nByte();
            return np < 1024 && nr < 1024 && nb < 1024 ? np | nr << 10 | nb << 20 : -1;
        }

        @Specialization(replaces = "cached")
        Object megamorphic(Iface recv, Object[] args, @Cached IndirectCallNode call) {
            Method m = method(recv.type);
            args[1] = FuncRoot.sharesReceiver(m) ? recv.data : Receivers.adapt(m, recv.data, this);
            return call.call(m.target(), args);
        }

        @NeverDefault
        Method method(GoType dyn) {
            Itab itab = dyn.itabFast(iface, ifaceId);
            return itab.methods()[index];
        }
    }

    /** {@code recv.M(args)} on an interface value. */
    public static final class IfaceCall extends N.CallRef {
        @Child private Expr recv;
        @Children private final Expr[] args;
        @Child private IfaceDispatch dispatch;
        private final BranchProfile nil = BranchProfile.create();
        private final boolean forward;

        public IfaceCall(Expr recv, GoType iface, int index, Expr[] args) {
            this(recv, iface, index, args, false);
        }

        /** {@code forward}: the body of a forwarding wrapper (see {@link ThunkRoot}). */
        public IfaceCall(Expr recv, GoType iface, int index, Expr[] args, boolean forward) {
            this.recv = recv;
            this.args = args;
            this.dispatch = CallsFactory.IfaceDispatchNodeGen.create(iface, index);
            this.forward = forward;
        }

        @Override
        @ExplodeLoop
        public Object executeGeneric(VirtualFrame frame) {
            Iface r = (Iface) recv.executeGeneric(frame);
            Object[] a = new Object[args.length + 2];
            for (int i = 0; i < args.length; i++) {
                a[i + 2] = args[i].executeGeneric(frame);
            }
            if (r == null) {
                nil.enter();
                throw Panics.nilDeref(this);
            }
            if (forward) {
                a = passRecover(this, frame, a);
            }
            return dispatch.execute(r, a);
        }
    }

    /** The receiver a method-set entry's function expects, from a value of the dynamic type. */
    public static final class Adapt extends Ref {
        private final Method method;
        @Child private Expr recv;

        public Adapt(Method method, Expr recv) {
            this.method = method;
            this.recv = recv;
        }

        @Override
        public Object executeGeneric(VirtualFrame frame) {
            return Receivers.adapt(method, recv.executeGeneric(frame), this);
        }
    }

    /**
     * A forwarding wrapper's call: when the wrapper's own frame is the one {@code recover()} is
     * effective in (it was called directly by the deferred-call runner), the forwarded call's
     * argument array {@code a} inherits that eligibility, as gc skips {@code WRAPPER} frames.
     * The runner restores the goroutine state when the deferred call returns.
     */
    static Object[] passRecover(Node n, VirtualFrame frame, Object[] a) {
        GoPanic p = G.current(n).panic;
        return p != null && hasRecoverToken(frame.getArguments(), p) ? withRecoverToken(a, p) : a;
    }

    /** {@code args} plus the recover token {@code p} as a trailing element (see callDeferred). */
    static Object[] withRecoverToken(Object[] args, GoPanic p) {
        Object[] a = new Object[args.length + 1];
        for (int i = 0; i < args.length; i++) {
            a[i] = args[i];
        }
        a[args.length] = p;
        return a;
    }

    /** Whether a frame's argument array carries the recover token of the panic {@code p}. */
    static boolean hasRecoverToken(Object[] args, GoPanic p) {
        return args.length > 0 && args[args.length - 1] == p;
    }

    /** Several results as the call boundary's tuple. */
    public static final class Tuple extends Ref {
        @Children private final Expr[] elems;

        public Tuple(Expr[] elems) {
            this.elems = elems;
        }

        @Override
        @ExplodeLoop
        public Object executeGeneric(VirtualFrame frame) {
            Object[] t = new Object[elems.length];
            for (int i = 0; i < elems.length; i++) {
                t[i] = elems[i].executeGeneric(frame);
            }
            return t;
        }
    }

    public static final class TupleGet extends Ref {
        @Child private Expr tuple;
        private final int index;

        public TupleGet(Expr tuple, int index) {
            this.tuple = tuple;
            this.index = index;
        }

        @Override
        public Object executeGeneric(VirtualFrame frame) {
            return ((Object[]) tuple.executeGeneric(frame))[index];
        }
    }

    // ---------------------------------------------------------------- closures

    /**
     * A function literal: the func value {@code {target, env}} (SPEC §3.4) with the {@link Env}
     * layout of its capture count: the boxes of the captured variables are read from this
     * frame's slots now, so a per-iteration loop variable is captured per iteration. A literal
     * without captures is one constant func value (gc's static closure): func values are not
     * comparable, so no program can tell two evaluations apart.
     */
    public static final class MakeClosure extends Ref {
        private final Supplier<RootCallTarget> target;
        @CompilerDirectives.CompilationFinal(dimensions = 1) private final int[] slots;
        @CompilerDirectives.CompilationFinal private RootCallTarget resolved;
        @CompilerDirectives.CompilationFinal private Closure constant;

        public MakeClosure(Supplier<RootCallTarget> target, int[] slots) {
            this.target = target;
            this.slots = slots;
        }

        @Override
        @ExplodeLoop
        public Object executeGeneric(VirtualFrame frame) {
            if (resolved == null) {
                CompilerDirectives.transferToInterpreterAndInvalidate();
                resolved = target.get();
                if (slots.length == 0) {
                    constant = new Closure(resolved, null);
                }
            }
            switch (slots.length) {
                case 0:
                    return constant;
                case 1:
                    return new Closure(resolved, frame.getObjectStatic(slots[0]));
                default:
                    Object[] env = Env.create(slots.length);
                    for (int i = 0; i < slots.length; i++) {
                        Env.set(env, i, frame.getObjectStatic(slots[i]));
                    }
                    return new Closure(resolved, env);
            }
        }
    }

    /** A top-level function or instantiation as a func value; resolved on first evaluation. */
    public static final class FuncConst extends Ref {
        private final Supplier<Closure> closure;
        @CompilerDirectives.CompilationFinal private Closure resolved;

        public FuncConst(Supplier<Closure> closure) {
            this.closure = closure;
        }

        @Override
        public Object executeGeneric(VirtualFrame frame) {
            if (resolved == null) {
                CompilerDirectives.transferToInterpreterAndInvalidate();
                resolved = closure.get();
            }
            return resolved;
        }
    }

    /** A bound value (method value receiver) as a closure over a one-value {@link Env}. */
    public static final class Bind1 extends Ref {
        private final RootCallTarget target;
        @Child private Expr value;
        private final boolean nilCheck;

        public Bind1(RootCallTarget target, Expr value, boolean nilCheck) {
            this.target = target;
            this.value = value;
            this.nilCheck = nilCheck;
        }

        @Override
        public Object executeGeneric(VirtualFrame frame) {
            Object v = value.executeGeneric(frame);
            if (nilCheck && v == null) {
                throw Panics.nilDeref(this);
            }
            return new Closure(target, v);
        }
    }

    /** Value {@code index} of the running closure's {@link Env} of {@code size} values. */
    public static final class EnvRead extends Ref {
        private final int index;
        private final int size;

        public EnvRead(int index, int size) {
            this.index = index;
            this.size = size;
        }

        @Override
        public Object executeGeneric(VirtualFrame frame) {
            return Env.get(frame.getArguments()[0], index, size);
        }
    }

    // ---------------------------------------------------------------- defer, go, panic, recover

    /**
     * Evaluates the function and arguments of a {@code defer} or {@code go} call now: the
     * argument array (calling-convention form) is the result, the call target (null: a nil func
     * value) goes to the frame slot {@link #targetSlot} — for an open-coded defer the site's own
     * slot — so preparing allocates nothing but the argument array.
     */
    public abstract static class Prepared extends GoNode {
        final int targetSlot;

        Prepared(int targetSlot) {
            this.targetSlot = targetSlot;
        }

        public abstract Object[] prepare(VirtualFrame frame);
    }

    /** A statically known callee: its target is resolved once and is a PE constant. */
    public static final class PrepStatic extends Prepared {
        private final Supplier<RootCallTarget> target;
        @Children private final Expr[] args;
        @CompilerDirectives.CompilationFinal private RootCallTarget resolved;

        public PrepStatic(int targetSlot, Supplier<RootCallTarget> target, Expr[] args) {
            super(targetSlot);
            this.target = target;
            this.args = args;
        }

        @Override
        @ExplodeLoop
        public Object[] prepare(VirtualFrame frame) {
            Object[] a = new Object[args.length + 1];
            for (int i = 0; i < args.length; i++) {
                a[i + 1] = args[i].executeGeneric(frame);
            }
            if (resolved == null) {
                CompilerDirectives.transferToInterpreterAndInvalidate();
                resolved = target.get();
            }
            frame.setObjectStatic(targetSlot, resolved);
            return a;
        }
    }

    public static final class PrepClosure extends Prepared {
        @Child private Expr fn;
        @Children private final Expr[] args;

        public PrepClosure(int targetSlot, Expr fn, Expr[] args) {
            super(targetSlot);
            this.fn = fn;
            this.args = args;
        }

        @Override
        @ExplodeLoop
        public Object[] prepare(VirtualFrame frame) {
            Closure c = (Closure) fn.executeGeneric(frame);
            Object[] a = new Object[args.length + 1];
            for (int i = 0; i < args.length; i++) {
                a[i + 1] = args[i].executeGeneric(frame);
            }
            if (c == null) {
                frame.setObjectStatic(targetSlot, null);
                return a;
            }
            a[0] = c.env();
            frame.setObjectStatic(targetSlot, c.target());
            return a;
        }
    }

    /** An interface method call resolved when the statement runs, so the record is direct. */
    public static final class PrepIface extends Prepared {
        @Child private Expr recv;
        @Children private final Expr[] args;
        private final GoType iface;
        private final int index;

        public PrepIface(int targetSlot, Expr recv, GoType iface, int index, Expr[] args) {
            super(targetSlot);
            this.recv = recv;
            this.iface = iface;
            this.index = index;
            this.args = args;
        }

        @Override
        @ExplodeLoop
        public Object[] prepare(VirtualFrame frame) {
            Iface r = (Iface) recv.executeGeneric(frame);
            Object[] a = new Object[args.length + 2];
            for (int i = 0; i < args.length; i++) {
                a[i + 2] = args[i].executeGeneric(frame);
            }
            if (r == null) {
                throw Panics.nilDeref(this);
            }
            Method m = method(r.type);
            a[1] = Receivers.adapt(m, r.data, this);
            frame.setObjectStatic(targetSlot, m.target());
            return a;
        }

        @TruffleBoundary
        private Method method(GoType dyn) {
            return dyn.itab(iface).methods()[index];
        }
    }

    /** {@code defer} in a function that is not open-coded: a record on the goroutine's defer chain. */
    public static final class Defer extends Stmt {
        @Child private Prepared call;

        public Defer(Prepared call) {
            this.call = call;
        }

        @Override
        public void executeVoid(VirtualFrame frame) {
            Object[] a = call.prepare(frame);
            G g = G.current(this);
            g.defers = new G.Defer(frame.getObjectStatic(call.targetSlot), a, g.defers);
        }
    }

    /**
     * An open-coded {@code defer}: the function into the site's target slot (by the prepared
     * call itself), the arguments into its argument slot, its bit set. No allocation beyond the
     * argument array, no access to the goroutine state (GG-0071).
     */
    public static final class OpenDefer extends Stmt {
        @Child private Prepared call;
        private final int bit;
        private final int bitsSlot;
        private final int argsSlot;

        public OpenDefer(Prepared call, int bit, int bitsSlot, int argsSlot) {
            this.call = call;
            this.bit = bit;
            this.bitsSlot = bitsSlot;
            this.argsSlot = argsSlot;
        }

        @Override
        public void executeVoid(VirtualFrame frame) {
            frame.setObjectStatic(argsSlot, call.prepare(frame));
            frame.setIntStatic(bitsSlot, frame.getIntStatic(bitsSlot) | (1 << bit));
        }
    }

    /** {@code go}: starts a goroutine on the scheduler. */
    public static final class Go extends Stmt {
        @Child private Prepared call;

        public Go(Prepared call) {
            this.call = call;
        }

        @Override
        public void executeVoid(VirtualFrame frame) {
            Object[] a = call.prepare(frame);
            Object target = frame.getObjectStatic(call.targetSlot);
            if (target == null) {
                throw Panics.plain(this, "go of nil func value");
            }
            GoProcess.get(this).go((RootCallTarget) target, a);
        }
    }

    public static final class Panic extends Stmt {
        @Child private Expr value;

        public Panic(Expr value) {
            this.value = value;
        }

        @Override
        public void executeVoid(VirtualFrame frame) {
            throw Panics.user(this, value.executeGeneric(frame));
        }
    }

    /**
     * {@code recover()}: effective only in the function the deferring function called directly
     * for the panic being unwound — the frame whose argument array is the defer record's.
     */
    public static final class Recover extends Ref {
        @Override
        public Object executeGeneric(VirtualFrame frame) {
            GoPanic p = G.current(this).panic;
            if (p != null && !p.recovered && hasRecoverToken(frame.getArguments(), p)) {
                p.recovered = true;
                return p.value;
            }
            return null;
        }
    }
}

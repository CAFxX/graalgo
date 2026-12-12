package graalgo.go.build;

import com.oracle.truffle.api.RootCallTarget;
import com.oracle.truffle.api.frame.FrameDescriptor;
import com.oracle.truffle.api.frame.FrameSlotKind;
import graalgo.gir.Gir;
import graalgo.gir.GirLocals;
import graalgo.go.loader.FunctionUnit;
import graalgo.go.loader.PackageUnit;
import graalgo.go.loader.TypeEnv;
import graalgo.go.nodes.Arith;
import graalgo.go.nodes.ArithFactory;
import graalgo.go.nodes.Calls;
import graalgo.go.nodes.Chans;
import graalgo.go.nodes.Ctl;
import graalgo.go.nodes.Data;
import graalgo.go.nodes.Ifaces;
import graalgo.go.nodes.Mem;
import graalgo.go.nodes.Mem.Loc;
import graalgo.go.nodes.N;
import graalgo.go.nodes.N.Bool;
import graalgo.go.nodes.N.Expr;
import graalgo.go.nodes.N.F64;
import graalgo.go.nodes.N.I64;
import graalgo.go.nodes.N.Jump;
import graalgo.go.nodes.N.Ref;
import graalgo.go.nodes.N.Stmt;
import graalgo.go.nodes.Unsafes;
import graalgo.go.runtime.Positions;
import graalgo.go.types.GoType;
import graalgo.go.types.GoType.Field;
import graalgo.go.types.Method;
import graalgo.go.values.Complex;
import graalgo.go.values.Slice;
import graalgo.go.values.Str;
import graalgo.language.GoLanguage;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

/**
 * Builds the Truffle tree of one function instantiation from its decoded GIR body
 * (toolexec-design §4.3, truffle-design §4.2): the factory, not the nodes, selects every
 * operation from the static Go type — carrier, signedness, width, element layout, pointer or
 * value receiver — and resolves locals to frame slots, struct fields to slot offsets, jumps to
 * their target statements and callees to function units. Because a generic body is built once
 * per type environment (D6), all of these decisions are taken on instantiated types.
 *
 * <p>Value semantics: a struct or array expression may yield an object owned by a variable;
 * wherever the value is stored into something that outlives the expression (a variable, an
 * argument, an interface, a channel, a map key) the factory inserts a copy unless the
 * expression is known to yield a fresh object ({@link #fresh}).
 *
 * <p>Evaluation order is gc's where the Go spec leaves it open (cmd/compile's order pass,
 * walk/order.go): within a statement the operations gc copies to a temporary — calls,
 * receives, {@code append}, {@code copy}, {@code len}/{@code cap}, slice expressions,
 * conversions of a string to a slice, type assertions to a non-pointer type, and a
 * {@code &&}/{@code ||} whose right operand contains one — are evaluated first, in lexical
 * order ({@link #hoist}); every other operand (a variable, field, element or pointer load,
 * arithmetic, {@code string(b)}, a map index) is read afterwards, when the statement itself
 * executes. So {@code a, b := x, f()} and {@code println(x, f())} see the {@code x} that
 * {@code f} left. A statement without a side-effecting operation needs none of this and is
 * built as written. An assignment evaluates the operands of its targets into temporaries, then
 * the right-hand sides, then stores (Go spec, "Order of evaluation").
 */
public final class NodeFactory {
    /** Thrown for a construct this lane does not build yet; surfaces as an internal error. */
    public static final class Unsupported extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Unsupported(String what) {
            super("graalgo: not supported by the new node package yet: " + what);
        }
    }

    /** A {@code break}/{@code continue} target under construction. */
    private static final class Target {
        final int label;
        final boolean loop;
        Jump brk;
        Jump cont;

        Target(int label, boolean loop) {
            this.label = label;
            this.loop = loop;
        }
    }

    /** Builds the location node for a path with trailing constant offsets. */
    private interface LocMk {
        Loc make(int p, int r, int b);
    }

    /** An assignable operand. */
    private abstract static class LV {
        abstract Expr load();

        abstract Stmt store(Expr value);
    }

    private final FunctionUnit.Instance inst;
    private final PackageUnit pkg;
    private final TypeEnv env;
    private final GoLanguage lang;
    private final Gir.Sections sec;
    private final Gir.FuncBody body;
    private final String name;
    /** The function's positions (shared with its split copies and range-over-func bodies). */
    private final Positions positions;
    private final FrameDescriptor.Builder fdb = FrameDescriptor.newBuilder();
    private final int[] slots;
    private final GoType[] ltypes;
    private final boolean[] boxed;
    /**
     * The operations of the statement being built that gc evaluates ahead of it, as writes of
     * temporaries in lexical order; null while no ordering is needed (the statement has no
     * side-effecting operation, or is a compound statement, whose expressions are ordered in
     * place by {@link #inPlace}).
     */
    private List<Stmt> hoist;
    /** Side-effecting operations of the statement that start lexically after the build position. */
    private int impureAhead;
    /** The expression that may stay in place although gc would copy it: nothing follows it. */
    private Gir.Expr exempt;
    /** The reference temporaries the statement being built allocated ({@link #temp}). */
    private List<Integer> stmtTemps;
    /** The frame's scratch slots for the offsets of dynamic locations; null until needed. */
    private Mem.Aux aux;
    private final ArrayDeque<Target> targets = new ArrayDeque<>();
    private int pendingLabel = -1;
    private final Jump[] gotoJumps;
    /**
     * The next {@link #block} is a GIR {@code Block} statement, which need not be a scope (a
     * {@code var ( ... )} group, a switch header's init and tag temporary): no clearing inside
     * it; its locals are cleared by the enclosing list ({@link #deadAfter}).
     */
    private boolean notScope;
    private boolean hasDefer;
    /** Defers are open-coded: each site has a bit and two slots (function, arguments). */
    private boolean openDefers;
    private int deferBits = -1;
    private final List<int[]> deferSites = new ArrayList<>();
    /**
     * The open-coding limit L of GG-0071: a function with at most this many {@code defer}
     * statements, none of which can run twice, is open-coded (gc's maxOpenDefers is also 8).
     * Pinned by test/m1a/defer_path.sh at L and L+1.
     */
    public static final int MAX_OPEN_DEFERS = 8;
    /**
     * Test hooks of GG-0071's verification plan, read once: {@code graalgo.go.traceDeferPath}
     * prints which path each deferring function takes when its tree is built
     * ({@link DeferPathTrace}); {@code graalgo.go.forceDeferChain}
     * puts every deferring function on the chain, to show the choice is unobservable.
     */
    private static final boolean FORCE_DEFER_CHAIN = Boolean.getBoolean("graalgo.go.forceDeferChain");
    /**
     * {@code graalgo.go.keepDeadSlots}: no dead-slot clearing (locals: {@link #deadAfter};
     * statement temporaries: {@link #temp}; per-iteration range variables:
     * {@link #iterationRefs}), to measure what it costs and to show it is unobservable.
     */
    private static final boolean KEEP_DEAD_SLOTS = Boolean.getBoolean("graalgo.go.keepDeadSlots");
    /**
     * {@code graalgo.go.noWideLoads}: no load combining ({@link #wideLoad}), to measure it and to
     * plant the regression test/jit/run_pe_guard.sh must catch.
     */
    private static final boolean NO_WIDE_LOADS = Boolean.getBoolean("graalgo.go.noWideLoads");
    private boolean inThunk;
    /** Nesting depth of range-over-func bodies being built (their defers and recover differ). */
    private int rangeFuncDepth;
    /** The frame slot of the running range-over-func loop's defer record; -1 until needed. */
    private int rangeDeferSlot = -1;
    /**
     * The body is a generated forwarding literal (GIR {@code FuncLit.wrapper}, gc's WRAPPER):
     * its calls pass {@code recover()} eligibility on ({@link Calls#passRecover}).
     */
    private boolean wrapper;
    /** Building a split copy ({@link #rebuild}): the function was reported when first built. */
    private boolean split;
    private int litCount;
    /** gc names a range-over-func body {@code f-rangeN}, numbered apart from literals. */
    private int rangeCount;

    private NodeFactory(FunctionUnit.Instance inst, Gir.FuncBody body, Positions positions) {
        this.inst = inst;
        this.pkg = inst.unit().pkg;
        this.env = inst.env;
        this.lang = pkg.program.language;
        this.sec = pkg.sections();
        this.body = body;
        this.positions = positions;
        this.name = positions.function;
        int n = body.locals().length;
        this.slots = new int[n];
        this.ltypes = new GoType[n];
        this.boxed = new boolean[n];
        for (int i = 0; i < n; i++) {
            ltypes[i] = pkg.type(body.locals()[i].type(), env);
        }
        pointerLocals();
        for (int i = 0; i < n; i++) {
            Gir.Local l = body.locals()[i];
            GoType t = ltypes[i];
            boolean escapes = (l.flags() & (8 | 16)) != 0;
            boxed[i] = escapes && t.carrier() != GoType.C_FLAT;
            slots[i] = fdb.addSlot(FrameSlotKind.Static, pkg.str(l.name()), null);
        }
        this.gotoJumps = new Jump[body.labels().length];
        int[] defers = new int[1];
        boolean[] repeatable = new boolean[1];
        walk(body.body(), s -> {
            if (s instanceof Gir.Stmt.Defer) {
                hasDefer = true;
                defers[0]++;
            } else if (s instanceof Gir.Stmt.Branch b && b.tok() == Gir.BranchTok.GOTO) {
                gotoJumps[b.label()] = new Jump();
                repeatable[0] = true;
            } else if (s instanceof Gir.Stmt.For f) {
                walk(f.body(), inner -> repeatable[0] |= inner instanceof Gir.Stmt.Defer);
                walk(f.post(), inner -> repeatable[0] |= inner instanceof Gir.Stmt.Defer);
            } else if (s instanceof Gir.Stmt.Range r) {
                walk(r.body(), inner -> repeatable[0] |= inner instanceof Gir.Stmt.Defer);
            }
        });
        // gc's rule: open-code only when no defer statement can execute twice.
        this.openDefers = hasDefer && !repeatable[0] && defers[0] <= MAX_OPEN_DEFERS && !FORCE_DEFER_CHAIN;
        if (openDefers) {
            deferBits = fdb.addSlot(FrameSlotKind.Static, null, null);
        }
    }

    /** The defining conversions {@code uintptr(p)} of pointer locals ({@link #pointerLocals}). */
    private final Set<Gir.Expr> ptrDefs = Collections.newSetFromMap(new IdentityHashMap<>());
    /** The conversions back to {@code unsafe.Pointer} of pointer locals. */
    private final Set<Gir.Expr> ptrUses = Collections.newSetFromMap(new IdentityHashMap<>());

    /**
     * Integer locals that only ever carry a pointer: every definition is {@code x :=
     * uintptr(p)} ({@code p} an {@code unsafe.Pointer}) and every use is {@code
     * unsafe.Pointer(x)}, {@code unsafe.Pointer(x ^ 0)} (or {@code | 0}, {@code + 0},
     * {@code - 0}) — {@code internal/abi.NoEscape}'s shape, behind every {@code strings.Builder}
     * and much of {@code reflect}. Such a local holds the pointer itself (its type becomes
     * {@code p}'s): the integer is never observed, and the round trip through the handle table
     * (a weak range per referent, a floor lookup back) was a tenth of a template render. The
     * local must not escape (no closure, no address) and not be a parameter or result.
     */
    private void pointerLocals() {
        Gir.Local[] ls = body.locals();
        boolean[] cand = new boolean[ls.length];
        boolean any = false;
        for (int i = 0; i < ls.length; i++) {
            GoType t = ltypes[i];
            cand[i] = t.isInteger() && t.bits() == 64 && (ls[i].flags() & (8 | 16)) == 0;
            any |= cand[i];
        }
        if (!any) {
            return;
        }
        for (int p : body.params()) {
            cand[p] = false;
        }
        for (int r : body.results()) {
            cand[r] = false;
        }
        if (body.recv() >= 0) {
            cand[body.recv()] = false;
        }
        int[] total = new int[ls.length];
        int[] seen = new int[ls.length];
        GoType[] ptype = new GoType[ls.length];
        List<Gir.Expr> uses = new ArrayList<>();
        visitGir(body.body(), o -> {
            switch (o) {
                case Gir.Expr.Local l -> total[l.local()]++;
                case Gir.Stmt.Var v -> {
                    for (int x : v.locals()) {
                        cand[x] = false; // a var declaration: zero or any value
                    }
                }
                case Gir.Stmt.Define d -> {
                    if (d.lhs().length == 1 && d.rhs().length == 1 && d.lhs()[0] instanceof Gir.Expr.Local l
                            && contains(d.fresh(), l.local()) && d.rhs()[0] instanceof Gir.Expr.Convert c
                            && ty(c.x()).u().kind == GoType.UNSAFE_POINTER) {
                        seen[l.local()]++;
                        ptype[l.local()] = ty(c.x());
                    }
                }
                case Gir.Expr.Convert c -> {
                    if (ty(c.type()).u().kind == GoType.UNSAFE_POINTER) {
                        Gir.Expr x = c.x();
                        if (x instanceof Gir.Expr.Binary b && (b.op() == Gir.BinOp.XOR || b.op() == Gir.BinOp.OR
                                || b.op() == Gir.BinOp.ADD || b.op() == Gir.BinOp.SUB) && b.y() instanceof Gir.Expr.Const k
                                && k.value().kind() == Gir.ConstKind.INT && pkg.str(k.value().text()).equals("0")) {
                            x = b.x();
                        }
                        if (x instanceof Gir.Expr.Local l) {
                            seen[l.local()]++;
                            uses.add(c);
                        }
                    }
                }
                default -> {
                }
            }
        });
        boolean[] ok = new boolean[ls.length];
        for (int i = 0; i < ls.length; i++) {
            ok[i] = cand[i] && ptype[i] != null && seen[i] == total[i];
            if (ok[i]) {
                ltypes[i] = ptype[i];
            }
        }
        visitGir(body.body(), o -> {
            if (o instanceof Gir.Stmt.Define d && d.lhs().length == 1 && d.lhs()[0] instanceof Gir.Expr.Local l
                    && ok[l.local()]) {
                ptrDefs.add(d.rhs()[0]);
            }
        });
        for (Gir.Expr u : uses) {
            Gir.Expr x = ((Gir.Expr.Convert) u).x();
            if (x instanceof Gir.Expr.Binary b) {
                x = b.x();
            }
            if (ok[((Gir.Expr.Local) x).local()]) {
                ptrUses.add(u);
            }
        }
    }

    /** The call target of a function instantiation (called once per instance). */
    public static RootCallTarget buildFunction(FunctionUnit.Instance inst) {
        FunctionUnit u = inst.unit();
        PackageUnit p = u.pkg;
        Gir.FuncBody b = p.gir.body(u.index);
        String file = p.str(u.func.file());
        int line = (int) u.func.line();
        Positions ps = new Positions(u.traceName(), false, b.recv() < 0 && b.params().length == 0,
                neverInlined(b), () -> decode(p, b, p.source(file), line));
        return new NodeFactory(inst, b, ps).buildRoot(0).getCallTarget();
    }

    /**
     * The position table of {@code b} (GIR {@code FuncBody.positions}: line deltas from the
     * previous entry, the file "" for the body's own), with the declaration at {@code declSource}:
     * {@code declLine}. Called once per function, on the first section or pc a tool asks for.
     */
    static Positions.Table decode(PackageUnit p, Gir.FuncBody b, com.oracle.truffle.api.source.Source declSource,
            int declLine) {
        Gir.Pos[] ps = b.positions();
        com.oracle.truffle.api.source.Source own = p.source(p.str(b.file()));
        com.oracle.truffle.api.source.Source[] sources = new com.oracle.truffle.api.source.Source[ps.length];
        int[] lines = new int[ps.length];
        int[] cols = new int[ps.length];
        int[] lens = new int[ps.length];
        int line = 0;
        for (int i = 0; i < ps.length; i++) {
            Gir.Pos q = ps[i];
            line += (int) q.line();
            String f = p.str(q.file());
            sources[i] = f.isEmpty() ? own : p.source(f);
            lines[i] = line;
            cols[i] = (int) q.col();
            lens[i] = (int) q.len();
        }
        return new Positions.Table(declSource != null ? declSource : own, declLine, sources, lines, cols, lens);
    }

    /**
     * The root of a function body built by a fresh factory: what {@link Calls.FuncRoot}'s
     * {@code cloneUninitialized} returns for Truffle splitting (truffle-design §4.7: the body is
     * decoded again from GIR, so a split copy starts with fresh inline caches).
     */
    private static Calls.FuncRoot rebuild(FunctionUnit.Instance inst, Gir.FuncBody body, Positions name,
            boolean wrapper, int captures, boolean split) {
        NodeFactory f = new NodeFactory(inst, body, name);
        f.wrapper = wrapper;
        f.split = split;
        return f.buildRoot(captures);
    }

    /**
     * The target of a method promoted from an embedded interface: called with the embedded
     * interface value as receiver, it forwards the remaining arguments to that value's method.
     */
    public static RootCallTarget ifaceForwarder(GoLanguage lang, GoType iface, String key) {
        int index = methodIndex(iface, key);
        int params = iface.u().imethods[index].sig.params.length;
        Expr call = new Calls.IfaceCall(new N.Arg(1), iface, index, argNodes(2, params), true);
        return new Calls.ThunkRoot(lang, FrameDescriptor.newBuilder().build(), iface.str() + "." + key, call)
                .getCallTarget();
    }

    private Calls.FuncRoot buildRoot(int captures) {
        List<Stmt> pro = new ArrayList<>();
        for (int i = 0; i < captures; i++) {
            pro.add(new N.WriteRef(slots[i], new Calls.EnvRead(i, captures)));
        }
        int k = 1;
        if (body.recv() >= 0) {
            pro.add(param(body.recv(), k++));
        }
        for (int p : body.params()) {
            pro.add(param(p, k++));
        }
        for (int r : body.results()) {
            pro.add(declare(r, null));
        }
        Stmt b = block(body.body());
        Expr result = null;
        int[] rs = body.results();
        if (rs.length == 1) {
            result = resultRead(rs[0]);
        } else if (rs.length > 1) {
            Expr[] elems = new Expr[rs.length];
            for (int i = 0; i < rs.length; i++) {
                elems[i] = resultRead(rs[i]);
            }
            result = new Calls.Tuple(elems);
        }
        Stmt[] prologue = pro.toArray(new Stmt[0]);
        FrameDescriptor fd = fdb.build();
        Calls.FuncRoot root;
        if (DeferPathTrace.ENABLED && hasDefer && !split) {
            DeferPathTrace.report(name, openDefers);
        }
        if (openDefers) {
            int[] targetSlots = new int[deferSites.size()];
            int[] argsSlots = new int[deferSites.size()];
            for (int i = 0; i < targetSlots.length; i++) {
                targetSlots[i] = deferSites.get(i)[0];
                argsSlots[i] = deferSites.get(i)[1];
            }
            root = new Calls.OpenDeferRoot(lang, fd, positions, prologue, b, result, deferBits, targetSlots, argsSlots);
        } else if (hasDefer) {
            root = new Calls.DeferRoot(lang, fd, positions, prologue, b, result);
        } else {
            root = new Calls.FuncRoot(lang, fd, positions, prologue, b, result);
        }
        FunctionUnit.Instance i = inst;
        Gir.FuncBody gb = body;
        Positions n = positions;
        boolean w = wrapper;
        root.setRebuild(() -> rebuild(i, gb, n, w, captures, true));
        root.setReadOnlyReceiver(readOnlyReceiver());
        Gir.Stmt[] top = body.body();
        if (top.length > 0 && top[top.length - 1] instanceof Gir.Stmt.Return r) {
            root.setExitPos(r.pos());
        }
        return root;
    }

    /**
     * A struct or array value receiver the body only reads: not escaping (address taken,
     * captured), never on the left of an assignment, increment or range clause, never
     * addressed, sliced or used as a method receiver (an implicit {@code &}). Such a callee can
     * share an interface's data word — immutable in Go — instead of a private copy.
     */
    private boolean readOnlyReceiver() {
        int r = body.recv();
        if (r < 0 || ltypes[r].carrier() != GoType.C_FLAT || (body.locals()[r].flags() & (8 | 16)) != 0) {
            return false;
        }
        boolean[] bad = new boolean[1];
        for (Gir.Stmt st : body.body()) {
            visitGir(st, o -> {
                switch (o) {
                    case Gir.Stmt.Assign a -> bad[0] |= mentions(a.lhs(), r);
                    case Gir.Stmt.Define d -> bad[0] |= mentions(d.lhs(), r);
                    case Gir.Stmt.IncDec x -> bad[0] |= mentions(x.x(), r);
                    case Gir.Stmt.Range x -> bad[0] |= mentions(x.key(), r) || mentions(x.value(), r);
                    case Gir.Expr.Addr x -> bad[0] |= mentions(x, r);
                    case Gir.Expr.Slice x -> bad[0] |= mentions(x, r);
                    case Gir.Expr.MethodCall x -> bad[0] |= mentions(x.recv(), r);
                    case Gir.Expr.MethodVal x -> bad[0] |= mentions(x.recv(), r);
                    default -> {
                    }
                }
            });
        }
        return !bad[0];
    }

    private static boolean mentions(Object e, int local) {
        boolean[] found = new boolean[1];
        visitGir(e, o -> found[0] |= o instanceof Gir.Expr.Local l && l.local() == local);
        return found[0];
    }

    /**
     * The accessors of a GIR record class's components that can hold records (neither primitive
     * nor a string), resolved once per class. {@code Class.getRecordComponents} makes new accessor
     * {@code Method}s on every call, and each new one's first {@code invoke} makes a method handle
     * that the launchers' {@code CUSTOMIZE_THRESHOLD=-1} customizes at once: a class spun per
     * component visited, ~2,300 per warm program start (BUG-0392).
     */
    private static final ClassValue<java.lang.reflect.Method[]> GIR_CHILDREN = new ClassValue<>() {
        @Override
        protected java.lang.reflect.Method[] computeValue(Class<?> type) {
            return Arrays.stream(type.getRecordComponents())
                    .filter(c -> !c.getType().isPrimitive() && c.getType() != String.class)
                    .map(java.lang.reflect.RecordComponent::getAccessor)
                    .toArray(java.lang.reflect.Method[]::new);
        }
    };

    /** Every GIR record reachable from {@code o}, not entering nested function bodies. */
    private static void visitGir(Object o, Consumer<Object> f) {
        if (o instanceof Object[] arr) {
            for (Object x : arr) {
                visitGir(x, f);
            }
        } else if (o instanceof Record rec && !(o instanceof Gir.FuncBody)) {
            f.accept(rec);
            for (java.lang.reflect.Method child : GIR_CHILDREN.get(rec.getClass())) {
                try {
                    visitGir(child.invoke(rec), f);
                } catch (ReflectiveOperationException ex) {
                    throw new IllegalStateException(ex);
                }
            }
        }
    }

    private Stmt param(int local, int arg) {
        GoType t = ltypes[local];
        if (t.carrier() == GoType.C_FLAT) {
            return new N.WriteRef(slots[local], new N.Arg(arg));
        }
        return declare(local, typed(t, new N.Arg(arg)));
    }

    /** A result variable's value at return; a shared struct/array result is copied out. */
    private Expr resultRead(int local) {
        Expr r = readLocal(local);
        boolean shared = (body.locals()[local].flags() & (8 | 16)) != 0;
        return shared && ltypes[local].carrier() == GoType.C_FLAT ? new Mem.Copy(r) : r;
    }

    // ---------------------------------------------------------------- small helpers

    private static FrameSlotKind kind(GoType t) {
        switch (t.carrier()) {
            case GoType.C_I64:
                return FrameSlotKind.Long;
            case GoType.C_F64:
                return FrameSlotKind.Double;
            case GoType.C_BOOL:
                return FrameSlotKind.Boolean;
            default:
                return FrameSlotKind.Object;
        }
    }

    private GoType ty(int id) {
        return pkg.type(id, env);
    }

    private GoType ty(Gir.Expr e) {
        return ty(typeId(e));
    }

    private static int typeId(Gir.Expr e) {
        return switch (e) {
            case Gir.Expr.Const x -> x.type();
            case Gir.Expr.Nil x -> x.type();
            case Gir.Expr.Local x -> x.type();
            case Gir.Expr.Global x -> x.type();
            case Gir.Expr.Ext x -> x.type();
            case Gir.Expr.Inst x -> x.type();
            case Gir.Expr.Blank x -> x.type();
            case Gir.Expr.Unary x -> x.type();
            case Gir.Expr.Binary x -> x.type();
            case Gir.Expr.Deref x -> x.type();
            case Gir.Expr.Addr x -> x.type();
            case Gir.Expr.Recv x -> x.type();
            case Gir.Expr.Field x -> x.type();
            case Gir.Expr.Index x -> x.type();
            case Gir.Expr.Slice x -> x.type();
            case Gir.Expr.TypeAssert x -> x.type();
            case Gir.Expr.Convert x -> x.type();
            case Gir.Expr.Call x -> x.type();
            case Gir.Expr.MethodCall x -> x.type();
            case Gir.Expr.IfaceCall x -> x.type();
            case Gir.Expr.BuiltinCall x -> x.type();
            case Gir.Expr.MethodVal x -> x.type();
            case Gir.Expr.IfaceMethodVal x -> x.type();
            case Gir.Expr.MethodExpr x -> x.type();
            case Gir.Expr.IfaceMethodExpr x -> x.type();
            case Gir.Expr.StructLit x -> x.type();
            case Gir.Expr.ArrayLit x -> x.type();
            case Gir.Expr.MapLit x -> x.type();
            case Gir.Expr.FuncLit x -> x.type();
            case Gir.Expr.TupleConvert x -> x.type();
            case Gir.Expr.Data x -> x.type();
        };
    }

    private Mem.Aux aux() {
        if (aux == null) {
            aux = new Mem.Aux(fdb.addSlot(FrameSlotKind.Static, null, null), fdb.addSlot(FrameSlotKind.Static, null, null),
                    fdb.addSlot(FrameSlotKind.Static, null, null), fdb.addSlot(FrameSlotKind.Static, null, null),
                    fdb.addSlot(FrameSlotKind.Static, null, null));
        }
        return aux;
    }

    /**
     * A temporary of the statement being built (an ordered or spilled operand). One that holds a
     * reference is cleared after its statement ({@link #stmt}): left set, it reaches the back-edge
     * of an enclosing loop, where the merge with the next iteration's object makes escape
     * analysis materialize it — a spilled struct result allocated every iteration.
     */
    private int temp(GoType t) {
        int slot = fdb.addSlot(FrameSlotKind.Static, null, null);
        if (stmtTemps != null && kind(t) == FrameSlotKind.Object) {
            stmtTemps.add(slot);
        }
        return slot;
    }

    private int tempObject() {
        return fdb.addSlot(FrameSlotKind.Static, null, null);
    }

    private int tempLong() {
        return fdb.addSlot(FrameSlotKind.Static, null, null);
    }

    private static Stmt writeSlot(int slot, GoType t, Expr v) {
        switch (t.carrier()) {
            case GoType.C_I64:
                return new N.WriteI64(slot, asI64(v));
            case GoType.C_F64:
                return new N.WriteF64(slot, asF64(v));
            case GoType.C_BOOL:
                return new N.WriteBool(slot, asBool(v));
            default:
                return new N.WriteRef(slot, v);
        }
    }

    private static Expr readSlot(int slot, GoType t) {
        switch (t.carrier()) {
            case GoType.C_I64:
                return new N.ReadI64(slot);
            case GoType.C_F64:
                return new N.ReadF64(slot);
            case GoType.C_BOOL:
                return new N.ReadBool(slot);
            default:
                return new N.ReadRef(slot);
        }
    }

    private static I64 asI64(Expr n) {
        return n instanceof I64 i ? i : new N.AsI64(n);
    }

    private static F64 asF64(Expr n) {
        return n instanceof F64 f ? f : new N.AsF64(n);
    }

    private static Bool asBool(Expr n) {
        return n instanceof Bool b ? b : new N.AsBool(n);
    }

    private static Ref asRef(Expr n) {
        return n instanceof Ref r ? r : new N.AsRef(n);
    }

    /** {@code n} in the node family of type {@code t} (unboxing a generic node). */
    private static Expr typed(GoType t, Expr n) {
        switch (t.carrier()) {
            case GoType.C_I64:
                return asI64(n);
            case GoType.C_F64:
                return asF64(n);
            case GoType.C_BOOL:
                return asBool(n);
            default:
                return n;
        }
    }

    /** The scalar-slot encoding of a value of type {@code t}. */
    private static I64 raw(GoType t, Expr n) {
        switch (t.carrier()) {
            case GoType.C_I64:
                return asI64(n);
            case GoType.C_F64:
                return new N.F64Raw(asF64(n));
            case GoType.C_BOOL:
                return new N.BoolRaw(asBool(n));
            default:
                throw new IllegalStateException("no scalar slot for " + t.key);
        }
    }

    private static Expr load(GoType t, Loc loc) {
        switch (t.carrier()) {
            case GoType.C_I64:
                // The region is static: a byte-sized leaf lives in the object's byte region.
                return !t.isByteLeaf() ? new Mem.LoadI64(loc, t)
                        : t.isUnsigned() ? new Mem.LoadU8(loc, t) : new Mem.LoadI8(loc, t);
            case GoType.C_F64:
                return new N.RawF64(new Mem.LoadI64(loc, t));
            case GoType.C_BOOL:
                return new N.RawBool(new Mem.LoadU8(loc, t));
            case GoType.C_REF:
                return new Mem.LoadRef(loc, t);
            default:
                return new Mem.LoadSub(loc, t);
        }
    }

    private static Stmt store(GoType t, Loc loc, Expr v) {
        switch (t.carrier()) {
            case GoType.C_REF:
                return new Mem.StoreRef(loc, t, v);
            case GoType.C_FLAT:
                return new Mem.StoreSub(loc, t, v);
            default:
                return t.isByteLeaf() ? new Mem.StoreByte(loc, t, raw(t, v)) : new Mem.StoreI64(loc, t, raw(t, v));
        }
    }

    private static Object zeroRef(GoType t) {
        switch (t.u().kind) {
            case GoType.STRING:
                return Str.EMPTY;
            case GoType.SLICE:
                return Slice.NIL;
            case GoType.COMPLEX64, GoType.COMPLEX128:
                return Complex.ZERO;
            default:
                return null;
        }
    }

    private static Expr zero(GoType t) {
        switch (t.carrier()) {
            case GoType.C_I64:
                return new N.ConstI64(0);
            case GoType.C_F64:
                return new N.ConstF64(0);
            case GoType.C_BOOL:
                return new N.ConstBool(false);
            case GoType.C_REF:
                return new N.ConstRef(zeroRef(t));
            default:
                return new Mem.Zero(t);
        }
    }

    private static I64 wrap(GoType t, I64 n) {
        GoType u = t.u();
        switch (u.kind) {
            case GoType.INT8:
                return ArithFactory.W8NodeGen.create(n);
            case GoType.INT16:
                return ArithFactory.W16NodeGen.create(n);
            case GoType.INT32:
                return ArithFactory.W32NodeGen.create(n);
            case GoType.UINT8:
                return ArithFactory.U8NodeGen.create(n);
            case GoType.UINT16:
                return ArithFactory.U16NodeGen.create(n);
            case GoType.UINT32:
                return ArithFactory.U32NodeGen.create(n);
            default:
                return n;
        }
    }

    private static boolean u64(GoType t) {
        return t.isUnsigned() && t.bits() == 64;
    }

    /** Does evaluating {@code e} have no effect and depend on no call? */
    private static boolean pure(Gir.Expr e) {
        return switch (e) {
            case null -> true;
            case Gir.Expr.Const x -> true;
            case Gir.Expr.Data x -> true;
            case Gir.Expr.Nil x -> true;
            case Gir.Expr.Local x -> true;
            case Gir.Expr.Global x -> true;
            case Gir.Expr.Ext x -> true;
            case Gir.Expr.Blank x -> true;
            case Gir.Expr.Unary x -> pure(x.x());
            case Gir.Expr.Binary x -> pure(x.x()) && pure(x.y());
            case Gir.Expr.Field x -> pure(x.x());
            case Gir.Expr.Deref x -> pure(x.x());
            case Gir.Expr.Index x -> pure(x.x()) && pure(x.index());
            case Gir.Expr.Convert x -> pure(x.x());
            default -> false;
        };
    }

    private static boolean constant(Gir.Expr e) {
        return e instanceof Gir.Expr.Const || e instanceof Gir.Expr.Nil;
    }

    /** Does {@code e} yield a struct/array object nobody else holds? */
    private static boolean fresh(Gir.Expr e) {
        return switch (e) {
            case Gir.Expr.Local x -> false;
            case Gir.Expr.TypeAssert x -> false;
            case Gir.Expr.Recv x -> false;
            case Gir.Expr.Convert x -> fresh(x.x());
            default -> true;
        };
    }

    /** gc's inliner never inlines a function with a {@code defer}, {@code go} or {@code select} statement. */
    private static boolean neverInlined(Gir.FuncBody b) {
        boolean[] hairy = {false};
        walk(b.body(), s -> hairy[0] |= s instanceof Gir.Stmt.Defer || s instanceof Gir.Stmt.Go
                || s instanceof Gir.Stmt.Select);
        return hairy[0];
    }

    private static void walk(Gir.Stmt[] ss, Consumer<Gir.Stmt> f) {
        for (Gir.Stmt s : ss) {
            walk(s, f);
        }
    }

    private static void walk(Gir.Stmt s, Consumer<Gir.Stmt> f) {
        if (s == null) {
            return;
        }
        f.accept(s);
        switch (s) {
            case Gir.Stmt.Labeled x -> walk(x.stmt(), f);
            case Gir.Stmt.Block x -> walk(x.stmts(), f);
            case Gir.Stmt.If x -> {
                walk(x.init(), f);
                walk(x.then(), f);
                walk(x.else_(), f);
            }
            case Gir.Stmt.Switch x -> {
                walk(x.init(), f);
                for (Gir.CaseClause c : x.clauses()) {
                    walk(c.body(), f);
                }
            }
            case Gir.Stmt.TypeSwitch x -> {
                walk(x.init(), f);
                for (Gir.TypeClause c : x.clauses()) {
                    walk(c.body(), f);
                }
            }
            case Gir.Stmt.Select x -> {
                for (Gir.CommClause c : x.clauses()) {
                    walk(c.body(), f);
                }
            }
            case Gir.Stmt.For x -> {
                walk(x.init(), f);
                walk(x.post(), f);
                walk(x.body(), f);
            }
            case Gir.Stmt.Range x -> walk(x.body(), f);
            default -> {
            }
        }
    }

    // ---------------------------------------------------------------- locals

    private Expr readLocal(int i) {
        if (boxed[i]) {
            return load(ltypes[i], new Mem.FlatLoc(new N.ReadRef(slots[i]), 0, 0, 0));
        }
        return readSlot(slots[i], ltypes[i]);
    }

    /** Declares local {@code i}: a fresh variable (a fresh box if it escapes), zero or {@code init}. */
    private Stmt declare(int i, Expr init) {
        GoType t = ltypes[i];
        if (boxed[i]) {
            if (init == null) {
                return new N.WriteRef(slots[i], new Mem.Zero(t));
            }
            return new N.WriteRef(slots[i], new Data.FlatLit(t, new Data.Init[] {init(t, 0, 0, 0, init)}));
        }
        return writeSlot(slots[i], t, init == null ? zero(t) : init);
    }

    /** Assigns to the existing local {@code i}. A struct/array is copied into its object. */
    private Stmt assignLocal(int i, Expr v) {
        GoType t = ltypes[i];
        if (boxed[i] || t.carrier() == GoType.C_FLAT) {
            return store(t, new Mem.FlatLoc(new N.ReadRef(slots[i]), 0, 0, 0), v);
        }
        return writeSlot(slots[i], t, v);
    }

    // ---------------------------------------------------------------- locations

    /** An operand evaluated once: directly when no spill is requested or it is constant. */
    private Supplier<Expr> operand(Gir.Expr e, List<Stmt> pre) {
        if (pre == null || constant(e)) {
            if (hoist != null && !pure(e)) {
                // Its hoisted operations take their place in the statement's order now.
                Expr[] built = {expr(e)};
                return () -> {
                    Expr n = built[0];
                    if (n == null) {
                        throw new IllegalStateException("an ordered operand is used twice");
                    }
                    built[0] = null;
                    return n;
                };
            }
            return () -> expr(e);
        }
        GoType t = ty(e);
        int slot = temp(t);
        pre.add(writeSlot(slot, t, expr(e)));
        return () -> readSlot(slot, t);
    }

    /** The location of an addressable (or at least memory-backed) expression, or null. */
    private LocMk locOf(Gir.Expr e, List<Stmt> pre) {
        switch (e) {
            case Gir.Expr.Local l: {
                int i = l.local();
                if (!boxed[i] && ltypes[i].carrier() != GoType.C_FLAT) {
                    return null;
                }
                return (p, r, b) -> new Mem.FlatLoc(new N.ReadRef(slots[i]), p, r, b);
            }
            case Gir.Expr.Global g:
                return globalLoc(pkg, g.obj());
            case Gir.Expr.Ext x: {
                Gir.SymRef sym = sec.symRefs[x.sym()];
                PackageUnit u = pkg.packageOf(sym);
                return globalLoc(u, u.objectNamed(pkg.str(sym.name())));
            }
            case Gir.Expr.Deref d: {
                Supplier<Expr> ptr = operand(d.x(), pre);
                GoType pointee = ty(d.x()).u().elem;
                aux();
                return (p, r, b) -> new Mem.PtrLoc(asRef(ptr.get()), pointee, p, r, b, aux);
            }
            case Gir.Expr.Field f:
                return fieldLoc(f, pre);
            case Gir.Expr.Index ix:
                return indexLoc(ix, pre);
            default: {
                // A struct or array rvalue (call result, literal): the value object itself.
                if (ty(e).carrier() != GoType.C_FLAT) {
                    return null;
                }
                Supplier<Expr> v = operand(e, pre);
                return (p, r, b) -> new Mem.FlatLoc(asRef(v.get()), p, r, b);
            }
        }
    }

    private LocMk globalLoc(PackageUnit u, int obj) {
        if (u.sections().objects[obj].kind() != Gir.SymKind.VAR) {
            return null;
        }
        PackageUnit.Global g = u.global(obj); // the storage, after //go:linkname unification
        int gp = g.unit().globalPrim(g.obj());
        int gr = g.unit().globalRef(g.obj());
        int gb = g.unit().globalByte(g.obj());
        int index = g.unit().index;
        return (p, r, b) -> new Mem.FlatLoc(new Mem.Globals(index), gp + p, gr + r, gb + b);
    }

    /** The location of a struct-or-pointer-to-struct operand, dereferencing a pointer. */
    private LocMk structBase(Gir.Expr x, List<Stmt> pre) {
        GoType t = ty(x).u();
        if (t.kind == GoType.POINTER) {
            Supplier<Expr> ptr = operand(x, pre);
            GoType pointee = t.elem;
            aux();
            return (p, r, b) -> new Mem.PtrLoc(asRef(ptr.get()), pointee, p, r, b, aux);
        }
        LocMk base = locOf(x, pre);
        if (base == null) {
            throw new IllegalStateException("no location for operand of type " + t.key);
        }
        return base;
    }

    private LocMk fieldLoc(Gir.Expr.Field f, List<Stmt> pre) {
        LocMk cur = structBase(f.x(), pre);
        GoType t = ty(f.x()).u();
        if (t.kind == GoType.POINTER) {
            t = t.elem.u();
        }
        long[] path = f.path();
        for (int k = 0; k < path.length; k++) {
            Field fld = t.fields[(int) path[k]];
            LocMk parent = cur;
            int fp = fld.primOff();
            int fr = fld.refOff();
            int fb = fld.byteOff();
            cur = (p, r, b) -> parent.make(fp + p, fr + r, fb + b);
            GoType ft = fld.type.u();
            if (k < path.length - 1 && ft.kind == GoType.POINTER) {
                // Implicit dereference of an embedded pointer.
                LocMk ptrField = cur;
                GoType ptrType = fld.type;
                GoType pointee = ft.elem;
                aux();
                cur = (p, r, b) -> new Mem.PtrLoc(new Mem.LoadRef(ptrField.make(0, 0, 0), ptrType), pointee, p, r, b,
                        aux);
                ft = ft.elem.u();
            }
            t = ft;
        }
        return cur;
    }

    private LocMk indexLoc(Gir.Expr.Index ix, List<Stmt> pre) {
        GoType xt = ty(ix.x()).u();
        aux();
        switch (xt.kind) {
            case GoType.SLICE: {
                Supplier<Expr> s = operand(ix.x(), pre);
                Supplier<Expr> i = operand(ix.index(), pre);
                GoType elem = xt.elem;
                boolean signed = !ty(ix.index()).u().isUnsigned();
                return (p, r, b) -> new Mem.SliceLoc(asRef(s.get()), asI64(i.get()), elem, p, r, b, aux, signed);
            }
            case GoType.ARRAY, GoType.POINTER: {
                GoType at = xt.kind == GoType.POINTER ? xt.elem.u() : xt;
                LocMk base = structBase(ix.x(), pre);
                Supplier<Expr> i = operand(ix.index(), pre);
                GoType elem = at.elem;
                long len = at.len;
                boolean signed = !ty(ix.index()).u().isUnsigned();
                return (p, r, b) -> new Mem.IndexLoc(base.make(0, 0, 0), asI64(i.get()), len, elem, p, r, b, aux,
                        signed);
            }
            case GoType.MAP: {
                Supplier<Expr> m = operand(ix.x(), pre);
                Supplier<Expr> k = operand(ix.index(), pre);
                GoType kt = xt.mapKey;
                GoType vt = xt.elem;
                if (primKey(kt)) {
                    return (p, r, b) -> new Mem.MapGetI(asRef(m.get()), raw(kt, k.get()), vt.zeroFlat(), p, r, b,
                            aux);
                }
                return (p, r, b) -> new Mem.MapGetG(asRef(m.get()), k.get(), kt, vt.zeroFlat(), p, r, b, aux);
            }
            default:
                return null;
        }
    }

    private static boolean primKey(GoType kt) {
        int c = kt.carrier();
        return c == GoType.C_I64 || c == GoType.C_BOOL;
    }

    /** The assignable form of {@code e}; operands are spilled into {@code pre} when it is non-null. */
    private LV lvalue(Gir.Expr e, List<Stmt> pre) {
        GoType t = ty(e);
        if (e instanceof Gir.Expr.Blank) {
            return new LV() {
                @Override
                Expr load() {
                    throw new IllegalStateException("read of _");
                }

                @Override
                Stmt store(Expr value) {
                    return new N.ExprStmt(value);
                }
            };
        }
        if (e instanceof Gir.Expr.Local l && !boxed[l.local()] && t.carrier() != GoType.C_FLAT) {
            int i = l.local();
            return new LV() {
                @Override
                Expr load() {
                    return readLocal(i);
                }

                @Override
                Stmt store(Expr value) {
                    return assignLocal(i, value);
                }
            };
        }
        if (e instanceof Gir.Expr.Index ix && ty(ix.x()).u().kind == GoType.MAP) {
            GoType mt = ty(ix.x()).u();
            Supplier<Expr> m = operand(ix.x(), pre);
            GoType kt = mt.mapKey;
            Supplier<Expr> k;
            if (pre == null || constant(ix.index())) {
                k = () -> value(ix.index());
            } else {
                int slot = temp(kt);
                pre.add(writeSlot(slot, kt, value(ix.index())));
                k = () -> readSlot(slot, kt);
            }
            aux();
            return new LV() {
                @Override
                Expr load() {
                    Loc loc = primKey(kt)
                            ? new Mem.MapGetI(asRef(m.get()), raw(kt, k.get()), mt.elem.zeroFlat(), 0, 0, 0, aux)
                            : new Mem.MapGetG(asRef(m.get()), k.get(), kt, mt.elem.zeroFlat(), 0, 0, 0, aux);
                    return NodeFactory.load(t, loc);
                }

                @Override
                Stmt store(Expr value) {
                    Loc loc = primKey(kt) ? new Mem.MapPutI(asRef(m.get()), raw(kt, k.get()), aux)
                            : new Mem.MapPutG(asRef(m.get()), k.get(), kt, aux);
                    return NodeFactory.store(t, loc, value);
                }
            };
        }
        LocMk mk = locOf(e, pre);
        if (mk == null) {
            throw new IllegalStateException("not assignable: " + e.getClass().getSimpleName());
        }
        return new LV() {
            @Override
            Expr load() {
                return NodeFactory.load(t, mk.make(0, 0, 0));
            }

            @Override
            Stmt store(Expr value) {
                return NodeFactory.store(t, mk.make(0, 0, 0), value);
            }
        };
    }

    // ---------------------------------------------------------------- expressions

    /** {@code e} as a value that may be stored: a private copy of a borrowed struct/array. */
    private Expr value(Gir.Expr e) {
        Expr n = expr(e);
        return ty(e).carrier() == GoType.C_FLAT && !fresh(e) ? new Mem.Copy(n) : n;
    }

    private I64 i64(Gir.Expr e) {
        return asI64(expr(e));
    }

    /** A condition: ordered where it stands (it may run more than once, or not at all). */
    private Bool bool(Gir.Expr e) {
        return asBool(inPlace(e));
    }

    // ---------------------------------------------------------------- gc's order of evaluation

    private static void kids(Gir.Expr e, Consumer<Gir.Expr> f) {
        switch (e) {
            case Gir.Expr.Unary x -> f.accept(x.x());
            case Gir.Expr.Binary x -> {
                f.accept(x.x());
                f.accept(x.y());
            }
            case Gir.Expr.Deref x -> f.accept(x.x());
            case Gir.Expr.Addr x -> f.accept(x.x());
            case Gir.Expr.Recv x -> f.accept(x.ch());
            case Gir.Expr.Field x -> f.accept(x.x());
            case Gir.Expr.Index x -> {
                f.accept(x.x());
                f.accept(x.index());
            }
            case Gir.Expr.Slice x -> {
                f.accept(x.x());
                f.accept(x.lo());
                f.accept(x.hi());
                f.accept(x.max());
            }
            case Gir.Expr.TypeAssert x -> f.accept(x.x());
            case Gir.Expr.Convert x -> f.accept(x.x());
            case Gir.Expr.TupleConvert x -> f.accept(x.x());
            case Gir.Expr.Call x -> {
                f.accept(x.fn());
                for (Gir.Expr a : x.args()) {
                    f.accept(a);
                }
            }
            case Gir.Expr.MethodCall x -> {
                f.accept(x.recv());
                for (Gir.Expr a : x.args()) {
                    f.accept(a);
                }
            }
            case Gir.Expr.IfaceCall x -> {
                f.accept(x.recv());
                for (Gir.Expr a : x.args()) {
                    f.accept(a);
                }
            }
            case Gir.Expr.BuiltinCall x -> {
                for (Gir.Expr a : x.args()) {
                    f.accept(a);
                }
            }
            case Gir.Expr.MethodVal x -> f.accept(x.recv());
            case Gir.Expr.IfaceMethodVal x -> f.accept(x.recv());
            case Gir.Expr.StructLit x -> {
                for (Gir.FieldInit i : x.fields()) {
                    f.accept(i.value());
                }
            }
            case Gir.Expr.ArrayLit x -> {
                for (Gir.Elem i : x.elems()) {
                    f.accept(i.value());
                }
            }
            case Gir.Expr.MapLit x -> {
                for (Gir.MapEntry i : x.entries()) {
                    f.accept(i.key());
                    f.accept(i.value());
                }
            }
            default -> {
                // Leaves; a function literal's body runs when the function is called.
            }
        }
    }

    private static boolean shortCircuit(Gir.Expr e) {
        return e instanceof Gir.Expr.Binary b && (b.op() == Gir.BinOp.LAND || b.op() == Gir.BinOp.LOR);
    }

    /** Is {@code e} itself an operation with a side effect another operand could observe? */
    private static boolean impureOp(Gir.Expr e) {
        return switch (e) {
            case Gir.Expr.Call x -> true;
            case Gir.Expr.MethodCall x -> true;
            case Gir.Expr.IfaceCall x -> true;
            case Gir.Expr.Recv x -> true;
            case Gir.Expr.BuiltinCall x -> x.builtin() == Gir.Builtin.APPEND || x.builtin() == Gir.Builtin.COPY
                    || x.builtin() == Gir.Builtin.RECOVER;
            default -> false;
        };
    }

    /**
     * The side-effecting operations {@code e} evaluates, counted as they are ordered: a
     * {@code &&}/{@code ||} whose right operand has one is itself one (the operand runs, or
     * not, at that point).
     */
    private static int countImpure(Gir.Expr e) {
        if (e == null) {
            return 0;
        }
        if (shortCircuit(e)) {
            Gir.Expr.Binary b = (Gir.Expr.Binary) e;
            return countImpure(b.x()) + (countImpure(b.y()) > 0 ? 1 : 0);
        }
        int[] n = {impureOp(e) ? 1 : 0};
        kids(e, k -> n[0] += countImpure(k));
        return n[0];
    }

    private static int countImpure(Gir.Expr[] es) {
        int n = 0;
        for (Gir.Expr e : es) {
            n += countImpure(e);
        }
        return n;
    }

    /** The side-effecting operations a simple statement evaluates; -1 for a compound statement. */
    private static int countImpure(Gir.Stmt s) {
        return switch (s) {
            case Gir.Stmt.Expr x -> countImpure(x.x());
            case Gir.Stmt.Assign x -> countImpure(x.lhs()) + countImpure(x.rhs());
            case Gir.Stmt.Define x -> countImpure(x.lhs()) + countImpure(x.rhs());
            case Gir.Stmt.Var x -> countImpure(x.values());
            case Gir.Stmt.IncDec x -> countImpure(x.x());
            case Gir.Stmt.Send x -> countImpure(x.ch()) + countImpure(x.value());
            case Gir.Stmt.Go x -> countOperands(x.call());
            case Gir.Stmt.Defer x -> countOperands(x.call());
            case Gir.Stmt.Return x -> countImpure(x.results());
            default -> -1;
        };
    }

    /** The operands of a go/defer call: the call itself runs later. */
    private static int countOperands(Gir.Expr call) {
        int[] n = {0};
        kids(call, k -> n[0] += countImpure(k));
        return n[0];
    }

    /**
     * Does gc's order pass copy {@code e} to a temporary where it stands (walk/order.go,
     * expr1)? A type assertion to a pointer-shaped type and everything not listed is evaluated
     * with the statement.
     */
    private boolean early(Gir.Expr e) {
        return switch (e) {
            case Gir.Expr.Call x -> true;
            case Gir.Expr.MethodCall x -> true;
            case Gir.Expr.IfaceCall x -> true;
            case Gir.Expr.Recv x -> true;
            case Gir.Expr.Slice x -> true;
            case Gir.Expr.TypeAssert x -> !ty(x.target()).isPointerShaped();
            case Gir.Expr.Convert x -> ty(x.type()).u().kind == GoType.SLICE && ty(x.x()).u().kind == GoType.STRING;
            case Gir.Expr.BuiltinCall x -> switch (x.builtin()) {
                case Gir.Builtin.LEN, Gir.Builtin.CAP, Gir.Builtin.COMPLEX, Gir.Builtin.COPY, Gir.Builtin.IMAG,
                        Gir.Builtin.REAL, Gir.Builtin.MAKE, Gir.Builtin.MAX, Gir.Builtin.MIN, Gir.Builtin.NEW,
                        Gir.Builtin.RECOVER, Gir.Builtin.APPEND -> true;
                default -> false;
            };
            default -> false;
        };
    }

    /** {@code e} at a place where nothing of the statement is evaluated before or after it. */
    private Expr rootExpr(Gir.Expr e) {
        exempt = e;
        return expr(e);
    }

    /**
     * {@code e} ordered where it stands: its hoisted operations run each time, and only when,
     * the expression is evaluated (a condition, the right operand of {@code &&}).
     */
    private Expr inPlace(Gir.Expr e) {
        int n = countImpure(e);
        List<Stmt> savedHoist = hoist;
        int savedAhead = impureAhead;
        Gir.Expr savedExempt = exempt;
        hoist = n == 0 ? null : new ArrayList<>();
        impureAhead = n;
        exempt = e;
        Expr node = expr(e);
        List<Stmt> ordered = hoist;
        hoist = savedHoist;
        impureAhead = savedAhead;
        exempt = savedExempt;
        if (ordered == null || ordered.isEmpty()) {
            return node;
        }
        return typed(ty(e), new N.Seq(ordered.toArray(new Stmt[0]), node));
    }

    private Expr expr(Gir.Expr e) {
        if (hoist == null) {
            return expr0(e);
        }
        boolean root = e == exempt;
        exempt = null;
        if (shortCircuit(e) && countImpure(((Gir.Expr.Binary) e).y()) > 0) {
            // The left operand is ordered with the statement; the right one runs, or not, here.
            Gir.Expr.Binary b = (Gir.Expr.Binary) e;
            Bool x = asBool(expr(b.x()));
            impureAhead--;
            Bool y = asBool(inPlace(b.y()));
            Bool n = b.op() == Gir.BinOp.LAND ? new Arith.AndAnd(x, y) : new Arith.OrOr(x, y);
            return root ? n : hoisted(ty(e), n);
        }
        boolean impure = impureOp(e);
        if (impure) {
            impureAhead--;
        }
        Expr n = expr0(e);
        if (root || !early(e) || !impure && impureAhead <= 0) {
            // In place: nothing follows it, gc reads it late, or no later side effect can tell.
            return n;
        }
        return hoisted(ty(e), n);
    }

    /** Evaluates {@code n} ahead of the statement, in order; the result reads the temporary. */
    private Expr hoisted(GoType t, Expr n) {
        int slot = temp(t);
        hoist.add(writeSlot(slot, t, n));
        return readSlot(slot, t);
    }

    private Expr expr0(Gir.Expr e) {
        switch (e) {
            case Gir.Expr.Const c:
                return constant(ty(c.type()), c.value());
            case Gir.Expr.Nil n:
                return new N.ConstRef(zeroRef(ty(n.type())));
            case Gir.Expr.Local l:
                return readLocal(l.local());
            case Gir.Expr.Global g:
                return global(pkg, g.obj(), ty(g.type()), e);
            case Gir.Expr.Ext x: {
                Gir.SymRef sym = sec.symRefs[x.sym()];
                PackageUnit u = pkg.packageOf(sym);
                return global(u, u.objectNamed(pkg.str(sym.name())), ty(x.type()), e);
            }
            case Gir.Expr.Inst in: {
                FunctionUnit.Instance fi = instanceOf(in);
                return new Calls.FuncConst(fi::closure);
            }
            case Gir.Expr.Blank b:
                throw new IllegalStateException("_ used as a value");
            case Gir.Expr.Unary u:
                return unary(u);
            case Gir.Expr.Binary b: {
                Expr wide = wideLoad(b);
                return wide != null ? wide
                        : binary(b.op(), ty(b.x()), ty(b.y()), b.x(), b.y(), () -> expr(b.x()), () -> expr(b.y()),
                                ty(b.type()));
            }
            case Gir.Expr.Deref d:
                aux();
                return load(ty(d.type()), new Mem.PtrLoc(asRef(expr(d.x())), ty(d.x()).u().elem, 0, 0, 0, aux));
            case Gir.Expr.Addr a:
                return addr(a);
            case Gir.Expr.Recv r: {
                Expr ch = expr(r.ch());
                return r.commaOk() ? new Chans.RecvOk(ch) : typed(ty(r.type()), new Chans.Recv(ch));
            }
            case Gir.Expr.Field f:
                return load(ty(f.type()), fieldLoc(f, null).make(0, 0, 0));
            case Gir.Expr.Index ix:
                return index(ix);
            case Gir.Expr.Slice s:
                return slice(s);
            case Gir.Expr.TypeAssert ta:
                return typeAssert(ta);
            case Gir.Expr.Convert c:
                if (!ptrDefs.isEmpty()) {
                    if (ptrDefs.contains(c)) {
                        return expr(c.x()); // x := uintptr(p) of a pointer local: x holds p
                    } else if (ptrUses.contains(c)) {
                        Gir.Expr x = c.x() instanceof Gir.Expr.Binary b ? b.x() : c.x();
                        return readLocal(((Gir.Expr.Local) x).local());
                    }
                }
                if (c == slicedConversion) {
                    // (*[N]T)(p)[lo:hi:max]: gc sizes the conversion's check by the slice
                    // bounds, so the array type may overrun the referent (Unsafes.ToPtr).
                    slicedConversion = null;
                    GoType to = ty(c.type()).u();
                    if (to.kind == GoType.POINTER && ty(c.x()).u().kind == GoType.UNSAFE_POINTER) {
                        return new Unsafes.ToPtr(expr(c.x()), to.elem, true);
                    }
                }
                Expr arith = pointerArith(c);
                return arith != null ? arith : convert(ty(c.x()), ty(c.type()), c.x());
            case Gir.Expr.Call c:
                return call(c);
            case Gir.Expr.MethodCall mc:
                return typed(ty(mc.type()), at(new Calls.Call(methodInstance(mc.method(), mc.recvType(), mc.targs()),
                        withRecv(value(mc.recv()), args(mc.args(), methodSig(mc.method(), mc.recvType(), mc.targs()),
                                mc.spread())), wrapper), mc.pos()));
            case Gir.Expr.IfaceCall ic:
                return ifaceCall(ic);
            case Gir.Expr.BuiltinCall bc:
                return builtin(bc, null);
            case Gir.Expr.MethodVal mv:
                return methodValue(mv);
            case Gir.Expr.IfaceMethodVal mv:
                return ifaceMethodValue(mv);
            case Gir.Expr.MethodExpr me:
                return methodExpr(me);
            case Gir.Expr.IfaceMethodExpr me:
                return ifaceMethodExpr(me);
            case Gir.Expr.StructLit sl:
                return structLit(sl);
            case Gir.Expr.ArrayLit al:
                return arrayLit(al);
            case Gir.Expr.MapLit ml:
                return mapLit(ml);
            case Gir.Expr.FuncLit fl:
                return funcLit(fl);
            case Gir.Expr.TupleConvert tc:
                return tupleConvert(tc);
            case Gir.Expr.Data d: {
                // An embedded file: bytes of the package's DATA section (range checked here).
                byte[] bytes = pkg.gir.dataRange(d.off(), d.len());
                if (bytes == null) {
                    throw new IllegalStateException("Data expression outside the DATA section of " + pkg.path);
                }
                return new N.ConstRef(new Str(bytes));
            }
        }
    }

    private Expr global(PackageUnit u, int obj, GoType t, Gir.Expr e) {
        Gir.Object o = u.sections().objects[obj];
        if (o.kind() == Gir.SymKind.FUNC) {
            FunctionUnit.Instance fi = u.func(o.fn()).instance(null);
            return new Calls.FuncConst(fi::closure);
        }
        LocMk mk = globalLoc(u, obj);
        if (mk == null) {
            throw new IllegalStateException("not a variable: " + u.path + "." + u.str(o.name()));
        }
        return load(t, mk.make(0, 0, 0));
    }

    private Expr constant(GoType t, Gir.ConstValue v) {
        return switch (pkg.constant(t, v)) {
            case Boolean b -> new N.ConstBool(b);
            case Long i -> new N.ConstI64(i);
            case Double d -> new N.ConstF64(d);
            case Object ref -> new N.ConstRef(ref);
        };
    }

    private Expr unary(Gir.Expr.Unary u) {
        GoType t = ty(u.type());
        Expr x = expr(u.x());
        switch (u.op()) {
            case Gir.UnOp.POS:
                return x;
            case Gir.UnOp.NOT:
                return new Arith.Not(asBool(x));
            case Gir.UnOp.BIT_NOT:
                return wrap(t, ArithFactory.NotI64NodeGen.create(asI64(x)));
            default:
                if (t.isInteger()) {
                    return wrap(t, ArithFactory.NegI64NodeGen.create(asI64(x)));
                } else if (t.isFloat()) {
                    return new Arith.NegF64(asF64(x));
                }
                return new Arith.NegC(x);
        }
    }

    /**
     * Load combining (gc's generic rewrite rules do the same): an OR of the bytes
     * {@code x[k0..k0+n)} of one byte-slice or string local, each converted to the result type
     * and shifted by a constant into little- or big-endian position, with n 2, 4 or 8, is one
     * n-byte read ({@link Data.WideLoad}) instead of n bounds-checked loads, shifts and ORs.
     * This is the shape of {@code encoding/binary}'s and {@code internal/byteorder}'s
     * {@code Uint16/32/64}, which hashes, ciphers, compressors and protocol decoders call per word.
     * Null when {@code b} is not such an OR.
     */
    private Expr wideLoad(Gir.Expr.Binary b) {
        GoType t = ty(b.type()).u();
        if (b.op() != Gir.BinOp.OR || !t.isInteger() || NO_WIDE_LOADS) {
            return null;
        }
        List<Gir.Expr> terms = new ArrayList<>();
        orTerms(b, t, terms);
        int n = terms.size();
        if (n != 2 && n != 4 && n != 8 || t.gcSize() < n) {
            return null;
        }
        int local = -1;
        boolean string = false;
        long[] at = new long[n];
        long[] shift = new long[n];
        for (int i = 0; i < n; i++) {
            Gir.Expr x = terms.get(i);
            if (x instanceof Gir.Expr.Binary s && s.op() == Gir.BinOp.SHL) {
                Long c = intConst(s.y());
                if (c == null) {
                    return null;
                }
                shift[i] = c;
                x = s.x();
            }
            if (!(x instanceof Gir.Expr.Convert cv) || ty(cv.type()).u().kind != t.kind
                    || !(cv.x() instanceof Gir.Expr.Index ix) || ix.commaOk()
                    || ty(ix.type()).u().kind != GoType.UINT8 || !(ix.x() instanceof Gir.Expr.Local l)) {
                return null;
            }
            int kind = ty(l).u().kind;
            Long k = intConst(ix.index());
            if (k == null || kind != GoType.SLICE && kind != GoType.STRING || local >= 0 && l.local() != local) {
                return null;
            }
            local = l.local();
            string = kind == GoType.STRING;
            at[i] = k;
        }
        long k0 = Arrays.stream(at).min().getAsLong();
        boolean little = true;
        boolean big = true;
        long seen = 0;
        for (int i = 0; i < n; i++) {
            long d = at[i] - k0;
            if (d >= n || (seen & (1L << d)) != 0) {
                return null;
            }
            seen |= 1L << d;
            little &= shift[i] == 8 * d;
            big &= shift[i] == 8 * (n - 1 - d);
        }
        if (!little && !big || k0 > Integer.MAX_VALUE - n) {
            return null;
        }
        I64 fallback = asI64(binary(b.op(), ty(b.x()), ty(b.y()), b.x(), b.y(), () -> expr(b.x()), () -> expr(b.y()),
                ty(b.type())));
        return wrap(t, Data.WideLoad.of(readLocal(local), string, (int) k0, n, !little, fallback));
    }

    /** The operands of a tree of ORs of type {@code t}, left to right. */
    private void orTerms(Gir.Expr e, GoType t, List<Gir.Expr> out) {
        if (e instanceof Gir.Expr.Binary b && b.op() == Gir.BinOp.OR && ty(b.type()).u().kind == t.kind) {
            orTerms(b.x(), t, out);
            orTerms(b.y(), t, out);
        } else {
            out.add(e);
        }
    }

    /** The value of an integer constant expression, or null. */
    private Long intConst(Gir.Expr e) {
        return e instanceof Gir.Expr.Const c && pkg.constant(ty(c.type()), c.value()) instanceof Long v ? v : null;
    }

    /**
     * A binary operation on operands of type {@code lt} (shift counts: {@code rt}). The operand
     * expressions (for the nil tests) are optional; the node suppliers are called exactly once.
     */
    private Expr binary(int op, GoType lt, GoType rt, Gir.Expr lx, Gir.Expr rx, Supplier<Expr> ls, Supplier<Expr> rs,
            GoType result) {
        GoType u = lt.u();
        switch (op) {
            case Gir.BinOp.LAND:
                return new Arith.AndAnd(asBool(ls.get()), asBool(rs.get()));
            case Gir.BinOp.LOR:
                return new Arith.OrOr(asBool(ls.get()), asBool(rs.get()));
            case Gir.BinOp.EQL:
                return equal(lt, rt, lx, rx, ls, rs);
            case Gir.BinOp.NEQ:
                return new Arith.Not(equal(lt, rt, lx, rx, ls, rs));
            case Gir.BinOp.LSS, Gir.BinOp.LEQ, Gir.BinOp.GTR, Gir.BinOp.GEQ:
                return order(op, u, ls.get(), rs.get());
            default:
                break;
        }
        Expr l = ls.get();
        Expr r = rs.get();
        if (u.isInteger()) {
            I64 a = asI64(l);
            I64 b = asI64(r);
            switch (op) {
                case Gir.BinOp.ADD:
                    return wrap(u, ArithFactory.AddI64NodeGen.create(a, b));
                case Gir.BinOp.SUB:
                    return wrap(u, ArithFactory.SubI64NodeGen.create(a, b));
                case Gir.BinOp.MUL:
                    return wrap(u, ArithFactory.MulI64NodeGen.create(a, b));
                case Gir.BinOp.QUO:
                    return u64(u) ? ArithFactory.DivU64NodeGen.create(a, b)
                            : wrap(u, ArithFactory.DivI64NodeGen.create(a, b));
                case Gir.BinOp.REM:
                    return u64(u) ? ArithFactory.RemU64NodeGen.create(a, b) : ArithFactory.RemI64NodeGen.create(a, b);
                case Gir.BinOp.AND:
                    return ArithFactory.AndI64NodeGen.create(a, b);
                case Gir.BinOp.OR:
                    return ArithFactory.OrI64NodeGen.create(a, b);
                case Gir.BinOp.XOR:
                    return ArithFactory.XorI64NodeGen.create(a, b);
                case Gir.BinOp.AND_NOT:
                    return ArithFactory.AndNotI64NodeGen.create(a, b);
                case Gir.BinOp.SHL:
                    return wrap(u, ArithFactory.ShlI64NodeGen.create(a, shiftCount(rt, rx, b)));
                case Gir.BinOp.SHR:
                    return u.isUnsigned() ? ArithFactory.ShrU64NodeGen.create(a, shiftCount(rt, rx, b))
                            : ArithFactory.ShrI64NodeGen.create(a, shiftCount(rt, rx, b));
                default:
                    break;
            }
        } else if (u.isFloat()) {
            F64 a = asF64(l);
            F64 b = asF64(r);
            F64 n;
            switch (op) {
                case Gir.BinOp.ADD:
                    n = ArithFactory.AddF64NodeGen.create(a, b);
                    break;
                case Gir.BinOp.SUB:
                    n = ArithFactory.SubF64NodeGen.create(a, b);
                    break;
                case Gir.BinOp.MUL:
                    n = ArithFactory.MulF64NodeGen.create(a, b);
                    break;
                case Gir.BinOp.QUO:
                    n = ArithFactory.DivF64NodeGen.create(a, b);
                    break;
                default:
                    throw new IllegalStateException("float operator " + Gir.BinOp.name(op));
            }
            return u.kind == GoType.FLOAT32 ? new Arith.RoundF32(n) : n;
        } else if (u.kind == GoType.STRING && op == Gir.BinOp.ADD) {
            return ArithFactory.ConcatNodeGen.create(l, r);
        } else if (u.isComplex()) {
            boolean single = u.kind == GoType.COMPLEX64;
            switch (op) {
                case Gir.BinOp.ADD:
                    return single ? ArithFactory.AddC64NodeGen.create(l, r) : ArithFactory.AddCNodeGen.create(l, r);
                case Gir.BinOp.SUB:
                    return single ? ArithFactory.SubC64NodeGen.create(l, r) : ArithFactory.SubCNodeGen.create(l, r);
                case Gir.BinOp.MUL:
                    return single ? ArithFactory.MulC64NodeGen.create(l, r) : ArithFactory.MulCNodeGen.create(l, r);
                case Gir.BinOp.QUO:
                    return new Arith.DivC(l, r, single);
                default:
                    break;
            }
        }
        throw new IllegalStateException("operator " + Gir.BinOp.name(op) + " on " + lt.key);
    }

    private I64 shiftCount(GoType rt, Gir.Expr rx, I64 count) {
        if (rt.isUnsigned() || rx instanceof Gir.Expr.Const) {
            return count;
        }
        return ArithFactory.ShiftCountNodeGen.create(count);
    }

    private Bool order(int op, GoType u, Expr l, Expr r) {
        if (u.isInteger()) {
            I64 a = asI64(l);
            I64 b = asI64(r);
            boolean uns = u64(u);
            switch (op) {
                case Gir.BinOp.LSS:
                    return uns ? ArithFactory.LtU64NodeGen.create(a, b) : ArithFactory.LtI64NodeGen.create(a, b);
                case Gir.BinOp.LEQ:
                    return uns ? ArithFactory.LeU64NodeGen.create(a, b) : ArithFactory.LeI64NodeGen.create(a, b);
                case Gir.BinOp.GTR:
                    return uns ? ArithFactory.GtU64NodeGen.create(a, b) : ArithFactory.GtI64NodeGen.create(a, b);
                default:
                    return uns ? ArithFactory.GeU64NodeGen.create(a, b) : ArithFactory.GeI64NodeGen.create(a, b);
            }
        } else if (u.isFloat()) {
            F64 a = asF64(l);
            F64 b = asF64(r);
            switch (op) {
                case Gir.BinOp.LSS:
                    return ArithFactory.LtF64NodeGen.create(a, b);
                case Gir.BinOp.LEQ:
                    return ArithFactory.LeF64NodeGen.create(a, b);
                case Gir.BinOp.GTR:
                    return ArithFactory.GtF64NodeGen.create(a, b);
                default:
                    return ArithFactory.GeF64NodeGen.create(a, b);
            }
        }
        switch (op) {
            case Gir.BinOp.LSS:
                return ArithFactory.LtStrNodeGen.create(l, r);
            case Gir.BinOp.LEQ:
                return ArithFactory.LeStrNodeGen.create(l, r);
            case Gir.BinOp.GTR:
                return ArithFactory.GtStrNodeGen.create(l, r);
            default:
                return ArithFactory.GeStrNodeGen.create(l, r);
        }
    }

    private Bool equal(GoType lt, GoType rt, Gir.Expr lx, Gir.Expr rx, Supplier<Expr> ls, Supplier<Expr> rs) {
        GoType u = lt.u();
        boolean lnil = lx instanceof Gir.Expr.Nil;
        boolean rnil = rx instanceof Gir.Expr.Nil;
        if (lnil || rnil) {
            GoType other = (lnil ? rt : lt).u();
            Expr x = lnil ? rs.get() : ls.get();
            return other.kind == GoType.SLICE ? new Arith.IsNilSlice(x) : new Arith.IsNil(x);
        }
        if (lt.isInterface() != rt.isInterface()) {
            // Mixed comparison: the concrete operand is converted to the interface type.
            Expr l = lt.isInterface() ? ls.get() : new Ifaces.ToIface(lt, ls.get());
            Expr r = rt.isInterface() ? rs.get() : new Ifaces.ToIface(rt, rs.get());
            return new Arith.EqIface(l, r);
        }
        Expr l = ls.get();
        Expr r = rs.get();
        switch (u.kind) {
            case GoType.BOOL:
                return ArithFactory.EqBoolNodeGen.create(l, r);
            case GoType.STRING:
                return ArithFactory.EqStrNodeGen.create(l, r);
            case GoType.FLOAT32, GoType.FLOAT64:
                return ArithFactory.EqF64NodeGen.create(asF64(l), asF64(r));
            case GoType.COMPLEX64, GoType.COMPLEX128:
                return ArithFactory.EqComplexNodeGen.create(l, r);
            case GoType.POINTER, GoType.UNSAFE_POINTER:
                return ArithFactory.EqPtrNodeGen.create(l, r);
            case GoType.CHAN, GoType.FUNC, GoType.MAP:
                return ArithFactory.EqIdentityNodeGen.create(l, r);
            case GoType.INTERFACE:
                return new Arith.EqIface(l, r);
            case GoType.STRUCT, GoType.ARRAY:
                return new Arith.EqFlat(u, l, r);
            default:
                if (u.isInteger()) {
                    return ArithFactory.EqI64NodeGen.create(asI64(l), asI64(r));
                }
                throw new IllegalStateException("== on " + lt.key);
        }
    }

    private Expr addr(Gir.Expr.Addr a) {
        Gir.Expr x = a.x();
        if (x instanceof Gir.Expr.StructLit || x instanceof Gir.Expr.ArrayLit || x instanceof Gir.Expr.MapLit) {
            GoType t = ty(x);
            if (t.carrier() == GoType.C_FLAT) {
                return expr(x); // a struct or array literal is a fresh object: its own address
            }
            // &[]T{...}, &map[K]V{...}: a new variable of the slice or map type holding the value.
            return new Data.FlatLit(t, new Data.Init[] {init(t, 0, 0, 0, expr(x))});
        }
        if (x instanceof Gir.Expr.Local l) {
            int i = l.local();
            if (!boxed[i] && ltypes[i].carrier() != GoType.C_FLAT) {
                throw new IllegalStateException("address of local " + pkg.str(body.locals()[i].name())
                        + " that is not flagged address-taken");
            }
            return new N.ReadRef(slots[i]);
        }
        LocMk mk = locOf(x, null);
        if (mk == null) {
            throw new IllegalStateException("address of " + x.getClass().getSimpleName());
        }
        return new Mem.AddrOf(mk.make(0, 0, 0), ty(x));
    }

    private Expr index(Gir.Expr.Index ix) {
        GoType xt = ty(ix.x()).u();
        if (xt.kind == GoType.STRING) {
            return new Data.StrIndex(expr(ix.x()), i64(ix.index()), !ty(ix.index()).u().isUnsigned());
        }
        if (xt.kind == GoType.MAP && ix.commaOk()) {
            return new Data.MapGetOk(expr(ix.x()), expr(ix.index()), xt.mapKey, xt.elem, primKey(xt.mapKey));
        }
        GoType elem = xt.kind == GoType.MAP ? xt.elem : xt.kind == GoType.POINTER ? xt.elem.u().elem : xt.elem;
        return load(elem, indexLoc(ix, null).make(0, 0, 0));
    }

    private boolean unsignedIndex(Gir.Expr index) {
        return index != null && ty(index).u().isUnsigned();
    }

    /** The conversion that is the operand of the slice expression being built, if any. */
    private Gir.Expr slicedConversion;

    private Expr slice(Gir.Expr.Slice s) {
        GoType xt = ty(s.x()).u();
        // The operand first, then the indexes: the order their hoisted operations run in.
        Expr x = xt.kind == GoType.STRING || xt.kind == GoType.SLICE ? expr(s.x()) : null;
        if (xt.kind == GoType.POINTER && s.x() instanceof Gir.Expr.Convert) {
            slicedConversion = s.x();
        }
        LocMk base = x == null ? structBase(s.x(), null) : null;
        slicedConversion = null;
        I64 lo = s.lo() == null ? null : i64(s.lo());
        I64 hi = s.hi() == null ? null : i64(s.hi());
        I64 max = s.max() == null ? null : i64(s.max());
        int unsigned = (unsignedIndex(s.lo()) ? Data.UNSIGNED_LO : 0) | (unsignedIndex(s.hi()) ? Data.UNSIGNED_HI : 0)
                | (unsignedIndex(s.max()) ? Data.UNSIGNED_MAX : 0);
        switch (xt.kind) {
            case GoType.STRING:
                return new Data.StrSlice(x, lo, hi, unsigned);
            case GoType.SLICE:
                return new Data.SliceOfSlice(x, lo, hi, max, xt.elem, unsigned);
            default: {
                GoType at = xt.kind == GoType.POINTER ? xt.elem.u() : xt;
                return new Data.SliceOfArray(base.make(0, 0, 0), at.len, lo, hi, max, at.elem, unsigned);
            }
        }
    }

    private Expr typeAssert(Gir.Expr.TypeAssert ta) {
        GoType from = ty(ta.x());
        GoType target = ty(ta.target());
        Expr x = expr(ta.x());
        if (!from.isInterface()) {
            throw new Unsupported("type assertion on a type-parameter operand");
        }
        if (target.isInterface()) {
            return ta.commaOk() ? new Ifaces.AssertIfaceOk(x, target) : new Ifaces.AssertIface(x, from, target);
        }
        return ta.commaOk() ? new Ifaces.AssertConcreteOk(x, target)
                : typed(target, new Ifaces.AssertConcrete(x, from, target));
    }

    /**
     * {@code unsafe.Pointer(uintptr(p) + y)} and {@code unsafe.Pointer(uintptr(p) - y)} — the
     * pointer-arithmetic form of unsafe.Pointer rule (3), one expression — as {@code
     * unsafe.Add(p, ±y)}, or null for any other conversion. The two agree on every result
     * (the round trip resolves {@code base(p) + off + y} back into {@code p}'s referent or is
     * fatal with checkptr's message; a result inside another object is checkptr's "invalid
     * allocation" either way), operands evaluate in the same order, and the intermediate
     * integer is unobservable — but the round trip gives every referent a handle range
     * (Handles), which made {@code reflect}'s {@code add} the cost of every field access.
     */
    private Expr pointerArith(Gir.Expr.Convert c) {
        if (ty(c.type()).u().kind != GoType.UNSAFE_POINTER
                || !(c.x() instanceof Gir.Expr.Binary b)
                || b.op() != Gir.BinOp.ADD && b.op() != Gir.BinOp.SUB
                || !(b.x() instanceof Gir.Expr.Convert pc)
                || ty(pc.x()).u().kind != GoType.UNSAFE_POINTER
                || !ty(b.type()).isInteger() || ty(b.type()).bits() != 64
                || !ty(b.y()).isInteger()) {
            return null;
        }
        Expr p = expr(pc.x());
        I64 y = asI64(expr(b.y()));
        return new Unsafes.Add(p, b.op() == Gir.BinOp.ADD ? y : ArithFactory.NegI64NodeGen.create(y));
    }

    /** The conversion {@code to(x)}, {@code x} of type {@code from}. */
    private Expr convert(GoType from, GoType to, Gir.Expr x) {
        return convertNode(from, to, () -> to.isInterface() && !from.isInterface() ? value(x) : expr(x));
    }

    private Expr convertNode(GoType from, GoType to, Supplier<Expr> xs) {
        GoType f = from.u();
        GoType t = to.u();
        if (t.kind == GoType.INTERFACE) {
            return f.kind == GoType.INTERFACE ? xs.get() : new Ifaces.ToIface(from, xs.get());
        }
        Expr x = xs.get();
        if (t.isInteger()) {
            if (f.isInteger()) {
                return f.kind == t.kind ? x : wrap(t, asI64(x));
            } else if (f.kind == GoType.UNSAFE_POINTER) {
                return new Unsafes.PtrToInt(x);
            } else if (f.isFloat()) {
                F64 d = asF64(x);
                if (u64(t)) {
                    return new Arith.F64ToU64(d);
                } else if (t.bits() == 64) {
                    return new Arith.F64ToI64(d);
                } else if (t.kind == GoType.UINT32) {
                    // gc/amd64: uint32 takes the 64-bit conversion, every narrower target the
                    // 32-bit one (0x80000000 out of int32 range), then truncation.
                    return wrap(t, new Arith.F64ToI64(d));
                }
                return wrap(t, new Arith.F64ToI32(d));
            }
        } else if (t.isFloat()) {
            if (f.isInteger()) {
                I64 i = asI64(x);
                if (t.kind == GoType.FLOAT32) {
                    return u64(f) ? new Arith.U64ToF32(i) : new Arith.I64ToF32(i);
                }
                return u64(f) ? new Arith.U64ToF64(i) : new Arith.I64ToF64(i);
            } else if (f.isFloat()) {
                return t.kind == GoType.FLOAT32 && f.kind != GoType.FLOAT32 ? new Arith.RoundF32(asF64(x)) : x;
            }
        } else if (t.isComplex() && f.isComplex()) {
            return t.kind == GoType.COMPLEX64 && f.kind != GoType.COMPLEX64 ? new Arith.RoundC64(x) : x;
        } else if (t.kind == GoType.STRING) {
            if (f.isInteger()) {
                return new Data.RuneToStr(x);
            } else if (f.kind == GoType.SLICE) {
                return f.elem.u().kind == GoType.UINT8 ? new Data.BytesToStr(x) : new Data.RunesToStr(x);
            }
            return x;
        } else if (t.kind == GoType.SLICE && f.kind == GoType.STRING) {
            return t.elem.u().kind == GoType.UINT8 ? new Data.StrToBytes(x, t.elem) : new Data.StrToRunes(x, t.elem);
        } else if (t.kind == GoType.UNSAFE_POINTER && f.isInteger()) {
            return new Unsafes.IntToPtr(asI64(x));
        } else if (f.kind == GoType.SLICE && t.kind == GoType.ARRAY) {
            Mem.Aux aux = aux();
            return load(to, new Mem.PtrLoc(new Data.SliceToArrayPtr(x, t, true), to, 0, 0, 0, aux));
        } else if (f.kind == GoType.SLICE && t.kind == GoType.POINTER) {
            return new Data.SliceToArrayPtr(x, t.elem, false);
        } else if (t.kind == GoType.POINTER && f.kind == GoType.UNSAFE_POINTER) {
            // The checked identity of ADR-0015 decision 1 (the reverse direction is the identity).
            return new Unsafes.ToPtr(x, t.elem, false);
        }
        if (f.kind == t.kind) {
            return x;
        }
        if (f.kind == GoType.POINTER && t.kind == GoType.UNSAFE_POINTER
                || f.kind == GoType.UNSAFE_POINTER && t.kind == GoType.POINTER) {
            return x;
        }
        throw new Unsupported("conversion " + from.key + " -> " + to.key);
    }

    // ---------------------------------------------------------------- calls

    private FunctionUnit.Instance instanceOf(Gir.Expr.Inst in) {
        FunctionUnit u = funcUnit(in.fn());
        GoType[] targs = new GoType[in.targs().length];
        for (int i = 0; i < targs.length; i++) {
            targs[i] = ty(in.targs()[i]);
        }
        return u.instance(targs);
    }

    /** The function unit a Global/Ext expression names, or null if it is not a function. */
    private FunctionUnit funcUnit(Gir.Expr fn) {
        if (fn instanceof Gir.Expr.Global g) {
            Gir.Object o = sec.objects[g.obj()];
            return o.kind() == Gir.SymKind.FUNC ? pkg.func(o.fn()) : null;
        } else if (fn instanceof Gir.Expr.Ext x) {
            Gir.SymRef sym = sec.symRefs[x.sym()];
            PackageUnit u = pkg.packageOf(sym);
            Gir.Object o = u.sections().objects[u.objectNamed(pkg.str(sym.name()))];
            return o.kind() == Gir.SymKind.FUNC ? u.func(o.fn()) : null;
        }
        return null;
    }

    /** The statically known callee of a call's function operand, or null. */
    private FunctionUnit.Instance staticCallee(Gir.Expr fn) {
        if (fn instanceof Gir.Expr.Inst in) {
            return instanceOf(in);
        }
        FunctionUnit u = funcUnit(fn);
        return u == null ? null : u.instance(null);
    }

    private FunctionUnit methodUnit(int methodSym) {
        Gir.SymRef sym = sec.symRefs[methodSym];
        return pkg.packageOf(sym).funcNamed(pkg.str(sym.name()));
    }

    private FunctionUnit.Instance methodInstance(int methodSym, int recvType, int[] targIds) {
        FunctionUnit u = methodUnit(methodSym);
        GoType rt = ty(recvType);
        if (rt.kind == GoType.POINTER) {
            rt = rt.elem;
        }
        GoType[] recvArgs = rt.targs == null ? new GoType[0] : rt.targs;
        GoType[] targs = new GoType[recvArgs.length + targIds.length];
        System.arraycopy(recvArgs, 0, targs, 0, recvArgs.length);
        for (int i = 0; i < targIds.length; i++) {
            targs[recvArgs.length + i] = ty(targIds[i]);
        }
        return u.instance(targs);
    }

    /** The receiver-less signature of a method under the instantiation of a call. */
    private GoType methodSig(int methodSym, int recvType, int[] targIds) {
        FunctionUnit.Instance mi = methodInstance(methodSym, recvType, targIds);
        return mi.unit().pkg.type(mi.unit().func.sig(), mi.env);
    }

    private static Expr[] withRecv(Expr recv, Expr[] args) {
        Expr[] out = new Expr[args.length + 1];
        out[0] = recv;
        System.arraycopy(args, 0, out, 1, args.length);
        return out;
    }

    /** Argument nodes for a call of signature {@code sig}: copies, variadic packing, spreads. */
    private Expr[] args(Gir.Expr[] args, GoType sig, boolean spread) {
        GoType s = sig.u();
        int np = s.params.length;
        if (args.length == 1 && ty(args[0]).kind == GoType.TUPLE) {
            // f(g()): one multi-value operand supplies every parameter.
            GoType tuple = ty(args[0]);
            int slot = tempObject();
            int n = tuple.results.length;
            List<Expr> elems = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                Expr get = new Calls.TupleGet(new N.ReadRef(slot), i);
                if (i == 0) {
                    get = new N.Seq(new Stmt[] {new N.WriteRef(slot, expr(args[0]))}, get);
                }
                GoType et = tuple.results[i];
                elems.add(et.carrier() == GoType.C_FLAT ? new Mem.Copy(get) : get);
            }
            if (s.variadic) {
                GoType vt = s.params[np - 1];
                List<Expr> fixed = new ArrayList<>(elems.subList(0, Math.min(np - 1, n)));
                fixed.add(sliceOf(vt.u().elem, elems.subList(Math.min(np - 1, n), n)));
                return fixed.toArray(new Expr[0]);
            }
            return elems.toArray(new Expr[0]);
        }
        if (!s.variadic || spread) {
            Expr[] out = new Expr[args.length];
            for (int i = 0; i < args.length; i++) {
                out[i] = value(args[i]);
            }
            return out;
        }
        Expr[] out = new Expr[np];
        for (int i = 0; i < np - 1; i++) {
            out[i] = value(args[i]);
        }
        List<Expr> rest = new ArrayList<>();
        for (int i = np - 1; i < args.length; i++) {
            rest.add(expr(args[i]));
        }
        out[np - 1] = sliceOf(s.params[np - 1].u().elem, rest);
        return out;
    }

    /** A slice of the given element nodes (the variadic parameter); nil when there are none. */
    private Expr sliceOf(GoType elem, List<Expr> values) {
        if (values.isEmpty()) {
            return new N.ConstRef(Slice.NIL);
        }
        Data.Init[] inits = new Data.Init[values.size()];
        for (int i = 0; i < inits.length; i++) {
            inits[i] = init(elem, i * elem.nPrim(), i * elem.nRef(), i * elem.nByte(), values.get(i));
        }
        return new Data.SliceLit(elem, inits.length, inits);
    }

    private static Data.Init init(GoType t, int p, int r, int b, Expr v) {
        switch (t.carrier()) {
            case GoType.C_REF:
                return new Data.InitRef(r, v);
            case GoType.C_FLAT:
                return new Data.InitSub(t, p, r, b, v);
            default:
                return t.isByteLeaf() ? new Data.InitByte(b, raw(t, v)) : new Data.InitPrim(p, raw(t, v));
        }
    }

    private Expr call(Gir.Expr.Call c) {
        GoType sig = ty(c.fn());
        GoType result = ty(c.type());
        FunctionUnit.Instance callee = staticCallee(c.fn());
        if (callee != null) {
            return typed(result, at(new Calls.Call(callee, args(c.args(), sig, c.spread()), wrapper), c.pos()));
        }
        Expr fn = expr(c.fn());
        return typed(result, at(new Calls.CallClosure(fn, args(c.args(), sig, c.spread())), c.pos()));
    }

    /** {@code call} at position {@code pos} of this function's table (stack walks, CallTag). */
    private static <T extends N.CallRef> T at(T call, int pos) {
        call.setPos(pos);
        return call;
    }

    private static String methodKey(String name, String pkgPath) {
        return pkgPath.isEmpty() ? name : pkgPath + "." + name;
    }

    private static int methodIndex(GoType iface, String key) {
        GoType.IMethod[] ms = iface.u().imethods;
        for (int i = 0; i < ms.length; i++) {
            if (ms[i].key.equals(key)) {
                return i;
            }
        }
        throw new IllegalStateException("interface " + iface.key + " has no method " + key);
    }

    private static Method methodOf(GoType dyn, String key) {
        Method m = dyn.findMethod(key);
        if (m == null) {
            throw new IllegalStateException("type " + dyn.key + " has no method " + key);
        }
        return m;
    }

    private Expr ifaceCall(Gir.Expr.IfaceCall ic) {
        GoType rt = ty(ic.recv());
        GoType result = ty(ic.type());
        String key = methodKey(pkg.str(ic.name()), pkg.str(ic.pkg()));
        if (rt.isInterface()) {
            int index = methodIndex(rt, key);
            Expr recv = expr(ic.recv());
            Expr[] a = args(ic.args(), rt.u().imethods[index].sig, ic.spread());
            return typed(result, at(new Calls.IfaceCall(recv, rt, index, a, wrapper), ic.pos()));
        }
        // A type parameter instantiated with a concrete type: the method is known now (D6).
        Method m = methodOf(rt, key);
        GoType sig = dynamicSig(rt, key, ic.args().length);
        Expr recv = expr(ic.recv());
        Expr[] a = sig == null ? plainArgs(ic.args()) : args(ic.args(), sig, ic.spread());
        return typed(result, at(new Calls.Call(m::target, withRecv(new Calls.Adapt(m, recv), a), wrapper), ic.pos()));
    }

    /** No signature is recorded for a method reached through a type parameter. */
    private GoType dynamicSig(GoType rt, String key, int nargs) {
        return null;
    }

    private Expr[] plainArgs(Gir.Expr[] args) {
        Expr[] out = new Expr[args.length];
        for (int i = 0; i < args.length; i++) {
            out[i] = value(args[i]);
        }
        return out;
    }

    private static Expr[] argNodes(int from, int count) {
        Expr[] out = new Expr[count];
        for (int i = 0; i < count; i++) {
            out[i] = new N.Arg(from + i);
        }
        return out;
    }

    private RootCallTarget thunk(String what, Expr body) {
        return new Calls.ThunkRoot(lang, FrameDescriptor.newBuilder().build(), name + "-" + what, body)
                .getCallTarget();
    }

    private Expr methodValue(Gir.Expr.MethodVal mv) {
        FunctionUnit.Instance mi = methodInstance(mv.method(), mv.recvType(), mv.targs());
        GoType ft = ty(mv.type()).u();
        GoType recvT = ty(mv.recv());
        Expr recv = new Calls.EnvRead(0, 1);
        if (recvT.carrier() == GoType.C_FLAT) {
            recv = new Mem.Copy(recv);
        }
        RootCallTarget t = thunk("fm", new Calls.Call(mi, withRecv(recv, argNodes(1, ft.params.length)), true));
        return new Calls.Bind1(t, value(mv.recv()), false);
    }

    private Expr ifaceMethodValue(Gir.Expr.IfaceMethodVal mv) {
        GoType rt = ty(mv.recv());
        GoType ft = ty(mv.type()).u();
        String key = methodKey(pkg.str(mv.name()), pkg.str(mv.pkg()));
        Expr[] a = argNodes(1, ft.params.length);
        if (rt.isInterface()) {
            RootCallTarget t = thunk("fm",
                    new Calls.IfaceCall(new Calls.EnvRead(0, 1), rt, methodIndex(rt, key), a, true));
            return new Calls.Bind1(t, expr(mv.recv()), true);
        }
        Method m = methodOf(rt, key);
        RootCallTarget t = thunk("fm",
                new Calls.Call(m::target, withRecv(new Calls.Adapt(m, new Calls.EnvRead(0, 1)), a), true));
        return new Calls.Bind1(t, value(mv.recv()), false);
    }

    private Expr methodExpr(Gir.Expr.MethodExpr me) {
        GoType recvT = ty(me.recvType());
        GoType ft = ty(me.type()).u();
        Gir.SymRef sym = sec.symRefs[me.method()];
        String symName = pkg.str(sym.name());
        String mname = symName.substring(symName.lastIndexOf('.') + 1);
        boolean exported = Character.isUpperCase(mname.codePointAt(0));
        Method m;
        if (me.targs().length == 0) {
            m = methodOf(recvT, exported ? mname : pkg.str(sym.pkg()) + "." + mname);
        } else {
            // A method with type parameters of its own is not in the receiver type's method
            // set: bind the receiver's and the method's type arguments together.
            boolean pointer = recvT.kind == GoType.POINTER;
            m = new Method(mname, new int[0], symName.startsWith("(*"), pointer ? recvT.elem : recvT, pointer,
                    methodInstance(me.method(), me.recvType(), me.targs()), null);
        }
        RootCallTarget t = thunk("me", new Calls.Call(m::target,
                withRecv(new Calls.Adapt(m, new N.Arg(1)), argNodes(2, ft.params.length - 1)), true));
        return new N.ConstRef(new graalgo.go.values.Closure(t, null));
    }

    private Expr ifaceMethodExpr(Gir.Expr.IfaceMethodExpr me) {
        GoType it = ty(me.iface());
        GoType ft = ty(me.type()).u();
        String key = methodKey(pkg.str(me.name()), pkg.str(me.pkg()));
        if (!it.isInterface()) {
            // T.M of a type parameter T (the emitter sees an interface): this instance's T is
            // concrete, so the method expression is its method's, as for a method value.
            Method m = methodOf(it, key);
            RootCallTarget t = thunk("me", new Calls.Call(m::target,
                    withRecv(new Calls.Adapt(m, new N.Arg(1)), argNodes(2, ft.params.length - 1)), true));
            return new N.ConstRef(new graalgo.go.values.Closure(t, null));
        }
        RootCallTarget t = thunk("me",
                new Calls.IfaceCall(new N.Arg(1), it, methodIndex(it, key), argNodes(2, ft.params.length - 1),
                        true));
        return new N.ConstRef(new graalgo.go.values.Closure(t, null));
    }

    private Expr funcLit(Gir.Expr.FuncLit fl) {
        int[] caps = fl.captures();
        int[] capSlots = new int[caps.length];
        for (int i = 0; i < caps.length; i++) {
            int local = caps[i];
            if (!boxed[local] && ltypes[local].carrier() != GoType.C_FLAT) {
                throw new IllegalStateException("captured local " + pkg.str(body.locals()[local].name())
                        + " is not flagged as captured");
            }
            capSlots[i] = slots[local];
        }
        // gc: main.f.func1 for a literal in f, main.f.func1.func1 for one inside that literal.
        String litName = name + ".func" + (++litCount);
        Positions outer = positions;
        int at = fl.pos();
        Gir.FuncBody lb = fl.body();
        PackageUnit p = pkg;
        Positions litPositions = new Positions(litName, fl.wrapper(), lb.recv() < 0 && lb.params().length == 0,
                neverInlined(lb), () -> {
            Positions.Table t = outer.table();
            boolean ok = outer.valid(at);
            return decode(p, lb, ok ? t.sources()[at - 1] : null, ok ? t.lines()[at - 1] : 0);
        });
        Supplier<RootCallTarget> target = new Supplier<>() {
            private RootCallTarget built;

            @Override
            public synchronized RootCallTarget get() {
                if (built == null) {
                    built = rebuild(inst, fl.body(), litPositions, fl.wrapper(), caps.length, false).getCallTarget();
                }
                return built;
            }
        };
        return new Calls.MakeClosure(target, capSlots);
    }

    private Expr tupleConvert(Gir.Expr.TupleConvert tc) {
        GoType to = ty(tc.type());
        GoType from = ty(tc.x());
        int slot = tempObject();
        Expr[] elems = new Expr[to.results.length];
        for (int i = 0; i < elems.length; i++) {
            Expr get = new Calls.TupleGet(new N.ReadRef(slot), i);
            GoType ft = from.results[i];
            GoType tt = to.results[i];
            elems[i] = tt.isInterface() && !ft.isInterface() ? new Ifaces.ToIface(ft, get) : get;
        }
        return new N.Seq(new Stmt[] {new N.WriteRef(slot, expr(tc.x()))}, new Calls.Tuple(elems));
    }

    // ---------------------------------------------------------------- composite literals

    private Expr structLit(Gir.Expr.StructLit sl) {
        GoType t = ty(sl.type());
        Data.Init[] inits = new Data.Init[sl.fields().length];
        for (int i = 0; i < inits.length; i++) {
            Gir.FieldInit fi = sl.fields()[i];
            GoType cur = t.u();
            int p = 0;
            int r = 0;
            int b = 0;
            for (long index : fi.path()) {
                Field f = cur.fields[(int) index];
                p += f.primOff();
                r += f.refOff();
                b += f.byteOff();
                cur = f.type.u();
            }
            inits[i] = init(ty(fi.value()), p, r, b, expr(fi.value()));
        }
        return new Data.FlatLit(t, inits);
    }

    private Expr arrayLit(Gir.Expr.ArrayLit al) {
        GoType t = ty(al.type());
        GoType u = t.u();
        GoType elem = u.elem;
        int np = elem.nPrim();
        int nr = elem.nRef();
        int nb = elem.nByte();
        Data.Init[] inits = new Data.Init[al.elems().length];
        long len = 0;
        for (int i = 0; i < inits.length; i++) {
            Gir.Elem e = al.elems()[i];
            int at = (int) e.index();
            inits[i] = init(elem, at * np, at * nr, at * nb, expr(e.value()));
            len = Math.max(len, e.index() + 1);
        }
        if (u.kind == GoType.ARRAY) {
            return new Data.FlatLit(t, inits);
        }
        return new Data.SliceLit(elem, (int) len, inits);
    }

    private Expr mapLit(Gir.Expr.MapLit ml) {
        GoType t = ty(ml.type());
        GoType u = t.u();
        int slot = tempObject();
        List<Stmt> pre = new ArrayList<>();
        pre.add(new N.WriteRef(slot,
                new Data.MakeMap(u.mapKey, u.elem, new N.ConstI64(ml.entries().length))));
        aux();
        for (Gir.MapEntry e : ml.entries()) {
            Loc loc = primKey(u.mapKey)
                    ? new Mem.MapPutI(new N.ReadRef(slot), raw(u.mapKey, expr(e.key())), aux)
                    : new Mem.MapPutG(new N.ReadRef(slot), value(e.key()), u.mapKey, aux);
            pre.add(store(u.elem, loc, expr(e.value())));
        }
        return new N.Seq(pre.toArray(new Stmt[0]), new N.ReadRef(slot));
    }

    // ---------------------------------------------------------------- builtins

    /** A builtin call as an expression; {@code given} replaces the argument nodes (deferred calls). */
    private Expr builtin(Gir.Expr.BuiltinCall c, Expr[] given) {
        Gir.Expr[] a = c.args();
        Supplier<Expr> a0 = () -> given != null ? given[0] : expr(a[0]);
        Supplier<Expr> a1 = () -> given != null ? given[1] : expr(a[1]);
        GoType result = ty(c.type());
        switch (c.builtin()) {
            case Gir.Builtin.LEN, Gir.Builtin.CAP: {
                GoType xt = ty(a[0]).u();
                boolean cap = c.builtin() == Gir.Builtin.CAP;
                switch (xt.kind) {
                    case GoType.STRING:
                        return new Data.StrLen(a0.get());
                    case GoType.SLICE:
                        return cap ? new Data.SliceCap(a0.get()) : new Data.SliceLen(a0.get());
                    case GoType.MAP:
                        return new Data.MapLen(a0.get());
                    case GoType.CHAN:
                        return new Chans.ChanLen(a0.get(), cap);
                    case GoType.ARRAY:
                        return new N.EffectThenI64(a0.get(), xt.len);
                    default:
                        return new N.EffectThenI64(a0.get(), xt.elem.u().len);
                }
            }
            case Gir.Builtin.APPEND: {
                GoType st = result.u();
                GoType elem = st.elem;
                Expr s = a0.get();
                if (a.length == 1) {
                    return s;
                }
                if (c.spread()) {
                    return ty(a[1]).u().kind == GoType.STRING ? new Data.AppendStr(s, elem, a1.get())
                            : new Data.AppendSlice(s, elem, a1.get());
                }
                Expr[] vals = new Expr[a.length - 1];
                for (int i = 1; i < a.length; i++) {
                    vals[i - 1] = given != null ? given[i] : expr(a[i]);
                }
                switch (elem.carrier()) {
                    case GoType.C_REF:
                        return new Data.AppendRef(s, elem, vals);
                    case GoType.C_FLAT:
                        return new Data.AppendFlat(s, elem, vals);
                    default: {
                        I64[] raws = new I64[vals.length];
                        for (int i = 0; i < raws.length; i++) {
                            raws[i] = raw(elem, vals[i]);
                        }
                        return new Data.AppendPrim(s, elem, raws);
                    }
                }
            }
            case Gir.Builtin.COPY: {
                GoType dt = ty(a[0]).u();
                if (ty(a[1]).u().kind == GoType.STRING) {
                    return new Data.CopyStr(a0.get(), a1.get());
                }
                return new Data.CopySlice(a0.get(), a1.get(), dt.elem);
            }
            case Gir.Builtin.COMPLEX: {
                Expr n = new Arith.MakeComplex(asF64(a0.get()), asF64(a1.get()));
                return n;
            }
            case Gir.Builtin.REAL:
                return new Arith.Real(a0.get());
            case Gir.Builtin.IMAG:
                return new Arith.Imag(a0.get());
            case Gir.Builtin.MAKE: {
                GoType t = ty(c.targ()).u();
                I64 n0 = a.length > 0 ? asI64(a0.get()) : null;
                I64 n1 = a.length > 1 ? asI64(a1.get()) : null;
                switch (t.kind) {
                    case GoType.SLICE:
                        return new Data.MakeSlice(t.elem, n0, n1);
                    case GoType.MAP:
                        return new Data.MakeMap(t.mapKey, t.elem, n0);
                    default:
                        return new Chans.MakeChan(t.elem, n0);
                }
            }
            case Gir.Builtin.NEW: {
                GoType t = result.u().elem;
                if (a.length == 0) {
                    return new Mem.Zero(t);
                }
                return new Data.FlatLit(t, new Data.Init[] {init(t, 0, 0, 0, a0.get())});
            }
            case Gir.Builtin.MIN, Gir.Builtin.MAX: {
                boolean min = c.builtin() == Gir.Builtin.MIN;
                GoType u = result.u();
                Expr acc = a0.get();
                for (int i = 1; i < a.length; i++) {
                    Expr x = given != null ? given[i] : expr(a[i]);
                    if (u.isInteger()) {
                        I64 l = asI64(acc);
                        I64 r = asI64(x);
                        if (u64(u)) {
                            acc = min ? ArithFactory.MinU64NodeGen.create(l, r) : ArithFactory.MaxU64NodeGen.create(l, r);
                        } else {
                            acc = min ? ArithFactory.MinI64NodeGen.create(l, r) : ArithFactory.MaxI64NodeGen.create(l, r);
                        }
                    } else if (u.isFloat()) {
                        acc = min ? ArithFactory.MinF64NodeGen.create(asF64(acc), asF64(x))
                                : ArithFactory.MaxF64NodeGen.create(asF64(acc), asF64(x));
                    } else {
                        acc = min ? ArithFactory.MinStrNodeGen.create(acc, x) : ArithFactory.MaxStrNodeGen.create(acc, x);
                    }
                }
                return acc;
            }
            case Gir.Builtin.UNSAFE_ADD:
                return new Unsafes.Add(a0.get(), asI64(a1.get()));
            case Gir.Builtin.UNSAFE_SLICE:
                return new Unsafes.MakeSlice(a0.get(), asI64(a1.get()), ty(a[0]).u().elem);
            case Gir.Builtin.UNSAFE_SLICE_DATA:
                return new Unsafes.SliceData(a0.get());
            case Gir.Builtin.UNSAFE_STRING:
                return new Unsafes.MakeString(a0.get(), asI64(a1.get()));
            case Gir.Builtin.UNSAFE_STRING_DATA:
                return new Unsafes.StringData(a0.get());
            case Gir.Builtin.UNSAFE_SIZEOF:
                // Folded by the frontend unless the operand's type depends on a type parameter:
                // here it is instantiated, and its gc layout is the type's own (GG-0072).
                return new N.ConstI64(ty(a[0]).gcSize());
            case Gir.Builtin.UNSAFE_ALIGNOF:
                return new N.ConstI64(ty(a[0]).gcAlign());
            case Gir.Builtin.UNSAFE_OFFSETOF:
                return new N.ConstI64(offsetOf(a[0]));
            case Gir.Builtin.RECOVER:
                // A thunk's recover() (a deferred builtin other than recover: never reached) does
                // not recover; nor does recover() in a range-over-func body: the body runs inside
                // yield. `defer recover()` is Calls.RecoverThunkRoot.
                return inThunk || rangeFuncDepth > 0 ? new N.ConstRef(null) : new Calls.Recover();
            default: {
                Stmt s = builtinStmt(c, given);
                if (s != null) {
                    return new N.Seq(new Stmt[] {s}, new N.ConstRef(null));
                }
                throw new Unsupported("builtin " + Gir.Builtin.name(c.builtin()));
            }
        }
    }

    /** {@code unsafe.Offsetof(x.f)}: gc's offset of {@code f} in the struct {@code x}, through embedded structs. */
    private long offsetOf(Gir.Expr e) {
        if (!(e instanceof Gir.Expr.Field f)) {
            throw new IllegalStateException("unsafe.Offsetof of " + e.getClass().getSimpleName());
        }
        GoType t = ty(f.x()).u();
        if (t.kind == GoType.POINTER) {
            t = t.elem.u();
        }
        long off = 0;
        long[] path = f.path();
        for (int k = 0; k < path.length; k++) {
            t.gcSize();
            Field fld = t.fields[(int) path[k]];
            GoType ft = fld.type.u();
            // The offset is relative to the struct that holds f directly or through embedded
            // structs: a step through an embedded pointer starts over.
            off = k < path.length - 1 && ft.kind == GoType.POINTER ? 0 : off + fld.gcOff();
            t = ft.kind == GoType.POINTER && k < path.length - 1 ? ft.elem.u() : ft;
        }
        return off;
    }

    /** A builtin that is a statement (no value), or null. */
    private Stmt builtinStmt(Gir.Expr.BuiltinCall c, Expr[] given) {
        Gir.Expr[] a = c.args();
        Supplier<Expr> a0 = () -> given != null ? given[0] : expr(a[0]);
        switch (c.builtin()) {
            case Gir.Builtin.PRINT, Gir.Builtin.PRINTLN: {
                if (given == null && a.length == 1 && ty(a[0]).kind == GoType.TUPLE) {
                    // println(f()) with a multi-valued f: the results are the operands.
                    GoType[] ts = ty(a[0]).results;
                    int tuple = tempObject();
                    Expr[] xs = new Expr[ts.length];
                    for (int i = 0; i < ts.length; i++) {
                        xs[i] = new Calls.TupleGet(new N.ReadRef(tuple), i);
                    }
                    return new Ctl.Block(new Stmt[] {new N.WriteRef(tuple, expr(a[0])),
                            new Data.Print(ts, xs, c.builtin() == Gir.Builtin.PRINTLN)});
                }
                GoType[] ts = new GoType[a.length];
                Expr[] xs = new Expr[a.length];
                for (int i = 0; i < a.length; i++) {
                    ts[i] = ty(a[i]);
                    xs[i] = given != null ? given[i] : expr(a[i]);
                }
                return new Data.Print(ts, xs, c.builtin() == Gir.Builtin.PRINTLN);
            }
            case Gir.Builtin.PANIC: {
                GoType at = ty(a[0]);
                Expr v = given != null ? given[0] : at.isInterface() ? expr(a[0]) : new Ifaces.ToIface(at, value(a[0]));
                return new Calls.Panic(v);
            }
            case Gir.Builtin.CLOSE:
                return new Chans.Close(a0.get());
            case Gir.Builtin.DELETE: {
                GoType kt = ty(a[0]).u().mapKey;
                Expr m = a0.get();
                Expr k = given != null ? given[1] : expr(a[1]);
                return primKey(kt) ? new Data.MapDeleteI(m, raw(kt, k)) : new Data.MapDeleteG(m, k, kt);
            }
            case Gir.Builtin.CLEAR: {
                GoType t = ty(a[0]).u();
                return t.kind == GoType.MAP ? new Data.ClearMap(a0.get()) : new Data.ClearSlice(a0.get(), t.elem);
            }
            default:
                return null;
        }
    }

    // ---------------------------------------------------------------- statements

    private Stmt block(Gir.Stmt[] ss) {
        boolean scope = !notScope;
        notScope = false;
        boolean labels = false;
        for (Gir.Stmt s : ss) {
            if (s instanceof Gir.Stmt.Labeled l && gotoJumps[l.label()] != null) {
                labels = true;
            }
        }
        Stmt[] out = new Stmt[ss.length];
        if (!labels) {
            int[][] dead = !scope || KEEP_DEAD_SLOTS ? null : deadAfter(ss);
            // After each statement, one clear of its temporaries and of the locals dead there.
            List<Stmt> withClears = new ArrayList<>(ss.length + 2);
            List<Integer> clears = new ArrayList<>();
            for (int i = 0; i < ss.length; i++) {
                clears.clear();
                withClears.add(stmt(ss[i], clears));
                if (dead != null && dead[i] != null) {
                    Arrays.stream(dead[i]).forEach(clears::add);
                }
                if (!clears.isEmpty()) {
                    withClears.add(new N.ClearRefs(clears.stream().mapToInt(Integer::intValue).toArray()));
                }
            }
            return seq(withClears);
        }
        List<Jump> jumps = new ArrayList<>();
        List<Integer> at = new ArrayList<>();
        for (int i = 0; i < ss.length; i++) {
            if (ss[i] instanceof Gir.Stmt.Labeled l && gotoJumps[l.label()] != null) {
                jumps.add(gotoJumps[l.label()]);
                at.add(i);
            }
            out[i] = stmt(ss[i]);
        }
        int[] targetsOf = new int[at.size()];
        int[][] deadAt = new int[at.size()][];
        for (int i = 0; i < targetsOf.length; i++) {
            targetsOf[i] = at.get(i);
            deadAt[i] = declaredRefSlots(ss, targetsOf[i]);
        }
        return new Ctl.GotoBlock(out, jumps.toArray(new Jump[0]), targetsOf, deadAt, tempLong());
    }

    /**
     * Dead-slot clearing (truffle-design §4.4, truffle-audit F-8.2): the reference slots of the
     * locals that die after each statement of a list, or null when there are none. gc's
     * liveness maps let a dead pointer go; a frame slot would keep its object alive as long as
     * the frame lives (a server's main loop, a parked goroutine). Two cases, both by Go's
     * lexical scoping, which confines every reference to a local to its scope:
     *
     * <ul>
     *   <li>a local declared by statement {@code j} of this list itself ({@code :=},
     *       {@code var}, a {@code var ( ... )} group, {@link #declGroup}) is dead after the
     *       last statement of the list that references it;
     *   <li>a local declared inside statement {@code j} (an {@code if}/{@code for}/
     *       {@code switch} header, a nested block, a case clause) is dead after {@code j}.
     * </ul>
     *
     * <p>A later reference that re-executes (a loop) re-declares the local first, and every
     * declaration writes its slot. A captured or address-taken local's slot holds its box:
     * closures and pointers keep the box, the slot is only this frame's path to it. Not applied
     * to a list with {@code goto} targets: a backward jump can re-enter a statement after its
     * local's last use (such a list clears at each jump instead, {@link Ctl.GotoBlock}). A
     * {@code goto} out of a list leaves the scope of its locals, and no jump enters a list
     * from outside, so a list without targets is safe in a body with {@code goto}.
     * Parameters, results and the factory's temporaries are not cleared. References
     * come from the generated {@link GirLocals} visitor, so no reference kind is missed.
     */
    private int[][] deadAfter(Gir.Stmt[] ss) {
        int[][] dead = null;
        int[][] refs = new int[ss.length][];
        for (int j = 0; j < ss.length; j++) {
            Gir.Stmt s = unlabeled(ss[j]);
            int[] direct = directDecls(s);
            for (int x : direct) {
                if (isRefLocal(x)) {
                    int k = j;
                    for (int i = ss.length - 1; i > j; i--) {
                        if (refs[i] == null) {
                            refs[i] = localsOf(ss[i]);
                        }
                        if (Arrays.binarySearch(refs[i], x) >= 0) {
                            k = i;
                            break;
                        }
                    }
                    dead = addDead(dead, ss.length, k, slots[x]);
                }
            }
            if (direct == NO_LOCALS) {
                int[][][] d = {dead};
                final int at = j;
                declaredInside(s, x -> {
                    if (isRefLocal(x)) {
                        d[0] = addDead(d[0], ss.length, at, slots[x]);
                    }
                });
                dead = d[0];
            }
        }
        return dead;
    }

    private static final int[] NO_LOCALS = new int[0];

    private static Gir.Stmt unlabeled(Gir.Stmt s) {
        while (s instanceof Gir.Stmt.Labeled l) {
            s = l.stmt();
        }
        return s;
    }

    /** The locals a statement of a list declares into the list's own scope (not nested ones). */
    private static int[] directDecls(Gir.Stmt s) {
        return switch (unlabeled(s)) {
            case Gir.Stmt.Define d -> d.fresh();
            case Gir.Stmt.Var v -> v.locals();
            case Gir.Stmt.Block g when declGroup(g.stmts()) ->
                Arrays.stream(g.stmts()).flatMapToInt(v -> Arrays.stream(((Gir.Stmt.Var) v).locals())).toArray();
            default -> NO_LOCALS;
        };
    }

    /**
     * The sorted distinct reference slots of the locals declared inside {@code ss[from..]} at any
     * depth, plus those declared in nested scopes of {@code ss[..from-1]}: the locals that are
     * out of scope, or not yet declared, at the start of statement {@code from}. Null when there
     * are none or dead-slot clearing is off.
     */
    private int[] declaredRefSlots(Gir.Stmt[] ss, int from) {
        if (KEEP_DEAD_SLOTS) {
            return null;
        }
        java.util.TreeSet<Integer> out = new java.util.TreeSet<>();
        for (int j = 0; j < ss.length; j++) {
            int[] keep = j < from ? directDecls(ss[j]) : NO_LOCALS;
            declaredInside(ss[j], x -> {
                if (isRefLocal(x) && Arrays.stream(keep).noneMatch(k -> k == x)) {
                    out.add(slots[x]);
                }
            });
        }
        return out.isEmpty() ? null : out.stream().mapToInt(Integer::intValue).toArray();
    }

    /**
     * A {@code var ( ... )} group: the emitter lowers it to a block of {@code Var} statements
     * that is not a scope — its locals belong to the enclosing list.
     */
    private static boolean declGroup(Gir.Stmt[] ss) {
        return ss.length > 0 && Arrays.stream(ss).allMatch(x -> x instanceof Gir.Stmt.Var);
    }

    private static int[][] addDead(int[][] dead, int n, int at, int slot) {
        if (dead == null) {
            dead = new int[n][];
        }
        int[] cur = dead[at];
        if (cur == null) {
            dead[at] = new int[] {slot};
        } else if (Arrays.stream(cur).noneMatch(c -> c == slot)) {
            int[] grown = Arrays.copyOf(cur, cur.length + 1);
            grown[cur.length] = slot;
            dead[at] = grown;
        }
        return dead;
    }

    /** The sorted distinct locals a statement references (declarations and captures included). */
    private static int[] localsOf(Gir.Stmt s) {
        int[][] buf = {new int[8]};
        int[] n = {0};
        GirLocals.visit(s, x -> {
            if (n[0] == buf[0].length) {
                buf[0] = Arrays.copyOf(buf[0], n[0] * 2);
            }
            buf[0][n[0]++] = x;
        });
        return Arrays.stream(buf[0], 0, n[0]).sorted().distinct().toArray();
    }

    /** Every local declared inside {@code s} (headers, nested blocks, clauses, select cases). */
    private static void declaredInside(Gir.Stmt s, IntConsumer f) {
        walk(s, x -> {
            switch (x) {
                case Gir.Stmt.Define d -> Arrays.stream(d.fresh()).forEach(f);
                case Gir.Stmt.Var v -> Arrays.stream(v.locals()).forEach(f);
                case Gir.Stmt.Range r -> Arrays.stream(r.fresh()).forEach(f);
                case Gir.Stmt.TypeSwitch t -> {
                    for (Gir.TypeClause c : t.clauses()) {
                        if (c.local() >= 0) {
                            f.accept(c.local());
                        }
                    }
                }
                case Gir.Stmt.Select sel -> {
                    for (Gir.CommClause c : sel.clauses()) {
                        if (c.comm() != null) {
                            declaredInside(c.comm(), f);
                        }
                    }
                }
                default -> {
                }
            }
        });
    }

    /** The local's slot holds a reference (a box, or a reference-carrier value). */
    private boolean isRefLocal(int local) {
        return boxed[local] || kind(ltypes[local]) == FrameSlotKind.Object;
    }

    private Stmt seq(List<Stmt> ss) {
        return ss.size() == 1 ? ss.get(0) : new Ctl.Block(ss.toArray(new Stmt[0]));
    }

    /** One statement, with the operations gc evaluates ahead of it ({@link #hoist}). */
    private Stmt stmt(Gir.Stmt s) {
        return stmt(s, null);
    }

    /**
     * One statement; the reference temporaries it allocated ({@link #temp}) are dead once it
     * completes: they go to {@code clears} (the caller clears them after it), or, when that is
     * null, a clear follows the statement here.
     */
    private Stmt stmt(Gir.Stmt s, List<Integer> clears) {
        List<Stmt> savedHoist = hoist;
        int savedAhead = impureAhead;
        Gir.Expr savedExempt = exempt;
        List<Integer> savedTemps = stmtTemps;
        int n = countImpure(s);
        hoist = n > 0 ? new ArrayList<>() : null;
        impureAhead = n;
        exempt = null;
        stmtTemps = new ArrayList<>();
        Stmt body = stmt0(s);
        List<Stmt> ordered = hoist;
        List<Integer> temps = stmtTemps;
        hoist = savedHoist;
        impureAhead = savedAhead;
        exempt = savedExempt;
        stmtTemps = savedTemps;
        Stmt out = ordered == null || ordered.isEmpty() ? body : hoisted(ordered, body);
        // The statement's position (StatementTag, run-time error lines); a block or a label
        // is not a statement of its own, and a node that has one is a nested statement's.
        if (!(s instanceof Gir.Stmt.Block) && !(s instanceof Gir.Stmt.Labeled) && out.pos() == 0) {
            out.setPos(stmtPos(s));
        }
        if (temps.isEmpty() || KEEP_DEAD_SLOTS) {
            return out;
        }
        if (clears != null) {
            clears.addAll(temps);
            return out;
        }
        return new Ctl.Block(new Stmt[] {out, new N.ClearRefs(temps.stream().mapToInt(Integer::intValue).toArray())});
    }

    private static Stmt hoisted(List<Stmt> ordered, Stmt body) {
        ordered.add(body);
        return new Ctl.Block(ordered.toArray(new Stmt[0]));
    }

    /** The position of a GIR statement (every member has one). */
    private static int stmtPos(Gir.Stmt s) {
        return switch (s) {
            case Gir.Stmt.Expr x -> x.pos();
            case Gir.Stmt.Assign x -> x.pos();
            case Gir.Stmt.Define x -> x.pos();
            case Gir.Stmt.Var x -> x.pos();
            case Gir.Stmt.IncDec x -> x.pos();
            case Gir.Stmt.Send x -> x.pos();
            case Gir.Stmt.Go x -> x.pos();
            case Gir.Stmt.Defer x -> x.pos();
            case Gir.Stmt.Return x -> x.pos();
            case Gir.Stmt.Branch x -> x.pos();
            case Gir.Stmt.Labeled x -> x.pos();
            case Gir.Stmt.Block x -> x.pos();
            case Gir.Stmt.If x -> x.pos();
            case Gir.Stmt.Switch x -> x.pos();
            case Gir.Stmt.TypeSwitch x -> x.pos();
            case Gir.Stmt.Select x -> x.pos();
            case Gir.Stmt.For x -> x.pos();
            case Gir.Stmt.Range x -> x.pos();
        };
    }

    private Stmt stmt0(Gir.Stmt s) {
        switch (s) {
            case Gir.Stmt.Expr x: {
                if (x.x() instanceof Gir.Expr.BuiltinCall bc) {
                    Stmt b = builtinStmt(bc, null);
                    if (b != null) {
                        return b;
                    }
                }
                return new N.ExprStmt(rootExpr(x.x()));
            }
            case Gir.Stmt.Assign a:
                return assign(a);
            case Gir.Stmt.Define d:
                return define(d.lhs(), d.rhs(), d.fresh());
            case Gir.Stmt.Var v:
                return var(v);
            case Gir.Stmt.IncDec id: {
                List<Stmt> pre = new ArrayList<>();
                GoType t = ty(id.x());
                LV lv = lvalue(id.x(), pure(id.x()) ? null : pre);
                Supplier<Expr> one = () -> t.isInteger() ? new N.ConstI64(1) : t.isFloat() ? new N.ConstF64(1)
                        : new N.ConstRef(new Complex(1, 0));
                pre.add(lv.store(binary(id.inc() ? Gir.BinOp.ADD : Gir.BinOp.SUB, t, t, null, null, lv::load, one, t)));
                return seq(pre);
            }
            case Gir.Stmt.Send sn:
                return new Chans.Send(expr(sn.ch()), value(sn.value()));
            case Gir.Stmt.Go g:
                return new Calls.Go(prepared(g.call(), tempObject()));
            case Gir.Stmt.Defer d: {
                if (rangeFuncDepth > 0) {
                    // Attaches to the enclosing function (never open-coded: see the constructor).
                    return new graalgo.go.nodes.RangeFunc.Defer(prepared(d.call(), tempObject()), rangeDeferSlot);
                }
                if (!openDefers) {
                    return new Calls.Defer(prepared(d.call(), tempObject()));
                }
                int[] site = {tempObject(), tempObject()};
                deferSites.add(site);
                return new Calls.OpenDefer(prepared(d.call(), site[0]), deferSites.size() - 1, deferBits, site[1]);
            }
            case Gir.Stmt.Return r:
                return ret(r);
            case Gir.Stmt.Branch b:
                return branch(b);
            case Gir.Stmt.Labeled l: {
                pendingLabel = l.label();
                Stmt inner = stmt(l.stmt());
                if (pendingLabel == l.label()) {
                    // Not a loop/switch/select: a labeled block that `break L` may leave.
                    pendingLabel = -1;
                }
                return inner;
            }
            case Gir.Stmt.Block b: {
                int label = takeLabel();
                if (label < 0) {
                    notScope = true;
                    return block(b.stmts());
                }
                Target t = new Target(label, false);
                targets.push(t);
                notScope = true;
                Stmt inner = block(b.stmts());
                targets.pop();
                return t.brk == null ? inner : new Ctl.BreakTarget(inner, t.brk);
            }
            case Gir.Stmt.If i: {
                takeLabel();
                List<Stmt> out = new ArrayList<>();
                if (i.init() != null) {
                    out.add(stmt(i.init()));
                }
                Bool cond = bool(i.cond());
                Stmt then = block(i.then());
                Stmt els = i.else_() == null ? null : stmt(i.else_());
                out.add(new Ctl.If(cond, then, els));
                return seq(out);
            }
            case Gir.Stmt.Switch sw:
                return switchStmt(sw);
            case Gir.Stmt.TypeSwitch ts:
                return typeSwitch(ts);
            case Gir.Stmt.Select sel:
                return select(sel);
            case Gir.Stmt.For f:
                return forStmt(f);
            case Gir.Stmt.Range r:
                return range(r);
        }
    }

    private int takeLabel() {
        int l = pendingLabel;
        pendingLabel = -1;
        return l;
    }

    private Stmt branch(Gir.Stmt.Branch b) {
        switch (b.tok()) {
            case Gir.BranchTok.GOTO:
                return new Ctl.Throw(gotoJumps[b.label()]);
            case Gir.BranchTok.BREAK: {
                for (Target t : targets) {
                    if (b.label() < 0 || t.label == b.label()) {
                        if (t.brk == null) {
                            t.brk = new Jump();
                        }
                        return new Ctl.Throw(t.brk);
                    }
                }
                throw new IllegalStateException("break outside a breakable statement");
            }
            case Gir.BranchTok.CONTINUE: {
                for (Target t : targets) {
                    if (t.loop && (b.label() < 0 || t.label == b.label())) {
                        if (t.cont == null) {
                            t.cont = new Jump();
                        }
                        return new Ctl.Throw(t.cont);
                    }
                }
                throw new IllegalStateException("continue outside a loop");
            }
            default:
                throw new IllegalStateException("fallthrough outside the end of a switch clause");
        }
    }

    private Stmt assign(Gir.Stmt.Assign a) {
        Gir.Expr[] lhs = a.lhs();
        Gir.Expr[] rhs = a.rhs();
        if (a.op() != Gir.AssignOp.PLAIN) {
            List<Stmt> pre = new ArrayList<>();
            GoType t = ty(lhs[0]);
            LV lv = lvalue(lhs[0], pure(lhs[0]) && pure(rhs[0]) ? null : pre);
            int op = switch (a.op()) {
                case Gir.AssignOp.ADD -> Gir.BinOp.ADD;
                case Gir.AssignOp.SUB -> Gir.BinOp.SUB;
                case Gir.AssignOp.MUL -> Gir.BinOp.MUL;
                case Gir.AssignOp.QUO -> Gir.BinOp.QUO;
                case Gir.AssignOp.REM -> Gir.BinOp.REM;
                case Gir.AssignOp.AND -> Gir.BinOp.AND;
                case Gir.AssignOp.OR -> Gir.BinOp.OR;
                case Gir.AssignOp.XOR -> Gir.BinOp.XOR;
                case Gir.AssignOp.SHL -> Gir.BinOp.SHL;
                case Gir.AssignOp.SHR -> Gir.BinOp.SHR;
                default -> Gir.BinOp.AND_NOT;
            };
            pre.add(lv.store(binary(op, t, ty(rhs[0]), null, rhs[0], lv::load, () -> expr(rhs[0]), t)));
            return seq(pre);
        }
        return assignAll(lhs, rhs, null);
    }

    private Stmt define(Gir.Expr[] lhs, Gir.Expr[] rhs, int[] fresh) {
        return assignAll(lhs, rhs, fresh);
    }

    private static boolean contains(int[] xs, int x) {
        if (xs != null) {
            for (int v : xs) {
                if (v == x) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Stores {@code v} to target {@code e}: a declaration when {@code e} is a fresh local. */
    private Stmt storeTo(Gir.Expr e, int[] fresh, Expr v, List<Stmt> pre) {
        if (e instanceof Gir.Expr.Local l && contains(fresh, l.local())) {
            return declare(l.local(), v);
        }
        return lvalue(e, pre).store(v);
    }

    /**
     * {@code lhs = rhs} / {@code lhs := rhs} in all three shapes: single, one multi-value
     * operand, parallel.
     */
    private Stmt assignAll(Gir.Expr[] lhs, Gir.Expr[] rhs, int[] fresh) {
        List<Stmt> out = new ArrayList<>();
        if (lhs.length == 1 && rhs.length == 1) {
            boolean simple = pure(rhs[0]) && pure(lhs[0]) || lhs[0] instanceof Gir.Expr.Local
                    || lhs[0] instanceof Gir.Expr.Blank;
            List<Stmt> pre = simple ? null : out;
            if (lhs[0] instanceof Gir.Expr.Local l && contains(fresh, l.local())) {
                exempt = rhs[0];
                out.add(declare(l.local(), value(rhs[0])));
            } else {
                LV lv = lvalue(lhs[0], pre);
                if (out.isEmpty()) {
                    exempt = rhs[0]; // no operand of the target is read before the value
                }
                out.add(lv.store(storedValue(lhs[0], rhs[0])));
            }
            return seq(out);
        }
        if (rhs.length == 1) {
            // a, b = f() or a comma-ok form: the tuple, then element-wise stores.
            GoType tuple = ty(rhs[0]);
            boolean callResult = rhs[0] instanceof Gir.Expr.Call || rhs[0] instanceof Gir.Expr.MethodCall
                    || rhs[0] instanceof Gir.Expr.IfaceCall;
            List<LV> lvs = new ArrayList<>();
            for (Gir.Expr l : lhs) {
                lvs.add(l instanceof Gir.Expr.Local x && contains(fresh, x.local()) ? null : lvalue(l, out));
            }
            int slot = tempObject();
            if (out.isEmpty()) {
                exempt = rhs[0];
            }
            out.add(new N.WriteRef(slot, expr(rhs[0])));
            for (int i = 0; i < lhs.length; i++) {
                GoType et = tupleElem(tuple, i);
                Expr get = new Calls.TupleGet(new N.ReadRef(slot), i);
                Expr v = et.carrier() == GoType.C_FLAT && !callResult ? new Mem.Copy(get) : typed(et, get);
                out.add(lvs.get(i) == null ? declare(((Gir.Expr.Local) lhs[i]).local(), v) : lvs.get(i).store(v));
            }
            return seq(out);
        }
        // Parallel assignment: target operands, then every right-hand side, then the stores.
        boolean allFresh = true;
        for (Gir.Expr l : lhs) {
            allFresh &= l instanceof Gir.Expr.Local x && contains(fresh, x.local()) || l instanceof Gir.Expr.Blank;
        }
        if (allFresh) {
            for (int i = 0; i < lhs.length; i++) {
                out.add(storeTo(lhs[i], fresh, value(rhs[i]), null));
            }
            return seq(out);
        }
        List<LV> lvs = new ArrayList<>();
        for (Gir.Expr l : lhs) {
            lvs.add(l instanceof Gir.Expr.Local x && contains(fresh, x.local()) ? null : lvalue(l, out));
        }
        int[] tmp = new int[rhs.length];
        for (int i = 0; i < rhs.length; i++) {
            GoType t = ty(rhs[i]);
            tmp[i] = temp(t);
            out.add(writeSlot(tmp[i], t, value(rhs[i])));
        }
        for (int i = 0; i < lhs.length; i++) {
            Expr v = readSlot(tmp[i], ty(rhs[i]));
            out.add(lvs.get(i) == null ? declare(((Gir.Expr.Local) lhs[i]).local(), v) : lvs.get(i).store(v));
        }
        return seq(out);
    }

    /** The node to store for {@code rhs} into target {@code lhs}: copy-in targets need no copy. */
    private Expr storedValue(Gir.Expr lhs, Gir.Expr rhs) {
        boolean copiesIn = ty(rhs).carrier() == GoType.C_FLAT && !(lhs instanceof Gir.Expr.Blank);
        return copiesIn ? expr(rhs) : value(rhs);
    }

    private static GoType tupleElem(GoType tuple, int i) {
        return tuple.results[i];
    }

    private Stmt var(Gir.Stmt.Var v) {
        int[] locals = v.locals();
        Gir.Expr[] values = v.values();
        List<Stmt> out = new ArrayList<>();
        if (values.length == 0) {
            for (int l : locals) {
                out.add(declare(l, null));
            }
        } else if (values.length == locals.length) {
            for (int i = 0; i < locals.length; i++) {
                if (locals.length == 1) {
                    exempt = values[0];
                }
                out.add(declare(locals[i], value(values[i])));
            }
        } else {
            GoType tuple = ty(values[0]);
            int slot = tempObject();
            out.add(new N.WriteRef(slot, rootExpr(values[0])));
            for (int i = 0; i < locals.length; i++) {
                GoType et = tupleElem(tuple, i);
                Expr get = new Calls.TupleGet(new N.ReadRef(slot), i);
                out.add(declare(locals[i], et.carrier() == GoType.C_FLAT ? new Mem.Copy(get) : typed(et, get)));
            }
        }
        return seq(out);
    }

    private Stmt ret(Gir.Stmt.Return r) {
        int[] rs = body.results();
        Gir.Expr[] xs = r.results();
        List<Stmt> out = new ArrayList<>();
        if (xs.length == 1 && rs.length == 1) {
            out.add(assignLocal(rs[0], rootExpr(xs[0])));
        } else if (xs.length == 1 && rs.length > 1) {
            GoType tuple = ty(xs[0]);
            int slot = tempObject();
            out.add(new N.WriteRef(slot, rootExpr(xs[0])));
            for (int i = 0; i < rs.length; i++) {
                out.add(assignLocal(rs[i], typed(tupleElem(tuple, i), new Calls.TupleGet(new N.ReadRef(slot), i))));
            }
        } else if (xs.length > 1) {
            int[] tmp = new int[xs.length];
            for (int i = 0; i < xs.length; i++) {
                GoType t = ty(xs[i]);
                tmp[i] = temp(t);
                out.add(writeSlot(tmp[i], t, value(xs[i])));
            }
            for (int i = 0; i < xs.length; i++) {
                out.add(assignLocal(rs[i], readSlot(tmp[i], ty(xs[i]))));
            }
        }
        out.add(new Ctl.Throw(Jump.RETURN));
        return seq(out);
    }

    /** The function and arguments of a {@code defer}/{@code go} call, evaluated at the statement. */
    private Calls.Prepared prepared(Gir.Expr call, int targetSlot) {
        switch (call) {
            case Gir.Expr.Call c: {
                GoType sig = ty(c.fn());
                FunctionUnit.Instance callee = staticCallee(c.fn());
                if (callee != null) {
                    return new Calls.PrepStatic(targetSlot, callee, args(c.args(), sig, c.spread()));
                }
                Expr fn = expr(c.fn());
                return new Calls.PrepClosure(targetSlot, fn, args(c.args(), sig, c.spread()));
            }
            case Gir.Expr.MethodCall mc:
                return new Calls.PrepStatic(targetSlot, methodInstance(mc.method(), mc.recvType(), mc.targs()),
                        withRecv(value(mc.recv()),
                                args(mc.args(), methodSig(mc.method(), mc.recvType(), mc.targs()), mc.spread())));
            case Gir.Expr.IfaceCall ic: {
                GoType rt = ty(ic.recv());
                String key = methodKey(pkg.str(ic.name()), pkg.str(ic.pkg()));
                if (rt.isInterface()) {
                    int index = methodIndex(rt, key);
                    return new Calls.PrepIface(targetSlot, expr(ic.recv()), rt, index,
                            args(ic.args(), rt.u().imethods[index].sig, ic.spread()));
                }
                Method m = methodOf(rt, key);
                return new Calls.PrepStatic(targetSlot, m::target,
                        withRecv(new Calls.Adapt(m, expr(ic.recv())), plainArgs(ic.args())));
            }
            case Gir.Expr.BuiltinCall bc: {
                // The arguments are evaluated now; a generated thunk applies the builtin later.
                Gir.Expr[] a = bc.args();
                Expr[] now = new Expr[a.length];
                Expr[] later = new Expr[a.length];
                for (int i = 0; i < a.length; i++) {
                    GoType t = ty(a[i]);
                    now[i] = bc.builtin() == Gir.Builtin.PANIC && !t.isInterface() ? new Ifaces.ToIface(t, value(a[i]))
                            : value(a[i]);
                    later[i] = typed(t, new N.Arg(i + 1));
                }
                RootCallTarget t;
                if (bc.builtin() == Gir.Builtin.RECOVER) {
                    t = new Calls.RecoverThunkRoot(lang, name + "-defer").getCallTarget();
                } else {
                    boolean saved = inThunk;
                    inThunk = true;
                    t = thunk("defer", builtin(bc, later));
                    inThunk = saved;
                }
                return new Calls.PrepStatic(targetSlot, () -> t, now);
            }
            default:
                throw new IllegalStateException("defer/go of " + call.getClass().getSimpleName());
        }
    }

    // ---------------------------------------------------------------- switch, select

    /** The body of clause {@code i}; a trailing {@code fallthrough} chains the next clause's body. */
    private Stmt clauseBody(Gir.CaseClause[] clauses, int i) {
        Gir.Stmt[] b = clauses[i].body();
        if (b.length > 0 && b[b.length - 1] instanceof Gir.Stmt.Branch br && br.tok() == Gir.BranchTok.FALLTHROUGH) {
            Gir.Stmt[] head = java.util.Arrays.copyOf(b, b.length - 1);
            return new Ctl.Block(new Stmt[] {block(head), clauseBody(clauses, i + 1)});
        }
        return block(b);
    }

    private Stmt switchStmt(Gir.Stmt.Switch sw) {
        Target target = new Target(takeLabel(), false);
        targets.push(target);
        List<Stmt> out = new ArrayList<>();
        if (sw.init() != null) {
            out.add(stmt(sw.init()));
        }
        GoType tagT = sw.tag() == null ? null : ty(sw.tag());
        int tagSlot = -1;
        if (sw.tag() != null) {
            tagSlot = temp(tagT);
            out.add(writeSlot(tagSlot, tagT, inPlace(sw.tag())));
        }
        Gir.CaseClause[] cs = sw.clauses();
        Stmt chain = null;
        for (int i = 0; i < cs.length; i++) {
            if (cs[i].isDefault()) {
                chain = clauseBody(cs, i);
            }
        }
        for (int i = cs.length - 1; i >= 0; i--) {
            if (cs[i].isDefault()) {
                continue;
            }
            Bool cond = null;
            for (Gir.Expr e : cs[i].exprs()) {
                Bool one;
                if (sw.tag() == null) {
                    one = bool(e);
                } else {
                    int slot = tagSlot;
                    one = equal(tagT, ty(e), sw.tag(), e, () -> readSlot(slot, tagT), () -> inPlace(e));
                }
                cond = cond == null ? one : new Arith.OrOr(cond, one);
            }
            chain = new Ctl.If(cond, clauseBody(cs, i), chain);
        }
        if (chain != null) {
            out.add(chain);
        }
        targets.pop();
        Stmt all = seq(out.isEmpty() ? List.of(new Ctl.Block(new Stmt[0])) : out);
        return target.brk == null ? all : new Ctl.BreakTarget(all, target.brk);
    }

    private Stmt typeSwitch(Gir.Stmt.TypeSwitch ts) {
        Target target = new Target(takeLabel(), false);
        targets.push(target);
        List<Stmt> out = new ArrayList<>();
        if (ts.init() != null) {
            out.add(stmt(ts.init()));
        }
        GoType xt = ty(ts.x());
        if (!xt.isInterface()) {
            throw new Unsupported("type switch on a type-parameter operand");
        }
        int slot = tempObject();
        out.add(new N.WriteRef(slot, inPlace(ts.x())));
        Gir.TypeClause[] cs = ts.clauses();
        Stmt chain = null;
        for (Gir.TypeClause c : cs) {
            if (c.isDefault()) {
                chain = typeClauseBody(c, slot, null);
            }
        }
        for (int i = cs.length - 1; i >= 0; i--) {
            Gir.TypeClause c = cs[i];
            if (c.isDefault()) {
                continue;
            }
            Bool cond = null;
            GoType single = null;
            for (int id : c.types()) {
                Bool one;
                if (id == 0) {
                    one = new Arith.IsNil(new N.ReadRef(slot));
                } else {
                    GoType t = ty(id);
                    one = t.isInterface() ? new Ifaces.TypeImplements(new N.ReadRef(slot), t)
                            : new Ifaces.TypeIs(new N.ReadRef(slot), t);
                    single = c.types().length == 1 && !t.isInterface() ? t : null;
                }
                cond = cond == null ? one : new Arith.OrOr(cond, one);
            }
            chain = new Ctl.If(cond, typeClauseBody(c, slot, single), chain);
        }
        if (chain != null) {
            out.add(chain);
        }
        targets.pop();
        Stmt all = seq(out);
        return target.brk == null ? all : new Ctl.BreakTarget(all, target.brk);
    }

    private Stmt typeClauseBody(Gir.TypeClause c, int slot, GoType concrete) {
        Stmt b = block(c.body());
        if (c.local() < 0) {
            return b;
        }
        Expr v;
        if (concrete != null) {
            Expr data = new Ifaces.Data(new N.ReadRef(slot));
            v = concrete.carrier() == GoType.C_FLAT ? new Mem.Copy(data) : typed(concrete, data);
        } else {
            v = new N.ReadRef(slot);
        }
        return new Ctl.Block(new Stmt[] {declare(c.local(), v), b});
    }

    private Stmt select(Gir.Stmt.Select sel) {
        Target target = new Target(takeLabel(), false);
        targets.push(target);
        Gir.CommClause[] cs = sel.clauses();
        int valueSlot = tempObject();
        int okSlot = fdb.addSlot(FrameSlotKind.Static, null, null);
        int indexSlot = tempLong();
        List<Expr> chans = new ArrayList<>();
        List<Expr> sends = new ArrayList<>();
        List<Stmt> bodies = new ArrayList<>();
        Stmt defaultBody = null;
        for (Gir.CommClause c : cs) {
            if (c.isDefault()) {
                defaultBody = block(c.body());
                continue;
            }
            List<Stmt> b = new ArrayList<>();
            switch (c.comm()) {
                case Gir.Stmt.Send s -> {
                    chans.add(expr(s.ch()));
                    sends.add(value(s.value()));
                }
                case Gir.Stmt.Expr x -> {
                    chans.add(expr(((Gir.Expr.Recv) x.x()).ch()));
                    sends.add(null);
                }
                case Gir.Stmt.Assign a -> {
                    chans.add(expr(recvOf(a.rhs()[0]).ch()));
                    sends.add(null);
                    recvStores(a.lhs(), null, a.rhs()[0], valueSlot, okSlot, b);
                }
                case Gir.Stmt.Define d -> {
                    chans.add(expr(recvOf(d.rhs()[0]).ch()));
                    sends.add(null);
                    recvStores(d.lhs(), d.fresh(), d.rhs()[0], valueSlot, okSlot, b);
                }
                default -> throw new IllegalStateException("select communication " + c.comm());
            }
            b.add(block(c.body()));
            bodies.add(seq(b));
        }
        Stmt chain = defaultBody;
        for (int i = bodies.size() - 1; i >= 0; i--) {
            chain = new Ctl.If(ArithFactory.EqI64NodeGen.create(new N.ReadI64(indexSlot), new N.ConstI64(i)),
                    bodies.get(i), chain);
        }
        List<Stmt> out = new ArrayList<>();
        out.add(new N.WriteI64(indexSlot, new Chans.Select(chans.toArray(new Expr[0]), sends.toArray(new Expr[0]),
                defaultBody != null, valueSlot, okSlot)));
        if (chain != null) {
            out.add(chain);
        }
        targets.pop();
        Stmt all = seq(out);
        return target.brk == null ? all : new Ctl.BreakTarget(all, target.brk);
    }

    /** The receive of a select communication, under the implicit conversion the frontend adds. */
    private static Gir.Expr.Recv recvOf(Gir.Expr rhs) {
        return switch (rhs) {
            case Gir.Expr.Recv r -> r;
            case Gir.Expr.Convert c -> recvOf(c.x());
            case Gir.Expr.TupleConvert c -> recvOf(c.x());
            default -> throw new IllegalStateException("select receive " + rhs.getClass().getSimpleName());
        };
    }

    private void recvStores(Gir.Expr[] lhs, int[] fresh, Gir.Expr rhs, int valueSlot, int okSlot, List<Stmt> out) {
        Gir.Expr.Recv r = recvOf(rhs);
        GoType elem = ty(r.ch()).u().elem;
        Expr raw = new N.ReadRef(valueSlot);
        Expr received = elem.carrier() == GoType.C_FLAT ? new Mem.Copy(raw) : typed(elem, raw);
        // The value's target type: the element type unless the frontend wrapped the receive.
        GoType to = ty(rhs);
        if (to.kind == GoType.TUPLE) {
            to = to.results[0];
        }
        Expr v = rhs == r ? received : convertNode(elem, to, () -> received);
        out.add(storeTo(lhs[0], fresh, v, null));
        if (lhs.length > 1) {
            out.add(storeTo(lhs[1], fresh, new N.ReadBool(okSlot), null));
        }
    }

    // ---------------------------------------------------------------- loops

    private Stmt forStmt(Gir.Stmt.For f) {
        Target target = new Target(takeLabel(), true);
        List<Stmt> out = new ArrayList<>();
        if (f.init() != null) {
            out.add(stmt(f.init()));
        }
        Bool cond = f.cond() == null ? null : bool(f.cond());
        targets.push(target);
        Stmt b = block(f.body());
        targets.pop();
        List<Stmt> post = new ArrayList<>();
        for (int local : f.perIter()) {
            // Go 1.22: each iteration has its own copy of a loop variable that escapes.
            boolean escapes = (body.locals()[local].flags() & (8 | 16)) != 0;
            if (escapes) {
                post.add(new N.WriteRef(slots[local], new Mem.Copy(new N.ReadRef(slots[local]))));
            }
        }
        // Everything the body declares is out of scope at the back-edge, which `continue` reaches
        // past the clears deadAfter puts after each statement: cleared here, which it runs.
        int[] bodyRefs = declaredRefSlots(f.body(), 0);
        if (bodyRefs != null) {
            post.add(new N.ClearRefs(bodyRefs));
        }
        if (f.post() != null) {
            post.add(stmt(f.post()));
        }
        int idx = -1;
        I64 limit = null;
        if (counted(f)) {
            Gir.Expr.Binary c = (Gir.Expr.Binary) f.cond();
            idx = slots[((Gir.Expr.Local) c.x()).local()];
            limit = asI64(expr(c.y()));
        }
        out.add(new Ctl.For(cond, b, post.isEmpty() ? null : seq(post), target.brk, target.cont, idx, limit));
        return seq(out);
    }

    /**
     * {@code for ...; i < X; i++ {...}} over a signed integer variable {@code i} held in its
     * frame slot, where the body assigns neither {@code i} nor anything {@code X} reads: X is
     * constants, such variables, {@code len} of such slice, string or array variables, and
     * sums and differences of those. Then {@code i < X} is the loop's only test and X is the
     * same at every test, which is what lets compiled code strip-mine the loop ({@link Ctl.For}).
     */
    private boolean counted(Gir.Stmt.For f) {
        if (!(f.cond() instanceof Gir.Expr.Binary c) || c.op() != Gir.BinOp.LSS
                || !(c.x() instanceof Gir.Expr.Local i) || boxed[i.local()]) {
            return false;
        }
        GoType t = ltypes[i.local()];
        if (!t.isInteger() || t.isUnsigned() || !(f.post() instanceof Gir.Stmt.IncDec p) || !p.inc()
                || !(p.x() instanceof Gir.Expr.Local pi) || pi.local() != i.local()) {
            return false;
        }
        boolean[] written = new boolean[body.locals().length];
        walk(f.body(), s -> assigned(s, written));
        return !written[i.local()] && invariant(c.y(), written);
    }

    private boolean invariant(Gir.Expr e, boolean[] written) {
        return switch (e) {
            case Gir.Expr.Const x -> true;
            case Gir.Expr.Local x -> !boxed[x.local()] && !written[x.local()];
            case Gir.Expr.Binary x -> (x.op() == Gir.BinOp.ADD || x.op() == Gir.BinOp.SUB) && ty(x).isInteger()
                    && invariant(x.x(), written) && invariant(x.y(), written);
            case Gir.Expr.BuiltinCall x -> x.builtin() == Gir.Builtin.LEN && x.args().length == 1
                    && x.args()[0] instanceof Gir.Expr.Local l && lenFixed(ty(l)) && invariant(l, written);
            default -> false;
        };
    }

    /** {@code len} of a variable of this type changes only when the variable is assigned. */
    private static boolean lenFixed(GoType t) {
        int k = t.u().kind;
        return k == GoType.SLICE || k == GoType.STRING || k == GoType.ARRAY;
    }

    /** Marks the locals statement {@code s} itself assigns (not those of nested statements). */
    private static void assigned(Gir.Stmt s, boolean[] written) {
        switch (s) {
            case Gir.Stmt.Assign x -> lhsLocals(x.lhs(), written);
            case Gir.Stmt.Define x -> lhsLocals(x.lhs(), written);
            case Gir.Stmt.IncDec x -> lhsLocals(new Gir.Expr[] {x.x()}, written);
            case Gir.Stmt.Range x -> lhsLocals(new Gir.Expr[] {x.key(), x.value()}, written);
            case Gir.Stmt.Select x -> {
                for (Gir.CommClause c : x.clauses()) {
                    if (c.comm() != null) {
                        assigned(c.comm(), written);
                    }
                }
            }
            default -> {
            }
        }
    }

    private static void lhsLocals(Gir.Expr[] lhs, boolean[] written) {
        for (Gir.Expr e : lhs) {
            if (e instanceof Gir.Expr.Local l) {
                written[l.local()] = true;
            }
        }
    }

    private Stmt loop(Target target, Bool cond, List<Stmt> prelude, Gir.Stmt[] bodyStmts, Stmt post) {
        return loop(target, cond, prelude, bodyStmts, post, -1, null);
    }

    /** {@code idx}, {@code limit}: a counted loop over a factory temp (see {@link Ctl.For}). */
    private Stmt loop(Target target, Bool cond, List<Stmt> prelude, Gir.Stmt[] bodyStmts, Stmt post, int idx,
            I64 limit) {
        targets.push(target);
        Stmt b = block(bodyStmts);
        targets.pop();
        // `continue` must still run the post statement: it targets the user body only.
        Stmt inner = target.cont == null ? b : new Ctl.BreakTarget(b, target.cont);
        prelude.add(inner);
        // As forStmt's: the body's locals are dead at the back-edge, `continue` included.
        return new Ctl.For(cond, seq(prelude), afterIteration(declaredRefSlots(bodyStmts, 0), post), target.brk, null,
                idx, limit);
    }

    /**
     * The reference slots of the variables a go1.22 range statement declares per iteration, or
     * null: they are dead at the end of each iteration (the next one declares them afresh), and
     * a slot still holding the last iteration's value at the back-edge makes the loop header
     * merge two different objects — escape analysis then materializes every iteration's copy
     * of a struct value ({@code for _, v := range structs}). {@link #deadAfter} clears them only
     * after the whole loop.
     */
    private int[] iterationRefs(Gir.Stmt.Range r) {
        if (!r.define() || !r.perIter() || KEEP_DEAD_SLOTS) {
            return null;
        }
        int[] refs = Arrays.stream(r.fresh()).filter(this::isRefLocal).map(x -> slots[x]).toArray();
        return refs.length == 0 ? null : refs;
    }

    /** {@code post} (null: none) preceded by clearing {@code refs} ({@link #iterationRefs}). */
    private static Stmt afterIteration(int[] refs, Stmt post) {
        if (refs == null) {
            return post;
        }
        N.ClearRefs clear = new N.ClearRefs(refs);
        return post == null ? clear : new Ctl.Block(new Stmt[] {clear, post});
    }

    private Stmt rangeVar(Gir.Stmt.Range r, Gir.Expr target, Expr v) {
        return storeTo(target, r.define() && r.perIter() ? r.fresh() : null, v, null);
    }

    private static boolean used(Gir.Expr e) {
        return e != null && !(e instanceof Gir.Expr.Blank);
    }

    /** Range over a function: see {@link graalgo.go.nodes.RangeFunc}. */
    private Stmt rangeFunc(Gir.Stmt.Range r, Target target, GoType seqType) {
        GoType[] yp = seqType.params[0].u().params;
        int keySlot = yp.length > 0 ? tempObject() : -1;
        int valueSlot = yp.length > 1 ? tempObject() : -1;
        List<Stmt> body = new ArrayList<>();
        if (used(r.key())) {
            body.add(rangeVar(r, r.key(), iterValue(yp[0], keySlot)));
        }
        if (used(r.value())) {
            body.add(rangeVar(r, r.value(), iterValue(yp[1], valueSlot)));
        }
        boolean[] defers = new boolean[1];
        walk(r.body(), s -> defers[0] |= s instanceof Gir.Stmt.Defer);
        if (defers[0] && rangeDeferSlot < 0) {
            rangeDeferSlot = tempObject();
        }
        rangeFuncDepth++;
        targets.push(target);
        body.add(block(r.body()));
        targets.pop();
        rangeFuncDepth--;
        RootCallTarget yield = new graalgo.go.nodes.RangeFunc.YieldRoot(lang, name + "-range" + (++rangeCount),
                positions, (int) r.pos(), seq(body), keySlot, valueSlot, target.brk, target.cont).getCallTarget();
        return new graalgo.go.nodes.RangeFunc(inPlace(r.x()), yield, defers[0] ? rangeDeferSlot : -1);
    }

    /** A yield argument from its slot: a struct/array value is copied into the variable. */
    private static Expr iterValue(GoType t, int slot) {
        Expr e = new N.ReadRef(slot);
        return t.carrier() == GoType.C_FLAT ? new Mem.Copy(e) : typed(t, e);
    }

    private Stmt range(Gir.Stmt.Range r) {
        if (!r.define() || r.perIter()) {
            return iteration(r);
        }
        // Before go1.22 (the file's language version) the variables a range defines are one
        // per loop: declared once, then assigned by every iteration (BUG-0192).
        List<Stmt> out = new ArrayList<>();
        for (int local : r.fresh()) {
            out.add(declare(local, null));
        }
        out.add(iteration(r));
        return seq(out);
    }

    /** The loop of range statement {@code r}. */
    private Stmt iteration(Gir.Stmt.Range r) {
        Target target = new Target(takeLabel(), true);
        GoType xt = ty(r.x()).u();
        List<Stmt> out = new ArrayList<>();
        List<Stmt> pre = new ArrayList<>();
        int idx = tempLong();
        Supplier<I64> readIdx = () -> new N.ReadI64(idx);
        int[] perIter = iterationRefs(r);
        Supplier<Stmt> inc = () -> afterIteration(perIter,
                new N.WriteI64(idx, ArithFactory.AddI64NodeGen.create(readIdx.get(), new N.ConstI64(1))));
        aux();
        switch (xt.kind) {
            case GoType.SLICE: {
                int s = tempObject();
                int len = tempLong();
                out.add(new N.WriteRef(s, inPlace(r.x())));
                out.add(new N.WriteI64(len, new Data.SliceLen(new N.ReadRef(s))));
                out.add(new N.WriteI64(idx, new N.ConstI64(0)));
                if (used(r.key())) {
                    pre.add(rangeVar(r, r.key(), readIdx.get()));
                }
                if (used(r.value())) {
                    Loc loc = new Mem.SliceLoc(new N.ReadRef(s), readIdx.get(), xt.elem, 0, 0, 0, aux, true);
                    pre.add(rangeVar(r, r.value(), load(xt.elem, loc)));
                }
                out.add(loop(target, ArithFactory.LtI64NodeGen.create(readIdx.get(), new N.ReadI64(len)), pre,
                        r.body(), inc.get(), idx, new N.ReadI64(len)));
                return seq(out);
            }
            case GoType.ARRAY, GoType.POINTER: {
                GoType at = xt.kind == GoType.POINTER ? xt.elem.u() : xt;
                int a = tempObject();
                boolean needValue = used(r.value());
                if (needValue || !pure(r.x())) {
                    // Ranging over an array value iterates over a copy of it.
                    out.add(new N.WriteRef(a, xt.kind == GoType.ARRAY ? new Mem.Copy(inPlace(r.x())) : inPlace(r.x())));
                }
                out.add(new N.WriteI64(idx, new N.ConstI64(0)));
                if (used(r.key())) {
                    pre.add(rangeVar(r, r.key(), readIdx.get()));
                }
                if (needValue) {
                    Loc base = xt.kind == GoType.ARRAY ? new Mem.FlatLoc(new N.ReadRef(a), 0, 0, 0)
                            : new Mem.PtrLoc(new N.ReadRef(a), xt.elem, 0, 0, 0, aux);
                    Loc loc = new Mem.IndexLoc(base, readIdx.get(), at.len, at.elem, 0, 0, 0, aux, true);
                    pre.add(rangeVar(r, r.value(), load(at.elem, loc)));
                }
                out.add(loop(target, ArithFactory.LtI64NodeGen.create(readIdx.get(), new N.ConstI64(at.len)), pre,
                        r.body(), inc.get(), idx, new N.ConstI64(at.len)));
                return seq(out);
            }
            case GoType.STRING: {
                int s = tempObject();
                int d = tempLong();
                int next = tempLong();
                out.add(new N.WriteRef(s, inPlace(r.x())));
                out.add(new N.WriteI64(idx, new N.ConstI64(0)));
                pre.add(new N.WriteI64(d, new Data.StrDecode(new N.ReadRef(s), readIdx.get())));
                pre.add(new N.WriteI64(next, ArithFactory.AddI64NodeGen.create(readIdx.get(),
                        ArithFactory.ShrU64NodeGen.create(new N.ReadI64(d), new N.ConstI64(32)))));
                if (used(r.key())) {
                    pre.add(rangeVar(r, r.key(), readIdx.get()));
                }
                if (used(r.value())) {
                    pre.add(rangeVar(r, r.value(), ArithFactory.W32NodeGen.create(new N.ReadI64(d))));
                }
                out.add(loop(target,
                        ArithFactory.LtI64NodeGen.create(readIdx.get(), new Data.StrLen(new N.ReadRef(s))), pre,
                        r.body(), afterIteration(perIter, new N.WriteI64(idx, new N.ReadI64(next)))));
                return seq(out);
            }
            case GoType.MAP: {
                int m = tempObject();
                int it = tempObject();
                out.add(new N.WriteRef(m, inPlace(r.x())));
                out.add(new N.WriteRef(it, new Data.MapIter(new N.ReadRef(m))));
                Bool cond = ArithFactory.GeI64NodeGen.create(new N.TeeI64(idx, new Data.MapNext(new N.ReadRef(it))),
                        new N.ConstI64(0));
                if (used(r.key())) {
                    GoType kt = xt.mapKey;
                    Expr k = new Data.MapKey(new N.ReadRef(m), readIdx.get());
                    switch (kt.carrier()) {
                        case GoType.C_BOOL:
                            k = new N.RawBool(new N.AsI64(k));
                            break;
                        case GoType.C_FLAT:
                            k = new Mem.Copy(k);
                            break;
                        default:
                            k = typed(kt, k);
                    }
                    pre.add(rangeVar(r, r.key(), k));
                }
                if (used(r.value())) {
                    pre.add(rangeVar(r, r.value(),
                            load(xt.elem, new Mem.MapEntryLoc(new N.ReadRef(m), readIdx.get(), aux))));
                }
                out.add(loop(target, cond, pre, r.body(), afterIteration(perIter, null)));
                return seq(out);
            }
            case GoType.CHAN: {
                int c = tempObject();
                int v = tempObject();
                out.add(new N.WriteRef(c, inPlace(r.x())));
                if (used(r.key())) {
                    Expr e = new N.ReadRef(v);
                    pre.add(rangeVar(r, r.key(),
                            xt.elem.carrier() == GoType.C_FLAT ? new Mem.Copy(e) : typed(xt.elem, e)));
                }
                out.add(loop(target, new Chans.RecvNext(new N.ReadRef(c), v), pre, r.body(),
                        afterIteration(perIter, null)));
                return seq(out);
            }
            case GoType.FUNC:
                return rangeFunc(r, target, xt);
            default: {
                if (!xt.isInteger()) {
                    throw new Unsupported("range over " + xt.key);
                }
                int n = tempLong();
                out.add(new N.WriteI64(n, asI64(inPlace(r.x()))));
                out.add(new N.WriteI64(idx, new N.ConstI64(0)));
                if (used(r.key())) {
                    pre.add(rangeVar(r, r.key(), readIdx.get()));
                }
                out.add(loop(target, ArithFactory.LtI64NodeGen.create(readIdx.get(), new N.ReadI64(n)), pre, r.body(),
                        inc.get(), xt.isUnsigned() ? -1 : idx, xt.isUnsigned() ? null : new N.ReadI64(n)));
                return seq(out);
            }
        }
    }
}

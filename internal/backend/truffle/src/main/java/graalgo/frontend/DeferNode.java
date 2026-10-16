package graalgo.frontend;

import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.Node;
import graalgo.runtime.DeferredCall;
import graalgo.runtime.Fmt;
import graalgo.runtime.GoroutineState;
import graalgo.values.CallSiteProbes;
import graalgo.values.GoFunc;
import graalgo.values.GoKind;

/**
 * A {@code defer} statement (M5, WS F).
 *
 * <p>Evaluates the function value and arguments <em>now</em> (Go's
 * call-time evaluation), pushes the {@link DeferredCall} onto the current
 * goroutine's {@link graalgo.runtime.DeferChain}, and continues. The call
 * runs LIFO when the surrounding function returns, panics, or goexits.
 *
 * <p>Three forms: deferring a function value (a {@code funclit} or func-typed
 * variable), deferring a builtin call ({@code println}, {@code panic},
 * {@code recover} — the latter two for gc-exact unwind interplay), and
 * deferring a {@code fmt} overlay call (M7 — e.g. {@code defer
 * fmt.Println(x)}; the FmtCallNode's arguments are evaluated now, the
 * formatting replays at return/unwind time).
 */
public final class DeferNode extends GoStmtNode {
    @Child private GoExprNode fn;
    @Children private final GoExprNode[] args;
    /** Builtin name for deferred builtins; null for function values. */
    private final String builtinName;
    private final GoKind[] argKinds;
    /** Non-null only for a deferred {@code fmt} overlay call (M7). */
    @Child private FmtCallNode fmtCall;
    /**
     * M9 (P1-2): enclosing funcdecl's object id for probe site disambiguation
     * (see FuncValueCallNode). Set by the factory; -1 when unknown.
     */
    private int enclosingFuncObj = -1;
    /** M9 polymorphism probe site, created lazily on first probed defer. */
    private volatile CallSiteProbes.Site probeSite;

    /** Sets the enclosing funcdecl's object id (called by NodeFactory). */
    public void setEnclosingFunc(int funcObjId) {
        this.enclosingFuncObj = funcObjId;
    }

    private String siteName() {
        String pos;
        var section = getSourceSection();
        if (section == null) {
            pos = "unknown";
        } else {
            pos = section.getSource().getName() + ":" + section.getStartLine()
                    + ":" + section.getStartColumn();
        }
        return enclosingFuncObj + "@" + pos;
    }

    public DeferNode(GoExprNode fn, GoExprNode[] args, String builtinName, GoKind[] argKinds) {
        this.fn = fn;
        this.args = args;
        this.builtinName = builtinName;
        this.argKinds = argKinds;
    }

    /** A deferred {@code fmt} overlay call (M7). */
    public DeferNode(FmtCallNode fmtCall) {
        this.fmtCall = fmtCall;
        this.args = fmtCall.fmtArgs();
        this.builtinName = null;
        this.argKinds = fmtCall.argKinds();
    }

    /**
     * Builds the {@link Fmt.Arg} array for a deferred fmt call from the
     * already-evaluated argument values plus the FmtCallNode's static type
     * metadata. Called at defer time (Go's call-time evaluation); the array
     * is captured in the DeferredCall and replayed at return/unwind time.
     */
    private static Fmt.Arg[] buildFmtArgs(FmtCallNode fmtCall, Object[] argVals) {
        Fmt.Arg[] fargs = new Fmt.Arg[argVals.length];
        for (int i = 0; i < argVals.length; i++) {
            fargs[i] = new Fmt.Arg(argVals[i], fmtCall.argKinds()[i], fmtCall.argTypeNames()[i],
                    fmtCall.argKeyKinds()[i], fmtCall.argKeyTypeNames()[i],
                    fmtCall.argElemKinds()[i], fmtCall.argElemTypeNames()[i],
                    fmtCall.argElemKindChains()[i], fmtCall.argElemTypeNameChains()[i],
                    fmtCall.argKeyKindChains()[i], fmtCall.argKeyTypeNameChains()[i]);
        }
        return fargs;
    }

    @Override
    public void executeVoid(VirtualFrame frame) {
        DeferredCall dc;
        if (fmtCall != null) {
            // Fmt overlay call: evaluate arguments now (Go's call-time
            // evaluation), build the Fmt.Arg array now; the formatting
            // replays via FmtCallNode.executeFmt when the deferred call runs.
            GoExprNode[] fargs = fmtCall.fmtArgs();
            Object[] argVals = new Object[fargs.length];
            for (int i = 0; i < fargs.length; i++) {
                // bug-038: Go evaluates AND copies defer arguments at the
                // defer statement (value semantics for arrays/structs). The
                // formatting replays at unwind time from the captured
                // Fmt.Arg values, so an array/struct argument must be
                // detached here — otherwise a mutation between the defer
                // statement and the return would leak into the deferred
                // output, which gc never does.
                argVals[i] = Boxing.copyForAssign(fargs[i].kind(),
                        FmtCallNode.readArg(fargs[i], frame));
            }
            dc = DeferredCall.fmtCall(fmtCall.funcName(), buildFmtArgs(fmtCall, argVals));
        } else {
            Object[] argVals = new Object[args.length];
            for (int i = 0; i < args.length; i++) {
                // Go evaluates and copies defer arguments at the defer
                // statement (value semantics for arrays/structs).
                argVals[i] = Boxing.copyForAssign(args[i].kind(),
                        Boxing.box(args[i].kind(), args[i], frame));
            }
            if (builtinName != null) {
                dc = DeferredCall.builtin(builtinName, argVals, argKinds);
                // P3-M4 remediation (P1-2): a deferred panic(x) throws at
                // unwind time; the site is the defer statement (gc's line).
                dc.setCallSite(this);
            } else {
                GoFunc f = (GoFunc) fn.executeObject(frame);
                if (f == null) {
                    // Deferring a nil func value: gc panics at defer time with
                    // the nil-dereference panic.
                    graalgo.runtime.Panic.throwPanic(graalgo.runtime.GoErrors.nilDereference(), null, null, this);
                }
                dc = DeferredCall.func(f, argVals);
                // M9 (P1-2): attach the probe site so the deferred invocation
                // is recorded in the polymorphism histogram.
                if (CallSiteProbes.isEnabled()) {
                    CallSiteProbes.Site site = probeSite;
                    if (site == null) {
                        site = CallSiteProbes.registerSite(siteName());
                        probeSite = site;
                    }
                    dc.setProbeSite(site);
                }
            }
        }
        GoroutineState.current().deferChain().push(dc);
    }
}

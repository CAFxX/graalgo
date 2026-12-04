package graalgo.frontend.runtime;

import graalgo.runtime.DeferredCall;
import graalgo.runtime.GoErrors;
import graalgo.runtime.GoroutineState;
import graalgo.runtime.PanicException;
import graalgo.runtime.PanicRendering;
import graalgo.values.GoInterface;
import graalgo.values.GoKind;
import graalgo.values.GoString;
import graalgo.values.GoTypeDescriptor;

/**
 * v1's panics ({@link ValuePanic}) and v1's view of the runtime errors the shared runtime raises
 * itself (channel misuse), which carry no v1 descriptor of their own.
 */
public final class ValuePanicTest {

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    private static PanicException raised(Runnable r) {
        try {
            r.run();
        } catch (PanicException p) {
            return p;
        }
        throw new AssertionError("no panic");
    }

    /** recover() boxes the shared runtime's error by its gc type; re-raising it prints once. */
    public void testRecoveredRuntimePanicOfTheSharedRuntime() {
        GoroutineState state = new GoroutineState();
        GoroutineState prev = GoroutineState.install(state);
        try {
            Object[] recovered = new Object[1];
            state.deferChain().push(new DeferredCall(DeferredCall.Kind.FUNC) {
                @Override
                public void invoke() {
                    recovered[0] = Panic.recover();
                    Panic.throwPanic(recovered[0]);
                }
            });
            PanicException left = state.deferChain().unwindPanicking(0,
                    PanicException.runtime(GoErrors.plain("close of closed channel")));
            check(recovered[0] instanceof GoInterface i
                    && i.descriptor() == RuntimeErrorTypes.descriptor("runtime.plainError")
                    && i.data() instanceof GoString s
                    && "close of closed channel".equals(ValueRendering.utf8(s)), "recovered: " + recovered[0]);
            String header = PanicRendering.renderPanicChain(left);
            check("panic: close of closed channel [recovered, repanicked]\n".equals(header), header);
        } finally {
            GoroutineState.restore(prev);
        }
    }

    public void testStringAndNamedValues() {
        PanicException s = raised(() -> Panic.throwPanic(GoString.fromUtf8("boom")));
        check("boom".equals(s.plainString()) && "boom".equals(s.printedValue())
                && "panic: boom".equals(ValueRendering.renderPanicLine(s)), "string panic: " + s.printedValue());

        GoTypeDescriptor named = new GoTypeDescriptor("main.E", GoKind.STRUCT, false);
        PanicException e = raised(() -> Panic.throwPanic(new Object(), named, null, null));
        check(e.plainString() == null && "main.E".equals(e.typeName())
                && "(struct) 0xADDR".equals(e.printedValue()), "named panic: " + e.printedValue());

        PanicException runtime = PanicException.runtime(GoErrors.nilDereference());
        check(ValueRendering.renderPanicLine(runtime).equals(
                "panic: runtime error: invalid memory address or nil pointer dereference"),
                ValueRendering.renderPanicLine(runtime));
        check(!s.raisesSameValue(runtime) && !runtime.raisesSameValue(s), "different values");
    }
}

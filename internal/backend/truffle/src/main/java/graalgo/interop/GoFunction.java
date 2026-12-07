package graalgo.interop;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.interop.ArityException;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.UnsupportedTypeException;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import graalgo.go.runtime.GoPanic;
import graalgo.go.runtime.GoProcess;
import graalgo.go.types.GoType;
import graalgo.go.types.TypeTable;
import graalgo.go.values.Closure;
import graalgo.go.values.Iface;
import graalgo.go.values.Slice;
import graalgo.language.GoContext;

/**
 * A Go func value as an executable (ADR-0025 S2, truffle-design §5.3): the arguments convert by
 * the static parameter types (a variadic tail element by element), the call runs on a new
 * goroutine of the context while the host thread waits Truffle-blocked
 * ({@link GoContext#callFromHost}), and the results convert back: none → {@link GoNil}, one →
 * itself, several → a {@link GoTuple}. A trailing {@code error} result is not returned: nil is
 * dropped, non-nil is thrown as {@link GoError}. An unrecovered panic is a
 * {@link GoPanicException}; the program goes on.
 */
@ExportLibrary(InteropLibrary.class)
final class GoFunction extends GoValue {
    private final Closure closure;

    GoFunction(GoType type, Closure closure) {
        super(type);
        this.closure = closure;
    }

    @Override
    Object carrier() {
        return closure;
    }

    @Override
    String display() {
        return type.str();
    }

    @ExportMessage
    boolean isExecutable() {
        return true;
    }

    @ExportMessage
    @TruffleBoundary
    Object execute(Object[] arguments) throws ArityException, UnsupportedTypeException {
        GoType sig = type.u();
        Object[] args = arguments(sig, arguments);
        GoContext context = GoContext.get(null);
        Outcome o = context.callFromHost(null, p -> invoke(p, sig, args));
        TypeTable types = context.process().types;
        return switch (o.kind) {
            case PANICKED -> throw new GoPanicException(o.message, ToInterop.convert(types.emptyInterface, o.goValue));
            case FAILED -> throw new GoError(o.message,
                    o.goValue == null ? GoNil.INSTANCE : ToInterop.convert(types.error, o.goValue));
            case RETURNED -> results(sig, types, o.results);
        };
    }

    /** Whether the last result of {@code sig} is {@code error}: the one a call reports by throwing. */
    private static boolean errorLast(GoType sig, TypeTable types) {
        int n = sig.results.length;
        return n > 0 && ToGo.same(sig.results[n - 1], types.error);
    }

    /** The call's arguments in the calling convention: the closure environment, then the parameters. */
    private Object[] arguments(GoType sig, Object[] arguments) throws ArityException, UnsupportedTypeException {
        GoType[] params = sig.params;
        int fixed = sig.variadic ? params.length - 1 : params.length;
        if (arguments.length < fixed || (!sig.variadic && arguments.length > fixed)) {
            throw ArityException.create(fixed, sig.variadic ? -1 : fixed, arguments.length);
        }
        Object[] args = new Object[params.length + 1];
        args[0] = closure.env();
        for (int i = 0; i < fixed; i++) {
            args[i + 1] = ToGo.argument(params[i], arguments, i);
        }
        if (sig.variadic) {
            GoType elem = params[fixed].u().elem;
            Object[] tail = new Object[arguments.length - fixed];
            for (int i = 0; i < tail.length; i++) {
                tail[i] = ToGo.argument(elem, arguments, fixed + i);
            }
            // As Go passes a variadic parameter no argument: nil.
            args[fixed + 1] = tail.length == 0 ? Slice.NIL : ToGo.slice(elem, tail);
        }
        return args;
    }

    private enum Kind {
        RETURNED,
        PANICKED,
        FAILED
    }

    /**
     * How a call ended, decided on its goroutine: its results (calling convention: one value, or
     * an array for several), or the text and Go value of its panic or of its non-nil error.
     */
    private record Outcome(Kind kind, Object results, String message, Object goValue) {}

    /** The call, on its own goroutine: renders a panic and runs {@code Error()} there (they are Go code). */
    private Outcome invoke(GoProcess p, GoType sig, Object[] args) {
        try {
            Object r = closure.target().call(GoProcess.NO_CALLER, args);
            int n = sig.results.length;
            if (errorLast(sig, p.types)) {
                Object err = n == 1 ? r : ((Object[]) r)[n - 1];
                if (err != null) {
                    return new Outcome(Kind.FAILED, null, p.errorText((Iface) err), err);
                }
            }
            return new Outcome(Kind.RETURNED, r, null, null);
        } catch (GoPanic panic) {
            return new Outcome(Kind.PANICKED, null, p.panicText(panic), panic.value);
        } catch (graalgo.runtime.Goexit g) {
            // truffle-design §5.3: Goexit never crosses the boundary as control flow.
            return new Outcome(Kind.FAILED, null, "runtime.Goexit called in a function the host called", null);
        }
    }

    /** The host's view of the results {@code r} (calling convention), the trailing nil error dropped. */
    private static Object results(GoType sig, TypeTable table, Object r) {
        GoType[] types = sig.results;
        int n = errorLast(sig, table) ? types.length - 1 : types.length;
        if (n == 0) {
            return GoNil.INSTANCE;
        }
        if (types.length == 1) {
            return ToInterop.convert(types[0], r);
        }
        Object[] values = (Object[]) r;
        if (n == 1) {
            return ToInterop.convert(types[0], values[0]);
        }
        Object[] converted = new Object[n];
        for (int i = 0; i < n; i++) {
            converted[i] = ToInterop.convert(types[i], values[i]);
        }
        return new GoTuple(converted);
    }
}

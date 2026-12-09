package graalgo.interop;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.TruffleLanguage.Env;
import com.oracle.truffle.api.exception.AbstractTruffleException;
import com.oracle.truffle.api.interop.ArityException;
import com.oracle.truffle.api.interop.InteropException;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.InvalidArrayIndexException;
import com.oracle.truffle.api.interop.UnknownIdentifierException;
import com.oracle.truffle.api.interop.UnsupportedMessageException;
import com.oracle.truffle.api.interop.UnsupportedTypeException;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.api.source.SourceSection;
import graalgo.go.runtime.G;
import graalgo.go.runtime.GoProcess;
import graalgo.go.runtime.Unsafe;
import graalgo.go.runtime.Values;
import graalgo.go.types.GoType;
import graalgo.go.values.Closure;
import graalgo.go.values.Flat;
import graalgo.go.values.Iface;
import graalgo.go.values.Slice;
import graalgo.go.values.Str;
import graalgo.language.GoContext;
import graalgo.language.GoLanguage;
import graalgo.sched.SchedulerCore;
import java.util.function.Predicate;

/**
 * Go calling out (ADR-0026): the runtime side of {@code graalgo/polyglot} and
 * {@code graalgo/java}, reached through {@code graalgo.go.intrinsics.PolyglotIntrinsics}.
 *
 * <p>A {@code polyglot.Value} holds a {@link Handle} in its one {@code unsafe.Pointer} field; the
 * package registers the Value type ({@link #register}), and the conversions ({@link ToGo},
 * {@link ToInterop}) recognize it by that registration. Every operation is an interop message
 * sent in the lazy foreign-call bracket on the calling goroutine ({@link #call}; the scheduler's
 * {@code enterForeign}/{@code exitForeign}: the goroutine keeps its P unless the call lasts) and
 * returns its result or a {@link Failure}, which the package turns into its errors. What the
 * message threw is classified once, at the bracket (ADR-0026 §5; row 2 comes with guests, S3.2),
 * in this order:
 *
 * <ol>
 *   <li>the run's end (the context's interrupt, cancellation or hard exit), a Java {@code Error}
 *       and anything that is not a guest exception (rows 1, 8, 9): rethrown unchanged with the
 *       bracket abandoned, whatever a callback recorded;
 *   <li value="3">a callback's panic whose own exception came back unhandled: the panic resumes;
 *   <li>a callback's {@code runtime.Goexit}: it resumes however the call ended;
 *   <li>a callback's error whose own exception came back unhandled: a {@link Failure} that
 *       carries the error, so the {@code *Error} unwraps to it;
 *   <li>an interop exception: a {@link Failure} of kind {@link #EXCEPTION}, its type, message,
 *       stack and causes captured now;
 *   <li>a refused message ({@link InteropException}): a {@link Failure} of its kind.
 * </ol>
 *
 * <p>Rows 3–5 read the {@link Crossing} record of the bracket's nesting level, which the callback
 * wrote ({@link GoFunction}). {@link #adapter} makes a Go func of an executable ({@code As} into
 * a func type).
 */
public final class Foreign {
    private Foreign() {}

    /**
     * What a {@code polyglot.Value} holds: one foreign object (S3.2 adds the guest it came
     * from). Compared and hashed by identity, never by the foreign object's own methods
     * (guest code, which may throw or have effects).
     */
    record Handle(Object value) {
        @Override
        public boolean equals(Object o) {
            return this == o;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(this);
        }
    }

    /** The failure kinds; {@code graalgo/polyglot}'s {@code fail*} constants are the same numbers. */
    public static final int EXCEPTION = 1;
    public static final int UNSUPPORTED = 2;
    public static final int UNKNOWN_MEMBER = 3;
    public static final int INDEX = 4;
    public static final int ARITY = 5;
    public static final int TYPE = 6;
    public static final int ACCESS = 7;

    /** The most causes one exception's capture follows: a cause chain may be a cycle. */
    static final int MAX_CAUSES = 16;
    /** The most stack frames one capture keeps (the innermost ones). */
    static final int MAX_FRAMES = 256;
    /** The most member names {@code Members} returns. */
    static final int MAX_MEMBERS = 1 << 20;

    /** One frame of an exception's stack trace. */
    public record Frame(String language, String function, String file, long line) {}

    /**
     * How an operation failed, as {@code graalgo/polyglot} reads it: for {@link #EXCEPTION} the
     * exception, its meta-object's qualified name ({@code ""} when it has none), its message, its
     * frames (innermost first) and its cause — or, for the exception thrown for a callback's
     * non-nil {@code error} (row 5), that Go error ({@code goError}, an {@code Iface}), which the
     * package's {@code *Error} unwraps to; otherwise the refusal's detail as {@code message}.
     */
    public record Failure(int kind, String type, String message, Object exception, Frame[] frames, Failure cause,
            Object goError) {
        static Failure refused(int kind, String detail) {
            return new Failure(kind, "", detail == null ? "" : detail, null, new Frame[0], null, null);
        }
    }

    /**
     * What resumes in the Go frames once the bracket has ended (rows 3 and 4): the callback's
     * panic, or its Goexit.
     */
    record Resume(RuntimeException unwinding) {}

    /** A message sent to foreign code. */
    @FunctionalInterface
    interface Message {
        Object send() throws InteropException;
    }

    /**
     * {@code polyglot}'s {@code init}: {@code v} is a {@code Value{}} in an {@code any}, {@code fail}
     * the package's {@code func(unsafe.Pointer) error} that describes a {@link Failure}.
     */
    @TruffleBoundary
    public static void register(Node node, Object v, Object fail) {
        GoType t = ((Iface) v).type;
        if (t.u().kind != GoType.STRUCT || t.nRef() != 1 || t.nPrim() != 0 || t.nByte() != 0) {
            throw new IllegalStateException("graalgo/polyglot: the registered Value type " + t.str()
                    + " is not a struct of one reference");
        }
        if (fail == null) {
            throw new IllegalStateException("graalgo/polyglot: no failure function registered");
        }
        GoProcess p = GoProcess.get(node);
        p.foreignFail = (Closure) fail;
        p.foreignValue = t; // last: a conversion that sees the type sees the function too
    }

    /** The program's Value type, or null. */
    private static GoType valueType() {
        GoProcess p = GoContext.get(null).process();
        return p == null ? null : p.foreignValue;
    }

    /** Whether {@code t} is the program's Value type. */
    static boolean isValueType(GoType t) {
        GoType v = valueType();
        return v != null && ToGo.same(t, v);
    }

    /** A host value of Value type {@code t}: a handle to {@code x}. */
    static Flat wrap(GoType t, Object x) {
        Flat f = t.zeroFlat();
        f.refs[0] = new Handle(x);
        return f;
    }

    /** A Value as an interop value: its foreign object; the zero Value is null. */
    static Object unwrap(Flat value) {
        return foreign(value.refs[0]);
    }

    /** {@link #wrap} for an interface: the Value of {@code x}, or null when there is no Value type. */
    static Iface boxed(Object x) {
        GoType t = valueType();
        return t == null ? null : new Iface(t, wrap(t, x));
    }

    private static Object foreign(Object handle) {
        return handle == null ? GoNil.INSTANCE : ((Handle) handle).value();
    }

    /** The arguments of a call: a {@code []any}, each element converted by its dynamic type. */
    private static Object[] arguments(Object args) {
        Slice s = (Slice) args;
        if (s == null || s.base() == null) {
            return new Object[0];
        }
        GoType any = GoContext.get(null).process().types.emptyInterface;
        Object[] out = new Object[s.len()];
        for (int i = 0; i < out.length; i++) {
            out[i] = argument(Values.load(any, s.base(), s.prim() + i * any.nPrim(), s.ref() + i * any.nRef(),
                    s.byt() + i * any.nByte()));
        }
        return out;
    }

    /** One {@code any} as an interop value. */
    private static Object argument(Object x) {
        return ToInterop.convert(GoContext.get(null).process().types.emptyInterface, x);
    }

    /** {@code (T, failure)}: on a failure, {@code zero} — the carrier of T's zero value — for T. */
    private static Object[] pair(Object result, Object zero) {
        return result instanceof Failure f ? new Object[] {zero, f} : new Object[] {result, null};
    }

    private static Object[] handle(Object result) {
        return result instanceof Failure f ? new Object[] {null, f} : new Object[] {new Handle(result), null};
    }

    /** The library for a value derived from another (a meta-object, a trace element): any receiver. */
    private static final InteropLibrary GENERIC = InteropLibrary.getUncached();

    private static InteropLibrary lib(Object x) {
        return InteropLibrary.getUncached(x);
    }

    // --- the operations: Object[] {result, failure} ---

    @TruffleBoundary
    public static Object[] isNull(Object h) {
        Object x = foreign(h);
        return pair(call(() -> lib(x).isNull(x)), false);
    }

    @TruffleBoundary
    public static Object[] same(Object h, Object w) {
        Object x = foreign(h);
        Object y = foreign(w);
        return pair(call(() -> lib(x).isIdentical(x, y, lib(y))), false);
    }

    @TruffleBoundary
    public static Object[] string(Object h) {
        Object x = foreign(h);
        return pair(call(() -> {
            InteropLibrary l = lib(x);
            return ToGo.goString(l.isString(x) ? l.asString(x) : text(l.toDisplayString(x)));
        }), Str.EMPTY);
    }

    @TruffleBoundary
    public static Object[] execute(Object h, Object args) {
        Object x = foreign(h);
        Object[] a = arguments(args);
        return handle(call(() -> lib(x).execute(x, a)));
    }

    @TruffleBoundary
    public static Object[] invoke(Object h, Str member, Object args) {
        Object x = foreign(h);
        String m = ToInterop.string(member);
        Object[] a = arguments(args);
        return handle(call(() -> lib(x).invokeMember(x, m, a)));
    }

    @TruffleBoundary
    public static Object[] instantiate(Object h, Object args) {
        Object x = foreign(h);
        Object[] a = arguments(args);
        return handle(call(() -> lib(x).instantiate(x, a)));
    }

    @TruffleBoundary
    public static Object[] read(Object h, Str member) {
        Object x = foreign(h);
        String m = ToInterop.string(member);
        return handle(call(() -> lib(x).readMember(x, m)));
    }

    @TruffleBoundary
    public static Object write(Object h, Str member, Object v) {
        Object x = foreign(h);
        String m = ToInterop.string(member);
        Object a = argument(v);
        return failureOf(call(() -> {
            lib(x).writeMember(x, m, a);
            return null;
        }));
    }

    @TruffleBoundary
    public static Object[] members(Object h) {
        Object x = foreign(h);
        return pair(call(() -> {
            Object names = lib(x).getMembers(x);
            InteropLibrary l = lib(names);
            long n = l.getArraySize(names);
            if (n > MAX_MEMBERS) {
                return Failure.refused(UNSUPPORTED, "more than " + MAX_MEMBERS + " members");
            }
            Str[] out = new Str[(int) n];
            for (int i = 0; i < out.length; i++) {
                out[i] = ToGo.goString(text(l.readArrayElement(names, i)));
            }
            return ToGo.slice(GoContext.get(null).process().types.string, out);
        }), Slice.NIL);
    }

    @TruffleBoundary
    public static Object[] size(Object h) {
        Object x = foreign(h);
        return pair(call(() -> lib(x).getArraySize(x)), 0L);
    }

    @TruffleBoundary
    public static Object[] readIndex(Object h, long i) {
        Object x = foreign(h);
        return handle(call(() -> lib(x).readArrayElement(x, i)));
    }

    @TruffleBoundary
    public static Object writeIndex(Object h, long i, Object v) {
        Object x = foreign(h);
        Object a = argument(v);
        return failureOf(call(() -> {
            lib(x).writeArrayElement(x, i, a);
            return null;
        }));
    }

    /** {@code As}: {@code dst} is a non-nil {@code *T} in an {@code any}; stores the conversion through it. */
    @TruffleBoundary
    public static Object convert(Node node, Object h, Object dst) {
        Object x = foreign(h);
        Iface d = (Iface) dst;
        GoType t = d.type.u().elem;
        Object r = call(() -> ToGo.convert(t, x));
        if (r instanceof Failure f) {
            return f;
        }
        Unsafe.storeThrough(node, d.data, t, r);
        return null;
    }

    // --- the func adapter (ADR-0026 §1: As into a func type; truffle-design §5.5's Func[F]) ---

    /** Whether the program can adapt an executable to a Go func: the package registered its failure function. */
    static boolean adapts() {
        GoProcess p = GoContext.get(null).process();
        return p != null && p.foreignFail != null;
    }

    private static final int ADAPTER_ENV = 2;

    /**
     * A Go func of type {@code ft} that calls the executable {@code x}: its arguments convert by
     * the parameter types (S2's table; a variadic tail element by element), the call is a foreign
     * call like {@code Value.Execute}, and its result converts to the result types — the whole
     * result for one, an array's elements for several, nothing for none. A failure is the trailing
     * {@code error} if {@code ft} has one, else a panic with that error (the package's
     * {@code *Error} for an exception).
     */
    static Closure adapter(GoType ft, Object x) {
        Object[] env = graalgo.go.values.Env.create(ADAPTER_ENV);
        graalgo.go.values.Env.set(env, 0, ft);
        graalgo.go.values.Env.set(env, 1, x);
        GoLanguage lang = GoLanguage.get(null);
        return new Closure(lang.runtimeTypes().sharedTarget("graalgo/polyglot.adapter", () -> new AdapterRoot(lang)), env);
    }

    /** The code of every adapter: env {@code [func type, executable]}. */
    private static final class AdapterRoot extends RootNode {
        AdapterRoot(GoLanguage language) {
            super(language);
        }

        @Override
        public String getName() {
            return "graalgo/polyglot.adapter";
        }

        @Override
        public boolean isInternal() {
            return true;
        }

        @Override
        public Object execute(VirtualFrame frame) {
            Object[] a = frame.getArguments();
            return run(this, (GoType) graalgo.go.values.Env.get(a[0], 0, ADAPTER_ENV),
                    graalgo.go.values.Env.get(a[0], 1, ADAPTER_ENV), a);
        }
    }

    @TruffleBoundary
    private static Object run(Node node, GoType ft, Object x, Object[] a) {
        Object[] args = adapterArguments(ft, a);
        Object r = call(() -> adapterResults(ft, lib(x).execute(x, args)));
        if (!(r instanceof Failure f)) {
            return r;
        }
        GoProcess p = GoProcess.get(node);
        Closure fail = p.foreignFail;
        Object err = fail.target().call(GoProcess.NO_CALLER, fail.env(), f);
        if (!errorLast(ft, p)) {
            throw new graalgo.go.runtime.GoPanic(node, err);
        }
        int n = ft.results.length;
        if (n == 1) {
            return err;
        }
        Object[] out = new Object[n];
        for (int i = 0; i < n - 1; i++) {
            out[i] = ft.results[i].zero();
        }
        out[n - 1] = err;
        return out;
    }

    private static boolean errorLast(GoType ft, GoProcess p) {
        int n = ft.results.length;
        return n > 0 && ToGo.same(ft.results[n - 1], p.types.error);
    }

    /** The adapter's Go arguments ({@code a}: the calling convention, env first) as interop values. */
    private static Object[] adapterArguments(GoType ft, Object[] a) {
        GoType[] params = ft.params;
        int fixed = ft.variadic ? params.length - 1 : params.length;
        Object[] out;
        if (!ft.variadic) {
            out = new Object[fixed];
        } else {
            Slice tail = (Slice) a[params.length];
            GoType elem = params[fixed].u().elem;
            int n = tail == null || tail.base() == null ? 0 : tail.len();
            out = new Object[fixed + n];
            for (int i = 0; i < n; i++) {
                out[fixed + i] = ToInterop.convert(elem, Values.load(elem, tail.base(), tail.prim() + i * elem.nPrim(),
                        tail.ref() + i * elem.nRef(), tail.byt() + i * elem.nByte()));
            }
        }
        for (int i = 0; i < fixed; i++) {
            out[i] = ToInterop.convert(params[i], a[i + 1]);
        }
        return out;
    }

    /**
     * The adapter's results (calling convention: none, one value, or an array) from the
     * executable's result {@code r}, the trailing error nil. In the bracket: reading {@code r} may
     * run its language.
     */
    private static Object adapterResults(GoType ft, Object r) throws InteropException {
        GoType[] types = ft.results;
        GoProcess p = GoContext.get(null).process();
        int n = errorLast(ft, p) ? types.length - 1 : types.length;
        Object[] values = new Object[types.length];
        if (n == 1) {
            values[0] = ToGo.convert(types[0], r);
        } else if (n > 1) {
            InteropLibrary l = lib(r);
            if (!l.hasArrayElements(r) || l.getArraySize(r) != n) {
                throw UnsupportedTypeException.create(new Object[] {r},
                        "the result of a " + ft.str() + " must be an array of " + n + " elements");
            }
            for (int i = 0; i < n; i++) {
                values[i] = ToGo.convert(types[i], l.readArrayElement(r, i));
            }
        }
        if (types.length == 0) {
            return null;
        }
        return types.length == 1 ? values[0] : values;
    }

    /**
     * {@code Import}: a member of the polyglot bindings object ({@code Env.getPolyglotBindings};
     * an unbound name is {@link UnknownIdentifierException}, so {@link #UNKNOWN_MEMBER}). Not
     * {@code Env.importSymbol}: on 25.0.4.1.1 it reads the bindings map before anything creates
     * it, a {@code NullPointerException} in a context whose bindings nobody touched yet.
     */
    @TruffleBoundary
    public static Object[] importSymbol(Str name) {
        Env env = GoContext.get(null).env();
        if (!env.isPolyglotBindingsAccessAllowed()) {
            return new Object[] {null, Failure.refused(ACCESS, "polyglot bindings access is not granted")};
        }
        String n = ToInterop.string(name);
        return handle(call(() -> {
            Object bindings = env.getPolyglotBindings();
            return lib(bindings).readMember(bindings, n);
        }));
    }

    /** {@code Export}: a member of the polyglot bindings object written. */
    @TruffleBoundary
    public static Object exportSymbol(Str name, Object v) {
        Env env = GoContext.get(null).env();
        if (!env.isPolyglotBindingsAccessAllowed()) {
            return Failure.refused(ACCESS, "polyglot bindings access is not granted");
        }
        String n = ToInterop.string(name);
        Object a = argument(v);
        return failureOf(call(() -> {
            Object bindings = env.getPolyglotBindings();
            lib(bindings).writeMember(bindings, n, a);
            return null;
        }));
    }

    /** {@code java.Class}: the host class {@code name} ({@code Env.lookupHostSymbol}). */
    @TruffleBoundary
    public static Object[] hostClass(Str name) {
        Env env = GoContext.get(null).env();
        String n = ToInterop.string(name);
        if (!env.isHostLookupAllowed()) {
            return new Object[] {null, Failure.refused(ACCESS, "host class lookup is not granted")};
        }
        Object r = call(() -> env.lookupHostSymbol(n));
        if (r instanceof Failure f && f.kind() == EXCEPTION) {
            // Truffle's lookup error, the same for a class the filter refuses and one that does
            // not exist ("is not allowed or does not exist"): access.
            return new Object[] {null, Failure.refused(ACCESS, f.message())};
        }
        return handle(r);
    }

    private static Failure failureOf(Object result) {
        return result instanceof Failure f ? f : null;
    }

    // --- the bracket and the classification ---

    /**
     * Sends {@code m} in a foreign-call bracket on the calling goroutine (ADR-0026 §4: it keeps
     * its P unless the call lasts): its result (a {@link Failure} for a classified failure). A
     * callback's panic or Goexit resumes here, once the bracket has ended (rows 3 and 4); the
     * run-ending or fatal exception is rethrown with the bracket abandoned.
     */
    static Object call(Message m) {
        SchedulerCore sched = SchedulerCore.current();
        int level = sched.enterForeign();
        Object r;
        try {
            r = classify(sched::endsRun, m, G.current(null), level);
        } catch (RuntimeException | Error t) {
            sched.abandonForeign();
            throw t;
        }
        sched.exitForeign();
        if (r instanceof Resume resume) {
            throw resume.unwinding();
        }
        return r;
    }

    /**
     * Sends {@code m} and classifies how it ended (ADR-0026 §5), with the crossing record of
     * bracket {@code level} of goroutine {@code g}, which it clears: {@code endsRun} tells the
     * run's end (row 1) from the foreign code's own failure. Returns the result, a {@link Failure},
     * or a {@link Resume}. Package-private for {@code ForeignTest}.
     */
    static Object classify(Predicate<Throwable> endsRun, Message m, G g, int level) {
        Object result = null;
        RuntimeException thrown = null;
        try {
            result = m.send();
        } catch (InteropException e) {
            result = refusal(e); // row 7, unless a Goexit crossed (row 4)
        } catch (RuntimeException | Error t) {
            if (endsRun.test(t) || !(t instanceof AbstractTruffleException)) {
                clearCrossing(g, level);
                throw t; // row 1; rows 8 and 9, never swallowed (not even by a Goexit)
            }
            thrown = (RuntimeException) t;
        }
        Crossing c = Crossing.peek(g, level);
        if (c != null) {
            try {
                if (c.kind == Crossing.GOEXIT) {
                    return new Resume((RuntimeException) c.value); // row 4: whatever the call ended with
                }
                if (thrown != null && sameException(thrown, c.thrown)) {
                    if (c.kind == Crossing.PANIC) {
                        return new Resume((RuntimeException) c.value); // row 3
                    }
                    return goError(endsRun, thrown, c.value); // row 5
                }
            } finally {
                c.clear(); // consumed, or the guest handled it
            }
        }
        if (thrown == null) {
            return result;
        }
        if (lib(thrown).isException(thrown)) {
            return exception(endsRun, thrown, 0); // row 6
        }
        throw thrown; // row 9: a Truffle exception that is no guest exception
    }

    private static void clearCrossing(G g, int level) {
        Crossing c = Crossing.peek(g, level);
        if (c != null) {
            c.clear();
        }
    }

    /**
     * Whether {@code t}, which reached the bracket, is {@code thrown}, the exception a callback
     * threw into foreign code: the same object, or the same through interop ({@code isIdentical},
     * which a wrapper of another context forwards).
     */
    private static boolean sameException(Object t, Object thrown) {
        if (t == thrown) {
            return true;
        }
        InteropLibrary l = lib(t);
        return l.isIdentical(t, thrown, lib(thrown));
    }

    /** Row 5: the exception thrown for a callback's {@code error}, with that error to unwrap to. */
    private static Failure goError(Predicate<Throwable> endsRun, Object e, Object err) {
        return new Failure(EXCEPTION, "", "", new Handle(e), frames(endsRun, e, lib(e)), null, err);
    }

    /** Row 7: a refused message, by the interop exception's class (interop's own, never re-wrapped). */
    static Failure refusal(InteropException e) {
        int kind;
        if (e instanceof UnknownIdentifierException) {
            kind = UNKNOWN_MEMBER;
        } else if (e instanceof InvalidArrayIndexException) {
            kind = INDEX;
        } else if (e instanceof ArityException) {
            kind = ARITY;
        } else if (e instanceof UnsupportedTypeException) {
            kind = TYPE;
        } else if (e instanceof UnsupportedMessageException) {
            kind = UNSUPPORTED;
        } else {
            // StopIterationException, UnknownKeyException: messages S3 does not send.
            throw new IllegalStateException("graalgo/polyglot: unexpected interop exception", e);
        }
        return Failure.refused(kind, e.getMessage());
    }

    /** Row 6: an interop exception, captured now (inside the bracket: reading it may run its language). */
    private static Failure exception(Predicate<Throwable> endsRun, Object e, int depth) {
        InteropLibrary l = lib(e);
        String type = describe(endsRun, () -> l.hasMetaObject(e) ? GENERIC.getMetaQualifiedName(l.getMetaObject(e)) : null);
        String message = describe(endsRun, () -> l.hasExceptionMessage(e) ? l.getExceptionMessage(e) : l.toDisplayString(e));
        Frame[] frames = frames(endsRun, e, l);
        Failure cause = null;
        if (depth < MAX_CAUSES) {
            Object c = describeObject(endsRun, () -> l.hasExceptionCause(e) ? l.getExceptionCause(e) : null);
            if (c != null) {
                cause = exception(endsRun, c, depth + 1);
            }
        }
        return new Failure(EXCEPTION, type, message, new Handle(e), frames, cause, null);
    }

    private static Frame[] frames(Predicate<Throwable> endsRun, Object e, InteropLibrary l) {
        Object trace = describeObject(endsRun, () -> l.hasExceptionStackTrace(e) ? l.getExceptionStackTrace(e) : null);
        if (trace == null) {
            return new Frame[0];
        }
        Object n = describeObject(endsRun, () -> lib(trace).getArraySize(trace));
        int count = n == null ? 0 : (int) Math.min((long) n, MAX_FRAMES);
        if (count == 0) {
            return new Frame[0];
        }
        Env env = GoContext.get(null).env();
        java.util.ArrayList<Frame> out = new java.util.ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int at = i;
            Object el = describeObject(endsRun, () -> lib(trace).readArrayElement(trace, at));
            if (el != null) {
                out.add(frame(endsRun, env, el));
            }
        }
        return out.toArray(Frame[]::new);
    }

    private static Frame frame(Predicate<Throwable> endsRun, Env env, Object el) {
        InteropLibrary l = lib(el);
        Object language = describeObject(endsRun, () -> l.hasLanguage(el) ? env.getLanguageInfo(l.getLanguage(el)).getId() : null);
        String function = describe(endsRun, () -> l.hasExecutableName(el) ? l.getExecutableName(el) : null);
        Object at = describeObject(endsRun, () -> l.hasSourceLocation(el) ? l.getSourceLocation(el) : null);
        String file = "";
        long line = 0;
        if (at instanceof SourceSection s && s.isAvailable()) {
            String path = s.getSource().getPath();
            file = path != null ? path : s.getSource().getName();
            line = s.getStartLine();
        }
        return new Frame(language == null ? "" : (String) language, function, file, line);
    }

    /** A part of an exception: an interop string as text, {@code ""} when there is none. */
    private static String describe(Predicate<Throwable> endsRun, Message m) {
        Object x = describeObject(endsRun, m);
        if (x == null) {
            return "";
        }
        try {
            return x instanceof String s ? s : text(x);
        } catch (InteropException ex) {
            return "";
        }
    }

    /**
     * A part of an exception, or null when the exception does not have it: reading it may fail
     * (a guest's message getter may throw), and a describing failure leaves the part out — unless
     * it is the run's end or not an interop exception (rows 1, 8, 9: rethrown).
     */
    private static Object describeObject(Predicate<Throwable> endsRun, Message m) {
        try {
            return m.send();
        } catch (InteropException ex) {
            return null;
        } catch (RuntimeException | Error t) {
            if (!endsRun.test(t) && t instanceof AbstractTruffleException && lib(t).isException(t)) {
                return null;
            }
            throw t;
        }
    }

    private static String text(Object interopString) throws UnsupportedMessageException {
        return GENERIC.asString(interopString);
    }
}

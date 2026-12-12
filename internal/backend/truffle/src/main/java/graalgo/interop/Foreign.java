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
     * What a {@code polyglot.Value} holds: one foreign object and its owner, the guest it came
     * from (null for host values and the Go context's own languages', ADR-0026 §3). Compared and
     * hashed by identity, never by the foreign object's own methods (guest code, which may throw
     * or have effects).
     */
    record Handle(Object value, Guest owner) {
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
    public static final int CLOSED = 8;
    public static final int BUSY = 9;
    public static final int NOT_INSTALLED = 10;
    public static final int LIMIT = 11;
    public static final int WRONG_GUEST = 12;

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

    /**
     * A Value of type {@code t}: a handle to {@code x}, owned by the guest of the calling
     * goroutine's innermost bracket — the guest that handed it over.
     */
    static Flat wrap(GoType t, Object x) {
        Flat f = t.zeroFlat();
        f.refs[0] = new Handle(x, currentGuest());
        return f;
    }

    /**
     * A Value as an interop value: its foreign object; the zero Value is null. A guest's value
     * goes only into that guest (ADR-0026 §3): read from anywhere else — another guest reading a
     * Go struct or view that holds it, a host call — it is refused.
     */
    static Object unwrap(Flat value) {
        Object h = value.refs[0];
        if (h instanceof Handle x && x.owner() != null && x.owner() != currentGuest()) {
            throw new GoRefusal("a graalgo/polyglot.Value of one guest cannot reach another guest or the host");
        }
        return foreign(h);
    }

    /**
     * The guest whose values the calling thread hands over: the guest of the calling goroutine's
     * innermost bracket (null: a host call, or none); on a thread that runs no goroutine — one a
     * guest created calls Go (S2's path) — the guest it is entered in.
     */
    private static Guest currentGuest() {
        GoProcess p = GoContext.get(null).process();
        if (p == null || p.scheduler().onGoroutine()) {
            return G.current(null).guest;
        }
        return p.guests.entered();
    }

    /** {@link #wrap} for an interface: the Value of {@code x}, or null when there is no Value type. */
    static Iface boxed(Object x) {
        GoType t = valueType();
        return t == null ? null : new Iface(t, wrap(t, x));
    }

    private static Object foreign(Object handle) {
        return handle == null ? GoNil.INSTANCE : ((Handle) handle).value();
    }

    private static Guest owner(Object handle) {
        return handle == null ? null : ((Handle) handle).owner();
    }

    /**
     * {@link Failure} {@link #WRONG_GUEST} when an argument (an element of the {@code []any}
     * {@code args}, or the single {@code any}) is a Value of a guest other than {@code target}'s
     * owner (null: a host call, which takes no guest's value).
     */
    private static Failure wrongGuest(Guest target, Object args, boolean slice) {
        GoType vt = valueType(); // registered: a Value method runs only once graalgo/polyglot initialized
        if (!slice) {
            return wrongGuest(target, vt, args);
        }
        Slice s = (Slice) args;
        if (s == null || s.base() == null) {
            return null;
        }
        GoType any = GoContext.get(null).process().types.emptyInterface;
        for (int i = 0; i < s.len(); i++) {
            Failure f = wrongGuest(target, vt, Values.load(any, s.base(), s.prim() + i * any.nPrim(),
                    s.ref() + i * any.nRef(), s.byt() + i * any.nByte()));
            if (f != null) {
                return f;
            }
        }
        return null;
    }

    private static Failure wrongGuest(Guest target, GoType vt, Object x) {
        if (x instanceof Iface i && i.type != null && ToGo.same(i.type, vt)
                && ((Flat) i.data).refs[0] instanceof Handle h && h.owner() != null && h.owner() != target) {
            return Failure.refused(WRONG_GUEST, target == null ? "a guest's value passed to a host value"
                    : "a value of another guest");
        }
        return null;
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

    /** A {@code []string}'s elements. */
    public static java.util.List<String> strings(Object slice) {
        Slice s = (Slice) slice;
        if (s == null || s.base() == null) {
            return java.util.List.of();
        }
        GoType str = GoContext.get(null).process().types.string;
        String[] out = new String[s.len()];
        for (int i = 0; i < out.length; i++) {
            out[i] = ToInterop.string((Str) Values.load(str, s.base(), s.prim() + i * str.nPrim(),
                    s.ref() + i * str.nRef(), s.byt() + i * str.nByte()));
        }
        return java.util.List.of(out);
    }

    /** A Go string as Java text. */
    public static String javaString(Str s) {
        return ToInterop.string(s);
    }

    /** One {@code any} as an interop value. */
    private static Object argument(Object x) {
        return ToInterop.convert(GoContext.get(null).process().types.emptyInterface, x);
    }

    /** {@code (T, failure)}: on a failure, {@code zero} — the carrier of T's zero value — for T. */
    private static Object[] pair(Object result, Object zero) {
        return result instanceof Failure f ? new Object[] {zero, f} : new Object[] {result, null};
    }

    /** {@code (Value, failure)}: a result handle, owned by the guest the call went into. */
    static Object[] handle(Guest owner, Object result) {
        return result instanceof Failure f ? new Object[] {null, f} : new Object[] {new Handle(result, owner), null};
    }

    /** The library for a value derived from another (a meta-object, a trace element): any receiver. */
    private static final InteropLibrary GENERIC = InteropLibrary.getUncached();

    private static InteropLibrary lib(Object x) {
        return InteropLibrary.getUncached(x);
    }

    // --- the operations: Object[] {result, failure} ---
    //
    // Each runs in the bracket of its receiver's owner (call: that guest's lock, ADR-0026 D4);
    // arguments convert inside it, after the check that none is another guest's value.

    @TruffleBoundary
    public static Object[] isNull(Object h) {
        Object x = foreign(h);
        return pair(call(owner(h), () -> lib(x).isNull(x)), false);
    }

    /** Values of different owners are never the same: no call could compare them inside one guest. */
    @TruffleBoundary
    public static Object[] same(Object h, Object w) {
        if (owner(h) != owner(w)) {
            return new Object[] {false, null};
        }
        Object x = foreign(h);
        Object y = foreign(w);
        return pair(call(owner(h), () -> lib(x).isIdentical(x, y, lib(y))), false);
    }

    @TruffleBoundary
    public static Object[] string(Object h) {
        Object x = foreign(h);
        return pair(call(owner(h), () -> {
            InteropLibrary l = lib(x);
            return ToGo.goString(l.isString(x) ? l.asString(x) : text(l.toDisplayString(x)));
        }), Str.EMPTY);
    }

    @TruffleBoundary
    public static Object[] execute(Object h, Object args) {
        Object x = foreign(h);
        Guest o = owner(h);
        Failure wrong = wrongGuest(o, args, true);
        if (wrong != null) {
            return new Object[] {null, wrong};
        }
        return handle(o, call(o, () -> lib(x).execute(x, arguments(args))));
    }

    @TruffleBoundary
    public static Object[] invoke(Object h, Str member, Object args) {
        Object x = foreign(h);
        Guest o = owner(h);
        String m = ToInterop.string(member);
        Failure wrong = wrongGuest(o, args, true);
        if (wrong != null) {
            return new Object[] {null, wrong};
        }
        return handle(o, call(o, () -> lib(x).invokeMember(x, m, arguments(args))));
    }

    @TruffleBoundary
    public static Object[] instantiate(Object h, Object args) {
        Object x = foreign(h);
        Guest o = owner(h);
        Failure wrong = wrongGuest(o, args, true);
        if (wrong != null) {
            return new Object[] {null, wrong};
        }
        return handle(o, call(o, () -> lib(x).instantiate(x, arguments(args))));
    }

    @TruffleBoundary
    public static Object[] read(Object h, Str member) {
        Object x = foreign(h);
        String m = ToInterop.string(member);
        return handle(owner(h), call(owner(h), () -> lib(x).readMember(x, m)));
    }

    @TruffleBoundary
    public static Object write(Object h, Str member, Object v) {
        Object x = foreign(h);
        Guest o = owner(h);
        String m = ToInterop.string(member);
        Failure wrong = wrongGuest(o, v, false);
        if (wrong != null) {
            return wrong;
        }
        return failureOf(call(o, () -> {
            lib(x).writeMember(x, m, argument(v));
            return null;
        }));
    }

    @TruffleBoundary
    public static Object[] members(Object h) {
        Object x = foreign(h);
        return pair(call(owner(h), () -> {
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
        return pair(call(owner(h), () -> lib(x).getArraySize(x)), 0L);
    }

    @TruffleBoundary
    public static Object[] readIndex(Object h, long i) {
        Object x = foreign(h);
        return handle(owner(h), call(owner(h), () -> lib(x).readArrayElement(x, i)));
    }

    @TruffleBoundary
    public static Object writeIndex(Object h, long i, Object v) {
        Object x = foreign(h);
        Guest o = owner(h);
        Failure wrong = wrongGuest(o, v, false);
        if (wrong != null) {
            return wrong;
        }
        return failureOf(call(o, () -> {
            lib(x).writeArrayElement(x, i, argument(v));
            return null;
        }));
    }

    /** {@code As}: {@code dst} is a non-nil {@code *T} in an {@code any}; stores the conversion through it. */
    @TruffleBoundary
    public static Object convert(Node node, Object h, Object dst) {
        Object x = foreign(h);
        Iface d = (Iface) dst;
        GoType t = d.type.u().elem;
        Object r = call(owner(h), () -> ToGo.convert(t, x));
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

    private static final int ADAPTER_ENV = 3;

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
        graalgo.go.values.Env.set(env, 2, currentGuest()); // x's owner: its calls go into that guest
        GoLanguage lang = GoLanguage.get(null);
        return new Closure(lang.runtimeTypes().sharedTarget("graalgo/polyglot.adapter", () -> new AdapterRoot(lang)), env);
    }

    /** The code of every adapter: env {@code [func type, executable, its owner]}. */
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
                    graalgo.go.values.Env.get(a[0], 1, ADAPTER_ENV), (Guest) graalgo.go.values.Env.get(a[0], 2, ADAPTER_ENV), a);
        }
    }

    @TruffleBoundary
    private static Object run(Node node, GoType ft, Object x, Guest owner, Object[] a) {
        Object r = call(owner, () -> adapterResults(ft, lib(x).execute(x, adapterArguments(ft, a))));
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
        return handle(null, call(null, () -> {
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
        Failure wrong = wrongGuest(null, v, false);
        if (wrong != null) {
            return wrong;
        }
        return failureOf(call(null, () -> {
            Object bindings = env.getPolyglotBindings();
            lib(bindings).writeMember(bindings, n, argument(v));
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
        Object r = call(null, () -> env.lookupHostSymbol(n));
        if (r instanceof Failure f && f.kind() == EXCEPTION) {
            // Truffle's lookup error, the same for a class the filter refuses and one that does
            // not exist ("is not allowed or does not exist"): access.
            return new Object[] {null, Failure.refused(ACCESS, f.message())};
        }
        return handle(null, r);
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
     *
     * <p>{@code owner} is the guest the message goes into, null for a host call. The goroutine
     * takes the guest's owner lock first (D4: a wait is a Go park, before the bracket) and enters
     * nothing when the guest is closed or closing (row 2a). Inside the bracket the guest is the
     * goroutine's innermost one ({@link G#guest}): values handed over meanwhile are its own. When
     * the guest closes under the call — {@code Close} cancelled it, or it exited by itself — its
     * outermost bracket returns {@link #CLOSED} (rows 2b, 2c); a nested one rethrows, so the Go
     * frames in between unwind without their deferred calls, as an exit unwinds them.
     */
    static Object call(Guest owner, Message m) {
        SchedulerCore sched = SchedulerCore.current();
        G g = G.current(null);
        if (owner != null) {
            Failure refused = owner.enter(sched.foreignLevel() + 1);
            if (refused != null) {
                return refused;
            }
        }
        Guest outer = g.guest;
        // What Go frames that an exit unwinds (row 2c) leave behind: restored at the outermost bracket.
        G.Defer defers = g.defers;
        graalgo.go.runtime.GoPanic panic = g.panic;
        int stackBytes = g.stackBytes;
        int level;
        try {
            level = sched.enterForeign();
        } catch (Throwable t) {
            if (owner != null) {
                owner.exit(null, false);
            }
            throw t;
        }
        g.guest = owner;
        Object r;
        try {
            r = classify(sched::endsRunStrict, m, g, level);
        } catch (RuntimeException | Error t) {
            g.guest = outer;
            // Exiting first: once the run ends it closes the guests, and asking about a closed
            // guest's exception is pointless. Exiting is read again after the question: a run's
            // end that lands between the two (and closes the guest, so the question answers
            // false) is then seen.
            boolean endsRun = !sched.isExiting() && sched.endsRun(t);
            boolean exiting = sched.isExiting();
            Failed failed = owner == null ? Failed.RETHROW
                    : failed(t, endsRun || exiting, owner.outermost(level), owner.closedUnder(), owner.otherExitingHere());
            if (failed != Failed.CLOSED) {
                if (owner != null) {
                    owner.exit(null, false);
                }
                sched.abandonForeign();
                if (failed == Failed.END_GOROUTINE) {
                    throw sched.endedInForeign(endsRun);
                }
                throw t;
            }
            // Rows 2b, 2c: the guest closed under its outermost bracket; what Truffle threw for it
            // ("... leaks outside ...") arrives once the inner context is closed.
            g.defers = defers;
            g.panic = panic;
            g.stackBytes = stackBytes;
            r = owner.closedFailure();
        }
        g.guest = outer;
        if (owner != null) {
            try {
                owner.exit(null, true); // in the foreign part: a wait for a racing close holds no P
            } catch (RuntimeException | Error t) {
                sched.abandonForeign(); // the run ended during the wait
                throw t;
            }
        }
        sched.exitForeign();
        if (r instanceof Resume resume) {
            throw resume.unwinding();
        }
        return r;
    }

    /**
     * {@code t} unwinds a callback's Go frames. A guest's exit does so legitimately when a nested
     * bracket rethrows it (row 2c): Truffle runs the guest's {@code onExited} where the exit
     * meets that bracket's boundary, so the guest is no open one any more by the time it gets
     * here. An exit of a guest the thread is still inside fired in the Go frames themselves, or
     * in the runtime's Java code under them (a thread of the guest exited it while its owner ran
     * Go code, a Go wait included, whose registration would stay behind): Go's fatal error, as a
     * C {@code exit} in a cgo callback ends gc's process.
     */
    public static void callbackUnwound(SchedulerCore sched, Throwable t) {
        if (sched.isExiting() || sched.endsRun(t)) {
            return;
        }
        GoProcess p = GoContext.get(null).process();
        if (p != null && p.guests.exitingHere(null)) {
            sched.fatalError("a guest exited while Go code it called was running");
        }
    }

    /** What a bracket into a guest does with what its call threw ({@link #failed}). */
    enum Failed {
        /** Rows 2b, 2c: the guest closed under its outermost bracket; the call returns ErrClosed. */
        CLOSED,
        /**
         * Row 1 at the outermost bracket: the run is ending and what the guest threw belongs to
         * the guest's context, which the run's end closes, so nothing may ask about it later: the
         * goroutine ends as the teardown ends it ({@link SchedulerCore#endedInForeign}, BUG-0481).
         */
        END_GOROUTINE,
        /**
         * Everything else travels on unchanged: row 1 in a nested bracket (the guest frames above
         * unwind as they would) or as an {@code Error} (the Go context's own cancellation, a JVM
         * error); rows 8 and 9; a nested bracket of a guest that closed (2c); another guest's exit
         * crossing this one's frames, closing or not, on its way to that guest's callback (Go's
         * fatal error there).
         */
        RETHROW
    }

    /**
     * ADR-0026 §5 for a call into a guest that threw {@code t} past {@link #classify}: {@code
     * runEnds} (row 1: the interrupt judged at the bracket, or the run exits), whether this is the
     * goroutine's {@code outermost} bracket for the guest, whether the guest {@code closed} under
     * it, and whether {@code otherExiting}: another guest's exit is crossing its frames.
     */
    static Failed failed(Throwable t, boolean runEnds, boolean outermost, boolean closed, boolean otherExiting) {
        if (runEnds) {
            return outermost && t instanceof RuntimeException ? Failed.END_GOROUTINE : Failed.RETHROW;
        }
        if (t instanceof VirtualMachineError || !closed || !outermost || otherExiting) {
            return Failed.RETHROW;
        }
        return Failed.CLOSED;
    }

    /** {@link #call} for a host call: no guest, no lock. */
    static Object call(Message m) {
        return call(null, m);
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
            boolean travels;
            try {
                travels = endsRun.test(t) || !(t instanceof AbstractTruffleException);
            } catch (RuntimeException | Error refused) {
                clearCrossing(g, level); // a closed guest refused the question (rows 2b, 2c)
                throw refused;
            }
            if (travels) {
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
                if (thrown != null && sameException(endsRun, thrown, c.thrown)) {
                    if (c.kind == Crossing.PANIC) {
                        return new Resume((RuntimeException) c.value); // row 3
                    }
                    return goError(endsRun, g.guest, thrown, c.value); // row 5
                }
            } finally {
                c.clear(); // consumed, or the guest handled it
            }
        }
        if (thrown == null) {
            return result;
        }
        if (lib(thrown).isException(thrown)) {
            return exception(endsRun, g.guest, thrown, 0); // row 6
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
     * threw into foreign code: the same object, or a wrapper Truffle made of it in a context it
     * crossed — whose {@link GoGuestException#IDENTITY} reads {@code thrown}'s serial number (an
     * exception's wrapper from another context is never identical). Reading it may run foreign
     * code, as the bracket's capture of an exception may.
     */
    static boolean sameException(Predicate<Throwable> endsRun, Throwable t, Object thrown) {
        if (t == thrown) {
            return true;
        }
        if (!(thrown instanceof GoGuestException x)) {
            return false;
        }
        InteropLibrary l = lib(t);
        try {
            if (!l.isMemberReadable(t, GoGuestException.IDENTITY)) {
                return false;
            }
            return l.readMember(t, GoGuestException.IDENTITY) instanceof Long id && id == x.identity();
        } catch (InteropException e) {
            return false;
        } catch (AbstractTruffleException e) {
            // The guest's own code threw while it was asked (a JavaScript Proxy's trap, a Python
            // __getattr__): Go threw no such object. The run's end, or the guest's close, is no
            // answer: it goes on, to the bracket.
            if (endsRun.test(e) || !lib(e).isException(e)) {
                throw e;
            }
            return false;
        }
    }

    /** Row 5: the exception thrown for a callback's {@code error}, with that error to unwrap to. */
    private static Failure goError(Predicate<Throwable> endsRun, Guest owner, Object e, Object err) {
        return new Failure(EXCEPTION, "", "", new Handle(e, owner), frames(endsRun, e, lib(e)), null, err);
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
    private static Failure exception(Predicate<Throwable> endsRun, Guest owner, Object e, int depth) {
        InteropLibrary l = lib(e);
        String type = describe(endsRun, () -> l.hasMetaObject(e) ? GENERIC.getMetaQualifiedName(l.getMetaObject(e)) : null);
        String message = describe(endsRun, () -> l.hasExceptionMessage(e) ? l.getExceptionMessage(e) : l.toDisplayString(e));
        Frame[] frames = frames(endsRun, e, l);
        Failure cause = null;
        if (depth < MAX_CAUSES) {
            Object c = describeObject(endsRun, () -> l.hasExceptionCause(e) ? l.getExceptionCause(e) : null);
            if (c != null) {
                cause = exception(endsRun, owner, c, depth + 1);
            }
        }
        return new Failure(EXCEPTION, type, message, new Handle(e, owner), frames, cause, null);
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
        if (language == null && at instanceof SourceSection s) {
            // Truffle's stack trace elements have no language of their own (and a guest's is no
            // language of Go's context): the frame's source names it ("host" for a Java frame).
            language = s.getSource().getLanguage();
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

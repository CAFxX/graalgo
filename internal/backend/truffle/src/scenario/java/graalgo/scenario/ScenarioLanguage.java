package graalgo.scenario;

import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.Option;
import com.oracle.truffle.api.TruffleLanguage;
import com.oracle.truffle.api.TruffleSafepoint;
import com.oracle.truffle.api.exception.AbstractTruffleException;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.interop.InteropException;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.TruffleObject;
import com.oracle.truffle.api.interop.UnsupportedMessageException;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.RootNode;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;
import org.graalvm.options.OptionCategory;
import org.graalvm.options.OptionDescriptors;
import org.graalvm.options.OptionKey;
import org.graalvm.options.OptionStability;

/**
 * The scenario language (ADR-0026 §8, test tree only): a deterministic guest that covers the rules
 * of Go calling out without a real guest language's jars. Evaluating a scenario's name returns an
 * executable that behaves so when called ({@code args} are the call's arguments):
 *
 * <ul>
 *   <li>{@code identity x}: returns {@code x};
 *   <li>{@code call f a...}: returns {@code f(a...)};
 *   <li>{@code throw msg}: throws a {@code ScenarioError} with that message;
 *   <li>{@code catch-report|catch-rethrow|catch-swallow|catch-other f a...}: calls {@code f(a...)};
 *       an exception it throws is reported (its message returned), rethrown, swallowed (returns
 *       {@code "swallowed"}) or replaced by a {@code ScenarioError("other")};
 *   <li>{@code block}: waits forever, Truffle-blocked (a cancellation ends it);
 *   <li>{@code loop [latch]}: polls safepoints forever, once it opened the host
 *       {@code CountDownLatch}, if given;
 *   <li>{@code exit code}: exits its own context ({@code TruffleContext.closeExited});
 *   <li>{@code grants}: the context's effective grants, {@code "io=B threads=B process=B native=B
 *       host=B"};
 *   <li>{@code thread}: starts and joins a thread of its context: {@code "ok"}, or the refusal;
 *   <li>{@code thread-call f}: on a new thread of its context, calls {@code f(o)} with {@code o} a
 *       new {@code object} of its own; returns what {@code f} returned, after joining the thread;
 *   <li>{@code exit-thread code [latch]}: starts a thread of its context that exits it with
 *       {@code code} (once the host {@code CountDownLatch} opens, if given), and returns at once
 *       (the exit reaches this thread wherever it is then);
 *   <li>{@code hostclass name}: looks a host class up: {@code "ok"}, or the refusal;
 *   <li>{@code print s} / {@code eprint s}: writes {@code s} to the context's out / err;
 *   <li>{@code object}: a new executable (an identity) of its own;
 *   <li>{@code hook name a...}: runs the test's {@link #HOOKS} entry {@code name} on this thread.
 * </ul>
 *
 * <p>The option {@code scenario.Threads} is the thread policy: {@code single} refuses a second
 * thread as JavaScript does, {@code multi} allows it. {@link #live} counts the contexts not yet
 * disposed, so a test can tell that every guest closed.
 */
@TruffleLanguage.Registration(id = ScenarioLanguage.ID, name = "Scenario", characterMimeTypes = ScenarioLanguage.MIME,
        defaultMimeType = ScenarioLanguage.MIME)
public final class ScenarioLanguage extends TruffleLanguage<ScenarioLanguage.State> {
    public static final String ID = "scenario";
    static final String MIME = "application/x-graalgo-scenario";

    @Option(help = "The thread policy: single (one thread at a time, as JavaScript) or multi.",
            category = OptionCategory.USER, stability = OptionStability.STABLE)
    static final OptionKey<String> Threads = new OptionKey<>("single");

    /** Test hooks a {@code hook} scenario runs: (location, arguments) to result. */
    public static final Map<String, BiFunction<Node, Object[], Object>> HOOKS = new ConcurrentHashMap<>();

    private static final AtomicInteger LIVE = new AtomicInteger();

    private static final ContextReference<State> STATE = ContextReference.create(ScenarioLanguage.class);

    /** One context's state. */
    public static final class State {
        final Env env;

        State(Env env) {
            this.env = env;
        }
    }

    /** Whether a second thread may enter (the context's {@code scenario.Threads}); EXCLUSIVE: one per instance. */
    private volatile boolean multi;

    /** The scenario contexts created and not yet disposed, in this JVM. */
    public static int live() {
        return LIVE.get();
    }

    /** The {@code loop} scenarios that started, in this JVM: a test sees a guest spin. */
    public static int loops() {
        return LOOPS.get();
    }

    /** Waits until {@link #loops} reaches {@code n}, for at most {@code millis}: whether it did. */
    public static boolean awaitLoops(int n, long millis) throws InterruptedException {
        return await(LOOPS, c -> c >= n, millis);
    }

    /**
     * Waits until {@link #live} is {@code n}, for at most {@code millis}: whether it did. A guest
     * that a thread of its own exited is closed for Go before Truffle disposes of it, once that
     * thread has left.
     */
    public static boolean awaitLive(int n, long millis) throws InterruptedException {
        return await(LIVE, c -> c == n, millis);
    }

    private static boolean await(AtomicInteger counter, java.util.function.IntPredicate done, long millis)
            throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(millis);
        synchronized (counter) {
            for (long left = millis; !done.test(counter.get());
                    left = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())) {
                if (left <= 0) {
                    return false;
                }
                counter.wait(left);
            }
        }
        return true;
    }

    private static final AtomicInteger LOOPS = new AtomicInteger();

    /** The environment of the scenario context {@code location} runs in (a hook's). */
    public static Env env(Node location) {
        return STATE.get(location).env;
    }

    @Override
    protected OptionDescriptors getOptionDescriptors() {
        return new ScenarioLanguageOptionDescriptors();
    }

    @Override
    protected State createContext(Env env) {
        String policy = Threads.getValue(env.getOptions());
        if (!policy.equals("single") && !policy.equals("multi")) {
            throw new IllegalArgumentException("scenario.Threads: single or multi, not " + policy);
        }
        multi = policy.equals("multi");
        LIVE.incrementAndGet();
        return new State(env);
    }

    @Override
    protected void disposeContext(State state) {
        synchronized (LIVE) {
            LIVE.decrementAndGet();
            LIVE.notifyAll();
        }
    }

    @Override
    protected boolean isThreadAccessAllowed(Thread thread, boolean singleThreaded) {
        return multi || singleThreaded;
    }

    @Override
    protected CallTarget parse(ParsingRequest request) {
        String name = request.getSource().getCharacters().toString().strip();
        CallTarget body = new ScenarioRoot(this, name).getCallTarget();
        return new RootNode(this) {
            @Override
            public Object execute(VirtualFrame frame) {
                return new ScenarioFn(name, body);
            }
        }.getCallTarget();
    }

    /** A scenario's executable. */
    @ExportLibrary(InteropLibrary.class)
    static final class ScenarioFn implements TruffleObject {
        final String name;
        final CallTarget body;

        ScenarioFn(String name, CallTarget body) {
            this.name = name;
            this.body = body;
        }

        @ExportMessage
        boolean isExecutable() {
            return true;
        }

        @ExportMessage
        Object execute(Object[] arguments) {
            return body.call(arguments);
        }

        @ExportMessage
        @TruffleBoundary
        Object toDisplayString(boolean allowSideEffects) {
            return "scenario " + name;
        }

        /** Identity, as a real language has it: a value back from another context is itself. */
        @ExportMessage
        com.oracle.truffle.api.utilities.TriState isIdenticalOrUndefined(Object other) {
            return com.oracle.truffle.api.utilities.TriState.valueOf(this == other);
        }

        @ExportMessage
        @TruffleBoundary
        int identityHashCode() {
            return System.identityHashCode(this);
        }
    }

    /** The scenario language's exception: a guest exception with a meta-object. */
    @ExportLibrary(InteropLibrary.class)
    static final class ScenarioError extends AbstractTruffleException {
        private static final long serialVersionUID = 1L;

        ScenarioError(String message, Node location) {
            super(message, location);
        }

        @ExportMessage
        boolean hasMetaObject() {
            return true;
        }

        @ExportMessage
        Object getMetaObject() {
            return ErrorType.INSTANCE;
        }
    }

    /**
     * An exception of another context whose members all read {@code read}: a number, an exception
     * the read throws, {@link #UNKNOWN} (an interop failure) — or, null, none is readable. Unit
     * tests script with it what a foreign wrapper of a crossing exception answers.
     */
    @ExportLibrary(InteropLibrary.class)
    public static final class Wrapped extends AbstractTruffleException {
        private static final long serialVersionUID = 1L;
        public static final Object UNKNOWN = new Object();
        private final transient Object read;

        public Wrapped(Object read) {
            super("wrapped");
            this.read = read;
        }

        @ExportMessage
        boolean hasMembers() {
            return true;
        }

        @ExportMessage
        Object getMembers(@SuppressWarnings("unused") boolean includeInternal) throws UnsupportedMessageException {
            throw UnsupportedMessageException.create();
        }

        @ExportMessage
        boolean isMemberReadable(@SuppressWarnings("unused") String member) {
            return read != null;
        }

        @ExportMessage
        Object readMember(String member) throws com.oracle.truffle.api.interop.UnknownIdentifierException {
            if (read == UNKNOWN) {
                throw com.oracle.truffle.api.interop.UnknownIdentifierException.create(member);
            }
            if (read instanceof RuntimeException e) {
                throw e;
            }
            return read;
        }
    }

    /** The meta-object of {@link ScenarioError}. */
    @ExportLibrary(InteropLibrary.class)
    static final class ErrorType implements TruffleObject {
        static final ErrorType INSTANCE = new ErrorType();

        @ExportMessage
        boolean isMetaObject() {
            return true;
        }

        @ExportMessage
        Object getMetaQualifiedName() {
            return "scenario.Error";
        }

        @ExportMessage
        Object getMetaSimpleName() {
            return "Error";
        }

        @ExportMessage
        boolean isMetaInstance(Object instance) {
            return instance instanceof ScenarioError;
        }

        @ExportMessage
        Object toDisplayString(boolean allowSideEffects) {
            return "scenario.Error";
        }
    }

    /** The body of a scenario's executable. */
    static final class ScenarioRoot extends RootNode {
        private final String name;

        ScenarioRoot(ScenarioLanguage language, String name) {
            super(language);
            this.name = name;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public Object execute(VirtualFrame frame) {
            return run(frame.getArguments());
        }

        @TruffleBoundary
        private Object run(Object[] a) {
            InteropLibrary lib = InteropLibrary.getUncached();
            State state = STATE.get(this);
            switch (name) {
                case "identity":
                    return arg(a, 0);
                case "call":
                    return call(lib, a);
                case "throw":
                    throw new ScenarioError(text(lib, arg(a, 0), "scenario error"), this);
                case "catch-report":
                case "catch-rethrow":
                case "catch-swallow":
                case "catch-other":
                    try {
                        return call(lib, a);
                    } catch (AbstractTruffleException e) {
                        return switch (name) {
                            case "catch-report" -> message(lib, e);
                            case "catch-rethrow" -> throw e;
                            case "catch-swallow" -> "swallowed";
                            default -> throw new ScenarioError("other", this);
                        };
                    }
                case "block":
                    TruffleSafepoint.setBlockedThreadInterruptible(this, CountDownLatch::await, new CountDownLatch(1));
                    throw new IllegalStateException("scenario block: the latch opened");
                case "loop":
                    synchronized (LOOPS) {
                        LOOPS.incrementAndGet();
                        LOOPS.notifyAll();
                    }
                    if (a.length > 0 && state.env.isHostObject(a[0]) && state.env.asHostObject(a[0]) instanceof CountDownLatch l) {
                        l.countDown();
                    }
                    for (;;) {
                        TruffleSafepoint.poll(this);
                    }
                case "exit":
                    state.env.getContext().closeExited(this, (int) number(lib, arg(a, 0), 1));
                    throw new IllegalStateException("scenario exit: closeExited returned");
                case "grants":
                    Env env = state.env;
                    return "io=" + env.isFileIOAllowed() + " threads=" + env.isCreateThreadAllowed() + " process="
                            + env.isCreateProcessAllowed() + " native=" + env.isNativeAccessAllowed() + " host="
                            + env.isHostLookupAllowed();
                case "thread":
                    return thread(state.env);
                case "thread-call":
                    return threadCall(lib, state.env, arg(a, 0));
                case "exit-thread":
                    int code = (int) number(lib, arg(a, 0), 1);
                    Object gate = a.length > 1 && state.env.isHostObject(a[1]) ? state.env.asHostObject(a[1]) : null;
                    state.env.newTruffleThreadBuilder(() -> {
                        if (gate instanceof CountDownLatch l) {
                            TruffleSafepoint.setBlockedThreadInterruptible(null, CountDownLatch::await, l);
                        }
                        state.env.getContext().closeExited(null, code);
                    }).build().start();
                    return "started";
                case "hostclass":
                    try {
                        state.env.lookupHostSymbol(text(lib, arg(a, 0), ""));
                        return "ok";
                    } catch (RuntimeException e) {
                        return "refused: " + e.getMessage();
                    }
                case "print":
                case "eprint":
                    byte[] b = text(lib, arg(a, 0), "").getBytes(StandardCharsets.UTF_8);
                    try {
                        var out = name.equals("print") ? state.env.out() : state.env.err();
                        out.write(b);
                        out.flush();
                    } catch (java.io.IOException e) {
                        throw new ScenarioError("write: " + e.getMessage(), this);
                    }
                    return b.length;
                case "object":
                    return new ScenarioFn("identity", new ScenarioRoot(getLanguage(ScenarioLanguage.class), "identity")
                            .getCallTarget());
                case "hook":
                    BiFunction<Node, Object[], Object> hook = HOOKS.get(text(lib, arg(a, 0), ""));
                    if (hook == null) {
                        throw new ScenarioError("no hook " + arg(a, 0), this);
                    }
                    return hook.apply(this, Arrays.copyOfRange(a, 1, a.length));
                default:
                    throw new ScenarioError("no scenario " + name, this);
            }
        }

        private Object call(InteropLibrary lib, Object[] a) {
            try {
                return lib.execute(arg(a, 0), Arrays.copyOfRange(a, Math.min(1, a.length), a.length));
            } catch (InteropException e) {
                throw new ScenarioError("call: " + e.getMessage(), this);
            }
        }

        private String thread(Env env) {
            try {
                Thread t = env.newTruffleThreadBuilder(() -> {}).build();
                t.start();
                TruffleSafepoint.setBlockedThreadInterruptible(this, Thread::join, t);
                return "ok";
            } catch (IllegalStateException | SecurityException e) {
                return "refused: " + e.getMessage();
            }
        }

        private Object threadCall(InteropLibrary lib, Env env, Object f) {
            Object own = new ScenarioFn("identity", new ScenarioRoot(getLanguage(ScenarioLanguage.class), "identity")
                    .getCallTarget());
            Object[] result = new Object[1];
            Thread t = env.newTruffleThreadBuilder(() -> {
                try {
                    result[0] = lib.execute(f, own);
                } catch (InteropException | AbstractTruffleException e) {
                    result[0] = "error: " + e.getMessage();
                }
            }).build();
            t.start();
            TruffleSafepoint.setBlockedThreadInterruptible(this, Thread::join, t);
            return result[0];
        }

        private static Object arg(Object[] a, int i) {
            return i < a.length ? a[i] : 0;
        }

        private static String message(InteropLibrary lib, AbstractTruffleException e) {
            try {
                return lib.hasExceptionMessage(e) ? lib.asString(lib.getExceptionMessage(e)) : String.valueOf(e.getMessage());
            } catch (UnsupportedMessageException x) {
                return String.valueOf(e.getMessage());
            }
        }

        private static String text(InteropLibrary lib, Object x, String otherwise) {
            try {
                return lib.isString(x) ? lib.asString(x) : otherwise;
            } catch (UnsupportedMessageException e) {
                return otherwise;
            }
        }

        private static long number(InteropLibrary lib, Object x, long otherwise) {
            try {
                return lib.fitsInLong(x) ? lib.asLong(x) : otherwise;
            } catch (UnsupportedMessageException e) {
                return otherwise;
            }
        }
    }
}

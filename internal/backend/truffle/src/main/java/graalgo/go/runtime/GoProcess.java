package graalgo.go.runtime;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.RootCallTarget;
import com.oracle.truffle.api.nodes.Node;
import graalgo.go.types.GoType;
import graalgo.go.types.Method;
import graalgo.go.types.TypeTable;
import graalgo.go.values.Flat;
import graalgo.go.values.Iface;
import graalgo.go.values.Str;
import graalgo.jfr.ParkReason;
import graalgo.runtime.GoErrorValue;
import graalgo.sched.SchedulerCore;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * One run of a bundle inside a Go context (truffle-design §2.4, context-level state): the
 * package-level variable storage and the narrow adapter onto the existing scheduler — goroutine
 * start, the fatal-panic report, and the standard error stream of {@code print}.
 */
public final class GoProcess {
    /**
     * The caller location of a call the runtime makes from Java (a goroutine's entry, package
     * initialization, a method value called by the runtime): none. Calls from Java always pass a
     * location, {@code target.call(location, args)}: {@code CallTarget.call(Object...)} brackets
     * the call with the calling thread's {@code EncapsulatingNodeReference} (set on entry, restored
     * on exit), and in carrier mode a goroutine parked inside the call resumes on another carrier,
     * so the restore would write the first carrier's reference from the second (a Truffle assertion
     * under {@code -ea}, a cross-thread race without). NodeConventionsTest rule G1-calltarget
     * rejects {@code call(Object...)} in the new path and the shared runtime.
     */
    public static final Node NO_CALLER = null;

    /**
     * Package-level variables, one flat object per package (indexed by package unit), never
     * replaced: compiled code with a constant process folds a package's object (performance.md §8.10).
     */
    @com.oracle.truffle.api.CompilerDirectives.CompilationFinal(dimensions = 1) public final Flat[] globals;
    private final SchedulerCore sched;
    private final OutputStream err;
    public final TypeTable types;
    /** The {@code uintptr} handle table of this process (GG-0075). */
    public final Handles handles = new Handles();
    /** The pc table and stack walks of this process (runtime.Callers, tracebacks). */
    public final Stacks stacks = new Stacks();
    /**
     * The addressable wrapper of each string storage array ({@link Unsafe#strData}), keyed
     * weakly by the array (arrays hash by identity): every string over the same bytes, a
     * substring made before or after the first {@code unsafe.StringData}, has its data pointer
     * in the same object, so pointer differences are byte offsets as in gc. The wrapper is held
     * weakly too (it holds the array): while a pointer to it lives, it is the one returned.
     */
    private final java.util.WeakHashMap<byte[], java.lang.ref.WeakReference<Flat>> strWrappers =
            new java.util.WeakHashMap<>();

    /** The wrapper of string storage {@code b} ({@link #strWrappers}), made by {@code make} on first use. */
    @TruffleBoundary
    public Flat strWrapper(byte[] b, java.util.function.Function<byte[], Flat> make) {
        synchronized (strWrappers) {
            java.lang.ref.WeakReference<Flat> r = strWrappers.get(b);
            Flat f = r == null ? null : r.get();
            if (f == null) {
                f = make.apply(b);
                strWrappers.put(b, new java.lang.ref.WeakReference<>(f));
            }
            return f;
        }
    }
    /**
     * The runtime state of this process's timers ({@code time.newTimer}), keyed weakly by the
     * {@code *Timer} object (graalgo.go.intrinsics.TimeIntrinsics owns the values). Per process,
     * never static: a static map's values (which reach the process) kept a closed context's whole
     * program alive until the map's next use (BUG-0052).
     */
    public final java.util.Map<graalgo.go.values.Flat, Object> timers =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    /**
     * {@code sync}'s semaphore table (gc's {@code semtable}; graalgo.go.intrinsics.SyncIntrinsics
     * owns it), created on first use under this object's lock.
     */
    public volatile Object semtable;
    /**
     * {@code sync}'s pool cleanup ({@code runtime_registerPoolCleanup}), run by {@code runtime.GC}
     * as gc runs it at the start of every collection; null until {@code sync} initializes.
     */
    public volatile graalgo.go.values.Closure poolCleanup;
    /** {@code internal/godebug}'s update hook ({@code setUpdate}): called with the GODEBUG setting when it changes. */
    public volatile graalgo.go.values.Closure godebugUpdate;
    /**
     * {@code graalgo/polyglot.Value}'s type, registered by the package's {@code init} (ADR-0026
     * §1; {@code graalgo.interop.Foreign#register}); null while the program has none. Conversions
     * recognize the handle type by it, never by name.
     */
    public volatile graalgo.go.types.GoType foreignValue;
    /**
     * The package's {@code func(failure unsafe.Pointer) error}, registered with
     * {@link #foreignValue}: how a func adapter ({@code As} into a func type) reports a failure.
     */
    public volatile graalgo.go.values.Closure foreignFail;
    /** The guest contexts this run made and has not closed (ADR-0026 §6); the run's end closes them. */
    public final graalgo.interop.Guests guests = new graalgo.interop.Guests();

    /** Finalizers and cleanups (runtime.SetFinalizer, runtime.AddCleanup) of this process. */
    public final Finalizers finalizers;
    /** {@code runtime.GC} calls so far (gc {@code MemStats.NumForcedGC}). */
    public final java.util.concurrent.atomic.AtomicLong numForcedGC = new java.util.concurrent.atomic.AtomicLong();
    /**
     * Bytes {@code runtime.ReadMemStats} of this process allocated itself (MXBean results, a
     * collector's {@code GcInfo}: ~20 KB a call) before reading the allocation counter. gc's
     * allocates nothing, so its {@code TotalAlloc} leaves them out: otherwise a program that
     * measures a window between two calls sees the second call's own allocation (BUG-0470).
     */
    public final java.util.concurrent.atomic.AtomicLong memStatsAllocated = new java.util.concurrent.atomic.AtomicLong();
    /**
     * The largest {@code MemStats.TotalAlloc} reported so far: gc's is cumulative, and the JVM's
     * figures are not monotonic (concurrent calls subtracting each other's {@link
     * #memStatsAllocated}, the heap in use falling after a collection, an exited thread's bytes).
     */
    public final java.util.concurrent.atomic.AtomicLong totalAlloc = new java.util.concurrent.atomic.AtomicLong();

    /** The link's {@code -X runtime.godebugDefault}: the program's default GODEBUG settings. */
    public final String godebugDefault;
    /** gc's {@code debug.panicnil}: 1 makes {@code panic(nil)} panic with a nil value. */
    private volatile int panicNil;

    /** The environment the program starts with. */
    public final Environ environ;
    /** Whether {@code GOTRACEBACK} asks for every goroutine in fatal reports. */
    private final boolean envAllTraces;

    /** Whether a fatal panic's report lists every goroutine ({@link #setTraceback}). */
    private volatile boolean allTraces;

    /**
     * The absolute path of the linked executable the program runs from, which is what gc's
     * {@code /proc/self/exe} names; here that link names the JVM, so {@code os.Executable}
     * answers this instead (a program re-executing itself runs the launcher stub, not {@code java}).
     */
    public final String executable;

    /**
     * The program's standard descriptors when its context supplies the streams
     * ({@code go.Stdio=context}, ADR-0025 S1); null when they are the process's.
     */
    public final graalgo.syscall.Stdio stdio;

    public GoProcess(Flat[] globals, SchedulerCore sched, OutputStream err, TypeTable types, String godebugDefault,
            Environ environ, String executable, graalgo.syscall.Stdio stdio) {
        this.executable = executable;
        this.stdio = stdio;
        this.globals = globals;
        this.sched = sched;
        this.err = err;
        this.types = types;
        this.godebugDefault = godebugDefault;
        this.finalizers = new Finalizers(this, sched);
        this.environ = environ;
        this.panicNil = Godebug.startup("panicnil", godebugDefault, environ.text("GODEBUG"));
        this.envAllTraces = allTraces(environ.text("GOTRACEBACK"));
        this.allTraces = envAllTraces;
    }

    public int panicNil() {
        return panicNil;
    }

    /** gc {@code reparsedebugvars}: the GODEBUG environment variable changed to {@code env}. */
    @TruffleBoundary
    public void godebugChanged(String env) {
        panicNil = Godebug.reparse("panicnil", godebugDefault, env, panicNil);
    }

    /** This program's scheduler. */
    public SchedulerCore scheduler() {
        return sched;
    }

    @TruffleBoundary
    public void writeErr(byte[] bytes) {
        try {
            if (stdio != null) {
                stdio.writeRuntime(bytes); // ordered with descriptor 2's writes (ADR-0025 S1)
                return;
            }
            err.write(bytes);
            err.flush();
        } catch (IOException lost) {
            // As gc, which ignores a failed write to descriptor 2: the program goes on, and a
            // fatal report still reaches the crash descriptor and the exit status.
        }
    }

    /** The {@code go} statement: a new goroutine calling {@code target(args)}. */
    @TruffleBoundary
    public void go(RootCallTarget target, Object[] args) {
        sched.spawn(() -> run(() -> target.call(NO_CALLER, args)));
    }

    /**
     * Runs a goroutine body. A panic that reaches the goroutine's top is fatal to the process
     * (gc fatalpanic): the panic chain and a goroutine header go to stderr, exit status 2.
     */
    @TruffleBoundary
    public void run(Runnable body) {
        try {
            body.run();
        } catch (GoPanic p) {
            fatalPanic(p);
        } catch (Fatal f) {
            // Reported where it was thrown; the process is exiting.
        }
    }

    /** Unwinds the goroutine after a fatal error was reported: no deferred call runs (gc throw). */
    public static final class Fatal extends com.oracle.truffle.api.nodes.ControlFlowException {
        private static final long serialVersionUID = 1L;
    }

    /**
     * gc's {@code throw}: {@code fatal error: text}, the goroutine header, exit status 2. Not a
     * panic — nothing recovers it and no deferred call runs.
     */
    @TruffleBoundary
    public Fatal fatal(String text) {
        StringBuilder sb = new StringBuilder("\ngoroutine ").append(sched.currentGoroutine().id).append(" [running]:\n");
        traceback(sb, stacks.current(0, MAX_FRAMES + 1));
        printAndExit("fatal error: " + text + "\n", sb.toString());
        return new Fatal();
    }

    /**
     * gc's crash on a fatal signal the program raised itself ({@code runtime.Breakpoint}'s
     * {@code SIGTRAP}): the signal line, the register line, the goroutine, exit status 2.
     */
    @TruffleBoundary
    public Fatal signal(String signal, String registers) {
        StringBuilder sb = new StringBuilder(signal).append('\n').append(registers).append("\n\ngoroutine ")
                .append(sched.currentGoroutine().id).append(" [running]:\n");
        traceback(sb, stacks.current(0, MAX_FRAMES + 1));
        printAndExit("", sb.toString());
        return new Fatal();
    }

    private void fatalPanic(GoPanic top) {
        // A returning main waits for the report (gc runningPanicDefers) while it renders; the
        // text claims the process's one report before it prints.
        sched.beginPanicReport();
        try {
            reportPanic(top);
        } finally {
            sched.endPanicReport();
        }
    }

    private void reportPanic(GoPanic top) {
        // gc preprintpanics: every Error()/String() runs before anything prints; a method that
        // panics turns the report into the throw "panic while printing panic value".
        String chain;
        try {
            chain = renderChain(top);
        } catch (GoPanic inner) {
            panicWhilePrinting(throwValueText(inner.value));
            return;
        } catch (graalgo.runtime.Goexit g) {
            // gc recovers nothing from a Goexit here and its runtime then crashes ("fatal error:
            // unknown pc", a gc defect); the panic stays fatal and the cause is named.
            panicWhilePrinting("runtime.Goexit called");
            return;
        }
        StringBuilder sb = new StringBuilder(chain);
        // gc prints the signal line whenever the goroutine took the signal, even if a later
        // panic replaced the one it raised.
        for (GoPanic p = top; p != null; p = p.link) {
            if (p.value instanceof Iface i && i.data instanceof GoErrorValue e && e.signalSegv()) {
                sb.append("[signal SIGSEGV: segmentation violation code=0x1 addr=0x0 pc=0x0]\n");
                break;
            }
        }
        sb.append("\ngoroutine ").append(sched.currentGoroutine().id).append(" [running]:\n");
        traceback(sb, stacks.of(top));
        if (allTraces) {
            otherGoroutines(sched, sb);
        }
        printAndExit("", sb.toString());
    }

    private void panicWhilePrinting(String cause) {
        printAndExit("fatal error: panic while printing panic value: " + cause + "\n",
                "\ngoroutine " + sched.currentGoroutine().id + " [running]:\n");
    }

    /**
     * Prints a rendered fatal report and exits 2, unless another report or an exit won. See
     * {@link SchedulerCore#copyToCrashOutput} for its two parts.
     */
    private void printAndExit(String head, String body) {
        if (!sched.claimFatalReport()) {
            return;
        }
        try {
            writeErr((head + body).getBytes(StandardCharsets.UTF_8));
        } finally {
            // The claim is the only one: an embedder's stream that throws must not keep the
            // copy, its descriptor and the exit from happening.
            sched.copyToCrashOutput(body);
            sched.requestExit(2);
        }
    }

    /** {@code runtime/debug.SetCrashOutput}'s descriptor; returns the previous one. */
    @TruffleBoundary
    public long setCrashFd(long fd) {
        return sched.setCrashFd(Math.toIntExact(fd));
    }

    /**
     * {@code runtime.Stack}'s text: the calling goroutine's header and frames, gc's format, and
     * with {@code all} the other goroutines.
     */
    @TruffleBoundary
    public String stackText(boolean all) {
        StringBuilder sb = new StringBuilder("goroutine ").append(sched.currentGoroutine().id).append(" [running]:\n");
        traceback(sb, stacks.current(0, MAX_FRAMES + 1));
        if (all) {
            otherGoroutines(sched, sb);
        }
        return sb.toString();
    }

    /**
     * The goroutines of {@code sched} but the caller's in a traceback of all of them (gc {@code
     * tracebackothers}; a SIGQUIT's report): header and wait reason. Their frames are on stacks only
     * they can walk ({@link Stacks}), which gc's own line for such a goroutine says.
     */
    public static void otherGoroutines(SchedulerCore sched, StringBuilder sb) {
        for (SchedulerCore.GoroutineStatus g : sched.otherGoroutines()) {
            sb.append("\ngoroutine ").append(g.id()).append(" [").append(g.status())
                    .append("]:\n\tgoroutine not running; stack unavailable\n");
        }
    }

    /**
     * {@code runtime/debug.SetTraceback(level)}: whether a fatal panic lists every goroutine. As
     * in gc, the level cannot go below the {@code GOTRACEBACK} environment variable's.
     */
    @TruffleBoundary
    public void setTraceback(Str level) {
        allTraces = envAllTraces || allTraces(level.toString());
    }

    /** gc {@code setTraceback}: every level but none and single traces all goroutines. */
    static boolean allTraces(String level) {
        return level != null && !(level.isEmpty() || level.equals("none") || level.equals("single") || level.equals("0"));
    }

    /** gc's traceback frame limit ({@code tracebackInnerFrames + tracebackOuterFrames}). */
    static final int MAX_FRAMES = 100;

    /**
     * The frames of a goroutine's traceback, gc's format (WP-TR-AUDIT-6): at most
     * {@link #MAX_FRAMES}, then gc's elision line.
     */
    private static void traceback(StringBuilder sb, List<Stacks.Frame> frames) {
        if (frames.size() > MAX_FRAMES) {
            Stacks.render(sb, frames, MAX_FRAMES);
            sb.append("...additional frames elided...\n");
        } else {
            Stacks.render(sb, frames, frames.size());
        }
    }

    /**
     * gc's repanic test, {@code *efaceOf(&p.link.arg) == *efaceOf(&p.arg)}: the two interface
     * words are equal. The same boxed value is; so is a re-boxed pointer-shaped value (gc stores
     * it in the data word itself) with the same type and address — {@code panic(r.(*T))} after
     * {@code r := recover()}. Any other re-boxing gets a new data word under gc.
     */
    private static boolean sameEface(Object a, Object b) {
        if (a == b) {
            return true;
        }
        if (a instanceof Iface x && b instanceof Iface y && x.type.key.equals(y.type.key)) {
            int k = x.type.u().kind;
            if (k == GoType.POINTER || k == GoType.UNSAFE_POINTER || k == GoType.CHAN) {
                return Values.equal(x.type, x.data, y.data);
            }
        }
        return false;
    }

    /** gc printpanics: oldest first, later panics indented, recovery annotations. */
    private String renderChain(GoPanic top) {
        List<GoPanic> chain = new ArrayList<>();
        for (GoPanic p = top; p != null; p = p.link) {
            chain.add(p);
        }
        int n = chain.size();
        boolean[] repanicked = new boolean[n];
        String[] text = new String[n];
        for (int i = 0; i < n; i++) {
            if (i + 1 < n && sameEface(chain.get(i + 1).value, chain.get(i).value)) {
                repanicked[i + 1] = true;
                continue;
            }
            text[i] = renderValue(chain.get(i).value);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = n - 1; i >= 0; i--) {
            if (i < n - 1) {
                if (repanicked[i + 1]) {
                    continue; // gc: the re-raise of a repanicked value is not printed
                }
                sb.append('\t');
            }
            GoPanic p = chain.get(i);
            sb.append("panic: ").append(text[i]);
            if (p.recovered && repanicked[i]) {
                sb.append(" [recovered, repanicked]");
            } else if (p.recovered) {
                sb.append(" [recovered]");
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /**
     * gc printpanicval: {@code Error()} for a value that implements {@code error},
     * {@code String()} for a {@code Stringer} — satisfaction by name and signature, as gc's
     * type switch decides it — else by kind; any other value prints as its type and the
     * address of its data word, which the test normalizer masks.
     */
    private String renderValue(Object value) {
        if (value == null) {
            return "nil"; // panic(nil) under GODEBUG=panicnil=1
        }
        Iface v = (Iface) value;
        if (v.data instanceof GoErrorValue e) {
            return indent(e.errorString());
        }
        for (GoType iface : new GoType[] {types.error, types.stringer}) {
            String s = callStringMethod(v, iface);
            if (s != null) {
                return indent(s);
            }
        }
        GoType t = v.type;
        GoType u = t.u();
        String s;
        if (u.kind == GoType.STRING) {
            s = indent(v.data.toString());
            return t.isNamed() ? t.str() + "(\"" + s + "\")" : s;
        } else if (u.kind == GoType.BOOL || u.isInteger() || u.isFloat() || u.isComplex()) {
            s = new String(Values.format(new GoType[] {u}, new Object[] {v.data}, false), StandardCharsets.UTF_8);
            return t.isNamed() ? t.str() + "(" + s + ")" : s;
        }
        return "(" + t.str() + ") " + Values.address(v.data);
    }

    /**
     * The result of the one method of {@code iface} ({@code error}'s {@code Error}, {@code Stringer}'s
     * {@code String}) on {@code v}, or null when {@code v}'s dynamic type does not implement it.
     * Runs Go code: on a goroutine only, and a panic of the method propagates.
     */
    private static String callStringMethod(Iface v, GoType iface) {
        graalgo.go.types.Itab itab = v.type.itab(iface);
        if (itab == null) {
            return null;
        }
        Method m = itab.methods()[0];
        return m.target().call(NO_CALLER, null, Receivers.adapt(m, v.data, null)).toString();
    }

    /**
     * {@code err.Error()} of a non-nil {@code error} value: a host-initiated call's failed result
     * (ADR-0025 S2). On a goroutine; a panic of {@code Error} propagates.
     */
    @TruffleBoundary
    public String errorText(Iface err) {
        if (err.data instanceof GoErrorValue e) {
            return e.errorString();
        }
        return callStringMethod(err, types.error);
    }

    /**
     * The panic lines of gc's report of {@code top} ({@code printpanics}: {@code panic: …}, the
     * chain indented), without the goroutine trace: the message a host sees for a panic out of a
     * host-initiated call (ADR-0025 S2). On a goroutine, as gc renders it before it prints.
     */
    @TruffleBoundary
    public String panicText(GoPanic top) {
        try {
            return renderChain(top).stripTrailing();
        } catch (GoPanic inner) {
            return "panic while printing panic value: " + throwValueText(inner.value);
        } catch (graalgo.runtime.Goexit g) {
            return "panic while printing panic value: runtime.Goexit called";
        }
    }

    /**
     * gc preprintpanics' recover: a value of the predeclared type {@code string} prints as is,
     * any other value as {@code type <dynamic type>}.
     */
    private static String throwValueText(Object value) {
        if (value == null) {
            return "nil";
        }
        Iface v = (Iface) value;
        if (v.data instanceof GoErrorValue e && e.typeName() != null) {
            return "type " + e.typeName();
        }
        if (!v.type.isNamed() && v.type.kind == GoType.STRING) {
            return v.data.toString();
        }
        return "type " + v.type.str();
    }

    private static String indent(String s) {
        return s.replace("\n", "\n\t");
    }

    /** Blocks the current goroutine forever (operations on nil channels). */
    @TruffleBoundary
    public void blockForever(String waitReason) {
        for (;;) {
            sched.parkCurrent(null, ParkReason.CHANNEL, waitReason);
        }
    }

    /** The process of the context entered on this thread. */
    public static GoProcess get(Node node) {
        return graalgo.language.GoContext.get(node).process();
    }
}

package graalgo.language;

import com.oracle.truffle.api.Assumption;
import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.CompilationFinal;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.TruffleContext;
import com.oracle.truffle.api.TruffleSafepoint;
import com.oracle.truffle.api.exception.AbstractTruffleException;
import com.oracle.truffle.api.interop.ExceptionType;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.UnsupportedMessageException;
import com.oracle.truffle.api.TruffleLanguage.ContextReference;
import com.oracle.truffle.api.TruffleLanguage.Env;
import com.oracle.truffle.api.nodes.Node;
import graalgo.sched.SchedulerCore;
import java.util.List;
import java.util.function.Function;

/**
 * One Go program run inside a polyglot context (truffle-design §2.3–2.6).
 *
 * <p>Owns the {@link Env} and runs the program: scheduler with
 * goroutine threads built through the polyglot thread builder, {@code main}
 * as the first goroutine, the exit status. The runtime's process-global
 * statics (the installed scheduler, type/itab tables) stay where they
 * are until TR-5 (§2.4).
 */
public final class GoContext {
    private static final ContextReference<GoContext> REFERENCE =
            ContextReference.create(GoLanguage.class);

    /** The scheduler of the last run, torn down when the context closes. */
    private volatile SchedulerCore scheduler;

    /**
     * The context whose {@link #runBundle} executes a program right now, or
     * null. Claimed and released under the class lock ({@link #claimRun}),
     * so two contexts (or two threads evaluating one context) can never
     * run programs concurrently on the process-global runtime state.
     */
    private static GoContext runningContext;

    final GoLanguage language;
    final Env env;
    private final TruffleContext truffleContext;
    private final boolean virtualThreads;
    /** Goroutines are continuations on carriers (ADR-0018), not one thread each. */
    private final boolean carrierMode;
    /** {@code go.Stdio=process}: descriptors 0–2 are the process's (the launchers), not the context's streams. */
    private final boolean processStdio;
    /** The context's input as its runs share it; null under {@code go.Stdio=process}. */
    private final graalgo.syscall.ContextInput input;

    GoContext(GoLanguage language, Env env) {
        this.language = language;
        this.env = env;
        this.truffleContext = env.getContext();
        String stdio = env.getOptions().get(GoLanguage.Stdio);
        if (!stdio.equals("context") && !stdio.equals("process")) {
            throw new IllegalArgumentException("go.Stdio must be 'context' or 'process', got '" + stdio + "'");
        }
        this.processStdio = stdio.equals("process");
        this.input = processStdio ? null : new graalgo.syscall.ContextInput(env.in());
        // Unset: carrier mode (GG-0074), or -Dgraalgo.sched.goroutines=thread (the opt-in thread mode).
        String threads = env.getOptions().hasBeenSet(GoLanguage.GoroutineThreads)
                ? env.getOptions().get(GoLanguage.GoroutineThreads)
                : SchedulerCore.carrierModeDefault() ? "carrier" : "virtual";
        switch (threads) {
            case "carrier" -> {
                carrierMode = true;
                virtualThreads = false;
            }
            case "thread", "virtual" -> {
                carrierMode = false;
                virtualThreads = true;
            }
            case "platform" -> {
                carrierMode = false;
                virtualThreads = false;
            }
            default -> throw new IllegalArgumentException("go.GoroutineThreads must be 'carrier', "
                    + "'thread', 'virtual' or 'platform', got '" + threads + "'");
        }
    }

    public static GoContext get(Node node) {
        return REFERENCE.get(node);
    }

    private static IllegalStateException oneProgramAtATime() {
        return new IllegalStateException("graalgo runs one Go program per process at a "
                + "time until its runtime state is per-context (truffle-design TR-5); "
                + "another Go program is running");
    }

    /**
     * Atomically claims the single program slot for {@code context}; fails if any program
     * (another context's, or a concurrent eval of this one) is running. Until TR-5 the
     * scheduler and type tables are process-global.
     */
    private static synchronized void claimRun(GoContext context) {
        if (runningContext != null) {
            throw oneProgramAtATime();
        }
        runningContext = context;
    }

    private static synchronized void releaseRun(GoContext context) {
        if (runningContext == context) {
            runningContext = null;
        }
    }

    /**
     * Context close (truffle-design §2.3): goroutines the program left
     * behind — frozen by exit, blocked forever — are torn down so the
     * polyglot layer finds every goroutine thread finished. A goroutine
     * that cannot be stopped (in a blocking system call) is reported.
     */
    void finalizeContext() {
        try {
            endRun(0); // before the teardown, which may take its time or fail
        } finally {
            try {
                terminatePrevious();
            } finally {
                releaseLibrary();
            }
        }
    }

    /**
     * The last run is over, however it ended: its goroutines stop where they are (an exit with
     * {@code status}, unless it exited already), its guests close (ADR-0026 §6: Truffle does not
     * interrupt an inner context by itself, and the next run is in this same context), and then
     * the context's streams are not theirs any more — in that order, so none of them runs on to
     * see its input end. Idempotent.
     */
    private void endRun(int status) {
        SchedulerCore sched = scheduler;
        if (sched != null && !sched.isExiting()) {
            sched.requestExit(status);
        }
        graalgo.go.runtime.GoProcess p = process();
        if (p != null) {
            guestsClosed = p.guests.endRun();
        }
        if (p != null && p.stdio != null) {
            p.stdio.end();
        }
    }

    /** The last run's guests' close ({@link #endRun}), which the teardown awaits; null before any. */
    private volatile java.util.concurrent.CompletableFuture<Void> guestsClosed;

    /**
     * A library context's hold on the process-global runtime (ADR-0025 S2): its scheduler stays
     * installed and the program slot claimed from the eval until the context closes. The
     * scheduler that was installed before, restored on release; meaningful only while
     * {@link #holdsLibrary}. Guarded by {@code this}.
     */
    private SchedulerCore installedBefore;
    /** Whether the library's hold is still to be let go ({@link #releaseLibrary}). Guarded by {@code this}. */
    private boolean holdsLibrary;
    /**
     * Whether this context is a library's (an eval under {@code go.RunMain=false}): set once, by
     * that eval before any call can reach the library, and never cleared. A call under way reads
     * it to decide how the program's exit ends it ({@link #callFromHost}) while another call's
     * hard exit may be letting the hold go: a flag cleared with the hold made that call a running
     * program's, ending it in a refusal instead of the exit (BUG-0460).
     */
    private volatile boolean library;

    /** Ends a library context's hold ({@link #installedBefore}); idempotent. */
    private synchronized void releaseLibrary() {
        if (!holdsLibrary) {
            return;
        }
        holdsLibrary = false;
        SchedulerCore.install(installedBefore);
        installedBefore = null;
        releaseRun(this);
    }

    /** {@link GoLanguage#disposeContext}: a context that never finalized (a failed init) lets go too. */
    void disposeContext() {
        releaseLibrary();
    }

    /** Tears down the last run's scheduler, if any (see {@link #finalizeContext}). */
    private void terminatePrevious() {
        SchedulerCore sched = scheduler;
        if (sched == null) {
            return;
        }
        scheduler = null;
        List<Thread> stuck;
        try {
            stuck = sched.terminate(10_000);
            awaitGuestsClosed();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        if (!stuck.isEmpty()) {
            throw new IllegalStateException("cannot tear down the previous Go program: "
                    + "goroutine thread(s) " + stuck
                    + " did not stop (blocked outside the scheduler)");
        }
    }

    /** The previous run's guests are closed: their goroutines are gone, so nothing holds them open. */
    private void awaitGuestsClosed() throws InterruptedException {
        java.util.concurrent.CompletableFuture<Void> closing = guestsClosed;
        if (closing == null) {
            return;
        }
        try {
            closing.get(10_000, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException("cannot close a guest of the previous Go program", e.getCause());
        } catch (java.util.concurrent.TimeoutException e) {
            throw new IllegalStateException("cannot tear down the previous Go program: a guest did not close in 10 s");
        }
    }

    /**
     * Goroutine carrier factory for the scheduler: polyglot threads, entered
     * in this context for their whole life (§2.6 item 2): a few platform
     * carriers (carrier mode, the default), else one virtual thread per
     * goroutine unless {@code go.GoroutineThreads=platform}.
     */
    private Function<Runnable, Thread> goroutineThreads(long carrierStack) {
        if (carrierMode) {
            // Carriers: platform polyglot threads, a handful per program (Carriers).
            return body -> env.newTruffleThreadBuilder(body).virtual(false).stackSize(carrierStack).build();
        }
        return body -> env.newTruffleThreadBuilder(body).virtual(virtualThreads).build();
    }

    /** A new scheduler for this context's goroutines. */
    private SchedulerCore newScheduler(int gomaxprocs, long carrierStack) {
        SchedulerCore s = new SchedulerCore(gomaxprocs, SchedulerCore.DEFAULT_QUANTUM_NANOS,
                goroutineThreads(carrierStack),
                language.threadSlot::get, carrierMode);
        s.bindContext(this::closing, e -> isInterrupt(e, s::isExiting));
        return s;
    }

    /**
     * A run's process and the assumption that it is still the context's current one: one
     * immutable pair, so a reader never sees one run's process with another run's assumption.
     */
    private record Run(graalgo.go.runtime.GoProcess process, Assumption current) {}

    /**
     * The bundle run of this context (package variables, scheduler adapter); its process is null
     * before the first run. Compiled code whose context is a constant (a single-context engine)
     * folds it, and with it every final field of the process (the package-variable objects among
     * them): no load chain and no volatile read on a package-variable access (performance.md
     * §8.10). {@link #newProcess} invalidates the previous run's assumption (the first run that
     * of the empty one), so code that folded that run's process is discarded before the next run
     * executes (playbook §1 invariant 3). Written only by the eval thread before the run's first
     * goroutine starts: the scheduler's start publishes it to the goroutine threads, and a host
     * thread that calls in (callFromHost, interop) enters the context first, which orders it
     * after the eval that wrote it.
     */
    @CompilationFinal private Run run = new Run(null, Assumption.create("GoContext.process"));

    /**
     * Whether this context has run a second bundle. From then on {@link #process} reads
     * {@link #current} and folds nothing, so compiled code no longer depends on the run: one
     * invalidation in a context's life, not one per run (each would discard almost all compiled
     * code, and a call target recompiled past {@code compiler.MaximumCompilations} stays
     * interpreted for good: playbook §6.5).
     */
    @CompilationFinal private boolean rerun;

    /**
     * The current run's process, read once the context has rerun ({@link #rerun}). Published
     * as {@link #run} is (written by the eval thread before the run's first goroutine starts),
     * so a plain field: a volatile read here was a barrier on every package-variable access of
     * a rerun context (NodeConventions S3).
     */
    private graalgo.go.runtime.GoProcess current;

    /**
     * The JIT guard's planted violation (test/jit/run_pe_guard.sh): {@link #process} reads
     * {@link #run} out of line, a value compiled code cannot fold, as the volatile field it
     * replaced was.
     */
    private static final boolean DYNAMIC_PROCESS = Boolean.getBoolean("graalgo.go.dynamicProcess");

    @TruffleBoundary
    private Run runOutOfLine() {
        return run;
    }

    /**
     * The stdio probe's planted violation (test/m1r/stdio.sh): a new run leaves the previous
     * run's assumption valid, so code that folded that run's process survives into the next.
     */
    private static final boolean KEEP_STALE_RUN = Boolean.getBoolean("graalgo.go.keepStaleRun");

    /** The program's argv ({@code os.Args}): {@code argv[0]} as invoked, then its arguments. */
    public String[] applicationArguments() {
        return env.getApplicationArguments();
    }

    /** The language's environment: the context's grants, bindings and host lookup (ADR-0026 §7). */
    public Env env() {
        return env;
    }

    private static void awaitAny(java.util.concurrent.CompletableFuture<Object> any) throws InterruptedException {
        try {
            any.get();
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e.getCause()); // no future fails
        }
    }

    /**
     * Whether the calling thread, entered in the context, has its Truffle safepoint state: not
     * when the JDK erased its thread locals behind Truffle's back (BUG-0430).
     */
    private static boolean safepointsServe() {
        try {
            TruffleSafepoint.getCurrent();
            return true;
        } catch (IllegalStateException erased) {
            return false;
        }
    }

    /** {@code go.MaxGuestContexts}: the most guests a run keeps open (ADR-0026 §6). */
    public int maxGuestContexts() {
        return env.getOptions().get(GoLanguage.MaxGuestContexts);
    }

    /** The running bundle's context-level state; only valid while a bundle runs. */
    public graalgo.go.runtime.GoProcess process() {
        if (rerun) {
            return current;
        }
        Run r = DYNAMIC_PROCESS ? runOutOfLine() : run;
        // Folds away where r is a constant and its run is current, and makes the compiled code
        // depend on that; with a non-constant context r is an ordinary load, current when read.
        if (CompilerDirectives.inCompiledCode() && CompilerDirectives.isPartialEvaluationConstant(r)
                && !r.current.isValid()) {
            CompilerDirectives.transferToInterpreterAndInvalidate();
            return run.process;
        }
        return r.process;
    }

    /**
     * Runs a linked bundle (toolexec-design §4.2): package initialization in order, then
     * {@code main.main} as the first goroutine. Claims the process's program slot, tears a
     * previous run's leftover goroutines down and awaits the exit. Returns 0 when main returns;
     * every other exit (uncaught panic or deadlock: 2; {@code os.Exit(n)}; internal crash: 1) is
     * Truffle's hard exit of the context ({@link #hardExit}). Other goroutines are abandoned, as
     * gc's exit abandons them. A bundle reaches the OS only through its own packages.
     */
    @TruffleBoundary
    Object runBundle(graalgo.go.loader.Program program, String executable) {
        if (!env.isNativeAccessAllowed()) {
            // Every system call of a bundle is a Panama downcall (graalgo.syscall.Executor).
            throw new IllegalStateException("the go language makes system calls through native "
                    + "downcalls: build the context with allowNativeAccess(true)");
        }
        if (library) {
            throw new IllegalStateException("this context already holds a Go library (go.RunMain=false): "
                    + "a library context evaluates one bundle; build another context for the next one");
        }
        if (!env.getOptions().get(GoLanguage.RunMain)) {
            return loadLibrary(program, executable);
        }
        claimRun(this);
        try {
            // A previous program of this context exited (gc: its process is
            // gone): tear its leftover goroutines down before the next run,
            // or they stay parked forever and the context cannot close.
            terminatePrevious();
            graalgo.go.runtime.GoProcess p = newProcess(program, executable);
            SchedulerCore sched = p.scheduler();
            SchedulerCore prev = SchedulerCore.install(sched);
            sched.start();
            try {
                sched.spawnMain(() -> p.run(() -> program.run(p)));
                int status;
                try {
                    status = awaitExit(sched);
                } finally {
                    endRun(2); // an interrupted eval abandons the program as an exit does
                }
                if (!sched.exitedNaturally()) {
                    hardExit(status);
                }
                return status;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while awaiting program exit", e);
            } finally {
                SchedulerCore.install(prev);
            }
        } finally {
            releaseRun(this);
        }
    }

    /** A new run of {@code program}: its scheduler (not started) and package storage, the context's current run. */
    private graalgo.go.runtime.GoProcess newProcess(graalgo.go.loader.Program program, String executable) {
        int gmp = env.getOptions().get(GoLanguage.Gomaxprocs);
        if (gmp <= 0) {
            // gc's default: one P per CPU.
            gmp = Runtime.getRuntime().availableProcessors();
        }
        // A goroutine runs on its carrier's stack, which holds the deepest one gc allows.
        SchedulerCore sched = newScheduler(gmp, SchedulerCore.CARRIER_STACK_BYTES);
        graalgo.syscall.Stdio stdio = processStdio ? null : graalgo.syscall.Stdio.of(input, env.out(), env.err());
        graalgo.go.runtime.GoProcess p =
                new graalgo.go.runtime.GoProcess(program.newGlobals(), sched, env.err(), program.types,
                        program.godebugDefault(), graalgo.go.runtime.Environ.of(env.getEnvironment()),
                        absoluteExecutable(executable), stdio);
        Run previous = run;
        // Invalidate, then publish (playbook §1.3): no code that folded the previous run outlives
        // the write.
        if (previous.process != null) {
            rerun = true;
        }
        if (!KEEP_STALE_RUN) {
            previous.current.invalidate();
        }
        current = p;
        run = new Run(p, Assumption.create("GoContext.process"));
        scheduler = sched;
        return p;
    }

    /**
     * {@code go.RunMain=false} (ADR-0025 S2, truffle-design §5.4): initializes the program's
     * packages on a goroutine — an ordinary one, not {@code spawnMain}: there is no {@code main} to
     * strand, so no deadlock detection — and returns the module object. The scheduler stays
     * installed and the program slot claimed until the context closes ({@link #releaseLibrary}).
     * An initializer's panic, {@code runtime.Goexit} or {@code os.Exit} is the hard exit
     * {@link #runBundle} describes.
     */
    private Object loadLibrary(graalgo.go.loader.Program program, String executable) {
        claimRun(this);
        synchronized (this) {
            graalgo.go.runtime.GoProcess p;
            try {
                p = newProcess(program, executable);
            } catch (RuntimeException | Error e) {
                releaseRun(this);
                throw e;
            }
            // The first and only run of this context: a library context refuses a second eval.
            // Set after the run it guards, so a thread that sees it (volatile) sees the run too.
            library = true;
            holdsLibrary = true;
            if (p.stdio != null) {
                // A run ended from outside with no call under way: nobody waits for it, and its
                // children must not go on taking the input and writing to the streams until the
                // context closes (endRun; a program's eval does this on its own thread).
                p.scheduler().endedFromOutside().thenRun(p.stdio::endSoon);
            }
            installedBefore = SchedulerCore.install(p.scheduler());
            p.scheduler().start();
        }
        callFromHost(null, p -> {
            try {
                program.initialize(p);
            } catch (graalgo.runtime.Goexit g) {
                // Half-initialized: gc dies of it too ("no goroutines (main called runtime.Goexit)").
                throw p.fatal("runtime.Goexit called during package initialization");
            }
            return null;
        });
        return new graalgo.interop.GoModule(program);
    }

    /**
     * How long a host call under way waits for its own thread's interrupt or cancellation once a
     * Go thread ended the run with it ({@link #callFromHost}): the polyglot layer arms the threads
     * one after another, so it is normally there already.
     */
    private static final long OWN_EVENT_MILLIS = 2_000;

    /** The steps of a run's end by its exit at which {@link #EXIT_SEAM} runs. */
    public enum ExitStep {
        /** A host call saw the program's exit and is about to decide how it ends ({@link #callFromHost}). */
        DECIDING,
        /** A thread takes the context's hard exit ({@link #hardExit}). */
        HARD_EXIT,
        /**
         * A hard exit's notification begins ({@link #exitContext}), on the thread that took it:
         * other threads still run, and the context is not exiting yet.
         */
        NOTIFYING
    }

    /**
     * Runs at each {@link ExitStep} on the thread that takes it: a test seam, through which
     * LifecycleProbe forces BUG-0460's interleaving (one call decides only once another call's
     * hard exit is under way). The class named by {@code -Dgraalgo.test.exitSeam} (a
     * {@code Consumer<ExitStep>} with a public no-argument constructor, visible from this class's
     * loader), built when this class initializes: a class that cannot be built fails that
     * initialization, loudly. A no-op without the property.
     */
    private static final java.util.function.Consumer<ExitStep> EXIT_SEAM =
            exitSeam(System.getProperty("graalgo.test.exitSeam"));

    @SuppressWarnings("unchecked")
    private static java.util.function.Consumer<ExitStep> exitSeam(String className) {
        if (className == null) {
            return step -> {};
        }
        try {
            return (java.util.function.Consumer<ExitStep>) Class.forName(className).getConstructor().newInstance();
        } catch (ReflectiveOperationException | ClassCastException e) {
            throw new IllegalStateException("-Dgraalgo.test.exitSeam=" + className
                    + ": not a Consumer<ExitStep> to build", e);
        }
    }

    /**
     * A call into Go from foreign code (ADR-0025 S2, ADR-0026 §4). On the thread of a goroutine
     * inside a foreign call it is a callback: {@code body} runs on that goroutine, nested in its
     * bracket. From a host thread — a library's caller, an executor, a listener — it runs
     * {@code body} on a new goroutine (a host thread is not a goroutine, and Go code may park)
     * and waits for its result Truffle-blocked (cancellable, playbook §10). {@code body} catches
     * the panics it reports; one it lets through is fatal to the program, as at a goroutine's
     * top. When the program exits meanwhile ({@code os.Exit}, a fatal panic of any goroutine) or
     * exited before, a library's context exits hard ({@link #hardExit}); a running program's
     * caller gets a {@link graalgo.interop.GoRefusal}. Go code that reached the host other than by
     * a foreign call, or a call of one of the context's streams, is refused.
     */
    @TruffleBoundary
    public <T> T callFromHost(Node location, Function<graalgo.go.runtime.GoProcess, T> body) {
        graalgo.go.runtime.GoProcess p = process();
        SchedulerCore sched = p.scheduler();
        if (sched.inForeignCall()) {
            // A callback (ADR-0026 §4): this thread's goroutine called the foreign code that calls
            // back, so the body runs on it, nested in its bracket. A body that does not return
            // leaves the foreign part for the bracket to abandon.
            int level = sched.foreignLevel();
            graalgo.go.runtime.G g = graalgo.go.runtime.G.current(location);
            if (!graalgo.interop.Guest.callbackBegins(g, level)) {
                throw graalgo.interop.Guest.closing();
            }
            sched.leaveForeign();
            T r;
            try {
                r = body.apply(p);
            } catch (RuntimeException | Error e) {
                graalgo.interop.Foreign.callbackUnwound(sched, e);
                throw e;
            }
            sched.returnToForeign();
            graalgo.interop.Guest.callbackReturned(g, level);
            return r;
        }
        if (sched.onSchedulerThread() || graalgo.syscall.HostStream.running()) {
            // Go code that reached the host other than through a foreign call (a host stream the
            // program wrote to): waiting here would hold the thread, the stream's lock or the
            // input's read that the new goroutine may need.
            throw new graalgo.interop.GoRefusal("a Go function cannot be called from a thread that runs Go "
                    + "outside a foreign call or serves its streams; call it from a host thread");
        }
        java.util.concurrent.CompletableFuture<T> done = new java.util.concurrent.CompletableFuture<>();
        java.util.concurrent.CompletableFuture<Integer> exit = sched.exitRequested();
        java.util.concurrent.CompletableFuture<Void> ended = sched.endedFromOutside();
        boolean spawned = !sched.isExiting();
        if (spawned) {
            sched.spawn(() -> p.run(() -> done.complete(body.apply(p))));
        }
        try {
            java.util.concurrent.CompletableFuture<Object> any = java.util.concurrent.CompletableFuture.anyOf(done, exit, ended);
            if (safepointsServe()) {
                TruffleSafepoint.setBlockedThreadInterruptible(location, GoContext::awaitAny, any);
            } else {
                // A thread whose Truffle state the JDK erased (BUG-0430: the common pool clears its
                // workers' thread locals after each task, Truffle's among them, while the context
                // still counts the thread as entered): a plain wait. Every way the run can end
                // completes one of the futures, so it needs no safepoint to end.
                awaitAny(any);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new graalgo.interop.GoRefusal("interrupted while a Go function ran for this thread");
        } catch (RuntimeException | Error e) {
            if (closing()) {
                terminatePrevious();
            }
            throw e;
        }
        // A fresh look: the copy {@code exit} completes after the decision itself, which an
        // interrupt that follows the exit may overtake (ADR-0025 Lifecycle: the exit wins).
        java.util.concurrent.CompletableFuture<Integer> decided = sched.exitRequested();
        if (decided.isDone()) {
            EXIT_SEAM.accept(ExitStep.DECIDING);
            if (library) {
                hardExit(decided.join());
            }
            // A running program's exit is its eval's result (ADR-0025 Lifecycle), never the
            // context's hard exit: the host thread that called in gets a defined error.
            throw new graalgo.interop.GoRefusal("the Go program exited (status " + decided.join()
                    + ") before the call returned");
        }
        if (!done.isDone()) {
            // The run was ended from outside (ended; its streams are let go on their own, see the
            // eval). A call under way then is ended by the event itself — an interrupt or a
            // cancellation, which reaches every thread in the context — but a Go thread may have
            // ended the run before this thread's own action arrived: it is awaited, Truffle-blocked
            // and bounded. A call that began after the end is refused.
            // A thread without its Truffle state (BUG-0430) gets no action: the error is its answer.
            if (safepointsServe()) {
                if (spawned) {
                    TruffleSafepoint.setBlockedThreadInterruptible(location,
                            l -> l.await(OWN_EVENT_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS),
                            new java.util.concurrent.CountDownLatch(1));
                }
                TruffleSafepoint.poll(location);
            }
            throw new IllegalStateException("the Go " + (library ? "library's" : "program's") + " run was "
                    + (sched.interrupted() ? "interrupted (Context.interrupt)" : "ended by its context's cancellation")
                    + ": its goroutines are stopped; close the context");
        }
        if (p.stdio != null) {
            p.stdio.drain(); // what a child the call waited for wrote is the host's to read now
        }
        return done.join();
    }

    /**
     * The linked executable's absolute path as the context sees it ({@code os.Executable}): a
     * relative name is relative to the context's working directory. A context without file access
     * keeps the name it was given. (The launcher stub's path is already absolute and resolved.)
     */
    private String absoluteExecutable(String executable) {
        try {
            return env.getPublicTruffleFile(executable).getAbsoluteFile().getPath();
        } catch (SecurityException e) {
            return executable;
        }
    }

    /**
     * Waits for the program's exit as a Truffle-blocked thread (playbook §10): an embedder's
     * {@code Context.close(true)} (or a hard exit) interrupts the wait and throws its
     * cancellation here. The scheduler is then torn down before the cancellation propagates —
     * parked goroutines unwind, running ones end at their next Truffle safepoint, and the
     * carriers (polyglot threads entered for their whole life) stop — because the polyglot
     * layer waits for every thread of the context to leave before it can finish closing.
     */
    private int awaitExit(SchedulerCore sched) throws InterruptedException {
        int[] status = new int[1];
        try {
            TruffleSafepoint.setBlockedThreadInterruptible(null, s -> status[0] = s.awaitExit(), sched);
        } catch (RuntimeException | Error e) {
            if (closing()) {
                terminatePrevious();
            }
            throw e;
        }
        return status[0];
    }

    /**
     * The program ended by a process exit other than {@code main} returning — {@code os.Exit(n)},
     * an uncaught panic or a fatal error (status 2) — which gc implements as {@code exit(2)}
     * of the process: in a polyglot context that is Truffle's hard exit (playbook §10). The
     * goroutines are already frozen by the exit (no further output); the scheduler is torn
     * down so the context's threads are gone, and {@link TruffleContext#closeExited} closes the
     * context: {@link GoLanguage#exitContext} runs on this thread, and the embedder's
     * {@code eval} ends in a {@code PolyglotException} whose {@code isExit()} holds and whose
     * {@code getExitStatus()} is {@code status}; the standalone launcher exits with it.
     */
    private void hardExit(int status) {
        EXIT_SEAM.accept(ExitStep.HARD_EXIT);
        terminatePrevious();
        releaseLibrary();
        truffleContext.closeExited(null, status);
        throw new IllegalStateException("TruffleContext.closeExited returned");
    }

    /**
     * {@link GoLanguage#exitContext}: a hard exit (ours, or one another language or the
     * embedder started; a close of the context too) freezes the program first — no goroutine
     * runs or prints after the exit point, as in gc — then the context's output streams are flushed
     * (the runtime's own reports go through {@link Env#err()}). gc has no exit hooks; deferred
     * calls do not run on exit.
     */
    void exitContext(boolean hard, int status) {
        if (hard) {
            EXIT_SEAM.accept(ExitStep.NOTIFYING);
        }
        try {
            endRun(status); // children's output already read reaches the streams before the flush
        } finally {
            try {
                graalgo.syscall.HostStream.call(() -> {
                    env.out().flush();
                    env.err().flush();
                    return 0;
                });
            } catch (java.io.IOException e) {
                // Nothing to report to: the streams are the embedder's and are closing.
            }
        }
    }

    /**
     * Whether {@code e} is the polyglot layer's interrupt of a context ({@code Context.interrupt}).
     * Only a Truffle exception can be. One that crossed out of a guest refuses every message once
     * the guest is closed (Truffle throws {@code IllegalStateException}, "... leaks outside to a
     * non-cancelled context": {@code InnerContextContractTest}); once the run is ending ({@code
     * runEnding}: it closes every guest) that is no interrupt, and the caller's exiting branch
     * decides — so the handlers that ask then (a goroutine's or a carrier's end) never fail on it
     * (BUG-0481). Before, it is rethrown: the asking paths hold the guest's lock or the run's
     * end, and a refusal there is a bug to see, not an answer.
     */
    @TruffleBoundary
    public static boolean isInterrupt(RuntimeException e, java.util.function.BooleanSupplier runEnding) {
        if (!(e instanceof AbstractTruffleException)) {
            return false;
        }
        InteropLibrary interop = InteropLibrary.getUncached();
        try {
            return interop.isException(e) && interop.getExceptionType(e) == ExceptionType.INTERRUPT;
        } catch (UnsupportedMessageException unreachable) {
            throw new IllegalStateException(unreachable);
        } catch (IllegalStateException refused) {
            if (runEnding.getAsBoolean()) {
                return false;
            }
            throw refused;
        }
    }

    /** Whether the polyglot layer is cancelling or hard-exiting this context. */
    private boolean closing() {
        return truffleContext.isCancelling() || truffleContext.isExiting();
    }
}

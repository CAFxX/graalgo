package graalgo.interop;

import com.oracle.truffle.api.TruffleContext;
import com.oracle.truffle.api.TruffleSafepoint;
import com.oracle.truffle.api.nodes.Node;
import graalgo.jfr.ParkReason;
import graalgo.sched.GoroutineHandle;
import graalgo.sched.SchedulerCore;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * A guest context of the Go program (ADR-0026 §6, {@code graalgo/polyglot.Guest}): a Truffle
 * inner context of the Go context, with the owner lock and close protocol of {@link GuestLock}
 * (one goroutine at a time, D4), entered only through {@link Foreign#call}'s bracket. This class
 * does what the protocol decides: parks and wakes goroutines, closes the inner context, and waits
 * for its close.
 *
 * <p>The leaf lock is {@link #lock}'s monitor: held only for a decision, never across a park,
 * guest code or Truffle's close.
 */
public final class Guest {
    private final GuestLock lock = new GuestLock();
    /**
     * The inner context: set once ({@link #bind}), before the guest is handed to Go, under the
     * leaf lock, which {@link #endRun} also reads it under (the run may end during the build).
     */
    private volatile TruffleContext context;
    /** The languages the guest permits ({@code Config.Languages}). */
    final List<String> languages;
    private final Guests registry;
    private final SchedulerCore sched;
    /** Completes when the guest is closed: what an owner whose bracket raced a cancellation waits for. */
    private final CompletableFuture<Void> closed = new CompletableFuture<>();

    Guest(List<String> languages, Guests registry, SchedulerCore sched) {
        this.languages = List.copyOf(languages);
        this.registry = registry;
        this.sched = sched;
    }

    /**
     * Gives the guest its built inner context: false when the run ended during the build
     * ({@link #endRun} found no context to close), and the builder closes it itself.
     */
    private boolean bind(TruffleContext c) {
        synchronized (lock) {
            context = c;
            return lock.state() == GuestLock.OPEN;
        }
    }

    /**
     * Whether the calling thread is inside the guest's inner context: active, not entered — a
     * guest's call into a Go value enters the Go context on top of it.
     */
    boolean enteredHere() {
        TruffleContext c = context;
        return c != null && c.isActive();
    }

    /**
     * Whether the calling thread is inside the guest's inner context while it exits or after it
     * closed ({@code isClosed} covers an exit or a cancellation under way, not other closes).
     */
    boolean exitingHere() {
        TruffleContext c = context;
        return c != null && c.isActive() && c.isClosed();
    }

    /** Whether the calling thread is inside another guest that is exiting or closed (row 2c). */
    boolean otherExitingHere() {
        return registry.exitingHere(this);
    }

    // --- construction and Eval ---

    /** The {@code Access} bits of {@code graalgo/polyglot}, in its order. */
    static final long ALLOW_IO = 1, ALLOW_THREADS = 2, ALLOW_ENV = 4, ALLOW_PROCESS = 8, ALLOW_NATIVE = 16,
            ALLOW_HOST = 32;
    private static final long ALLOW_ALL = 63;

    /**
     * {@code NewGuest} (§6): a guest permitting {@code languages}, with the capabilities of
     * {@code allow} and the language options {@code options} (name, value, name, value, ...), as
     * {@code (Guest, null)} or {@code (null, failure)}. Every request the Go context's own grants
     * do not cover is refused ({@link Foreign#ACCESS}) rather than silently dropped by Truffle.
     */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public static Object[] create(List<String> languages, long allow, List<String> options) {
        graalgo.language.GoContext gc = graalgo.language.GoContext.get(null);
        com.oracle.truffle.api.TruffleLanguage.Env env = gc.env();
        Foreign.Failure refused = check(env, languages, allow, options);
        if (refused != null) {
            return new Object[] {null, refused};
        }
        graalgo.go.runtime.GoProcess p = gc.process();
        Guest g = new Guest(languages, p.guests, p.scheduler());
        refused = p.guests.add(g, gc.maxGuestContexts());
        if (refused != null) {
            return new Object[] {null, refused};
        }
        boolean made = false;
        try {
            Object r = Foreign.call(() -> {
                TruffleContext c;
                try {
                    c = build(env, g, allow, options, p.stdio);
                } catch (IllegalArgumentException e) {
                    // An option the languages do not have, or a value they refuse.
                    return Foreign.Failure.refused(Foreign.UNSUPPORTED, e.getMessage());
                }
                if (!g.bind(c)) {
                    g.cancelForRunEnd(); // the run ended during the build: nobody else closes it
                    return g.closedFailure();
                }
                return g;
            });
            if (r instanceof Foreign.Failure f) {
                return new Object[] {null, f};
            }
            made = true;
            return new Object[] {g, null};
        } finally {
            if (!made) {
                p.guests.remove(g); // its slot of go.MaxGuestContexts, however the build failed
            }
        }
    }

    /** What the Go context cannot grant of a request, or null. */
    private static Foreign.Failure check(com.oracle.truffle.api.TruffleLanguage.Env env, List<String> languages,
            long allow, List<String> options) {
        if (languages.isEmpty()) {
            // An empty list would permit every language of the Go context.
            return Foreign.Failure.refused(Foreign.ACCESS, "Config.Languages is empty");
        }
        // The languages Go may evaluate: Truffle builds the map from the context's eval access, so
        // one the embedder installed but withheld is not in it (ErrNotInstalled, as for Go no
        // such language exists).
        java.util.Map<String, com.oracle.truffle.api.nodes.LanguageInfo> installed = env.getPublicLanguages();
        com.oracle.truffle.api.nodes.LanguageInfo go = env.getLanguageInfo(graalgo.language.GoLanguage.class);
        for (String id : languages) {
            com.oracle.truffle.api.nodes.LanguageInfo info = installed.get(id);
            if (info == null) {
                return Foreign.Failure.refused(Foreign.NOT_INSTALLED, id);
            }
            if (info == go) {
                return Foreign.Failure.refused(Foreign.ACCESS, "a guest cannot run Go itself");
            }
        }
        if ((allow & ~ALLOW_ALL) != 0) {
            return Foreign.Failure.refused(Foreign.ACCESS, "unknown Access bits " + Long.toHexString(allow & ~ALLOW_ALL));
        }
        String missing = (allow & ALLOW_IO) != 0 && !env.isFileIOAllowed() ? "AllowIO"
                : (allow & ALLOW_THREADS) != 0 && !env.isCreateThreadAllowed() ? "AllowThreads"
                : (allow & ALLOW_PROCESS) != 0 && !env.isCreateProcessAllowed() ? "AllowProcess"
                : (allow & ALLOW_NATIVE) != 0 && !env.isNativeAccessAllowed() ? "AllowNative"
                : (allow & ALLOW_HOST) != 0 && !env.isHostLookupAllowed() ? "AllowHost"
                : null; // AllowEnv: Env has no query; Truffle caps it at the Go context's own
        if (missing != null) {
            return Foreign.Failure.refused(Foreign.ACCESS, missing + " is not granted to the Go program");
        }
        if (!options.isEmpty() && !env.isInnerContextOptionsAllowed()) {
            return Foreign.Failure.refused(Foreign.ACCESS, "Config.Options: inner-context options are not granted");
        }
        return null;
    }

    /** The inner context (§6): the requested grants, the program's descriptors 1 and 2, no input. */
    private static TruffleContext build(com.oracle.truffle.api.TruffleLanguage.Env env, Guest g, long allow,
            List<String> options, graalgo.syscall.Stdio stdio) {
        TruffleContext.Builder b = env.newInnerContextBuilder(g.languages.toArray(String[]::new))
                .initializeCreatorContext(false)
                .inheritAllAccess(false)
                .allowPolyglotAccess(true)
                .allowIO((allow & ALLOW_IO) != 0)
                .allowCreateThread((allow & ALLOW_THREADS) != 0)
                .allowInheritEnvironmentAccess((allow & ALLOW_ENV) != 0)
                .allowCreateProcess((allow & ALLOW_PROCESS) != 0)
                .allowNativeAccess((allow & ALLOW_NATIVE) != 0)
                .allowHostClassLookup((allow & ALLOW_HOST) != 0)
                .allowHostClassLoading((allow & ALLOW_HOST) != 0)
                .out(graalgo.syscall.Stdio.descriptor(stdio, 1))
                .err(graalgo.syscall.Stdio.descriptor(stdio, 2))
                .in(java.io.InputStream.nullInputStream())
                .onExited(g::exited);
        for (int i = 0; i + 1 < options.size(); i += 2) {
            b.option(options.get(i), options.get(i + 1));
        }
        return b.build();
    }

    /**
     * {@code Eval}: {@code source} of {@code language} (one of the guest's) evaluated in the
     * guest, under its lock: its value, owned by the guest, as {@code (Value, failure)}.
     */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public Object[] eval(String language, String source) {
        if (!languages.contains(language)) {
            return new Object[] {null, Foreign.Failure.refused(Foreign.ACCESS, language + " is not one of the guest's languages")};
        }
        com.oracle.truffle.api.source.Source src =
                com.oracle.truffle.api.source.Source.newBuilder(language, source, "eval").build();
        return Foreign.handle(this, Foreign.call(this, () -> context.evalPublic(null, src)));
    }

    // --- the owner lock (D4) ---

    /**
     * The calling goroutine enters a bracket into the guest at {@code level}: it owns the guest
     * (first or again) when this returns null; else the failure (row 2a: the guest is closed or
     * closing, decided before any message). A goroutine that waits parks in Go — bound, holding
     * its carrier, when it is inside a callback.
     */
    Foreign.Failure enter(int level) {
        GoroutineHandle me = sched.currentGoroutine();
        Object r;
        synchronized (lock) {
            r = lock.acquire(me, level);
        }
        if (r == GuestLock.ACQUIRED) {
            return null;
        }
        if (r instanceof GuestLock.Waiter w) {
            sched.parkCurrent(null, ParkReason.UNKNOWN, "polyglot guest");
            List<GuestLock.Waiter> wake = new ArrayList<>(1);
            boolean owned;
            synchronized (lock) {
                owned = lock.acquired(w, wake);
            }
            wakeAll(wake);
            if (owned) {
                return null;
            }
        }
        return closedFailure();
    }

    /**
     * The calling goroutine's bracket into the guest ended ({@code mayWait}: normally, in its
     * foreign part). If a cancellation was issued while it was inside, it waits — Truffle-blocked,
     * before any Go code — until the guest is closed, so no cancellation can reach Go frames.
     */
    void exit(Node node, boolean mayWait) {
        List<GuestLock.Waiter> wake = new ArrayList<>(1);
        boolean mustWait;
        synchronized (lock) {
            mustWait = lock.release(sched.currentGoroutine(), wake);
        }
        wakeAll(wake);
        if (mustWait && mayWait) {
            TruffleSafepoint.setBlockedThreadInterruptible(node, Guest::await, closed);
        }
    }

    private static void await(CompletableFuture<Void> f) throws InterruptedException {
        try {
            f.get();
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException(e.getCause()); // never: the close future only completes normally
        }
    }

    /** Whether {@code level} is the calling goroutine's outermost bracket into the guest. */
    boolean outermost(int level) {
        synchronized (lock) {
            return lock.isOutermost(sched.currentGoroutine(), level);
        }
    }

    /**
     * Whether the guest is closed, or its cancellation was issued: only then may an exception
     * that reaches the owner's outermost bracket be the close's own (rows 2b, 2c). A deferred
     * close ({@code CLOSING}, nothing issued) sends nothing into the guest.
     */
    boolean closedUnder() {
        synchronized (lock) {
            return lock.state() == GuestLock.CLOSED || lock.cancelIssued();
        }
    }

    /** A callback from the guest's frames at {@code level} begins; false refuses it (the guest is closing). */
    boolean leaveForCallback(int level) {
        synchronized (lock) {
            return lock.leaveForCallback(sched.currentGoroutine(), level);
        }
    }

    /** The callback returns to the guest's frames at {@code level}: a waiting close may go ahead. */
    void returnFromCallback(int level) {
        List<GuestLock.Waiter> wake = new ArrayList<>(1);
        synchronized (lock) {
            lock.returnFromCallback(sched.currentGoroutine(), level, wake);
        }
        wakeAll(wake);
    }

    /**
     * A callback into Go from the calling goroutine's innermost bracket, at {@code level}, begins:
     * false refuses it, since the bracket's guest is closing and no Go code may run where its
     * cancellation could reach (§6). Call before leaving the foreign part.
     */
    public static boolean callbackBegins(graalgo.go.runtime.G g, int level) {
        Guest x = g.guest;
        return x == null || x.leaveForCallback(level);
    }

    /** The callback {@link #callbackBegins} let in is back in the foreign part. */
    public static void callbackReturned(graalgo.go.runtime.G g, int level) {
        Guest x = g.guest;
        if (x != null) {
            x.returnFromCallback(level);
        }
    }

    /** What a refused callback ({@link #callbackBegins}) throws into the guest. */
    public static GoRefusal closing() {
        return new GoRefusal("the guest is closing: it calls no Go function any more");
    }

    // --- closing ---

    /**
     * {@code Close} (§6): null once the guest is closed, or the failure: {@link Foreign#BUSY} for
     * its owner inside its own callback, {@link Foreign#CLOSED} when it was closed already. While
     * Go frames are nested inside the guest it waits (a Go park) for the owner to come back to
     * the guest's outermost level; it never unwinds Go frames.
     */
    public Foreign.Failure close(Node node) {
        GuestLock.Waiter me = new GuestLock.Waiter(sched.currentGoroutine(), 0);
        List<GuestLock.Waiter> wake = new ArrayList<>(2);
        int decision;
        synchronized (lock) {
            decision = lock.close(me, wake);
        }
        wakeAll(wake);
        switch (decision) {
            case GuestLock.BUSY:
                return Foreign.Failure.refused(Foreign.BUSY, "Close from a callback of the guest's own call");
            case GuestLock.ALREADY_CLOSED:
                return closedFailure();
            case GuestLock.WAIT:
                sched.parkCurrent(null, ParkReason.UNKNOWN, "polyglot guest close");
                synchronized (lock) {
                    if (!lock.mayClose(me)) {
                        return closedFailure(); // closed meanwhile: its exit, the run's end, another Close
                    }
                }
                break;
            default:
                break;
        }
        // In a bracket: Truffle's close waits for the owner to leave (its P is retaken meanwhile).
        Object r;
        try {
            r = Foreign.call(null, () -> cancel(node, "closed by graalgo/polyglot.Guest.Close") ? null : closedFailure());
        } finally {
            finish(); // however the close ended: an owner waiting for it must not wait forever
        }
        return r instanceof Foreign.Failure f ? f : null;
    }

    /**
     * Cancels the inner context: false when it was closed already, or is closing another way (its
     * own exit — which a thread of the guest may have started with no call to notice it yet —
     * or the run's end; {@code isClosed} covers an exit or a cancellation under way): Truffle's
     * refusal then is no failure.
     */
    private boolean cancel(Node node, String why) {
        TruffleContext c = context;
        if (c.isClosed()) {
            return false;
        }
        try {
            c.closeCancelled(node, why);
            return true;
        } catch (IllegalStateException e) {
            boolean closedElsewhere;
            synchronized (lock) {
                closedElsewhere = lock.state() == GuestLock.CLOSED; // its exit noticed, or the run's end
            }
            if (!closedElsewhere && !c.isClosed()) {
                throw e;
            }
            return false;
        }
    }

    /** The guest is closed: every waiter goes, the registry forgets it. */
    private void finish() {
        List<GuestLock.Waiter> wake = new ArrayList<>(2);
        synchronized (lock) {
            lock.closed(wake);
        }
        closed.complete(null);
        registry.remove(this);
        wakeAll(wake);
    }

    /**
     * {@code onExited}: the guest exited by itself (row 2c). Truffle runs it on each thread whose
     * call meets an exit at the inner context's boundary into a context that is not exiting
     * itself (so possibly more than once; that need not be the exiting thread) — and for any
     * context's exit crossing it: another guest's, whose thread exited it while this thread ran
     * in this guest's frames under its callback. Only an exit of this guest's own context closes
     * it: its context is closed from the exit on, and no other exiting guest is still entered
     * here (this guest may be closed for another reason, a cancellation, while another's exit
     * crosses it). Otherwise Truffle throws on ("... leaks outside ...") and the exiting guest's
     * callback turns it into Go's fatal error ({@link Foreign#callbackUnwound}).
     */
    void exited(int status) {
        TruffleContext c = context;
        if (c == null || !c.isClosed() || otherExitingHere()) {
            return;
        }
        List<GuestLock.Waiter> wake = new ArrayList<>(2);
        synchronized (lock) {
            lock.exited(status, wake);
        }
        closed.complete(null);
        registry.remove(this);
        wakeAll(wake);
    }

    /**
     * The run's end ({@link Guests#endRun}): the guest takes no call any more and every waiter
     * goes; returns whether its inner context still needs closing ({@link #cancelForRunEnd}).
     */
    boolean endRun() {
        List<GuestLock.Waiter> wake = new ArrayList<>(2);
        TruffleContext c;
        synchronized (lock) {
            lock.closed(wake);
            c = context; // null: still being built, and the builder closes it (bind)
        }
        wakeAll(wake);
        if (c == null || c.isClosed()) {
            closed.complete(null);
            return false;
        }
        return true;
    }

    /** Closes the inner context at the run's end, on a thread outside the context. */
    void cancelForRunEnd() {
        try {
            cancel(null, "the Go program's run ended");
        } finally {
            closed.complete(null);
        }
    }

    /** The failure of a call into a closed or closing guest; it names the guest's own exit status. */
    Foreign.Failure closedFailure() {
        int status;
        synchronized (lock) {
            status = lock.exitStatus();
        }
        return Foreign.Failure.refused(Foreign.CLOSED, status >= 0 ? "the guest exited with status " + status : "");
    }

    private void wakeAll(List<GuestLock.Waiter> wake) {
        for (GuestLock.Waiter w : wake) {
            sched.unpark((GoroutineHandle) w.party);
        }
    }
}

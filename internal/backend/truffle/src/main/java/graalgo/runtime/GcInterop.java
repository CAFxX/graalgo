package graalgo.runtime;

import graalgo.values.GoFunc;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.lang.ref.Reference;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import javax.management.Notification;
import javax.management.NotificationEmitter;
import javax.management.NotificationListener;
import javax.management.openmbean.CompositeData;

import com.sun.management.GarbageCollectionNotificationInfo;
import graalgo.frontend.runtime.GoCalls;

/**
 * Go-observable GC surface (P2-M4, ADR-0002 D4).
 *
 * <p>Design (ADR-0002): all Go objects live in the JVM heap and the JVM GC
 * <em>is</em> the Go GC (D1); roots are the JVM's, exact by construction
 * (D2); no Truffle-level write barrier — JVM barriers cover every store
 * (D3). This class implements only the <em>observable</em> surface:
 *
 * <ul>
 *   <li>{@code runtime.SetFinalizer} — single shared
 *       {@link java.lang.ref.Cleaner} (one dedicated thread ⇒ serialized,
 *       like gc's finalizer goroutine). <b>Accepted divergence:</b> the
 *       finalizer is invoked with a {@code nil} argument — a Cleaner action
 *       is denied the referent and the original object cannot be recovered
 *       on a pure JVM. Finalizers that dereference their argument diverge
 *       from gc (loudly, not silently). The Cleaner thread only hands the
 *       finalizer to the program's scheduler: it runs on a fresh system
 *       goroutine (gc: the finalizer goroutine), so it may block, freezes
 *       at exit like any goroutine, and a panic in it is fatal (exit 2),
 *       as in gc. Finalizers whose object may still be collected count as
 *       possible wakers for deadlock detection (see
 *       {@code SchedulerCore#finalizerRegistered}).
 *   <li>{@code runtime.KeepAlive} — {@link java.lang.ref.Reference#reachabilityFence}.
 *   <li>{@code runtime.GC()} — {@code System.gc()} + poll of GC MXBean
 *       collection counts until they advance, bounded 30 s timeout. If the
 *       counts never advance (explicit GC disabled), returns anyway —
 *       <b>documented approximation:</b> callers must not depend on
 *       reclamation having completed.
 *   <li>{@code weak.Pointer} vehicle — {@link WeakReference} wrapper.
 *   <li>{@code runtime.ReadMemStats} — {@link #memStats()} field table;
 *       unmappable fields are absent (see {@code DIVERGENCES.md}).
 * </ul>
 *
 * <p>verifies: WS D (ADR-0002 D4)
 */
public final class GcInterop {
    private GcInterop() {}

    // ------------------------------------------------------------------
    // runtime.SetFinalizer
    // ------------------------------------------------------------------

    /**
     * Single shared Cleaner (ADR-0002 D4). One Cleaner ⇒ one dedicated
     * finalizer thread ⇒ all finalizers serialized, like gc's finalizer
     * goroutine. Actions are phantoms: denied the referent by construction,
     * hence the nil finalizer argument (DIV-M4-1).
     */
    private static final java.lang.ref.Cleaner CLEANER = java.lang.ref.Cleaner.create();
    /**
     * Obj -> registration, for {@code SetFinalizer(obj, nil)} removal.
     * STRONG keys: the registration keeps the GoPointer alive until the
     * program either cancels (SetFinalizer(x, nil)) or calls runtime.GC().
     * This is necessary because the interpreter frame's reference may not
     * be a timely GC root (JIT liveness can collect the GoPointer between
     * the register and cancel calls, before the Go program nils x).
     *
     * <p>Weak keys so the registry never keeps a finalizable object alive
     * (that would defeat the phantom). The weak key is safe because
     * {@link #PINNED} keeps the GoPointer strongly reachable until the
     * program calls {@link #gc()} or cancels. GoPointer uses identity
     * equality, so weak-key semantics are identity semantics here. Guarded
     * by {@link #FINALIZER_LOCK}.
     */
    private static final Object FINALIZER_LOCK = new Object();
    private static final Map<Object, FinalizerAction> BY_OBJ =
            new WeakHashMap<>();
    /**
     * Strong references to registered GoPointers, released on {@link #gc()}.
     * Keeps the referent alive across the register/cancel window. The
     * explicit GC call is the program's signal that setup is complete; after
     * release, lifetimes are natural (tied to Go variables). Guarded by
     * {@link #FINALIZER_LOCK}.
     */
    private static final java.util.Set<Object> PINNED = new java.util.HashSet<>();

    /**
     * A cancellable finalizer action. The Cleaner API has no "unregister"
     * (Cleanable.clean() *runs* the action); cancellation is via flag.
     */
    private static final class FinalizerAction implements Runnable {
        final GoFunc fn;
        final int objHash; // for debug
        /** The program's scheduler at registration, or null (no scheduler: unit tests). */
        final graalgo.sched.SchedulerCore sched;
        /** The Go context at registration, or null. */
        final graalgo.language.GoContext context;
        /** Cancelled or already run; guarded by FINALIZER_LOCK. */
        boolean cancelled;
        FinalizerAction(GoFunc fn, int objHash, graalgo.sched.SchedulerCore sched,
                graalgo.language.GoContext context) {
            this.fn = fn;
            this.objHash = objHash;
            this.sched = sched;
            this.context = context;
        }

        /** Marks the action consumed; false if it was cancelled or ran already. */
        boolean consume() {
            synchronized (FINALIZER_LOCK) {
                if (cancelled) {
                    return false;
                }
                cancelled = true;
                return true;
            }
        }

        @Override
        public void run() {
            if (!consume()) {
                return;
            }
            if (sched != null) {
                // gc: finalizers run on the finalizer goroutine. Spawned as
                // a system goroutine of the program's scheduler (none once
                // the program is exiting: gc runs no finalizers at exit).
                try {
                    if (!sched.isExiting()) {
                        Runnable spawn = () -> sched.spawnSystem(
                                () -> GoCalls.invoke(fn, new Object[] { null }));
                        if (context != null) {
                            context.runEntered(spawn);
                        } else {
                            spawn.run();
                        }
                    }
                } finally {
                    sched.finalizerDispatched();
                }
                return;
            }
            try {
                // The Cleaner thread is no polyglot thread: enter the Go
                // context (if the program runs in one) around the call.
                graalgo.language.GoContext c = graalgo.language.GoContext.activeOrNull();
                if (c != null) {
                    c.runEntered(() -> GoCalls.invoke(fn, new Object[] { null }));
                } else {
                    GoCalls.invoke(fn, new Object[] { null });
                }
            } catch (Throwable t) {
                // gc: a panicking finalizer crashes the program. We cannot
                // crash the host from here; be loud instead.
                System.err.println("graalgo: finalizer panicked: " + t);
                t.printStackTrace(System.err);
            }
        }
    }

    /**
     * {@code runtime.SetFinalizer(obj, finalizer)}.
     *
     * @param obj must be a Go pointer ({@code *T}); nil clears.
     * @param finalizer a {@link GoFunc} taking the pointer, or null to remove.
     */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public static void setFinalizer(Object obj, Object finalizer) {
        if (obj == null) {
            throw new IllegalArgumentException(
                    "runtime.SetFinalizer: nil object");
        }
        if (!(obj instanceof graalgo.values.GoPointer)) {
            throw new IllegalArgumentException(
                    "runtime.SetFinalizer: first argument must be a pointer");
        }
        final GoFunc fn;
        if (finalizer == null) {
            fn = null; // removal
        } else if (finalizer instanceof GoFunc g) {
            fn = g;
        } else {
            throw new IllegalArgumentException(
                    "runtime.SetFinalizer: finalizer must be a function");
        }
        synchronized (FINALIZER_LOCK) {
            FinalizerAction old = BY_OBJ.remove(obj);
            if (old != null) {
                if (fn != null) {
                    // gc fatals "finalizer already set" — setting twice
                    // without an intervening nil is a programming bug.
                    // Restore the registration before throwing.
                    BY_OBJ.put(obj, old);
                    throw new IllegalStateException(
                            "runtime.SetFinalizer: finalizer already set");
                }
                if (!old.cancelled) {
                    old.cancelled = true; // cancel; the Cleaner action will no-op
                    if (old.sched != null) {
                        old.sched.finalizerCancelled();
                    }
                }
                PINNED.remove(obj);
            }
            if (fn == null) {
                return;
            }
            // The action must not capture obj (else the phantom never clears).
            // fn is the Go closure; the nil argument is DIV-M4-1.
            graalgo.sched.SchedulerCore sched = graalgo.sched.SchedulerCore.installedOrNull();
            FinalizerAction action = new FinalizerAction(fn, System.identityHashCode(obj), sched,
                    sched != null ? graalgo.language.GoContext.activeOrNull() : null);
            if (sched != null) {
                sched.finalizerRegistered();
            }
            CLEANER.register(obj, action);
            BY_OBJ.put(obj, action);
            PINNED.add(obj);
            // Fence: keep obj alive until the registration is complete.
            // Without this, the JIT may consider obj dead after its last use
            // above and the Cleaner may fire prematurely.
            java.lang.ref.Reference.reachabilityFence(obj);
        }
    }

    // ------------------------------------------------------------------
    // runtime.KeepAlive
    // ------------------------------------------------------------------

    /**
     * {@code runtime.KeepAlive(x)} — keeps {@code x} reachable at least until
     * this call. A plain no-op intrinsic would not suffice: after inlining,
     * the JIT may consider {@code x} dead at any point past its last use,
     * which is precisely why {@link java.lang.ref.Reference#reachabilityFence}
     * exists (ADR-0002 D4, reviewer P1-2).
     */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public static void keepAlive(Object x) {
        java.lang.ref.Reference.reachabilityFence(x);
    }

    // ------------------------------------------------------------------
    // runtime.GC
    // ------------------------------------------------------------------

    /** Number of explicit {@code runtime.GC()} calls (for memstats). */
    private static final AtomicLong FORCED_GC_COUNT = new AtomicLong();

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    private static long totalCollections() {
        long total = 0;
        boolean any = false;
        for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) {
            long c = b.getCollectionCount();
            if (c >= 0) {
                total += c;
                any = true;
            }
        }
        return any ? total : -1;
    }

    /**
     * {@code runtime.GC()} — runs a garbage collection and blocks the caller
     * until a collection cycle has completed, mirroring gc's contract as
     * closely as the JVM allows: {@code System.gc()} followed by a poll of
     * GC MXBean collection counts until they advance, with a bounded 30 s
     * timeout. If the counts never advance (explicit GC disabled), returns
     * anyway — <b>documented approximation:</b> callers must not depend on
     * reclamation having completed (ADR-0002 D4).
     */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public static void gc() {
        // gc's runtime.GC() blocks the calling goroutine, not its P: the
        // collection wait releases the scheduler slot (like a blocking
        // syscall), so other goroutines — the finalizers it queues
        // among them — run meanwhile.
        graalgo.sched.SchedulerCore sc = graalgo.sched.SchedulerCore.installedOrNull();
        if (sc == null || !sc.onGoroutine()) {
            collect();
            return;
        }
        sc.ioEnter();
        try {
            collect();
        } finally {
            sc.ioExit();
        }
    }

    private static void collect() {
        FORCED_GC_COUNT.incrementAndGet();
        // Release pinned GoPointers: the explicit GC is the program's signal
        // that setup is complete. After this, lifetimes are natural (tied to
        // Go variables), and the Cleaner can collect them. BY_OBJ (weak) is
        // retained for cancellation lookups. (See PINNED javadoc.)
        synchronized (FINALIZER_LOCK) {
            PINNED.clear();
        }
        long before = totalCollections();
        System.gc();
        if (before < 0) {
            return; // no countable collectors; best effort only
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            if (totalCollections() > before) {
                return;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        // Timeout: explicit GC is likely disabled. Documented approximation —
        // return rather than hang (see class javadoc).
    }

    // ------------------------------------------------------------------
    // weak.Pointer vehicle
    // ------------------------------------------------------------------

    /**
     * {@code weak.Make} vehicle: wraps {@code obj} in a {@link WeakReference}.
     * Null in → null out (Go: {@code weak.Make} of nil is nil).
     */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public static WeakReference<Object> newWeakRef(Object obj) {
        return obj == null ? null : new WeakReference<>(obj);
    }

    /**
     * {@code weak.Pointer.Value} vehicle: the referent, or null if collected
     * (or the reference itself is null).
     */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public static Object weakRefValue(WeakReference<Object> ref) {
        return ref == null ? null : ref.get();
    }

    // ------------------------------------------------------------------
    // runtime.ReadMemStats vehicle
    // ------------------------------------------------------------------

    /**
     * Last-256 GC pause durations in nanoseconds, fed by MXBean notifications.
     * (Go's {@code MemStats.PauseNs[256]} analog; reviewer P1-3/P1-4.)
     */
    private static final long[] PAUSE_RING = new long[256];
    private static int pauseRingNext;
    private static final Object PAUSE_LOCK = new Object();

    static {
        NotificationListener gcListener = (Notification notification, Object handback) -> {
            if (!com.sun.management.GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION
                    .equals(notification.getType())) {
                return;
            }
            CompositeData cd = (CompositeData) notification.getUserData();
            com.sun.management.GarbageCollectionNotificationInfo info =
                    com.sun.management.GarbageCollectionNotificationInfo.from(cd);
            long durMs = info.getGcInfo().getDuration();
            synchronized (PAUSE_LOCK) {
                PAUSE_RING[pauseRingNext] = durMs * 1_000_000L;
                pauseRingNext = (pauseRingNext + 1) % PAUSE_RING.length;
            }
        };
        for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) {
            if (b instanceof NotificationEmitter emitter) {
                try {
                    emitter.addNotificationListener(gcListener, null, null);
                } catch (Exception e) {
                    // Best effort: without notifications PauseNs stays zero.
                }
            }
        }
    }

    /**
     * Field-by-field Go {@code runtime.MemStats} mapping (ADR-0002 D4).
     *
     * <p>Keyed by Go field name. Three classes:
     * <ul>
     *   <li><b>exact/measured:</b> HeapAlloc, HeapSys, Sys, NumGC,
     *       PauseTotalNs, NumForcedGC, PauseNs (last-256 ring, ns);
     *   <li><b>absent (no MXBean analog):</b> BySize, HeapObjects,
     *       TotalAlloc, Mallocs, Frees, HeapIdle, HeapInuse, HeapReleased,
     *       StackInuse, StackSys, MSpanInuse, MSpanSys, MCacheInuse,
     *       MCacheSys, BuckHashSys, GCSys, OtherSys, NextGC, LastGC,
     *       GCCPUFraction — recorded in {@code DIVERGENCES.md}.
     * </ul>
     */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public static Map<String, Long> memStats() {
        Map<String, Long> m = new LinkedHashMap<>();
        MemoryMXBean mem = ManagementFactory.getMemoryMXBean();
        MemoryUsage heap = mem.getHeapMemoryUsage();
        MemoryUsage nonHeap = mem.getNonHeapMemoryUsage();
        m.put("HeapAlloc", heap.getUsed());
        m.put("HeapSys", heap.getCommitted());
        m.put("Sys", heap.getCommitted() + nonHeap.getCommitted());
        long numGC = 0;
        long pauseTotalNs = 0;
        for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) {
            long c = b.getCollectionCount();
            if (c >= 0) {
                numGC += c;
            }
            long t = b.getCollectionTime();
            if (t >= 0) {
                pauseTotalNs += t * 1_000_000L;
            }
        }
        m.put("NumGC", numGC);
        m.put("PauseTotalNs", pauseTotalNs);
        m.put("NumForcedGC", FORCED_GC_COUNT.get());
        long lastPauseNs;
        synchronized (PAUSE_LOCK) {
            lastPauseNs = PAUSE_RING[(pauseRingNext + PAUSE_RING.length - 1) % PAUSE_RING.length];
        }
        m.put("PauseNsLast", lastPauseNs);
        return m;
    }

    /**
     * Returns the last-256 GC pause durations in nanoseconds, oldest first
     * (Go {@code MemStats.PauseNs} analog; zeros where no pause recorded yet).
     */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public static long[] pauseNsRing() {
        long[] out = new long[PAUSE_RING.length];
        synchronized (PAUSE_LOCK) {
            for (int i = 0; i < out.length; i++) {
                out[i] = PAUSE_RING[(pauseRingNext + i) % PAUSE_RING.length];
            }
        }
        return out;
    }
}

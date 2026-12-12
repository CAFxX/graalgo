package graalgo.interop;

import com.oracle.truffle.api.TruffleContext;
import com.oracle.truffle.api.TruffleLanguage.Env;
import com.oracle.truffle.api.TruffleSafepoint;
import com.oracle.truffle.api.exception.AbstractTruffleException;
import com.oracle.truffle.api.interop.InteropException;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.source.Source;
import graalgo.scenario.ScenarioLanguage;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.BooleanSupplier;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotAccess;

/**
 * What Go's guests rely on in Truffle's inner contexts (ADR-0026 §5 row 2, §6 {@code Close}; the
 * pin 25.0.4.1.1), shown with the scenario language as both the creator and the guest. If an
 * upgrade changes one of these, the guest design changes with it:
 *
 * <ul>
 *   <li>a cancellation of the inner context that unwinds the guest's frames reaches the creator's
 *       as a plain {@code IllegalStateException} (no guest exception, no {@code ThreadDeath})
 *       once the inner context is closed, and fires nowhere afterwards — also when it raced the
 *       caller leaving the guest (row 2b: no absorb loop is needed);
 *   <li>a cancellation issued while the caller runs its own code in a callback fires <em>in
 *       that code</em> (why {@code Close} defers it while Go frames are nested inside);
 *   <li>the caller cannot close the guest from inside a callback (another thread must);
 *   <li>the guest's own exit arrives the same way, also through the callback frames in between,
 *       after {@code onExited} (row 2c);
 *   <li>the {@code single} policy refuses a second thread, as JavaScript does (D4's reason);
 *   <li>an exception that crossed out of a guest refuses every message once the guest is closed
 *       (BUG-0481: why the boundary judges it, and why {@code isInterrupt} is total).
 * </ul>
 */
public final class InnerContextContractTest {
    private static final InteropLibrary LIB = InteropLibrary.getUncached();
    private static final AtomicInteger HOOK_IDS = new AtomicInteger();

    /** Runs {@code body} in a fresh creator context, on a thread entered in it. */
    private static void inCreator(BiFunction<Node, Env, Object> body) {
        String hook = hook(body);
        // The creator is multi-threaded, as Go's context is; its guests are single-threaded.
        try (Context c = Context.newBuilder(ScenarioLanguage.ID).allowCreateThread(true)
                .allowPolyglotAccess(PolyglotAccess.ALL).allowInnerContextOptions(true).option("scenario.Threads", "multi").build()) {
            c.eval(ScenarioLanguage.ID, "hook").execute(hook);
        } finally {
            ScenarioLanguage.HOOKS.remove(hook);
        }
    }

    private static String hook(BiFunction<Node, Env, Object> body) {
        String name = "contract-" + HOOK_IDS.incrementAndGet();
        ScenarioLanguage.HOOKS.put(name, (node, args) -> body.apply(node, ScenarioLanguage.env(node)));
        return name;
    }

    private static TruffleContext guest(Env env, AtomicInteger exited) {
        return env.newInnerContextBuilder(ScenarioLanguage.ID).initializeCreatorContext(false).inheritAllAccess(false)
                .allowPolyglotAccess(true).option("scenario.Threads", "single").onExited(exited::set).build();
    }

    private static Object eval(TruffleContext guest, Node node, String scenario) {
        return guest.evalPublic(node, Source.newBuilder(ScenarioLanguage.ID, scenario, scenario).build());
    }

    /** The creator's {@code hook} executable: called with a hook's name, it runs that hook. */
    private static Object hookFn(Env env) {
        return env.parsePublic(Source.newBuilder(ScenarioLanguage.ID, "hook", "hook").build()).call();
    }

    private static Object call(Object f, Object... args) {
        try {
            return LIB.execute(f, args);
        } catch (InteropException e) {
            throw new AssertionError(e);
        }
    }

    /** A thread of the creator that closes {@code guest} cancelled once {@code ready} holds. */
    private static Thread closer(Env env, TruffleContext guest, BooleanSupplier ready, AtomicReference<Throwable> failed) {
        Thread t = env.newTruffleThreadBuilder(() -> {
            while (!ready.getAsBoolean()) {
                Thread.onSpinWait();
            }
            try {
                guest.closeCancelled(null, "closed by the test");
            } catch (Throwable e) {
                failed.set(e);
            }
        }).build();
        t.start();
        return t;
    }

    private static void join(Node node, Thread t) {
        TruffleSafepoint.setBlockedThreadInterruptible(node, Thread::join, t);
    }

    /** Polls the creator's safepoints, then a Truffle-blocked wait: what a pending action throws, or null. */
    private static Throwable quiet(Node node) {
        try {
            for (int i = 0; i < 20_000; i++) {
                TruffleSafepoint.poll(node);
            }
            TruffleSafepoint.setBlockedThreadInterruptible(node, CountDownLatch::await, new CountDownLatch(0));
            return null;
        } catch (Throwable t) {
            return t;
        }
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
    }

    private static boolean plain(Throwable t) {
        return t instanceof IllegalStateException && !(t instanceof AbstractTruffleException);
    }

    /**
     * An exception that crossed out of a guest refuses every message once the guest is closed
     * (Truffle throws {@code IllegalStateException}, "... leaks outside to a non-cancelled
     * context"), and {@link graalgo.language.GoContext#isInterrupt}, which a goroutine's and a
     * carrier's end ask once the run is ending, answers false for it instead of throwing; before, the
     * refusal is rethrown (BUG-0481).
     */
    public void testAClosedGuestsExceptionRefusesMessagesAndIsNoInterrupt() {
        inCreator((node, env) -> {
            TruffleContext g = guest(env, new AtomicInteger());
            Object thrower = eval(g, node, "throw");
            RuntimeException crossed = null;
            try {
                call(thrower, "boom");
            } catch (RuntimeException e) {
                crossed = e;
            }
            check(crossed != null && LIB.isException(crossed), "a guest's exception crossed: " + crossed);
            check(!graalgo.language.GoContext.isInterrupt(crossed, () -> false), "a guest's exception is no interrupt");
            AtomicReference<Throwable> failed = new AtomicReference<>();
            join(node, closer(env, g, () -> true, failed));
            check(failed.get() == null && g.isClosed(), "closeCancelled: " + failed.get());
            Throwable refused = null;
            try {
                LIB.isException(crossed);
            } catch (Throwable t) {
                refused = t;
            }
            check(refused instanceof IllegalStateException && String.valueOf(refused.getMessage()).contains("leaks outside"),
                    "a closed guest's exception, asked: " + refused);
            check(!graalgo.language.GoContext.isInterrupt(crossed, () -> true), "asked once the run ends: no interrupt, no throw");
            Throwable early = null;
            try {
                graalgo.language.GoContext.isInterrupt(crossed, () -> false);
            } catch (Throwable t) {
                early = t;
            }
            check(early instanceof IllegalStateException, "asked while the run goes on, the refusal is no answer: " + early);
            check(!graalgo.language.GoContext.isInterrupt(new IllegalStateException("host"), () -> false), "a host exception");
            return 0;
        });
    }

    public void testCancelInGuestFramesArrivesPlainAfterTheCloseAndNeverRefires() {
        inCreator((node, env) -> {
            TruffleContext g = guest(env, new AtomicInteger());
            Object loop = eval(g, node, "loop");
            int before = ScenarioLanguage.loops();
            AtomicReference<Throwable> failed = new AtomicReference<>();
            Thread closer = closer(env, g, () -> ScenarioLanguage.loops() > before, failed);
            Throwable got = null;
            try {
                call(loop);
            } catch (Throwable t) {
                got = t;
            }
            check(plain(got), "the cancellation at the creator's frames: " + got);
            check(g.isClosed(), "the guest is closed when the cancellation arrives");
            join(node, closer);
            check(failed.get() == null, "closeCancelled: " + failed.get());
            Throwable after = quiet(node);
            check(after == null, "a cancellation re-fired in the creator's frames: " + after);
            return 0;
        });
    }

    public void testCancelWhileTheCallerRunsACallbackFiresInTheCallback() {
        inCreator((node, env) -> {
            TruffleContext g = guest(env, new AtomicInteger());
            AtomicReference<Throwable> fired = new AtomicReference<>();
            AtomicReference<Throwable> failed = new AtomicReference<>();
            Thread[] closer = new Thread[1];
            String cb = hook((n, e) -> {
                closer[0] = closer(env, g, () -> true, failed);
                long deadline = System.nanoTime() + 60_000_000_000L;
                Throwable t = null;
                while (t == null && System.nanoTime() < deadline) {
                    t = quiet(n);
                }
                fired.set(t);
                return 0;
            });
            try {
                call(eval(g, node, "call"), hookFn(env), cb);
            } finally {
                ScenarioLanguage.HOOKS.remove(cb);
            }
            join(node, closer[0]);
            Throwable t = fired.get();
            check(t != null && t.getClass().getName().endsWith("$CancelExecution"),
                    "the cancellation fires in the callback's own frames: " + t);
            check(g.isClosed() && failed.get() == null, "the guest closed: " + failed.get());
            return 0;
        });
    }

    public void testTheCallerCannotCloseFromACallback() {
        inCreator((node, env) -> {
            TruffleContext g = guest(env, new AtomicInteger());
            AtomicReference<Throwable> refused = new AtomicReference<>();
            String cb = hook((n, e) -> {
                try {
                    g.closeCancelled(n, "self");
                } catch (IllegalStateException x) {
                    refused.set(x);
                }
                return 0;
            });
            try {
                call(eval(g, node, "call"), hookFn(env), cb);
            } finally {
                ScenarioLanguage.HOOKS.remove(cb);
            }
            check(refused.get() != null && !g.isClosed(), "a close from inside a callback: " + refused.get());
            g.close();
            return 0;
        });
    }

    public void testExitArrivesPlainThroughTheCallbackFrames() {
        inCreator((node, env) -> {
            for (boolean nested : new boolean[] {false, true}) {
                AtomicInteger exited = new AtomicInteger(-1);
                TruffleContext g = guest(env, exited);
                Object exit = eval(g, node, "exit");
                AtomicReference<Throwable> seen = new AtomicReference<>();
                String cb = hook((n, e) -> {
                    try {
                        return call(exit, 7);
                    } catch (RuntimeException x) {
                        seen.set(x);
                        throw x;
                    }
                });
                Throwable got = null;
                try {
                    if (nested) {
                        call(eval(g, node, "call"), hookFn(env), cb);
                    } else {
                        call(exit, 7);
                    }
                } catch (Throwable t) {
                    got = t;
                } finally {
                    ScenarioLanguage.HOOKS.remove(cb);
                }
                check(plain(got) && g.isClosed() && exited.get() == 7, "the exit (nested " + nested + "): " + got
                        + " closed " + g.isClosed() + " status " + exited.get());
                check(!nested || plain(seen.get()), "the exit through the callback's frames: " + seen.get());
                check(quiet(node) == null, "the exit re-fired");
            }
            return 0;
        });
    }

    public void testARacedCancelNeverReachesTheCaller() {
        long seed = Long.getLong("graalgo.test.seed", System.nanoTime());
        Random rnd = new Random(seed);
        inCreator((node, env) -> {
            int fired = 0;
            for (int round = 0; round < 40; round++) {
                TruffleContext g = guest(env, new AtomicInteger());
                Object id = eval(g, node, "identity");
                int spins = rnd.nextInt(20_000);
                AtomicBoolean done = new AtomicBoolean();
                Thread closer = env.newTruffleThreadBuilder(() -> {
                    for (int i = 0; i < spins; i++) {
                        Thread.onSpinWait();
                    }
                    g.closeCancelled(null, "race");
                    done.set(true);
                }).build();
                closer.start();
                while (!done.get()) {
                    try {
                        call(id, 1);
                    } catch (IllegalStateException e) {
                        break; // the cancellation, or the call of a closed guest
                    }
                    if (quiet(node) != null) {
                        fired++;
                    }
                }
                join(node, closer);
                if (quiet(node) != null) {
                    fired++;
                }
            }
            check(fired == 0, "a raced cancellation fired in the caller's frames " + fired + " times (seed " + seed + ")");
            return 0;
        });
    }

    public void testTheSinglePolicyRefusesASecondThread() {
        inCreator((node, env) -> {
            TruffleContext g = guest(env, new AtomicInteger());
            Object id = eval(g, node, "identity");
            CountDownLatch inside = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            String cb = hook((n, e) -> {
                inside.countDown();
                TruffleSafepoint.setBlockedThreadInterruptible(n, CountDownLatch::await, release);
                return 0;
            });
            AtomicReference<Throwable> second = new AtomicReference<>();
            Thread other = env.newTruffleThreadBuilder(() -> {
                try {
                    TruffleSafepoint.setBlockedThreadInterruptible(null, CountDownLatch::await, inside);
                    call(id, 1);
                } catch (Throwable t) {
                    second.set(t);
                } finally {
                    release.countDown();
                }
            }).build();
            other.start();
            try {
                call(eval(g, node, "call"), hookFn(env), cb);
            } finally {
                ScenarioLanguage.HOOKS.remove(cb);
            }
            join(node, other);
            check(plain(second.get()) && second.get().getMessage().contains("Multi threaded access"),
                    "a second thread in a single-threaded guest: " + second.get());
            g.close();
            return 0;
        });
    }
}

package graalgo.sched;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import org.graalvm.polyglot.Context;

import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.ThreadLocalAction;
import com.oracle.truffle.api.TruffleLanguage;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.RootNode;

/**
 * BUG-0226: a context tearing its scheduler down in {@code finalizeContext} waits for the
 * goroutines Truffle-blocked, so a thread-local action reaches it mid-wait (playbook §10).
 * A probe language does what {@code GoContext} does: its goroutine cannot be unwound (it is
 * blocked outside the scheduler) and ends only once an action it submits to the finalizing
 * thread, after that thread entered {@code finalizeContext}, has run there. Mutation: a plain
 * {@code join} or {@code wait} in the teardown — the action stays pending until the deadline
 * passes and the goroutine is reported stuck, red.
 *
 * <p>An action may also throw out of that wait, as a cancellation does: the exception leaves
 * {@code terminate} only once the program's threads are gone (here the goroutine ends only
 * after the teardown is waiting again). Mutation: let it leave the wait at once — a thread is
 * still alive when it arrives, red.
 */
public final class TeardownContextTest {
    private static final long TEARDOWN_MILLIS = 5_000;
    private static final long HANG_SECONDS = 20;

    public void testThreadModeTeardownRunsThreadLocalActions() throws Exception {
        teardown("thread", false);
    }

    public void testCarrierModeTeardownRunsThreadLocalActions() throws Exception {
        teardown("carrier", false);
    }

    public void testThreadModeTeardownFinishesBeforeAnActionsException() throws Exception {
        teardown("thread", true);
    }

    public void testCarrierModeTeardownFinishesBeforeAnActionsException() throws Exception {
        teardown("carrier", true);
    }

    private static void teardown(String mode, boolean actionThrows) throws Exception {
        Probe.release = new CountDownLatch(1);
        Probe.actionThrows = actionThrows;
        Probe.thrown = false;
        Probe.stuck = null;
        try (Context context = Context.newBuilder(ProbeLanguage.ID).allowCreateThread(true)
                .allowExperimentalOptions(true)
                .option("engine.WarnInterpreterOnly", "false")
                .option("engine.WarnVirtualThreadSupport", "false").build()) {
            context.eval(ProbeLanguage.ID, mode);
        } finally {
            Probe.release.countDown(); // lets a goroutine of a failed run end
        }
        if (Probe.stuck == null || !Probe.stuck.isEmpty()) {
            throw new AssertionError(mode + " mode: the teardown did not run the action its goroutine"
                    + " waited for, or left it running; stuck: " + Probe.stuck);
        }
        if (Probe.thrown != actionThrows) {
            throw new AssertionError(mode + " mode: the action's exception left the teardown: "
                    + Probe.thrown + ", want " + actionThrows);
        }
    }

    /** One context's scheduler and the thread-local action its goroutine submits at teardown. */
    static final class Probe {
        /** The current case and its outcome (test-only statics: the cases run one at a time). */
        static volatile CountDownLatch release;
        static volatile boolean actionThrows;
        static volatile boolean thrown;
        static volatile List<Thread> stuck;

        private final TruffleLanguage.Env env;
        private final CountDownLatch finalizing = new CountDownLatch(1);
        private final List<Thread> threads = new CopyOnWriteArrayList<>();
        private volatile Thread finalizer;
        private SchedulerCore scheduler;

        Probe(TruffleLanguage.Env env) {
            this.env = env;
        }

        @TruffleBoundary
        void run(boolean carrierMode) {
            scheduler = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS, body -> {
                Thread t = env.newTruffleThreadBuilder(body).virtual(!carrierMode).build();
                threads.add(t);
                return t;
            }, carrierMode ? () -> null : null, carrierMode);
            scheduler.bindContext(() -> false, e -> false);
            scheduler.start();
            CountDownLatch running = new CountDownLatch(1);
            CountDownLatch released = release;
            boolean throwing = actionThrows;
            scheduler.spawn(() -> {
                running.countDown();
                await(finalizing);
                env.submitThreadLocal(new Thread[] {finalizer}, new ThreadLocalAction(true, false) {
                    @Override
                    protected void perform(Access access) {
                        released.countDown();
                        if (throwing) {
                            throw new Planted();
                        }
                    }
                });
                await(released);
                if (throwing) {
                    // Ends only under a teardown that went on waiting after the exception.
                    spinUntil(() -> finalizer.getState() == Thread.State.TIMED_WAITING);
                }
            });
            await(running);
        }

        @TruffleBoundary
        void tearDown() {
            if (scheduler == null) {
                return;
            }
            finalizer = Thread.currentThread();
            finalizing.countDown();
            try {
                stuck = scheduler.terminate(TEARDOWN_MILLIS);
            } catch (Planted e) {
                thrown = true;
                stuck = threads.stream().filter(Thread::isAlive).toList();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }

        private static void spinUntil(BooleanSupplier condition) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(HANG_SECONDS);
            while (!condition.getAsBoolean()) {
                if (System.nanoTime() > deadline) {
                    throw new IllegalStateException("probe condition never held");
                }
                Thread.onSpinWait();
            }
        }

        private static void await(CountDownLatch latch) {
            try {
                if (!latch.await(HANG_SECONDS, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("probe latch never opened");
                }
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** What a throwing action throws. */
    static final class Planted extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    /** Evaluating {@code "thread"} or {@code "carrier"} starts a scheduler in that mode. */
    @TruffleLanguage.Registration(id = ProbeLanguage.ID, name = ProbeLanguage.ID)
    public static final class ProbeLanguage extends TruffleLanguage<Probe> {
        static final String ID = "graalgoteardownprobe";
        private static final ContextReference<Probe> PROBE = ContextReference.create(ProbeLanguage.class);

        @Override
        protected Probe createContext(Env env) {
            return new Probe(env);
        }

        @Override
        protected CallTarget parse(ParsingRequest request) {
            boolean carrierMode = request.getSource().getCharacters().toString().equals("carrier");
            return new RootNode(this) {
                @Override
                public Object execute(VirtualFrame frame) {
                    PROBE.get(this).run(carrierMode);
                    return 0;
                }
            }.getCallTarget();
        }

        @Override
        protected void finalizeContext(Probe probe) {
            probe.tearDown();
        }

        @Override
        protected boolean isThreadAccessAllowed(Thread thread, boolean singleThreaded) {
            return true;
        }
    }
}

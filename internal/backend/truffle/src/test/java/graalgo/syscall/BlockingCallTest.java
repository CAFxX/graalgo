package graalgo.syscall;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import graalgo.sched.SchedulerCore;

/**
 * May-block system calls off the carrier pool (ADR-0019): failure modes of the hand-off itself.
 *
 * <p>verifies: GG-SCHED-0006 (slice: a may-block call that cannot get its thread fails its
 * goroutine and leaves the scheduler's other calls running)
 */
public final class BlockingCallTest {
    private static void assertTrue(boolean c, String msg) {
        if (!c) {
            throw new AssertionError(msg);
        }
    }

    /** Linux x86-64/arm64 {@code getpid}: may-block for the test, returns at once. */
    private static long getpidNr() {
        return "aarch64".equals(System.getProperty("os.arch")) ? 172 : 39;
    }

    /**
     * BUG-0057: when the off-pool executor refused a may-block call (no thread: rejection or
     * OutOfMemoryError), the call was already marked submitted, so the goroutine "abandoned" it:
     * every system call of the live program was aborted, the buffers were never freed and the
     * call stayed in flight (its abort descriptor could never close), and the goroutine froze
     * for an exit that never came. Forced with an executor that refuses: the failure reaches the
     * goroutine, nothing is aborted, nothing stays in flight, and the next call of the same
     * scheduler runs. Mutation: {@code submitted = true} before {@code execute} — red (the
     * aborter is aborted; the goroutine never finishes).
     */
    public void testRefusedCallFailsItsGoroutineOnly() throws Exception {
        SchedulerCore s = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS);
        s.start();
        SchedulerCore prev = SchedulerCore.install(s);
        Entry e = new Entry((int) getpidNr(), "getpid", true, 0, new Role[0]);
        AtomicReference<Throwable> refused = new AtomicReference<>();
        AtomicReference<Object> second = new AtomicReference<>();
        CountDownLatch finished = new CountDownLatch(1);
        try {
            s.spawn(() -> {
                try {
                    try {
                        BlockingCall.run(null, s, e, e.nr, new long[6], new Part[0], 0, r -> {
                                    throw new RejectedExecutionException("planted: no thread");
                                });
                    } catch (RejectedExecutionException x) {
                        refused.set(x);
                    }
                    second.set(BlockingCall.run(null, s, e, e.nr, new long[6], new Part[0], 0)[0]);
                } finally {
                    finished.countDown();
                }
            });
            assertTrue(finished.await(20, TimeUnit.SECONDS), "the goroutine finished (it froze for an exit)");
        } finally {
            SchedulerCore.install(prev);
        }
        assertTrue(refused.get() != null, "the refusal reached the goroutine");
        BlockingCall.Aborter a = BlockingCall.Aborter.of(s);
        assertTrue(!a.aborted, "a refused call aborted the live program's system calls");
        assertTrue(a.inflightCount() == 0, "calls left in flight: " + a.inflightCount());
        assertTrue(Long.valueOf(ProcessHandle.current().pid()).equals(second.get()),
                "the next call ran: " + second.get());
        assertTrue(s.terminate(10_000).isEmpty(), "carriers stopped");
    }

    /**
     * {@link BlockingCall#runTask} (a blocking Java operation, Stdio's read of the context's
     * input): its result comes back with the slot re-acquired; a task that throws fails its
     * goroutine with the cause and leaves nothing in flight, and the next task of the same
     * scheduler runs. The task runs off the carrier (its thread is not the goroutine's).
     */
    public void testTaskResultAndFailure() throws Exception {
        SchedulerCore s = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS);
        s.start();
        SchedulerCore prev = SchedulerCore.install(s);
        AtomicReference<Object> first = new AtomicReference<>();
        AtomicReference<Throwable> failed = new AtomicReference<>();
        AtomicReference<Object> third = new AtomicReference<>();
        CountDownLatch finished = new CountDownLatch(1);
        try {
            s.spawn(() -> {
                try {
                    Thread goroutine = Thread.currentThread();
                    first.set(BlockingCall.runTask(s, () -> new Executor.Raw(
                            Thread.currentThread() != goroutine ? 7 : -7, 0)));
                    try {
                        BlockingCall.runTask(s, () -> {
                            throw new java.io.IOException("planted");
                        });
                    } catch (IllegalStateException x) {
                        failed.set(x.getCause());
                    }
                    third.set(BlockingCall.runTask(s, () -> new Executor.Raw(-1, 5)));
                } finally {
                    finished.countDown();
                }
            });
            assertTrue(finished.await(20, TimeUnit.SECONDS), "the goroutine finished");
        } finally {
            SchedulerCore.install(prev);
        }
        assertTrue(new Executor.Raw(7, 0).equals(first.get()), "off-carrier result: " + first.get());
        assertTrue(failed.get() instanceof java.io.IOException, "the task's failure: " + failed.get());
        assertTrue(new Executor.Raw(-1, 5).equals(third.get()), "the next task ran: " + third.get());
        assertTrue(BlockingCall.Aborter.of(s).inflightCount() == 0, "nothing in flight");
        assertTrue(s.terminate(10_000).isEmpty(), "carriers stopped");
    }
}

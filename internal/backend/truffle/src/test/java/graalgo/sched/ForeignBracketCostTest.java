package graalgo.sched;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The foreign-call bracket's cost (ADR-0026 §4, test strategy "cost proxies"): the median time of
 * an empty bracket ({@code enterForeign} + {@code exitForeign}, the monitor running) beside the
 * eager {@code ioEnter} + {@code ioExit} it replaced, in carrier mode. Reported, never a pass or
 * fail (the target is ≤ 1 µs; the deterministic proxy, zero hand-offs for a short call, is
 * {@code ForeignBracketTest.testShortCallKeepsItsP}). In {@code JAVA_TIMED}: an agent that
 * rewrites the code would time itself.
 */
public final class ForeignBracketCostTest {
    private static final int ITERS = 200_000;
    private static final int ROUNDS = 5;

    private static double median(double[] xs) {
        java.util.Arrays.sort(xs);
        return xs[xs.length / 2];
    }

    private static double[] time(SchedulerCore s, Runnable bracket) throws InterruptedException {
        double[] ns = new double[ROUNDS];
        CountDownLatch done = new CountDownLatch(1);
        s.spawn(() -> {
            try {
                for (int i = 0; i < ITERS; i++) {
                    bracket.run(); // warm-up
                }
                for (int r = 0; r < ROUNDS; r++) {
                    long t0 = System.nanoTime();
                    for (int i = 0; i < ITERS; i++) {
                        bracket.run();
                    }
                    ns[r] = (double) (System.nanoTime() - t0) / ITERS;
                }
            } finally {
                done.countDown();
            }
        });
        if (!done.await(120, TimeUnit.SECONDS)) {
            throw new AssertionError("timed out");
        }
        return ns;
    }

    public void testBracketCost() throws Exception {
        SchedulerCore s = new SchedulerCore(2, SchedulerCore.DEFAULT_QUANTUM_NANOS,
                r -> Thread.ofPlatform().unstarted(r), null, true);
        s.start();
        try {
            double lazy = median(time(s, () -> {
                s.enterForeign();
                s.exitForeign();
            }));
            double eager = median(time(s, () -> {
                s.ioEnter();
                s.ioExit();
            }));
            System.out.printf("foreign bracket: %.0f ns per empty call (lazy, %s); eager ioEnter/ioExit %.0f ns%n",
                    lazy, s.foreignStats(), eager);
        } finally {
            s.terminate(5_000);
        }
    }
}

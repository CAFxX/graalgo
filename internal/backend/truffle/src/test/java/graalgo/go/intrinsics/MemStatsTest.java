package graalgo.go.intrinsics;

import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@link RuntimeIntrinsics#totalAlloc}, {@code MemStats.TotalAlloc} (BUG-0470): over seeded
 * random sequences of JVM figures that fall as well as rise (a concurrent call's share subtracted
 * early, the heap in use dropping after a collection, an exited thread's bytes), the reported
 * value is the running maximum of {@code max(0, total - self, heapUsed)} — never decreasing,
 * never negative, never below the heap in use, and exactly the figures when they rise.
 * In-process, no engine.
 */
public final class MemStatsTest {
    private static final long SEED = 470L;

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
    }

    public void testRunningMaximumOfTheFigures() {
        Random rnd = new Random(SEED);
        for (int run = 0; run < 200; run++) {
            AtomicLong reported = new AtomicLong();
            long model = 0;
            long total = rnd.nextInt(1 << 20);
            long self = 0;
            for (int call = 0; call < 100; call++) {
                total += rnd.nextInt(1 << 16) - (rnd.nextInt(4) == 0 ? rnd.nextInt(1 << 15) : 0);
                self += rnd.nextInt(1 << 15);
                long heapUsed = rnd.nextInt(1 << 21);
                long candidate = Math.max(Math.max(0, total - self), heapUsed);
                long previous = model;
                model = Math.max(model, candidate);
                long got = RuntimeIntrinsics.totalAlloc(reported, total, self, heapUsed);
                String what = "seed " + SEED + " run " + run + " call " + call + ": total " + total + " self " + self
                        + " heap " + heapUsed + " -> " + got;
                check(got == model, what + ", want " + model);
                check(got >= previous && got >= heapUsed && got >= 0, what + ": fell or below the heap");
                check(reported.get() == got, what + ": state not updated");
            }
        }
    }

    /** Figures that only rise are reported as they are: the clamp never inflates them. */
    public void testRisingFiguresPassThrough() {
        AtomicLong reported = new AtomicLong();
        for (long t = 1000; t < 100_000; t += 1000) {
            long got = RuntimeIntrinsics.totalAlloc(reported, t, 500, 100);
            check(got == t - 500, "total " + t + " -> " + got);
        }
    }
}

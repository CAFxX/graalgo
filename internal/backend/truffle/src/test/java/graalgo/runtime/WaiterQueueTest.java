package graalgo.runtime;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** {@link WaiterQueue} over random operation sequences against an {@link ArrayDeque}. */
public final class WaiterQueueTest {
    private static final long SEED = 0x3a17L;

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("seed " + SEED + ": " + what);
        }
    }

    public void testBehavesAsADeque() {
        Random r = new Random(SEED);
        for (int round = 0; round < 2_000; round++) {
            WaiterQueue q = new WaiterQueue();
            ArrayDeque<GoChan.ChanWaiter> model = new ArrayDeque<>();
            List<GoChan.ChanWaiter> waiters = new ArrayList<>();
            for (int i = 1 + r.nextInt(8); i > 0; i--) {
                waiters.add(new GoChan.RecvWaiter(null));
            }
            for (int op = 0; op < 60; op++) {
                GoChan.ChanWaiter w = waiters.get(r.nextInt(waiters.size()));
                switch (r.nextInt(3)) {
                    case 0 -> {
                        if (!model.contains(w)) {
                            q.addLast(w);
                            model.addLast(w);
                        }
                    }
                    case 1 -> check(q.pollFirst() == model.pollFirst(), "round " + round + " op " + op + " poll");
                    default -> {
                        // Waiting or already gone: both are a select's cleanup.
                        q.remove(w);
                        model.remove(w);
                    }
                }
                check(q.size() == model.size(), "round " + round + " op " + op + " size " + q.size());
            }
            while (!model.isEmpty()) {
                check(q.pollFirst() == model.pollFirst(), "round " + round + " drain");
            }
            check(q.pollFirst() == null && q.size() == 0, "round " + round + " empty");
            for (GoChan.ChanWaiter w : waiters) {
                check(w.queue == null && w.prev == null && w.next == null, "a removed waiter keeps a link");
            }
        }
    }

    public void testMisuseFailsLoud() {
        WaiterQueue a = new WaiterQueue();
        WaiterQueue b = new WaiterQueue();
        GoChan.ChanWaiter w = new GoChan.RecvWaiter(null);
        a.addLast(w);
        for (Runnable bad : List.<Runnable>of(() -> a.addLast(w), () -> b.addLast(w), () -> b.remove(w))) {
            try {
                bad.run();
            } catch (IllegalStateException expected) {
                continue;
            }
            check(false, "misuse accepted");
        }
        check(a.size() == 1 && b.size() == 0 && a.pollFirst() == w, "the refused calls changed nothing");
    }
}

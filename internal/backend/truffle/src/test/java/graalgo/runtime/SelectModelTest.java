package graalgo.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import graalgo.sched.SchedulerCore;

/**
 * {@code select} over random channel states against gc's rule ({@code selectgo}'s first pass):
 * the cases are visited in a uniformly random order and the first that is ready decides — a
 * receive with data or on a closed channel, a send with room, and a send on a closed channel,
 * which panics however many other cases are ready (BUG-0200). So the possible outcomes of a
 * configuration are exactly its ready cases (the default when there is none), and each of them
 * must show up.
 */
public final class SelectModelTest {

    private static final long SEED = 0x5e1ec7L;
    private static final int CONFIGS = 150;
    /**
     * Selects per configuration: with at most {@link #MAX_CASES} equally likely outcomes, one of
     * them is missed by chance with probability below 6 * (5/6)^200 &lt; 1e-14.
     */
    private static final int TRIALS = 200;
    private static final int MAX_CASES = 6;
    private static final int PANIC = -1;
    private static final long ZERO = 0L;

    /** One channel's state before a select: no goroutine waits on it. */
    private record State(int capacity, int buffered, boolean closed) {
        GoChan build() {
            GoChan ch = new GoChan(capacity, ZERO);
            for (int i = 0; i < buffered; i++) {
                ch.send((long) (i + 1));
            }
            if (closed) {
                ch.close();
            }
            return ch;
        }
    }

    private record Case(int channel, boolean send) {}

    private record Config(List<State> channels, List<Case> cases, int defaultAt) {
        /** gc's possible outcomes: case indexes as the select numbers them, or {@link #PANIC}. */
        Set<Integer> outcomes() {
            Set<Integer> out = new TreeSet<>();
            for (int i = 0; i < cases.size(); i++) {
                Case c = cases.get(i);
                State s = channels.get(c.channel());
                boolean ready = s.closed() || (c.send() ? s.buffered() < s.capacity() : s.buffered() > 0);
                if (ready) {
                    out.add(c.send() && s.closed() ? PANIC : index(i));
                }
            }
            if (out.isEmpty()) {
                out.add(defaultAt);
            }
            return out;
        }

        int index(int i) {
            return i >= defaultAt ? i + 1 : i;
        }
    }

    private static Config randomConfig(Random r) {
        List<State> channels = new ArrayList<>();
        for (int i = 1 + r.nextInt(4); i > 0; i--) {
            int capacity = r.nextInt(3);
            channels.add(new State(capacity, r.nextInt(capacity + 1), r.nextInt(3) == 0));
        }
        List<Case> cases = new ArrayList<>();
        for (int i = 1 + r.nextInt(MAX_CASES - 1); i > 0; i--) {
            cases.add(new Case(r.nextInt(channels.size()), r.nextBoolean()));
        }
        // Always a default: nothing here ever wakes a parked select.
        return new Config(channels, cases, r.nextInt(cases.size() + 1));
    }

    /** One select over fresh channels; checks the chosen case's effect and returns the outcome. */
    private static int runOnce(Config config) {
        GoChan[] chans = config.channels().stream().map(State::build).toArray(GoChan[]::new);
        List<ChanOps.SelectCase> cases = new ArrayList<>();
        for (Case c : config.cases()) {
            cases.add(new ChanOps.SelectCase(chans[c.channel()], c.send(), c.send() ? 99L : null));
        }
        cases.add(config.defaultAt(), new ChanOps.SelectCase(null, false, null));
        int chosen;
        try {
            chosen = ChanOps.selectGo(cases.toArray(ChanOps.SelectCase[]::new));
        } catch (PanicException p) {
            check(p.value().errorString().equals("send on closed channel"), "panic " + p.value().errorString());
            for (int i = 0; i < chans.length; i++) {
                check(chans[i].buffered() == config.channels().get(i).buffered(), "a panicking select moved data");
            }
            return PANIC;
        }
        for (int i = 0; i < config.cases().size(); i++) {
            if (config.index(i) != chosen) {
                continue;
            }
            Case c = config.cases().get(i);
            State s = config.channels().get(c.channel());
            if (c.send()) {
                check(chans[c.channel()].buffered() == s.buffered() + 1, "the send did not buffer");
            } else if (s.buffered() > 0) {
                check(ChanOps.selectRecvOk() && Long.valueOf(1L).equals(ChanOps.selectRecvValue()),
                        "received " + ChanOps.selectRecvValue());
            } else {
                check(!ChanOps.selectRecvOk() && Long.valueOf(ZERO).equals(ChanOps.selectRecvValue()),
                        "closed receive got " + ChanOps.selectRecvValue());
            }
        }
        return chosen;
    }

    private static void check(boolean c, String msg) {
        if (!c) {
            throw new AssertionError(msg);
        }
    }

    public void testOutcomesAreThoseOfGc() throws Exception {
        SchedulerCore sched = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS);
        sched.start();
        SchedulerCore prev = SchedulerCore.install(sched);
        try {
            CompletableFuture<Void> done = new CompletableFuture<>();
            sched.spawn(() -> {
                try {
                    Random r = new Random(SEED);
                    for (int n = 0; n < CONFIGS; n++) {
                        Config config = randomConfig(r);
                        Set<Integer> seen = new TreeSet<>();
                        for (int t = 0; t < TRIALS; t++) {
                            seen.add(runOnce(config));
                        }
                        check(seen.equals(config.outcomes()), "seed " + SEED + " config " + n + " " + config
                                + ": outcomes " + seen + ", gc's " + config.outcomes() + " (-1: panic)");
                    }
                    done.complete(null);
                } catch (Throwable t) {
                    done.completeExceptionally(t);
                }
            });
            done.get(60, TimeUnit.SECONDS);
        } finally {
            SchedulerCore.install(prev);
            check(sched.terminate(10_000).isEmpty(), "carriers stopped");
        }
    }
}

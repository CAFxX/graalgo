package graalgo.interop;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * The open guests of one run (ADR-0026 §6): bounded by {@code go.MaxGuestContexts}, and closed
 * by the run's end — a program's {@code eval} that ends takes a fresh run in the same Go context,
 * and Truffle cannot interrupt an inner context on its own.
 */
public final class Guests {
    private final List<Guest> open = new ArrayList<>();
    private boolean ended;

    /** Registers {@code g}; a failure when the run ended or {@code max} guests are open. */
    synchronized Foreign.Failure add(Guest g, int max) {
        if (ended) {
            return Foreign.Failure.refused(Foreign.CLOSED, "the Go program's run ended");
        }
        if (open.size() >= max) {
            return Foreign.Failure.refused(Foreign.LIMIT, max + " guests open (go.MaxGuestContexts)");
        }
        open.add(g);
        return null;
    }

    synchronized void remove(Guest g) {
        open.remove(g);
    }

    /** The open guests (tests). */
    public synchronized int size() {
        return open.size();
    }

    /**
     * The run ends: every open guest takes no call any more and is closed, on a thread outside the
     * context (closing waits for the goroutines inside to leave, which the run's teardown makes
     * them do). Completes when all are closed; idempotent.
     */
    public CompletableFuture<Void> endRun() {
        List<Guest> all;
        synchronized (this) {
            ended = true;
            all = List.copyOf(open);
            open.clear();
        }
        List<Guest> toClose = new ArrayList<>();
        for (Guest g : all) {
            if (g.endRun()) {
                toClose.add(g);
            }
        }
        CompletableFuture<Void> done = new CompletableFuture<>();
        if (toClose.isEmpty()) {
            done.complete(null);
            return done;
        }
        Thread.ofPlatform().daemon().name("graalgo-guest-close").start(() -> {
            try {
                for (Guest g : toClose) {
                    g.cancelForRunEnd();
                }
                done.complete(null);
            } catch (RuntimeException | Error e) {
                done.completeExceptionally(e); // the teardown reports it
            }
        });
        return done;
    }
}

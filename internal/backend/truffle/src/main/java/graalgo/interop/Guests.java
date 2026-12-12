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
    /** The run's end's close of the guests: set once, by the first {@link #endRun}; guarded by this. */
    private CompletableFuture<Void> ended;

    /** Registers {@code g}; a failure when the run ended or {@code max} guests are open. */
    synchronized Foreign.Failure add(Guest g, int max) {
        if (ended != null) {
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

    /**
     * The open guest whose inner context the calling thread is entered in, or null: on a thread
     * that runs no goroutine — one a guest created ({@code AllowThreads}) — the guest that hands
     * values to Go there (ADR-0026 §3). At most {@code go.MaxGuestContexts} are scanned.
     */
    synchronized Guest entered() {
        for (Guest g : open) {
            if (g.enteredHere()) {
                return g;
            }
        }
        return null;
    }

    /**
     * Whether the calling thread is inside a guest other than {@code except} (null: any) that is
     * exiting (row 2c) or closed.
     */
    synchronized boolean exitingHere(Guest except) {
        for (Guest g : open) {
            if (g != except && g.exitingHere()) {
                return true;
            }
        }
        return false;
    }

    /** The open guests (tests). */
    public synchronized int size() {
        return open.size();
    }

    /**
     * The run ends: every open guest takes no call any more and is closed, on a thread outside the
     * context (closing waits for the goroutines inside to leave, which the run's teardown makes
     * them do). Completes when all are closed; every later call returns the first call's future,
     * which the teardown awaits however many times the run's end is signalled.
     */
    public CompletableFuture<Void> endRun() {
        List<Guest> all;
        CompletableFuture<Void> done;
        synchronized (this) {
            if (ended != null) {
                return ended;
            }
            done = new CompletableFuture<>();
            ended = done;
            all = List.copyOf(open);
            open.clear();
        }
        List<Guest> toClose = new ArrayList<>();
        for (Guest g : all) {
            if (g.endRun()) {
                toClose.add(g);
            }
        }
        if (toClose.isEmpty()) {
            done.complete(null);
            return done;
        }
        Thread.ofPlatform().daemon().name("graalgo-guest-close").start(() -> {
            Throwable failed = null;
            for (Guest g : toClose) {
                try {
                    g.cancelForRunEnd();
                } catch (RuntimeException | Error e) {
                    if (failed == null) {
                        failed = e;
                    } else {
                        failed.addSuppressed(e);
                    }
                }
            }
            if (failed == null) {
                done.complete(null);
            } else {
                done.completeExceptionally(failed); // the teardown reports it, after closing the others
            }
        });
        return done;
    }
}

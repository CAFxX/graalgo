package graalgo.interop;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;

/**
 * {@link GuestLock}, the owner lock and close protocol of a guest (ADR-0026 §4 D4, §6), against
 * a simulation of the goroutines that use it: random interleavings (printed seed,
 * {@code -Dgraalgo.test.seed} replays one) of brackets into the guest, callbacks out of it and back,
 * nested brackets from callbacks, closes, the guest's own exit and the run's end. Every step checks
 * the protocol's invariants, every run ends with everyone unwound and no party left parked:
 *
 * <ul>
 *   <li>one owner at a time, its brackets counted; others get the lock first in, first out;
 *   <li>nothing enters a guest that is not open; everything parked goes once it is closed;
 *   <li>a cancellation is decided only while no Go frames are nested inside (the owner one
 *       bracket deep, in the guest's frames), and the closer goes ahead exactly when that holds;
 *   <li>a waiter is woken exactly once (a park never returns spuriously, nor twice).
 * </ul>
 */
public final class GuestLockTest {
    private static final int PARTIES = 4;

    /** What a simulated goroutine is doing. */
    private static final class Party {
        final int id;
        /** Its brackets into the guest, innermost last; each in guest frames or in a callback. */
        final List<Boolean> inCallback = new ArrayList<>();
        /** Its bracket levels, parallel to {@link #inCallback} (other brackets may sit in between). */
        final List<Integer> levels = new ArrayList<>();
        GuestLock.Waiter lockWait;
        int lockLevel;
        GuestLock.Waiter closeWait;
        /** It decided to close (CLOSE_NOW, or woken to): it closes at its next step. */
        boolean closing;
        /** It was cancelled out of the guest and waits for the close (release's answer). */
        boolean awaitingClosed;

        Party(int id) {
            this.id = id;
        }

        boolean parked() {
            return lockWait != null || closeWait != null || awaitingClosed;
        }

        @Override
        public String toString() {
            return "P" + id;
        }
    }

    /** How often each outcome occurred over a test's runs: each must occur (the walk is not vacuous). */
    private static final java.util.Map<String, Integer> SEEN = new java.util.TreeMap<>();

    private static void saw(String outcome) {
        SEEN.merge(outcome, 1, Integer::sum);
    }

    private final Random rnd;
    private final long seed;
    private final GuestLock lock = new GuestLock();
    private final Party[] parties = new Party[PARTIES];
    /** Lock waiters in the order they queued: the order they must get the lock in. */
    private final ArrayDeque<Party> queue = new ArrayDeque<>();
    /** Every waiter ever woken: a second wake of one is a protocol bug. */
    private final Set<GuestLock.Waiter> woken = new HashSet<>();
    private int steps;

    private GuestLockTest(long seed) {
        this.seed = seed;
        this.rnd = new Random(seed);
        for (int i = 0; i < PARTIES; i++) {
            parties[i] = new Party(i);
        }
    }

    private void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("guest lock: " + what + " (seed " + seed + ", step " + steps + ")");
        }
    }

    /** A party handed the lock that has not returned from its park yet: it owns the guest. */
    private static boolean handedOver(Party p) {
        return p.lockWait != null && p.lockWait.granted;
    }

    /**
     * Whether {@code o}, the owner, runs no Go code nested inside the guest: one bracket deep in
     * the guest's frames, or handed the lock and about to enter at its outermost level.
     */
    private static boolean atOuterFrames(Party o) {
        return (o.levels.size() == 1 && !o.inCallback.get(0)) || (o.levels.isEmpty() && handedOver(o));
    }

    private Party owner() {
        Party o = null;
        for (Party p : parties) {
            if (!p.levels.isEmpty() || handedOver(p)) {
                check(o == null, "two parties hold brackets: " + o + " and " + p);
                o = p;
            }
        }
        check(lock.owner() == o, "the lock's owner " + lock.owner() + " is not the party with brackets " + o);
        return o;
    }

    /**
     * Waiters woken whose parties have not resumed yet. A real wake (an unpark) and the woken
     * goroutine's return from its park are apart in time: other steps — closes, exits, the run's
     * end, releases — run in between, so a party resumes at a later random step of its own.
     */
    private final List<GuestLock.Waiter> pending = new ArrayList<>();

    /** Applies a step's wake list: each waiter exactly once; each resumes later ({@link #resume}). */
    private void wake(List<GuestLock.Waiter> wake) {
        for (GuestLock.Waiter w : wake) {
            check(woken.add(w), "a waiter of " + w.party + " woken twice");
            check(w.woken, "a waiter in the wake list is not marked woken");
            pending.add(w);
        }
    }

    /** The woken party of {@code p}'s waiter returns from its park, or null if it has none pending. */
    private GuestLock.Waiter pendingOf(Party p) {
        for (GuestLock.Waiter w : pending) {
            if (w.party == p) {
                return w;
            }
        }
        return null;
    }

    /** {@code w}'s party returns from its park and acts on what the protocol says. */
    private void resume(GuestLock.Waiter w) {
        pending.remove(w);
        {
            Party p = (Party) w.party;
            if (p.lockWait == w) {
                p.lockWait = null;
                boolean owned = lock.acquired(w, more());
                if (owned) {
                    saw("handoff");
                    check(queue.peekFirst() == p, p + " got the lock out of turn (queue " + queue + ")");
                    queue.pollFirst();
                    p.levels.add(p.lockLevel);
                    p.inCallback.add(false);
                } else {
                    if (w.granted) {
                        saw("handoff to a guest closed meanwhile given back");
                    }
                    queue.remove(p);
                    check(lock.state() != GuestLock.OPEN, p + " woken without the lock while the guest is open");
                }
            } else if (p.closeWait == w) {
                p.closeWait = null;
                p.closing = lock.mayClose(w);
                check(!p.closing || lock.state() == GuestLock.CLOSING, p + " closes a guest that is not closing");
                if (!p.closing && lock.state() == GuestLock.CLOSED) {
                    saw("close woken after another closed it");
                }
            } else {
                check(false, "a wake of " + p + ", which does not wait on it");
            }
        }
        drainMore();
    }

    private final List<GuestLock.Waiter> extra = new ArrayList<>();

    /** A wake list for a call made while applying another (acquired's release of a closed handoff). */
    private List<GuestLock.Waiter> more() {
        return extra;
    }

    private void drainMore() {
        if (!extra.isEmpty()) {
            List<GuestLock.Waiter> w = new ArrayList<>(extra);
            extra.clear();
            wake(w);
        }
    }

    private List<GuestLock.Waiter> list() {
        return new ArrayList<>();
    }

    /** One random step of a random party that can act. */
    private void step() {
        steps++;
        if (lock.state() != GuestLock.CLOSED && rnd.nextInt(60) == 0) {
            end(rnd.nextBoolean()); // the guest's exit or the run's end, whatever the parties are doing
            return;
        }
        Party p = parties[rnd.nextInt(PARTIES)];
        if (p.lockWait != null || p.closeWait != null) {
            GuestLock.Waiter w = pendingOf(p);
            if (w != null && rnd.nextBoolean()) {
                resume(w); // woken earlier: it returns from its park now
            }
            return; // parked: only a wake moves it
        }
        if (p.awaitingClosed) {
            if (lock.state() == GuestLock.CLOSED) {
                p.awaitingClosed = false;
            }
            return;
        }
        if (p.closing) {
            closeNow(p);
            return;
        }
        int r = rnd.nextInt(100);
        if (p.levels.isEmpty()) {
            if (r < 70) {
                enter(p, 1 + rnd.nextInt(3)); // its first bracket into the guest, maybe inside others' callbacks
            } else if (r < 95) {
                close(p);
            } else if (rnd.nextInt(4) == 0) {
                end(rnd.nextBoolean());
            }
            return;
        }
        int top = p.levels.size() - 1;
        int level = p.levels.get(top);
        if (!p.inCallback.get(top)) {
            if (r < 45) {
                List<GuestLock.Waiter> w = list();
                boolean allowed;
                boolean cancelBefore = lock.cancelIssued();
                allowed = lock.leaveForCallback(p, level);
                check(allowed == (lock.state() == GuestLock.OPEN), "a callback " + (allowed ? "let in" : "refused")
                        + " in state " + lock.state());
                check(!cancelBefore || !allowed, "a callback let in after the cancellation was decided");
                if (allowed) {
                    p.inCallback.set(top, true);
                } else {
                    saw("callback refused");
                }
                wake(w);
            } else {
                exitBracket(p);
            }
            return;
        }
        if (r < 40) {
            List<GuestLock.Waiter> w = list();
            lock.returnFromCallback(p, level, w);
            p.inCallback.set(top, false);
            if (!w.isEmpty()) {
                saw("cancel on the callback's return");
            }
            if (lock.cancelIssued() && lock.state() == GuestLock.CLOSING) {
                check(p.levels.size() == 1, "a cancellation decided with " + p.levels.size() + " brackets nested");
            }
            wake(w);
        } else if (r < 70) {
            enter(p, level + 1 + rnd.nextInt(2)); // a nested bracket from the callback
        } else if (r < 85) {
            close(p);
        } else {
            exitBracket(p); // never in a callback: invalid; pick the callback's return instead
        }
    }

    private void enter(Party p, int level) {
        if (!p.levels.isEmpty() && !p.inCallback.get(p.levels.size() - 1)) {
            return;
        }
        boolean open = lock.state() == GuestLock.OPEN;
        Party before = owner();
        Object r = lock.acquire(p, level);
        if (r == GuestLock.ACQUIRED) {
            check(open, "acquired a guest that is not open");
            check(!p.levels.isEmpty() || (before == null && queue.isEmpty()), p + " overtook " + before + " or the queue " + queue);
            p.levels.add(level);
            p.inCallback.add(false);
        } else if (r == GuestLock.REFUSED) {
            saw("refused at entry");
            check(!open, "refused while open");
        } else {
            check(open && p.levels.isEmpty(), "a wait while " + (open ? "re-entering" : "not open"));
            saw("lock wait");
            p.lockWait = (GuestLock.Waiter) r;
            p.lockLevel = level;
            queue.addLast(p);
        }
        owner();
    }

    private void exitBracket(Party p) {
        int top = p.levels.size() - 1;
        if (p.inCallback.get(top)) {
            return;
        }
        p.levels.remove(top);
        p.inCallback.remove(top);
        List<GuestLock.Waiter> w = list();
        boolean mustWait = lock.release(p, w);
        check(!mustWait || p.levels.isEmpty(), "a nested bracket told to wait for the close");
        if (mustWait) {
            saw("cancelled owner waits");
            p.awaitingClosed = true;
        }
        wake(w);
        owner();
    }

    private void close(Party p) {
        GuestLock.Waiter me = new GuestLock.Waiter(p, 0);
        int stateBefore = lock.state();
        boolean wasOwner = lock.owner() == p;
        Party owner = owner();
        boolean ownerAtOuterFrames = owner != null && atOuterFrames(owner);
        List<GuestLock.Waiter> w = list();
        int d = lock.close(me, w);
        switch (d) {
            case GuestLock.BUSY -> saw("busy");
            default -> {
            }
        }
        switch (d) {
            case GuestLock.BUSY -> check(wasOwner && stateBefore != GuestLock.CLOSED, "BUSY for a non-owner");
            case GuestLock.ALREADY_CLOSED -> check(stateBefore == GuestLock.CLOSED, "ALREADY_CLOSED while not closed");
            case GuestLock.CLOSE_NOW -> {
                check(stateBefore == GuestLock.OPEN, "CLOSE_NOW of a guest already closing");
                check(owner == null || ownerAtOuterFrames, "CLOSE_NOW with Go frames nested inside");
                check(lock.cancelIssued() == (owner != null), "a cancellation decided " + (owner != null ? "not " : "")
                        + "with an owner inside");
                p.closing = true;
                saw(owner == null ? "close idle" : "close cancels the owner");
            }
            default -> {
                check(!wasOwner, "the owner waits on itself");
                check(stateBefore != GuestLock.OPEN || (owner != null && !ownerAtOuterFrames),
                        "WAIT though the guest could close now");
                p.closeWait = me;
                saw(stateBefore == GuestLock.OPEN ? "close waits for Go frames" : "close waits for another close");
            }
        }
        wake(w); // the lock waiters, flushed when the guest started closing
        check(lock.state() == GuestLock.OPEN || queue.stream().allMatch(q -> q.lockWait.woken),
                "lock waiters left unwoken on a closing guest: " + queue);
    }

    /** The closer's close: the owner, cancelled if inside, leaves its one bracket; then closed. */
    private void closeNow(Party p) {
        p.closing = false;
        Party owner = owner();
        if (owner != null && lock.state() == GuestLock.CLOSING) {
            check(atOuterFrames(owner), "a cancellation reaches Go frames of " + owner);
            check(lock.cancelIssued(), "the closer cancels without having decided to");
            if (!owner.levels.isEmpty()) {
                exitBracket(owner); // Truffle's cancellation unwinds its guest frames to its bracket
                check(owner.awaitingClosed || lock.state() == GuestLock.CLOSED, "the cancelled owner returns before the close");
            } else {
                saw("close cancels an owner handed the lock"); // it finds the guest closed when it resumes
            }
        }
        if (lock.state() != GuestLock.CLOSED) {
            List<GuestLock.Waiter> w = list();
            lock.closed(w);
            wake(w);
        }
    }

    /** The guest's own exit ({@code exited}) or the run's end ({@code closed}) closes it from outside. */
    private void end(boolean exit) {
        List<GuestLock.Waiter> w = list();
        saw(exit ? "exit" : "run end");
        if (exit) {
            Party owner = owner();
            saw(owner == null ? "exit with nobody inside" : atOuterFrames(owner) ? "exit with the owner in the guest's frames"
                    : "exit with Go frames nested");
            lock.exited(7, w);
            check(lock.exitStatus() == 7, "the exit status");
        } else {
            lock.closed(w);
        }
        wake(w);
        check(lock.state() == GuestLock.CLOSED, "not closed after the end");
    }

    /** Everyone unwinds: callbacks return, brackets end, closers close; nobody may stay parked. */
    private void drain() {
        for (int round = 0; round < 100; round++) {
            boolean moved = !pending.isEmpty();
            while (!pending.isEmpty()) {
                resume(pending.get(rnd.nextInt(pending.size())));
            }
            for (Party p : parties) {
                if (p.closing) {
                    closeNow(p);
                    moved = true;
                } else if (p.awaitingClosed && lock.state() == GuestLock.CLOSED) {
                    p.awaitingClosed = false;
                    moved = true;
                } else if (!p.parked() && !p.levels.isEmpty()) {
                    int top = p.levels.size() - 1;
                    if (p.inCallback.get(top)) {
                        List<GuestLock.Waiter> w = list();
                        lock.returnFromCallback(p, p.levels.get(top), w);
                        p.inCallback.set(top, false);
                        wake(w);
                    } else {
                        exitBracket(p);
                    }
                    moved = true;
                }
            }
            if (!moved) {
                break;
            }
        }
        for (Party p : parties) {
            check(!p.parked() && p.levels.isEmpty() && !p.closing, p + " stuck: lock " + p.lockWait + " close " + p.closeWait
                    + " awaiting " + p.awaitingClosed + " levels " + p.levels);
        }
        check(lock.owner() == null || lock.state() != GuestLock.OPEN, "an owner after everyone left");
    }

    private void run(int n) {
        for (int i = 0; i < n; i++) {
            step();
        }
        drain();
    }

    /** Random interleavings: 2000 runs of up to 200 steps each. */
    public void testRandomInterleavingsKeepTheProtocol() {
        long base = Long.getLong("graalgo.test.seed", System.nanoTime());
        for (int i = 0; i < 2000; i++) {
            new GuestLockTest(base + i).run(1 + new Random(base + i).nextInt(200));
        }
        System.err.println("GuestLockTest: 2000 runs, seeds " + base + "..+1999: " + SEEN);
        for (String outcome : new String[] {"handoff", "refused at entry", "lock wait", "callback refused",
                "cancel on the callback's return", "busy", "close idle", "close cancels the owner",
                "close waits for Go frames", "close waits for another close", "cancelled owner waits", "exit", "run end",
                "close cancels an owner handed the lock", "close woken after another closed it",
                "exit with nobody inside", "exit with the owner in the guest's frames", "exit with Go frames nested",
                "handoff to a guest closed meanwhile given back"}) {
            if (!SEEN.containsKey(outcome)) {
                throw new AssertionError("guest lock: the walk never reached '" + outcome + "' (seed " + base + "): " + SEEN);
            }
        }
    }

    /** The cases the random walk reaches rarely, spelled out. */
    public void testCloseWaitsForTheCallbackThenCancels() {
        GuestLock l = new GuestLock();
        Object owner = "owner";
        check(l, l.acquire(owner, 1) == GuestLock.ACQUIRED, "first acquire");
        check(l, l.leaveForCallback(owner, 1), "a callback while open");
        check(l, l.acquire(owner, 2) == GuestLock.ACQUIRED, "re-entry from the callback");
        GuestLock.Waiter closer = new GuestLock.Waiter("closer", 0);
        List<GuestLock.Waiter> w = new ArrayList<>();
        check(l, l.close(closer, w) == GuestLock.WAIT, "close with Go frames inside waits");
        check(l, l.acquire(owner, 3) == GuestLock.REFUSED, "row 2a: no entry once closing");
        check(l, !l.release(owner, w) && w.isEmpty(), "the nested bracket's end neither waits nor wakes");
        l.returnFromCallback(owner, 1, w);
        check(l, w.size() == 1 && w.get(0) == closer && l.cancelIssued(), "back in the guest's frames: the closer goes");
        check(l, l.mayClose(closer), "the closer closes");
        check(l, l.release(owner, new ArrayList<>()), "the cancelled owner waits for the close");
        l.closed(new ArrayList<>());
        check(l, l.state() == GuestLock.CLOSED, "closed");
        GuestLock.Waiter late = new GuestLock.Waiter("late", 0);
        check(l, l.close(late, new ArrayList<>()) == GuestLock.ALREADY_CLOSED, "a close after the close");
    }

    public void testAHandoffToAGuestClosedMeanwhileIsGivenBack() {
        GuestLock l = new GuestLock();
        check(l, l.acquire("a", 1) == GuestLock.ACQUIRED, "a owns");
        GuestLock.Waiter b = (GuestLock.Waiter) l.acquire("b", 1);
        List<GuestLock.Waiter> w = new ArrayList<>();
        l.release("a", w);
        check(l, w.size() == 1 && b.granted && l.owner() == "b", "handed to b");
        l.closed(new ArrayList<>()); // the run ends before b runs
        List<GuestLock.Waiter> w2 = new ArrayList<>();
        check(l, !l.acquired(b, w2) && l.owner() == null, "b finds it closed and lets go");
    }

    /** An owner whose bracket ends from a callback (Go frames unwound through it) lets the waiting closer go. */
    public void testAnOwnerUnwoundFromACallbackLetsTheCloserGo() {
        GuestLock l = new GuestLock();
        check(l, l.acquire("owner", 1) == GuestLock.ACQUIRED, "acquire");
        check(l, l.leaveForCallback("owner", 1), "a callback");
        GuestLock.Waiter closer = new GuestLock.Waiter("closer", 0);
        List<GuestLock.Waiter> w = new ArrayList<>();
        check(l, l.close(closer, w) == GuestLock.WAIT && w.isEmpty(), "close with Go frames inside waits");
        check(l, !l.release("owner", w), "an uncancelled owner does not wait");
        check(l, w.size() == 1 && w.get(0) == closer && l.mayClose(closer), "nobody inside: the closer goes");
    }

    /**
     * The run's registry: at most {@code max} guests open; the run's end takes every guest's
     * close once (one future however often it is signalled) and refuses guests after it.
     */
    public void testTheRegistryBoundsGuestsAndEndsWithTheRun() {
        Guests r = new Guests();
        Guest a = new Guest(List.of("x"), r, null);
        Guest b = new Guest(List.of("x"), r, null);
        check(r.add(a, 1) == null, "the registry's first guest");
        Foreign.Failure f = r.add(b, 1);
        check(f != null && f.kind() == Foreign.LIMIT, "past the limit: " + f);
        check(r.entered() == null && !r.exitingHere(null), "no guest is entered here before its context exists");
        java.util.concurrent.CompletableFuture<Void> end = r.endRun();
        check(end.isDone() && !end.isCompletedExceptionally(), "nothing to close: done at once");
        check(r.endRun() == end, "the run's end is one future");
        f = r.add(b, 1);
        check(f != null && f.kind() == Foreign.CLOSED, "a guest after the run's end: " + f);
    }

    public void testMisuseFailsFast() {
        GuestLock l = new GuestLock();
        expectIllegalState(() -> l.release("nobody", new ArrayList<>()), "a release without the lock");
        expectIllegalState(() -> l.leaveForCallback("nobody", 1), "a callback without the lock");
        expectIllegalState(() -> l.returnFromCallback("nobody", 1, new ArrayList<>()), "a return without the lock");
        GuestLock.Waiter w = new GuestLock.Waiter("x", 0);
        expectIllegalState(() -> l.acquired(w, new ArrayList<>()), "an unwoken lock waiter");
        expectIllegalState(() -> l.mayClose(w), "an unwoken closer");
    }

    private static void expectIllegalState(Runnable r, String what) {
        try {
            r.run();
        } catch (IllegalStateException expected) {
            return;
        }
        throw new AssertionError("guest lock: " + what + " did not fail");
    }

    private static void check(GuestLock l, boolean ok, String what) {
        if (!ok) {
            throw new AssertionError("guest lock: " + what + " (state " + l.state() + ", owner " + l.owner() + ")");
        }
    }

    public GuestLockTest() {
        this(0);
    }
}

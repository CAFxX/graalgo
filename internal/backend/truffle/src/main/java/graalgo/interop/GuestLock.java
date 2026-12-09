package graalgo.interop;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * The owner lock and the close protocol of one guest (ADR-0026 §4 D4, §6), as pure decisions: a
 * {@link Guest} calls these under its leaf lock (this object's monitor) and does the parking,
 * the waking and Truffle's close itself, so the protocol is tested against a reference model
 * without Go or Truffle ({@code GuestLockTest}).
 *
 * <p>A party (a goroutine) owns the guest from its outermost bracket's entry to that bracket's
 * end, re-entering it freely meanwhile (its callbacks' brackets into the same guest), and
 * others queue first in, first out. The state goes {@code OPEN → CLOSING → CLOSED}: no
 * acquisition succeeds once it is not open. A close may cancel the guest only while no Go frames
 * are nested inside it — the owner is absent, or one bracket deep and in the guest's frames
 * ({@link #inFrames}): Truffle's cancellation fires at the owner's next safepoint wherever it is,
 * Go code included (InnerContextContractTest). Otherwise the closer waits, and the owner's return
 * from its callback to that outermost level, or the end of its bracket, signals it.
 */
final class GuestLock {
    static final int OPEN = 0;
    static final int CLOSING = 1;
    static final int CLOSED = 2;

    /** A party waiting for the lock, to close, or for the close. */
    static final class Waiter {
        final Object party;
        /** The bracket level the waiter will enter at (lock waiters). */
        final int level;
        /** It owns the lock now (a lock waiter's handoff). */
        boolean granted;
        /** It was woken (it parks once; a park never returns spuriously). */
        boolean woken;

        Waiter(Object party, int level) {
            this.party = party;
            this.level = level;
        }
    }

    /** {@link #acquire}: the party owns the lock now (first or re-entered). */
    static final Object ACQUIRED = new Object();
    /** {@link #acquire}: the guest is not open. */
    static final Object REFUSED = new Object();

    /** {@link #close}'s decisions. */
    static final int BUSY = 0;
    static final int ALREADY_CLOSED = 1;
    static final int CLOSE_NOW = 2;
    static final int WAIT = 3;

    private int state = OPEN;
    private Object owner;
    /** The owner's brackets into the guest that have not ended. */
    private int holds;
    /** The bracket level of the owner's outermost bracket into the guest. */
    private int outerLevel;
    /** The owner runs no Go code inside the guest: it is in its outermost bracket's foreign part. */
    private boolean inFrames;
    /** The close was decided with the owner inside: Truffle's cancellation reaches it. */
    private boolean cancelIssued;
    private final ArrayDeque<Waiter> lockWaiters = new ArrayDeque<>();
    /** The close that closes the guest; it waits for its moment while Go frames are nested inside. */
    private Waiter closer;
    /** Other closes, waiting for {@link #CLOSED}. */
    private final List<Waiter> closeWaiters = new ArrayList<>();
    /** The guest's own exit status, or -1. */
    private int exitStatus = -1;

    int state() {
        return state;
    }

    int exitStatus() {
        return exitStatus;
    }

    Object owner() {
        return owner;
    }

    boolean cancelIssued() {
        return cancelIssued;
    }

    /** Whether {@code level} is the outermost bracket of {@code party}, the owner, into the guest. */
    boolean isOutermost(Object party, int level) {
        return owner == party && level == outerLevel;
    }

    /**
     * {@code party} wants the lock for a bracket at {@code level}: {@link #ACQUIRED}, {@link #REFUSED}
     * (row 2a: the guest is not open, re-entry included), or the {@link Waiter} to park on.
     */
    Object acquire(Object party, int level) {
        if (state != OPEN) {
            return REFUSED;
        }
        if (owner == party) {
            holds++;
            return ACQUIRED;
        }
        if (owner == null) {
            own(party, level);
            return ACQUIRED;
        }
        Waiter w = new Waiter(party, level);
        lockWaiters.add(w);
        return w;
    }

    /** After {@code w}'s park: whether its party owns the lock (else the guest closed meanwhile). */
    boolean acquired(Waiter w, List<Waiter> wake) {
        check(w.woken, "a lock waiter returned unwoken");
        if (!w.granted) {
            return false;
        }
        if (state != OPEN) {
            release(w.party, wake); // handed over, then closed before it could enter
            return false;
        }
        return true;
    }

    private void own(Object party, int level) {
        owner = party;
        holds = 1;
        outerLevel = level;
        inFrames = true;
    }

    /**
     * The owner's bracket ended. Returns whether it must wait for {@link #CLOSED} before it runs
     * Go code: a cancellation was issued while it was inside.
     */
    boolean release(Object party, List<Waiter> wake) {
        check(owner == party && holds > 0, "a release by a party that does not own the guest");
        if (--holds > 0) {
            return false;
        }
        owner = null;
        inFrames = false;
        boolean mustWait = cancelIssued && state != CLOSED;
        if (state == OPEN) {
            Waiter next = lockWaiters.poll();
            if (next != null) {
                own(next.party, next.level);
                next.granted = true;
                wakeUp(next, wake);
            }
        } else if (closer != null && !closer.woken) {
            wakeUp(closer, wake); // nobody inside now: the close goes ahead
        }
        return mustWait;
    }

    /**
     * A callback into Go from the guest's frames at {@code level} begins. False refuses it (the
     * guest is closing: no Go code may run where a cancellation can reach it).
     */
    boolean leaveForCallback(Object party, int level) {
        check(owner == party, "a callback from a guest its goroutine does not own");
        if (state != OPEN) {
            return false;
        }
        if (level == outerLevel) {
            inFrames = false;
        }
        return true;
    }

    /** The callback that {@link #leaveForCallback} let in returns to the guest's frames. */
    void returnFromCallback(Object party, int level, List<Waiter> wake) {
        check(owner == party, "a callback returns to a guest its goroutine does not own");
        if (level != outerLevel) {
            return;
        }
        inFrames = true;
        if (state == CLOSING && holds == 1 && closer != null && !closer.woken) {
            cancelIssued = true;
            wakeUp(closer, wake); // the moment the waiting close needed
        }
    }

    /**
     * {@code me} closes the guest: {@link #BUSY} (it owns it: it would wait on itself),
     * {@link #ALREADY_CLOSED}, {@link #CLOSE_NOW} (it closes, cancelling the owner if one is
     * inside), or {@link #WAIT} (park, then {@link #mayClose}).
     */
    int close(Waiter me, List<Waiter> wake) {
        if (state == CLOSED) {
            return ALREADY_CLOSED;
        }
        if (owner == me.party) {
            return BUSY;
        }
        if (state == CLOSING) {
            closeWaiters.add(me);
            return WAIT;
        }
        state = CLOSING;
        for (Waiter w; (w = lockWaiters.poll()) != null; ) {
            wakeUp(w, wake); // they find it closing
        }
        closer = me;
        if (owner == null || (inFrames && holds == 1)) {
            cancelIssued = owner != null;
            me.woken = true; // it closes now and never parks: nothing wakes it
            return CLOSE_NOW;
        }
        return WAIT;
    }

    /** After {@code me}'s park in {@link #close}: whether it closes now (else the guest is closed). */
    boolean mayClose(Waiter me) {
        check(me.woken, "a close returned unwoken");
        return state != CLOSED && closer == me;
    }

    /** The guest is closed (by its closer, its own exit, its parent or the run's end): everyone waiting goes. */
    void closed(List<Waiter> wake) {
        state = CLOSED;
        for (Waiter w; (w = lockWaiters.poll()) != null; ) {
            wakeUp(w, wake);
        }
        if (closer != null && !closer.woken) {
            wakeUp(closer, wake);
        }
        for (Waiter w : closeWaiters) {
            if (!w.woken) {
                wakeUp(w, wake);
            }
        }
        closeWaiters.clear();
    }

    /** The guest exited by itself with {@code status} (row 2c). */
    void exited(int status, List<Waiter> wake) {
        exitStatus = status;
        closed(wake);
    }

    private static void wakeUp(Waiter w, List<Waiter> wake) {
        w.woken = true;
        wake.add(w);
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new IllegalStateException("graalgo/polyglot: " + what);
        }
    }
}

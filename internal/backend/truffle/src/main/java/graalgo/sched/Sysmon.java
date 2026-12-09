package graalgo.sched;

import java.util.concurrent.locks.LockSupport;

/**
 * The monitor of foreign calls (ADR-0026 §4; gc's {@code sysmon} and its {@code retake}): a
 * goroutine in a foreign call keeps its P, and the monitor takes the P away from a call that has
 * lasted {@link #RETAKE_NANOS} and hands it on, so other goroutines run meanwhile. A call that
 * ends sooner never pays a hand-off.
 *
 * <p>One per scheduler, a plain daemon thread started by the first foreign call (a program that
 * makes none has none). It runs no Go and no guest code — reads, compare-and-sets and the
 * hand-off, as the timer thread's wakes do — so it needs neither the context nor its safepoints.
 * While any P is in a foreign call it polls, every {@link #MIN_DELAY_NANOS}, doubling after
 * {@link #IDLE_POLLS} polls that retook nothing up to {@link #MAX_DELAY_NANOS} (gc's policy).
 * After {@link #QUIET_POLLS} polls at the longest delay that found no foreign call at all, it
 * sleeps until a call begins: the call's entry wakes it, which a program calling out at least
 * every few milliseconds never pays for.
 *
 * <p>Sleep protocol (no lost wake): the monitor sets {@link #sleeping}, then reads every P's
 * foreign word; an entry publishes its word, then reads {@link #sleeping}. Both sides are
 * sequentially consistent, so either the monitor sees the call or the entry sees the flag.
 */
final class Sysmon {
    /** A foreign call this long gives up its P (gc: one sysmon tick, 20 µs at least). */
    static final long RETAKE_NANOS = 20_000L;
    static final long MIN_DELAY_NANOS = 20_000L;
    static final long MAX_DELAY_NANOS = 10_000_000L;
    /** Polls that retook nothing before the delay starts to double (gc's 50). */
    static final int IDLE_POLLS = 50;
    /** Polls at the longest delay without any foreign call before the monitor sleeps. */
    static final int QUIET_POLLS = 3;

    private final SchedulerCore sched;
    private final P[] ps;
    private volatile Thread thread;
    private volatile boolean sleeping;
    private volatile boolean stopped;
    /** Tests: no thread is started, so nothing is ever retaken. */
    private volatile boolean disabled;
    /** Ps retaken so far (written by the monitor; racy reads). */
    private volatile long retakes;

    Sysmon(SchedulerCore sched, P[] ps) {
        this.sched = sched;
        this.ps = ps;
    }

    /** The delay after a poll: {@code idle} polls in a row retook nothing (gc sysmon). */
    static long nextDelay(long delay, int idle) {
        if (idle == 0) {
            return MIN_DELAY_NANOS;
        }
        if (idle > IDLE_POLLS) {
            return Math.min(2 * delay, MAX_DELAY_NANOS);
        }
        return delay;
    }

    /** A foreign call was just published: starts the monitor, or wakes it if it sleeps. */
    void noteForeign() {
        if (sleeping) {
            wake();
        } else if (thread == null && !disabled && !stopped) {
            start();
        }
    }

    private synchronized void start() {
        if (thread != null || stopped || disabled) {
            return;
        }
        Thread t = Thread.ofPlatform().daemon(true).name("graalgo-sysmon").unstarted(this::run);
        thread = t; // before it runs: a wake reads it
        try {
            t.start();
        } catch (OutOfMemoryError e) {
            // No thread to be had: foreign calls keep their Ps (correct, without the hand-off);
            // reported, and not retried on every call.
            thread = null;
            disabled = true;
            sched.reportServiceFailure("foreign-call monitor start", e);
        }
    }

    private void wake() {
        sleeping = false;
        Thread t = thread;
        if (t != null) {
            LockSupport.unpark(t);
        }
    }

    /** Stops the monitor (the scheduler's teardown); a later foreign call starts none. */
    void stop() {
        Thread t;
        synchronized (this) {
            stopped = true;
            t = thread;
        }
        if (t != null) {
            LockSupport.unpark(t);
        }
    }

    /** Tests: never start the monitor (a call is then never retaken). */
    void disableForTest() {
        disabled = true;
    }

    long retakes() {
        return retakes;
    }

    /** Whether the monitor sleeps until the next foreign call (tests). */
    boolean sleepingForTest() {
        return sleeping;
    }

    private void run() {
        long delay = MIN_DELAY_NANOS;
        int idle = 0;
        int quiet = 0;
        while (!stopped) {
            int found = 0;
            int took = 0;
            long now = System.nanoTime();
            for (P p : ps) {
                long seq = p.foreignSeq();
                if (seq == 0) {
                    continue;
                }
                found++;
                if (now - p.foreignSince() >= RETAKE_NANOS && p.claimForeign(seq)) {
                    took++;
                    retakes++;
                    sched.retaken(p);
                }
            }
            idle = took > 0 ? 0 : idle + 1;
            delay = nextDelay(delay, idle);
            quiet = found > 0 || delay < MAX_DELAY_NANOS ? 0 : quiet + 1;
            if (quiet > QUIET_POLLS) {
                sleep();
                delay = MIN_DELAY_NANOS;
                idle = 0;
                quiet = 0;
                continue;
            }
            LockSupport.parkNanos(this, delay);
        }
    }

    /** Sleeps until a foreign call begins (or the monitor stops). */
    private void sleep() {
        sleeping = true;
        if (anyForeign()) {
            sleeping = false;
            return;
        }
        while (sleeping && !stopped) {
            LockSupport.park(this);
        }
    }

    private boolean anyForeign() {
        for (P p : ps) {
            if (p.foreignSeq() != 0) {
                return true;
            }
        }
        return false;
    }
}

package graalgo.syscall;

import graalgo.jfr.ParkReason;
import graalgo.sched.GoroutineHandle;
import graalgo.sched.SchedulerCore;

/**
 * sun.misc.Signal delivery to {@code os/signal} (upstream runtime/sigqueue.go, whose contract this
 * follows): {@code signal_enable} asks for a signal to be queued, {@code signal_recv} parks the
 * receiving goroutine until one is, {@code signal_ignore}/{@code signal_disable} give the
 * default or "ignore" disposition back. The kernel's signals reach Go code through the JVM's
 * own handler mechanism ({@link Signal#handle}); the handler runs on the JVM's signal
 * dispatcher thread and only sets a bit and unparks the receiver.
 *
 * <p>The state is process-global, as the signal dispositions it follows are: one receiver (the
 * goroutine of os/signal's loop) at a time, signals 1..64 as a bit set, and a pending signal is
 * delivered once however often it arrived before the receiver took it (as gc's does). The
 * signals the JVM keeps for itself (SIGQUIT, SIGILL, SIGFPE, SIGSEGV) cannot be taken;
 * SIGKILL and SIGSTOP cannot be caught by anyone and are ignored here as in gc.
 */
public final class Signals {
    private Signals() {}

    /** linux/amd64 signal names as the JVM spells them, by number; null: no such name. */
    private static final String[] NAMES = {null, "HUP", "INT", "QUIT", "ILL", "TRAP", "ABRT", "BUS", "FPE", "KILL",
        "USR1", "SEGV", "USR2", "PIPE", "ALRM", "TERM", "STKFLT", "CHLD", "CONT", "STOP", "TSTP", "TTIN", "TTOU",
        "URG", "XCPU", "XFSZ", "VTALRM", "PROF", "WINCH", "IO", "PWR", "SYS"};
    private static final int SIGKILL = 9;
    private static final int SIGSTOP = 19;

    /** The process's one queue (signal dispositions are process-global); its state is guarded by its own monitor. */
    private static final Signals SIGNALS = new Signals();

    /** Bit {@code s} (1 &lt;&lt; s): wanted, ignored, pending; guarded by {@code this}. */
    private long wanted;
    private long ignored;
    private long pending;
    /** The goroutine parked in {@link #recv}, if any. */
    private GoroutineHandle receiver;
    /** A signal taken by {@link #recv} whose receiver has not asked for the next one yet. */
    private boolean handling;

    private static long bit(int sig) {
        return 1L << sig;
    }

    /** Whether the JVM can hand out {@code sig}; false for SIGKILL, SIGSTOP and numbers without a name. */
    private static sun.misc.Signal named(int sig) {
        if (sig <= 0 || sig >= NAMES.length || NAMES[sig] == null) {
            return null;
        }
        try {
            return new sun.misc.Signal(NAMES[sig]);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * {@code signal_enable}: queue {@code sig} for {@link #recv}. Returns null on success (also
     * for signals nobody can catch, which gc ignores), else why the JVM refuses.
     */
    public static String enable(int sig) {
        return SIGNALS.doEnable(sig);
    }

    private String doEnable(int sig) {
        if (sig == SIGKILL || sig == SIGSTOP) {
            return null;
        }
        sun.misc.Signal s = named(sig);
        if (s == null) {
            return "signal " + sig + " is not supported by graalgo (no JVM name)";
        }
        synchronized (this) {
            try {
                sun.misc.Signal.handle(s, h -> deliver(sig));
            } catch (IllegalArgumentException e) {
                return "signal " + sig + " (SIG" + NAMES[sig] + ") is reserved by the JVM and cannot be delivered to Go code";
            }
            wanted |= bit(sig);
            ignored &= ~bit(sig);
        }
        return null;
    }

    /** {@code signal_disable}: back to the default action, unless ignored. */
    public static void disable(int sig) {
        SIGNALS.doDisable(sig);
    }

    private void doDisable(int sig) {
        sun.misc.Signal s = named(sig);
        if (s == null || sig == SIGKILL || sig == SIGSTOP) {
            return;
        }
        synchronized (this) {
            wanted &= ~bit(sig);
            pending &= ~bit(sig);
            if ((ignored & bit(sig)) == 0) {
                dispose(s, sun.misc.SignalHandler.SIG_DFL);
            }
        }
    }

    /** {@code signal_ignore}: the signal does nothing, and is not queued. */
    public static void ignore(int sig) {
        SIGNALS.doIgnore(sig);
    }

    private void doIgnore(int sig) {
        sun.misc.Signal s = named(sig);
        if (s == null || sig == SIGKILL || sig == SIGSTOP) {
            return;
        }
        synchronized (this) {
            wanted &= ~bit(sig);
            pending &= ~bit(sig);
            ignored |= bit(sig);
            dispose(s, sun.misc.SignalHandler.SIG_IGN);
        }
    }

    /** {@code signal_ignored}. */
    public static boolean ignored(int sig) {
        return SIGNALS.isIgnored(sig);
    }

    private boolean isIgnored(int sig) {
        synchronized (this) {
            return sig > 0 && sig < 64 && (ignored & bit(sig)) != 0;
        }
    }

    /** Sets a disposition, tolerating the JVM refusing to change one it owns (nothing was enabled then). */
    private static void dispose(sun.misc.Signal s, sun.misc.SignalHandler h) {
        try {
            sun.misc.Signal.handle(s, h);
        } catch (IllegalArgumentException e) {
            // reserved by the JVM: enable() never installed anything for it
        }
    }

    /** The JVM handler: queue the signal and wake the receiver (dispatcher thread). */
    private void deliver(int sig) {
        GoroutineHandle g;
        synchronized (this) {
            if ((wanted & bit(sig)) == 0) {
                return;
            }
            pending |= bit(sig);
            g = receiver;
            receiver = null;
        }
        if (g != null) {
            SchedulerCore.current().unpark(g);
        }
    }

    /** {@code signal_recv}: the lowest pending wanted signal, parking the goroutine until there is one. */
    public static int recv() {
        return SIGNALS.doRecv();
    }

    private int doRecv() {
        SchedulerCore sched = SchedulerCore.current();
        for (;;) {
            synchronized (this) {
                handling = false;
                long ready = pending & wanted;
                if (ready != 0) {
                    int sig = Long.numberOfTrailingZeros(ready);
                    pending &= ~bit(sig);
                    handling = true;
                    return sig;
                }
                if (receiver != null) {
                    throw new IllegalStateException("signal_recv: a second receiver");
                }
                receiver = sched.currentGoroutine();
            }
            // A wake between the registration and the park is kept by the scheduler.
            sched.parkCurrent(null, ParkReason.NETPOLL, "signal wait");
        }
    }

    /**
     * {@code signalWaitUntilIdle}: returns when no wanted signal is pending or being handled, so
     * that Stop's caller knows every signal sent before it has been handed to a channel.
     */
    public static void waitUntilIdle() {
        SIGNALS.doWaitUntilIdle();
    }

    private void doWaitUntilIdle() {
        SchedulerCore sched = SchedulerCore.current();
        for (;;) {
            synchronized (this) {
                if ((pending & wanted) == 0 && !handling) {
                    return;
                }
            }
            sched.yieldCurrent();
        }
    }
}

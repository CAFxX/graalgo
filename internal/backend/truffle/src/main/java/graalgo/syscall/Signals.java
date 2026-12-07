package graalgo.syscall;

import graalgo.jfr.ParkReason;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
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
 * SIGKILL and SIGSTOP cannot be caught by anyone and are ignored here as in gc. A launcher, whose
 * JVM runs Go programs only, also takes gc's startup dispositions ({@link #ownProcess}); an
 * embedding host keeps its own.
 */
public final class Signals {
    private Signals() {}

    /** linux/amd64 signal names as the JVM spells them, by number; null: no such name. */
    private static final String[] NAMES = {null, "HUP", "INT", "QUIT", "ILL", "TRAP", "ABRT", "BUS", "FPE", "KILL",
        "USR1", "SEGV", "USR2", "PIPE", "ALRM", "TERM", "STKFLT", "CHLD", "CONT", "STOP", "TSTP", "TTIN", "TTOU",
        "URG", "XCPU", "XFSZ", "VTALRM", "PROF", "WINCH", "IO", "PWR", "SYS"};
    private static final int SIGHUP = 1;
    private static final int SIGINT = 2;
    private static final int SIGKILL = 9;
    private static final int SIGTERM = 15;
    private static final int SIGSTOP = 19;
    /**
     * The signals gc drops unless a Notify asked for them whose kernel default, which the JVM
     * leaves in place, ends the process: USR1, ALRM, XCPU, VTALRM, IO, PWR. (The JVM ignores
     * PIPE and XFSZ itself; PROF is left to JFR's CPU-time sampler.)
     */
    private static final int[] DROPPED_UNASKED = {10, 14, 24, 26, 29, 30};

    /** The libc calls, bound on first use: a program that never needs them pays nothing at startup. */
    private static final class Libc {
        /** {@code signal(sig, handler)}: only ever called with SIG_DFL ({@link #unignore}, {@link #dieOf}). */
        static final MethodHandle SIGNAL = Linker.nativeLinker().downcallHandle(
                Linker.nativeLinker().defaultLookup().find("signal").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));

        /** {@code raise(sig)}: the signal to this thread, with whatever disposition libc then finds. */
        static final MethodHandle RAISE = Linker.nativeLinker().downcallHandle(
                Linker.nativeLinker().defaultLookup().find("raise").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
    }

    /** The JVM handler of {@code sig} (a class, not a lambda: it is installed at startup). */
    private record Handler(int sig) implements sun.misc.SignalHandler {
        @Override
        public void handle(sun.misc.Signal s) {
            SIGNALS.deliver(sig);
        }
    }

    /** The process's one queue (signal dispositions are process-global); its state is guarded by its own monitor. */
    private static final Signals SIGNALS = new Signals();

    /** Bit {@code s} (1 &lt;&lt; s): wanted, ignored, pending; guarded by {@code this}. */
    private long wanted;
    private long ignored;
    private long pending;
    /** Signals whose inherited disposition has been looked at ({@link #probe}) and those found ignored. */
    private long probed;
    private long inheritedIgnore;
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

    /**
     * gc's startup dispositions where the JVM's differ in what survives, for a JVM that runs Go
     * programs as its process: a signal gc drops does not end the program when nobody asked for
     * it. (An inherited ignore needs nothing here: the launcher stub is a gc binary, whose exec
     * hands on only SIGHUP's and SIGINT's.)
     */
    public static void ownProcess() {
        synchronized (SIGNALS) {
            for (int sig : DROPPED_UNASKED) {
                SIGNALS.probed |= bit(sig); // not an inherited disposition any more
                dispose(named(sig), new Handler(sig));
            }
        }
    }

    /**
     * Reads a signal's inherited disposition, once. gc's {@code sigInitIgnored}: a process
     * started with SIGHUP or SIGINT ignored ({@code nohup}) counts them as ignored until the
     * program asks for them, and they go back to ignored when it stops asking. The disposition is
     * read by swapping a handler in and out again: a signal arriving meanwhile reaches {@link
     * #deliver}, which waits for this monitor and then does what gc would. Guarded by {@code this}.
     */
    private void probe(int sig, sun.misc.Signal s) {
        if ((probed & bit(sig)) != 0) {
            return;
        }
        probed |= bit(sig);
        try {
            sun.misc.SignalHandler old = sun.misc.Signal.handle(s, new Handler(sig));
            sun.misc.Signal.handle(s, old);
            if (old == sun.misc.SignalHandler.SIG_IGN) {
                inheritedIgnore |= bit(sig);
                if (sig == SIGHUP || sig == SIGINT) {
                    ignored |= bit(sig);
                }
            }
        } catch (IllegalArgumentException e) {
            // reserved by the JVM: never ignored, never handed out
        }
    }

    /** Whether {@code sig} was ignored when the process started and gc leaves it so. */
    private boolean initiallyIgnored(int sig) {
        return (sig == SIGHUP || sig == SIGINT) && (inheritedIgnore & bit(sig)) != 0;
    }

    /**
     * Back to the default disposition (SIG_DFL) by libc, for an ignored signal. The JVM never
     * replaces SIG_IGN of SIGHUP, SIGINT or SIGTERM (its {@code JVM_RegisterSignal} answers
     * SIG_IGN and installs nothing), so a handler could not be registered while it stays: gc's
     * Notify overrides an ignore, inherited or its own, and this is what lets it.
     * Resetting installs no native handler, so no signal runs native code on a JVM thread.
     */
    private static void unignore(int sig) {
        try {
            long unused = (long) Libc.SIGNAL.invokeExact(sig, 0L);
        } catch (Throwable t) {
            throw new IllegalStateException("signal(" + sig + ", SIG_DFL) downcall failed", t);
        }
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
            probe(sig, s);
            // killsByDefault is the three signals whose SIG_IGN the JVM keeps.
            if (killsByDefault(sig) && ((ignored | inheritedIgnore) & bit(sig)) != 0 && (wanted & bit(sig)) == 0) {
                unignore(sig);
            }
            try {
                sun.misc.Signal.handle(s, new Handler(sig));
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
            probe(sig, s);
            // A signal that arrived while wanted stays queued: Stop's caller waits for it to be
            // handed to the channel it stopped (waitUntilIdle), as gc's does.
            wanted &= ~bit(sig);
            if (initiallyIgnored(sig)) {
                // Back to what the process was started with; gc's Ignored stays false, as it
                // only reports what the program itself ignored or what was ignored at start.
                dispose(s, sun.misc.SignalHandler.SIG_IGN);
            }
            // Otherwise the handler stays: a signal the JVM has queued for it must still reach
            // deliver, which gives it gc's default action (ends the program, or is dropped).
            // Replacing it with SIG_DFL would lose such a signal (os/signal's TestAtomicStop).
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
            probe(sig, s);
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
            sun.misc.Signal s = sig > 0 && sig < 64 ? named(sig) : null;
            if (s != null && sig != SIGKILL && sig != SIGSTOP) {
                probe(sig, s);
            }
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

    /**
     * Ends the process by {@code sig}: the default disposition back, by libc (the JDK's own
     * {@code Signal.raise} refuses a signal that has no Java handler), and the signal re-sent.
     */
    private static void dieOf(int sig) {
        try {
            long unused = (long) Libc.SIGNAL.invokeExact(sig, 0L);
            int rc = (int) Libc.RAISE.invokeExact(sig);
            throw new IllegalStateException("raise(" + sig + ") with the default disposition returned " + rc);
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("raise(" + sig + ") downcall failed", t);
        }
    }

    /** The signals whose default action in gc is to end the program (SIGHUP, SIGINT, SIGTERM). */
    private static boolean killsByDefault(int sig) {
        return sig == SIGHUP || sig == SIGINT || sig == SIGTERM;
    }

    /**
     * The JVM handler: queue the signal and wake the receiver (dispatcher thread). A signal that
     * is no longer wanted (the handler was still installed when {@code signal_disable} ran) takes
     * the default action, as gc's {@code sigsend} refusing it does: SIGHUP, SIGINT and SIGTERM end
     * the program by their own signal; the rest are caught and dropped.
     */
    private void deliver(int sig) {
        GoroutineHandle g;
        boolean die;
        synchronized (this) {
            if ((wanted & bit(sig)) == 0) {
                die = (ignored & bit(sig)) == 0 && killsByDefault(sig);
                g = null;
            } else {
                die = false;
                pending |= bit(sig);
                g = receiver;
                receiver = null;
            }
        }
        if (die) {
            dieOf(sig);
        }
        if (g != null) {
            SchedulerCore.current().unpark(g);
        }
    }

    /** {@code signal_recv}: the lowest pending signal, parking the goroutine until there is one. */
    public static int recv() {
        return SIGNALS.doRecv();
    }

    private int doRecv() {
        SchedulerCore sched = SchedulerCore.current();
        for (;;) {
            synchronized (this) {
                handling = false;
                long ready = pending;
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
     * {@code signalWaitUntilIdle}: returns when no signal is pending or being handled, so
     * that Stop's caller knows every signal sent before it has been handed to a channel.
     */
    public static void waitUntilIdle() {
        SIGNALS.doWaitUntilIdle();
    }

    private void doWaitUntilIdle() {
        SchedulerCore sched = SchedulerCore.current();
        for (;;) {
            synchronized (this) {
                if (pending == 0 && !handling) {
                    return;
                }
            }
            sched.yieldCurrent();
        }
    }
}

package graalgo.syscall;

import graalgo.jfr.ParkReason;
import graalgo.sched.ProcessHalt;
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
 * delivered once however often it arrived before the receiver took it (as gc's does).
 *
 * <p>What HotSpot and the JDK use on linux/amd64, and what becomes of it:
 * <ul>
 * <li>ILL, BUS, FPE, SEGV: the VM's faults (implicit checks, safepoint polls, mapped memory).
 * Refused, and no handler of theirs is ever replaced ({@link #JVM_OWNED}).
 * <li>QUIT: thread dumps and attach. Refused by the JDK; {@code Ignore} turns it off.
 * <li>USR2 by default: suspending a thread (JFR's sampler). graalgo-bundle-run moves that to
 * {@code _JAVA_SR_SIGNUM=61}, which leaves USR2 to the program; a JVM that did not (an
 * embedding host's) refuses USR2.
 * <li>SIGRTMAX-2 (62): the JDK interrupts a thread blocked in NIO. Never touched.
 * <li>PROF: JFR's CPU-time sampler. gc never hands it to a program either.
 * <li>PIPE, XFSZ: the VM only ignores them, so they are taken like any other.
 * <li>HUP, INT, TERM: the JVM's shutdown. Taken like any other; a launcher gives them gc's
 * default ({@link #ownProcess}).
 * </ul>
 * SIGKILL and SIGSTOP cannot be caught by anyone and are ignored here as in gc. A launcher, whose
 * JVM runs Go programs only, takes gc's startup dispositions; an embedding host keeps its own.
 */
public final class Signals {
    private Signals() {}

    /** linux/amd64 signal names as the JVM spells them, by number; null: no such name. */
    private static final String[] NAMES = {null, "HUP", "INT", "QUIT", "ILL", "TRAP", "ABRT", "BUS", "FPE", "KILL",
        "USR1", "SEGV", "USR2", "PIPE", "ALRM", "TERM", "STKFLT", "CHLD", "CONT", "STOP", "TSTP", "TTIN", "TTOU",
        "URG", "XCPU", "XFSZ", "VTALRM", "PROF", "WINCH", "IO", "PWR", "SYS"};
    private static final int SIGHUP = 1;
    private static final int SIGINT = 2;
    private static final int SIGQUIT = 3;
    private static final int SIGILL = 4;
    private static final int SIGTRAP = 5;
    private static final int SIGABRT = 6;
    private static final int SIGBUS = 7;
    private static final int SIGFPE = 8;
    private static final int SIGKILL = 9;
    private static final int SIGUSR1 = 10;
    private static final int SIGSEGV = 11;
    private static final int SIGUSR2 = 12;
    private static final int SIGPIPE = 13;
    private static final int SIGALRM = 14;
    private static final int SIGTERM = 15;
    private static final int SIGSTKFLT = 16;
    private static final int SIGCONT = 18;
    private static final int SIGSTOP = 19;
    private static final int SIGTSTP = 20;
    private static final int SIGTTIN = 21;
    private static final int SIGTTOU = 22;
    private static final int SIGXCPU = 24;
    private static final int SIGVTALRM = 26;
    private static final int SIGPROF = 27;
    private static final int SIGIO = 29;
    private static final int SIGPWR = 30;
    private static final int SIGSYS = 31;
    private static final int NSIG = 65;
    /** The JDK's own ({@code libnio}, {@code libnet}): SIGRTMAX - 2 interrupts a blocked thread. */
    private static final int NIO_INTERRUPT = 62;
    /** The signal HotSpot suspends a thread with. */
    private static final int SUSPEND = suspendSignal(System.getenv("_JAVA_SR_SIGNUM"));
    /** The signals whose handlers the JVM needs to work: never read, replaced or restored here. */
    private static final long JVM_OWNED = bits(SIGILL, SIGBUS, SIGFPE, SIGSEGV, NIO_INTERRUPT, SUSPEND);
    /** Those and PROF, the profiler's, which gc's {@code sigenable} and {@code sigignore} skip too. */
    private static final long LEFT_ALONE = JVM_OWNED | bits(SIGPROF);
    /**
     * The signals {@code signal.Ignore} sets no SIG_IGN for, so that a child starts with their
     * default: those gc's {@code sigtable} does not mark {@code _SigNotify} (ILL, TRAP, BUS, FPE,
     * KILL, SEGV, STKFLT, STOP, SYS and 32 to 34, the C library's) and PROF. gc's handler still
     * drops them, as ours does for those it may take.
     */
    private static final long NOT_IGNORABLE = bits(SIGILL, SIGTRAP, SIGBUS, SIGFPE, SIGKILL, SIGSEGV, SIGSTKFLT,
            SIGSTOP, SIGPROF, SIGSYS, 32, 33, 34);
    /**
     * The signals gc's runtime does not take over at startup if they are ignored then, so that a
     * child inherits the ignore: HUP and INT, and those it never takes unasked.
     */
    private static final long INHERITABLE = bits(SIGHUP, SIGINT, SIGCONT, SIGTSTP, SIGTTIN, SIGTTOU);
    /** HUP, INT, TERM: the JDK keeps an ignore of these, and gc's default for them ends the program. */
    private static final long SHUTDOWN = bits(SIGHUP, SIGINT, SIGTERM);
    /** Those gc crashes on, with a report and status 2, if the program did not ask for them. */
    private static final long CRASHES = bits(SIGTRAP, SIGABRT, SIGSTKFLT, SIGSYS);
    /**
     * The signals {@link #ownProcess} takes before the program asks: those of {@link #SHUTDOWN},
     * which the JVM would answer with an exit status, those of {@link #CRASHES}, whose kernel
     * default is another end than gc's, and those gc drops whose kernel default ends the process.
     * (The JVM ignores PIPE and XFSZ itself.)
     */
    private static final int[] TAKEN_AT_START = {SIGHUP, SIGINT, SIGTERM, SIGTRAP, SIGABRT, SIGSTKFLT, SIGSYS,
        SIGUSR1, SIGUSR2, SIGALRM, SIGXCPU, SIGVTALRM, SIGIO, SIGPWR};

    /** {@code <signal.h>}'s two dispositions that are not handlers. */
    private static final long SIG_DFL = 0;
    private static final long SIG_IGN = 1;

    /** The libc calls, bound on first use: a program that never needs them pays nothing at startup. */
    private static final class Libc {
        /** {@code signal(sig, handler)}: only ever called with SIG_DFL or SIG_IGN ({@link #setNative}). */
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

    private record Receiver(SchedulerCore scheduler, GoroutineHandle goroutine) {}

    /** The process's one queue (signal dispositions are process-global); its state is guarded by its own monitor. */
    static final Signals SIGNALS = new Signals();

    /** Bit {@code s} (1 &lt;&lt; s): wanted, ignored, pending; guarded by {@code this}. */
    private long wanted;
    private long ignored;
    private long pending;
    /** Signals whose inherited disposition has been looked at ({@link #probe}) and those found ignored. */
    private long probed;
    private long inheritedIgnore;
    /**
     * SIGHUP and SIGINT found ignored when the program asked for them, whether the process started
     * so or {@code Ignore} left them so: letting go ({@code Stop}, {@code Reset}) ignores them
     * again (gc's {@code fwdSig}).
     */
    private long stopIgnores;
    /** The goroutine in {@link #recv} with nothing to take, if any; its program may have ended since. */
    private Receiver receiver;
    /** A signal taken by {@link #recv} whose receiver has not asked for the next one yet. */
    private boolean handling;

    private static long bit(int sig) {
        return 1L << sig;
    }

    private static long bits(int... sigs) {
        long set = 0;
        for (int sig : sigs) {
            set |= bit(sig);
        }
        return set;
    }

    /** HotSpot's reading of {@code _JAVA_SR_SIGNUM} ({@code SR_initialize}): SIGUSR2 if unset or unfit. */
    static int suspendSignal(String variable) {
        // Digits, or 0x and hexadecimal digits; no sign, blank or unit.
        if (variable == null || !variable.matches("[0-9]{1,9}|0[xX][0-9a-fA-F]{1,7}")) {
            return SIGUSR2;
        }
        boolean hex = variable.startsWith("0x") || variable.startsWith("0X");
        int sig = hex ? Integer.parseInt(variable.substring(2), 16) : Integer.parseInt(variable);
        return sig > SIGSEGV && sig < NSIG ? sig : SIGUSR2;
    }

    /** The JVM's name of {@code sig}; null for numbers without one. */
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
     * it, and one that ends a gc program ends this one the same way, where the JVM allows. (An inherited ignore
     * needs nothing here: the launcher stub is a gc binary, whose exec hands on only the {@link
     * #INHERITABLE} ones, and the JDK keeps an ignore of HUP and INT.)
     */
    public static void ownProcess() {
        synchronized (SIGNALS) {
            for (int sig : TAKEN_AT_START) {
                if ((LEFT_ALONE & bit(sig)) != 0) {
                    continue;
                }
                if ((SHUTDOWN & bit(sig)) == 0) {
                    SIGNALS.probed |= bit(sig); // not an inherited disposition any more
                }
                dispose(named(sig), new Handler(sig));
            }
        }
        dropProfiling();
    }

    /**
     * A SIGPROF no profiler sent does nothing, as under gc. A handler already there is JFR's
     * CPU-time sampler, started with the JVM, and stays; one started later installs its own.
     */
    private static void dropProfiling() {
        sun.misc.Signal prof = named(SIGPROF);
        sun.misc.SignalHandler old = sun.misc.Signal.handle(prof, sun.misc.SignalHandler.SIG_IGN);
        if (old != sun.misc.SignalHandler.SIG_DFL) {
            sun.misc.Signal.handle(prof, old);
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
        if (((probed | LEFT_ALONE) & bit(sig)) != 0) {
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

    /**
     * The signals a child process keeps ignored if this process ignores them now; every other one
     * starts with its default, as gc's {@code clearSignalHandlers} and exec leave them. The
     * caller holds this monitor until the child exists, so that no probe is half done.
     */
    long childKeeps() {
        assert Thread.holdsLock(this);
        return INHERITABLE | ignored & ~NOT_IGNORABLE;
    }

    /**
     * {@link #SIG_DFL} or {@link #SIG_IGN} by libc, where the JVM's own {@code Signal.handle} will
     * not do it. Neither installs a native handler, so no signal runs native code on a JVM thread.
     */
    private static void setNative(int sig, long disposition) {
        try {
            long unused = (long) Libc.SIGNAL.invokeExact(sig, disposition);
        } catch (Throwable t) {
            throw new IllegalStateException("signal(" + sig + ", " + disposition + ") downcall failed", t);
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
        String reserved = "signal " + sig + " (SIG" + NAMES[sig] + ") is reserved by the JVM and cannot be delivered to Go code";
        if ((JVM_OWNED & bit(sig)) != 0) {
            return sig != SUSPEND ? reserved
                    : reserved + ": the JVM suspends its threads with it unless it is started with _JAVA_SR_SIGNUM=61";
        }
        synchronized (this) {
            if (sig == SIGPROF) { // never handed out, as under gc
                ignored &= ~bit(sig);
                return null;
            }
            probe(sig, s);
            if ((SHUTDOWN & bit(sig)) != 0 && ((ignored | inheritedIgnore | stopIgnores) & bit(sig)) != 0
                    && (wanted & bit(sig)) == 0) {
                // The JVM never replaces SIG_IGN of these (its JVM_RegisterSignal answers SIG_IGN
                // and installs nothing); gc's Notify overrides an ignore, inherited or its own.
                setNative(sig, SIG_DFL);
            }
            try {
                sun.misc.Signal.handle(s, new Handler(sig));
            } catch (IllegalArgumentException e) {
                return reserved;
            }
            if (sig == SIGHUP || sig == SIGINT) {
                stopIgnores |= ignored & bit(sig);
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
            if ((stopIgnores & bit(sig)) != 0) {
                // Back to the ignore it was asked for from; gc's Ignored stays false, as it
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
        if (sig <= 0 || sig >= 64) {
            return;
        }
        sun.misc.Signal s = named(sig);
        synchronized (this) {
            if (s != null && sig != SIGKILL && sig != SIGSTOP) {
                probe(sig, s);
            }
            wanted &= ~bit(sig);
            pending &= ~bit(sig);
            ignored |= bit(sig);
            if ((LEFT_ALONE & bit(sig)) != 0 || sig == SIGKILL || sig == SIGSTOP) {
                // The JVM's own: its suspend handler drops a stray signal, and a fault signal
                // sent by kill still ends the program (limitations.md).
                return;
            }
            if ((NOT_IGNORABLE & bit(sig)) != 0) {
                if (s != null) {
                    dispose(s, new Handler(sig)); // deliver drops it
                }
                return;
            }
            if (s == null || sig == SIGQUIT) {
                // A real-time signal has no JVM name, and the JVM refuses to hand out SIGQUIT (its
                // thread dump and attach trigger, off from here on, in an embedding host too).
                setNative(sig, SIG_IGN);
            } else {
                dispose(s, sun.misc.SignalHandler.SIG_IGN);
            }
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
     * {@code os.sigpipe}: whether a write to a broken stdout or stderr ends the program. gc's does
     * not if the program asked for SIGPIPE (which the kernel has raised at the write) or ignores it.
     */
    public static boolean brokenPipeEnds() {
        synchronized (SIGNALS) {
            return ((SIGNALS.wanted | SIGNALS.ignored) & bits(SIGPIPE)) == 0;
        }
    }

    /**
     * Ends the process by {@code sig}: what the JVM's shutdown would have written first, then the
     * default disposition back, by libc (the JDK's own {@code Signal.raise} refuses a signal that
     * has no Java handler), and the signal re-sent.
     */
    static void dieOf(int sig) {
        try {
            ProcessHalt.writeResults();
        } catch (RuntimeException e) {
            e.printStackTrace(); // the death must still happen
        } finally {
            raiseByDefault(sig);
        }
    }

    private static void raiseByDefault(int sig) {
        setNative(sig, SIG_DFL);
        try {
            int unused = (int) Libc.RAISE.invokeExact(sig);
        } catch (Throwable t) {
            throw new IllegalStateException("raise(" + sig + ") downcall failed", t);
        }
        // Still here: the kernel drops a defaulted signal of a container's first process (or this
        // thread blocks it). gc's dieFromSignal exits with this status then.
        Runtime.getRuntime().halt(128 + sig);
    }

    /** gc's end for a signal of {@link #CRASHES}: its report's first line (no goroutine dump), status 2. */
    private static void crash(int sig) {
        ProcessHalt.report(switch (sig) {
            case SIGTRAP -> "SIGTRAP: trace trap";
            case SIGABRT -> "SIGABRT: abort";
            case SIGSTKFLT -> "SIGSTKFLT: stack fault";
            case SIGSYS -> "SIGSYS: bad system call";
            default -> throw new IllegalStateException("gc does not crash on signal " + sig);
        });
        ProcessHalt.halt(2);
    }

    /**
     * The JVM handler: queue the signal and wake the receiver (dispatcher thread). A signal that
     * is not wanted (never asked for, or the handler was still installed when {@code
     * signal_disable} ran) takes gc's default action unless ignored: those of {@link #SHUTDOWN}
     * end the program by their own signal, those of {@link #CRASHES} with status 2; the rest are
     * dropped.
     */
    void deliver(int sig) {
        Receiver woken = null;
        boolean unwanted;
        synchronized (this) {
            // Stop may have put the ignore back after the signal was already on its way.
            unwanted = ((wanted | ignored | stopIgnores) & bit(sig)) == 0;
            if ((wanted & bit(sig)) != 0) {
                pending |= bit(sig);
                woken = receiver;
                receiver = null;
            }
        }
        if (unwanted && (SHUTDOWN & bit(sig)) != 0) {
            dieOf(sig);
        } else if (unwanted && (CRASHES & bit(sig)) != 0) {
            crash(sig);
        }
        if (woken != null) {
            // Its own scheduler: a program that has ended wakes nothing, and none may be installed.
            woken.scheduler.unpark(woken.goroutine);
        }
    }

    /** Whether a goroutine of {@code scheduler} is the registered receiver (tests wait for it). */
    synchronized boolean receives(SchedulerCore scheduler) {
        return receiver != null && receiver.scheduler == scheduler;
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
                // One left by a program that ended gives way (contexts share the queue).
                if (receiver != null && receiver.scheduler == sched) {
                    throw new IllegalStateException("signal_recv: a second receiver");
                }
                receiver = new Receiver(sched, sched.currentGoroutine());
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

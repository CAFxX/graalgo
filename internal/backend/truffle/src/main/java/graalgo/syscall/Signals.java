package graalgo.syscall;

import graalgo.go.runtime.GoProcess;
import graalgo.jfr.ParkReason;
import graalgo.sched.GoroutineHandle;
import graalgo.sched.ProcessHalt;
import graalgo.sched.SchedulerCore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Signal delivery to {@code os/signal} (upstream runtime/sigqueue.go, whose contract this
 * follows): {@code signal_enable} asks for a signal to be queued, {@code signal_recv} parks the
 * receiving goroutine until one is, {@code signal_ignore}/{@code signal_disable} give the
 * default or "ignore" disposition back. A signal reaches {@link #deliver} one of two ways:
 * <ul>
 * <li>A JVM that runs Go programs as its process ({@link #ownProcess}) is started by
 * graalgo-bundle-run with {@code -Xrs} (the JVM then keeps no handler for QUIT, HUP, INT and TERM)
 * and with the signals of {@link #LAUNCHER_BLOCKED} blocked in every thread. A thread of this
 * class takes them with {@code sigwaitinfo}, as gc's signal-handling M takes them from its
 * handler. A blocked signal arrives here whatever its disposition, and nothing runs native code:
 * this class only ever sets the default or ignore, which a child inherits (HotSpot's handlers of
 * PIPE and XFSZ, which only ignore, stay but never run). TTIN and TTOU are left to the kernel.
 * <li>A JVM of an embedding host keeps its own dispositions: nothing is taken before the program
 * asks, and then by the JVM's handler mechanism ({@link sun.misc.Signal#handle}), whose
 * dispatcher thread runs the handler.
 * </ul>
 * Either way the handler only sets a bit and unparks the receiver, or takes gc's default action.
 *
 * <p>The state is process-global, as the signal dispositions it follows are: one receiver (the
 * goroutine of os/signal's loop) at a time, signals 1..64 as a bit set, and a pending signal is
 * delivered once however often it arrived before the receiver took it (as gc's does).
 *
 * <p>What HotSpot and the JDK use on linux/amd64, and what becomes of it:
 * <ul>
 * <li>ILL, BUS, FPE, SEGV: the VM's faults (implicit checks, safepoint polls, mapped memory).
 * Refused, and no handler of theirs is ever replaced ({@link #JVM_OWNED}).
 * <li>QUIT: thread dumps and attach, unless {@code -Xrs}. A process's own; in a host refused by
 * the JDK, and {@code Ignore} turns it off.
 * <li>USR2 by default: suspending a thread (JFR's sampler). graalgo-bundle-run moves that to
 * {@code _JAVA_SR_SIGNUM=61}, which leaves USR2 to the program; a JVM that did not (an
 * embedding host's) refuses USR2.
 * <li>SIGRTMAX-2 (62): the JDK interrupts a thread blocked in NIO. Never touched.
 * <li>PROF: JFR's CPU-time sampler. gc never hands it to a program either.
 * <li>PIPE, XFSZ: the VM's handler only ignores them, so they are taken like any other.
 * <li>HUP, INT, TERM: the JVM's shutdown, unless {@code -Xrs}. Taken like any other.
 * </ul>
 * SIGKILL and SIGSTOP cannot be caught by anyone, and gc hands 32 to 34 (the C libraries') to no
 * channel: asking for them does nothing, here as in gc.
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
    private static final int SIGSEGV = 11;
    private static final int SIGUSR2 = 12;
    private static final int SIGPIPE = 13;
    private static final int SIGTERM = 15;
    private static final int SIGSTKFLT = 16;
    private static final int SIGCHLD = 17;
    private static final int SIGCONT = 18;
    private static final int SIGSTOP = 19;
    private static final int SIGTSTP = 20;
    private static final int SIGTTIN = 21;
    private static final int SIGTTOU = 22;
    private static final int SIGURG = 23;
    private static final int SIGXFSZ = 25;
    private static final int SIGPROF = 27;
    private static final int SIGSYS = 31;
    /** The highest signal number; os/signal hands out 1..64. */
    private static final int MAX_SIGNAL = 64;
    /** The JDK's own ({@code libnio}, {@code libnet}): SIGRTMAX - 2 interrupts a blocked thread. */
    private static final int NIO_INTERRUPT = 62;
    /** The signal HotSpot suspends a thread with. */
    private static final int SUSPEND = suspendSignal(System.getenv("_JAVA_SR_SIGNUM"));
    /** The signals whose handlers the JVM needs to work: never read, replaced or restored here. */
    private static final long JVM_OWNED = bits(SIGILL, SIGBUS, SIGFPE, SIGSEGV, NIO_INTERRUPT, SUSPEND);
    /** Those and PROF, the profiler's, which gc's {@code sigenable} and {@code sigignore} skip too. */
    private static final long LEFT_ALONE = JVM_OWNED | bits(SIGPROF);
    /** 32 to 34: the C libraries' (glibc's cancellation and set-ID broadcast, musl's), gc's {@code _SigSetStack}. */
    private static final long LIBC_OWNED = bits(32, 33, 34);
    /**
     * A process of its own leaves TRAP to the JVM as well: HotSpot's handler unblocks it with its
     * fault signals while it handles any signal ({@code unblock_error_signals}, JDK-8252533), so a
     * blocked TRAP could be taken there, with the kernel's default, instead of by the receiving
     * thread. (gc keeps it unblocked too, {@code _SigUnblock}.)
     */
    private static final long JVM_OWNED_IN_PROCESS = JVM_OWNED | bits(SIGTRAP);
    /**
     * A process of its own leaves TTIN and TTOU to the kernel, whose default stops a background job
     * that reads its terminal or changes its modes. The terminal driver takes a blocked one for an
     * ignored one (the read fails with EIO, the change goes through): they stay unblocked, with
     * their inherited disposition, and so cannot be asked for.
     */
    private static final long TERMINAL = bits(SIGTTIN, SIGTTOU);
    /**
     * The signals graalgo-bundle-run blocks in every thread of a JVM it starts to run Go programs
     * as its process (its {@code env --block-signal} list, which {@code SignalsTest} holds to
     * this): every one but those nobody can catch, the JVM's, the profiler's, the terminal's and the
     * C libraries'. It does not know the suspend signal: HotSpot unblocks that in its threads.
     */
    static final long LAUNCHER_BLOCKED = ~(bits(SIGKILL, SIGSTOP, SIGILL, SIGTRAP, SIGBUS, SIGFPE, SIGSEGV,
            SIGPROF, NIO_INTERRUPT) | TERMINAL | LIBC_OWNED);
    /** The signals a process of its own takes with {@code sigwaitinfo}. */
    private static final long OWN = LAUNCHER_BLOCKED & ~JVM_OWNED_IN_PROCESS;
    /**
     * The signals {@code signal.Ignore} sets no SIG_IGN for, so that a child starts with their
     * default: those gc's {@code sigtable} does not mark {@code _SigNotify} (ILL, TRAP, BUS, FPE,
     * KILL, SEGV, STKFLT, STOP, SYS and 32 to 34, the C library's) and PROF. gc's handler still
     * drops them, as ours does for those it may take.
     */
    private static final long NOT_IGNORABLE = bits(SIGILL, SIGTRAP, SIGBUS, SIGFPE, SIGKILL, SIGSEGV, SIGSTKFLT,
            SIGSTOP, SIGPROF, SIGSYS) | LIBC_OWNED;
    /**
     * The signals gc's runtime does not take over at startup if they are ignored then, so that a
     * child inherits the ignore: HUP and INT, and those it never takes unasked.
     */
    private static final long INHERITABLE = bits(SIGHUP, SIGINT, SIGCONT, SIGTSTP, SIGTTIN, SIGTTOU);
    /**
     * Those gc takes only once asked for ({@code _SigDefault}): until then the kernel's default
     * acts, which for TSTP (TTIN and TTOU are the kernel's, {@link #TERMINAL}) stops the process.
     */
    private static final long DEFAULT_UNTIL_ASKED = bits(SIGCONT, SIGTSTP);
    /**
     * The signals gc unblocks in every thread however the process started ({@code blockableSig}
     * false): the others, if the program was started with them blocked, stay so until it asks for
     * them ({@code ensureSigM}), and a child starts with them blocked.
     */
    private static final long NOT_BLOCKABLE = bits(SIGHUP, SIGINT, SIGQUIT, SIGILL, SIGTRAP, SIGABRT, SIGBUS,
            SIGFPE, SIGSEGV, SIGTERM, SIGSTKFLT, SIGCHLD, SIGURG, SIGPROF, SIGSYS) | LIBC_OWNED;
    /** HUP, INT, TERM: the JDK keeps an ignore of these, and gc's default for them ends the program. */
    private static final long SHUTDOWN = bits(SIGHUP, SIGINT, SIGTERM);
    /** Those gc crashes on, with a report and status 2, if the program did not ask for them. */
    private static final long CRASHES = bits(SIGQUIT, SIGTRAP, SIGABRT, SIGSTKFLT, SIGSYS);

    /** {@code <signal.h>}'s two dispositions that are not handlers. */
    private static final long SIG_DFL = 0;
    private static final long SIG_IGN = 1;
    /** {@code pthread_sigmask}'s {@code how}. */
    private static final int SIG_BLOCK = 0;
    private static final int SIG_UNBLOCK = 1;
    private static final int SIG_SETMASK = 2;
    /** linux errnos. */
    private static final int EINTR = 4;
    private static final int EFBIG = 27;
    private static final int EPIPE = 32;
    /** glibc's {@code sigset_t}, of which the kernel's 64 signals are the first word. */
    private static final long SIGSET_BYTES = 128;
    private static final StructLayout CAPTURE = Linker.Option.captureStateLayout();
    private static final VarHandle ERRNO = CAPTURE.varHandle(MemoryLayout.PathElement.groupElement("errno"));

    /** The libc calls, bound on first use: a program that never needs them pays nothing at startup. */
    private static final class Libc {
        private static MethodHandle bind(String name, FunctionDescriptor fd, Linker.Option... options) {
            Linker linker = Linker.nativeLinker();
            return linker.downcallHandle(linker.defaultLookup().find(name).orElseThrow(), fd, options);
        }

        private static final ValueLayout.OfInt I = ValueLayout.JAVA_INT;
        private static final ValueLayout A = ValueLayout.ADDRESS;

        /** {@code signal(sig, handler)}: only ever called with SIG_DFL or SIG_IGN ({@link #setNative}). */
        static final MethodHandle SIGNAL = bind("signal", FunctionDescriptor.of(ValueLayout.JAVA_LONG, I,
                ValueLayout.JAVA_LONG));

        /** {@code raise(sig)}: the signal to this thread, with whatever disposition libc then finds. */
        static final MethodHandle RAISE = bind("raise", FunctionDescriptor.of(I, I));

        /** {@code pthread_sigmask(how, set, oldset)}. */
        static final MethodHandle PTHREAD_SIGMASK = bind("pthread_sigmask", FunctionDescriptor.of(I, I, A, A));

        /** {@code sigwaitinfo(set, info)}, with errno. */
        static final MethodHandle SIGWAITINFO = bind("sigwaitinfo", FunctionDescriptor.of(I, A, A),
                Linker.Option.captureCallState("errno"));

        /** {@code sigtimedwait(set, info, timeout)}, with errno. */
        static final MethodHandle SIGTIMEDWAIT = bind("sigtimedwait", FunctionDescriptor.of(I, A, A, A),
                Linker.Option.captureCallState("errno"));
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

    /**
     * Whether this JVM runs Go programs as its process ({@link #ownProcess}): set once, before any
     * program runs, and read without the monitor by {@link #afterFailedCall}.
     */
    private volatile boolean own;
    /** Bit {@code s - 1}: wanted, ignored, pending; guarded by {@code this}. */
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
    /** A process of its own: the signals whose kernel disposition this class set, or found, SIG_IGN. */
    private long kernelIgnored;
    /** A process of its own: the signal mask it was started with (graalgo-bundle-run's {@code graalgo.signals.blocked}). */
    private long startedBlocked;
    /**
     * A process of its own: the signals of {@link #OWN} gc keeps blocked while nobody asks for them,
     * as the process started so, and of those the ones that arrived meanwhile: the kernel would
     * hold them pending until asked for (then handed over) or ignored (then dropped).
     */
    private long held;
    private long heldPending;
    /**
     * A process of its own: the signals gc would have its handler installed for ({@code
     * handlingSig}). One nobody asked for that is not among them takes the kernel's default.
     */
    private long handled;
    /** The goroutine in {@link #recv} with nothing to take, if any; its program may have ended since. */
    private Receiver receiver;
    /** A signal taken by {@link #recv} whose receiver has not asked for the next one yet. */
    private boolean handling;

    /** The kernel's bit of {@code sig} in a signal set: {@code 1 << (sig - 1)}. */
    private static long bit(int sig) {
        assert sig >= 1 && sig <= MAX_SIGNAL : sig;
        return 1L << (sig - 1);
    }

    private static long bits(int... sigs) {
        long set = 0;
        for (int sig : sigs) {
            set |= bit(sig);
        }
        return set;
    }

    /** The lowest signal of a non-empty set. */
    static int lowest(long set) {
        return Long.numberOfTrailingZeros(set) + 1;
    }

    /** HotSpot's reading of {@code _JAVA_SR_SIGNUM} ({@code SR_initialize}): SIGUSR2 if unset or unfit. */
    static int suspendSignal(String variable) {
        // Digits, or 0x and hexadecimal digits; no sign, blank or unit. Leading zeros are no limit.
        if (variable == null || !variable.matches("[0-9]+|0[xX][0-9a-fA-F]+")) {
            return SIGUSR2;
        }
        boolean hex = variable.startsWith("0x") || variable.startsWith("0X");
        String digits = (hex ? variable.substring(2) : variable).replaceFirst("^0+(?=.)", "");
        if (digits.length() > 2) { // every value in range has at most two digits, in either base
            return SIGUSR2;
        }
        int sig = Integer.parseInt(digits, hex ? 16 : 10);
        return sig > SIGSEGV && sig <= MAX_SIGNAL ? sig : SIGUSR2;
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

    /** {@code sig} for a message: its number, and its name if it has one. */
    private static String describe(int sig) {
        return sig > 0 && sig < NAMES.length && NAMES[sig] != null ? sig + " (SIG" + NAMES[sig] + ")" : "" + sig;
    }

    /**
     * {@code signal_enable}: queue {@code sig} for {@link #recv}. Returns null on success (also
     * for signals nobody can catch, which gc ignores), else why the JVM refuses.
     */
    public static String enable(int sig) {
        return SIGNALS.doEnable(sig);
    }

    /**
     * The launcher's declaration that this JVM runs Go programs as its process: it takes over
     * every signal of {@link #OWN} with gc's startup dispositions, and a thread to receive them.
     * Fails unless the launcher left them to it ({@code -Xrs}, the signals blocked).
     */
    public static void ownProcess() {
        SIGNALS.takeProcess();
        Thread.ofPlatform().daemon().name("graalgo signals").start(SIGNALS::receiveBlocked);
    }

    /**
     * gc's {@code initsig}: an inherited ignore stays only for the {@link #INHERITABLE} signals (and
     * counts as the program's for HUP and INT, gc's {@code sigInitIgnored}); gc's handler goes over
     * any other.
     */
    void takeProcess() {
        // Without -Xrs HotSpot unblocks HUP, INT and TERM in its threads (unless ignored) and QUIT in
        // one: the first check alone would not see a JVM started with all three ignored.
        boolean xrs = jvmLeavesShutdown();
        long missing = OWN & ~procMask("SigBlk");
        if (!xrs || missing != 0) {
            throw new IllegalStateException("graalgo: a JVM that runs a Go program as its process is started by "
                    + "graalgo-bundle-run, with -Xrs and the program's signals blocked; this one "
                    + (!xrs ? "has no -Xrs" : "does not block signal " + describe(lowest(missing))));
        }
        long started = startedBlocked();
        synchronized (this) {
            startedBlocked = started;
            held = started & OWN & ~NOT_BLOCKABLE; // before own: afterFailedCall reads it without the monitor
            own = true;
            probed = ~0L;
            for (long rest = (OWN | bits(SIGTRAP)) & procMask("SigIgn"); rest != 0; rest &= rest - 1) {
                int sig = lowest(rest);
                if ((INHERITABLE & bit(sig)) == 0) {
                    setNative(sig, SIG_DFL);
                    continue;
                }
                inheritedIgnore |= bit(sig);
                kernelIgnored |= bit(sig);
                if (sig == SIGHUP || sig == SIGINT) {
                    ignored |= bit(sig);
                }
            }
            handled = OWN & ~DEFAULT_UNTIL_ASKED & ~kernelIgnored;
        }
        dropProfiling();
    }

    /** The mask graalgo-bundle-run found the program started with: {@code /proc} status hex; none, if unset. */
    private static long startedBlocked() {
        String mask = System.getProperty("graalgo.signals.blocked", "0");
        try {
            return Long.parseUnsignedLong(mask, 16);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("graalgo: -Dgraalgo.signals.blocked=" + mask + " is no signal mask", e);
        }
    }

    /**
     * Whether the JVM runs with {@code -Xrs}: it then refuses SIGTERM to {@link
     * sun.misc.Signal#handle}, which without it installs a handler (put back at once) or answers
     * an inherited ignore.
     */
    private static boolean jvmLeavesShutdown() {
        sun.misc.Signal term = named(SIGTERM);
        try {
            sun.misc.Signal.handle(term, sun.misc.Signal.handle(term, sun.misc.SignalHandler.SIG_DFL));
            return false;
        } catch (IllegalArgumentException e) {
            return true;
        }
    }

    /**
     * The receiving thread of a process of its own: every signal of {@link #OWN} is blocked in every
     * thread, so the kernel keeps it pending for {@code sigwaitinfo} here. A failure here leaves the
     * program deaf to signals: it ends the process.
     */
    private void receiveBlocked() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment set = sigset(arena, OWN);
            MemorySegment state = arena.allocate(CAPTURE);
            for (;;) {
                int sig = (int) Libc.SIGWAITINFO.invokeExact(state, set, MemorySegment.NULL);
                if (sig > 0) {
                    deliver(sig);
                } else if ((int) ERRNO.get(state, 0L) != EINTR) { // EINTR: the JVM suspended this thread
                    throw new IllegalStateException("sigwaitinfo failed: errno " + (int) ERRNO.get(state, 0L));
                }
            }
        } catch (Throwable t) {
            ProcessHalt.report("graalgo: fatal error in the signal thread: " + t);
            t.printStackTrace();
            Runtime.getRuntime().halt(2);
        }
    }

    /**
     * After a system call of the program failed with {@code errno}: the kernel sends the calling
     * thread SIGPIPE with EPIPE (a broken pipe or socket) and SIGXFSZ with EFBIG (the file size
     * limit). In a process of its own the launcher's mask keeps such a signal pending on that thread,
     * where the receiving thread cannot take it: it is taken here, and goes where gc's handler
     * sends it. Call it on the thread that made the call, before anything else blocks.
     */
    public static void afterFailedCall(long errno) {
        if ((errno == EPIPE || errno == EFBIG) && SIGNALS.own) {
            SIGNALS.takeFromThisThread(errno == EPIPE ? SIGPIPE : SIGXFSZ);
        }
    }

    private void takeFromThisThread(int sig) {
        // No monitor until the signal is taken: a virtual thread blocked on one may resume on
        // another carrier, the OS thread the signal is pending on. (held is final once own is set.)
        if ((held & bit(sig)) == 0) {
            if (takePending(sig)) {
                deliver(sig);
            }
            return;
        }
        // One the program started with blocked stays pending on this thread under gc, which
        // unblocks it only in the thread that waits for asked-for signals: dropped here. Not one
        // sent to the process (the call may have raised none: EPIPE with MSG_NOSIGNAL).
        if ((procMask("SigPnd") & bit(sig)) != 0) {
            takePending(sig);
        }
    }

    /**
     * Takes {@code sig}, blocked here, if it is pending for this thread or the process; never
     * waits.
     */
    private static boolean takePending(int sig) {
        int got;
        try (Arena a = Arena.ofConfined()) {
            MemorySegment set = sigset(a, bit(sig));
            MemorySegment now = a.allocate(16); // struct timespec {0, 0}: only what is pending
            MemorySegment state = a.allocate(CAPTURE);
            do {
                got = (int) Libc.SIGTIMEDWAIT.invokeExact(state, set, MemorySegment.NULL, now);
            } while (got < 0 && (int) ERRNO.get(state, 0L) == EINTR);
        } catch (Throwable t) {
            throw new IllegalStateException("sigtimedwait(" + sig + ") downcall failed", t);
        }
        return got == sig;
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
     * An embedding host: reads a signal's inherited disposition, once. gc's {@code sigInitIgnored}:
     * a process started with SIGHUP or SIGINT ignored ({@code nohup}) counts them as ignored until
     * the program asks for them, and they go back to ignored when it stops asking. The disposition
     * is read by swapping a handler in and out again: a signal arriving meanwhile reaches {@link
     * #deliver}, which waits for this monitor and then does what gc would. (A process of its own
     * read every one at the start.) Guarded by {@code this}.
     */
    private void probe(int sig, sun.misc.Signal s) {
        if (((probed | LEFT_ALONE) & bit(sig)) != 0 || s == null) {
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
     * The signals a child process keeps ignored if this process ignores them now (bit {@code s -
     * 1}); every other one starts with its default, as gc's {@code clearSignalHandlers} and exec
     * leave them. The caller holds this monitor until the child exists, so that no probe is half
     * done.
     */
    long childKeeps() {
        assert Thread.holdsLock(this);
        return INHERITABLE | ignored & ~NOT_IGNORABLE;
    }

    /**
     * The signals a child process starts with blocked: in a process of its own those of the mask it
     * started with that gc keeps ({@link #NOT_BLOCKABLE}), else none.
     */
    long childMask() {
        assert Thread.holdsLock(this);
        return startedBlocked & ~NOT_BLOCKABLE;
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

    /** A process of its own: the kernel disposition of {@code sig}, kept in {@link #kernelIgnored}. Guarded by this. */
    private void setKernel(int sig, long disposition) {
        setNative(sig, disposition);
        kernelIgnored = disposition == SIG_IGN ? kernelIgnored | bit(sig) : kernelIgnored & ~bit(sig);
    }

    /**
     * A signal set of this thread's {@code /proc} status, bit {@code s - 1}: {@code SigBlk}, the
     * signals it blocks, or {@code SigIgn}, those the process ignores.
     */
    private static long procMask(String field) {
        try {
            for (String line : Files.readAllLines(Path.of("/proc/thread-self/status"))) {
                if (line.startsWith(field + ":")) {
                    return Long.parseUnsignedLong(line.substring(field.length() + 1).trim(), 16);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        throw new IllegalStateException("no " + field + " in /proc/thread-self/status");
    }

    /** A {@code sigset_t} of {@code set}. */
    private static MemorySegment sigset(Arena a, long set) {
        MemorySegment s = a.allocate(SIGSET_BYTES); // zeroed
        s.set(ValueLayout.JAVA_LONG, 0, set);
        return s;
    }

    private String doEnable(int sig) {
        if (sig == SIGKILL || sig == SIGSTOP || sig < 1 || sig > MAX_SIGNAL) {
            return null;
        }
        if (((own ? JVM_OWNED_IN_PROCESS : JVM_OWNED) & bit(sig)) != 0) {
            String reserved = "signal " + describe(sig) + " is reserved by the JVM and cannot be delivered to Go code";
            return sig != SUSPEND ? reserved
                    : reserved + ": the JVM suspends its threads with it unless it is started with _JAVA_SR_SIGNUM=61";
        }
        if (sig == SIGPROF) { // never handed out, as under gc
            synchronized (this) {
                ignored &= ~bit(sig);
            }
            return null;
        }
        return own ? enableOwn(sig) : enableHosted(sig);
    }

    private String enableOwn(int sig) {
        if ((TERMINAL & bit(sig)) != 0) {
            return "signal " + describe(sig) + " is left to the kernel's terminal job control by graalgo "
                    + "and cannot be delivered to Go code";
        }
        if ((OWN & bit(sig)) == 0) {
            return null; // the C libraries': gc hands them to no channel
        }
        Receiver woken = null;
        boolean stops = false;
        synchronized (this) {
            // gc unblocks a held signal before it installs its handler: the one that waited takes
            // the disposition it had, handed over only if gc's handler was already there.
            boolean wasHeld = (heldPending & bit(sig)) != 0;
            heldPending &= ~bit(sig);
            if (wasHeld && (kernelIgnored & bit(sig)) == 0) {
                if ((handled & bit(sig)) != 0) {
                    pending |= bit(sig);
                    woken = receiver;
                    receiver = null;
                } else {
                    stops = sig == SIGTSTP; // the kernel's default; SIGCONT's has acted
                }
            }
            if ((kernelIgnored & bit(sig)) != 0) {
                setKernel(sig, SIG_DFL); // gc's Notify overrides an ignore, inherited or its own
            }
            handled |= bit(sig);
            asked(sig);
        }
        if (stops) {
            stop();
        }
        wake(woken);
        return null;
    }

    private String enableHosted(int sig) {
        sun.misc.Signal s = named(sig);
        if (s == null) {
            return "signal " + sig + " is not supported by graalgo in an embedding host (no JVM name)";
        }
        synchronized (this) {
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
                return "signal " + describe(sig) + " is reserved by the JVM and cannot be delivered to Go code";
            }
            asked(sig);
        }
        return null;
    }

    /** The program asked for {@code sig}, which now reaches {@link #deliver}. Guarded by this. */
    private void asked(int sig) {
        if (sig == SIGHUP || sig == SIGINT) {
            stopIgnores |= ignored & bit(sig);
        }
        wanted |= bit(sig);
        ignored &= ~bit(sig);
    }

    /** {@code signal_disable}: back to the default action, unless ignored. */
    public static void disable(int sig) {
        SIGNALS.doDisable(sig);
    }

    private void doDisable(int sig) {
        if (sig == SIGKILL || sig == SIGSTOP || sig < 1 || sig > MAX_SIGNAL) {
            return;
        }
        sun.misc.Signal s = named(sig);
        if (!own && s == null) {
            return;
        }
        synchronized (this) {
            probe(sig, s);
            // A signal that arrived while wanted stays queued: Stop's caller waits for it to be
            // handed to the channel it stopped (waitUntilIdle), as gc's does.
            wanted &= ~bit(sig);
            if ((stopIgnores & bit(sig)) == 0) {
                // The handler stays: a signal the JVM has queued for it must still reach deliver,
                // which gives it gc's default action (ends the program, or is dropped). Replacing
                // it with SIG_DFL would lose such a signal (os/signal's TestAtomicStop).
                return;
            }
            // Back to the ignore it was asked for from; gc's Ignored stays false, as it only
            // reports what the program itself ignored or what was ignored at start.
            if (own) {
                setKernel(sig, SIG_IGN);
                handled &= ~bit(sig);
            } else {
                dispose(s, sun.misc.SignalHandler.SIG_IGN);
            }
        }
    }

    /** {@code signal_ignore}: the signal does nothing, and is not queued. */
    public static void ignore(int sig) {
        SIGNALS.doIgnore(sig);
    }

    private void doIgnore(int sig) {
        if (sig < 1 || sig > MAX_SIGNAL) {
            return;
        }
        sun.misc.Signal s = named(sig);
        synchronized (this) {
            if (sig != SIGKILL && sig != SIGSTOP) {
                probe(sig, s);
            }
            wanted &= ~bit(sig);
            pending &= ~bit(sig);
            heldPending &= ~bit(sig); // the kernel drops a pending signal that becomes ignored
            ignored |= bit(sig);
            if ((LEFT_ALONE & bit(sig)) != 0 || sig == SIGKILL || sig == SIGSTOP) {
                // The JVM's own: its suspend handler drops a stray signal, and a fault signal
                // sent by kill still ends the program (limitations.md).
                return;
            }
            if ((NOT_IGNORABLE & bit(sig)) != 0) {
                if (own && sig == SIGTRAP) {
                    setNative(sig, SIG_IGN); // never reaches deliver: only this keeps a sent one from ending it
                } else if (!own && s != null) {
                    dispose(s, new Handler(sig)); // deliver drops it
                }
                return; // a process of its own: deliver drops it
            }
            if (own) {
                setKernel(sig, SIG_IGN);
                handled &= ~bit(sig);
            } else if (s == null || sig == SIGQUIT) {
                // A real-time signal has no JVM name, and the JVM refuses to hand out SIGQUIT (its
                // thread dump and attach trigger, off from here on).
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
        if (sig < 1 || sig > MAX_SIGNAL) {
            return false;
        }
        synchronized (this) {
            if (sig != SIGKILL && sig != SIGSTOP) {
                probe(sig, named(sig));
            }
            return (ignored & bit(sig)) != 0;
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
     * {@code os.sigpipe} (gc's {@code sigpipe}), after a write to a broken stdout or stderr: returns
     * whether it ends the program. It does not if SIGPIPE is ignored, or asked for: then it is
     * handed over, whatever the signal mask (one the kernel raised at the write may be held).
     */
    public static boolean brokenPipeEnds() {
        return SIGNALS.sigpipe();
    }

    private boolean sigpipe() {
        Receiver woken;
        synchronized (this) {
            if ((ignored & bit(SIGPIPE)) != 0) {
                return false;
            }
            if ((wanted & bit(SIGPIPE)) == 0) {
                return true;
            }
            pending |= bit(SIGPIPE);
            woken = receiver;
            receiver = null;
        }
        wake(woken);
        return false;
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
            setNative(sig, SIG_DFL);
            raiseHere(sig);
            // Still here: the kernel drops a defaulted signal of a container's first process. gc's
            // dieFromSignal exits with this status then.
            Runtime.getRuntime().halt(128 + sig);
        }
    }

    /**
     * Sends {@code sig} to this thread with it unblocked, so that its disposition acts before
     * this returns (the receiving thread of a process of its own blocks it), then blocks it again.
     */
    private static void raiseHere(int sig) {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment was = a.allocate(SIGSET_BYTES);
            int r = (int) Libc.PTHREAD_SIGMASK.invokeExact(SIG_UNBLOCK, sigset(a, bit(sig)), was);
            int unused = (int) Libc.RAISE.invokeExact(sig);
            r |= (int) Libc.PTHREAD_SIGMASK.invokeExact(SIG_SETMASK, was, MemorySegment.NULL);
            if (r != 0) {
                throw new IllegalStateException("pthread_sigmask failed around raise(" + sig + ")");
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("raise(" + sig + ") downcall failed", t);
        }
    }

    /**
     * gc's end for a signal of {@link #CRASHES}: its report's first line, status 2. SIGQUIT's
     * report goes on with the goroutines of the program running now, as gc's does.
     */
    private static void crash(int sig) {
        String report = switch (sig) {
            case SIGQUIT -> "SIGQUIT: quit\n" + goroutines();
            case SIGTRAP -> "SIGTRAP: trace trap";
            case SIGABRT -> "SIGABRT: abort";
            case SIGSTKFLT -> "SIGSTKFLT: stack fault";
            case SIGSYS -> "SIGSYS: bad system call";
            default -> throw new IllegalStateException("gc does not crash on signal " + sig);
        };
        ProcessHalt.report(report);
        ProcessHalt.halt(2);
    }

    /** The goroutines of the program running now, as a traceback of all of them lists them. */
    private static String goroutines() {
        SchedulerCore s = SchedulerCore.installedOrNull();
        StringBuilder sb = new StringBuilder();
        if (s != null) {
            GoProcess.otherGoroutines(s, sb); // this thread runs none of them
        }
        return sb.toString();
    }

    /**
     * The handler: queue the signal and wake the receiver. A signal that is not wanted (never
     * asked for, or the handler was still installed when {@code signal_disable} ran) takes gc's
     * default action unless ignored: those of {@link #SHUTDOWN} end the program by their own
     * signal, those of {@link #CRASHES} with status 2; the rest are dropped. In a process of its own
     * one gc has no handler for takes the kernel's default instead (SIGTSTP stops the process), and
     * one gc keeps blocked waits until asked for.
     */
    void deliver(int sig) {
        Receiver woken = null;
        boolean unwanted;
        boolean unhandled;
        synchronized (this) {
            // The kernel drops a pending stop signal when a SIGCONT is sent, and the reverse (also
            // for SIGSTOP, TTIN and TTOU, which never come here: a held SIGCONT survives them).
            if (sig == SIGCONT || sig == SIGTSTP) {
                heldPending &= ~bit(sig == SIGCONT ? SIGTSTP : SIGCONT);
            }
            if (((held & ~wanted) & bit(sig)) != 0) {
                heldPending |= bit(sig);
                return;
            }
            // Stop may have put the ignore back after the signal was already on its way; and a
            // process of its own receives a blocked signal whatever its disposition.
            unwanted = ((wanted | ignored | stopIgnores | kernelIgnored) & bit(sig)) == 0;
            unhandled = own && (handled & bit(sig)) == 0;
            if ((wanted & bit(sig)) != 0) {
                pending |= bit(sig);
                woken = receiver;
                receiver = null;
            }
        }
        if (unwanted && unhandled) {
            assert (DEFAULT_UNTIL_ASKED & bit(sig)) != 0 : sig;
            if (sig == SIGTSTP) {
                stop();
            }
        } else if (unwanted && (SHUTDOWN & bit(sig)) != 0) {
            dieOf(sig);
        } else if (unwanted && (CRASHES & bit(sig)) != 0) {
            crash(sig);
        }
        wake(woken);
    }

    /**
     * SIGTSTP's default: stops the process until a SIGCONT. The kernel drops a pending SIGCONT when
     * a stop signal is sent, as it drops a pending stop signal when a SIGCONT is: one that came
     * after the SIGTSTP (taken here first) cancels the stop. (One sent between the look and the
     * raise is dropped by it, and the process stays stopped: a short window, microseconds, longer
     * across a pause of the JVM's.)
     */
    private void stop() {
        if (takePending(SIGCONT)) {
            deliver(SIGCONT);
        } else {
            raiseHere(SIGTSTP); // SIG_DFL
        }
    }

    private static void wake(Receiver woken) {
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
                    int sig = lowest(ready);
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

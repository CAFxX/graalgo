package graalgo.syscall;

import graalgo.sched.SchedulerCore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The signal dispositions of a JVM that no launcher set up, as an embedding host's: it suspends
 * its threads with SIGUSR2 unless the environment of the test run says otherwise. A process of its
 * own (graalgo-bundle-run's) is tested by {@code test/m1d/programs/sys_signal.go} against gc.
 */
public final class SignalsTest {
    private static final int SIGPIPE = 13;
    private static final int SIGCONT = 18;
    private static final int SIGTSTP = 20;
    private static final int SUSPEND = Signals.suspendSignal(System.getenv("_JAVA_SR_SIGNUM"));

    /**
     * gc keeps an inherited ignore of SIGHUP and SIGINT only (sigInstallGoHandler) and installs its
     * handler over any other. The launcher stub hides this from programs run as processes; an
     * embedding host does not. (SIGHUP stays ignored in this JVM: the JDK cannot put a handler back
     * over SIG_IGN.)
     */
    public void testOnlySighupAndSigintStayIgnored() {
        String[] names = {"HUP", "USR1", "WINCH", "XCPU"};
        for (String name : names) {
            sun.misc.Signal s = new sun.misc.Signal(name);
            sun.misc.SignalHandler old = sun.misc.Signal.handle(s, sun.misc.SignalHandler.SIG_IGN);
            try {
                if (Signals.ignored(s.getNumber()) != name.equals("HUP")) {
                    throw new AssertionError("SIG" + name + " found ignored: Ignored() = " + !name.equals("HUP"));
                }
            } finally {
                sun.misc.Signal.handle(s, old);
            }
        }
    }

    /** ILL, BUS, FPE, SEGV and the suspend signal cannot be asked for: the refusal says so. */
    public void testTheJvmsSignalsAreRefused() {
        for (int sig : new int[] {4, 7, 8, 11, SUSPEND}) {
            long handled = disposition("SigCgt:", sig);
            String refused = Signals.enable(sig);
            check(refused != null && refused.startsWith("signal " + sig + " "), "enable(" + sig + ") = " + refused);
            check(disposition("SigCgt:", sig) == handled, "enable(" + sig + ") changed the JVM's handler");
        }
        check(Signals.enable(SUSPEND).contains("_JAVA_SR_SIGNUM"), "the suspend signal's refusal names the way out");
    }

    /** Ignore, Ignored and Reset of them, and of the JDK's thread interrupt, change no handler. */
    public void testTheJvmsHandlersSurviveIgnoreAndReset() {
        for (int sig : new int[] {4, 7, 8, 11, SUSPEND, 62}) {
            long handled = disposition("SigCgt:", sig);
            long ignored = disposition("SigIgn:", sig);
            Signals.ignored(sig);
            Signals.ignore(sig);
            check(Signals.ignored(sig), "Ignored(" + sig + ") after Ignore");
            Signals.disable(sig);
            check(disposition("SigCgt:", sig) == handled && disposition("SigIgn:", sig) == ignored,
                    "Ignore changed the disposition of signal " + sig);
        }
    }

    public void testSuspendSignalAsHotSpotReadsIt() {
        // As measured on HotSpot, by the handlers its JVM has with each value.
        String[][] cases = {{null, "12"}, {"61", "61"}, {"16", "16"}, {"64", "64"}, {"061", "61"}, {"0x3d", "61"},
            {"0X3D", "61"}, {"11", "12"}, {"65", "12"}, {"99999999999999999999", "12"}, {"-1", "12"}, {"+61", "12"},
            {" 61", "12"}, {"61k", "12"}, {"0x", "12"}, {"", "12"}, {"SIGUSR1", "12"},
            // Leading zeros do not count against the number's size.
            {"0000000061", "61"}, {"0x0000003d", "61"}, {"00000000000000000000000061", "61"},
            {"0x000000000000000000003D", "61"}, {"0000000000", "12"}, {"000000000000000000099999999999", "12"},
            {"0x00000000ffffffff", "12"}};
        for (String[] c : cases) {
            check(Signals.suspendSignal(c[0]) == Integer.parseInt(c[1]), "_JAVA_SR_SIGNUM=" + c[0]);
        }
    }

    /**
     * The receiver of a program that ended stays registered: a later one takes its place, and a
     * signal then wakes that one (an embedding host's second program, BUG-0385).
     */
    public void testAnEndedProgramsReceiverGivesWay() throws Exception {
        int sigwinch = 28;
        check(Signals.enable(sigwinch) == null, "SIGWINCH is the program's");
        SchedulerCore prev = SchedulerCore.install(null);
        try {
            SchedulerCore first = program();
            awaitReceiver(first, new CompletableFuture<>());
            end(first);

            SchedulerCore second = program();
            CompletableFuture<Integer> got = new CompletableFuture<>();
            awaitReceiver(second, got);
            Signals.SIGNALS.deliver(sigwinch);
            check(got.get(20, TimeUnit.SECONDS) == sigwinch, "the second program received it");

            // One that arrives after the last program ended, its receiver parked, wakes nobody.
            awaitReceiver(second, new CompletableFuture<>());
            end(second);
            Signals.SIGNALS.deliver(sigwinch);

            SchedulerCore third = program();
            CompletableFuture<Integer> pending = new CompletableFuture<>();
            third.spawn(() -> pending.complete(Signals.recv()));
            check(pending.get(20, TimeUnit.SECONDS) == sigwinch, "it stayed pending");
            end(third);
        } finally {
            SchedulerCore.install(prev);
            Signals.disable(sigwinch);
        }
    }

    /** The installed, running scheduler of a new program. */
    private static SchedulerCore program() {
        SchedulerCore s = new SchedulerCore(1, SchedulerCore.DEFAULT_QUANTUM_NANOS);
        s.start();
        SchedulerCore.install(s);
        return s;
    }

    private static void end(SchedulerCore s) throws InterruptedException {
        check(s.terminate(10_000).isEmpty(), "carriers stopped");
        SchedulerCore.install(null);
    }

    /** Starts a goroutine that receives one signal into {@code got}; returns once it is registered. */
    private static void awaitReceiver(SchedulerCore s, CompletableFuture<Integer> got) throws Exception {
        s.spawn(() -> {
            try {
                got.complete(Signals.recv());
            } catch (RuntimeException e) {
                got.completeExceptionally(e);
            }
        });
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20); // only bounds a failure
        while (!Signals.SIGNALS.receives(s)) {
            if (got.isDone()) {
                got.get(); // its failure
            }
            check(System.nanoTime() < deadline, "no receiver");
            Thread.onSpinWait();
        }
    }

    /**
     * If the raise returns, the process still ends, with the status a shell reports for the signal:
     * the first process of a container ignores a signal with the default disposition (gc's
     * dieFromSignal exits so too). SIGWINCH's default, to do nothing, shows it without a container.
     * The child JVMs have -Xrs and the launcher's signals blocked, as graalgo-bundle-run starts
     * them: one is a process of its own, and the raise unblocks the signal, as its receiving thread
     * needs; one leaves SIGUSR1 unblocked, and {@link Signals#ownProcess} refuses it; one stops for
     * a SIGTSTP held since its start and then asked for only if no SIGCONT came after it (a failure
     * leaves it stopped: the wait bounds it).
     */
    public void testDeathBySignalEndsTheProcessEvenIfTheRaiseReturns() throws Exception {
        List<Process> children = new ArrayList<>();
        // The stop child is a background job: on a terminal with tostop its output would stop it.
        Path stopLog = Files.createTempFile("signals-stop", ".log");
        try {
            children.add(launched(0, "own").inheritIO().start());
            children.add(launched(1L << (10 - 1), "partial").inheritIO().start());
            children.add(launched(0, "stop").redirectErrorStream(true).redirectOutput(stopLog.toFile()).start());
            for (Process p : children) {
                boolean ended = p.waitFor(60, TimeUnit.SECONDS);
                String log = p == children.get(2) ? "; its output: " + new String(Files.readAllBytes(stopLog), java.nio.charset.StandardCharsets.ISO_8859_1) : "";
                check(ended, "the child JVM ended" + log);
                check(p.exitValue() == 128 + 28, "exit status " + p.exitValue() + log);
            }
        } finally {
            for (Process p : children) {
                p.destroyForcibly(); // a stopped one too: SIGKILL ends it
            }
            Files.deleteIfExists(stopLog);
        }
    }

    /**
     * A child JVM running {@link #main} with {@code mode}, to start as the launcher would but with
     * {@code unblocked}; the program counts as started with SIGTSTP and SIGPIPE blocked.
     */
    private static ProcessBuilder launched(long unblocked, String mode) {
        StringBuilder blocked = new StringBuilder();
        for (long rest = Signals.LAUNCHER_BLOCKED & ~unblocked; rest != 0; rest &= rest - 1) {
            blocked.append(blocked.isEmpty() ? "" : ",").append(Signals.lowest(rest));
        }
        return new ProcessBuilder("env", "--block-signal=" + blocked,
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xrs",
                "-Xmx64m", "-XX:TieredStopAtLevel=1", "--enable-native-access=ALL-UNNAMED",
                "-Dgraalgo.signals.blocked=" + Long.toHexString(1L << (SIGTSTP - 1) | 1L << (SIGPIPE - 1)),
                "-cp", System.getProperty("java.class.path"), SignalsTest.class.getName(), mode);
    }

    /** libc's {@code name}, of {@code fd}. */
    private static MethodHandle libc(String name, FunctionDescriptor fd) {
        Linker linker = Linker.nativeLinker();
        return linker.downcallHandle(linker.defaultLookup().find(name).orElseThrow(), fd);
    }

    /** libc's {@code name(int, int)}: {@code setpgid}, {@code kill}. */
    private static int libc(String name, int a, int b) throws Throwable {
        FunctionDescriptor fd = FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT);
        return (int) libc(name, fd).invokeExact(a, b);
    }

    /**
     * The children of the test above. A process of its own refuses the signals it leaves to the
     * JVM (SIGTRAP) and to the kernel (SIGTTIN, SIGTTOU), and takes the others.
     */
    public static void main(String[] args) throws Throwable {
        if (args[0].equals("stop")) {
            // The kernel drops SIGTSTP's stop in an orphaned process group, which this JVM's may be
            // (a container, setsid): one of its own, whose parent is in another, is not. And
            // SIGTSTP's default, which the runner may have left ignored.
            int pid = (int) ProcessHandle.current().pid();
            MethodHandle signal = libc("signal",
                    FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG));
            if (libc("setpgid", 0, 0) != 0 || (long) signal.invokeExact(SIGTSTP, 0L) == -1L) { // SIG_DFL
                System.exit(6);
            }
            // No receiving thread: signals sent to the process stay pending until taken here.
            Signals.SIGNALS.takeProcess();
            Signals.SIGNALS.deliver(SIGTSTP); // held: it waits for being asked for
            if (libc("kill", pid, SIGCONT) != 0 || disposition("ShdPnd:", SIGCONT) == 0) {
                System.exit(7);
            }
            // Asked for, it takes the default it waited with, which the SIGCONT sent after it cancels.
            if (Signals.enable(SIGTSTP) != null || disposition("ShdPnd:", SIGCONT) != 0) {
                System.exit(8);
            }
            // A held SIGPIPE sent to the process, not raised at this thread's failed write, stays.
            if (libc("kill", pid, SIGPIPE) != 0) {
                System.exit(9);
            }
            Signals.afterFailedCall(32); // EPIPE
            if (disposition("ShdPnd:", SIGPIPE) == 0) {
                System.exit(10);
            }
            Signals.dieOf(28);
        }
        try {
            Signals.ownProcess();
            if (args[0].equals("partial")) {
                System.exit(3);
            }
        } catch (IllegalStateException e) {
            if (args[0].equals("own") || !e.getMessage().endsWith("does not block signal 10 (SIGUSR1)")) {
                e.printStackTrace();
                System.exit(4);
            }
        }
        if (args[0].equals("own")) {
            String trap = Signals.enable(5);
            String ttin = Signals.enable(21);
            String ttou = Signals.enable(22);
            if (trap == null || !trap.contains("reserved by the JVM") || ttin == null
                    || !ttin.contains("terminal job control") || ttou == null || Signals.enable(10) != null) {
                System.err.println("refusals: " + trap + " / " + ttin + " / " + ttou);
                System.exit(5);
            }
        }
        Signals.dieOf(28);
        System.exit(0);
    }

    /** A JVM no launcher started is no process of its own: refused, and its SIGTERM handler is kept. */
    public void testOwnProcessNeedsTheLaunchersJvm() {
        long handled = disposition("SigCgt:", 15);
        try {
            Signals.ownProcess();
        } catch (IllegalStateException e) {
            check(e.getMessage().endsWith("has no -Xrs"), e.getMessage());
            check(disposition("SigCgt:", 15) == handled, "the check changed the SIGTERM handler");
            check(Signals.enable(3) != null, "SIGQUIT stays the JVM's");
            return;
        }
        throw new AssertionError("ownProcess accepted a JVM whose signals are not blocked");
    }

    /** graalgo-bundle-run blocks exactly the signals a process of its own expects blocked. */
    public void testTheLauncherBlocksWhatAProcessOfItsOwnTakes() throws Exception {
        String script = Files.readString(launcher());
        Matcher m = Pattern.compile("--block-signal=([0-9,]+)").matcher(script);
        check(m.find(), "graalgo-bundle-run has no --block-signal list");
        long set = 0;
        for (String n : m.group(1).split(",")) {
            set |= 1L << (Integer.parseInt(n) - 1);
        }
        check(set == Signals.LAUNCHER_BLOCKED, "the launcher blocks " + Long.toHexString(set) + ", Signals expects "
                + Long.toHexString(Signals.LAUNCHER_BLOCKED));
        check(!m.find(), "graalgo-bundle-run has a second --block-signal list");
    }

    /**
     * graalgo-bundle-run, found above this class's class directory: every runner of the class (the
     * module's, the pin audit's child JVM) runs it from the checkout it was compiled in.
     */
    private static Path launcher() throws Exception {
        Path dir = Path.of(SignalsTest.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        for (; dir != null; dir = dir.getParent()) {
            Path script = dir.resolve("internal/backend/graalgo-bundle-run");
            if (Files.isRegularFile(script)) {
                return script;
            }
        }
        throw new IllegalStateException("no internal/backend/graalgo-bundle-run above " + SignalsTest.class
                .getProtectionDomain().getCodeSource().getLocation());
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
    }

    /** Bit {@code sig - 1} of a mask line of /proc/self/status. */
    private static long disposition(String line, int sig) {
        try {
            for (String l : Files.readAllLines(Path.of("/proc/self/status"))) {
                if (l.startsWith(line)) {
                    return Long.parseUnsignedLong(l.substring(line.length()).trim(), 16) >>> (sig - 1) & 1;
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        throw new IllegalStateException("no " + line + " in /proc/self/status");
    }
}

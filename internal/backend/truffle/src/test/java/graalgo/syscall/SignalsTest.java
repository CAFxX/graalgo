package graalgo.syscall;

import graalgo.sched.SchedulerCore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * The signal dispositions of a JVM that no launcher set up, as an embedding host's: it suspends
 * its threads with SIGUSR2 unless the environment of the test run says otherwise.
 */
public final class SignalsTest {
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
            {" 61", "12"}, {"61k", "12"}, {"0x", "12"}, {"", "12"}, {"SIGUSR1", "12"}};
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
     */
    public void testDeathBySignalEndsTheProcessEvenIfTheRaiseReturns() throws Exception {
        Process p = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx64m", "-XX:TieredStopAtLevel=1", "--enable-native-access=ALL-UNNAMED",
                "-cp", System.getProperty("java.class.path"), SignalsTest.class.getName()).inheritIO().start();
        check(p.waitFor(60, TimeUnit.SECONDS), "the child JVM ended");
        check(p.exitValue() == 128 + 28, "exit status " + p.exitValue());
    }

    /** The child of the test above. */
    public static void main(String[] args) {
        Signals.dieOf(28);
        System.exit(0);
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

package graalgo.syscall;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The signal dispositions of a JVM that no launcher set up, as an embedding host's: this JVM
 * suspends its threads with SIGUSR2.
 */
public final class SignalsTest {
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
        for (int sig : new int[] {4, 7, 8, 11, 12}) {
            long handled = disposition("SigCgt:", sig);
            String refused = Signals.enable(sig);
            check(refused != null && refused.startsWith("signal " + sig + " "), "enable(" + sig + ") = " + refused);
            check(disposition("SigCgt:", sig) == handled, "enable(" + sig + ") changed the JVM's handler");
        }
        check(Signals.enable(12).contains("_JAVA_SR_SIGNUM"), "the suspend signal's refusal names the way out");
    }

    /** Ignore, Ignored and Reset of them, and of the JDK's thread interrupt, change no handler. */
    public void testTheJvmsHandlersSurviveIgnoreAndReset() {
        for (int sig : new int[] {4, 7, 8, 11, 12, 62}) {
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
        String[][] cases = {{null, "12"}, {"61", "61"}, {"16", "16"}, {"64", "64"}, {"11", "12"}, {"65", "12"},
            {"-1", "12"}, {"", "12"}, {"SIGUSR1", "12"}};
        for (String[] c : cases) {
            check(Signals.suspendSignal(c[0]) == Integer.parseInt(c[1]), "_JAVA_SR_SIGNUM=" + c[0]);
        }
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

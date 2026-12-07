package graalgo.syscall;

/**
 * Which ignored dispositions found in the process count as {@code signal.Ignored}: gc keeps an
 * inherited ignore of SIGHUP and SIGINT only (sigInstallGoHandler) and installs its handler over
 * any other. The launcher stub hides this from programs run as processes; an embedding host does
 * not. (SIGHUP stays ignored in this JVM: the JDK cannot put a handler back over SIG_IGN.)
 */
public final class SignalsTest {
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
}

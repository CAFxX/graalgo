import graalgo.launcher.BundleMain;
import graalgo.launcher.GoPolyglot;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.io.ByteSequence;

/**
 * A Java application that runs a compiled Go program in a polyglot context,
 * once per scenario, and observes how it ended. Usage: {@code Host <program
 * linked by graalgo build>}.
 *
 * <p>What this shows: the Go language is a Truffle language ("go"); an
 * embedder builds a context, evaluates the program's bundle, and gets the
 * status back: the eval's result when {@code main} returns, a
 * {@link PolyglotException} with {@code isExit()} when the program exits or
 * panics. What it does not show yet is calling into the program, or capturing
 * its output (see README): the last line of each scenario pins the second one
 * so that fixing it fails this example's gate instead of going unnoticed.
 */
public final class Host {
    private Host() {}

    /** Runs the program with os.Args = {exe, args...}; returns its exit status. */
    static int run(Source program, String exe, ByteArrayOutputStream contextOut, String... args) {
        String[] argv = new String[args.length + 1];
        argv[0] = exe;
        System.arraycopy(args, 0, argv, 1, args.length);
        // GoPolyglot is the launchers' own builder: threads for goroutines,
        // native access for system calls, the process environment.
        try (Context context = GoPolyglot.newContextBuilder(1, argv).out(contextOut).build()) {
            return context.eval(program).asInt();
        } catch (PolyglotException e) {
            if (!e.isExit()) {
                throw e;
            }
            return e.getExitStatus();
        }
    }

    public static void main(String[] args) throws IOException {
        String exe = args[0];
        Source program = Source.newBuilder("go", ByteSequence.create(BundleMain.readBundle(exe)), exe)
                .mimeType("application/x-graalgo-bundle").buildLiteral();
        String[][] scenarios = {
            {"Ada", "Grace"},
            {"exit", "3"},
            {"panic"},
        };
        for (String[] scenario : scenarios) {
            // The program writes to this process's descriptor 1, as under gc.
            System.out.println("host: running greeter " + String.join(" ", scenario));
            System.out.flush();
            ByteArrayOutputStream contextOut = new ByteArrayOutputStream();
            int status = run(program, exe, contextOut, scenario);
            System.out.println("host: greeter ended with status " + status);
            // BUG-0240: the program's system calls write to descriptor 1, not
            // to the context's stream, so this is 0 where it should be the
            // size of its output.
            System.out.println("host: the context's out stream captured " + contextOut.size() + " bytes");
            System.out.flush();
        }
    }
}

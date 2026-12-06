import graalgo.launcher.BundleMain;
import graalgo.launcher.GoPolyglot;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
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
 * panics. The program's standard output and error are the context's streams
 * ({@code Context.Builder.out}/{@code err}): the host captures them and prints
 * what it got. Calling into the program is embed-go-calls.
 */
public final class Host {
    private Host() {}

    /** Runs the program with os.Args = {exe, args...}; returns its exit status. */
    static int run(Source program, String exe, ByteArrayOutputStream contextOut, ByteArrayOutputStream contextErr,
            String... args) {
        String[] argv = new String[args.length + 1];
        argv[0] = exe;
        System.arraycopy(args, 0, argv, 1, args.length);
        // GoPolyglot is the launchers' own builder: threads for goroutines,
        // native access for system calls, the process environment.
        try (Context context = GoPolyglot.newContextBuilder(1, argv).out(contextOut).err(contextErr).build()) {
            return context.eval(program).asInt();
        } catch (PolyglotException e) {
            if (!e.isExit()) {
                throw e;
            }
            return e.getExitStatus();
        }
    }

    private static String firstLine(ByteArrayOutputStream captured) {
        return captured.toString(StandardCharsets.UTF_8).lines().findFirst().orElse("(nothing)");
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
            System.out.println("host: running greeter " + String.join(" ", scenario));
            ByteArrayOutputStream contextOut = new ByteArrayOutputStream();
            ByteArrayOutputStream contextErr = new ByteArrayOutputStream();
            int status = run(program, exe, contextOut, contextErr, scenario);
            System.out.println("host: greeter ended with status " + status);
            // The program's stdout and stderr, captured by the context (of a
            // panic's report, its first line: "panic: " and the value).
            System.out.println("host: captured out: " + firstLine(contextOut));
            System.out.println("host: captured err: " + firstLine(contextErr));
        }
    }
}

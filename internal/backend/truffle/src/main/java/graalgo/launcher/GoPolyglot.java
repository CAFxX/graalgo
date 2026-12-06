package graalgo.launcher;

import graalgo.language.GoLanguage;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.EnvironmentAccess;

/**
 * The launchers' polyglot embedding of the Go language (truffle-design §2, TR-1): one
 * {@link Context} per program run, the linked bundle as a byte {@link org.graalvm.polyglot.Source}.
 * {@code Context.eval} runs the program and returns its exit status.
 */
public final class GoPolyglot {
    private GoPolyglot() {}

    /**
     * The launchers' context for one program run: the program's descriptors 0–2 are the
     * process's own ({@code go.Stdio=process}), exactly as a gc binary's (terminals, inheritance
     * by children, the batch runner's {@code dup2} between programs).
     *
     * @param gomaxprocs initial GOMAXPROCS ({@code <= 0}: one per CPU)
     * @param argv the program's {@code os.Args} ({@code argv[0]} absolute)
     */
    public static Context newContext(int gomaxprocs, String[] argv) {
        return newContextBuilder(gomaxprocs, argv).option("go.Stdio", "process").build();
    }

    /**
     * A builder for embedders (streams, tools): the program's standard descriptors are the
     * context's {@code in}/{@code out}/{@code err} (the process's by default; ADR-0025 S1).
     */
    public static Context.Builder newContextBuilder(int gomaxprocs, String[] argv) {
        return Context.newBuilder(GoLanguage.ID)
                // Goroutines are polyglot threads (§2.6).
                .allowCreateThread(true)
                // System calls are Panama downcalls (graalgo.syscall).
                .allowNativeAccess(true)
                // A program sees its process's environment, as under gc.
                .allowEnvironmentAccess(EnvironmentAccess.INHERIT)
                // Virtual polyglot threads are experimental upstream; the
                // first one would print a warning on the program's stderr.
                // The switch itself is an experimental engine option.
                .allowExperimentalOptions(true)
                .option("engine.WarnVirtualThreadSupport", "false")
                .option("go.Gomaxprocs", Integer.toString(Math.max(0, gomaxprocs)))
                .arguments(GoLanguage.ID, argv)
                .in(System.in)
                .out(System.out)
                .err(System.err);
    }
}

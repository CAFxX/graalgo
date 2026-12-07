package graalgo.launcher;

import graalgo.language.GoLanguage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.EnvironmentAccess;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.io.ByteSequence;

/**
 * Embeds test/m1r/env/probe.go under three environment policies (BUG-0202): nothing allowed (the
 * program sees no variable, of the host's or of {@code GODEBUG}'s kind), only the embedder's own
 * variables (the program sees exactly those, and the runtime obeys them), and the launchers'
 * inheritance (the host's block, in the kernel's order, as under gc). Under one of them its
 * standard error is a stream that fails: as under gc, which ignores a failed write, the program
 * runs to its panic and exits 2. {@link CrashProbe} then has the program die with a crash file.
 *
 * <p>Usage: {@code EnvProbe <linked executable>}.
 */
public final class EnvProbe {
    private EnvProbe() {}

    private static final Map<String, String> OWN = Map.of(
            "GRAALGO_PROBE", "v=é", "GOROOT", "/embedder/goroot", "GODEBUG", "panicnil=1", "GOTRACEBACK", "all");

    public static void main(String[] args) throws IOException {
        if (args.length != 1) {
            throw new IllegalArgumentException("usage: EnvProbe <linked executable>");
        }
        Source source = Source.newBuilder(GoLanguage.ID, ByteSequence.create(BundleMain.readBundle(args[0])), args[0])
                .mimeType(GoLanguage.BUNDLE_MIME).buildLiteral();

        Run none = run(source, args[0], EnvironmentAccess.NONE, Map.of());
        // (runtime.GOROOT falls back to the toolchain's, which is not the environment's.)
        check(none.status == 0 && none.err.startsWith("home false\ngoroot ") && none.err.endsWith("\npanicnil false\n")
                && none.err.lines().count() == 3, "no variable is allowed: " + none);

        Run only = run(source, args[0], EnvironmentAccess.NONE, OWN);
        check(only.status == 0 && only.err.equals(String.join("\n", "env GODEBUG=panicnil=1", "env GOROOT=/embedder/goroot",
                "env GOTRACEBACK=all", "env GRAALGO_PROBE=v=é", "home false", "goroot /embedder/goroot",
                "panicnil true") + "\n"), "the embedder's variables alone: " + only);
        Run report = run(source, args[0], EnvironmentAccess.NONE, OWN, "report");
        check(report.status == 2 && report.err.contains("panic: report")
                && report.err.lines().filter(l -> l.startsWith("goroutine ")).count() == 2,
                "GOTRACEBACK=all of the policy lists the other goroutine: " + report);

        OutputStream broken = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("broken");
            }
        };
        int lost = status(source, args[0], EnvironmentAccess.NONE, OWN, broken, "report");
        check(lost == 2, "a failing standard error changes nothing but the output: status " + lost);

        List<String> inherited = new ArrayList<>();
        for (String kv : Files.readString(Path.of("/proc/self/environ")).split("\0")) {
            inherited.add("env " + kv);
        }
        Run host = run(source, args[0], EnvironmentAccess.INHERIT, Map.of());
        check(host.status == 0 && host.err.startsWith(String.join("\n", inherited) + "\nhome "),
                "the inherited environment is the host's block, in order: " + host);
        CrashProbe.check(source, args[0]);
        System.exit(0);
    }

    private record Run(int status, String err) {
        /**
         * The variables' names and the program's other own lines only: the host's environment
         * may hold secrets (in values of many lines, too), and failures reach CI logs.
         */
        @Override
        public String toString() {
            return "status " + status + ", stderr:\n" + err.lines()
                    .map(l -> l.startsWith("env ") ? l.replaceFirst("=.*", "=...")
                            : l.matches("(home|goroot|panicnil|panic:|goroutine) .*") ? l : "...")
                    .collect(Collectors.joining("\n"));
        }
    }

    private static Run run(Source source, String exe, EnvironmentAccess access, Map<String, String> own,
            String... args) {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int status = status(source, exe, access, own, err, args);
        return new Run(status, err.toString(StandardCharsets.UTF_8));
    }

    static int status(Source source, String exe, EnvironmentAccess access, Map<String, String> own,
            OutputStream err, String... args) {
        List<String> argv = new ArrayList<>(List.of(exe));
        argv.addAll(List.of(args));
        try (Context context = GoPolyglot.newContextBuilder(2, argv.toArray(String[]::new))
                .allowEnvironmentAccess(access).environment(own).err(err).build()) {
            return context.eval(source).asInt();
        } catch (PolyglotException e) {
            if (!e.isExit()) {
                throw e;
            }
            return e.getExitStatus();
        }
    }

    static void check(boolean ok, String what) {
        if (!ok) {
            System.err.println("env-probe: " + what);
            System.exit(1);
        }
    }
}

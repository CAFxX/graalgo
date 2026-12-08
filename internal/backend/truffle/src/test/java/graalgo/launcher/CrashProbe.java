package graalgo.launcher;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.graalvm.polyglot.EnvironmentAccess;
import org.graalvm.polyglot.Source;

/**
 * {@code runtime/debug.SetCrashOutput} (BUG-0284): the ways test/m1r/env/probe.go dies, one
 * context each. The file holds the tail of standard error that starts where gc starts copying:
 * a whole panic or signal report, a throw without its {@code fatal error:} lines, nothing of
 * what the program printed before, and nothing once the output is reset. Run by
 * {@link EnvProbe}, in its JVM and on its program.
 */
final class CrashProbe {
    private CrashProbe() {}

    /**
     * A way to die, what its crash file starts with (empty: an empty file), and whether the
     * report is on the context's standard error: the scheduler's own reports go to the JVM's
     * (BUG-0336). A stack overflow is not here: its report is the scheduler's, as a deadlock's
     * is, and an embedded one costs a minute of unwinding.
     */
    private record Death(String mode, String starts, boolean onContextErr) {}

    private static final List<Death> DEATHS = List.of(
            new Death("panic", "panic: loud error\n\ngoroutine ", true),
            new Death("unlock", "\ngoroutine ", true),
            new Death("deadlock", "\ngoroutine ", false),
            new Death("goexit", "", false),
            new Death("breakpoint", "SIGTRAP: trace trap\n", true),
            new Death("reset", "", true));

    static void check(Source source, String exe) throws IOException {
        Path file = Files.createTempFile("crash", "out");
        try {
            for (Death death : DEATHS) {
                Files.writeString(file, "");
                ByteArrayOutputStream err = new ByteArrayOutputStream();
                int status = EnvProbe.status(source, exe, EnvironmentAccess.NONE, Map.of(), err,
                        death.mode, file.toString());
                String stderr = err.toString(StandardCharsets.UTF_8);
                String copy = Files.readString(file);
                boolean expected = death.starts.isEmpty() ? copy.isEmpty()
                        : copy.startsWith(death.starts) && (!death.onContextErr || stderr.endsWith(copy));
                EnvProbe.check(status == 2 && stderr.startsWith("before\n") && expected,
                        "crash output of " + death.mode + ": status " + status + ", copy:\n" + copy
                                + "\nstderr:\n" + stderr);
            }
            // A standard error that throws what no stream may: the report still ends, with its
            // copy and its exit status.
            Files.writeString(file, "");
            OutputStream thrower = new OutputStream() {
                @Override
                public void write(int b) {
                    write(new byte[] {(byte) b}, 0, 1);
                }

                @Override
                public void write(byte[] b, int off, int len) {
                    if (new String(b, off, len, StandardCharsets.UTF_8).startsWith("panic: ")) {
                        throw new AssertionError("thrown by the stream");
                    }
                }
            };
            int status = EnvProbe.status(source, exe, EnvironmentAccess.NONE, Map.of(), thrower,
                    "panic", file.toString());
            String copy = Files.readString(file);
            EnvProbe.check(status == 2 && copy.startsWith("panic: loud error\n"),
                    "crash output past a throwing stderr: status " + status + ", copy:\n" + copy);
        } finally {
            Files.delete(file);
        }
    }
}

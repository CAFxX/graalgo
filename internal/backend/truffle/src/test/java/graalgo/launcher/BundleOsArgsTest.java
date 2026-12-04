package graalgo.launcher;

import graalgo.test.Bundles;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

/**
 * The process view of linked programs: {@code os.Args} is what gc's is (the {@code argv[0]} the
 * program was invoked with, then every argument verbatim), both in a process of its own and in
 * the batch runner's shared JVM, where nothing of one program's environment reaches the next
 * (B-02 on the new path; v1's launcher: {@link LauncherOsArgsTest}).
 */
public final class BundleOsArgsTest {

    /** Prints os.Args[0], len(os.Args)-1, then os.Args[1:] one per line. */
    private static final String ARGS_PROG = """
            package main

            import "os"

            func main() {
            \tprintln(os.Args[0], len(os.Args)-1)
            \tfor _, a := range os.Args[1:] {
            \t\tos.Stdout.WriteString(a + "\\n")
            \t}
            }
            """;

    /** Dirties the process environment: sets a mark, then clears everything. */
    private static final String DIRTY_PROG = """
            package main

            import "os"

            func main() {
            \tos.Setenv("B02_BATCH_MARK", "leak")
            \tos.Clearenv()
            \tos.Stdout.WriteString("dirtied\\n")
            }
            """;

    /** Reports what an earlier program's environment changes left behind. */
    private static final String CLEAN_PROG = """
            package main

            import "os"

            func main() {
            \t_, marked := os.LookupEnv("B02_BATCH_MARK")
            \tos.Stdout.WriteString(os.Args[0])
            \tif os.Getenv("PATH") == "" || marked {
            \t\tos.Stdout.WriteString(" FAIL: environment leaked")
            \t}
            \tos.Stdout.WriteString("\\n")
            }
            """;

    private static Path source(Path dir, String name, String text) throws IOException {
        return Files.writeString(dir.resolve(name + ".go"), text, StandardCharsets.UTF_8);
    }

    private static void check(String want, String got, String what) {
        if (!want.equals(got)) {
            throw new AssertionError(what + ": want <" + want + "> got <" + got + ">");
        }
    }

    private static void run(Bundles b, String argv0, String wantStdout, String wantStderr, String... args)
            throws Exception {
        Bundles.Result r = b.run(argv0, Map.of(), args);
        if (r.exit() != 0) {
            throw new AssertionError(argv0 + ": exit " + r.exit() + "\n" + r.stderr());
        }
        check(wantStdout, r.stdout(), argv0 + " stdout");
        check(wantStderr, r.stderr(), argv0 + " stderr");
    }

    public void testOsArgsAndBatchIsolation() throws Exception {
        Path src = Files.createTempDirectory("osargs-src-");
        List<Path> programs = List.of(source(src, "args", ARGS_PROG), source(src, "dirty", DIRTY_PROG),
                source(src, "clean", CLEAN_PROG));
        try (Bundles b = Bundles.build(programs)) {
            run(b, "./args", "", "./args 0\n");
            run(b, "./args", "alpha\nbeta gamma\n\n", "./args 3\n", "alpha", "beta gamma", "");
            run(b, "./args", "--\n-x\n--check\n", "./args 3\n", "--", "-x", "--check");
            String absolute = b.dir().resolve("args").toString();
            run(b, absolute, "x\n", absolute + " 1\n", "x");

            Path dir = b.dir();
            StringBuilder manifest = new StringBuilder();
            String[][] entries = {{"1", "./dirty"}, {"2", "./clean"}, {"3", "./args", "one", "two"}};
            for (String[] e : entries) {
                manifest.append(String.join("\t", e[0], dir.toString(), e[1], "/dev/null",
                        dir.resolve(e[0] + ".out").toString(), dir.resolve(e[0] + ".err").toString(), "60"));
                for (int i = 2; i < e.length; i++) {
                    manifest.append('\t').append(e[i]);
                }
                manifest.append('\n');
            }
            Path results = dir.resolve("results");
            Bundles.Result r = b.batch(Files.writeString(dir.resolve("manifest"), manifest), results);
            check("START 1\nEND 1 0\nSTART 2\nEND 2 0\nSTART 3\nEND 3 0\n", Files.readString(results),
                    "batch results (" + r.stderr() + ")");
            check("dirtied\n", Files.readString(dir.resolve("1.out")), "batch entry 1");
            check("./clean\n", Files.readString(dir.resolve("2.out")), "batch entry 2");
            check("one\ntwo\n", Files.readString(dir.resolve("3.out")), "batch entry 3 stdout");
            check("./args 2\n", Files.readString(dir.resolve("3.err")), "batch entry 3 stderr");
        } finally {
            for (Path p : programs) {
                Files.deleteIfExists(p);
            }
            Files.deleteIfExists(src);
        }
    }
}

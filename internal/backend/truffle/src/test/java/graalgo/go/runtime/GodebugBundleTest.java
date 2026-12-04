package graalgo.go.runtime;

import graalgo.test.Bundles;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * {@code GODEBUG} in the environment of linked programs (GG-0068), over the programs of
 * {@code test/corpus/phase2/godebug}: what gc ignores changes nothing, and
 * {@code panicnil=1} reaches the uncaught-panic report.
 */
public final class GodebugBundleTest {

    private static void check(boolean ok, String what, Bundles.Result r) {
        if (!ok) {
            throw new AssertionError(what + ": exit " + r.exit() + "\nstdout:\n" + r.stdout()
                    + "stderr:\n" + r.stderr());
        }
    }

    public void testGodebugOfLinkedPrograms() throws Exception {
        Path corpus = Bundles.repo().resolve("test/corpus/phase2/godebug");
        List<Path> programs = Stream.of("db01_hello", "db04_spin", "db05_panicnil_uncaught")
                .map(n -> corpus.resolve(n + ".go")).toList();
        try (Bundles b = Bundles.build(programs)) {
            // Unknown keys, a near miss, a bare field and an unparsable value: gc ignores them.
            Bundles.Result r = b.run("./db01_hello",
                    Map.of("GODEBUG", "bogusknob=1,schedtace=100,schedtrace,schedtrace=abc"));
            check(r.exit() == 0 && r.stdout().equals("hello\n") && r.stderr().isEmpty(),
                    "ignored settings", r);

            r = b.run("./db05_panicnil_uncaught", Map.of("GODEBUG", "panicnil=1"));
            check(r.exit() == 2 && r.stderr().contains("panic: nil\n"), "panicnil=1 prints panic: nil", r);

            r = b.run("./db05_panicnil_uncaught", Map.of());
            check(r.exit() == 2 && r.stderr().contains("panic:") && !r.stderr().contains("panic: nil\n"),
                    "the default prints the PanicNilError", r);

            // A setting graalgo does not act on yet (BUG-0141) leaves the program running.
            r = b.run("./db04_spin", Map.of("GODEBUG", "schedtrace=50"));
            check(r.exit() == 0 && r.stdout().equals("spun\n"), "a valid GODEBUG runs the program", r);
        }
    }
}

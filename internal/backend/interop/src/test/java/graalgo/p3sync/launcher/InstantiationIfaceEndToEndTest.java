package graalgo.p3sync.launcher;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * E-P1-1 end-to-end: a generic instantiation with a generic method
 * ({@code Map[U]}, skipped from the wire method table — generic methods
 * can never be interface methods) must still box into a non-empty
 * interface requiring only its monomorphized non-generic methods
 * ({@code Get}), and dispatch through it. Before the fix the boxing
 * threw the P3-M3 scope error on the templateMethodsSkipped marker
 * alone, rejecting legal Go (gc prints 1, 2, 3, 4, 4, 5). The negative
 * half pins the preserved scope error: asserting the same value to an
 * interface whose required method is missing from the wire table is
 * undecidable, so the named P3-M3 scope error still fires instead of a
 * bare {@code false}.
 */
public final class InstantiationIfaceEndToEndTest {

    private static final String PREAMBLE = """
            package main

            import "fmt"

            type S[T any] struct{ v T }

            func (s S[T]) Get() T { return s.v }

            func (s S[T]) Map[U any](f func(T) U) U { return f(s.v) }

            type Getter interface{ Get() int }

            func take(g Getter) int { return g.Get() }

            """;

    private static final String PROG_DISPATCH = PREAMBLE + """
            func main() {
                var g Getter = S[int]{1}
                fmt.Println(g.Get())
                fmt.Println(S[int]{2}.Map(func(x int) string { return fmt.Sprint(x) }))
                fmt.Println(take(S[int]{3}))
                var a any = S[int]{4}
                fmt.Println(a.(Getter).Get())
                switch v := a.(type) {
                case Getter:
                    fmt.Println(v.Get())
                default:
                    fmt.Println(0)
                }
                var p Getter = &S[int]{5}
                fmt.Println(p.Get())
            }
            """;

    private static final String PROG_MISSING = PREAMBLE + """
            type Missing interface{ Missing() int }

            func main() {
                var a any = S[int]{1}
                _, ok := a.(Missing)
                fmt.Println(ok)
            }
            """;

    private record RunResult(int exit, String stdout, String stderr) {}

    private static RunResult runProgram(String name, String src) throws Exception {
        Path dir = Files.createTempDirectory("graalgo-e-p1-1-test");
        Path goFile = dir.resolve(name);
        Files.writeString(goFile, src, StandardCharsets.UTF_8);
        PrintStream oldOut = System.out;
        PrintStream oldErr = System.err;
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        System.setOut(new PrintStream(outBuf, true, StandardCharsets.UTF_8));
        System.setErr(new PrintStream(errBuf, true, StandardCharsets.UTF_8));
        int code;
        try {
            code = P3SyncMain.run(new String[] {"--gmp=1", goFile.toString()});
        } finally {
            System.setOut(oldOut);
            System.setErr(oldErr);
        }
        return new RunResult(code, outBuf.toString(StandardCharsets.UTF_8),
                errBuf.toString(StandardCharsets.UTF_8));
    }

    /** Positive: boxing + dispatch + assertion + switch, gc-identical output. */
    public void testInstantiationBoxesAndDispatches() throws Exception {
        RunResult r = runProgram("dispatch.go", PROG_DISPATCH);
        if (r.exit() != 0) {
            throw new AssertionError("expected exit 0, got " + r.exit()
                    + "; stdout=<" + r.stdout() + "> stderr=<" + r.stderr() + ">");
        }
        String want = "1\n2\n3\n4\n4\n5\n";
        if (!r.stdout().equals(want)) {
            throw new AssertionError("expected stdout <" + want + ">, got <" + r.stdout() + ">");
        }
    }

    /** Negative: missing required method + skipped templates = P3-M3 scope error. */
    public void testMissingMethodStillScopeErrors() throws Exception {
        RunResult r = runProgram("missing.go", PROG_MISSING);
        if (r.exit() == 0) {
            throw new AssertionError("expected P3-M3 scope error, got exit 0 stdout=<"
                    + r.stdout() + ">");
        }
        if (!r.stderr().contains("(P3-M3 scope)")) {
            throw new AssertionError("expected named P3-M3 scope error, stderr=<"
                    + r.stderr() + ">");
        }
    }
}

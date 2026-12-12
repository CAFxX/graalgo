package graalgo.launcher;

import graalgo.go.intrinsics.IntrinsicTable;
import graalgo.go.loader.Program;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Predicate;

/**
 * The standalone launch's grants by capability (ADR-0026 §2, §7): every capability the registry
 * can tag an entry with is granted, an unknown one is refused at the launch, the bundle's
 * capabilities are read from its front, and the host-class allow-list matches packages, not
 * name prefixes. What the grants let a program do is {@code PolyglotProbe}'s (test-m1r).
 */
public final class GoPolyglotTest {
    public void testGrantsExactlyTheRegistryCapabilities() {
        if (!GoPolyglot.GRANTED.equals(IntrinsicTable.CAPABILITIES)) {
            throw new AssertionError("the launcher grants " + GoPolyglot.GRANTED + ", the registry tags "
                    + IntrinsicTable.CAPABILITIES + ": a capability nothing grants refuses its programs at the launch");
        }
    }

    public void testUnknownCapabilityRefused() {
        try {
            GoPolyglot.newContextBuilder(1, new String[] {"/x"}, List.of("polyglot", "time-travel"));
        } catch (IllegalArgumentException e) {
            if (!e.getMessage().contains("unknown capability 'time-travel'")) {
                throw new AssertionError(e.getMessage());
            }
            return;
        }
        throw new AssertionError("an unknown capability was accepted");
    }

    public void testGuestList() {
        check(GoPolyglot.guests(""), List.of());
        check(GoPolyglot.guests("js"), List.of("js"));
        // Blank entries, Go itself and repeats are dropped; order is kept.
        check(GoPolyglot.guests(" python,,js ,go,python"), List.of("python", "js"));
    }

    /** A batch JVM runs a {@code polyglot} program only if it was launched with the guests' class path. */
    public void testLaunchedFor() {
        Object[][] rows = {
            {List.of(), null, true},
            {List.of("java"), null, true},
            {List.of("polyglot"), null, false},
            {List.of("java", "polyglot"), null, false},
            {List.of("polyglot"), "", true},
            {List.of("polyglot"), "js", true},
        };
        for (Object[] row : rows) {
            @SuppressWarnings("unchecked")
            List<String> caps = (List<String>) row[0];
            if (GoPolyglot.launchedFor(caps, (String) row[1]) != (boolean) row[2]) {
                throw new AssertionError("launchedFor" + java.util.Arrays.toString(row));
            }
        }
    }

    public void testHostClassesArePackages() {
        Predicate<String> p = GoPolyglot.hostClasses(" com.example ,");
        for (String yes : List.of("java.util.ArrayList", "java.lang.Math", "javax.crypto.Cipher",
                "com.example.Thing", "com.example.sub.Thing")) {
            if (!p.test(yes)) {
                throw new AssertionError(yes + " refused");
            }
        }
        for (String no : List.of("javafx.scene.Node", "jdk.jfr.Event", "com.examples.Thing", "com.example",
                "sun.nio.ch.Net", "")) {
            if (p.test(no)) {
                throw new AssertionError(no + " allowed");
            }
        }
        if (GoPolyglot.hostClasses("").test("com.example.Thing")) {
            throw new AssertionError("an extra package without the property");
        }
    }

    /** The bundle's front: {@code "GGBN" | version | count | capability*} (internal/toolexec/bundle). */
    public void testCapabilitiesReadFromTheFront() {
        check(Program.capabilities(front(5, "java", "polyglot")), List.of("java", "polyglot"));
        check(Program.capabilities(front(5)), List.of());
        for (byte[] bad : List.of(front(4, "java"), "GGBX".getBytes(StandardCharsets.US_ASCII),
                new byte[] {'G', 'G', 'B', 'N', 5, 1, 9, 'j'})) {
            try {
                Program.capabilities(bad);
            } catch (IllegalArgumentException e) {
                continue;
            }
            throw new AssertionError("a malformed bundle front was read");
        }
    }

    private static byte[] front(int version, String... caps) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes("GGBN".getBytes(StandardCharsets.US_ASCII));
        out.write(version);
        out.write(caps.length);
        for (String c : caps) {
            out.write(c.length());
            out.writeBytes(c.getBytes(StandardCharsets.US_ASCII));
        }
        return out.toByteArray();
    }

    private static void check(List<String> got, List<String> want) {
        if (!got.equals(want)) {
            throw new AssertionError("got " + got + ", want " + want);
        }
    }
}

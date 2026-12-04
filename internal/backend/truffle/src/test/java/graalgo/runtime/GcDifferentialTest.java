package graalgo.runtime;

import graalgo.test.Bundles;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * P2-M4 GC-interop differential tests (WS D; ADR-0002 D4): the Go programs of
 * {@code test/corpus/phase2/gc}, built by graalgo's toolchain ({@link Bundles}) and run as
 * linked programs, their stdout compared byte for byte with the gc-recorded
 * {@code <name>.expected} file (Go 1.27.1, {@code go run}). {@code runtime.SetFinalizer},
 * {@code KeepAlive} and {@code GC} go through the whole new path.
 *
 * <p>verifies: WS D (ADR-0002 D4 differential)
 */
public final class GcDifferentialTest {

    /** Programs with a recorded {@code .expected}. */
    private static final List<String> RECORDED = List.of(
            "gc01_finalizer",
            "gc02_finalizer_remove",
            "gc03_keepalive",
            "gc04_gc_hint",
            "gc05_finalizer_replace",
            "gc08_iface_method_dispatch");

    /**
     * Programs whose gc output is stated here. gc06: the finalizer gets its object back and
     * dereferences it before the program goes on. gc07: it does not run while the object is
     * reachable, and does after the object is dropped and collected.
     */
    private static final Map<String, String> STATED = Map.of(
            "gc06_finalizer_panic", "42\nsurvived\n",
            "gc07_finalizer_gated", "gated\nreleased\n");

    private static Path corpus() {
        return Bundles.repo().resolve("test/corpus/phase2/gc");
    }

    public void testCorpusOnBundles() throws Exception {
        List<String> names = new ArrayList<>(RECORDED);
        names.addAll(STATED.keySet());
        List<String> failures = new ArrayList<>();
        try (Bundles bundles = Bundles.build(names.stream().map(n -> corpus().resolve(n + ".go")).toList())) {
            for (String name : names) {
                String want = STATED.containsKey(name) ? STATED.get(name)
                        : Files.readString(corpus().resolve(name + ".expected"), StandardCharsets.UTF_8);
                Bundles.Result r = bundles.run("./" + name, Map.of());
                if (r.exit() != 0 || !want.equals(r.stdout())) {
                    failures.add(name + ": exit " + r.exit() + "\nwant stdout:\n" + want + "got:\n"
                            + r.stdout() + "stderr:\n" + r.stderr());
                }
            }
        }
        if (!failures.isEmpty()) {
            throw new AssertionError(String.join("\n", failures));
        }
    }

    /** Every program of the corpus is run, and every one without a stated output is recorded. */
    public void testCorpusComplete() throws Exception {
        List<String> gos;
        try (Stream<Path> s = Files.list(corpus())) {
            gos = s.filter(p -> p.toString().endsWith(".go"))
                    .map(p -> p.getFileName().toString().replace(".go", ""))
                    .sorted()
                    .toList();
        }
        for (String g : gos) {
            if (!RECORDED.contains(g) && !STATED.containsKey(g)) {
                throw new AssertionError("corpus " + g + ".go has no registered test");
            }
            if (RECORDED.contains(g) && !Files.exists(corpus().resolve(g + ".expected"))) {
                throw new AssertionError("corpus " + g + ".go has no .expected file");
            }
        }
        List<String> registered = new ArrayList<>(RECORDED);
        registered.addAll(STATED.keySet());
        for (String p : registered) {
            if (!gos.contains(p)) {
                throw new AssertionError("registered test " + p + " has no .go file");
            }
        }
    }
}

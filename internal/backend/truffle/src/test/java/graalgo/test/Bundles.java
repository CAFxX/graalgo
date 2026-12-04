package graalgo.test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Go programs built by graalgo's toolchain (test/lib/javabundle.sh) and run as their linked
 * executables run, on graalgo-bundle-run. For tests of what only a whole process shows:
 * arguments, environment, exit status, output. Needs {@code -Dgraalgo.repo.dir} and
 * {@code make build}.
 */
public final class Bundles implements AutoCloseable {
    private static final long TIMEOUT_SECONDS = 300;

    /** A finished process. */
    public record Result(int exit, String stdout, String stderr) {}

    private final Path repo;
    private final Path work;

    private Bundles(Path repo, Path work) {
        this.repo = repo;
        this.work = work;
    }

    /** The repository root the test runs in. */
    public static Path repo() {
        String dir = System.getProperty("graalgo.repo.dir");
        if (dir == null) {
            throw new IllegalStateException("-Dgraalgo.repo.dir is not set");
        }
        return Path.of(dir);
    }

    /** Builds each {@code <name>.go} of {@code programs} into the program {@code name}. */
    public static Bundles build(List<Path> programs) throws IOException, InterruptedException {
        Path repo = repo();
        Bundles b = new Bundles(repo, Files.createTempDirectory("bundles-").toRealPath());
        boolean built = false;
        try {
            List<String> cmd = new ArrayList<>(List.of("bash", repo.resolve("test/lib/javabundle.sh").toString(),
                    b.work.toString()));
            for (Path p : programs) {
                cmd.add(p.toAbsolutePath().toString());
            }
            Result r = b.exec(cmd, Map.of());
            if (r.exit() != 0) {
                throw new AssertionError("javabundle.sh: exit " + r.exit() + "\n" + r.stdout() + r.stderr());
            }
            built = true;
            return b;
        } finally {
            if (!built) {
                b.close();
            }
        }
    }

    /** The directory the programs are in, and run in. */
    public Path dir() {
        return work;
    }

    /**
     * Runs a program from {@link #dir} as {@code argv0} (a path relative to it, or absolute),
     * with {@code env} added to this process's environment.
     */
    public Result run(String argv0, Map<String, String> env, String... args)
            throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add(argv0);
        cmd.addAll(List.of(args));
        return exec(cmd, env);
    }

    /** Runs the programs of {@code manifest} in one JVM (graalgo.launcher.BundleBatchMain). */
    public Result batch(Path manifest, Path results) throws IOException, InterruptedException {
        return exec(List.of(repo.resolve("internal/backend/graalgo-bundle-run").toString(), "--batch",
                manifest.toString(), results.toString()), Map.of());
    }

    private Result exec(List<String> cmd, Map<String, String> env) throws IOException, InterruptedException {
        Path out = Files.createTempFile(work, "out", null);
        Path err = Files.createTempFile(work, "err", null);
        ProcessBuilder pb = new ProcessBuilder(cmd).directory(work.toFile())
                .redirectOutput(out.toFile()).redirectError(err.toFile());
        pb.environment().remove("GODEBUG");
        pb.environment().putIfAbsent("GRAALGO_JAVA_OPTS", "-Xmx1g -XX:ActiveProcessorCount=4");
        pb.environment().put("TMPDIR", work.toString());
        pb.environment().putAll(env);
        Process p = pb.start();
        p.getOutputStream().close();
        if (!p.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
            throw new AssertionError("timed out after " + TIMEOUT_SECONDS + " s: " + cmd);
        }
        return new Result(p.exitValue(), new String(Files.readAllBytes(out), StandardCharsets.UTF_8),
                new String(Files.readAllBytes(err), StandardCharsets.UTF_8));
    }

    @Override
    public void close() throws IOException {
        // Links (into GOROOT, say) are deleted, never followed.
        try (Stream<Path> tree = Files.walk(work)) {
            for (Path p : tree.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }
}

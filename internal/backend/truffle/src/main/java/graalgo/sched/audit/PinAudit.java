package graalgo.sched.audit;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordingFile;

/**
 * P2-M7 pinning audit (WS G, GG-0057): runs the scheduler/runtime suite
 * ({@code graalgo.sched.SchedTestRunner}) in a child JVM in thread-per-goroutine
 * mode with the {@code jdk.VirtualThreadPinned} JFR event enabled and
 * classifies every pin.
 *
 * <p>Background: under option C a pinned carrier only transiently consumes
 * dumb-pool capacity (fairness is the run queues'), so this audit is the
 * cgo-budget check — it proves no goroutine path pins its carrier outside
 * the budgeted set. On JDK 25 (JEP 491) {@code synchronized} no longer pins;
 * the remaining pinning class is park-while-in-JNI-critical (or FFM/JNI
 * native). graalgo has no JNI/FFM on goroutine paths (verified by grep gate
 * in {@code make check}), so the expected set is currently empty: any pin
 * on a {@code goroutine-*} thread is UNEXPECTED and fails the audit, but one
 * kind: the JVM waiting for another thread to load, link or initialize a class
 * ({@link #isClassLoadingWait}, BUG-0220).
 *
 * <p>Usage (needs {@code -Dpinaudit.test.cp}, the test class path):
 * <pre>
 *   PinAudit [--allow &lt;file&gt;] [--out &lt;report.md&gt;]
 * </pre>
 * {@code --allow}: allowlist file, one {@code &lt;thread-prefix&gt;|&lt;frame-substring&gt;}
 * per line. A pin matching an entry is EXPECTED (budgeted). The default (no
 * file) allows nothing more.
 *
 * <p>Exit 0 iff the suite passed and there are zero unexpected pins; exit 1
 * otherwise (or on tool error). The JFR plumbing uses inline
 * {@code -XX:StartFlightRecording} event settings — a bare custom .jfc
 * silently enables nothing (P2-M7 spike).
 *
 * <p>Diagnosability (2026-11-04, red-master pin-smoke failure): the child
 * JVM's stdout/stderr go to {@code tests.child.log} next to its JFR recording
 * in the audit work dir, and when the suite fails the audit prints a
 * CHILD_RESULT/CHILD_FAIL summary block as its LAST lines: the failing test
 * names (and, on a child timeout, the last completed test, pointing at the
 * hung one). The work dir is cleaned only on success, so on failure the child
 * log survives for local inspection; in CI the summary block is the channel
 * that survives, via the Makefile's widened tail of the smoke log.
 */
public final class PinAudit {

    /** Classified pins plus goroutine-spawn evidence from one recording. */
    static final class AuditResult {
        final List<Pin> pins = new ArrayList<>();
        /** Number of jdk.VirtualThreadStart events for goroutine-<id> threads. */
        int goroutineStarts;
    }
    /** One classified pin event. */
    record Pin(String program, String thread, String cause, List<String> frames, String expectedBy) {
        /** {@code expectedBy} says what budgets the pin; null: nothing does. */
        boolean expected() {
            return expectedBy != null;
        }
    }

    public static void main(String[] args) throws Exception {
        Path allowFile = null;
        Path outFile = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--allow" -> allowFile = Paths.get(args[++i]);
                case "--out" -> outFile = Paths.get(args[++i]);
                default -> throw new IllegalArgumentException("unknown arg: " + args[i]);
            }
        }
        List<String> allow = allowFile == null ? List.of()
                : Files.readAllLines(allowFile, StandardCharsets.UTF_8).stream()
                        .map(String::trim).filter(s -> !s.isEmpty() && !s.startsWith("#"))
                        .toList();

        Path work = Files.createTempDirectory("pinaudit");
        Path jfr = work.resolve("tests.jfr");
        ChildResult child = runChild(jfr);
        // A non-zero exit means the suite did not run clean, so a PASS would be
        // vacuous (the suite is the pin-relevant coverage).
        boolean testsFailed = child.exit() != 0;
        AuditResult result = new AuditResult();
        String unreadable = null;
        try {
            result = readPins(jfr, "<SchedTestRunner>", allow);
        } catch (IOException e) {
            // Unreadable JFR means "pin count unknown", not "0 pins".
            unreadable = e.getMessage();
        }
        Files.deleteIfExists(jfr);
        List<Pin> pins = result.pins;
        long unexpected = pins.stream().filter(p -> !p.expected()).count();
        boolean infraFail = testsFailed || unreadable != null;

        StringBuilder md = new StringBuilder();
        md.append("# P2-M7 pinning audit report\n\n");
        md.append("- Goroutine threads started: ").append(result.goroutineStarts).append("\n");
        if (unreadable != null) {
            md.append("- Unreadable recording (pin count UNKNOWN, not zero): ")
                    .append(unreadable).append("\n");
        }
        md.append("- Pin events total: ").append(pins.size())
                .append(" (expected ").append(pins.size() - unexpected)
                .append(", UNEXPECTED ").append(unexpected).append(")\n\n");
        md.append("## Classification\n\n");
        md.append("Expected = a ").append(CLASS_LOADING_WAIT)
                .append(", or matches an allowlist entry (budgeted off-carrier ")
                .append("FFM/file-I/O per GG-0057). The default allowlist is empty: ")
                .append("graalgo has no JNI/FFM on goroutine paths.\n\n");
        for (Pin p : pins) {
            md.append("### ").append(p.expected() ? "EXPECTED" : "UNEXPECTED")
                    .append(" pin — ").append(p.program()).append("\n");
            md.append("- thread: `").append(p.thread()).append("`\n");
            md.append("- cause: ").append(p.cause()).append("\n");
            if (p.expected()) {
                md.append("- expected by: `").append(p.expectedBy()).append("`\n");
            }
            md.append("- stack (top 12 frames):\n");
            p.frames().stream().limit(12).forEach(f -> md.append("  - `").append(f).append("`\n"));
            md.append("\n");
        }
        if (pins.isEmpty()) {
            md.append("No `jdk.VirtualThreadPinned` events on the suite.\n");
        }
        String report = md.toString();
        System.out.print(report);
        String verdict = "AUDIT_RESULT=" + (unexpected == 0 && !infraFail ? "PASS" : "FAIL")
                + " unexpected=" + unexpected + " unreadable=" + (unreadable == null ? 0 : 1);
        System.out.println(verdict);
        // Append the verdict to the archived report (reviewer1 P2-6).
        if (outFile != null) {
            Files.writeString(outFile, report + "\n" + verdict + "\n",
                    StandardCharsets.UTF_8);
            System.out.println("report written to " + outFile);
        }
        if (unexpected > 0 || infraFail) {
            if (infraFail) {
                System.out.println("INFRA_FAIL: testsFailed=" + testsFailed
                        + " testsUnreadable=" + (unreadable != null));
            }
            // Last lines on a failed suite: name the failing test(s) (or, on a
            // timeout, the last completed test) so the CI log, which tails this
            // report, identifies the cause.
            if (testsFailed) {
                printChildSummary(child.exit(), child.timedOut(), child.childLog());
                System.out.println("CHILD_LOGS: " + work.toAbsolutePath()
                        + " (tests.child.log; work dir kept on failure)");
            }
            System.exit(1);
        }
        // Clean up the temp dir (reviewer1 nit: was littered).
        try (Stream<Path> s = Files.walk(work)) {
            s.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    /**
     * Child watchdog: the tests leg measures 230s locally (2026-11-04),
     * so a 5m watchdog left only ~70s headroom for a shared CI runner —
     * a healthy-but-slow suite could trip it and fail the audit with
     * no failing test. 10m keeps a hung child bounded (the CI job
     * timeout is 90m) while giving 2.6x headroom over the measured
     * duration; any future trip is labeled TIMED OUT in CHILD_RESULT
     * with the last completed test, so it can never again masquerade
     * as a test failure.
     */
    private static final int CHILD_TIMEOUT_MINUTES = 10;

    /** Outcome of one child JVM run, including its captured output file. */
    private record ChildResult(int exit, boolean timedOut, Path childLog) {
    }

    /**
     * Prints the tests-leg failure summary as the audit's last lines:
     * the child exit (or timeout), every {@code FAIL <test>} line from
     * the captured child output, and — when nothing failed by name
     * (timeout, or a crash outside the runner loop) — the last completed
     * test, which points at the hung or crashing test.
     */
    private static void printChildSummary(int exit, boolean timedOut,
            Path childLog) {
        System.out.println("CHILD_RESULT: SchedTestRunner "
                + (timedOut ? "TIMED OUT after " + CHILD_TIMEOUT_MINUTES + "m (killed)"
                        : "exit=" + exit));
        if (childLog == null) {
            System.out.println("CHILD_LOG: (none recorded)");
            return;
        }
        System.out.println("CHILD_LOG: " + childLog.toAbsolutePath());
        List<String> lines;
        try {
            lines = Files.readAllLines(childLog, StandardCharsets.UTF_8);
        } catch (IOException e) {
            System.out.println("CHILD_LOG_UNREADABLE: " + e.getMessage());
            return;
        }
        List<String> fails = lines.stream()
                .filter(l -> l.startsWith("FAIL ")).toList();
        String lastPass = null;
        for (String l : lines) {
            if (l.startsWith("PASS ")) {
                lastPass = l;
            }
        }
        if (fails.isEmpty()) {
            System.out.println("CHILD_FAIL: (no FAIL line in child output)");
        } else {
            System.out.println("CHILD_FAILURES: " + fails.size());
            fails.forEach(f -> System.out.println("CHILD_FAIL: " + f));
        }
        System.out.println("CHILD_LAST_PASS: "
                + (lastPass != null ? lastPass : "(none completed)"));
    }

    /**
     * Runs the suite in one child JVM with the pin event enabled. The child's
     * stdout/stderr go to {@code tests.child.log} next to the JFR recording —
     * never discarded, so a failure stays diagnosable.
     */
    private static ChildResult runChild(Path jfr) throws IOException, InterruptedException {
        // The test runner lives in out/test-classes, which is not on PinAudit's
        // own classpath (the pin-smoke Makefile target passes it).
        String testCp = System.getProperty("pinaudit.test.cp");
        if (testCp == null || testCp.isEmpty()) {
            throw new IllegalStateException("pinaudit.test.cp not set");
        }
        List<String> cmd = new ArrayList<>();
        cmd.add(System.getProperty("java.home") + "/bin/java");
        cmd.add("--enable-native-access=ALL-UNNAMED");
        cmd.add("--add-exports=java.base/jdk.internal.vm=ALL-UNNAMED");
        // jdk.VirtualThreadPinned fires for virtual threads only: the audit runs the
        // opt-in thread-per-goroutine mode (GG-0074). Carrier mode's equivalent, a park
        // that cannot yield its continuation, takes the counted pinned-park path
        // (Carriers, CarriersTest), not this event.
        cmd.add("-Dgraalgo.sched.goroutines=thread");
        cmd.add("-Xss32m");
        cmd.add("-XX:StartFlightRecording:filename=" + jfr.toAbsolutePath()
                + ",jdk.VirtualThreadPinned#enabled=true"
                + ",jdk.VirtualThreadPinned#stackTrace=true"
                // Every pin, however short: under the default threshold (20 ms) whether one
                // is seen depends on the host's load (BUG-0220).
                + ",jdk.VirtualThreadPinned#threshold=0ns"
                // Goroutine-spawn evidence for the report (a suite that spawned
                // none would make its 0-pin count vacuous).
                + ",jdk.VirtualThreadStart#enabled=true");
        cmd.add("-cp");
        cmd.add(testCp);
        cmd.add("graalgo.sched.SchedTestRunner");
        Path childLog = jfr.resolveSibling("tests.child.log");
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        pb.redirectOutput(childLog.toFile());
        Process p = pb.start();
        boolean done = p.waitFor(CHILD_TIMEOUT_MINUTES, TimeUnit.MINUTES);
        if (!done) {
            p.destroyForcibly();
            return new ChildResult(-1, true, childLog);
        }
        return new ChildResult(p.exitValue(), false, childLog);
    }

    /** Reads pin events from one recording and classifies them. Package-visible for tests. */
    static AuditResult readPins(Path jfr, String program, List<String> allow)
            throws IOException {
        AuditResult out = new AuditResult();
        if (!Files.exists(jfr)) {
            return out;
        }
        try (RecordingFile rf = new RecordingFile(jfr)) {
            while (rf.hasMoreEvents()) {
                RecordedEvent e = rf.readEvent();
                String type = e.getEventType().getName();
                if (type.equals("jdk.VirtualThreadStart")) {
                    String thread = e.getThread() == null ? ""
                            : String.valueOf(e.getThread().getJavaName());
                    if (thread.startsWith("goroutine-")) {
                        out.goroutineStarts++;
                    }
                    continue;
                }
                if (!type.equals("jdk.VirtualThreadPinned")) {
                    continue;
                }
                String thread = e.getThread() == null ? "<no-thread>"
                        : String.valueOf(e.getThread().getJavaName());
                List<String> frames = new ArrayList<>();
                if (e.getStackTrace() != null) {
                    for (RecordedFrame f : e.getStackTrace().getFrames()) {
                        frames.add(f.getMethod().getType().getName().replace('/', '.')
                                + "." + f.getMethod().getName());
                    }
                }
                String operation = e.getString("blockingOperation");
                String reason = e.getString("pinnedReason");
                // Anything neither the JVM's own nor allowlisted is unexpected (fail closed).
                String expectedBy = isClassLoadingWait(operation, reason)
                        ? CLASS_LOADING_WAIT : allowMatch(thread, frames, allow);
                out.pins.add(new Pin(program, thread, operation + ", " + reason, frames, expectedBy));
            }
        }
        return out;
    }

    static final String CLASS_LOADING_WAIT = "JVM class loading wait";

    /**
     * Whether a pin is the JVM waiting for another thread to load, link or initialize a class:
     * it waits below a VM frame, where JDK 25 cannot unmount a virtual thread. That happens at
     * most while a class is new to the JVM, in whatever code touches it first (the scheduler's,
     * a program's), so no goroutine path owns it and none can be written to avoid it. A class
     * initializer that parks <em>itself</em> is not one: its park is reported as any other.
     */
    static boolean isClassLoadingWait(String blockingOperation, String pinnedReason) {
        if (pinnedReason.startsWith("Waited for initialization of ")) {
            return true;
        }
        // The class loading and linking locks. The VM takes them inside a critical section
        // (2, Continuation.Pinned.CRITICAL_SECTION; a linking one leaves no frame to tell it
        // by), or they are met under Java it called itself, a class initializer. Java code's
        // critical sections (Continuation.pin) share the code 2; graalgo enters them in
        // carrier mode only, which runs no virtual thread. A monitor contended below a native
        // method's frame (3) stays a finding, and so does any park.
        return blockingOperation.equals("Contended monitor enter")
                && (pinnedReason.equals("Freeze or preempt failed (2)")
                        || pinnedReason.startsWith("VM call to "));
    }

    private static String allowMatch(String thread, List<String> frames,
            List<String> allow) {
        for (String entry : allow) {
            int bar = entry.indexOf('|');
            String threadPrefix = bar < 0 ? entry : entry.substring(0, bar);
            String frameSub = bar < 0 ? "" : entry.substring(bar + 1);
            if (!thread.startsWith(threadPrefix)) {
                continue;
            }
            if (frameSub.isEmpty()
                    || frames.stream().anyMatch(f -> f.contains(frameSub))) {
                return entry;
            }
        }
        return null;
    }
}

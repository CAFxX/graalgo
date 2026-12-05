package graalgo.sched.audit;

import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * P2-M7: red-green proof that {@link PinAudit} detects genuine pins.
 *
 * <p>The fixture {@code src/test/resources/pinproof.jfr} is a real recording
 * of a virtual thread parking inside a JNI critical section
 * ({@code GetPrimitiveArrayCritical} + {@code LockSupport.parkNanos}) on
 * GraalVM 25 — exactly one {@code jdk.VirtualThreadPinned} event. If the
 * audit tool ever stops detecting pins, this test goes red.
 *
 * <p>verifies: GG-0057 (audit tool detects pins)
 */
public final class PinAuditTest {

    private static final String FIXTURE = "src/test/resources/pinproof.jfr";

    public void testDetectsGenuinePin() throws Exception {
        List<PinAudit.Pin> pins =
                PinAudit.readPins(Paths.get(FIXTURE), "<fixture>", List.of()).pins;
        if (pins.size() != 1) {
            throw new AssertionError(
                    "expected exactly 1 pin event, got " + pins.size());
        }
        PinAudit.Pin p = pins.get(0);
        if (p.expected()) {
            throw new AssertionError("pin must be UNEXPECTED with empty allowlist");
        }
        if (!p.thread().equals("pin-jni-vt")) {
            throw new AssertionError("wrong thread: " + p.thread());
        }
        if (!p.cause().equals("LockSupport.park, Native or VM frame on stack")) {
            throw new AssertionError("wrong cause: " + p.cause());
        }
        boolean hasPark = p.frames().stream().anyMatch(f -> f.contains("doPark"));
        boolean hasNative = p.frames().stream().anyMatch(f -> f.contains("parkWhileCritical"));
        if (!hasPark || !hasNative) {
            throw new AssertionError("stack missing pin frames: " + p.frames());
        }
    }

    /**
     * BUG-0220: a virtual thread waiting for another thread to load or initialize a class is
     * expected, while a class initializer parking itself is still a finding. The fixture
     * {@code pinwait.jfr} is a real recording on GraalVM 25 of one of each: a thread parking in
     * a static initializer, a second touching that class meanwhile, and one first touching a
     * class whose loading lock another thread holds.
     */
    public void testClassLoadingWaitsAreExpected() throws Exception {
        Map<String, Boolean> expected = new TreeMap<>();
        for (PinAudit.Pin p : PinAudit.readPins(Paths.get("src/test/resources/pinwait.jfr"),
                "<fixture>", List.of()).pins) {
            expected.put(p.thread(), p.expected());
        }
        Map<String, Boolean> want = Map.of("pin-clinit-park", false, "pin-init-wait", true,
                "pin-load-wait", true);
        if (!expected.equals(want)) {
            throw new AssertionError("expected pins by thread: " + expected + ", want " + want);
        }
    }

    /** The neighbours of a class loading wait stay findings. */
    public void testOnlyClassLoadingWaitsAreTheJvms() {
        String[][] cases = {
            {"Object.wait", "Waited for initialization of a.B by another thread", "true"},
            {"Contended monitor enter", "Freeze or preempt failed (2)", "true"},
            {"Contended monitor enter", "VM call to a.B.<clinit> on stack", "true"},
            {"Contended monitor enter", "Freeze or preempt failed (3)", "false"},
            {"Contended monitor enter", "Native or VM frame on stack", "false"},
            {"LockSupport.park", "Freeze or preempt failed (2)", "false"},
            {"LockSupport.park", "VM call to a.B.<clinit> on stack", "false"},
            {"LockSupport.park", "Native or VM frame on stack", "false"},
        };
        for (String[] c : cases) {
            if (PinAudit.isClassLoadingWait(c[0], c[1]) != Boolean.parseBoolean(c[2])) {
                throw new AssertionError(c[0] + ", " + c[1] + ": want " + c[2]);
            }
        }
    }

    public void testAllowlistMarksExpected() throws Exception {
        List<PinAudit.Pin> pins = PinAudit.readPins(Paths.get(FIXTURE), "<fixture>",
                List.of("pin-jni-vt|doPark")).pins;
        if (pins.size() != 1 || !pins.get(0).expected()) {
            throw new AssertionError("allowlisted pin must be EXPECTED");
        }
        if (!"pin-jni-vt|doPark".equals(pins.get(0).expectedBy())) {
            throw new AssertionError("allowlist entry not recorded");
        }
    }

    public void testAllowlistThreadPrefixMismatch() throws Exception {
        List<PinAudit.Pin> pins = PinAudit.readPins(Paths.get(FIXTURE), "<fixture>",
                List.of("other-thread|doPark")).pins;
        if (pins.size() != 1 || pins.get(0).expected()) {
            throw new AssertionError("non-matching allowlist must stay UNEXPECTED");
        }
    }
}

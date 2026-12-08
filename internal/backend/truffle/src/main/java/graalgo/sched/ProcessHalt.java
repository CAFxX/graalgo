package graalgo.sched;

import java.nio.charset.StandardCharsets;
import jdk.jfr.FlightRecorder;
import jdk.jfr.Recording;
import jdk.jfr.RecordingState;

/**
 * How a JVM that runs Go programs ends on its normal paths, and on death by a signal. Neither
 * {@link Runtime#halt} nor a signal's default action runs shutdown hooks, so what a tool writes at
 * exit is written here first ({@link #writeResults}): flight recordings with a destination (how a
 * program is profiled), and for the coverage run ({@code test/lib/coverage.py}, which sets {@code
 * -Dgraalgo.coverage.dump=true} next to the JaCoCo agent) the agent's execution data. The fatal
 * halts of a corrupt scheduler stay plain: nothing may run in front of them.
 */
public final class ProcessHalt {
    private static final boolean DUMP_COVERAGE = Boolean.getBoolean("graalgo.coverage.dump");

    private ProcessHalt() {}

    public static void halt(int status) {
        writeResults();
        Runtime.getRuntime().halt(status);
    }

    /** Synchronized: a second end waits rather than kill the process half way through the first's. */
    public static synchronized void writeResults() {
        stopRecordings();
        if (DUMP_COVERAGE) {
            dumpCoverage();
        }
    }

    /** Stopping a recording writes its destination; one that cannot be written changes no end. */
    private static void stopRecordings() {
        if (!FlightRecorder.isInitialized()) {
            return;
        }
        for (Recording r : FlightRecorder.getFlightRecorder().getRecordings()) {
            try {
                if (r.getState() == RecordingState.RUNNING) {
                    r.stop();
                }
            } catch (RuntimeException e) {
                report("graalgo: flight recording " + r.getName() + " not written: " + e);
            }
        }
    }

    /** A line on the process's standard error, as the program's own end is reported. */
    public static void report(String line) {
        byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
        System.err.write(bytes, 0, bytes.length);
        System.err.flush();
    }

    /** {@code org.jacoco.agent.rt.RT.getAgent().dump(false)}, reflectively: the agent is not a
     * compile-time dependency. A failed dump throws, ending the JVM with the exception instead of
     * the program's status: the coverage run must not silently measure less than it ran. */
    private static void dumpCoverage() {
        try {
            Object agent = Class.forName("org.jacoco.agent.rt.RT", true, ClassLoader.getSystemClassLoader())
                    .getMethod("getAgent").invoke(null);
            Class.forName("org.jacoco.agent.rt.IAgent", true, ClassLoader.getSystemClassLoader())
                    .getMethod("dump", boolean.class).invoke(agent, false);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("graalgo: coverage dump failed", e);
        }
    }
}

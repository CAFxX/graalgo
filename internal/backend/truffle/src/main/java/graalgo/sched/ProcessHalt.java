package graalgo.sched;

/**
 * How a JVM that runs Go programs ends on its normal paths. {@link Runtime#halt} skips shutdown
 * hooks, so a tool that writes its results at exit would lose them: the coverage run
 * ({@code test/lib/coverage_run.sh}) sets {@code -Dgraalgo.coverage.dump=true} next to the JaCoCo
 * agent, and the agent's execution data is dumped here, before the halt. Without the property
 * this is {@code Runtime.halt}. The fatal halts of a corrupt scheduler stay plain: nothing may
 * run in front of them.
 */
public final class ProcessHalt {
    private static final boolean DUMP_COVERAGE = Boolean.getBoolean("graalgo.coverage.dump");

    private ProcessHalt() {}

    public static void halt(int status) {
        if (DUMP_COVERAGE) {
            dumpCoverage();
        }
        Runtime.getRuntime().halt(status);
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

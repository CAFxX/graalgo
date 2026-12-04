package graalgo.runtime;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.source.SourceSection;

/**
 * Go goroutine stacks as gc prints them: the traceback of an uncaught panic, a deadlock dump,
 * {@code created by} trailers and {@code runtime.Stack}.
 */
public final class GoTraceback {
    private GoTraceback() {}

    /** A frame's traceback name (gc qualifies main as {@code main.main}). */
    public static String goFrameName(String funcName) {
        return "main".equals(funcName) ? "main.main" : funcName;
    }

    /** The file a traceback line names for {@code sec}. */
    public static String sourcePath(SourceSection sec) {
        return sec.getSource().getName();
    }

    /**
     * Renders a Go stack in gc's single-goroutine shape:
     * {@code goroutine <id> [running]:} followed by one {@code name()} line
     * and one {@code \tfile:line} line per frame, innermost first
     * (shared with the panic path). Known divergences from gc, documented:
     * no {@code +0x} pc offsets (no machine code), no argument lists
     * (graalgo frames carry no arg words), unqualified frame names (the
     * wire carries no package path). The {@code created by} trailer is
     * appended by the scheduler (which records each goroutine's creator),
     * not here. Each divergence has an
     * explicit re-test trigger in
     * {@code test/corpus/traceback/README.md} ("Re-test
     * triggers").
     *
     * @param goroutineId the id to print (gc: the main goroutine is 1)
     * @param top the innermost frame (null renders an empty stack)
     * @param throwSiteOverride source section for the innermost frame
     *        (the panic throw site), or null to use the frame's own
     */
    @TruffleBoundary
    public static String renderGoStack(long goroutineId, GoStackFrame top,
            SourceSection throwSiteOverride) {
        return renderGoStack(goroutineId, "running", top, throwSiteOverride);
    }

    /**
     * {@link #renderGoStack(long, GoStackFrame, SourceSection)} with gc's
     * goroutine status in the header ({@code running} for the panicking
     * goroutine; a wait reason such as {@code chan receive} for a parked
     * one in a deadlock dump).
     */
    @TruffleBoundary
    public static String renderGoStack(long goroutineId, String status, GoStackFrame top,
            SourceSection throwSiteOverride) {
        StringBuilder sb = new StringBuilder();
        sb.append("goroutine ").append(goroutineId).append(" [").append(status).append("]:\n");
        GoStackFrame f = top;
        boolean first = true;
        while (f != null && !f.isEmpty()) {
            sb.append(goFrameName(f.funcName())).append("()\n");
            SourceSection sec = f.section();
            if (first && throwSiteOverride != null) {
                sec = throwSiteOverride;
            }
            first = false;
            if (sec != null) {
                sb.append('\t').append(sourcePath(sec)).append(':')
                        .append(sec.getStartLine()).append('\n');
            }
            f = f.parent();
        }
        return sb.toString();
    }
}

package graalgo.sched;

import com.oracle.truffle.api.nodes.ControlFlowException;

/**
 * A goroutine reached its bound of active calls: unwinds it to the scheduler, which reports gc's
 * fatal stack overflow. No deferred call runs.
 *
 * <p>Runaway recursion must end here and not in the JVM's {@code StackOverflowError}: for a host
 * error, Truffle walks every guest frame of the stack to attach a trace, in native memory some
 * thirty times the size of the compiled stack walked (measured: 3.5 GB for 100 MB of stack). A
 * {@link ControlFlowException} gets no trace.
 */
public final class StackExhausted extends ControlFlowException {
    private static final long serialVersionUID = 1L;

    /** The one instance: control flow carries nothing. */
    public static final StackExhausted INSTANCE = new StackExhausted();

    private StackExhausted() {}
}

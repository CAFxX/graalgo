package graalgo.runtime;

import com.oracle.truffle.api.nodes.ControlFlowException;

/**
 * Go's {@code runtime.Goexit} as a Truffle control-flow exception (M5, WS F;
 * SPEC §3.5, GG-0071).
 *
 * <p>Per D3 [DECIDED by SPEC], Goexit is a {@link ControlFlowException} (no
 * trace needed): it unwinds through Truffle frames, running deferred calls,
 * but is not recoverable ({@code recover()} returns nil during a Goexit
 * unwind) and never produces crash output.
 */
public final class Goexit extends ControlFlowException {
    private Goexit() {}

    /** Throws the Goexit control-flow exception (frozen). */
    public static void goexit() {
        throw new Goexit();
    }
}

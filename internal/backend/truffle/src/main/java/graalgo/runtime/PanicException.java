package graalgo.runtime;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.exception.AbstractTruffleException;

/**
 * A run-time error the shared runtime raises (channel and timer misuse). A front end re-raises it
 * as a panic of its own at the operation that met it ({@code graalgo.go.nodes.Chans}); one that
 * escapes a goroutine's body is fatal ({@code SchedulerCore}).
 */
public final class PanicException extends AbstractTruffleException {
    private static final long serialVersionUID = 1L;

    private final transient GoErrorValue value;

    private PanicException(GoErrorValue value) {
        this.value = value;
    }

    @TruffleBoundary
    public static PanicException runtime(GoErrorValue value) {
        return new PanicException(value);
    }

    public GoErrorValue value() {
        return value;
    }
}

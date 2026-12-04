package graalgo.runtime;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.exception.AbstractTruffleException;
import com.oracle.truffle.api.nodes.Node;

/**
 * Go's {@code panic} as a Truffle exception of the shared runtime (M5, WS F; SPEC §3.5,
 * GG-0071).
 *
 * <p>Per D3 [DECIDED by SPEC], panic is an {@link AbstractTruffleException}
 * (lazy traces — recovered panics stay cheap; the
 * {@code ControlFlowException} alternative was rejected because fatal panics
 * need printed traces anyway).
 *
 * <p>The shared runtime raises only gc runtime errors ({@link #runtime}: channel misuse and the
 * like); the node package re-raises them as its own panics. A front end with its own value model
 * subclasses this exception and says how its values print, compare and are named — what
 * {@link PanicRendering} and the scheduler's crash report ask of an uncaught panic.
 *
 * <p>The Go call stack is captured as a persistent {@link GoStackFrame} head
 * in O(1) at throw time; the textual trace is rendered only if the panic
 * goes uncaught (lazy, per SPEC).
 */
public class PanicException extends AbstractTruffleException {
    private final Object goValue;
    private final GoStackFrame stackTop;
    private final Node throwSite;
    private final PanicException link;
    private boolean recovered;

    /**
     * @param goValue   the panicked value in the raiser's value model; never null. A subclass
     *                  whose value is not a {@link GoErrorValue} overrides
     *                  {@link #printedValue}.
     * @param throwSite the throwing AST node (trace line attribution), or
     *                  null.
     */
    protected PanicException(Object goValue, Node throwSite) {
        this.goValue = goValue;
        this.throwSite = throwSite;
        GoroutineState s = GoroutineState.current();
        this.stackTop = s == null ? new GoStackFrame() : s.goStack();
        // gc gopanic: p.link = gp._panic — a panic raised while another
        // is being unwound (inside its deferred calls) chains to it, so
        // the crash report prints the whole chain ("panic: first
        // [recovered]\n\tpanic: second"). DeferChain keeps the in-flight
        // panic in the goroutine state exactly while its defers run, and
        // clears it once recovered-and-returned, matching gc's removal of
        // finished panics from the chain.
        this.link = s == null ? null : s.panicking();
    }

    /** A panic the shared runtime raises itself, carrying gc's runtime error value. */
    @TruffleBoundary
    public static PanicException runtime(GoErrorValue value) {
        return new PanicException(value, null);
    }

    /**
     * The value's printed text, as gc's {@code preprintpanics} and {@code printpanicval} give
     * it (may run the program's {@code Error}/{@code String} method). An error value prints its
     * {@code Error()} text with newlines indented.
     */
    public String printedValue() {
        return PanicRendering.printIndented(((GoErrorValue) goValue).errorString());
    }

    /**
     * Whether this panic raises the very value of {@code older} again (gc compares the two
     * interface words), which the crash report prints once as {@code [recovered, repanicked]}.
     */
    public boolean raisesSameValue(PanicException older) {
        return older.goValue == goValue;
    }

    /** The text of a value that is a plain {@code string}, else null. */
    public String plainString() {
        return null;
    }

    /** The name of the value's dynamic type, or null if unknown. */
    public String typeName() {
        return goValue instanceof GoErrorValue e ? e.typeName() : null;
    }

    /** The panic this one was raised during (gc {@code _panic.link}), or null. */
    public final PanicException link() {
        return link;
    }

    /** The panicked Go value. */
    public final Object goValue() {
        return goValue;
    }

    /** The throwing AST node, or null. */
    public final Node throwSite() {
        return throwSite;
    }

    /** The Go call stack captured at throw time (innermost first). */
    public final GoStackFrame stackTop() {
        return stackTop;
    }

    /** Marks the panic as stopped by {@code recover()}. */
    public final void markRecovered() {
        recovered = true;
    }

    /** Whether {@code recover()} stopped this panic. */
    public final boolean isRecovered() {
        return recovered;
    }
}

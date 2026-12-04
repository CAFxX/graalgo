package graalgo.runtime;

/**
 * A deferred call as a {@link DeferChain} sees it (M5, WS F).
 *
 * <p>Go evaluates the deferred function value and its arguments immediately
 * and invokes the call when the surrounding function returns (or unwinds).
 * A {@code DeferredCall} is that captured unit: {@link #invoke} performs
 * the deferred invocation. The front end that captures it implements it
 * over its own value model.
 *
 * <p>The {@link Kind} drives {@code recover()} semantics: only a
 * directly-deferred function enables recovery; deferred builtins run with
 * recovery disarmed (gc-verified).
 */
public abstract class DeferredCall {
    /** Whether the deferred call is a function value or a builtin. */
    public enum Kind { FUNC, BUILTIN }

    private final Kind kind;

    /**
     * PKG-039: global push order of this deferred call, stamped by
     * {@link DeferChain#push}. Range-over-func bodies stash their defers
     * in the enclosing frame (gc's {@code deferrangefunc}); at unwind
     * the stashed calls are merged back with the chain by this order so
     * interleaved defers run in true LIFO push order.
     */
    private long seqno;

    protected DeferredCall(Kind kind) {
        this.kind = kind;
    }

    public final Kind kind() {
        return kind;
    }

    /** Stamps the push order (called by {@link DeferChain#push}). */
    final void setSeqno(long seqno) {
        this.seqno = seqno;
    }

    /** The push order stamped at {@link DeferChain#push} time. */
    final long seqno() {
        return seqno;
    }

    /** Invokes the captured deferred call. */
    public abstract void invoke();
}

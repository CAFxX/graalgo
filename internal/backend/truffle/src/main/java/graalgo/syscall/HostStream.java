package graalgo.syscall;

import com.oracle.truffle.api.exception.AbstractTruffleException;
import java.io.IOException;

/**
 * The calls of an embedder's streams, which are host code that may call back. A thread inside one
 * holds what a goroutine may need — an output stream's lock, the one read of the input — so it
 * must not wait for a goroutine: {@link #running} tells whoever would.
 */
public final class HostStream {
    private HostStream() {}

    private static final ThreadLocal<Boolean> INSIDE = ThreadLocal.withInitial(() -> false);

    /** A call of one of the embedder's streams. */
    public interface Call {
        /** The stream's answer: a read's count, else 0. */
        int call() throws IOException;
    }

    /**
     * Runs {@code c} with this thread marked as inside it. A stream that throws an unchecked
     * exception failed as one that throws an {@code IOException} does — say a stream that called
     * back into Go and let the refusal through — and is reported as one: the caller's error path
     * (EIO, output dropped) is the only one. A guest exception (the context's interrupt) is not
     * the stream's and goes on.
     */
    public static int call(Call c) throws IOException {
        boolean outer = INSIDE.get();
        INSIDE.set(true);
        try {
            return c.call();
        } catch (AbstractTruffleException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IOException("the embedder's stream failed", e);
        } finally {
            INSIDE.set(outer);
        }
    }

    /** Whether the calling thread is inside a call of an embedder's stream. */
    public static boolean running() {
        return INSIDE.get();
    }
}

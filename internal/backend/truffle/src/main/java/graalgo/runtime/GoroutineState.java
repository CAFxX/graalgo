package graalgo.runtime;

/**
 * Goroutine-local state of the shared runtime: what a {@code select} left for its goroutine to
 * read. The scheduler swaps it with the goroutine (carrier mode) or installs it for the
 * goroutine's thread.
 */
public final class GoroutineState {
    private static final ThreadLocal<GoroutineState> HOLDER = new ThreadLocal<>();

    /** The result of the goroutine's last {@code select} ({@link ChanOps#selectGo}). */
    Object selectResult;

    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public static GoroutineState current() {
        return HOLDER.get();
    }

    /** Makes {@code next} the calling thread's goroutine state; returns the previous one. */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public static GoroutineState install(GoroutineState next) {
        GoroutineState prev = HOLDER.get();
        HOLDER.set(next);
        return prev;
    }
}

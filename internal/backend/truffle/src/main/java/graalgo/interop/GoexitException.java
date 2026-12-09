package graalgo.interop;

/**
 * A {@code runtime.Goexit} in a callback on the calling goroutine (ADR-0026 §5), thrown into the
 * foreign code that made the callback so its handlers run. Foreign code cannot stop it: the
 * bracket the callback belongs to resumes the Goexit however the foreign call ends.
 */
final class GoexitException extends GoGuestException {
    private static final long serialVersionUID = 1L;

    GoexitException() {
        super("runtime.Goexit: the goroutine that made the call exits", GoNil.INSTANCE);
    }
}

package graalgo.interop;

/**
 * The non-nil trailing {@code error} result of a host-initiated call (ADR-0025 S2,
 * truffle-design §5.3): the message is its {@code Error()}, {@code value} the error. Also a
 * {@code runtime.Goexit} in the call ({@code value} nil): control flow never crosses the boundary.
 */
final class GoError extends GoGuestException {
    private static final long serialVersionUID = 1L;

    GoError(String message, Object value) {
        super(message, value);
    }
}

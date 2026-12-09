package graalgo.interop;

/**
 * The non-nil trailing {@code error} result of a Go function that foreign code called (ADR-0025
 * S2, truffle-design §5.3; ADR-0026 §5 for a callback, whose message is rendered when asked for):
 * the message is its {@code Error()}, {@code value} the error. Also a {@code runtime.Goexit} in a
 * call on a goroutine of its own ({@code value} nil): control flow never crosses the boundary.
 */
final class GoError extends GoGuestException {
    private static final long serialVersionUID = 1L;

    GoError(String message, Object value) {
        super(message, value);
    }

    GoError(java.util.function.Supplier<String> render, Object value) {
        super(render, value);
    }
}

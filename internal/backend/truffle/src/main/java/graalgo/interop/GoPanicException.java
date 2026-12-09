package graalgo.interop;

/**
 * An unrecovered panic of a Go function that foreign code called (ADR-0025 S2, ADR-0026 §5). On a
 * goroutine of its own (a host thread's call) it is caught there — there is no Go caller to
 * crash, so the program goes on — and its message is gc's {@code panic: …} line(s), rendered on
 * that goroutine. In a callback on the calling goroutine the panic is that goroutine's, and
 * resumes in its Go frames if the exception comes back unhandled; the message is rendered when
 * asked for. {@code value} is the panic value.
 */
final class GoPanicException extends GoGuestException {
    private static final long serialVersionUID = 1L;

    GoPanicException(String message, Object value) {
        super(message, value);
    }

    GoPanicException(java.util.function.Supplier<String> render, Object value) {
        super(render, value);
    }
}

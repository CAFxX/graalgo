package graalgo.interop;

/**
 * An unrecovered panic of a host-initiated call (ADR-0025 S2): caught on the call's goroutine —
 * there is no Go caller to crash, so the program goes on — and thrown to the host. The message
 * is gc's {@code panic: …} line(s), rendered on that goroutine; {@code value} is the panic value.
 */
final class GoPanicException extends GoGuestException {
    private static final long serialVersionUID = 1L;

    GoPanicException(String message, Object value) {
        super(message, value);
    }
}

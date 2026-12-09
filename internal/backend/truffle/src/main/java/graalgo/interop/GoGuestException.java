package graalgo.interop;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.TruffleLanguage;
import com.oracle.truffle.api.exception.AbstractTruffleException;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.UnknownIdentifierException;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import graalgo.language.GoLanguage;

/**
 * How a call of a Go function from foreign code failed, thrown to that code (ADR-0025 S2,
 * ADR-0026 §5): a guest exception ({@code isException}, type {@code RUNTIME_ERROR}) whose message
 * is gc's text and whose one member, {@code value}, is the Go value — the panic value, or the
 * {@code error}. A callback on the calling goroutine renders its message lazily: Go's
 * {@code Error()}/{@code String()} runs only when foreign code asks for it, as a callback.
 */
@ExportLibrary(InteropLibrary.class)
abstract class GoGuestException extends AbstractTruffleException {
    private static final long serialVersionUID = 1L;
    private static final String VALUE = "value";

    /** The Go value, converted for the host. */
    private final transient Object value;
    /** Renders the message on first use, or null when it was given. */
    private final transient java.util.function.Supplier<String> render;
    private transient volatile String rendered;

    GoGuestException(String message, Object value) {
        super(message);
        this.value = value;
        this.render = null;
    }

    GoGuestException(java.util.function.Supplier<String> render, Object value) {
        super((String) null);
        this.value = value;
        this.render = render;
    }

    /**
     * The member that names the exception across contexts (ADR-0026 §5 rows 3 and 5): readable,
     * never listed, it reads the exception's serial number. Truffle's wrapper of the exception in
     * each context it crosses forwards the read, and a number crosses contexts as itself; the
     * exception's own interop identity does not serve, since a wrapper from another context is
     * never identical, and neither do objects read through it (they come back wrapped).
     */
    static final String IDENTITY = "graalgo.crossing";

    /** Serial numbers: unique in the JVM, so no two exceptions of any contexts share one. */
    private static final java.util.concurrent.atomic.AtomicLong SERIALS = new java.util.concurrent.atomic.AtomicLong();

    private final long identity = SERIALS.incrementAndGet();

    /** This exception's serial number, compared with what {@link #IDENTITY} reads of a wrapper. */
    final long identity() {
        return identity;
    }

    @Override
    @TruffleBoundary
    public final String getMessage() {
        if (render == null) {
            return super.getMessage();
        }
        String m = rendered;
        if (m == null) {
            m = render.get();
            rendered = m;
        }
        return m;
    }

    @ExportMessage
    boolean hasLanguage() {
        return true;
    }

    @ExportMessage
    Class<? extends TruffleLanguage<?>> getLanguage() {
        return GoLanguage.class;
    }

    @ExportMessage
    @TruffleBoundary
    Object toDisplayString(@SuppressWarnings("unused") boolean allowSideEffects) {
        return getMessage();
    }

    @ExportMessage
    boolean hasMembers() {
        return true;
    }

    @ExportMessage
    Object getMembers(@SuppressWarnings("unused") boolean includeInternal) {
        return new GoTuple(VALUE);
    }

    @ExportMessage
    boolean isMemberReadable(String member) {
        return VALUE.equals(member) || IDENTITY.equals(member);
    }

    @ExportMessage
    Object readMember(String member) throws UnknownIdentifierException {
        if (VALUE.equals(member)) {
            return value;
        }
        if (IDENTITY.equals(member)) {
            return identity;
        }
        throw UnknownIdentifierException.create(member);
    }
}

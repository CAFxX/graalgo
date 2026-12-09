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
        return VALUE.equals(member);
    }

    @ExportMessage
    Object readMember(String member) throws UnknownIdentifierException {
        if (!VALUE.equals(member)) {
            throw UnknownIdentifierException.create(member);
        }
        return value;
    }
}

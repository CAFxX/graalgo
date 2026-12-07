package graalgo.interop;

import com.oracle.truffle.api.TruffleLanguage;
import com.oracle.truffle.api.exception.AbstractTruffleException;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.UnknownIdentifierException;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import graalgo.language.GoLanguage;

/**
 * How a host-initiated call failed, thrown to the host (ADR-0025 S2): a guest exception
 * ({@code isException}, type {@code RUNTIME_ERROR}) whose message is gc's text and whose one
 * member, {@code value}, is the Go value — the panic value, or the {@code error}.
 */
@ExportLibrary(InteropLibrary.class)
abstract class GoGuestException extends AbstractTruffleException {
    private static final long serialVersionUID = 1L;
    private static final String VALUE = "value";

    /** The Go value, converted for the host. */
    private final transient Object value;

    GoGuestException(String message, Object value) {
        super(message);
        this.value = value;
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

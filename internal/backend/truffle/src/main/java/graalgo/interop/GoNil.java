package graalgo.interop;

import com.oracle.truffle.api.TruffleLanguage;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.TruffleObject;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import graalgo.language.GoLanguage;

/**
 * Go's {@code nil} — of a pointer, slice, map, func, channel or interface — at the boundary: the
 * one null object (playbook §9; Java {@code null} is not an interop value). A null exports
 * nothing but {@code isNull} and its language.
 */
@ExportLibrary(InteropLibrary.class)
final class GoNil implements TruffleObject {
    static final GoNil INSTANCE = new GoNil();

    private GoNil() {}

    @ExportMessage
    boolean isNull() {
        return true;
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
        return "nil";
    }
}

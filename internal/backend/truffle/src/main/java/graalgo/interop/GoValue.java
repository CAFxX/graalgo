package graalgo.interop;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.TruffleLanguage;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.TruffleObject;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import graalgo.go.types.GoType;
import graalgo.language.GoLanguage;

/**
 * A Go value of a known static type, seen by the host (ADR-0025 S2): what every view answers —
 * its language, its meta-object (the type, {@link GoTypeMeta}) and a display string. Subclasses
 * export the messages of their kind.
 */
@ExportLibrary(InteropLibrary.class)
abstract class GoValue implements TruffleObject {
    /** The value's Go type (for a struct pointer, the pointer type). */
    final GoType type;

    GoValue(GoType type) {
        this.type = type;
    }

    /**
     * The Go value in carrier form, for a conversion back into Go ({@link ToGo}) to the view's own
     * type: a fresh copy where Go assignment copies (structs, arrays).
     */
    abstract Object carrier();

    /** The display string: type-directed, never Go code ({@code fmt} is not reimplemented). */
    abstract String display();

    @ExportMessage
    boolean hasLanguage() {
        return true;
    }

    @ExportMessage
    Class<? extends TruffleLanguage<?>> getLanguage() {
        return GoLanguage.class;
    }

    @ExportMessage
    boolean hasMetaObject() {
        return true;
    }

    @ExportMessage
    Object getMetaObject() {
        return new GoTypeMeta(type);
    }

    @ExportMessage
    @TruffleBoundary
    Object toDisplayString(@SuppressWarnings("unused") boolean allowSideEffects) {
        return display();
    }
}

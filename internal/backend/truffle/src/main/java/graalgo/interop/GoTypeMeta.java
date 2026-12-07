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
 * A Go type as a meta-object (ADR-0025 S2): its simple and qualified names are gc's {@code %T};
 * its instances are the views of that exact type.
 */
@ExportLibrary(InteropLibrary.class)
final class GoTypeMeta implements TruffleObject {
    private final GoType type;

    GoTypeMeta(GoType type) {
        this.type = type;
    }

    @ExportMessage
    boolean isMetaObject() {
        return true;
    }

    @ExportMessage
    @TruffleBoundary
    Object getMetaSimpleName() {
        return type.str();
    }

    @ExportMessage
    @TruffleBoundary
    Object getMetaQualifiedName() {
        return type.str();
    }

    @ExportMessage
    @TruffleBoundary
    boolean isMetaInstance(Object instance) {
        return instance instanceof GoValue v && ToGo.same(v.type, type);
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
        return type.str();
    }
}

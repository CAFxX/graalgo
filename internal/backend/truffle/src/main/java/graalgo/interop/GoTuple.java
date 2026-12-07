package graalgo.interop;

import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.InvalidArrayIndexException;
import com.oracle.truffle.api.interop.TruffleObject;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;

/**
 * A read-only array of interop values (ADR-0025 S2): a call's results when there are several,
 * a member list, a map entry ({@code [key, value]}). Not a Go value: it has no Go type.
 */
@ExportLibrary(InteropLibrary.class)
final class GoTuple implements TruffleObject {
    private final Object[] values;

    GoTuple(Object... values) {
        this.values = values;
    }

    @ExportMessage
    boolean hasArrayElements() {
        return true;
    }

    @ExportMessage
    long getArraySize() {
        return values.length;
    }

    @ExportMessage
    boolean isArrayElementReadable(long index) {
        return index >= 0 && index < values.length;
    }

    @ExportMessage
    Object readArrayElement(long index) throws InvalidArrayIndexException {
        if (index < 0 || index >= values.length) {
            throw InvalidArrayIndexException.create(index);
        }
        return values[(int) index];
    }
}

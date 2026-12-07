package graalgo.interop;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.InvalidArrayIndexException;
import com.oracle.truffle.api.interop.UnsupportedTypeException;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import graalgo.go.runtime.Values;
import graalgo.go.types.GoType;
import graalgo.go.values.Flat;
import graalgo.go.values.Slice;

/**
 * The elements of a slice or an array as array elements (ADR-0025 S2): readable and modifiable
 * within the length, never insertable or removable. A slice other than {@code []byte} is a view
 * of its backing store (a write is the Go program's {@code s[i] = v}, and the host sees the
 * program's writes); an array and a {@code []byte} are copies taken at the boundary (SPEC §4.3).
 */
@ExportLibrary(InteropLibrary.class)
final class GoSequence extends GoValue {
    private final GoType elem;
    private final Flat base;
    private final int prim;
    private final int ref;
    private final int byt;
    private final int len;
    private final int cap;

    /** Elements {@code [0, len)} of type {@code elem} of {@code base} from the given offsets. */
    GoSequence(GoType type, Flat base, int prim, int ref, int byt, int len, int cap) {
        super(type);
        this.elem = type.u().elem;
        this.base = base;
        this.prim = prim;
        this.ref = ref;
        this.byt = byt;
        this.len = len;
        this.cap = cap;
    }

    @Override
    Object carrier() {
        if (type.u().kind == GoType.ARRAY) {
            return base.copy();
        }
        return new Slice(base, prim, ref, byt, len, cap);
    }

    @Override
    String display() {
        return type.str() + "{…}";
    }

    @ExportMessage
    boolean hasArrayElements() {
        return true;
    }

    @ExportMessage
    long getArraySize() {
        return len;
    }

    @ExportMessage(name = "isArrayElementReadable")
    @ExportMessage(name = "isArrayElementModifiable")
    boolean inBounds(long index) {
        return index >= 0 && index < len;
    }

    @ExportMessage
    boolean isArrayElementInsertable(@SuppressWarnings("unused") long index) {
        return false;
    }

    @ExportMessage
    @TruffleBoundary
    Object readArrayElement(long index) throws InvalidArrayIndexException {
        int i = checkIndex(index);
        return ToInterop.convert(elem, Values.load(elem, base, prim + i * elem.nPrim(), ref + i * elem.nRef(),
                byt + i * elem.nByte()));
    }

    @ExportMessage
    @TruffleBoundary
    void writeArrayElement(long index, Object value) throws InvalidArrayIndexException, UnsupportedTypeException {
        int i = checkIndex(index);
        Object v = ToGo.convert(elem, value);
        Values.store(elem, base, prim + i * elem.nPrim(), ref + i * elem.nRef(), byt + i * elem.nByte(), v);
    }

    private int checkIndex(long index) throws InvalidArrayIndexException {
        if (!inBounds(index)) {
            throw InvalidArrayIndexException.create(index);
        }
        return (int) index;
    }
}

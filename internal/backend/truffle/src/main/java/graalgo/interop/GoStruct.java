package graalgo.interop;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.UnknownIdentifierException;
import com.oracle.truffle.api.interop.UnsupportedTypeException;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import com.oracle.truffle.api.utilities.TriState;
import graalgo.go.runtime.Values;
import graalgo.go.types.GoType;
import graalgo.go.values.Flat;
import graalgo.go.values.Ptr;
import java.util.ArrayList;
import java.util.List;

/**
 * A struct's exported fields as members (ADR-0025 S2), readable and modifiable. A struct value
 * is a private copy taken at the boundary; a pointer to a struct ({@code shared}) is the
 * program's own object: writes are the program's {@code p.F = v}, the host sees the program's
 * writes, and two views of one pointer are identical. Unexported and promoted fields are not
 * members.
 */
@ExportLibrary(InteropLibrary.class)
final class GoStruct extends GoValue {
    /** The struct type: {@link #type} itself, or its pointer's element. */
    private final GoType struct;
    private final Flat obj;
    private final int prim;
    private final int ref;
    private final int byt;
    private final boolean shared;

    /**
     * The struct at the given offsets of {@code obj}; {@code type} is the struct type, or for a
     * shared view the pointer type.
     */
    GoStruct(GoType type, Flat obj, int prim, int ref, int byt, boolean shared) {
        super(type);
        this.struct = shared ? type.u().elem : type;
        this.obj = obj;
        this.prim = prim;
        this.ref = ref;
        this.byt = byt;
        this.shared = shared;
    }

    @Override
    Object carrier() {
        return shared ? pointer() : value();
    }

    /** A pointer to the struct, in carrier form. */
    Object pointer() {
        return Ptr.make(obj, prim, ref, byt);
    }

    /** The struct value: a fresh copy. */
    Object value() {
        return Values.load(struct, obj, prim, ref, byt);
    }

    /** The struct type, for conversions between {@code T} and {@code *T} views. */
    GoType structType() {
        return struct;
    }

    @Override
    String display() {
        return (shared ? "&" : "") + struct.str() + "{…}";
    }

    @ExportMessage
    boolean hasMembers() {
        return true;
    }

    @ExportMessage
    @TruffleBoundary
    Object getMembers(@SuppressWarnings("unused") boolean includeInternal) {
        List<String> names = new ArrayList<>();
        for (GoType.Field f : struct.u().fields) {
            if (f.pkg.isEmpty()) {
                names.add(f.name);
            }
        }
        return new GoTuple(names.toArray());
    }

    @ExportMessage(name = "isMemberReadable")
    @ExportMessage(name = "isMemberModifiable")
    @TruffleBoundary
    boolean isField(String member) {
        return field(member) != null;
    }

    @ExportMessage
    boolean isMemberInsertable(@SuppressWarnings("unused") String member) {
        return false;
    }

    @ExportMessage
    @TruffleBoundary
    Object readMember(String member) throws UnknownIdentifierException {
        GoType.Field f = existingField(member);
        return ToInterop.convert(f.type, Values.load(f.type, obj, prim + f.primOff(), ref + f.refOff(), byt + f.byteOff()));
    }

    @ExportMessage
    @TruffleBoundary
    void writeMember(String member, Object value) throws UnknownIdentifierException, UnsupportedTypeException {
        GoType.Field f = existingField(member);
        Object v = ToGo.convert(f.type, value);
        Values.store(f.type, obj, prim + f.primOff(), ref + f.refOff(), byt + f.byteOff(), v);
    }

    @ExportMessage
    TriState isIdenticalOrUndefined(Object other) {
        if (other == this) {
            return TriState.TRUE;
        }
        if (!(other instanceof GoStruct o)) {
            return TriState.UNDEFINED;
        }
        // The type too: a struct and its first field share an address, as pointers of two types.
        return TriState.valueOf(shared && o.shared && obj == o.obj && prim == o.prim && ref == o.ref && byt == o.byt
                && ToGo.same(type, o.type));
    }

    @ExportMessage
    @TruffleBoundary
    int identityHashCode() {
        return shared ? System.identityHashCode(obj) * 31 + prim * 7 + ref * 3 + byt : System.identityHashCode(this);
    }

    private GoType.Field existingField(String member) throws UnknownIdentifierException {
        GoType.Field f = field(member);
        if (f == null) {
            throw UnknownIdentifierException.create(member);
        }
        return f;
    }

    /** The exported field named {@code member}, or null. */
    private GoType.Field field(String member) {
        for (GoType.Field f : struct.u().fields) {
            if (f.pkg.isEmpty() && f.name.equals(member)) {
                return f;
            }
        }
        return null;
    }
}

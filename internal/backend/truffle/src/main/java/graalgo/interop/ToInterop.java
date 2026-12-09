package graalgo.interop;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import graalgo.go.runtime.Strs;
import graalgo.go.types.GoType;
import graalgo.go.values.Closure;
import graalgo.go.values.Flat;
import graalgo.go.values.GoMap;
import graalgo.go.values.Iface;
import graalgo.go.values.Ptr;
import graalgo.go.values.Slice;
import graalgo.go.values.Str;
import java.util.Arrays;

/**
 * Go → host (ADR-0025 S2's table): a value in carrier form, of static type {@code t}, as an
 * interop value. Scalars cross as Java primitives ({@code Boolean}, {@code Long}, {@code Double},
 * {@code String}); composite values as the view of their kind; every nil as {@link GoNil}; a
 * {@code graalgo/polyglot.Value} as the foreign object it holds ({@link Foreign}).
 */
final class ToInterop {
    private ToInterop() {}

    @TruffleBoundary
    static Object convert(GoType t, Object v) {
        GoType u = t.u();
        switch (u.kind) {
            case GoType.BOOL:
                // A map stores a boolean key as its bits (GoMap.keyAt).
                return v instanceof Long bits ? bits != 0 : v;
            case GoType.INT, GoType.INT8, GoType.INT16, GoType.INT32, GoType.INT64, GoType.UINT8, GoType.UINT16,
                    GoType.UINT32:
                return v;
            case GoType.UINT, GoType.UINT64, GoType.UINTPTR:
                return (long) v < 0 ? new GoUnsigned(t, (long) v) : v;
            case GoType.FLOAT32, GoType.FLOAT64:
                return v;
            case GoType.STRING:
                return string((Str) v);
            case GoType.SLICE:
                return slice(t, (Slice) v);
            case GoType.ARRAY:
                return new GoSequence(t, ((Flat) v).copy(), 0, 0, 0, (int) u.len, (int) u.len);
            case GoType.STRUCT:
                if (Foreign.isValueType(t)) {
                    return Foreign.unwrap((Flat) v); // a graalgo/polyglot.Value: its foreign object
                }
                return new GoStruct(t, ((Flat) v).copy(), 0, 0, 0, false);
            case GoType.POINTER:
                return pointer(t, v);
            case GoType.MAP:
                return v == null ? GoNil.INSTANCE : new GoMapView(t, (GoMap) v);
            case GoType.FUNC:
                if (v == null) {
                    return GoNil.INSTANCE;
                }
                // Foreign code may keep it and call it from any thread (ADR-0026 §4).
                graalgo.language.GoContext.get(null).process().scheduler().externalCallersPossible();
                return new GoFunction(t, (Closure) v);
            case GoType.INTERFACE:
                return dynamic((Iface) v);
            default:
                // Channels, complex numbers, unsafe.Pointer (BUG-0312).
                return v == null ? GoNil.INSTANCE : new GoOpaque(t, v);
        }
    }

    /** An interface value: its dynamic value converted by its dynamic type. */
    private static Object dynamic(Iface i) {
        if (i == null) {
            return GoNil.INSTANCE;
        }
        if (i.data instanceof graalgo.runtime.GoErrorValue) {
            // A runtime error's value is the runtime's own object, not a Go value of its type.
            return new GoOpaque(i.type, i.data);
        }
        return convert(i.type, i.data);
    }

    /** A slice is a view; a {@code []byte} a copy (SPEC §4.3: bytes copy at the boundary). */
    private static Object slice(GoType t, Slice s) {
        if (s.base() == null) {
            return GoNil.INSTANCE;
        }
        if (t.u().elem.u().kind != GoType.UINT8) {
            return new GoSequence(t, s.base(), s.prim(), s.ref(), s.byt(), s.len(), s.cap());
        }
        byte[] copy = Arrays.copyOfRange(s.base().bytes, s.byt(), s.byt() + s.len());
        Flat base = new Flat(s.base().type, Flat.NO_PRIMS, Flat.NO_REFS, copy);
        return new GoSequence(t, base, 0, 0, 0, copy.length, copy.length);
    }

    /** A pointer to a struct is the shared struct; any other pointer is opaque (BUG-0312). */
    private static Object pointer(GoType t, Object v) {
        if (v == null) {
            return GoNil.INSTANCE;
        }
        if (t.u().elem.u().kind != GoType.STRUCT) {
            return new GoOpaque(t, v);
        }
        if (v instanceof Ptr p) {
            return new GoStruct(t, p.obj(), p.prim(), p.ref(), p.byt(), true);
        }
        return new GoStruct(t, (Flat) v, 0, 0, 0, true);
    }

    /** A Go string as Java text: UTF-8 decoded as Go's {@code []rune(s)}, each invalid byte U+FFFD. */
    static String string(Str s) {
        StringBuilder sb = new StringBuilder(s.len);
        int end = s.off + s.len;
        for (int i = s.off; i < end;) {
            long d = Strs.decode(s.b, i, end);
            sb.appendCodePoint((int) d);
            i += (int) (d >>> 32);
        }
        return sb.toString();
    }
}

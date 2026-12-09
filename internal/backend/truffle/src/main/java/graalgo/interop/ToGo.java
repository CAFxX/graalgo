package graalgo.interop;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.interop.InteropException;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.UnsupportedTypeException;
import graalgo.go.nodes.Data;
import graalgo.go.runtime.Values;
import graalgo.go.types.GoType;
import graalgo.go.types.TypeTable;
import graalgo.go.values.Flat;
import graalgo.go.values.GoMap;
import graalgo.go.values.Iface;
import graalgo.go.values.Slice;
import graalgo.go.values.Str;
import graalgo.language.GoLanguage;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

/**
 * Host → Go (ADR-0025 S2): an interop value as a value of Go type {@code t}, in carrier form, or
 * {@link UnsupportedTypeException}. Booleans, numbers and strings convert to the target kind
 * with a range check (no silent truncation; a {@code float32} rounds as Go's conversion does);
 * a null to a nilable kind's nil; a view of the same Go type to its own value; host arrays to
 * slices and arrays and host hashes to maps, element by element (copies); to an interface, the
 * natural Go type ({@code bool}, {@code int}, {@code float64}, {@code string}, a view's own) when
 * that type implements it; to a {@code graalgo/polyglot.Value}, or to an interface when no Go
 * type is natural, a handle ({@link Foreign}: a program that imports the package); an executable
 * to a func type, an adapter that calls it ({@link Foreign#adapter}, in such a program). Anything
 * else — host objects to structs — is unsupported.
 */
final class ToGo {
    private ToGo() {}

    /** Go type identity: the descriptors are interned by key. */
    static boolean same(GoType a, GoType b) {
        return a == b || a.key.equals(b.key);
    }

    /** Argument {@code i} of a host call converted to parameter type {@code t}. */
    static Object argument(GoType t, Object[] arguments, int i) throws UnsupportedTypeException {
        try {
            return convert(t, arguments[i]);
        } catch (UnsupportedTypeException e) {
            throw UnsupportedTypeException.create(arguments, "argument " + i + ": " + e.getMessage());
        }
    }

    @TruffleBoundary
    static Object convert(GoType t, Object x) throws UnsupportedTypeException {
        return convert(t, x, 0, new Budget());
    }

    /** The deepest nesting of host arrays and hashes one conversion follows: a host value may contain itself. */
    private static final int MAX_DEPTH = 200;
    /**
     * The most array elements and hash entries one conversion reads, all levels together: depth
     * alone does not bound a host value that shares its parts, which costs width^depth to walk.
     */
    private static final int MAX_ELEMENTS = 1 << 24;

    /** What one conversion may still read. */
    private static final class Budget {
        private int left = MAX_ELEMENTS;

        void take(Object x, GoType t) throws UnsupportedTypeException {
            if (left-- == 0) {
                throw UnsupportedTypeException.create(new Object[] {x},
                        "cannot use a value of more than " + MAX_ELEMENTS + " elements as Go " + t.str());
            }
        }
    }

    /** The most room made for a host container's claimed size before its elements are read. */
    private static final int CLAIMED = 1024;

    private static Object convert(GoType t, Object x, int depth, Budget budget)
            throws UnsupportedTypeException {
        if (x instanceof GoValue v && same(v.type, t)) {
            return v.carrier();
        }
        if (t.u().kind == GoType.STRUCT && Foreign.isValueType(t)) {
            return Foreign.wrap(t, x); // a graalgo/polyglot.Value: a handle to anything, null included
        }
        InteropLibrary lib = InteropLibrary.getUncached(x);
        GoType u = t.u();
        if (depth > MAX_DEPTH) {
            throw UnsupportedTypeException.create(new Object[] {x}, "cannot use a value nested more than " + MAX_DEPTH
                    + " deep as Go " + t.str());
        }
        try {
            if (lib.isNull(x)) {
                return switch (u.kind) {
                    case GoType.POINTER, GoType.SLICE, GoType.MAP, GoType.FUNC, GoType.CHAN, GoType.INTERFACE,
                            GoType.UNSAFE_POINTER -> u.zero();
                    default -> throw unsupported(x, t, "nil");
                };
            }
            switch (u.kind) {
                case GoType.BOOL:
                    if (lib.isBoolean(x)) {
                        return lib.asBoolean(x);
                    }
                    break;
                case GoType.INT, GoType.INT8, GoType.INT16, GoType.INT32, GoType.INT64, GoType.UINT, GoType.UINT8,
                        GoType.UINT16, GoType.UINT32, GoType.UINT64, GoType.UINTPTR:
                    if (lib.isNumber(x)) {
                        return integer(t, x, lib);
                    }
                    break;
                case GoType.FLOAT64:
                    if (lib.fitsInDouble(x)) {
                        return lib.asDouble(x);
                    }
                    break;
                case GoType.FLOAT32:
                    if (lib.fitsInDouble(x)) {
                        return (double) (float) lib.asDouble(x); // Go's float32(x): rounds
                    }
                    break;
                case GoType.STRING:
                    if (lib.isString(x)) {
                        return goString(lib.asString(x));
                    }
                    break;
                case GoType.SLICE:
                    if (lib.hasArrayElements(x)) {
                        return slice(u.elem, elements(x, lib, -1, t, depth, budget));
                    }
                    break;
                case GoType.ARRAY:
                    if (lib.hasArrayElements(x)) {
                        return array(u, elements(x, lib, u.len, t, depth, budget));
                    }
                    break;
                case GoType.MAP:
                    if (lib.hasHashEntries(x)) {
                        return map(u, x, lib, depth, budget);
                    }
                    break;
                case GoType.STRUCT:
                    if (x instanceof GoStruct s && same(s.structType(), t)) {
                        return s.value(); // *T to T: the pointee, copied
                    }
                    break;
                case GoType.POINTER:
                    if (x instanceof GoStruct s && same(s.structType(), u.elem)) {
                        return s.pointer(); // T to *T: a pointer to the view's own copy
                    }
                    break;
                case GoType.INTERFACE:
                    return boxed(t, x, lib);
                case GoType.FUNC:
                    if (lib.isExecutable(x) && Foreign.adapts()) {
                        return Foreign.adapter(t.u(), x); // ADR-0026 §1: needs graalgo/polyglot's errors
                    }
                    break;
                default:
                    break;
            }
        } catch (UnsupportedTypeException e) {
            throw e; // a part's: already says which value and type, once (not once per level)
        } catch (InteropException e) {
            throw unsupported(x, t, e.getMessage());
        }
        throw unsupported(x, t, null);
    }

    private static UnsupportedTypeException unsupported(Object x, GoType t, String why) {
        return UnsupportedTypeException.create(new Object[] {x},
                "cannot use " + display(x) + " as Go " + t.str() + (why == null ? "" : " (" + why + ")"));
    }

    private static String display(Object x) {
        try {
            return InteropLibrary.getUncached().asString(InteropLibrary.getUncached().toDisplayString(x));
        } catch (InteropException | RuntimeException e) {
            return x.getClass().getSimpleName();
        }
    }

    /** A number in the range of integer type {@code t}, or unsupported (never truncated). */
    private static long integer(GoType t, Object x, InteropLibrary lib) throws InteropException {
        GoType u = t.u();
        int bits = u.bits();
        if (lib.fitsInLong(x)) {
            long v = lib.asLong(x);
            boolean ok = u.isUnsigned() ? v >= 0 && (bits == 64 || v < (1L << bits))
                    : bits == 64 || (v >= -(1L << (bits - 1)) && v < (1L << (bits - 1)));
            if (ok) {
                return v;
            }
        } else if (u.isUnsigned() && bits == 64 && lib.fitsInBigInteger(x)) {
            BigInteger big = lib.asBigInteger(x);
            if (big.signum() >= 0 && big.bitLength() <= 64) {
                return big.longValue();
            }
        }
        throw unsupported(x, t, "out of range"); // the type as declared: main.Celsius, not int8
    }

    /** Java text as a Go string: UTF-8, an unpaired surrogate as U+FFFD (Go's encoding of an invalid rune). */
    static Str goString(String s) {
        StringBuilder sb = null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!Character.isSurrogate(c)) {
                continue;
            }
            boolean paired = Character.isHighSurrogate(c) && i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1));
            if (paired) {
                i++;
                continue;
            }
            if (sb == null) {
                sb = new StringBuilder(s);
            }
            sb.setCharAt(i, '�');
        }
        return new Str((sb == null ? s : sb.toString()).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * The elements of a host array converted to the element type of slice or array type {@code t};
     * {@code want} >= 0 is the required length.
     */
    private static Object[] elements(Object x, InteropLibrary lib, long want, GoType t, int depth, Budget budget)
            throws InteropException {
        GoType elem = t.u().elem;
        long n = lib.getArraySize(x);
        if (want >= 0 && n != want) {
            throw unsupported(x, t, n + " elements");
        }
        if (n > Integer.MAX_VALUE) {
            throw unsupported(x, t, "too many elements");
        }
        // The size is the host's claim: room grows with the elements actually read.
        ArrayList<Object> out = new ArrayList<>((int) Math.min(n, CLAIMED));
        for (int i = 0; i < n; i++) {
            budget.take(x, t);
            out.add(convert(elem, lib.readArrayElement(x, i), depth + 1, budget));
        }
        return out.toArray();
    }

    /** A new slice holding {@code carriers}: empty, never nil, when there are none. */
    static Slice slice(GoType elem, Object[] carriers) {
        Flat base = Data.backing(elem, carriers.length);
        store(elem, base, carriers);
        return new Slice(base, 0, 0, 0, carriers.length, carriers.length);
    }

    private static Flat array(GoType u, Object[] carriers) {
        Flat f = u.zeroFlat();
        store(u.elem, f, carriers);
        return f;
    }

    private static void store(GoType elem, Flat f, Object[] carriers) {
        for (int i = 0; i < carriers.length; i++) {
            Values.store(elem, f, i * elem.nPrim(), i * elem.nRef(), i * elem.nByte(), carriers[i]);
        }
    }

    /** A new map holding the host hash's entries, keys and values converted. */
    private static GoMap map(GoType u, Object x, InteropLibrary lib, int depth, Budget budget)
            throws InteropException {
        long size = lib.getHashSize(x);
        GoMap m = new GoMap(u.mapKey, u.elem, (int) Math.min(size, CLAIMED));
        Object it = lib.getHashEntriesIterator(x);
        InteropLibrary iter = InteropLibrary.getUncached(it);
        while (iter.hasIteratorNextElement(it)) {
            budget.take(x, u);
            Object entry = iter.getIteratorNextElement(it);
            InteropLibrary e = InteropLibrary.getUncached(entry);
            Object key = convert(u.mapKey, e.readArrayElement(entry, 0), depth + 1, budget);
            Object value = convert(u.elem, e.readArrayElement(entry, 1), depth + 1, budget);
            int at = GoMapView.put(m, key);
            Values.store(m.valType, m.vals, at * m.vp, at * m.vr, at * m.vb, value);
        }
        return m;
    }

    /**
     * A host value in an interface: a view as its own Go value, else the natural Go type of a
     * boolean, number or string; the dynamic type must implement the interface.
     */
    private static Object boxed(GoType iface, Object x, InteropLibrary lib) throws InteropException {
        TypeTable types = GoLanguage.get(null).runtimeTypes().table;
        GoType dyn;
        Object data;
        if (x instanceof GoValue v) {
            dyn = v.type;
            data = v.carrier();
        } else if (lib.isBoolean(x)) {
            dyn = types.basic(GoType.BOOL);
            data = lib.asBoolean(x);
        } else if (lib.isString(x)) {
            dyn = types.string;
            data = goString(lib.asString(x));
        } else if (!(x instanceof Double || x instanceof Float) && lib.fitsInLong(x)) {
            // A host float with an integral value stays a float: 2.0 is not Go's int 2.
            dyn = types.basic(GoType.INT);
            data = lib.asLong(x);
        } else if (lib.fitsInDouble(x)) {
            dyn = types.basic(GoType.FLOAT64);
            data = lib.asDouble(x);
        } else if (Foreign.boxed(x) instanceof Iface handle) {
            // Any other foreign value: a graalgo/polyglot.Value when the program has the type.
            dyn = handle.type;
            data = handle.data;
        } else {
            throw unsupported(x, iface, null);
        }
        if (iface.u().imethods.length > 0 && dyn.itab(iface) == null) {
            throw unsupported(x, iface, dyn.str() + " does not implement it");
        }
        return new Iface(dyn, data);
    }
}

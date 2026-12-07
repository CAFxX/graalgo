package graalgo.interop;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.StopIterationException;
import com.oracle.truffle.api.interop.TruffleObject;
import com.oracle.truffle.api.interop.UnknownKeyException;
import com.oracle.truffle.api.interop.UnsupportedTypeException;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import graalgo.go.runtime.Values;
import graalgo.go.types.GoType;
import graalgo.go.values.GoMap;

/**
 * A map as hash entries (ADR-0025 S2): a view of the program's map — reads, writes, removals
 * and iteration are the program's {@code m[k]}, {@code m[k] = v}, {@code delete} and
 * {@code range} (random order per iterator, as in Go). Keys and values convert by the map's
 * static key and value types; a key that does not convert names no entry. Maps never export
 * members, also for string keys (truffle-design §5.2). A map is not safe for concurrent use: the
 * host racing a goroutine that writes it is a data race of the program.
 */
@ExportLibrary(InteropLibrary.class)
final class GoMapView extends GoValue {
    private final GoMap map;

    GoMapView(GoType type, GoMap map) {
        super(type);
        this.map = map;
    }

    @Override
    Object carrier() {
        return map;
    }

    @Override
    String display() {
        return type.str() + "{…}";
    }

    @ExportMessage
    boolean hasHashEntries() {
        return true;
    }

    @ExportMessage
    long getHashSize() {
        return map.len();
    }

    @ExportMessage(name = "isHashEntryReadable")
    @ExportMessage(name = "isHashEntryModifiable")
    @ExportMessage(name = "isHashEntryRemovable")
    @TruffleBoundary
    boolean isHashEntryExisting(Object key) {
        Object k = key(key);
        return k != NO_KEY && find(map, k) >= 0;
    }

    @ExportMessage
    @TruffleBoundary
    boolean isHashEntryInsertable(Object key) {
        Object k = key(key);
        return k != NO_KEY && find(map, k) < 0;
    }

    @ExportMessage
    @TruffleBoundary
    Object readHashValue(Object key) throws UnknownKeyException {
        int e = existing(key);
        return ToInterop.convert(map.valType, Values.load(map.valType, map.vals, e * map.vp, e * map.vr, e * map.vb));
    }

    @ExportMessage
    @TruffleBoundary
    void writeHashEntry(Object key, Object value) throws UnsupportedTypeException {
        Object v = ToGo.convert(map.valType, value);
        int e = put(map, ToGo.convert(map.keyType, key));
        Values.store(map.valType, map.vals, e * map.vp, e * map.vr, e * map.vb, v);
    }

    @ExportMessage
    @TruffleBoundary
    void removeHashEntry(Object key) throws UnknownKeyException {
        map.delete(existing(key));
    }

    @ExportMessage
    Object getHashEntriesIterator() {
        return new Entries(map);
    }

    private int existing(Object key) throws UnknownKeyException {
        Object k = key(key);
        int e = k == NO_KEY ? -1 : find(map, k);
        if (e < 0) {
            throw UnknownKeyException.create(key);
        }
        return e;
    }

    private static final Object NO_KEY = new Object();

    /** The key in carrier form, or {@link #NO_KEY} when it does not convert to the key type. */
    private Object key(Object key) {
        try {
            return ToGo.convert(map.keyType, key);
        } catch (UnsupportedTypeException e) {
            return NO_KEY;
        }
    }

    /**
     * The entry of key {@code k} (carrier form), or -1: integer and boolean keys by their bits
     * (the map stores a boolean key as 0/1), others by Go equality; an unhashable key (an
     * interface holding a slice) is in no map.
     */
    static int find(GoMap m, Object k) {
        return switch (m.keyType.carrier()) {
            case GoType.C_I64 -> m.find((long) k);
            case GoType.C_BOOL -> m.find((boolean) k ? 1L : 0L);
            default -> {
                try {
                    yield m.find(k);
                } catch (Values.Uncomparable u) {
                    yield -1;
                }
            }
        };
    }

    /** The entry of key {@code k}, inserted with a zero value if absent (Go's {@code m[k] = …}). */
    static int put(GoMap m, Object k) throws UnsupportedTypeException {
        return switch (m.keyType.carrier()) {
            case GoType.C_I64 -> m.put((long) k);
            case GoType.C_BOOL -> m.put((boolean) k ? 1L : 0L);
            default -> {
                try {
                    yield m.put(k);
                } catch (Values.Uncomparable u) {
                    throw UnsupportedTypeException.create(new Object[] {k}, "unhashable map key");
                }
            }
        };
    }

    /** A map iteration: each live entry at most once, as {@code [key, value]}. */
    @ExportLibrary(InteropLibrary.class)
    static final class Entries implements TruffleObject {
        private final GoMap map;
        private final GoMap.Iter iter;
        /** The next entry, -1 at the end, {@link #UNKNOWN} until looked up. */
        private int next = UNKNOWN;
        private static final int UNKNOWN = -2;

        Entries(GoMap map) {
            this.map = map;
            this.iter = new GoMap.Iter(map);
        }

        @ExportMessage
        boolean isIterator() {
            return true;
        }

        @ExportMessage
        @TruffleBoundary
        boolean hasIteratorNextElement() {
            if (next == UNKNOWN) {
                next = iter.next();
            }
            return next >= 0;
        }

        @ExportMessage
        @TruffleBoundary
        Object getIteratorNextElement() throws StopIterationException {
            if (!hasIteratorNextElement()) {
                throw StopIterationException.create();
            }
            int e = next;
            next = UNKNOWN;
            Object key = ToInterop.convert(map.keyType, map.keyAt(e));
            Object value = ToInterop.convert(map.valType,
                    Values.load(map.valType, map.vals, e * map.vp, e * map.vr, e * map.vb));
            return new GoTuple(key, value);
        }
    }
}

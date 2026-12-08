package graalgo.go.values;

/**
 * An interior Go pointer: the referent object plus the slot offsets of the pointee inside it
 * (SPEC §3.4: "Java reference to the referent plus an offset", GG-0075) — one offset per region
 * of {@link Flat}.
 *
 * <p>A pointer to the start of an object has two representations: the {@link Flat} itself (what
 * {@link #make} and the runtime produce) and a {@code Ptr} with all offsets zero (what an
 * address-of with a run-time offset produces, {@code &s[i]}: one class whatever the index, so
 * escape analysis keeps the pointer virtual instead of materializing it where the two classes
 * would merge; docs/arch/performance.md §8.9). Pointer identity is therefore the location, never
 * the Java object: {@link #same} is pointer equality, {@code Unsafe.hashPointer} the matching
 * hash, {@code Values.address} the printed address and {@link #start} the start-of-object test.
 * Everything else reads a pointer by its referent and offsets. The record's own {@code equals}
 * and {@code hashCode} are structural (one representation), never Go equality.
 *
 * <p>The gc byte offset of the location is not stored: it is derived on demand from the
 * referent type's inverse leaf table (the offsets sum to a leaf index), so pointer values do
 * not grow for {@code unsafe} arithmetic (ADR-0015 decision 1).
 */
public record Ptr(Flat obj, int prim, int ref, int byt) {
    /** The pointer to the location, the {@link Flat} itself when that is the object's start. */
    public static Object make(Flat obj, int prim, int ref, int byt) {
        return (prim | ref | byt) == 0 ? obj : new Ptr(obj, prim, ref, byt);
    }

    /** Whether this names its object's start (the location of the {@link Flat} itself). */
    public boolean isStart() {
        return (prim | ref | byt) == 0;
    }

    /**
     * The object {@code p} points to the start of, whatever its representation; null when
     * {@code p} is nil, not a {@link Flat} or {@code Ptr}, or points past the start. The one test
     * the start-of-object fast paths use.
     */
    public static Flat start(Object p) {
        if (p instanceof Flat f) {
            return f;
        }
        return p instanceof Ptr q && q.isStart() ? q.obj : null;
    }

    /** Go pointer equality over every representation (null is nil). */
    public static boolean same(Object a, Object b) {
        if (a == b) {
            return true;
        }
        if (a instanceof Ptr p) {
            if (b instanceof Ptr q) {
                return p.obj == q.obj && p.prim == q.prim && p.ref == q.ref && p.byt == q.byt;
            } else if (b instanceof Flat) {
                return p.obj == b && p.isStart();
            }
        } else if (b instanceof Ptr q && a instanceof Flat) {
            return q.obj == a && q.isStart();
        }
        if (a instanceof Addr x && b instanceof Addr y) {
            return x.v() == y.v();
        }
        // A view names its location by gc byte offset: compare locations, not shapes.
        return (a instanceof View || b instanceof View) && graalgo.go.runtime.Unsafe.sameLocation(a, b);
    }
}

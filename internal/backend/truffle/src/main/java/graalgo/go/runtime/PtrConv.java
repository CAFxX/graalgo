package graalgo.go.runtime;

import graalgo.go.types.GoType;
import graalgo.go.values.Flat;
import graalgo.go.values.Ptr;
import graalgo.go.values.View;

/**
 * A memoized answer of {@link Unsafe#convert}/{@link Unsafe#convertSliced}, for partial
 * evaluation: the conversion of one kind of operand to a site's pointee type as a few guards on
 * the operand and constant data, with no boundary call and no walk of the leaf tables. A
 * conversion node keeps a bounded list of them ({@code Unsafes.ToPtr}); a plan is a pure
 * function of its key, so it is never invalidated.
 *
 * <p>The key is the shape of the operand (the object's start, an interior {@link Ptr}, a
 * {@link View}) and where it points in the referent's layout type:
 *
 * <ul>
 * <li>{@link Fixed}: an object of fixed size (its extent is its type's). The answer depends only
 * on the exact location, so it is one constant outcome, classified from the result the generic
 * path produced.
 * <li>{@link Periodic}: a slice's backing store, whose extent is its length and whose layout
 * repeats per element. The answer depends on the position inside an element and on the extent,
 * which is read from the object: the plan re-derives {@code Unsafe.typed}'s checks from
 * constants. A pointer to element {@code i} is the pointer to element 0 shifted by {@code i}
 * elements' slot counts, so the position of an interior {@link Ptr} ({@code &s[i]}) is the sum
 * of its slot offsets modulo the element's leaf count (the sum is all the generic path reads of
 * them), and that of a view its byte offset modulo the element's size.
 * </ul>
 *
 * Whatever the generic path rejects (the checkptr fatal errors) or no plan covers is {@link
 * #MISS}: the node then takes the generic path, which throws or answers.
 */
public abstract sealed class PtrConv {
    /** The answer of {@link #apply} for an operand this plan does not cover (or that is a fatal error). */
    public static final Object MISS = new Object();

    static final int FLAT = 0;
    static final int PTR = 1;
    static final int VIEW = 2;

    final int shape;
    final GoType lt;

    private PtrConv(int shape, GoType lt) {
        this.shape = shape;
        this.lt = lt;
    }

    /**
     * Whether {@code p} converts to itself for a pointee type {@code u} whatever the object's
     * layout beyond its type: the start of a fixed-size object whose type starts with a {@code u}
     * ({@code reflect}'s {@code *rtype} and {@code internal/abi}'s {@code *Type} over the
     * descriptor of every kind of type: one answer for any number of layouts, no plan per type).
     * Its size covers {@code u}'s, offset 0 is aligned, and the leaves coincide, so
     * {@code Unsafe.typed} and {@code convertSliced} return {@code p}.
     */
    static boolean isIdentity(Object p, GoType u) {
        Flat f = Ptr.start(p);
        return f != null && f.type != null && f.type.startsWith(u);
    }

    /** The conversion of {@code p}, or {@link #MISS}. {@code p} is not null. */
    public abstract Object apply(Object p);

    /**
     * The plan for converting {@code p} to {@code u}, given the generic path's non-fatal answer
     * {@code q} for it; null when no plan covers it. A plan reproduces {@code q} for every operand
     * of its key ({@link #apply}), which {@code PtrConvTest} checks against the generic path.
     */
    static PtrConv build(Object p, Object q, GoType u, boolean sliced) {
        Flat obj;
        int shape;
        if (p instanceof Flat f) {
            obj = f;
            shape = FLAT;
        } else if (p instanceof Ptr r) {
            obj = r.obj();
            shape = PTR;
        } else if (p instanceof View v) {
            obj = v.obj();
            shape = VIEW;
        } else {
            return null;
        }
        GoType lt = obj.type;
        if (lt == null) {
            return null;
        }
        PtrConv plan = lt.kind == GoType.BACKING ? Periodic.of(p, shape, lt, u, sliced) : Fixed.of(p, q, shape, obj, lt);
        if (plan != null && !identical(plan.apply(p), q)) {
            throw new IllegalStateException("pointer conversion plan disagrees with the generic path for " + lt.key);
        }
        return plan;
    }

    /** The same pointer: the same object, or an equal {@link Ptr} or {@link View}. */
    static boolean identical(Object a, Object b) {
        if (a == b) {
            return true;
        } else if (a instanceof Ptr x && b instanceof Ptr y) {
            return x.obj() == y.obj() && x.prim() == y.prim() && x.ref() == y.ref() && x.byt() == y.byt();
        }
        return a instanceof View x && b instanceof View y && x.obj() == y.obj() && x.off() == y.off();
    }

    /** An object of fixed size at an exact location. */
    private static final class Fixed extends PtrConv {
        private static final int SAME = 0;
        private static final int OBJ = 1;
        private static final int PTR_AT = 2;
        private static final int VIEW_AT = 3;

        /** The exact location: the slot offsets of an interior pointer or the byte offset of a view. */
        private final int kp;
        private final int kr;
        private final int kb;
        private final long koff;
        private final int outcome;
        private final int rp;
        private final int rr;
        private final int rb;
        private final long voff;

        private Fixed(int shape, GoType lt, Object p, int outcome, Object q) {
            super(shape, lt);
            if (p instanceof Ptr r) {
                kp = r.prim();
                kr = r.ref();
                kb = r.byt();
            } else {
                kp = kr = kb = 0;
            }
            koff = p instanceof View v ? v.off() : 0;
            this.outcome = outcome;
            rp = q instanceof Ptr r ? r.prim() : 0;
            rr = q instanceof Ptr r ? r.ref() : 0;
            rb = q instanceof Ptr r ? r.byt() : 0;
            voff = q instanceof View v ? v.off() : 0;
        }

        static Fixed of(Object p, Object q, int shape, Flat obj, GoType lt) {
            int outcome;
            if (q == p) {
                outcome = SAME;
            } else if (q == obj) {
                outcome = OBJ;
            } else if (q instanceof Ptr r && r.obj() == obj) {
                outcome = PTR_AT;
            } else if (q instanceof View v && v.obj() == obj) {
                outcome = VIEW_AT;
            } else {
                return null;
            }
            return new Fixed(shape, lt, p, outcome, q);
        }

        @Override
        public Object apply(Object p) {
            Flat obj;
            if (shape == FLAT) {
                if (!(p instanceof Flat f) || f.type != lt) {
                    return MISS;
                }
                obj = f;
            } else if (shape == PTR) {
                if (!(p instanceof Ptr q) || q.obj().type != lt || q.prim() != kp || q.ref() != kr || q.byt() != kb) {
                    return MISS;
                }
                obj = q.obj();
            } else {
                if (!(p instanceof View v) || v.obj().type != lt || v.off() != koff) {
                    return MISS;
                }
                obj = v.obj();
            }
            return switch (outcome) {
                case SAME -> p;
                case OBJ -> obj;
                case PTR_AT -> Ptr.make(obj, rp, rr, rb);
                default -> new View(obj, voff);
            };
        }
    }

    /** A backing store: the position inside an element, the extent from the object. */
    private static final class Periodic extends PtrConv {
        /** The element's gc size (positive) and the position inside an element this plan covers. */
        private final long period;
        private final long cls;
        /** The elements' slot counts per region: the extent is the object's length over them. */
        private final int np;
        private final int nr;
        private final int nb;
        /** Of an interior pointer: the leaves of an element and the one of them this plan covers. */
        private final int leaves;
        private final int leaf;
        /** The pointee's gc size and alignment, and whether its alignment is checked. */
        private final long size;
        private final long align;
        private final boolean checksAlign;
        /** The pointee's leaves coincide with the element's from {@link #cls} on. */
        private final boolean coincides;
        /** {@code sliced}, and the pointee is an array: {@code Unsafe.convertSliced}'s first rule. */
        private final boolean slicedArray;
        /** The slot offsets of the leaf at {@link #cls} of element 0. */
        private final int pb;
        private final int rb0;
        private final int bb;

        private Periodic(int shape, GoType lt, long period, long cls, int leaf, GoType u, boolean sliced, boolean coincides, int pb, int rb0,
                int bb) {
            super(shape, lt);
            this.leaves = lt.elem.nLeaves();
            this.leaf = leaf;
            this.period = period;
            this.cls = cls;
            this.np = lt.elem.nPrim();
            this.nr = lt.elem.nRef();
            this.nb = lt.elem.nByte();
            this.size = u.gcSize();
            this.align = u.gcAlign();
            this.checksAlign = u.hasPointers();
            this.coincides = coincides;
            this.slicedArray = sliced && u.u().kind == GoType.ARRAY;
            this.pb = pb;
            this.rb0 = rb0;
            this.bb = bb;
        }

        static Periodic of(Object p, int shape, GoType lt, GoType u, boolean sliced) {
            long es = lt.elem.gcSize();
            if (es <= 0) {
                return null;
            }
            int leaf = 0;
            long cls = 0; // an object's start
            if (p instanceof Ptr r) {
                leaf = (r.prim() + r.ref() + r.byt()) % lt.elem.nLeaves();
                cls = lt.elem.gcOffOfLeaf(leaf);
            } else if (p instanceof View v) {
                cls = v.off() % es;
            }
            boolean coin = Unsafe.coincides(lt, cls, u);
            int pb = 0;
            int rb = 0;
            int bb = 0;
            if (coin) {
                // The leaf at this position of element 1, less one element's slots: the
                // position's offsets in element 0 (a leaf's slot offsets are linear in the element).
                GoType.Leaf l = lt.leafAt(es + cls);
                if (l == null) {
                    return null;
                }
                pb = l.prim - lt.elem.nPrim();
                rb = l.ref - lt.elem.nRef();
                bb = l.byt - lt.elem.nByte();
            }
            return new Periodic(shape, lt, es, cls, leaf, u, sliced, coin, pb, rb, bb);
        }

        @Override
        public Object apply(Object p) {
            Flat obj;
            long off;
            if (shape == FLAT) {
                if (!(p instanceof Flat f) || f.type != lt) {
                    return MISS;
                }
                obj = f;
                off = 0;
            } else if (shape == PTR) {
                if (!(p instanceof Ptr r) || r.obj().type != lt) {
                    return MISS;
                }
                int k = r.prim() + r.ref() + r.byt();
                if (k % leaves != leaf) {
                    return MISS;
                }
                obj = r.obj();
                off = k / leaves * period + cls;
            } else {
                if (!(p instanceof View v) || v.obj().type != lt || v.off() < 0 || v.off() % period != cls) {
                    return MISS;
                }
                obj = v.obj();
                off = v.off();
            }
            // Unsafe.extent: the element count is the length of the first non-empty region.
            long count = nb > 0 ? obj.bytes.length / nb : np > 0 ? obj.prims.length / np : nr > 0 ? obj.refs.length / nr : 0;
            long ext = count * period;
            if (slicedArray && off <= ext && off + size > ext) {
                return p instanceof View ? p : new View(obj, off);
            }
            if (off > ext || size > 1 && off + size > ext || checksAlign && off % align != 0) {
                return MISS; // the checkptr fatal errors: the generic path raises them
            }
            boolean inside = off + size <= ext && (off < ext || off == 0);
            if (!inside || !coincides) {
                return p instanceof View ? p : new View(obj, off);
            } else if (!(p instanceof View)) {
                return p;
            } else if (off == 0) {
                return obj;
            }
            long i = off / period;
            return Ptr.make(obj, (int) (pb + i * np), (int) (rb0 + i * nr), (int) (bb + i * nb));
        }
    }
}

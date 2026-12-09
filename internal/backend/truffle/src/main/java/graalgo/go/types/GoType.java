package graalgo.go.types;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import graalgo.go.values.Complex;
import graalgo.go.values.Flat;
import graalgo.go.values.Slice;
import graalgo.go.values.Str;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * A Go type descriptor, interned per canonical key in the language-level {@link TypeTable}
 * (toolexec-design §3.4, D7): type identity is reference equality. A defined type has kind
 * {@link #NAMED} and resolves its underlying type and method sets lazily from the declaring
 * package's TYPEDEFS; every other descriptor is structural.
 *
 * <p>The descriptor also owns the flat layout of its values (GG-0072): how many scalar and
 * reference slots a value occupies and at which slot offsets each struct field starts.
 */
public final class GoType {
    // Basic kinds use the GIR BasicKind numbering (1..18).
    public static final int BOOL = 1, INT = 2, INT8 = 3, INT16 = 4, INT32 = 5, INT64 = 6, UINT = 7, UINT8 = 8,
            UINT16 = 9, UINT32 = 10, UINT64 = 11, UINTPTR = 12, FLOAT32 = 13, FLOAT64 = 14, COMPLEX64 = 15,
            COMPLEX128 = 16, STRING = 17, UNSAFE_POINTER = 18;
    public static final int POINTER = 30, SLICE = 31, ARRAY = 32, MAP = 33, CHAN = 34, STRUCT = 35, FUNC = 36,
            INTERFACE = 37, TUPLE = 38, NAMED = 40;
    /**
     * The layout of a slice backing store: elements of {@link #elem} back to back, as many as
     * the object's arrays hold ({@link #backing}). Not a Go type; never the type of a value.
     */
    public static final int BACKING = 39;

    /** Carriers: how a value of the type travels through nodes and where it is stored. */
    public static final int C_I64 = 0, C_F64 = 1, C_BOOL = 2, C_REF = 3, C_FLAT = 4;

    /** A struct field with its slot offsets inside the struct. */
    public static final class Field {
        public final String name;
        /** Import path qualifying an unexported name, "" when exported. */
        public final String pkg;
        public final GoType type;
        public final boolean embedded;
        public final String tag;
        /** The struct type whose field this is; set by its constructor. */
        private GoType owner;
        /**
         * The offsets, set once by the owner's layout. Immutable, so a racy read sees null or
         * all of them; null sends the reader to the owner's layout, which publishes them.
         */
        private Offsets offsets;

        private record Offsets(int prim, int ref, int byt, long gc) {}

        public Field(String name, String pkg, GoType type, boolean embedded, String tag) {
            this.name = name;
            this.pkg = pkg;
            this.type = type;
            this.embedded = embedded;
            this.tag = tag;
        }

        private Offsets offsets() {
            Offsets o = offsets;
            return o != null ? o : laidOut();
        }

        @TruffleBoundary
        private Offsets laidOut() {
            if (owner == null) {
                throw new IllegalStateException("field " + name + " belongs to no struct type (its struct was interned already)");
            }
            owner.layoutSlow();
            return offsets;
        }

        /** The field's first slot in its struct's prim region. */
        public int primOff() {
            return offsets().prim;
        }

        /** The field's first slot in its struct's reference region. */
        public int refOff() {
            return offsets().ref;
        }

        /** The field's first slot in its struct's byte region. */
        public int byteOff() {
            return offsets().byt;
        }

        /** gc's byte offset of the field inside the struct ({@code unsafe.Offsetof}). */
        public long gcOff() {
            return offsets().gc;
        }
    }

    /** An interface method: its lookup key ({@code name} or {@code pkg.name}) and signature. */
    public static final class IMethod {
        public final String name;
        public final String key;
        public final GoType sig;

        public IMethod(String name, String pkg, GoType sig) {
            this.name = name;
            this.key = pkg.isEmpty() ? name : pkg + "." + name;
            this.sig = sig;
        }
    }

    private static final java.util.concurrent.atomic.AtomicInteger ID_SEQ = new java.util.concurrent.atomic.AtomicInteger(1);

    public final String key;
    public final int kind;
    /** A well-spread identity hash, fixed at creation (runtime caches keyed by type identity). */
    public final int idHash;
    // Defined types.
    public final String pkg;
    public final String name;
    public final GoType[] targs;
    /**
     * The underlying type, resolved on first use. A plain field, so compiled code reads it
     * without the barrier of a volatile read (NodeConventions S3): a racy read of the reference
     * is safe because an underlying type's fields are final, published by their own lazy
     * initialization, or racy by design (keyPlan, itabsById). (pkgName and outerTargs are set
     * after interning, on defined types only, which are never an underlying type; imageLayout
     * is never read through {@code under}.)
     */
    private GoType under;
    private Supplier<GoType> underSupplier;
    private Supplier<Map<String, Method>> valueMethodsSupplier;
    private Supplier<Map<String, Method>> ptrMethodsSupplier;
    private volatile Map<String, Method> valueMethods;
    private volatile Map<String, Method> ptrMethods;
    // Structure.
    public final GoType elem;
    public final GoType mapKey;
    public final long len;
    public final int dir;
    public final Field[] fields;
    public final GoType[] params;
    public final GoType[] results;
    public final boolean variadic;
    public final IMethod[] imethods;
    /**
     * {@code graalgo.go.runtime.KeyPlan.of}'s cache: the plan, its "none" sentinel, or null
     * before the first request. Immutable once set; benign races.
     */
    public Object keyPlan;
    /**
     * {@code graalgo.go.runtime.Values.comparable}'s cache: 0 before the first request, then
     * {@link #COMPARABLE_YES} or {@link #COMPARABLE_NO}. Immutable once set; benign races.
     */
    public byte comparable;
    public static final byte COMPARABLE_YES = 1;
    public static final byte COMPARABLE_NO = 2;

    /**
     * A type's slot counts per region and gc's size and alignment of a value in bytes
     * (linux/amd64). Immutable, so a racy read of {@link #layout} sees null or all of it
     * (final-field semantics).
     */
    private record Layout(int nPrim, int nRef, int nByte, long gcSize, long gcAlign) {}

    /**
     * The layout, computed on first use (a struct may mention itself through pointers) under
     * {@link #lock} and never changed after: compiled code reads it without a barrier
     * (NodeConventions S3). Not {@code @CompilationFinal}: a folded null would send compiled
     * code to the synchronized slow path on every execution.
     */
    private Layout layout;
    /** The frontend's gc layout facts for a defined type (size, alignment, field offsets); null: none. */
    private long[] layoutFacts;
    /** A defined type's alignment as the frontend records it; 0: none recorded. */
    private long declaredAlign;
    /** The reference slots of a zero value, in a final field so that a racy read sees them filled. */
    private record ZeroRefs(Object[] refs) {}

    private ZeroRefs zeroRefs;
    private volatile GoType backing;
    private volatile String str;
    private final ConcurrentHashMap<GoType, Object> itabs = new ConcurrentHashMap<>();
    private static final Object NO_ITAB = new Object();
    /**
     * The itab cache as compiled code reads it ({@link #itabFast}): indexed by the interface
     * type's {@link #ifaceId}, holding an {@link Itab} or {@link #NO_ITAB}; null slots are not
     * computed yet. Replaced (never mutated in place once published) under {@link #itabs}'s
     * lock; a racy reader that sees an older or partially filled array takes the slow path.
     */
    private Object[] itabsById = NO_ITABS;
    private static final Object[] NO_ITABS = new Object[0];
    /**
     * This interface type's index into the {@link #itabsById} of dynamic types; -1: none yet.
     * Dense per type table ({@link TypeTable#ifaceIds}): a process-wide counter grew every later
     * context's id-indexed itab arrays with the number of contexts before it (BUG-0052).
     */
    private volatile int ifaceId = -1;
    /** {@link #coincidesMemo}, created on first use. */
    private volatile PairMemo coincidesMemo;

    /** {@link #leafAt}'s and {@link #gcOffOfLeaf}'s tables, built on first use of a fixed-size type. */
    private volatile Leaf[] leafByByte;
    private volatile long[] offOfLeaf;
    /** Display string override for package-name qualification; see {@link #str()}. */
    String pkgName;
    /**
     * Of a type declared in a generic function: how many leading {@link #targs} are the
     * function's type arguments (gc writes them before its own, {@code T[int;string]}).
     */
    int outerTargs;
    /** The descriptor image of this type, once built ({@link Descriptors}); null before. */
    volatile Flat image;
    /**
     * Set on the layout type of a descriptor image: an object of this layout is gc's descriptor
     * of some type, and its last reference slot holds that type ({@link Descriptors#typeOf}).
     */
    boolean imageLayout;

    /** One lock for every lazy resolution in a type table (the table itself). */
    private final TypeTable lock;

    GoType(TypeTable lock, String key, int kind, String pkg, String name, GoType[] targs, GoType elem, GoType mapKey, long len,
            int dir, Field[] fields, GoType[] params, GoType[] results, boolean variadic, IMethod[] imethods) {
        this.lock = lock;
        this.key = key;
        this.kind = kind;
        this.idHash = ID_SEQ.getAndIncrement() * 0x9E3779B9;
        this.pkg = pkg;
        this.name = name;
        this.targs = targs;
        this.elem = elem;
        this.mapKey = mapKey;
        this.len = len;
        this.dir = dir;
        this.fields = fields;
        if (fields != null) {
            for (Field f : fields) {
                if (f.owner != null) {
                    throw new IllegalStateException("field " + f.name + " of " + key + " already belongs to " + f.owner.key);
                }
                f.owner = this;
            }
        }
        this.params = params;
        this.results = results;
        this.variadic = variadic;
        this.imethods = imethods;
    }

    /** Installs the lazy definition of a defined type (once, by whoever interned it). */
    void define(Supplier<GoType> underlying, Supplier<Map<String, Method>> valueMethods,
            Supplier<Map<String, Method>> ptrMethods) {
        synchronized (lock) {
            if (underSupplier == null && under == null) {
                this.underSupplier = underlying;
                this.valueMethodsSupplier = valueMethods;
                this.ptrMethodsSupplier = ptrMethods;
            }
        }
    }

    /**
     * Attaches the method sets of an unnamed struct type with promoted methods (the frontend
     * emits them with the type's TYPEDEFS entry); the first attachment wins.
     */
    public void attachMethods(Supplier<Map<String, Method>> valueMethods, Supplier<Map<String, Method>> ptrMethods) {
        synchronized (lock) {
            if (valueMethodsSupplier == null && ptrMethodsSupplier == null) {
                this.valueMethodsSupplier = valueMethods;
                this.ptrMethodsSupplier = ptrMethods;
            }
        }
    }

    /**
     * The layout descriptor of a slice backing store whose elements have this type: what
     * {@code Flat.type} is for the object {@code make([]T, n)} allocates, so that a pointer into
     * it has a leaf table (GG-0075).
     */
    public GoType backing() {
        GoType b = backing;
        if (b == null) {
            synchronized (lock) {
                if (backing == null) {
                    backing = new GoType(lock, "backing " + key, BACKING, null, null, new GoType[0], this, null, 0, 0,
                            null, null, null, false, null);
                }
                b = backing;
            }
        }
        return b;
    }

    /** One gc word holding a pointer: pointers, maps, channels, functions, unsafe.Pointer. */
    public boolean isPointerShaped() {
        int k = u().kind;
        return k == POINTER || k == UNSAFE_POINTER || k == MAP || k == CHAN || k == FUNC;
    }

    /** The underlying (structural) type; {@code this} for a type that is not defined. */
    public GoType u() {
        if (kind != NAMED) {
            return this;
        }
        GoType t = under;
        return t != null ? t : resolveUnder();
    }

    @TruffleBoundary
    private GoType resolveUnder() {
        synchronized (lock) {
            if (under == null) {
                if (underSupplier == null) {
                    throw new IllegalStateException("type " + key + " has no definition in the bundle");
                }
                under = underSupplier.get().u();
            }
            return under;
        }
    }

    public boolean isNamed() {
        return kind == NAMED;
    }

    public boolean isInterface() {
        return u().kind == INTERFACE;
    }

    public boolean isInteger() {
        int k = u().kind;
        return k >= INT && k <= UINTPTR;
    }

    public boolean isFloat() {
        int k = u().kind;
        return k == FLOAT32 || k == FLOAT64;
    }

    public boolean isComplex() {
        int k = u().kind;
        return k == COMPLEX64 || k == COMPLEX128;
    }

    public boolean isUnsigned() {
        int k = u().kind;
        return k >= UINT && k <= UINTPTR;
    }

    /** Bit width of an integer or float type. */
    public int bits() {
        return switch (u().kind) {
            case INT8, UINT8 -> 8;
            case INT16, UINT16 -> 16;
            case INT32, UINT32, FLOAT32 -> 32;
            default -> 64;
        };
    }

    public int carrier() {
        int k = u().kind;
        if (k == BOOL) {
            return C_BOOL;
        } else if (k >= INT && k <= UINTPTR) {
            return C_I64;
        } else if (k == FLOAT32 || k == FLOAT64) {
            return C_F64;
        } else if (k == STRUCT || k == ARRAY) {
            return C_FLAT;
        }
        return C_REF;
    }

    /**
     * Whether a value is one byte-sized leaf — {@code uint8}, {@code int8}, {@code bool} — and
     * so lives in the byte region of its object (ADR-0015 decision 3).
     */
    public boolean isByteLeaf() {
        int k = u().kind;
        return k == BOOL || k == INT8 || k == UINT8;
    }

    public int nPrim() {
        return layout().nPrim;
    }

    public int nRef() {
        return layout().nRef;
    }

    /** The number of byte-sized leaves of a value (the byte region, ADR-0015 decision 3). */
    public int nByte() {
        return layout().nByte;
    }

    /**
     * The layout, computed once. The slow path is a boundary: partial evaluation of a node
     * that asks a non-constant type for its layout must not inline the recursion through
     * defined types ("Too deep inlining" failed the compilation of functions slicing an array
     * of a defined type).
     */
    private Layout layout() {
        Layout l = layout;
        return l != null ? l : layoutSlow();
    }

    @TruffleBoundary
    private Layout layoutSlow() {
        if (kind != NAMED) {
            synchronized (lock) {
                return computeLayoutLocked();
            }
        }
        // A defined type's layout is its underlying type's, aligned as the frontend declares.
        Layout t = u().layout();
        synchronized (lock) {
            if (layout == null) {
                if (layoutFacts != null) {
                    checkLayoutFacts(u(), layoutFacts);
                }
                layout = new Layout(t.nPrim, t.nRef, t.nByte, t.gcSize, declaredAlign > 0 ? declaredAlign : t.gcAlign);
            }
            return layout;
        }
    }

    /**
     * Records gc's own layout of a defined type as the frontend computed it
     * ({@code types.SizesFor("gc", GOARCH)}: size, alignment, field offsets of a struct). The
     * backend derives every layout from the type's structure (it has to: instantiated and
     * unnamed types have no record); the first layout of this type checks the two against each
     * other, so a divergence of the backend's rules from gc's stops the program at once.
     *
     * <p>The recorded alignment is authoritative: gc gives some zero-size types of its own
     * library a larger alignment than their structure has (the 64-bit alignment marker of
     * {@code sync/atomic}), which no structural rule can know. For a type with a size the
     * recorded and the computed alignment must agree. Every mention of the type must carry the
     * same facts (a later bundle of a rerun context shares the table); a layout is never
     * recomputed, so facts that arrive after it was computed are checked against it at once.
     */
    public void expectLayout(long size, long align, long[] offsets) {
        long[] e = new long[2 + offsets.length];
        e[0] = size;
        e[1] = align;
        System.arraycopy(offsets, 0, e, 2, offsets.length);
        synchronized (lock) {
            if (kind != NAMED) {
                return;
            }
            if (layoutFacts != null) {
                if (!java.util.Arrays.equals(layoutFacts, e)) {
                    throw new IllegalStateException("gc layout of " + key + ": conflicting facts "
                            + java.util.Arrays.toString(layoutFacts) + " and " + java.util.Arrays.toString(e));
                }
                return;
            }
            if (layout == null) {
                layoutFacts = e;
                declaredAlign = align;
                return;
            }
            if (layout.gcAlign != align) {
                throw new IllegalStateException("gc layout of " + key + ": alignment " + align
                        + " recorded after the backend laid the type out with alignment " + layout.gcAlign);
            }
            checkLayoutFacts(u(), e);
            layoutFacts = e; // only facts the type passed: a later equal mention returns early
        }
    }

    @TruffleBoundary
    private void checkLayoutFacts(GoType t, long[] e) {
        Layout l = t.layout();
        boolean ok = e[0] == l.gcSize && (e[1] == l.gcAlign || e[0] == 0);
        if (t.kind == STRUCT) {
            ok &= e.length - 2 == t.fields.length;
            for (int i = 0; ok && i < t.fields.length; i++) {
                ok = t.fields[i].gcOff() == e[2 + i];
            }
        }
        if (!ok) {
            StringBuilder sb = new StringBuilder("gc layout of " + key + ": the frontend records size " + e[0]
                    + " align " + e[1] + " offsets");
            for (int i = 2; i < e.length; i++) {
                sb.append(' ').append(e[i]);
            }
            sb.append("; the backend computes size ").append(l.gcSize).append(" align ").append(l.gcAlign)
                    .append(" offsets");
            if (t.kind == STRUCT) {
                for (Field f : t.fields) {
                    sb.append(' ').append(f.gcOff());
                }
            }
            throw new IllegalStateException(sb.toString());
        }
    }

    private static long roundUp(long n, long align) {
        return (n + align - 1) / align * align;
    }

    /**
     * The slot layout and, with it, gc's layout (cmd/compile's CalcSize, which
     * {@code go/types.SizesFor("gc", "amd64")} mirrors): fields at their alignment, the size
     * rounded up to the alignment, and one byte of padding after a zero-size last field of a
     * struct that is not itself zero-size. A struct's field offsets are published before its
     * layout.
     */
    private Layout computeLayoutLocked() {
        if (layout != null) {
            return layout;
        }
        int p = 0;
        int r = 0;
        int b = 0;
        long size;
        long align;
        switch (kind) {
            case BOOL, INT8, UINT8 -> {
                b = 1;
                size = align = 1;
            }
            case INT16, UINT16 -> {
                p = 1;
                size = align = 2;
            }
            case INT32, UINT32, FLOAT32 -> {
                p = 1;
                size = align = 4;
            }
            case INT, INT64, UINT, UINT64, UINTPTR, FLOAT64 -> {
                p = 1;
                size = align = 8;
            }
            case COMPLEX64 -> {
                r = 1;
                size = 8;
                align = 4;
            }
            case COMPLEX128, STRING, INTERFACE -> {
                r = 1;
                size = 16;
                align = 8;
            }
            case SLICE -> {
                r = 1;
                size = 24;
                align = 8;
            }
            case ARRAY -> {
                Layout e = elem.layout();
                p = Math.toIntExact(len * e.nPrim);
                r = Math.toIntExact(len * e.nRef);
                b = Math.toIntExact(len * e.nByte);
                size = Math.multiplyExact(len, e.gcSize);
                align = e.gcAlign;
            }
            case STRUCT -> {
                long off = 0;
                align = 1;
                long last = 0;
                for (Field f : fields) {
                    Layout ft = f.type.layout();
                    long a = ft.gcAlign;
                    off = roundUp(off, a);
                    f.offsets = new Field.Offsets(p, r, b, off);
                    p += ft.nPrim;
                    r += ft.nRef;
                    b += ft.nByte;
                    last = ft.gcSize;
                    off += last;
                    align = Math.max(align, a);
                }
                if (fields.length > 0 && last == 0 && off > 0) {
                    off++;
                }
                size = roundUp(off, align);
            }
            default -> {
                // Pointer-shaped: pointers, maps, channels, functions, unsafe.Pointer.
                r = 1;
                size = align = 8;
            }
        }
        layout = new Layout(p, r, b, size, align);
        return layout;
    }

    /** The zero value in carrier form, boxed; a fresh object for struct and array types. */
    @TruffleBoundary
    public Object zero() {
        GoType t = u();
        return switch (t.carrier()) {
            case C_I64 -> 0L;
            case C_F64 -> 0.0;
            case C_BOOL -> Boolean.FALSE;
            case C_FLAT -> zeroFlat();
            default -> t.zeroRef();
        };
    }

    private Object zeroRef() {
        return switch (kind) {
            case STRING -> Str.EMPTY;
            case SLICE -> Slice.NIL;
            case COMPLEX64, COMPLEX128 -> Complex.ZERO;
            default -> null;
        };
    }

    /** A zeroed value of this (struct, array or boxed scalar) type. */
    public Flat zeroFlat() {
        Object[] z = zeroRefs();
        int np = nPrim();
        int nb = nByte();
        return new Flat(this, np == 0 ? Flat.NO_PRIMS : new long[np], z.length == 0 ? Flat.NO_REFS : z.clone(),
                nb == 0 ? Flat.NO_BYTES : new byte[nb]);
    }

    /** The reference slots of a zero value (shared template: clone before use). */
    public Object[] zeroRefs() {
        GoType t = u();
        ZeroRefs z = t.zeroRefs;
        return z != null ? z.refs : t.buildZeroRefs();
    }

    @TruffleBoundary
    private Object[] buildZeroRefs() {
        synchronized (lock) {
            if (zeroRefs == null) {
                Object[] z = new Object[nRef()];
                fillZero(this, z, 0);
                zeroRefs = new ZeroRefs(z);
            }
            return zeroRefs.refs;
        }
    }

    private static int fillZero(GoType type, Object[] out, int at) {
        GoType t = type.u();
        if (t.carrier() == C_REF) {
            out[at] = t.zeroRef();
            return at + 1;
        } else if (t.kind == ARRAY) {
            for (long i = 0; i < t.len && t.elem.nRef() > 0; i++) {
                at = fillZero(t.elem, out, at);
            }
        } else if (t.kind == STRUCT) {
            for (Field f : t.fields) {
                at = fillZero(f.type, out, at);
            }
        }
        return at;
    }

    /** True when the reference slots of a zero value are all Java null. */
    public boolean zeroRefsAreNull() {
        for (Object o : zeroRefs()) {
            if (o != null) {
                return false;
            }
        }
        return true;
    }

    // ---------------------------------------------------------------- gc layout facts

    /** gc's size of a value in bytes ({@code unsafe.Sizeof}). */
    public long gcSize() {
        return layout().gcSize;
    }

    /** gc's alignment of a value in bytes ({@code unsafe.Alignof} of a variable). */
    public long gcAlign() {
        return layout().gcAlign;
    }

    // ---------------------------------------------------------------- leaf table

    /**
     * A leaf of a flat value: one scalar or one reference slot, with the gc bytes it stands
     * for. {@code type} is the leaf's own (underlying) type: an integer, float or boolean
     * type for a scalar slot; for a reference slot a pointer-shaped type (one gc word), a
     * string or interface type (two words), a slice type (three words) or a complex type.
     */
    public static final class Leaf {
        public final GoType type;
        /** gc byte offset of the leaf's first byte, relative to the value the table is of. */
        public final long gcOff;
        /** The leaf's index among the leaves of the value, in layout order. */
        public final int index;
        /** The slot offsets of the leaf's position; the one of its {@link #region} is its slot. */
        public final int prim;
        public final int ref;
        public final int byt;

        private final long size;
        private final int region;

        Leaf(GoType type, long gcOff, int prim, int ref, int byt) {
            this.type = type;
            this.gcOff = gcOff;
            this.index = prim + ref + byt;
            this.prim = prim;
            this.ref = ref;
            this.byt = byt;
            this.size = type.gcSize();
            this.region = type.nRef() == 1 ? R_REF : type.nByte() == 1 ? R_BYTE : R_PRIM;
        }

        /** gc's size of the leaf in bytes. */
        public long size() {
            return size;
        }

        /** Which array of the object holds the leaf: {@link #R_PRIM}, {@link #R_REF}, {@link #R_BYTE}. */
        public int region() {
            return region;
        }

        /** The leaf's index in the array of its region. */
        public int slot() {
            return switch (region()) {
                case R_REF -> ref;
                case R_BYTE -> byt;
                default -> prim;
            };
        }
    }

    /** Regions of a flat object: scalar slots, reference slots, byte-sized leaves. */
    public static final int R_PRIM = 0, R_REF = 1, R_BYTE = 2;

    /** The number of leaves (scalar plus reference slots) of a value. */
    public int nLeaves() {
        return nPrim() + nRef() + nByte();
    }

    /**
     * The leaf table, forward direction (SPEC §3.4, GG-0072): the leaf that holds gc byte
     * {@code off} of a value of this type, or null when the byte is padding or outside the
     * value. A fixed-size type of up to {@link #INDEX_MAX} bytes answers from a table built on
     * first use (no walk, no allocation); an array of any length costs one division per level.
     */
    @TruffleBoundary
    public Leaf leafAt(long off) {
        GoType t = u();
        if (t.kind == BACKING) {
            long es = t.elem.gcSize();
            if (off < 0 || es == 0) {
                return null;
            }
            long i = off / es;
            Leaf e = t.elem.leafAt(off - i * es);
            return e == null || i == 0 ? e
                    : new Leaf(e.type, e.gcOff + i * es, e.prim + Math.toIntExact(i * t.elem.nPrim()),
                            e.ref + Math.toIntExact(i * t.elem.nRef()), e.byt + Math.toIntExact(i * t.elem.nByte()));
        }
        Leaf[] table = t.leafByByte();
        if (table != null) {
            return off < 0 || off >= table.length ? null : table[(int) off];
        }
        return leafAt(off, 0, 0, 0, 0);
    }

    /** Fixed-size types up to this many gc bytes (and leaves) have {@link #leafAt} and {@link #gcOffOfLeaf} tables. */
    private static final int INDEX_MAX = 1024;

    /** {@link #leafByByte}'s answer for a type too large to tabulate. */
    private static final Leaf[] TOO_LARGE = new Leaf[0];

    private Leaf leafAt(long off, long base, int p, int r, int b) {
        GoType t = u();
        if (t.kind == BACKING) {
            long es = t.elem.gcSize();
            if (off < 0 || es == 0) {
                return null;
            }
            long i = off / es;
            return t.elem.leafAt(off - i * es, i * es, Math.toIntExact(i * t.elem.nPrim()),
                    Math.toIntExact(i * t.elem.nRef()), Math.toIntExact(i * t.elem.nByte()));
        }
        if (off < 0 || off >= t.gcSize()) {
            return null;
        }
        switch (t.kind) {
            case ARRAY: {
                long es = t.elem.gcSize();
                long i = off / es;
                return t.elem.leafAt(off - i * es, base + i * es, p + (int) i * t.elem.nPrim(),
                        r + (int) i * t.elem.nRef(), b + (int) i * t.elem.nByte());
            }
            case STRUCT:
                for (int k = t.fields.length - 1; k >= 0; k--) {
                    Field f = t.fields[k];
                    if (off >= f.gcOff()) {
                        // The last field that starts at or before the byte; past its end: padding.
                        if (f.type.gcSize() == 0 && k > 0) {
                            continue;
                        }
                        return f.type.leafAt(off - f.gcOff(), base + f.gcOff(), p + f.primOff(), r + f.refOff(),
                                b + f.byteOff());
                    }
                }
                return null;
            default:
                return new Leaf(t, base, p, r, b);
        }
    }

    /** The forward leaf table by gc byte (null entry: padding), built once; null for a type too large for one. */
    private Leaf[] leafByByte() {
        Leaf[] table = leafByByte;
        if (table == null) {
            table = buildLeafByByte();
            leafByByte = table;
        }
        return table == TOO_LARGE ? null : table;
    }

    private Leaf[] buildLeafByByte() {
        long size = gcSize();
        if (size > INDEX_MAX) {
            return TOO_LARGE;
        }
        Leaf[] table = new Leaf[(int) size];
        for (int b = 0; b < table.length; b++) {
            Leaf l = leafAt(b, 0, 0, 0, 0);
            // The bytes of one leaf share it.
            table[b] = l != null && l.gcOff < b ? table[(int) l.gcOff] : l;
        }
        return table;
    }

    /**
     * The leaf table, inverse direction: gc's byte offset of the position that {@code k} leaves
     * precede — a pointer's slot offsets name it, {@code k} being their sum, since every leaf
     * is in exactly one region. {@code k == nLeaves()} is the end of the value.
     */
    @TruffleBoundary
    public long gcOffOfLeaf(int k) {
        GoType t = u();
        if (t.kind == BACKING) {
            int en = t.elem.nLeaves();
            if (en == 0) {
                return 0;
            }
            int i = k / en;
            return i * t.elem.gcSize() + t.elem.gcOffOfLeaf(k - i * en);
        }
        int n = t.nLeaves();
        if (k < 0 || k > n) {
            throw new IllegalArgumentException("leaf " + k + " of " + key);
        }
        long[] table = t.offOfLeaf();
        if (table != null) {
            return table[k];
        }
        return t.walkOffOfLeaf(k);
    }

    /** The inverse leaf table (offset of each leaf and, last, of the end), built once; null for a type with too many leaves. */
    private long[] offOfLeaf() {
        long[] table = offOfLeaf;
        if (table == null) {
            int n = nLeaves();
            if (n > INDEX_MAX) {
                table = NO_OFFSETS;
            } else {
                table = new long[n + 1];
                for (int k = 0; k <= n; k++) {
                    table[k] = walkOffOfLeaf(k);
                }
            }
            offOfLeaf = table;
        }
        return table == NO_OFFSETS ? null : table;
    }

    private static final long[] NO_OFFSETS = new long[0];

    /** {@link #gcOffOfLeaf} by walking the type; {@code 0 <= k <= nLeaves()}, not a backing store. */
    private long walkOffOfLeaf(int k) {
        GoType t = u();
        int n = t.nLeaves();
        if (k == n) {
            return k == 0 ? 0 : t.gcSize();
        }
        switch (t.kind) {
            case ARRAY: {
                int en = t.elem.nLeaves();
                int i = k / en;
                return i * t.elem.gcSize() + t.elem.gcOffOfLeaf(k - i * en);
            }
            case STRUCT:
                for (int f = t.fields.length - 1; f >= 0; f--) {
                    Field fld = t.fields[f];
                    int start = fld.primOff() + fld.refOff() + fld.byteOff();
                    if (k >= start && fld.type.nLeaves() > 0) {
                        return fld.gcOff() + fld.type.gcOffOfLeaf(k - start);
                    }
                }
                throw new IllegalStateException("leaf " + k + " of " + key);
            default:
                return 0;
        }
    }

    /**
     * Whether a value of this type starts with a value of type {@code u}: {@code u} is this
     * type, or the type of its first field or element, at any depth. The leaves of {@code u}
     * are then the first leaves of this type, at the same offsets: a pointer to the start of
     * the value is a pointer to a {@code u}. (A conservative test: a type that starts with
     * leaves that coincide with {@code u}'s without being a {@code u} is not found.)
     */
    public boolean startsWith(GoType u) {
        GoType target = u.u();
        GoType t = u();
        while (t != target) {
            if (t.kind == STRUCT && t.fields.length > 0) {
                t = t.fields[0].type.u();
            } else if (t.kind == ARRAY && t.len > 0) {
                t = t.elem.u();
            } else {
                return false;
            }
        }
        return true;
    }

    /** Whether gc would scan values of the type (they contain pointers). */
    public boolean hasPointers() {
        return nRef() > 0 && !isComplex();
    }

    // ---------------------------------------------------------------- methods and itabs

    /** The method {@code key} of this type's method set as a dynamic type, or null. */
    @TruffleBoundary
    public Method findMethod(String methodKey) {
        if (kind == NAMED || kind == STRUCT) {
            return valueMethods().get(methodKey);
        } else if (kind == POINTER && (elem.kind == NAMED || elem.kind == STRUCT)) {
            return elem.ptrMethods().get(methodKey);
        }
        return null;
    }

    /**
     * The type word of an interface value of this dynamic type as code that reads the header
     * through a view sees it ({@link Descriptors#typeWord}).
     */
    public Object typeWord() {
        return ((TypeTable) lock).descriptors.typeWord(this);
    }

    /**
     * The method set of this type as a dynamic type — what gc lists in the descriptor's
     * uncommon section: a defined type's or struct's value set, a pointer's pointee's pointer
     * set, nothing otherwise (an interface type's methods are its interface methods).
     */
    @TruffleBoundary
    public Map<String, Method> methodSet() {
        if ((kind == NAMED || kind == STRUCT) && u().kind != INTERFACE) {
            return valueMethods();
        } else if (kind == POINTER && (elem.kind == NAMED || elem.kind == STRUCT) && elem.u().kind != INTERFACE) {
            return elem.ptrMethods();
        }
        return Map.of();
    }

    private Map<String, Method> valueMethods() {
        Map<String, Method> m = valueMethods;
        if (m == null) {
            synchronized (lock) {
                u();
                m = valueMethodsSupplier == null ? Map.of() : valueMethodsSupplier.get();
                valueMethods = m;
            }
        }
        return m;
    }

    private Map<String, Method> ptrMethods() {
        Map<String, Method> m = ptrMethods;
        if (m == null) {
            synchronized (lock) {
                u();
                m = ptrMethodsSupplier == null ? Map.of() : ptrMethodsSupplier.get();
                ptrMethods = m;
            }
        }
        return m;
    }

    /**
     * The itab of this dynamic type for interface type {@code iface}, or null when the type
     * does not implement it. Computed at the first conversion, assertion or call and cached;
     * itabs are immutable (SPEC §3.3).
     */
    @TruffleBoundary
    public Itab itab(GoType iface) {
        Object cached = itabs.get(iface);
        if (cached == null) {
            cached = buildItab(iface);
            itabs.put(iface, cached);
        }
        return cached == NO_ITAB ? null : (Itab) cached;
    }

    /**
     * This interface type's dense id for {@link #itabFast}, assigned on first use (by the
     * dispatch and assertion nodes' constructors, so compiled code reads it as a constant).
     */
    public int ifaceId() {
        int id = ifaceId;
        if (id < 0) {
            synchronized (lock) {
                id = ifaceId;
                if (id < 0) {
                    id = lock.ifaceIds++;
                    ifaceId = id;
                }
            }
        }
        return id;
    }

    /**
     * The memo of {@code graalgo.go.runtime.Unsafe}'s leaf-coincidence answers for objects of
     * this layout type, keyed by (offset, pointee type). It lives and dies with the type, hence
     * with the context whose program declares it: a process-wide memo kept every closed
     * context's type table, and through it its program, alive (BUG-0052).
     */
    public PairMemo coincidesMemo() {
        PairMemo m = coincidesMemo;
        if (m == null) {
            synchronized (lock) {
                m = coincidesMemo;
                if (m == null) {
                    m = new PairMemo();
                    coincidesMemo = m;
                }
            }
        }
        return m;
    }

    /**
     * A thread-safe memo of a boolean answer per (offset, type): a direct-mapped front by
     * identity (no key allocation, hash or equals on a hit; a racy read sees a whole entry or
     * null), backed by a map.
     */
    public static final class PairMemo {
        private record Seen(long off, GoType other, boolean answer) {}

        private record Key(long off, GoType other) {}

        private static final int FRONT = 16;
        private final Seen[] front = new Seen[FRONT];
        private final ConcurrentHashMap<Key, Boolean> all = new ConcurrentHashMap<>();

        PairMemo() {}

        private static int slot(long off, GoType other) {
            return (other.idHash ^ (int) off * 0x2545F491) >>> (32 - Integer.numberOfTrailingZeros(FRONT));
        }

        /** 1 (true), 0 (false), or -1 when not memoized yet. */
        public int get(long off, GoType other) {
            int slot = slot(off, other);
            Seen s = front[slot];
            if (s != null && s.other == other && s.off == off) {
                return s.answer ? 1 : 0;
            }
            Boolean b = all.get(new Key(off, other));
            if (b == null) {
                return -1;
            }
            front[slot] = new Seen(off, other, b);
            return b ? 1 : 0;
        }

        public void put(long off, GoType other, boolean answer) {
            all.put(new Key(off, other), answer);
            front[slot(off, other)] = new Seen(off, other, answer);
        }
    }

    /**
     * {@link #itab} without a boundary on the hit path: two loads and a type check, for
     * megamorphic interface calls and assertions (gc reads the itab from the interface word;
     * here the dynamic type's id-indexed cache stands in for it). {@code id} is
     * {@code iface.ifaceId()}.
     */
    public Itab itabFast(GoType iface, int id) {
        Object[] t = itabsById;
        if (id < t.length) {
            Object o = t[id];
            if (o instanceof Itab it) {
                return it;
            } else if (o == NO_ITAB) {
                return null;
            }
        }
        return itabFill(iface, id);
    }

    @TruffleBoundary
    private Itab itabFill(GoType iface, int id) {
        Itab it = itab(iface);
        synchronized (itabs) {
            Object[] t = itabsById;
            if (id >= t.length) {
                t = java.util.Arrays.copyOf(t, Math.max(id + 1, t.length * 2));
            } else {
                t = t.clone();
            }
            t[id] = it == null ? NO_ITAB : it;
            itabsById = t;
        }
        return it;
    }

    private Object buildItab(GoType iface) {
        IMethod[] want = iface.u().imethods;
        Method[] impl = new Method[want.length];
        for (int i = 0; i < want.length; i++) {
            impl[i] = findMethod(want[i].key);
            if (impl[i] == null || !impl[i].hasSig(want[i].sig)) {
                return NO_ITAB;
            }
        }
        return new Itab(this, iface, impl);
    }

    /** The first method of {@code iface} this type lacks (for the conversion panic), or null. */
    @TruffleBoundary
    public String missingMethod(GoType iface) {
        for (IMethod m : iface.u().imethods) {
            Method have = findMethod(m.key);
            if (have == null || !have.hasSig(m.sig)) {
                return m.name;
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- display

    /** The type as gc's runtime prints it (package names, not import paths). */
    @TruffleBoundary
    public String str() {
        String s = str;
        if (s == null) {
            s = buildStr();
            str = s;
        }
        return s;
    }

    private String buildStr() {
        switch (kind) {
            case NAMED -> {
                StringBuilder sb = new StringBuilder();
                if (!pkg.isEmpty()) {
                    sb.append(pkgName != null ? pkgName : pkg.substring(pkg.lastIndexOf('/') + 1)).append('.');
                }
                int dot = name.indexOf('·');
                sb.append(dot < 0 ? name : name.substring(0, dot));
                if (targs.length > 0) {
                    sb.append('[');
                    for (int i = 0; i < targs.length; i++) {
                        sb.append(i == 0 ? "" : i == outerTargs ? ";" : ",").append(targs[i].str());
                    }
                    sb.append(']');
                }
                return sb.toString();
            }
            case POINTER -> {
                return "*" + elem.str();
            }
            case SLICE -> {
                return "[]" + elem.str();
            }
            case ARRAY -> {
                return "[" + len + "]" + elem.str();
            }
            case MAP -> {
                return "map[" + mapKey.str() + "]" + elem.str();
            }
            case CHAN -> {
                return (dir == 3 ? "<-chan " : dir == 2 ? "chan<- " : "chan ") + elem.str();
            }
            case STRUCT -> {
                StringBuilder sb = new StringBuilder("struct {");
                for (int i = 0; i < fields.length; i++) {
                    sb.append(i > 0 ? "; " : " ");
                    if (!fields[i].embedded) {
                        sb.append(fields[i].name).append(' ');
                    }
                    sb.append(fields[i].type.str());
                }
                return sb.append(fields.length > 0 ? " }" : "}").toString();
            }
            case FUNC -> {
                return "func" + sigStr();
            }
            case INTERFACE -> {
                StringBuilder sb = new StringBuilder("interface {");
                for (int i = 0; i < imethods.length; i++) {
                    sb.append(i > 0 ? "; " : " ").append(imethods[i].name).append(imethods[i].sig.sigStr());
                }
                return sb.append(imethods.length > 0 ? " }" : "}").toString();
            }
            default -> {
                return key;
            }
        }
    }

    private String sigStr() {
        StringBuilder sb = new StringBuilder("(");
        for (int i = 0; i < params.length; i++) {
            sb.append(i > 0 ? ", " : "");
            if (variadic && i == params.length - 1) {
                sb.append("...").append(params[i].elem.str());
            } else {
                sb.append(params[i].str());
            }
        }
        sb.append(')');
        if (results.length == 1) {
            sb.append(' ').append(results[0].str());
        } else if (results.length > 1) {
            sb.append(" (");
            for (int i = 0; i < results.length; i++) {
                sb.append(i > 0 ? ", " : "").append(results[i].str());
            }
            sb.append(')');
        }
        return sb.toString();
    }

    @Override
    public String toString() {
        return key;
    }
}

package graalgo.p3reflect;

import com.oracle.truffle.api.RootCallTarget;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.RootNode;

import graalgo.p3unsafe.UnsafeTable;
import graalgo.runtime.ChanOps;
import graalgo.values.GoBox;
import graalgo.values.GoFunc;
import graalgo.values.GoKind;
import graalgo.values.GoMap;
import graalgo.values.GoPointer;
import graalgo.values.GoStruct;
import graalgo.values.GoStructDescriptor;

import java.util.List;

/**
 * Regression tests for the r91 red-master fixups (independent review
 * APPROVE-WITH-FIXUPS on tip 148bb87a, FX2/FX4/FX6/FX7): carrier-aware
 * array reads incl. widening rejection (bi17), MapIter copy/Reset/
 * exhaustion semantics with state carried in the Iter struct value
 * (bi21), nil map/chan len/cap (bi22), and unsafe.Pointer word loads
 * per carrier kind (FX7). End-to-end Go programs for the same paths
 * live in graalgo.p3sync.launcher.RedMasterR91EndToEndTest; the
 * pkgpath-exact runtime-provision collision test lives in
 * graalgo.frontend.RuntimeProvidedSymbolTest (truffle module).
 *
 * <p>Every test is capable of failing on the pre-fixup code: the
 * widening reads returned sign-extended values, a copied iterator
 * threw "no live iteration", exhaustion left registry state behind,
 * and internWord swallowed hook failures into a masked
 * ClassCastException downstream.
 */
public final class RedMasterR91FixupsTest {

    // ---------- scaffolding ----------

    private interface ThrowingRunnable {
        void run() throws Exception;
    }

    private static void assertTrue(boolean c, String msg) {
        if (!c) {
            throw new AssertionError(msg);
        }
    }

    private static void assertEq(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " expected=" + expected + " actual=" + actual);
        }
    }

    private static void assertThrows(ThrowingRunnable body, String msg) throws Exception {
        try {
            body.run();
        } catch (RuntimeException e) {
            return;
        }
        throw new AssertionError(msg + ": expected a RuntimeException, none thrown");
    }

    // ---------- bi17 / FX6: carrier-aware arrayGet ----------

    public void testBi17CarrierConversions() {
        // int[1] carrier (Integer box) read as narrow kinds: low bits,
        // sign/zero extension per requested kind (gc oracle values).
        assertEq(200, ReflectValues.arrayGet(new int[] {200}, GoKind.UINT8, 0), "uint8 200");
        assertEq(-1, ReflectValues.arrayGet(new int[] {-1}, GoKind.INT8, 0), "int8 -1");
        assertEq(60000, ReflectValues.arrayGet(new int[] {60000}, GoKind.UINT16, 0), "uint16");
        assertEq(-5, ReflectValues.arrayGet(new int[] {-5}, GoKind.INT16, 0), "int16 -5");
        // Same-width signedness flip keeps the bits.
        assertEq(-1, ReflectValues.arrayGet(new int[] {-1}, GoKind.UINT32, 0), "uint32 bits");
        // long[1] carrier (Long box) narrowing and same-width reads.
        assertEq(7, ReflectValues.arrayGet(new long[] {7L}, GoKind.INT32, 0), "long->int32");
        assertEq(-1L, ReflectValues.arrayGet(new long[] {-1L}, GoKind.UINT64, 0), "uint64 bits");
        assertEq(200, ReflectValues.arrayGet(new long[] {200L}, GoKind.UINT8, 0), "long->uint8");
        // Genuine narrow backing stores read with their own kind.
        assertEq(200, ReflectValues.arrayGet(new byte[] {(byte) 200}, GoKind.UINT8, 0),
                "byte[] uint8");
        assertEq(-1, ReflectValues.arrayGet(new byte[] {(byte) -1}, GoKind.INT8, 0),
                "byte[] int8");
    }

    public void testBi17WideningCarrierRejected() throws Exception {
        // FX6: widening invents semantics gc does not have (gc reads
        // adjacent storage); it must fail loudly, never sign-extend.
        assertThrows(() -> ReflectValues.arrayGet(new int[] {1}, GoKind.INT64, 0),
                "int[1] as int64");
        assertThrows(() -> ReflectValues.arrayGet(new int[] {-1}, GoKind.UINT64, 0),
                "int[1] as uint64");
        // Multi-element kind mismatch stays strict (genuine bug, not
        // a carrier): the (byte[]) cast failure must surface.
        assertThrows(() -> ReflectValues.arrayGet(new int[] {1, 2}, GoKind.UINT8, 0),
                "multi-element int[] as uint8");
        // Float/bool carriers are not integer carriers.
        assertThrows(() -> ReflectValues.arrayGet(new float[] {1.5f}, GoKind.INT32, 0),
                "float[1] as int32");
        assertThrows(() -> ReflectValues.arrayGet(new boolean[] {true}, GoKind.INT32, 0),
                "bool[1] as int32");
    }

    public void testNarrowBoxWidthExtension() {
        // Narrow Byte/Short boxes (Array.get over byte[]/short[]
        // backing) must extend at the KIND's width, never a flat
        // 32-bit mask: uint8 200 arrives as Byte(-56) and read as
        // 4294967240 pre-fix (reflect Value.Uint / fmt [2]uint8).
        assertEq(200L, graalgo.frontend.Boxing.toLong(Byte.valueOf((byte) 200), GoKind.UINT8),
                "Byte uint8 200");
        assertEq(-56L, graalgo.frontend.Boxing.toLong(Byte.valueOf((byte) 200), GoKind.INT8),
                "Byte int8 -56");
        assertEq(60000L, graalgo.frontend.Boxing.toLong(Short.valueOf((short) 60000), GoKind.UINT16),
                "Short uint16 60000");
        assertEq(4294967295L, graalgo.frontend.Boxing.toLong(Integer.valueOf(-1), GoKind.UINT32),
                "Integer uint32 bits");
        assertEq(200L, graalgo.frontend.Boxing.toLong(Integer.valueOf(200), GoKind.UINT8),
                "canonical Integer uint8");
        assertEq(200L, ReflectValues.getUint(Byte.valueOf((byte) 200)), "getUint Byte");
        assertEq(60000L, ReflectValues.getUint(Short.valueOf((short) 60000)), "getUint Short");
        assertEq(-1L, ReflectValues.getInt(Integer.valueOf(-1)), "getInt Integer");
    }

    // ---------- bi21 / FX2: MapIter state in the struct value ----------

    /** Descriptor mirroring gc's internal/runtime/maps.Iter layout. */
    private static final GoStructDescriptor ITER_DESC = GoStructDescriptor.layout(
            "internal/runtime/maps.Iter",
            List.of("key", "elem", "typ", "m", "entryOffset", "dirOffset",
                    "clearSeq", "globalDepth", "dirIdx", "tab", "group", "entryIdx"),
            List.of(GoKind.UNSAFE_POINTER, GoKind.UNSAFE_POINTER, GoKind.POINTER,
                    GoKind.POINTER, GoKind.UINT64, GoKind.UINT64, GoKind.UINT64,
                    GoKind.UINT8, GoKind.INT64, GoKind.POINTER, GoKind.STRUCT,
                    GoKind.UINT64));

    private static GoStruct newIter() {
        return GoStruct.zero(ITER_DESC);
    }

    private static Object iterField(GoStruct it, String name) {
        for (int i = 0; i < ITER_DESC.fields().size(); i++) {
            if (ITER_DESC.field(i).name().equals(name)) {
                return ReflectValues.structFieldGet(it, i, ITER_DESC.field(i).kind());
            }
        }
        throw new AssertionError("no Iter field " + name);
    }

    private static void setIterField(GoStruct it, String name, Object value) {
        for (int i = 0; i < ITER_DESC.fields().size(); i++) {
            if (ITER_DESC.field(i).name().equals(name)) {
                ReflectValues.structFieldSet(it, i, ITER_DESC.field(i).kind(), value);
                return;
            }
        }
        throw new AssertionError("no Iter field " + name);
    }

    /** Advances until exhaustion; returns the number of entries produced. */
    private static int drain(GoStruct it) {
        int n = 0;
        while (iterField(it, "key") != null) {
            n++;
            ReflectLinknames.mapIterNext(new GoPointer(it));
        }
        return n;
    }

    private static GoMap threeEntryMap() {
        GoMap m = new GoMap();
        m.put("a", 1L);
        m.put("b", 2L);
        m.put("c", 3L);
        return m;
    }

    public void testBi21CopiedIterContinuesIndependently() {
        UnsafeTable.install();
        GoMap m = threeEntryMap();
        GoStruct it = newIter();
        ReflectLinknames.mapIterStart(123L, m, new GoPointer(it));
        assertTrue(iterField(it, "key") != null, "first entry present after start");
        // Struct copy (Go assignment semantics): the copy must
        // continue independently from the same position (gc probe:
        // after the first Next, both copies yield the remaining 2
        // entries; drain counts the already-produced current entry
        // too, hence 3). Pre-fixup this threw "no live iteration" —
        // state was keyed by storage identity in a static registry.
        GoStruct copy = it.deepCopy();
        assertEq(3, drain(it), "original entries incl. current");
        assertEq(3, drain(copy), "copy entries incl. current");
    }

    public void testBi21ExhaustionAndResetReleaseState() throws Exception {
        UnsafeTable.install();
        GoMap m = threeEntryMap();
        GoStruct it = newIter();
        ReflectLinknames.mapIterStart(123L, m, new GoPointer(it));
        assertEq(3, drain(it), "all entries");
        // Exhaustion releases the snapshot (tab cleared) even though
        // the iterator value stays reachable — no registry leak.
        assertEq(null, iterField(it, "tab"), "tab cleared at exhaustion");
        assertEq(null, iterField(it, "elem"), "elem nil at exhaustion");
        // Advancing an exhausted/zeroed iterator fails loudly.
        assertThrows(() -> ReflectLinknames.mapIterNext(new GoPointer(it)),
                "next on exhausted iter");
        // Reset(Value{}) zeroes the hiter: same loud failure, and
        // break-early state is reachable only through the struct
        // value (tab), so dropping/zeroing it releases the map.
        GoStruct it2 = newIter();
        ReflectLinknames.mapIterStart(123L, m, new GoPointer(it2));
        assertTrue(iterField(it2, "tab") != null, "live state carried in tab");
        setIterField(it2, "tab", null);
        setIterField(it2, "entryIdx", 0L);
        setIterField(it2, "key", null);
        setIterField(it2, "elem", null);
        assertThrows(() -> ReflectLinknames.mapIterNext(new GoPointer(it2)),
                "next on reset-zeroed iter");
    }

    public void testBi21EmptyAndNilMapStart() {
        UnsafeTable.install();
        // gc Iter.Init: typ always set; nil/empty map returns before
        // touching m, and Next nils key/elem. m must stay untouched.
        for (Object mapArg : new Object[] {new GoMap(), 0L}) {
            GoStruct it = newIter();
            setIterField(it, "m", "sentinel");
            ReflectLinknames.mapIterStart(123L, mapArg, new GoPointer(it));
            assertEq(123L, iterField(it, "typ"), "typ set for empty/nil map");
            assertEq("sentinel", iterField(it, "m"), "m untouched for empty/nil map");
            assertEq(null, iterField(it, "key"), "key nil for empty/nil map");
            assertEq(null, iterField(it, "tab"), "no live state for empty/nil map");
        }
    }

    public void testBi21DeletedEntriesSkipped() {
        UnsafeTable.install();
        GoMap m = threeEntryMap();
        GoStruct it = newIter();
        ReflectLinknames.mapIterStart(123L, m, new GoPointer(it));
        // Delete everything after the first entry is produced:
        // deleted entries must not be produced (gc iteration
        // contract), so exactly the first entry counts.
        m.delete("a");
        m.delete("b");
        m.delete("c");
        assertEq(1, drain(it), "only the already-produced entry counts");
    }

    // ---------- bi22: nil map/chan len/cap ----------

    public void testBi22NilMapChanLenCap() throws Exception {
        UnsafeTable.install();
        assertEq(0, ReflectLinknames.asMapNilAsEmpty(0L, "test").size(), "len(nil map)");
        assertEq(0L, ReflectLinknames.chanLen(0L, "test"), "len(nil chan)");
        assertEq(0L, ReflectLinknames.chanCap(0L, "test"), "cap(nil chan)");
        // Non-nil, non-map/chan words still fail loudly.
        assertThrows(() -> ReflectLinknames.asMapNilAsEmpty("x", "test"), "not a map");
        assertThrows(() -> ReflectLinknames.chanLen("x", "test"), "not a chan (len)");
        assertThrows(() -> ReflectLinknames.chanCap("x", "test"), "not a chan (cap)");
        // The strict channel path (send/recv/close) still rejects nil:
        // len/cap leniency must not leak into blocking operations.
        assertThrows(() -> ReflectLinknames.asChan(0L, "test"), "strict asChan(nil)");
    }

    // ---------- FX7: unsafe.Pointer word loads ----------

    public void testWordValuePerCarrierKind() {
        // Fresh table per test: no suite-order dependence.
        UnsafeTable.install();
        assertTrue(GoPointer.wordValue(new GoMap()) != null, "GoMap word");
        assertTrue(GoPointer.wordValue(new GoPointer(new Object())) != null, "GoPointer word");
        assertTrue(GoPointer.wordValue(ChanOps.makeChan(8, 0, 0L)) != null, "chan word");
        RootNode root = new RootNode(null) {
            @Override
            public Object execute(VirtualFrame frame) {
                return null;
            }
        };
        RootCallTarget target = root.getCallTarget();
        assertTrue(GoPointer.wordValue(new GoFunc(target, null, null)) != null, "func word");
        // GoCell: the word denotes the storage cell itself, so a
        // write through the cell is what the word denotes (aliasing),
        // never a snapshot of its contents.
        GoBox cell = new GoBox(41L);
        Long w = GoPointer.wordValue(cell);
        assertTrue(w != null && w != 0L, "GoCell word");
        cell.set(42L);
        assertEq(42L, ReflectRefs.denotedValue(w, GoKind.INT64),
                "GoCell word denotes live storage");
        // Numbers already are words; multi-word values are not.
        assertEq(7L, GoPointer.wordValue(7L), "number word");
        assertEq(null, GoPointer.wordValue(newIter()), "struct is not a word");
        assertEq(null, GoPointer.wordValue(null), "null is not interned");
    }

    public void testInternWordFailureIsLoud() {
        UnsafeTable.install();
        java.util.function.Function<Object, Long> saved = GoPointer.internHook;
        try {
            GoPointer.internHook = o -> {
                throw new IllegalStateException("synthetic intern failure");
            };
            try {
                GoPointer.internWord(new GoMap());
                throw new AssertionError("internWord must fail loudly, not return null");
            } catch (IllegalStateException e) {
                assertTrue(e.getCause() != null
                                && String.valueOf(e.getCause().getMessage())
                                        .contains("synthetic intern failure"),
                        "root cause preserved, got: " + e);
            }
        } finally {
            GoPointer.internHook = saved;
        }
    }
}

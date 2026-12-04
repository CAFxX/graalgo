package graalgo.go.values;

import graalgo.go.types.GoType;
import graalgo.go.types.TypeTable;
import java.lang.ref.WeakReference;

/**
 * P2-M4 F3 semantic backstop (WS D; ADR-0002 F3), over the node package's values.
 *
 * <p>GC-visibility differential per carrier: allocate a payload, retain it <em>only</em>
 * through the carrier under test, force GC, and weakref-verify survival; then release the
 * carrier's reference and verify the payload is collected. If a carrier stored references
 * without JVM GC barriers (off-heap, raw memory, misclassified primitive array), the payload
 * could be collected while still reachable — this test fails loudly in that case.
 *
 * <p>Carriers: a struct's reference slot ({@link Flat}), a slice's backing store, a map value,
 * a pointer's referent, an interface value, a closure's environment.
 *
 * <p>verifies: WS D (ADR-0002 F3 backstop)
 */
public final class GcVisibilityTest {
    private final TypeTable tt = new TypeTable();

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    /** Assert the referent survives multiple forced GCs. */
    private static void assertSurvives(WeakReference<?> ref, String carrier) {
        for (int i = 0; i < 5; i++) {
            System.gc();
            assertTrue(ref.get() != null,
                    carrier + ": payload collected while still reachable (barrier miss!)");
        }
    }

    /** Force GC until the weak ref clears or we give up. */
    private static void assertCollected(WeakReference<?> ref, String carrier) {
        for (int i = 0; i < 20 && ref.get() != null; i++) {
            System.gc();
        }
        assertTrue(ref.get() == null, carrier + ": payload not collected after release");
    }

    private static Flat refs(Object[] slots) {
        return new Flat(null, Flat.NO_PRIMS, slots, Flat.NO_BYTES);
    }

    public void testStructReferenceSlot() {
        byte[] payload = new byte[1 << 20];
        WeakReference<byte[]> weak = new WeakReference<>(payload);
        Flat struct = refs(new Object[1]);
        struct.refs[0] = payload;
        payload = null;
        assertSurvives(weak, "struct slot");
        struct.refs[0] = null;
        assertCollected(weak, "struct slot");
    }

    public void testSliceBackingStore() {
        byte[] payload = new byte[1 << 20];
        WeakReference<byte[]> weak = new WeakReference<>(payload);
        Slice s = new Slice(refs(new Object[4]), 0, 0, 0, 4, 4);
        s.base().refs[0] = payload;
        payload = null;
        assertSurvives(weak, "slice backing store");
        s.base().refs[0] = null;
        assertCollected(weak, "slice backing store");
    }

    public void testMapValue() {
        byte[] payload = new byte[1 << 20];
        WeakReference<byte[]> weak = new WeakReference<>(payload);
        GoType tInt = tt.basic(GoType.INT);
        GoMap m = new GoMap(tInt, tt.pointer(tInt), 0);
        int e = m.put(1L);
        m.vrefs[e * m.vr] = payload;
        payload = null;
        assertSurvives(weak, "map value");
        m.delete(e);
        assertCollected(weak, "map value");
    }

    public void testPointerReferent() {
        byte[] payload = new byte[1 << 20];
        WeakReference<byte[]> weak = new WeakReference<>(payload);
        Ptr p = new Ptr(refs(new Object[] {payload}), 0, 0, 0);
        payload = null;
        assertSurvives(weak, "pointer referent");
        assertTrue(p.obj().refs[0] != null, "the pointer lost its referent");
        p = null;
        assertCollected(weak, "pointer referent");
    }

    public void testInterfaceValue() {
        byte[] payload = new byte[1 << 20];
        WeakReference<byte[]> weak = new WeakReference<>(payload);
        Iface i = new Iface(tt.emptyInterface, payload);
        payload = null;
        assertSurvives(weak, "interface value");
        assertTrue(i.data != null, "the interface lost its data");
        i = null;
        assertCollected(weak, "interface value");
    }

    public void testClosureEnvironment() {
        byte[] payload = new byte[1 << 20];
        WeakReference<byte[]> weak = new WeakReference<>(payload);
        Closure f = new Closure(null, payload);
        payload = null;
        assertSurvives(weak, "closure environment");
        assertTrue(f.env() != null, "the closure lost its environment");
        f = null;
        assertCollected(weak, "closure environment");
    }
}

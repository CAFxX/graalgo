package graalgo.go.types;

import graalgo.go.types.GoType.Field;
import graalgo.go.types.GoType.Leaf;
import java.util.ArrayList;
import java.util.List;

/**
 * verifies: GG-0072 (the leaf tables' fast paths agree with an independent model)
 *
 * <p>{@code GoType.leafAt}/{@code gcOffOfLeaf} answer from per-type tables for fixed-size types
 * up to a size and by walking the type beyond it, and for backing stores per element. Against a
 * model that enumerates the leaves of random struct and array types from the fields' own gc
 * offsets (not through the code under test): every byte and every leaf, on both sides of the size
 * limit, and for backing stores of random elements. {@code LeafTableTest} checks the tables
 * against gc's own layout.
 */
public final class LeafIndexTest {
    /** One leaf of the model: gc offset, size, underlying type and the slot offset of its region. */
    private record M(long off, long size, GoType type, int prim, int ref, int byt) {}

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
    }

    /** The leaves of {@code t} at gc offset {@code off}, in layout order, slots counted from {@code slots}. */
    private static void leaves(GoType t, long off, int[] slots, List<M> out) {
        GoType u = t.u();
        u.gcSize(); // the fields' offsets exist once the layout is computed
        switch (u.kind) {
            case GoType.STRUCT:
                for (Field f : u.fields) {
                    leaves(f.type, off + f.gcOff(), slots, out);
                }
                break;
            case GoType.ARRAY:
                for (long i = 0; i < u.len; i++) {
                    leaves(u.elem, off + i * u.elem.gcSize(), slots, out);
                }
                break;
            default:
                int region = u.nRef() == 1 ? 1 : u.nByte() == 1 ? 2 : 0;
                out.add(new M(off, u.gcSize(), u, slots[0], slots[1], slots[2]));
                slots[region]++;
        }
    }

    private static List<M> model(GoType t) {
        List<M> out = new ArrayList<>();
        leaves(t, 0, new int[3], out);
        return out;
    }

    private static void checkType(GoType t, String what) {
        List<M> m = model(t);
        check(t.nLeaves() == m.size(), what + ": leaf count " + t.nLeaves() + " vs model " + m.size());
        for (int k = 0; k < m.size(); k++) {
            check(t.gcOffOfLeaf(k) == m.get(k).off, what + ": offset of leaf " + k + " is " + t.gcOffOfLeaf(k) + ", model " + m.get(k).off);
        }
        check(t.gcOffOfLeaf(m.size()) == (m.isEmpty() ? 0 : t.gcSize()), what + ": offset of the end");
        long size = t.gcSize();
        for (long b = -1; b <= size; b++) {
            M want = null;
            for (M e : m) {
                if (b >= e.off && b < e.off + e.size) {
                    want = e;
                }
            }
            Leaf got = t.leafAt(b);
            if (want == null) {
                check(got == null, what + ": byte " + b + " is padding");
                continue;
            }
            check(got != null && got.gcOff == want.off && got.type == want.type && got.prim == want.prim
                    && got.ref == want.ref && got.byt == want.byt && got.size() == want.size,
                    what + ": leaf at byte " + b);
        }
    }

    /** Random types, on both sides of the size limit of the tables. */
    public void testTablesMatchTheModel() {
        RandomTypes rt = new RandomTypes(RandomTypes.seed());
        int small = 0;
        int large = 0;
        for (int i = 0; i < 400; i++) {
            GoType t = rt.type(3);
            if (rt.rnd.nextInt(8) == 0) {
                t = rt.table.array(120 + rt.rnd.nextInt(80), t); // past 1024 bytes when t is not tiny
            }
            checkType(t, "type " + i + " " + t.key);
            if (t.gcSize() > 1024) {
                large++;
            } else {
                small++;
            }
        }
        check(small > 100 && large > 5, "both paths are exercised: " + small + " tabulated, " + large + " walked");
    }

    /** A backing store's layout repeats per element: every byte of several elements. */
    public void testBackingStoresRepeatTheElement() {
        RandomTypes rt = new RandomTypes(RandomTypes.seed() + 1);
        for (int i = 0; i < 100; i++) {
            GoType e = rt.type(2);
            long es = e.gcSize();
            if (es == 0) {
                check(e.backing().leafAt(0) == null, "zero-size element has no leaves");
                continue;
            }
            List<M> m = model(e);
            GoType b = e.backing();
            for (int el = 0; el < 4; el++) {
                for (long off = 0; off < es; off++) {
                    Leaf got = b.leafAt(el * es + off);
                    M want = null;
                    for (M x : m) {
                        if (off >= x.off && off < x.off + x.size) {
                            want = x;
                        }
                    }
                    String what = e.key + " element " + el + " byte " + off;
                    if (want == null) {
                        check(got == null, what + " is padding");
                        continue;
                    }
                    check(got != null && got.gcOff == el * es + want.off && got.type == want.type
                            && got.prim == want.prim + el * e.nPrim() && got.ref == want.ref + el * e.nRef()
                            && got.byt == want.byt + el * e.nByte(), what);
                }
            }
            int en = e.nLeaves();
            for (int k = 0; k < 3 * en && en > 0; k++) {
                check(b.gcOffOfLeaf(k) == (k / en) * es + m.get(k % en).off, e.key + " leaf " + k + " of the backing store");
            }
        }
    }
}

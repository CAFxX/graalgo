package graalgo.go.values;

import graalgo.go.runtime.Unsafe;
import graalgo.go.runtime.Values;
import graalgo.go.types.GoType;
import graalgo.go.types.TypeTable;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * The {@code equals}/{@code hashCode} of the value carriers against gc's {@code ==} over
 * exhaustive or seeded domains: complex values (IEEE equality per part, so NaN differs from
 * itself and the zeros are equal), pointers (one location, one identity, whatever the
 * instance) and strings (content, whatever the storage). Equal values hash equally.
 * In-process, no engine.
 */
public final class ValueEqualityTest {
    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
    }

    private static void checkEquality(Object a, Object b, boolean want) {
        check(a.equals(b) == want, a + " == " + b + ": want " + want);
        check(b.equals(a) == want, b + " == " + a + ": want " + want);
        check(!want || a.hashCode() == b.hashCode(), "equal values, different hashes: " + a + " and " + b);
    }

    /** IEEE 754 equality, stated over the bit patterns: NaN equals nothing, the two zeros are equal. */
    private static boolean ieeeEqual(double x, double y) {
        if (Double.isNaN(x) || Double.isNaN(y)) {
            return false;
        }
        long sign = Long.MIN_VALUE;
        long a = Double.doubleToRawLongBits(x);
        long b = Double.doubleToRawLongBits(y);
        return a == b || ((a | b) & ~sign) == 0;
    }

    public void testComplexEqualityIsPerPartIeee() {
        double[] parts = {0.0, -0.0, 1, -1, Double.MIN_VALUE, Double.POSITIVE_INFINITY,
            Double.NEGATIVE_INFINITY, Double.NaN};
        for (double a : parts) {
            for (double b : parts) {
                for (double c : parts) {
                    for (double d : parts) {
                        checkEquality(new Complex(a, b), new Complex(c, d), ieeeEqual(a, c) && ieeeEqual(b, d));
                    }
                }
            }
        }
        check(!Complex.ZERO.equals(0.0), "a complex equals no other carrier");
    }

    /** A pointer to leaf {@code index} of {@code object}; every call is a new instance past leaf 0. */
    private record Location(Flat object, int region, int index) {
        Object pointer() {
            return Ptr.make(object, region == 0 ? index : 0, region == 1 ? index : 0, region == 2 ? index : 0);
        }

        /**
         * Every representation of the location: the canonical one, an always-{@link Ptr} one and
         * a {@link View} by gc byte offset.
         */
        Object[] representations() {
            return new Object[] {pointer(),
                new Ptr(object, region == 0 ? index : 0, region == 1 ? index : 0, region == 2 ? index : 0),
                new View(object, object.type.gcOffOfLeaf(index))};
        }
    }

    public void testPointersAreEqualExactlyAtOneLocation() {
        TypeTable tt = new TypeTable();
        GoType ints = tt.array(4, tt.basic(GoType.INT64));
        GoType pointers = tt.array(4, tt.pointer(ints));
        GoType bytes = tt.array(4, tt.basic(GoType.UINT8));
        List<Location> locations = new ArrayList<>();
        for (int twin = 0; twin < 2; twin++) { // two objects of every type: referents differ
            Flat[] objects = {new Flat(ints, new long[4], Flat.NO_REFS, Flat.NO_BYTES),
                new Flat(pointers, new long[0], new Object[4], Flat.NO_BYTES),
                new Flat(bytes, new long[0], Flat.NO_REFS, new byte[4])};
            for (int region = 0; region < objects.length; region++) {
                for (int i = 0; i < 4; i++) {
                    locations.add(new Location(objects[region], region, i));
                }
            }
        }
        for (Location x : locations) {
            check((x.pointer() == x.object()) == (x.index() == 0), "an object's start is the object: " + x);
            for (Location y : locations) {
                boolean want = x.equals(y);
                for (Object p : x.representations()) {
                    for (Object q : y.representations()) {
                        String what = p + " and " + q + " (" + x + ", " + y + ")";
                        check(Ptr.same(p, q) == want, what + ": want " + want);
                        if (p instanceof Ptr && q instanceof Ptr) {
                            checkEquality(p, q, want);
                        }
                        check(!want || Unsafe.hashPointer(p) == Unsafe.hashPointer(q), what + ": equal pointers, different hashes");
                        check(!want || Values.address(p).equals(Values.address(q)), what + ": equal pointers print apart");
                    }
                }
            }
            for (Object p : x.representations()) {
                boolean flatOrPtr = !(p instanceof View);
                check(Ptr.start(p) == (flatOrPtr && x.index() == 0 ? x.object() : null), "start of " + p + " (" + x + ")");
            }
            check(!Ptr.same(x.pointer(), null) && !Ptr.same(null, x.pointer()), "no location is nil: " + x);
            check(!Ptr.same(x.pointer(), new Addr(0)), "no location is an address outside every object: " + x);
        }
        check(Ptr.same(null, null), "nil equals nil");
    }

    public void testAddressesOutsideObjectsAreEqualByValue() {
        long[] addresses = {0x1000, 0x1001, -1, Long.MIN_VALUE};
        for (long a : addresses) {
            for (long b : addresses) {
                check(Ptr.same(new Addr(a), new Addr(b)) == (a == b), "Addr " + a + " and " + b);
                check(Unsafe.hashPointer(new Addr(a)) == Unsafe.hashPointer(new Addr(b)) || a != b, "Addr hash " + a);
            }
            // println prints an address in no object as gc does: its integer.
            check(Values.address(new Addr(a)).equals("0x" + Long.toHexString(a)), "Addr printed " + a);
        }
    }

    /** A string of {@code content} somewhere inside a larger array of other bytes. */
    private static Str embedded(byte[] content, Random r) {
        int off = r.nextInt(12);
        byte[] storage = new byte[off + content.length + r.nextInt(12)];
        r.nextBytes(storage);
        System.arraycopy(content, 0, storage, off, content.length);
        return new Str(storage, off, content.length);
    }

    public void testStringsAreEqualAndOrderedByContent() {
        long seed = 0x5717L;
        Random r = new Random(seed);
        byte[] alphabet = {0, 'a', 'b', (byte) 0xFF};
        for (int round = 0; round < 4000; round++) {
            byte[] x = new byte[r.nextInt(20)];
            for (int i = 0; i < x.length; i++) {
                x[i] = alphabet[r.nextInt(alphabet.length)];
            }
            // Mostly near misses: a copy, a changed byte, a shorter or a longer string.
            byte[] y = Arrays.copyOf(x, Math.max(0, x.length + r.nextInt(3) - 1));
            if (y.length > 0 && r.nextBoolean()) {
                y[r.nextInt(y.length)] = alphabet[r.nextInt(alphabet.length)];
            }
            Str a = embedded(x, r);
            Str b = embedded(y, r);
            String where = "seed " + seed + " round " + round;
            checkEquality(a, b, Arrays.equals(x, y));
            check(Integer.signum(Str.cmp(a, b)) == Integer.signum(Arrays.compareUnsigned(x, y)), where + ": order");
            check(a.hash() != 0, where + ": 0 marks a hash not computed yet");
        }
        check(!Str.of("a").equals("a".getBytes(StandardCharsets.UTF_8)), "a string equals no other carrier");
    }
}

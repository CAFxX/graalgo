package graalgo.go.nodes;

import com.oracle.truffle.api.frame.VirtualFrame;
import graalgo.go.nodes.N.I64;
import graalgo.go.values.Flat;
import graalgo.go.values.Slice;
import graalgo.go.values.Str;
import java.util.Random;

/**
 * {@link Data.WideLoad} (load combining, performance.md §8.12) against a byte-by-byte reference:
 * random byte slices and strings at random offsets, lengths, start indexes, widths and byte
 * orders. Where the operand holds the {@code n} bytes the node yields the zero-extended word the
 * OR of shifted bytes yields; where it does not (short, nil, a header without storage) it runs
 * the fallback, the operation as written, and nothing else. In-process, no engine.
 */
public final class WideLoadTest {
    private static final long SEED = 20261212L;
    private static final long FALLBACK = 0x5EEDFA11L;

    /** The fallback: counts its runs and returns a sentinel. */
    private static final class Fallback extends I64 {
        int runs;

        @Override
        public long executeLong(VirtualFrame frame) {
            runs++;
            return FALLBACK;
        }
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
    }

    /** The OR of {@code n} zero-extended bytes of {@code a} from {@code at}, little- or big-endian. */
    private static long reference(byte[] a, int at, int n, boolean big) {
        long v = 0;
        for (int d = 0; d < n; d++) {
            long shift = 8L * (big ? n - 1 - d : d);
            v |= (a[at + d] & 0xFFL) << shift;
        }
        return v;
    }

    public void testMatchesBytewiseReference() {
        Random rnd = new Random(SEED);
        int fast = 0;
        int slow = 0;
        for (int c = 0; c < 20_000; c++) {
            int n = new int[] {2, 4, 8}[rnd.nextInt(3)];
            boolean big = rnd.nextBoolean();
            boolean string = rnd.nextBoolean();
            byte[] a = new byte[rnd.nextInt(40)];
            rnd.nextBytes(a);
            int off = a.length == 0 ? 0 : rnd.nextInt(a.length + 1);
            int len = rnd.nextInt(a.length - off + 1);
            int k0 = rnd.nextInt(6);
            Object operand = string ? new Str(a, off, len)
                    : new Slice(new Flat(null, Flat.NO_PRIMS, Flat.NO_REFS, a), 0, 0, off, len, a.length - off);
            Fallback fb = new Fallback();
            long got = new Data.WideLoad(new N.ConstRef(operand), string, k0, n, big, fb).executeLong(null);
            String what = "case " + c + " (seed " + SEED + "): n=" + n + " big=" + big + " string=" + string + " off="
                    + off + " len=" + len + " k0=" + k0;
            if (len < k0 + n) {
                check(got == FALLBACK && fb.runs == 1, what + ": a short operand must run the fallback once, got " + got);
                slow++;
            } else {
                long want = reference(a, off + k0, n, big);
                check(got == want && fb.runs == 0, what + ": got " + Long.toHexString(got) + ", want "
                        + Long.toHexString(want) + ", fallback runs " + fb.runs);
                fast++;
            }
        }
        check(fast > 5_000 && slow > 5_000, "both paths sampled: " + fast + " fast, " + slow + " fallback");
    }

    /** The nil slice and a header with a length but no storage take the fallback. */
    public void testNoStorageFallsBack() {
        for (Slice s : new Slice[] {Slice.NIL, new Slice(null, 0, 0, 0, 16, 16)}) {
            Fallback fb = new Fallback();
            long got = new Data.WideLoad(new N.ConstRef(s), false, 0, 8, false, fb).executeLong(null);
            check(got == FALLBACK && fb.runs == 1, "no storage, len " + s.len() + ": got " + got);
        }
    }

    /** Only the widths the factory combines, at indexes an int offset can hold. */
    public void testRejectsOtherShapes() {
        for (int[] bad : new int[][] {{0, 1}, {0, 3}, {0, 16}, {-1, 4}, {Integer.MAX_VALUE - 3, 4}}) {
            try {
                new Data.WideLoad(new N.ConstRef(Slice.NIL), false, bad[0], bad[1], false, new Fallback());
                throw new AssertionError("accepted k0=" + bad[0] + " n=" + bad[1]);
            } catch (IllegalArgumentException expected) {
                // the shape is refused
            }
        }
    }
}

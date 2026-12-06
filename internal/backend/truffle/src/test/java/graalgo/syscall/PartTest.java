package graalgo.syscall;

import graalgo.go.runtime.Unsafe;
import graalgo.go.types.GoType;
import graalgo.go.types.TypeTable;
import graalgo.go.values.Addr;
import graalgo.go.values.Flat;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Random;

/**
 * The marshalling of pointer arguments ({@link Part}), without a kernel: what is refused, what
 * reaches the native image and what comes back. The Go objects are built as the node package
 * lays them out (byte backings, {@code []syscall.Iovec}, {@code syscall.Msghdr}); "the kernel"
 * is a fill of the placed native copies.
 *
 * <p>verifies: GG-0023 (a pointer argument is bounded by its Go object or refused)
 */
public final class PartTest {
    private static final TypeTable TYPES = new TypeTable();
    private static final GoType BYTE = TYPES.basic(GoType.UINT8);
    private static final GoType BYTE_PTR = TYPES.pointer(BYTE);
    private static final GoType IOVEC = struct("Base", BYTE_PTR, "Len", TYPES.basic(GoType.UINT64));
    private static final GoType MSGHDR = struct("Name", BYTE_PTR, "Namelen", TYPES.basic(GoType.UINT32), "Pad0",
            TYPES.array(4, BYTE), "Iov", TYPES.pointer(IOVEC), "Iovlen", TYPES.basic(GoType.UINT64), "Control",
            BYTE_PTR, "Controllen", TYPES.basic(GoType.UINT64), "Flags", TYPES.basic(GoType.INT32), "Pad1",
            TYPES.array(4, BYTE));
    private static final Entry CALL = new Entry(0, "probe", false, 'w', new Role[0]);

    private static GoType struct(Object... namesAndTypes) {
        GoType.Field[] fields = new GoType.Field[namesAndTypes.length / 2];
        for (int i = 0; i < fields.length; i++) {
            fields[i] = new GoType.Field((String) namesAndTypes[2 * i], "", (GoType) namesAndTypes[2 * i + 1], false, "");
        }
        return TYPES.struct(fields);
    }

    private static Flat object(GoType t) {
        return new Flat(t, new long[t.nPrim()], new Object[t.nRef()], new byte[t.nByte()]);
    }

    /** A Go byte array backed by {@code b} itself. */
    static Flat bytes(byte[] b) {
        return new Flat(BYTE.backing(), Flat.NO_PRIMS, Flat.NO_REFS, b);
    }

    private static byte[] random(Random r, int n) {
        byte[] b = new byte[n];
        r.nextBytes(b);
        return b;
    }

    /** {@code [n]syscall.Iovec} with element {@code k} = {@code (bases[k], lens[k])}. */
    private static Flat iovecs(Object[] bases, long[] lens) {
        Flat a = object(TYPES.array(bases.length, IOVEC));
        System.arraycopy(bases, 0, a.refs, 0, bases.length);
        System.arraycopy(lens, 0, a.prims, 0, lens.length);
        return a;
    }

    private static void assertTrue(boolean c, String msg) {
        if (!c) {
            throw new AssertionError(msg);
        }
    }

    private static void refused(String why, Runnable marshal) {
        try {
            marshal.run();
        } catch (Executor.Fault f) {
            assertTrue(f.getMessage().startsWith("graalgo: system call probe: argument 1 ") && f.getMessage().contains(why),
                    "refused for another reason than '" + why + "': " + f.getMessage());
            return;
        }
        throw new AssertionError("not refused: " + why);
    }

    public void testABufferNoArrayHoldsIsRefusedBeforeItsLengthIsNarrowed() {
        // 4 GiB + 5 narrowed to int is 5: the kernel would be told 4 GiB + 5 and write past the copy.
        refused("4294967301 bytes", () -> Part.buffer(null, CALL, 0, null, 0, (1L << 32) + 5, true, false));
        refused("bytes, more than", () -> Part.buffer(null, CALL, 0, null, 0, Part.MAX_BYTES + 1L, false, false));
    }

    public void testACStringIsCopiedUpToItsNulWhateverTheRoom() {
        long seed = System.nanoTime();
        Random r = new Random(seed);
        for (int round = 0; round < 200; round++) {
            byte[] b = new byte[1 + r.nextInt(10_000)];
            Arrays.fill(b, (byte) 'a');
            int nul = r.nextInt(b.length);
            b[nul] = 0;
            Part p = Part.cString(null, bytes(b), 0, b.length, CALL, 0);
            assertTrue(p.data.length == nul + 1 && p.data[nul] == 0, "seed " + seed + " round " + round);
        }
        byte[] head = new byte[512];
        head[0] = 'h';
        assertTrue(Part.cString(null, bytes(head), 0, 1L << 40, CALL, 0).data.length == 2,
                "the room of a huge object is not copied");
        byte[] open = {'h', 'i'};
        refused("without a NUL", () -> Part.cString(null, bytes(open), 0, 2, CALL, 0));
        refused("without a NUL", () -> Part.cString(null, bytes(open), 2, 0, CALL, 0));
    }

    public void testAnIovecArrayIsBoundedByItsObjects() {
        Flat data = bytes(new byte[8]);
        Flat one = iovecs(new Object[] {data}, new long[] {8});
        refused("2 iovecs in a Go object with 16 bytes left", () -> Part.iov(null, CALL, 0, one, 0, 2, false, () -> false));
        refused("1024 iovecs", () -> Part.iov(null, CALL, 0, one, 0, 1024, false, () -> false));
        for (long len : new long[] {9, -1, Long.MIN_VALUE}) {
            Flat bad = iovecs(new Object[] {data}, new long[] {len});
            refused("buffer of " + len + " bytes", () -> Part.iov(null, CALL, 0, bad, 0, 1, false, () -> false));
        }
        Flat past = iovecs(new Object[] {Unsafe.pointer(data, 6)}, new long[] {3});
        refused("2 bytes left", () -> Part.iov(null, CALL, 0, past, 0, 1, false, () -> false));
        Flat raw = iovecs(new Object[] {new Addr(0x1000)}, new long[] {1});
        refused("not into Go memory", () -> Part.iov(null, CALL, 0, raw, 0, 1, false, () -> false));
    }

    public void testACountTheKernelRefusesIsLeftToTheKernel() {
        Flat one = iovecs(new Object[] {bytes(new byte[1])}, new long[] {1});
        for (long count : new long[] {1025, 1L << 40, -1, Long.MIN_VALUE}) {
            Part p = Part.iov(null, CALL, 0, one, 0, count, false, () -> false);
            assertTrue(p.refused && p.kids == null && p.data.length == 0, "nothing is marshalled for " + count + " iovecs");
        }
        for (long count : new long[] {1, 1025}) {
            Flat msg = object(MSGHDR);
            msg.refs[1] = one;
            msg.prims[1] = count;
            assertTrue(Part.msghdr(null, CALL, 0, msg, 0, true).refused == count > 1024, "a msghdr of " + count);
        }
    }

    public void testAMsghdrIsBoundedByItsObjects() {
        refused("55 bytes left", () -> Part.msghdr(null, CALL, 0, bytes(new byte[55]), 0, false));
        for (int field = 0; field < 2; field++) { // the name's length, then the control data's
            Flat msg = object(MSGHDR);
            msg.refs[field == 0 ? 0 : 2] = bytes(new byte[4]);
            msg.prims[field == 0 ? 0 : 2] = 5;
            refused("buffer of 5 bytes", () -> Part.msghdr(null, CALL, 0, msg, 0, false));
        }
    }

    public void testAVectoredReadFillsItsBuffersInOrderAndNoFurther() {
        long seed = System.nanoTime();
        Random r = new Random(seed);
        for (int round = 0; round < 300; round++) {
            int count = r.nextInt(6);
            byte[][] before = new byte[count][];
            byte[][] go = new byte[count][];
            Object[] bases = new Object[count];
            long[] lens = new long[count];
            long total = 0;
            for (int k = 0; k < count; k++) {
                go[k] = random(r, r.nextInt(20));
                before[k] = go[k].clone();
                bases[k] = bytes(go[k]);
                lens[k] = go[k].length;
                total += lens[k];
            }
            Flat msg = object(MSGHDR);
            msg.refs[1] = count == 0 ? null : iovecs(bases, lens);
            msg.prims[1] = count;
            long r1 = r.nextInt((int) total + 4); // past the total: MSG_TRUNC's answer
            Part p = Part.msghdr(null, CALL, 0, msg, 0, true);
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment block = arena.allocate(p.nativeSize(), 16);
                p.place(block, 0);
                if (count > 0) {
                    for (Part buffer : p.kids[0].kids) {
                        block.asSlice(buffer.address() - block.address(), buffer.data.length).fill((byte) 0x5a);
                    }
                }
                p.copyOut(null, r1);
            }
            long left = r1;
            for (int k = 0; k < count; k++) {
                byte[] want = before[k].clone();
                Arrays.fill(want, 0, (int) Math.min(left, want.length), (byte) 0x5a);
                left = Math.max(0, left - want.length);
                assertTrue(Arrays.equals(go[k], want), "seed " + seed + " round " + round + " buffer " + k + " r1 " + r1);
            }
        }
    }

    public void testAWriteThatMayBeShortCopiesAtMostTheCap() {
        long seed = System.nanoTime();
        Random r = new Random(seed);
        byte[] shared = random(r, 3 << 20);
        Flat data = bytes(shared);
        for (int round = 0; round < 12; round++) {
            int count = 1 + r.nextInt(5);
            Object[] bases = new Object[count];
            long[] lens = new long[count];
            long total = 0;
            for (int k = 0; k < count; k++) {
                bases[k] = data;
                lens[k] = r.nextBoolean() ? r.nextInt(100) : r.nextInt(shared.length + 1);
                total += lens[k];
            }
            boolean mayBeShort = r.nextBoolean();
            int[] asked = {0};
            Part p = Part.iov(null, CALL, 0, iovecs(bases, lens), 0, count, false, () -> {
                asked[0]++;
                return mayBeShort;
            });
            String at = "seed " + seed + " round " + round;
            assertTrue(asked[0] == (total > Executor.WRITE_CAP ? 1 : 0), at + ": asked " + asked[0] + " times for " + total);
            long left = mayBeShort ? Math.min(total, Executor.WRITE_CAP) : total;
            ByteBuffer image = ByteBuffer.wrap(p.data).order(ByteOrder.nativeOrder());
            for (int k = 0; k < count; k++) {
                long want = Math.min(lens[k], left);
                left -= want;
                assertTrue(image.getLong(16 * k + 8) == want && p.kids[k].data.length == want, at + " element " + k);
                assertTrue(Arrays.equals(p.kids[k].data, 0, (int) want, shared, 0, (int) want), at + " bytes of " + k);
            }
        }
    }

    public void testAnInterruptedSleepReturnsTheTimeLeft() {
        Entry nanosleep = SyscallTable.get(35);
        assertTrue(!nanosleep.roles[0].outOnEintr && nanosleep.roles[1].outOnEintr, "rem is written on EINTR");
        for (long errno : new long[] {4, 14, 0}) {
            byte[] req = new byte[16];
            byte[] rem = new byte[16];
            Part[] parts = {Part.buffer(null, CALL, 0, bytes(req), 0, 16, false, false),
                Part.buffer(null, CALL, 0, bytes(rem), 0, 16, true, false)};
            try (Arena arena = Arena.ofConfined()) {
                MemorySegment block = arena.allocate(32, 16);
                Executor.place(parts, new long[2], block);
                block.fill((byte) 7);
                Executor.copyOut(null, nanosleep, new Executor.Raw(errno == 0 ? 0 : -1, errno), parts);
            }
            assertTrue(req[0] == 0 && rem[15] == (errno == 14 ? 0 : 7), "errno " + errno + ": rem " + rem[15]);
        }
    }
}

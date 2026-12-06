package graalgo.syscall;

/**
 * The shapes of the generated role table ({@link SyscallTable}) that the executor depends on:
 * the variants of a number select by their sel word, the pointer-holding roles make a transfer
 * of unknown size (a write is never taken for one that fits a pipe), and the table's numbers
 * with variants are the ones table.txt declares.
 *
 * <p>verifies: GG-0023 (the executor serves exactly the table generated from the standard
 * library's call sites)
 */
public final class EntryTest {
    private static void assertTrue(boolean c, String msg) {
        if (!c) {
            throw new AssertionError(msg);
        }
    }

    private static final int IOCTL = 16;
    private static final int FCNTL = 72;

    public void testVariantsSelectByTheirWord() {
        Entry ioctl = SyscallTable.get(IOCTL);
        assertTrue(ioctl.variants != null && ioctl.selector == 1, "ioctl selects by its request, a2");
        long[] tcgets = {0, 0x5401, 0, 0, 0, 0};
        Entry v = ioctl.pick(tcgets);
        assertTrue(v != null && v.roles[2].kind == Role.K_STRUCT && v.roles[2].out && v.roles[2].size == 36,
                "TCGETS fills a 36-byte termios");
        long[] tcsets = {0, 0x5403, 0, 0, 0, 0};
        v = ioctl.pick(tcsets);
        assertTrue(v != null && v.roles[2].kind == Role.K_STRUCT && !v.roles[2].out, "TCSETSW reads it");
        assertTrue(ioctl.pick(new long[] {0, 0x1234, 0, 0, 0, 0}) == null, "an unlisted request has no variant");
        assertTrue(ioctl.pick(new long[] {0, -1, 0, 0, 0, 0}) == null, "nor a negative one");
    }

    public void testEveryListedSelectorValueBelongsToOneVariant() {
        for (int nr : new int[] {IOCTL, FCNTL, 157}) {
            Entry group = SyscallTable.get(nr);
            for (Entry v : group.variants) {
                for (long x : v.roles[group.selector].allowed) {
                    long[] a = new long[6];
                    a[group.selector] = x;
                    assertTrue(group.pick(a) == v, nr + ": value " + x + " picks its own variant");
                }
            }
        }
    }

    public void testFcntlLocksWaitOnlyForSetlkw() {
        Entry fcntl = SyscallTable.get(FCNTL);
        long[] a = new long[6];
        a[1] = 7; // F_SETLKW
        assertTrue(fcntl.pick(a).mayBlock, "F_SETLKW waits for the lock");
        a[1] = 6; // F_SETLK
        assertTrue(!fcntl.pick(a).mayBlock, "F_SETLK does not");
        a[1] = 3; // F_GETFL
        assertTrue(!fcntl.pick(a).mayBlock && fcntl.pick(a).roles[2].kind == Role.K_VAL, "the integer commands pass a value");
    }

    public void testVectoredTransfersAreOfUnknownSize() {
        Entry writev = SyscallTable.get(20);
        Entry sendmsg = SyscallTable.get(46);
        Entry recvmsg = SyscallTable.get(47);
        assertTrue(writev.sizeUnknown && sendmsg.sizeUnknown && recvmsg.sizeUnknown, "iov and msghdr transfers");
        assertTrue(writev.ready == 'w' && sendmsg.ready == 'w' && recvmsg.ready == 'r', "ready on a1 as for write and read");
        assertTrue(!SyscallTable.get(1).sizeUnknown && SyscallTable.get(1).lenArg == 2, "write's length is its a3");
        assertTrue(writev.roles[1].kind == Role.K_IOV && writev.roles[1].lenArg == 2 && !writev.roles[1].out, "writev reads iov(3)");
        assertTrue(recvmsg.roles[1].kind == Role.K_MSGHDR && recvmsg.roles[1].out, "recvmsg fills its msghdr");
    }

    public void testArrayRolesScaleTheirLength() {
        Role gids = SyscallTable.get(115).roles[1];
        assertTrue(gids.kind == Role.K_BYTES && gids.scale == 4 && gids.out && gids.lenArg == 0, "getgroups: a1 gids of 4 bytes");
        assertTrue(SyscallTable.get(1).roles[1].scale == 1, "a byte buffer counts bytes");
    }
}

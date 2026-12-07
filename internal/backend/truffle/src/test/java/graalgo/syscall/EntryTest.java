package graalgo.syscall;

import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;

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

    private static final int WRITE = 1;
    private static final int CLOSE = 3;
    private static final int SOCKETPAIR = 53;
    private static final int SENDTO = 44;
    private static final int PIPE2 = 293;
    private static final int AF_UNIX = 1;
    private static final int SOCK_STREAM = 1;
    private static final int SOCK_DGRAM = 2;
    private static final int SOCK_SEQPACKET = 5;
    private static final int NONBLOCK = 04000; // O_NONBLOCK, SOCK_NONBLOCK

    /** The two descriptors {@code nr} (socketpair or pipe2) makes with the words before them. */
    private static int[] pair(int nr, long... words) {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment fds = a.allocate(8, 4);
            long[] w = Arrays.copyOf(words, 6);
            w[nr == PIPE2 ? 0 : 3] = fds.address();
            assertTrue(Executor.invoke(nr, w).errno() == 0, "syscall " + nr);
            return new int[] {fds.get(ValueLayout.JAVA_INT, 0), fds.get(ValueLayout.JAVA_INT, 4)};
        }
    }

    /** A write may be cut only where it splits no message: a non-blocking pipe or stream socket. */
    private static boolean cut(long nr, Entry e, long fd) {
        return Executor.mayBeCut(nr, e, Stdio.NATIVE, new long[] {fd});
    }

    public void testOnlyAStreamWriteMayBeCut() {
        Entry write = SyscallTable.get(WRITE);
        for (int nonblock : new int[] {NONBLOCK, 0}) {
            int[] pipe = pair(PIPE2, 0, nonblock);
            int[] stream = pair(SOCKETPAIR, AF_UNIX, SOCK_STREAM | nonblock, 0);
            int[] dgram = pair(SOCKETPAIR, AF_UNIX, SOCK_DGRAM | nonblock, 0);
            int[] seqpacket = pair(SOCKETPAIR, AF_UNIX, SOCK_SEQPACKET | nonblock, 0);
            boolean cut = nonblock != 0;
            assertTrue(!Executor.mayBeCut(WRITE, write, Stdio.EMULATE, new long[] {pipe[1]}), "an emulated call is whole");
            assertTrue(cut(WRITE, write, pipe[1]) == cut, "pipe, nonblock " + nonblock);
            assertTrue(cut(WRITE, write, stream[0]) == cut, "stream socket, nonblock " + nonblock);
            assertTrue(!cut(SENDTO, SyscallTable.get(SENDTO), stream[0]), "sendto is never cut");
            assertTrue(!cut(WRITE, write, dgram[0]), "a datagram is one message");
            assertTrue(!cut(WRITE, write, seqpacket[0]), "so is a seqpacket record");
            for (int[] fds : new int[][] {pipe, stream, dgram, seqpacket}) {
                for (int fd : fds) {
                    assertTrue(Executor.invoke(CLOSE, new long[] {fd, 0, 0, 0, 0, 0}).errno() == 0, "close " + fd);
                }
            }
        }
        assertTrue(!cut(WRITE, write, -1), "no descriptor, nothing to cut");
    }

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

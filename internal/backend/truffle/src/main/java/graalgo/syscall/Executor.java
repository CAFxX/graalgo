package graalgo.syscall;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.nodes.Node;
import graalgo.go.runtime.GoProcess;
import graalgo.go.runtime.Unsafe;
import graalgo.go.values.Flat;
import graalgo.sched.SchedulerCore;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemoryLayout;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.StructLayout;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.VarHandle;

/**
 * The syscall executor (toolexec-design §5.6, W8a; abi-spike.md §2): the one place where a Go
 * program's system calls reach the kernel. {@code internal/runtime/syscall/linux.Syscall6} —
 * under {@code syscall.Syscall}/{@code RawSyscall} and everything above them — arrives here
 * with the number and six words; the role table ({@link SyscallTable}, generated from and
 * checked against the standard library's source) says which words are pointers. A pointer word
 * is a {@code uintptr} handle of the pointer model (GG-0075): it resolves to a Go object and a
 * byte offset, the bytes are copied into a call-scoped native arena, the call is one Panama
 * downcall to libc {@code syscall(2)} with {@code errno} captured, and written buffers are
 * copied back. No Go object is pinned and no native address outlives the call.
 *
 * <p>Loud failures, never a guess: a number missing from the table, a pointer word that is not
 * inside a live Go object, a buffer longer than its object, a C string without its NUL — each
 * is a fatal error ({@link Fault}).
 *
 * <p>Scheduling (GG-SCHED-0006): a call whose entry may block releases the goroutine's
 * scheduler slot ({@link SchedulerCore#ioEnter}) and runs on a platform thread outside the
 * carrier pool ({@link BlockingCall}); after the call {@code ioExit} takes an idle P or waits on
 * the global queue for one. Other calls run inline: they return without waiting on anything. A may-block call is
 * cancellable (ADR-0019): the goroutine's wait is Truffle-blocked, and its native buffers belong
 * to the call, so a context cancel, hard exit or scheduler teardown ends the wait at once while
 * the buffers stay valid until the kernel is done with them.
 */
public final class Executor {
    private Executor() {}

    private static final Linker LINKER = Linker.nativeLinker();
    private static final StructLayout CAPTURE = Linker.Option.captureStateLayout();
    private static final VarHandle ERRNO = CAPTURE.varHandle(MemoryLayout.PathElement.groupElement("errno"));
    private static final MethodHandle SYSCALL;

    static {
        ValueLayout.OfLong j = ValueLayout.JAVA_LONG;
        SYSCALL = LINKER.downcallHandle(LINKER.defaultLookup().find("syscall").orElseThrow(),
                FunctionDescriptor.of(j, j, j, j, j, j, j, j),
                Linker.Option.firstVariadicArg(1), Linker.Option.captureCallState("errno"));
    }

    /** linux's errno of a system call that is not implemented. */
    public static final long ENOSYS = 38;

    /** A write of at most this many bytes to a writable pipe does not wait (POSIX PIPE_BUF on linux). */
    private static final long PIPE_BUF = 4096;
    static final short POLLIN = 0x1;
    static final short POLLOUT = 0x4;
    static final MethodHandle POLL = LINKER.downcallHandle(LINKER.defaultLookup().find("poll").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT));

    /**
     * Whether {@code fd} is readable ('r') or writable ('w') now: {@code poll(2)} with a zero
     * timeout. An error condition on the descriptor counts as ready — the call reports it at once.
     */
    private static boolean readyNow(long fd, int mode) {
        try (Arena a = Arena.ofConfined()) {
            // struct pollfd { int fd; short events; short revents; }
            MemorySegment p = a.allocate(8, 4);
            p.set(ValueLayout.JAVA_INT, 0, (int) fd);
            p.set(ValueLayout.JAVA_SHORT, 4, mode == 'r' ? POLLIN : POLLOUT);
            int n = (int) POLL.invokeExact(p, 1L, 0);
            return n > 0 && p.get(ValueLayout.JAVA_SHORT, 6) != 0;
        } catch (Throwable t) {
            throw new IllegalStateException("poll downcall failed", t);
        }
    }

    private static final long EINTR = 4;

    /**
     * The most a write that {@link #mayBeCut may be cut} copies in one call. Its caller
     * (internal/poll) issues the remainder of a short write again: unbounded, every round would
     * copy all of it.
     */
    static final long WRITE_CAP = 4L << 20;

    private static final long SYS_FCNTL = 72;
    private static final long F_GETFL = 3;
    private static final long O_NONBLOCK = 04000;

    /** Whether {@code fd} is in non-blocking mode ({@code F_GETFL}); a bad descriptor is not. */
    private static boolean nonBlocking(long fd) {
        Raw raw = invoke(SYS_FCNTL, new long[] {fd, F_GETFL, 0, 0, 0, 0});
        return raw.errno == 0 && (raw.r1 & O_NONBLOCK) != 0;
    }

    private static final long SYS_FSTAT = 5;
    private static final long SYS_SENDTO = 44;
    private static final long SYS_GETSOCKOPT = 55;
    private static final long SOL_SOCKET = 1;
    private static final long SO_TYPE = 3;
    private static final int SOCK_STREAM = 1;
    private static final long ENOTSOCK = 88;
    private static final int S_IFMT = 0170000;
    private static final int S_IFIFO = 0010000;

    /** Whether {@code fd} carries a byte stream: a stream socket, or a pipe or FIFO. */
    private static boolean byteStream(long fd) {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment type = a.allocate(ValueLayout.JAVA_INT);
            MemorySegment size = a.allocateFrom(ValueLayout.JAVA_INT, 4);
            Raw socket = invoke(SYS_GETSOCKOPT, new long[] {fd, SOL_SOCKET, SO_TYPE, type.address(), size.address(), 0});
            if (socket.errno != ENOTSOCK) {
                return socket.errno == 0 && type.get(ValueLayout.JAVA_INT, 0) == SOCK_STREAM;
            }
            MemorySegment stat = a.allocate(144, 8); // linux/amd64 struct stat: st_mode at 24
            Raw file = invoke(SYS_FSTAT, new long[] {fd, stat.address(), 0, 0, 0, 0});
            return file.errno == 0 && (stat.get(ValueLayout.JAVA_INT, 24) & S_IFMT) == S_IFIFO;
        }
    }

    /**
     * Whether the write call {@code nr} of entry {@code e} may hand the kernel less than the
     * program gave: only on a non-blocking byte stream, where a short write loses nothing. Any
     * other descriptor may carry messages, which a cut would split in two; {@code sendto} is
     * never cut ({@code sendmsg} is not either: {@link Part#msghdr}). The descriptor asked is the
     * one the call runs on: {@code w[0]} as {@code routed} left it ({@link Stdio#route}), none
     * when the call is emulated.
     */
    static boolean mayBeCut(long nr, Entry e, long routed, long[] w) {
        return routed != Stdio.EMULATE && e.ready == 'w' && nr != SYS_SENDTO && nonBlocking(w[0]) && byteStream(w[0]);
    }

    /** The raw result: {@code r1} and {@code errno} (0 on success). */
    record Raw(long r1, long errno) {}

    static Raw invoke(long nr, long[] w) {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment state = a.allocate(CAPTURE);
            long r = (long) SYSCALL.invokeExact(state, nr, w[0], w[1], w[2], w[3], w[4], w[5]);
            if (r == -1) {
                return new Raw(-1, (int) ERRNO.get(state, 0L));
            }
            return new Raw(r, 0);
        } catch (Throwable t) {
            throw new IllegalStateException("syscall " + nr + " downcall failed", t);
        }
    }

    /**
     * {@code linux.Syscall6(nr, a1..a6)}: returns {@code {r1, r2, errno}} as gc's assembly does —
     * on failure {@code r1 = -1} (all ones as a uintptr), {@code r2 = 0}, {@code errno > 0}.
     */
    @TruffleBoundary
    public static Object[] syscall6(Node node, long nr, long a1, long a2, long a3, long a4, long a5, long a6) {
        Entry e = SyscallTable.get(nr);
        if (e == null) {
            throw GoProcess.get(node).fatal("graalgo: system call " + nr
                    + " is not in the syscall role table (internal/toolexec/syscalls/table.txt)");
        }
        if (e.enosys) {
            return new Object[] {-1L, 0L, ENOSYS};
        }
        try {
            return execute(node, e, nr, new long[] {a1, a2, a3, a4, a5, a6});
        } catch (Fault f) {
            throw GoProcess.get(node).fatal(f.getMessage());
        }
    }

    /** {@link #syscall6} of a listed, implemented call with the argument words {@code a}. */
    private static Object[] execute(Node node, Entry e, long nr, long[] a) {
        if (e.variants != null) {
            Entry group = e;
            e = group.pick(a);
            if (e == null) {
                throw new Fault(group, group.selector, "is " + a[group.selector] + ", a selector the role table does not list");
            }
        }
        long[] w = a.clone();
        // The standard descriptors of a context that supplies the streams (ADR-0025 S1).
        GoProcess process = GoProcess.get(node);
        Stdio stdio = process.stdio;
        long routed = stdio == null ? Stdio.NATIVE : stdio.route(e, a, w);
        if (routed > 0) {
            return new Object[] {-1L, 0L, routed};
        }
        Role[] roles = e.roles;
        Part[] parts = new Part[roles.length];
        long total = 0;
        boolean refused = false;
        for (int i : e.order) {
            Role r = roles[i];
            if (r.allowed != null && !listed(r.allowed, a[i])) {
                throw new Fault(e, i, "is " + a[i] + ", a selector the role table does not list");
            }
            if (r.kind == Role.K_VAL || a[i] == 0) {
                continue; // a value, or a nil pointer (the kernel answers EFAULT where it matters)
            }
            Object p = Unsafe.fromInt(node, a[i]);
            if (!Unsafe.isFlatPointer(p)) {
                throw new Fault(e, i, "is not a pointer into Go memory");
            }
            Flat obj = Unsafe.referent(p);
            long off = Unsafe.offset(p);
            long room = Unsafe.extent(obj) - off;
            Entry entry = e;
            Part part = switch (r.kind) {
                case Role.K_CSTR -> Part.cString(node, obj, off, room, e, i);
                case Role.K_IOV -> Part.iov(node, e, i, obj, off, a[r.lenArg], r.out,
                        () -> mayBeCut(nr, entry, routed, w));
                case Role.K_MSGHDR -> Part.msghdr(node, e, i, obj, off, r.out);
                default -> {
                    long n = r.kind == Role.K_STRUCT ? r.size : r.lenIndirect ? indirectLength(parts[r.lenArg]) : bytesLength(a[r.lenArg], r.scale, room);
                    if (n < 0 || n > room) {
                        throw new Fault(e, i, "is a buffer of " + n + " bytes in a Go object with " + room
                                + " bytes left");
                    }
                    if (!r.out && n > WRITE_CAP && mayBeCut(nr, e, routed, w)) {
                        n = WRITE_CAP;
                        w[r.lenArg] = n;
                    }
                    yield Part.buffer(node, e, i, obj, off, n, r.out, r.filledResult);
                }
            };
            parts[i] = part;
            total += part.nativeSize();
            refused |= part.refused;
        }
        if (routed == Stdio.EMULATE) {
            Raw raw = stdio.emulate(nr, a, parts, process.scheduler());
            copyOut(node, e, raw, parts);
            return new Object[] {raw.r1, 0L, raw.errno};
        }
        if (stdio != null && Stdio.passesStandardDescriptor(nr, parts)) {
            return new Object[] {-1L, 0L, Stdio.EINVAL};
        }
        // A call the kernel will refuse does not wait for its descriptor.
        SchedulerCore sched = refused ? null : offPool(e, w);
        if (sched != null) {
            // May block: the native buffers belong to the call, not to this goroutine, so a
            // cancelled wait can leave while the kernel may still write them (BlockingCall).
            return BlockingCall.run(node, sched, e, nr, w, parts, total);
        }
        Raw raw;
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment block = arena.allocate(Math.max(total, 16), 16);
            place(parts, w, block);
            raw = invoke(nr, w);
            Signals.afterFailedCall(raw.errno);
            copyOut(node, e, raw, parts);
        }
        return new Object[] {raw.r1, 0L, raw.errno};
    }

    /** Copies every part into {@code block} and points its argument word at the native copy. */
    static void place(Part[] parts, long[] w, MemorySegment block) {
        long at = 0;
        for (int i = 0; i < parts.length; i++) {
            if (parts[i] != null) {
                at = parts[i].place(block, at);
                w[i] = parts[i].address();
            }
        }
    }

    /** The byte length of {@code count} elements of {@code scale} bytes; -1 when it exceeds {@code room} (or overflows). */
    private static long bytesLength(long count, long scale, long room) {
        return count < 0 || count > room / scale ? -1 : count * scale;
    }

    /**
     * A system call whose three argument words are integers by the Go signature of its caller
     * (the runtime's own {@code fcntl}); never blocks. Returns {@code {r1, errno}}.
     */
    @TruffleBoundary
    public static long[] values(long nr, long a1, long a2, long a3) {
        Raw raw = invoke(nr, new long[] {a1, a2, a3, 0, 0, 0});
        return new long[] {raw.r1, raw.errno};
    }

    /**
     * The runtime's own {@code fcntl(fd, cmd, arg)} for the program at {@code node}: a standard
     * descriptor of a context that supplies the streams is answered by its {@link Stdio}.
     * Returns {@code {r1, errno}}.
     */
    @TruffleBoundary
    public static long[] fcntl(Node node, long fd, long cmd, long arg) {
        long[] w = {fd, cmd, arg, 0, 0, 0};
        Stdio stdio = GoProcess.get(node).stdio;
        Raw raw = stdio == null ? null : stdio.fcntlRoute(w);
        if (raw == null) {
            raw = invoke(SYS_FCNTL, w);
        }
        return new long[] {raw.r1, raw.errno};
    }

    /**
     * The kernel descriptor the runtime poller registers for the program's {@code fd}:
     * {@code {fd', 0}}, or {@code {-1, errno}} when it is not pollable (a context's stream).
     */
    @TruffleBoundary
    public static long[] pollDescriptor(Node node, long fd) {
        long[] w = {fd};
        Stdio stdio = GoProcess.get(node).stdio;
        long errno = stdio == null ? 0 : stdio.pollRoute(w);
        return errno != 0 ? new long[] {-1, errno} : new long[] {w[0], 0};
    }

    /** The 32-bit value (native byte order) a copied struct role holds, e.g. getsockopt's optlen; 0 for a nil pointer. */
    private static long indirectLength(Part socklen) {
        if (socklen == null) {
            return 0;
        }
        return java.nio.ByteBuffer.wrap(socklen.data).order(java.nio.ByteOrder.nativeOrder()).getInt() & 0xFFFFFFFFL;
    }

    private static boolean listed(long[] allowed, long v) {
        for (long x : allowed) {
            if (x == v) {
                return true;
            }
        }
        return false;
    }

    /** An argument the executor refuses to marshal; {@link #syscall6} ends the program with it. */
    static final class Fault extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Fault(Entry e, int arg, String what) {
            super("graalgo: system call " + e.name + ": argument " + (arg + 1) + " " + what, null, false, false);
        }
    }

    /**
     * Copies what the kernel wrote back into the Go objects: after a successful call, and after
     * an interrupted one for the roles it writes then too (nanosleep's remaining time).
     */
    static void copyOut(Node node, Entry e, Raw raw, Part[] parts) {
        for (int i = 0; i < parts.length; i++) {
            if (parts[i] != null && (raw.errno == 0 || raw.errno == EINTR && e.roles[i].outOnEintr)) {
                parts[i].copyOut(node, raw.r1);
            }
        }
    }

    /** Native buffers are 16-byte aligned inside one call's block. */
    static long align(long n) {
        return (n + 15) & ~15L;
    }

    /**
     * The scheduler of the calling goroutine when the call must leave the carrier pool (its
     * entry may block and the descriptor is not ready now), else null: the call runs inline.
     */
    private static SchedulerCore offPool(Entry e, long[] w) {
        SchedulerCore sched = SchedulerCore.installedOrNull();
        if (!e.mayBlock || sched == null || !sched.onGoroutine()) {
            return null;
        }
        if (e.ready != 0 && (e.ready == 'r' || (!e.sizeUnknown && (e.lenArg < 0 || w[e.lenArg] <= PIPE_BUF))) && readyNow(w[0], e.ready)) {
            // The descriptor is ready: the transfer returns without waiting (a regular file,
            // a terminal, a pipe with data or room), so it needs neither the slot release nor
            // the thread hand-off. Another process may take the readiness between the poll and
            // the call; the call then waits on the carrier for that one transfer.
            return null;
        }
        if (e.ready != 0 && nonBlocking(w[0])) {
            // A non-blocking descriptor never waits in the kernel: not ready, the transfer
            // answers EAGAIN at once and the goroutine waits where Go put the wait, on the
            // poller, which is what makes deadlines and Close work (BUG-0080). Waiting for the
            // descriptor here instead would turn every non-blocking read into a blocking one.
            return null;
        }
        return sched;
    }
}

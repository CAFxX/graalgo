package graalgo.syscall;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Process creation (GG-0064): the JVM never forks; a child is made by one {@code posix_spawn}
 * (glibc: {@code clone(CLONE_VM|CLONE_VFORK)} plus {@code exec}, so an exec failure comes back
 * as the call's own error, which is what the child-status pipe of upstream's {@code forkExec}
 * carries). The request is what {@code syscall.forkAndExecInChild} would have done in the
 * child, flattened by {@code stdlib/fork/runtime/spawn.go} (the encoding below is shared with
 * it): the descriptor map of {@code os.ProcAttr.Files}, the working directory, a new session or
 * process group, the program, its arguments and its environment. What {@code posix_spawn}
 * cannot express (chroot, credentials, a controlling terminal, parent-death signals,
 * namespaces) is refused by the Go side with {@code ENOSYS}, never approximated.
 *
 * <p>Request encoding, little-endian: {@code u32 flags; i32 pgid; u32 nfiles; i64 file[nfiles]}
 * (the parent's descriptor that becomes the child's descriptor {@code i}, or -1 to close it),
 * then NUL-terminated strings: the working directory when {@link #HAS_DIR} is set, the path,
 * {@code u32 nargs}, the arguments, {@code u32 nenv}, the environment.
 */
public final class Spawn {
    private Spawn() {}

    /** Request flags (shared with stdlib/fork/runtime/spawn.go). */
    public static final int SETSID = 1;
    public static final int SETPGID = 2;
    public static final int HAS_DIR = 4;

    // glibc <spawn.h>.
    private static final short POSIX_SPAWN_SETPGROUP = 0x02;
    private static final short POSIX_SPAWN_SETSIGDEF = 0x04;
    private static final short POSIX_SPAWN_SETSIGMASK = 0x08;
    private static final short POSIX_SPAWN_SETSID = 0x80;
    // <fcntl.h>, <unistd.h>.
    private static final long F_DUPFD_CLOEXEC = 1030;
    private static final long SYS_FCNTL = 72;
    private static final long SYS_CLOSE = 3;
    /** Bounds of one request: no field of a real program comes near them. */
    private static final int MAX_FILES = 1 << 16;
    private static final int MAX_STRINGS = 1 << 20;
    /** sizeof(posix_spawn_file_actions_t) is 80, sizeof(posix_spawnattr_t) 336, sizeof(sigset_t) 128 on glibc. */
    private static final long STATE_BYTES = 512;
    private static final long SIGSET_BYTES = 128;

    private static final Linker LINKER = Linker.nativeLinker();
    private static final ValueLayout.OfInt I = ValueLayout.JAVA_INT;
    private static final ValueLayout A = ValueLayout.ADDRESS;
    private static final MethodHandle POSIX_SPAWN = libc("posix_spawn", I, A, A, A, A, A, A);
    private static final MethodHandle ACTIONS_INIT = libc("posix_spawn_file_actions_init", I, A);
    private static final MethodHandle ACTIONS_DESTROY = libc("posix_spawn_file_actions_destroy", I, A);
    private static final MethodHandle ACTIONS_DUP2 = libc("posix_spawn_file_actions_adddup2", I, A, I, I);
    private static final MethodHandle ACTIONS_CLOSE = libc("posix_spawn_file_actions_addclose", I, A, I);
    private static final MethodHandle ACTIONS_CHDIR = libc("posix_spawn_file_actions_addchdir_np", I, A, A);
    private static final MethodHandle ATTR_INIT = libc("posix_spawnattr_init", I, A);
    private static final MethodHandle ATTR_DESTROY = libc("posix_spawnattr_destroy", I, A);
    private static final MethodHandle ATTR_SETFLAGS = libc("posix_spawnattr_setflags", I, A, ValueLayout.JAVA_SHORT);
    private static final MethodHandle ATTR_SETSIGDEFAULT = libc("posix_spawnattr_setsigdefault", I, A, A);
    private static final MethodHandle ATTR_SETSIGMASK = libc("posix_spawnattr_setsigmask", I, A, A);
    private static final MethodHandle ATTR_SETPGROUP = libc("posix_spawnattr_setpgroup", I, A, I);
    private static final MethodHandle SIGFILLSET = libc("sigfillset", I, A);
    private static final MethodHandle SIGDELSET = libc("sigdelset", I, A, I);
    private static final MethodHandle SIGEMPTYSET = libc("sigemptyset", I, A);

    private static MethodHandle libc(String name, java.lang.foreign.MemoryLayout result,
            java.lang.foreign.MemoryLayout... args) {
        return LINKER.downcallHandle(LINKER.defaultLookup().find(name).orElseThrow(),
                FunctionDescriptor.of(result, args));
    }

    /** A decoded request. */
    record Request(int flags, int pgid, long[] files, byte[] dir, byte[] path, List<byte[]> args,
            List<byte[]> env) {}

    /** Decodes a request; a malformed one is a bug of the Go side, never an input. */
    static Request decode(byte[] req) {
        ByteBuffer b = ByteBuffer.wrap(req).order(ByteOrder.LITTLE_ENDIAN);
        try {
            int flags = b.getInt();
            int pgid = b.getInt();
            int nfiles = checkCount(b.getInt(), MAX_FILES, "files");
            long[] files = new long[nfiles];
            for (int i = 0; i < nfiles; i++) {
                files[i] = b.getLong();
            }
            byte[] dir = (flags & HAS_DIR) != 0 ? cString(b) : null;
            byte[] path = cString(b);
            List<byte[]> args = strings(b, "args");
            List<byte[]> env = strings(b, "env");
            if (b.hasRemaining()) {
                throw new IllegalArgumentException(b.remaining() + " trailing bytes");
            }
            return new Request(flags, pgid, files, dir, path, args, env);
        } catch (java.nio.BufferUnderflowException e) {
            throw new IllegalArgumentException("spawn request truncated", e);
        }
    }

    private static int checkCount(int n, int max, String what) {
        if (n < 0 || n > max) {
            throw new IllegalArgumentException("spawn request: " + n + " " + what);
        }
        return n;
    }

    private static List<byte[]> strings(ByteBuffer b, String what) {
        int n = checkCount(b.getInt(), MAX_STRINGS, what);
        List<byte[]> out = new ArrayList<>(Math.min(n, 1024));
        for (int i = 0; i < n; i++) {
            out.add(cString(b));
        }
        return out;
    }

    /** The bytes up to the next NUL (consumed, not included). */
    private static byte[] cString(ByteBuffer b) {
        int start = b.position();
        int end = start;
        while (b.get(end) != 0) {
            end++;
        }
        byte[] s = new byte[end - start];
        b.get(s);
        b.get(); // the NUL
        return s;
    }

    /**
     * Starts the process the encoded request describes: {@code {pid, errno}}; the pid is 0 and
     * errno the error of {@code posix_spawn} (ENOENT, EACCES, ...) when it fails.
     */
    public static long[] spawn(byte[] req, Stdio stdio) {
        Request r = decode(req);
        List<Long> temps = new ArrayList<>();
        List<Stdio.Pump> pumps = new ArrayList<>();
        if (stdio != null) {
            // The program's standard descriptors are its context's (ADR-0025 S1): the child gets
            // their kernel copies, or pipes to the context's streams.
            long[] errno = new long[1];
            for (int i = 0; i < r.files.length; i++) {
                if (r.files[i] >= 0) {
                    r.files[i] = stdio.childFile(r.files[i], temps, pumps, errno);
                    if (errno[0] != 0) {
                        closeAll(temps);
                        Stdio.dropPumps(pumps);
                        return new long[] {0, errno[0]};
                    }
                }
            }
        }
        long[] result;
        try {
            result = spawn(r, temps);
        } catch (RuntimeException | Error e) {
            Stdio.dropPumps(pumps);
            throw e;
        }
        if (stdio != null) {
            if (result[1] == 0) {
                stdio.startPumps(pumps);
            } else {
                Stdio.dropPumps(pumps);
            }
        }
        return result;
    }

    private static long[] spawn(Request r, List<Long> temps) {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment actions = a.allocate(STATE_BYTES, 16);
            MemorySegment attr = a.allocate(STATE_BYTES, 16);
            MemorySegment set = a.allocate(SIGSET_BYTES, 16);
            MemorySegment pid = a.allocate(4, 4);
            check((int) ACTIONS_INIT.invokeExact(actions));
            try {
                check((int) ATTR_INIT.invokeExact(attr));
                try {
                    buildActions(a, r, actions, temps);
                    MemorySegment path = cstr(a, r.path);
                    MemorySegment argv = vector(a, r.args);
                    MemorySegment envp = vector(a, r.env);
                    int rc;
                    synchronized (Signals.SIGNALS) {
                        buildAttr(r, attr, set, Signals.SIGNALS.childKeeps(), Signals.SIGNALS.childMask());
                        rc = (int) POSIX_SPAWN.invokeExact(pid, path, actions, attr, argv, envp);
                    }
                    return rc != 0 ? new long[] {0, rc} : new long[] {pid.get(I, 0), 0};
                } finally {
                    int ignored = (int) ATTR_DESTROY.invokeExact(attr);
                }
            } finally {
                int ignored = (int) ACTIONS_DESTROY.invokeExact(actions);
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Throwable t) {
            throw new IllegalStateException("posix_spawn downcall failed", t);
        } finally {
            closeAll(temps);
        }
    }

    private static void closeAll(List<Long> fds) {
        for (long fd : fds) {
            Executor.values(SYS_CLOSE, fd, 0, 0);
        }
    }

    private static void check(int rc) {
        if (rc != 0) {
            throw new IllegalStateException("posix_spawn setup failed, error " + rc);
        }
    }

    /** One file action of the child, in order: {@code close(dst)} or {@code dup2(src, dst)}. */
    record FileAction(boolean close, int src, int dst) {}

    /**
     * The child's descriptor map as file actions. Child descriptor {@code i} must become a copy of
     * {@code files[i]} (or be closed when that is -1), and the actions run in order, so a source
     * below {@code files.length} that an earlier action overwrites is first copied
     * ({@code dupAbove(min, fd)}: a close-on-exec copy of {@code fd} numbered at least {@code min})
     * — the pass upstream's child makes. {@code dup2(i, i)} clears close-on-exec, which keeps the
     * descriptor across exec.
     */
    static List<FileAction> plan(long[] files, java.util.function.LongBinaryOperator dupAbove) {
        long n = files.length;
        long[] src = files.clone();
        for (int i = 0; i < src.length; i++) {
            if (src[i] >= 0 && src[i] < n && src[i] != i) {
                src[i] = dupAbove.applyAsLong(n, src[i]);
            }
        }
        List<FileAction> actions = new ArrayList<>(src.length);
        for (int i = 0; i < src.length; i++) {
            actions.add(new FileAction(src[i] < 0, (int) src[i], i));
        }
        return actions;
    }

    private static void buildActions(Arena a, Request r, MemorySegment actions, List<Long> temps) throws Throwable {
        if (r.dir != null) {
            check((int) ACTIONS_CHDIR.invokeExact(actions, cstr(a, r.dir)));
        }
        for (FileAction f : plan(r.files, (min, fd) -> {
            long[] dup = Executor.values(SYS_FCNTL, fd, F_DUPFD_CLOEXEC, min);
            if (dup[1] != 0) {
                throw new IllegalStateException("spawn: F_DUPFD_CLOEXEC of " + fd + " failed, errno " + dup[1]);
            }
            temps.add(dup[0]);
            return dup[0];
        })) {
            check(f.close ? (int) ACTIONS_CLOSE.invokeExact(actions, f.dst)
                    : (int) ACTIONS_DUP2.invokeExact(actions, f.src, f.dst));
        }
    }

    /**
     * The signals of {@code mask} blocked, and every one back to its default except {@code keep},
     * whose ignore (if the parent has one) the child inherits, as upstream's child does.
     */
    private static void buildAttr(Request r, MemorySegment attr, MemorySegment set, long keep, long mask)
            throws Throwable {
        short flags = POSIX_SPAWN_SETSIGDEF | POSIX_SPAWN_SETSIGMASK;
        if ((r.flags & SETSID) != 0) {
            flags |= POSIX_SPAWN_SETSID;
        }
        if ((r.flags & SETPGID) != 0) {
            flags |= POSIX_SPAWN_SETPGROUP;
            check((int) ATTR_SETPGROUP.invokeExact(attr, r.pgid));
        }
        check((int) ATTR_SETFLAGS.invokeExact(attr, flags));
        check((int) SIGFILLSET.invokeExact(set));
        for (long rest = keep; rest != 0; rest &= rest - 1) {
            check((int) SIGDELSET.invokeExact(set, Signals.lowest(rest)));
        }
        check((int) ATTR_SETSIGDEFAULT.invokeExact(attr, set));
        check((int) SIGEMPTYSET.invokeExact(set));
        set.set(ValueLayout.JAVA_LONG, 0, mask); // glibc's sigset_t: bit s - 1 of its first word
        check((int) ATTR_SETSIGMASK.invokeExact(attr, set));
    }

    /** The bytes of {@code s} as a NUL-terminated C string (Go strings are bytes, not text). */
    private static MemorySegment cstr(Arena a, byte[] s) {
        MemorySegment c = a.allocate(s.length + 1L);
        MemorySegment.copy(s, 0, c, ValueLayout.JAVA_BYTE, 0, s.length);
        return c;
    }

    /** A NULL-terminated {@code char *[]}. */
    private static MemorySegment vector(Arena a, List<byte[]> strs) {
        MemorySegment v = a.allocate(8L * (strs.size() + 1), 8);
        for (int i = 0; i < strs.size(); i++) {
            v.setAtIndex(ValueLayout.ADDRESS, i, cstr(a, strs.get(i)));
        }
        v.setAtIndex(ValueLayout.ADDRESS, strs.size(), MemorySegment.NULL);
        return v;
    }
}

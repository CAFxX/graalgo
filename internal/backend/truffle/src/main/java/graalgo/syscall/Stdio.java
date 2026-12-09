package graalgo.syscall;

import graalgo.sched.SchedulerCore;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;

/**
 * A program's standard descriptors 0, 1 and 2 when its polyglot context supplies the streams
 * ({@code go.Stdio=context}, ADR-0025 S1): the program's input, output and error are
 * {@code Env.in()}/{@code out()}/{@code err()}, never the process's descriptors.
 *
 * <p>Each descriptor is a slot: <em>stream</em> (the context's stream, emulated as one end of a
 * pipe), <em>kernel k</em> (a {@code dup2} made it another file; the slot owns the kernel copy
 * {@code k}, numbered above 2) or <em>closed</em>. {@link Executor} asks {@link #route} for every
 * call that names a descriptor (the role table's {@code fd} words): kernel slots are rewritten
 * and run natively, the rest is answered here ({@link #emulate}). The emulation table is the
 * ADR's; every call it does not model answers {@code EINVAL}, so no descriptor word reaches the
 * process's own 0–2 (a path does: {@code open("/dev/stdout")}, {@code /proc/self/fd/1}; BUG-0314).
 *
 * <p>Writes are synchronous and flushed under their stream's lock, so the program's output
 * keeps its order, also against the runtime's reports, which write the same {@code err}. A
 * read of the input that would block leaves the carrier pool ({@link BlockingCall#runTask});
 * the input itself is the context's ({@link ContextInput}), shared by its runs.
 * A child given a stream slot gets a pipe and a {@link Pump}.
 */
public final class Stdio {
    // linux/amd64 numbers of the calls the emulation models.
    static final long READ = 0, WRITE = 1, CLOSE = 3, FSTAT = 5, LSEEK = 8, PREAD64 = 17, PWRITE64 = 18,
            IOCTL = 16, DUP2 = 33, SENDMSG = 46, FCNTL = 72, DUP3 = 292;
    static final long EBADF = 9, EIO = 5, EINVAL = 22, ESPIPE = 29, EPERM = 1, EAGAIN = 11, EINTR = 4, EFAULT = 14, ENOTTY = 25;
    private static final long F_GETFD = 1, F_SETFD = 2, F_GETFL = 3, F_SETFL = 4, F_DUPFD_CLOEXEC = 1030;
    private static final long O_NONBLOCK = 04000;
    private static final int CMSGHDR = 16, SOL_SOCKET = 1, SCM_RIGHTS = 1;
    /** {@code struct stat} on linux/amd64: {@code st_mode} at 24 (u32), {@code st_blksize} at 56 (i64). */
    private static final int STAT_MODE = 24, STAT_BLKSIZE = 56;
    private static final int S_IFIFO_0600 = 0010000 | 0600;

    /** {@link #route}: run the (rewritten) call natively. */
    static final long NATIVE = 0;
    /** {@link #route}: {@link #emulate} answers the call. */
    static final long EMULATE = -1;

    private static final int STREAM = -1;
    private static final int CLOSED = -2;

    private final ContextInput input;
    private final OutputStream[] outs;
    /** Per descriptor: {@link #STREAM}, {@link #CLOSED} or the kernel descriptor; guarded by {@link #slotLock}. */
    private final int[] slots = {STREAM, STREAM, STREAM};
    private final Object slotLock = new Object();
    /** One lock per output stream: a write and the pumps' drains of that stream are serial. */
    private final Object[] outLocks;
    /** Children's output pumps, per output stream; guarded by that stream's lock. */
    private final List<List<Pump>> pumps = List.of(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
    /** Children's input pumps not known to be over; guarded by {@link #slotLock}. */
    private final List<Pump> feeders = new ArrayList<>();
    /** How long {@link #end} waits for the input pumps, which a wake-up ends at once: a bound, not a delay. */
    private static final long FEEDERS_END_MILLIS = 10_000;
    /** Set when the program's run ended: no input is taken and no pump output written afterwards. */
    private volatile boolean ended;

    private Stdio(ContextInput input, OutputStream out, OutputStream err) {
        this.input = input;
        this.outs = new OutputStream[] {null, out, err};
        // One stream for both: one lock, so their writes never interleave inside each other.
        Object outLock = new Object();
        this.outLocks = new Object[] {null, outLock, out == err ? outLock : new Object()};
    }

    /**
     * The runtime's own report bytes ({@code print}, panic and fatal reports), which go to
     * {@code err} as descriptor 2's writes do: under the same lock, after the children's output.
     */
    public void writeRuntime(byte[] b) throws IOException {
        drain();
        synchronized (outLocks[2]) {
            drainLocked(2);
            emit(2, b, b.length);
        }
    }

    /**
     * Writes {@code b[off, off+len)} where standard descriptor {@code fd} (1 or 2) points now, as
     * the program's own {@code write(2)} would land (ADR-0026 §6): a stream slot under the
     * stream's lock, after the children's output; a kernel slot by a native write; a closed one
     * is {@code EBADF}, an {@link IOException}. Plain Java, so any thread may write: a guest's
     * output, on its owner's carrier or a thread of its own.
     */
    public void writeDescriptor(int fd, byte[] b, int off, int len) throws IOException {
        if (fd != 1 && fd != 2) {
            throw new IllegalArgumentException("graalgo: writeDescriptor of descriptor " + fd);
        }
        java.util.Objects.checkFromIndexSize(off, len, b.length);
        int s = slot(fd);
        if (s == CLOSED) {
            throw new IOException("bad file descriptor (EBADF): descriptor " + fd + " is closed");
        }
        if (s >= 0) {
            ProcessStdio.writeFully(s, b, off, len);
            return;
        }
        byte[] chunk = off == 0 ? b : java.util.Arrays.copyOfRange(b, off, off + len);
        drain();
        synchronized (outLocks[fd]) {
            drainLocked(fd);
            emit(fd, chunk, len);
        }
    }

    /**
     * An output stream onto standard descriptor {@code fd} (1 or 2) of a program: {@code stdio}'s
     * ({@link #writeDescriptor}), or the process's own descriptor when the program has none
     * ({@code go.Stdio=process}).
     */
    public static java.io.OutputStream descriptor(Stdio stdio, int fd) {
        if (fd != 1 && fd != 2) {
            throw new IllegalArgumentException("graalgo: an output stream onto descriptor " + fd);
        }
        return new java.io.OutputStream() {
            @Override
            public void write(int b) throws IOException {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                if (stdio != null) {
                    stdio.writeDescriptor(fd, b, off, len);
                } else {
                    ProcessStdio.writeFully(fd, b, off, len);
                }
            }
        };
    }

    /** Writes {@code b[0:n]} to the stream of {@code fd} and flushes it; the caller holds its lock. */
    private void emit(int fd, byte[] b, int n) throws IOException {
        HostStream.call(() -> {
            outs[fd].write(b, 0, n);
            outs[fd].flush();
            return 0;
        });
    }

    /**
     * Writes what the children's pumps have already read to the streams (non-blocking): the
     * boundaries after which the embedder may read what a waited-for child wrote.
     */
    public void drain() {
        for (int s = 1; s <= 2; s++) {
            synchronized (outLocks[s]) {
                drainLocked(s);
            }
        }
    }

    /** The standard descriptors of a program whose context supplies these streams. */
    public static Stdio of(ContextInput input, OutputStream out, OutputStream err) {
        if (input == null || out == null || err == null) {
            throw new IllegalArgumentException("graalgo: a context's standard streams are never null");
        }
        return new Stdio(input, out, err);
    }

    private static boolean standard(long fd) {
        return fd >= 0 && fd <= 2;
    }

    /** The slot of a standard descriptor now. */
    private int slot(long fd) {
        synchronized (slotLock) {
            return slots[(int) fd];
        }
    }

    /**
     * Routes a call whose entry has descriptor words: rewrites {@code w}'s kernel slots to their
     * kernel descriptor and returns {@link #NATIVE}, or {@link #EMULATE} when a word is a stream
     * slot or the call changes a slot ({@code close} of one, {@code dup2}/{@code dup3} onto one),
     * or the errno to answer at once ({@code EBADF}: a closed slot).
     */
    long route(Entry e, long[] a, long[] w) {
        long answer = NATIVE;
        for (int i = 0; i < e.roles.length; i++) {
            if (!e.roles[i].fd) {
                continue;
            }
            // The kernel reads a descriptor as an int: 0x1_0000_0001 is descriptor 1.
            a[i] = (int) a[i];
            w[i] = a[i];
            if (!standard(w[i])) {
                continue;
            }
            int s = slot(w[i]);
            boolean changesSlot = (i == 0 && e.nr == CLOSE) || (i == 1 && (e.nr == DUP2 || e.nr == DUP3));
            if (s == STREAM || (changesSlot && (s >= 0 || i == 1))) {
                return EMULATE;
            }
            if (s == CLOSED) {
                answer = EBADF;
            } else {
                w[i] = s;
            }
        }
        return answer;
    }

    /**
     * Whether the call would hand a standard descriptor of the process over as data, which no
     * descriptor word shows: a {@code sendmsg} whose control data passes 0, 1 or 2
     * ({@code SCM_RIGHTS}). The program's descriptors with those numbers are slots, not the
     * process's, so the call is refused ({@code EINVAL}). Conservative: by number, whatever the
     * slot holds — a file {@code dup2}ed onto 1 could be sent as its slot's kernel descriptor, but
     * data is not rewritten as descriptor words are.
     */
    static boolean passesStandardDescriptor(long nr, Part[] parts) {
        if (nr != SENDMSG || parts[1] == null) {
            return false;
        }
        Part msg = parts[1];
        for (int k = 0; k < msg.kids.length; k++) {
            if (msg.kidAt[k] == Part.MSG_CONTROL && rightsNameStandard(msg.kids[k].data)) {
                return true;
            }
        }
        return false;
    }

    /** {@link #passesStandardDescriptor} of one control buffer, walked as the kernel walks it. */
    static boolean rightsNameStandard(byte[] control) {
        // struct cmsghdr { size_t len; int level; int type; } then the data; the next is 8-aligned.
        java.nio.ByteBuffer c = java.nio.ByteBuffer.wrap(control).order(java.nio.ByteOrder.nativeOrder());
        for (int at = 0; at + CMSGHDR <= control.length;) {
            long len = c.getLong(at);
            if (len < CMSGHDR || len > control.length - at) {
                return false; // the kernel refuses the whole message
            }
            if (c.getInt(at + 8) == SOL_SOCKET && c.getInt(at + 12) == SCM_RIGHTS) {
                for (int f = at + CMSGHDR; f + 4 <= at + len; f += 4) {
                    if (standard(c.getInt(f))) {
                        return true;
                    }
                }
            }
            at += (int) ((len + 7) & ~7L);
        }
        return false;
    }

    /**
     * Answers a routed call: {@code a} are its words as the program passed them, {@code parts} the
     * marshalled buffers by argument (an out buffer is filled here and copied back by the
     * executor).
     */
    Executor.Raw emulate(long nr, long[] a, Part[] parts, SchedulerCore sched) {
        int fd = (int) a[0];
        if (nr == DUP2 || nr == DUP3) {
            // dup3 with equal descriptors is EINVAL (dup2's is a no-op).
            return nr == DUP3 && a[0] == a[1] ? err(EINVAL) : dupOnto(a[0], a[1]);
        }
        if (nr == CLOSE && standard(fd)) {
            int old;
            synchronized (slotLock) {
                old = slots[fd];
                slots[fd] = CLOSED;
            }
            if (old >= 0) {
                return Executor.invoke(CLOSE, new long[] {old, 0, 0, 0, 0, 0});
            }
            return old == CLOSED ? err(EBADF) : ok(0);
        }
        if (!standard(fd) || slot(fd) != STREAM) {
            // A call whose stream word is not a1 (sendfile's, splice's or copy_file_range's
            // other descriptor; a dirfd elsewhere): not modelled.
            return err(EINVAL);
        }
        byte[] buf = parts.length > 1 && parts[1] != null ? parts[1].data : null;
        if (nr == READ || nr == WRITE || nr == FSTAT) {
            if (fd == 0 ? nr == WRITE : nr == READ) {
                return err(EBADF); // the read end of a pipe is not written, nor the write end read
            }
            if (buf == null) {
                // A nil buffer: the kernel's EFAULT, except for a transfer of nothing.
                return nr != FSTAT && a[2] == 0 ? ok(0) : err(EFAULT);
            }
        }
        if (nr == READ) {
            return read(buf, (int) a[2], sched);
        }
        if (nr == WRITE) {
            return write(fd, buf, (int) a[2]);
        }
        if (nr == FSTAT) {
            java.util.Arrays.fill(buf, (byte) 0);
            java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(buf).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            b.putInt(STAT_MODE, S_IFIFO_0600);
            b.putLong(STAT_BLKSIZE, 4096);
            return ok(0);
        }
        if (nr == LSEEK || nr == PREAD64 || nr == PWRITE64) {
            return err(ESPIPE);
        }
        if (nr == FCNTL) {
            return fcntl(fd, a[1], a[2]);
        }
        if (nr == IOCTL) {
            return err(ENOTTY); // what a pipe answers a terminal request
        }
        return err(EINVAL);
    }

    /** {@code fcntl} on a stream slot (the runtime's own {@code fcntl} too). */
    Executor.Raw fcntl(int fd, long cmd, long arg) {
        if (cmd == F_GETFD || cmd == F_SETFD) {
            return ok(0);
        }
        if (cmd == F_GETFL) {
            return ok(fd == 0 ? 0 : 1); // O_RDONLY, O_WRONLY: the ends of a pipe
        }
        if (cmd == F_SETFL) {
            // Non-blocking mode would need the poller, which a stream does not have.
            return (arg & O_NONBLOCK) != 0 ? err(EINVAL) : ok(0);
        }
        return err(EINVAL);
    }

    /**
     * The runtime's own {@code fcntl(fd, cmd, arg)} (no role table): {@code null} when the call
     * runs natively on {@code w[0]} (rewritten for a kernel slot), else the answer.
     */
    Executor.Raw fcntlRoute(long[] w) {
        w[0] = (int) w[0];
        if (!standard(w[0])) {
            return null;
        }
        int s = slot(w[0]);
        if (s == CLOSED) {
            return err(EBADF);
        }
        if (s == STREAM) {
            return fcntl((int) w[0], w[1], w[2]);
        }
        w[0] = s;
        return null;
    }

    /**
     * Whether the poller may register {@code fd} (rewritten in {@code w[0]} for a kernel slot):
     * a stream or closed slot is not pollable — {@code EPERM}, as for a regular file.
     */
    long pollRoute(long[] w) {
        w[0] = (int) w[0];
        if (!standard(w[0])) {
            return 0;
        }
        int s = slot(w[0]);
        if (s < 0) {
            return s == CLOSED ? EBADF : EPERM;
        }
        w[0] = s;
        return 0;
    }

    /** {@code dup2(from, to)} where {@code to} is a standard descriptor (or {@code from} a stream). */
    private Executor.Raw dupOnto(long from, long to) {
        long src = from;
        if (standard(from)) {
            int s = slot(from);
            if (s == CLOSED) {
                return err(EBADF);
            }
            if (s == STREAM) {
                // A stream has no kernel description to share (BUG-0310); dup2(1, 1) is a no-op.
                return from == to ? ok(to) : err(EINVAL);
            }
            src = s;
        }
        if (!standard(to)) {
            return err(EINVAL); // only a stream source gets here: not modelled
        }
        Executor.Raw copy = Executor.invoke(FCNTL, new long[] {src, F_DUPFD_CLOEXEC, 3, 0, 0, 0});
        if (copy.errno() != 0) {
            return copy;
        }
        int old;
        synchronized (slotLock) {
            old = slots[(int) to];
            slots[(int) to] = (int) copy.r1();
        }
        if (old >= 0) {
            Executor.invoke(CLOSE, new long[] {old, 0, 0, 0, 0, 0});
        }
        return ok(to);
    }

    private Executor.Raw write(int fd, byte[] b, int n) {
        if (n < 0 || n > b.length) {
            return err(EINVAL);
        }
        // Children's output already in their pipes first, on both streams (one lock at a time):
        // a line a child wrote to stderr before exiting precedes the parent's next stdout line
        // when the embedder passes one stream for both. (Across the two pipes the order of a
        // child's own writes is unknowable; stdout's are taken first.)
        drain();
        synchronized (outLocks[fd]) {
            drainLocked(fd);
            try {
                emit(fd, b, n);
            } catch (IOException e) {
                return err(EIO);
            }
        }
        return ok(n);
    }

    private Executor.Raw read(byte[] b, int n, SchedulerCore sched) {
        if (n < 0 || n > b.length) {
            return err(EINVAL);
        }
        if (n == 0) {
            return ok(0);
        }
        Executor.Raw now = input.held(b, n, () -> ended, null);
        if (now != null) {
            return now;
        }
        if (sched != null && sched.onGoroutine()) {
            return BlockingCall.runTask(sched, () -> input.take(b, n, () -> ended));
        }
        try {
            return input.take(b, n, () -> ended);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return err(EINTR);
        }
    }

    /**
     * The parent's descriptor that becomes a child's descriptor when a spawn request maps
     * {@code fd} into it: {@code fd} itself (not standard), a kernel slot's copy, or for a
     * stream slot one end of a new pipe whose other end a {@link Pump} in {@code pending} will
     * serve ({@code closeAfter} gets the child's end, which the parent closes once the child has
     * it; the caller then {@link #startPumps starts} or {@link #dropPumps drops} the pumps). -1
     * with errno in {@code errno[0]} when the slot is closed or the pipe cannot be made.
     */
    long childFile(long word, List<Long> closeAfter, List<Pump> pending, long[] errno) {
        long fd = (int) word;
        if (!standard(fd)) {
            return fd;
        }
        int s = slot(fd);
        if (s >= 0) {
            return s;
        }
        if (s == CLOSED) {
            errno[0] = EBADF;
            return -1;
        }
        int[] p = Pump.pipe(0);
        if (p == null) {
            errno[0] = EINVAL;
            return -1;
        }
        // fd 0: the child reads p[0], the pump writes the context's input into p[1].
        int child = fd == 0 ? p[0] : p[1];
        int parent = fd == 0 ? p[1] : p[0];
        closeAfter.add((long) child);
        // The pump's end never blocks it (and is set so before any writer can drain it): it waits
        // in poll(2), where the child's exit and the run's end reach it. The child's end is a
        // description of its own and stays blocking.
        Executor.invoke(FCNTL, new long[] {parent, F_SETFL, O_NONBLOCK, 0, 0, 0});
        pending.add(new Pump(this, (int) fd, parent));
        return child;
    }

    /** The child exists: its pumps start (output pumps are drained by every write from now on). */
    void startPumps(List<Pump> pending) {
        for (Pump p : pending) {
            if (p.fd != 0) {
                synchronized (outLocks[p.fd]) {
                    pumps.get(p.fd).add(p);
                }
            } else {
                synchronized (slotLock) {
                    feeders.removeIf(f -> f.done.getCount() == 0);
                    feeders.add(p);
                }
            }
            input.pool.execute(p);
        }
    }

    /** No child was made: the pumps' pipe ends are closed unused. */
    static void dropPumps(List<Pump> pending) {
        for (Pump p : pending) {
            p.close();
        }
    }

    /** Writes what the children's pipes of {@code fd} hold now (non-blocking). */
    private void drainLocked(int fd) {
        List<Pump> ps = pumps.get(fd);
        for (int i = ps.size() - 1; i >= 0; i--) {
            if (ps.get(i).drainLocked()) {
                ps.remove(i);
            }
        }
    }

    /** {@link #end} on a thread of the syscall pool: for a thread that must not wait (a carrier). */
    public void endSoon() {
        input.pool.execute(() -> {
            try {
                end();
            } catch (IllegalStateException e) {
                // A graalgo bug (end's late pump): loud on the context's err, as nobody waits here.
                try {
                    writeRuntime((e.getMessage() + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                } catch (IOException ignored) {
                    // The err stream failed too: nothing is left to report to.
                }
            }
        });
    }

    /**
     * The run ended: every child's output already in its pipe reaches the stream, nothing read
     * later does (the embedder's stream is not the program's any more), and the pumps that feed
     * children take no more input and end — before this returns, so what they took and gave back
     * is the input's again before the next run reads it.
     */
    public void end() {
        // Both locks, so no pump write lands after the drains (the only place that nests them).
        synchronized (outLocks[1]) {
            synchronized (outLocks[2]) {
                drainLocked(1);
                drainLocked(2);
                ended = true;
            }
        }
        input.wake();
        List<Pump> feeding;
        synchronized (slotLock) {
            // Not cleared: every caller (the eval's end, a close's, endSoon's) waits for them all.
            feeders.removeIf(f -> f.done.getCount() == 0);
            feeding = List.copyOf(feeders);
        }
        long deadline = System.nanoTime() + FEEDERS_END_MILLIS * 1_000_000L;
        boolean interrupted = false;
        int late = 0;
        for (Pump p : feeding) {
            for (;;) {
                try {
                    // Bounded: woken above, a pump only waits in poll(2) for that wake-up.
                    if (!p.done.await(Math.max(0, deadline - System.nanoTime()), java.util.concurrent.TimeUnit.NANOSECONDS)) {
                        late++;
                    }
                    break;
                } catch (InterruptedException e) {
                    interrupted = true; // the teardown goes on; the interrupt is the caller's
                }
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        if (late > 0) {
            // A graalgo bug: what such a pump gives back could follow the next run's reads.
            throw new IllegalStateException("graalgo: " + late + " child input pump(s) did not end with their run in "
                    + FEEDERS_END_MILLIS + " ms");
        }
    }

    private static Executor.Raw ok(long r) {
        return new Executor.Raw(r, 0);
    }

    private static Executor.Raw err(long errno) {
        return new Executor.Raw(-1, errno);
    }

    /**
     * Copies between a child's pipe and a context stream on a daemon thread of the syscall pool.
     * Output: waits for data (poll, unlocked), then under the stream's lock reads what is there
     * (the read end is non-blocking) and writes it; it ends at EOF. Input: moves the context's
     * input into the pipe as the pipe has room, so up to a pipe's capacity ahead of the child's
     * reads; it ends when the input does, when the child closes its end and when the run ends.
     */
    static final class Pump implements Runnable {
        private static final long PIPE2 = 293, POLL = 7;
        private static final int O_CLOEXEC = 02000000;
        private static final short POLLERR = 0x8;
        private static final int CHUNK = ContextInput.CHUNK;
        /**
         * The most one drain copies: the largest pipe an unprivileged child can make
         * ({@code pipe-max-size}), so all that an exited child left, while a child that is still
         * writing cannot keep the drainer.
         */
        private static final int DRAIN_MAX = 1 << 20;

        private final Stdio stdio;
        final int fd;
        private final int pipe;
        /** Output: the pipe reached EOF; guarded by the stream's lock. */
        private boolean eof;
        /** Counted down when the pump is over and its pipe end closed. */
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        /** The pipe end is closed (by the pump's own thread only). */
        private boolean closed;

        Pump(Stdio stdio, int fd, int pipe) {
            this.stdio = stdio;
            this.fd = fd;
            this.pipe = pipe;
        }

        /** {@code pipe2(flags | O_CLOEXEC)}: {read, write}, or null. */
        static int[] pipe(long flags) {
            try (Arena a = Arena.ofConfined()) {
                MemorySegment fds = a.allocate(8, 4);
                Executor.Raw r = Executor.invoke(PIPE2, new long[] {fds.address(), flags | O_CLOEXEC, 0, 0, 0, 0});
                if (r.errno() != 0) {
                    return null;
                }
                return new int[] {fds.get(ValueLayout.JAVA_INT, 0), fds.get(ValueLayout.JAVA_INT, 4)};
            }
        }

        @Override
        public void run() {
            if (fd == 0) {
                try {
                    feed();
                } finally {
                    close();
                    done.countDown();
                }
                return;
            }
            for (;;) {
                awaitReadable();
                synchronized (stdio.outLocks[fd]) {
                    if (drainLocked()) {
                        stdio.pumps.get(fd).remove(this);
                        // Only this thread closes the pipe end: a writer's drain that met EOF
                        // leaves it open, so the number cannot be reused under this poll.
                        close();
                        done.countDown();
                        return;
                    }
                }
            }
        }

        /**
         * Copies the pipe's bytes now, up to {@link #DRAIN_MAX}, to the stream; true at EOF (or a
         * read error).
         */
        boolean drainLocked() {
            if (eof) {
                return true;
            }
            try (Arena a = Arena.ofConfined()) {
                MemorySegment buf = a.allocate(CHUNK);
                byte[] b = new byte[CHUNK];
                long copied = 0;
                while (copied < DRAIN_MAX) {
                    Executor.Raw r = Executor.invoke(READ, new long[] {pipe, buf.address(), CHUNK, 0, 0, 0});
                    if (r.errno() == EINTR) {
                        continue;
                    }
                    if (r.errno() == EAGAIN) {
                        return false;
                    }
                    if (r.errno() != 0 || r.r1() == 0) {
                        eof = true;
                        return true;
                    }
                    copied += r.r1();
                    if (!stdio.ended) {
                        MemorySegment.copy(buf, ValueLayout.JAVA_BYTE, 0, b, 0, (int) r.r1());
                        try {
                            stdio.emit(fd, b, (int) r.r1());
                        } catch (IOException e) {
                            // The embedder's stream failed: the child's output has nowhere to go.
                        }
                    }
                }
                return false;
            }
        }

        private void awaitReadable() {
            try (Arena a = Arena.ofConfined()) {
                MemorySegment p = a.allocate(8, 4);
                p.set(ValueLayout.JAVA_INT, 0, pipe);
                p.set(ValueLayout.JAVA_SHORT, 4, Executor.POLLIN);
                Executor.invoke(POLL, new long[] {p.address(), 1, -1, 0, 0, 0});
            }
        }

        /** The input direction (see the class); its caller closes the pipe end. */
        private void feed() {
            // The run's end and a read's result wake the poll below through a pipe of their own.
            int[] wake = pipe(O_NONBLOCK);
            if (wake == null) {
                return;
            }
            Runnable waker = () -> signal(wake[1]);
            stdio.input.watch(waker);
            byte[] b = new byte[CHUNK];
            int off = 0;
            int len = 0;
            long[] at = new long[1]; // the input position of b[0]
            try (Arena a = Arena.ofConfined()) {
                MemorySegment buf = a.allocate(CHUNK);
                MemorySegment polled = a.allocate(16, 4); // struct pollfd[2]
                while (!stdio.ended) {
                    if (off == len) {
                        Executor.Raw got = stdio.input.poll(b, CHUNK, () -> stdio.ended, at);
                        if (got != null) {
                            if (got.r1() <= 0) {
                                return; // the input's end (the child's too), a failed read or the run's end
                            }
                            off = 0;
                            len = (int) got.r1();
                            MemorySegment.copy(b, 0, buf, ValueLayout.JAVA_BYTE, 0, len);
                        }
                    }
                    if (off < len) {
                        Executor.Raw r = Executor.invoke(WRITE, new long[] {pipe, buf.address() + off, len - off, 0, 0, 0});
                        if (r.errno() == 0) {
                            off += (int) r.r1();
                            continue;
                        }
                        if (r.errno() == EINTR) {
                            continue;
                        }
                        if (r.errno() != EAGAIN) {
                            return; // EPIPE: the child is gone
                        }
                    }
                    if (!awaitChild(polled, off < len ? Executor.POLLOUT : 0, wake[0])) {
                        return;
                    }
                }
            } finally {
                stdio.input.unwatch(waker);
                stdio.input.giveBack(at[0] + off, b, off, len); // what the child's pipe had no room for
                Executor.invoke(CLOSE, new long[] {wake[0], 0, 0, 0, 0, 0});
                Executor.invoke(CLOSE, new long[] {wake[1], 0, 0, 0, 0, 0});
            }
        }

        /** Waits for {@code events} on the child's pipe or for a wake-up; false once the child closed its end. */
        private boolean awaitChild(MemorySegment p, int events, int wake) {
            p.set(ValueLayout.JAVA_INT, 0, pipe);
            p.set(ValueLayout.JAVA_SHORT, 4, (short) events);
            p.set(ValueLayout.JAVA_SHORT, 6, (short) 0);
            p.set(ValueLayout.JAVA_INT, 8, wake);
            p.set(ValueLayout.JAVA_SHORT, 12, Executor.POLLIN);
            p.set(ValueLayout.JAVA_SHORT, 14, (short) 0);
            Executor.invoke(POLL, new long[] {p.address(), 2, -1, 0, 0, 0});
            if (p.get(ValueLayout.JAVA_SHORT, 14) != 0) {
                try (Arena a = Arena.ofConfined()) {
                    Executor.invoke(READ, new long[] {wake, a.allocate(64).address(), 64, 0, 0, 0});
                }
            }
            return (p.get(ValueLayout.JAVA_SHORT, 6) & POLLERR) == 0;
        }

        /** Makes the wake-up pipe readable (it is non-blocking: when full it already is). */
        private static void signal(int wake) {
            try (Arena a = Arena.ofConfined()) {
                Executor.invoke(WRITE, new long[] {wake, a.allocate(1).address(), 1, 0, 0, 0});
            }
        }

        private void close() {
            if (!closed) {
                closed = true;
                Executor.invoke(CLOSE, new long[] {pipe, 0, 0, 0, 0, 0});
            }
        }
    }
}

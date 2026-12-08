package graalgo.syscall;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * {@link Stdio}, the emulated standard descriptors of a context that supplies the streams
 * (ADR-0025 S1): one test per row of the ADR's emulation table, the slot transitions, the
 * routing of descriptor words, and children's pumps. No Go program: the calls are made as the
 * executor makes them (words and copied buffers).
 */
public final class StdioTest {
    private static void assertTrue(boolean c, String msg) {
        if (!c) {
            throw new AssertionError(msg);
        }
    }

    private static void assertRaw(Executor.Raw r, long r1, long errno, String what) {
        assertTrue(r.r1() == r1 && r.errno() == errno, what + ": got r1=" + r.r1() + " errno=" + r.errno()
                + ", want r1=" + r1 + " errno=" + errno);
    }

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private Stdio stdio(byte[] input) {
        return Stdio.of(new ContextInput(new ByteArrayInputStream(input)), out, err);
    }

    private static Executor.Raw write(Stdio s, int fd, String text) {
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        return call(s, Stdio.WRITE, new long[] {fd, 0, b.length, 0, 0, 0}, 1, b);
    }

    /** A routed call as the executor makes it: route, then emulate (or the routed answer). */
    private static Executor.Raw call(Stdio s, long nr, long[] a, int bufArg, byte[] buf) {
        long[] w = a.clone();
        Entry listed = SyscallTable.get(nr);
        Entry e = listed.variants == null ? listed : listed.pick(a);
        assertTrue(e != null, "no variant of syscall " + nr + " takes these words");
        long routed = s.route(e, a, w);
        if (routed > 0) {
            return new Executor.Raw(-1, routed);
        }
        assertTrue(routed == Stdio.EMULATE, "syscall " + nr + " on " + a[0] + " routed natively to " + w[0]);
        Part[] parts = new Part[e.roles.length];
        if (bufArg >= 0 && buf != null) {
            parts[bufArg] = Part.buffer(null, e, bufArg, PartTest.bytes(buf), 0, buf.length, e.roles[bufArg].out, false);
        }
        Executor.Raw raw = s.emulate(nr, a, parts, null);
        Executor.copyOut(null, e, raw, parts);
        return raw;
    }

    public void testWritesReachTheirStreamsInOrder() {
        Stdio s = stdio(new byte[0]);
        assertRaw(write(s, 1, "out1 "), 5, 0, "write 1");
        assertRaw(write(s, 2, "err1 "), 5, 0, "write 2");
        assertRaw(write(s, 1, "out2"), 4, 0, "write 1 again");
        assertTrue(out.toString(StandardCharsets.UTF_8).equals("out1 out2"), "out: " + out);
        assertTrue(err.toString(StandardCharsets.UTF_8).equals("err1 "), "err: " + err);
        assertRaw(write(s, 0, "x"), -1, Stdio.EBADF, "write to the read end");
        assertRaw(call(s, Stdio.READ, new long[] {1, 0, 4, 0, 0, 0}, 1, new byte[4]), -1, Stdio.EBADF,
                "read from the write end");
        assertRaw(call(s, Stdio.WRITE, new long[] {1, 0, 9, 0, 0, 0}, 1, new byte[4]), -1, Stdio.EINVAL,
                "length beyond the buffer");
    }

    /** Property: any split of the input into reads returns it whole, then EOF (seeded). */
    public void testReadsReturnTheInputThenEof() {
        long seed = Long.getLong("graalgo.test.seed", System.nanoTime());
        Random rnd = new Random(seed);
        for (int round = 0; round < 50; round++) {
            byte[] input = new byte[rnd.nextInt(3000)];
            rnd.nextBytes(input);
            Stdio s = stdio(input);
            ByteArrayOutputStream got = new ByteArrayOutputStream();
            for (int guard = 0; guard <= input.length + 1; guard++) {
                byte[] buf = new byte[1 + rnd.nextInt(700)];
                Executor.Raw r = call(s, Stdio.READ, new long[] {0, 0, buf.length, 0, 0, 0}, 1, buf);
                assertTrue(r.errno() == 0 && r.r1() >= 0 && r.r1() <= buf.length, "read: " + r + " (seed " + seed + ")");
                if (r.r1() == 0) {
                    break;
                }
                got.write(buf, 0, (int) r.r1());
            }
            assertTrue(Arrays.equals(got.toByteArray(), input), "reads lost or changed bytes (seed " + seed + ")");
            assertRaw(call(s, Stdio.READ, new long[] {0, 0, 8, 0, 0, 0}, 1, new byte[8]), 0, 0, "read at EOF");
            assertRaw(call(s, Stdio.READ, new long[] {0, 0, 0, 0, 0, 0}, 1, new byte[0]), 0, 0, "empty read");
        }
    }

    public void testFstatIsAFifo() {
        Stdio s = stdio(new byte[0]);
        byte[] st = new byte[144];
        Arrays.fill(st, (byte) 0x5a);
        assertRaw(call(s, Stdio.FSTAT, new long[] {1, 0, 0, 0, 0, 0}, 1, st), 0, 0, "fstat");
        ByteBuffer b = ByteBuffer.wrap(st).order(ByteOrder.LITTLE_ENDIAN);
        assertTrue(b.getInt(24) == (0010000 | 0600), "st_mode " + Integer.toOctalString(b.getInt(24)));
        assertTrue(b.getLong(56) == 4096, "st_blksize " + b.getLong(56));
        assertTrue(b.getLong(0) == 0 && b.getLong(48) == 0, "the rest is zero");
    }

    public void testSeeksAreEspipe() {
        Stdio s = stdio(new byte[0]);
        assertRaw(call(s, Stdio.LSEEK, new long[] {1, 0, 0, 0, 0, 0}, -1, null), -1, Stdio.ESPIPE, "lseek");
        assertRaw(call(s, Stdio.PREAD64, new long[] {0, 0, 4, 0, 0, 0}, 1, new byte[4]), -1, Stdio.ESPIPE, "pread");
        assertRaw(call(s, Stdio.PWRITE64, new long[] {2, 0, 4, 0, 0, 0}, 1, new byte[4]), -1, Stdio.ESPIPE, "pwrite");
    }

    public void testFcntl() {
        Stdio s = stdio(new byte[0]);
        assertRaw(call(s, Stdio.FCNTL, new long[] {0, 3, 0, 0, 0, 0}, -1, null), 0, 0, "F_GETFL 0");
        assertRaw(call(s, Stdio.FCNTL, new long[] {2, 3, 0, 0, 0, 0}, -1, null), 1, 0, "F_GETFL 2");
        assertRaw(call(s, Stdio.FCNTL, new long[] {1, 1, 0, 0, 0, 0}, -1, null), 0, 0, "F_GETFD");
        assertRaw(call(s, Stdio.FCNTL, new long[] {1, 2, 1, 0, 0, 0}, -1, null), 0, 0, "F_SETFD");
        assertRaw(call(s, Stdio.FCNTL, new long[] {1, 4, 0, 0, 0, 0}, -1, null), 0, 0, "F_SETFL blocking");
        assertRaw(call(s, Stdio.FCNTL, new long[] {1, 4, 04000, 0, 0, 0}, -1, null), -1, Stdio.EINVAL, "F_SETFL O_NONBLOCK");
        assertRaw(call(s, Stdio.FCNTL, new long[] {1, 1030, 3, 0, 0, 0}, -1, null), -1, Stdio.EINVAL, "F_DUPFD_CLOEXEC");
        // The runtime's own fcntl takes the same answers; a descriptor above 2 runs natively.
        long[] w = {1, 3, 0};
        assertRaw(s.fcntlRoute(w), 1, 0, "runtime fcntl F_GETFL");
        long[] other = {7, 3, 0};
        assertTrue(s.fcntlRoute(other) == null && other[0] == 7, "fd 7 is not routed");
    }

    public void testUnmodelledCallsAreEinvalNeverNative() {
        Stdio s = stdio(new byte[0]);
        // fsync, ftruncate, a socket call, a *at dirfd, dup: none reaches the process's descriptor.
        assertRaw(call(s, 74, new long[] {1, 0, 0, 0, 0, 0}, -1, null), -1, Stdio.EINVAL, "fsync");
        assertRaw(call(s, 77, new long[] {1, 0, 0, 0, 0, 0}, -1, null), -1, Stdio.EINVAL, "ftruncate");
        assertRaw(call(s, 50, new long[] {0, 1, 0, 0, 0, 0}, -1, null), -1, Stdio.EINVAL, "listen");
        assertRaw(call(s, 32, new long[] {1, 0, 0, 0, 0, 0}, -1, null), -1, Stdio.EINVAL, "dup");
        assertRaw(call(s, 263, new long[] {2, 0, 0, 0, 0, 0}, -1, null), -1, Stdio.EINVAL, "unlinkat dirfd");
        // A stream as the second descriptor of a transfer.
        assertRaw(call(s, 40, new long[] {9, 1, 0, 4, 0, 0}, -1, null), -1, Stdio.EINVAL, "sendfile from a stream");
        assertRaw(call(s, Stdio.DUP2, new long[] {1, 9, 0, 0, 0, 0}, -1, null), -1, Stdio.EINVAL, "dup2 of a stream");
        assertRaw(call(s, Stdio.DUP2, new long[] {1, 1, 0, 0, 0, 0}, -1, null), 1, 0, "dup2(1, 1)");
        long[] poll = {0};
        assertTrue(s.pollRoute(poll) == Stdio.EPERM, "a stream is not pollable");
        long[] other = {5};
        assertTrue(s.pollRoute(other) == 0 && other[0] == 5, "fd 5 polls natively");
        long[] w = {3, 0, 0, 0, 0, 0};
        assertTrue(s.route(SyscallTable.get(Stdio.WRITE), w.clone(), w) == Stdio.NATIVE && w[0] == 3, "fd 3 is native");
        long[] pid = {1, 0, 0, 0, 0, 0};
        assertTrue(s.route(SyscallTable.get(62), pid.clone(), pid) == Stdio.NATIVE && pid[0] == 1, "kill(1, 0): a pid, not an fd");
    }

    public void testCloseThenEverythingIsEbadf() {
        Stdio s = stdio(new byte[0]);
        assertRaw(call(s, Stdio.CLOSE, new long[] {1, 0, 0, 0, 0, 0}, -1, null), 0, 0, "close");
        long[] w = {1, 0, 3, 0, 0, 0};
        assertTrue(s.route(SyscallTable.get(Stdio.WRITE), w.clone(), w) == Stdio.EBADF, "write after close");
        long[] f = {1, 3, 0};
        assertRaw(s.fcntlRoute(f), -1, Stdio.EBADF, "fcntl after close");
        long[] c = {1, 0, 0, 0, 0, 0};
        assertTrue(s.route(SyscallTable.get(Stdio.CLOSE), c.clone(), c) == Stdio.EBADF, "second close");
        long[] p = {1};
        assertTrue(s.pollRoute(p) == Stdio.EBADF, "poll after close");
        assertTrue(out.size() == 0, "nothing written");
    }

    /** dup2 of a file onto a standard descriptor makes the slot that file, natively. */
    public void testDup2OntoAStandardDescriptor() throws Exception {
        Path file = Files.createTempFile("stdio-", ".txt");
        try {
            int fd = ProcessStdio.open(file.toString(), ProcessStdio.O_WRITE_TRUNC);
            Stdio s = stdio(new byte[0]);
            try {
                assertRaw(call(s, Stdio.DUP2, new long[] {fd, 1, 0, 0, 0, 0}, -1, null), 1, 0, "dup2(file, 1)");
                long[] w = {1, 0, 5, 0, 0, 0};
                assertTrue(s.route(SyscallTable.get(Stdio.WRITE), w.clone(), w) == Stdio.NATIVE && w[0] > 2,
                        "a kernel slot runs natively on its copy: " + w[0]);
                // The copy is the file (FFM stays in src/main: the descriptor is read through /proc).
                Path target = Files.readSymbolicLink(Path.of("/proc/self/fd/" + w[0]));
                assertTrue(Files.isSameFile(target, file), "slot 1 is " + target);
                try (FileOutputStream f = new FileOutputStream("/proc/self/fd/" + w[0], true)) {
                    f.write("hello".getBytes(StandardCharsets.UTF_8));
                }
                long[] poll = {1};
                assertTrue(s.pollRoute(poll) == 0 && poll[0] == w[0], "the poller gets the kernel copy");
                // dup2 onto a kernel slot replaces its copy; close of a kernel slot closes the copy.
                assertRaw(call(s, Stdio.DUP2, new long[] {fd, 1, 0, 0, 0, 0}, -1, null), 1, 0, "dup2 again");
                assertRaw(call(s, Stdio.CLOSE, new long[] {1, 0, 0, 0, 0, 0}, -1, null), 0, 0, "close the kernel slot");
                long[] after = {1, 0, 1, 0, 0, 0};
                assertTrue(s.route(SyscallTable.get(Stdio.WRITE), after.clone(), after) == Stdio.EBADF, "closed");
                // dup2 onto a closed slot reopens it.
                assertRaw(call(s, Stdio.DUP2, new long[] {fd, 1, 0, 0, 0, 0}, -1, null), 1, 0, "dup2 onto closed");
                assertRaw(call(s, Stdio.DUP2, new long[] {1, 2, 0, 0, 0, 0}, -1, null), 2, 0, "dup2(kernel slot, 2)");
                assertRaw(call(s, Stdio.CLOSE, new long[] {1, 0, 0, 0, 0, 0}, -1, null), 0, 0, "close 1");
                assertRaw(call(s, Stdio.CLOSE, new long[] {2, 0, 0, 0, 0, 0}, -1, null), 0, 0, "close 2");
            } finally {
                ProcessStdio.close(fd);
            }
            assertTrue(Files.readString(file).equals("hello"), "the file got the write: " + Files.readString(file));
            assertTrue(out.size() == 0, "the stream got nothing");
        } finally {
            Files.delete(file);
        }
    }

    /**
     * A child's output pipe: what the child wrote before the parent's next write reaches the
     * stream first; the end of the run drains the rest. A child's stdin pipe gets the input.
     */
    public void testChildPumps() throws Exception {
        Stdio s = stdio("to the child".getBytes(StandardCharsets.UTF_8));
        List<Long> close = new ArrayList<>();
        List<Stdio.Pump> pending = new ArrayList<>();
        long[] errno = new long[1];
        long childOut = s.childFile(1, close, pending, errno);
        long childIn = s.childFile(0, close, pending, errno);
        assertTrue(errno[0] == 0 && childOut > 2 && childIn > 2 && close.size() == 2 && pending.size() == 2,
                "pipes for the child: " + childOut + " " + childIn);
        assertTrue(s.childFile(9, close, pending, errno) == 9, "a non-standard descriptor is itself");
        s.startPumps(pending);
        // The child's ends, opened through /proc (a pipe opens as itself).
        try (FileOutputStream child = new FileOutputStream("/proc/self/fd/" + childOut)) {
            child.write("child line\n".getBytes(StandardCharsets.UTF_8));
        }
        ProcessStdio.close((int) childOut);
        write(s, 1, "parent line\n");
        assertTrue(out.toString(StandardCharsets.UTF_8).equals("child line\nparent line\n"), "order: " + out);
        byte[] got;
        try (FileInputStream child = new FileInputStream("/proc/self/fd/" + childIn)) {
            ProcessStdio.close((int) childIn);
            got = child.readAllBytes();
        }
        assertTrue(new String(got, StandardCharsets.UTF_8).equals("to the child"), "child stdin: " + new String(got));
        s.end();
        long[] closedErr = new long[1];
        assertRaw(call(s, Stdio.CLOSE, new long[] {2, 0, 0, 0, 0, 0}, -1, null), 0, 0, "close 2");
        assertTrue(s.childFile(2, new ArrayList<>(), new ArrayList<>(), closedErr) == -1 && closedErr[0] == Stdio.EBADF,
                "a closed slot cannot be given to a child");
    }

    /** An input a test feeds: a read blocks until {@link #supply}, and {@link #reads} counts the reads. */
    private static final class Fed extends java.io.InputStream {
        private final java.util.concurrent.LinkedBlockingQueue<byte[]> chunks = new java.util.concurrent.LinkedBlockingQueue<>();
        final java.util.concurrent.atomic.AtomicInteger reads = new java.util.concurrent.atomic.AtomicInteger();

        void supply(String s) {
            chunks.add(s.getBytes(StandardCharsets.UTF_8));
        }

        @Override
        public int read() {
            throw new AssertionError("the input is read in blocks");
        }

        @Override
        public int read(byte[] b, int off, int len) throws java.io.IOException {
            reads.incrementAndGet();
            byte[] c;
            try {
                c = chunks.take();
            } catch (InterruptedException e) {
                throw new java.io.InterruptedIOException();
            }
            assertTrue(c.length <= len, "a test chunk larger than the read");
            System.arraycopy(c, 0, b, off, c.length);
            return c.length;
        }
    }

    /** A child's stdin pipe from {@code s}: its read end, and the started pump in {@code pending}. */
    private static long childStdin(Stdio s, List<Stdio.Pump> pending) {
        long[] errno = new long[1];
        long end = s.childFile(0, new ArrayList<>(), pending, errno);
        assertTrue(errno[0] == 0 && end > 2, "a pipe for the child's stdin: " + errno[0]);
        s.startPumps(pending);
        return end;
    }

    private static void awaitOver(Stdio.Pump p, String what) throws InterruptedException {
        assertTrue(p.done.await(20, java.util.concurrent.TimeUnit.SECONDS), what);
    }

    /**
     * A child that exits without reading ends its pump although the context's input has nothing
     * to give, and what the input returns afterwards is still the program's.
     */
    public void testAPumpEndsWithItsChild() throws Exception {
        Fed in = new Fed();
        Stdio s = Stdio.of(new ContextInput(in), out, err);
        for (int child = 0; child < 3; child++) {
            List<Stdio.Pump> pending = new ArrayList<>();
            ProcessStdio.close((int) childStdin(s, pending));
            awaitOver(pending.get(0), "the pump of a child that is gone still waits for the context's input");
        }
        in.supply("kept");
        byte[] b = new byte[16];
        assertRaw(call(s, Stdio.READ, new long[] {0, 0, 16, 0, 0, 0}, 1, b), 4, 0, "the program's read");
        assertTrue(new String(b, 0, 4, StandardCharsets.UTF_8).equals("kept"), "read " + new String(b));
        assertTrue(in.reads.get() == 1, "one read of the stream at a time, on demand: " + in.reads.get());
        s.end();
    }

    /** The run's end retires a pump whose child lives on, and nothing reads the input afterwards. */
    public void testTheEndOfTheRunEndsItsPumps() throws Exception {
        Fed in = new Fed();
        Stdio s = Stdio.of(new ContextInput(in), out, err);
        List<Stdio.Pump> idle = new ArrayList<>();
        long idleEnd = childStdin(s, idle);
        List<Stdio.Pump> full = new ArrayList<>();
        Fed more = new Fed();
        Stdio t = Stdio.of(new ContextInput(more), out, err);
        for (int i = 0; i < 64; i++) {
            more.supply("x".repeat(4096)); // more than a pipe holds: the pump waits for room
        }
        long fullEnd = childStdin(t, full);
        s.end();
        t.end();
        awaitOver(idle.get(0), "a pump waiting for input outlives its run");
        awaitOver(full.get(0), "a pump waiting for its child to read outlives its run");
        int after = in.reads.get();
        assertTrue(after <= 1, "reads of the input: " + after);
        ProcessStdio.close((int) idleEnd);
        ProcessStdio.close((int) fullEnd);
    }

    /**
     * What a stdin pump took and its child's pipe had no room for is still the program's when the
     * child exits; and when the run ends (the child lives on), it is the next run's — the end
     * returns once its input pumps are over, so before that run reads.
     */
    public void testAPumpGivesBackWhatItsChildHasNoRoomFor() throws Exception {
        for (boolean runEnds : new boolean[] {false, true}) {
            pumpGivesBack(runEnds);
        }
    }

    private void pumpGivesBack(boolean runEnds) throws Exception {
        long setPipeSize = 1031;
        long fionread = 0x541B;
        long seed = Long.getLong("graalgo.test.seed", System.nanoTime());
        byte[] input = new byte[3 * ContextInput.CHUNK];
        new java.util.Random(seed).nextBytes(input);
        ContextInput shared = new ContextInput(new ByteArrayInputStream(input));
        Stdio s = Stdio.of(shared, out, err);
        List<Stdio.Pump> pending = new ArrayList<>();
        long end = s.childFile(0, new ArrayList<>(), pending, new long[1]);
        long room = Executor.invoke(Stdio.FCNTL, new long[] {end, setPipeSize, 4096, 0, 0, 0}).r1();
        assertTrue(room > 0 && room < ContextInput.CHUNK, "a pipe smaller than one chunk: " + room);
        s.startPumps(pending);
        try (java.lang.foreign.Arena a = java.lang.foreign.Arena.ofConfined()) {
            java.lang.foreign.MemorySegment held = a.allocate(4, 4);
            long deadline = System.nanoTime() + 20_000_000_000L;
            while (held.get(java.lang.foreign.ValueLayout.JAVA_INT, 0) < room) {
                assertTrue(System.nanoTime() < deadline, "the pump did not fill the pipe");
                Thread.onSpinWait();
                Executor.invoke(Stdio.IOCTL, new long[] {end, fionread, held.address(), 0, 0, 0});
            }
        }
        Stdio reader = s;
        if (runEnds) {
            s.end(); // the child lives on, unread
            assertTrue(pending.get(0).done.getCount() == 0, "the run's end returned before its input pump ended");
            reader = Stdio.of(shared, out, err);
        } else {
            ProcessStdio.close((int) end); // the child exits having read nothing
            awaitOver(pending.get(0), "the pump of a child that is gone");
        }
        java.io.ByteArrayOutputStream rest = new java.io.ByteArrayOutputStream();
        byte[] b = new byte[ContextInput.CHUNK];
        for (;;) {
            Executor.Raw r = call(reader, Stdio.READ, new long[] {0, 0, b.length, 0, 0, 0}, 1, b);
            assertTrue(r.errno() == 0, "read: " + r);
            if (r.r1() == 0) {
                break;
            }
            rest.write(b, 0, (int) r.r1());
        }
        assertTrue(java.util.Arrays.equals(rest.toByteArray(), java.util.Arrays.copyOfRange(input, (int) room, input.length)),
                "all but what is in the pipe, in order (run ends " + runEnds + "): " + rest.size() + " of "
                        + (input.length - room) + " bytes (seed " + seed + ")");
        reader.end();
        if (runEnds) {
            ProcessStdio.close((int) end);
        }
    }

    /**
     * A read the pool has not started when its run ends takes nothing from the embedder, and a
     * reader of a later run that waited on it asks on its own behalf.
     */
    public void testAQueuedReadOfAnEndedRunNeverReachesTheStream() throws Exception {
        Fed in = new Fed();
        in.supply("embedder's");
        List<Runnable> queued = new ArrayList<>();
        ContextInput input = new ContextInput(in, queued::add);
        java.util.concurrent.atomic.AtomicBoolean over = new java.util.concurrent.atomic.AtomicBoolean();
        assertTrue(input.poll(new byte[16], 16, over::get, null) == null && queued.size() == 1, "one read is queued");
        over.set(true);
        queued.remove(0).run();
        assertTrue(in.reads.get() == 0, "the ended run's read reached the stream");

        over.set(false);
        assertTrue(input.poll(new byte[16], 16, over::get, null) == null && queued.size() == 1, "the next run's read");
        byte[] b = new byte[16];
        Executor.Raw[] got = new Executor.Raw[1];
        Thread later = new Thread(() -> {
            try {
                got[0] = input.take(b, 16, () -> false);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        later.setDaemon(true);
        later.start();
        while (later.getState() != Thread.State.WAITING && later.isAlive()) {
            Thread.onSpinWait();
        }
        over.set(true);
        queued.remove(0).run();
        later.join(20_000);
        assertTrue(!later.isAlive(), "the later reader was never woken");
        assertRaw(got[0], 10, 0, "the later reader's read");
        assertTrue(in.reads.get() == 1, "only the later reader read the stream: " + in.reads.get());
    }

    /** Writes {@code n} bytes to the kernel descriptor {@code fd} (a child's end of a pipe). */
    private static void childWrites(long fd, byte[] bytes) {
        try (java.lang.foreign.Arena a = java.lang.foreign.Arena.ofConfined()) {
            java.lang.foreign.MemorySegment m = a.allocateFrom(java.lang.foreign.ValueLayout.JAVA_BYTE, bytes);
            Executor.Raw r = Executor.invoke(Stdio.WRITE, new long[] {fd, m.address(), bytes.length, 0, 0, 0});
            assertRaw(r, bytes.length, 0, "the child's write");
        }
    }

    /** What a child's pipes still hold when the run ends reaches both streams. */
    public void testTheEndOfTheRunDrainsBothStreams() throws Exception {
        List<Runnable> queued = new ArrayList<>();
        Stdio s = Stdio.of(new ContextInput(new Fed(), queued::add), out, err);
        List<Long> ends = new ArrayList<>();
        List<Stdio.Pump> pending = new ArrayList<>();
        long[] errno = new long[1];
        s.childFile(1, ends, pending, errno);
        s.childFile(2, ends, pending, errno);
        s.startPumps(pending); // queued, not run: only the end of the run can copy
        childWrites(ends.get(0), "left on out".getBytes(StandardCharsets.UTF_8));
        childWrites(ends.get(1), "left on err".getBytes(StandardCharsets.UTF_8));
        s.end();
        assertTrue(out.toString(StandardCharsets.UTF_8).equals("left on out"), "stdout at the end: " + out);
        assertTrue(err.toString(StandardCharsets.UTF_8).equals("left on err"), "stderr at the end: " + err);
        for (long end : ends) {
            ProcessStdio.close((int) end);
        }
        queued.forEach(Runnable::run); // end of file: each pump closes its end
    }

    /** A child that writes as fast as it is drained does not keep its parent in the drain. */
    public void testADrainTakesNoMoreThanAPipeHolds() throws Exception {
        byte[] block = new byte[4096];
        long[] end = {-1};
        int[] writes = new int[1];
        int enough = 4 * (1 << 20) / block.length;
        java.io.OutputStream refilled = new java.io.OutputStream() {
            @Override
            public void write(int b) {
                throw new AssertionError("pumps write in blocks");
            }

            @Override
            public void write(byte[] b, int off, int len) {
                if (++writes[0] < enough) {
                    childWrites(end[0], block);
                }
            }
        };
        List<Runnable> queued = new ArrayList<>();
        Stdio s = Stdio.of(new ContextInput(new Fed(), queued::add), refilled, err);
        List<Long> ends = new ArrayList<>();
        List<Stdio.Pump> pending = new ArrayList<>();
        s.childFile(1, ends, pending, new long[1]);
        s.startPumps(pending);
        end[0] = ends.get(0);
        childWrites(end[0], block);
        s.drain();
        assertTrue(writes[0] < enough, "the drain followed the child's writes: " + writes[0]);
        s.end();
        ProcessStdio.close((int) end[0]);
        queued.forEach(Runnable::run);
    }

    /** The kernel reads a descriptor as an int: high bits never reach the process's own 0–2. */
    public void testDescriptorWordsAreThirtyTwoBits() {
        Stdio s = stdio(new byte[0]);
        assertRaw(write(s, 1, "x"), 1, 0, "write 1");
        byte[] b = "high".getBytes(StandardCharsets.UTF_8);
        assertRaw(call(s, Stdio.WRITE, new long[] {0x1_0000_0001L, 0, b.length, 0, 0, 0}, 1, b), 4, 0,
                "0x1_0000_0001 is descriptor 1");
        assertTrue(out.toString(StandardCharsets.UTF_8).equals("xhigh"), "out: " + out);
        long[] f = {0x2_0000_0000L, 3, 0};
        assertRaw(s.fcntlRoute(f), 0, 0, "fcntl of 0x2_0000_0000 is descriptor 0's");
        long[] p = {0xFFFF_FFFF_0000_0002L};
        assertTrue(s.pollRoute(p) == Stdio.EPERM, "poll of a high-bit 2 is descriptor 2's");
        long[] errno = new long[1];
        List<Long> close = new ArrayList<>();
        List<Stdio.Pump> pending = new ArrayList<>();
        assertTrue(s.childFile(0x7_0000_0001L, close, pending, errno) > 2 && pending.size() == 1,
                "a child's high-bit 1 gets a pipe, not the process's descriptor");
        Stdio.dropPumps(pending);
        for (long fd : close) {
            Executor.values(Stdio.CLOSE, fd, 0, 0);
        }
    }

    public void testNilBuffers() {
        Stdio s = stdio("in".getBytes(StandardCharsets.UTF_8));
        assertRaw(call(s, Stdio.WRITE, new long[] {1, 0, 3, 0, 0, 0}, -1, null), -1, Stdio.EFAULT, "write(1, nil, 3)");
        assertRaw(call(s, Stdio.WRITE, new long[] {1, 0, 0, 0, 0, 0}, -1, null), 0, 0, "write(1, nil, 0)");
        assertRaw(call(s, Stdio.READ, new long[] {0, 0, 3, 0, 0, 0}, -1, null), -1, Stdio.EFAULT, "read(0, nil, 3)");
        assertRaw(call(s, Stdio.FSTAT, new long[] {2, 0, 0, 0, 0, 0}, -1, null), -1, Stdio.EFAULT, "fstat(2, nil)");
        assertRaw(call(s, Stdio.DUP3, new long[] {1, 1, 0, 0, 0, 0}, -1, null), -1, Stdio.EINVAL, "dup3(1, 1)");
    }

    /**
     * One stream for out and err: writes to 1, 2 and the runtime's reports from three threads
     * never run inside each other (the stream below fails if they do), and none is lost.
     */
    public void testOneStreamForBothIsOneLock() throws Exception {
        java.util.concurrent.atomic.AtomicInteger inside = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicInteger bytes = new java.util.concurrent.atomic.AtomicInteger();
        java.io.OutputStream exclusive = new java.io.OutputStream() {
            @Override
            public void write(int b) {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) {
                if (inside.incrementAndGet() != 1) {
                    throw new AssertionError("two writes at once on one stream");
                }
                Thread.onSpinWait();
                bytes.addAndGet(len);
                inside.decrementAndGet();
            }
        };
        Stdio s = Stdio.of(new ContextInput(new ByteArrayInputStream(new byte[0])), exclusive, exclusive);
        int n = 2000;
        List<Throwable> failures = java.util.Collections.synchronizedList(new ArrayList<>());
        List<Thread> threads = new ArrayList<>();
        for (int t = 0; t < 3; t++) {
            int which = t;
            threads.add(new Thread(() -> {
                try {
                    for (int i = 0; i < n; i++) {
                        if (which == 2) {
                            s.writeRuntime(new byte[] {'r'});
                        } else {
                            write(s, 1 + which, "w");
                        }
                    }
                } catch (Throwable x) {
                    failures.add(x);
                }
            }));
        }
        threads.forEach(Thread::start);
        for (Thread t : threads) {
            t.join();
        }
        assertTrue(failures.isEmpty(), "concurrent writes: " + failures);
        assertTrue(bytes.get() == 3 * n, "bytes: " + bytes.get());
    }

    /**
     * Property: however the stream splits its bytes, whether or not it says they are there, and
     * whatever the program asks for, the reads return the input once, in order, then its end.
     */
    public void testReadsReturnEveryByteOnceInOrder() {
        long seed = Long.getLong("graalgo.test.seed", System.nanoTime());
        Random r = new Random(seed);
        for (int round = 0; round < 20; round++) {
            byte[] input = new byte[r.nextInt(3 * ContextInput.CHUNK)];
            r.nextBytes(input);
            Random split = new Random(r.nextLong());
            java.io.InputStream in = new ByteArrayInputStream(input) {
                @Override
                public synchronized int read(byte[] b, int off, int len) {
                    return super.read(b, off, len == 0 ? 0 : 1 + split.nextInt(len));
                }
            };
            Stdio s = Stdio.of(new ContextInput(in), out, err);
            ByteArrayOutputStream got = new ByteArrayOutputStream();
            for (;;) {
                byte[] b = new byte[1 + r.nextInt(r.nextBoolean() ? 8 : 2 * ContextInput.CHUNK)];
                Executor.Raw raw = call(s, Stdio.READ, new long[] {0, 0, b.length, 0, 0, 0}, 1, b);
                assertTrue(raw.errno() == 0, "read failed: " + raw.errno() + " (seed " + seed + ")");
                if (raw.r1() == 0) {
                    break;
                }
                got.write(b, 0, (int) raw.r1());
            }
            assertTrue(Arrays.equals(got.toByteArray(), input),
                    "round " + round + " (seed " + seed + "): " + got.size() + " bytes of " + input.length);
        }
    }

    /** A stream that fails is {@code EIO} to the reader. */
    public void testAFailingStreamIsEio() {
        java.io.InputStream in = new java.io.InputStream() {
            @Override
            public int read() {
                throw new IllegalStateException("broken");
            }
        };
        Stdio s = Stdio.of(new ContextInput(in), out, err);
        for (int i = 0; i < 2; i++) {
            assertRaw(call(s, Stdio.READ, new long[] {0, 0, 4, 0, 0, 0}, 1, new byte[4]), -1, Stdio.EIO,
                    "read of a failing stream");
        }
    }

    /**
     * An output stream that throws an unchecked exception (a refusal it let through) failed as one
     * that throws an {@code IOException}: the write is {@code EIO}, the runtime's report is lost,
     * and a child's output pump drains on — dropping the output — so a child that writes more than
     * a pipe holds is never stuck, and the run's end throws nothing.
     */
    public void testAThrowingOutputStreamIsAFailedStream() throws Exception {
        java.io.OutputStream refusing = new java.io.OutputStream() {
            @Override
            public void write(int b) {
                throw new IllegalStateException("refused");
            }

            @Override
            public void flush() {
                throw new IllegalStateException("refused");
            }
        };
        Stdio s = Stdio.of(new ContextInput(new Fed()), refusing, err);
        assertRaw(write(s, 1, "x"), -1, Stdio.EIO, "a write to a throwing stream");
        List<Long> ends = new ArrayList<>();
        List<Stdio.Pump> pending = new ArrayList<>();
        s.childFile(1, ends, pending, new long[1]);
        s.startPumps(pending);
        byte[] more = new byte[4 << 16]; // four times what a pipe holds by default
        Thread child = new Thread(() -> childWrites(ends.get(0), more));
        child.setDaemon(true);
        child.start();
        child.join(20_000);
        assertTrue(!child.isAlive(), "the child is stuck on a full pipe: its pump died");
        ProcessStdio.close(ends.get(0).intValue());
        awaitOver(pending.get(0), "the pump of a throwing stream");
        s.end();
        Stdio t = Stdio.of(new ContextInput(new Fed()), out, refusing);
        try {
            t.writeRuntime("report".getBytes(StandardCharsets.UTF_8));
            throw new AssertionError("the runtime's report to a throwing stream did not fail");
        } catch (java.io.IOException expected) {
            // Lost, as a report to a failed descriptor 2.
        }
    }

    /**
     * Property, against a model of the input by position: takes and give-backs of a take's tail,
     * interleaved in any order (pumps that take again from what was given back, and end together),
     * always take the lowest position that is the input's, reporting it, and what is left reads in
     * the input's order (seeded).
     */
    public void testGivenBackInputKeepsTheInputsOrder() {
        long seed = Long.getLong("graalgo.test.seed", System.nanoTime());
        Random rnd = new Random(seed);
        record Take(long at, byte[] b, int n) {}
        for (int round = 0; round < 200; round++) {
            byte[] input = new byte[1 + rnd.nextInt(3 * ContextInput.CHUNK)];
            rnd.nextBytes(input);
            List<Runnable> queued = new ArrayList<>();
            ContextInput in = new ContextInput(new ByteArrayInputStream(input), queued::add);
            // The model: what is the input's again (by position), and where the stream goes on.
            java.util.TreeMap<Long, Byte> back = new java.util.TreeMap<>();
            long stream = 0;
            List<Take> out = new ArrayList<>(); // taken, not yet (partly) given back
            String where = " (seed " + seed + ", round " + round + ")";
            // Takes (as a pump does: with their position) and give-backs of a take's tail, interleaved.
            for (int step = rnd.nextInt(30); step > 0; step--) {
                if (!out.isEmpty() && rnd.nextInt(3) == 0) {
                    Take t = out.remove(rnd.nextInt(out.size()));
                    int from = rnd.nextInt(t.n + 1);
                    in.giveBack(t.at + from, t.b, from, t.n);
                    for (int i = from; i < t.n; i++) {
                        back.put(t.at + i, t.b[i]);
                    }
                    continue;
                }
                byte[] b = new byte[1 + rnd.nextInt(ContextInput.CHUNK)];
                long[] at = {-1};
                Executor.Raw r = in.poll(b, b.length, () -> false, at);
                if (r == null) {
                    queued.remove(0).run(); // the read the poll started
                    r = in.poll(b, b.length, () -> false, at);
                }
                assertTrue(r != null && r.errno() == 0, "take " + r + where);
                int n = (int) r.r1();
                long want = back.isEmpty() ? stream : back.firstKey();
                if (n == 0) {
                    assertTrue(back.isEmpty() && stream == input.length, "end of input with "
                            + back.size() + " given back, at " + stream + where);
                    continue;
                }
                assertTrue(at[0] == want, "take at " + at[0] + ", want " + want + where);
                for (int i = 0; i < n; i++) {
                    Byte m = back.remove(want + i);
                    if (m == null) {
                        // Past what is given back, only the stream's next bytes, in one run.
                        assertTrue(want + i == stream && stream < input.length, "take of " + n + " at " + want
                                + " crosses into position " + (want + i) + " (stream at " + stream + ")" + where);
                        m = input[(int) stream++];
                    }
                    assertTrue(b[i] == m, "byte " + (want + i) + where);
                }
                out.add(new Take(want, b, n));
            }
            for (Take t : out) {
                in.giveBack(t.at, t.b, 0, t.n);
                for (int i = 0; i < t.n; i++) {
                    back.put(t.at + i, t.b[i]);
                }
            }
            java.io.ByteArrayOutputStream want = new java.io.ByteArrayOutputStream();
            back.values().forEach(want::write);
            want.write(input, (int) stream, input.length - (int) stream);
            java.io.ByteArrayOutputStream got = new java.io.ByteArrayOutputStream();
            byte[] b = new byte[1 + rnd.nextInt(ContextInput.CHUNK)];
            for (;;) {
                Executor.Raw r;
                try {
                    r = in.take(b, b.length, () -> false);
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                if (r.r1() == 0) {
                    break;
                }
                got.write(b, 0, (int) r.r1());
            }
            assertTrue(Arrays.equals(got.toByteArray(), want.toByteArray()), got.size() + " bytes, want "
                    + want.size() + where);
        }
    }

    /**
     * {@code poll} never calls the stream on the asker's thread: another context's read may hold
     * the stream's lock for as long as its input is silent ({@code System.in}: even
     * {@code available} blocks then).
     */
    public void testAReadElsewhereNeverStopsAnAsker() throws InterruptedException {
        java.util.concurrent.CountDownLatch reading = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch bytes = new java.util.concurrent.CountDownLatch(1);
        java.io.InputStream shared = new java.io.BufferedInputStream(new java.io.InputStream() {
            @Override
            public int read() {
                reading.countDown();
                try {
                    bytes.await();
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return -1;
            }
        });
        ContextInput first = new ContextInput(shared);
        ContextInput second = new ContextInput(shared);
        assertTrue(first.poll(new byte[4], 4, () -> false, null) == null, "the first read is under way");
        reading.await();
        Thread asker = new Thread(() -> second.poll(new byte[4], 4, () -> false, null));
        asker.setDaemon(true);
        asker.start();
        try {
            asker.join(10_000);
            assertTrue(!asker.isAlive(), "the second asker waits for the first one's read");
        } finally {
            bytes.countDown();
        }
    }

    /**
     * Property: control data is refused exactly when one of its {@code SCM_RIGHTS} messages
     * names 0, 1 or 2, whatever other messages surround it; a message the kernel would refuse
     * ends the walk.
     */
    public void testOnlyPassedStandardDescriptorsAreRefused() {
        long seed = Long.getLong("graalgo.test.seed", System.nanoTime());
        Random r = new Random(seed);
        for (int round = 0; round < 2000; round++) {
            ByteBuffer c = ByteBuffer.allocate(512).order(ByteOrder.nativeOrder());
            boolean standard = false;
            int end = 0;
            for (int m = r.nextInt(4); m > 0; m--) {
                int[] fds = r.ints(r.nextInt(4), 0, r.nextBoolean() ? 6 : 1000).toArray();
                int level = r.nextInt(4) == 0 ? 0 : 1;
                int type = r.nextInt(4) == 0 ? 2 : 1;
                int len = 16 + 4 * fds.length;
                c.putLong(end, len).putInt(end + 8, level).putInt(end + 12, type);
                for (int i = 0; i < fds.length; i++) {
                    c.putInt(end + 16 + 4 * i, fds[i]);
                    standard |= level == 1 && type == 1 && fds[i] < 3;
                }
                end += (len + 7) & ~7;
            }
            if (r.nextBoolean()) {
                c.putLong(end, r.nextBoolean() ? r.nextInt(16) : 1000).putInt(end + 8, 1).putInt(end + 12, 1);
                end += 16; // a message of an impossible length, which the kernel refuses
            }
            byte[] control = Arrays.copyOf(c.array(), end);
            assertTrue(Stdio.rightsNameStandard(control) == standard,
                    "round " + round + " (seed " + seed + "): " + Arrays.toString(control));
        }
    }

    public void testNullStreamsAreRejected() {
        for (Runnable make : new Runnable[] {() -> Stdio.of(null, out, err), () -> new ContextInput(null)}) {
            try {
                make.run();
                throw new AssertionError("a null stream was accepted");
            } catch (IllegalArgumentException e) {
                // expected
            }
        }
    }
}

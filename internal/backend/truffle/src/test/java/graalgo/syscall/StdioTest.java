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
        return Stdio.of(new ByteArrayInputStream(input), out, err);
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
        Stdio s = Stdio.of(new ByteArrayInputStream(new byte[0]), exclusive, exclusive);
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

    public void testNullStreamsAreRejected() {
        try {
            Stdio.of(null, out, err);
        } catch (IllegalArgumentException e) {
            return;
        }
        throw new AssertionError("a null stream was accepted");
    }
}

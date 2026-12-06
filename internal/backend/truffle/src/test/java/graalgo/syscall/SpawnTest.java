package graalgo.syscall;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * Process creation by {@code posix_spawn} (GG-0064): the request encoding the Go side writes
 * (stdlib/fork/runtime/spawn.go), the descriptor-map plan, and real children.
 *
 * <p>verifies: GG-0064 (a child is made without forking the JVM: the request round trip, the
 * descriptor map under every overlap of sources and targets, working directory, environment,
 * session and process group, and the error of a program that cannot run)
 */
public final class SpawnTest {
    private static void assertTrue(boolean c, String msg) {
        if (!c) {
            throw new AssertionError(msg);
        }
    }

    private static final long SYS_WAIT4 = 61;
    private static final int ENOENT = 2;
    private static final int EACCES = 13;

    /** A request as spawn.go encodes it. */
    private static byte[] request(int flags, int pgid, long[] files, String dir, String path, List<String> args,
            List<String> env) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteBuffer head = ByteBuffer.allocate(12 + 8 * files.length).order(ByteOrder.LITTLE_ENDIAN);
        head.putInt(flags).putInt(pgid).putInt(files.length);
        for (long f : files) {
            head.putLong(f);
        }
        out.writeBytes(head.array());
        if ((flags & Spawn.HAS_DIR) != 0) {
            cstr(out, dir);
        }
        cstr(out, path);
        strings(out, args);
        strings(out, env);
        return out.toByteArray();
    }

    private static void cstr(ByteArrayOutputStream out, String s) {
        out.writeBytes(s.getBytes(StandardCharsets.ISO_8859_1));
        out.write(0);
    }

    private static void strings(ByteArrayOutputStream out, List<String> ss) {
        out.writeBytes(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(ss.size()).array());
        for (String s : ss) {
            cstr(out, s);
        }
    }

    public void testDecodeRoundTrip() {
        byte[] req = request(Spawn.HAS_DIR | Spawn.SETPGID, 7, new long[] {5, -1, 2}, "/tmp", "/bin/echo",
                List.of("echo", "a b", ""), List.of("K=V"));
        Spawn.Request r = Spawn.decode(req);
        assertTrue(r.flags() == (Spawn.HAS_DIR | Spawn.SETPGID) && r.pgid() == 7, "flags/pgid");
        assertTrue(java.util.Arrays.equals(r.files(), new long[] {5, -1, 2}), "files");
        assertTrue(new String(r.dir(), StandardCharsets.ISO_8859_1).equals("/tmp"), "dir");
        assertTrue(new String(r.path(), StandardCharsets.ISO_8859_1).equals("/bin/echo"), "path");
        assertTrue(r.args().size() == 3 && r.args().get(2).length == 0, "args keep the empty string");
        assertTrue(r.env().size() == 1, "env");
        Spawn.Request none = Spawn.decode(request(0, 0, new long[0], null, "p", List.of(), List.of()));
        assertTrue(none.dir() == null && none.files().length == 0 && none.args().isEmpty(), "no dir, no files");
    }

    /** A request that is not exactly what the Go side writes is a bug there, never data: it fails loudly. */
    public void testDecodeRejectsMalformed() {
        byte[] good = request(0, 0, new long[] {0}, null, "/bin/true", List.of("true"), List.of());
        for (int cut = 0; cut < good.length; cut++) {
            final int n = cut;
            expectFailure(() -> Spawn.decode(java.util.Arrays.copyOf(good, n)), "truncated at " + n);
        }
        byte[] trailing = java.util.Arrays.copyOf(good, good.length + 1);
        expectFailure(() -> Spawn.decode(trailing), "trailing byte");
        byte[] absurd = good.clone();
        ByteBuffer.wrap(absurd).order(ByteOrder.LITTLE_ENDIAN).putInt(8, 1 << 30); // nfiles
        expectFailure(() -> Spawn.decode(absurd), "absurd file count");
        byte[] negative = good.clone();
        ByteBuffer.wrap(negative).order(ByteOrder.LITTLE_ENDIAN).putInt(8, -1);
        expectFailure(() -> Spawn.decode(negative), "negative file count");
    }

    private static void expectFailure(Runnable r, String what) {
        try {
            r.run();
        } catch (RuntimeException expected) {
            return;
        }
        throw new AssertionError(what + ": accepted");
    }

    /**
     * The plan, replayed on a model of the descriptor table, leaves child descriptor {@code i} a copy of
     * {@code files[i]} (closed for -1) for every shape of overlap between sources and targets
     * (random maps, seed printed on failure).
     */
    public void testPlanBuildsTheRequestedMapForAnyOverlap() {
        long seed = Long.getLong("spawn.seed", System.nanoTime());
        Random rnd = new Random(seed);
        for (int round = 0; round < 20000; round++) {
            int n = rnd.nextInt(9);
            long[] files = new long[n];
            for (int i = 0; i < n; i++) {
                files[i] = rnd.nextInt(12) - 1; // -1 (close) or a parent descriptor 0..10
            }
            String what = "seed " + seed + " files " + java.util.Arrays.toString(files);
            Map<Integer, String> table = new HashMap<>();
            for (int fd = 0; fd <= 10; fd++) {
                table.put(fd, "file" + fd);
            }
            int[] nextTemp = {Math.max(n, 11)};
            List<Spawn.FileAction> actions = Spawn.plan(files, (min, fd) -> {
                int t = nextTemp[0]++;
                assertTrue(t >= min, what + ": a copy below the targets");
                table.put(t, table.get((int) fd)); // the copy is made in the parent, before the actions run
                return t;
            });
            for (Spawn.FileAction a : actions) {
                if (a.close()) {
                    table.remove(a.dst());
                } else {
                    String f = table.get(a.src());
                    assertTrue(f != null, what + ": dup2 from a descriptor that is not open: " + a);
                    table.put(a.dst(), f);
                }
            }
            for (int i = 0; i < n; i++) {
                String want = files[i] < 0 ? null : "file" + files[i];
                assertTrue(java.util.Objects.equals(table.get(i), want), what + ": child fd " + i + " is " + table.get(i)
                        + ", want " + want);
            }
        }
    }

    /** Runs {@code sh -c script} and returns what it wrote to the file named by the {@code OUT} variable. */
    private static String runScript(int flags, int pgid, String dir, String script, Path out, List<String> env)
            throws Exception {
        List<String> args = List.of("sh", "-c", script);
        List<String> full = new ArrayList<>(env);
        full.add("OUT=" + out);
        byte[] req = request(flags | (dir != null ? Spawn.HAS_DIR : 0), pgid, new long[0], dir, "/bin/sh", args, full);
        long[] r = Spawn.spawn(req, null);
        assertTrue(r[1] == 0 && r[0] > 0, "spawn failed, errno " + r[1]);
        Executor.Raw raw = Executor.invoke(SYS_WAIT4, new long[] {r[0], 0, 0, 0, 0, 0});
        assertTrue(raw.r1() == r[0], "wait4 returned " + raw.r1() + " errno " + raw.errno());
        return Files.readString(out);
    }

    public void testChildSeesDirectoryAndEnvironment() throws Exception {
        Path dir = Files.createTempDirectory("spawntest").toRealPath();
        Path out = dir.resolve("out");
        try {
            String got = runScript(0, 0, dir.toString(), "printf '%s|%s|%s' \"$PWD\" \"$FOO\" \"$HOME\" > \"$OUT\"", out,
                    List.of("FOO=bar baz"));
            assertTrue(got.equals(dir + "|bar baz|"), "child saw " + got);
        } finally {
            Files.deleteIfExists(out);
            Files.deleteIfExists(dir);
        }
    }

    /** setsid and setpgid take effect: the child leads its own session / process group. */
    public void testSessionAndProcessGroup() throws Exception {
        Path dir = Files.createTempDirectory("spawntest").toRealPath();
        Path out = dir.resolve("out");
        // awk is a child of the shell: its pgrp (field 5) and session (field 6) are the shell's.
        String script = "awk '{print $5, $6}' /proc/self/stat > \"$OUT\"; echo $$ >> \"$OUT\"";
        try {
            for (int flags : new int[] {Spawn.SETSID, Spawn.SETPGID}) {
                String[] got = runScript(flags, 0, null, script, out, List.of()).trim().split("[ \n]");
                String pid = got[2];
                assertTrue(got[0].equals(pid), "flag " + flags + ": process group " + got[0] + ", shell " + pid);
                if (flags == Spawn.SETSID) {
                    assertTrue(got[1].equals(pid), "session " + got[1] + ", shell " + pid);
                }
                Files.delete(out);
            }
        } finally {
            Files.deleteIfExists(out);
            Files.deleteIfExists(dir);
        }
    }

    /** The error of a program that cannot run is posix_spawn's own result, as upstream's child pipe carries it. */
    public void testProgramThatCannotRun() throws Exception {
        long[] missing = Spawn.spawn(request(0, 0, new long[0], null, "/nonexistent/prog", List.of("prog"), List.of()), null);
        assertTrue(missing[0] == 0 && missing[1] == ENOENT, "missing program: " + missing[0] + "/" + missing[1]);
        Path plain = Files.createTempFile("spawntest", ".sh");
        try {
            Files.writeString(plain, "#!/bin/sh\n");
            Files.setPosixFilePermissions(plain, java.util.Set.of(java.nio.file.attribute.PosixFilePermission.OWNER_READ));
            long[] noexec = Spawn.spawn(request(0, 0, new long[0], null, plain.toString(), List.of("x"), List.of()), null);
            assertTrue(noexec[0] == 0 && noexec[1] == EACCES, "no exec permission: " + noexec[0] + "/" + noexec[1]);
        } finally {
            Files.deleteIfExists(plain);
        }
        long[] baddir = Spawn.spawn(request(Spawn.HAS_DIR, 0, new long[0], "/nonexistent/dir", "/bin/true", List.of("true"),
                List.of()), null);
        assertTrue(baddir[0] == 0 && baddir[1] == ENOENT, "missing directory: " + baddir[0] + "/" + baddir[1]);
    }
}

package graalgo.launcher;

import graalgo.language.GoLanguage;
import graalgo.syscall.Executor;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.io.ByteSequence;

/**
 * Runs test/m1r/stdio/probe.go in contexts that supply their own streams (ADR-0025 S1,
 * BUG-0240): the program's descriptors 0–2 are the context's {@code in}/{@code out}/{@code err}
 * — data, order, {@code fstat}, close, {@code dup2} onto a standard descriptor, a child given
 * them, a panic's report; and a second run of one context starts from fresh package variables,
 * compiled code included. Nothing may reach this JVM's own descriptors: the probe itself prints
 * one line, and test/m1r/stdio.sh checks that its standard output is exactly that line.
 *
 * <p>Usage: {@code StdioProbe <linked executable> <scratch dir> [rerun]}; {@code rerun} runs only
 * that scenario.
 */
public final class StdioProbe {
    private StdioProbe() {}

    /** One finished run. */
    private record Run(int status, byte[] out, byte[] err) {
        String outText() {
            return new String(out, StandardCharsets.UTF_8);
        }

        String errText() {
            return new String(err, StandardCharsets.UTF_8);
        }

        @Override
        public String toString() {
            return "status " + status + ", out " + outText().replace("\n", "\\n") + ", err " + errText().replace("\n", "\\n");
        }
    }

    private static final long FCNTL = 72, F_GETFL = 3, F_SETFL = 4, O_NONBLOCK = 04000;

    private static Source source;
    private static String exe;

    private static Run run(byte[] input, OutputStream out, OutputStream err, String... args) {
        String[] argv = new String[args.length + 1];
        argv[0] = exe;
        System.arraycopy(args, 0, argv, 1, args.length);
        // The guest scenarios need the polyglot capability, with the scenario language installed.
        List<String> grants = args[0].startsWith("guest") ? List.of("polyglot") : List.of();
        try (Context context = GoPolyglot.newContextBuilder(2, argv, grants).in(new ByteArrayInputStream(input))
                .out(out).err(err).build()) {
            return new Run(context.eval(source).asInt(), null, null);
        } catch (PolyglotException e) {
            if (!e.isExit()) {
                throw e;
            }
            return new Run(e.getExitStatus(), null, null);
        }
    }

    private static Run run(byte[] input, String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Run r = run(input, out, err, args);
        return new Run(r.status, out.toByteArray(), err.toByteArray());
    }

    /**
     * An eval interrupted while the program waits for input leaves the input to the next eval:
     * the read under way is not the old run's to take.
     */
    private static void interrupted() throws InterruptedException {
        byte[] data = "for the second run\n".getBytes(StandardCharsets.UTF_8);
        CountDownLatch asked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch served = new CountDownLatch(1);
        InputStream gated = new ByteArrayInputStream(data) {
            @Override
            public synchronized int read(byte[] b, int off, int len) {
                asked.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                int n = super.read(b, off, len);
                served.countDown();
                return n;
            }
        };
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Context context = GoPolyglot.newContextBuilder(2, new String[] {exe, "echo"}).in(gated).out(out)
                .err(new ByteArrayOutputStream()).build()) {
            AtomicReference<Throwable> failed = new AtomicReference<>();
            Thread interrupter = new Thread(() -> {
                try {
                    asked.await();
                    context.interrupt(Duration.ofSeconds(60));
                } catch (InterruptedException | TimeoutException e) {
                    failed.set(e);
                }
            });
            interrupter.start();
            try {
                context.eval(source);
                throw new AssertionError("the first eval was not interrupted");
            } catch (PolyglotException e) {
                check(e.isInterrupted(), "the first eval: " + e);
            }
            interrupter.join();
            check(failed.get() == null, "interrupting: " + failed.get());
            release.countDown();
            served.await(); // the stream's answer to the first run's read is in
            int status = context.eval(source).asInt();
            check(status == 0 && Arrays.equals(out.toByteArray(), data),
                    "the second run's input: status " + status + ", " + out);
        }
    }

    /**
     * Two runs of one context each start from zeroed package variables, compiled code included:
     * the first run's code folded that run's process (GoContext#process) and must not survive
     * into the second.
     */
    private static void rerun() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (Context context = GoPolyglot.newContextBuilder(2, new String[] {exe, "count"})
                .option("engine.CompileImmediately", "true").option("engine.BackgroundCompilation", "false")
                .option("engine.CompileOnly", "bump").option("engine.CompilationFailureAction", "Throw")
                .in(new ByteArrayInputStream(new byte[0])).out(out).err(new ByteArrayOutputStream()).build()) {
            for (int run = 1; run <= 2; run++) {
                int status = context.eval(source).asInt();
                String got = out.toString(StandardCharsets.UTF_8);
                check(status == 0 && got.equals("count 1000\n".repeat(run)), "rerun " + run + ": status " + status + ", " + got);
            }
        }
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
    }

    public static void main(String[] args) throws IOException, InterruptedException {
        if (args.length != 2 && !(args.length == 3 && args[2].equals("rerun"))) {
            throw new IllegalArgumentException("usage: StdioProbe <linked executable> <scratch dir> [rerun]");
        }
        exe = args[0];
        source = Source.newBuilder(GoLanguage.ID, ByteSequence.create(BundleMain.readBundle(exe)), exe)
                .mimeType(GoLanguage.BUNDLE_MIME).buildLiteral();
        if (args.length == 3) {
            // The rerun scenario alone: stdio.sh runs it under its planted violation
            // (graalgo.go.keepStaleRun), where it must fail.
            rerun();
            System.out.println("stdio probe: rerun ok");
            return;
        }

        // Property: any bytes through stdin come back on stdout unchanged (seeded).
        long seed = Long.getLong("graalgo.test.seed", System.nanoTime());
        Random rnd = new Random(seed);
        for (int i = 0; i < 3; i++) {
            byte[] input = new byte[i == 0 ? 0 : rnd.nextInt(200_000)];
            rnd.nextBytes(input);
            Run echo = run(input, "echo");
            check(echo.status == 0 && Arrays.equals(echo.out, input)
                    && echo.errText().equals("copied " + input.length + " <nil>\n"),
                    "echo of " + input.length + " random bytes (seed " + seed + "): status " + echo.status
                            + ", " + echo.out.length + " bytes out, err " + echo.errText());
        }

        interrupted();
        rerun();

        // One stream for out and err: the program's order, the runtime's print included.
        ByteArrayOutputStream both = new ByteArrayOutputStream();
        Run inter = run(new byte[0], both, both, "interleave");
        check(inter.status == 0 && both.toString(StandardCharsets.UTF_8)
                .equals("out 1\nerr 1\nprint 1\nout 2\nerr 2\n"), "interleaving: " + both);

        Run stat = run(new byte[0], "stat");
        check(stat.status == 0 && stat.outText().equals("/dev/stdin true -rw-------\n/dev/stdout true -rw-------\n"
                + "/dev/stderr true -rw-------\nseek seek /dev/stdout: illegal seek\n"), "stat: " + stat);

        Run close = run(new byte[0], "close");
        check(close.status == 0 && close.outText().equals("open\n")
                && close.errText().equals("write after close: bad file descriptor\n"), "close: " + close);

        Path file = Path.of(args[1], "dup2.txt");
        Run dup2 = run(new byte[0], "dup2", file.toString());
        check(dup2.status == 0 && dup2.outText().equals("to the stream\n")
                && dup2.errText().equals("file: \"to the file\\n\" <nil>\n"), "dup2: " + dup2);
        Files.delete(file);

        System.setProperty("graalgo.guests", graalgo.scenario.ScenarioLanguage.ID);
        Path guestFile = Path.of(args[1], "guest-dup2.txt");
        Run guestDup2 = run(new byte[0], "guest-dup2", guestFile.toString());
        check(guestDup2.status == 0 && guestDup2.outText().equals("guest to the stream\n")
                && guestDup2.errText().equals("file: \"guest to the file\\n\" <nil>\n"), "guest-dup2: " + guestDup2);
        Files.delete(guestFile);
        Run guestClose = run(new byte[0], "guest-close");
        check(guestClose.status == 0 && guestClose.outText().equals("guest open\n")
                && guestClose.errText().equals("guest write after close: scenario.Error: write: bad file descriptor "
                        + "(EBADF): descriptor 1 is closed\n"), "guest-close: " + guestClose);
        System.clearProperty("graalgo.guests");

        Run child = run("fed to the child\n".getBytes(StandardCharsets.UTF_8), "child");
        check(child.status == 0
                && child.outText().equals("before child\nchild says hi\nfed to the child\nafter child <nil>\n")
                && child.errText().equals("child err\n"), "child: " + child);

        Run unmodelled = run(new byte[0], "unmodelled");
        check(unmodelled.status == 0 && unmodelled.outText().equals("writev: invalid argument\nflock: invalid argument\n"
                + "fstatfs: invalid argument\nioctl: inappropriate ioctl for device\n"
                + "rights: 1 true invalid argument\nrights: 1 true invalid argument\n"
                + "rights: 1 true invalid argument\nrights: 2 true invalid argument\nrights: 1 false <nil>\n"),
                "unmodelled: " + unmodelled);

        // The process's descriptor 1 as a non-blocking pipe (what stdio.sh gives this JVM): the
        // decision to cut a long write is about the descriptor the call runs on, not that one.
        long[] flags = Executor.values(FCNTL, 1, F_GETFL, 0);
        check(flags[1] == 0 && Executor.values(FCNTL, 1, F_SETFL, flags[0] | O_NONBLOCK)[1] == 0, "F_SETFL on stdout");
        Run big;
        try {
            big = run(new byte[0], "big");
        } finally {
            Executor.values(FCNTL, 1, F_SETFL, flags[0]);
        }
        check(big.status == 0 && big.out.length == 5 << 20 && big.errText().equals("big write: 5242880 <nil>\n"),
                "big: status " + big.status + ", " + big.out.length + " bytes out, err " + big.errText());

        Run panic = run(new byte[0], "panic");
        check(panic.status == 2 && panic.outText().equals("before\n") && panic.errText().startsWith("panic: boom\n"),
                "panic: " + panic);

        System.out.println("stdio probe: ok");
    }
}

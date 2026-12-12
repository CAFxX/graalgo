package graalgo.launcher;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.PolyglotAccess;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;

/**
 * Go calling out (ADR-0026 S3.1a), host part, in the JVM of {@link InteropProbe} on its library
 * (test/m1r/interop/lib.go): an embedder's policy is used as given — a context with no grants
 * refuses the library's own {@code Import}, {@code Export} and {@code java.Class} with
 * {@code ErrAccess}, one with grants serves them, the bindings shared with the embedder and its
 * class filter applied; a host object crosses into Go's {@code any} and {@code polyglot.Value} and
 * back as itself; the run's end inside a host call (here the host cancelling the context from
 * that very call: row 1) ends the call with the run, nothing reported as a crash.
 */
final class PolyglotProbe {
    private PolyglotProbe() {}

    private static int checks;

    private static void check(boolean ok, Supplier<String> what) {
        checks++;
        if (!ok) {
            throw new AssertionError("polyglot probe: " + what.get());
        }
    }

    /** A host object for the library to call: public, so {@code HostAccess.ALL} exposes it. */
    public static final class Gate {
        private final Context context;
        public int count;

        Gate(Context context) {
            this.context = context;
        }

        public String hello() {
            return "hi";
        }

        public void fail() {
            throw new IllegalArgumentException("no");
        }

        /** Cancels the context from the call the library is making: its end reaches the bracket. */
        public void cancel() {
            context.close(true);
        }
    }

    private static Context.Builder library(String exe, ByteArrayOutputStream streams) {
        return GoPolyglot.newContextBuilder(2, new String[] {exe}).option("go.RunMain", "false").out(streams)
                .err(streams);
    }

    private static String call(Value m, String f, Object... args) {
        return m.getMember(f).execute(args).asString();
    }

    /** Runs the probe; returns its number of checks. */
    static int run(Source source, String exe) {
        ByteArrayOutputStream streams = new ByteArrayOutputStream();
        try (Context c = library(exe, streams).build()) {
            Value m = c.eval(source).getMember("main");
            for (String[] row : new String[][] {{"PolyglotImport", "x"}, {"JavaClass", "java.lang.Math"}}) {
                String got = call(m, row[0], row[1]);
                check(got.equals("access"), () -> row[0] + " without a grant: " + got);
            }
            String got = call(m, "PolyglotExport", "x", 1);
            check(got.equals("access"), () -> "PolyglotExport without a grant: " + got);
            // The library has graalgo/polyglot's Value type: a host object crosses into an any as a
            // Value, and back as itself.
            Object host = new StringBuilder("sb");
            check(m.getMember("EchoAny").execute(host).asHostObject() == host, () -> "a host object through any");
        }
        try (Context c = library(exe, streams).allowPolyglotAccess(PolyglotAccess.ALL)
                .allowHostClassLookup(n -> n.equals("java.lang.Math")).allowHostAccess(HostAccess.ALL).build()) {
            Value m = c.eval(source).getMember("main");
            c.getPolyglotBindings().putMember("greeting", "hello");
            String[][] rows = {
                {call(m, "PolyglotImport", "greeting"), "ok hello"},
                {call(m, "PolyglotImport", "nothing"), "unknown member"},
                {call(m, "PolyglotExport", "fromGo", 42), "ok"},
                {call(m, "JavaClass", "java.lang.Math"), "ok"},
                {call(m, "JavaClass", "java.lang.System"), "access"},
            };
            for (String[] row : rows) {
                check(row[0].equals(row[1]), () -> "with grants: " + row[0] + ", want " + row[1]);
            }
            check(c.getPolyglotBindings().getMember("fromGo").asInt() == 42, () -> "Go's export, read by the embedder");
            Gate gate = new Gate(c);
            String[][] calls = {
                {call(m, "CallOut", gate, "hello"), "ok hi"},
                {call(m, "CallOut", gate, "nosuch"), "unknown member"},
                {call(m, "CallOut", gate, "fail"), "error java.lang.IllegalArgumentException: no"},
            };
            for (String[] row : calls) {
                check(row[0].equals(row[1]), () -> "a host call: " + row[0] + ", want " + row[1]);
            }
            java.util.List<Object> list = new java.util.ArrayList<>(java.util.List.of(1, 2, 3));
            String tour = call(m, "HostTour", list, gate);
            String want = "3=ok 2=ok set=ok 3:9=ok add=ok [9, 2, 3]=ok same=ok execute=other polyglot: Execute: "
                    + "unsupported operation (Message not supported.) new=other polyglot: New: unsupported operation "
                    + "(Message not supported.) count=ok 5=ok index=other polyglot: Index 7: index out of range (Invalid "
                    + "array index 7.) as=other polyglot: As: value of the wrong type (cannot use [9, 2, 3] as Go int) "
                    + "stack=error java.lang.IndexOutOfBoundsException: Index 7 out of bounds for length 3";
            // Go's int 9 arrives as a Long: the host sees Go's values as interop numbers.
            check(tour.equals(want) && gate.count == 5 && list.get(0).equals(9L),
                    () -> "every Value operation on host objects:\n got " + tour + "\nwant " + want);
        }
        Context c = library(exe, streams).allowHostAccess(HostAccess.ALL).build();
        Value m = c.eval(source).getMember("main");
        try {
            String got = call(m, "CallOut", new Gate(c), "cancel");
            check(false, () -> "a host call that cancelled the context returned " + got);
        } catch (PolyglotException e) {
            check(e.isCancelled(), () -> "a host call that cancelled the context: " + e);
        }
        try {
            c.close(); // the cancelled context's close reports the cancellation again
        } catch (PolyglotException e) {
            check(e.isCancelled(), () -> "closing the cancelled context: " + e);
        }
        String out = streams.toString(StandardCharsets.UTF_8);
        check(!out.contains("fatal") && !out.contains("panic"), () -> "reported: " + out);
        return checks;
    }

    /**
     * The probe's host side of a guest's {@code "blocked"} and {@code "await-call"} hooks:
     * {@link #await} returns once a goroutine is in the guest's frames, where the hook waits
     * (Truffle-blocked) to be cancelled, or until {@link #open} lets it call its argument.
     */
    public static final class Sync {
        private final java.util.concurrent.Semaphore entered = new java.util.concurrent.Semaphore(0);
        private final java.util.concurrent.Semaphore gate = new java.util.concurrent.Semaphore(0);

        public void await() throws InterruptedException {
            entered.acquire();
        }

        public void open() {
            gate.release();
        }
    }

    /**
     * Guests (ADR-0026 S3.2) in each goroutine mode: the library's {@code GuestSuite} over the
     * scenario language, in a context that grants it (the launcher's {@code polyglot} capability
     * with {@code graalgo.guests=scenario}, {@code go.MaxGuestContexts=6}); then a guest left open
     * writes to the context's stream (in order with Go's own writes) and closes with the
     * context. Returns the number of checks.
     */
    static int guests(Source source, String exe, long seed) throws InterruptedException {
        String before = System.getProperty("graalgo.guests");
        System.setProperty("graalgo.guests", graalgo.scenario.ScenarioLanguage.ID);
        Sync sync = new Sync();
        graalgo.scenario.ScenarioLanguage.HOOKS.put("blocked", (node, args) -> {
            sync.entered.release();
            com.oracle.truffle.api.TruffleSafepoint.setBlockedThreadInterruptible(node,
                    java.util.concurrent.CountDownLatch::await, new java.util.concurrent.CountDownLatch(1));
            throw new IllegalStateException("the blocked hook's latch opened");
        });
        graalgo.scenario.ScenarioLanguage.HOOKS.put("await-call", (node, args) -> {
            sync.entered.release();
            com.oracle.truffle.api.TruffleSafepoint.setBlockedThreadInterruptible(node,
                    java.util.concurrent.Semaphore::acquire, sync.gate);
            try {
                return com.oracle.truffle.api.interop.InteropLibrary.getUncached().execute(args[0]);
            } catch (com.oracle.truffle.api.interop.InteropException e) {
                throw new IllegalStateException(e);
            }
        });
        try {
            // An embedder's narrower grants: a permitted guest language Go may not evaluate (Truffle
            // shows Go no such language), and no inner-context options.
            Object[][] narrower = {
                {PolyglotAccess.NONE, false, "other polyglot: NewGuest: language not installed (scenario)"},
                {PolyglotAccess.ALL, true, "access"},
                {PolyglotAccess.ALL, false, "ok"},
            };
            for (Object[] row : narrower) {
                try (Context c = GoPolyglot.newContextBuilder(2, new String[] {exe}, java.util.List.of("polyglot"))
                        .option("go.RunMain", "false").allowPolyglotAccess((PolyglotAccess) row[0])
                        .allowInnerContextOptions(false).out(OutputStream.nullOutputStream())
                        .err(OutputStream.nullOutputStream()).build()) {
                    String got = call(c.eval(source).getMember("main"), "NewGuest", row[1]);
                    check(got.equals(row[2]), () -> "NewGuest under narrower grants " + java.util.Arrays.toString(row)
                            + ": " + got);
                }
            }
            for (String mode : new String[] {"carrier", "thread"}) {
                ByteArrayOutputStream streams = new ByteArrayOutputStream();
                try (Context c = GoPolyglot.newContextBuilder(2, new String[] {exe}, java.util.List.of("polyglot"))
                        .option("go.RunMain", "false").option("go.MaxGuestContexts", "6")
                        .option("go.GoroutineThreads", mode).allowHostAccess(HostAccess.ALL).out(streams).err(streams)
                        .build()) {
                    Value m = c.eval(source).getMember("main");
                    String got = m.getMember("GuestSuite").execute(sync, seed).asString();
                    check(got.equals("ok"), () -> "guests, " + mode + " mode, seed " + seed + ":\n" + got);
                    check(graalgo.scenario.ScenarioLanguage.awaitLive(0, 10_000),
                            () -> "guests left open by the suite (" + mode + "): " + graalgo.scenario.ScenarioLanguage.live());
                    String said = m.getMember("GuestSays").execute(graalgo.scenario.ScenarioLanguage.ID, "from the guest")
                            .asString();
                    check(said.equals("ok"), () -> "a guest's output: " + said);
                    check(graalgo.scenario.ScenarioLanguage.live() == 1, () -> "the guest left open is not open");
                }
                check(graalgo.scenario.ScenarioLanguage.live() == 0, () -> "a guest outlived its Go context (" + mode + ")");
                String out = streams.toString(StandardCharsets.UTF_8);
                check(out.equals("go before\nfrom the guest\ngo after\n"), () -> "the streams (" + mode + "): " + out);
                guestExitFatal(source, exe, mode, false);
                guestExitFatal(source, exe, mode, true);
            }
        } finally {
            graalgo.scenario.ScenarioLanguage.HOOKS.remove("blocked");
            graalgo.scenario.ScenarioLanguage.HOOKS.remove("await-call");
            if (before == null) {
                System.clearProperty("graalgo.guests");
            } else {
                System.setProperty("graalgo.guests", before);
            }
        }
        return checks;
    }

    /** The GraalJS language id: its jars under lib/guest/js (ADR-0026 §8), when installed. */
    static final String JS = "js";

    /**
     * Whether GraalJS is on this JVM's class path. When it is not, the {@code leg} that needs it
     * is skipped and says so on stderr — unless {@code -Dgraalgo.test.requireJs=true} (the gate
     * passes it whenever the jars are fetched): then a missing JavaScript is a failure, so a
     * broken class path cannot turn the real-JS checks off unnoticed.
     */
    static boolean jsInstalled(String leg) {
        boolean installed;
        try (org.graalvm.polyglot.Engine engine = org.graalvm.polyglot.Engine.create()) {
            installed = engine.getLanguages().containsKey(JS);
        }
        if (!installed) {
            String why = "no language '" + JS + "' on the class path (the GraalJS jars of internal/backend/truffle/lib/guest/js)";
            if (Boolean.getBoolean("graalgo.test.requireJs")) {
                throw new AssertionError(leg + ": " + why + ", but graalgo.test.requireJs is set");
            }
            System.err.println(leg + " SKIPPED: " + why);
        }
        return installed;
    }

    /**
     * The guests' real-language leg (ADR-0026 S3.3): the library's {@code JSSuite} over GraalJS in
     * each goroutine mode, in a context the launcher's {@code polyglot} capability builds with
     * {@code graalgo.guests=js}, then a JavaScript guest's output in order with Go's writes. When
     * this JVM has no JavaScript (the GraalJS jars not on its class path) the leg is skipped and
     * says so on stderr: never silently. Returns the number of checks, 0 when skipped.
     */
    static int js(Source source, String exe, long seed) {
        if (!jsInstalled("interop probe: real JS")) {
            return 0;
        }
        String before = System.getProperty("graalgo.guests");
        System.setProperty("graalgo.guests", JS);
        int start = checks;
        try {
            for (String mode : new String[] {"carrier", "thread"}) {
                ByteArrayOutputStream streams = new ByteArrayOutputStream();
                try (Context c = GoPolyglot.newContextBuilder(2, new String[] {exe}, java.util.List.of("polyglot"))
                        .option("go.RunMain", "false").option("go.MaxGuestContexts", "6")
                        .option("go.GoroutineThreads", mode).out(streams).err(streams).build()) {
                    Value m = c.eval(source).getMember("main");
                    String got = m.getMember("JSSuite").execute(seed).asString();
                    check(got.equals("ok"), () -> "JavaScript guests, " + mode + " mode, seed " + seed + ":\n" + got);
                    String said = m.getMember("GuestSays").execute(JS, "from js").asString();
                    check(said.equals("ok"), () -> "a JavaScript guest's output: " + said);
                }
                String out = streams.toString(StandardCharsets.UTF_8);
                check(out.equals("go before\nfrom js\ngo after\n"), () -> "the streams with JavaScript (" + mode + "): " + out);
            }
        } finally {
            if (before == null) {
                System.clearProperty("graalgo.guests");
            } else {
                System.setProperty("graalgo.guests", before);
            }
        }
        return checks - start;
    }

    /**
     * A guest's thread exits the guest while its owner is parked in a Go callback
     * ({@code GuestExitFatal}): the Go program dies of it (exit status 2, gc's {@code fatal error}
     * line on the runtime's report stream), and the guest closes with the context.
     */
    private static void guestExitFatal(Source source, String exe, String mode, boolean nested)
            throws InterruptedException {
        java.io.PrintStream err = System.err;
        ByteArrayOutputStream report = new ByteArrayOutputStream();
        int status = -1;
        String result = null;
        System.setErr(new java.io.PrintStream(report, true, StandardCharsets.UTF_8));
        try (Context c = GoPolyglot.newContextBuilder(2, new String[] {exe}, java.util.List.of("polyglot"))
                .option("go.RunMain", "false").option("go.GoroutineThreads", mode).allowHostAccess(HostAccess.ALL)
                .out(OutputStream.nullOutputStream()).err(OutputStream.nullOutputStream()).build()) {
            result = c.eval(source).getMember("main").getMember("GuestExitFatal")
                    .execute(new java.util.concurrent.CountDownLatch(1), nested).asString();
        } catch (PolyglotException e) {
            status = e.isExit() ? e.getExitStatus() : -2;
        } finally {
            System.setErr(err);
        }
        String text = report.toString(StandardCharsets.UTF_8);
        int got = status;
        String returned = result;
        check(got == 2 && text.contains("fatal error: a guest exited while Go code it called was running"),
                () -> "a guest's exit under a callback (" + mode + (nested ? ", in a second guest's frames" : ", parked")
                        + "): status " + got + ", returned " + returned
                        + ", report:\n" + text);
        check(graalgo.scenario.ScenarioLanguage.awaitLive(0, 10_000),
                () -> "a guest outlived its Go context (" + mode + "): " + graalgo.scenario.ScenarioLanguage.live());
    }
}

package graalgo.launcher;

import graalgo.language.GoContext;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;

/**
 * The lifecycle matrix of ADR-0025 ("Lifecycle"): every event that ends a run — {@code
 * Context.interrupt}, {@code close()}, {@code close(true)}, {@code os.Exit}, an unrecovered panic
 * — against a program ({@code go.RunMain=true}) and a library ({@code go.RunMain=false}) whose
 * goroutine is in each state: running, parked, none live (every carrier idle), blocked in a read
 * of the input, waiting for a child whose pumps are live, after the output stream failed (it
 * throws, or calls back into Go and lets the refusal through). One context per cell, in the JVM
 * of {@link InteropProbe}, which runs it; each cell's outcomes — the eval's or the call's under
 * way, the event's own, what follows (the next eval, the next call), the close — are compared
 * with {@link #expected}. Every wait is for a condition, with a deadline that only a hang reaches.
 *
 * <p>Then the library's exit and panic cells again with the exit race forced ({@link ExitRace},
 * BUG-0460): whichever of the two calls decides second does so only once the first one's exit
 * notification began.
 */
final class LifecycleProbe {
    private LifecycleProbe() {}

    enum Mode {
        PROGRAM,
        LIBRARY
    }

    /**
     * What the run's goroutines do when the event comes. A program's main sleeps meanwhile; a
     * library's call holds the state, under way — except IDLE (no goroutine) and SPIN (RUN on a
     * goroutine a returned call left: nothing under way).
     */
    enum State {
        RUN,
        PARK,
        IDLE,
        READ,
        CHILD,
        HOST,
        SPIN,
        /** In a guest (ADR-0026 §6): a Go callback of a guest's call, itself in a call of that guest. */
        GUEST,
        /**
         * GUEST with a real language: in a JavaScript guest's endless loop, under a Go callback of
         * that guest's call (ADR-0026 S3.3); only when GraalJS is on the class path.
         */
        JS;

        /** Whether the state's goroutine is in a guest: the program needs the polyglot capability. */
        boolean inGuest() {
            return this == GUEST || this == JS;
        }

        String word() {
            return this == SPIN ? "run" : name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    enum Event {
        INTERRUPT,
        CLOSE,
        CANCEL,
        EXIT,
        PANIC;

        /** Go code makes the event (as opposed to the embedder). */
        boolean inGo() {
            return this == EXIT || this == PANIC;
        }
    }

    enum Kind {
        /** Not applicable (nothing under way, or no such step). */
        NONE,
        RETURNED,
        INTERRUPTED,
        CANCELLED,
        EXIT,
        /** An {@code IllegalStateException} of the polyglot API (a refused close, a closed context). */
        REFUSED,
        /** A guest exception other than the ones above. */
        ERROR,
        HUNG
    }

    record Outcome(Kind kind, int status, String text) {
        static final Outcome NONE = new Outcome(Kind.NONE, 0, "");

        static Outcome of(Kind kind) {
            return new Outcome(kind, 0, "");
        }

        static Outcome exit(int status) {
            return new Outcome(Kind.EXIT, status, "");
        }

        static Outcome of(Throwable t) {
            if (t instanceof PolyglotException e) {
                if (e.isInterrupted()) {
                    return of(Kind.INTERRUPTED);
                }
                if (e.isCancelled()) {
                    return of(Kind.CANCELLED);
                }
                if (e.isExit()) {
                    return exit(e.getExitStatus());
                }
                return new Outcome(Kind.ERROR, 0, String.valueOf(e.getMessage()));
            }
            if (t instanceof IllegalStateException) {
                return new Outcome(Kind.REFUSED, 0, String.valueOf(t.getMessage()));
            }
            return new Outcome(Kind.ERROR, 0, t.toString());
        }

        /** Whether this is {@code want}; an expected text is a substring of the actual one. */
        boolean matches(Outcome want) {
            return kind == want.kind && status == want.status && text.contains(want.text);
        }

        @Override
        public String toString() {
            return kind + (kind == Kind.EXIT ? "(" + status + ")" : "") + (text.isEmpty() ? "" : " \"" + text + "\"");
        }
    }

    /** What one cell must do: the run under way, the event's call, the step after it, the close. */
    record Expect(Outcome underWay, Outcome event, Outcome after, Outcome close) {}

    /** The cells: the event x state of each mode, less the ones that cannot be (see {@link #applies}). */
    static boolean applies(Mode mode, State state, Event event) {
        if (state == State.JS && !jsInstalled) {
            return false;
        }
        // A program's exit or panic is Go running: no state where no Go runs. A program has no
        // calls: its SPIN is its RUN.
        if (mode == Mode.PROGRAM && ((state == State.IDLE && event.inGo()) || state == State.SPIN)) {
            return false;
        }
        // close() while an eval or a call runs is refused by the polyglot layer before any Go code
        // sees it, whatever the goroutines do (the cancel that follows is CANCEL's cell): one
        // state stands for all of them. (Each cell is a context and a bundle load: ~0.2 s CPU.)
        boolean underWay = mode == Mode.PROGRAM || (state != State.IDLE && state != State.SPIN);
        return event != Event.CLOSE || !underWay || state == State.PARK;
    }

    /**
     * ADR-0025 "Lifecycle", one row per event. A run ends the same way whatever its goroutines
     * do: the state never changes the outcome, only the paths that reach it.
     */
    static Expect expected(Mode mode, State state, Event event) {
        boolean inFlight = mode == Mode.PROGRAM || (state != State.IDLE && state != State.SPIN);
        Outcome underWay = inFlight ? null : Outcome.NONE;
        Outcome returned = Outcome.of(Kind.RETURNED);
        // Closing a cancelled context reports the cancellation again (the polyglot layer's rule).
        Outcome cancelled = Outcome.of(Kind.CANCELLED);
        return switch (event) {
            // The run under way is interrupted; the run is over. A program's context takes the
            // next eval (the probe then cancels it); a library's refuses the next call (the
            // library ended with its run) and closes.
            case INTERRUPT -> mode == Mode.PROGRAM
                    ? new Expect(Outcome.of(Kind.INTERRUPTED), returned, cancelled, cancelled)
                    : new Expect(or(underWay, Outcome.of(Kind.INTERRUPTED)), returned,
                            new Outcome(Kind.ERROR, 0, "the Go library's run was interrupted (Context.interrupt)"), returned);
            // The polyglot layer refuses to close a context that runs on another thread (and the
            // run goes on: the probe then cancels it); an idle library closes.
            case CLOSE -> inFlight
                    ? new Expect(cancelled, new Outcome(Kind.REFUSED, 0, "currently executing on another thread"),
                            Outcome.NONE, cancelled)
                    : new Expect(Outcome.NONE, returned, new Outcome(Kind.REFUSED, 0, "closed"), returned);
            case CANCEL -> new Expect(or(underWay, cancelled), returned, Outcome.NONE, cancelled);
            // The context's hard exit: whatever waits ends with it, and the close reports it again.
            case EXIT -> new Expect(or(underWay, Outcome.exit(3)), mode == Mode.LIBRARY ? Outcome.exit(3) : Outcome.NONE,
                    Outcome.NONE, Outcome.exit(3));
            case PANIC -> new Expect(or(underWay, Outcome.exit(2)), mode == Mode.LIBRARY ? Outcome.exit(2) : Outcome.NONE,
                    Outcome.NONE, Outcome.exit(2));
        };
    }

    private static Outcome or(Outcome fixed, Outcome otherwise) {
        return fixed != null ? fixed : otherwise;
    }

    private static final long DEADLINE_SECONDS = 60;

    /** GraalJS is on this JVM's class path: the {@link State#JS} cells run (set by {@link #run}). */
    private static boolean jsInstalled;

    /** Runs every cell; returns the number of cells checked, or throws with every failing one. */
    static int run(Source source, String exe) throws Exception {
        java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("lifecycle");
        String trigger = dir.resolve("trigger").toString();
        String guests = System.getProperty("graalgo.guests");
        try (org.graalvm.polyglot.Engine engine = org.graalvm.polyglot.Engine.create()) {
            jsInstalled = engine.getLanguages().containsKey(PolyglotProbe.JS);
        }
        if (!jsInstalled) {
            System.err.println("lifecycle matrix: its JS cells SKIPPED: no language '" + PolyglotProbe.JS
                    + "' on the class path (the GraalJS jars of internal/backend/truffle/lib/guest/js)");
        }
        // GUEST's and JS's languages
        System.setProperty("graalgo.guests", graalgo.scenario.ScenarioLanguage.ID + (jsInstalled ? "," + PolyglotProbe.JS : ""));
        try {
            Process mkfifo = new ProcessBuilder("mkfifo", trigger).inheritIO().start();
            if (!mkfifo.waitFor(DEADLINE_SECONDS, TimeUnit.SECONDS) || mkfifo.exitValue() != 0) {
                throw new AssertionError("mkfifo " + trigger + " failed");
            }
            return run(source, exe, trigger);
        } finally {
            if (guests == null) {
                System.clearProperty("graalgo.guests");
            } else {
                System.setProperty("graalgo.guests", guests);
            }
            java.nio.file.Files.deleteIfExists(dir.resolve("trigger"));
            java.nio.file.Files.delete(dir);
        }
    }

    private static int run(Source source, String exe, String trigger) throws Exception {
        if (!ExitSeam.class.getName().equals(System.getProperty("graalgo.test.exitSeam"))) {
            throw new AssertionError("run with -Dgraalgo.test.exitSeam=" + ExitSeam.class.getName()
                    + " (the forced exit race, BUG-0460)");
        }
        List<String> failures = new ArrayList<>();
        int cells = 0;
        boolean hung = false;
        matrix:
        for (Mode mode : Mode.values()) {
            for (Event event : Event.values()) {
                for (State state : State.values()) {
                    if (!applies(mode, state, event)) {
                        continue;
                    }
                    cells++;
                    Cell cell = new Cell(source, exe, trigger, mode, state, event, false);
                    String verdict = cell.run();
                    if (verdict != null) {
                        failures.add(mode + " x " + event + " x " + state + ": " + verdict);
                    }
                    if (cell.hung) {
                        hung = true;
                        break matrix; // a hung run may hold the process's program slot: stop here
                    }
                }
            }
        }
        for (Event event : new Event[] {Event.EXIT, Event.PANIC}) {
            if (hung) {
                break;
            }
            cells++;
            Cell cell = new Cell(source, exe, trigger, Mode.LIBRARY, State.PARK, event, true);
            String verdict = cell.run();
            if (verdict != null) {
                failures.add(Mode.LIBRARY + " x " + event + " x " + State.PARK + " (exit race forced): " + verdict);
            }
            hung = cell.hung;
        }
        if (!failures.isEmpty()) {
            throw new AssertionError("lifecycle matrix, " + failures.size() + " of " + cells + " cells failed:\n  "
                    + String.join("\n  ", failures));
        }
        return cells;
    }

    /** One cell: its context, streams and the thread the run under way waits on. */
    private static final class Cell {
        final Source source;
        final String exe;
        /** A FIFO a program's own exit or panic waits on (lib.go's main). */
        final String trigger;
        final Mode mode;
        final State state;
        final Event event;
        final Watched out = new Watched();
        final Watched err = new Watched();
        final Gate in;
        final AtomicReference<Value> callBack = new AtomicReference<>();
        /** The library's exit race forced ({@link ExitRace}) for the event, else null. */
        final ExitRace race;
        /** The scenario language's loops entered before the cell (GUEST waits for one more). */
        final int loopsBefore = graalgo.scenario.ScenarioLanguage.loops();
        /** The scenario language's contexts open before the cell: every cell leaves as many. */
        final int liveBefore = graalgo.scenario.ScenarioLanguage.live();
        boolean hung;

        Cell(Source source, String exe, String trigger, Mode mode, State state, Event event, boolean forceExitRace) {
            this.source = source;
            this.exe = exe;
            this.trigger = trigger;
            this.mode = mode;
            this.state = state;
            this.event = event;
            this.race = forceExitRace ? new ExitRace() : null;
            this.in = new Gate(state == State.CHILD ? "ping\n" : "");
        }

        /** Null when the cell did what {@link #expected} says, else what it did. */
        String run() throws Exception {
            Context.Builder b;
            List<String> grants = state.inGuest() ? List.of("polyglot") : List.of();
            if (mode == Mode.PROGRAM) {
                String word = event.name().toLowerCase(java.util.Locale.ROOT);
                b = GoPolyglot.newContextBuilder(2, event.inGo() ? new String[] {exe, state.word(), word, trigger}
                        : new String[] {exe, state.word(), word}, grants);
            } else {
                b = GoPolyglot.newContextBuilder(2, new String[] {exe}, grants).option("go.RunMain", "false");
            }
            OutputStream o = state == State.HOST ? new Failing(out, callBack) : out;
            Context c = b.in(in).out(o).err(err).environment(Map.of()).build();
            Outcome underWay = Outcome.NONE;
            Outcome ev = Outcome.NONE;
            Outcome after = Outcome.NONE;
            Outcome close = Outcome.NONE;
            try {
                CompletableFuture<Outcome> running = null;
                Value m = null;
                if (mode == Mode.PROGRAM) {
                    running = async(() -> c.eval(source));
                } else {
                    m = c.eval(source).getMember("main");
                    callBack.set(m.getMember("Add"));
                    if (state == State.SPIN) {
                        m.getMember("Background").execute(state.word());
                    } else if (state != State.IDLE) {
                        Value hold = m.getMember("Hold");
                        running = async(() -> hold.execute(state.word()));
                    }
                }
                if (running != null && !reached(running, 1)) {
                    return running != null && running.isDone()
                            ? "the run ended before the state: " + running.join() + "; err " + err.text()
                            : hang("the state was not reached");
                }
                Value lib = m;
                if (race != null) {
                    ExitSeam.armed = race;
                    race.watch(running);
                }
                ev = switch (event) {
                    case INTERRUPT -> outcome(() -> {
                        c.interrupt(Duration.ofSeconds(DEADLINE_SECONDS));
                        return null;
                    });
                    case CLOSE -> outcome(() -> {
                        c.close();
                        return null;
                    });
                    case CANCEL -> outcome(() -> {
                        c.close(true);
                        return null;
                    });
                    case EXIT -> mode == Mode.LIBRARY ? exiting(() -> lib.getMember("Exit").execute(3)) : pull(trigger);
                    case PANIC -> mode == Mode.LIBRARY ? exiting(() -> lib.getMember("Crash").execute()) : pull(trigger);
                };
                if (event == Event.CLOSE && running != null) {
                    in.release(); // the run goes on after the refusal: cancel it
                    outcome(() -> {
                        c.close(true);
                        return null;
                    });
                }
                if (running != null) {
                    underWay = await(running);
                }
                if (event == Event.INTERRUPT && mode == Mode.PROGRAM) {
                    // The context takes the next eval: it reaches the state again; then cancel it.
                    CompletableFuture<Outcome> next = async(() -> c.eval(source));
                    if (!reached(next, 2)) {
                        return hang("the next eval did not reach the state");
                    }
                    outcome(() -> {
                        c.close(true);
                        return null;
                    });
                    after = await(next);
                } else if (mode == Mode.LIBRARY && (event == Event.INTERRUPT || (event == Event.CLOSE && running == null))) {
                    Value add = callBack.get();
                    after = outcome(() -> add.execute(2, 3));
                }
                close = outcome(() -> {
                    c.close();
                    return null;
                });
            } finally {
                ExitSeam.armed = null;
                in.release();
                if (!hung) {
                    try {
                        c.close(true);
                    } catch (PolyglotException | IllegalStateException ignored) {
                        // Closed already, or exited: reported above.
                    }
                }
            }
            Expect want = expected(mode, state, event);
            List<String> wrong = new ArrayList<>();
            compare(wrong, "under way", underWay, want.underWay());
            compare(wrong, "event", ev, want.event());
            compare(wrong, "after", after, want.after());
            compare(wrong, "close", close, want.close());
            if (event == Event.PANIC && !err.text().contains("panic: ")) {
                wrong.add("no panic report on stderr: " + err.text());
            }
            if (state == State.HOST && !err.text().contains("ready host write /dev/stdout: input/output error")) {
                wrong.add("the failed write's error: " + err.text());
            }
            if (race != null && race.missed() != null) {
                wrong.add(race.missed());
            }
            // The context's close awaits its runs' guests' close: none of this cell's is left (a
            // count over the JVM, so measured against the cell's start: a leak is its cell's alone).
            int leaked = graalgo.scenario.ScenarioLanguage.live() - liveBefore;
            if (leaked != 0) {
                wrong.add(leaked + " guest(s) open after the run's end");
            }
            return wrong.isEmpty() ? null : String.join("; ", wrong);
        }

        private static void compare(List<String> wrong, String step, Outcome got, Outcome want) {
            if (!got.matches(want)) {
                wrong.add(step + " " + got + ", want " + want);
            }
        }

        /** The state is held (for the {@code n}th time in this context), or the run ended before. */
        private boolean reached(CompletableFuture<Outcome> running, int n) throws InterruptedException {
            if (running != null) {
                running.whenComplete((r, t) -> {
                    err.wake();
                    out.wake();
                    in.wake();
                });
            }
            if (!err.await("ready " + state.word(), n, running)) {
                return false;
            }
            if (state == State.GUEST) {
                // In the guest's loop (the nth run's), not on its way there.
                return graalgo.scenario.ScenarioLanguage.awaitLoops(loopsBefore + n, DEADLINE_SECONDS * 1000);
            }
            if (n > 1) {
                return true; // the first run's read is still the input's one read under way
            }
            return switch (state) {
                case READ -> in.awaitAsked(running);
                case CHILD -> out.await("ping", 1, running); // cat echoed: both pumps live
                default -> true;
            };
        }

        /**
         * Lets a program's main go on to its own exit or panic, now that its state is held: a byte
         * in the FIFO it opened before (read and write: this open does not wait either).
         */
        private static Outcome pull(String trigger) throws java.io.IOException {
            try (java.io.RandomAccessFile f = new java.io.RandomAccessFile(trigger, "rw")) {
                f.write('x');
            }
            return Outcome.NONE;
        }

        private String hang(String what) {
            hung = true;
            return "HUNG: " + what + "; out " + out.text() + "; err " + err.text() + "\n" + threadDump();
        }

        private Outcome await(CompletableFuture<Outcome> f) throws InterruptedException {
            try {
                return f.get(DEADLINE_SECONDS, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                hung = true;
                return new Outcome(Kind.HUNG, 0, threadDump());
            } catch (java.util.concurrent.ExecutionException e) {
                throw new AssertionError(e.getCause());
            }
        }

        private Outcome outcome(Callable<?> step) throws InterruptedException {
            return await(async(step));
        }

        /** A library's call that exits or panics: the other call of a forced exit race. */
        private Outcome exiting(Callable<?> step) throws InterruptedException {
            CompletableFuture<Outcome> f = async(step);
            if (race != null) {
                race.watch(f);
            }
            return await(f);
        }
    }

    private static CompletableFuture<Outcome> async(Callable<?> step) {
        CompletableFuture<Outcome> f = new CompletableFuture<>();
        Thread t = new Thread(() -> {
            try {
                step.call();
                f.complete(Outcome.of(Kind.RETURNED));
            } catch (Throwable e) {
                f.complete(Outcome.of(e));
            }
        }, "lifecycle-step");
        t.setDaemon(true);
        t.start();
        return f;
    }

    private static String threadDump() {
        StringBuilder sb = new StringBuilder();
        Thread.getAllStackTraces().forEach((t, st) -> {
            sb.append("  thread ").append(t.getName()).append(' ').append(t.getState()).append('\n');
            // Whole stacks: a carrier's top frames are the JDK's, the goroutine's own are below
            // them (BUG-0392's dump, cut at 12, hid where the time went).
            for (StackTraceElement e : st) {
                sb.append("    at ").append(e).append('\n');
            }
        });
        return sb.toString();
    }

    /** An output stream whose text can be awaited. */
    private static final class Watched extends ByteArrayOutputStream {
        @Override
        public synchronized void write(byte[] b, int off, int len) {
            super.write(b, off, len);
            notifyAll();
        }

        @Override
        public synchronized void write(int b) {
            super.write(b);
            notifyAll();
        }

        synchronized String text() {
            return toString(StandardCharsets.UTF_8);
        }

        synchronized void wake() {
            notifyAll();
        }

        /** Waits until {@code needle} occurs {@code n} times; false if {@code running} ended first. */
        synchronized boolean await(String needle, int n, CompletableFuture<Outcome> running) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(DEADLINE_SECONDS);
            for (;;) {
                if (count(text(), needle) >= n) {
                    return true;
                }
                long left = deadline - System.nanoTime();
                if (left <= 0 || (running != null && running.isDone())) {
                    return false;
                }
                TimeUnit.NANOSECONDS.timedWait(this, left);
            }
        }

        private static int count(String s, String needle) {
            int k = 0;
            for (int i = s.indexOf(needle); i >= 0; i = s.indexOf(needle, i + 1)) {
                k++;
            }
            return k;
        }
    }

    /**
     * GoContext's exit seam ({@code -Dgraalgo.test.exitSeam}, set by test/m1r/interop.sh): the
     * armed cell's {@link ExitRace}, else nothing.
     */
    public static final class ExitSeam implements java.util.function.Consumer<GoContext.ExitStep> {
        static volatile ExitRace armed;

        public ExitSeam() {}

        @Override
        public void accept(GoContext.ExitStep step) {
            ExitRace race = armed;
            if (race != null) {
                race.accept(step);
            }
        }
    }

    /**
     * BUG-0460's interleaving, forced: two library calls under way, the one that holds the state
     * and the one that exits (or panics), both see the program's exit ({@link GoContext.ExitStep}).
     * The first to decide goes on to the context's hard exit; the other decides only once that
     * exit's notification began ({@code NOTIFYING}: the exiting thread has let the library's hold
     * go), and the notification is held until that call ended or took the hard exit itself. It
     * must end in the same exit (ADR-0025 Lifecycle: the exit wins), decided before the context is
     * exiting, so that the polyglot layer cannot turn another outcome into the exit on its way
     * out. Both waits are plain monitor waits on threads inside the context (no Truffle safepoint
     * reaches them), bounded by the probe's deadline: a test seam, not a pattern.
     */
    private static final class ExitRace {
        private int deciding;
        private int hardExits;
        private boolean notified;
        private boolean ended;
        private String missed;

        /**
         * {@code call} is one of the two calls under way. Either one's end lets a held notification
         * go: the one whose hard exit it is cannot end while it is held, so an end is the other's.
         */
        void watch(CompletableFuture<Outcome> call) {
            call.whenComplete((r, t) -> callEnded());
        }

        synchronized void accept(GoContext.ExitStep step) {
            switch (step) {
                case DECIDING -> {
                    if (deciding++ > 0) {
                        await(() -> notified, "the first call's hard exit never began its notification");
                    }
                }
                case HARD_EXIT -> {
                    hardExits++;
                    notifyAll();
                }
                case NOTIFYING -> {
                    notified = true;
                    notifyAll();
                    await(() -> ended || hardExits >= 2, "the second call neither ended nor took the hard exit");
                }
            }
        }

        private synchronized void callEnded() {
            ended = true;
            notifyAll();
        }

        /** Waits (holding this) until {@code until}; at the deadline records {@code what} and goes on. */
        private void await(java.util.function.BooleanSupplier until, String what) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(DEADLINE_SECONDS);
            try {
                long left;
                while (!until.getAsBoolean() && (left = deadline - System.nanoTime()) > 0) {
                    TimeUnit.NANOSECONDS.timedWait(this, left);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (!until.getAsBoolean() && missed == null) {
                missed = "exit race: " + what;
            }
        }

        /** Null when both calls decided, the second one after the first one's exit began; else what happened. */
        synchronized String missed() {
            if (missed == null && deciding < 2) {
                return "exit race: " + deciding + " of 2 calls saw the exit";
            }
            return missed;
        }
    }

    /**
     * The context's input: {@code first}, then a read that blocks (counted as asked) until the
     * probe releases it, and the end of the stream after that.
     */
    private static final class Gate extends InputStream {
        private byte[] first;
        private int asked;
        private boolean released;

        Gate(String first) {
            this.first = first.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public int read() throws IOException {
            byte[] b = new byte[1];
            return read(b, 0, 1) < 0 ? -1 : b[0] & 0xff;
        }

        @Override
        public synchronized int read(byte[] b, int off, int len) {
            if (first.length > 0) {
                int n = Math.min(len, first.length);
                System.arraycopy(first, 0, b, off, n);
                first = java.util.Arrays.copyOfRange(first, n, first.length);
                return n;
            }
            asked++;
            notifyAll();
            while (!released) {
                try {
                    wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return -1;
                }
            }
            return -1;
        }

        /** Waits until a read blocks here; false if {@code running} ended first. */
        synchronized boolean awaitAsked(CompletableFuture<Outcome> running) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(DEADLINE_SECONDS);
            long left;
            while (asked == 0 && (left = deadline - System.nanoTime()) > 0 && (running == null || !running.isDone())) {
                TimeUnit.NANOSECONDS.timedWait(this, left);
            }
            return asked > 0;
        }

        synchronized void wake() {
            notifyAll();
        }

        synchronized void release() {
            released = true;
            notifyAll();
        }
    }

    /**
     * An embedder's output stream that fails every call: it calls back into Go ({@code callBack},
     * a library's function) and lets the refusal through, or (no library) throws as a stream that
     * refuses. Nothing reaches {@code sink} but what it records of the attempt.
     */
    private static final class Failing extends OutputStream {
        private final Watched sink;
        private final AtomicReference<Value> callBack;

        Failing(Watched sink, AtomicReference<Value> callBack) {
            this.sink = sink;
            this.callBack = callBack;
        }

        private void fail() {
            Value f = callBack.get();
            if (f != null) {
                f.execute(2, 3); // refused on this thread: the PolyglotException goes through
            }
            throw new IllegalStateException("the stream refuses");
        }

        @Override
        public void write(int b) {
            fail();
        }

        @Override
        public void write(byte[] b, int off, int len) {
            fail();
        }

        @Override
        public void flush() {
            fail();
        }
    }
}

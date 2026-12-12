package graalgo.interop;

import com.oracle.truffle.api.exception.AbstractTruffleException;
import com.oracle.truffle.api.interop.ArityException;
import com.oracle.truffle.api.interop.InteropException;
import com.oracle.truffle.api.interop.InvalidArrayIndexException;
import com.oracle.truffle.api.interop.StopIterationException;
import com.oracle.truffle.api.interop.UnknownIdentifierException;
import com.oracle.truffle.api.interop.UnsupportedMessageException;
import com.oracle.truffle.api.interop.UnsupportedTypeException;
import graalgo.go.runtime.G;
import graalgo.scenario.ScenarioLanguage.Wrapped;
import java.util.function.Predicate;

/**
 * The bracket's classification table (ADR-0026 §5, rows 1 and 6–9; {@link Foreign#classify}),
 * row by row, without Go: what a foreign call threw becomes a {@link Foreign.Failure} of the
 * right kind, or is rethrown — the same instance — when it is the run's end, a JVM resource
 * error or a bug. The end-to-end rows are graalgo/polyglot's own tests (test-regression).
 */
public final class ForeignTest {
    /** An interop exception of some foreign language. */
    static class Thrown extends AbstractTruffleException {
        private static final long serialVersionUID = 1L;

        Thrown(String message, Throwable cause) {
            super(message, cause, UNLIMITED_STACK_TRACE, null);
        }
    }

    /** An interop exception whose message cannot be read: reading it throws {@code failure}. */
    static final class Unreadable extends Thrown {
        private static final long serialVersionUID = 1L;
        private final transient RuntimeException failure;

        Unreadable(RuntimeException failure) {
            super("unused", null);
            this.failure = failure;
        }

        @Override
        public String getMessage() {
            throw failure;
        }
    }

    private static final Predicate<Throwable> NEVER = t -> false;

    /** The classification at level 1 of a goroutine without crossing records. */
    private static Object classify(Predicate<Throwable> endsRun, Foreign.Message m) {
        return Foreign.classify(endsRun, m, new G(), 1);
    }

    private static Foreign.Failure failure(Object r) {
        if (!(r instanceof Foreign.Failure f)) {
            throw new AssertionError("not a failure: " + r);
        }
        return f;
    }

    private static Throwable thrown(Predicate<Throwable> endsRun, Throwable t) {
        try {
            classify(endsRun, () -> {
                if (t instanceof InteropException e) {
                    throw e;
                }
                if (t instanceof Error e) {
                    throw e;
                }
                throw (RuntimeException) t;
            });
        } catch (RuntimeException | Error x) {
            return x;
        }
        throw new AssertionError(t + " was not rethrown");
    }

    public void testResultPassesThrough() {
        Object r = classify(NEVER, () -> "x");
        if (!"x".equals(r)) {
            throw new AssertionError(r);
        }
    }

    /** Row 7: each refused message is its kind, the interop exception's text the detail. */
    public void testRefusals() {
        Object[][] rows = {
            {UnsupportedMessageException.create(), Foreign.UNSUPPORTED},
            {UnknownIdentifierException.create("m"), Foreign.UNKNOWN_MEMBER},
            {InvalidArrayIndexException.create(3), Foreign.INDEX},
            {ArityException.create(1, 1, 3), Foreign.ARITY},
            {UnsupportedTypeException.create(new Object[0], "why"), Foreign.TYPE},
        };
        for (Object[] row : rows) {
            InteropException e = (InteropException) row[0];
            Foreign.Failure f = failure(classify(NEVER, () -> {
                throw e;
            }));
            String detail = e.getMessage() == null ? "" : e.getMessage();
            if (f.kind() != (int) row[1] || !f.message().equals(detail) || f.exception() != null || f.cause() != null) {
                throw new AssertionError(e + ": kind " + f.kind() + ", message " + f.message());
            }
        }
        // A message S3 never sends: a bug, not a refusal.
        Throwable t = thrown(NEVER, StopIterationException.create());
        if (!(t instanceof IllegalStateException)) {
            throw new AssertionError(t);
        }
    }

    /** Row 6: an interop exception, its message and its bounded cause chain captured. */
    public void testException() {
        Thrown inner = new Thrown("inner", null);
        Thrown outer = new Thrown("outer", inner);
        Foreign.Failure f = failure(classify(NEVER, () -> {
            throw outer;
        }));
        if (f.kind() != Foreign.EXCEPTION || !f.message().equals("outer") || !f.type().isEmpty()
                || ((Foreign.Handle) f.exception()).value() != outer) {
            throw new AssertionError("outer: " + f.kind() + " " + f.message() + " " + f.type());
        }
        if (f.cause() == null || !f.cause().message().equals("inner") || ((Foreign.Handle) f.cause().exception()).value() != inner
                || f.cause().cause() != null) {
            throw new AssertionError("the cause was not captured");
        }
        Thrown chain = new Thrown("0", null);
        for (int i = 1; i < 3 * Foreign.MAX_CAUSES; i++) {
            chain = new Thrown(Integer.toString(i), chain);
        }
        Thrown top = chain;
        int depth = 0;
        for (Foreign.Failure c = failure(classify(NEVER, () -> {
            throw top;
        })); c != null; c = c.cause()) {
            depth++;
        }
        if (depth != Foreign.MAX_CAUSES + 1) {
            throw new AssertionError("a cause chain was followed " + depth + " deep");
        }
    }

    /** Row 1: the run's end is rethrown unchanged, interop exception or not — and while describing one. */
    public void testRunEnd() {
        Thrown end = new Thrown("interrupted", null);
        Error teardown = new Error("torn down");
        Predicate<Throwable> endsRun = t -> t == end || t == teardown;
        for (Throwable t : new Throwable[] {end, teardown}) {
            if (thrown(endsRun, t) != t) {
                throw new AssertionError(t + " was not rethrown unchanged");
            }
        }
        if (thrown(endsRun, new Unreadable(end)) != end) {
            throw new AssertionError("the run's end while describing an exception was swallowed");
        }
    }

    /**
     * ADR-0026 §5 for what a call into a guest threw past the classification ({@link
     * Foreign#failed}), row by row; then every combination against the table's precedence: row 1
     * first (the run's end), then a JVM error, then rows 2b/2c only at the outermost bracket of a
     * guest that closed with no other guest's exit crossing it.
     */
    public void testFailed() {
        RuntimeException guest = new RuntimeException("the guest's (or Truffle's for its close)");
        Error cancel = new Error("the Go context's cancellation");
        Error vm = new StackOverflowError();
        record Row(String row, Throwable t, boolean runEnds, boolean outermost, boolean closed, boolean other,
                Foreign.Failed want) {}
        for (Row r : new Row[] {
            new Row("1: the interrupt at the outermost bracket", guest, true, true, false, false, Foreign.Failed.END_GOROUTINE),
            new Row("1: the run exits while the guest closes", guest, true, true, true, false, Foreign.Failed.END_GOROUTINE),
            new Row("1: in a nested bracket", guest, true, false, false, false, Foreign.Failed.RETHROW),
            new Row("1: the Go context's cancellation", cancel, true, true, false, false, Foreign.Failed.RETHROW),
            new Row("2b/2c: closed under the outermost bracket", guest, false, true, true, false, Foreign.Failed.CLOSED),
            new Row("2c: closed, a nested bracket", guest, false, false, true, false, Foreign.Failed.RETHROW),
            new Row("another guest's exit crossing", guest, false, true, true, true, Foreign.Failed.RETHROW),
            new Row("a JVM error in a closed guest", vm, false, true, true, false, Foreign.Failed.RETHROW),
            new Row("8/9: the guest open", guest, false, true, false, false, Foreign.Failed.RETHROW),
        }) {
            Foreign.Failed got = Foreign.failed(r.t(), r.runEnds(), r.outermost(), r.closed(), r.other());
            if (got != r.want()) {
                throw new AssertionError("row " + r.row() + ": " + got + ", want " + r.want());
            }
        }
        for (Throwable t : new Throwable[] {guest, cancel, vm}) {
            for (int bits = 0; bits < 16; bits++) {
                boolean runEnds = (bits & 1) != 0, outermost = (bits & 2) != 0, closed = (bits & 4) != 0,
                        other = (bits & 8) != 0;
                Foreign.Failed got = Foreign.failed(t, runEnds, outermost, closed, other);
                boolean ends = got == Foreign.Failed.END_GOROUTINE, absorbs = got == Foreign.Failed.CLOSED;
                if (ends != (runEnds && outermost && t == guest)
                        || absorbs != (!runEnds && outermost && closed && !other && t != vm)) {
                    throw new AssertionError(t + " " + Integer.toBinaryString(bits) + ": " + got);
                }
            }
        }
    }

    /** A part that cannot be read is left out; a bug while reading it is not swallowed. */
    public void testDescribing() {
        Foreign.Failure f = failure(classify(NEVER, () -> {
            throw new Unreadable(new Thrown("the getter threw", null));
        }));
        if (f.kind() != Foreign.EXCEPTION || !f.message().isEmpty()) {
            throw new AssertionError(f.kind() + " " + f.message());
        }
        NullPointerException bug = new NullPointerException();
        if (thrown(NEVER, new Unreadable(bug)) != bug) {
            throw new AssertionError("a bug while describing was swallowed");
        }
    }

    /** Rows 8 and 9: JVM resource errors and bugs reach the goroutine's fatal handling unchanged. */
    public void testFatal() {
        for (Throwable t : new Throwable[] {new OutOfMemoryError(), new StackOverflowError(), new NullPointerException(),
            new IllegalStateException()}) {
            if (thrown(NEVER, t) != t) {
                throw new AssertionError(t + " was not rethrown unchanged");
            }
        }
    }

    /**
     * A handle is compared by identity: equality and hashing never call the foreign
     * object's own (a guest method, which may throw or have effects), and two handles
     * of one object are distinct (sameness is {@code Value.Same}'s question).
     */
    public void testHandleIdentity() {
        Object hostile = new Object() {
            @Override
            public boolean equals(Object o) {
                throw new AssertionError("the foreign object's equals was called");
            }

            @Override
            public int hashCode() {
                throw new AssertionError("the foreign object's hashCode was called");
            }
        };
        Foreign.Handle a = new Foreign.Handle(hostile, null);
        Foreign.Handle b = new Foreign.Handle(hostile, null);
        if (!a.equals(a) || a.equals(b) || a.hashCode() != System.identityHashCode(a)) {
            throw new AssertionError("a handle is not compared by identity");
        }
    }

    // --- rows 3-5: the crossing record of the bracket's level ---

    /** A goroutine whose level-1 record holds {@code kind}: {@code value}, thrown into foreign code as {@code thrown}. */
    private static G recorded(int kind, Object value, Object thrown) {
        G g = new G();
        Crossing.at(g, 1).record(kind, value, thrown);
        return g;
    }

    private static Foreign.Message throwing(RuntimeException e) {
        return () -> {
            throw e;
        };
    }

    private static RuntimeException resumed(Object r) {
        if (!(r instanceof Foreign.Resume x)) {
            throw new AssertionError("nothing resumes: " + r);
        }
        return x.unwinding();
    }

    private static void assertCleared(G g) {
        if (Crossing.peek(g, 1) != null) {
            throw new AssertionError("the record outlived its bracket");
        }
    }

    /**
     * A closed guest refuses the run's-end question (BUG-0481: the bracket's strict predicate
     * throws Truffle's {@code IllegalStateException}): the refusal travels on, and the record is
     * consumed anyway — a sticky Goexit left behind would resume at the level's next bracket.
     */
    public void testARefusedQuestionClearsTheRecord() {
        IllegalStateException refusal = new IllegalStateException("leaks outside: the guest is closed");
        G g = recorded(Crossing.GOEXIT, new RuntimeException("goexit"), null);
        Throwable got = null;
        try {
            Foreign.classify(t -> {
                throw refusal;
            }, throwing(new Thrown("a closed guest's", null)), g, 1);
        } catch (IllegalStateException e) {
            got = e;
        }
        if (got != refusal) {
            throw new AssertionError("the refusal did not travel on: " + got);
        }
        assertCleared(g);
    }

    /**
     * Row 3: a panic whose exception comes back unhandled resumes with its own value; one the
     * guest handled — it returned, or threw something else (row 6 then) — does not, and the
     * record is cleared either way. Mutation: test the record before the identity — red.
     */
    public void testPanicCrossing() {
        RuntimeException panic = new RuntimeException("the panic");
        Thrown thrown = new Thrown("go panic", null);
        G g = recorded(Crossing.PANIC, panic, thrown);
        if (resumed(Foreign.classify(NEVER, throwing(thrown), g, 1)) != panic) {
            throw new AssertionError("another value resumed");
        }
        assertCleared(g);

        g = recorded(Crossing.PANIC, panic, thrown);
        if (!"recovered".equals(Foreign.classify(NEVER, () -> "recovered", g, 1))) {
            throw new AssertionError("a handled panic changed the result");
        }
        assertCleared(g);

        g = recorded(Crossing.PANIC, panic, thrown);
        Thrown other = new Thrown("the guest's own", null);
        Foreign.Failure f = failure(Foreign.classify(NEVER, throwing(other), g, 1));
        if (f.kind() != Foreign.EXCEPTION || !"the guest's own".equals(f.message()) || f.goError() != null) {
            throw new AssertionError("the guest's exception did not win: " + f);
        }
        assertCleared(g);
    }

    /**
     * Row 4: a Goexit resumes however the call ended — a result, a refusal, any guest exception
     * — but never masks the run's end (row 1) or a fatal error (rows 8, 9).
     */
    public void testGoexitCrossing() {
        RuntimeException goexit = new RuntimeException("the Goexit");
        Thrown thrown = new Thrown("goexit", null);
        Foreign.Message[] ends = {
            () -> "swallowed",
            throwing(thrown),
            throwing(new Thrown("another", null)),
            () -> {
                throw UnsupportedMessageException.create();
            },
        };
        for (Foreign.Message end : ends) {
            G g = recorded(Crossing.GOEXIT, goexit, thrown);
            if (resumed(Foreign.classify(NEVER, end, g, 1)) != goexit) {
                throw new AssertionError("the Goexit did not resume");
            }
            assertCleared(g);
        }
        RuntimeException end = new RuntimeException("cancelled");
        G g = recorded(Crossing.GOEXIT, goexit, thrown);
        try {
            Foreign.classify(t -> t == end, throwing(end), g, 1);
            throw new AssertionError("the run's end was swallowed");
        } catch (RuntimeException e) {
            if (e != end) {
                throw e;
            }
        }
        assertCleared(g);
        OutOfMemoryError oom = new OutOfMemoryError("test");
        g = recorded(Crossing.GOEXIT, goexit, thrown);
        try {
            Foreign.classify(NEVER, () -> {
                throw oom;
            }, g, 1);
            throw new AssertionError("a fatal error was swallowed");
        } catch (OutOfMemoryError e) {
            if (e != oom) {
                throw e;
            }
        }
        assertCleared(g);
    }

    /** Row 5: the exception of a callback's error, back unhandled, is a failure that carries that error. */
    public void testErrorCrossing() {
        Object err = new Object();
        Thrown thrown = new Thrown("go error", null);
        G g = recorded(Crossing.ERROR, err, thrown);
        Foreign.Failure f = failure(Foreign.classify(NEVER, throwing(thrown), g, 1));
        if (f.kind() != Foreign.EXCEPTION || f.goError() != err || f.cause() != null) {
            throw new AssertionError("not the callback's error: " + f);
        }
        assertCleared(g);
        g = recorded(Crossing.ERROR, err, thrown);
        f = failure(Foreign.classify(NEVER, throwing(new Thrown("wrapped", thrown)), g, 1));
        if (f.goError() != null || f.cause() == null) {
            throw new AssertionError("a wrapping exception is not the error's: " + f);
        }
    }

    /**
     * Rows 3 and 5's identity: the exception that reached the bracket is the one a callback threw
     * when it is that object, or a wrapper whose crossing identity reads its serial number. Any
     * other answer — another number, no such member, an interop failure, a guest exception the
     * guest's own code threw while asked — is "not the same"; the run's end, thrown while asked,
     * goes on. Mutation: compare the identity with != — red.
     */
    public void testSameException() {
        GoPanicException x = new GoPanicException("go panic", null);
        Object[][] cases = {
            {x, true},
            {new Wrapped(x.identity()), true},
            {new Wrapped(x.identity() + 1), false},
            {new Wrapped("not a number"), false},
            {new Wrapped(null), false},
            {new Wrapped(Wrapped.UNKNOWN), false},
            {new Wrapped(new Thrown("a Proxy's trap threw", null)), false},
        };
        for (Object[] c : cases) {
            boolean got = Foreign.sameException(NEVER, (Throwable) c[0], x);
            if (got != (boolean) c[1]) {
                throw new AssertionError(c[0] + ": the same is " + got);
            }
        }
        if (Foreign.sameException(NEVER, new Wrapped(x.identity()), new Thrown("not Go's", null))) {
            throw new AssertionError("an exception Go never threw has a crossing identity");
        }
        Thrown end = new Thrown("cancelled", null);
        try {
            Foreign.sameException(t -> t == end, new Wrapped(end), x);
            throw new AssertionError("the run's end, thrown while asked, was swallowed");
        } catch (Thrown e) {
            if (e != end) {
                throw e;
            }
        }
    }

    /** Go's own interop objects — nil, the exception of a callback's failure — name Go as their language. */
    public void testGoObjectsNameGo() throws Exception {
        com.oracle.truffle.api.interop.InteropLibrary l = com.oracle.truffle.api.interop.InteropLibrary.getUncached();
        for (Object o : new Object[] {GoNil.INSTANCE, new GoPanicException("p", null), new GoRefusal("r")}) {
            if (!l.hasLanguage(o) || l.getLanguage(o) != graalgo.language.GoLanguage.class) {
                throw new AssertionError(o + " does not name Go");
            }
        }
    }

    /**
     * Records are per level: a bracket reads its own, never an outer or inner one's; a Goexit is
     * never replaced by a later callback's end at its level.
     */
    public void testRecordLevels() {
        RuntimeException panic = new RuntimeException("at level 2");
        Thrown thrown = new Thrown("go panic", null);
        G g = new G();
        Crossing.at(g, 2).record(Crossing.PANIC, panic, thrown);
        if (!(Foreign.classify(NEVER, throwing(thrown), g, 1) instanceof Foreign.Failure)) {
            throw new AssertionError("level 1 read level 2's record");
        }
        if (Crossing.peek(g, 2) == null) {
            throw new AssertionError("level 1 cleared level 2's record");
        }
        for (int level = 3; level < 40; level++) {
            if (Crossing.at(g, level) != Crossing.at(g, level) || Crossing.peek(g, level) != null) {
                throw new AssertionError("level " + level + "'s record is not one, empty record");
            }
        }
        RuntimeException goexit = new RuntimeException("goexit");
        Crossing c = Crossing.at(g, 1);
        c.record(Crossing.GOEXIT, goexit, thrown);
        c.record(Crossing.PANIC, panic, new Thrown("later", null));
        if (c.kind != Crossing.GOEXIT || c.value != goexit) {
            throw new AssertionError("a later callback replaced the Goexit");
        }
    }
}

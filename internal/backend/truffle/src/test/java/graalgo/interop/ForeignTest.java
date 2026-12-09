package graalgo.interop;

import com.oracle.truffle.api.exception.AbstractTruffleException;
import com.oracle.truffle.api.interop.ArityException;
import com.oracle.truffle.api.interop.InteropException;
import com.oracle.truffle.api.interop.InvalidArrayIndexException;
import com.oracle.truffle.api.interop.StopIterationException;
import com.oracle.truffle.api.interop.UnknownIdentifierException;
import com.oracle.truffle.api.interop.UnsupportedMessageException;
import com.oracle.truffle.api.interop.UnsupportedTypeException;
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

    private static Foreign.Failure failure(Object r) {
        if (!(r instanceof Foreign.Failure f)) {
            throw new AssertionError("not a failure: " + r);
        }
        return f;
    }

    private static Throwable thrown(Predicate<Throwable> endsRun, Throwable t) {
        try {
            Foreign.classify(endsRun, () -> {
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
        Object r = Foreign.classify(NEVER, () -> "x");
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
            Foreign.Failure f = failure(Foreign.classify(NEVER, () -> {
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
        Foreign.Failure f = failure(Foreign.classify(NEVER, () -> {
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
        for (Foreign.Failure c = failure(Foreign.classify(NEVER, () -> {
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

    /** A part that cannot be read is left out; a bug while reading it is not swallowed. */
    public void testDescribing() {
        Foreign.Failure f = failure(Foreign.classify(NEVER, () -> {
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
        Foreign.Handle a = new Foreign.Handle(hostile);
        Foreign.Handle b = new Foreign.Handle(hostile);
        if (!a.equals(a) || a.equals(b) || a.hashCode() != System.identityHashCode(a)) {
            throw new AssertionError("a handle is not compared by identity");
        }
    }
}

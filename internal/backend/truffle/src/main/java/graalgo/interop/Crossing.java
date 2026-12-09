package graalgo.interop;

import graalgo.go.runtime.G;

/**
 * The crossing record of one foreign-call bracket level (ADR-0026 §5): how a callback into Go at
 * that level ended — a panic, a {@code runtime.Goexit} or a non-nil trailing {@code error} — as
 * the raw Go value, with the exception thrown into foreign code for it. The bracket reads it when
 * its foreign call returns or throws ({@link Foreign#classify}): a panic or error resumes only if
 * the exception that reached the bracket is the one thrown for it (the guest did not handle it); a
 * Goexit resumes whatever the call ended with. The bracket clears the record when it ends.
 *
 * <p>One record per level, kept on the goroutine ({@link G#crossings}) and reused: a bracket
 * allocates nothing unless a callback at its level ends abnormally. A later callback at the same
 * level replaces a panic or error (the guest handled the earlier one); a Goexit stays.
 */
public final class Crossing {
    static final int NONE = 0;
    static final int PANIC = 1;
    static final int GOEXIT = 2;
    static final int ERROR = 3;

    int kind;
    /** The {@code GoPanic}, the {@code Goexit} or the {@code error} (an {@code Iface}). */
    Object value;
    /** The exception thrown into foreign code for {@link #value}. */
    Object thrown;

    /** The record of {@code level} (1-based) of goroutine {@code g}, made on first use. */
    static Crossing at(G g, int level) {
        Crossing[] all = g.crossings;
        if (all == null || all.length <= level) {
            Crossing[] grown = new Crossing[Math.max(4, Integer.highestOneBit(level) << 1)];
            if (all != null) {
                System.arraycopy(all, 0, grown, 0, all.length);
            }
            g.crossings = all = grown;
        }
        Crossing c = all[level];
        if (c == null) {
            c = all[level] = new Crossing();
        }
        return c;
    }

    /** The record of {@code level} if a callback at that level left one, else null. */
    static Crossing peek(G g, int level) {
        Crossing[] all = g.crossings;
        if (all == null || all.length <= level) {
            return null;
        }
        Crossing c = all[level];
        return c == null || c.kind == NONE ? null : c;
    }

    /** A callback at this level ended with {@code value}; {@code thrown} goes into foreign code. */
    void record(int kind, Object value, Object thrown) {
        if (this.kind == GOEXIT) {
            return; // a guest cannot stop a Goexit: a later callback's end does not replace it
        }
        this.kind = kind;
        this.value = value;
        this.thrown = thrown;
    }

    void clear() {
        kind = NONE;
        value = null;
        thrown = null;
    }
}

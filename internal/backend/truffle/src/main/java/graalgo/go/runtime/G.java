package graalgo.go.runtime;

import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.nodes.Node;
import graalgo.language.GoLanguage;
import graalgo.language.GoThreadSlot;

/**
 * Per-goroutine state of the new node package (truffle-design §2.5): the explicit defer chain
 * (SPEC §3.5, GG-0071) and the panic being unwound. Reached through the language's
 * {@code ContextThreadLocal} slot — never a host {@code ThreadLocal} — and only by functions
 * that defer, recover, or start a goroutine.
 */
public final class G {
    /** One deferred call: target and its already evaluated arguments (calling convention form). */
    public static class Defer {
        public final Object target;
        public final Object[] args;
        public final Defer next;

        public Defer(Object target, Object[] args, Defer next) {
            this.target = target;
            this.args = args;
            this.next = next;
        }
    }

    /**
     * The deferred calls of the range-over-func loop bodies of one loop execution (gc's
     * {@code deferrangefunc} record): it sits on the chain at the enclosing function's level,
     * below the records of the sequence function, and is run by the enclosing function in its
     * place in the chain; {@link #list} is last-in first.
     */
    public static final class RangeDefers extends Defer {
        public Defer list;

        public RangeDefers(Defer next) {
            super(null, null, next);
        }
    }

    /** Top of the defer chain; a function's own records are those above its entry mark. */
    public Defer defers;
    /**
     * The panic whose deferred calls are running, or null — also while a Goexit's deferred
     * calls run, which is what makes {@code recover()} return nil during a Goexit (GG-0070).
     */
    public GoPanic panic;

    /**
     * gc's per-goroutine runtime flags that packages reach by {@code //go:linkname}:
     * {@code crypto/fips140}'s bypass ({@code g.fipsOnlyBypass}), the FIPS service indicator
     * ({@code g.fipsIndicator}) and {@code runtime/debug.SetPanicOnFault}'s
     * ({@code g.paniconfault}).
     */
    public boolean fipsOnlyBypass;
    public byte fipsIndicator;
    public boolean panicOnFault;

    /** The estimated stack bytes of the goroutine ({@code graalgo.go.nodes.Calls}' bound). */
    public int stackBytes;

    /**
     * The crossing records of the goroutine's foreign-call bracket levels, indexed by level
     * (ADR-0026 §5); null until a callback ends abnormally.
     */
    public graalgo.interop.Crossing[] crossings;

    /**
     * The guest of the goroutine's innermost foreign-call bracket, or null for a host call or
     * outside any (ADR-0026 §3): a value foreign code hands to Go here is that guest's.
     */
    public graalgo.interop.Guest guest;

    /**
     * The guest exit a nested bracket rethrows to unwind the Go frames between it and the
     * guest's outermost bracket (ADR-0026 §5 row 2c); null when none is unwinding. A guest exit
     * that reaches a callback's frames otherwise fired in them asynchronously.
     */
    public Throwable guestExit;

    /** The goroutine running on the current thread. */
    public static G current(Node node) {
        return of(GoLanguage.get(node).threadSlot());
    }

    /**
     * The goroutine running on {@code slot}'s thread, the calling one. It follows the goroutine
     * to other carriers; the slot does not, so a caller keeps this and never the slot across
     * anything that can park or yield (BUG-0360).
     */
    public static G of(GoThreadSlot slot) {
        G g = slot.g;
        if (CompilerDirectives.injectBranchProbability(CompilerDirectives.SLOWPATH_PROBABILITY, g == null)) {
            g = new G();
            slot.g = g;
        }
        return g;
    }
}

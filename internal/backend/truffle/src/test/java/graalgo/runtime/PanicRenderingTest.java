package graalgo.runtime;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * The crash header of the shared runtime's panics ({@link PanicRendering}), gc's
 * {@code printpanics}: chains oldest first, {@code [recovered]},
 * {@code [recovered, repanicked]} and indented newlines. Each chain is built as a program
 * builds it, by deferred calls of a {@link DeferChain} that unwinds a panic.
 */
public final class PanicRenderingTest {

    /** A deferred function running {@code body} with the in-flight panic. */
    private static DeferredCall deferred(Consumer<PanicException> body) {
        return new DeferredCall(DeferredCall.Kind.FUNC) {
            @Override
            public void invoke() {
                body.accept(GoroutineState.current().panicking());
            }
        };
    }

    /** Unwinds {@code first()} through one deferred call per body; the surviving panic. */
    @SafeVarargs
    private static PanicException unwind(GoErrorValue first, Consumer<PanicException>... defers) {
        GoroutineState state = new GoroutineState();
        GoroutineState prev = GoroutineState.install(state);
        try {
            // Pushed last runs first.
            for (int i = defers.length - 1; i >= 0; i--) {
                state.deferChain().push(deferred(defers[i]));
            }
            return state.deferChain().unwindPanicking(0, PanicException.runtime(first));
        } finally {
            GoroutineState.restore(prev);
        }
    }

    private static Consumer<PanicException> panicAgain(GoErrorValue next, boolean recoverFirst) {
        return inFlight -> {
            if (recoverFirst) {
                inFlight.markRecovered();
            }
            throw PanicException.runtime(next);
        };
    }

    private static void check(String want, PanicException p) {
        String got = PanicRendering.renderPanicChain(p);
        if (!want.equals(got)) {
            throw new AssertionError("header: want " + want.replace("\n", "\\n")
                    + " got " + got.replace("\n", "\\n"));
        }
    }

    public void testSinglePanicAndItsLine() {
        PanicException p = PanicException.runtime(GoErrors.plain("close of closed channel"));
        check("panic: close of closed channel\n", p);
        if (!"panic: close of closed channel".equals(PanicRendering.renderPanicLine(p))
                || !"runtime.plainError".equals(p.typeName()) || p.plainString() != null) {
            throw new AssertionError("line, type or string of a runtime panic: "
                    + PanicRendering.renderPanicLine(p) + " " + p.typeName() + " " + p.plainString());
        }
    }

    public void testNewlinesAreIndented() {
        check("panic: a\n\tb\n\t\n\tc\n", PanicException.runtime(GoErrors.plain("a\nb\n\nc")));
    }

    public void testNestedPanicsPrintOldestFirst() {
        GoErrorValue second = GoErrors.plain("second");
        GoErrorValue third = GoErrors.plain("third");
        check("panic: first\n\tpanic: second\n\tpanic: third\n",
                unwind(GoErrors.plain("first"), panicAgain(second, false), panicAgain(third, false)));
        check("panic: first [recovered]\n\tpanic: second\n",
                unwind(GoErrors.plain("first"), panicAgain(second, true)));
    }

    public void testRepanickedValuePrintsOnce() {
        GoErrorValue v = GoErrors.plain("again");
        check("panic: again [recovered, repanicked]\n", unwind(v, panicAgain(v, true)));
        // Another value of the same text is not the same value.
        check("panic: again [recovered]\n\tpanic: again\n",
                unwind(v, panicAgain(GoErrors.plain("again"), true)));
        // BUG-0140: only the re-raise is skipped; a panic raised after it still prints.
        check("panic: again [recovered, repanicked]\n\tpanic: later\n",
                unwind(v, panicAgain(v, true), panicAgain(GoErrors.plain("later"), false)));
    }

    public void testRecoveredPanicStopsTheUnwind() {
        List<PanicException> seen = new ArrayList<>();
        PanicException left = unwind(GoErrors.plain("gone"), p -> {
            seen.add(p);
            p.markRecovered();
        });
        if (left != null || seen.size() != 1 || !seen.get(0).isRecovered()) {
            throw new AssertionError("recovery: " + left + " " + seen);
        }
    }
}

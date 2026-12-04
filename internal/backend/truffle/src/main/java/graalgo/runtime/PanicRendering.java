package graalgo.runtime;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;

/**
 * The crash report header of an uncaught panic (M5, WS F), gc's {@code preprintpanics} +
 * {@code printpanics} (runtime/panic.go). Each panic's value renders itself
 * ({@link PanicException#printedValue}).
 */
public final class PanicRendering {
    private PanicRendering() {}

    /**
     * Renders the crash header for an uncaught panic chain: the oldest panic first, each later
     * one on its own line indented by a tab; recovered panics marked {@code [recovered]}; a
     * panic re-raised with the identical value printed once, as
     * {@code [recovered, repanicked]}. Must run on the panicking goroutine (printing a value
     * may run Go methods). Ends with a newline.
     */
    @TruffleBoundary
    public static String renderPanicChain(PanicException top) {
        java.util.List<PanicException> chain = new java.util.ArrayList<>();
        for (PanicException p = top; p != null; p = p.link()) {
            chain.add(p); // newest first
        }
        int n = chain.size();
        boolean[] repanicked = new boolean[n];
        String[] text = new String[n];
        for (int i = 0; i < n; i++) {
            if (i + 1 < n && chain.get(i).raisesSameValue(chain.get(i + 1))) {
                repanicked[i + 1] = true;
                continue;
            }
            text[i] = chain.get(i).printedValue();
        }
        StringBuilder sb = new StringBuilder();
        // printpanics recursion, unrolled from the oldest panic.
        for (int i = n - 1; i >= 0; i--) {
            if (i < n - 1) {
                if (repanicked[i + 1]) {
                    continue; // gc: the re-raise of a repanicked value is not printed
                }
                sb.append('\t');
            }
            PanicException p = chain.get(i);
            sb.append("panic: ").append(text[i]);
            if (p.isRecovered() && repanicked[i]) {
                sb.append(" [recovered, repanicked]");
            } else if (p.isRecovered()) {
                sb.append(" [recovered]");
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    /** The header line of one panic: {@code panic: <value>}. */
    @TruffleBoundary
    public static String renderPanicLine(PanicException p) {
        return "panic: " + p.printedValue();
    }

    /**
     * Replaces {@code \n} with {@code \n\t} so the traceback stays
     * unambiguously parseable (runtime/error.go {@code printindented}).
     */
    @TruffleBoundary
    public static String printIndented(String s) {
        int i = s.indexOf('\n');
        if (i < 0) {
            return s;
        }
        StringBuilder sb = new StringBuilder(s.length() + 8);
        int start = 0;
        while (i >= 0) {
            sb.append(s, start, i + 1).append('\t');
            start = i + 1;
            i = s.indexOf('\n', start);
        }
        sb.append(s, start, s.length());
        return sb.toString();
    }
}

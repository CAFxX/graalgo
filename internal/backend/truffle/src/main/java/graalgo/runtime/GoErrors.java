package graalgo.runtime;

/**
 * gc-exact runtime panic values (M5, WS F).
 *
 * <p>Ports the panic constructors from go1.27.1's runtime/panic.go and the
 * {@code boundsError} formats from runtime/error.go, so every converted
 * {@code GoPanic} site (index, slice, nil-map write, nil deref, divide by
 * zero, negative shift, interface conversion) produces the exact gc value.
 *
 * <p>Bounds checks mirror gc's ssagen check order (see {@code slice()} in
 * cmd/compile/internal/ssagen/ssa.go): the high/max bound is checked
 * against length/capacity before the low bound is checked against the high
 * bound. The {@link BoundsCode} formats are verbatim from
 * {@code boundsErrorFmts}/{@code boundsNegErrorFmts}.
 */
public final class GoErrors {
    private GoErrors() {}

    /** Mirrors abi.BoundsKind; formats verbatim from runtime/error.go. */
    public enum BoundsCode {
        INDEX("index out of range [%x] with length %y", "index out of range [%x]"),
        SLICE_ALEN("slice bounds out of range [:%x] with length %y", "slice bounds out of range [:%x]"),
        SLICE_ACAP("slice bounds out of range [:%x] with capacity %y", "slice bounds out of range [:%x]"),
        SLICE_B("slice bounds out of range [%x:%y]", "slice bounds out of range [%x:]"),
        SLICE3_ALEN("slice bounds out of range [::%x] with length %y", "slice bounds out of range [::%x]"),
        SLICE3_ACAP("slice bounds out of range [::%x] with capacity %y", "slice bounds out of range [::%x]"),
        SLICE3_B("slice bounds out of range [:%x:%y]", "slice bounds out of range [:%x:]"),
        SLICE3_C("slice bounds out of range [%x:%y:]", "slice bounds out of range [%x::]"),
        CONVERT("cannot convert slice with length %x to array or pointer to array with length %y",
                "cannot convert slice with length %x to array or pointer to array with length %y");

        final String fmt;
        final String negFmt;

        BoundsCode(String fmt, String negFmt) {
            this.fmt = fmt;
            this.negFmt = negFmt;
        }
    }

    /**
     * Renders a {@code boundsError}: {@code x} is rendered signed or
     * unsigned per {@code signed}; a negative signed {@code x} selects the
     * overriding negative format (which omits {@code y}); {@code y} always
     * renders signed (it is a length/capacity).
     */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public static GoErrorValue bounds(BoundsCode code, long x, long y, boolean signed) {
        String xs = signed ? Long.toString(x) : Long.toUnsignedString(x);
        String msg;
        if (signed && x < 0) {
            msg = code.negFmt.replace("%x", xs);
        } else {
            msg = code.fmt.replace("%x", xs).replace("%y", Long.toString(y));
        }
        return new GoErrorValue("runtime error: " + msg, false, "runtime.boundsError");
    }

    /**
     * A gc {@code runtime.plainError}: a runtime error whose
     * {@code Error()} text has no {@code "runtime error: "} prefix (channel
     * misuse, nil-map writes, makechan size errors). Implements
     * {@code runtime.Error} like every runtime panic value.
     */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public static GoErrorValue plain(String s) {
        return new GoErrorValue(s, false, "runtime.plainError");
    }

    /** Assignment to an entry in a nil map. */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public static GoErrorValue assignmentToNilMap() {
        // gc's plainError: Error() has no "runtime error: " prefix.
        String s = "assignment to entry in nil map";
        return new GoErrorValue(s, false, "runtime.plainError");
    }

    /** Nil pointer/map/... dereference (adds the SIGSEGV traceback line). */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public static GoErrorValue nilDereference() {
        // gc's errorString: Error() prepends "runtime error: ".
        String s = "invalid memory address or nil pointer dereference";
        return new GoErrorValue("runtime error: " + s, true, "runtime.errorString");
    }

    /** Integer divide by zero. */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public static GoErrorValue integerDivideByZero() {
        String s = "integer divide by zero";
        return new GoErrorValue("runtime error: " + s, false, "runtime.errorString");
    }

    /** Negative shift amount. */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public static GoErrorValue negativeShift() {
        String s = "negative shift amount";
        return new GoErrorValue("runtime error: " + s, false, "runtime.errorString");
    }

    /**
     * PKG-039: gc's range-over-func iterator-misuse panics
     * ({@code runtime.panicrangestate}): {@code runtime.errorString}
     * values, whose {@code Error()} prepends {@code "runtime error: "},
     * e.g. {@code "runtime error: range function continued iteration
     * after whole loop exit"}.
     */
    @com.oracle.truffle.api.CompilerDirectives.TruffleBoundary
    public static GoErrorValue rangeState(String msg) {
        return new GoErrorValue("runtime error: " + msg, false, "runtime.errorString");
    }
}

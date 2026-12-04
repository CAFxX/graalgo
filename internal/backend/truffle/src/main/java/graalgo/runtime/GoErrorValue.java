package graalgo.runtime;

/**
 * A Go runtime error carried by a panic: the {@code Error()} text, as gc's
 * {@code preprintpanics} leaves it (with any {@code "runtime error: "} prefix gc's
 * implementations prepend), whether the crash prints the signal line, and gc's {@code %T} name,
 * which the node package maps to the runtime's error types.
 */
public final class GoErrorValue {
    private final String errorString;
    private final boolean signalSegv;
    private final String typeName;

    /**
     * @param errorString the full {@code Error()} text
     * @param signalSegv  true for nil-pointer dereferences
     * @param typeName    gc's {@code %T} name, or null if unknown
     */
    public GoErrorValue(String errorString, boolean signalSegv, String typeName) {
        if (errorString == null) {
            throw new IllegalArgumentException("errorString must not be null");
        }
        this.errorString = errorString;
        this.signalSegv = signalSegv;
        this.typeName = typeName;
    }

    /** The {@code Error()} text, as gc's preprintpanics would substitute it. */
    public String errorString() {
        return errorString;
    }

    /** Whether the crash prints the {@code [signal SIGSEGV: ...]} line. */
    public boolean signalSegv() {
        return signalSegv;
    }

    /** gc's {@code %T} name for this panic value, or null if unknown. */
    public String typeName() {
        return typeName;
    }

    @Override
    public String toString() {
        return "GoErrorValue{" + errorString + "}";
    }
}

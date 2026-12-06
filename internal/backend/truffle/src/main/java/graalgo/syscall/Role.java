package graalgo.syscall;

/**
 * What one argument word of a system call is (internal/toolexec/syscalls/table.txt): an
 * integer, a pointer to NUL-terminated bytes, a pointer to a byte buffer whose length is
 * another argument (or the 32-bit value another argument points to), or a pointer to one pointer-free Go value of a fixed size (a struct role).
 * The only size a role states is a struct role's, which the table gate checks against the Go
 * type at every standard-library site; buffer lengths are argument values, and every range is
 * bounded by the Go object the pointer points into.
 */
final class Role {
    static final int K_VAL = 0, K_CSTR = 1, K_BYTES = 2, K_STRUCT = 3;

    static final Role VAL = new Role(K_VAL, -1, false, false);
    static final Role CSTR = new Role(K_CSTR, -1, false, false);

    final int kind;
    /** Bytes: the 0-based index of the length argument. */
    final int lenArg;
    /** Bytes: the kernel writes the buffer (copied back after the call). */
    final boolean out;
    /** Bytes out: the kernel fills only as many bytes as the call returns. */
    final boolean filledResult;
    /**
     * Bytes: the length is not the value of argument {@link #lenArg} but the 32-bit value the
     * struct role there designates (getsockopt's {@code optlen}).
     */
    final boolean lenIndirect;
    /** Struct: the size of the value in bytes. */
    final long size;
    /** Sel: the only values the executor accepts; null for every other role. */
    long[] allowed;

    private Role(int kind, int lenArg, boolean out, boolean filledResult, boolean lenIndirect, long size) {
        this.kind = kind;
        this.lenArg = lenArg;
        this.out = out;
        this.filledResult = filledResult;
        this.lenIndirect = lenIndirect;
        this.size = size;
    }

    private Role(int kind, int lenArg, boolean out, boolean filledResult) {
        this(kind, lenArg, out, filledResult, false, 0);
    }

    static Role bytes(int lenArg, boolean out, boolean filledResult) {
        return new Role(K_BYTES, lenArg, out, filledResult);
    }

    /** A buffer whose length is the 32-bit value the (struct) argument {@code lenArg} points to. */
    static Role bytesIndirect(int lenArg, boolean out) {
        return new Role(K_BYTES, lenArg, out, false, true, 0);
    }

    /**
     * A value that selects what the call's other words mean (fcntl's command): the executor
     * runs the call only for the listed values.
     */
    static Role sel(long... allowed) {
        Role r = new Role(K_VAL, -1, false, false);
        r.allowed = allowed;
        return r;
    }

    /** A pointer to a pointer-free value of {@code size} bytes; {@code out}: the kernel writes it. */
    static Role struct(long size, boolean out) {
        return new Role(K_STRUCT, -1, out, false, false, size);
    }
}

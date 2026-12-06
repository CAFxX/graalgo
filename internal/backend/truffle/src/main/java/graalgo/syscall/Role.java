package graalgo.syscall;

/**
 * What one argument word of a system call is (internal/toolexec/syscalls/table.txt): an
 * integer, a pointer to NUL-terminated bytes, a pointer to a byte buffer whose length is
 * another argument (or the 32-bit value another argument points to), or a pointer to one pointer-free Go value of a fixed size (a struct role).
 * An iov role points to an array of {@code syscall.Iovec} (the count is another argument), a
 * msghdr role to a {@code syscall.Msghdr}: Go objects that hold pointers to other Go objects,
 * translated by their layout ({@link Part}).
 * The sizes a role states are a struct role's and an array role's element size, which the table
 * gate checks against the Go type at every standard-library site; buffer lengths and element
 * counts are argument values, and every range is bounded by the Go object the pointer points into.
 */
final class Role {
    static final int K_VAL = 0, K_CSTR = 1, K_BYTES = 2, K_STRUCT = 3, K_IOV = 4, K_MSGHDR = 5;

    static final Role VAL = new Role(K_VAL, -1, false, false);
    /**
     * A value that is a descriptor of the program: passed to the kernel as {@link #VAL} is, except
     * that the executor can recognise it (a program's standard descriptors are routed to its context).
     */
    static final Role FD = new Role();
    static final Role CSTR = new Role(K_CSTR, -1, false, false);

    final int kind;
    /** True only for {@link #FD}, whose kind is {@link #K_VAL}. */
    final boolean fd;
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
    /** Bytes: the size of an element when the length argument counts elements (getgroups), else 1. */
    final long scale;
    /** Struct: the size of the value in bytes. */
    final long size;
    /** Sel: the only values the executor accepts; null for every other role. */
    long[] allowed;
    /** Struct out: the kernel writes it also when the call fails with EINTR. */
    final boolean outOnEintr;

    private Role(int kind, int lenArg, boolean out, boolean filledResult, boolean lenIndirect, long size) {
        this(kind, lenArg, out, filledResult, lenIndirect, size, 1, false);
    }

    private Role(int kind, int lenArg, boolean out, boolean filledResult, boolean lenIndirect, long size, long scale,
            boolean outOnEintr) {
        this.fd = false;
        this.outOnEintr = outOnEintr;
        this.scale = scale;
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

    /** {@link #FD}. */
    private Role() {
        this.fd = true;
        this.kind = K_VAL;
        this.lenArg = -1;
        this.out = false;
        this.filledResult = false;
        this.lenIndirect = false;
        this.scale = 1;
        this.size = 0;
        this.outOnEintr = false;
    }

    static Role bytes(int lenArg, boolean out, boolean filledResult) {
        return new Role(K_BYTES, lenArg, out, filledResult);
    }

    /** {@code lenArg} elements of {@code scale} bytes each; the kernel writes all of them when {@code out}. */
    static Role array(int lenArg, long scale, boolean out) {
        return new Role(K_BYTES, lenArg, out, false, false, 0, scale, false);
    }

    /** An array of {@code syscall.Iovec} counted by argument {@code lenArg}; {@code out}: the kernel writes the buffers. */
    static Role iov(int lenArg, boolean out) {
        return new Role(K_IOV, lenArg, out, false);
    }

    /** A {@code syscall.Msghdr}; {@code out}: the kernel writes the buffers, name length, control length and flags. */
    static Role msghdr(boolean out) {
        return new Role(K_MSGHDR, -1, out, false);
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

    /** An out struct role the kernel also writes when the call is interrupted (nanosleep's {@code rem}). */
    static Role structOnEintr(long size) {
        return new Role(K_STRUCT, -1, true, false, false, size, 1, true);
    }

    /** A pointer to a pointer-free value of {@code size} bytes; {@code out}: the kernel writes it. */
    static Role struct(long size, boolean out) {
        return new Role(K_STRUCT, -1, out, false, false, size);
    }
}

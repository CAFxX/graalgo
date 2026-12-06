package graalgo.syscall;

/** One system call of the role table: number, name, the may-block bit and the argument roles. */
final class Entry {
    final int nr;
    final String name;
    /** May block indefinitely: the executor releases the scheduler slot and leaves the carrier pool. */
    final boolean mayBlock;
    /**
     * For a may-block transfer on the descriptor a1: 'r' or 'w', the readiness with which the
     * call returns without waiting (the executor polls for it and then runs inline); 0: none.
     */
    final int ready;
    /** With {@link #ready}: the index of the transfer length argument; -1 when the call has no buffer or no readiness. */
    final int lenArg;
    /** The transfer is spread over several buffers: a write is never taken for one that fits a pipe. */
    final boolean sizeUnknown;
    final Role[] roles;
    /**
     * The order in which the executor resolves the roles: a buffer sized by another argument's
     * pointee ({@link Role#lenIndirect}) after the argument that holds the size.
     */
    final int[] order;
    /** Not implemented: the executor answers ENOSYS without entering the kernel. */
    final boolean enosys;
    /**
     * A number with several lines in the table: the variants, selected by the word at {@link
     * #selector} (the sel role they all have there); null for a plain entry, whose own fields
     * then say everything.
     */
    final Entry[] variants;
    final int selector;

    Entry(int nr, String name, boolean mayBlock, int ready, Role[] roles) {
        this(nr, name, mayBlock, ready, roles, false);
    }

    static Entry enosys(int nr, String name) {
        return new Entry(nr, name, false, 0, new Role[0], true);
    }

    /** The entry of a number whose argument roles depend on the word {@code selector} (table.txt: variants). */
    static Entry variants(int nr, String name, int selector, Entry... variants) {
        return new Entry(nr, name, selector, variants);
    }

    private Entry(int nr, String name, int selector, Entry[] variants) {
        this.nr = nr;
        this.name = name;
        this.selector = selector;
        this.variants = variants;
        this.enosys = false;
        this.mayBlock = false;
        this.ready = 0;
        this.lenArg = -1;
        this.sizeUnknown = false;
        this.roles = new Role[0];
        this.order = new int[0];
    }

    /** The variant whose selector lists {@code a[selector]}, or null when none does. */
    Entry pick(long[] a) {
        for (Entry v : variants) {
            for (long x : v.roles[selector].allowed) {
                if (x == a[selector]) {
                    return v;
                }
            }
        }
        return null;
    }

    private Entry(int nr, String name, boolean mayBlock, int ready, Role[] roles, boolean enosys) {
        this.variants = null;
        this.selector = -1;
        this.enosys = enosys;
        this.nr = nr;
        this.name = name;
        this.mayBlock = mayBlock;
        this.ready = ready;
        int len = -1;
        boolean unknown = false;
        for (Role r : roles) {
            if (r.kind == Role.K_IOV || r.kind == Role.K_MSGHDR) {
                unknown = true; // the transfer is the sum of buffers only the executor sees
                break;
            }
            if (r.kind == Role.K_BYTES) {
                len = r.lenArg; // the first buffer is the transfer (sendto's address comes after its data)
                break;
            }
        }
        this.lenArg = ready != 0 ? len : -1;
        this.sizeUnknown = unknown;
        this.roles = roles;
        this.order = resolutionOrder(roles);
    }

    private static int[] resolutionOrder(Role[] roles) {
        int[] order = new int[roles.length];
        int k = 0;
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < roles.length; i++) {
                if (roles[i].lenIndirect == (pass == 1)) {
                    order[k++] = i;
                }
            }
        }
        return order;
    }
}

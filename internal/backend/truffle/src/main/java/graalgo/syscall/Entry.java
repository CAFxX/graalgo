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
    /** With {@link #ready}: the index of the transfer length argument; -1 otherwise. */
    final int lenArg;
    final Role[] roles;
    /** Not implemented: the executor answers ENOSYS without entering the kernel. */
    final boolean enosys;

    Entry(int nr, String name, boolean mayBlock, int ready, Role[] roles) {
        this(nr, name, mayBlock, ready, roles, false);
    }

    static Entry enosys(int nr, String name) {
        return new Entry(nr, name, false, 0, new Role[0], true);
    }

    private Entry(int nr, String name, boolean mayBlock, int ready, Role[] roles, boolean enosys) {
        this.enosys = enosys;
        this.nr = nr;
        this.name = name;
        this.mayBlock = mayBlock;
        this.ready = ready;
        int len = -1;
        for (Role r : roles) {
            if (r.kind == Role.K_BYTES) {
                len = r.lenArg;
            }
        }
        this.lenArg = ready != 0 ? len : -1;
        this.roles = roles;
    }
}

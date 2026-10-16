package graalgo.p3reflect;

/**
 * A typed data-pointer referent for real reflect's {@code Value.ptr}
 * (real-reflect Phase 3, item 5; see
 * {@code docs/dev/real-reflect-mem-primitives.md}).
 *
 * <p>Real reflect navigates the data pointer with {@code add(ptr, offset,
 * whySafe)} (pointer arithmetic over the handle model). The byte offset is
 * only interpretable with the referent's type, which the opaque handle
 * does not carry — so {@code Value} constructors intern a
 * {@code ReflectData} holding both the storage and the type token. The
 * {@code memload}/{@code memstore}/{@code memadd} primitives resolve the
 * handle and operate through this carrier.
 *
 * <p>Built against the frozen {@link graalgo.p3unsafe.UnsafeTable} contract
 * (owned by the unsafe worker): this is a new referent shape the table
 * holds as "any other object" — the table itself is untouched.
 */
public final class ReflectData {
    /**
     * The storage: a {@link ReflectRefs.Cell} for addressable variables
     * (stores propagate to the variable), or the D5-boxed value for
     * unaddressable data.
     */
    public Object storage;

    /** The graalgo type-table token of the pointed-to type. */
    public final long typeTok;

    public ReflectData(Object storage, long typeTok) {
        this.storage = storage;
        this.typeTok = typeTok;
    }
}

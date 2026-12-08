package graalgo.language;

/**
 * Per-(context, thread) slot — the {@code M} of truffle-design §2.5: the
 * state of the goroutine currently running on this thread. Reached through
 * {@link GoLanguage}'s {@code ContextThreadLocal}, which partial evaluation
 * reads without a host {@code ThreadLocal} lookup or a boundary call.
 *
 * <p>The slot is the carrier thread's, not the goroutine's: a reference to it is stale after
 * anything that can park or yield (the goroutine may resume on another carrier, BUG-0360).
 */
public final class GoThreadSlot {
    /** SchedulerCore.pollEpoch() at this thread's last full poll (Safepoint.poll(Node)). */
    public int pollEpoch = -1;
    /** The goroutine state of the bundle node package (graalgo.go), created on first use. */
    public graalgo.go.runtime.G g;
}

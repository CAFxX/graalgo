package graalgo.go.runtime;

import com.oracle.truffle.api.CompilerDirectives;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.CompilerDirectives.CompilationFinal;
import com.oracle.truffle.api.nodes.ExplodeLoop;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.profiles.BranchProfile;
import graalgo.go.types.GoType;
import graalgo.go.values.Flat;
import java.util.Arrays;

/**
 * The conversions of one site to one pointee type: {@code (*U)(p)} of an {@code unsafe.Pointer}
 * ({@code Unsafes.ToPtr}) and the typed pointer a view load produces ({@code Mem.LoadRef}). In
 * compiled code a bounded list of {@link PtrConv} plans answers the keys the site has seen, with no
 * boundary call and no walk of the leaf tables; any other operand takes the generic path
 * ({@link Unsafe#convert}, which also raises the checkptr fatal errors).
 *
 * <p>Specialization is monotonic: a plan is appended (after an invalidation) when the generic path
 * answered an operand no plan covered, until {@link #PLANS} are kept or {@link #GIVE_UP}
 * operands were found to have none; from then on a miss is only the generic path.
 */
public final class PtrConvCache {
    /**
     * Plans per site. A site sees few distinct (referent type, position) keys: a view into a
     * backing store is one key for every element. A site that sees more is megamorphic.
     */
    public static final int PLANS = 8;

    /** Operands without a plan (positions no plan covers) after which a site stops trying. */
    static final int GIVE_UP = 32;

    private static final PtrConv[] NONE = new PtrConv[0];

    private final GoType pointee;
    private final boolean sliced;
    @CompilationFinal(dimensions = 1) private PtrConv[] plans = NONE;
    @CompilationFinal private boolean recording = true;
    /**
     * The referent type of the last identity conversion ({@link PtrConv#isIdentity}): a site that
     * keeps seeing one type of descriptor answers with one load and one compare. Not a
     * compilation constant (a plain field a racing thread may overwrite with another type that
     * is also an identity), so it never invalidates.
     */
    private GoType identityType;
    /** Only read and written on the slow path, under the site's lock ({@link #record}). */
    private int unplanned;
    private final BranchProfile slow = BranchProfile.create();

    /**
     * {@code sliced}: the conversion is the operand of a slice expression,
     * {@code (*[N]T)(p)[lo:hi:max]}. gc's checkptr then checks the elements the slice takes
     * instead of the whole array type (cmd/compile walkCheckPtrAlignment), which is how
     * {@code internal/abi} reaches a descriptor's method and parameter arrays through
     * {@code *[1<<16]T}: the array may overrun the referent.
     */
    public PtrConvCache(GoType pointee, boolean sliced) {
        this.pointee = pointee;
        this.sliced = sliced;
    }

    /** {@code (*U)(p)}: nil and words that are no pointer into a flat object (a type word) convert to themselves. */
    @ExplodeLoop
    public Object convert(Node node, Object p) {
        if (!Unsafe.isFlatPointer(p) || p instanceof Flat f && f.type == identityType && identityType != null) {
            return p;
        }
        for (PtrConv c : plans) {
            Object r = c.apply(p);
            if (r != PtrConv.MISS) {
                return r;
            }
        }
        slow.enter();
        return miss(node, p);
    }

    private Object miss(Node node, Object p) {
        if (PtrConv.isIdentity(p, pointee)) {
            identityType = ((Flat) p).type;
            return p;
        }
        Object q = sliced ? Unsafe.convertSliced(node, p, pointee) : Unsafe.convert(node, p, pointee);
        if (!recording) {
            return q;
        }
        PtrConv c = PtrConv.build(p, q, pointee, sliced);
        if (c != null || unplanned + 1 >= GIVE_UP) {
            // The state compiled code folded (plans, recording) may change: invalidate first. A
            // stale read of the counter only skips or repeats an invalidation: record() decides.
            CompilerDirectives.transferToInterpreterAndInvalidate();
        }
        record(p, c);
        return q;
    }

    /**
     * Records the plan {@code c} built for {@code p} ({@code null}: none exists for it). A site
     * is shared by every goroutine running its code, concurrently in thread mode, so the update
     * of {@link #plans}, {@link #recording} and {@link #unplanned} is one critical section (the
     * slow path only): lost plans, one key kept twice and the torn read of a plan array that
     * grew between {@code copyOf} and the store of its new element (BUG-0290) all came from
     * racing unguarded. A plan that a racing thread recorded since this one missed is not
     * recorded again. The caller has deoptimized first.
     */
    @TruffleBoundary
    private synchronized void record(Object p, PtrConv c) {
        if (!recording) {
            return;
        }
        PtrConv[] cur = plans;
        if (c != null) {
            for (PtrConv kept : cur) {
                if (kept.apply(p) != PtrConv.MISS) {
                    return;
                }
            }
            PtrConv[] n = Arrays.copyOf(cur, cur.length + 1);
            n[cur.length] = c;
            plans = n;
            recording = n.length < PLANS;
        } else if (++unplanned >= GIVE_UP) {
            recording = false;
        }
    }

    /** The plans kept (tests). */
    int planCount() {
        return plans.length;
    }

    /** Whether the site still records plans (tests). */
    boolean isRecording() {
        return recording;
    }
}

package graalgo.runtime;

// verifies: GG-0020 (WS G: freeze v2 signature verification)
import graalgo.test.FrozenSignatures;
import graalgo.test.FrozenSignatures.Sig;
import java.util.ArrayList;
import java.util.List;

import static graalgo.test.FrozenSignatures.cl;

/**
 * Verifies the GG-0020 freeze v2 signatures of the shared runtime via reflection
 * (verifies: GG-0020).
 *
 * <p>Each frozen signature from {@code docs/freeze-stub.md} and
 * {@code INTERFACE_FREEZE.md} is checked for existence with the exact
 * parameter types <em>and</em> return type, plus the public/static shape.
 * This test fails if a frozen signature is renamed, retyped (params or
 * return), or removed without a cross-workstream review. v1's part of the
 * freeze (its value model, intrinsics and node protocol) is
 * {@code graalgo.frontend.V1FreezeSignatureTest}.
 */
public final class FreezeSignatureTest {
    private static final List<Sig> FROZEN = new ArrayList<>();

    static {
        // Timers.
        FROZEN.add(new Sig(Timers.class.getName(), "nanotime", new Class<?>[]{},
            long.class));
        FROZEN.add(new Sig(Timers.class.getName(), "sleep", new Class<?>[]{long.class},
            void.class));

        // Netpoll.
        FROZEN.add(new Sig(Netpoll.class.getName(), "init", new Class<?>[]{},
            void.class));
        FROZEN.add(new Sig(Netpoll.class.getName(), "open",
            new Class<?>[]{int.class, int.class}, long.class));
        FROZEN.add(new Sig(Netpoll.class.getName(), "close", new Class<?>[]{int.class},
            void.class));

        // ChanOps.
        FROZEN.add(new Sig(ChanOps.class.getName(), "send",
            new Class<?>[]{ChanOps.Chan.class, Object.class}, void.class));
        FROZEN.add(new Sig(ChanOps.class.getName(), "recv",
            new Class<?>[]{ChanOps.Chan.class}, Object.class));
        FROZEN.add(new Sig(ChanOps.class.getName(), "close",
            new Class<?>[]{ChanOps.Chan.class}, void.class));

        // M5 runtime surface (INTERFACE_FREEZE.md §3.4, from freeze-stub.md).
        Class<?> goErr = cl("graalgo.runtime.GoErrorValue");
        Class<?> boundsCode = cl("graalgo.runtime.GoErrors$BoundsCode");
        FROZEN.add(new Sig("graalgo.runtime.GoErrors", "bounds",
            new Class<?>[]{boundsCode, long.class, long.class, boolean.class}, goErr));
        FROZEN.add(new Sig("graalgo.runtime.GoErrors", "indexOutOfRange",
            new Class<?>[]{long.class, long.class, boolean.class}, goErr));
        FROZEN.add(new Sig("graalgo.runtime.GoErrors", "assignmentToNilMap",
            new Class<?>[]{}, goErr));
        FROZEN.add(new Sig("graalgo.runtime.GoErrors", "nilDereference",
            new Class<?>[]{}, goErr));
        FROZEN.add(new Sig("graalgo.runtime.GoErrors", "integerDivideByZero",
            new Class<?>[]{}, goErr));
        FROZEN.add(new Sig("graalgo.runtime.GoErrors", "negativeShift",
            new Class<?>[]{}, goErr));
        FROZEN.add(new Sig("graalgo.runtime.GoErrors", "interfaceConversion",
            new Class<?>[]{String.class, String.class, String.class}, goErr));
        Class<?> deferredCall = cl("graalgo.runtime.DeferredCall");
        Class<?> panicExc = cl("graalgo.runtime.PanicException");
        FROZEN.add(new Sig("graalgo.runtime.DeferChain", "push",
            new Class<?>[]{deferredCall}, void.class, false));
        FROZEN.add(new Sig("graalgo.runtime.DeferChain", "runAll",
            new Class<?>[]{}, void.class, false));
        FROZEN.add(new Sig("graalgo.runtime.DeferChain", "unwindReturning",
            new Class<?>[]{int.class}, void.class, false));
        FROZEN.add(new Sig("graalgo.runtime.DeferChain", "unwindPanicking",
            new Class<?>[]{int.class, panicExc}, panicExc, false));
        FROZEN.add(new Sig("graalgo.runtime.DeferChain", "unwindGoexiting",
            new Class<?>[]{int.class}, void.class, false));
        FROZEN.add(new Sig("graalgo.runtime.Goexit", "goexit",
            new Class<?>[]{}, void.class));

        // M9 (INTERFACE_FREEZE.md §3.4): call entry points.
        FROZEN.add(new Sig("graalgo.runtime.Runtime", "println",
            new Class<?>[]{String.class}, void.class));
        FROZEN.add(new Sig("graalgo.safepoint.Safepoint", "poll",
            new Class<?>[]{}, void.class));
    }

    /** Classes that must exist as public types on the frozen boundary. */
    private static final List<String> FROZEN_CLASSES =
            List.of("graalgo.runtime.DeferredCall", "graalgo.runtime.GoroutineState");

    public void testFrozenSignatures() {
        List<String> missing = FrozenSignatures.missing(FROZEN, FROZEN_CLASSES, List.of());
        if (!missing.isEmpty()) {
            throw new AssertionError("frozen signatures missing/changed:\n"
                + String.join("\n", missing));
        }
        System.out.println("  (freeze v2, shared: " + FROZEN.size() + " signatures + "
            + FROZEN_CLASSES.size() + " classes verified)");
    }
}

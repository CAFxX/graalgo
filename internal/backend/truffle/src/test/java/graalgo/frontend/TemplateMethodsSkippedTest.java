package graalgo.frontend;

import graalgo.values.GoInterface;
import graalgo.values.GoKind;
import graalgo.values.GoTypeDescriptor;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * E-P1-1: the template-methods-skipped sentinel must not condemn an
 * assertion the wire method table can already decide. A generic
 * instantiation's monomorphized non-generic methods are present in its
 * implkey set alongside the sentinel, so an assertion to an interface
 * requiring only those holds; the named P3-M3 scope error fires only
 * when a required implkey is missing (undecidable: it may be a skipped
 * template method). The boxing half of the same scoping is covered
 * end-to-end by the gn12 generics corpus program.
 */
public final class TemplateMethodsSkippedTest {

    private static final String GET = "Get\u0000func()(int)";
    private static final String MISSING = "Missing\u0000func()(int)";

    private static GoInterface boxed(String dynamicName) {
        return new GoInterface(
                new GoTypeDescriptor(dynamicName, GoKind.STRUCT, false), new Object(), null);
    }

    private static GoTypeDescriptor asserted() {
        return new GoTypeDescriptor("main.Getter", GoKind.INTERFACE, false);
    }

    /** Positive: required method present alongside the sentinel — holds. */
    public void testAssertionHoldsWhenRequiredMethodPresent() {
        Map<String, Set<String>> sets = Map.of("main.S[int]",
                Set.of(GET, NodeFactory.TEMPLATE_METHODS_SKIPPED));
        if (!TypeAssertNode.holds(boxed("main.S[int]"), asserted(), List.of(GET), sets)) {
            throw new AssertionError("assertion must hold: Get is in the wire method table");
        }
    }

    /**
     * Negative: required method missing and the sentinel present — the
     * outcome is undecidable from the wire table, so the named P3-M3
     * scope error must still fire (never a bare false).
     */
    public void testAssertionScopeErrorsWhenRequiredMethodMissing() {
        Map<String, Set<String>> sets = Map.of("main.S[int]",
                Set.of(GET, NodeFactory.TEMPLATE_METHODS_SKIPPED));
        try {
            TypeAssertNode.holds(boxed("main.S[int]"), asserted(), List.of(MISSING), sets);
        } catch (FrontendException e) {
            if (!e.getMessage().contains("(P3-M3 scope)")) {
                throw new AssertionError("expected named P3-M3 scope error, got: " + e.getMessage());
            }
            return;
        }
        throw new AssertionError("missing required method + sentinel must throw P3-M3 scope error");
    }

    /**
     * Negative control: required method missing with NO sentinel is a
     * plain non-implementation — false, no throw. Proves the throw above
     * is the sentinel's doing, not the missing method's.
     */
    public void testAssertionFalseWhenMissingWithoutSentinel() {
        Map<String, Set<String>> sets = Map.of("main.S[int]", Set.of(GET));
        if (TypeAssertNode.holds(boxed("main.S[int]"), asserted(), List.of(MISSING), sets)) {
            throw new AssertionError("assertion must not hold: Missing is not implemented");
        }
    }

    /**
     * Negative: a same-name/wrong-signature method does not cover the
     * requirement (implkeys, not bare names — R1 P0-1), so with the
     * sentinel present this is still the undecidable P3-M3 case.
     */
    public void testAssertionScopeErrorsOnWrongSignature() {
        Map<String, Set<String>> sets = Map.of("main.S[int]",
                Set.of("Get\u0000func()(string)", NodeFactory.TEMPLATE_METHODS_SKIPPED));
        try {
            TypeAssertNode.holds(boxed("main.S[int]"), asserted(), List.of(GET), sets);
        } catch (FrontendException e) {
            if (!e.getMessage().contains("(P3-M3 scope)")) {
                throw new AssertionError("expected named P3-M3 scope error, got: " + e.getMessage());
            }
            return;
        }
        throw new AssertionError("wrong-signature Get + sentinel must throw P3-M3 scope error");
    }
}

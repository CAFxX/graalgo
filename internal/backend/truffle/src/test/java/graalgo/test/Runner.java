package graalgo.test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal red-green test runner: instantiates each registered test class and
 * invokes every public no-arg method whose name starts with "test".
 *
 * <p>Exits 0 on all-pass, 1 on any failure. Dependency-free (no JUnit in the
 * pinned toolchain); new test classes register in TESTS below.
 */
public final class Runner {
    private static final List<Class<?>> TESTS = new ArrayList<>();

    static {
        TESTS.add(graalgo.launcher.MainTest.class);
        TESTS.add(graalgo.frontend.StraightLineCorpusTest.class);
        TESTS.add(graalgo.frontend.ArithmeticCorpusTest.class);
        TESTS.add(graalgo.frontend.ComplexBinaryOpTest.class);
        TESTS.add(graalgo.frontend.ControlFlowCorpusTest.class);
        TESTS.add(graalgo.frontend.CompositeCorpusTest.class);
        TESTS.add(graalgo.frontend.PanicCorpusTest.class);
        TESTS.add(graalgo.frontend.GenericsCorpusTest.class);
        TESTS.add(graalgo.frontend.FrontendRobustnessTest.class);
        TESTS.add(graalgo.frontend.VarsCorpusTest.class);
        TESTS.add(graalgo.runtime.BuiltinsCorpusTest.class);
        TESTS.add(graalgo.runtime.SliceGrowthTest.class);
        TESTS.add(graalgo.values.ValuesTest.class);
        TESTS.add(graalgo.values.CallSiteProbesTest.class);
        TESTS.add(graalgo.values.CellIdentityTest.class);
        TESTS.add(graalgo.runtime.FreezeSignatureTest.class);
        TESTS.add(graalgo.runtime.PanicRenderingTest.class);
        TESTS.add(graalgo.runtime.GcDifferentialTest.class);
        TESTS.add(graalgo.go.runtime.GodebugTest.class);
        TESTS.add(graalgo.go.runtime.GodebugBundleTest.class);
        TESTS.add(graalgo.launcher.BundleOsArgsTest.class);
        // v1's own tests outside its frontend and values packages (deleted at M3 with their subjects).
        TESTS.add(graalgo.launcher.LauncherOsArgsTest.class);
        TESTS.add(graalgo.sched.launcher.GoDebugTest.class);
        TESTS.add(graalgo.frontend.V1FreezeSignatureTest.class);
        TESTS.add(graalgo.frontend.runtime.ValuePanicTest.class);
        TESTS.add(graalgo.frontend.runtime.StructSizeNestedTest.class);
        TESTS.add(graalgo.frontend.runtime.ZeroSizeSliceTest.class);
        TESTS.add(graalgo.frontend.runtime.GcInteropTest.class);
        TESTS.add(graalgo.frontend.runtime.SyncMapTest.class);
        TESTS.add(graalgo.frontend.runtime.AtomicContentionTest.class);
        TESTS.add(graalgo.frontend.SectionClampTest.class);
        TESTS.add(graalgo.frontend.WrapInterfaceTest.class);
        TESTS.add(graalgo.frontend.BoxingArrayStorageTest.class);
        TESTS.add(graalgo.frontend.ArrayValueSemanticsTest.class);
        TESTS.add(graalgo.frontend.AtomicCellFieldAddrTest.class);
        TESTS.add(graalgo.frontend.CommaOkLvalueTest.class);
        TESTS.add(graalgo.frontend.v2.BinaryDecoderTest.class);
        TESTS.add(graalgo.go.types.LeafTableTest.class);
        TESTS.add(graalgo.go.runtime.HandlesTest.class);
        TESTS.add(graalgo.go.nodes.KeyOpsTest.class);
        TESTS.add(graalgo.go.nodes.EntryPollTest.class);
        TESTS.add(graalgo.go.nodes.StackBoundTest.class);
        TESTS.add(graalgo.go.nodes.FrameEnvTest.class);
        TESTS.add(graalgo.go.nodes.SourcesTest.class);
        TESTS.add(graalgo.go.intrinsics.BytealgKernelTest.class);
        TESTS.add(graalgo.go.intrinsics.CrcKernelTest.class);
        TESTS.add(graalgo.conventions.NodeConventionsTest.class);
    }

    public static void main(String[] args) {
        int run = 0;
        int failed = 0;
        for (Class<?> c : TESTS) {
            for (Method m : c.getMethods()) {
                if (!m.getName().startsWith("test") || m.getParameterCount() != 0
                        || !Modifier.isPublic(m.getModifiers())) {
                    continue;
                }
                run++;
                try {
                    m.invoke(c.getDeclaredConstructor().newInstance());
                    System.out.println("PASS " + c.getSimpleName() + "." + m.getName());
                } catch (Exception e) {
                    failed++;
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    System.out.println("FAIL " + c.getSimpleName() + "." + m.getName()
                        + ": " + cause);
                }
            }
        }
        System.out.println(run + " tests, " + failed + " failures");
        if (failed > 0) {
            System.exit(1);
        }
    }
}

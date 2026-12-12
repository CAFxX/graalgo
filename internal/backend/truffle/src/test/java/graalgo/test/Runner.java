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
        TESTS.add(graalgo.runtime.SliceGrowthTest.class);
        TESTS.add(graalgo.runtime.GcDifferentialTest.class);
        TESTS.add(graalgo.go.runtime.GodebugTest.class);
        TESTS.add(graalgo.go.runtime.GodebugBundleTest.class);
        TESTS.add(graalgo.launcher.BundleOsArgsTest.class);
        TESTS.add(graalgo.launcher.BundleReadTest.class);
        TESTS.add(graalgo.launcher.GoPolyglotTest.class);
        TESTS.add(graalgo.interop.ForeignTest.class);
        TESTS.add(graalgo.interop.InnerContextContractTest.class);
        TESTS.add(graalgo.interop.GuestLockTest.class);
        TESTS.add(graalgo.go.types.LeafTableTest.class);
        TESTS.add(graalgo.go.types.LeafIndexTest.class);
        TESTS.add(graalgo.go.runtime.PtrConvTest.class);
        TESTS.add(graalgo.go.values.ValueEqualityTest.class);
        TESTS.add(graalgo.go.runtime.HandlesTest.class);
        TESTS.add(graalgo.go.runtime.EnvironTest.class);
        TESTS.add(graalgo.go.nodes.KeyOpsTest.class);
        TESTS.add(graalgo.go.nodes.EntryPollTest.class);
        TESTS.add(graalgo.go.nodes.WideLoadTest.class);
        TESTS.add(graalgo.go.intrinsics.MemStatsTest.class);
        TESTS.add(graalgo.go.nodes.StackBoundTest.class);
        TESTS.add(graalgo.go.nodes.FrameEnvTest.class);
        TESTS.add(graalgo.go.nodes.SourcesTest.class);
        TESTS.add(graalgo.go.intrinsics.BytealgKernelTest.class);
        TESTS.add(graalgo.go.intrinsics.CrcKernelTest.class);
        TESTS.add(graalgo.go.intrinsics.SyscallIntrinsicsTest.class);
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

package graalgo.frontend.v2;

import com.oracle.truffle.api.Truffle;
import com.oracle.truffle.api.frame.FrameDescriptor;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.source.Source;
import graalgo.frontend.NodeFactory;
import graalgo.runtime.PanicException;
import graalgo.values.GoInterface;
import graalgo.values.GoKind;
import graalgo.values.GoString;
import graalgo.values.GoTypeDescriptor;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * M-P1-2 (REVIEW-2026-11-23-21): v2 {@code panic()} must resolve the
 * descriptor / Go-syntax type name / interface flag exactly as v1 does
 * ({@code NodeFactory.buildBuiltinCall}, panic case). Before the fix the
 * v2 factory always minted
 * {@code new PanicBuiltinNode(arg, null, "", false)}: every v2 panic of a
 * concrete value recovered unboxed ({@code Panic.recover()} boxes only
 * when {@code descriptor() != null}), named/composite panics lost their
 * Go-syntax name ("" defeats the "null degrades to descriptor name"
 * rule in {@code PanicException}), and the interface dynamic-type branch
 * could never fire.
 *
 * <p>RED-repro-first: each test builds a real .go program with the v2
 * encoder ({@code encode-demo}), builds it with {@link NodeFactoryV2},
 * executes the body on a Truffle frame, and asserts on the caught
 * {@link PanicException}. Expected values come from v1's semantics and
 * gc's rendering, not from the implementation under test.
 *
 * <p>Run via {@code graalgo.test.Runner} (registered in TESTS) or
 * directly; the encoder is built on demand into the test tmp dir
 * (GOCACHE/GOMODCACHE under {@code java.io.tmpdir}).
 */
public final class PanicBuiltinV2Test {

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    private static Path repoDir() {
        return Path.of(System.getProperty("graalgo.repo.dir", "."));
    }

    private static Path tmpDir() throws IOException {
        Path dir = Path.of(System.getProperty("java.io.tmpdir", "/tmp"))
                .resolve("graalgo-panic-v2-test");
        Files.createDirectories(dir);
        return dir;
    }

    /** Builds encode-demo once (into the test tmp dir); returns its path. */
    private static Path encodeDemo() throws Exception {
        Path demo = tmpDir().resolve("encode-demo");
        if (Files.isExecutable(demo)) {
            return demo;
        }
        Path v2dir = repoDir().resolve("internal").resolve("frontend").resolve("v2");
        Path cache = tmpDir().resolve("gocache");
        Path modcache = tmpDir().resolve("gomodcache");
        Files.createDirectories(cache);
        Files.createDirectories(modcache);
        String go = System.getProperty("graalgo.test.go", System.getenv("GRAALGO_TEST_GO"));
        if (go == null || go.isEmpty()) {
            // user.home is /root under the sandbox JVM; $HOME is the real home.
            String home = System.getenv("HOME");
            if (home == null || home.isEmpty()) {
                home = System.getProperty("user.home");
            }
            go = Path.of(home, "tools", "go", "bin", "go").toString();
        }
        ProcessBuilder pb = new ProcessBuilder(go, "build", "-o", demo.toString(),
                "./encode/cmd/encode-demo");
        pb.directory(v2dir.toFile());
        pb.environment().put("GOCACHE", cache.toString());
        pb.environment().put("GOMODCACHE", modcache.toString());
        pb.environment().put("GOPATH", tmpDir().resolve("gopath").toString());
        pb.environment().put("GOTOOLCHAIN", "local");
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean done = p.waitFor(300, java.util.concurrent.TimeUnit.SECONDS);
        if (!done || p.exitValue() != 0) {
            throw new AssertionError("encode-demo build failed (exit "
                    + (done ? p.exitValue() : "timeout") + "): " + out);
        }
        return demo;
    }

    /** Encodes a .go program to a binary doc; returns the built program. */
    private static NodeFactoryV2.V2Program programFor(String fileName, String goSource)
            throws Exception {
        Path dir = tmpDir();
        Path src = dir.resolve(fileName);
        Files.write(src, goSource.getBytes(StandardCharsets.UTF_8));
        Path bin = dir.resolve(fileName + ".g2bi");
        ProcessBuilder pb = new ProcessBuilder(
                encodeDemo().toString(), src.toString(), bin.toString());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean done = p.waitFor(120, java.util.concurrent.TimeUnit.SECONDS);
        if (!done || p.exitValue() != 0) {
            throw new AssertionError("encode-demo failed for " + fileName + " (exit "
                    + (done ? p.exitValue() : "timeout") + "): " + out);
        }
        byte[] data = Files.readAllBytes(bin);
        Source source = Source.newBuilder("go", goSource, fileName).build();
        return new NodeFactoryV2(source).buildProgram(data);
    }

    private static NodeFactoryV2.V2Function functionNamed(NodeFactoryV2.V2Program program,
            String name) {
        for (NodeFactoryV2.V2Function fn : program.functions()) {
            if (name.equals(fn.name())) {
                return fn;
            }
        }
        throw new AssertionError("no function named " + name + " in program");
    }

    /** Executes a function body on a fresh frame; expects a panic; returns it. */
    private static PanicException expectPanic(NodeFactoryV2.V2Function fn) {
        check(fn.hasBody(), "function " + fn.name() + " has no body");
        VirtualFrame frame = Truffle.getRuntime()
                .createVirtualFrame(new Object[0], fn.frameDescriptor());
        try {
            fn.body().executeVoid(frame);
        } catch (PanicException e) {
            return e;
        }
        throw new AssertionError("function " + fn.name() + " did not panic");
    }

    /** Executes a function body with one Object frame slot preset; expects a panic. */
    private static PanicException expectPanicWithSlot(NodeFactoryV2.V2Function fn,
            String slotName, Object value) {
        check(fn.hasBody(), "function " + fn.name() + " has no body");
        FrameDescriptor fd = fn.frameDescriptor();
        int slot = -1;
        for (int i = 0; i < fd.getNumberOfSlots(); i++) {
            if (slotName.equals(fd.getSlotName(i))) {
                slot = i;
                break;
            }
        }
        check(slot >= 0, "no frame slot named " + slotName);
        VirtualFrame frame = Truffle.getRuntime().createVirtualFrame(new Object[0], fd);
        frame.setObject(slot, value);
        try {
            fn.body().executeVoid(frame);
        } catch (PanicException e) {
            return e;
        }
        throw new AssertionError("function " + fn.name() + " did not panic");
    }

    // --- panic(42): basic int ---

    public void testPanicIntDescriptor() throws Exception {
        NodeFactoryV2.V2Program program = programFor("panic_int.go",
                "package main\n\nfunc main() {\n\tpanic(42)\n}\n");
        PanicException e = expectPanic(functionNamed(program, "main"));
        check(e.descriptor() instanceof GoTypeDescriptor,
                "panic(42) descriptor must be a GoTypeDescriptor, got " + e.descriptor());
        GoTypeDescriptor desc = (GoTypeDescriptor) e.descriptor();
        // v1 mints the canonical basic descriptor: same instance v1 would use.
        check(desc == NodeFactory.basicDescriptorForName("int", GoKind.INT64),
                "panic(42) descriptor must be the canonical \"int\" descriptor, got " + desc);
        check(e.goTypeName() == null,
                "panic(42) typeName must be null (basic, not named/composite), got <"
                        + e.goTypeName() + ">");
        check(e.goValue() instanceof Long && ((Long) e.goValue()).longValue() == 42L,
                "panic(42) value must be 42L, got " + e.goValue());
    }

    // --- panic("boom"): basic string ---

    public void testPanicStringDescriptor() throws Exception {
        NodeFactoryV2.V2Program program = programFor("panic_string.go",
                "package main\n\nfunc main() {\n\tpanic(\"boom\")\n}\n");
        PanicException e = expectPanic(functionNamed(program, "main"));
        check(e.descriptor() instanceof GoTypeDescriptor,
                "panic(\"boom\") descriptor must be a GoTypeDescriptor");
        GoTypeDescriptor desc = (GoTypeDescriptor) e.descriptor();
        check(desc == NodeFactory.basicDescriptorForName("string", GoKind.STRING),
                "panic(\"boom\") descriptor must be the canonical \"string\" descriptor, got "
                        + desc);
        check(e.goTypeName() == null,
                "panic(\"boom\") typeName must be null, got <" + e.goTypeName() + ">");
        check(e.goValue() instanceof GoString
                        && "boom".equals(new String(((GoString) e.goValue()).bytes(),
                                StandardCharsets.UTF_8)),
                "panic(\"boom\") value must be GoString \"boom\", got " + e.goValue());
    }

    // --- var x MyInt = 7; panic(x): named basic ---

    public void testPanicNamedBasic() throws Exception {
        NodeFactoryV2.V2Program program = programFor("panic_named.go",
                "package main\n\ntype MyInt int\n\nfunc main() {\n\tvar x MyInt = 7\n\tpanic(x)\n}\n");
        PanicException e = expectPanic(functionNamed(program, "main"));
        check(e.descriptor() instanceof GoTypeDescriptor,
                "panic(MyInt) descriptor must be a GoTypeDescriptor");
        GoTypeDescriptor desc = (GoTypeDescriptor) e.descriptor();
        check("main.MyInt".equals(desc.name()),
                "panic(MyInt) descriptor name must be main.MyInt, got " + desc.name());
        check(desc.kind() == GoKind.INT64,
                "panic(MyInt) descriptor kind must be INT64, got " + desc.kind());
        check("main.MyInt".equals(e.goTypeName()),
                "panic(MyInt) typeName must be main.MyInt, got <" + e.goTypeName() + ">");
        check(e.goValue() instanceof Long && ((Long) e.goValue()).longValue() == 7L,
                "panic(MyInt) value must be 7L, got " + e.goValue());
    }

    // --- panic([]int{1, 2}): structural slice ---

    public void testPanicSliceStructural() throws Exception {
        NodeFactoryV2.V2Program program = programFor("panic_slice.go",
                "package main\n\nfunc main() {\n\tpanic([]int{1, 2})\n}\n");
        PanicException e = expectPanic(functionNamed(program, "main"));
        check(e.descriptor() instanceof GoTypeDescriptor,
                "panic([]int) descriptor must be a GoTypeDescriptor");
        GoTypeDescriptor desc = (GoTypeDescriptor) e.descriptor();
        check("[]int".equals(desc.name()),
                "panic([]int) descriptor name must be []int, got " + desc.name());
        check(desc.kind() == GoKind.SLICE,
                "panic([]int) descriptor kind must be SLICE, got " + desc.kind());
        check("[]int".equals(e.goTypeName()),
                "panic([]int) typeName must be []int, got <" + e.goTypeName() + ">");
    }

    // --- two panic sites, same slice type: one descriptor instance ---

    public void testPanicSliceIdentityAcrossSites() throws Exception {
        NodeFactoryV2.V2Program program = programFor("panic_slice2.go",
                "package main\n\nfunc f() {\n\tpanic([]int{1})\n}\n\n"
                        + "func g() {\n\tpanic([]int{2})\n}\n\nfunc main() {\n}\n");
        PanicException ef = expectPanic(functionNamed(program, "f"));
        PanicException eg = expectPanic(functionNamed(program, "g"));
        check(ef.descriptor() != null && ef.descriptor() == eg.descriptor(),
                "two panic([]int) sites must share one descriptor instance, got "
                        + ef.descriptor() + " vs " + eg.descriptor());
    }

    // --- interface leg: f(x interface{}) with a preset GoInterface value ---

    public void testPanicInterfaceDynamicType() throws Exception {
        NodeFactoryV2.V2Program program = programFor("panic_iface.go",
                "package main\n\ntype MyInt int\n\n"
                        + "func f(x interface{}) {\n\tpanic(x)\n}\n\nfunc main() {\n}\n");
        // v2 mints no GoInterface today, so the dynamic leg is only
        // observable via a preset frame slot (see fix design): the static
        // type is interface{}, the dynamic value is a named MyInt.
        GoTypeDescriptor namedDesc =
                NodeFactory.namedDescriptorFor("main.MyInt", GoKind.INT64);
        GoInterface gi = new GoInterface(namedDesc, 7L, null);
        PanicException e = expectPanicWithSlot(functionNamed(program, "f"), "x", gi);
        check("main.MyInt".equals(e.goTypeName()),
                "panic(interface{MyInt}) typeName must be main.MyInt, got <"
                        + e.goTypeName() + ">");
        check(e.descriptor() instanceof GoTypeDescriptor,
                "panic(interface{MyInt}) descriptor must be a GoTypeDescriptor");
        check("main.MyInt".equals(((GoTypeDescriptor) e.descriptor()).name()),
                "panic(interface{MyInt}) descriptor name must be main.MyInt, got "
                        + e.descriptor());
        check(e.goValue() instanceof Long && ((Long) e.goValue()).longValue() == 7L,
                "panic(interface{MyInt}) value must be 7L, got " + e.goValue());
    }
}

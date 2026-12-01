package graalgo.frontend.v2;

import com.oracle.truffle.api.source.Source;
import graalgo.frontend.FrontendException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * REV-1123-21 M-P1-6 regression: {@code make(chan T, n)} in the v2 factory
 * used to fall through to the slice form of {@link graalgo.frontend.MakeNode},
 * silently building a {@code []interface{}} slice for a channel type.
 * Channels have no v2 lowering (Phase 2), so the factory must reject the
 * call loudly with a FrontendException instead of miscompiling it.
 *
 * <p>The documents here are hand-encoded with a minimal v2 binary encoder
 * (mirror of {@link BinaryDecoder}): magic "g2bi", version 1, tags 0x00
 * null / 0x01 bool / 0x02 zigzag-varint / 0x03 string / 0x04 list /
 * 0x05 map. The shape mirrors the Go emitter
 * ({@code internal/frontend/v2/emit/emit.go}): a chan type is
 * {@code {kind: "chan", detail: {dir, elem}}}; a make call is
 * {@code {kind: "call", fields: {builtin: "make", type, args}}}.
 */
public final class MakeChanRejectionTest {

    private static void check(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError(msg);
        }
    }

    // --- Minimal v2 binary encoder (test-only mirror of BinaryDecoder) ---

    private static void writeVarint(ByteArrayOutputStream out, long v) {
        long x = v;
        while (true) {
            int b = (int) (x & 0x7F);
            x >>>= 7;
            if (x == 0) {
                out.write(b);
                return;
            }
            out.write(b | 0x80);
        }
    }

    private static void writeValue(ByteArrayOutputStream out, Object v) {
        if (v == null) {
            out.write(0x00);
        } else if (v instanceof Boolean b) {
            out.write(0x01);
            out.write(b ? 1 : 0);
        } else if (v instanceof Long l) {
            out.write(0x02);
            // Zigzag-encode: zz(x) = (x << 1) ^ (x >> 63).
            writeVarint(out, (l << 1) ^ (l >> 63));
        } else if (v instanceof String s) {
            out.write(0x03);
            byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
            writeVarint(out, bytes.length);
            out.write(bytes, 0, bytes.length);
        } else if (v instanceof List<?> list) {
            out.write(0x04);
            writeVarint(out, list.size());
            for (Object e : list) {
                writeValue(out, e);
            }
        } else if (v instanceof Map<?, ?> map) {
            out.write(0x05);
            writeVarint(out, map.size());
            for (Map.Entry<?, ?> e : map.entrySet()) {
                byte[] key = ((String) e.getKey()).getBytes(StandardCharsets.UTF_8);
                writeVarint(out, key.length);
                out.write(key, 0, key.length);
                writeValue(out, e.getValue());
            }
        } else {
            throw new IllegalArgumentException("unencodable value: " + v);
        }
    }

    private static byte[] encodeDoc(Map<String, Object> doc) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write('g');
        out.write('2');
        out.write('b');
        out.write('i');
        writeVarint(out, 1); // format version
        writeValue(out, doc);
        return out.toByteArray();
    }

    // --- Document builders ---

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    private static Map<String, Object> node(String kind, Map<String, Object> fields) {
        return map("kind", kind, "fields", fields);
    }

    private static Map<String, Object> basicLit(String value, long typeId) {
        return node("basiclit", map("value", value, "type", typeId));
    }

    /** func main() { <expr>; } with the given expression as its only statement. */
    private static Map<String, Object> docWithExpr(Map<String, Object> expr, List<Object> types) {
        Map<String, Object> body = node("block", map("stmts", List.of(
            node("exprstmt", map("x", expr)))));
        Map<String, Object> fn = node("funcdecl", map(
            "name", "main",
            "params", List.of(),
            "body", body));
        return map(
            "frontend", "v2",
            "types", types,
            "objects", List.of(),
            "funcs", List.of(fn));
    }

    private static List<Object> chanTypes() {
        // types[0] = chan int (emitter shape: kind "chan", detail {dir, elem}).
        // types[1] = int (basiclit arg type).
        return List.of(
            map("kind", "chan", "detail", map("dir", "both", "elem", 1L)),
            map("kind", "basic", "detail", map("name", "int", "class", "int")));
    }

    private static Map<String, Object> makeCall(long resultTypeId, List<Object> args) {
        return node("call", map("builtin", "make", "type", resultTypeId, "args", args));
    }

    private static NodeFactoryV2.V2Program build(Map<String, Object> doc) throws IOException {
        return new NodeFactoryV2(
            Source.newBuilder("test", "", "make-chan-test").build()).buildProgram(encodeDoc(doc));
    }

    private static String expectFrontendException(Map<String, Object> doc, String what) {
        try {
            build(doc);
        } catch (FrontendException e) {
            return e.getMessage();
        } catch (IOException e) {
            throw new AssertionError(what + ": unexpected IOException: " + e.getMessage());
        }
        throw new AssertionError(what + ": expected FrontendException, build succeeded");
    }

    // --- Tests ---

    public void testMakeChanBufferedRejected() {
        // make(chan int, 1): the RED case — pre-fix this silently built a slice.
        Map<String, Object> doc = docWithExpr(
            makeCall(0L, List.of(basicLit("1", 1L))), chanTypes());
        String msg = expectFrontendException(doc, "make(chan int, 1)");
        check(msg.contains("make(chan"), "message names make(chan, got: " + msg);
        check(msg.contains("not supported"), "message says not supported, got: " + msg);
    }

    public void testMakeChanUnbufferedRejected() {
        // make(chan int): no size arg — same loud rejection.
        Map<String, Object> doc = docWithExpr(makeCall(0L, List.of()), chanTypes());
        String msg = expectFrontendException(doc, "make(chan int)");
        check(msg.contains("make(chan"), "message names make(chan, got: " + msg);
        check(msg.contains("not supported"), "message says not supported, got: " + msg);
    }

    public void testMakeSliceStillBuilds() {
        // Positive control: make([]int, 2) must still build (slice form).
        List<Object> types = List.of(
            map("kind", "slice", "detail", map("elem", 1L)),
            map("kind", "basic", "detail", map("name", "int", "class", "int")));
        Map<String, Object> doc = docWithExpr(
            makeCall(0L, List.of(basicLit("2", 1L))), types);
        try {
            build(doc);
        } catch (IOException e) {
            throw new AssertionError("make([]int, 2) failed to build: " + e.getMessage());
        }
    }

    public void testMakeMapStillBuilds() {
        // Positive control: make(map[int]int) must still build (map form).
        List<Object> types = List.of(
            map("kind", "map", "detail", map("key", 1L, "elem", 1L)),
            map("kind", "basic", "detail", map("name", "int", "class", "int")));
        Map<String, Object> doc = docWithExpr(makeCall(0L, List.of()), types);
        try {
            build(doc);
        } catch (IOException e) {
            throw new AssertionError("make(map[int]int) failed to build: " + e.getMessage());
        }
    }
}

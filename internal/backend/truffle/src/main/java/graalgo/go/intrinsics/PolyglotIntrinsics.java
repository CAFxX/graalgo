package graalgo.go.intrinsics;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.nodes.Node;
import graalgo.go.values.Str;
import graalgo.interop.Foreign;
import graalgo.interop.Guest;

/**
 * The body-less functions of the added packages {@code graalgo/polyglot} and {@code graalgo/java}
 * ({@code stdlib/add}, ADR-0026); registered in {@code internal/toolexec/intrinsics/registry.txt}.
 * Each is {@link Foreign}'s operation in carrier form: handles and failures cross as the objects
 * an {@code unsafe.Pointer} holds.
 */
final class PolyglotIntrinsics {
    private PolyglotIntrinsics() {}

    static void graalgo_polyglot_register(Node node, Object v, Object fail) {
        Foreign.register(node, v, fail);
    }

    @TruffleBoundary
    static Object[] graalgo_polyglot_newGuest(Node node, Object languages, long allow, Object options) {
        return Guest.create(Foreign.strings(languages), allow, Foreign.strings(options));
    }

    @TruffleBoundary
    static Object[] graalgo_polyglot_guestEval(Node node, Object g, Str language, Str source) {
        return ((Guest) g).eval(Foreign.javaString(language), Foreign.javaString(source));
    }

    @TruffleBoundary
    static Object graalgo_polyglot_guestClose(Node node, Object g) {
        return ((Guest) g).close(node);
    }

    static Object[] graalgo_polyglot_isNull(Node node, Object h) {
        return Foreign.isNull(h);
    }

    static Object[] graalgo_polyglot_same(Node node, Object h, Object w) {
        return Foreign.same(h, w);
    }

    static Object[] graalgo_polyglot_str(Node node, Object h) {
        return Foreign.string(h);
    }

    static Object[] graalgo_polyglot_execute(Node node, Object h, Object args) {
        return Foreign.execute(h, args);
    }

    static Object[] graalgo_polyglot_invoke(Node node, Object h, Str member, Object args) {
        return Foreign.invoke(h, member, args);
    }

    static Object[] graalgo_polyglot_instantiate(Node node, Object h, Object args) {
        return Foreign.instantiate(h, args);
    }

    static Object[] graalgo_polyglot_get(Node node, Object h, Str member) {
        return Foreign.read(h, member);
    }

    static Object graalgo_polyglot_set(Node node, Object h, Str member, Object x) {
        return Foreign.write(h, member, x);
    }

    static Object[] graalgo_polyglot_members(Node node, Object h) {
        return Foreign.members(h);
    }

    static Object[] graalgo_polyglot_size(Node node, Object h) {
        return Foreign.size(h);
    }

    static Object[] graalgo_polyglot_index(Node node, Object h, long i) {
        return Foreign.readIndex(h, i);
    }

    static Object graalgo_polyglot_setIndex(Node node, Object h, long i, Object x) {
        return Foreign.writeIndex(h, i, x);
    }

    static Object graalgo_polyglot_convert(Node node, Object h, Object dst) {
        return Foreign.convert(node, h, dst);
    }

    static Object[] graalgo_polyglot_importSymbol(Node node, Str name) {
        return Foreign.importSymbol(name);
    }

    static Object graalgo_polyglot_exportSymbol(Node node, Str name, Object x) {
        return Foreign.exportSymbol(name, x);
    }

    static Object[] graalgo_java_class(Node node, Str name) {
        return Foreign.hostClass(name);
    }

    /**
     * {@code failure(f) (kind int, typ, message string, exception, cause unsafe.Pointer, frames int,
     * goErr error)}.
     */
    @TruffleBoundary
    static Object[] graalgo_polyglot_failure(Node node, Object f) {
        Foreign.Failure x = (Foreign.Failure) f;
        return new Object[] {(long) x.kind(), Str.of(x.type()), Str.of(x.message()), x.exception(), x.cause(),
                (long) x.frames().length, x.goError()};
    }

    /** {@code frame(f, i) (language, function, file string, line int)}. */
    @TruffleBoundary
    static Object[] graalgo_polyglot_frame(Node node, Object f, long i) {
        Foreign.Frame fr = ((Foreign.Failure) f).frames()[(int) i];
        return new Object[] {Str.of(fr.language()), Str.of(fr.function()), Str.of(fr.file()), fr.line()};
    }
}

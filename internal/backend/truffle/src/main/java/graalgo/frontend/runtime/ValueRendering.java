package graalgo.frontend.runtime;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;

import graalgo.runtime.GoErrorValue;
import graalgo.runtime.GoFloatFmt;
import graalgo.runtime.PanicException;
import graalgo.runtime.PanicRendering;
import graalgo.values.GoKind;
import graalgo.values.GoString;
import graalgo.values.GoTypeDescriptor;

/**
 * v1's rendering of a panic value (M5, WS F): {@code printpanicval},
 * {@code printanycustomtype}, from go1.27.1's runtime/error.go. Callers apply
 * {@code preprintpanics} first: any Go error/Stringer value arrives as a
 * {@link GoErrorValue} carrying its {@code Error()}/{@code String()} text, or
 * its text comes from the {@link #setMethodTextResolver resolver}. The chain
 * itself is {@link PanicRendering#renderPanicChain}.
 *
 * <p>Rendering rules (all gc-verified):
 * <ul>
 *   <li>predeclared bool/int/uint/float/complex kinds → bare value
 *       (uint64 full range; floats via Go's {@code 'g'} shortest format);
 *   <li>predeclared string → raw bytes, newlines indented ({@code \n\t});
 *   <li>named basic types → {@code Name(value)} (named strings as
 *       {@code Name("quoted")});
 *   <li>everything else (slices, maps, structs, arrays, pointers, chans,
 *       funcs) → {@code (gotype) 0xADDR};
 *   <li>error values → the {@code Error()} text (which already contains any
 *       {@code "runtime error: "} prefix, as gc's implementations do).
 * </ul>
 */
public final class ValueRendering {
    private ValueRendering() {}

    /**
     * Resolves a panic value's {@code Error()} (else {@code String()})
     * text for gc's {@code preprintpanics}: {@code (descriptor, value)}
     * &rarr; the method's result, or null when the dynamic type has no such
     * method. Installed by the interop launcher (the method tables live
     * there); unset, values render structurally.
     */
    private static volatile java.util.function.BiFunction<Object, Object, String> methodText;

    /** The installed {@code Error()}/{@code String()} resolver, or null (tests restore it). */
    public static java.util.function.BiFunction<Object, Object, String> methodTextResolver() {
        return methodText;
    }

    /** Installs the {@code Error()}/{@code String()} resolver (launcher-wide). */
    public static void setMethodTextResolver(java.util.function.BiFunction<Object, Object, String> r) {
        methodText = r;
    }

    /** The header line of one panic, without running the value's methods (the plain launcher). */
    @TruffleBoundary
    public static String renderPanicLine(PanicException p) {
        return "panic: " + valueText(p);
    }

    /** One panic's value text from its descriptor alone. */
    static String valueText(PanicException p) {
        String goTypeName = p instanceof ValuePanic v ? v.goTypeName() : null;
        RenderInfo info = infoFor(ValuePanic.descriptorOf(p), goTypeName);
        GoKind kind = info != null ? info.kind() : null;
        String typeName = info != null ? info.typeName() : goTypeName;
        return renderValue(p.goValue(), kind, typeName);
    }

    /**
     * Renders the panic header value.
     *
     * @param value    the Go value (D5 mapping; a {@link GoErrorValue} for
     *                 errors).
     * @param kind     the value's kind with untyped kinds normalized to
     *                 their default (may be null on the degraded path).
     * @param typeName Go-syntax type name; non-null exactly for named basic
     *                 types (e.g. {@code main.MyInt}) and composite types
     *                 (e.g. {@code []int}), null for predeclared basics.
     */
    @TruffleBoundary
    public static String renderValue(Object value, GoKind kind, String typeName) {
        if (value instanceof GoErrorValue e) {
            return PanicRendering.printIndented(e.errorString());
        }
        // P3-M4: a GoString value renders as a string even when the kind
        // is unknown (no descriptor — e.g. panics thrown from runtime
        // helpers). Without this, string panics degrade to "(?) 0xADDR".
        if (value instanceof GoString gs && kind == null) {
            return PanicRendering.printIndented(utf8(gs));
        }
        if (kind == null) {
            return "(" + (typeName != null ? typeName : "?") + ") 0xADDR";
        }
        boolean named = typeName != null;
        return switch (kind) {
            case BOOL -> named ? typeName + "(" + value + ")" : value.toString();
            case INT8, INT16, INT32, INT64 -> {
                String s = Long.toString(((Number) value).longValue());
                yield named ? typeName + "(" + s + ")" : s;
            }
            case UINT8, UINT16, UINT32, UINT64 -> {
                String s = Long.toUnsignedString(((Number) value).longValue());
                yield named ? typeName + "(" + s + ")" : s;
            }
            case FLOAT32 -> {
                String s = GoFloatFmt.formatFloat(((Number) value).floatValue(), 'g', -1, 32);
                yield named ? typeName + "(" + s + ")" : s;
            }
            case FLOAT64 -> {
                String s = GoFloatFmt.formatFloat(((Number) value).doubleValue(), 'g', -1, 64);
                yield named ? typeName + "(" + s + ")" : s;
            }
            case STRING -> {
                String s = utf8((GoString) value);
                yield named
                        // gc printanycustomtype: raw bytes between the
                        // quotes (printindented, no escaping).
                        ? typeName + "(\"" + PanicRendering.printIndented(s) + "\")"
                        : PanicRendering.printIndented(s);
            }
            default -> "(" + (typeName != null ? typeName : kind.name().toLowerCase()) + ") 0xADDR";
        };
    }

    /**
     * Derives the rendering inputs from a panic descriptor. Returns null
     * when the descriptor is absent (degraded path).
     */
    @TruffleBoundary
    public static RenderInfo infoFor(Object descriptor, String goTypeName) {
        if (!(descriptor instanceof GoTypeDescriptor d)) {
            return null;
        }
        GoKind kind = d.kind();
        // Untyped kinds take their default type when the value materializes
        // (mirrors go/types: an untyped constant passed to panic becomes its
        // default type).
        kind = switch (kind) {
            case UNTYPED_INT -> GoKind.INT64;
            case UNTYPED_FLOAT -> GoKind.FLOAT64;
            case UNTYPED_STRING -> GoKind.STRING;
            case UNTYPED_BOOL -> GoKind.BOOL;
            default -> kind;
        };
        return new RenderInfo(kind, goTypeName);
    }

    /** Rendering inputs: normalized kind + optional Go-syntax type name. */
    public record RenderInfo(GoKind kind, String typeName) {}

    @TruffleBoundary
    static String utf8(GoString gs) {
        return new String(gs.bytes(), java.nio.charset.StandardCharsets.UTF_8);
    }
}

package graalgo.frontend.runtime;

import com.oracle.truffle.api.nodes.Node;

import graalgo.runtime.GoErrorValue;
import graalgo.runtime.PanicException;
import graalgo.runtime.PanicRendering;
import graalgo.values.GoKind;
import graalgo.values.GoString;
import graalgo.values.GoTypeDescriptor;

/**
 * A v1 panic: the value in its D5 Java mapping plus the dynamic-type descriptor for
 * {@code recover()} boxing and {@code printpanicval}-compatible rendering. Raised by
 * {@link Panic#throwPanic}.
 */
public final class ValuePanic extends PanicException {
    private final Object descriptor;
    private final String goTypeName;

    /**
     * @param goValue    the panicked Go value (never null unless {@link
     *                   Panic#isPanicNilOldBehavior()}).
     * @param descriptor the dynamic-type descriptor (a
     *                   {@link GoTypeDescriptor}), or null on
     *                   the degraded path (recover returns the raw value).
     * @param goTypeName Go-syntax type name for {@code (type) 0xADDR}
     *                   rendering (e.g. {@code []int}); null degrades to the
     *                   descriptor name.
     * @param throwSite  the throwing AST node, or null.
     */
    ValuePanic(Object goValue, Object descriptor, String goTypeName, Node throwSite) {
        super(goValue, throwSite);
        this.descriptor = descriptor;
        this.goTypeName = goTypeName;
    }

    /**
     * The dynamic-type descriptor of any panic of the shared runtime: a v1 panic's own, else
     * (a runtime error the shared runtime raised itself) its error value's runtime type.
     */
    static Object descriptorOf(PanicException p) {
        if (p instanceof ValuePanic v) {
            return v.descriptor;
        }
        return p.goValue() instanceof GoErrorValue e ? RuntimeErrorTypes.of(e) : null;
    }

    /** The dynamic-type descriptor, or null on the degraded path. */
    public Object descriptor() {
        return descriptor;
    }

    /** Go-syntax type name for composite rendering, or null. */
    public String goTypeName() {
        return goTypeName;
    }

    @Override
    public String printedValue() {
        Object v = goValue();
        if (v == null && Panic.isPanicNilOldBehavior()) {
            return "nil";
        }
        if (!(v instanceof GoErrorValue)) {
            java.util.function.BiFunction<Object, Object, String> r = ValueRendering.methodTextResolver();
            if (r != null && descriptor != null) {
                String t = r.apply(descriptor, v);
                if (t != null) {
                    return PanicRendering.printIndented(t);
                }
            }
        }
        return ValueRendering.valueText(this);
    }

    /**
     * gc compares the two panics' interface words ({@code eface ==}):
     * same dynamic type, same data pointer. A recovered string-kind
     * runtime error re-boxes its message (see {@link Panic#recover}), so
     * that pair compares by message.
     */
    @Override
    public boolean raisesSameValue(PanicException older) {
        if (descriptorOf(older) != descriptor) {
            return false;
        }
        Object a = older.goValue();
        Object b = goValue();
        if (a == b) {
            return true;
        }
        if (a instanceof GoErrorValue ea && b instanceof GoString sb) {
            return ea.errorString().equals(ValueRendering.utf8(sb));
        }
        return false;
    }

    @Override
    public String plainString() {
        GoKind kind = descriptor instanceof GoTypeDescriptor td ? td.kind() : null;
        boolean plain = goTypeName == null
                && (kind == GoKind.STRING || kind == GoKind.UNTYPED_STRING
                        || (kind == null && goValue() instanceof GoString));
        return plain && goValue() instanceof GoString gs ? ValueRendering.utf8(gs) : null;
    }

    @Override
    public String typeName() {
        String type = super.typeName();
        if (type == null) {
            type = goTypeName;
        }
        if (type == null && descriptor instanceof GoTypeDescriptor td) {
            type = td.name();
        }
        return type;
    }
}

package graalgo.interop;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.TruffleLanguage;
import com.oracle.truffle.api.interop.ArityException;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.TruffleObject;
import com.oracle.truffle.api.interop.UnknownIdentifierException;
import com.oracle.truffle.api.interop.UnsupportedMessageException;
import com.oracle.truffle.api.interop.UnsupportedTypeException;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import graalgo.gir.Gir;
import graalgo.go.loader.PackageUnit;
import graalgo.go.runtime.Values;
import graalgo.go.types.GoType;
import graalgo.go.values.Flat;
import graalgo.language.GoContext;
import graalgo.language.GoLanguage;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A package of the module (ADR-0025 S2): its members are its exported package-level functions
 * (readable as {@link GoFunction}s and invocable; generic ones are omitted: without type
 * arguments they have no instance), variables (readable and modifiable: the context's own
 * storage, so the host and the program see each other's writes) and constants (readable; an
 * untyped one as its default type, omitted when that type cannot hold it). Types are not members
 * yet (BUG-0311).
 */
@ExportLibrary(InteropLibrary.class)
final class GoPackage implements TruffleObject {
    private final PackageUnit unit;
    /** Exported members by name: their OBJECTS indexes, in declaration order. */
    private final Map<String, Integer> members;

    @TruffleBoundary
    GoPackage(PackageUnit unit) {
        this.unit = unit;
        this.members = new LinkedHashMap<>();
        Gir.Object[] objects = unit.sections().objects;
        for (int i = 0; i < objects.length; i++) {
            if (exported(objects[i])) {
                members.put(unit.str(objects[i].name()), i);
            }
        }
    }

    private boolean exported(Gir.Object o) {
        if ((o.flags() & 1) == 0) {
            return false;
        }
        return switch (o.kind()) {
            case Gir.SymKind.FUNC -> unit.func(o.fn()).func.tparams().length == 0;
            case Gir.SymKind.VAR -> true;
            case Gir.SymKind.CONST -> unit.representable(unit.type(o.type(), null), o.value());
            default -> false;
        };
    }

    /** The exported object named {@code name}, or null. */
    private Gir.Object object(String name) {
        Integer i = members.get(name);
        return i == null ? null : unit.sections().objects[i];
    }

    private Gir.Object existing(String name) throws UnknownIdentifierException {
        Gir.Object o = object(name);
        if (o == null) {
            throw UnknownIdentifierException.create(name);
        }
        return o;
    }

    private boolean isKind(String name, int kind) {
        Gir.Object o = object(name);
        return o != null && o.kind() == kind;
    }

    @ExportMessage
    boolean hasMembers() {
        return true;
    }

    @ExportMessage
    @TruffleBoundary
    Object getMembers(@SuppressWarnings("unused") boolean includeInternal) {
        return new GoTuple(members.keySet().toArray());
    }

    @ExportMessage
    @TruffleBoundary
    boolean isMemberReadable(String member) {
        return members.containsKey(member);
    }

    @ExportMessage
    @TruffleBoundary
    boolean isMemberModifiable(String member) {
        return isKind(member, Gir.SymKind.VAR);
    }

    @ExportMessage
    boolean isMemberInsertable(@SuppressWarnings("unused") String member) {
        return false;
    }

    @ExportMessage
    @TruffleBoundary
    boolean isMemberInvocable(String member) {
        return isKind(member, Gir.SymKind.FUNC);
    }

    @ExportMessage
    @TruffleBoundary
    Object readMember(String member) throws UnknownIdentifierException {
        Gir.Object o = existing(member);
        GoType t = unit.type(o.type(), null);
        return switch (o.kind()) {
            case Gir.SymKind.FUNC -> new GoFunction(t, unit.func(o.fn()).instance(null).closure());
            case Gir.SymKind.CONST -> ToInterop.convert(t, unit.constant(t, o.value()));
            default -> {
                Variable v = variable(member);
                yield ToInterop.convert(t, Values.load(t, v.storage, v.prim, v.ref, v.byt));
            }
        };
    }

    @ExportMessage
    @TruffleBoundary
    void writeMember(String member, Object value)
            throws UnknownIdentifierException, UnsupportedMessageException, UnsupportedTypeException {
        Gir.Object o = existing(member);
        if (o.kind() != Gir.SymKind.VAR) {
            throw UnsupportedMessageException.create();
        }
        GoType t = unit.type(o.type(), null);
        Object v = ToGo.convert(t, value);
        Variable var = variable(member);
        Values.store(t, var.storage, var.prim, var.ref, var.byt, v);
    }

    @ExportMessage
    @TruffleBoundary
    Object invokeMember(String member, Object[] arguments)
            throws UnknownIdentifierException, UnsupportedMessageException, ArityException, UnsupportedTypeException {
        Gir.Object o = existing(member);
        if (o.kind() != Gir.SymKind.FUNC) {
            throw UnsupportedMessageException.create();
        }
        return InteropLibrary.getUncached().execute(readMember(member), arguments);
    }

    /** Where a variable lives in the context's storage (its link alias followed). */
    private record Variable(Flat storage, int prim, int ref, int byt) {}

    private Variable variable(String name) {
        PackageUnit.Global g = unit.global(members.get(name));
        PackageUnit owner = g.unit();
        Flat storage = GoContext.get(null).process().globals[owner.index];
        return new Variable(storage, owner.globalPrim(g.obj()), owner.globalRef(g.obj()), owner.globalByte(g.obj()));
    }

    @ExportMessage
    boolean hasLanguage() {
        return true;
    }

    @ExportMessage
    Class<? extends TruffleLanguage<?>> getLanguage() {
        return GoLanguage.class;
    }

    @ExportMessage
    @TruffleBoundary
    Object toDisplayString(@SuppressWarnings("unused") boolean allowSideEffects) {
        return "package " + unit.path;
    }
}

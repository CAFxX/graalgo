package graalgo.interop;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.TruffleLanguage;
import com.oracle.truffle.api.interop.InteropLibrary;
import com.oracle.truffle.api.interop.TruffleObject;
import com.oracle.truffle.api.interop.UnknownIdentifierException;
import com.oracle.truffle.api.library.ExportLibrary;
import com.oracle.truffle.api.library.ExportMessage;
import graalgo.go.loader.PackageUnit;
import graalgo.go.loader.Program;
import graalgo.language.GoLanguage;
import java.util.List;
import java.util.Set;

/**
 * The module object (ADR-0025 S2, truffle-design §5.4): what evaluating a bundle under
 * {@code go.RunMain=false} returns, once its packages are initialized. Its members are the
 * bundle's packages by import path ({@code "main"}, {@code "strings"}, …), read-only; each is a
 * {@link GoPackage}. The layers under them are no host surface and are not members: the runtime,
 * the system-call packages, Go's internal and vendored packages.
 */
@ExportLibrary(InteropLibrary.class)
public final class GoModule implements TruffleObject {
    /** The first path elements of the layers a host is not given. */
    private static final Set<String> LAYERS = Set.of("runtime", "syscall", "vendor");

    private final Program program;

    public GoModule(Program program) {
        this.program = program;
    }

    @ExportMessage
    boolean hasMembers() {
        return true;
    }

    @ExportMessage
    @TruffleBoundary
    Object getMembers(@SuppressWarnings("unused") boolean includeInternal) {
        return new GoTuple(program.packages().stream().map(u -> u.path).filter(GoModule::exported).toArray());
    }

    @ExportMessage
    @TruffleBoundary
    boolean isMemberReadable(String member) {
        return unit(member) != null;
    }

    @ExportMessage
    @TruffleBoundary
    Object readMember(String member) throws UnknownIdentifierException {
        PackageUnit u = unit(member);
        if (u == null) {
            throw UnknownIdentifierException.create(member);
        }
        return new GoPackage(u);
    }

    private static boolean exported(String path) {
        List<String> elements = List.of(path.split("/"));
        return !LAYERS.contains(elements.get(0)) && !elements.contains("internal");
    }

    /** The exported package of that import path, or null. */
    private PackageUnit unit(String path) {
        if (!exported(path)) {
            return null;
        }
        for (PackageUnit u : program.packages()) {
            if (u.path.equals(path)) {
                return u;
            }
        }
        return null;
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
    Object toDisplayString(@SuppressWarnings("unused") boolean allowSideEffects) {
        return "Go module";
    }
}

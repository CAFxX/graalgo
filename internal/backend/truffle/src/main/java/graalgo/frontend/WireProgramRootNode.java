package graalgo.frontend;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.Node;
import com.oracle.truffle.api.nodes.RootNode;
import graalgo.language.GoContext;
import graalgo.language.GoLanguage;
import java.util.ServiceLoader;

/**
 * The call target of a wire document: executing it runs the program in the
 * current {@link GoContext} (os surface, then {@code main} as the first
 * goroutine) and yields the exit status ({@code int}). Internal: the
 * program's own functions are the root nodes a tool should show.
 */
final class WireProgramRootNode extends RootNode {
    private final NodeFactory.Program program;

    WireProgramRootNode(GoLanguage language, NodeFactory.Program program) {
        super(language);
        this.program = program;
    }

    @Override
    public Object execute(VirtualFrame frame) {
        return run(GoContext.get(this));
    }

    @TruffleBoundary
    private int run(GoContext context) {
        // v1 has no stack bound: its carriers keep the JVM's -Xss (size 0).
        return context.runProgram(0, false, sched -> {
            initializeOsSurface(context.applicationArguments());
            return () -> program.root().getCallTarget().call((Node) null);
        });
    }

    /**
     * (Re)initializes the Go os surface through the {@link OsSurfaceInitializer}
     * providers on the class path (interop's GoOs) before package init runs:
     * {@code os.Args} must already be visible to package-var initializers.
     */
    private static void initializeOsSurface(String[] argv) {
        boolean found = false;
        for (OsSurfaceInitializer initializer : ServiceLoader.load(OsSurfaceInitializer.class)) {
            found = true;
            initializer.initialize(argv);
        }
        if (!found) {
            throw new IllegalStateException("no OsSurfaceInitializer provider on the class "
                    + "path (the interop module): os.Args and the os surface would be empty");
        }
    }

    @Override
    public boolean isInternal() {
        return true;
    }

    @Override
    public String getName() {
        return "<go program>";
    }
}

package graalgo.language;

import com.oracle.truffle.api.frame.VirtualFrame;
import com.oracle.truffle.api.nodes.RootNode;
import graalgo.go.loader.Program;

/**
 * The call target {@link GoLanguage#parse} returns for a linked bundle: executing it runs the
 * program in the current {@link GoContext} and yields the exit status ({@code int}), or, under
 * {@code go.RunMain=false}, initializes it and yields the module object.
 */
final class GoBundleRootNode extends RootNode {
    private final Program program;
    /** The linked executable's path (the source's name): what {@code os.Executable} answers. */
    private final String executable;

    GoBundleRootNode(GoLanguage language, Program program, String executable) {
        super(language);
        this.program = program;
        this.executable = executable;
    }

    @Override
    public Object execute(VirtualFrame frame) {
        return GoContext.get(this).runBundle(program, executable);
    }

    @Override
    public boolean isInternal() {
        return true;
    }

    @Override
    public String getName() {
        return "<go bundle>";
    }
}

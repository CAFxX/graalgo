package graalgo.frontend;

import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.api.source.Source;
import graalgo.language.GoContext;
import graalgo.language.GoFrontend;
import graalgo.language.GoLanguage;
import graalgo.language.GoParseException;
import java.nio.charset.StandardCharsets;

/** v1's {@link GoFrontend}: frontend/v1 JSON wire documents ({@link GoLanguage#WIRE_MIME}). */
public final class WireFrontend implements GoFrontend {
    @Override
    @TruffleBoundary
    public RootNode parse(GoLanguage language, GoContext context, Source source) {
        String json = new String(source.getBytes().toByteArray(), StandardCharsets.UTF_8);
        try {
            return new WireProgramRootNode(language, WireProgramBuilder.build(json, context.sourceFilesOption()));
        } catch (FrontendException e) {
            throw new GoParseException(e.getMessage());
        }
    }
}

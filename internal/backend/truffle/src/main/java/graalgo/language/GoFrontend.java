package graalgo.language;

import com.oracle.truffle.api.nodes.RootNode;
import com.oracle.truffle.api.source.Source;

/**
 * Builds programs from sources that are not linked bundles. The language loads bundles itself;
 * any other source goes to the front end registered on the class path
 * ({@link java.util.ServiceLoader}) — v1's wire documents, whose front end is deleted at
 * toolexec M3.
 */
public interface GoFrontend {
    /**
     * The call target {@link GoLanguage#parse} returns for {@code source}: executing it runs
     * the program in the current {@link GoContext} and yields the exit status ({@code int}).
     *
     * @throws GoParseException if the source is not a program the front end can build
     */
    RootNode parse(GoLanguage language, GoContext context, Source source);
}

package graalgo.frontend;

import com.oracle.truffle.api.source.Source;
import graalgo.language.GoLanguage;
import graalgo.language.GoParseException;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.ServiceLoader;

/**
 * Builds a v1 program from a frontend/v1 wire document: a {@link NodeFactory}
 * with every {@link WireKindRegistrar} on the class path (interop's Phase-3
 * wire kinds), the build, then each registrar's post-build installs — the
 * same sequence the launchers ran inline before TR-1.
 */
final class WireProgramBuilder {
    private WireProgramBuilder() {}

    static NodeFactory.Program build(String json, String sourceFiles) {
        NodeFactory factory = new NodeFactory(sources(sourceFiles));
        List<WireKindRegistrar> registrars = new ArrayList<>();
        for (WireKindRegistrar registrar : ServiceLoader.load(WireKindRegistrar.class)) {
            registrars.add(registrar);
            registrar.registerAll(factory);
        }
        NodeFactory.Program program = factory.buildProgram(json);
        for (WireKindRegistrar registrar : registrars) {
            registrar.afterBuild(factory, program);
        }
        return program;
    }

    /**
     * One Truffle {@code Source} per input file ({@code go.SourceFiles}); the wire
     * document's position "file" index selects among them. Without files (a run from a
     * stored wire document) one empty placeholder: sources back positions only, and
     * {@code sectionFor} clamps to it.
     */
    private static Source[] sources(String spec) {
        if (spec.isEmpty()) {
            return new Source[] {Source.newBuilder(GoLanguage.ID, "", "wire").build()};
        }
        String[] files = spec.split(File.pathSeparator, -1);
        Source[] out = new Source[files.length];
        for (int i = 0; i < out.length; i++) {
            Path p = Path.of(files[i]);
            String text;
            try {
                text = Files.readString(p, StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new GoParseException("cannot read input file: " + p);
            }
            out[i] = Source.newBuilder(GoLanguage.ID, text, p.getFileName().toString()).build();
        }
        return out;
    }
}

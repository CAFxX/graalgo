package graalgo.frontend;

/**
 * Contract for installing per-run backend state after the AST is built.
 *
 * <p>Implemented by modules that own run-scoped registries (e.g. interop's
 * interface method tables, unsafe handle table, reflect type table, linkname
 * symbol table). Launcher code discovers implementations via {@link
 * java.util.ServiceLoader}, so the launcher module does not need a
 * compile-time dependency on the provider module — this breaks what would
 * otherwise be a circular module dependency (provider needs the launcher's
 * runtime classes; the launcher needs the provider's installers).
 *
 * <p>Mirrors {@link WireKindRegistrar}: kind registration covers AST
 * <em>building</em>, this covers the run-scoped <em>state</em> those nodes
 * execute against. Every launcher that builds programs through
 * {@link NodeFactory} must run the discovered installers, on every build
 * (even empty), so a previous program's tables can never leak into the
 * next run.
 */
public interface RunInstaller {
    /**
     * Installs this provider's per-run state for the freshly built program.
     *
     * @param factory the node factory that built the program (provides the
     *                parsed wire document via {@link NodeFactory#document()})
     * @param program the built program (provides function/method objIDs)
     */
    void install(NodeFactory factory, NodeFactory.Program program);
}

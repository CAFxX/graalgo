package graalgo.p3sync.launcher;

import graalgo.frontend.NodeFactory;
import graalgo.frontend.RunInstaller;
import graalgo.iface.IfaceMethodTable;
import graalgo.iface.IfaceMethodTables;
import graalgo.p3link.LinknameIntrinsics;

/**
 * Per-run backend state installer for the Phase-3 interop module.
 *
 * <p>Implements {@link RunInstaller} so any launcher (the product
 * {@code graalgo-sync-run} launcher and the basic {@code graalgo-run}
 * launcher alike) installs the same run-scoped registries: the interface
 * method tables, the unsafe handle table, the reflect type table, and the
 * linkname symbol table. Previously only {@link P3SyncMain} installed
 * these inline, so programs using real reflect (or any Phase-3 wire kind
 * with run-scoped state) failed under the basic launcher with
 * "no run installed".
 *
 * <p>Installed on every build (even empty) so a previous program's tables
 * can never leak into the next run.
 */
public final class P3RunInstaller implements RunInstaller {
    /** Public for {@link java.util.ServiceLoader} instantiation. */
    public P3RunInstaller() {}

    @Override
    public void install(NodeFactory factory, NodeFactory.Program program) {
        installAll(factory, program);
    }

    /**
     * Static entry point for in-module callers. The {@link RunInstaller}
     * instance method above delegates here.
     */
    public static void installAll(NodeFactory factory, NodeFactory.Program program) {
        // P3-M9: parse-once — the downstream installers reuse the parsed
        // document instead of re-parsing the 200MB JSON text (was 5x).
        graalgo.frontend.Json.Object doc = factory.document();
        // P3-M3 (WS D, ADR-0003): install the interface method tables.
        // Method objIDs resolve through Program.functions(); a missing
        // objID fails fast here.
        IfaceMethodTable.install(IfaceMethodTables.resolve(doc, program.functions()));
        // P3-M8 (wave 2, reflect): install the GoRType table (canonical
        // per structural identity) and the unsafe handle table.
        graalgo.p3unsafe.UnsafeTable.install();
        graalgo.p3reflect.ReflectTypes.install(doc, program.functions());
        // P3-M4 (WS C, ADR-0004): linkname symbol table (both
        // directions), itabFor provider, interface method lists, and
        // Go function bindings for callGo.
        LinknameIntrinsics.install(doc, program);
    }
}

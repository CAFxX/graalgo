package graalgo.launcher;

import graalgo.language.GoLanguage;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.EnvironmentAccess;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.PolyglotAccess;

/**
 * The launchers' polyglot embedding of the Go language (truffle-design §2, TR-1): one
 * {@link Context} per program run, the linked bundle as a byte {@link org.graalvm.polyglot.Source}.
 * {@code Context.eval} runs the program and returns its exit status.
 *
 * <p>A standalone program gets only the access its bundle's capabilities name (ADR-0026 §7, the
 * capability tags of the bound registry entries the program reaches): {@code polyglot} — the context permits
 * Go and the guest languages the launcher put on the class path, Go may evaluate them and use the
 * polyglot bindings, and inner contexts may take options; {@code java} — host class lookup by an
 * allow-list of packages and public host access without method scoping. A program without
 * capabilities gets neither, as before. The Go program is trusted code: these scope what it
 * reaches through interop, they are no sandbox (it has native access in every mode).
 */
public final class GoPolyglot {
    private GoPolyglot() {}

    /**
     * The capabilities this launcher grants: every one a registry entry may carry
     * ({@code IntrinsicTable.CAPABILITIES}, held to this list by {@code GoPolyglotTest}).
     */
    static final List<String> GRANTED = List.of("java", "polyglot");

    /**
     * The packages whose classes a {@code java} program may look up by default; the system
     * property {@code graalgo.hostClasses} (comma-separated package names, through
     * {@code GRAALGO_JAVA_OPTS}) extends the list. On 25.0.4.1.1 the list only filters lookup:
     * a reachable {@code java.lang.Class} gets past it, which is why this is scoping and not a
     * boundary.
     */
    static final List<String> DEFAULT_HOST_PACKAGES = List.of("java", "javax");

    /**
     * The launchers' context for one program run: the program's descriptors 0–2 are the
     * process's own ({@code go.Stdio=process}), exactly as a gc binary's (terminals, inheritance
     * by children, the batch runner's {@code dup2} between programs).
     *
     * @param gomaxprocs initial GOMAXPROCS ({@code <= 0}: one per CPU)
     * @param argv the program's {@code os.Args} ({@code argv[0]} absolute)
     * @param capabilities the bundle's capabilities ({@code graalgo.go.loader.Program#capabilities})
     */
    public static Context newContext(int gomaxprocs, String[] argv, List<String> capabilities) {
        return newContextBuilder(gomaxprocs, argv, capabilities).option("go.Stdio", "process").build();
    }

    /**
     * A builder for embedders (streams, tools): the program's standard descriptors are the
     * context's {@code in}/{@code out}/{@code err} (the process's by default; ADR-0025 S1). No
     * interop access is granted: an embedder adds its own policy.
     */
    public static Context.Builder newContextBuilder(int gomaxprocs, String[] argv) {
        return newContextBuilder(gomaxprocs, argv, List.of());
    }

    /** {@link #newContextBuilder(int, String[])} with the grants of {@code capabilities}. */
    public static Context.Builder newContextBuilder(int gomaxprocs, String[] argv, List<String> capabilities) {
        for (String c : capabilities) {
            if (!GRANTED.contains(c)) {
                throw new IllegalArgumentException("unknown capability '" + c + "' (this launcher grants "
                        + GRANTED + "): the program was linked against another graalgo");
            }
        }
        boolean polyglot = capabilities.contains("polyglot");
        List<String> guests = polyglot ? guests(System.getProperty("graalgo.guests", "")) : List.of();
        List<String> permitted = new ArrayList<>();
        permitted.add(GoLanguage.ID);
        permitted.addAll(guests);
        Context.Builder b = Context.newBuilder(permitted.toArray(String[]::new))
                // Goroutines are polyglot threads (§2.6).
                .allowCreateThread(true)
                // System calls are Panama downcalls (graalgo.syscall).
                .allowNativeAccess(true)
                // A program sees its process's environment, as under gc.
                .allowEnvironmentAccess(EnvironmentAccess.INHERIT)
                // Virtual polyglot threads are experimental upstream; the
                // first one would print a warning on the program's stderr.
                // The switch itself is an experimental engine option.
                .allowExperimentalOptions(true)
                .option("engine.WarnVirtualThreadSupport", "false")
                .option("go.Gomaxprocs", Integer.toString(Math.max(0, gomaxprocs)))
                .arguments(GoLanguage.ID, argv)
                .in(System.in)
                .out(System.out)
                .err(System.err);
        if (polyglot) {
            PolyglotAccess.Builder access = PolyglotAccess.newBuilder().allowBindingsAccess(GoLanguage.ID);
            for (String guest : guests) {
                access.allowEval(GoLanguage.ID, guest);
            }
            b.allowPolyglotAccess(access.build()).allowInnerContextOptions(true);
        }
        if (capabilities.contains("java")) {
            b.allowHostClassLookup(hostClasses(System.getProperty("graalgo.hostClasses", "")))
                    .allowHostAccess(hostAccess());
        }
        return b;
    }

    /**
     * Whether this JVM was launched for a program with {@code capabilities}: {@code polyglot} needs
     * the guest languages' class path, fixed at JVM start, which the runner sets up with
     * {@code -Dgraalgo.guests} ({@code graalgo-bundle-run --capabilities}, possibly naming none);
     * a JVM launched without it would run the program without the guests the program's own launch
     * gives it.
     */
    static boolean launchedFor(List<String> capabilities) {
        return launchedFor(capabilities, System.getProperty("graalgo.guests"));
    }

    /** {@link #launchedFor(List)} with {@code graalgo.guests} as given (null: unset). */
    static boolean launchedFor(List<String> capabilities, String guestsProperty) {
        return !capabilities.contains("polyglot") || guestsProperty != null;
    }

    /** The guest language ids the launcher installed ({@code graalgo-bundle-run}: comma-separated). */
    static List<String> guests(String property) {
        List<String> out = new ArrayList<>();
        for (String raw : property.split(",")) {
            String id = raw.strip();
            if (!id.isEmpty() && !id.equals(GoLanguage.ID) && !out.contains(id)) {
                out.add(id);
            }
        }
        return List.copyOf(out);
    }

    /**
     * The host-class lookup filter: a class of one of {@link #DEFAULT_HOST_PACKAGES} or of a
     * package {@code extra} names (comma-separated), subpackages included.
     */
    static Predicate<String> hostClasses(String extra) {
        List<String> prefixes = new ArrayList<>();
        for (String p : DEFAULT_HOST_PACKAGES) {
            prefixes.add(p + ".");
        }
        for (String p : extra.split(",")) {
            if (!p.isBlank()) {
                prefixes.add(p.strip() + ".");
            }
        }
        List<String> fixed = List.copyOf(prefixes);
        return name -> {
            for (String p : fixed) {
                if (name.startsWith(p)) {
                    return true;
                }
            }
            return false;
        };
    }

    /**
     * Public host access without method scoping (ADR-0026 §7): a Go func handed to Java (an
     * executor, a listener) stays valid after the call. Arrays, lists, maps, iterables, iterators
     * and buffers are interop's own kinds, so S2's conversions reach them ({@code As[[]int]} of a
     * {@code java.util.List}); interfaces may be implemented by a Go value.
     */
    static HostAccess hostAccess() {
        return HostAccess.newBuilder(HostAccess.SCOPED)
                .allowPublicAccess(true)
                .methodScoping(false)
                .allowArrayAccess(true)
                .allowListAccess(true)
                .allowMapAccess(true)
                .allowIterableAccess(true)
                .allowIteratorAccess(true)
                .allowBufferAccess(true)
                .allowAllImplementations(true)
                .build();
    }
}

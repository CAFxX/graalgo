package graalgo.language;

import com.oracle.truffle.api.CallTarget;
import com.oracle.truffle.api.CompilerDirectives.TruffleBoundary;
import com.oracle.truffle.api.ContextThreadLocal;
import com.oracle.truffle.api.Option;
import com.oracle.truffle.api.TruffleLanguage;
import com.oracle.truffle.api.instrumentation.ProvidedTags;
import com.oracle.truffle.api.instrumentation.StandardTags;
import com.oracle.truffle.api.source.Source;
import org.graalvm.options.OptionCategory;
import org.graalvm.options.OptionDescriptors;
import org.graalvm.options.OptionKey;
import org.graalvm.options.OptionStability;

/**
 * The Go language registration (SPEC GG-0005/0024; truffle-design.md §2,
 * work package TR-1): {@code Context.newBuilder("go")} evaluates a compiled
 * Go program.
 *
 * <p>{@link #parse} never sees Go source text: the toolexec compiler ({@code go/types} in a Go
 * process, GG-0069) already produced typed IR. It takes one byte MIME type, {@link #BUNDLE_MIME}:
 * the linked bundle of the toolexec design (§4.2: per-package GIR), loaded by
 * {@code graalgo.go.loader} and run by the node package {@code graalgo.go} (toolexec W4).
 *
 * <p>Evaluating a bundle initializes and runs the program (package init, then {@code main.main}
 * as the first goroutine). The eval returns 0 when {@code main} returns (a natural exit); every
 * other process exit — {@code os.Exit(n)}, an uncaught panic or deadlock (2) — is a Truffle hard
 * exit ({@code TruffleContext.closeExited}): the eval throws a {@code PolyglotException} with
 * {@code isExit()} and the status as {@code getExitStatus()}, and the context is closed
 * (playbook §10, WP-TR-AUDIT-3). {@code Context.parse} builds the AST without running it.
 * With {@code go.RunMain=false} the eval initializes the packages and returns the module object
 * instead ({@code graalgo.interop}, ADR-0025 S2).
 *
 * <p>Context policy is {@code EXCLUSIVE} until the context-ification work
 * package TR-5 moves the runtime's process-global statics (scheduler,
 * itab/type tables) into {@link GoContext} (§2.4: "Until
 * TR-5 lands the language declares EXCLUSIVE"). Goroutine threads are
 * polyglot threads ({@link GoContext#newGoroutineThread}), so the context
 * requires {@code allowCreateThread(true)}.
 */
@TruffleLanguage.Registration(
        id = GoLanguage.ID,
        name = "Go",
        implementationName = "graalgo",
        version = "1.27.1",
        byteMimeTypes = GoLanguage.BUNDLE_MIME,
        defaultMimeType = GoLanguage.BUNDLE_MIME,
        contextPolicy = TruffleLanguage.ContextPolicy.EXCLUSIVE,
        website = "https://go.dev")
// The statement, call and function-body nodes carry these (graalgo.go.nodes.N.Stmt, N.CallRef,
// Calls.Body; WP-TR-AUDIT-6).
@ProvidedTags({StandardTags.RootTag.class, StandardTags.RootBodyTag.class, StandardTags.StatementTag.class,
        StandardTags.CallTag.class})
public final class GoLanguage extends TruffleLanguage<GoContext> {
    public static final String ID = "go";
    /** Linked bundle (toolexec design §4.2). */
    public static final String BUNDLE_MIME = "application/x-graalgo-bundle";

    @Option(help = "Initial GOMAXPROCS (0: the default, as for an unset GOMAXPROCS).",
            category = OptionCategory.USER, stability = OptionStability.STABLE)
    static final OptionKey<Integer> Gomaxprocs = new OptionKey<>(0);

    @Option(help = "How goroutines run: 'carrier' (default): continuations on a few polyglot "
            + "carrier threads (GG-0074, ADR-0018); or one polyglot thread per goroutine, "
            + "'thread' (= 'virtual') or 'platform' (truffle-design §2.6 item 5), an explicit opt-in. "
            + "Unset, -Dgraalgo.sched.goroutines=thread selects 'thread'.",
            category = OptionCategory.USER, stability = OptionStability.STABLE)
    static final OptionKey<String> GoroutineThreads = new OptionKey<>("carrier");

    @Option(help = "Where the program's standard descriptors 0, 1, 2 lead: 'context' (default): the "
            + "context's in/out/err streams, emulated as pipes; 'process': the process's own "
            + "descriptors, as under gc (the graalgo launchers) (ADR-0025).",
            category = OptionCategory.USER, stability = OptionStability.STABLE)
    static final OptionKey<String> Stdio = new OptionKey<>("context");

    @Option(help = "Whether evaluating a bundle runs main (default true: the eval returns the exit status). "
            + "false: the eval initializes the packages and returns the module object, whose packages "
            + "export their functions, variables and constants to the host (ADR-0025 S2).",
            category = OptionCategory.USER, stability = OptionStability.STABLE)
    static final OptionKey<Boolean> RunMain = new OptionKey<>(true);

    @Option(help = "The most guest contexts (graalgo/polyglot.NewGuest) a run keeps open at once; past it "
            + "NewGuest fails with ErrLimit (ADR-0026 §6).",
            category = OptionCategory.USER, stability = OptionStability.STABLE)
    static final OptionKey<Integer> MaxGuestContexts = new OptionKey<>(64);

    private static final LanguageReference<GoLanguage> REFERENCE =
            LanguageReference.create(GoLanguage.class);

    /**
     * The thread's slot ({@code M} of §2.5): the goroutine state of the
     * goroutine currently running on the thread. One per (context, thread).
     */
    final ContextThreadLocal<GoThreadSlot> threadSlot =
            locals.createContextThreadLocal((context, thread) -> new GoThreadSlot());

    /** This thread's slot; a Go context must be entered on the current thread. */
    public GoThreadSlot threadSlot() {
        return threadSlot.get();
    }

    @Override
    protected GoContext createContext(Env env) {
        if (!env.isCreateThreadAllowed()) {
            throw new IllegalStateException("the go language needs to create goroutine "
                    + "threads: build the context with allowCreateThread(true)");
        }
        return new GoContext(this, env);
    }

    @Override
    protected void finalizeContext(GoContext context) {
        context.finalizeContext();
    }

    @Override
    protected void disposeContext(GoContext context) {
        context.disposeContext();
    }

    @Override
    protected void exitContext(GoContext context, ExitMode exitMode, int exitCode) {
        context.exitContext(exitMode == ExitMode.HARD, exitCode);
    }

    @Override
    protected boolean isThreadAccessAllowed(Thread thread, boolean singleThreaded) {
        // Go is multi-threaded from the first instruction (§2.6 item 1).
        return true;
    }

    @Override
    protected OptionDescriptors getOptionDescriptors() {
        return new GoLanguageOptionDescriptors();
    }

    @Override
    protected CallTarget parse(ParsingRequest request) {
        Source source = request.getSource();
        if (!BUNDLE_MIME.equals(source.getMimeType()) || !source.hasBytes()) {
            throw new GoParseException("the go language runs linked bundles (byte sources of "
                    + BUNDLE_MIME + "), not Go source text; build the program with graalgo");
        }
        return new GoBundleRootNode(this, loadBundle(source), source.getName()).getCallTarget();
    }

    @TruffleBoundary
    private graalgo.go.loader.Program loadBundle(Source source) {
        try {
            return graalgo.go.loader.Program.load(this, source.getBytes().toByteArray());
        } catch (IllegalArgumentException | graalgo.gir.GirFormatException e) {
            throw new GoParseException("malformed bundle: " + e.getMessage());
        }
    }

    private volatile graalgo.go.runtime.RuntimeTypes runtimeTypes;

    /**
     * The language-level type universe of the bundle path (truffle-design §2.4): the interning
     * table and the runtime's own types, shared by every bundle this language instance loads.
     */
    public graalgo.go.runtime.RuntimeTypes runtimeTypes() {
        graalgo.go.runtime.RuntimeTypes t = runtimeTypes;
        if (t == null) {
            synchronized (this) {
                t = runtimeTypes;
                if (t == null) {
                    t = new graalgo.go.runtime.RuntimeTypes(this);
                    runtimeTypes = t;
                }
            }
        }
        return t;
    }

    /** The language of the node's (or, for null, the current thread's) Go context. */
    public static GoLanguage get(com.oracle.truffle.api.nodes.Node node) {
        return REFERENCE.get(node);
    }
}

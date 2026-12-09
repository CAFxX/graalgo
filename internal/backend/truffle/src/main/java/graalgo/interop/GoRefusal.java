package graalgo.interop;

/**
 * A host call of a Go function that the context refuses (ADR-0025 S2: no Go library, or a thread
 * that runs Go or serves its streams), thrown as a guest exception ({@code value} nil) so that the
 * host — or a Go program's own foreign call that led to it, ADR-0026 §4 — gets a defined error
 * and not an internal one.
 */
public final class GoRefusal extends GoGuestException {
    private static final long serialVersionUID = 1L;

    public GoRefusal(String message) {
        super(message, GoNil.INSTANCE);
    }
}

package graalgo.language;

import com.oracle.truffle.api.exception.AbstractTruffleException;

/**
 * A source the language cannot build (a malformed bundle, or not a bundle at all). Surfaces to
 * the embedder as a guest {@code PolyglotException} carrying the message.
 */
public final class GoParseException extends AbstractTruffleException {
    private static final long serialVersionUID = 1L;

    public GoParseException(String message) {
        super(message);
    }
}

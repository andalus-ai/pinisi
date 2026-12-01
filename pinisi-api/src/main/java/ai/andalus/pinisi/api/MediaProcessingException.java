package ai.andalus.pinisi.api;

import java.util.Objects;

/**
 * A media object could not be processed. The reason is machine-readable so ingestion can report it;
 * messages describe the problem and never contain media bytes or credentials.
 */
public final class MediaProcessingException extends RuntimeException {
    public enum Reason {
        /** The processor does not handle this media type at all. */
        UNSUPPORTED_TYPE,
        /** The media type is handled, but this encoding, variant or color model is not. */
        UNSUPPORTED_FORMAT,
        /** The bytes are not a valid instance of the format they claim to be. */
        CORRUPT,
        /** A configured safety limit (encoded size, pixel count, ...) was exceeded. */
        LIMIT_EXCEEDED
    }

    private final Reason reason;

    public MediaProcessingException(Reason reason, String message) {
        super(message);
        this.reason = Objects.requireNonNull(reason, "reason");
    }

    public MediaProcessingException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = Objects.requireNonNull(reason, "reason");
    }

    public Reason reason() { return reason; }
}

package ai.andalus.pinisi.spi;

import ai.andalus.pinisi.api.MediaProcessingException;
import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.api.ProcessedMedia;

/**
 * Normalizes untrusted source media into the representation an embedding provider expects.
 *
 * <p>Implementations are optional modules and must treat input as hostile: enforce documented limits
 * before allocating, never trust the declared content type, and fail with a typed
 * {@link MediaProcessingException} rather than crash or hang. Processing extracts representations and
 * metadata only; persistence and indexing are separate concerns.</p>
 *
 * <p>A processor's output is part of what a vector means. Changing its configuration (for example the
 * target resolution) changes the embeddings it leads to, so such a change belongs in a new embedding
 * space or collection, not in an existing one.</p>
 *
 * <p>Implementations must be thread-safe and stateless between calls.</p>
 */
public interface MediaProcessor {
    /** Stable identifier recorded as provenance on every vector produced through this processor. */
    String id();

    boolean supports(MediaType type);

    /**
     * @param type        the media type the source reported
     * @param contentType optional hint from the source; never authoritative, may be null
     * @param data        the complete encoded object, already bounded by the caller
     * @throws MediaProcessingException for unsupported, corrupt or over-limit input
     */
    ProcessedMedia process(MediaType type, String contentType, byte[] data);
}

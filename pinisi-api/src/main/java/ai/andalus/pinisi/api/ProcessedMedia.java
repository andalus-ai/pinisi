package ai.andalus.pinisi.api;

import java.util.Map;
import java.util.Objects;

/**
 * Result of normalizing untrusted media for embedding.
 *
 * @param content  the normalized representation that is handed to the embedding provider
 * @param metadata facts the processor extracted (dimensions, format, orientation, ...). Keys are
 *                 namespaced by the processor, for example {@code image.width}
 */
public record ProcessedMedia(BinaryContent content, Map<String, String> metadata) {
    public ProcessedMedia {
        Objects.requireNonNull(content, "content");
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }
}

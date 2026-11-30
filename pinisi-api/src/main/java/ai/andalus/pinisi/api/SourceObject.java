package ai.andalus.pinisi.api;

import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;

/** Provider-neutral metadata for one discoverable object in a media source. */
public record SourceObject(String sourceKey, URI uri, MediaType mediaType, Long sizeBytes,
        Instant lastModified, SourceVersion version, Map<String, String> metadata) {
    public SourceObject {
        if (sourceKey == null || sourceKey.isBlank()) throw new IllegalArgumentException("sourceKey must not be blank");
        Objects.requireNonNull(mediaType, "mediaType");
        if (sizeBytes != null && sizeBytes < 0) throw new IllegalArgumentException("sizeBytes must not be negative");
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }
}

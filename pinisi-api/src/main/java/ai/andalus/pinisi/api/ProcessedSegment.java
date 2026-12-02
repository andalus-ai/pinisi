package ai.andalus.pinisi.api;

import java.util.Objects;

/** One bounded searchable representation emitted for a parent asset. */
public record ProcessedSegment(MediaSegment segment, EmbeddingContent content) {
    public ProcessedSegment {
        Objects.requireNonNull(segment, "segment");
        Objects.requireNonNull(content, "content");
        if (segment.mediaType() != content.mediaType()) {
            throw new IllegalArgumentException("Segment modality must match its embedding content modality");
        }
    }
}

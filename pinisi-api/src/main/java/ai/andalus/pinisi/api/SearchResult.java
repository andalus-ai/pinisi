package ai.andalus.pinisi.api;

import java.util.Objects;
import java.util.Optional;

/**
 * Ranked match against an asset, optionally narrowed to a searchable segment.
 * The asset is always present as the canonical source object.
 */
public record SearchResult(Asset asset, Optional<MediaSegment> segment, double score) {
    public SearchResult {
        Objects.requireNonNull(asset, "asset");
        segment = Objects.requireNonNull(segment, "segment");
        if (!Double.isFinite(score)) throw new IllegalArgumentException("score must be finite");
        segment.ifPresent(value -> {
            if (!asset.id().equals(value.assetId())) {
                throw new IllegalArgumentException("segment must belong to the result asset");
            }
            if (asset.mediaType() != value.mediaType()) {
                throw new IllegalArgumentException("segment media type must match its parent asset");
            }
        });
    }

    /** Backward-compatible asset-level result constructor. */
    public SearchResult(Asset asset, double score) {
        this(asset, Optional.empty(), score);
    }

    /** Creates a result for a specific segment of the supplied asset. */
    public SearchResult(Asset asset, MediaSegment segment, double score) {
        this(asset, Optional.of(Objects.requireNonNull(segment, "segment")), score);
    }
}

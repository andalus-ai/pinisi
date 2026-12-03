package ai.andalus.pinisi.api;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/** One vector associated with an asset or one of its searchable segments. */
public record VectorRecord(String id, Asset asset, Optional<MediaSegment> segment,
                           EmbeddingVector embedding, Map<String, String> metadata) {
    public VectorRecord {
        id = requireText(id, "id");
        Objects.requireNonNull(asset, "asset");
        segment = Objects.requireNonNull(segment, "segment");
        Objects.requireNonNull(embedding, "embedding");
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        segment.ifPresent(value -> {
            if (!asset.id().equals(value.assetId())) {
                throw new IllegalArgumentException("segment must belong to the vector record asset");
            }
        });
        MediaType representationModality = segment.map(MediaSegment::mediaType).orElse(asset.mediaType());
        if (representationModality != embedding.modality()) {
            throw new IllegalArgumentException("Embedding modality must match the indexed representation modality");
        }
    }

    /** Backward-compatible asset-level vector record constructor. */
    public VectorRecord(String id, Asset asset, EmbeddingVector embedding, Map<String, String> metadata) {
        this(id, asset, Optional.empty(), embedding, metadata);
    }

    /** Creates a vector record for a specific segment of an asset. */
    public VectorRecord(String id, Asset asset, MediaSegment segment,
                        EmbeddingVector embedding, Map<String, String> metadata) {
        this(id, asset, Optional.of(Objects.requireNonNull(segment, "segment")), embedding, metadata);
    }

    public String collectionId() { return asset.collectionId(); }
    /** Generation that produced this record, or -1 for legacy records. */
    public long lifecycleGeneration() { return AssetLifecycleMetadata.generation(metadata).orElse(-1L); }

    /** Modality of the indexed representation, not necessarily the parent asset. */
    public MediaType representationModality() {
        return segment.map(MediaSegment::mediaType).orElse(asset.mediaType());
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " must not be blank");
        return value;
    }
}

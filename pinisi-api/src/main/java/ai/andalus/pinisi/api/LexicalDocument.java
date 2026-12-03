package ai.andalus.pinisi.api;

import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Extracted searchable text associated with an original asset or one of its
 * segments. The original asset remains the canonical source object.
 */
public record LexicalDocument(String id, Asset asset, Optional<MediaSegment> segment,
                              String text, Map<String, String> metadata) {
    public LexicalDocument {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("id must not be blank");
        Objects.requireNonNull(asset, "asset");
        segment = Objects.requireNonNull(segment, "segment");
        if (text == null || text.isBlank()) throw new IllegalArgumentException("text must not be blank");
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        segment.ifPresent(value -> {
            if (!asset.id().equals(value.assetId())) {
                throw new IllegalArgumentException("segment must belong to the lexical document asset");
            }
            if (value.mediaType() != MediaType.TEXT) {
                throw new IllegalArgumentException("Lexical segment modality must be TEXT");
            }
        });
    }

    /** Backward-compatible asset-level lexical document constructor. */
    public LexicalDocument(String id, Asset asset, String text, Map<String, String> metadata) {
        this(id, asset, Optional.empty(), text, metadata);
    }

    /** Creates extracted text for a specific segment of an asset. */
    public LexicalDocument(String id, Asset asset, MediaSegment segment,
                           String text, Map<String, String> metadata) {
        this(id, asset, Optional.of(Objects.requireNonNull(segment, "segment")), text, metadata);
    }

    public String collectionId() { return asset.collectionId(); }
    /** Generation that produced this document, or -1 for legacy records. */
    public long lifecycleGeneration() { return AssetLifecycleMetadata.generation(metadata).orElse(-1L); }

    /** Modality of the indexed representation, which can differ from the asset modality. */
    public MediaType representationModality() {
        return segment.map(MediaSegment::mediaType).orElse(asset.mediaType());
    }
}

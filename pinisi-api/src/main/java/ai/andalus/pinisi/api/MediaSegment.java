package ai.andalus.pinisi.api;

import java.util.Map;
import java.util.Objects;

/**
 * A searchable part of an original asset. Segment identity is scoped by the
 * parent asset; its modality describes the indexed representation and may
 * differ from the original asset modality (for example transcript text on video).
 */
public record MediaSegment(String id, String assetId, MediaType mediaType,
                           SegmentPosition position, Map<String, String> metadata) {
    public MediaSegment {
        id = requireText(id, "id");
        assetId = requireText(assetId, "assetId");
        Objects.requireNonNull(mediaType, "mediaType");
        Objects.requireNonNull(position, "position");
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }

    public String qualifiedId() {
        return assetId + "/" + id;
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " must not be blank");
        return value;
    }
}

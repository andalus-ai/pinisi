package ai.andalus.pinisi.api;

import java.util.Map;
import java.util.Objects;

/**
 * A searchable part of an original asset. Segment identity is scoped by the
 * parent asset; the segment stores provenance and position, not copied media.
 */
public record MediaSegment(String id, String assetId, MediaType mediaType,
                           SegmentPosition position, Map<String, String> metadata) {
    public MediaSegment {
        id = requireText(id, "id");
        assetId = requireText(assetId, "assetId");
        Objects.requireNonNull(mediaType, "mediaType");
        Objects.requireNonNull(position, "position");
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);

        if (position instanceof TimeRangePosition
                && mediaType != MediaType.AUDIO && mediaType != MediaType.VIDEO) {
            throw new IllegalArgumentException("Time ranges are only valid for AUDIO or VIDEO segments");
        }
    }

    public String qualifiedId() {
        return assetId + "/" + id;
    }

    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " must not be blank");
        return value;
    }
}

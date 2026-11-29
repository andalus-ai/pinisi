package ai.andalus.pinisi.api;

import java.util.Map;
import java.util.Objects;

/**
 * Extracted searchable text associated with an original asset.
 * Text may be a caption, document content, transcript or OCR output;
 * the original asset remains the canonical source object.
 */
public record LexicalDocument(String id, Asset asset, String text, Map<String, String> metadata) {
    public LexicalDocument {
        if (id == null || id.isBlank()) throw new IllegalArgumentException("id must not be blank");
        Objects.requireNonNull(asset, "asset");
        if (text == null || text.isBlank()) throw new IllegalArgumentException("text must not be blank");
        metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
    }

    public String collectionId() {
        return asset.collectionId();
    }
}

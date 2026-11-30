package ai.andalus.pinisi.api;

import java.util.Objects;

/** Opaque source revision identity; an ETag is not assumed to be a content hash. */
public record SourceVersion(SourceVersionKind kind, String value) {
    public SourceVersion {
        Objects.requireNonNull(kind, "kind");
        if (value == null || value.isBlank()) throw new IllegalArgumentException("value must not be blank");
    }
}

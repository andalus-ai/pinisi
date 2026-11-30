package ai.andalus.pinisi.api;

/** Opaque-cursor pagination request for source discovery. */
public record SourcePageRequest(String cursor, int pageSize) {
    public SourcePageRequest {
        if (pageSize < 1 || pageSize > 10_000) throw new IllegalArgumentException("pageSize must be between 1 and 10000");
        if (cursor != null && cursor.isBlank()) throw new IllegalArgumentException("cursor must not be blank");
    }
    public static SourcePageRequest first(int pageSize) { return new SourcePageRequest(null, pageSize); }
}

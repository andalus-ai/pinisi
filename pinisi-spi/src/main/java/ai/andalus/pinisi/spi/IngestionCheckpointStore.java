package ai.andalus.pinisi.spi;

import ai.andalus.pinisi.api.IngestionCheckpoint;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

/** Persistence SPI for restartable ingestion progress. */
public interface IngestionCheckpointStore {
    boolean create(IngestionCheckpoint checkpoint);
    Optional<IngestionCheckpoint> find(String checkpointId);
    List<IngestionCheckpoint> listIncomplete();
    /** Atomically replaces the complete expected value; successful updates advance revision by one. */
    boolean replace(IngestionCheckpoint expected, IngestionCheckpoint replacement);

    /**
     * Lists every checkpoint of a collection regardless of status, ordered by id. Ingestion
     * reconciliation needs this to learn which objects were previously indexed.
     *
     * <p>Defaulted so existing providers keep compiling; providers used for reconciliation
     * must override it and the matching {@link #delete(IngestionCheckpoint)}.</p>
     */
    default List<IngestionCheckpoint> listByCollection(String collectionId) {
        throw new UnsupportedOperationException("This checkpoint store does not support listing by collection");
    }

    /**
     * Returns at most {@code pageSize} checkpoints and an opaque continuation cursor. The order
     * is stable for a given provider, but a page sequence is not a snapshot unless the provider
     * explicitly documents snapshot semantics. Inserts or deletes during traversal may therefore
     * affect later pages.
     *
     * <p>The compatibility implementation pages over {@link #listByCollection(String)} and is
     * not bounded-memory. Durable providers intended for large collections should override this
     * method with provider-side bounded iteration.</p>
     */
    default IngestionCheckpointPage pageByCollection(String collectionId, int pageSize, String cursor) {
        requireText(collectionId, "collectionId");
        validatePageSize(pageSize);
        String afterId = decodeCursor(cursor);
        List<IngestionCheckpoint> candidates = listByCollection(collectionId).stream()
                .filter(checkpoint -> afterId == null || checkpoint.id().compareTo(afterId) > 0)
                .sorted(java.util.Comparator.comparing(IngestionCheckpoint::id))
                .limit((long) pageSize + 1).toList();
        boolean hasMore = candidates.size() > pageSize;
        List<IngestionCheckpoint> page = candidates.subList(0, Math.min(pageSize, candidates.size()));
        String next = hasMore ? encodeCursor(page.get(page.size() - 1).id()) : null;
        return new IngestionCheckpointPage(page, next);
    }

    /** Atomically removes exactly the expected checkpoint; stale expectations have no effect. */
    default boolean delete(IngestionCheckpoint expected) {
        throw new UnsupportedOperationException("This checkpoint store does not support deletion");
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " must not be blank");
    }

    private static void validatePageSize(int pageSize) {
        if (pageSize < 1 || pageSize > 10_000) throw new IllegalArgumentException("pageSize must be between 1 and 10000");
    }

    private static String decodeCursor(String cursor) {
        if (cursor == null) return null;
        try {
            return new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Invalid checkpoint page cursor", invalid);
        }
    }

    private static String encodeCursor(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
}

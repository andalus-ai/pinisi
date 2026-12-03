package ai.andalus.pinisi.api;

import java.time.Instant;
import java.util.Objects;

/**
 * Monotonic per-asset lifecycle fence. Every ownership transition advances generation;
 * records written by an older generation must never become visible again.
 */
public record AssetLifecycle(String collectionId, String assetId, String sourceId, String sourceKey,
                             long generation, long revision, AssetLifecycleStatus status, Instant updatedAt) {
    public AssetLifecycle {
        collectionId = required(collectionId, "collectionId");
        assetId = required(assetId, "assetId");
        sourceId = required(sourceId, "sourceId");
        sourceKey = required(sourceKey, "sourceKey");
        if (generation < 0) throw new IllegalArgumentException("generation must not be negative");
        if (revision < 0) throw new IllegalArgumentException("revision must not be negative");
        Objects.requireNonNull(status, "status");
        Objects.requireNonNull(updatedAt, "updatedAt");
    }

    public boolean isActive() { return status == AssetLifecycleStatus.ACTIVE; }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " must not be blank");
        return value;
    }
}

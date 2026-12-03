package ai.andalus.pinisi.api;

import java.time.Instant;
import java.util.Objects;

/**
 * Persisted per-asset ingestion claim. The fencing token increases on every successful
 * acquisition and remains available after release so retrieval can reject stale writes.
 * A null owner denotes a released lease.
 */
public record AssetIngestionLease(String collectionId, String assetId, String ownerId,
                                  long fencingToken, long revision, Instant expiresAt) {
    public AssetIngestionLease {
        collectionId = required(collectionId, "collectionId");
        assetId = required(assetId, "assetId");
        if (ownerId != null && ownerId.isBlank()) throw new IllegalArgumentException("ownerId must not be blank");
        if (fencingToken < 0) throw new IllegalArgumentException("fencingToken must not be negative");
        if (revision < 0) throw new IllegalArgumentException("revision must not be negative");
        Objects.requireNonNull(expiresAt, "expiresAt");
    }

    public boolean heldAt(Instant instant) {
        return ownerId != null && expiresAt.isAfter(instant);
    }

    private static String required(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " must not be blank");
        return value;
    }
}

package ai.andalus.pinisi.api;

import java.time.Instant;
import java.util.Objects;

/** Immutable, resumable progress for one source object version. */
public record IngestionCheckpoint(String id, String sourceId, String collectionId, String sourceKey,
        SourceVersion sourceVersion, String stage, String cursor, IngestionCheckpointStatus status,
        long revision, Instant updatedAt, String failureMessage) {
    public IngestionCheckpoint {
        id = requireText(id, "id"); sourceId = requireText(sourceId, "sourceId");
        collectionId = requireText(collectionId, "collectionId"); sourceKey = requireText(sourceKey, "sourceKey");
        Objects.requireNonNull(sourceVersion, "sourceVersion"); stage = requireText(stage, "stage");
        Objects.requireNonNull(status, "status"); Objects.requireNonNull(updatedAt, "updatedAt");
        if (revision < 0) throw new IllegalArgumentException("revision must not be negative");
        if (status == IngestionCheckpointStatus.FAILED && (failureMessage == null || failureMessage.isBlank()))
            throw new IllegalArgumentException("failed checkpoints require a failureMessage");
        if (status != IngestionCheckpointStatus.FAILED && failureMessage != null)
            throw new IllegalArgumentException("failureMessage is only valid for failed checkpoints");
    }
    public boolean isIncomplete() { return status != IngestionCheckpointStatus.COMPLETED; }
    private static String requireText(String value, String field) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(field + " must not be blank");
        return value;
    }
}

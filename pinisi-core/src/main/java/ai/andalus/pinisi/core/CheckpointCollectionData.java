package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.IngestionCheckpoint;
import ai.andalus.pinisi.spi.CollectionDataStore;
import ai.andalus.pinisi.spi.IngestionCheckpointStore;

import java.util.List;
import java.util.Objects;

/**
 * Makes ingestion checkpoints participate in collection deletion.
 *
 * <p>Checkpoints are collection-owned data. If they outlive their collection, a collection
 * recreated under the same id would find every object already {@code COMPLETED} and ingest
 * nothing into its empty indexes. Register one of these with the
 * {@link DefaultCollectionLifecycleCoordinator} next to the vector and lexical stores.</p>
 *
 * <p>Deletion is idempotent. A checkpoint advanced by a concurrent worker makes the
 * compare-and-delete miss, so it re-reads and retries a bounded number of times.</p>
 */
public final class CheckpointCollectionData implements CollectionDataStore {
    private static final int MAX_ATTEMPTS = 5;
    private final IngestionCheckpointStore checkpoints;

    public CheckpointCollectionData(IngestionCheckpointStore checkpoints) {
        this.checkpoints = Objects.requireNonNull(checkpoints, "checkpoints");
    }

    @Override public String storeId() { return "ingestion-checkpoints"; }

    @Override public long deleteCollection(String collectionId) {
        if (collectionId == null || collectionId.isBlank()) throw new IllegalArgumentException("collectionId must not be blank");
        long removed = 0;
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            List<IngestionCheckpoint> remaining = checkpoints.listByCollection(collectionId);
            if (remaining.isEmpty()) return removed;
            for (IngestionCheckpoint checkpoint : remaining) {
                if (checkpoints.delete(checkpoint)) removed++;
            }
        }
        if (!checkpoints.listByCollection(collectionId).isEmpty()) {
            throw new IllegalStateException("Checkpoints of collection " + collectionId
                    + " keep changing; another ingestion is still writing to it");
        }
        return removed;
    }
}

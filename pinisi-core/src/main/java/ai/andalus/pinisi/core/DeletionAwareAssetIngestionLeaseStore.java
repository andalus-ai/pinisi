package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.AssetIngestionLease;
import ai.andalus.pinisi.api.CollectionDeletionInProgressException;
import ai.andalus.pinisi.spi.AssetIngestionLeaseStore;
import ai.andalus.pinisi.spi.CollectionDeletionJournal;
import ai.andalus.pinisi.spi.CollectionDeletionStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * Prevents lease acquisition and renewal while the owning collection is being deleted.
 *
 * <p>Use the same durable deletion journal as {@link DefaultCollectionLifecycleCoordinator}.
 * Reads and releases remain available; deletion itself is delegated so the store can
 * participate directly in the coordinator's restartable cleanup sequence.</p>
 */
public final class DeletionAwareAssetIngestionLeaseStore implements AssetIngestionLeaseStore {
    private final AssetIngestionLeaseStore delegate;
    private final CollectionDeletionJournal journal;

    public DeletionAwareAssetIngestionLeaseStore(AssetIngestionLeaseStore delegate,
                                                  CollectionDeletionJournal journal) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.journal = Objects.requireNonNull(journal, "journal");
    }

    @Override public String storeId() { return delegate.storeId(); }

    @Override public Optional<AssetIngestionLease> find(String collectionId, String assetId) {
        return delegate.find(collectionId, assetId);
    }

    @Override public Optional<AssetIngestionLease> acquire(String collectionId, String assetId, String ownerId,
                                                            Instant now, Duration duration) {
        rejectDuringDeletion(collectionId);
        Optional<AssetIngestionLease> acquired = delegate.acquire(collectionId, assetId, ownerId, now, duration);
        if (acquired.isPresent()) {
            try {
                // Close the check/acquire race when deletion was journaled during delegate I/O.
                rejectDuringDeletion(collectionId);
            } catch (RuntimeException deletionStarted) {
                delegate.release(acquired.orElseThrow(), now);
                throw deletionStarted;
            }
        }
        return acquired;
    }

    @Override public Optional<AssetIngestionLease> renew(AssetIngestionLease expected, Instant now, Duration duration) {
        Objects.requireNonNull(expected, "expected");
        rejectDuringDeletion(expected.collectionId());
        return delegate.renew(expected, now, duration);
    }

    @Override public boolean release(AssetIngestionLease expected, Instant now) {
        return delegate.release(expected, now);
    }

    @Override public long deleteCollection(String collectionId) {
        return delegate.deleteCollection(collectionId);
    }

    private void rejectDuringDeletion(String collectionId) {
        Objects.requireNonNull(collectionId, "collectionId");
        journal.find(collectionId)
                .filter(operation -> operation.status() != CollectionDeletionStatus.COMPLETED)
                .ifPresent(operation -> {
                    throw new CollectionDeletionInProgressException(collectionId);
                });
    }
}

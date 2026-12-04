package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.AssetIngestionLease;
import ai.andalus.pinisi.api.CollectionDeletionInProgressException;
import ai.andalus.pinisi.spi.CollectionDeletionOperation;
import ai.andalus.pinisi.spi.CollectionDeletionStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class DeletionAwareAssetIngestionLeaseStoreTest {
    @TempDir Path temp;

    @Test void blocksNewClaimsAndRenewalsFromDeletionStartUntilCompletion() {
        var journal = new FileCollectionDeletionJournal(temp.resolve("journal"));
        var backing = new InMemoryAssetIngestionLeaseStore();
        var leases = new DeletionAwareAssetIngestionLeaseStore(backing, journal);
        Instant now = Instant.parse("2026-12-04T10:00:00Z");
        AssetIngestionLease held = leases.acquire("images", "asset-1", "worker-a", now,
                Duration.ofMinutes(5)).orElseThrow();

        var pending = new CollectionDeletionOperation("images", CollectionDeletionStatus.PENDING,
                List.of(), null, null, null, 0, now, now);
        assertTrue(journal.create(pending));

        assertThrows(CollectionDeletionInProgressException.class,
                () -> leases.acquire("images", "asset-2", "worker-b", now, Duration.ofMinutes(5)));
        assertThrows(CollectionDeletionInProgressException.class,
                () -> leases.renew(held, now.plusSeconds(1), Duration.ofMinutes(5)));

        // A worker may always release its claim; cleanup can then delete the lease namespace.
        assertTrue(leases.release(held, now.plusSeconds(1)));
        assertEquals(1, leases.deleteCollection("images"));
        assertTrue(leases.find("images", "asset-1").isEmpty());

        var completed = pending.withProgress(CollectionDeletionStatus.COMPLETED, List.of(), null, null,
                now.plusSeconds(2));
        assertTrue(journal.replace(pending, completed));
        assertTrue(leases.acquire("images", "asset-3", "worker-c", now.plusSeconds(3),
                Duration.ofMinutes(5)).isPresent());
    }

    @Test void allowsUnrelatedCollectionsWhileOneCollectionIsDeleting() {
        var journal = new FileCollectionDeletionJournal(temp.resolve("journal"));
        Instant now = Instant.parse("2026-12-04T10:00:00Z");
        var pending = new CollectionDeletionOperation("images-a", CollectionDeletionStatus.IN_PROGRESS,
                List.of(), null, null, null, 0, now, now);
        assertTrue(journal.create(pending));
        var leases = new DeletionAwareAssetIngestionLeaseStore(new InMemoryAssetIngestionLeaseStore(), journal);

        assertTrue(leases.acquire("images-b", "asset-1", "worker", now,
                Duration.ofMinutes(5)).isPresent());
        assertThrows(CollectionDeletionInProgressException.class,
                () -> leases.acquire("images-a", "asset-1", "worker", now, Duration.ofMinutes(5)));
    }
}

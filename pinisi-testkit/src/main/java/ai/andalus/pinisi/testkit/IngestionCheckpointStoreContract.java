package ai.andalus.pinisi.testkit;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.IngestionCheckpointStore;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Reusable persistence contract for restartable ingestion checkpoint providers. */
public abstract class IngestionCheckpointStoreContract {
    protected abstract IngestionCheckpointStore createCheckpointStore();
    @Test protected void createsFindsAndListsIncompleteCheckpoints() {
        var store = createCheckpointStore();
        var active = checkpoint("source-a", "asset-a", "etag-1", IngestionCheckpointStatus.IN_PROGRESS, 0, null);
        var failed = checkpoint("source-a", "asset-b", "etag-2", IngestionCheckpointStatus.FAILED, 0, "processor unavailable");
        var complete = checkpoint("source-a", "asset-c", "etag-3", IngestionCheckpointStatus.COMPLETED, 0, null);
        assertTrue(store.create(active)); assertFalse(store.create(active));
        assertTrue(store.create(failed)); assertTrue(store.create(complete));
        assertEquals(active, store.find(active.id()).orElseThrow());
        assertEquals(java.util.List.of("asset-a", "asset-b"), store.listIncomplete().stream().map(IngestionCheckpoint::sourceKey).toList());
        assertTrue(store.find("missing").isEmpty());
    }
    @Test protected void replacesUsingRevisionedCompareAndSet() {
        var store = createCheckpointStore();
        var initial = checkpoint("source-b", "asset-a", "version-1", IngestionCheckpointStatus.IN_PROGRESS, 0, null);
        var advanced = checkpoint("source-b", "asset-a", "version-1", IngestionCheckpointStatus.IN_PROGRESS, 1, null);
        var stale = checkpoint("source-b", "asset-a", "version-1", IngestionCheckpointStatus.COMPLETED, 1, null);
        assertTrue(store.create(initial)); assertTrue(store.replace(initial, advanced));
        assertFalse(store.replace(initial, stale)); assertEquals(advanced, store.find(initial.id()).orElseThrow());
        assertTrue(store.replace(advanced, checkpoint("source-b", "asset-a", "version-1", IngestionCheckpointStatus.COMPLETED, 2, null)));
        assertTrue(store.listIncomplete().isEmpty());
    }
    @Test protected void treatsDifferentSourceVersionsAsDifferentWorkIdentities() {
        var store = createCheckpointStore();
        var oldVersion = checkpoint("source-c", "asset-a", "etag-old", IngestionCheckpointStatus.COMPLETED, 0, null);
        var newVersion = checkpoint("source-c", "asset-a", "etag-new", IngestionCheckpointStatus.IN_PROGRESS, 0, null);
        assertNotEquals(oldVersion.id(), newVersion.id());
        assertTrue(store.create(oldVersion)); assertTrue(store.create(newVersion));
        assertEquals(1, store.listIncomplete().size());
    }
    private static IngestionCheckpoint checkpoint(String source, String key, String version,
            IngestionCheckpointStatus status, long revision, String failure) {
        var token = new SourceVersion(SourceVersionKind.ETAG, version);
        return new IngestionCheckpoint(source + ":" + key + ":" + version, source, "contract-collection", key,
                token, "index", revision == 0 ? null : "cursor-" + revision, status, revision,
                Instant.parse("2026-01-01T00:00:00Z").plusSeconds(revision), failure);
    }
}

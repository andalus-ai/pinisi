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
    @Test protected void listsEveryCheckpointOfOneCollectionRegardlessOfStatus() {
        var store = createCheckpointStore();
        var done = checkpoint("source-d", "asset-a", "v1", IngestionCheckpointStatus.COMPLETED, 0, null);
        var running = checkpoint("source-d", "asset-b", "v1", IngestionCheckpointStatus.IN_PROGRESS, 0, null);
        var other = checkpointIn("another-collection", "source-d", "asset-a", "v1");
        assertTrue(store.create(done)); assertTrue(store.create(running)); assertTrue(store.create(other));
        assertEquals(java.util.List.of(done, running).stream().map(IngestionCheckpoint::id).sorted().toList(),
                store.listByCollection("contract-collection").stream().map(IngestionCheckpoint::id).toList());
        assertEquals(1, store.listByCollection("another-collection").size());
        assertTrue(store.listByCollection("unknown-collection").isEmpty());
    }
    @Test protected void deletesOnlyTheExactExpectedCheckpoint() {
        var store = createCheckpointStore();
        var initial = checkpoint("source-e", "asset-a", "v1", IngestionCheckpointStatus.IN_PROGRESS, 0, null);
        var advanced = checkpoint("source-e", "asset-a", "v1", IngestionCheckpointStatus.COMPLETED, 1, null);
        assertTrue(store.create(initial)); assertTrue(store.replace(initial, advanced));
        assertFalse(store.delete(initial), "a stale expectation must not delete newer progress");
        assertEquals(advanced, store.find(initial.id()).orElseThrow());
        assertTrue(store.delete(advanced));
        assertTrue(store.find(initial.id()).isEmpty());
        assertFalse(store.delete(advanced), "deleting twice is a no-op");
        assertTrue(store.create(initial), "a deleted identity can be created again");
    }
    @Test protected void pagesCollectionCheckpointsWithoutDuplicatesOrCrossCollectionLeakage() {
        var store = createCheckpointStore();
        for (int i = 0; i < 5; i++) {
            assertTrue(store.create(checkpoint("source-page", "asset-" + i, "v1",
                    IngestionCheckpointStatus.COMPLETED, 0, null)));
        }
        assertTrue(store.create(checkpointIn("another-collection", "source-page", "other", "v1")));

        var ids = new java.util.ArrayList<String>();
        String cursor = null;
        int pages = 0;
        do {
            var page = store.pageByCollection("contract-collection", 2, cursor);
            assertTrue(page.checkpoints().size() <= 2);
            assertTrue(page.checkpoints().stream().allMatch(c -> c.collectionId().equals("contract-collection")));
            ids.addAll(page.checkpoints().stream().map(IngestionCheckpoint::id).toList());
            cursor = page.nextCursor();
            pages++;
            assertTrue(pages <= 3, "pagination must make forward progress");
        } while (cursor != null);

        assertEquals(5, ids.size());
        assertEquals(5, ids.stream().distinct().count());
        assertEquals(5, store.listByCollection("contract-collection").size());
        assertEquals(3, pages);
    }

    @Test protected void rejectsInvalidCheckpointPageSizes() {
        var store = createCheckpointStore();
        assertThrows(IllegalArgumentException.class, () -> store.pageByCollection("contract-collection", 0, null));
        assertThrows(IllegalArgumentException.class, () -> store.pageByCollection("contract-collection", 10_001, null));
    }

    private static IngestionCheckpoint checkpointIn(String collection, String source, String key, String version) {
        var token = new SourceVersion(SourceVersionKind.ETAG, version);
        return new IngestionCheckpoint(collection + ":" + source + ":" + key + ":" + version, source, collection, key,
                token, "index", null, IngestionCheckpointStatus.COMPLETED, 0, Instant.parse("2026-01-01T00:00:00Z"), null);
    }
    private static IngestionCheckpoint checkpoint(String source, String key, String version,
            IngestionCheckpointStatus status, long revision, String failure) {
        var token = new SourceVersion(SourceVersionKind.ETAG, version);
        return new IngestionCheckpoint(source + ":" + key + ":" + version, source, "contract-collection", key,
                token, "index", revision == 0 ? null : "cursor-" + revision, status, revision,
                Instant.parse("2026-01-01T00:00:00Z").plusSeconds(revision), failure);
    }
}

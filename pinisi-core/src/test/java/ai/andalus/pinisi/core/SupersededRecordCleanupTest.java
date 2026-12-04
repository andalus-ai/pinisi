package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.core.IngestionServiceTest.FakeProvider;
import ai.andalus.pinisi.core.IngestionServiceTest.FakeSource;
import ai.andalus.pinisi.core.IngestionServiceTest.TickingClock;
import ai.andalus.pinisi.spi.VectorStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URI;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static ai.andalus.pinisi.core.IngestionServiceTest.COLLECTION;
import static ai.andalus.pinisi.core.IngestionServiceTest.SPACE;
import static org.junit.jupiter.api.Assertions.*;

/**
 * In fenced mode every re-index writes a record under a new fencing token. Retrieval hides the older ones, but they were never
 * removed, so an often-changing file grew the index without bound. The cleanup must only ever remove records that are already
 * invisible, so that a stale worker waking up late can never delete the current owner's record.
 */
class SupersededRecordCleanupTest {
    private static final Instant T0 = Instant.parse("2026-12-03T00:00:00Z");
    @TempDir Path dir;

    private static final CollectionDescriptor DESCRIPTOR = new CollectionDescriptor(
            new CollectionDefinition(COLLECTION, "Photos", "", SPACE, Set.of(MediaType.IMAGE), Map.of()), T0, T0);
    private static final CollectionDescriptor OTHER = new CollectionDescriptor(
            new CollectionDefinition("other", "Other", "", SPACE, Set.of(MediaType.IMAGE), Map.of()), T0, T0);

    private static VectorRecord record(String collection, String assetId, String vectorId, Long token) {
        Map<String, String> metadata = token == null ? Map.of() : AssetIngestionLeaseMetadata.withFencingToken(new LinkedHashMap<>(), token);
        Asset asset = new Asset(assetId, collection, "src", assetId + ".png", MediaType.IMAGE, URI.create("file:///" + assetId), Map.of());
        return new VectorRecord(vectorId, asset, new EmbeddingVector(SPACE, MediaType.IMAGE, new float[]{1, 0, 0}), metadata);
    }

    private static void populate(VectorStore store) {
        store.upsertAll(DESCRIPTOR, List.of(
                record(COLLECTION, "asset-1", "a1#f1", 1L), record(COLLECTION, "asset-1", "a1#f2", 2L), record(COLLECTION, "asset-1", "a1#f3", 3L),
                record(COLLECTION, "asset-1", "a1#legacy", null), record(COLLECTION, "asset-2", "a2#f1", 1L)));
        store.upsert(OTHER, record("other", "asset-1", "o1#f1", 1L));
    }

    private static void assertCleanupRules(VectorStore store) {
        populate(store);
        assertEquals(5, store.count(COLLECTION));
        assertEquals(1, store.count("other"));

        assertEquals(2, store.deleteSupersededByFencingToken(COLLECTION, "asset-1", 2),
                "the token-1 record and the unversioned legacy record are older than token 2");

        assertEquals(3, store.count(COLLECTION), "a1#f2, a1#f3 and a2#f1 remain");
        var left = store.search(DESCRIPTOR, new EmbeddingVector(SPACE, MediaType.TEXT, new float[]{1, 0, 0}), 20).stream().map(m -> m.record().id()).sorted().toList();
        assertEquals(List.of("a1#f2", "a1#f3", "a2#f1"), left,
                "the caller's own record and a NEWER owner's record survive: a stale writer must never delete them; other assets are untouched");
        assertEquals(1, store.count("other"), "another collection with the same asset id is untouched");

        assertEquals(0, store.deleteSupersededByFencingToken(COLLECTION, "asset-1", 2), "idempotent");
        assertEquals(0, store.deleteSupersededByFencingToken(COLLECTION, "no-such-asset", 9));
        assertEquals(1, store.deleteSupersededByFencingToken(COLLECTION, "asset-1", 3), "token 3 supersedes token 2");
        assertThrows(IllegalArgumentException.class, () -> store.deleteSupersededByFencingToken(COLLECTION, "asset-1", -1));
        assertThrows(IllegalArgumentException.class, () -> store.deleteSupersededByFencingToken(" ", "asset-1", 1));
        assertThrows(IllegalArgumentException.class, () -> store.deleteSupersededByFencingToken(COLLECTION, "", 1));
    }

    @Test void theInMemoryStoreRemovesOnlyRecordsBelowTheGivenToken() { assertCleanupRules(new InMemoryVectorStore()); }

    @Test void theDurableStoreDoesTheSameAndTheRemovalSurvivesARestart() {
        try (var store = new FileVectorStore(dir)) {
            assertCleanupRules(store);
        }
        try (var reopened = new FileVectorStore(dir)) {
            var ids = reopened.search(DESCRIPTOR, new EmbeddingVector(SPACE, MediaType.TEXT, new float[]{1, 0, 0}), 20).stream().map(m -> m.record().id()).sorted().toList();
            assertEquals(List.of("a1#f3", "a2#f1"), ids, "deletions were logged, so replay does not resurrect the superseded records");
            assertEquals(1, reopened.count("other"));
        }
    }

    /** A store that forwards everything except the cleanup, which individual tests override (or leave at the SPI default). */
    private static class Forwarding implements VectorStore {
        final InMemoryVectorStore delegate = new InMemoryVectorStore();
        @Override public String storeId() { return delegate.storeId(); }
        @Override public long deleteCollection(String id) { return delegate.deleteCollection(id); }
        @Override public void upsert(CollectionDescriptor c, VectorRecord r) { delegate.upsert(c, r); }
        @Override public void upsertAll(CollectionDescriptor c, java.util.Collection<VectorRecord> r) { delegate.upsertAll(c, r); }
        @Override public List<VectorMatch> search(CollectionDescriptor c, EmbeddingVector q, int limit) { return delegate.search(c, q, limit); }
        @Override public boolean delete(String collectionId, String vectorId) { return delegate.delete(collectionId, vectorId); }
        @Override public long count(String collectionId) { return delegate.count(collectionId); }
        @Override public long deleteAsset(String collectionId, String assetId) { return delegate.deleteAsset(collectionId, assetId); }
    }

    @Test void aStoreThatDoesNotImplementCleanupSimplyKeepsEverything() {
        VectorStore minimal = new Forwarding(); // inherits the SPI default
        populate(minimal);
        assertEquals(0, minimal.deleteSupersededByFencingToken(COLLECTION, "asset-1", 99), "the default is a harmless no-op");
        assertEquals(5, minimal.count(COLLECTION));
    }

    // ---- through the ingestion service ---------------------------------------------------------

    private final FakeSource source = new FakeSource("fake");
    private final FakeProvider provider = new FakeProvider();
    private final DefaultCollectionCatalog catalog = new DefaultCollectionCatalog(new InMemoryCollectionStore());
    private final InMemoryIngestionCheckpointStore checkpoints = new InMemoryIngestionCheckpointStore();
    private final InMemoryAssetIngestionLeaseStore leases = new InMemoryAssetIngestionLeaseStore();

    private IngestionService service(VectorStore vectors) {
        catalog.find(COLLECTION).orElseGet(() -> catalog.create(DESCRIPTOR.definition()));
        var embeddings = new MultimodalEmbeddingService(new MultimodalEmbeddingProviderRegistry(List.of(provider)));
        return new IngestionService("test", catalog, embeddings, vectors, null, checkpoints, new TickingClock(),
                MediaProcessingService.defaults(), null, null, leases);
    }

    @Test void reindexingAChangedObjectLeavesExactlyOneRecordNoMatterHowOftenItChanges() throws Exception {
        var vectors = new InMemoryVectorStore();
        var service = service(vectors);
        source.put("img.png", new byte[]{1, 2, 3}, "v1");
        assertEquals(1, service.ingest(COLLECTION, source).indexed());
        assertEquals(1, vectors.count(COLLECTION));

        for (int version = 2; version <= 7; version++) {
            source.put("img.png", new byte[]{(byte) version, 2, 3}, "v" + version);
            assertEquals(1, service.ingest(COLLECTION, source).indexed());
            assertEquals(1, vectors.count(COLLECTION), "after version " + version + " the index must not have grown");
        }
        var stored = vectors.search(DESCRIPTOR, new EmbeddingVector(SPACE, MediaType.TEXT, new float[]{1, 1, 1}), 5).getFirst().record();
        assertEquals(7L, AssetIngestionLeaseMetadata.fencingToken(stored.metadata()).orElseThrow(), "and the survivor is the newest one");
        assertEquals(1, service.ingest(COLLECTION, source).unchanged(), "an unchanged re-run adds nothing either");
        assertEquals(1, vectors.count(COLLECTION));
    }

    @Test void aFailingCleanupDoesNotFailAnObjectThatIsAlreadyIndexed() throws Exception {
        var vectors = new Forwarding() {
            @Override public long deleteSupersededByFencingToken(String c, String a, long t) { throw new IllegalStateException("store hiccup"); }
        };
        var service = service(vectors);
        source.put("img.png", new byte[]{1, 2, 3}, "v1");
        var report = service.ingest(COLLECTION, source);
        assertEquals(1, report.indexed());
        assertEquals(0, report.failed(), "the record is written and visible; leftovers are only garbage");
        assertTrue(report.succeeded());
        assertEquals(1, vectors.count(COLLECTION));
    }

    @Test void withoutLeasesNothingIsCleanedBecauseTheSameIdIsSimplyOverwritten() throws Exception {
        var vectors = new InMemoryVectorStore();
        catalog.create(DESCRIPTOR.definition());
        var embeddings = new MultimodalEmbeddingService(new MultimodalEmbeddingProviderRegistry(List.of(provider)));
        var plain = new IngestionService("test", catalog, embeddings, vectors, null, checkpoints, new TickingClock());
        source.put("img.png", new byte[]{1, 2, 3}, "v1");
        plain.ingest(COLLECTION, source);
        source.put("img.png", new byte[]{9, 2, 3}, "v2");
        plain.ingest(COLLECTION, source);
        assertEquals(1, vectors.count(COLLECTION));
    }
}

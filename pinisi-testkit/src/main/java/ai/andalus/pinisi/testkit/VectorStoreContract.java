package ai.andalus.pinisi.testkit;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.VectorStore;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Reusable behavioral contract for {@link VectorStore} providers.
 * Extend this class in a provider's test source set and return a fresh store
 * from {@link #createVectorStore()} for each test.
 */
public abstract class VectorStoreContract {
    private static final EmbeddingSpace SPACE =
            new EmbeddingSpace("pinisi-test-space", "test", "contract-model", "1", 3, "cosine");

    protected abstract VectorStore createVectorStore();

    @Test
    protected void scopesRecordsAndCountsToTheirCollection() {
        var store = createVectorStore();
        var first = collection("contract-vectors-a");
        var second = collection("contract-vectors-b");
        store.upsert(first, vectorRecord("same", "contract-vectors-a", "asset-a", 1, 0, 0));
        store.upsert(second, vectorRecord("same", "contract-vectors-b", "asset-b", 0, 1, 0));

        assertEquals(1, store.count(first.id()));
        assertEquals(1, store.count(second.id()));
        assertEquals("asset-a", store.search(first, query(1, 0, 0), 5).getFirst().record().asset().id());
    }

    @Test
    protected void rejectsInvalidBatchWithoutPublishingPartialWrites() {
        var store = createVectorStore();
        var collection = collection("contract-vectors-batch");
        var valid = vectorRecord("valid", collection.id(), "asset-valid", 1, 0, 0);
        var wrongCollection = vectorRecord("invalid", "another-collection", "asset-invalid", 0, 1, 0);

        assertThrows(IllegalArgumentException.class,
                () -> store.upsertAll(collection, List.of(valid, wrongCollection)));
        assertEquals(0, store.count(collection.id()));
    }

    @Test
    protected void aggregatesAssetsBeforePaginationAndPreservesSegmentGranularity() {
        var store = createVectorStore();
        var collection = collection("contract-vectors-granularity");
        var firstAsset = asset(collection.id(), "video-a");
        var secondAsset = asset(collection.id(), "video-b");
        store.upsertAll(collection, List.of(
                segmentRecord("vector-a1", firstAsset, "segment-a1", 1, 0, 0),
                segmentRecord("vector-a2", firstAsset, "segment-a2", 0.9f, 0.1f, 0),
                segmentRecord("vector-b1", secondAsset, "segment-b1", 0, 1, 0)));

        var query = query(1, 0, 0);
        var assetPage = store.search(collection, query, MediaType.VIDEO, Map.of(),
                ResultGranularity.ASSET, 0, 1);
        var nextAssetPage = store.search(collection, query, MediaType.VIDEO, Map.of(),
                ResultGranularity.ASSET, 1, 1);
        var segmentHits = store.search(collection, query, MediaType.VIDEO, Map.of(),
                ResultGranularity.SEGMENT, 0, 10);

        assertEquals(1, assetPage.size());
        assertEquals("video-a", assetPage.getFirst().record().asset().id());
        assertEquals(1, nextAssetPage.size());
        assertEquals("video-b", nextAssetPage.getFirst().record().asset().id());
        assertEquals(3, segmentHits.size());
        assertTrue(segmentHits.stream().allMatch(hit -> hit.record().segment().isPresent()));
    }

    @Test
    protected void deletesEveryRepresentationForAnAssetIdempotently() {
        var store = createVectorStore();
        var collection = collection("contract-vectors-delete");
        var asset = asset(collection.id(), "video-delete");
        store.upsertAll(collection, List.of(
                segmentRecord("delete-one", asset, "segment-one", 1, 0, 0),
                segmentRecord("delete-two", asset, "segment-two", 0, 1, 0),
                vectorRecord("keep", collection.id(), "video-keep", 0, 0, 1)));

        assertEquals(2, store.deleteAsset(collection.id(), asset.id()));
        assertEquals(0, store.deleteAsset(collection.id(), asset.id()));
        assertEquals(1, store.count(collection.id()));
    }

    protected static CollectionDescriptor collection(String id) {
        var now = java.time.Instant.parse("2026-01-01T00:00:00Z");
        var definition = new CollectionDefinition(id, id, "", SPACE, Set.of(MediaType.VIDEO), Map.of());
        return new CollectionDescriptor(definition, now, now);
    }

    protected static Asset asset(String collectionId, String id) {
        return new Asset(id, collectionId, "contract-source", id, MediaType.VIDEO,
                URI.create("file:///contract/" + id), Map.of());
    }

    protected static EmbeddingVector query(float x, float y, float z) {
        return new EmbeddingVector(SPACE, MediaType.TEXT, new float[]{x, y, z});
    }

    private static VectorRecord vectorRecord(String id, String collectionId, String assetId,
                                             float x, float y, float z) {
        return new VectorRecord(id, asset(collectionId, assetId),
                new EmbeddingVector(SPACE, MediaType.VIDEO, new float[]{x, y, z}), Map.of());
    }

    private static VectorRecord segmentRecord(String id, Asset asset, String segmentId,
                                              float x, float y, float z) {
        var segment = new MediaSegment(segmentId, asset.id(), MediaType.TEXT,
                new TimeRangePosition(0, 1_000), Map.of());
        return new VectorRecord(id, asset, segment,
                new EmbeddingVector(SPACE, MediaType.TEXT, new float[]{x, y, z}), Map.of());
    }
}

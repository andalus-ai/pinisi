package ai.andalus.pinisi.testkit;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.LexicalIndex;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Reusable behavioral contract for {@link LexicalIndex} providers.
 * Extend this class in a provider's test source set and return a fresh index
 * from {@link #createLexicalIndex()} for each test.
 */
public abstract class LexicalIndexContract {
    private static final EmbeddingSpace SPACE =
            new EmbeddingSpace("pinisi-test-lexical-space", "test", "contract-model", "1", 3, "cosine");

    protected abstract LexicalIndex createLexicalIndex();

    @Test
    protected void scopesDocumentsAndCountsToTheirCollection() {
        var index = createLexicalIndex();
        var first = collection("contract-lexical-a");
        var second = collection("contract-lexical-b");
        index.upsert(first, document("same", "contract-lexical-a", "asset-a", "harbor lighthouse"));
        index.upsert(second, document("same", "contract-lexical-b", "asset-b", "harbor lighthouse"));

        assertEquals(1, index.count(first.id()));
        assertEquals(1, index.count(second.id()));
        assertEquals("asset-a", index.search(first, "harbor", Set.of(MediaType.VIDEO),
                Map.of(), 0, 5).getFirst().document().asset().id());
    }

    @Test
    protected void rejectsInvalidBatchWithoutPublishingPartialWrites() {
        var index = createLexicalIndex();
        var collection = collection("contract-lexical-batch");

        assertThrows(IllegalArgumentException.class, () -> index.upsertAll(collection, List.of(
                document("valid", collection.id(), "asset-valid", "harbor lighthouse"),
                document("invalid", "another-collection", "asset-invalid", "harbor ships"))));
        assertEquals(0, index.count(collection.id()));
    }

    @Test
    protected void aggregatesAssetsBeforePaginationAndPreservesSegmentGranularity() {
        var index = createLexicalIndex();
        var collection = collection("contract-lexical-granularity");
        var firstAsset = asset(collection.id(), "video-a");
        var secondAsset = asset(collection.id(), "video-b");
        index.upsertAll(collection, List.of(
                segmentDocument("lex-a1", firstAsset, "segment-a1", "harbor lighthouse"),
                segmentDocument("lex-a2", firstAsset, "segment-a2", "harbor ships harbor"),
                segmentDocument("lex-b1", secondAsset, "segment-b1", "harbor port")));

        var assetPage = index.search(collection, "harbor", Set.of(MediaType.VIDEO), Map.of(),
                ResultGranularity.ASSET, 0, 1);
        var nextAssetPage = index.search(collection, "harbor", Set.of(MediaType.VIDEO), Map.of(),
                ResultGranularity.ASSET, 1, 1);
        var segmentHits = index.search(collection, "harbor", Set.of(MediaType.VIDEO), Map.of(),
                ResultGranularity.SEGMENT, 0, 10);

        assertEquals(1, assetPage.size());
        assertEquals("video-a", assetPage.getFirst().document().asset().id());
        assertNotEquals(assetPage.getFirst().document().asset().id(),
                nextAssetPage.getFirst().document().asset().id());
        assertEquals(1, nextAssetPage.size());
        assertEquals("video-b", nextAssetPage.getFirst().document().asset().id());
        assertEquals(3, segmentHits.size());
        assertTrue(segmentHits.stream().allMatch(hit -> hit.document().segment().isPresent()));
    }

    @Test
    protected void deletesEveryRepresentationForAnAssetIdempotently() {
        var index = createLexicalIndex();
        var collection = collection("contract-lexical-delete");
        var asset = asset(collection.id(), "video-delete");
        index.upsertAll(collection, List.of(
                segmentDocument("delete-one", asset, "segment-one", "harbor lighthouse"),
                segmentDocument("delete-two", asset, "segment-two", "harbor ships"),
                document("keep", collection.id(), "video-keep", "harbor port")));

        assertEquals(2, index.deleteAsset(collection.id(), asset.id()));
        assertEquals(0, index.deleteAsset(collection.id(), asset.id()));
        assertEquals(1, index.count(collection.id()));
    }

    private static CollectionDescriptor collection(String id) {
        var definition = new CollectionDefinition(id, id, "", SPACE, Set.of(MediaType.VIDEO), Map.of());
        var now = java.time.Instant.parse("2026-01-01T00:00:00Z");
        return new CollectionDescriptor(definition, now, now);
    }

    private static Asset asset(String collectionId, String id) {
        return new Asset(id, collectionId, "contract-source", id, MediaType.VIDEO,
                URI.create("file:///contract/" + id), Map.of());
    }

    private static LexicalDocument document(String id, String collectionId, String assetId, String text) {
        return new LexicalDocument(id, asset(collectionId, assetId), text, Map.of());
    }

    private static LexicalDocument segmentDocument(String id, Asset asset, String segmentId, String text) {
        var segment = new MediaSegment(segmentId, asset.id(), MediaType.TEXT,
                new TimeRangePosition(0, 1_000), Map.of());
        return new LexicalDocument(id, asset, segment, text, Map.of());
    }
}

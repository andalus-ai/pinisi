package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import org.junit.jupiter.api.Test;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.*;

class InMemoryBm25LexicalIndexTest {
    private static final EmbeddingSpace SPACE =
            new EmbeddingSpace("lexical-test", "test", "test-model", "1", 3, "cosine");

    @Test void ranksRareTermsAndRepeatedTermsUsingBm25() {
        var collection = collection("docs", Set.of(MediaType.DOCUMENT));
        var index = new InMemoryBm25LexicalIndex();
        index.upsertAll(collection, List.of(
                document("common", MediaType.DOCUMENT, "car road road road"),
                document("rare", MediaType.DOCUMENT, "quasar telescope"),
                document("mixed", MediaType.DOCUMENT, "car quasar telescope")));

        var results = index.search(collection, "quasar telescope", Set.of(MediaType.DOCUMENT),
                Map.of(), 0, 10);

        assertEquals(List.of("rare", "mixed"), results.stream()
                .map(match -> match.document().asset().id()).toList());
        assertTrue(results.getFirst().score() > 0);
    }

    @Test void filtersByAssetOrDocumentMetadataBeforePagination() {
        var collection = collection("docs", Set.of(MediaType.DOCUMENT, MediaType.VIDEO));
        var index = new InMemoryBm25LexicalIndex();
        index.upsertAll(collection, List.of(
                document("a", MediaType.DOCUMENT, "java retrieval", Map.of("year", "2024"), Map.of()),
                document("b", MediaType.DOCUMENT, "java retrieval", Map.of(), Map.of("year", "2024")),
                document("c", MediaType.VIDEO, "java retrieval", Map.of("year", "2024"), Map.of())));

        var results = index.search(collection, "java retrieval", Set.of(MediaType.DOCUMENT),
                Map.of("year", "2024"), 1, 1);

        assertEquals(1, results.size());
        assertEquals("b", results.getFirst().document().asset().id());
    }

    @Test void updatesDocumentsWithoutLeavingStalePostingsAndDeletesIdempotently() {
        var collection = collection("docs", Set.of(MediaType.DOCUMENT));
        var index = new InMemoryBm25LexicalIndex();
        index.upsert(collection, document("one", MediaType.DOCUMENT, "old token"));
        index.upsert(collection, document("one", MediaType.DOCUMENT, "new token"));

        assertTrue(index.search(collection, "old", Set.of(MediaType.DOCUMENT), Map.of(), 0, 10).isEmpty());
        assertEquals(1, index.search(collection, "new", Set.of(MediaType.DOCUMENT), Map.of(), 0, 10).size());
        assertTrue(index.delete("docs", "one"));
        assertFalse(index.delete("docs", "one"));
        assertEquals(0, index.count("docs"));
    }

    @Test void isolatesCollectionsAndParticipatesInCollectionCleanup() {
        var first = collection("first", Set.of(MediaType.DOCUMENT));
        var second = collection("second", Set.of(MediaType.DOCUMENT));
        var index = new InMemoryBm25LexicalIndex();
        index.upsert(first, document("one", "first", MediaType.DOCUMENT, "pinisi search"));
        index.upsert(second, document("two", "second", MediaType.DOCUMENT, "pinisi search"));

        assertEquals(1, index.search(first, "pinisi", Set.of(MediaType.DOCUMENT), Map.of(), 0, 10).size());
        assertEquals(1, index.deleteCollection("first"));
        assertEquals(0, index.count("first"));
        assertEquals(1, index.count("second"));
    }

    @Test void rejectsDocumentsOutsideCollectionAndInvalidBm25Parameters() {
        var collection = collection("docs", Set.of(MediaType.DOCUMENT));
        var index = new InMemoryBm25LexicalIndex();
        assertThrows(IllegalArgumentException.class,
                () -> index.upsert(collection, document("wrong", "other", MediaType.DOCUMENT, "text")));
        assertThrows(IllegalArgumentException.class, () -> new InMemoryBm25LexicalIndex(0, 0.75));
        assertThrows(IllegalArgumentException.class, () -> new InMemoryBm25LexicalIndex(1.2, 1.1));
    }

    @Test void validatesBatchBeforePublishingAnyLexicalDocument() {
        var collection = collection("docs", Set.of(MediaType.DOCUMENT));
        var index = new InMemoryBm25LexicalIndex();
        var valid = document("valid", MediaType.DOCUMENT, "pinisi search");
        var invalid = document("wrong", "other", MediaType.DOCUMENT, "other collection");

        assertThrows(IllegalArgumentException.class, () -> index.upsertAll(collection, List.of(valid, invalid)));
        assertEquals(0, index.count("docs"));
    }

    @Test void lexicalOnlySearchServiceNeedsNoEmbeddingProviderOrVectorStore() {
        var catalog = new DefaultCollectionCatalog(new InMemoryCollectionStore());
        var collection = catalog.create(new CollectionDefinition("docs", "Docs", "",
                SPACE, Set.of(MediaType.DOCUMENT), Map.of()));
        var index = new InMemoryBm25LexicalIndex();
        index.upsertAll(collection, List.of(
                document("a", MediaType.DOCUMENT, "java virtual machine"),
                document("b", MediaType.DOCUMENT, "java search retrieval"),
                document("c", MediaType.DOCUMENT, "retrieval search engine")));
        var service = new VectorSearchService(catalog, index, new Bm25LexicalRetrievalStrategy());
        var query = new SearchQuery("docs", List.of(
                new EmbeddingInput("q1", new TextContent("java")),
                new EmbeddingInput("q2", new TextContent("retrieval"))),
                Set.of(MediaType.DOCUMENT), Map.of(), 1, 1);

        var results = service.search(query);

        assertEquals("lexical-bm25", service.strategyId());
        assertEquals(1, results.size());
        assertEquals("b", results.getFirst().asset().id());
    }

    @Test void indexesTranscriptTextAsVideoSegmentAndDeletesAllAssetSegments() {
        var collection = collection("videos", Set.of(MediaType.VIDEO));
        var index = new InMemoryBm25LexicalIndex();
        var asset = new Asset("video-1", "videos", "source", "video-1", MediaType.VIDEO,
                URI.create("file:///tmp/video-1.mp4"), Map.of());
        var invalidVideoSegment = new MediaSegment("invalid", asset.id(), MediaType.VIDEO,
                new TimeRangePosition(0, 500), Map.of());
        assertThrows(IllegalArgumentException.class,
                () -> new LexicalDocument("invalid-lexical", asset, invalidVideoSegment, "text", Map.of()));
        var first = new MediaSegment("transcript-1", asset.id(), MediaType.TEXT,
                new TimeRangePosition(1_000, 2_000), Map.of("speaker", "A"));
        var second = new MediaSegment("transcript-2", asset.id(), MediaType.TEXT,
                new TimeRangePosition(2_000, 3_000), Map.of("speaker", "B"));
        index.upsertAll(collection, List.of(
                new LexicalDocument("lex-1", asset, first, "the red car arrives", Map.of()),
                new LexicalDocument("lex-2", asset, second, "the blue car departs", Map.of())));

        var results = index.search(collection, "car", Set.of(MediaType.VIDEO), Map.of(), 0, 10);
        assertEquals(2, results.size());
        assertTrue(results.stream().allMatch(match -> match.document().segment().isPresent()));
        assertEquals(Set.of("transcript-1", "transcript-2"), results.stream()
                .map(match -> match.document().segment().orElseThrow().id()).collect(java.util.stream.Collectors.toSet()));
        var filtered = index.search(collection, "car", Set.of(MediaType.VIDEO), Map.of("speaker", "A"), 0, 10);
        assertEquals(1, filtered.size());
        assertEquals("transcript-1", filtered.getFirst().document().segment().orElseThrow().id());

        assertEquals(2, index.deleteAsset("videos", "video-1"));
        assertEquals(0, index.count("videos"));
        assertTrue(index.search(collection, "car", Set.of(MediaType.VIDEO), Map.of(), 0, 10).isEmpty());
    }

    @Test void keepsPublicLexicalSearchAssetAggregatedByDefault() {
        var collection = collection("videos", Set.of(MediaType.VIDEO));
        var index = new InMemoryBm25LexicalIndex();
        var asset = new Asset("video-1", "videos", "source", "video-1", MediaType.VIDEO,
                URI.create("file:///tmp/video-1.mp4"), Map.of());
        var first = new MediaSegment("first", asset.id(), MediaType.TEXT,
                new TimeRangePosition(0, 1_000), Map.of());
        var second = new MediaSegment("second", asset.id(), MediaType.TEXT,
                new TimeRangePosition(1_000, 2_000), Map.of());
        index.upsertAll(collection, List.of(
                new LexicalDocument("lex-first", asset, first, "red car", Map.of()),
                new LexicalDocument("lex-second", asset, second, "blue car", Map.of())));
        var query = new SearchQuery("videos",
                List.of(new EmbeddingInput("q", new TextContent("car"))),
                Set.of(MediaType.VIDEO), Map.of(), 0, 10);
        var context = new ai.andalus.pinisi.spi.RetrievalContext(collection, query, index);

        var results = new Bm25LexicalRetrievalStrategy().retrieve(context);

        assertEquals(1, results.size());
        assertEquals("video-1", results.getFirst().asset().id());
        assertTrue(results.getFirst().segment().isEmpty());
    }


    @Test void granularityContractAggregatesBeforePaginationAndPreservesSegmentHits() {
        var collection = collection("videos", Set.of(MediaType.VIDEO));
        var index = new InMemoryBm25LexicalIndex();
        var firstAsset = new Asset("video-1", "videos", "source", "video-1", MediaType.VIDEO,
                URI.create("file:///tmp/video-1.mp4"), Map.of());
        var first = new MediaSegment("segment-1", firstAsset.id(), MediaType.TEXT,
                new TimeRangePosition(0, 1_000), Map.of());
        var second = new MediaSegment("segment-2", firstAsset.id(), MediaType.TEXT,
                new TimeRangePosition(1_000, 2_000), Map.of());
        var secondAsset = new Asset("video-2", "videos", "source", "video-2", MediaType.VIDEO,
                URI.create("file:///tmp/video-2.mp4"), Map.of());
        var third = new MediaSegment("segment-3", secondAsset.id(), MediaType.TEXT,
                new TimeRangePosition(0, 1_000), Map.of());
        index.upsertAll(collection, List.of(
                new LexicalDocument("lex-1", firstAsset, first, "harbor lighthouse", Map.of()),
                new LexicalDocument("lex-2", firstAsset, second, "harbor ships", Map.of()),
                new LexicalDocument("lex-3", secondAsset, third, "harbor port", Map.of())));

        var assetPage = index.search(collection, "harbor", Set.of(MediaType.VIDEO), Map.of(),
                ResultGranularity.ASSET, 0, 1);
        var segmentPage = index.search(collection, "harbor", Set.of(MediaType.VIDEO), Map.of(),
                ResultGranularity.SEGMENT, 0, 10);

        assertEquals(1, assetPage.size());
        assertEquals("video-1", assetPage.getFirst().document().asset().id());
        assertEquals(1, assetPage.stream().map(m -> m.document().asset().id()).distinct().count());
        assertEquals(3, segmentPage.size());
        assertEquals(Set.of("segment-1", "segment-2", "segment-3"), segmentPage.stream()
                .map(match -> match.document().segment().orElseThrow().id())
                .collect(java.util.stream.Collectors.toSet()));
        assertEquals(1, index.search(collection, "harbor", Set.of(MediaType.VIDEO), Map.of(),
                ResultGranularity.ASSET, 1, 1).size());
    }

    private static CollectionDescriptor collection(String id, Set<MediaType> modalities) {
        return new DefaultCollectionCatalog(new InMemoryCollectionStore()).create(
                new CollectionDefinition(id, id, "", SPACE, modalities, Map.of()));
    }

    private static LexicalDocument document(String id, MediaType modality, String text) {
        return document(id, "docs", modality, text, Map.of(), Map.of());
    }

    private static LexicalDocument document(String id, MediaType modality, String text,
                                            Map<String, String> metadata, Map<String, String> assetMetadata) {
        return document(id, "docs", modality, text, metadata, assetMetadata);
    }

    private static LexicalDocument document(String id, String collectionId, MediaType modality, String text) {
        return document(id, collectionId, modality, text, Map.of(), Map.of());
    }

    private static LexicalDocument document(String id, String collectionId, MediaType modality, String text,
                                            Map<String, String> metadata, Map<String, String> assetMetadata) {
        var asset = new Asset(id, collectionId, "test", id, modality,
                URI.create("file:///tmp/" + id), assetMetadata);
        return new LexicalDocument(id, asset, text, metadata);
    }
}

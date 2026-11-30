package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import org.junit.jupiter.api.Test;
import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import static org.junit.jupiter.api.Assertions.*;

class ResultGranularityTest {
    private static Asset video() {
        return new Asset("video-1", "media", "source", "clip.mp4", MediaType.VIDEO,
                URI.create("file:///media/clip.mp4"), Map.of());
    }

    private static SearchResult segment(String id, long start, double score) {
        Asset asset = video();
        MediaSegment segment = new MediaSegment(id, asset.id(), MediaType.TEXT,
                new TimeRangePosition(start, start + 1000), Map.of());
        return new SearchResult(asset, segment, score);
    }

    @Test void assetGranularityCollapsesSegmentsButSegmentGranularityKeepsEachHit() {
        Map<String, SearchResult> assetResults = new HashMap<>();
        SearchResultAggregation.add(assetResults, video(),
                Optional.of(segment("s1", 0, 0.7).segment().orElseThrow()), 0.7, ResultGranularity.ASSET);
        SearchResultAggregation.add(assetResults, video(),
                Optional.of(segment("s2", 1000, 0.9).segment().orElseThrow()), 0.9, ResultGranularity.ASSET);
        assertEquals(1, assetResults.size());
        assertTrue(assetResults.values().iterator().next().segment().isEmpty());
        assertEquals(0.9, assetResults.values().iterator().next().score());

        Map<String, SearchResult> segmentResults = new HashMap<>();
        SearchResultAggregation.add(segmentResults, video(),
                Optional.of(segment("s1", 0, 0.7).segment().orElseThrow()), 0.7, ResultGranularity.SEGMENT);
        SearchResultAggregation.add(segmentResults, video(),
                Optional.of(segment("s2", 1000, 0.9).segment().orElseThrow()), 0.9, ResultGranularity.SEGMENT);
        assertEquals(2, segmentResults.size());
        assertEquals(List.of("s2", "s1"), SearchResultAggregation.ranked(segmentResults).stream()
                .map(result -> result.segment().orElseThrow().id()).toList());
    }

    @Test void hybridFusionMergesSameSegmentAcrossStrategiesButKeepsSiblingSegmentsDistinct() {
        SearchResult first = segment("s1", 0, 0.8);
        SearchResult sibling = segment("s2", 1000, 0.7);
        var fused = HybridRetrievalStrategy.fuse(List.of(first, sibling),
                List.of(first, sibling), 60, 0, 10, ResultGranularity.SEGMENT);

        assertEquals(2, fused.size());
        assertEquals(1.0 / 61 + 1.0 / 61, fused.get(0).score(), 1e-12);
        assertEquals(List.of("s1", "s2"), fused.stream()
                .map(result -> result.segment().orElseThrow().id()).toList());
    }

    @Test void lexicalIndexAggregatesBeforeApplyingAssetPagination() {
        var space = new EmbeddingSpace("granularity-test", "test", "model", "1", 3, "cosine");
        var catalog = new DefaultCollectionCatalog(new InMemoryCollectionStore());
        var collection = catalog.create(new CollectionDefinition("media", "Media", "", space,
                java.util.Set.of(MediaType.VIDEO), Map.of()));
        var index = new InMemoryBm25LexicalIndex();
        Asset asset = video();
        MediaSegment first = new MediaSegment("s1", asset.id(), MediaType.TEXT,
                new TimeRangePosition(0, 1000), Map.of());
        MediaSegment second = new MediaSegment("s2", asset.id(), MediaType.TEXT,
                new TimeRangePosition(1000, 2000), Map.of());
        Asset another = new Asset("video-2", "media", "source", "other.mp4", MediaType.VIDEO,
                URI.create("file:///media/other.mp4"), Map.of());
        MediaSegment third = new MediaSegment("s3", another.id(), MediaType.TEXT,
                new TimeRangePosition(0, 1000), Map.of());
        index.upsertAll(collection, List.of(
                new LexicalDocument("doc-1", asset, first, "harbor lighthouse", Map.of()),
                new LexicalDocument("doc-2", asset, second, "harbor ships", Map.of()),
                new LexicalDocument("doc-3", another, third, "harbor port", Map.of())));

        var assetHits = index.search(collection, "harbor", java.util.Set.of(MediaType.VIDEO),
                Map.of(), ResultGranularity.ASSET, 0, 2);
        var segmentHits = index.search(collection, "harbor", java.util.Set.of(MediaType.VIDEO),
                Map.of(), ResultGranularity.SEGMENT, 0, 3);

        assertEquals(2, assetHits.size());
        assertEquals(2, assetHits.stream().map(hit -> hit.document().asset().id()).distinct().count());
        assertEquals(3, segmentHits.size());
    }

    @Test void rerankingPreservesDistinctSegmentHitsFromTheSameAsset() {
        var space = new EmbeddingSpace("rerank-granularity-test", "test", "model", "1", 3, "cosine");
        var catalog = new DefaultCollectionCatalog(new InMemoryCollectionStore());
        var collection = catalog.create(new CollectionDefinition("media", "Media", "", space,
                java.util.Set.of(MediaType.VIDEO), Map.of()));
        var query = new SearchQuery("media",
                List.of(new EmbeddingInput("q", new TextContent("harbor"))),
                java.util.Set.of(MediaType.VIDEO), 2, ResultGranularity.SEGMENT);
        var context = new ai.andalus.pinisi.spi.RetrievalContext(collection, query,
                new InMemoryBm25LexicalIndex());
        SearchResult first = segment("s1", 0, 0.8);
        SearchResult sibling = segment("s2", 1000, 0.7);
        ai.andalus.pinisi.spi.RetrievalStrategy retrieval = new ai.andalus.pinisi.spi.RetrievalStrategy() {
            @Override public String id() { return "segment-test"; }
            @Override public List<SearchResult> retrieve(ai.andalus.pinisi.spi.RetrievalContext ignored) {
                return List.of(first, sibling);
            }
        };
        ai.andalus.pinisi.spi.Reranker reranker = new ai.andalus.pinisi.spi.Reranker() {
            @Override public String id() { return "segment-order"; }
            @Override public List<SearchResult> rerank(ai.andalus.pinisi.spi.RetrievalContext ignored,
                                                        List<SearchResult> candidates) {
                return List.of(candidates.get(1), candidates.get(0));
            }
        };

        var results = new RerankingRetrievalStrategy(retrieval, reranker, 2).retrieve(context);

        assertEquals(List.of("s2", "s1"), results.stream()
                .map(result -> result.segment().orElseThrow().id()).toList());
    }

    @Test void hybridAssetModeStillCollapsesSegmentsToParentAsset() {
        SearchResult first = segment("s1", 0, 0.8);
        SearchResult sibling = segment("s2", 1000, 0.7);
        var fused = HybridRetrievalStrategy.fuse(List.of(first, sibling),
                List.of(first, sibling), 60, 0, 10, ResultGranularity.ASSET);

        assertEquals(1, fused.size());
        assertTrue(fused.getFirst().segment().isEmpty());
    }
}

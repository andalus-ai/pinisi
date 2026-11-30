package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.RetrievalContext;
import ai.andalus.pinisi.spi.RetrievalStrategy;
import org.junit.jupiter.api.Test;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class HybridRetrievalStrategyTest {
    private static final EmbeddingSpace SPACE =
            new EmbeddingSpace("hybrid-test", "test", "test-model", "1", 3, "cosine");

    @Test void fusesByRankInsteadOfComparingIncompatibleRawScores() {
        var dense = List.of(result("shared", 0.91), result("dense-only", 0.89));
        var lexical = List.of(result("lexical-only", 42.0), result("shared", 0.2));

        var fused = HybridRetrievalStrategy.fuse(dense, lexical, 60, 0, 10);

        assertEquals(List.of("shared", "lexical-only", "dense-only"),
                fused.stream().map(r -> r.asset().id()).toList());
        assertEquals(1.0 / 61 + 1.0 / 62, fused.getFirst().score(), 1e-12);
        assertEquals(1.0 / 61, fused.get(1).score(), 1e-12);
        assertEquals(1.0 / 62, fused.get(2).score(), 1e-12);
    }

    @Test void deduplicatesWithinEachRankedListAndUsesStableAssetIdTieBreak() {
        var dense = List.of(result("zeta", 0.9), result("zeta", 0.8), result("alpha", 0.7));
        var lexical = List.of(result("alpha", 100), result("zeta", 1));

        var fused = HybridRetrievalStrategy.fuse(dense, lexical, 60, 0, 10);

        assertEquals(List.of("alpha", "zeta"), fused.stream().map(r -> r.asset().id()).toList());
        assertEquals(fused.get(0).score(), fused.get(1).score(), 1e-12);
    }

    @Test void appliesGlobalPaginationAfterFusionAndKeepsCandidateWindowUnpaged() {
        var catalog = new DefaultCollectionCatalog(new InMemoryCollectionStore());
        var collection = catalog.create(new CollectionDefinition("docs", "Docs", "", SPACE,
                Set.of(MediaType.DOCUMENT), Map.of()));
        var query = new SearchQuery("docs",
                List.of(new EmbeddingInput("q", new TextContent("retrieval"))),
                Set.of(MediaType.DOCUMENT), Map.of(), 1, 1);
        var context = new RetrievalContext(collection, query, new InMemoryBm25LexicalIndex());
        var denseCalls = new AtomicInteger();
        var lexicalCalls = new AtomicInteger();
        var denseQuery = new AtomicReference<SearchQuery>();
        var lexicalQuery = new AtomicReference<SearchQuery>();
        RetrievalStrategy dense = strategy("dense-test", denseCalls, denseQuery,
                List.of(result("a", 0.9), result("b", 0.8), result("c", 0.7)));
        RetrievalStrategy lexical = strategy("lexical-test", lexicalCalls, lexicalQuery,
                List.of(result("c", 100), result("b", 90), result("a", 80)));

        var hybrid = new HybridRetrievalStrategy(dense, lexical, 60);
        var results = hybrid.retrieve(context);

        assertEquals("hybrid-rrf", hybrid.id());
        assertEquals(1, results.size());
        assertEquals("a", results.getFirst().asset().id());
        assertEquals(1, denseCalls.get());
        assertEquals(1, lexicalCalls.get());
        assertEquals(0, denseQuery.get().offset());
        assertEquals(2, denseQuery.get().limit());
        assertEquals(denseQuery.get(), lexicalQuery.get());
    }

    @Test void rejectsMissingOrOversizedCandidateWindowAndInvalidRankConstant() {
        assertThrows(IllegalArgumentException.class,
                () -> new HybridRetrievalStrategy(new DenseVectorRetrievalStrategy(),
                        new Bm25LexicalRetrievalStrategy(), 0));
        assertThrows(NullPointerException.class,
                () -> new HybridRetrievalStrategy(null, new Bm25LexicalRetrievalStrategy(), 60));

        var catalog = new DefaultCollectionCatalog(new InMemoryCollectionStore());
        var collection = catalog.create(new CollectionDefinition("docs", "Docs", "", SPACE,
                Set.of(MediaType.DOCUMENT), Map.of()));
        var query = new SearchQuery("docs",
                List.of(new EmbeddingInput("q", new TextContent("retrieval"))),
                Set.of(MediaType.DOCUMENT), Map.of(), 999, 2);
        var context = new RetrievalContext(collection, query, new InMemoryBm25LexicalIndex());
        var hybrid = new HybridRetrievalStrategy(strategy("dense", new AtomicInteger(),
                new AtomicReference<>(), List.of()), strategy("lexical", new AtomicInteger(),
                new AtomicReference<>(), List.of()), 60);

        assertThrows(IllegalArgumentException.class, () -> hybrid.retrieve(context));
    }

    @Test void preservesDistinctSegmentsFromTheSameParentAssetDuringFusion() {
        var asset = new Asset("video-1", "videos", "test", "video-1", MediaType.VIDEO,
                URI.create("file:///tmp/video-1.mp4"), Map.of());
        var opening = new MediaSegment("opening", asset.id(), MediaType.TEXT,
                new TimeRangePosition(0, 2_000), Map.of());
        var ending = new MediaSegment("ending", asset.id(), MediaType.TEXT,
                new TimeRangePosition(8_000, 10_000), Map.of());
        var dense = List.of(new SearchResult(asset, opening, 0.9), new SearchResult(asset, ending, 0.8));
        var lexical = List.of(new SearchResult(asset, opening, 2.0));

        var fused = HybridRetrievalStrategy.fuse(dense, lexical, 60, 0, 10);

        assertEquals(2, fused.size());
        assertEquals("opening", fused.getFirst().segment().orElseThrow().id());
        assertEquals("ending", fused.get(1).segment().orElseThrow().id());
        assertTrue(fused.stream().allMatch(result -> result.asset().id().equals("video-1")));
        assertTrue(fused.getFirst().score() > fused.get(1).score());
    }

    private static RetrievalStrategy strategy(String id, AtomicInteger calls,
                                               AtomicReference<SearchQuery> captured,
                                               List<SearchResult> results) {
        return new RetrievalStrategy() {
            @Override public String id() { return id; }
            @Override public List<SearchResult> retrieve(RetrievalContext context) {
                calls.incrementAndGet();
                captured.set(context.query());
                return results.stream().limit(context.query().limit()).toList();
            }
        };
    }

    private static SearchResult result(String id, double score) {
        var asset = new Asset(id, "docs", "test", id, MediaType.DOCUMENT,
                URI.create("file:///tmp/" + id), Map.of());
        return new SearchResult(asset, score);
    }
}

package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.*;
import ai.andalus.pinisi.spi.Reranker;
import ai.andalus.pinisi.spi.RetrievalContext;
import ai.andalus.pinisi.spi.RetrievalStrategy;
import org.junit.jupiter.api.Test;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class RerankingRetrievalStrategyTest {
    private static final EmbeddingSpace SPACE =
            new EmbeddingSpace("rerank-test", "test", "test-model", "1", 3, "cosine");

    @Test void reranksBoundedCandidateWindowThenAppliesOriginalPagination() {
        var collection = collection();
        var query = query(1, 1);
        var context = new RetrievalContext(collection, query, new InMemoryBm25LexicalIndex());
        var captured = new AtomicReference<SearchQuery>();
        RetrievalStrategy retrieval = new RetrievalStrategy() {
            @Override public String id() { return "hybrid-rrf"; }
            @Override public List<SearchResult> retrieve(RetrievalContext candidateContext) {
                captured.set(candidateContext.query());
                return List.of(result("a", 0.03), result("b", 0.02));
            }
        };
        Reranker reranker = new Reranker() {
            @Override public String id() { return "test-cross-encoder"; }
            @Override public List<SearchResult> rerank(RetrievalContext original, List<SearchResult> candidates) {
                assertSame(query, original.query());
                return List.of(result("b", 0.99), result("a", 0.1));
            }
        };

        var strategy = new RerankingRetrievalStrategy(retrieval, reranker, 3);
        var results = strategy.retrieve(context);

        assertEquals("hybrid-rrf+rerank:test-cross-encoder", strategy.id());
        assertEquals(1, results.size());
        assertEquals("a", results.getFirst().asset().id());
        assertEquals(0, captured.get().offset());
        assertEquals(3, captured.get().limit());
    }

    @Test void capsCandidateWindowAndAllowsSmallerConfiguredWindowThanPageRequest() {
        var collection = collection();
        var context = new RetrievalContext(collection, query(0, 5), new InMemoryBm25LexicalIndex());
        var captured = new AtomicReference<SearchQuery>();
        RetrievalStrategy retrieval = new RetrievalStrategy() {
            @Override public String id() { return "dense"; }
            @Override public List<SearchResult> retrieve(RetrievalContext candidateContext) {
                captured.set(candidateContext.query());
                return List.of(result("a", 1), result("b", 2), result("c", 3));
            }
        };
        Reranker reranker = identityReranker();

        var results = new RerankingRetrievalStrategy(retrieval, reranker, 2).retrieve(context);

        assertEquals(5, captured.get().limit());
        assertEquals(List.of("a", "b", "c"), results.stream().map(r -> r.asset().id()).toList());
    }

    @Test void rejectsRerankerThatAddsDropsOrDuplicatesCandidates() {
        var context = new RetrievalContext(collection(), query(0, 2), new InMemoryBm25LexicalIndex());
        RetrievalStrategy retrieval = fixedRetrieval(result("a", 1), result("b", 2));

        assertThrows(IllegalStateException.class,
                () -> new RerankingRetrievalStrategy(retrieval, rerankerReturning(result("a", 1))).retrieve(context));
        assertThrows(IllegalStateException.class,
                () -> new RerankingRetrievalStrategy(retrieval,
                        rerankerReturning(result("a", 1), result("a", 0.5))).retrieve(context));
        assertThrows(IllegalStateException.class,
                () -> new RerankingRetrievalStrategy(retrieval,
                        rerankerReturning(result("a", 1), result("unknown", 0))).retrieve(context));
    }

    @Test void rejectsInvalidConfigurationAndDoesNotInvokeRerankerForEmptyCandidates() {
        RetrievalStrategy retrieval = fixedRetrieval();
        assertThrows(IllegalArgumentException.class,
                () -> new RerankingRetrievalStrategy(retrieval, identityReranker(), 0));
        assertThrows(IllegalArgumentException.class,
                () -> new RerankingRetrievalStrategy(retrieval, identityReranker(), 1001));

        var context = new RetrievalContext(collection(), query(0, 2), new InMemoryBm25LexicalIndex());
        var results = new RerankingRetrievalStrategy(retrieval, new Reranker() {
            @Override public String id() { return "must-not-run"; }
            @Override public List<SearchResult> rerank(RetrievalContext ignored, List<SearchResult> candidates) {
                fail("reranker should not be invoked for an empty candidate list");
                return List.of();
            }
        }).retrieve(context);
        assertTrue(results.isEmpty());

        var oversized = new RetrievalContext(collection(), query(999, 2), new InMemoryBm25LexicalIndex());
        assertThrows(IllegalArgumentException.class,
                () -> new RerankingRetrievalStrategy(fixedRetrieval(), identityReranker()).retrieve(oversized));
    }

    @Test void allowsDistinctSegmentsFromOneAssetButRejectsSegmentMutation() {
        var asset = new Asset("video-1", "docs", "test", "video-1", MediaType.VIDEO,
                URI.create("file:///tmp/video-1.mp4"), Map.of());
        var first = new MediaSegment("first", asset.id(), MediaType.TEXT,
                new TimeRangePosition(0, 1_000), Map.of("speaker", "A"));
        var second = new MediaSegment("second", asset.id(), MediaType.TEXT,
                new TimeRangePosition(1_000, 2_000), Map.of("speaker", "B"));
        var one = new SearchResult(asset, first, 0.5);
        var two = new SearchResult(asset, second, 0.4);
        var context = new RetrievalContext(collection(), query(0, 2), new InMemoryBm25LexicalIndex());
        var strategy = new RerankingRetrievalStrategy(fixedRetrieval(one, two), new Reranker() {
            @Override public String id() { return "segment-aware"; }
            @Override public List<SearchResult> rerank(RetrievalContext ignored, List<SearchResult> candidates) {
                return List.of(two, one);
            }
        }, 2);

        var ranked = strategy.retrieve(context);
        assertEquals(List.of("second", "first"),
                ranked.stream().map(result -> result.segment().orElseThrow().id()).toList());

        var mutated = new Reranker() {
            @Override public String id() { return "mutating"; }
            @Override public List<SearchResult> rerank(RetrievalContext ignored, List<SearchResult> candidates) {
                var altered = new MediaSegment("first", asset.id(), MediaType.TEXT,
                        new TimeRangePosition(0, 1_000), Map.of("speaker", "changed"));
                return List.of(new SearchResult(asset, altered, 0.9), two);
            }
        };
        assertThrows(IllegalStateException.class,
                () -> new RerankingRetrievalStrategy(fixedRetrieval(one, two), mutated, 2).retrieve(context));
    }

    private static Reranker identityReranker() {
        return new Reranker() {
            @Override public String id() { return "identity"; }
            @Override public List<SearchResult> rerank(RetrievalContext context, List<SearchResult> candidates) {
                return candidates;
            }
        };
    }

    private static Reranker rerankerReturning(SearchResult... results) {
        return new Reranker() {
            @Override public String id() { return "invalid-test"; }
            @Override public List<SearchResult> rerank(RetrievalContext context, List<SearchResult> candidates) {
                return java.util.Arrays.stream(results).limit(context.query().limit()).toList();
            }
        };
    }

    private static RetrievalStrategy fixedRetrieval(SearchResult... results) {
        return new RetrievalStrategy() {
            @Override public String id() { return "fixed"; }
            @Override public List<SearchResult> retrieve(RetrievalContext context) {
                return List.of(results);
            }
        };
    }

    private static CollectionDescriptor collection() {
        return new DefaultCollectionCatalog(new InMemoryCollectionStore()).create(
                new CollectionDefinition("docs", "Docs", "", SPACE, Set.of(MediaType.DOCUMENT), Map.of()));
    }

    private static SearchQuery query(int offset, int limit) {
        return new SearchQuery("docs", List.of(new EmbeddingInput("q", new TextContent("retrieval"))),
                Set.of(MediaType.DOCUMENT), Map.of(), offset, limit);
    }

    private static SearchResult result(String id, double score) {
        return new SearchResult(new Asset(id, "docs", "test", id, MediaType.DOCUMENT,
                URI.create("file:///tmp/" + id), Map.of()), score);
    }
}

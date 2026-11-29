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

        assertEquals(List.of("shared", "dense-only", "lexical-only"),
                fused.stream().map(r -> r.asset().id()).toList());
        assertEquals(1.0 / 61 + 1.0 / 62, fused.getFirst().score(), 1e-12);
        assertEquals(1.0 / 61, fused.get(1).score(), 1e-12);
        assertEquals(1.0 / 61, fused.get(2).score(), 1e-12);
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
        assertEquals("b", results.getFirst().asset().id());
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
        assertThrows(IllegalArgumentException.class,
                () -> new HybridRetrievalStrategy(null, new Bm25LexicalRetrievalStrategy(), 60));

        var catalog = new DefaultCollectionCatalog(new InMemoryCollectionStore());
        var collection = catalog.create(new CollectionDefinition("docs", "Docs", "", SPACE,
                Set.of(MediaType.DOCUMENT), Map.of()));
        var query = new SearchQuery("docs",
                List.of(new EmbeddingInput("q", new TextContent("retrieval"))),
                Set.of(MediaType.DOCUMENT), Map.of(), 999, 2);
        var context = new RetrievalContext(collection, query, new InMemoryBm25LexicalIndex());
        var hybrid = new HybridRetrievalStrategy((ignored) -> List.of(),
                (ignored) -> List.of(), 60);

        assertThrows(IllegalArgumentException.class, () -> hybrid.retrieve(context));
    }

    private static RetrievalStrategy strategy(String id, AtomicInteger calls,
                                               AtomicReference<SearchQuery> captured,
                                               List<SearchResult> results) {
        return new RetrievalStrategy() {
            @Override public String id() { return id; }
            @Override public List<SearchResult> retrieve(RetrievalContext context) {
                calls.incrementAndGet();
                captured.set(context.query());
                return results;
            }
        };
    }

    private static RetrievalStrategy strategy(java.util.function.Function<RetrievalContext, List<SearchResult>> fn) {
        return new RetrievalStrategy() {
            @Override public String id() { return "stub"; }
            @Override public List<SearchResult> retrieve(RetrievalContext context) { return fn.apply(context); }
        };
    }

    private static SearchResult result(String id, double score) {
        var asset = new Asset(id, "docs", "test", id, MediaType.DOCUMENT,
                URI.create("file:///tmp/" + id), Map.of());
        return new SearchResult(asset, score);
    }
}

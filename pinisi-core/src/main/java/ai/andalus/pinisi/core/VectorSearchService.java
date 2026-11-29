package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.CollectionCatalog;
import ai.andalus.pinisi.api.CollectionNotFoundException;
import ai.andalus.pinisi.api.EmbeddingInput;
import ai.andalus.pinisi.api.SearchQuery;
import ai.andalus.pinisi.api.SearchRequest;
import ai.andalus.pinisi.api.SearchResult;
import ai.andalus.pinisi.api.TextContent;
import ai.andalus.pinisi.spi.EmbeddingExecutor;
import ai.andalus.pinisi.spi.RetrievalContext;
import ai.andalus.pinisi.spi.RetrievalStrategy;
import ai.andalus.pinisi.spi.VectorStore;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Collection-aware retrieval facade. Collection resolution and strategy
 * dispatch live here; ranking and candidate execution belong to strategies.
 */
public final class VectorSearchService {
    private final String providerId;
    private final CollectionCatalog collections;
    private final EmbeddingExecutor embeddings;
    private final VectorStore vectors;
    private final RetrievalStrategy strategy;

    /** Backward-compatible constructor using the built-in dense strategy. */
    public VectorSearchService(String providerId, CollectionCatalog collections,
                               MultimodalEmbeddingService embeddings, VectorStore vectors) {
        this(providerId, collections, embeddings, vectors, new DenseVectorRetrievalStrategy());
    }

    /** Allows applications to supply an alternative retrieval strategy. */
    public VectorSearchService(String providerId, CollectionCatalog collections,
                               EmbeddingExecutor embeddings, VectorStore vectors,
                               RetrievalStrategy strategy) {
        if (providerId == null || providerId.isBlank()) {
            throw new IllegalArgumentException("providerId must not be blank");
        }
        this.providerId = providerId;
        this.collections = Objects.requireNonNull(collections, "collections");
        this.embeddings = Objects.requireNonNull(embeddings, "embeddings");
        this.vectors = Objects.requireNonNull(vectors, "vectors");
        this.strategy = Objects.requireNonNull(strategy, "strategy");
        if (strategy.id() == null || strategy.id().isBlank()) {
            throw new IllegalArgumentException("strategy id must not be blank");
        }
    }

    /** Backward-compatible adapter for the original text-only request. */
    public List<SearchResult> search(SearchRequest request) {
        Objects.requireNonNull(request, "request");
        return search(new SearchQuery(request.collectionId(),
                List.of(new EmbeddingInput("query", new TextContent(request.query()))),
                Set.of(request.targetType()), Map.of(), 0, request.limit()));
    }

    /** Resolves the collection and delegates execution to the configured strategy. */
    public List<SearchResult> search(SearchQuery request) {
        Objects.requireNonNull(request, "request");
        var collection = collections.find(request.collectionId())
                .orElseThrow(() -> new CollectionNotFoundException(request.collectionId()));
        return strategy.retrieve(new RetrievalContext(providerId, collection, request, embeddings, vectors));
    }

    /** Exposes the stable identifier of the configured retrieval algorithm. */
    public String strategyId() {
        return strategy.id();
    }
}

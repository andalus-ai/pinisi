package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.CollectionCatalog;
import ai.andalus.pinisi.api.CollectionNotFoundException;
import ai.andalus.pinisi.api.EmbeddingInput;
import ai.andalus.pinisi.api.SearchQuery;
import ai.andalus.pinisi.api.SearchRequest;
import ai.andalus.pinisi.api.SearchResult;
import ai.andalus.pinisi.api.TextContent;
import ai.andalus.pinisi.spi.AssetIngestionLeaseStore;
import ai.andalus.pinisi.spi.AssetLifecycleStore;
import ai.andalus.pinisi.spi.EmbeddingExecutor;
import ai.andalus.pinisi.spi.LexicalIndex;
import ai.andalus.pinisi.spi.RetrievalContext;
import ai.andalus.pinisi.spi.RetrievalStrategy;
import ai.andalus.pinisi.spi.SegmentManifestStore;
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
    private final CollectionCatalog collections;
    private final String providerId;
    private final EmbeddingExecutor embeddings;
    private final VectorStore vectors;
    private final LexicalIndex lexicalIndex;
    private final RetrievalStrategy strategy;
    private final SegmentManifestStore segmentManifests;
    private final AssetLifecycleStore assetLifecycles;
    private final AssetIngestionLeaseStore assetIngestionLeases;

    /** Backward-compatible constructor using the built-in dense strategy. */
    public VectorSearchService(String providerId, CollectionCatalog collections,
                               MultimodalEmbeddingService embeddings, VectorStore vectors) {
        this(providerId, collections, embeddings, vectors, null, new DenseVectorRetrievalStrategy());
    }

    /** Dense search with active segment-generation visibility enabled. */
    public VectorSearchService(String providerId, CollectionCatalog collections,
                               MultimodalEmbeddingService embeddings, VectorStore vectors,
                               SegmentManifestStore segmentManifests) {
        this(providerId, collections, embeddings, vectors, null, new DenseVectorRetrievalStrategy(), segmentManifests);
    }

    /** Backward-compatible constructor for explicitly selected dense strategies. */
    public VectorSearchService(String providerId, CollectionCatalog collections,
                               EmbeddingExecutor embeddings, VectorStore vectors,
                               RetrievalStrategy strategy) {
        this(providerId, collections, embeddings, vectors, null, strategy, null);
    }

    /** Constructor for a lexical-only deployment; no embedding provider is required. */
    public VectorSearchService(CollectionCatalog collections, LexicalIndex lexicalIndex,
                               RetrievalStrategy strategy) {
        this(null, collections, null, null, lexicalIndex, strategy, null);
    }

    /** Lexical-only search with active segment-generation visibility enabled. */
    public VectorSearchService(CollectionCatalog collections, LexicalIndex lexicalIndex,
                               RetrievalStrategy strategy, SegmentManifestStore segmentManifests) {
        this(null, collections, null, null, lexicalIndex, strategy, segmentManifests);
    }

    /** Constructor for dense, lexical, or hybrid strategies with their required resources. */
    public VectorSearchService(String providerId, CollectionCatalog collections,
                               EmbeddingExecutor embeddings, VectorStore vectors,
                               LexicalIndex lexicalIndex, RetrievalStrategy strategy) {
        this(providerId, collections, embeddings, vectors, lexicalIndex, strategy, null, null);
    }

    /** Constructor that enforces active segment-generation visibility during retrieval. */
    public VectorSearchService(String providerId, CollectionCatalog collections,
                               EmbeddingExecutor embeddings, VectorStore vectors,
                               LexicalIndex lexicalIndex, RetrievalStrategy strategy,
                               SegmentManifestStore segmentManifests) {
        this(providerId, collections, embeddings, vectors, lexicalIndex, strategy, segmentManifests, null);
    }

    /** Enforces both active segment manifests and asset lifecycle generations. */
    public VectorSearchService(String providerId, CollectionCatalog collections,
                               EmbeddingExecutor embeddings, VectorStore vectors,
                               LexicalIndex lexicalIndex, RetrievalStrategy strategy,
                               SegmentManifestStore segmentManifests, AssetLifecycleStore assetLifecycles) {
        this(providerId, collections, embeddings, vectors, lexicalIndex, strategy, segmentManifests, assetLifecycles, null);
    }

    /**
     * Full retrieval configuration. When {@code assetIngestionLeases} is supplied, a record is visible only if its fencing
     * token equals the asset's latest persisted token (see {@code SegmentManifestVisibility}). It must be the same provider
     * that the ingestion services write through, otherwise stale writes cannot be recognised.
     */
    public VectorSearchService(String providerId, CollectionCatalog collections,
                               EmbeddingExecutor embeddings, VectorStore vectors,
                               LexicalIndex lexicalIndex, RetrievalStrategy strategy,
                               SegmentManifestStore segmentManifests, AssetLifecycleStore assetLifecycles,
                               AssetIngestionLeaseStore assetIngestionLeases) {
        this.collections = Objects.requireNonNull(collections, "collections");
        if ((embeddings == null) != (vectors == null)) {
            throw new IllegalArgumentException("embeddings and vectors must be supplied together");
        }
        if (embeddings != null && (providerId == null || providerId.isBlank())) {
            throw new IllegalArgumentException("providerId must not be blank when dense resources are supplied");
        }
        if (embeddings == null && lexicalIndex == null) {
            throw new IllegalArgumentException("at least one retrieval resource must be supplied");
        }
        this.providerId = providerId;
        this.embeddings = embeddings;
        this.vectors = vectors;
        this.lexicalIndex = lexicalIndex;
        this.strategy = Objects.requireNonNull(strategy, "strategy");
        this.segmentManifests = segmentManifests;
        this.assetLifecycles = assetLifecycles;
        this.assetIngestionLeases = assetIngestionLeases;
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
        return strategy.retrieve(new RetrievalContext(providerId, collection, request,
                embeddings, vectors, lexicalIndex, segmentManifests, assetLifecycles, assetIngestionLeases));
    }

    /** Exposes the stable identifier of the configured retrieval algorithm. */
    public String strategyId() {
        return strategy.id();
    }
}

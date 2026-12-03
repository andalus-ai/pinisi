package ai.andalus.pinisi.spi;

import ai.andalus.pinisi.api.CollectionDescriptor;
import ai.andalus.pinisi.api.SearchQuery;
import ai.andalus.pinisi.spi.AssetIngestionLeaseStore;
import java.util.Objects;

/** Immutable request context and strategy-specific resources. */
public record RetrievalContext(String providerId, CollectionDescriptor collection, SearchQuery query,
        EmbeddingExecutor embeddings, VectorStore vectors, LexicalIndex lexicalIndex,
        SegmentManifestStore segmentManifests, AssetLifecycleStore assetLifecycles,
        AssetIngestionLeaseStore assetIngestionLeases) {
    public RetrievalContext {
        Objects.requireNonNull(collection, "collection");
        Objects.requireNonNull(query, "query");
        if ((embeddings == null) != (vectors == null))
            throw new IllegalArgumentException("embeddings and vectors must be supplied together");
        if (embeddings != null && (providerId == null || providerId.isBlank()))
            throw new IllegalArgumentException("providerId must not be blank when dense resources are supplied");
        if (embeddings == null && lexicalIndex == null)
            throw new IllegalArgumentException("at least one retrieval resource must be supplied");
    }
    public RetrievalContext(String providerId, CollectionDescriptor collection, SearchQuery query,
            EmbeddingExecutor embeddings, VectorStore vectors, LexicalIndex lexicalIndex,
            SegmentManifestStore segmentManifests, AssetLifecycleStore assetLifecycles) {
        this(providerId, collection, query, embeddings, vectors, lexicalIndex, segmentManifests, assetLifecycles, null);
    }
    public RetrievalContext(String providerId, CollectionDescriptor collection, SearchQuery query,
            EmbeddingExecutor embeddings, VectorStore vectors, LexicalIndex lexicalIndex,
            SegmentManifestStore segmentManifests) {
        this(providerId, collection, query, embeddings, vectors, lexicalIndex, segmentManifests, null, null);
    }
    public RetrievalContext(String providerId, CollectionDescriptor collection, SearchQuery query,
            EmbeddingExecutor embeddings, VectorStore vectors, LexicalIndex lexicalIndex) {
        this(providerId, collection, query, embeddings, vectors, lexicalIndex, null, null, null);
    }
    public RetrievalContext(String providerId, CollectionDescriptor collection, SearchQuery query,
            EmbeddingExecutor embeddings, VectorStore vectors) {
        this(providerId, collection, query, embeddings, vectors, null, null, null, null);
    }
    public RetrievalContext(CollectionDescriptor collection, SearchQuery query, LexicalIndex lexicalIndex) {
        this(null, collection, query, null, null, Objects.requireNonNull(lexicalIndex, "lexicalIndex"), null, null, null);
    }
    public String requireProviderId() {
        if (providerId == null) throw new IllegalStateException("This retrieval context has no embedding provider");
        return providerId;
    }
    public EmbeddingExecutor requireEmbeddings() {
        if (embeddings == null) throw new IllegalStateException("This retrieval context has no embedding executor");
        return embeddings;
    }
    public VectorStore requireVectors() {
        if (vectors == null) throw new IllegalStateException("This retrieval context has no vector store");
        return vectors;
    }
    public LexicalIndex requireLexicalIndex() {
        if (lexicalIndex == null) throw new IllegalStateException("This retrieval context has no lexical index");
        return lexicalIndex;
    }
}

package ai.andalus.pinisi.spi;

import ai.andalus.pinisi.api.CollectionDescriptor;
import ai.andalus.pinisi.api.SearchQuery;
import java.util.Objects;

/** Immutable dependencies and request context supplied to a retrieval strategy. */
public record RetrievalContext(
        String providerId,
        CollectionDescriptor collection,
        SearchQuery query,
        EmbeddingExecutor embeddings,
        VectorStore vectors) {
    public RetrievalContext {
        if (providerId == null || providerId.isBlank()) {
            throw new IllegalArgumentException("providerId must not be blank");
        }
        Objects.requireNonNull(collection, "collection");
        Objects.requireNonNull(query, "query");
        Objects.requireNonNull(embeddings, "embeddings");
        Objects.requireNonNull(vectors, "vectors");
    }
}

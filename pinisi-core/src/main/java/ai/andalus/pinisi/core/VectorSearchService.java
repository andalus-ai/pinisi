package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.CollectionCatalog;
import ai.andalus.pinisi.api.CollectionDescriptor;
import ai.andalus.pinisi.api.CollectionNotFoundException;
import ai.andalus.pinisi.api.EmbeddingInput;
import ai.andalus.pinisi.api.EmbeddingRequest;
import ai.andalus.pinisi.api.EmbeddingResponse;
import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.api.SearchRequest;
import ai.andalus.pinisi.api.SearchResult;
import ai.andalus.pinisi.api.TextContent;
import ai.andalus.pinisi.spi.VectorStore;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Executes text-originated vector retrieval against a collection's canonical
 * embedding space. Collection lifecycle, modality compatibility, embedding,
 * and storage remain separate collaborators.
 */
public final class VectorSearchService {
    private static final String QUERY_INPUT_ID = "pinisi-search-query";

    private final String providerId;
    private final CollectionCatalog collections;
    private final MultimodalEmbeddingService embeddings;
    private final VectorStore vectors;

    public VectorSearchService(String providerId, CollectionCatalog collections,
                               MultimodalEmbeddingService embeddings, VectorStore vectors) {
        if (providerId == null || providerId.isBlank()) {
            throw new IllegalArgumentException("providerId must not be blank");
        }
        this.providerId = providerId;
        this.collections = Objects.requireNonNull(collections, "collections");
        this.embeddings = Objects.requireNonNull(embeddings, "embeddings");
        this.vectors = Objects.requireNonNull(vectors, "vectors");
    }

    public List<SearchResult> search(SearchRequest request) {
        Objects.requireNonNull(request, "request");
        CollectionDescriptor collection = collections.find(request.collectionId())
                .orElseThrow(() -> new CollectionNotFoundException(request.collectionId()));

        MediaType target = request.targetType();
        if (!collection.definition().indexedModalities().contains(target)) {
            throw new IllegalArgumentException("Collection " + collection.id()
                    + " does not index target modality " + target);
        }
        if (!embeddings.supportsPair(providerId, MediaType.TEXT, target)) {
            throw new IllegalArgumentException("Embedding provider " + providerId
                    + " does not support text-to-" + target.name().toLowerCase() + " retrieval");
        }

        EmbeddingResponse response = embeddings.embed(providerId, new EmbeddingRequest(
                List.of(new EmbeddingInput(QUERY_INPUT_ID, new TextContent(request.query()))),
                collection.definition().embeddingSpace().id(), Map.of()));
        var query = response.results().getFirst().embedding();
        if (!collection.definition().embeddingSpace().equals(query.space())) {
            throw new EmbeddingSpaceMismatchException(
                    "Query embedding space does not match collection " + collection.id());
        }
        if (query.modality() != MediaType.TEXT) {
            throw new IllegalStateException("Text query embedding must retain TEXT modality");
        }

        return vectors.search(collection, query, target, request.limit()).stream()
                .map(match -> new SearchResult(match.record().asset(), match.score()))
                .toList();
    }
}

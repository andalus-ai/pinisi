package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.CollectionCatalog;
import ai.andalus.pinisi.api.CollectionDescriptor;
import ai.andalus.pinisi.api.CollectionNotFoundException;
import ai.andalus.pinisi.api.EmbeddingRequest;
import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.api.SearchQuery;
import ai.andalus.pinisi.api.SearchRequest;
import ai.andalus.pinisi.api.SearchResult;
import ai.andalus.pinisi.spi.VectorStore;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Executes multimodal vector retrieval against a collection's canonical
 * embedding space. Query preparation and result fusion are kept separate from
 * collection lifecycle and vector persistence.
 */
public final class VectorSearchService {
    private final String providerId;
    private final CollectionCatalog collections;
    private final MultimodalEmbeddingService embeddings;
    private final VectorStore vectors;

    public VectorSearchService(String providerId, CollectionCatalog collections,
                               MultimodalEmbeddingService embeddings, VectorStore vectors) {
        if (providerId == null || providerId.isBlank())
            throw new IllegalArgumentException("providerId must not be blank");
        this.providerId = providerId;
        this.collections = Objects.requireNonNull(collections, "collections");
        this.embeddings = Objects.requireNonNull(embeddings, "embeddings");
        this.vectors = Objects.requireNonNull(vectors, "vectors");
    }

    /** Backward-compatible adapter for the original text-only request. */
    public List<SearchResult> search(SearchRequest request) {
        Objects.requireNonNull(request, "request");
        var query = new SearchQuery(request.collectionId(),
                List.of(new ai.andalus.pinisi.api.EmbeddingInput("query", new ai.andalus.pinisi.api.TextContent(request.query()))),
                java.util.Set.of(request.targetType()), request.limit());
        return search(query);
    }

    /**
     * Executes each declared query input against each requested target modality.
     * Duplicate assets are fused using their highest similarity score, then
     * globally sorted and paginated deterministically.
     */
    public List<SearchResult> search(SearchQuery request) {
        Objects.requireNonNull(request, "request");
        CollectionDescriptor collection = collections.find(request.collectionId())
                .orElseThrow(() -> new CollectionNotFoundException(request.collectionId()));

        for (MediaType target : request.targetModalities()) {
            if (!collection.definition().indexedModalities().contains(target))
                throw new IllegalArgumentException("Collection " + collection.id()
                        + " does not index target modality " + target);
            for (var input : request.inputs()) {
                if (!embeddings.supportsPair(providerId, input.content().mediaType(), target))
                    throw new IllegalArgumentException("Embedding provider " + providerId
                            + " does not support " + input.content().mediaType()
                            + "-to-" + target + " retrieval");
            }
        }

        var embedded = embeddings.embed(providerId, new EmbeddingRequest(request.inputs(),
                collection.definition().embeddingSpace().id(), Map.of()));
        Map<String, ai.andalus.pinisi.api.EmbeddingVector> queryVectors = new HashMap<>();
        for (var result : embedded.results()) {
            var vector = result.embedding();
            if (!collection.definition().embeddingSpace().equals(vector.space()))
                throw new EmbeddingSpaceMismatchException(
                        "Query embedding space does not match collection " + collection.id());
            var input = request.inputs().stream()
                    .filter(candidate -> candidate.id().equals(result.inputId())).findFirst().orElseThrow();
            if (vector.modality() != input.content().mediaType())
                throw new IllegalStateException("Query embedding modality does not match input " + result.inputId());
            queryVectors.put(result.inputId(), vector);
        }

        int candidateLimit = Math.addExact(request.offset(), request.limit());
        Map<String, SearchResult> fused = new HashMap<>();
        for (MediaType target : request.targetModalities()) {
            for (var input : request.inputs()) {
                var matches = vectors.search(collection, queryVectors.get(input.id()), target,
                        request.metadataFilters(), 0, candidateLimit);
                for (var match : matches) {
                    var asset = match.record().asset();
                    fused.merge(asset.id(), new SearchResult(asset, match.score()),
                            (left, right) -> left.score() >= right.score() ? left : right);
                }
            }
        }

        List<SearchResult> ranked = new ArrayList<>(fused.values());
        ranked.sort(Comparator.comparingDouble(SearchResult::score).reversed()
                .thenComparing(result -> result.asset().id()));
        return ranked.stream().skip(request.offset()).limit(request.limit()).toList();
    }
}

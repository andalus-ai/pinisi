package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.EmbeddingRequest;
import ai.andalus.pinisi.api.EmbeddingSpaceMismatchException;
import ai.andalus.pinisi.api.EmbeddingVector;
import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.api.SearchQuery;
import ai.andalus.pinisi.api.SearchResult;
import ai.andalus.pinisi.spi.RetrievalContext;
import ai.andalus.pinisi.spi.RetrievalStrategy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Dense multimodal retrieval with deterministic max-score asset fusion. */
public final class DenseVectorRetrievalStrategy implements RetrievalStrategy {
    @Override
    public String id() {
        return "dense";
    }

    @Override
    public List<SearchResult> retrieve(RetrievalContext context) {
        SearchQuery request = context.query();
        var collection = context.collection();

        validateCapabilities(context, request);
        var embedded = context.requireEmbeddings().embed(context.requireProviderId(), new EmbeddingRequest(
                request.inputs(), collection.definition().embeddingSpace().id(), Map.of()));

        Map<String, EmbeddingVector> queryVectors = new HashMap<>();
        for (var result : embedded.results()) {
            EmbeddingVector vector = result.embedding();
            if (!collection.definition().embeddingSpace().equals(vector.space())) {
                throw new EmbeddingSpaceMismatchException(
                        "Query embedding space does not match collection " + collection.id());
            }
            var input = request.inputs().stream()
                    .filter(candidate -> candidate.id().equals(result.inputId()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException(
                            "Embedding provider returned an unknown input id: " + result.inputId()));
            if (vector.modality() != input.content().mediaType()) {
                throw new IllegalStateException(
                        "Query embedding modality does not match input " + result.inputId());
            }
            if (queryVectors.putIfAbsent(result.inputId(), vector) != null) {
                throw new IllegalStateException(
                        "Embedding provider returned duplicate input id: " + result.inputId());
            }
        }
        if (queryVectors.size() != request.inputs().size()) {
            throw new IllegalStateException("Embedding provider did not return one vector for every query input");
        }

        int candidateLimit = Math.addExact(request.offset(), request.limit());
        Map<String, SearchResult> fused = new HashMap<>();
        for (MediaType target : request.targetModalities()) {
            for (var input : request.inputs()) {
                var matches = context.requireVectors().search(collection, queryVectors.get(input.id()), target,
                        request.metadataFilters(), 0, candidateLimit);
                for (var match : matches) {
                    var asset = match.record().asset();
                    fused.merge(match.record().segment().map(value -> "segment:" + value.qualifiedId()).orElse("asset:" + asset.id()),
                            new SearchResult(asset, match.record().segment(), match.score()),
                            (left, right) -> left.score() >= right.score() ? left : right);
                }
            }
        }

        List<SearchResult> ranked = new ArrayList<>(fused.values());
        ranked.sort(Comparator.comparingDouble(SearchResult::score).reversed()
                .thenComparing(SearchResult::hitId));
        return ranked.stream().skip(request.offset()).limit(request.limit()).toList();
    }

    private static void validateCapabilities(RetrievalContext context, SearchQuery request) {
        for (MediaType target : request.targetModalities()) {
            if (!context.collection().definition().indexedModalities().contains(target)) {
                throw new IllegalArgumentException("Collection " + context.collection().id()
                        + " does not index target modality " + target);
            }
            for (var input : request.inputs()) {
                MediaType source = input.content().mediaType();
                if (!context.requireEmbeddings().supportsPair(context.requireProviderId(), source, target)) {
                    throw new IllegalArgumentException("Embedding provider " + context.requireProviderId()
                            + " does not support " + source + "-to-" + target + " retrieval");
                }
            }
        }
    }
}

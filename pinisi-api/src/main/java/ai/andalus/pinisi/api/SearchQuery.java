package ai.andalus.pinisi.api;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable multimodal retrieval request.
 *
 * <p>Inputs describe query-side content; target modalities describe indexed
 * document content. Metadata filters match exact key/value pairs against vector,
 * segment or asset metadata. Result granularity defaults to asset-level for
 * backwards compatibility.</p>
 */
public record SearchQuery(String collectionId, List<EmbeddingInput> inputs,
                          Set<MediaType> targetModalities,
                          Map<String, String> metadataFilters,
                          int offset, int limit,
                          ResultGranularity resultGranularity) {
    public SearchQuery {
        if (collectionId == null || collectionId.isBlank())
            throw new IllegalArgumentException("collectionId must not be blank");
        Objects.requireNonNull(inputs, "inputs");
        if (inputs.isEmpty()) throw new IllegalArgumentException("inputs must not be empty");
        inputs = List.copyOf(inputs);
        var ids = new HashSet<String>();
        for (EmbeddingInput input : inputs) {
            Objects.requireNonNull(input, "input");
            if (!ids.add(input.id())) throw new IllegalArgumentException("input ids must be unique");
        }
        Objects.requireNonNull(targetModalities, "targetModalities");
        targetModalities = Set.copyOf(targetModalities);
        if (targetModalities.isEmpty()) throw new IllegalArgumentException("targetModalities must not be empty");
        metadataFilters = metadataFilters == null ? Map.of() : Map.copyOf(metadataFilters);
        if (metadataFilters.keySet().stream().anyMatch(key -> key == null || key.isBlank()))
            throw new IllegalArgumentException("metadata filter keys must not be blank");
        if (offset < 0) throw new IllegalArgumentException("offset must not be negative");
        if (limit < 1 || limit > 1000) throw new IllegalArgumentException("limit must be between 1 and 1000");
        Math.addExact(offset, limit);
        resultGranularity = Objects.requireNonNull(resultGranularity, "resultGranularity");
    }

    /** Preserves the original six-argument request constructor. */
    public SearchQuery(String collectionId, List<EmbeddingInput> inputs,
                       Set<MediaType> targetModalities, Map<String, String> metadataFilters,
                       int offset, int limit) {
        this(collectionId, inputs, targetModalities, metadataFilters, offset, limit, ResultGranularity.ASSET);
    }

    /** Preserves the original compact request constructor. */
    public SearchQuery(String collectionId, List<EmbeddingInput> inputs,
                       Set<MediaType> targetModalities, int limit) {
        this(collectionId, inputs, targetModalities, Map.of(), 0, limit, ResultGranularity.ASSET);
    }

    /** Convenience constructor for callers that only need to select granularity. */
    public SearchQuery(String collectionId, List<EmbeddingInput> inputs,
                       Set<MediaType> targetModalities, int limit,
                       ResultGranularity resultGranularity) {
        this(collectionId, inputs, targetModalities, Map.of(), 0, limit, resultGranularity);
    }
}

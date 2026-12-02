package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.EmbeddingRequest;
import ai.andalus.pinisi.api.EmbeddingVector;
import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.api.ResultGranularity;
import ai.andalus.pinisi.api.SearchQuery;
import ai.andalus.pinisi.api.SearchResult;
import ai.andalus.pinisi.api.VectorMatch;
import ai.andalus.pinisi.api.VectorRecord;
import ai.andalus.pinisi.spi.RetrievalContext;
import ai.andalus.pinisi.spi.RetrievalStrategy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Dense multimodal retrieval with configurable asset or segment result identity. */
public final class DenseVectorRetrievalStrategy implements RetrievalStrategy {
    private static final int MANIFEST_SCAN_PAGE_SIZE = 256;
    @Override public String id() { return "dense"; }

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
            if (!collection.definition().embeddingSpace().equals(vector.space()))
                throw new EmbeddingSpaceMismatchException("Query embedding space does not match collection " + collection.id());
            var input = request.inputs().stream().filter(candidate -> candidate.id().equals(result.inputId()))
                    .findFirst().orElseThrow(() -> new IllegalStateException(
                            "Embedding provider returned an unknown input id: " + result.inputId()));
            if (vector.modality() != input.content().mediaType())
                throw new IllegalStateException("Query embedding modality does not match input " + result.inputId());
            if (queryVectors.putIfAbsent(result.inputId(), vector) != null)
                throw new IllegalStateException("Embedding provider returned duplicate input id: " + result.inputId());
        }
        if (queryVectors.size() != request.inputs().size())
            throw new IllegalStateException("Embedding provider did not return one vector for every query input");

        int candidateLimit = Math.addExact(request.offset(), request.limit());
        SegmentManifestVisibility visibility = new SegmentManifestVisibility(context);
        Map<String, SearchResult> fused = new HashMap<>();
        for (MediaType target : request.targetModalities()) {
            for (var input : request.inputs()) {
                List<VectorMatch> matches = searchCandidates(context, queryVectors.get(input.id()), target,
                        request, candidateLimit, visibility);
                for (var match : matches) {
                    VectorRecord record = match.record();
                    SearchResultAggregation.add(fused, record.asset(), record.segment(), match.score(),
                            request.resultGranularity());
                }
            }
        }
        List<SearchResult> ranked = SearchResultAggregation.ranked(fused);
        return ranked.stream().skip(request.offset()).limit(request.limit()).toList();
    }

    private static List<VectorMatch> searchCandidates(RetrievalContext context, EmbeddingVector query,
            MediaType target, SearchQuery request, int candidateLimit, SegmentManifestVisibility visibility) {
        var store = context.requireVectors();
        if (!visibility.enabled())
            return store.search(context.collection(), query, target, request.metadataFilters(),
                    request.resultGranularity(), 0, candidateLimit);

        List<VectorMatch> visible = new ArrayList<>();
        Set<String> identities = new HashSet<>();
        int offset = 0;
        while (identities.size() < candidateLimit) {
            List<VectorMatch> page = store.search(context.collection(), query, target, request.metadataFilters(),
                    ResultGranularity.SEGMENT, offset, MANIFEST_SCAN_PAGE_SIZE);
            if (page.isEmpty()) break;
            offset += page.size();
            for (VectorMatch match : page) {
                if (visibility.vectorVisible(match.record())
                        && identities.add(identity(match.record(), request.resultGranularity()))) {
                    visible.add(match);
                    if (identities.size() == candidateLimit) break;
                }
            }
            if (page.size() < MANIFEST_SCAN_PAGE_SIZE) break;
        }
        return List.copyOf(visible);
    }

    private static String identity(VectorRecord record, ResultGranularity granularity) {
        if (granularity == ResultGranularity.ASSET) return record.asset().id();
        return record.segment().map(segment -> segment.qualifiedId()).orElse(record.asset().id());
    }

    private static void validateCapabilities(RetrievalContext context, SearchQuery request) {
        for (MediaType target : request.targetModalities()) {
            if (!context.collection().definition().indexedModalities().contains(target))
                throw new IllegalArgumentException("Collection " + context.collection().id()
                        + " does not index target modality " + target);
            for (var input : request.inputs()) {
                MediaType source = input.content().mediaType();
                if (!context.requireEmbeddings().supportsPair(context.requireProviderId(), source, target))
                    throw new IllegalArgumentException("Embedding provider " + context.requireProviderId()
                            + " does not support " + source + "-to-" + target + " retrieval");
            }
        }
    }
}

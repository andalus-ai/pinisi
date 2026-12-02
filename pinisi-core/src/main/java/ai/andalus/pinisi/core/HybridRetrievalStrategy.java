package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.ResultGranularity;
import ai.andalus.pinisi.api.SearchQuery;
import ai.andalus.pinisi.api.SearchResult;
import ai.andalus.pinisi.spi.RetrievalContext;
import ai.andalus.pinisi.spi.RetrievalStrategy;
import ai.andalus.pinisi.spi.SegmentManifestStore;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Combines dense and lexical ranked lists using Reciprocal Rank Fusion (RRF).
 * Raw component scores are deliberately ignored because dense and lexical
 * scores have different scales. The returned score is an RRF score.
 */
public final class HybridRetrievalStrategy implements RetrievalStrategy {
    private static final int DEFAULT_RANK_CONSTANT = 60;
    private static final int MAX_CANDIDATE_WINDOW = 1000;

    private final RetrievalStrategy dense;
    private final RetrievalStrategy lexical;
    private final int rankConstant;

    public HybridRetrievalStrategy() {
        this(new DenseVectorRetrievalStrategy(), new Bm25LexicalRetrievalStrategy(), DEFAULT_RANK_CONSTANT);
    }

    public HybridRetrievalStrategy(RetrievalStrategy dense, RetrievalStrategy lexical, int rankConstant) {
        this.dense = Objects.requireNonNull(dense, "dense");
        this.lexical = Objects.requireNonNull(lexical, "lexical");
        if (dense == lexical) throw new IllegalArgumentException("dense and lexical strategies must be distinct");
        if (rankConstant < 1) throw new IllegalArgumentException("rankConstant must be positive");
        this.rankConstant = rankConstant;
    }

    @Override
    public String id() {
        return "hybrid-rrf";
    }

    @Override
    public List<SearchResult> retrieve(RetrievalContext context) {
        Objects.requireNonNull(context, "context");
        SearchQuery request = context.query();
        int candidateLimit = Math.addExact(request.offset(), request.limit());
        if (candidateLimit > MAX_CANDIDATE_WINDOW) {
            throw new IllegalArgumentException("Hybrid retrieval candidate window must not exceed "
                    + MAX_CANDIDATE_WINDOW + " (offset + limit)");
        }

        // Component strategies return an unpaginated candidate window; pagination happens after fusion.
        SearchQuery candidateQuery = new SearchQuery(request.collectionId(), request.inputs(),
                request.targetModalities(), request.metadataFilters(), 0, candidateLimit,
                request.resultGranularity());
        SegmentManifestStore manifests = context.segmentManifests() == null ? null
                : new RetrievalSegmentManifestSnapshot(context.segmentManifests());
        RetrievalContext candidateContext = new RetrievalContext(context.providerId(), context.collection(),
                candidateQuery, context.embeddings(), context.vectors(), context.lexicalIndex(), manifests);

        List<SearchResult> denseCandidates = dense.retrieve(candidateContext);
        List<SearchResult> lexicalCandidates = lexical.retrieve(candidateContext);
        return fuse(denseCandidates, lexicalCandidates, rankConstant, request.offset(), request.limit(),
                request.resultGranularity());
    }

    static List<SearchResult> fuse(List<SearchResult> dense, List<SearchResult> lexical,
                                  int rankConstant, int offset, int limit) {
        return fuse(dense, lexical, rankConstant, offset, limit, ResultGranularity.ASSET);
    }

    static List<SearchResult> fuse(List<SearchResult> dense, List<SearchResult> lexical,
                                  int rankConstant, int offset, int limit,
                                  ResultGranularity granularity) {
        Objects.requireNonNull(dense, "dense");
        Objects.requireNonNull(lexical, "lexical");
        Objects.requireNonNull(granularity, "granularity");
        if (rankConstant < 1) throw new IllegalArgumentException("rankConstant must be positive");
        if (offset < 0) throw new IllegalArgumentException("offset must not be negative");
        if (limit < 1) throw new IllegalArgumentException("limit must be positive");

        Map<String, FusionEntry> fused = new HashMap<>();
        accumulate(fused, dense, rankConstant, granularity);
        accumulate(fused, lexical, rankConstant, granularity);

        List<SearchResult> ranked = new ArrayList<>(fused.size());
        for (FusionEntry entry : fused.values()) {
            SearchResult result = entry.result;
            ranked.add(granularity == ResultGranularity.SEGMENT
                    ? new SearchResult(result.asset(), result.segment(), entry.score)
                    : new SearchResult(result.asset(), entry.score));
        }
        ranked.sort(Comparator.comparingDouble(SearchResult::score).reversed()
                .thenComparing(result -> result.asset().id())
                .thenComparing(SearchResult::hitId));
        return ranked.stream().skip(offset).limit(limit).toList();
    }

    private static void accumulate(Map<String, FusionEntry> fused, List<SearchResult> ranked,
                                   int rankConstant, ResultGranularity granularity) {
        Set<String> seenInList = new HashSet<>();
        int rank = 0;
        for (SearchResult result : ranked) {
            Objects.requireNonNull(result, "retrieval strategy returned a null result");
            String key = SearchResultAggregation.fusionKey(result, granularity);
            if (!seenInList.add(key)) continue;
            rank++;
            double contribution = 1.0d / (rankConstant + rank);
            FusionEntry entry = fused.computeIfAbsent(key, ignored -> new FusionEntry(result));
            entry.score += contribution;
            if (result.score() > entry.result.score()) entry.result = result;
        }
    }

    private static final class FusionEntry {
        private SearchResult result;
        private double score;

        private FusionEntry(SearchResult result) {
            this.result = result;
        }
    }
}

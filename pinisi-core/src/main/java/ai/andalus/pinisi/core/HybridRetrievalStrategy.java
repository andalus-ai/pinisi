package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.SearchQuery;
import ai.andalus.pinisi.api.SearchResult;
import ai.andalus.pinisi.spi.RetrievalContext;
import ai.andalus.pinisi.spi.RetrievalStrategy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Combines dense and lexical ranked lists using Reciprocal Rank Fusion (RRF).
 *
 * <p>Raw component scores are deliberately ignored: cosine similarity and BM25
 * scores have different scales and are not directly comparable. The returned
 * {@link SearchResult#score()} is an RRF score, not a similarity or probability.</p>
 */
public final class HybridRetrievalStrategy implements RetrievalStrategy {
    private static final int DEFAULT_RANK_CONSTANT = 60;
    private static final int MAX_CANDIDATE_WINDOW = 1000;

    private final RetrievalStrategy dense;
    private final RetrievalStrategy lexical;
    private final int rankConstant;

    /** Uses the built-in dense and BM25 retrieval strategies with the standard RRF constant. */
    public HybridRetrievalStrategy() {
        this(new DenseVectorRetrievalStrategy(), new Bm25LexicalRetrievalStrategy(), DEFAULT_RANK_CONSTANT);
    }

    /** Allows component strategies and the RRF rank constant to be configured independently. */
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

        // Component strategies must return their top candidate window, not an already-paginated slice.
        SearchQuery candidateQuery = new SearchQuery(request.collectionId(), request.inputs(),
                request.targetModalities(), request.metadataFilters(), 0, candidateLimit);
        RetrievalContext candidateContext = new RetrievalContext(context.providerId(), context.collection(),
                candidateQuery, context.embeddings(), context.vectors(), context.lexicalIndex());

        List<SearchResult> denseCandidates = dense.retrieve(candidateContext);
        List<SearchResult> lexicalCandidates = lexical.retrieve(candidateContext);
        return fuse(denseCandidates, lexicalCandidates, rankConstant, request.offset(), request.limit());
    }

    static List<SearchResult> fuse(List<SearchResult> dense, List<SearchResult> lexical,
                                  int rankConstant, int offset, int limit) {
        Objects.requireNonNull(dense, "dense");
        Objects.requireNonNull(lexical, "lexical");
        if (rankConstant < 1) throw new IllegalArgumentException("rankConstant must be positive");
        if (offset < 0) throw new IllegalArgumentException("offset must not be negative");
        if (limit < 1) throw new IllegalArgumentException("limit must be positive");

        Map<String, FusionEntry> fused = new HashMap<>();
        accumulate(fused, dense, rankConstant);
        accumulate(fused, lexical, rankConstant);

        List<SearchResult> ranked = new ArrayList<>(fused.size());
        for (FusionEntry entry : fused.values()) {
            ranked.add(new SearchResult(entry.assetResult.asset(), entry.assetResult.segment(), entry.score));
        }
        ranked.sort(Comparator.comparingDouble(SearchResult::score).reversed()
                .thenComparing(SearchResult::hitId));
        return ranked.stream().skip(offset).limit(limit).toList();
    }

    private static void accumulate(Map<String, FusionEntry> fused, List<SearchResult> ranked,
                                   int rankConstant) {
        Map<String, Boolean> seenInList = new HashMap<>();
        int rank = 0;
        for (SearchResult result : ranked) {
            Objects.requireNonNull(result, "retrieval strategy returned a null result");
            String hitId = result.hitId();
            if (seenInList.putIfAbsent(hitId, Boolean.TRUE) != null) continue;
            rank++;
            double contribution = 1.0d / (rankConstant + rank);
            FusionEntry entry = fused.computeIfAbsent(hitId, ignored -> new FusionEntry(result));
            entry.score += contribution;
            if (result.score() > entry.assetResult.score()) entry.assetResult = result;
        }
    }

    private static final class FusionEntry {
        private SearchResult assetResult;
        private double score;

        private FusionEntry(SearchResult assetResult) {
            this.assetResult = assetResult;
        }
    }
}

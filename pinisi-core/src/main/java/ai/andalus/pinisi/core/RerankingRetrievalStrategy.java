package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.SearchQuery;
import ai.andalus.pinisi.api.SearchResult;
import ai.andalus.pinisi.spi.Reranker;
import ai.andalus.pinisi.spi.RetrievalContext;
import ai.andalus.pinisi.spi.RetrievalStrategy;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Decorates any retrieval strategy with an optional, bounded reranking stage.
 * Retrieval determines candidate recall; the reranker only changes ordering.
 */
public final class RerankingRetrievalStrategy implements RetrievalStrategy {
    private static final int DEFAULT_CANDIDATE_LIMIT = 100;
    private static final int MAX_CANDIDATE_LIMIT = 1000;

    private final RetrievalStrategy delegate;
    private final Reranker reranker;
    private final int candidateLimit;

    public RerankingRetrievalStrategy(RetrievalStrategy delegate, Reranker reranker) {
        this(delegate, reranker, DEFAULT_CANDIDATE_LIMIT);
    }

    public RerankingRetrievalStrategy(RetrievalStrategy delegate, Reranker reranker, int candidateLimit) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.reranker = Objects.requireNonNull(reranker, "reranker");
        if (delegate == reranker) {
            throw new IllegalArgumentException("retrieval strategy and reranker must be distinct components");
        }
        if (candidateLimit < 1 || candidateLimit > MAX_CANDIDATE_LIMIT) {
            throw new IllegalArgumentException("candidateLimit must be between 1 and " + MAX_CANDIDATE_LIMIT);
        }
        this.candidateLimit = candidateLimit;
    }

    @Override
    public String id() {
        return delegate.id() + "+rerank:" + reranker.id();
    }

    @Override
    public List<SearchResult> retrieve(RetrievalContext context) {
        Objects.requireNonNull(context, "context");
        SearchQuery request = context.query();
        int window = Math.min(candidateLimit, Math.addExact(request.offset(), request.limit()));
        SearchQuery candidateQuery = new SearchQuery(request.collectionId(), request.inputs(),
                request.targetModalities(), request.metadataFilters(), 0, window);
        RetrievalContext candidateContext = new RetrievalContext(context.providerId(), context.collection(),
                candidateQuery, context.embeddings(), context.vectors(), context.lexicalIndex());

        List<SearchResult> candidates = List.copyOf(delegate.retrieve(candidateContext));
        if (candidates.isEmpty()) return List.of();

        List<SearchResult> reranked = Objects.requireNonNull(
                reranker.rerank(context, candidates), "reranker returned null");
        validatePermutation(candidates, reranked);
        return reranked.stream().skip(request.offset()).limit(request.limit()).toList();
    }

    private static void validatePermutation(List<SearchResult> candidates, List<SearchResult> reranked) {
        Set<String> expected = new HashSet<>();
        for (SearchResult candidate : candidates) {
            Objects.requireNonNull(candidate, "retrieval strategy returned a null candidate");
            if (!expected.add(candidate.asset().id())) {
                throw new IllegalStateException("retrieval strategy returned duplicate asset "
                        + candidate.asset().id());
            }
        }

        Set<String> actual = new HashSet<>();
        for (SearchResult result : reranked) {
            Objects.requireNonNull(result, "reranker returned a null result");
            if (!actual.add(result.asset().id())) {
                throw new IllegalStateException("reranker returned duplicate asset " + result.asset().id());
            }
            if (!expected.contains(result.asset().id())) {
                throw new IllegalStateException("reranker introduced an unknown asset " + result.asset().id());
            }
        }
        if (!actual.equals(expected)) {
            Set<String> missing = new HashSet<>(expected);
            missing.removeAll(actual);
            throw new IllegalStateException("reranker must preserve every candidate; missing assets: " + missing);
        }
    }
}

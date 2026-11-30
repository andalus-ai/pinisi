package ai.andalus.pinisi.core;

import ai.andalus.pinisi.api.SearchQuery;
import ai.andalus.pinisi.api.SearchResult;
import ai.andalus.pinisi.spi.Reranker;
import ai.andalus.pinisi.spi.RetrievalContext;
import ai.andalus.pinisi.spi.RetrievalStrategy;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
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
        if (delegate.id() == null || delegate.id().isBlank()) {
            throw new IllegalArgumentException("retrieval strategy id must not be blank");
        }
        if (reranker.id() == null || reranker.id().isBlank()) {
            throw new IllegalArgumentException("reranker id must not be blank");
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
        int requestedWindow = Math.addExact(request.offset(), request.limit());
        int window = Math.max(candidateLimit, requestedWindow);
        if (window > MAX_CANDIDATE_LIMIT) {
            throw new IllegalArgumentException("Reranking candidate window must not exceed "
                    + MAX_CANDIDATE_LIMIT + " (offset + limit and configured candidate limit)");
        }
        SearchQuery candidateQuery = new SearchQuery(request.collectionId(), request.inputs(),
                request.targetModalities(), request.metadataFilters(), 0, window,
                request.resultGranularity());
        RetrievalContext candidateContext = new RetrievalContext(context.providerId(), context.collection(),
                candidateQuery, context.embeddings(), context.vectors(), context.lexicalIndex());

        List<SearchResult> candidates = List.copyOf(delegate.retrieve(candidateContext));
        if (candidates.size() > window) {
            throw new IllegalStateException("retrieval strategy returned " + candidates.size()
                    + " candidates for a requested window of " + window);
        }
        if (candidates.isEmpty()) return List.of();

        List<SearchResult> reranked = Objects.requireNonNull(
                reranker.rerank(context, candidates), "reranker returned null");
        validatePermutation(candidates, reranked);
        return reranked.stream().skip(request.offset()).limit(request.limit()).toList();
    }

    private static void validatePermutation(List<SearchResult> candidates, List<SearchResult> reranked) {
        Map<String, SearchResult> expected = new HashMap<>();
        for (SearchResult candidate : candidates) {
            Objects.requireNonNull(candidate, "retrieval strategy returned a null candidate");
            if (expected.putIfAbsent(candidate.hitId(), candidate) != null) {
                throw new IllegalStateException("retrieval strategy returned duplicate hit " + candidate.hitId());
            }
        }

        Set<String> actual = new HashSet<>();
        for (SearchResult result : reranked) {
            Objects.requireNonNull(result, "reranker returned a null result");
            String hitId = result.hitId();
            if (!actual.add(hitId)) {
                throw new IllegalStateException("reranker returned duplicate hit " + hitId);
            }
            SearchResult original = expected.get(hitId);
            if (original == null) {
                throw new IllegalStateException("reranker introduced an unknown hit " + hitId);
            }
            if (!original.asset().equals(result.asset()) || !original.segment().equals(result.segment())) {
                throw new IllegalStateException("reranker must preserve the original asset and segment for " + hitId);
            }
        }
        if (!actual.equals(expected.keySet())) {
            Set<String> missing = new HashSet<>(expected.keySet());
            missing.removeAll(actual);
            throw new IllegalStateException("reranker must preserve every candidate; missing hits: " + missing);
        }
    }
}

package ai.andalus.pinisi.spi;

import ai.andalus.pinisi.api.SearchResult;
import java.util.List;

/**
 * Optional candidate reranking boundary.
 *
 * <p>Implementations receive candidates already selected by a retrieval strategy
 * and return the same candidates in reranked order, with scores from the
 * reranker's own documented scoring space. Implementations may use their own
 * content hydration/provider adapters; retrieval core does not assume a
 * particular cross-encoder, model runtime, or document representation.</p>
 */
public interface Reranker {
    /** Stable, provider-neutral reranker identifier. */
    String id();

    /**
     * Reranks the supplied candidate list for the original request.
     *
     * @param context original request and resolved collection/resources
     * @param candidates bounded candidates in retrieval order
     * @return the exact same candidate assets, once each, in reranked order
     */
    List<SearchResult> rerank(RetrievalContext context, List<SearchResult> candidates);
}

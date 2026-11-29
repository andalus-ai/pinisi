package ai.andalus.pinisi.spi;

import ai.andalus.pinisi.api.SearchResult;
import java.util.List;

/** Pluggable retrieval algorithm operating within a resolved collection boundary. */
public interface RetrievalStrategy {
    /** Stable, provider-neutral strategy identifier such as {@code dense}. */
    String id();

    /** Executes retrieval and returns globally ranked, paginated results. */
    List<SearchResult> retrieve(RetrievalContext context);
}

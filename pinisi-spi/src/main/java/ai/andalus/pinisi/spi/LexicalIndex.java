package ai.andalus.pinisi.spi;

import ai.andalus.pinisi.api.CollectionDescriptor;
import ai.andalus.pinisi.api.LexicalDocument;
import ai.andalus.pinisi.api.LexicalMatch;
import ai.andalus.pinisi.api.MediaType;
import ai.andalus.pinisi.api.ResultGranularity;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Collection-scoped persistence and BM25-style search over extracted text. */
public interface LexicalIndex extends CollectionDataStore {
    void upsert(CollectionDescriptor collection, LexicalDocument document);

    /** Implementations validate the complete batch before making it visible. */
    void upsertAll(CollectionDescriptor collection, Collection<LexicalDocument> documents);

    boolean delete(String collectionId, String documentId);

    /**
     * Deletes every indexed lexical document owned by an asset, including all its segments.
     * Providers should override this operation; the default fails explicitly
     * rather than silently leaving segment records behind.
     */
    default long deleteAsset(String collectionId, String assetId) {
        throw new UnsupportedOperationException("This lexical index does not support asset-scoped deletion");
    }

    List<LexicalMatch> search(CollectionDescriptor collection, String query,
                              Set<MediaType> targetModalities,
                              Map<String, String> metadataFilters,
                              int offset, int limit);

    /**
     * Search with explicit hit granularity. Asset-level requests aggregate all
     * matching representations by parent asset before applying pagination: each
     * parent asset appears at most once, represented by its best-scoring document,
     * which may still carry its segment. Callers that need a pure asset hit collapse
     * it themselves (retrieval strategies do so through SearchResult).
     * Providers should override this compatibility implementation for efficient
     * native aggregation on large indexes.
     */
    default List<LexicalMatch> search(CollectionDescriptor collection, String query,
                                      Set<MediaType> targetModalities,
                                      Map<String, String> metadataFilters,
                                      ResultGranularity granularity, int offset, int limit) {
        if (granularity == null) throw new NullPointerException("granularity");
        if (offset < 0 || limit < 1) throw new IllegalArgumentException("offset must be non-negative and limit positive");
        List<LexicalMatch> matches = search(collection, query, targetModalities, metadataFilters,
                0, Integer.MAX_VALUE);
        if (granularity == ResultGranularity.SEGMENT) {
            return matches.stream().skip(offset).limit(limit).toList();
        }
        Map<String, LexicalMatch> bestByAsset = new HashMap<>();
        for (LexicalMatch match : matches) {
            bestByAsset.merge(match.document().asset().id(), match,
                    (left, right) -> left.score() >= right.score() ? left : right);
        }
        return bestByAsset.values().stream()
                .sorted(Comparator.comparingDouble(LexicalMatch::score).reversed()
                        .thenComparing(match -> match.document().asset().id()))
                .skip(offset).limit(limit).toList();
    }

    long count(String collectionId);
}
